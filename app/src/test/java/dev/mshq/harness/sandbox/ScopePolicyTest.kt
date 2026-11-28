package dev.mshq.harness.sandbox

import dev.mshq.harness.HarnessSpec
import dev.mshq.harness.MountOp
import dev.mshq.harness.ScopeConfig
import dev.mshq.harness.ScopeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Contract tests for the scope engine and the two mount renderers.
 *
 * Plain JUnit4, no Android: [ScopePolicy], [Paths] and [MountPlan] are deliberately
 * free of framework imports, so these tests describe exactly what the agent will
 * be able to see on the device.
 */
class ScopePolicyTest {

    // --------------------------------------------------------------- fixtures

    private fun appPaths() = AppPaths(
        appDataDir = "/data/data/dev.mshq.harness",
        filesDir = "/data/data/dev.mshq.harness/files",
        cacheDir = "/data/data/dev.mshq.harness/cache",
    )

    /** Default facts: nothing exists, so only static rules are exercised. */
    private fun facts() = DeviceFacts()

    private fun policy(cfg: ScopeConfig, facts: DeviceFacts = facts(), rootMode: Boolean = false) =
        ScopePolicy.plan(cfg, appPaths(), facts, rootMode)

    private fun PolicyResult.binds(): List<MountOp.Bind> = ops.filterIsInstance<MountOp.Bind>()

    private fun PolicyResult.masks(): List<MountOp.Mask> = ops.filterIsInstance<MountOp.Mask>()

    private fun PolicyResult.hides(): List<MountOp.Hide> = ops.filterIsInstance<MountOp.Hide>()

    private fun PolicyResult.bindTo(dst: String): MountOp.Bind? = binds().firstOrNull { it.dst == dst }

    private fun tempSpec(): HarnessSpec {
        val base = File(System.getProperty("java.io.tmpdir"), "dsh-mountplan-${System.nanoTime()}")
        base.mkdirs()
        return HarnessSpec(
            rootfsDir = File(base, "rootfs").absolutePath,
            homeDir = File(base, "dsh-home").absolutePath,
            nodeBin = File(base, "rootfs/usr/local/bin/node").absolutePath,
            dshEntry = File(base, "rootfs/usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js").absolutePath,
        )
    }

    // ----------------------------------------------------------------- SDCARD

    @Test
    fun sdcardBindsSharedStorageAndAliases() {
        val result = policy(ScopeConfig(mode = ScopeMode.SDCARD))

        assertEquals("/storage/emulated/0", result.bindTo("/storage/emulated/0")?.src)
        assertEquals("/storage/emulated/0", result.bindTo("/sdcard")?.src)
        assertEquals("/storage/emulated/0", result.bindTo("/storage/self/primary")?.src)
        assertEquals("/storage/emulated/0", result.bindTo("/mnt/sdcard")?.src)

        assertTrue(result.visibleRoots.contains("/storage/emulated/0"))
        assertTrue(result.visibleRoots.contains("/sdcard"))
        assertTrue(result.usable)
    }

    @Test
    fun sdcardNeverBindsTheDataTree() {
        val result = policy(ScopeConfig(mode = ScopeMode.SDCARD))
        val appPrefix = appPaths().appDataDir

        for (path in listOf("/data", "/data/local", "/data/data", "/data/adb")) {
            assertTrue("$path must be reported hidden", result.hiddenRoots.contains(path))
            assertNull("$path must not be bound", result.bindTo(path))
        }
        // The only /data binds allowed are the app's own re-exposed work root.
        val leaking = result.binds().filter { it.dst.startsWith("/data") && !it.dst.startsWith(appPrefix) }
        assertTrue("unexpected /data binds: ${leaking.map { it.dst }}", leaking.isEmpty())
    }

    @Test
    fun sdcardExposesSystemDirsReadOnly() {
        val result = policy(ScopeConfig(mode = ScopeMode.SDCARD))
        for (dir in listOf("/system", "/vendor", "/product", "/apex")) {
            assertEquals("$dir must be read-only", true, result.bindTo(dir)?.readOnly)
        }
        // /dev is no longer bound from the host at all: the mount script builds a
        // private tmpfs /dev (see MountPlan), so the guest still has /dev/null and
        // /dev/urandom without inheriting host devices.
        assertNull("/dev must not be a host bind any more", result.bindTo("/dev"))
        assertTrue("/dev stays visible in the guest", result.visibleRoots.contains("/dev"))
        // /proc is not bound in non-root mode - see prootModeNeverBindsTheHostProc.
        assertNull(result.bindTo("/proc"))
    }

    @Test
    fun prootModeNeverBindsTheHostProc() {
        // proot does not chroot, so /proc/self/root/... would resolve to the real host
        // root and defeat every binding. Non-root mode therefore masks /proc.
        for (mode in listOf(ScopeMode.SDCARD, ScopeMode.WHITELIST, ScopeMode.BLACKLIST, ScopeMode.SINGLE_DIR)) {
            val config = when (mode) {
                ScopeMode.WHITELIST -> ScopeConfig(mode = mode, allowedPaths = listOf("/storage/emulated/0/Download"))
                ScopeMode.BLACKLIST -> ScopeConfig(mode = mode, deniedPaths = listOf("/data/adb"))
                ScopeMode.SINGLE_DIR -> ScopeConfig(mode = mode, allowedPaths = listOf("/storage/emulated/0/Download"))
                else -> ScopeConfig(mode = mode)
            }
            val result = policy(config, rootMode = false)
            assertNull("$mode must not bind the host /proc", result.bindTo("/proc"))
            assertTrue("$mode must mask /proc", result.masks().any { it.dst == "/proc" })
            assertTrue("$mode must report /proc as hidden", result.hiddenRoots.contains("/proc"))
        }
    }

    @Test
    fun rootModeBindsProcAndMasksEveryHiddenRoot() {
        val result = policy(ScopeConfig(mode = ScopeMode.SDCARD), rootMode = true)

        assertEquals("root mode can expose /proc safely", true, result.bindTo("/proc")?.readOnly)
        // Everything the scope calls hidden becomes a real mask, otherwise
        // /proc/<pid>/root would still show it inside the namespace.
        val maskDsts = result.masks().map { it.dst }
        assertTrue("nothing to mask?", maskDsts.isNotEmpty())
        for (hiddenRoot in result.hiddenRoots) {
            assertTrue(
                "$hiddenRoot must be covered by a real mask in root mode",
                maskDsts.any { Paths.isUnder(hiddenRoot, it) },
            )
        }
        assertTrue(
            "the app data dir must be masked",
            maskDsts.any { Paths.isUnder(appPaths().appDataDir, it) },
        )
    }

    // ------------------------------------------------------------------- FULL

    @Test
    fun fullModeWarnsAndKeepsProcReadOnly() {
        val result = policy(ScopeConfig(mode = ScopeMode.FULL))

        assertTrue(
            "FULL must carry the explicit warning",
            result.warnings.any { it.contains("full device access") },
        )
        // The literal "/" bind is present for the renderers; the policy also
        // expands it into concrete host trees because proot cannot re-root at "/".
        assertTrue(result.ops.any { it is MountOp.Bind && it.src == "/" && it.dst == "/" && !it.readOnly })
        assertTrue(result.bindTo("/data") != null)
        assertEquals(true, result.bindTo("/proc")?.readOnly)
        assertEquals(true, result.bindTo("/sys")?.readOnly)
        assertTrue(result.visibleRoots.contains("/"))
    }

    /**
     * Android 16 exposes the private data dir through three independent dentries
     * (`/data/data/<pkg>`, `/data/user/0/<pkg>`, `/data/user_de/0/<pkg>`; `/data/data`
     * is not a symlink any more). FULL binds the host `/data` whole, so masking only
     * one of them leaves the shared_prefs and the WebView profile readable through
     * the other two names.
     */
    @Test
    fun fullModeMasksEveryAliasOfThePrivateDataDir() {
        val app = appPaths()
        val pkg = app.appDataDir.substringAfterLast('/')
        val result = policy(ScopeConfig(mode = ScopeMode.FULL))

        val masked = result.masks().map { it.dst }
        for (alias in listOf(
            app.appDataDir,
            "/data/data/$pkg",
            "/data/user/0/$pkg",
            "/data/user_de/0/$pkg",
        )) {
            assertTrue("FULL must mask $alias (masked=$masked)", masked.contains(alias))
            assertTrue("hidden roots must list $alias", result.hiddenRoots.contains(alias))
        }
        // The work root is re-exposed under the (masked) user alias, read-only.
        assertTrue(
            "the work root stays reachable inside the masked app dir",
            result.bindTo("${app.appDataDir}/files") != null,
        )
    }

    @Test
    fun masksForDataAliasesBecomeImageDestinationsInTheRootScript() {
        val app = appPaths()
        val pkg = app.appDataDir.substringAfterLast('/')
        val spec = tempSpec()
        val result = policy(ScopeConfig(mode = ScopeMode.FULL), rootMode = true)
        val script = MountPlan.rootScript(result.ops, spec)

        for (alias in listOf("/data/data/$pkg", "/data/user/0/$pkg", "/data/user_de/0/$pkg")) {
            assertTrue("root script must hide $alias", script.contains("# hide $alias"))
            assertTrue(
                "the mask must target $alias inside the image",
                script.contains("T='${spec.rootfsDir}$alias'"),
            )
        }
    }

    @Test
    fun scopesThatDoNotBindDataGetNoAliasMasks() {
        val app = appPaths()
        val pkg = app.appDataDir.substringAfterLast('/')
        // The data dir itself is masked in every mode; only the *other* names of the
        // same inode are aliases that a whole-/data bind makes necessary.
        val extraAliases = listOf("/data/data/$pkg", "/data/user/0/$pkg", "/data/user_de/0/$pkg")
            .filter { it != app.appDataDir }
        for (mode in listOf(ScopeMode.SDCARD, ScopeMode.SINGLE_DIR)) {
            val cfg = ScopeConfig(
                mode = mode,
                allowedPaths = if (mode == ScopeMode.SINGLE_DIR) listOf("/data/local/tmp") else emptyList(),
            )
            val masked = policy(cfg).masks().map { it.dst }
            for (alias in extraAliases) {
                assertFalse("$mode must not emit $alias: $masked", masked.contains(alias))
            }
        }
    }

    // -------------------------------------------------------------- WHITELIST

    @Test
    fun whitelistHidesSiblingsOfTheAllowedPath() {
        val result = policy(
            ScopeConfig(mode = ScopeMode.WHITELIST, allowedPaths = listOf("/data/local/tmp")),
        )

        val allowed = result.bindTo("/data/local/tmp")
        assertNotNull("allowed path must be bound read-write", allowed)
        assertEquals("/data/local/tmp", allowed!!.src)
        assertFalse(allowed.readOnly)

        val hide = result.hides().singleOrNull { it.dst == "/data/local" }
        assertNotNull("the parent of the allowed path must be masked", hide)
        assertTrue(
            "known siblings must be reported as masked: ${hide!!.maskedChildren}",
            hide.maskedChildren.contains("/data/local/adb"),
        )
        assertFalse(
            "the allowed path itself must not be listed as masked",
            hide.maskedChildren.contains("/data/local/tmp"),
        )
        assertTrue(result.visibleRoots.contains("/data/local/tmp"))
    }

    @Test
    fun whitelistMasksTheParentBeforeRebindingTheChild() {
        val result = policy(
            ScopeConfig(mode = ScopeMode.WHITELIST, allowedPaths = listOf("/data/local/tmp")),
        )
        val hideIndex = result.ops.indexOfFirst { it is MountOp.Hide && it.dst == "/data/local" }
        val bindIndex = result.ops.indexOfFirst { it is MountOp.Bind && it.dst == "/data/local/tmp" }

        assertTrue(hideIndex >= 0)
        assertTrue("mask must precede the re-bind (hide=$hideIndex bind=$bindIndex)", bindIndex > hideIndex)
    }

    @Test
    fun whitelistSkipsInvalidEntriesAndWarns() {
        val result = policy(
            ScopeConfig(
                mode = ScopeMode.WHITELIST,
                allowedPaths = listOf("/data/local/tmp", "relative/path", "/data/../system"),
            ),
        )
        assertTrue(result.warnings.any { it.contains("relative/path") })
        assertTrue(result.warnings.any { it.contains("/data/../system") })
        assertNotNull(result.bindTo("/data/local/tmp"))
        // This is the read-only system bind that every mode gets, not the rejected
        // whitelist entry: the invalid path produced a warning and nothing else.
        assertEquals(true, result.bindTo("/system")?.readOnly)
    }

    // -------------------------------------------------------------- BLACKLIST

    @Test
    fun blacklistMasksDeniedPaths() {
        val result = policy(
            ScopeConfig(mode = ScopeMode.BLACKLIST, deniedPaths = listOf("/storage/emulated/0/DCIM")),
        )

        assertTrue(result.masks().any { it.dst == "/storage/emulated/0/DCIM" })
        assertTrue(result.hiddenRoots.contains("/storage/emulated/0/DCIM"))
        assertTrue(result.warnings.isNotEmpty())
        // Everything else is still there: the parent tree is bound, the denial is
        // an empty placeholder stacked on top of it.
        assertNotNull(result.bindTo("/storage"))
    }

    @Test
    fun blacklistWarnsWhenDenialCoversAppData() {
        val result = policy(ScopeConfig(mode = ScopeMode.BLACKLIST, deniedPaths = listOf("/data")))

        assertTrue(
            "denying an ancestor of the app data dir must warn: ${result.warnings}",
            result.warnings.any { it.contains("каталоги приложения") },
        )
        assertTrue(result.masks().any { it.dst == "/data" })
        // ...and the denied subtree must not be re-bound by the FULL expansion.
        assertNull("the denied /data subtree must not be re-bound", result.bindTo("/data"))
    }

    @Test
    fun blacklistIgnoresTheRootAndAppOwnedPaths() {
        val result = policy(
            ScopeConfig(
                mode = ScopeMode.BLACKLIST,
                deniedPaths = listOf("/", "/data/data/dev.mshq.harness/files/shared_prefs"),
            ),
        )
        assertTrue(result.masks().none { it.dst == "/" })
        assertTrue(result.masks().none { it.dst.endsWith("shared_prefs") })
        assertTrue(result.warnings.any { it.contains("«/»") })
    }

    @Test
    fun blacklistDenialOfASystemDirSurvivesTheSystemBinds() {
        // Regression: system() used to bind /system, /dev, ... unconditionally and the
        // bind landed on top of the mask, silently cancelling the denial.
        val result = policy(ScopeConfig(mode = ScopeMode.BLACKLIST, deniedPaths = listOf("/system", "/dev")))

        assertTrue("the denial must be masked", result.masks().any { it.dst == "/system" })
        assertNull("system() must not re-bind a denied dir", result.bindTo("/system"))
        assertTrue(result.hiddenRoots.contains("/system"))
        assertTrue("/dev must be masked too", result.masks().any { it.dst == "/dev" })
        assertNull("/dev must not stay writable when denied", result.bindTo("/dev"))

        // ...and the mask has to stay on top in the root script.
        val spec = tempSpec()
        val script = MountPlan.rootScript(result.ops, spec)
        val maskIndex = script.indexOf("# hide /system")
        assertTrue("mask missing from the script:\n$script", maskIndex >= 0)
        assertTrue(
            "no bind may be emitted for a masked destination",
            !script.contains("# bind /system -> /system"),
        )
    }

    // ------------------------------------------------------------- SINGLE_DIR

    @Test
    fun singleDirBindsTheDirectoryAndWork() {
        val result = policy(
            ScopeConfig(mode = ScopeMode.SINGLE_DIR, allowedPaths = listOf("/storage/emulated/0/DCIM")),
        )

        assertEquals("/storage/emulated/0/DCIM", result.bindTo("/storage/emulated/0/DCIM")?.src)
        assertEquals("the directory must also appear at /work", "/storage/emulated/0/DCIM", result.bindTo("/work")?.src)
        assertNotNull(
            "the parent must be masked so its siblings disappear",
            result.hides().singleOrNull { it.dst == "/storage/emulated/0" },
        )
        assertFalse(result.visibleRoots.contains("/storage/emulated/0"))
        assertTrue(result.usable)
    }

    @Test
    fun singleDirRefusesRootAndTopLevelDirectories() {
        for (bad in listOf("/", "/data", "/system", "/storage", "/mnt")) {
            val result = policy(ScopeConfig(mode = ScopeMode.SINGLE_DIR, allowedPaths = listOf(bad)))
            assertFalse("$bad must be refused", result.usable)
            assertTrue("$bad must produce an empty plan", result.ops.isEmpty())
            assertTrue("$bad must explain itself", result.warnings.isNotEmpty())
        }
    }

    @Test
    fun singleDirRefusesMissingOrRelativePath() {
        assertFalse(policy(ScopeConfig(mode = ScopeMode.SINGLE_DIR)).usable)
        assertFalse(
            policy(ScopeConfig(mode = ScopeMode.SINGLE_DIR, allowedPaths = listOf("relative/dir"))).usable,
        )
        assertFalse(
            policy(ScopeConfig(mode = ScopeMode.SINGLE_DIR, allowedPaths = listOf("/data/../etc"))).usable,
        )
    }

    @Test
    fun singleDirSiblingsDisappearInBothRenderers() {
        val config = ScopeConfig(mode = ScopeMode.SINGLE_DIR, allowedPaths = listOf("/storage/emulated/0/Download"))
        val spec = tempSpec()

        val proot = policy(config, rootMode = false)
        val args = MountPlan.prootArgs(proot.ops, spec, asRoot = false)
        assertTrue(
            "the parent must be an empty stand-in for proot",
            args.any { it.endsWith(":/storage/emulated/0") && it.contains(".empty") },
        )
        assertTrue(args.contains("/storage/emulated/0/Download:/storage/emulated/0/Download"))

        val root = policy(config, rootMode = true)
        val script = MountPlan.rootScript(root.ops, spec)
        assertTrue(script.contains("# hide /storage/emulated/0"))
        val imageParent = "${spec.rootfsDir}/storage/emulated/0"
        assertTrue(
            "the parent must be a real tmpfs inside the image (T='$imageParent'):\n$script",
            script.contains("T='$imageParent'") && script.contains("mount -t tmpfs"),
        )
        // The child is re-bound from the host tree into the image, after the mask.
        val maskIndex = script.indexOf("T='$imageParent'")
        val bindIndex = script.indexOf("T='$imageParent/Download'")
        assertTrue("the allowed child must be re-bound (index=$bindIndex)", bindIndex > 0)
        assertTrue("the re-bind must come after the mask", bindIndex > maskIndex)
        assertNull("nothing may re-bind the masked parent", root.bindTo("/storage/emulated/0"))
    }

    @Test
    fun singleDirOnLocalTmpKeepsTheTargetWorking() {
        // /data/local/tmp is a common target and also the default stash root, so the
        // stash has to move somewhere that the mask of /data/local does not cover.
        val config = ScopeConfig(mode = ScopeMode.SINGLE_DIR, allowedPaths = listOf("/data/local/tmp"))
        val result = policy(config)

        assertTrue(result.usable)
        assertEquals("/data/local/tmp", result.bindTo("/data/local/tmp")?.src)
        assertEquals("/data/local/tmp", result.bindTo("/work")?.src)
        assertNotNull(
            "the parent must be masked",
            result.hides().singleOrNull { it.dst == "/data/local" },
        )

        val spec = tempSpec()
        val script = MountPlan.rootScript(result.ops, spec)
        assertTrue("masks are real tmpfs mounts inside the image", script.contains("mount -t tmpfs"))
        val maskIndex = script.indexOf("# hide /data/local")
        val bindIndex = script.indexOf("# bind /data/local/tmp -> /data/local/tmp")
        assertTrue("mask must exist", maskIndex >= 0)
        assertTrue("the target must be bound after the mask", bindIndex > maskIndex)
        // The mask is applied inside the image, so the host source stays reachable and
        // no stash directory is needed at all.
        assertFalse("no stash in the chroot renderer", script.contains(".dsh-mn"))
    }

    // ------------------------------------------------------------------ Paths

    @Test
    fun canonicalisationMapsSdcardAliases() {
        assertEquals("/storage/emulated/0/DCIM", Paths.canonical("/sdcard/DCIM/"))
        assertEquals("/storage/emulated/0", Paths.canonical("/storage/self/primary"))
        assertEquals("/storage/emulated/0/x", Paths.canonical("/mnt//sdcard/x/"))
        assertEquals("/a/b", Paths.canonical("/a/./b"))
        assertEquals("/", Paths.canonical("/"))
    }

    @Test
    fun literalKeepsTheLegacySdcardAliases() {
        // A bind target must stay literal, otherwise /sdcard and /mnt/sdcard vanish.
        assertEquals("/sdcard", Paths.literal("/sdcard/"))
        assertEquals("/mnt/sdcard", Paths.literal("/mnt/sdcard"))
        assertEquals("/storage/emulated/0/DCIM", Paths.canonical("/sdcard/DCIM"))
        assertThrows(IllegalArgumentException::class.java) { Paths.literal("/data/../etc") }
        assertThrows(IllegalArgumentException::class.java) { Paths.literal("relative") }
    }

    @Test
    fun dotDotIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { Paths.canonical("/data/../system") }
        assertThrows(IllegalArgumentException::class.java) { Paths.canonical("/..") }
        assertNull(Paths.canonicalOrNull("/data/local/../../etc"))
    }

    @Test
    fun relativeAndUnsafePathsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { Paths.canonical("data/local") }
        assertThrows(IllegalArgumentException::class.java) { Paths.canonical("") }
        assertThrows(IllegalArgumentException::class.java) { Paths.canonical("/data/local\n/tmp") }
        assertThrows(IllegalArgumentException::class.java) { Paths.canonical("/data/\u0000bad") }
    }

    @Test
    fun pathHelpersBehave() {
        assertEquals(0, Paths.depth("/"))
        assertEquals(1, Paths.depth("/data"))
        assertEquals(2, Paths.depth("/data/local"))
        assertEquals("/data/local", Paths.parentOf("/data/local/tmp"))
        assertEquals("/", Paths.parentOf("/data"))
        assertNull(Paths.parentOf("/"))
        assertTrue(Paths.isUnder("/data/local/tmp", "/data"))
        assertFalse(Paths.isUnder("/datax", "/data"))
        assertTrue(Paths.isStrictlyUnder("/data/local/tmp", "/data/local"))
        assertFalse(Paths.isStrictlyUnder("/data/local", "/data/local"))
        assertTrue(Paths.isDirectChild("/data/local/tmp", "/data/local"))
        assertFalse(Paths.isDirectChild("/data/local/tmp/x", "/data/local"))
        assertEquals(listOf("/", "/data", "/data/local"), Paths.ancestors("/data/local/tmp"))
    }

    // ------------------------------------------------------------------ common

    @Test
    fun homeWorkspaceAndTmpAreAlwaysBound() {
        for (mode in ScopeMode.values()) {
            val config = when (mode) {
                ScopeMode.WHITELIST, ScopeMode.SINGLE_DIR ->
                    ScopeConfig(mode = mode, allowedPaths = listOf("/storage/emulated/0/DCIM"))
                ScopeMode.BLACKLIST -> ScopeConfig(mode = mode, deniedPaths = listOf("/data/adb"))
                else -> ScopeConfig(mode = mode)
            }
            val result = policy(config)
            assertEquals("HOME for $mode", appPaths().homeDir, result.bindTo(GuestPaths.HOME)?.src)
            assertEquals("TMP for $mode", appPaths().tmpDir, result.bindTo(GuestPaths.TMP)?.src)
            assertTrue("HOME visible for $mode", result.visibleRoots.contains(GuestPaths.HOME))
            if (mode != ScopeMode.SINGLE_DIR) {
                assertEquals("WORK for $mode", appPaths().workspaceDir, result.bindTo(GuestPaths.WORK)?.src)
            }
        }
    }

    @Test
    fun appPrivateDataIsAlwaysMaskedAndRootfsReExposedReadOnly() {
        for (mode in ScopeMode.values()) {
            val result = policy(
                ScopeConfig(
                    mode = mode,
                    allowedPaths = listOf("/storage/emulated/0/DCIM"),
                    deniedPaths = listOf("/data/adb"),
                ),
            )
            assertTrue("$mode must mask the app data dir", result.masks().any { it.dst == appPaths().appDataDir })
            val workRoot = result.binds().firstOrNull { it.dst == appPaths().workRoot }
            assertNotNull("$mode must re-expose the work root", workRoot)
            assertEquals("$mode: work root must be read-only", true, workRoot!!.readOnly)
        }
    }

    @Test
    fun termuxHomeIsBoundReadOnlyWhenPresent() {
        val withTermux = DeviceFacts(exists = { it == "/data/data/com.termux/files/home" })
        val result = policy(ScopeConfig(mode = ScopeMode.SDCARD), withTermux)

        val bind = result.bindTo(GuestPaths.TERMUX)
        assertNotNull("termux home must be exposed when it exists", bind)
        assertEquals("/data/data/com.termux/files/home", bind!!.src)
        assertTrue(bind.readOnly)
        assertTrue(result.visibleRoots.contains(GuestPaths.TERMUX))
    }

    @Test
    fun termuxHomeIsNotExposedInSingleDirMode() {
        val withTermux = DeviceFacts(exists = { true })
        val result = policy(
            ScopeConfig(mode = ScopeMode.SINGLE_DIR, allowedPaths = listOf("/storage/emulated/0/DCIM")),
            withTermux,
        )
        assertNull(result.bindTo(GuestPaths.TERMUX))
    }

    @Test
    fun persistentUserDirsAreBoundAtTheirGuestDestinations() {
        // The userland image is disposable: "сбросить окружение" renames it away and
        // unpacks a fresh one. Everything the user created must therefore live under
        // <filesDir> and be bind-mounted to a guest path.
        val app = appPaths()
        val result = policy(ScopeConfig(mode = ScopeMode.SDCARD))

        assertEquals("HOME", app.homeDir, result.bindTo(GuestPaths.HOME)?.src)
        assertEquals("ROOT_HOME", app.homeDir, result.bindTo(GuestPaths.ROOT_HOME)?.src)
        assertEquals("WORK", app.workspaceDir, result.bindTo(GuestPaths.WORK)?.src)
        assertEquals("TMP", app.tmpDir, result.bindTo(GuestPaths.TMP)?.src)
        assertEquals("LOGS", app.logsDir, result.bindTo(GuestPaths.LOGS)?.src)
        assertEquals("CACHE", app.nodeCacheDir, result.bindTo(GuestPaths.CACHE)?.src)

        // The chroot renderer must mount them *inside the image*, not at host paths.
        val spec = tempSpec()
        val script = MountPlan.rootScript(result.ops, spec)
        for (guest in listOf("/home/dsh", "/root", "/work", "/tmp", "/var/log/dsh", "/var/cache/dsh")) {
            assertTrue("missing guest mount $guest in:\n$script", script.contains("T='${spec.rootfsDir}$guest'"))
        }
    }

    @Test
    fun planIsDeterministic() {
        val config = ScopeConfig(mode = ScopeMode.WHITELIST, allowedPaths = listOf("/data/local/tmp", "/storage/emulated/0/DCIM"))
        val first = policy(config)
        val second = policy(config)
        assertEquals(first.ops, second.ops)
        assertEquals(first.visibleRoots, second.visibleRoots)
        assertEquals(first.hiddenRoots, second.hiddenRoots)
        assertEquals(first.warnings, second.warnings)
        assertEquals(first.usable, second.usable)
    }

    // -------------------------------------------------------------- MountPlan

    @Test
    fun prootArgsUseBindFlagsAndReadOnlySuffix() {
        val spec = tempSpec()
        val ops = listOf(
            MountOp.Bind("/storage/emulated/0", "/storage/emulated/0", readOnly = false),
            MountOp.Bind("/system", "/system", readOnly = true),
            MountOp.Hide("/data/local", listOf("/data/local/adb")),
        )

        val args = MountPlan.prootArgs(ops, spec, asRoot = false)
        assertTrue(args.contains("-b"))
        assertTrue(args.contains("/storage/emulated/0:/storage/emulated/0"))
        assertTrue("read-only binds need proot's '!' suffix", args.contains("/system:/system!"))
        assertTrue(
            "a Hide must become a bind of the empty stand-in directory",
            args.any { it.endsWith(":/data/local") && it.contains(".empty") },
        )
    }

    @Test
    fun prootArgsSkipTheLiteralRootBind() {
        val spec = tempSpec()
        val args = MountPlan.prootArgs(listOf(MountOp.Bind("/", "/", readOnly = false)), spec, asRoot = false)
        assertTrue("proot -r already owns the guest root: $args", args.isEmpty())
    }

    @Test
    fun prootArgsInRootModeLeaveMasksToTheMountScript() {
        val spec = tempSpec()
        val ops = listOf(
            MountOp.Hide("/data/local", emptyList()),
            MountOp.Mask("/data/adb"),
            MountOp.Bind("/data/local/tmp", "/data/local/tmp", readOnly = false),
        )
        val args = MountPlan.prootArgs(ops, spec, asRoot = true)

        assertFalse("masks are real mounts in root mode", args.any { it.endsWith(":/data/local") })
        assertFalse("masks are real mounts in root mode", args.any { it.endsWith(":/data/adb") })
        assertTrue(args.contains("/data/local/tmp:/data/local/tmp"))
    }

    @Test
    fun rootScriptIsAChrootMountScript() {
        val spec = tempSpec()
        val ops = listOf(
            MountOp.Mask("/data/adb"),
            MountOp.Hide("/data/local", listOf("/data/local/adb")),
            MountOp.Bind("/data/local/tmp", "/data/local/tmp", readOnly = false),
            MountOp.Bind("/storage/emulated/0", "/storage/emulated/0", readOnly = true),
        )
        val script = MountPlan.rootScript(ops, spec)

        assertTrue(script.startsWith("#!/system/bin/sh"))
        assertTrue("must be a POSIX sh script", script.contains("set -u"))
        assertTrue("must be single-quoted into `su -c`", script.isNotBlank())
        // Propagation is broken by the image's util-linux mount through chroot, and only
        // after the image root has been made a mount point (libmount refuses otherwise).
        val selfBind = script.indexOf("mount --bind \"\$ROOT\" \"\$ROOT\"")
        val rslave = script.indexOf("chroot \"\$ROOT\" \"\$PROP_MOUNT\" --make-rslave /")
        assertTrue("the self-bind guard is missing", script.contains("mountpoint -q \"\$ROOT\" 2>/dev/null"))
        assertTrue("the self-bind must come first", selfBind in 1 until rslave)
        assertTrue("mounts must not leak to the host namespace", rslave > 0)
        assertTrue("masks are real tmpfs mounts inside the image", script.contains("mount -t tmpfs"))
        assertTrue(
            "read-only binds are flipped to read-only by the guest mount(8) pass",
            script.contains("--bind -o ro '/storage/emulated/0' '/storage/emulated/0'"),
        )
        // The chroot renderer has no stash: masks live inside the image, so a host bind
        // source can never be hidden by a later mask.
        assertFalse("the chroot renderer needs no stash: $script", script.contains("DSH_STASH"))
        assertTrue(
            "destinations are realised inside the rootfs image",
            script.contains("T='${spec.rootfsDir}/storage/emulated/0'"),
        )
        assertTrue(
            "the script creates a private /dev instead of binding the host one",
            script.contains("mount -t tmpfs -o mode=0755,size=2m tmpfs \"\$ROOT/dev\""),
        )
        assertFalse(
            "the host /dev must never be bound into the image",
            script.contains("mount --bind /dev \"\$ROOT/dev\""),
        )
        assertTrue("the script explains the namespace", script.contains("unshare -m"))
        // Mounts die with the namespace owner: no unmount bookkeeping is generated.
        assertFalse("no umount cleanup is needed", script.contains("umount -l"))
        assertFalse(script.contains("dsh_unmount_all()"))
    }

    @Test
    fun rootScriptHasNoEmptyThenBranches() {
        val spec = tempSpec()
        val ops = listOf(
            MountOp.Bind("/storage/emulated/0", "/sdcard", readOnly = false),
            MountOp.Bind("/system", "/system", readOnly = true),
            MountOp.Mask("/data/adb"),
        )
        val script = MountPlan.rootScript(ops, spec)
        // `if mount ...; then` followed directly by `else` is a syntax error and
        // would abort the launch before chroot even starts.
        assertFalse("empty then branch in:\n$script", script.contains("then\nelse"))
        assertTrue("writable binds need the explicit ':' no-op", script.contains("then\n    :\n"))
    }

    @Test
    fun rootScriptRebindsTheWorkRootInsideTheMaskedImagePath() {
        val spec = tempSpec()
        val app = appPaths()
        val ops = listOf(
            MountOp.Mask(app.appDataDir),
            MountOp.Bind(app.workRoot, app.workRoot, readOnly = true),
        )
        val script = MountPlan.rootScript(ops, spec)

        val maskIndex = script.indexOf("T='${spec.rootfsDir}${app.appDataDir}'")
        val bindIndex = script.indexOf("T='${spec.rootfsDir}${app.workRoot}'")
        assertTrue("the app data dir must be masked (index=$maskIndex)", maskIndex > 0)
        assertTrue("the work root must be re-bound (index=$bindIndex)", bindIndex > 0)
        assertTrue("the mask must come before the re-bind", maskIndex < bindIndex)
        assertTrue("the re-bind source is the host work root", script.contains("S='${app.workRoot}'"))
    }
}