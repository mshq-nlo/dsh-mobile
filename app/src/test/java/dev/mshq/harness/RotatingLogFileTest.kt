package dev.mshq.harness

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RotatingLogFile] is pure `java.io`/`java.time`, so the whole rotation policy is
 * pinned here without an Android device: size rotation, the exact threshold, day
 * rotation, the bounded history, and the two failure modes (a rename that keeps
 * failing and a target that cannot be written at all).
 */
class RotatingLogFileTest {

    private val created = ArrayList<File>()

    @After
    fun cleanup() {
        for (dir in created) dir.deleteRecursively()
        created.clear()
    }

    private fun tempDir(): File =
        Files.createTempDirectory("dsh-log").toFile().also { created.add(it) }

    private fun log(
        dir: File,
        maxBytes: Long = 512L * 1024L,
        keepFiles: Int = 3,
        clock: () -> Long = System::currentTimeMillis,
        rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    ): RotatingLogFile =
        RotatingLogFile(File(dir, "harness.log"), maxBytes, keepFiles, clock, rename)

    private fun file(dir: File, name: String) = File(dir, name)

    @Test
    fun appendsBelowTheThresholdWithoutRotating() {
        val dir = tempDir()
        val log = log(dir, maxBytes = 1024L)

        assertTrue(log.append("hello\n"))
        assertTrue(log.append("world\n"))

        assertEquals("hello\nworld\n", file(dir, "harness.log").readText())
        assertFalse(file(dir, "harness.log.1").exists())
    }

    @Test
    fun rotatesAtTheThresholdNotBeforeIt() {
        val dir = tempDir()
        val log = log(dir, maxBytes = 10L, keepFiles = 1)

        // Exactly at the limit: the check runs before the next append, so nothing moves.
        assertTrue(log.append("0123456789"))
        assertFalse("the file is full but not yet rotated", file(dir, "harness.log.1").exists())

        assertTrue(log.append("x"))
        assertEquals("0123456789", file(dir, "harness.log.1").readText())
        assertEquals("x", file(dir, "harness.log").readText())
    }

    @Test
    fun rotatesBySizeAndKeepsABoundedHistory() {
        val dir = tempDir()
        val log = log(dir, maxBytes = 32L, keepFiles = 2)

        repeat(20) { log.append("line-$it\n") }

        // Live file + exactly `.1`/`.2`: the third copy is dropped, never accumulated.
        assertEquals(
            listOf("harness.log", "harness.log.1", "harness.log.2"),
            dir.listFiles()!!.map { it.name }.sorted(),
        )
        assertTrue("the newest line is in the live file", file(dir, "harness.log").readText().contains("line-19"))
        assertFalse(file(dir, "harness.log.2").readText().contains("line-19"))
    }

    @Test
    fun rotatesWhenTheDayChanges() {
        val dir = tempDir()
        val day = 24L * 60 * 60 * 1000
        var now = 1_700_000_000_000L
        val log = log(dir, maxBytes = 1_000_000L, clock = { now })

        log.append("yesterday\n")
        val live = file(dir, "harness.log")
        assertTrue(live.setLastModified(now - day))

        now += day
        log.append("today\n")

        assertEquals("yesterday\n", file(dir, "harness.log.1").readText())
        assertEquals("today\n", live.readText())
    }

    @Test
    fun rotationMovesTheCompleteFileWithoutLosingLines() {
        val dir = tempDir()
        val log = log(dir, maxBytes = 6L, keepFiles = 1)

        log.append("a\n")
        log.append("b\n")
        log.append("c\n")
        // Nothing is deleted or truncated by the rotation that this append triggers:
        // every line written before it is intact in the copy.
        log.append("d\n")

        assertEquals("a\nb\nc\n", file(dir, "harness.log.1").readText())
        assertEquals("d\n", file(dir, "harness.log").readText())
    }

    @Test
    fun failedRotationDropsRecordsInsteadOfGrowingForever() {
        val dir = tempDir()
        val log = log(dir, maxBytes = 16L, keepFiles = 1, rename = { _, _ -> false })

        val written = (1..20).map { log.append("0123456789\n") }

        assertTrue("the first records fit", written.take(2).all { it })
        assertTrue("then every record is dropped", written.drop(2).none { it })
        assertEquals("the file stops at the hard cap", 22L, file(dir, "harness.log").length())
        assertTrue(file(dir, "harness.log").length() <= 32L)
        assertFalse(file(dir, "harness.log.1").exists())
    }

    @Test
    fun appendNeverThrowsWhenTheTargetCannotBeWritten() {
        val dir = tempDir()
        val blocker = file(dir, "blocked").apply { writeText("not a directory") }
        val log = RotatingLogFile(File(blocker, "harness.log"))

        assertFalse(log.append("boom\n"))
    }

    @Test
    fun defaultsStayInTheAgreedRange() {
        assertTrue(
            RotatingLogFile.DEFAULT_MAX_BYTES in (256L * 1024L)..(1024L * 1024L),
        )
        assertTrue(RotatingLogFile.DEFAULT_KEEP_FILES >= 1)
    }
}
