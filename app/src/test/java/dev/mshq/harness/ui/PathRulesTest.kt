package dev.mshq.harness.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the scope-editor path rules, which used to accept `/data`,
 * `/storage/emulated/0/../..` and everything after a `//`.
 *
 * Pure JVM: [PathRules] touches no Android type, so these run without a device.
 */
class PathRulesTest {

    // ------------------------------------------------------------ canonical form

    @Test
    fun collapsesSlashesAndDropsTheTrailingOne() {
        assertEquals(
            "/storage/emulated/0/Download",
            PathRules.normalizePath("/storage/emulated/0//Download/"),
        )
        assertEquals("/storage/emulated/0", PathRules.normalizePath("/storage/emulated/0/"))
    }

    @Test
    fun resolvesDotsInsideTheTree() {
        assertEquals("/a/b", PathRules.normalizePath("/a/./b"))
        assertEquals("/a/c", PathRules.normalizePath("/a/b/../c"))
        assertEquals("/storage/emulated/0/Music", PathRules.normalizePath("/storage/emulated/0/Download/../Music"))
    }

    @Test
    fun trimsSurroundingWhitespace() {
        assertEquals("/storage/emulated/0/Download", PathRules.normalizePath("  /storage/emulated/0/Download  "))
    }

    @Test
    fun refusesEscapesAboveRoot() {
        assertNull(PathRules.normalizePath("/.."))
        assertNull(PathRules.normalizePath("/storage/emulated/0/../../.."))
        assertNull(PathRules.normalizePath("/a/../../b"))
    }

    @Test
    fun refusesRelativeEmptyAndRoot() {
        assertNull(PathRules.normalizePath(""))
        assertNull(PathRules.normalizePath("   "))
        assertNull(PathRules.normalizePath("storage/emulated/0"))
        assertNull(PathRules.normalizePath("/"))
        assertNull(PathRules.normalizePath("//"))
    }

    @Test
    fun refusesControlCharacters() {
        assertNull(PathRules.normalizePath("/storage/emulated/0/a\u0000b"))
        assertNull(PathRules.normalizePath("/storage/emulated/0/a\nb"))
        assertNull(PathRules.normalizePath("/storage/emulated/0/a\u007fb"))
    }

    // ------------------------------------------------------------- blocked set

    @Test
    fun refusesSystemRootsAndTheirChildren() {
        for (blocked in listOf(
            "/data",
            "/data/local/tmp",
            "/system",
            "/system/bin",
            "/proc",
            "/proc/self",
            "/dev",
            "/dev/block",
            "/sys",
            "/sys/kernel",
        )) {
            assertNull("must refuse $blocked", PathRules.normalizePath(blocked))
        }
    }

    @Test
    fun refusesAnObfuscatedSystemRoot() {
        // The old normaliser only collapsed slashes, so this arrived at /data intact.
        assertNull(PathRules.normalizePath("/data/../data/local/tmp"))
        assertNull(PathRules.normalizePath("/data//local/./tmp"))
    }

    @Test
    fun refusesForbiddenRootsAndTheirChildren() {
        val forbidden = listOf("/storage/emulated/0/Documents/work")
        assertNull(PathRules.normalizePath("/storage/emulated/0/Documents/work", forbidden))
        assertNull(PathRules.normalizePath("/storage/emulated/0/Documents/work/repo", forbidden))
        assertNull(PathRules.normalizePath("/storage/emulated/0/Documents/work/../work/x", forbidden))
        assertEquals(
            "/storage/emulated/0/Documents/other",
            PathRules.normalizePath("/storage/emulated/0/Documents/other", forbidden),
        )
    }

    @Test
    fun keepsLegitimateStoragePaths() {
        assertEquals("/storage", PathRules.normalizePath("/storage"))
        assertEquals("/storage/emulated/0/Android/media", PathRules.normalizePath("/storage/emulated/0/Android/media"))
        assertEquals("/sdcard/Download", PathRules.normalizePath("/sdcard/Download"))
    }

    // ----------------------------------------------------------- document tree

    @Test
    fun mapsPrimaryAndHomeVolumes() {
        val authority = "com.android.externalstorage.documents"
        assertEquals("/storage/emulated/0", PathRules.treePathFor(authority, "primary:"))
        assertEquals("/storage/emulated/0/Download", PathRules.treePathFor(authority, "primary:Download"))
        assertEquals(
            "/storage/emulated/0/Download/sub",
            PathRules.treePathFor(authority, "primary:Download/sub"),
        )
        assertEquals("/storage/emulated/0/Documents", PathRules.treePathFor(authority, "home:"))
        assertEquals("/storage/emulated/0/Documents/notes", PathRules.treePathFor(authority, "home:notes"))
    }

    @Test
    fun mapsRemovableVolumes() {
        val authority = "com.android.externalstorage.documents"
        assertEquals("/storage/ABCD-1234", PathRules.treePathFor(authority, "ABCD-1234:"))
        assertEquals("/storage/ABCD-1234/Music", PathRules.treePathFor(authority, "ABCD-1234:Music"))
    }

    @Test
    fun refusesOtherAuthoritiesAndUnknownVolumes() {
        assertNull(PathRules.treePathFor("com.example.other", "primary:Download"))
        assertNull(PathRules.treePathFor(null, "primary:Download"))
        assertNull(PathRules.treePathFor("com.android.externalstorage.documents", null))
        assertNull(PathRules.treePathFor("com.android.externalstorage.documents", ""))
        assertNull(PathRules.treePathFor("com.android.externalstorage.documents", "not-a-volume:x"))
        assertNull(PathRules.treePathFor("com.android.externalstorage.documents", "ABCD-123:"))
    }

    @Test
    fun authorityComparisonIsCaseInsensitive() {
        assertEquals(
            "/storage/emulated/0/Download",
            PathRules.treePathFor("com.android.ExternalStorage.Documents", "primary:Download"),
        )
    }
}
