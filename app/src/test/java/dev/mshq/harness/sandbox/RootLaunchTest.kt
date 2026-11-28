package dev.mshq.harness.sandbox

import dev.mshq.harness.HarnessSpec
import dev.mshq.harness.MountOp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Unit tests for the two launchers the app can build.
 *
 * The root path is the one that works on the tested Android 16 device (proot cannot
 * `execve` a guest binary there), so its shape is pinned here: a single `su -c` string
 * that creates a private mount namespace, applies the scope mounts **inside the
 * rootfs image**, and then `exec chroot <rootfs> ...`.
 */
class RootLaunchTest {

    private val rootfs = "/data/user/0/dev.mshq.harness.debug/files/rootfs"

    private val spec = HarnessSpec(
        host = "127.0.0.1",
        port = 7801,
        rootfsDir = rootfs,
        homeDir = "/data/user/0/dev.mshq.harness/files/dsh-home",
        nodeBin = "$rootfs/usr/local/node/bin/node",
        dshEntry = "$rootfs/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js",
    )

    private val ops = listOf(
        MountOp.Bind(src = rootfs, dst = "/data/user/0/dev.mshq.harness/files", readOnly = true),
        MountOp.Bind(src = "/storage/emulated/0/DCIM", dst = "/storage/emulated/0/DCIM"),
        MountOp.Hide("/storage/emulated/0", maskedChildren = listOf("/storage/emulated/0/DCIM")),
        MountOp.Mask("/data/local"),
    )

    // ------------------------------------------------------------- root script

    @Test
    fun `root script mounts every destination inside the image`() {
        val script = MountPlan.rootScript(ops, spec)
        assertTrue(script.contains("ROOT='$rootfs'"))
        // Binds: host source untouched, destination prefixed with the image root.
        assertTrue(script.contains("S='/storage/emulated/0/DCIM'"))
        assertTrue(script.contains("T='$rootfs/storage/emulated/0'"))
        assertTrue(script.contains("T='$rootfs/data/user/0/dev.mshq.harness/files'"))
        // Masks: the tmpfs / /dev/null decision is made at run time inside the image.
        assertTrue(script.contains("T='$rootfs/storage/emulated/0'"))
        assertTrue(script.contains("T='$rootfs/data/local'"))
        assertTrue(script.contains("mount -t tmpfs"))
        assertTrue(script.contains("mount --bind /dev/null"))
    }

    @Test
    fun `root script keeps the pseudo filesystems the harness needs`() {
        val script = MountPlan.rootScript(ops, spec)
        // Private /dev: tmpfs + mknod, not a bind of the host tree.
        assertTrue(script.contains("mount -t tmpfs -o mode=0755,size=2m tmpfs \"\$ROOT/dev\""))
        assertTrue(script.contains("mknod \"\$ROOT/dev/null\" c 1 3"))
        assertFalse(script.contains("mount --bind /dev \"\$ROOT/dev\""))
        assertTrue(script.contains("mount --bind /sys \"\$ROOT/sys\""))
        assertTrue(script.contains("mount -t proc proc \"\$ROOT/proc\""))
        // The userland's /tmp must be world-writable inside the image.
        assertTrue(script.contains("chmod 1777 \"\$ROOT/tmp\""))
        // Propagation: the userland mount(8) does it through chroot, because the image root
        // has to be a mount point first (toybox mount has no propagation options at all).
        val selfBind = script.indexOf("mount --bind \"\$ROOT\" \"\$ROOT\"")
        val rslave = script.indexOf("chroot \"\$ROOT\" \"\$PROP_MOUNT\" --make-rslave /")
        val guard = script.indexOf("mountpoint -q \"\$ROOT\" 2>/dev/null")
        assertTrue("the self-bind must be guarded by mountpoint(1)", guard in 1 until selfBind)
        assertTrue("the self-bind must precede the --make-rslave call", selfBind in 1 until rslave)
        // Working directory is set before handing over to `chroot`.
        assertTrue(script.contains("cd \"\$ROOT/work\""))
    }

    @Test
    fun `propagation is broken before anything is mounted`() {
        val script = MountPlan.rootScript(ops, spec)
        val selfBind = script.indexOf("mount --bind \"\$ROOT\" \"\$ROOT\"")
        val rslave = script.indexOf("chroot \"\$ROOT\" \"\$PROP_MOUNT\" --make-rslave /")
        assertTrue("the propagation break is missing", rslave > 0)
        assertTrue("the self-bind must precede the propagation break", selfBind in 1 until rslave)
        // Every other mount in the script must come *after* the propagation break: a mount
        // created before it is copied into the init mount namespace and stays on the device.
        val mounts = Regex("(?<!make-)\\bmount (--bind|-t|-o)").findAll(script)
            .map { it.range.first }
            .filter { it != selfBind }
            .toList()
        assertTrue("expected the pseudo filesystems and the plan mounts", mounts.isNotEmpty())
        for (at in mounts) assertTrue("a mount precedes the propagation break", at > rslave)
        // The dead toybox line silently did nothing, so it must not come back.
        assertFalse(script.contains("make-rslave / 2>/dev/null || true"))
    }

    @Test
    fun `root script applies ancestors before children`() {
        val script = MountPlan.rootScript(ops, spec)
        val parent = script.indexOf("T='$rootfs/storage/emulated/0'")
        val child = script.indexOf("T='$rootfs/storage/emulated/0/DCIM'")
        assertTrue("parent mask must come first", parent in 0 until child)
    }

    @Test
    fun `root script skips the literal root bind`() {
        val script = MountPlan.rootScript(listOf(MountOp.Bind(src = "/", dst = "/")), spec)
        assertFalse(script.contains("S='/'"))
    }

    @Test
    fun `root script fails loudly only for masks`() {
        val script = MountPlan.rootScript(ops, spec)
        // A mask that cannot be created must abort the launch...
        assertTrue(script.contains("fail \"cannot mask"))
        // ...while a failed bind is only a warning.
        assertTrue(script.contains("warning: bind"))
        assertTrue(script.contains("fail \"cannot enter the userland\""))
    }

    @Test
    fun `read-only binds are flipped by the guest mount after every bind`() {
        val script = MountPlan.rootScript(ops, spec)
        val roPass = script.indexOf("--bind -o ro")
        assertTrue("the read-only pass must exist", roPass > 0)
        // It has to come last: a bind made after the pass would stack a writable
        // mount over the read-only one.
        val lastBind = script.lastIndexOf("mount --bind \"\$S\" \"\$T\"")
        assertTrue("ro pass must follow every bind", roPass > lastBind)
        // toybox cannot do this on Android; the pass runs the guest's mount(8).
        assertTrue(script.contains("RO_MOUNT="))
        assertTrue(script.contains("chroot \"\$ROOT\" \"\$RO_MOUNT\""))
        // The work root is the one the agent can otherwise modify.
        assertTrue(
            script.contains(
                "--bind -o ro '/data/user/0/dev.mshq.harness/files' " +
                    "'/data/user/0/dev.mshq.harness/files'",
            ),
        )
        // Exactly one non-alarming warning, not one per bind.
        assertEquals(1, Regex("read-only views stayed writable").findAll(script).count())
        // No shell `remount` attempt is generated any more: it can only fail.
        assertFalse(script.contains("remount,ro,bind"))
    }

    @Test
    fun `root script keeps every bind writable when no read-only bind exists`() {
        val script = MountPlan.rootScript(
            listOf(MountOp.Bind(src = "/storage/emulated/0", dst = "/sdcard")),
            spec,
        )
        assertFalse("no ro pass without ro binds", script.contains("RO_MOUNT="))
    }

    @Test
    fun `root script single-quotes paths with spaces`() {
        val spaced = HarnessSpec(
            host = "127.0.0.1",
            port = 7801,
            rootfsDir = "/data/user/0/dev.mshq.harness/files/rootfs",
            homeDir = "/data/user/0/dev.mshq.harness/files/dsh home",
            nodeBin = "/data/user/0/dev.mshq.harness/files/rootfs/usr/local/node/bin/node",
            dshEntry = "/data/user/0/dev.mshq.harness/files/rootfs/opt/dsh/lib/bin.js",
        )
        val script = MountPlan.rootScript(
            listOf(MountOp.Bind(src = "/sdcard/my files", dst = "/home/dsh/my files")),
            spaced,
        )
        assertTrue(script.contains("S='/sdcard/my files'"))
        assertTrue(script.contains("T='/data/user/0/dev.mshq.harness/files/rootfs/home/dsh/my files'"))
    }

    // ----------------------------------------------------------------- argv

    @Test
    fun `root argv is one su command with unshare and chroot`() {
        val plan = rootPlan()
        val argv = Sandbox.argv(plan, spec, suPath = SU)

        assertEquals(listOf(SU, "-c"), argv.take(2))
        val command = argv[2]
        assertTrue(command.startsWith("exec unshare -m -- /system/bin/sh -c "))
        // Inside the `su -c` string the inner script is single-quoted, so its own
        // quotes appear escaped; compare against the unescaped text.
        val inner = unquote(command)
        assertTrue("no chroot in: $inner", inner.contains("exec chroot '$rootfs'"))
        // The guest command line is inside the same shell string and keeps guest paths.
        assertTrue(inner.contains("/usr/bin/env"))
        assertTrue(inner.contains("'/usr/bin/env' '-i'"))
        assertTrue(inner.contains("HOME=/home/dsh"))
        assertTrue(inner.contains("DSH_HOME=/home/dsh/.dsh"))
        assertTrue(inner.contains("'/usr/local/node/bin/node'"))
        assertTrue(inner.contains("'/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js'"))
        assertTrue(
            "the web arguments must be quoted one by one",
            inner.contains("'web' '--host' '127.0.0.1' '--port' '7801' '--no-open'"),
        )
        // proot is not part of the root path at all.
        assertFalse(command.contains("--link2symlink"))
        assertFalse(command.contains("proot"))
    }

    @Test
    fun `root argv never leaks host-only variables into the guest`() {
        val plan = rootPlan()
        val command = Sandbox.argv(plan, spec, suPath = SU)[2]
        assertFalse(command.contains("LD_LIBRARY_PATH="))
        assertFalse(command.contains("PROOT_TMP_DIR="))
        assertFalse(command.contains("DSH_INTERNAL_"))
    }

    @Test
    fun `root argv single-quotes the inner script`() {
        val plan = rootPlan()
        val command = Sandbox.argv(plan, spec, suPath = SU)[2]
        // The whole mount script plus the chroot hand-over is one quoted argument to
        // `sh -c`, so nothing in it can be re-split by the outer shell.
        val prefix = "exec unshare -m -- /system/bin/sh -c '"
        assertTrue("unexpected prefix: $command", command.startsWith(prefix))
        assertTrue("the quoted argument must be closed", command.endsWith("'"))
        assertTrue(command.contains("dsh-mount"))
        assertTrue(command.substring(prefix.length, command.length - 1).isNotEmpty())
    }

    @Test
    fun `proot argv stays the fallback launcher`() {
        val env = Sandbox.buildEnv(dev.mshq.harness.AppSettings(), spec)
        val args = Sandbox.buildProotArgs(spec, ops, asRoot = false, env = env)
        val plan = dev.mshq.harness.LaunchPlan(
            prootArgs = args,
            env = env,
            suWrapped = false,
            visibleRoots = emptyList(),
            hiddenRoots = emptyList(),
        )
        val argv = Sandbox.argv(plan, spec)
        assertTrue(argv.first().endsWith("proot" + File.separator + "bin" + File.separator + "proot"))
        assertTrue(argv.contains("-r"))
        assertTrue(argv.contains(rootfs))
        assertTrue(argv.contains("--link2symlink"))
        assertTrue(argv.contains("--no-open"))
        assertTrue(argv.joinToString(" ").contains("HOME=/home/dsh"))
        // Host-only variables configure proot, not the guest.
        assertFalse(argv.joinToString(" ").contains("LD_LIBRARY_PATH="))
        assertFalse(argv.joinToString(" ").contains("PROOT_TMP_DIR="))
    }

    @Test
    fun `guest command maps the node and entry paths into the userland`() {
        val env = Sandbox.buildEnv(dev.mshq.harness.AppSettings(), spec)
        val command = Sandbox.buildGuestCommand(spec, env)
        assertEquals("/usr/bin/env", command[0])
        assertEquals("-i", command[1])
        assertTrue(command.contains("/usr/local/node/bin/node"))
        assertTrue(command.contains("/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js"))
        assertEquals("--no-open", command.last())
        assertNull(command.firstOrNull { it.startsWith("DSH_INTERNAL_") })
    }

    @Test
    fun `chroot script mounts the persistent app-private dirs at guest paths`() {
        val files = "/data/user/0/dev.mshq.harness.debug/files"
        val ops = listOf(
            MountOp.Bind(src = "$files/dsh-home", dst = "/home/dsh"),
            MountOp.Bind(src = "$files/dsh-home", dst = "/root"),
            MountOp.Bind(src = "$files/dsh-home/workspace", dst = "/work"),
            MountOp.Bind(src = "$files/tmp", dst = "/tmp"),
            MountOp.Bind(src = "$files/logs", dst = "/var/log/dsh"),
            MountOp.Bind(src = "$files/cache", dst = "/var/cache/dsh"),
        )
        val script = MountPlan.rootScript(ops, spec)

        // Every destination is a path *inside the image*: the harness runs chrooted, so
        // a mount at a host path would be invisible to it.
        for (dst in listOf("/home/dsh", "/root", "/work", "/tmp", "/var/log/dsh", "/var/cache/dsh")) {
            assertTrue(
                "guest destination $dst must be realised inside the image:\n$script",
                script.contains("T='$rootfs$dst'"),
            )
        }
        // ...and the sources stay the host tree under <filesDir>, which a re-install
        // of the image does not touch.
        for (src in listOf("$files/dsh-home", "$files/dsh-home/workspace", "$files/tmp", "$files/logs", "$files/cache")) {
            assertTrue("host source $src must be bound as-is", script.contains("S='$src'"))
        }
    }

    @Test
    fun `root argv uses the resolved su binary, not a guess`() {
        val argv = Sandbox.argv(rootPlan(), spec, suPath = "/system/xbin/su")

        assertEquals("/system/xbin/su", argv.first())
        assertEquals("-c", argv[1])
    }

    @Test
    fun `root argv refuses to invent su when the binary is gone`() {
        // The old code substituted the literal "su" here, which turned "root manager
        // disabled" into ProcessBuilder's "Cannot run program su" much later. A plan
        // that needs root and has no su must fail with the reason.
        val error = runCatching { Sandbox.argv(rootPlan(), spec, suPath = null) }.exceptionOrNull()

        assertNotNull("a root plan without su must not build a command line", error)
        assertTrue(error is IllegalStateException)
        assertTrue(
            "message should name su: ${error?.message}",
            error?.message.orEmpty().contains("su"),
        )
    }

    // --------------------------------------------------------------- helpers

    private companion object {
        /** Test stand-in for the probe: nothing else here needs a real `su`. */
        const val SU = "/system/bin/su"
    }

    /**
     * The inner script is itself single-quoted into `su -c "..."`, so every quote it
     * contains appears as the POSIX `'\''` escape. Undo that to compare text.
     */
    private fun unquote(text: String): String = text.replace("'\\''", "'")

    /** [MountPlan.shQuote] output for [value], as it appears inside the outer argv. */
    private fun escaped(value: String): String = "'\\''" + value + "'\\''"

    private fun rootPlan(): dev.mshq.harness.LaunchPlan {
        val env = Sandbox.buildEnv(dev.mshq.harness.AppSettings(), spec)
        env[Sandbox.INTERNAL_MOUNT_SCRIPT] = MountPlan.rootScript(ops, spec)
        return dev.mshq.harness.LaunchPlan(
            prootArgs = emptyList(),
            env = env,
            suWrapped = true,
            visibleRoots = listOf("/storage/emulated/0"),
            hiddenRoots = listOf("/data/local"),
        )
    }
}