package dev.mshq.harness.sandbox

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Unit tests for [Bootstrap.TarReader], the in-process tar reader that unpacks
 * `assets/bootstrap/rootfs.tar.gz`.
 *
 * The archives are built by hand here (the reader must cope with what GNU tar and
 * bsdtar actually emit: pax headers, GNU long names, padding), and are compressed
 * with [GZIPOutputStream] so the exact production path is exercised:
 * `GZIPInputStream` -> [Bootstrap.TarReader.extract].
 *
 * Nothing in these tests needs an Android device or a real asset.
 */
class TarReaderTest {

    private val created = ArrayList<File>()

    @After
    fun cleanup() {
        for (dir in created) dir.deleteRecursively()
        created.clear()
    }

    // ------------------------------------------------------------- happy paths

    @Test
    fun extractsDirectoriesAndFilesWithContent() {
        val archive = TarBuilder()
            .dir("usr")
            .dir("usr/local")
            .file("usr/local/node", "bin".toByteArray())
            .file("etc/os-release", "ID=debian\n".toByteArray())
            .finish()

        val root = extract(archive)

        assertEquals("bin", File(root, "usr/local/node").readText())
        assertEquals("ID=debian\n", File(root, "etc/os-release").readText())
        assertTrue(File(root, "usr/local").isDirectory)
        assertTrue(File(root, "etc").isDirectory)
    }

    @Test
    fun handlesEntryBlockPadding() {
        // 1000 is not a multiple of 512: the reader has to skip the padding, or the
        // next header is read from the wrong offset.
        val archive = TarBuilder()
            .file("first.bin", ByteArray(1000) { 'a'.code.toByte() })
            .file("second.bin", "second".toByteArray())
            .finish()

        val root = extract(archive)

        assertEquals(1000, File(root, "first.bin").length().toInt())
        assertEquals("second", File(root, "second.bin").readText())
    }

    @Test
    fun supportsGnuLongNames() {
        val longName = "node_modules/" + "a".repeat(120) + "/lib/index.js"
        val archive = TarBuilder()
            .gnuLongName(longName)
            .file("truncated-name", "module".toByteArray())
            .finish()

        val root = extract(archive)

        assertEquals("module", File(root, longName).readText())
        assertFalse("the placeholder name must not be used", File(root, "truncated-name").exists())
    }

    @Test
    fun supportsPaxExtendedPathWithUtf8() {
        val deep = "opt/dsh/node_modules/движок/данные.json"
        val archive = TarBuilder()
            .pax(mapOf("path" to deep))
            .file("placeholder", "{}\n".toByteArray())
            .finish()

        val root = extract(archive)

        assertEquals("{}\n", File(root, deep).readText())
    }

    @Test
    fun supportsPaxSizeOverride() {
        // GNU tar emits `size=` in the pax header for huge files; the payload length
        // must come from the extended header, not from the ustar field.
        val archive = TarBuilder()
            .pax(mapOf("size" to "5"))
            .file("payload", "hello".toByteArray(), sizeField = 0)
            .finish()

        val root = extract(archive)

        assertEquals("hello", File(root, "payload").readText())
    }

    @Test
    fun supportsGnuLongLinkTarget() {
        val longTarget = "usr/local/node/lib/node_modules/" + "b".repeat(90) + "/bin/npm-cli.js"
        assumeTrue("symlinks are unavailable on this host", canCreateSymlinks())
        val archive = TarBuilder()
            .gnuLongLink(longTarget)
            .symlink("npm-cli.js", "short-target")
            .finish()

        val root = extract(archive)

        assertEquals(longTarget, Files.readSymbolicLink(File(root, "npm-cli.js").toPath()).toString())
    }

    @Test
    fun createsAndResolvesSymlinks() {
        assumeTrue("symlinks are unavailable on this host", canCreateSymlinks())
        val archive = TarBuilder()
            .dir("bin")
            .file("bin/dash", "#!/bin/sh\n".toByteArray())
            .symlink("bin/sh", "dash")
            .finish()

        val root = extract(archive)

        val link = File(root, "bin/sh")
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("dash", Files.readSymbolicLink(link.toPath()).toString())
        assertEquals("#!/bin/sh\n", link.readText())
    }

    @Test
    fun extractsHardlinkContent() {
        val archive = TarBuilder()
            .file("original", "shared".toByteArray())
            .hardlink("copy", "original")
            .finish()

        val root = extract(archive)

        assertEquals("shared", File(root, "copy").readText())
        assertEquals("shared", File(root, "original").readText())
    }

    @Test
    fun appliesModeBitsToRegularFiles() {
        val archive = TarBuilder()
            .file("usr/local/node/bin/node", "bin".toByteArray(), mode = 0b111_101_101)
            .finish()

        val root = extract(archive)

        val node = File(root, "usr/local/node/bin/node")
        // On Linux/macOS the executable bit is observable; on Windows the call is a
        // no-op, so only assert that extraction itself worked.
        if (File.listRoots().first().path.startsWith("/")) {
            assertTrue("node must be executable", node.canExecute())
        } else {
            assertTrue(node.isFile)
        }
    }

    @Test
    fun extractsThroughGzipStreamLikeTheInstaller() {
        val archive = TarBuilder()
            .dir("rootfs")
            .file("rootfs/marker", "ok".toByteArray())
            .finish()
        val root = extract(archive)
        assertEquals("ok", File(root, "rootfs/marker").readText())
    }

    @Test
    fun ignoresGlobalPaxHeaders() {
        val archive = TarBuilder()
            .pax(mapOf("comment" to "global"), type = 'g')
            .file("kept", "value".toByteArray())
            .finish()

        val root = extract(archive)

        assertEquals("value", File(root, "kept").readText())
    }

    @Test
    fun ignoresZeroLengthUnknownMetadataEntries() {
        // Volume labels ('V') carry no data and must not abort the install.
        val archive = TarBuilder()
            .header("HarnessMobile", size = 0, type = 'V', mode = 0b110_100_100, link = "")
            .file("after-label", "kept".toByteArray())
            .finish()

        val root = extract(archive)

        assertEquals("kept", File(root, "after-label").readText())
    }

    @Test
    fun stopsAtEndOfArchiveMarkerAndIgnoresTrailingGarbage() {
        val archive = TarBuilder()
            .file("kept", "value".toByteArray())
            .finish() + "garbage-after-end".toByteArray()

        val root = extract(archive)

        assertEquals("value", File(root, "kept").readText())
    }

    @Test
    fun stripsLeadingDotSlash() {
        val archive = TarBuilder()
            .file("./etc/hostname", "harness\n".toByteArray())
            .finish()

        val root = extract(archive)

        assertEquals("harness\n", File(root, "etc/hostname").readText())
    }

    /**
     * An absolute name in the archive is refused instead of being re-rooted under the
     * destination: the tools that build archives read "/etc/hosts" as the *host* file, so
     * a shipped bundle must never contain one (the real rootfs.bin is relative).
     */
    @Test
    fun rejectsAbsoluteEntryNames() {
        val archive = TarBuilder()
            .file("/etc/hosts", "127.0.0.1\n".toByteArray())
            .finish()

        val error = extractExpectingFailure(archive)

        assertTrue(
            "message should mention the absolute path: ${error.message}",
            error.message.orEmpty().contains("абсолютный"),
        )
    }

    // --------------------------------------------------------------- hostility

    @Test
    fun rejectsTarSlip() {
        val archive = TarBuilder()
            .file("../escape.txt", "nope".toByteArray())
            .finish()

        val error = extractExpectingFailure(archive)

        assertTrue("message should mention tar-slip: ${error.message}", error.message.orEmpty().contains("tar-slip"))
    }

    @Test
    fun rejectsNestedTarSlip() {
        val archive = TarBuilder()
            .dir("safe")
            .file("safe/../../escape.txt", "nope".toByteArray())
            .finish()

        extractExpectingFailure(archive)
    }

    @Test
    fun rejectsFilesReachedThroughAnEarlierSymlink() {
        assumeTrue("symlinks are unavailable on this host", canCreateSymlinks())
        val archive = TarBuilder()
            .symlink("escape", "/tmp")
            .file("escape/evil.txt", "nope".toByteArray())
            .finish()

        val error = extractExpectingFailure(archive)

        assertTrue(
            "message should mention the symlink: ${error.message}",
            error.message.orEmpty().contains("симлинк"),
        )
    }

    @Test
    fun rejectsCorruptedHeaderChecksum() {
        val archive = TarBuilder()
            .file("damaged", "value".toByteArray())
            .finish()
        // Flip a byte of the stored name without touching the checksum field.
        archive[0] = (archive[0].toInt() xor 0x01).toByte()

        val error = extractExpectingFailure(archive)

        assertTrue(
            "message should mention the checksum: ${error.message}",
            error.message.orEmpty().contains("контрольная сумма"),
        )
    }

    @Test
    fun rejectsUnknownEntryTypeThatCarriesData() {
        val archive = TarBuilder()
            .header("sparse", size = 512, type = 'S', mode = 0b110_100_100, link = "")
            .finish()

        val error = extractExpectingFailure(archive)

        assertTrue(
            "message should name the type: ${error.message}",
            error.message.orEmpty().contains("неподдерживаемый тип"),
        )
    }

    @Test
    fun rejectsTruncatedFilePayload() {
        val archive = TarBuilder()
            .file("truncated", ByteArray(100))
            .finish()
        val truncated = archive.copyOfRange(0, 512 + 32)

        val error = runCatching {
            GZIPInputStream(ByteArrayInputStream(gzip(truncated))).use { input ->
                Bootstrap.TarReader.extract(input, newDestination(), { false })
            }
        }.exceptionOrNull()

        assertNotNull("a truncated payload must fail loudly", error)
        assertTrue(error is IOException)
    }

    @Test
    fun rejectsUnsafeSymlinkTargetsOnlyWhenTraversed() {
        // An absolute symlink target is legal tar content (Debian ships `bin/sh ->
        // dash`, and absolute links exist too); what is forbidden is writing through
        // it, which the previous test covers.
        assumeTrue("symlinks are unavailable on this host", canCreateSymlinks())
        val archive = TarBuilder()
            .symlink("absolute-link", "/etc/passwd")
            .finish()

        val root = extract(archive)

        assertTrue(Files.isSymbolicLink(File(root, "absolute-link").toPath()))
    }

    @Test
    fun rejectsHardlinkPointingAtAnEarlierSymlink() {
        // `Files.createLink` does not follow the link, so this would hand out a second
        // name for a symlink whose target an archive can choose freely (/system, /data).
        assumeTrue("symlinks are unavailable on this host", canCreateSymlinks())
        val archive = TarBuilder()
            .file("original", "shared".toByteArray())
            .symlink("link", "original")
            .hardlink("copy", "link")
            .finish()

        val error = extractExpectingFailure(archive)

        assertTrue(
            "message should name the symlink: ${error.message}",
            error.message.orEmpty().contains("симлинк"),
        )
        assertTrue(
            "message should name the hardlink entry: ${error.message}",
            error.message.orEmpty().contains("copy"),
        )
    }

    @Test
    fun rejectsDirectoryEntryOverAnEarlierSymlink() {
        // `mkdirs()` fails on the existing link while `isDirectory` follows it, so the
        // entry used to pass and the directory mode (applied at the end) landed on the
        // link target instead of the path inside the destination.
        assumeTrue("symlinks are unavailable on this host", canCreateSymlinks())
        val archive = TarBuilder()
            .symlink("link", "somewhere")
            .dir("link")
            .finish()

        val error = extractExpectingFailure(archive)

        assertTrue(
            "message should name the symlink: ${error.message}",
            error.message.orEmpty().contains("симлинк"),
        )
    }

    @Test
    fun replacesABrokenSymlinkWithARegularFile() {
        // The final component is a symlink that points nowhere, so `exists()` is false:
        // deleting only when `exists()` is true would leave it in place and the file
        // payload would be written *through* the link, outside the destination.
        assumeTrue("symlinks are unavailable on this host", canCreateSymlinks())
        val archive = TarBuilder()
            .symlink("link", "no-such-target")
            .file("link", "replaced".toByteArray())
            .finish()

        val root = extract(archive)

        val file = File(root, "link")
        assertFalse("the link must be replaced, not followed", Files.isSymbolicLink(file.toPath()))
        assertEquals("replaced", file.readText())
    }

    // ---------------------------------------------------------------- helpers

    private fun newDestination(): File {
        val dir = Files.createTempDirectory("dsh-tar").toFile()
        created += dir
        return dir
    }

    private fun extract(archive: ByteArray): File {
        val destination = newDestination()
        GZIPInputStream(ByteArrayInputStream(gzip(archive))).use { input ->
            Bootstrap.TarReader.extract(input, destination, { false })
        }
        return destination
    }

    private fun extractExpectingFailure(archive: ByteArray): IOException {
        val destination = newDestination()
        val error = runCatching {
            GZIPInputStream(ByteArrayInputStream(gzip(archive))).use { input ->
                Bootstrap.TarReader.extract(input, destination, { false })
            }
        }.exceptionOrNull()
        assertNotNull("extraction was expected to fail", error)
        return error as? IOException
            ?: throw AssertionError("expected IOException, got ${error!!::class.java.name}: ${error.message}")
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val buffer = ByteArrayOutputStream()
        GZIPOutputStream(buffer).use { it.write(bytes) }
        return buffer.toByteArray()
    }

    private fun canCreateSymlinks(): Boolean {
        val probe = Files.createTempDirectory("dsh-symlink").toFile()
        return try {
            val link = File(probe, "probe")
            Files.createSymbolicLink(link.toPath(), probe.toPath())
            true
        } catch (e: Exception) {
            false
        } finally {
            probe.deleteRecursively()
        }
    }
}

/**
 * Builds ustar archives the way GNU tar and bsdtar do, including the GNU long
 * name/link entries ('L'/'K') and pax extended headers ('x'/'g').
 */
private class TarBuilder {

    private val bytes = ByteArrayOutputStream()

    fun file(
        name: String,
        content: ByteArray,
        mode: Int = 0b110_100_100,
        sizeField: Int = content.size,
    ): TarBuilder {
        header(name, sizeField.toLong(), '0', mode, "")
        bytes.write(content)
        pad(content.size.toLong())
        return this
    }

    fun dir(name: String, mode: Int = 0b111_101_101): TarBuilder {
        header(name.trimEnd('/') + "/", 0, '5', mode, "")
        return this
    }

    fun symlink(name: String, target: String): TarBuilder {
        header(name, 0, '2', 0b111_111_111, target)
        return this
    }

    fun hardlink(name: String, target: String): TarBuilder {
        header(name, 0, '1', 0b110_100_100, target)
        return this
    }

    /** GNU `././@LongLink` with typeflag 'L', preceding the real entry. */
    fun gnuLongName(name: String): TarBuilder {
        val body = name.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        header("././@LongLink", body.size.toLong(), 'L', 0, "")
        bytes.write(body)
        pad(body.size.toLong())
        return this
    }

    /** GNU `././@LongLink` with typeflag 'K' (long symlink target). */
    fun gnuLongLink(target: String): TarBuilder {
        val body = target.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        header("././@LongLink", body.size.toLong(), 'K', 0, "")
        bytes.write(body)
        pad(body.size.toLong())
        return this
    }

    /** pax extended header: the record length includes its own digits and space. */
    fun pax(records: Map<String, String>, type: Char = 'x'): TarBuilder {
        val body = StringBuilder()
        for ((key, value) in records) {
            val payload = "$key=$value\n"
            var length = payload.toByteArray(Charsets.UTF_8).size + 2
            while (true) {
                val candidate = "$length $payload"
                val size = candidate.toByteArray(Charsets.UTF_8).size
                if (size == length) break
                length = size
            }
            body.append(length).append(' ').append(payload)
        }
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        header("PaxHeaders.0/entry", raw.size.toLong(), type, 0b110_100_100, "")
        bytes.write(raw)
        pad(raw.size.toLong())
        return this
    }

    fun header(name: String, size: Long, type: Char, mode: Int, link: String): TarBuilder {
        val block = ByteArray(512)
        put(block, 0, 100, name.toByteArray(Charsets.UTF_8))
        put(block, 100, 8, octal(mode.toLong(), 7))
        put(block, 108, 8, octal(0, 7))
        put(block, 116, 8, octal(0, 7))
        put(block, 124, 12, octal(size, 11))
        put(block, 136, 12, octal(0, 11))
        block[156] = type.code.toByte()
        put(block, 157, 100, link.toByteArray(Charsets.UTF_8))
        put(block, 257, 6, "ustar\u0000".toByteArray(Charsets.US_ASCII))
        put(block, 263, 2, "00".toByteArray(Charsets.US_ASCII))
        for (index in 148..155) block[index] = ' '.code.toByte()
        var checksum = 0L
        for (value in block) checksum += (value.toLong() and 0xff)
        put(block, 148, 8, octal(checksum, 6) + byteArrayOf(0, ' '.code.toByte()))
        bytes.write(block)
        return this
    }

    fun finish(): ByteArray = bytes.toByteArray() + ByteArray(1024)

    private fun pad(size: Long) {
        val remainder = (size % 512L).toInt()
        if (remainder != 0) bytes.write(ByteArray(512 - remainder))
    }

    private fun put(block: ByteArray, offset: Int, length: Int, value: ByteArray) {
        System.arraycopy(value, 0, block, offset, minOf(value.size, length))
    }

    private fun octal(value: Long, digits: Int): ByteArray {
        val text = java.lang.Long.toOctalString(value).padStart(digits, '0')
        return text.toByteArray(Charsets.US_ASCII)
    }
}