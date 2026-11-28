package dev.mshq.harness.providers

import java.io.File
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the review-11.2026 P1 fixes in [ConfigWriter] that are pure enough to
 * run on a plain JVM (no Android context, no filesystem side effects):
 *
 *  - a generated block with BEGIN but no END must be rejected, never silently
 *    truncate the file to EOF;
 *  - the fallback harness HOME must be `<filesDir>/dsh-home`, not the
 *    disposable rootfs;
 *  - 0600 verification must flag group/other-readable modes;
 *  - `baseURL` accepts only http(s).
 */
class ConfigWriterSafetyTest {

    private val begin = "# >>> harness-mobile generated >>>"
    private val end = "# <<< harness-mobile generated <<<"

    // ---------------------------------------------------- generated block

    @Test
    fun closedBlockIsRemovedVerbatimAroundIt() {
        val text = "before: 1\n$begin\nllm-pi-ai: {}\n$end\nafter: 2\n"
        assertEquals("before: 1\nafter: 2\n", ConfigWriter.stripGeneratedLines(text))
    }

    @Test
    fun unclosedBlockIsRejectedInsteadOfTruncating() {
        val text = "keep: 1\n$begin\nllm-pi-ai:\n  providers: {}\nkeep: 2\n"
        assertNull(ConfigWriter.stripGeneratedLines(text))
    }

    @Test
    fun beginWithoutEndAfterUserContentIsRejected() {
        val text = "user: 1\nmore: 2\n$begin\n"
        assertNull(ConfigWriter.stripGeneratedLines(text))
    }

    @Test
    fun textWithoutMarkersIsReturnedUnchanged() {
        val text = "version: 1\nrefs: {}\n"
        assertEquals(text, ConfigWriter.stripGeneratedLines(text))
    }

    @Test
    fun emptyTextIsReturnedAsIs() {
        assertEquals("", ConfigWriter.stripGeneratedLines(""))
    }

    @Test
    fun onlyOneOfSeveralUnclosedBlocksMakesTheDocumentDamaged() {
        val text = "$begin\na: 1\n$end\nmiddle: 2\n$begin\nb: 3\n"
        assertNull(ConfigWriter.stripGeneratedLines(text))
    }

    // ---------------------------------------------------------- fallback home

    @Test
    fun fallbackHomeIsThePersistentDshHome() {
        val filesDir = File("files")
        assertEquals(File(filesDir, "dsh-home"), ConfigWriter.fallbackHarnessHome(filesDir))
    }

    @Test
    fun fallbackHomeIsNotInsideTheRootfsImage() {
        val fallback = ConfigWriter.fallbackHarnessHome(File("files"))
        assertFalse(
            "rootfs is re-extracted on reset/upgrade; credentials there disappear",
            fallback.path.contains("rootfs"),
        )
    }

    // ------------------------------------------------------------ 0600 check

    @Test
    fun ownerOnlyAcceptsExactlyOwnerReadWrite() {
        assertNull(
            ConfigWriter.ownerOnlyProblem(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            ),
        )
    }

    @Test
    fun ownerOnlyRejectsGroupOrOtherReadableModes() {
        assertNotNull(
            ConfigWriter.ownerOnlyProblem(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.GROUP_READ,
                ),
            ),
        )
        assertNotNull(
            ConfigWriter.ownerOnlyProblem(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OTHERS_READ,
                ),
            ),
        )
        assertNotNull(
            ConfigWriter.ownerOnlyProblem(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OTHERS_WRITE,
                ),
            ),
        )
    }

    @Test
    fun ownerOnlyRejectsMissingPermissionMetadata() {
        assertNotNull(ConfigWriter.ownerOnlyProblem(null))
    }

    // --------------------------------------------------------------- baseURL

    @Test
    fun baseUrlAcceptsHttpAndHttps() {
        assertNull(ConfigWriter.baseUrlProblem("https://api.deepseek.com"))
        assertNull(ConfigWriter.baseUrlProblem("https://api.example.com/v1"))
        assertNull(ConfigWriter.baseUrlProblem("http://127.0.0.1:7801/v1"))
        assertNull(ConfigWriter.baseUrlProblem("  https://api.example.com  "))
    }

    @Test
    fun baseUrlRejectsLocalAndScriptSchemes() {
        assertNotNull(ConfigWriter.baseUrlProblem("file:///data/local/tmp/secret"))
        assertNotNull(ConfigWriter.baseUrlProblem("javascript:alert(1)"))
        assertNotNull(ConfigWriter.baseUrlProblem("data:text/plain,hello"))
        assertNotNull(ConfigWriter.baseUrlProblem("ftp://example.com"))
        assertNotNull(ConfigWriter.baseUrlProblem("content://provider/route"))
    }

    @Test
    fun baseUrlRejectsEmptyOrSchemeLessValues() {
        assertNotNull(ConfigWriter.baseUrlProblem(""))
        assertNotNull(ConfigWriter.baseUrlProblem("   "))
        assertNotNull(ConfigWriter.baseUrlProblem("api.example.com/v1"))
        assertNotNull(ConfigWriter.baseUrlProblem("http://"))
    }

    // -------------------------------------------- lone END / nested BEGIN

    @Test
    fun loneEndIsDamagedAndNothingIsDropped() {
        val text = "user: 1\n$end\nuser: 2\n"
        val scan = ConfigWriter.scanGeneratedBlock(text)
        assertTrue("lone END must be reported as damage", scan is ConfigWriter.GeneratedBlock.Damaged)
        val reason = (scan as ConfigWriter.GeneratedBlock.Damaged).reason
        assertTrue("reason must name the marker: $reason", reason.contains(end) && reason.contains(begin))
        assertNull("a damaged document has no stripped form", ConfigWriter.stripGeneratedLines(text))
        // The old behaviour silently kept the stray END; the new one refuses to touch
        // the file, so every line survives in place.
        assertTrue("no line may be lost", text.lines().containsAll(listOf("user: 1", "user: 2")))
    }

    @Test
    fun secondBeginInsideOpenBlockIsDamaged() {
        val text = "$begin\nfirst: 1\n$begin\nsecond: 2\n"
        val scan = ConfigWriter.scanGeneratedBlock(text)
        assertTrue(scan is ConfigWriter.GeneratedBlock.Damaged)
        assertNull(ConfigWriter.stripGeneratedLines(text))
    }

    @Test
    fun twoClosedBlocksAreBothRemoved() {
        val text = "a: 1\n$begin\nb: 2\n$end\nc: 3\n$begin\nd: 4\n$end\ne: 5\n"
        assertEquals("a: 1\nc: 3\ne: 5\n", ConfigWriter.stripGeneratedLines(text))
    }

    // ------------------------------- damaged file is not rewritten (real IO)

    @Test
    fun applySettingsBlockLeavesFileWithLoneEndUntouched() {
        val file = tempFile("settings.yaml", "profile: web\nuser: keep\n$end\ntail: keep\n")
        val before = file.readText()
        val failures = ArrayList<String>()
        ConfigWriter.applySettingsBlock(file, "llm-pi-ai:\n  providers: {}\n", failures)
        assertEquals("damaged file must not be rewritten", before, file.readText())
        assertEquals(1, failures.size)
        assertTrue("reason names the file: ${failures[0]}", failures[0].contains("settings.yaml"))
        assertTrue("reason names the marker: ${failures[0]}", failures[0].contains(end))
    }

    @Test
    fun applySettingsBlockLeavesFileWithUnclosedBeginUntouched() {
        val file = tempFile("settings.yaml", "profile: web\n$begin\nllm-pi-ai:\n  providers: {}\n")
        val before = file.readText()
        val failures = ArrayList<String>()
        ConfigWriter.applySettingsBlock(file, "llm-pi-ai: {}\n", failures)
        assertEquals(before, file.readText())
        assertEquals(1, failures.size)
    }

    @Test
    fun applyPatchBlockLeavesFileWithLoneBeginUntouched() {
        val file = tempFile("cordis.patch.yml", "- id: other\n  config: {}\n$begin\n- id: llm-pi-ai\n")
        val before = file.readText()
        val warnings = ArrayList<String>()
        val failures = ArrayList<String>()
        ConfigWriter.applyPatchBlock(file, "- id: llm-pi-ai\n  config: {}\n", warnings, failures)
        assertEquals(before, file.readText())
        assertEquals(1, failures.size)
    }

    @Test
    fun applySettingsBlockStillRewritesHealthyFile() {
        val file = tempFile("settings.yaml", "profile: web\n$begin\nold: 1\n$end\nkeep: 2\n")
        val failures = ArrayList<String>()
        ConfigWriter.applySettingsBlock(file, "new: 3\n", failures)
        assertTrue("healthy file must be updated", failures.isEmpty())
        val text = file.readText()
        assertFalse("old generated block must be gone", text.contains("old: 1"))
        assertTrue("user content must survive", text.contains("keep: 2"))
        assertTrue("new block must be written", text.contains("new: 3"))
    }

    private fun tempFile(name: String, content: String): File {
        val dir = File(
            System.getProperty("java.io.tmpdir"),
            "hm-config-writer-test-" + System.nanoTime(),
        )
        assertTrue(dir.mkdirs())
        dir.deleteOnExit()
        val file = File(dir, name)
        file.writeText(content)
        return file
    }

    // ------------------------------------------------------------ SeedReport

    @Test
    fun seedReportIsOkOnlyWithoutErrors() {
        assertTrue(ConfigWriter.SeedReport(emptyList(), listOf("skipped provider")).ok)
        assertEquals("", ConfigWriter.SeedReport(emptyList()).text())

        val bad = ConfigWriter.SeedReport(listOf("settings.yaml: damaged"), listOf("warning"))
        assertFalse(bad.ok)
        assertEquals("settings.yaml: damaged", bad.text())
    }
}