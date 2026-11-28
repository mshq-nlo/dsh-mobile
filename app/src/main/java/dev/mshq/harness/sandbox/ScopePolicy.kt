package dev.mshq.harness.sandbox

import dev.mshq.harness.MountOp
import dev.mshq.harness.ScopeConfig
import dev.mshq.harness.ScopeMode

/**
 * Pure-Kotlin scope engine.
 *
 * Turns a [ScopeConfig] plus the fixed set of app-owned paths into the list of
 * [MountOp]s that define exactly what the agent can see. This file must stay free
 * of Android imports: it is the only part of the sandbox layer that can be unit
 * tested on a plain JVM (see ScopePolicyTest.kt).
 *
 * Vocabulary used below:
 *  - "guest path"  — a path as the process inside the sandbox sees it;
 *  - "host path"   — a real path on the Android device;
 *  - a *mask*      — an empty directory mounted over a guest/host path, so its
 *                    original content disappears;
 *  - a *hide*      — a mask over a parent directory whose allowed children are
 *                    re-bound inside it (see [MountOp.Hide]).
 */
object GuestPaths {
    /** $HOME inside the sandbox; bound to [AppPaths.homeDir]. */
    const val HOME = "/home/dsh"

    /** $DSH_HOME inside the sandbox (a subdirectory of [HOME]). */
    const val DSH = "/home/dsh/.dsh"

    /** The proot fake-root user's home. Bound to the same app-private dir. */
    const val ROOT_HOME = "/root"

    /** Working directory of the harness; `-w` also points here. */
    const val WORK = "/work"

    /** /tmp and /var/tmp inside the sandbox; bound to [AppPaths.tmpDir]. */
    const val TMP = "/tmp"

    /**
     * Harness logs inside the sandbox; bound to [AppPaths.logsDir].
     *
     * The userland (`<filesDir>/rootfs`) is disposable - "сбросить окружение"
     * renames it away and unpacks a fresh one - so anything worth keeping must live
     * under `<filesDir>` and be bind-mounted to a guest path.
     */
    const val LOGS = "/var/log/dsh"

    /** Node/npm cache inside the sandbox; bound to [AppPaths.nodeCacheDir]. */
    const val CACHE = "/var/cache/dsh"

    /** Optional read-only view of Termux' home, when Termux is installed. */
    const val TERMUX = "/termux-home"
}

/** Path arithmetic + normalisation shared by every module in this package. */
object Paths {
    const val DEFAULT_SDCARD = "/storage/emulated/0"

    /** A leading alias that Android still ships and apps still use. */
    private val SDCARD_ALIASES = listOf(
        "/sdcard",
        "/storage/self/primary",
        "/mnt/sdcard",
    )

    fun isAbsolute(path: String): Boolean = path.startsWith("/")

    /**
     * Canonicalise [raw]:
     *  - trim, reject empty / relative / NUL / control characters,
     *  - reject any `..` segment (never silently resolve it: a `..` in a scope
     *    entry is a bug or an attack, not something to guess about),
     *  - collapse `//`, drop `.` segments and trailing slashes,
     *  - map the legacy sdcard aliases onto [DEFAULT_SDCARD].
     *
     * @throws IllegalArgumentException when [raw] is not a safe absolute path.
     */
    fun canonical(raw: String): String = aliased(literal(raw))

    /**
     * [canonical] without the sdcard alias mapping.
     *
     * Needed for bind *targets*: `/sdcard`, `/mnt/sdcard` and
     * `/storage/self/primary` are symlinks to the same storage on the device, but
     * inside proot they only resolve if each one is bound explicitly - mapping them
     * all onto [DEFAULT_SDCARD] would collapse them into a single bind.
     */
    fun literal(raw: String): String {
        val s = raw.trim()
        require(s.isNotEmpty()) { "empty path" }
        require(s.startsWith("/")) { "path is not absolute: $raw" }
        require(s.none { it.code < 0x20 || it.code == 0x7F }) { "path contains control characters: $raw" }

        val segments = ArrayList<String>(4)
        for (segment in s.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> throw IllegalArgumentException("path must not contain '..': $raw")
                else -> segments.add(segment)
            }
        }
        return "/" + segments.joinToString("/")
    }

    /** [canonical] without the exception, for user-supplied scope entries. */
    fun canonicalOrNull(raw: String): String? = runCatching { canonical(raw) }.getOrNull()

    /** Map the legacy sdcard aliases onto [DEFAULT_SDCARD], by path prefix. */
    fun aliased(path: String): String {
        for (alias in SDCARD_ALIASES) {
            if (path == alias) return DEFAULT_SDCARD
            if (path.startsWith("$alias/")) return DEFAULT_SDCARD + path.substring(alias.length)
        }
        return path
    }

    /** `null` for "/" (it has no parent). */
    fun parentOf(path: String): String? {
        if (path == "/" || path.isEmpty()) return null
        val idx = path.lastIndexOf('/')
        return if (idx <= 0) "/" else path.substring(0, idx)
    }

    /** "/" => 0, "/a" => 1, "/a/b" => 2. */
    fun depth(path: String): Int = if (path == "/" || path.isEmpty()) 0 else path.count { it == '/' }

    /** true when [path] is [ancestor] itself or lives underneath it. */
    fun isUnder(path: String, ancestor: String): Boolean {
        if (ancestor == "/") return path.startsWith("/")
        return path == ancestor || path.startsWith("$ancestor/")
    }

    /** true when [path] lives strictly underneath [ancestor]. */
    fun isStrictlyUnder(path: String, ancestor: String): Boolean =
        path != ancestor && isUnder(path, ancestor)

    /** true when [parent] is the immediate parent of [path]. */
    fun isDirectChild(path: String, parent: String): Boolean =
        isStrictlyUnder(path, parent) && parentOf(path) == parent

    fun join(parent: String, child: String): String =
        if (parent.endsWith("/")) parent + child else "$parent/$child"

    /** All ancestors of [path], root first, excluding [path] itself. */
    fun ancestors(path: String): List<String> {
        val out = ArrayList<String>(4)
        var current = parentOf(path)
        while (current != null) {
            out.add(0, current)
            current = parentOf(current)
        }
        return out
    }
}

/**
 * The app-owned host paths the scope engine needs to know about.
 *
 * Layout on the device (kept in sync with [Bootstrap]):
 * ```
 * <filesDir>/                 <- work root, visible read-only inside the sandbox
 * <filesDir>/proot/bin/proot  <- host proot (Termux/bionic build)
 * <filesDir>/proot/lib/       <- LD_LIBRARY_PATH for the host proot
 * <filesDir>/rootfs/          <- the Linux userland == `proot -r`
 * <filesDir>/rootfs.tmp       <- extraction target, renamed into place when whole
 * <filesDir>/rootfs.bak-<ts>  <- previous userland, one generation kept
 * <filesDir>/dsh-home/        <- $HOME inside the sandbox
 * <filesDir>/dsh-home/workspace
 * <filesDir>/tmp/             <- /tmp inside the sandbox; also PROOT_TMP_DIR
 * <filesDir>/logs/
 * ```
 * proot lives outside the userland on purpose: it is an Android (bionic) binary
 * that creates the chroot for a foreign (glibc) userland, so it must not be
 * loaded from inside that userland.
 */
data class AppPaths(
    val appDataDir: String,
    val filesDir: String,
    val cacheDir: String,
    /**
     * `ApplicationInfo.nativeLibraryDir`, empty when it is unavailable.
     *
     * Since Android 10 (targetSdk >= 29) the kernel refuses `execve` for anything inside
     * app-private storage, which used to be exactly where the host proot lived. The copy
     * Android extracts from `jniLibs` into this directory is still executable, so the
     * no-root fallback starts proot from here (`libproot.so`, an ELF executable with a
     * library-sounding name - that is the only shape a native lib slot accepts).
     */
    val nativeLibDir: String = "",
) {
    val workRoot: String get() = filesDir
    val rootfsDir: String get() = Paths.join(filesDir, "rootfs")
    val prootDir: String get() = Paths.join(filesDir, "proot")
    val prootBin: String get() = Paths.join(prootDir, "bin/proot")
    /** proot from the native lib dir when the app was built with it, else the asset copy. */
    val prootExec: String get() = if (nativeLibDir.isBlank()) prootBin else Paths.join(nativeLibDir, "libproot.so")
    val prootLibDir: String get() = Paths.join(prootDir, "lib")
    val homeDir: String get() = Paths.join(filesDir, "dsh-home")
    val dshDir: String get() = Paths.join(homeDir, ".dsh")
    val workspaceDir: String get() = Paths.join(homeDir, "workspace")
    val tmpDir: String get() = Paths.join(filesDir, "tmp")
    val logsDir: String get() = Paths.join(filesDir, "logs")
    val nodeCacheDir: String get() = Paths.join(filesDir, "cache")
    val stashDir: String get() = Paths.join(filesDir, ".stash")
    val emptyDir: String get() = Paths.join(filesDir, ".empty")

    companion object {
        fun from(
            filesDir: String,
            cacheDir: String,
            appDataDir: String? = null,
            nativeLibDir: String? = null,
        ): AppPaths {
            val files = Paths.canonical(filesDir)
            val cache = Paths.canonical(cacheDir)
            val data = appDataDir?.let { Paths.canonical(it) } ?: Paths.parentOf(files) ?: files
            return AppPaths(
                appDataDir = data,
                filesDir = files,
                cacheDir = cache,
                nativeLibDir = nativeLibDir?.let { Paths.canonical(it) }.orEmpty(),
            )
        }
    }
}

/**
 * Facts about the device the policy may depend on. Everything here is passed in
 * so the engine stays pure and testable; [Sandbox] fills it from the Context.
 */
data class DeviceFacts(
    val sdcardPath: String = Paths.DEFAULT_SDCARD,
    /** Aliases that must point at the shared storage inside the sandbox. */
    val sdcardAliases: List<String> = listOf("/sdcard", "/storage/self/primary", "/mnt/sdcard"),
    /** Android system partitions, exposed read-only in every mode. */
    val systemDirs: List<String> = listOf("/system", "/vendor", "/product", "/apex", "/odm", "/system_ext"),
    /** Kernel pseudo filesystems. /dev must stay writable (node opens /dev/null). */
    val pseudoDirs: List<String> = listOf("/proc", "/sys", "/dev"),
    /** Termux' home candidates; the first one that exists is bound read-only at /termux-home. */
    val termuxHomes: List<String> = listOf(
        "/data/data/com.termux/files/home",
        "/data/data/com.termux/files/usr",
    ),
    /**
     * Host top-level trees that FULL/BLACKLIST expose ("/" cannot be bound
     * literally, see below). The pseudo filesystems are *not* here: they need their
     * own access mode (/proc and /sys read-only, /dev writable) and are bound
     * explicitly by [system], so listing them would create a writable duplicate.
     */
    val fullDeviceRoots: List<String> = listOf(
        "/data", "/storage", "/mnt", "/system", "/system_ext", "/vendor",
        "/product", "/odm", "/apex", "/root",
    ),
    /**
     * Well-known children of interesting directories. Only used to make
     * [MountOp.Hide.maskedChildren] informative for the UI and for the generated
     * mount script; the actual hiding is done by an empty tmpfs, so a directory
     * that is missing from this map is still hidden correctly.
     */
    val knownChildren: Map<String, List<String>> = DEFAULT_KNOWN_CHILDREN,
    /** Filesystem probe; defaults to "nothing exists" so unit tests stay deterministic. */
    val exists: (String) -> Boolean = { false },
) {
    companion object {
        val DEFAULT_KNOWN_CHILDREN: Map<String, List<String>> = mapOf(
            "/data" to listOf(
                "local", "data", "adb", "app", "app-asec", "app-private", "system",
                "misc", "media", "property", "tombstones", "vendor", "user", "user_de", "anr",
            ),
            "/data/local" to listOf("adb", "hwui", "tmp", "mysql", "nickel", "rules"),
            "/data/data" to listOf("com.android.shell"),
            "/storage" to listOf("emulated", "self", "expand"),
            "/storage/emulated" to listOf("0"),
            "/mnt" to listOf("sdcard", "user", "expand", "media_rw", "vendor", "asec"),
            "/system" to listOf("bin", "etc", "lib", "lib64", "app", "priv-app", "usr", "vendor"),
            "/home" to listOf("dsh"),
        )

        /** Device default: sdcard path plus a real filesystem probe. */
        fun forDevice(
            sdcardPath: String = Paths.DEFAULT_SDCARD,
            exists: (String) -> Boolean = { runCatching { java.io.File(it).exists() }.getOrDefault(false) },
        ): DeviceFacts = DeviceFacts(sdcardPath = sdcardPath, exists = exists)
    }
}

/** Result of one policy evaluation. */
data class PolicyResult(
    /** Masks first (shallow to deep), then binds (shallow to deep). Deterministic. */
    val ops: List<MountOp>,
    /** Guest paths the agent can see (what the UI should show). */
    val visibleRoots: List<String>,
    /** Paths that are explicitly not reachable. */
    val hiddenRoots: List<String>,
    val warnings: List<String>,
    /** false when the requested scope is unsafe and had to be refused. */
    val usable: Boolean = true,
)

/** User-facing warning texts (Russian: they surface in the UI). */
object ScopeWarnings {
    const val FULL_DEVICE =
        "Полный доступ к устройству (full device access): агент видит все файлы, доступные приложению и root, " +
            "и может их изменить."
    const val NEAR_FULL =
        "Почти полный доступ: виден весь диск, кроме явно запрещённых путей."
    const val EMPTY_DENY_LIST =
        "BLACKLIST не содержит запрещённых путей — это фактически полный доступ к устройству."
    const val EMPTY_ALLOW_LIST =
        "WHITELIST не содержит допустимых путей — агент увидит только домашний каталог харнесса."
    const val SINGLE_DIR_MISSING =
        "Режим SINGLE_DIR: каталог не выбран."
    const val SINGLE_DIR_BAD_PATH =
        "Режим SINGLE_DIR: путь некорректный или запрещённый (нельзя выбрать корень или системный каталог верхнего уровня)."

    fun invalidPath(raw: String): String = "Некорректный путь «$raw» пропущен (нужен абсолютный путь без «..»)."
    fun deniedRootIgnored(raw: String): String = "Запрет «$raw» пропущен: корень «/» запретить нельзя."
    fun deniedOwnData(raw: String): String =
        "Запрет «$raw» пересекается с каталогом приложения — запись пропущена."
    fun deniedContainsAppData(raw: String): String =
        "Запрет «$raw» накрывает каталоги приложения; они будут привязаны заново внутри него."
}

/**
 * The scope engine. [plan] is the only entry point; it is pure and deterministic:
 * the same inputs always produce byte-identical [PolicyResult].
 */
object ScopePolicy {

    /**
     * @param rootMode true when the launch will run inside a private mount namespace
     *   (`unshare -m`, real mounts). It changes two decisions that cannot be made
     *   from the scope alone:
     *
     *   1. The kernel procfs. proot does not chroot, so a bound host `/proc` lets any
     *      process read the real root through `/proc/self/root/...` - that path
     *      matches no binding and no mask, so it bypasses every restriction below. In
     *      non-root mode the host `/proc` is therefore *not* bound at all (the guest
     *      gets an empty directory); only FULL, which hides nothing anyway, keeps it.
     *      In root mode a bound `/proc` is safe because the masks are real mounts
     *      inside the namespace, so the escape resolves into the masked view.
     *   2. Hidden roots. In root mode the paths the scope calls hidden are also
     *      masked for real, so `/proc/<pid>/root/<hidden>` cannot show them either.
     */
    fun plan(
        cfg: ScopeConfig,
        app: AppPaths,
        facts: DeviceFacts,
        rootMode: Boolean = false,
    ): PolicyResult = Planner(cfg, app, facts, rootMode).run()

    // ------------------------------------------------------------------ impl

    private class Planner(
        private val cfg: ScopeConfig,
        private val app: AppPaths,
        private val facts: DeviceFacts,
        private val rootMode: Boolean,
    ) {
        /** Destinations of plain masks (empty directory mounted over them). */
        private val masks = LinkedHashSet<String>()

        /** Destinations of "hide the children, keep the allowed ones" masks. */
        private val hides = LinkedHashSet<String>()

        /** Binds by destination; first writer wins so mode-specific binds beat generic ones. */
        private val binds = LinkedHashMap<String, MountOp.Bind>()

        private val visible = LinkedHashSet<String>()
        private val hidden = LinkedHashSet<String>()
        private val warnings = LinkedHashSet<String>()
        private var usable = true

        fun run(): PolicyResult {
            appSafety()
            when (cfg.mode) {
                ScopeMode.SDCARD -> sdcard()
                ScopeMode.FULL -> full()
                ScopeMode.WHITELIST -> whitelist()
                ScopeMode.BLACKLIST -> blacklist()
                ScopeMode.SINGLE_DIR -> singleDir()
            }
            if (!usable) return refused()
            maskAppDataAliases()
            system()
            if (rootMode) maskHiddenRoots()
            home()
            termux()
            return build()
        }

        // -------------------------------------------------------------- always

        /**
         * The app's own data must never be reachable: shared_prefs, databases,
         * the WebView profile and the cache all live next to the userland. We mask
         * the whole data dir and re-expose only the work root, read-only.
         */
        private fun appSafety() {
            mask(app.appDataDir)
            if (!Paths.isUnder(app.cacheDir, app.appDataDir)) mask(app.cacheDir)
            bind(app.workRoot, app.workRoot, readOnly = true)
            hidden += app.appDataDir
            hidden += app.cacheDir
        }

        /**
         * Every path under which Android exposes the same private directory.
         *
         * `/data/data/<pkg>`, `/data/user/<uid>/<pkg>` and
         * `/data/user_de/<uid>/<pkg>` are distinct dentries in the same filesystem
         * (on Android 11+ `/data/data` is no longer a symlink, and user_de is a
         * separate tree), so a mount over one of them does not hide the others. A
         * mount over one dentry therefore leaves the private directory readable
         * through the other names - which is exactly what happened in FULL mode,
         * where the host `/data` is bound whole.
         */
        private fun appDataAliases(): List<String> {
            val data = app.appDataDir
            val pkg = data.substringAfterLast('/')
            if (pkg.isEmpty() || data.count { it == '/' } < 2) return listOf(data)
            val parent = data.substringBeforeLast('/')
            val userId = if (parent.startsWith("/data/user/") || parent.startsWith("/data/user_de/")) {
                parent.substringAfterLast('/').ifEmpty { "0" }
            } else {
                "0"
            }
            return listOf(
                data,
                "/data/data/$pkg",
                "/data/user/$userId/$pkg",
                "/data/user_de/$userId/$pkg",
            ).distinct()
        }

        /**
         * Masks the aliases of the private data dir, but only when this launch
         * actually binds a host tree that carries them.
         *
         * `/data` is bound by FULL and BLACKLIST (they expose the whole disk), so
         * there every alias has to be covered. SDCARD / WHITELIST / SINGLE_DIR never
         * bind `/data`, leave the aliases absent from the image and need no masks -
         * emitting them would only produce "skip mask: absent in the image" noise.
         */
        private fun maskAppDataAliases() {
            val wholeDataBound = binds.values.any { op ->
                (op.dst == "/data" || op.dst == "/") && !Paths.isUnder(op.src, app.appDataDir)
            }
            if (!wholeDataBound) return
            for (alias in appDataAliases()) {
                if (alias == app.appDataDir) continue
                mask(alias)
                hidden += alias
            }
        }

        /**
         * $HOME, the harness workspace, /tmp, logs and the cache are always bound.
         *
         * They cannot be optional: `dsh` keeps its config, sessions and the node cache
         * there, the launcher starts it with `-w <WORK>`, and without a writable $HOME
         * the CLI exits before it binds the port. So [ScopeConfig.includeHome] does not
         * and cannot hide them - it only controls the *extra* read-only Termux homes
         * (see [termux]) and what the settings screen reports as visible. The mobile
         * settings row used to promise more than that; the wording now matches this.
         */
        private fun home() {
            bind(app.homeDir, GuestPaths.HOME, readOnly = false)
            bind(app.homeDir, GuestPaths.ROOT_HOME, readOnly = false)
            bind(app.workspaceDir, GuestPaths.WORK, readOnly = false)
            bind(app.tmpDir, GuestPaths.TMP, readOnly = false)
            // Re-installing the userland must not destroy sessions, keys or the node
            // cache, so both live under <filesDir> and are mounted into the image.
            bind(app.logsDir, GuestPaths.LOGS, readOnly = false)
            bind(app.nodeCacheDir, GuestPaths.CACHE, readOnly = false)
            visible += GuestPaths.HOME
            visible += GuestPaths.LOGS
            visible += GuestPaths.CACHE
            if (cfg.includeHome) {
                visible += GuestPaths.DSH
                visible += GuestPaths.WORK
                visible += GuestPaths.TMP
            }
        }

        /**
         * Android system partitions read-only, plus the pseudo filesystems every
         * runtime needs.
         *
         * A directory the mode already masked is skipped: a bind on the same
         * destination is emitted *after* the mask (masks come first at equal depth)
         * and would silently undo the denial - this is how a BLACKLIST entry for
         * `/system` used to be cancelled by the generic system binds.
         */
        private fun system() {
            for (dir in facts.systemDirs) {
                val p = Paths.canonicalOrNull(dir) ?: continue
                if (isMasked(p)) continue
                bind(p, p, readOnly = true)
                visible += p
            }
            // /sys stays a plain read-only bind. /dev is NOT bound from the host any more:
            // [MountPlan.rootScript] builds a private /dev (tmpfs + the few character
            // devices a userland needs + its own devpts and shm), so the guest cannot
            // see host block devices, the framebuffer or the host's pts. The writable
            // host /dev bind was the reason `/dev` was an escape hatch.
            bind("/sys", "/sys", readOnly = true)
            visible += "/sys"
            // The guest still sees a /dev - just not the host's one.
            visible += "/dev"

            if (rootMode || cfg.mode == ScopeMode.FULL) {
                if (!isMasked("/proc")) {
                    bind("/proc", "/proc", readOnly = true)
                    visible += "/proc"
                }
            } else {
                // No host procfs in non-root mode: /proc/self/root would resolve to
                // the real host root and defeat every binding. An empty directory is
                // enough for node (it only reads /proc for os.cpus()).
                mask("/proc")
                hidden += "/proc"
            }
        }

        /**
         * Root mode only: turn the informational [hidden] set into real tmpfs masks.
         *
         * Without this the private namespace still shows the whole host root through
         * `/proc/<pid>/root`, so "SDCARD means shared storage only" would be a claim
         * the kernel does not back. Paths that are already masked are skipped, and
         * the bind sources behind every new mask are stashed by [MountPlan].
         */
        private fun maskHiddenRoots() {
            for (path in hidden.toList()) {
                if (path.isEmpty() || path == "/") continue
                val p = Paths.canonicalOrNull(path) ?: continue
                // Already covered by a mask on an ancestor: a second tmpfs there
                // would be redundant (and the child re-binds are what matters).
                if (masks.any { Paths.isUnder(p, it) }) continue
                if (hides.any { Paths.isUnder(p, it) }) continue
                if (!isMaskable(p)) continue
                mask(p)
            }
        }

        /** "/" cannot be masked (it would also hide every bind source). */
        private fun isMaskable(path: String): Boolean = path != "/"

        /** True when a Mask/Hide already targets exactly [path]. */
        private fun isMasked(path: String): Boolean = path in masks || path in hides

        /**
         * Optional extra: a read-only view of Termux' home, so the agent can reuse
         * the packages and scripts that are already installed there.
         */
        private fun termux() {
            if (!cfg.includeHome) return
            // SINGLE_DIR promises that exactly one directory is visible.
            if (cfg.mode == ScopeMode.SINGLE_DIR) return
            for (candidate in facts.termuxHomes) {
                val p = Paths.canonicalOrNull(candidate) ?: continue
                if (!facts.exists(p)) continue
                bind(p, GuestPaths.TERMUX, readOnly = true)
                visible += GuestPaths.TERMUX
                return
            }
        }

        // --------------------------------------------------------------- modes

        /**
         * SDCARD: the shared storage only. Everything below /data (including
         * /data/local, /data/data and /data/adb) is simply never bound.
         */
        private fun sdcard() {
            val card = Paths.canonicalOrNull(facts.sdcardPath) ?: Paths.DEFAULT_SDCARD
            bind(card, card, readOnly = false)
            visible += card
            for (alias in facts.sdcardAliases) {
                // Literal targets: the alias path must exist in the guest, so it
                // cannot be canonicalised away into /storage/emulated/0.
                val p = runCatching { Paths.literal(alias) }.getOrNull() ?: continue
                if (p == "/" || p == card) continue
                bindTarget(card, p)
                visible += p
            }
            hidden += listOf(
                "/data",
                "/data/local",
                "/data/data",
                "/data/adb",
                "/data/app",
                "/data/system",
                "/data/misc",
            )
        }

        /**
         * FULL: everything the app (or root) can reach. A literal bind of "/" is
         * not expressible on top of `proot -r <userland>`, so the plan binds every
         * host top-level tree instead; [MountPlan] documents the mapping.
         */
        private fun full() {
            bind("/", "/", readOnly = false)
            // Pseudo filesystems first: they are the only bindings here that carry a
            // deliberate access mode, and [bind] keeps the first op per destination.
            // NOTE: no /dev bind. The private /dev from the mount script still exists,
            // but a literal "/" bind already exposes the host tree, so FULL is what it
            // says on the tin — that is the mode the user explicitly confirmed.
            bind("/proc", "/proc", readOnly = true)
            bind("/sys", "/sys", readOnly = true)
            for (root in facts.fullDeviceRoots) bind(root, root, readOnly = false)
            visible += "/"
            warnings += ScopeWarnings.FULL_DEVICE
        }

        /** WHITELIST: only the listed paths; their siblings are made literally invisible. */
        private fun whitelist() {
            val allowed = normalize(cfg.allowedPaths).filter { it != "/" }
            if (allowed.isEmpty()) warnings += ScopeWarnings.EMPTY_ALLOW_LIST

            for (path in allowed) {
                bind(path, path, readOnly = false)
                visible += path
                val parent = Paths.parentOf(path) ?: continue
                if (parent == "/") continue
                if (isSystemDir(parent)) continue
                if (isAppOwned(parent)) continue
                if (parent == GuestPaths.HOME) continue
                // Mask the parent; [build] re-binds the allowed paths inside it.
                hide(parent)
            }
            hidden += "/data"
        }

        /**
         * BLACKLIST: everything except the denied paths. Each denied path gets an
         * empty placeholder mounted over it.
         */
        private fun blacklist() {
            val denied = normalize(cfg.deniedPaths)
            val denyTargets = ArrayList<String>(denied.size)
            if (denied.isEmpty()) warnings += ScopeWarnings.EMPTY_DENY_LIST

            for (path in denied) {
                when {
                    path == "/" -> warnings += ScopeWarnings.deniedRootIgnored(path)
                    isInsideAppData(path) -> warnings += ScopeWarnings.deniedOwnData(path)
                    else -> {
                        // Denying an ancestor of the app data dir is allowed, but the
                        // harness directories have to be re-bound inside the mask.
                        if (Paths.isUnder(app.appDataDir, path) || Paths.isUnder(app.workRoot, path)) {
                            warnings += ScopeWarnings.deniedContainsAppData(path)
                        }
                        mask(path)
                        hidden += path
                        denyTargets += path
                    }
                }
            }

            // "/" cannot be bound literally; expand it into host trees, but never
            // re-bind a subtree the user explicitly denied.
            bind("/", "/", readOnly = false)
            for (root in facts.fullDeviceRoots) {
                if (denyTargets.any { Paths.isUnder(root, it) }) continue
                bind(root, root, readOnly = false)
            }
            if (denyTargets.none { Paths.isUnder("/proc", it) }) bind("/proc", "/proc", readOnly = true)
            if (denyTargets.none { Paths.isUnder("/sys", it) }) bind("/sys", "/sys", readOnly = true)
            // /dev is deliberately not bound: [MountPlan] builds a private one. A denied
            // /dev path is still honoured because the whole tree is not bound at all.
            visible += "/"
            warnings += ScopeWarnings.NEAR_FULL
        }

        /**
         * SINGLE_DIR: exactly one directory. Its parent is masked and the directory
         * is re-bound at its real path and at /work.
         */
        private fun singleDir() {
            val raw = cfg.allowedPaths.firstOrNull()
            if (raw == null) {
                usable = false
                warnings += ScopeWarnings.SINGLE_DIR_MISSING
                return
            }
            val path = Paths.canonicalOrNull(raw)
            if (path == null) {
                usable = false
                warnings += ScopeWarnings.SINGLE_DIR_BAD_PATH
                return
            }
            if (path == "/" || Paths.depth(path) < 2 || isSystemDir(path)) {
                usable = false
                warnings += ScopeWarnings.SINGLE_DIR_BAD_PATH
                return
            }
            bind(path, path, readOnly = false)
            bind(path, GuestPaths.WORK, readOnly = false)
            visible += path
            visible += GuestPaths.WORK

            val parent = Paths.parentOf(path) ?: return
            if (parent != "/") hide(parent)
        }

        // ------------------------------------------------------------- helpers

        private fun bind(src: String, dst: String, readOnly: Boolean) {
            val s = Paths.canonicalOrNull(src) ?: run {
                warn(ScopeWarnings.invalidPath(src))
                return
            }
            val d = Paths.canonicalOrNull(dst) ?: run {
                warn(ScopeWarnings.invalidPath(dst))
                return
            }
            if (binds.containsKey(d)) return
            binds[d] = MountOp.Bind(src = s, dst = d, readOnly = readOnly)
        }

        /** [bind] with a literal guest target, for the legacy sdcard alias paths. */
        private fun bindTarget(src: String, dst: String) {
            val s = Paths.canonicalOrNull(src) ?: run {
                warn(ScopeWarnings.invalidPath(src))
                return
            }
            val d = runCatching { Paths.literal(dst) }.getOrNull() ?: run {
                warn(ScopeWarnings.invalidPath(dst))
                return
            }
            if (binds.containsKey(d)) return
            binds[d] = MountOp.Bind(src = s, dst = d, readOnly = false)
        }

        private fun mask(path: String) {
            val p = Paths.canonicalOrNull(path) ?: run {
                warn(ScopeWarnings.invalidPath(path))
                return
            }
            masks += p
        }

        private fun hide(path: String) {
            val p = Paths.canonicalOrNull(path) ?: run {
                warn(ScopeWarnings.invalidPath(path))
                return
            }
            hides += p
        }

        private fun warn(message: String) {
            warnings += message
        }

        private fun normalize(raw: List<String>): List<String> =
            raw.mapNotNull { entry ->
                val canonical = Paths.canonicalOrNull(entry)
                if (canonical == null) warn(ScopeWarnings.invalidPath(entry))
                canonical
            }.distinct().sorted()

        private fun isSystemDir(path: String): Boolean =
            facts.systemDirs.any { Paths.canonicalOrNull(it) == path } ||
                facts.pseudoDirs.any { Paths.canonicalOrNull(it) == path }

        private fun isAppOwned(path: String): Boolean =
            Paths.isUnder(path, app.appDataDir) ||
                Paths.isUnder(app.appDataDir, path) ||
                Paths.isUnder(path, app.cacheDir)

        /** The app's own private data (already masked in every mode). */
        private fun isInsideAppData(path: String): Boolean =
            Paths.isUnder(path, app.appDataDir) || Paths.isUnder(path, app.cacheDir)

        private fun refused(): PolicyResult =
            PolicyResult(emptyList(), emptyList(), emptyList(), warnings.toList(), usable = false)

        /**
         * Final assembly: masks (shallow to deep), then binds (shallow to deep).
         * Masking a parent before binding a child is exactly the order both
         * renderers need, and the order is fully deterministic.
         */
        private fun build(): PolicyResult {
            val maskOps = ArrayList<MountOp>(masks.size + hides.size)
            for (m in masks.sortedWith(compareBy({ Paths.depth(it) }, { it }))) {
                maskOps += MountOp.Mask(m)
            }
            for (h in hides.sortedWith(compareBy({ Paths.depth(it) }, { it }))) {
                val kept = binds.values
                    .map { it.dst }
                    .filter { Paths.isStrictlyUnder(it, h) }
                    .sorted()
                val masked = maskedChildren(h, kept)
                maskOps += MountOp.Hide(h, masked)
                hidden += masked
            }
            val maskDsts = LinkedHashSet<String>(masks.size + hides.size)
            maskDsts += masks
            maskDsts += hides
            // A bind whose destination is masked would be emitted after the mask and
            // would cancel it in both renderers, so it is dropped here instead. Binds
            // that live *inside* a masked tree are kept on purpose: those are the
            // deliberate re-exposures (the work root, the whitelisted child), and the
            // mount script stashes their source before masking the parent.
            val bindOps = binds.values
                .filterNot { it.dst in maskDsts }
                .sortedWith(compareBy({ Paths.depth(it.dst) }, { it.dst }))

            return PolicyResult(
                ops = maskOps + bindOps,
                visibleRoots = visible.sorted(),
                hiddenRoots = hidden.filter { it.isNotEmpty() }.sorted(),
                warnings = warnings.toList(),
                usable = true,
            )
        }

        /**
         * Siblings of the kept children, as far as the policy can know them: the
         * real masking is an empty tmpfs, so this list only feeds the UI/report.
         */
        private fun maskedChildren(parent: String, kept: List<String>): List<String> {
            val candidates = LinkedHashSet<String>()
            facts.knownChildren[parent]?.forEach { candidates += Paths.join(parent, it) }
            // Any path this plan touches directly under the parent is known too.
            for (path in binds.values.map { it.dst } + masks) {
                if (Paths.isDirectChild(path, parent)) candidates += path
            }
            val keptSet = kept.toSet()
            return candidates
                .filter { it !in keptSet }
                .filter { candidate -> kept.none { Paths.isUnder(it, candidate) } }
                .sorted()
        }
    }
}