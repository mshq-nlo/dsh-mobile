package dev.mshq.harness.sandbox

import dev.mshq.harness.HarnessSpec
import dev.mshq.harness.MountOp
import java.io.File

/**
 * Turns the abstract [MountOp] list produced by [ScopePolicy] into something the
 * kernel or proot can execute.
 *
 * Two strategies, because they give very different guarantees:
 *
 *  1. **non-root / proot** - proot does not mount anything, it rewrites paths in
 *     userspace, so a "mask" is just another binding of an empty directory. The
 *     agent cannot *reach* a path that was never bound, but a path that is bound
 *     can be reached by every process that resolves it through proot.
 *
 *  2. **root / chroot** - `unshare -m` gives the launch a private mount namespace,
 *     [rootScript] binds the allowed host trees *into the rootfs image* at their
 *     guest paths, masks denied paths with a tmpfs (`/dev/null` for files) mounted
 *     inside the image, and then the harness `exec chroot <rootfs> ...`. The guest
 *     root **is** the image, so nothing outside it exists at the VFS level, and a
 *     path that was masked is genuinely absent instead of merely unbound. proot is
 *     not involved on this path at all.
 *
 * On some Android 16 kernels the Termux proot build cannot `execve` a guest binary
 * (`proot error: execve("/usr/bin/sh"): No such file or directory`) while a plain
 * `chroot` works, which is why the root path here does not use proot (see
 * [Sandbox.argv]).
 *
 * Guest paths stay guest paths in both strategies: the scope engine already emits
 * `src`/`dst` pairs where `dst` is the path inside the sandbox. The chroot renderer
 * only prefixes every destination with the image root, and the launch command line
 * needs no path translation at all.
 */
object MountPlan {

    /** Name of the empty directory that stands in for masked paths in proot mode. */
    private const val EMPTY_DIR = ".empty"

    /**
     * proot bind flags for [plan].
     *
     * With [asRoot] = true the masks are omitted on purpose: [rootScript] has
     * already realised them as real mounts inside the image, and re-binding an empty
     * directory on top would undo the re-bind of the allowed child.
     */
    fun prootArgs(plan: List<MountOp>, spec: HarnessSpec, asRoot: Boolean): List<String> {
        val empty = emptyDir(spec).absolutePath
        val out = ArrayList<String>(plan.size * 2 + 2)

        if (!asRoot) {
            // Masks first: shallow to deep, exactly like a real mount stack.
            for (mask in plan.filterIsInstance<MountOp.Mask>()) {
                out += "-b"
                out += "$empty:${mask.dst}"
            }
            for (hide in plan.filterIsInstance<MountOp.Hide>()) {
                out += "-b"
                out += "$empty:${hide.dst}"
            }
        }

        for (bind in plan.filterIsInstance<MountOp.Bind>()) {
            // `proot -r <userland>` already owns the guest root; a literal "/" bind
            // cannot override it (PRoot keeps the rootfs binding for the root path),
            // so FULL/BLACKLIST are expanded into concrete host trees by the policy.
            if (bind.src == "/" && bind.dst == "/") continue
            out += "-b"
            out += if (bind.readOnly) "${bind.src}:${bind.dst}!" else "${bind.src}:${bind.dst}"
        }
        return out
    }

    /**
     * POSIX sh script that realises [plan] **inside the rootfs image** for a
     * `chroot` launch.
     *
     * The caller appends `exec chroot <rootfs> ...` (see [Sandbox.argv]) and runs
     * the whole string as one `/system/bin/sh -c` inside `su -c "exec unshare -m ..."`.
     * Every mount below then lives only in that namespace and disappears when the
     * harness exits - but only because [propagationScript] runs first: `unshare -m`
     * alone keeps sharing the propagation group of the init namespace, and the mounts
     * would be copied there and survive the process (this was verifiable on the test
     * device in `/proc/1/mountinfo`).
     *
     * Binds mount the host source on top of `<rootfs>/<dst>`; masks replace the
     * *guest* path with an empty tmpfs (files: `/dev/null`). Because the masks live
     * inside the image, a bind source can never be hidden by a later mask, which is
     * why this renderer needs no stash directory at all - a welcome simplification
     * compared to the old host-level renderer.
     *
     * Masks and binds are interleaved **by guest destination depth**: a mount only
     * stacks on top of its ancestors, so a mask of `/storage/emulated/0/DCIM` has to
     * come after the bind of `/storage`, while the re-bind of an allowed child has to
     * come after the mask of its parent.
     *
     * Mount failures: a failed mask is fatal (a failed mask means the agent can see
     * something it must not see), a failed bind or a missing source is not (it only
     * removes visibility, and the scope policy already keeps `/proc` `/dev` `/sys`
     * available). Both cases are reported on stderr with a `dsh-mount:` prefix, which
     * the service forwards to the log.
     */
    fun rootScript(plan: List<MountOp>, spec: HarnessSpec): String {
        val rootfs = spec.rootfsDir.trimEnd('/')
        val binds = plan.filterIsInstance<MountOp.Bind>()
        val maskOps: List<MountOp> = plan.filterIsInstance<MountOp.Mask>() +
            plan.filterIsInstance<MountOp.Hide>()

        val sb = StringBuilder(6144)
        sb.append("#!/system/bin/sh\n")
        sb.append("# Harness Mobile - generated chroot mount script. Do not edit.\n")
        sb.append("# Run inside a private mount namespace and `exec chroot` afterwards:\n")
        sb.append("#   su -c \"exec unshare -m -p -f -- /system/bin/sh -c '<this script>; exec chroot <rootfs> ...'\"\n")
        sb.append("# All mounts live in that namespace and die with the harness process; the\n")
        sb.append("# first lines of the script break the shared mount-propagation group so they\n")
        sb.append("# are not copied into the init mount namespace (see propagationScript).\n")
        sb.append("set -u\n")
        sb.append("export PATH=/system/bin:/system/xbin:/sbin:/vendor/bin\n")
        sb.append("umask 022\n")
        sb.append("ROOT=").append(shQuote(rootfs)).append('\n')
        sb.append("fail() { echo \"dsh-mount: $*\" >&2; exit 1; }\n")
        sb.append("note() { echo \"dsh-mount: $*\" >&2; }\n")
        sb.append("mkdirp() { mkdir -p \"$1\" 2>/dev/null || true; }\n")
        sb.append('\n')
        // Propagation must be broken before the first mount exists, otherwise every
        // mount is copied into the peer group of `/` (the init namespace). The helper is
        // called inside [pseudoFsScript], which is the first thing that mounts anything.
        sb.append("# Kernel pseudo filesystems the Debian userland needs (node reads /proc for\n")
        sb.append("# os.cpus(), every process opens /dev/null and /dev/urandom). They are mounted\n")
        sb.append("# *fresh* inside this namespace on purpose:\n")
        sb.append("#   - a bind of the host /dev hands the guest every host device;\n")
        sb.append("#   - a bind of the host /proc (or a procfs outside a private pid ns) lets the\n")
        sb.append("#     guest read /proc/1/root and walk straight out of the chroot.\n")
        sb.append("# The pid namespace is selected by the launcher (unshare -m -p -f); when the\n")
        sb.append("# kernel refuses it the fallback still mounts a private procfs, but host pids\n")
        sb.append("# are visible and the app says so in the log (dsh-plan: proc-ns=host).\n")
        sb.append(pseudoFsScript())
        sb.append('\n')

        // ---- masks and binds, interleaved by guest depth -----------------
        val steps = ArrayList<MountStep>(maskOps.size + binds.size)
        for (mask in maskOps) {
            steps += MountStep(Paths.depth(mask.dstOf()), kind = 0, key = mask.dstOf(), mask = mask)
        }
        for (bind in binds) {
            if (bind.src == "/" && bind.dst == "/") continue
            steps += MountStep(Paths.depth(bind.dst), kind = 1, key = bind.dst, bind = bind)
        }
        steps.sortWith(compareBy({ it.depth }, { it.kind }, { it.key }))

        sb.append("# Mounts, shallowest first so every mount stacks on top of its ancestors.\n")
        for (step in steps) {
            val mask = step.mask
            if (mask != null) {
                appendMask(sb, mask, rootfs)
            } else {
                val bind = step.bind ?: continue
                appendBind(sb, bind, rootfs)
            }
        }
        sb.append('\n')

        appendReadOnlyPass(sb, binds.filter { it.readOnly }.map { it.dst }.distinct())

        // ---- hand over to the launcher --------------------------------
        // The working directory is set through the image (`cd` before `chroot`): the
        // cwd of the chrooted process is a dentry inside the new root, so node sees
        // `/work` and not an unreadable host path.
        sb.append("mkdirp \"\$ROOT/work\"\n")
        sb.append("chmod 1777 \"\$ROOT/tmp\" 2>/dev/null || true\n")
        sb.append("cd \"\$ROOT/work\" 2>/dev/null || cd \"\$ROOT\" 2>/dev/null || ")
            .append("fail \"cannot enter the userland\"\n")
        return sb.toString()
    }

    /** One mask step: tmpfs for directories, `/dev/null` for files, skip when absent. */
    private fun appendMask(sb: StringBuilder, mask: MountOp, rootfs: String) {
        val dst = mask.dstOf()
        sb.append("# hide ").append(dst).append('\n')
        for (child in mask.childrenOf()) {
            sb.append("#   hidden: ").append(child).append('\n')
        }
        sb.append("T=").append(shQuote(rootfs + dst)).append('\n')
        // The decision is made by the shell, not by the host: after the previous
        // steps the target may live inside a mounted tree, and `[ -d ]` is the only
        // reliable way to learn whether the guest sees a directory or a file there.
        sb.append("if [ ! -e \"\$T\" ]; then note \"skip mask ").append(dst)
            .append(": absent in the image\"\n")
        sb.append("elif [ -d \"\$T\" ]; then mount -t tmpfs -o mode=0755,size=256k tmpfs \"\$T\" || ")
            .append("fail \"cannot mask directory ").append(dst).append("\"\n")
        sb.append("else mount --bind /dev/null \"\$T\" || fail \"cannot mask file ")
            .append(dst).append("\"\n")
        sb.append("fi\n")
    }

    /** One bind step: host [MountOp.Bind.src] mounted at `<rootfs>/<dst>`. */
    private fun appendBind(sb: StringBuilder, bind: MountOp.Bind, rootfs: String) {
        sb.append("# bind ").append(bind.src).append(" -> ").append(bind.dst)
        if (bind.readOnly) sb.append(" (read-only)")
        sb.append('\n')
        sb.append("S=").append(shQuote(bind.src)).append('\n')
        sb.append("T=").append(shQuote(rootfs + bind.dst)).append('\n')
        sb.append("if [ ! -e \"\$S\" ]; then note \"warning: bind source missing: ")
            .append(bind.src).append("\"\n")
        sb.append("elif [ -d \"\$S\" ]; then mkdirp \"\$T\"\n")
        sb.append("else mkdirp \"\$(dirname \"\$T\")\"; [ -e \"\$T\" ] || : > \"\$T\" 2>/dev/null\n")
        sb.append("fi\n")
        // A mount that is already in place (the service's own /dev//proc//sys step
        // above, or an inherited probe) is left alone instead of being stacked.
        sb.append("if mountpoint -q \"\$T\" 2>/dev/null; then note \"already mounted: ")
            .append(bind.dst).append("\"\n")
        sb.append("elif mount --bind \"\$S\" \"\$T\" 2>/dev/null; then\n")
        // `then` needs at least one command: `:` is the POSIX no-op. Without it a
        // writable bind would generate `then\nelse` - a syntax error that would abort
        // the launch before `chroot` is even reached.
        sb.append("    :\n")
        sb.append("else note \"warning: bind ").append(bind.src).append(" -> ")
            .append(bind.dst).append(" failed\"\n")
        sb.append("fi\n")
    }

    /**
     * Shell lines that break the shared mount-propagation group of the image root.
     *
     * A new mount namespace (`unshare -m`; Android's toybox `unshare` has no
     * `--propagation`) starts with the mounts it inherited still belonging to the *shared*
     * peer group of the init namespace, so every mount created afterwards is copied into
     * that group and stays on the device after the harness exits - visible as extra
     * entries in `/proc/1/mountinfo`. Nothing may be mounted before this snippet runs.
     *
     * Android's toybox `mount` (0.8.12) has no propagation options at all
     * (`mount --make-rslave /` exits 1; `mount --help` lists only `-afFrsvw -t -o`), so the
     * old `mount --make-rslave / 2>/dev/null || true` line was a silent no-op and is gone.
     * The image ships util-linux mount, which can do it, but that binary is glibc and is
     * therefore only reachable through `chroot` - the same pattern the read-only pass uses.
     *
     * util-linux refuses `--make-rslave /` when `/` is not a mount point (inside the chroot
     * `/` *is* `$ROOT`, a plain directory): it exits 32 with "not mount point or bad option",
     * measured on the test device. `$ROOT` is therefore bound onto itself first - guarded by
     * `mountpoint -q` because that self-bind is created while propagation is still shared
     * and is copied into the init namespace exactly once; after the first run the inherited
     * mount makes the guard true and no further copy is made. All later targets live *under*
     * `$ROOT`, so making `/` recursively slave covers them too.
     *
     * Failure is reported on stderr and does not abort: a leaked mount is a containment bug
     * the user must see in the log, and it cannot be undone from inside the namespace.
     */
    fun propagationScript(): String {
        val sb = StringBuilder(1280)
        sb.append("# Private mount propagation: without this every mount below would be\n")
        sb.append("# copied into the init mount namespace (toybox mount cannot do it).\n")
        sb.append("# --make-rslave needs / to be a mount point; \$ROOT is a plain directory.\n")
        sb.append("PROP_MOUNT=\n")
        sb.append("if [ -x \"\$ROOT/usr/bin/mount\" ]; then PROP_MOUNT=/usr/bin/mount\n")
        sb.append("elif [ -x \"\$ROOT/bin/mount\" ]; then PROP_MOUNT=/bin/mount\n")
        sb.append("fi\n")
        sb.append("if [ -z \"\$PROP_MOUNT\" ]; then\n")
        sb.append("    echo \"dsh-plan: mount-propagation=unavailable (no mount(8) in the image)\" >&2\n")
        sb.append("else\n")
        sb.append("    PROP_SELF=yes\n")
        sb.append("    if mountpoint -q \"\$ROOT\" 2>/dev/null; then PROP_SELF=no\n")
        sb.append("    else mount --bind \"\$ROOT\" \"\$ROOT\" 2>/dev/null || true\n")
        sb.append("    fi\n")
        sb.append("    chroot \"\$ROOT\" \"\$PROP_MOUNT\" --make-rslave / 2>/dev/null\n")
        sb.append("    PROP_RC=\$?\n")
        sb.append("    if [ \"\$PROP_RC\" -ne 0 ]; then\n")
        sb.append("        echo \"dsh-plan: mount-propagation=failed (mount --make-rslave rc=\$PROP_RC; ")
        sb.append("mounts may leak into the host namespace)\" >&2\n")
        sb.append("    elif [ \"\$PROP_SELF\" = \"no\" ]; then\n")
        sb.append("        echo \"dsh-plan: mount-propagation=already-private (\$ROOT was a mount point)\" >&2\n")
        sb.append("    else\n")
        sb.append("        echo \"dsh-plan: mount-propagation=rslave\" >&2\n")
        sb.append("    fi\n")
        sb.append("fi\n")
        return sb.toString()
    }

    /**
     * Shell lines that give the image its **own** `/dev`, `/proc` and `/sys`, and first
     * break mount propagation ([propagationScript]).
     *
     * Shared by the launcher ([rootScript]) and the bootstrap probe
     * (`Bootstrap.runInChroot`), so a probe can never prove a layout the real launch
     * does not produce. The caller must define `ROOT` (the mounted userland) beforehand;
     * every step is best effort except the private `/dev` tmpfs, which is reported but
     * never fatal — a hardening detail is not a reason to refuse to start.
     *
     * `/dev` is a 2 MiB tmpfs with `mknod`-created character devices instead of a bind
     * of the host tree: the guest gets null/zero/full/random/urandom/tty and its own
     * devpts + shm, and nothing else (no block devices, no framebuffer, no host pty).
     * `mknod` is allowed because this script runs as root; if SELinux denies it the
     * script binds that one host node, which exposes a single character device.
     *
     * `/proc` is a fresh procfs. Inside a private pid namespace (`unshare -m -p -f`)
     * pid 1 is the harness itself, so `/proc/1/root` points at our own root, not the
     * host's. Without the pid namespace the mount still succeeds but exposes host pids;
     * that case is logged as `dsh-plan: proc-ns=host` and warned about in the UI.
     */
    fun pseudoFsScript(): String {
        val sb = StringBuilder(2048)
        sb.append(propagationScript())
        sb.append("mkdirp \"\$ROOT/dev\" \"\$ROOT/proc\" \"\$ROOT/sys\" \"\$ROOT/tmp\"\n")
        sb.append("chmod 1777 \"\$ROOT/tmp\" 2>/dev/null || true\n")
        sb.append("# Private /dev: empty tmpfs, then only the character devices a userland needs.\n")
        sb.append("if mountpoint -q \"\$ROOT/dev\" 2>/dev/null; then\n")
        sb.append("    echo \"dsh-plan: dev=already-mounted\" >&2\n")
        sb.append("elif mount -t tmpfs -o mode=0755,size=2m tmpfs \"\$ROOT/dev\" 2>/dev/null; then\n")
        sb.append("    mkdirp \"\$ROOT/dev/pts\" \"\$ROOT/dev/shm\"\n")
        for ((name, numbers) in MINIMAL_DEV_NODES) {
            val (major, minor) = numbers
            sb.append("    mknod \"\$ROOT/dev/").append(name).append("\" c ").append(major)
                .append(' ').append(minor)
                .append(" 2>/dev/null || mount --bind /dev/").append(name)
                .append(" \"\$ROOT/dev/").append(name).append("\" 2>/dev/null || true\n")
        }
        sb.append("    mount -t devpts -o mode=0620,ptmxmode=0666 devpts \"\$ROOT/dev/pts\" ")
            .append("2>/dev/null || true\n")
        sb.append("    mount -t tmpfs -o mode=1777,size=64m tmpfs \"\$ROOT/dev/shm\" ")
            .append("2>/dev/null || true\n")
        // The fd symlinks every shell and every C library expects to find.
        for (fd in listOf("stdin" to 0, "stdout" to 1, "stderr" to 2)) {
            sb.append("    ln -sf /proc/self/fd/").append(fd.second)
                .append(" \"\$ROOT/dev/").append(fd.first).append("\" 2>/dev/null || true\n")
        }
        sb.append("    echo \"dsh-plan: dev=minimal\" >&2\n")
        sb.append("else\n")
        sb.append("    echo \"dsh-plan: dev=unavailable (tmpfs mount failed)\" >&2\n")
        sb.append("fi\n")
        sb.append("# Private procfs: /proc/1/root is the harness itself only in a private pid ns.\n")
        sb.append("mountpoint -q \"\$ROOT/proc\" 2>/dev/null || mount -t proc proc \"\$ROOT/proc\" ")
            .append("2>/dev/null || echo \"dsh-plan: procfs mount failed\" >&2\n")
        sb.append("# sysfs is bound read-only: it needs to exist for node, nothing may change it.\n")
        sb.append("mountpoint -q \"\$ROOT/sys\" 2>/dev/null || mount -o ro --bind /sys \"\$ROOT/sys\" ")
            .append("2>/dev/null || mount --bind /sys \"\$ROOT/sys\" 2>/dev/null || true\n")
        return sb.toString()
    }

    /**
     * Turns [readOnlyDsts] into real read-only mounts, after every bind is in place.
     *
     * toybox `mount(8)` cannot do it: `mount -o remount,ro,bind <dst>` remounts the
     * underlying *filesystem* and fails with EBUSY (Android mounts are not
     * remountable from an app namespace), and `mount --bind -o ro` silently drops
     * the flag. The guest Debian userland ships util-linux mount(8), whose
     * `mount --bind -o ro <p> <p>` performs a single `mount(2)` with
     * `MS_BIND|MS_RDONLY` and therefore gets a genuinely read-only view of the very
     * same directory (a self-bind: nothing moves, only the flags change).
     *
     * It runs inside the image (`chroot "$ROOT"`), because there the destination is
     * already the guest path. If the image has no mount(8) or the call fails, the
     * launch continues and says so once - a writable view is a hardening detail,
     * never a reason to refuse to start the harness.
     */
    private fun appendReadOnlyPass(sb: StringBuilder, readOnlyDsts: List<String>) {
        if (readOnlyDsts.isEmpty()) return
        sb.append("# Read-only pass: make the read-only binds actually read-only.\n")
        sb.append("RO_MOUNT=\n")
        sb.append("if [ -x \"\$ROOT/usr/bin/mount\" ]; then RO_MOUNT=/usr/bin/mount\n")
        sb.append("elif [ -x \"\$ROOT/bin/mount\" ]; then RO_MOUNT=/bin/mount\n")
        sb.append("fi\n")
        sb.append("if [ -z \"\$RO_MOUNT\" ]; then\n")
        sb.append("    note \"warning: the userland has no mount(8); read-only views stay writable\"\n")
        sb.append("else\n")
        sb.append("    RO_FAIL=0\n")
        for (dst in readOnlyDsts) {
            val q = shQuote(dst)
            sb.append("    if [ -e \"\$ROOT\"").append(q).append(" ]; then chroot \"\$ROOT\" \"\$RO_MOUNT\" ")
                .append("--bind -o ro ").append(q).append(' ').append(q)
                .append(" 2>/dev/null || RO_FAIL=1; fi\n")
        }
        sb.append("    [ \"\$RO_FAIL\" = 0 ] || note \"warning: read-only views stayed writable ")
        sb.append("(mount --bind -o ro failed)\"\n")
        sb.append("fi\n")
        sb.append('\n')
    }

    /**
     * The host proot binary: `<filesDir>/proot/bin/proot`. Only the non-root
     * fallback path uses it.
     */
    fun prootBinary(spec: HarnessSpec): String {
        if (spec.prootBin.isNotBlank()) return spec.prootBin
        val workRoot = File(spec.rootfsDir).parentFile ?: File(spec.rootfsDir)
        return File(File(File(workRoot, "proot"), "bin"), "proot").absolutePath
    }

    /** The empty stand-in directory used by proot mode. Created on demand. */
    fun emptyDir(spec: HarnessSpec): File {
        val workRoot = File(spec.rootfsDir).parentFile ?: File(spec.rootfsDir)
        val dir = File(workRoot, EMPTY_DIR)
        runCatching { dir.mkdirs() }
        return dir
    }

    /**
     * Single-quote [value] for `sh -c`. `su -c` receives one shell string, so
     * every argument of the launch command line has to survive one extra parse.
     */
    fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    // --------------------------------------------------------------- helpers

    private class MountStep(
        val depth: Int,
        val kind: Int,
        val key: String,
        val mask: MountOp? = null,
        val bind: MountOp.Bind? = null,
    )

    /**
     * Character devices a Linux userland actually needs, as `name to (major, minor)`.
     *
     * Only these are created in the guest's own `/dev`; nothing else from the host is
     * exposed, so there is no block device, no framebuffer and no host `/dev/pts`
     * inside the image. `mknod` needs root, which is the privilege this path already
     * runs with; if SELinux denies it the script falls back to binding that one host
     * node, which is still just a character device.
     */
    private val MINIMAL_DEV_NODES = listOf(
        "null" to (1 to 3),
        "zero" to (1 to 5),
        "full" to (1 to 7),
        "random" to (1 to 8),
        "urandom" to (1 to 9),
        "tty" to (5 to 0),
    )

    private fun MountOp.dstOf(): String = when (this) {
        is MountOp.Mask -> dst
        is MountOp.Hide -> dst
        is MountOp.Bind -> dst
    }

    private fun MountOp.childrenOf(): List<*> = when (this) {
        is MountOp.Hide -> maskedChildren
        else -> emptyList<String>()
    }
}
