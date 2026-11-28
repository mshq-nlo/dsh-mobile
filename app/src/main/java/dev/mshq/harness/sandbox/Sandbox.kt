package dev.mshq.harness.sandbox

import android.content.Context
import android.util.Log
import dev.mshq.harness.AppSettings
import dev.mshq.harness.ExecResult
import dev.mshq.harness.HarnessSpec
import dev.mshq.harness.LaunchPlan
import dev.mshq.harness.RootState
import dev.mshq.harness.ScopeMode
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Assembles the [LaunchPlan] for one harness launch.
 *
 * Two launchers are possible, and only one of them is a sandbox:
 *
 *  1. **root** - `su -c "exec unshare -m -- /system/bin/sh -c '<mount script>;
 *     exec chroot <rootfs> ...'"`. A private mount namespace plus a real `chroot`
 *     into the image: the guest root **is** the Debian tree, denied paths are masked
 *     inside it, and nothing outside exists at the VFS level. This is the path that
 *     works on Android 16 (KernelSU): a real `chroot` runs node and the harness,
 *     while the Termux proot build cannot execve a guest binary at all.
 *  2. **non-root** - the proot fallback (`proot -r <rootfs> -b ...`). It stays
 *     available for devices/ROMs where proot works; on the known-broken kernels it
 *     is skipped in favour of the chroot path when root is granted, and otherwise
 *     reported as a *blocking* problem instead of launching a doomed process.
 *
 * Nothing here blocks on the network. [plan] may probe `su`/`unshare`/proot (a few
 * seconds, cached), so call it off the main thread.
 */
object Sandbox {

    private const val TAG = "HarnessSandbox"

    /**
     * Internal transport key: on the root path the generated mount script travels in
     * [LaunchPlan.env] so that [argv] can wrap it into the single `su -c` string.
     * [env] strips it, so it never reaches the child process.
     */
    const val INTERNAL_MOUNT_SCRIPT = "DSH_INTERNAL_MOUNT_SCRIPT"

    /**
     * Internal transport key: `"1"` when the launch can use a private PID namespace
     * (`unshare -m -p -f`), `"0"` when only mount isolation is available. Stripped
     * from the child environment by [env] like every `DSH_INTERNAL_*` key.
     */
    const val INTERNAL_PID_NS = "DSH_INTERNAL_PID_NS"

    const val DEFAULT_PORT = dev.mshq.harness.HARNESS_PORT

    /** How long the "proot can exec a guest binary" probe result is trusted. */
    private const val PROOT_PROBE_TTL_MS = 60_000L

    private const val PROOT_PROBE_TIMEOUT_MS = 8_000L

    /** Bindings the proot probe needs so `/bin/sh` and its tools behave. */
    private val PROOT_PROBE_BINDS = listOf("/dev", "/proc", "/sys")

    /**
     * Keys of [LaunchPlan.env] that configure the **host** proot process and must
     * not be forwarded into the guest by `env -i`:
     *   - `LD_LIBRARY_PATH` points at `<filesDir>/proot/lib`, which holds the
     *     bionic libraries of the host proot. Inside the guest that directory
     *     contains libraries of a different ABI, and letting the guest linker see
     *     them would be actively harmful.
     *   - `PROOT_TMP_DIR` is where the host proot keeps its temporary files
     *     (Termux proot refuses to start without a writable one).
     *   - `PROOT_LOADER`, if the bundle ships one, is likewise a host path.
     */
    private const val HOST_LD_LIBRARY_PATH = "LD_LIBRARY_PATH"
    private const val HOST_PROOT_TMP_DIR = "PROOT_TMP_DIR"
    private const val HOST_PROOT_LOADER = "PROOT_LOADER"
    private val HOST_ONLY_ENV = setOf(HOST_LD_LIBRARY_PATH, HOST_PROOT_TMP_DIR, HOST_PROOT_LOADER)

    /** User-facing explanation for the two "proot is broken" cases. */
    private const val PROOT_BROKEN_NEEDS_ROOT =
        "proot не может запустить программу внутри окружения на этом устройстве " +
            "(proot error: execve …), а root недоступен. Этому устройству нужен root: " +
            "включите «Root» в области видимости или «Разрешать root, если proot не работает» " +
            "в настройках — тогда харнесс запускается через chroot."
    private const val PROOT_BROKEN_NO_NAMESPACE =
        "proot не может запустить программу внутри окружения на этом устройстве, " +
            "а root не позволяет создать частное пространство монтирований (unshare -m). " +
            "Харнесс не сможет запуститься."
    private const val ROOT_AUTO_REASON =
        "proot не может выполнить программу внутри окружения на этом устройстве " +
            "(proot error: execve), поэтому включён root: запуск идёт через " +
            "unshare -m + chroot. Это меняет модель доверия — см. панель области видимости."

    private val prootProbeLock = Any()
    private var prootProbeCache: Pair<Long, Pair<String, Boolean>>? = null

    fun appPaths(ctx: Context): AppPaths =
        AppPaths.from(ctx.filesDir.absolutePath, ctx.cacheDir.absolutePath)

    fun prootBinary(spec: HarnessSpec): String = MountPlan.prootBinary(spec)

    /** The generated mount script of a root-mode plan, or `null` for proot mode. */
    fun mountScript(plan: LaunchPlan): String? = plan.env[INTERNAL_MOUNT_SCRIPT]

    // ------------------------------------------------------------------ plan

    fun plan(ctx: Context, s: AppSettings, spec: HarnessSpec): LaunchPlan {
        val app = appPaths(ctx)
        ensureRuntimeDirs(app)

        // Whether a real chroot is available decides the whole launcher (see the class
        // doc). `su` existence is cheap (10 s cache); `canMount` is only asked when the
        // answer can change anything.
        val suBinary = RootShell.suBinary()
        val suAvailable = suBinary != null
        var rootState: RootState = RootState.Unknown
        var asRoot = false
        var prootBroken = false
        if (s.scope.rootEnabled) {
            rootState = RootShell.state(ctx)
            asRoot = rootState is RootState.Available && RootShell.canMount(ctx)
        } else if (suAvailable) {
            // Root is granted but not requested. If proot cannot run a guest binary on
            // this kernel, launching it would just die with `proot error: execve`; use
            // the working chroot path instead and say so.
            prootBroken = !prootExecWorks(spec)
            if (prootBroken && s.autoRootFallback && RootShell.canMount(ctx)) {
                rootState = RootState.Available(suBinary!!, 0)
                asRoot = true
            }
        } else {
            // No root at all: find out whether the proot fallback can work here, so an
            // impossible launch turns into one clear message instead of a doomed child.
            prootBroken = !prootExecWorks(spec)
        }

        val facts = DeviceFacts.forDevice()
        var policy = ScopePolicy.plan(s.scope, app, facts, rootMode = asRoot)
        val warnings = ArrayList<String>()

        if (!policy.usable) {
            // The requested scope was refused (e.g. SINGLE_DIR on "/"): never launch
            // with an empty plan, fall back to the safe default instead.
            warnings += "Запрошенная область видимости отклонена — применена безопасная область SDCARD."
            policy = ScopePolicy.plan(
                s.scope.copy(mode = ScopeMode.SDCARD, allowedPaths = emptyList(), deniedPaths = emptyList()),
                app,
                facts,
                rootMode = asRoot,
            )
        }
        warnings += policy.warnings

        if (s.scope.rootEnabled) {
            when {
                rootState is RootState.Denied ->
                    warnings += "Root недоступен (${rootState.reason}) — изоляция выполняется через proot."
                rootState is RootState.Available && !asRoot ->
                    warnings += "unshare -m недоступен на этом ядре — настоящая изоляция через chroot " +
                        "невозможна, используется proot."
            }
        } else if (asRoot) {
            warnings += ROOT_AUTO_REASON
        } else if (suAvailable && s.scope.mode == ScopeMode.SDCARD) {
            warnings += "Root доступен, но для области SDCARD он не нужен: привязки выполняет proot."
        }

        portWarning(spec)?.let { warnings += it }

        val blockingReason = when {
            asRoot -> null
            // Root was asked for but the kernel refuses the private mount namespace: the
            // plan cannot be executed at all, and saying "enable root" would be wrong.
            prootBroken && s.scope.rootEnabled -> PROOT_BROKEN_NO_NAMESPACE
            // proot is broken and root is not in play: root is the only way out.
            prootBroken -> PROOT_BROKEN_NEEDS_ROOT
            else -> null
        }

        val env = buildEnv(s, spec)
        val prootArgs: List<String>
        if (asRoot) {
            val script = MountPlan.rootScript(policy.ops, spec)
            env[INTERNAL_MOUNT_SCRIPT] = script
            // A private PID namespace is what turns the bind-mounted procfs into the
            // guest's *own* procfs: without it `/proc/1/root` still points at the host
            // root and the "invisible" scope is a lie. Probed once, cached a minute.
            val pidNs = RootShell.canPidNamespace(ctx)
            env[INTERNAL_PID_NS] = if (pidNs) "1" else "0"
            if (!pidNs) {
                warnings += "Ядро не даёт создать пространство PID: /proc внутри окружения " +
                    "показывает процессы хоста, включая их корни. Область видимости " +
                    "скрывает пути, но не эти ссылки."
            }
            // Keep the exact script next to the logs: when the namespace misbehaves on
            // one specific device this is the artefact to paste into `adb shell`.
            runCatching { File(app.logsDir, "root-mount.sh").writeText(script) }
            // The root path needs no proot argv at all: [argv] builds the chroot
            // command line from the mount script and the guest environment.
            prootArgs = emptyList()
        } else {
            prootArgs = buildProotArgs(spec, policy.ops, asRoot = false, env)
        }

        return LaunchPlan(
            prootArgs = prootArgs,
            env = env,
            suWrapped = asRoot,
            visibleRoots = policy.visibleRoots,
            hiddenRoots = policy.hiddenRoots,
            warnings = warnings,
            blockingReason = blockingReason,
        )
    }

    // ------------------------------------------------------------------ argv

    /**
     * The exact argv to hand to `ProcessBuilder`.
     *
     * non-root (proot fallback):
     * ```
     * proot --link2symlink -0 -r <rootfs> -b <src>:<dst>[!] ... -w /work \
     *       /usr/bin/env -i HOME=... ... /usr/local/node/bin/node <entry> web --host 127.0.0.1 --port 7801 --no-open
     * ```
     * root (one shell string, single-quoted for `su -c`):
     * ```
     * su -c "exec unshare -m -- /system/bin/sh -c '<mount script>
     *        exec chroot <rootfs> /usr/bin/env -i HOME=... ... <node> <entry> web ... '"
     * ```
     *
     * @param suPath resolved `su` binary; probed by default. It is a parameter so the
     *        root command line can be built on a machine without `su` (the unit tests)
     *        and so the "root was chosen but the binary is gone" case is testable.
     */
    fun argv(
        plan: LaunchPlan,
        spec: HarnessSpec,
        suPath: String? = RootShell.suBinary(),
    ): List<String> = wrapGuest(plan, spec, buildGuestCommand(spec, plan.env), suPath)

    /**
     * Wrap an arbitrary **guest** argv into this plan's launcher.
     *
     * Both launchers go through here so a command can never be built by hand and
     * drift: [argv] passes [buildGuestCommand] for the harness. The proot branch
     * keeps every pre-guest argument of [LaunchPlan.prootArgs] and replaces the
     * trailing harness command; the root branch prepends the generated mount
     * script and `exec chroot`, then appends the quoted guest argv.
     */
    fun wrapGuest(
        plan: LaunchPlan,
        spec: HarnessSpec,
        guestArgv: List<String>,
        suPath: String? = RootShell.suBinary(),
    ): List<String> {
        if (!plan.suWrapped) {
            val command = ArrayList<String>(plan.prootArgs.size + guestArgv.size + 1)
            command += prootBinary(spec)
            // `buildProotArgs` ends with `-w <GuestPaths.WORK>` followed by the
            // harness guest command; keep everything up to and including the
            // working directory, then let the caller supply the guest argv.
            val marker = plan.prootArgs.indexOfLast { it == "-w" }
            val keep = if (marker >= 0 && marker + 1 < plan.prootArgs.size) marker + 2 else plan.prootArgs.size
            command += plan.prootArgs.subList(0, keep)
            command += guestArgv
            return command
        }

        val script = plan.env[INTERNAL_MOUNT_SCRIPT].orEmpty().trimEnd()
        val pidNs = plan.env[INTERNAL_PID_NS] == "1"
        val inner = StringBuilder(script.length + 1024)
        // The one honest line about the isolation actually in force; it lands in the
        // service log so a bug report shows which mode a device really got.
        inner.append("echo ").append(
            MountPlan.shQuote("dsh-plan: proc-ns=" + (if (pidNs) "private" else "host") + " dev=minimal"),
        ).append('\n')
        if (script.isNotEmpty()) inner.append(script).append('\n')
        // `chroot` takes the *host* path of the image; everything after it is a guest
        // path already, so the command line needs no translation.
        inner.append("exec chroot ").append(MountPlan.shQuote(spec.rootfsDir.trimEnd('/')))
        for (argument in guestArgv) inner.append(' ').append(MountPlan.shQuote(argument))
        inner.append('\n')

        // `exec` keeps the pid and, because the whole tree inherits our stdout pipe,
        // the child's log lines still reach the app.
        //
        // `-p -f` puts the guest in its own PID namespace: pid 1 inside the namespace is
        // the shell below, so `mount -t proc proc` in the script produces a procfs that
        // only shows guest processes. Without `-f` unshare refuses to create a pid
        // namespace at all; the probe in [RootShell.canPidNamespace] answers before we
        // get here, so the fallback is only used on kernels that refuse the namespace.
        val unshare = if (pidNs) {
            "exec unshare -m -p -f -- /system/bin/sh -c "
        } else {
            "exec unshare -m -- /system/bin/sh -c "
        }
        // A `suWrapped` plan exists only when the root path was chosen, which
        // `plan()` derives from a successful `su` probe. If the binary is gone by now
        // (root manager disabled, or the probe cache expired and the ROM changed),
        // substituting the literal "su" would hand `ProcessBuilder` a program that may
        // not exist and turn a clear cause into "Cannot run program su". Fail with the
        // reason instead; the service catches this and shows the message.
        val su = suPath
            ?: throw IllegalStateException(
                "План запуска требует root, но su не найден: устройство больше не рутировано " +
                    "или менеджер root его скрыл. Перезапустите харнесс.",
            )
        return listOf(
            su,
            "-c",
            unshare + MountPlan.shQuote(inner.toString()),
        )
    }

    // ------------------------------------------------------------------- env

    /** Environment of the harness process; internal transport keys are removed. */
    fun env(plan: LaunchPlan, spec: HarnessSpec): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((key, value) in plan.env) {
            if (!key.startsWith("DSH_INTERNAL_")) out[key] = value
        }
        return out
    }

    // --------------------------------------------------------------- internal

    internal fun buildEnv(s: AppSettings, spec: HarnessSpec): LinkedHashMap<String, String> {
        val env = LinkedHashMap<String, String>()
        env["HOME"] = GuestPaths.HOME
        env["TMPDIR"] = GuestPaths.TMP
        env["PATH"] = "/usr/local/bin:/usr/bin:/bin"
        env["TERM"] = "xterm-256color"
        env["LANG"] = "C.UTF-8"
        env["DSH_HOME"] = GuestPaths.DSH
        env["DSH_WORKDIR"] = GuestPaths.WORK
        // npm/node keep their caches here; the directory is a bind mount of
        // <filesDir>/cache, so re-installing the userland keeps the download cache.
        env["XDG_CACHE_HOME"] = GuestPaths.CACHE
        env["DSH_HOST"] = spec.host
        env["DSH_PORT"] = spec.port.toString()
        env["HARNESS_MOBILE"] = "1"
        // Host-side only: the proot binary is an Android (bionic) executable that
        // finds its libraries in <filesDir>/proot/lib, and Termux proot needs a
        // writable PROOT_TMP_DIR. [buildGuestCommand] keeps these out of the guest
        // `env -i`, and the chroot path ignores them entirely.
        File(spec.rootfsDir).parentFile?.let { filesDir ->
            val prootDir = File(filesDir, "proot")
            env[HOST_LD_LIBRARY_PATH] = spec.prootLibPath.ifBlank { File(prootDir, "lib").absolutePath }
            env[HOST_PROOT_TMP_DIR] = File(filesDir, "tmp").absolutePath
            val loader = File(File(prootDir, "bin"), "proot-loader")
            if (loader.isFile) env[HOST_PROOT_LOADER] = loader.absolutePath
        }
        return env
    }

    /**
     * Guest-visible environment of a plan: [LaunchPlan.env] without the internal
     * transport key and without the host-only proot variables. A caller that
     * builds its own guest argv must use this, otherwise `env -i` would forward
     * host paths such as `LD_LIBRARY_PATH` into the userland.
     */
    fun guestEnv(plan: LaunchPlan): Map<String, String> = guestEnvFrom(plan.env)

    private fun guestEnvFrom(env: Map<String, String>): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>(env.size)
        for ((key, value) in env) {
            // Host-only variables configure the proot process itself (see
            // [HOST_ONLY_ENV]); they are meaningless, or harmful, inside the guest.
            if (key in HOST_ONLY_ENV) continue
            if (key.startsWith("DSH_INTERNAL_")) continue
            out[key] = value
        }
        return out
    }

    /**
     * The command that runs **inside** the sandbox: `env -i` with the guest
     * environment, node, the CLI entry and the `dsh web` arguments. Both launchers
     * share it, so a launch cannot drift between the root and the proot path.
     */
    internal fun buildGuestCommand(spec: HarnessSpec, env: Map<String, String>): List<String> {
        val out = ArrayList<String>(env.size + 12)
        out += "/usr/bin/env"
        out += "-i"
        for ((key, value) in guestEnvFrom(env)) {
            out += "$key=$value"
        }
        out += guestPath(spec.nodeBin, spec.rootfsDir)
        out += guestPath(spec.dshEntry, spec.rootfsDir)
        out += "web"
        out += "--host"
        out += spec.host
        out += "--port"
        out += spec.port.toString()
        // Without --no-open the web profile tries to launch a browser inside the guest.
        out += "--no-open"
        return out
    }

    internal fun buildProotArgs(
        spec: HarnessSpec,
        ops: List<dev.mshq.harness.MountOp>,
        asRoot: Boolean,
        env: Map<String, String>,
    ): List<String> {
        val args = ArrayList<String>(ops.size * 2 + 24)
        args += "--link2symlink"
        args += "-0"
        args += "-r"
        args += spec.rootfsDir
        args += MountPlan.prootArgs(ops, spec, asRoot)
        args += "-w"
        args += GuestPaths.WORK
        args += buildGuestCommand(spec, env)
        return args
    }

    /**
     * Translate an app-private host path into the path the guest sees through
     * `proot -r <rootfs>` (and, unchanged, through `chroot <rootfs>`). A path outside
     * the userland is passed through unchanged (the policy binds it, or the launch
     * will fail loudly).
     */
    internal fun guestPath(hostPath: String, rootfsDir: String): String {
        val root = rootfsDir.trimEnd('/')
        if (hostPath == root) return "/"
        if (hostPath.startsWith("$root/")) {
            return "/" + hostPath.substring(root.length + 1).trimStart('/')
        }
        return hostPath
    }

    /**
     * Can the host proot `execve` a program **inside** the image? On some Android 16
     * kernels the answer is no (`proot error: execve("/usr/bin/sh"): No such file or
     * directory`) even though `proot --version` works, and the whole proot launcher is
     * then useless. Cached for [PROOT_PROBE_TTL_MS]; the probe runs as the app uid,
     * exactly like the real launch would.
     */
    fun prootExecWorks(spec: HarnessSpec): Boolean {
        val rootfs = spec.rootfsDir.trimEnd('/')
        val now = System.currentTimeMillis()
        synchronized(prootProbeLock) {
            prootProbeCache?.let { (cachedAt, cached) ->
                val (cachedRoot, cachedValue) = cached
                if (cachedRoot == rootfs && now - cachedAt < PROOT_PROBE_TTL_MS) return cachedValue
            }
        }
        val result = runCatching { probeProotExec(spec) }.getOrElse {
            ExecResult(1, "", it.message.orEmpty())
        }
        val works = result.ok && result.stdout.contains(PROOT_PROBE_MARKER)
        if (!works) {
            Log.i(TAG, "proot exec probe failed (code=${result.code}): ${result.firstLine()}")
        }
        synchronized(prootProbeLock) { prootProbeCache = now to (rootfs to works) }
        return works
    }

    /** Drops the cached proot probe (used by the service after a failed launch). */
    fun invalidateProotProbe() {
        synchronized(prootProbeLock) { prootProbeCache = null }
    }

    private fun probeProotExec(spec: HarnessSpec): ExecResult {
        val args = ArrayList<String>(24)
        args += prootBinary(spec)
        args += "--link2symlink"
        args += "-0"
        args += "-r"
        args += spec.rootfsDir
        for (bind in PROOT_PROBE_BINDS) {
            args += "-b"
            args += bind
        }
        args += "-w"
        args += "/"
        args += "/bin/sh"
        args += "-c"
        args += "echo $PROOT_PROBE_MARKER"
        val filesDir = File(spec.rootfsDir).parentFile
        val line = StringBuilder()
        if (filesDir != null) {
            val libPath = spec.prootLibPath.ifBlank { File(File(filesDir, "proot"), "lib").absolutePath }
            line.append("LD_LIBRARY_PATH=").append(MountPlan.shQuote(libPath))
                .append("; export LD_LIBRARY_PATH; ")
            line.append("PROOT_TMP_DIR=").append(MountPlan.shQuote(File(filesDir, "tmp").absolutePath))
                .append("; export PROOT_TMP_DIR; ")
        }
        line.append(args.joinToString(" ") { MountPlan.shQuote(it) })
        return RootShell.runCommand(listOf("sh", "-c", line.toString()), PROOT_PROBE_TIMEOUT_MS)
    }

    private fun ExecResult.firstLine(): String =
        combined().trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(200)

    private fun ensureRuntimeDirs(app: AppPaths) {
        val dirs = listOf(
            app.workRoot,
            app.homeDir,
            app.dshDir,
            app.workspaceDir,
            app.tmpDir,
            app.logsDir,
            app.nodeCacheDir,
            app.stashDir,
        )
        for (dir in dirs) runCatching { File(dir).mkdirs() }
        runCatching {
            val empty = File(app.emptyDir)
            empty.mkdirs()
            if (!empty.isDirectory) empty.delete()
        }
    }

    /**
     * True when the harness port can be bound, i.e. nothing is listening there.
     *
     * Public because two callers need exactly this answer: the launch pre-flight
     * ([portWarning]) and `Bootstrap.reset`, which must not rename the image away from
     * under a running harness.
     */
    fun portFree(spec: HarnessSpec): Boolean =
        runCatching {
            ServerSocket().use { socket ->
                socket.bind(InetSocketAddress(spec.host, spec.port))
            }
            true
        }.getOrDefault(false)

    /**
     * `dsh web` fails with EADDRINUSE when the port is taken; a pre-flight check
     * turns that into an actionable warning before the user waits for the launch.
     *
     * Public because the service repeats it after killing an orphaned harness:
     * only a successful bind proves the port is really free again.
     */
    fun portWarning(spec: HarnessSpec): String? =
        if (portFree(spec)) {
            null
        } else {
            "Порт ${spec.port} занят: харнесс не сможет запуститься (EADDRINUSE). " +
                "Закройте другой экземпляр или освободите порт."
        }
}

/** Marker printed by the proot exec probe; empty output means proot could not run it. */
private const val PROOT_PROBE_MARKER = "dsh-proot-exec-ok"