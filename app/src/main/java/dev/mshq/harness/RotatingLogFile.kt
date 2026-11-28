package dev.mshq.harness

import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Append-only text log that rotates by size and by day.
 *
 * Policy:
 *  - the live file is `harness.log`, rotated copies are `harness.log.1` (newest)
 *    through `harness.log.N`; nothing else is kept;
 *  - before every append a rotation is attempted when the live file reached
 *    [maxBytes] or when its last write happened on a different local day;
 *  - rotation *renames* the live file, it never truncates it, so an abrupt process
 *    death cannot lose the lines already on disk -- the worst case is one partially
 *    written trailing record;
 *  - every record is flushed by the append that wrote it ([FileOutputStream] closed
 *    per append), so a kill cannot drop more than the record being written;
 *  - if a rename fails, the live file may grow up to [HARD_CAP_FACTOR] x [maxBytes]
 *    and then new records are dropped. An exception must not turn into an unbounded
 *    log, and nothing here throws to the caller.
 *
 * Pure `java.io`/`java.time`, no Android API, so [RotatingLogFileTest] pins the whole
 * policy on a plain JVM. Thread-safe: [append] serializes on an internal lock.
 */
class RotatingLogFile(
    private val file: File,
    maxBytes: Long = DEFAULT_MAX_BYTES,
    keepFiles: Int = DEFAULT_KEEP_FILES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
) {
    private val limit = maxBytes.coerceAtLeast(MIN_BYTES)
    private val copies = keepFiles.coerceAtLeast(1)
    private val lock = Any()

    /**
     * Appends [text] verbatim (the caller adds the trailing newline).
     *
     * @return true when the record reached the disk, false when it was dropped or the
     *         write failed. Never throws.
     */
    fun append(text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        return runCatching {
            synchronized(lock) { appendLocked(bytes) }
        }.getOrDefault(false)
    }

    private fun appendLocked(bytes: ByteArray): Boolean {
        val rotated = rotateIfNeeded()
        // A failed rotation is the only way to get here with a full file: stop growing
        // instead of filling the data partition.
        if (!rotated && file.length() + bytes.size > limit * HARD_CAP_FACTOR) return false
        return write(bytes)
    }

    /** True when it is safe to append (nothing to rotate, or the rotation succeeded). */
    private fun rotateIfNeeded(): Boolean {
        if (!file.exists()) return true
        val tooBig = file.length() >= limit
        val newDay = dayOf(file.lastModified()) != dayOf(clock())
        if (!tooBig && !newDay) return true
        return rotate()
    }

    private fun rotate(): Boolean {
        val parent = file.parentFile ?: return false
        // Oldest first: a copy is moved (or dropped) before anything can overwrite it.
        runCatching { File(parent, copyName(copies)).takeIf { it.exists() }?.delete() }
        for (index in copies - 1 downTo 1) {
            val from = File(parent, copyName(index))
            if (from.exists() && !renameSafely(from, File(parent, copyName(index + 1)))) return false
        }
        return renameSafely(file, File(parent, copyName(1)))
    }

    private fun write(bytes: ByteArray): Boolean = runCatching {
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { stream ->
            stream.write(bytes)
            stream.flush()
        }
        true
    }.getOrDefault(false)

    private fun renameSafely(from: File, to: File): Boolean =
        runCatching { rename(from, to) }.getOrDefault(false)

    private fun copyName(index: Int): String = "${file.name}.$index"

    private fun dayOf(millis: Long): LocalDate =
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()

    companion object {
        /** 512 KiB: several days of orphan/pid lines before the oldest is dropped. */
        const val DEFAULT_MAX_BYTES = 512L * 1024L

        /** Live file plus `.1`..`.3`. */
        const val DEFAULT_KEEP_FILES = 3

        private const val MIN_BYTES = 1L

        /** Size ceiling once rotation no longer works, as a multiple of the threshold. */
        private const val HARD_CAP_FACTOR = 2L
    }
}
