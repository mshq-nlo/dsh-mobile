package dev.mshq.harness.sandbox

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.StatFs
import android.util.Log
import dev.mshq.harness.ExecResult
import dev.mshq.harness.HarnessSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * First-run installation of the Linux userland the harness runs in.
 *
 * **Everything is inside the APK. The app never downloads anything, never calls
 * `apt-get` and never runs `npm install`.** The image is prepared offline by the
 * packaging step and shipped as assets:
 * ```
 * assets/bootstrap/manifest.json         format/arch/rootfs/proot digests
 * assets/bootstrap/rootfs.bin           Debian bookworm arm64, root = image root,
 *                                       with node, the dsh tree and pnpm inside
 * assets/bootstrap/proot-aarch64.bin    the host proot (Termux build) + libraries
 * ```
 * The file names and digests come from `manifest.json`; the names above are just the
 * current ones.
 *
 * Host layout after a successful install (`<filesDir>` = [AppPaths.filesDir]):
 * ```
 * <filesDir>/rootfs/            the userland == `chroot` root == `proot -r`; also holds the stamp
 * <filesDir>/rootfs.tmp         extraction target, renamed into place when complete
 * <filesDir>/rootfs.bak-<ts>    previous userland, one generation kept by reset()
 * <filesDir>/proot/bin/proot    host proot, next to its libraries
 * <filesDir>/proot/lib          bionic libraries of the host proot
 * <filesDir>/dsh-home/          $HOME inside the sandbox (survives reinstall)
 * <filesDir>/tmp, logs, cache   runtime scratch
 * ```
 * proot is intentionally **not** inside the userland: it is an Android (bionic)
 * executable that builds the chroot for a glibc userland, so it lives in
 * `<filesDir>/proot` and is started with `LD_LIBRARY_PATH=<filesDir>/proot/lib`
 * (see [Sandbox.buildEnv]).
 *
 * On the root path the app does not use proot at all: `su -c "exec unshare -m --
 * ... chroot <rootfs> ..."` runs the harness inside a real chroot (see [Sandbox]).
 * The verification probes below follow the same split - chroot when root is
 * available, proot otherwise - so "the install is ready" always means "the launcher
 * that will be used can start node in this image".
 *
 * The archive is unpacked by [TarReader] below, in-process, on top of
 * `GZIPInputStream`: Android has no `xz` and its toybox `tar` cannot be relied on
 * for symlinks, modes and pax long names, which a Node tree needs.
 *
 * The HTTP helpers this file used to have are gone on purpose - a failed install
 * is fixed by shipping a new APK, not by fetching a different payload at runtime.
 */
object Bootstrap {

    /** Progress phases reported to the service; both are shown to the user. */
    const val STEP_UNPACK = "распаковка"
    const val STEP_VERIFY = "проверка"

    // ------------------------------------------------------------ APK contract

    private const val ASSET_ROOT = "bootstrap"
    private const val ASSET_MANIFEST = "$ASSET_ROOT/manifest.json"

    /** Only version of [ASSET_MANIFEST] this build understands. */
    private const val MANIFEST_FORMAT = 1
    private const val SUPPORTED_ARCH = "arm64"

    // Paths inside the userland image, as promised by the packaging contract.
    private const val SHELL_REL = "bin/sh"
    private const val OS_RELEASE_REL = "etc/os-release"
    private const val NODE_REL = "usr/local/node/bin/node"
    private const val NODE_MODULES_REL = "usr/local/node/lib/node_modules"
    private const val DSH_PACKAGE_REL = "opt/dsh/node_modules/@deepseek-ai/dsh"
    private const val DSH_ENTRY_REL = "$DSH_PACKAGE_REL/lib/bin.js"

    /**
     * pnpm, the package manager behind `dsh plugin add` / `dsh plugin remove`.
     * The harness shells out to it in the profile directory; without it the
     * command dies with exit code 127 and the UI only says that pnpm is missing.
     * It is a Node program in the image, reached through a shim on the PATH.
     */
    private const val PNPM_PACKAGE_REL = "opt/pnpm/bin/pnpm.mjs"
    private const val PNPM_SHIM_REL = "usr/local/bin/pnpm"

    // ------------------------------------------------------------- bookkeeping

    private const val STAMP_NAME = ".bundle-stamp"
    private const val STAMP_HEADER = "harness-mobile-bundle"
    private const val STAMP_VERSION = 1
    private const val TEMP_ROOTFS_NAME = "rootfs.tmp"
    private const val PROOT_TEMP_NAME = "proot.tmp"
    private const val BACKUP_PREFIX = "rootfs.bak-"

    /**
     * Name of the staged copy of the compressed asset inside the extraction
     * directory: it is verified against the manifest there and deleted again before
     * the tree is swapped in, so it never becomes part of the image.
     */
    private const val STAGED_ASSET_NAME = "asset.part"

    /**
     * The unpacked image is ~700-800 MB and during the swap the old image, the
     * temporary copy and the staged asset exist side by side, so the check happens
     * before extraction and names the exact numbers.
     */
    private const val REQUIRED_FREE_BYTES = 1_200_000_000L

    /**
     * Used when the manifest has no `unpackedBytes` (older packer): the measured size
     * of the current image, so a stale manifest still gets a sane check instead of a
     * silent `compressed + 900 MB` guess.
     */
    private const val DEFAULT_UNPACKED_BYTES = 800_000_000L

    /** Besides the second copy of the image: the staged asset, logs, and estimation slack. */
    private const val SWAP_SLACK_BYTES = 200_000_000L

    private const val VERIFY_TIMEOUT_MS = 120_000L
    private const val PROBE_TIMEOUT_MS = 20_000L
    /** `rm -rf` of a ~800 MB tree owned by root; local, no network. */
    private const val WIPE_TIMEOUT_MS = 10 * 60_000L
    /** `chown`/`chmod` of the app dirs through `su`: local, no network, so short. */
    private const val REPAIR_TIMEOUT_MS = 15_000L
    private const val LOG_MAX_BYTES = 1_000_000L
    private const val READY_TTL_MS = 30_000L
    private const val COPY_BUFFER = 64 * 1024
    private const val GZIP_BUFFER = 64 * 1024
    private const val TAIL_MAX = 400

    /**
     * Appended to a failed guest probe so the user learns the actual requirement:
     * the tested Android 16 kernels cannot run guest binaries through proot, but a
     * plain `chroot` works, so root is the fix (not a different archive).
     */
    private const val NEEDS_ROOT_HINT =
        "Если на устройстве есть KernelSU/Magisk, включите «Root» в области видимости: " +
            "на некоторых ядрах Android 16 proot не может выполнять программы внутри " +
            "окружения, а chroot — может."

    private const val DEFAULT_SETTINGS_SEED = """# Harness Mobile - seed written by Bootstrap.ensure().
# Provider content is managed by the app; this file only marks the active profile.
profile: web
"""

    private val DEFAULT_PROOT_BINDS = listOf("/dev", "/proc", "/sys")

    private val installMutex = Mutex()
    private val logLock = Any()

    @Volatile
    private var readyCache: Cached? = null

    private data class Cached(val filesDir: String, val at: Long, val ready: Boolean)

    /**
     * One entry of the manifest: file name, size and sha256 of the asset, plus the
     * uncompressed size for the rootfs (`unpackedBytes`).
     *
     * [unpackedBytes] is what the archive weights *after* extraction and is the only
     * honest input for the free-space check: the compressed size says nothing about
     * how much the installed image occupies. It is `null` for an older manifest.
     */
    private data class Asset(
        val file: String,
        val bytes: Long,
        val sha256: String,
        val unpackedBytes: Long? = null,
    )

    /** Parsed `assets/bootstrap/manifest.json`. */
    private data class Bundle(
        val rootfs: Asset,
        val proot: Asset,
        val nodeVersion: String?,
        val dshVersion: String?,
    )

    // -------------------------------------------------------------- public API

    /**
     * Cheap readiness check: the installed image matches the manifest and the host
     * proot answers. No network, no extraction.
     *
     * Called by the service right before [ensure] and by the settings screen, so the
     * result is cached for [READY_TTL_MS].
     */
    fun isReady(ctx: Context): Boolean {
        val app = appPaths(ctx)
        val now = System.currentTimeMillis()
        val cached = readyCache
        if (cached != null && cached.filesDir == app.filesDir && now - cached.at < READY_TTL_MS) {
            return cached.ready
        }
        val ready = runCatching { isInstalled(app, bundle(ctx)) && userlandRuns(app) }.getOrDefault(false)
        readyCache = Cached(app.filesDir, now, ready)
        return ready
    }

    /**
     * Installs the bundled image when it is missing or stale, then returns the
     * launch spec. Safe to call repeatedly and concurrently.
     *
     * Progress: [STEP_UNPACK] covers 0.00..0.95 (the host proot is 0..0.05, the
     * userland is 0.05..0.95, both driven by the asset bytes actually read), and
     * [STEP_VERIFY] covers 0.95..1.00.
     */
    suspend fun ensure(ctx: Context, onProgress: (step: String, p: Float) -> Unit): HarnessSpec =
        installMutex.withLock {
            val app = appPaths(ctx)
            // Must run before anything else touches `files/`: if the guest (root)
            // left a directory owned by root, the app cannot even enter its own data
            // dir, and every later step dies with EACCES instead of a real error.
            repairAppDirs(ctx, app)
            layout(app)
            val bundle = bundle(ctx)
            if (isInstalled(app, bundle) && userlandRuns(app)) {
                onProgress(STEP_VERIFY, 1f)
                readyCache = Cached(app.filesDir, System.currentTimeMillis(), true)
                return@withLock spec(ctx)
            }

            log(app, "bootstrap start: ${bundle.rootfs.file} ${bundle.rootfs.bytes} bytes, " +
                "proot ${bundle.proot.bytes} bytes, node=${bundle.nodeVersion}, dsh=${bundle.dshVersion}")
            requireFreeSpace(app, bundle)

            val job = currentCoroutineContext()[Job]
            val isCancelled = { job != null && !job.isActive }
            withContext(Dispatchers.IO) {
                onProgress(STEP_UNPACK, 0f)
                install(ctx, app, bundle, isCancelled) { fraction ->
                    onProgress(STEP_UNPACK, (fraction * 0.95f).coerceIn(0f, 0.95f))
                }
                onProgress(STEP_VERIFY, 0.95f)
                // [install] already proved the new tree runs before swapping it in.
                postInstall(ctx, app)
                onProgress(STEP_VERIFY, 1f)
            }
            readyCache = Cached(app.filesDir, System.currentTimeMillis(), true)
            spec(ctx)
        }

    /**
     * Removes the installed userland and the host proot, so the next [ensure]
     * installs everything again from the APK. `dsh-home` (the user's sessions and
     * settings) is deliberately kept.
     *
     * The previous image is renamed to `rootfs.bak-<epoch>` first; only the newest
     * backup survives.
     *
     * Refuses while the harness answers on its port (see the body): the caller has to
     * stop it first, because the rename pulls the image out from under the guest.
     */
    suspend fun reset(ctx: Context) = installMutex.withLock {
        val app = appPaths(ctx)
        // Precondition: the harness must not be running. Renaming the image away from
        // under `dsh web` leaves the guest writing into the backup while its own node
        // binary disappears, and the *next* launch then fails with something unrelated.
        // The port is the only honest signal available without root: the guest runs as
        // root in its own namespace, so its /proc entries are unreadable for the app.
        val current = spec(ctx)
        if (!Sandbox.portFree(current)) {
            throw IOException(
                "Харнесс ещё запущен (порт ${current.port} занят). Остановите его и повторите: " +
                    "переустановка на ходу ломает и работающий процесс, и новое окружение.",
            )
        }
        readyCache = null
        val filesDir = File(app.filesDir)
        val rootfs = File(app.rootfsDir)
        if (rootfs.exists()) {
            var destination = File(filesDir, BACKUP_PREFIX + timestamp())
            var attempt = 1
            while (destination.exists()) {
                destination = File(filesDir, BACKUP_PREFIX + timestamp() + "-" + attempt)
                attempt++
            }
            log(app, "reset: ${rootfs.absolutePath} -> ${destination.absolutePath}")
            if (!rootfs.renameTo(destination)) {
                throw IOException(
                    "Не удалось переместить ${rootfs.absolutePath} в ${destination.absolutePath}. " +
                        "Остановите харнесс и повторите.",
                )
            }
        }
        wipe(File(app.prootDir))
        File(filesDir, TEMP_ROOTFS_NAME).takeIf { it.exists() }?.let { wipe(it) }
        pruneOldBackups(filesDir, keep = 1)
        log(app, "reset: done")
    }

    /**
     * The launch spec, derived from the paths on disk. Performs no downloads and
     * starts no processes, so it is safe to call from the UI thread.
     */
    fun spec(ctx: Context): HarnessSpec {
        val app = appPaths(ctx)
        return HarnessSpec(
            host = "127.0.0.1",
            port = Sandbox.DEFAULT_PORT,
            rootfsDir = app.rootfsDir,
            homeDir = app.homeDir,
            nodeBin = File(app.rootfsDir, NODE_REL).absolutePath,
            dshEntry = resolveEntry(app),
            prootBin = prootBinary(app),
            prootLibPath = prootLibPath(app),
        )
    }

    /** UI label for a phase id (Russian, because the service shows it directly). */
    fun stepLabel(step: String): String = when (step) {
        STEP_UNPACK -> "Распаковка системного окружения"
        STEP_VERIFY -> "Проверка установки"
        else -> step
    }

    // ----------------------------------------------------------------- install

    /**
     * Installs both archives. The host proot goes first (it is tiny and the image
     * verification needs it), then the userland is unpacked into `<filesDir>/rootfs.tmp`
     * and renamed into place in one step, so the device never sees a half-written
     * userland.
     */
    private fun install(
        ctx: Context,
        app: AppPaths,
        bundle: Bundle,
        isCancelled: () -> Boolean,
        onFraction: (Float) -> Unit,
    ) {
        val temp = File(app.filesDir, TEMP_ROOTFS_NAME)
        if (temp.exists()) wipe(temp)
        if (!temp.mkdirs() && !temp.isDirectory) {
            throw IOException("Не удалось создать ${temp.absolutePath}.")
        }
        try {
            installProot(ctx, app, bundle.proot, isCancelled) { fraction ->
                onFraction(fraction * 0.05f)
            }
            unpackArchive(ctx, bundle.rootfs, temp, isCancelled) { fraction ->
                onFraction(0.05f + fraction * 0.90f)
            }
            prepareImage(app, temp)
            writeStamp(app, temp, bundle)
            // Prove that the *new* tree runs before it replaces the working one: an update
            // that cannot start node must never destroy the userland that was fine until
            // now. Nothing outside `rootfs.tmp` is touched while this probe runs, so a
            // failure here leaves the current environment exactly as it was.
            verify(app, bundle, temp)
            swapIn(app, temp)
        } finally {
            // Any failure (IO, a bad archive, a cancelled job, an unexpected runtime
            // error) leaves `rootfs.tmp` behind otherwise: a ~800 MB orphan the next
            // attempt would have to wipe anyway. After a successful [swapIn] the temp
            // directory has been renamed away and does not exist.
            if (temp.exists()) wipe(temp)
        }
    }

    /** Replaces `<filesDir>/rootfs` with [temp] atomically per directory rename. */
    private fun swapIn(app: AppPaths, temp: File) {
        val filesDir = File(app.filesDir)
        val rootfs = File(app.rootfsDir)
        val backup = File(filesDir, BACKUP_PREFIX + timestamp())
        if (rootfs.exists()) {
            log(app, "install: ${rootfs.absolutePath} -> ${backup.absolutePath}")
            if (!rootfs.renameTo(backup)) {
                throw IOException("Не удалось отодвинуть текущее окружение (${rootfs.absolutePath}).")
            }
        }
        if (!temp.renameTo(rootfs)) {
            // Put the backup back: without this the app is left with no userland at all,
            // so the next launch would have to unpack 800 MB again (and any bug in the
            // new tree would look like "the app deleted my environment").
            if (backup.exists() && !backup.renameTo(rootfs)) {
                log(app, "install: rollback failed, the previous image stays at ${backup.absolutePath}")
                throw IOException(
                    "Не удалось переименовать ${temp.absolutePath} в ${rootfs.absolutePath}, " +
                        "и предыдущее окружение осталось в ${backup.absolutePath}. " +
                        "Проверьте свободное место и повторите.",
                )
            }
            throw IOException(
                "Не удалось переименовать ${temp.absolutePath} в ${rootfs.absolutePath}. " +
                    "Предыдущее окружение восстановлено, проверьте свободное место и повторите.",
            )
        }
        // Keep the previous generation: the probe in [install] only proves that node
        // starts, so a launch failure later still has a way back. One backup is enough.
        pruneOldBackups(filesDir, keep = 1)
        log(app, "install: image ready at ${rootfs.absolutePath}")
    }

    /**
     * Unpacks `proot-aarch64.tar.gz` into `<filesDir>/proot`, keeping the archive
     * layout the packaging step produces:
     * ```
     * <filesDir>/proot/bin/proot              host proot, 0755
     * <filesDir>/proot/lib/libtalloc.so.2     bionic dependencies
     * <filesDir>/proot/lib/libandroid-shmem.so
     * ```
     * proot is a Termux (bionic) build and is started by the Android linker as an
     * ordinary app-private process, so it lives outside the userland; the runtime
     * environment puts `<filesDir>/proot/lib` on `LD_LIBRARY_PATH` and points
     * `PROOT_TMP_DIR` at `<filesDir>/tmp` (see [Sandbox.buildEnv] and [hostExec]).
     */
    private fun installProot(
        ctx: Context,
        app: AppPaths,
        asset: Asset,
        isCancelled: () -> Boolean,
        onFraction: (Float) -> Unit,
    ) {
        val staging = File(app.filesDir, PROOT_TEMP_NAME)
        if (staging.exists()) wipe(staging)
        if (!staging.mkdirs() && !staging.isDirectory) {
            throw IOException("Не удалось создать ${staging.absolutePath}.")
        }
        try {
            unpackArchive(ctx, asset, staging, isCancelled, onFraction)
            requireProotLayout(asset, staging)
            swapInProot(app, staging)
        } finally {
            if (staging.exists()) wipe(staging)
        }
        ensureExecutable(File(app.prootBin))
        chmod(File(app.prootBin).parentFile!!, "0755")
        chmod(File(app.prootLibDir), "0755")
        for (file in File(app.prootLibDir).listFiles().orEmpty()) {
            runCatching { file.setReadable(true, false) }
        }
        log(
            app,
            "install: proot at ${app.prootBin} (${File(app.prootBin).length()} bytes, " +
                "libs=${File(app.prootLibDir).list()?.joinToString()})",
        )
    }

    /** The archive ships exactly `bin/proot` and the `.so` files under `lib`. */
    private fun requireProotLayout(asset: Asset, staging: File) {
        val binary = File(staging, "bin/proot")
        if (!binary.isFile) {
            throw IOException(
                "В ${asset.file} нет bin/proot. Ожидался архив с ./bin/proot и ./lib/*.so.",
            )
        }
        val libraries = File(staging, "lib").listFiles()
            ?.filter { it.isFile && it.name.contains(".so") }
            .orEmpty()
        if (libraries.isEmpty()) {
            throw IOException(
                "В ${asset.file} нет библиотек lib/*.so (libtalloc, libandroid-shmem). " +
                    "Без них proot не запустится на Android.",
            )
        }
    }

    /** Replaces `<filesDir>/proot` with the freshly unpacked tree in one rename. */
    private fun swapInProot(app: AppPaths, staging: File) {
        val target = File(app.prootDir)
        val previous = File(app.filesDir, "$PROOT_TEMP_NAME.old")
        if (previous.exists()) wipe(previous)
        if (target.exists() && !target.renameTo(previous)) {
            throw IOException("Не удалось отодвинуть предыдущий proot (${target.absolutePath}).")
        }
        if (!staging.renameTo(target)) {
            // Put the previous proot back: a broken host proot would make the whole
            // environment unlaunchable.
            if (previous.exists()) previous.renameTo(target)
            throw IOException(
                "Не удалось переименовать ${staging.absolutePath} в ${target.absolutePath}.",
            )
        }
        if (previous.exists()) wipe(previous)
        log(app, "install: proot tree ready at ${target.absolutePath}")
    }

    /** Checks the unpacked image before it is swapped in, then fixes permissions. */
    private fun prepareImage(app: AppPaths, root: File) {
        val missing = requiredFiles(root).filter { !it.value }.keys
        if (missing.isNotEmpty()) {
            throw IOException(
                "В образе нет обязательных файлов: ${missing.joinToString()}. " +
                    "Пересоберите rootfs.tar.gz по контракту бандла.",
            )
        }
        for (relative in listOf(SHELL_REL, NODE_REL, DSH_ENTRY_REL)) {
            chmod(File(root, relative), "0755")
        }
        File(root, "tmp").takeIf { it.isDirectory }?.let { chmod(it, "0777") }
        File(root, "home/harness").takeIf { it.isDirectory }?.let { chmod(it, "0755") }
    }

    /**
     * Fixups that are cheap and idempotent, applied to the installed image: guest
     * `PATH` shims, the reproduction script, DNS and the home skeleton.
     */
    private fun postInstall(ctx: Context, app: AppPaths) {
        writeGuestShims(app)
        writeResolver(ctx, app)
        seedHome(app)
        // proot keeps its temporary files here and refuses to start without a
        // writable directory (see [hostExec] and [Sandbox.buildEnv]).
        File(app.tmpDir).takeIf { it.isDirectory }?.let { chmod(it, "0777") }
    }

    /**
     * `/usr/local/bin/{node,dsh,pnpm}` inside the image: the image keeps Node in
     * `usr/local/node`, the CLI in `opt/dsh` and pnpm in `opt/pnpm`, while the
     * guest `PATH` and the agent's shell commands expect them on the `PATH`.
     * Existing real binaries are left alone, and a shim is only written for a
     * target that exists in the image (the shipped image has no npm tree, so no
     * `npm`/`npx` shims are invented; it does ship pnpm, which is what
     * `dsh plugin add` runs).
     */
    private fun writeGuestShims(app: AppPaths) {
        val bin = File(app.rootfsDir, "usr/local/bin")
        bin.mkdirs()
        val node = "/$NODE_REL"
        shim(app, bin, "node", "exec $node \"\$@\"\n")
        if (File(app.rootfsDir, DSH_ENTRY_REL).isFile) {
            shim(app, bin, "dsh", "exec $node /$DSH_ENTRY_REL \"\$@\"\n")
        }
        if (File(app.rootfsDir, PNPM_PACKAGE_REL).isFile) {
            // The build script already writes this shim into the image; writing it
            // here as well keeps plugin installs working for an image that is
            // updated in place by an older APK, and repairs a shim deleted by hand.
            shim(app, bin, "pnpm", "exec $node /$PNPM_PACKAGE_REL \"\$@\"\n")
        } else {
            log(app, "postInstall: no $PNPM_PACKAGE_REL in the image; plugin installs will fail")
        }
        val npmCli = File(app.rootfsDir, "$NODE_MODULES_REL/npm/bin/npm-cli.js")
        if (npmCli.isFile) {
            shim(app, bin, "npm", "exec $node /$NODE_MODULES_REL/npm/bin/npm-cli.js \"\$@\"\n")
            shim(app, bin, "npx", "exec $node /$NODE_MODULES_REL/npm/bin/npx-cli.js \"\$@\"\n")
        }
    }

    private fun shim(app: AppPaths, bin: File, name: String, body: String) {
        val file = File(bin, name)
        if (file.isFile && file.length() > 0) {
            ensureExecutable(file)
            return
        }
        log(app, "postInstall: writing guest shim usr/local/bin/$name")
        writeText(file, "#!/bin/sh\n# Harness Mobile - generated by Bootstrap.kt\n$body")
        ensureExecutable(file)
    }

    /** DNS for the guest: the image ships a placeholder, the device knows better. */
    private fun writeResolver(ctx: Context, app: AppPaths) {
        val file = File(app.rootfsDir, "etc/resolv.conf")
        // An image may ship `/etc/resolv.conf` as a symlink (systemd-resolved style).
        // Writing through it could resolve outside `<rootfs>` on the host, so the link
        // is replaced with a plain file that the guest reads directly.
        if (runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)) {
            log(app, "postInstall: replacing the resolv.conf symlink with a file")
            file.delete()
        }
        val existing = runCatching { file.readText() }.getOrDefault("")
        if (existing.lineSequence().any { it.trim().startsWith("nameserver ") }) return
        val body = buildString {
            append("# Harness Mobile - generated by Bootstrap.kt\n")
            for (server in dnsServers(ctx)) append("nameserver ").append(server).append('\n')
            append("options timeout:2 attempts:2\n")
        }
        writeText(file, body)
    }

    private fun dnsServers(ctx: Context): List<String> {
        val current = runCatching {
            val manager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val link = manager.activeNetwork?.let { manager.getLinkProperties(it) }
            link?.dnsServers?.mapNotNull { it.hostAddress }?.filter { it.isNotBlank() }.orEmpty()
        }.getOrDefault(emptyList())
        return current.ifEmpty { listOf("8.8.8.8", "1.1.1.1", "9.9.9.9") }
    }

    private fun seedHome(app: AppPaths) {
        for (dir in listOf(
            app.homeDir,
            app.dshDir,
            File(app.homeDir, ".config").absolutePath,
            File(app.homeDir, ".local/share").absolutePath,
            app.workspaceDir,
            app.tmpDir,
            app.logsDir,
        )) {
            runCatching { File(dir).mkdirs() }
        }
        val seed = File(app.dshDir, "settings.yaml")
        if (!seed.isFile) writeText(seed, DEFAULT_SETTINGS_SEED)
    }

    /**
     * Proves that the userland can actually run the harness through **the launcher the
     * app is going to use**:
     *
     *  - with root: a real `chroot` inside `unshare -m` starts `/bin/sh` and `node`.
     *    This is the only path that works on the tested Android 16 kernels, where the
     *    Termux proot build cannot `execve` a guest binary at all;
     *  - without root: the proot fallback must print `proot --version` and run node,
     *    otherwise the error says plainly that this device needs root.
     *
     * A silent failure is not acceptable: the service has to report `Failed`, not hang.
     *
     * [rootDir] is the tree that gets probed: the freshly unpacked `rootfs.tmp` during an
     * update (so a broken bundle never replaces the working userland) or the installed
     * `rootfs` when the app checks what is already on disk.
     */
    private fun verify(app: AppPaths, bundle: Bundle, rootDir: File = File(app.rootfsDir)) {
        if (!File(rootDir, DSH_ENTRY_REL).isFile) {
            throw IOException("В образе нет $DSH_ENTRY_REL - CLI харнесса не установлен.")
        }

        val su = RootShell.suBinary()
        if (su != null) {
            log(app, "verify: root available ($su), probing through chroot")
            val shell = runInChroot(
                app = app,
                command = listOf("/bin/sh", "-c", "echo chroot-ok"),
                timeoutMs = PROBE_TIMEOUT_MS,
                rootDir = rootDir,
            )
            if (!shell.ok || !shell.stdout.contains("chroot-ok")) {
                throw IOException(
                    "chroot не запускает Debian-окружение (код ${shell.code}): " +
                        shell.combined().trim().takeLast(TAIL_MAX) +
                        ". Root есть, поэтому проверьте `unshare -m` и `chroot` на устройстве.",
                )
            }
            val probe = runInChroot(
                app = app,
                command = listOf("/$NODE_REL", "--version"),
                timeoutMs = VERIFY_TIMEOUT_MS,
                rootDir = rootDir,
            )
            val reported = probe.stdout.trim()
            if (!probe.ok || !reported.startsWith("v")) {
                throw IOException(
                    "Node.js не запускается внутри chroot (код ${probe.code}). " +
                        "Ответ: ${probe.combined().trim().takeLast(TAIL_MAX)}. " +
                        "Сбросьте окружение в настройках и повторите установку.",
                )
            }
            log(app, "verify: chroot ok, node $reported")
            if (!bundle.nodeVersion.isNullOrBlank() && !reported.contains(bundle.nodeVersion)) {
                log(app, "verify: node version differs from the manifest, continuing")
            }
            return
        }

        // No root: only the proot fallback is left, and it must actually work.
        val proot = prootVersion(app)
        val prootOutput = proot.combined().trim()
        if (!proot.ok) {
            throw IOException(
                "proot не запускается (${app.prootBin}, код ${proot.code}): " +
                    prootOutput.takeLast(TAIL_MAX) +
                    ". Проверьте, что proot-aarch64 собран под arm64 и что " +
                    "библиотеки лежат в ${app.prootLibDir}.",
            )
        }
        if (!prootOutput.contains("proot", ignoreCase = true)) {
            throw IOException(
                "proot --version вернул неожиданный вывод: ${prootOutput.takeLast(TAIL_MAX)}",
            )
        }
        if (!Regex("5\\.1\\.\\d+").containsMatchIn(prootOutput)) {
            throw IOException(
                "proot вернул неожиданную версию, ожидалась 5.1.x: " +
                    prootOutput.takeLast(TAIL_MAX),
            )
        }
        val probe = runInProot(
            app = app,
            command = listOf("/bin/sh", "-c", "/$NODE_REL --version"),
            timeoutMs = VERIFY_TIMEOUT_MS,
            rootDir = rootDir,
        )
        val reported = probe.stdout.trim()
        if (!probe.ok || !reported.startsWith("v")) {
            throw IOException(
                "Node.js не запускается внутри окружения (код ${probe.code}). " +
                    "Ответ: ${probe.combined().trim().takeLast(TAIL_MAX)}. " +
                    NEEDS_ROOT_HINT,
            )
        }
        log(app, "verify: ${prootOutput.lineSequence().firstOrNull()}, node $reported")
        if (!bundle.nodeVersion.isNullOrBlank() && !reported.contains(bundle.nodeVersion)) {
            log(app, "verify: node version differs from the manifest, continuing")
        }
    }

    /** Resolves the CLI entry: the contract path first, then package.json `bin`. */
    private fun resolveEntry(app: AppPaths): String {
        val contract = File(app.rootfsDir, DSH_ENTRY_REL)
        if (contract.isFile) return contract.absolutePath
        val packageDir = File(app.rootfsDir, DSH_PACKAGE_REL)
        runCatching {
            val json = JSONObject(File(packageDir, "package.json").readText())
            val relative = when (val bin = json.opt("bin")) {
                is String -> bin
                is JSONObject -> bin.optString("dsh").ifBlank { null }
                else -> null
            }
            if (!relative.isNullOrBlank()) {
                val candidate = File(packageDir, relative)
                if (candidate.isFile) return candidate.absolutePath
            }
        }
        return contract.absolutePath
    }

    // ------------------------------------------------------------- extraction

    /**
     * Copies `assets/bootstrap/<asset.file>` into [destination] as a staged file,
     * verifies it against the manifest, and only then unpacks it through
     * `GZIPInputStream` into the in-process [TarReader].
     *
     * The order matters: hashing *while* extracting meant a truncated or mismatched
     * asset had already written a partial tree into the destination, and the check
     * could only report a mess that was already there. Staging costs one extra copy of
     * the compressed asset inside the extraction directory (the directory is wiped on
     * every attempt, and [requireFreeSpace] budgets for it) and keeps both the
     * destination and the installed image untouched when the check fails.
     *
     * Progress is reported across both halves of the work: `0.00..0.50` for the copy
     * (the asset bytes actually read) and `0.50..1.00` for the decompression of the
     * staged file.
     */
    private fun unpackArchive(
        ctx: Context,
        asset: Asset,
        destination: File,
        isCancelled: () -> Boolean,
        onFraction: (Float) -> Unit,
    ) {
        destination.mkdirs()
        val staged = File(destination, STAGED_ASSET_NAME)
        try {
            // The stream is read twice (stage, then unpack), so the bar is split: the copy
            // is the first half, the extraction the second. Without that the UI would sit
            // at the end of the copy for the whole extraction.
            stageAsset(ctx, asset, staged, isCancelled) { share -> onFraction(share * 0.5f) }
            FileInputStream(staged).use { file ->
                val total = staged.length()
                CountingInput(file, total, 0.5f, 1f, onFraction).use { counting ->
                    GZIPInputStream(counting, GZIP_BUFFER).use { gzip ->
                        val entries = TarReader.extract(gzip, destination, isCancelled) { notice ->
                            // The reader stays free of the Android framework (that is what
                            // makes it unit-testable), so it reports here instead.
                            log(appPaths(ctx), notice)
                        }
                        log(
                            appPaths(ctx),
                            "unpack: ${asset.file} -> ${destination.absolutePath} ($entries entries)",
                        )
                    }
                }
            }
        } finally {
            // Never leave the compressed asset behind: it would be renamed into place
            // with the tree (and counted as userland content).
            if (staged.exists() && !staged.delete()) {
                log(appPaths(ctx), "unpack: не удалось удалить ${staged.absolutePath}")
            }
        }
    }

    /** Size- and digest-checked copy of one APK asset; nothing else is written. */
    private fun stageAsset(
        ctx: Context,
        asset: Asset,
        staged: File,
        isCancelled: () -> Boolean,
        onFraction: (Float) -> Unit,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(COPY_BUFFER)
        var copied = 0L
        ctx.assets.open("$ASSET_ROOT/${asset.file}").use { raw ->
            FileOutputStream(staged).use { output ->
                while (true) {
                    if (isCancelled()) throw CancellationException("Распаковка отменена.")
                    val read = raw.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    copied += read
                    onFraction(fraction(copied, asset.bytes))
                }
            }
        }
        checkAssetIntegrity(asset, copied, digest)
    }

    /** Byte-counting wrapper that maps the read share of `[from]..[to]` onto progress. */
    private class CountingInput(
        private val delegate: InputStream,
        private val total: Long,
        private val from: Float,
        private val to: Float,
        private val onFraction: (Float) -> Unit,
    ) : InputStream() {

        private var done = 0L

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) {
                done++
                report()
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = delegate.read(buffer, offset, length)
            if (read > 0) {
                done += read
                report()
            }
            return read
        }

        override fun close() = delegate.close()

        private fun report() {
            val share = if (total <= 0L) 1f else fraction(done, total)
            onFraction(from + (to - from) * share)
        }
    }

    /** Truncated APK asset or a manifest mismatch: refuse instead of half-installing. */
    private fun checkAssetIntegrity(asset: Asset, copied: Long, digest: MessageDigest) {
        if (copied != asset.bytes) {
            throw IOException(
                "Размер ${asset.file} не совпал с манифестом: в APK $copied байт, " +
                    "в манифесте ${asset.bytes}. Пересоберите приложение.",
            )
        }
        val actual = hex(digest.digest())
        if (!actual.equals(asset.sha256, ignoreCase = true)) {
            throw IOException(
                "sha256 ${asset.file} не совпал с манифестом: в APK $actual, " +
                    "в манифесте ${asset.sha256}. Пересоберите приложение.",
            )
        }
    }

    private fun fraction(done: Long, total: Long): Float {
        if (total <= 0L) return 0f
        return (done.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    // --------------------------------------------------------------- tar

    /**
     * Minimal but complete ustar reader for the app's own archives.
     *
     * Supported entry kinds: regular files, directories, symlinks, hardlinks, pax
     * extended headers ('x' and global 'g') and GNU long names ('L'/'K'). The Node
     * tree needs all of them: long paths, utf-8 names and thousands of symlinks.
     * Paths are validated against tar-slip (no `..`, no absolute names, no walking
     * through a symlink that was created earlier in the same archive).
     *
     * `internal` rather than `private` so that the unit tests can drive it without
     * an Android device: nothing here touches the framework. That is also why the
     * reader takes [extract]'s `onNotice` callback instead of calling `android.util.Log`
     * itself - the production caller ([unpackArchive]) passes the log there, and a test
     * can observe the same messages.
     */
    internal object TarReader {

        private const val BLOCK = 512

        /**
         * Unpacks [input] into [destination] and returns the number of entries created.
         *
         * @param onNotice warnings that are worth a log line but must not fail the install.
         */
        fun extract(
            input: InputStream,
            destination: File,
            isCancelled: () -> Boolean,
            onNotice: (String) -> Unit = {},
        ): Int {
            destination.mkdirs()
            val header = ByteArray(BLOCK)
            val symlinks = HashSet<String>()
            val directoryModes = ArrayList<Pair<File, Int>>()
            var longName: String? = null
            var longLink: String? = null
            var pax: LinkedHashMap<String, String>? = null
            var globalPax = LinkedHashMap<String, String>()
            var entries = 0
            var hardlinkCopies = 0

            while (true) {
                if (isCancelled()) throw CancellationException("Распаковка отменена.")
                if (!readBlock(input, header)) break
                if (header.all { it == 0.toByte() }) break

                val storedChecksum = octal(header, 148, 8)
                // A missing checksum is not "skip the check": a header that cannot be
                // parsed cannot be trusted to describe the entry that follows it.
                if (storedChecksum == null) {
                    throw IOException("tar: заголовок записи без контрольной суммы, архив повреждён.")
                }
                if (storedChecksum != headerChecksum(header)) {
                    throw IOException("tar: повреждён заголовок записи (контрольная сумма не совпала).")
                }
                val type = if (header[156].toInt() == 0) '0' else header[156].toInt().toChar()
                val size = octal(header, 124, 12) ?: 0L
                val mode = (octal(header, 100, 8) ?: 0L).toInt()
                val headerName = text(header, 0, 100)
                val magic = text(header, 257, 6)
                val prefix = if (magic.startsWith("ustar")) text(header, 345, 155) else ""
                val headerLink = text(header, 157, 100)

                when (type) {
                    'L' -> {
                        longName = readBody(input, size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                        continue
                    }
                    'K' -> {
                        longLink = readBody(input, size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                        continue
                    }
                    'x' -> {
                        pax = parsePax(readBody(input, size))
                        continue
                    }
                    'g' -> {
                        globalPax = LinkedHashMap(parsePax(readBody(input, size)))
                        continue
                    }
                    '0', '7', '1', '2', '5' -> Unit
                    '3', '4', '6' -> throw IOException(
                        "tar: в архиве есть узел устройства/FIFO ('${headerName.trimEnd('\u0000')}'). " +
                            "Такие записи не создаются: соберите архив без /dev.",
                    )
                    else -> {
                        if (size > 0L) {
                            throw IOException(
                                "tar: неподдерживаемый тип записи '$type' у " +
                                    "'${headerName.trimEnd('\u0000')}' ($size байт). " +
                                    "Пересоберите архив обычным tar (ustar/pax).",
                            )
                        }
                        continue
                    }
                }

                val attributes = LinkedHashMap<String, String>(globalPax)
                pax?.let { attributes.putAll(it) }
                pax = null
                var name = longName ?: attributes["path"] ?: if (prefix.isEmpty()) headerName else "$prefix/$headerName"
                longName = null
                var link = longLink ?: attributes["linkpath"] ?: headerLink
                longLink = null
                val entrySize = attributes["size"]?.toLongOrNull() ?: size
                val entryType = attributes["typeflag"]?.firstOrNull() ?: if (type == '0' && name.endsWith("/")) '5' else type

                val target = resolve(destination, name, symlinks)
                val regularFile = entryType == '0' || entryType == '7'
                var payloadConsumed = false
                if (target != null) {
                    entries++
                    when (entryType) {
                        '5' -> {
                            // A directory entry must not land on a symlink this archive
                            // created: `mkdirs()` fails on the existing link while
                            // `isDirectory` follows it, so the entry would look fine and
                            // the directory mode (applied below) would be set on the link
                            // target - outside the destination.
                            rejectSymlinkTarget(
                                target, destination, symlinks,
                                "tar: каталог '$name' накладывается на ранее созданный симлинк",
                            )
                            if (!target.mkdirs() && !target.isDirectory) {
                                throw IOException("tar: не удалось создать каталог ${target.absolutePath}.")
                            }
                            directoryModes += target to mode
                        }
                        '2' -> {
                            createSymlink(target, link, symlinks, destination, name)
                        }
                        '1' -> {
                            if (!createHardlink(target, link, destination, name, symlinks, mode)) {
                                hardlinkCopies++
                            }
                        }
                        else -> {
                            writeFile(input, target, entrySize, isCancelled)
                            payloadConsumed = true
                            applyMode(target, mode)
                        }
                    }
                }
                // Keep the stream block-aligned even when an entry was skipped above.
                when {
                    payloadConsumed -> skipPadding(input, entrySize)
                    entrySize > 0L -> skipData(input, entrySize)
                }
            }

            // Directory modes are applied last: a read-only directory would otherwise
            // block the files that come after it in the archive.
            for ((dir, mode) in directoryModes.asReversed()) applyMode(dir, mode)
            // One line instead of one per entry: a tree with thousands of hardlinks (a
            // pnpm store) would otherwise flood the log it is supposed to inform.
            if (hardlinkCopies > 0) {
                onNotice(
                    "tar: $hardlinkCopies хардлинк(ов) скопированы вместо link(2) " +
                        "(файловая система отказала); содержимое и права из архива сохранены.",
                )
            }
            return entries
        }

        /** Null when the entry is the archive root ("./" or "."). */
        private fun resolve(destination: File, rawName: String, symlinks: Set<String>): File? {
            var name = rawName.replace('\\', '/').trim()
            // An absolute name in the archive would otherwise be silently re-rooted here;
            // that is exactly the "unpack to /etc" behaviour a malicious archive wants.
            if (name.startsWith("/") || name.startsWith("\\")) {
                throw IOException("tar: недопустимый абсолютный путь '$rawName' в архиве.")
            }
            while (name.startsWith("./")) name = name.substring(2)
            name = name.trimStart('/')
            if (name.isEmpty() || name == ".") return null
            val parts = name.split('/').filter { it.isNotEmpty() }
            if (parts.any { it == ".." }) {
                throw IOException("tar: недопустимый путь '$rawName' (защита от tar-slip).")
            }
            var accumulated = ""
            for (part in parts.dropLast(1)) {
                accumulated = if (accumulated.isEmpty()) part else "$accumulated/$part"
                if (accumulated in symlinks) {
                    throw IOException(
                        "tar: путь '$rawName' проходит через ранее созданный симлинк " +
                            "'$accumulated'. Архив небезопасен или собран неверно.",
                    )
                }
            }
            return File(destination, parts.joinToString("/"))
        }

        /**
         * Refuses an entry whose *final* path component is a symlink this archive
         * created (or one that is already there). [resolve] only checks the leading
         * components, but the last one matters just as much: `mkdirs()`,
         * `isDirectory()`, `createLink()` and `chmod` all follow a symlink, so a
         * two-line archive (`link -> /system`, then `link/...` or a directory/hardlink
         * entry named `link`) could act on a path outside the destination.
         */
        private fun rejectSymlinkTarget(
            target: File,
            destination: File,
            symlinks: Set<String>,
            message: String,
        ) {
            val relative = runCatching {
                target.relativeTo(destination).invariantSeparatorsPath
            }.getOrNull() ?: return
            if (relative in symlinks || Files.isSymbolicLink(target.toPath())) {
                throw IOException(
                    "$message (симлинк '$relative'). Архив небезопасен или собран неверно.",
                )
            }
        }

        private fun writeFile(input: InputStream, target: File, size: Long, isCancelled: () -> Boolean) {
            target.parentFile?.mkdirs()
            if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                // Unlinking never follows the link, so replacing a symlink with a
                // regular file stays inside the destination. Deleting only when
                // `exists()` is true would leave a *broken* symlink in place and
                // `FileOutputStream` would then write through it.
                if (!target.delete()) throw IOException("tar: не удалось заменить ${target.absolutePath}.")
            }
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(COPY_BUFFER)
                var remaining = size
                while (remaining > 0L) {
                    if (isCancelled()) throw CancellationException("Распаковка отменена.")
                    val want = minOf(remaining, buffer.size.toLong()).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read < 0) {
                        throw IOException("tar: неожиданный конец архива в ${target.absolutePath}.")
                    }
                    output.write(buffer, 0, read)
                    remaining -= read
                }
            }
        }

        private fun createSymlink(
            target: File,
            linkTarget: String,
            symlinks: MutableSet<String>,
            destination: File,
            rawName: String,
        ) {
            if (linkTarget.isEmpty()) throw IOException("tar: пустая цель симлинка '$rawName'.")
            target.parentFile?.mkdirs()
            if (target.exists() || Files.isSymbolicLink(target.toPath())) target.delete()
            try {
                Files.createSymbolicLink(target.toPath(), java.nio.file.Paths.get(linkTarget))
            } catch (e: Exception) {
                throw IOException(
                    "tar: не удалось создать симлинк '${target.absolutePath}' -> '$linkTarget': " +
                        "${e.javaClass.simpleName}: ${e.message}",
                    e,
                )
            }
            symlinks += target.relativeTo(destination).invariantSeparatorsPath
        }

        /**
         * Creates a hardlink entry, returning `true` when the filesystem linked it and
         * `false` when it had to copy the bytes.
         *
         * `Files.createLink` is the honest primary path: the extraction target is always
         * app-private storage (`filesDir`) or its `rootfs.tmp` sibling, i.e. ext4/f2fs on
         * `/data`, where `link(2)` is allowed for files the app itself owns. The guest's
         * *scopes* (`/storage/emulated/0`, an SD card) are mount points inside the guest
         * namespace - nothing is ever unpacked there - so the FUSE-backed volume that
         * refuses `link(2)` cannot be the destination of this code. Keeping the link also
         * keeps the packed size: a hardlink costs zero bytes in the archive, while a copy
         * of every link would grow the image (`rootfs.bin` carries two, see below).
         *
         * The fallback stays narrow on purpose - it triggers only when the kernel says no
         * (an adopted/emulated volume, an OEM layout, a full disk) and then copies with the
         * archive's mode, because a hardlink to an executable that becomes a plain 0644
         * file is a broken userland, not a cosmetic difference: the shipped Debian layer
         * links `usr/bin/perl5.36.0` -> `usr/bin/perl` (3.7 MB) and `usr/bin/uncompress` ->
         * `usr/bin/gunzip`, both mode 0755. A missing source is still fatal, and the caller
         * counts the copies so the whole install reports them once.
         */
        private fun createHardlink(
            target: File,
            linkTarget: String,
            destination: File,
            rawName: String,
            symlinks: Set<String>,
            mode: Int,
        ): Boolean {
            if (linkTarget.isEmpty()) throw IOException("tar: пустая цель хардлинка '$rawName'.")
            val source = resolve(destination, linkTarget, symlinks)
                ?: throw IOException("tar: хардлинк '$rawName' ссылается на корень архива.")
            // Both ends matter: `Files.createLink` does not follow the link target on
            // Linux, so a hardlink *of* an earlier symlink would hand out a second name
            // for a link that can point anywhere, and a hardlink *onto* one would
            // silently keep the old link in place.
            rejectSymlinkTarget(
                source, destination, symlinks,
                "tar: хардлинк '$rawName' ссылается на ранее созданный симлинк",
            )
            rejectSymlinkTarget(
                target, destination, symlinks,
                "tar: хардлинк '$rawName' накладывается на ранее созданный симлинк",
            )
            target.parentFile?.mkdirs()
            if (target.exists() || Files.isSymbolicLink(target.toPath())) target.delete()
            if (runCatching { Files.createLink(target.toPath(), source.toPath()) }.isSuccess) return true
            // Only a *refused link* lands here: the failure above is swallowed on purpose
            // (its type says nothing the user can act on), so check the precondition that
            // actually matters before copying.
            if (!source.isFile) {
                throw IOException(
                    "tar: хардлинк '$rawName' ссылается на отсутствующий '$linkTarget'.",
                )
            }
            copyHardlink(source, target, mode, rawName)
            return false
        }

        /**
         * Copy fallback for a filesystem that refused `link(2)`, preserving the mode the
         * archive recorded for the entry.
         *
         * Split out and `internal` so it can be tested directly on a machine whose
         * filesystem *does* support hardlinks (Windows NTFS happily creates them, so the
         * tar above never reaches this code there): the test drives this function and
         * asserts the content and, on POSIX, the executable bit.
         */
        internal fun copyHardlink(source: File, target: File, mode: Int, rawName: String) {
            try {
                source.copyTo(target, overwrite = true)
            } catch (e: Exception) {
                throw IOException(
                    "tar: хардлинк '$rawName': link(2) запрещён, и копирование тоже не удалось: " +
                        "${e.javaClass.simpleName}: ${e.message}",
                    e,
                )
            }
            applyMode(target, mode)
        }

        private fun applyMode(file: File, mode: Int) {
            if (mode == 0) return
            val permissions = HashSet<PosixFilePermission>(9)
            if (mode and 0x100 != 0) permissions += PosixFilePermission.OWNER_READ
            if (mode and 0x080 != 0) permissions += PosixFilePermission.OWNER_WRITE
            if (mode and 0x040 != 0) permissions += PosixFilePermission.OWNER_EXECUTE
            if (mode and 0x020 != 0) permissions += PosixFilePermission.GROUP_READ
            if (mode and 0x010 != 0) permissions += PosixFilePermission.GROUP_WRITE
            if (mode and 0x008 != 0) permissions += PosixFilePermission.GROUP_EXECUTE
            if (mode and 0x004 != 0) permissions += PosixFilePermission.OTHERS_READ
            if (mode and 0x002 != 0) permissions += PosixFilePermission.OTHERS_WRITE
            if (mode and 0x001 != 0) permissions += PosixFilePermission.OTHERS_EXECUTE
            // NOFOLLOW: a mode change must never be applied through a symlink, or the
            // mode of a file outside the destination changes (`chmod` on a link follows
            // it, `Files.setPosixFilePermissions` does too).
            val view = runCatching {
                Files.getFileAttributeView(
                    file.toPath(),
                    PosixFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            }.getOrNull() ?: return
            try {
                view.setPermissions(permissions)
            } catch (e: UnsupportedOperationException) {
                // No POSIX permissions on this filesystem (the unit tests run on
                // Windows): there is nothing to set, and that is not an error.
            } catch (e: IOException) {
                // Previously swallowed. A silently failed chmod leaves the image with
                // wrong modes (an unexecutable Node, a world-writable home) and the
                // failure then surfaces much later as an unrelated launch error.
                throw IOException(
                    "tar: не удалось выставить права ${file.absolutePath}: ${e.message}",
                    e,
                )
            }
        }

        // ------------------------------------------------------------ reading

        private fun readBlock(input: InputStream, block: ByteArray): Boolean {
            var read = 0
            while (read < block.size) {
                val count = input.read(block, read, block.size - read)
                if (count < 0) {
                    if (read == 0) return false
                    throw IOException("tar: обрезанный заголовок записи.")
                }
                read += count
            }
            return true
        }

        private fun readBody(input: InputStream, size: Long): ByteArray {
            if (size < 0L || size > 16L * 1024 * 1024) {
                throw IOException("tar: неправдоподобный размер расширенного заголовка ($size байт).")
            }
            val body = ByteArray(size.toInt())
            var read = 0
            while (read < body.size) {
                val count = input.read(body, read, body.size - read)
                if (count < 0) throw IOException("tar: неожиданный конец расширенного заголовка.")
                read += count
            }
            skipPadding(input, size)
            return body
        }

        private fun skipPadding(input: InputStream, size: Long) {
            val remainder = (size % BLOCK).toInt()
            if (remainder == 0) return
            var toSkip = BLOCK - remainder
            val scratch = ByteArray(BLOCK)
            while (toSkip > 0) {
                val read = input.read(scratch, 0, minOf(toSkip, scratch.size))
                if (read < 0) throw IOException("tar: неожиданный конец архива.")
                toSkip -= read
            }
        }

        /** Skips the payload of an entry that was not extracted, plus its padding. */
        private fun skipData(input: InputStream, size: Long) {
            var remaining = size
            val scratch = ByteArray(COPY_BUFFER)
            while (remaining > 0L) {
                val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (read < 0) throw IOException("tar: неожиданный конец архива.")
                remaining -= read
            }
            skipPadding(input, size)
        }

        private fun parsePax(body: ByteArray): LinkedHashMap<String, String> {
            val values = LinkedHashMap<String, String>()
            var index = 0
            while (index < body.size) {
                var space = index
                while (space < body.size && body[space] != ' '.code.toByte()) space++
                if (space >= body.size) break
                val length = String(body, index, space - index, Charsets.US_ASCII).toIntOrNull() ?: break
                if (length <= 0 || index + length > body.size) break
                val record = String(body, space + 1, index + length - space - 1, Charsets.UTF_8)
                    .trimEnd('\u0000', '\n')
                val separator = record.indexOf('=')
                if (separator > 0) values[record.substring(0, separator)] = record.substring(separator + 1)
                index += length
            }
            return values
        }

        private fun headerChecksum(header: ByteArray): Long {
            var sum = 0L
            for (index in header.indices) {
                sum += if (index in 148..155) 32L else header[index].toLong() and 0xff
            }
            return sum
        }

        private fun octal(buffer: ByteArray, offset: Int, length: Int): Long? {
            val end = minOf(offset + length, buffer.size)
            // GNU base-256 encoding for huge values.
            if (offset < end && (buffer[offset].toInt() and 0x80) != 0) {
                var value = 0L
                for (index in offset + 1 until end) value = (value shl 8) or (buffer[index].toLong() and 0xff)
                return value
            }
            var index = offset
            while (index < end) {
                val value = buffer[index].toInt() and 0xff
                if (value == 0 || value == ' '.code) index++ else break
            }
            var result = 0L
            var digits = 0
            while (index < end) {
                val value = buffer[index].toInt() and 0xff
                if (value < '0'.code || value > '7'.code) break
                result = result * 8 + (value - '0'.code)
                digits++
                index++
            }
            return if (digits == 0) null else result
        }

        private fun text(buffer: ByteArray, offset: Int, length: Int): String {
            val end = minOf(offset + length, buffer.size)
            var stop = offset
            while (stop < end && buffer[stop] != 0.toByte()) stop++
            return String(buffer, offset, stop - offset, Charsets.UTF_8)
        }
    }

    // ------------------------------------------------------------------ stamp

    private fun isInstalled(app: AppPaths, bundle: Bundle): Boolean {
        val stamp = readStamp(app) ?: return false
        if (!stamp["sha256"].orEmpty().equals(bundle.rootfs.sha256, ignoreCase = true)) return false
        if (!stamp["proot"].orEmpty().equals(bundle.proot.sha256, ignoreCase = true)) return false
        if (requiredFiles(File(app.rootfsDir)).values.any { !it }) return false
        return File(app.prootBin).isFile && File(app.prootLibDir).isDirectory
    }

    private fun stampFile(app: AppPaths): File = File(app.rootfsDir, STAMP_NAME)

    private fun readStamp(app: AppPaths): Map<String, String>? = runCatching {
        val lines = stampFile(app).readLines()
        if (lines.firstOrNull() != "$STAMP_HEADER $STAMP_VERSION") return@runCatching null
        val values = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val index = line.indexOf(' ')
            if (index > 0) values[line.substring(0, index)] = line.substring(index + 1)
        }
        values
    }.getOrNull()

    /** Written into `rootfs.tmp` before the rename, so the stamp travels with the image. */
    private fun writeStamp(app: AppPaths, root: File, bundle: Bundle) {
        val body = buildString {
            append(STAMP_HEADER).append(' ').append(STAMP_VERSION).append('\n')
            append("sha256 ").append(bundle.rootfs.sha256).append('\n')
            append("file ").append(bundle.rootfs.file).append('\n')
            append("bytes ").append(bundle.rootfs.bytes).append('\n')
            append("proot ").append(bundle.proot.sha256).append('\n')
            append("prootFile ").append(bundle.proot.file).append('\n')
            append("node ").append(bundle.nodeVersion ?: "-").append('\n')
            append("dsh ").append(bundle.dshVersion ?: "-").append('\n')
            append("installedAt ").append(timestamp()).append('\n')
        }
        writeText(File(root, STAMP_NAME), body)
        log(app, "install: stamp ${bundle.rootfs.sha256}")
    }

    private fun requiredFiles(root: File): Map<String, Boolean> {
        val base = root
        return linkedMapOf(
            OS_RELEASE_REL to File(base, OS_RELEASE_REL).isFile,
            SHELL_REL to existsNoFollow(File(base, SHELL_REL)),
            NODE_REL to File(base, NODE_REL).isFile,
            DSH_ENTRY_REL to File(base, DSH_ENTRY_REL).isFile,
            // pnpm is required, not optional: without it `dsh plugin add` cannot
            // work at all, and a missing file here sends the app back to the
            // bundle in the APK instead of leaving a half-usable userland.
            PNPM_PACKAGE_REL to File(base, PNPM_PACKAGE_REL).isFile,
        )
    }

    private fun existsNoFollow(file: File): Boolean = runCatching {
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(file.exists())

    // --------------------------------------------------------------- manifest

    /**
     * Reads and validates `assets/bootstrap/manifest.json`. Every failure here is a
     * packaging error, so the messages name the file and what to fix.
     */
    private fun bundle(ctx: Context): Bundle {
        val text = runCatching {
            ctx.assets.open(ASSET_MANIFEST).use { it.bufferedReader().readText() }
        }.getOrElse {
            throw IOException("В APK нет $ASSET_MANIFEST: ${it.message}. Пересоберите приложение.")
        }
        val json = runCatching { JSONObject(text) }.getOrElse {
            throw IOException("$ASSET_MANIFEST повреждён: ${it.message}. Пересоберите приложение.")
        }
        val format = json.optInt("format", 0)
        if (format != MANIFEST_FORMAT) {
            throw IOException("Неизвестный формат $ASSET_MANIFEST: $format, ожидался $MANIFEST_FORMAT.")
        }
        val arch = json.optString("arch", "")
        if (arch != SUPPORTED_ARCH) {
            throw IOException("Манифест собран для '$arch', приложение рассчитано на '$SUPPORTED_ARCH'.")
        }
        if (!isArm64Device()) {
            throw IOException("Устройство не поддерживает arm64-v8a, образ в APK для него не подходит.")
        }
        val rootfs = asset(ctx, json.optJSONObject("rootfs"), "rootfs")
        val proot = asset(ctx, json.optJSONObject("proot"), "proot")
        return Bundle(
            rootfs = rootfs,
            proot = proot,
            nodeVersion = json.optString("nodeVersion", "").ifBlank { null },
            dshVersion = json.optString("dshVersion", "").ifBlank { null },
        )
    }

    private fun asset(ctx: Context, section: JSONObject?, label: String): Asset {
        if (section == null) throw IOException("В $ASSET_MANIFEST нет секции $label.")
        val file = section.optString("file", "")
        val bytes = section.optLong("bytes", 0L)
        val sha256 = section.optString("sha256", "").lowercase(Locale.US)
        if (file.isBlank() || file.contains('/') || file.contains("..")) {
            throw IOException("В $ASSET_MANIFEST некорректное имя файла в секции $label: '$file'.")
        }
        if (bytes <= 0L) throw IOException("В $ASSET_MANIFEST не указан размер $file.")
        if (!sha256.matches(Regex("[0-9a-f]{64}"))) {
            throw IOException("В $ASSET_MANIFEST некорректный sha256 в секции $label: '$sha256'.")
        }
        if (!assetExists(ctx, "$ASSET_ROOT/$file")) {
            throw IOException("Манифест ссылается на $file, но в APK нет assets/$ASSET_ROOT/$file.")
        }
        // Optional so a manifest from an older packer still installs; a present but
        // implausible value is a packaging error, not something to round away.
        val unpacked = section.optLong("unpackedBytes", 0L).takeIf { it > 0L }
        if (section.has("unpackedBytes") && unpacked == null) {
            throw IOException(
                "В $ASSET_MANIFEST некорректный unpackedBytes в секции $label: " +
                    "'${section.optString("unpackedBytes", "")}'.",
            )
        }
        if (unpacked != null && unpacked < bytes) {
            throw IOException(
                "В $ASSET_MANIFEST unpackedBytes ($unpacked) меньше сжатого размера $file " +
                    "($bytes). Пересоберите приложение.",
            )
        }
        return Asset(file, bytes, sha256, unpacked)
    }

    private fun isArm64Device(): Boolean =
        Build.SUPPORTED_ABIS.any { it.equals("arm64-v8a", ignoreCase = true) || it.startsWith("arm64") }

    // ------------------------------------------------------------------ space

    /**
     * Refuses the install *before* anything is written when the device cannot hold the
     * result.
     *
     * On a reinstall the installed image, the freshly extracted one (`rootfs.tmp`,
     * which also carries the staged compressed asset) and the backup that `swapIn`
     * creates all exist at once, so the image is counted twice; a first install needs
     * one copy. The old arithmetic (`compressed size + 900 MB`) used a number that says
     * nothing about the image on disk and happened to work only because the constant was
     * large; the manifest now carries the real unpacked size.
     */
    private fun requireFreeSpace(app: AppPaths, bundle: Bundle) {
        val dir = File(app.filesDir).apply { mkdirs() }
        val stat = runCatching { StatFs(dir.absolutePath) }.getOrNull() ?: return
        val free = stat.availableBytes
        val unpacked = bundle.rootfs.unpackedBytes ?: DEFAULT_UNPACKED_BYTES
        // A first install only needs the new tree (plus the staged asset); a reinstall
        // keeps the working image until the new one is proven, so two trees exist.
        val copies = if (File(app.rootfsDir).exists()) 2L else 1L
        val needed = maxOf(REQUIRED_FREE_BYTES, unpacked * copies + SWAP_SLACK_BYTES)
        if (free >= needed) return
        throw IOException(
            "Недостаточно места для установки окружения: нужно примерно ${megabytes(needed)} МБ " +
                "(${megabytes(unpacked)} МБ образ" +
                (if (copies == 2L) " ×2 — старый остаётся до конца установки" else "") +
                "), свободно ${megabytes(free)} МБ. Освободите память устройства и повторите.",
        )
    }

    private fun megabytes(bytes: Long): Long = bytes / (1024L * 1024L)

    // ----------------------------------------------------------------- layout

    private fun layout(app: AppPaths) {
        val dirs = listOf(
            app.filesDir,
            app.prootDir,
            app.homeDir,
            app.dshDir,
            File(app.homeDir, ".config").absolutePath,
            File(app.homeDir, ".local/share").absolutePath,
            app.workspaceDir,
            app.tmpDir,
            app.logsDir,
            app.nodeCacheDir,
            app.emptyDir,
            app.stashDir,
        )
        for (dir in dirs) runCatching { File(dir).mkdirs() }
    }

    /**
     * Hands the app's own directories back to the app uid.
     *
     * The guest runs as root inside [AppPaths.rootfsDir], so anything it does to
     * `files/` sticks for the app too: one `chown root` or `chmod 700 ~` inside the
     * sandbox leaves the app unable to *enter* its own data dir. That failure is
     * invisible until the launch dies with `IOException ... error=13` from
     * `ProcessBuilder` - `su` is never even executed, so the error looks like "no
     * root" while root is fine. Repair is cheap, idempotent, and root ignores the
     * resulting ownership, so it cannot break the guest.
     *
     * Only the directories the launcher has to traverse are touched: files created
     * by the guest stay root-owned, which is exactly what the guest expects.
     */
    /**
     * Public entry point of [repairAppDirs] for callers that skip [ensure] because the
     * image is already installed (that is the common case, and it is exactly when a
     * `chown root` left behind by the guest would otherwise lock the app out).
     */
    fun repair(ctx: Context) {
        val app = appPaths(ctx)
        repairAppDirs(ctx, app)
    }

    private fun repairAppDirs(ctx: Context, app: AppPaths) {
        val runnable = listOf(
            app.filesDir,
            app.homeDir,
            app.dshDir,
            app.workspaceDir,
            app.tmpDir,
            app.logsDir,
            app.nodeCacheDir,
            app.prootDir,
            app.rootfsDir,
        ).filter { File(it).exists() }
        if (runnable.isEmpty()) return
        val uid = android.os.Process.myUid()
        val owner = "$uid:$uid"
        val command = buildString {
            for (dir in runnable) {
                append("chown ").append(owner).append(' ').append(MountPlan.shQuote(dir))
                    .append(" 2>/dev/null; ")
            }
            // Traversable for the app (owner+group), never world-writable.
            for (dir in listOf(app.filesDir, app.homeDir, app.workspaceDir)) {
                append("chmod 0771 ").append(MountPlan.shQuote(dir)).append(" 2>/dev/null; ")
            }
            append("true")
        }
        val result = runCatching { RootShell.exec(ctx, command, REPAIR_TIMEOUT_MS) }.getOrNull()
            ?: return
        if (!result.ok) {
            log(app, "repair: не удалось вернуть права на каталоги (код ${result.code}): " +
                result.combined().trim().lineSequence().firstOrNull().orEmpty().take(160))
        }
    }

    private fun pruneOldBackups(directory: File, keep: Int) {
        val backups = directory.listFiles { file -> file.isDirectory && file.name.startsWith(BACKUP_PREFIX) }
            ?.sortedByDescending { it.name }
            .orEmpty()
        for (stale in backups.drop(keep)) wipe(stale)
    }

    // ------------------------------------------------------------- provisioning

    /**
     * Runs a command inside the userland through a real `chroot`, in a private mount
     * namespace so the pseudo-filesystem mounts it needs stay local to the probe.
     *
     * The script it builds is [MountPlan.pseudoFsScript], the same generator the real
     * launcher uses, so the probe cannot pass on a layout the launch would not reproduce -
     * the mount-propagation break included. Without that break the probe's own `/dev`,
     * `/proc` and `/sys` would be copied into the init mount namespace and survive the
     * probe (verifiable in `/proc/1/mountinfo` after the app exits).
     *
     * This is the probe the app uses whenever root is available: it exercises exactly
     * the launcher `Sandbox.argv` builds (see `unshare -m` + `chroot`), which is the
     * only path that works on the tested Android 16 kernels. Requires root: the caller
     * checks `RootShell.suBinary()`.
     */
    private fun runInChroot(
        app: AppPaths,
        command: List<String>,
        env: Map<String, String>? = null,
        timeoutMs: Long = VERIFY_TIMEOUT_MS,
        rootDir: File = File(app.rootfsDir),
    ): ExecResult {
        if (RootShell.suBinary() == null) {
            return ExecResult(RootShell.CODE_NO_SU, "", "su не найден: chroot требует root")
        }
        val root = rootDir.absolutePath.trimEnd('/')
        val script = StringBuilder(1024)
        script.append("ROOT=").append(shq(root)).append("; ")
        // Exactly the pseudo filesystems the real launcher creates (private /dev on a
        // tmpfs, fresh procfs, read-only sysfs) plus its propagation break, so the probe
        // cannot pass on a layout that the launch would not reproduce and cannot leak its
        // own mounts into the host namespace.
        script.append("mkdirp() { mkdir -p \"\\$1\" 2>/dev/null || true; }; ")
        script.append(MountPlan.pseudoFsScript())
        script.append("chmod 1777 \"\$ROOT/tmp\" 2>/dev/null || true; ")
        script.append("cd \"\$ROOT\" 2>/dev/null || true; ")
        script.append("exec chroot \"\$ROOT\" /usr/bin/env -i ")
        for ((key, value) in env ?: probeEnv()) script.append(shq("$key=$value")).append(' ')
        for (argument in command) script.append(shq(argument)).append(' ')
        log(app, "chroot: ${command.joinToString(" ").take(200)}")
        return hostShell(
            app,
            "exec unshare -m -- /system/bin/sh -c " + shq(script.toString()),
            timeoutMs,
        )
    }

    /**
     * Runs a command inside the userland with the **proot fallback**. This is not the
     * app's launcher (that is [Sandbox.argv]); it only exists for the bundle
     * verification on devices without root.
     */
    private fun runInProot(
        app: AppPaths,
        command: List<String>,
        env: Map<String, String>? = null,
        timeoutMs: Long = VERIFY_TIMEOUT_MS,
        rootDir: File = File(app.rootfsDir),
    ): ExecResult {
        ensureProotLibAliases(app)
        val line = ArrayList<String>(command.size + 24)
        line += prootBinary(app)
        line += "--link2symlink"
        line += "-0"
        line += "-r"
        line += rootDir.absolutePath
        for (bind in DEFAULT_PROOT_BINDS) {
            line += "-b"
            line += bind
        }
        line += "-w"
        line += "/"
        line += "/usr/bin/env"
        line += "-i"
        for ((key, value) in env ?: probeEnv()) line += "$key=$value"
        line += command
        log(app, "proot: ${command.joinToString(" ").take(240)}")
        return prootExec(app, line, timeoutMs)
    }

    private fun probeEnv(): Map<String, String> = linkedMapOf(
        "HOME" to "/root",
        "PATH" to "/usr/local/bin:/usr/bin:/bin",
        "TERM" to "dumb",
        "LANG" to "C.UTF-8",
        "LC_ALL" to "C.UTF-8",
    )

    private fun prootVersion(app: AppPaths): ExecResult =
        prootExec(app, listOf(prootBinary(app), "--version"), PROBE_TIMEOUT_MS)

    /**
     * The host proot is a bionic binary living in `<filesDir>/proot`, so it needs
     * `<filesDir>/proot/lib` on the linker path and a writable `PROOT_TMP_DIR`;
     * without the latter Termux proot refuses to start. RootShell runs commands
     * directly (no su) and cannot set an environment, so the exports are wrapped
     * into one `sh -c` string.
     */
    private fun prootExec(app: AppPaths, args: List<String>, timeoutMs: Long): ExecResult {
        val line = StringBuilder()
        val libPath = if (app.nativeLibDir.isBlank()) {
            app.prootLibDir
        } else {
            app.prootLibDir + ":" + app.nativeLibDir
        }
        line.append("LD_LIBRARY_PATH=").append(shq(libPath))
            .append("; export LD_LIBRARY_PATH; ")
        line.append("PROOT_TMP_DIR=").append(shq(app.tmpDir))
            .append("; export PROOT_TMP_DIR; ")
        runCatching { File(app.tmpDir).mkdirs() }
        val loader = File(File(app.prootDir, "bin"), "proot-loader")
        if (loader.isFile) {
            line.append("PROOT_LOADER=").append(shq(loader.absolutePath))
                .append("; export PROOT_LOADER; ")
        }
        line.append(args.joinToString(" ") { shq(it) })
        return hostShell(app, line.toString(), timeoutMs)
    }

    /**
     * Runs one shell line on the host: through `su -c` when a superuser binary exists
     * (the chroot probe needs root, and the proot probes behave identically either
     * way), otherwise through `sh -c`. Callers must be off the main thread.
     */
    private fun hostShell(app: AppPaths, line: String, timeoutMs: Long): ExecResult {
        val su = RootShell.suBinary()
        val result = if (su != null) {
            RootShell.runCommand(listOf(su, "-c", line), timeoutMs)
        } else {
            RootShell.runCommand(listOf("sh", "-c", line), timeoutMs)
        }
        if (!result.ok) {
            log(
                app,
                "exec: code=${result.code} su=${su != null} " +
                    "err=${result.stderr.trim().take(200)}",
            )
        }
        return result
    }

    /**
     * Does the installed userland run? Uses the launcher that will actually start the
     * harness: `chroot` when root is available, proot otherwise.
     */
    private fun userlandRuns(app: AppPaths): Boolean {
        if (RootShell.suBinary() != null) {
            val result = runCatching {
                runInChroot(
                    app = app,
                    command = listOf("/$NODE_REL", "--version"),
                    timeoutMs = PROBE_TIMEOUT_MS,
                )
            }.getOrNull() ?: return false
            return result.ok && result.stdout.trim().startsWith("v")
        }
        return prootRuns(app)
    }

    private fun prootRuns(app: AppPaths): Boolean {
        if (!File(app.prootBin).isFile) return false
        val result = runCatching { prootVersion(app) }.getOrNull() ?: return false
        if (!result.ok) return false
        return result.combined().contains("proot", ignoreCase = true)
    }

    // ---------------------------------------------------------------- helpers

    private fun appPaths(ctx: Context): AppPaths = AppPaths.from(
        filesDir = ctx.filesDir.absolutePath,
        cacheDir = ctx.cacheDir.absolutePath,
        appDataDir = ctx.applicationInfo.dataDir,
        nativeLibDir = ctx.applicationInfo.nativeLibraryDir,
    )

    /**
     * The proot to execute. Android extracts `libproot.so` (an ELF executable that only
     * pretends to be a shared object so it can live in a native lib slot) into
     * [AppPaths.nativeLibDir]; that copy is executable on Android 10+, while the copy the
     * bootstrap unpacks under app-private storage is not - `execve` there fails with
     * EACCES (code 126) for targetSdk 29+. Keep the asset copy as the fallback for older
     * targets and for `proot --version` reporting.
     */
    private fun prootBinary(app: AppPaths): String {
        val native = File(app.prootExec)
        if (native.isFile && native.canExecute()) return native.absolutePath
        return app.prootBin
    }

    /**
     * `LD_LIBRARY_PATH` for proot: the extracted lib dir first (it carries
     * `libtalloc.so.2`), the native lib dir second (it carries the other two).
     */
    private fun prootLibPath(app: AppPaths): String =
        if (app.nativeLibDir.isBlank()) app.prootLibDir else app.prootLibDir + ":" + app.nativeLibDir

    /**
     * jniLibs cannot ship `libtalloc.so.2`: the dynamic loader looks that name up
     * verbatim and the Android packaging only accepts `lib*.so`. The copy in the native
     * lib dir is therefore aliased from the extracted lib dir, which stays on
     * LD_LIBRARY_PATH together with the native dir.
     */
    private fun ensureProotLibAliases(app: AppPaths) {
        if (app.nativeLibDir.isBlank()) return
        val alias = File(app.prootLibDir, "libtalloc.so.2")
        if (alias.exists()) return
        val target = File(app.nativeLibDir, "libtalloc.so")
        if (!target.isFile) return
        runCatching {
            alias.parentFile?.mkdirs()
            java.nio.file.Files.createSymbolicLink(alias.toPath(), target.toPath())
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    private fun assetExists(ctx: Context, name: String): Boolean =
        runCatching { ctx.assets.open(name).close() }.isSuccess

    private fun ensureExecutable(file: File) {
        if (!file.exists()) return
        runCatching { file.setExecutable(true, false) }
        if (!file.canExecute()) chmod(file, "0755")
    }

    private fun chmod(file: File, mode: String) {
        runCatching { RootShell.runCommand(listOf("chmod", mode, file.absolutePath), 10_000) }
    }

    private fun writeText(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    /**
     * Deletes [target] and everything below it.
     *
     * The guest runs as **root** inside the userland, so a leftover `rootfs.tmp` (or a
     * `rootfs.bak-*`, or the proot staging dir) can belong to uid 0. `deleteRecursively`
     * then fails with EACCES, and the app cannot even create the staging path again:
     * the next install dies with a bare "Не удалось создать ..." instead of anything
     * actionable. Removal therefore goes through `su` when the device has one, and
     * falls back to the in-process delete exactly as before when it does not.
     */
    private fun wipe(target: File) {
        if (!target.exists() && !Files.isSymbolicLink(target.toPath())) return
        if (RootShell.suBinary() != null) {
            val result = runCatching {
                RootShell.exec(null, "rm -rf -- " + shq(target.absolutePath), WIPE_TIMEOUT_MS)
            }.getOrNull()
            if (result != null && result.ok && !target.exists()) return
            // Never throw from here: `wipe` is also called from `finally` blocks, where
            // an exception would hide the real failure. The caller's next step reports
            // the directory as still present if it is.
            if (result != null && !result.ok) {
                Log.w(
                    "HarnessBootstrap",
                    "wipe: su rm -rf ${target.absolutePath} вернул ${result.code}: " +
                        result.stderr.trim().take(TAIL_MAX),
                )
            }
        }
        runCatching { target.deleteRecursively() }
    }

    private fun shq(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) out.append(String.format(Locale.US, "%02x", byte))
        return out.toString()
    }

    private fun log(app: AppPaths, message: String) {
        Log.i("HarnessBootstrap", message)
        val line = "${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())} $message\n"
        synchronized(logLock) {
            runCatching {
                val file = File(app.logsDir, "bootstrap.log")
                file.parentFile?.mkdirs()
                if (file.length() > LOG_MAX_BYTES) file.writeText("")
                file.appendText(line)
            }
        }
    }
}