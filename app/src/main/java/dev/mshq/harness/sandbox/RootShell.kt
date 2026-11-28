package dev.mshq.harness.sandbox

import android.content.Context
import dev.mshq.harness.ExecResult
import dev.mshq.harness.RootState
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * The only place in the app that talks to `su`.
 *
 * Everything here is synchronous and can block for the length of the timeout, so
 * **callers must run it off the main thread** (the harness service does it on
 * `Dispatchers.IO`). Results are cached briefly: [state] for 10 s, [canMount] for
 * 60 s, the resolved `su` path for 10 s.
 *
 * No Magisk/KernelSU internals are assumed: we try the classic locations and then
 * `su` on `PATH`, and treat "no su" as a normal, non-exceptional outcome.
 */
object RootShell {

    private const val STATE_TTL_MS = 10_000L
    private const val MOUNT_TTL_MS = 60_000L
    private const val SU_TTL_MS = 10_000L
    private const val PROBE_TIMEOUT_MS = 2_000L
    private const val MOUNT_PROBE_TIMEOUT_MS = 8_000L
    private const val MAX_CAPTURED_CHARS = 512 * 1024

    /** Exit code used when the command was killed because it exceeded the timeout. */
    const val CODE_TIMEOUT = 124

    /** Exit code used when there is no `su` at all. */
    const val CODE_NO_SU = 127

    private val SU_CANDIDATES = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
    )

    private val lock = Any()
    private var stateCache: Cached<RootState>? = null
    private var mountCache: Cached<Boolean>? = null
    private var pidNsCache: Cached<Boolean>? = null
    private var suCache: Cached<String?>? = null

    private data class Cached<T>(val at: Long, val value: T)

    /** Drop every cached probe result; called after a failed launch. */
    fun invalidate() {
        synchronized(lock) {
            stateCache = null
            mountCache = null
            pidNsCache = null
            suCache = null
        }
    }

    /** Path of the `su` binary, or `null` when the device is not rooted. Cached 10 s. */
    fun suBinary(): String? {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            suCache?.let { if (now - it.at < SU_TTL_MS) return it.value }
        }
        val found = probeSu()
        synchronized(lock) { suCache = Cached(System.currentTimeMillis(), found) }
        return found
    }

    /**
     * Whether root is usable. Probes `su -c id` with a 2 s timeout and caches the
     * answer for 10 s.
     *
     * @param ctx accepted for API symmetry (and for future per-user probes); the
     *        probe itself only needs the filesystem and `su`.
     */
    fun state(ctx: Context? = null): RootState {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            stateCache?.let { if (now - it.at < STATE_TTL_MS) return it.value }
        }
        val fresh = probeState()
        synchronized(lock) { stateCache = Cached(System.currentTimeMillis(), fresh) }
        return fresh
    }

    /**
     * Whether a private mount namespace can be created here — this is what
     * separates "real" invisibility from proot's path rewriting. Cached 60 s.
     *
     * The probe deliberately touches **nothing**: an earlier version ran
     * `mount -o remount,rw /` to wake up the root manager, which is a write to the
     * host filesystem just to ask a question. `unshare -m true` is enough.
     */
    fun canMount(ctx: Context? = null): Boolean {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            mountCache?.let { if (now - it.at < MOUNT_TTL_MS) return it.value }
        }
        val fresh = probeMount()
        synchronized(lock) { mountCache = Cached(System.currentTimeMillis(), fresh) }
        return fresh
    }

    /**
     * Whether a **private PID namespace** can be created as well. Cached 60 s.
     *
     * This is the difference between `unshare -m` (mount isolation only, while
     * `/proc/1/root` still points at the host root) and `unshare -m -p -f` (the guest
     * gets its own pid space and a procfs that only sees itself). The launch path
     * asks for this and falls back to mount-only isolation with a warning when the
     * kernel refuses.
     */
    fun canPidNamespace(ctx: Context? = null): Boolean {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            pidNsCache?.let { if (now - it.at < MOUNT_TTL_MS) return it.value }
        }
        val fresh = probePidNamespace()
        synchronized(lock) { pidNsCache = Cached(System.currentTimeMillis(), fresh) }
        return fresh
    }

    /**
     * Run [cmd] through `su -c`, capturing stdout and stderr separately.
     *
     * On timeout the process is killed, whatever was already read is returned and
     * [ExecResult.code] is [CODE_TIMEOUT]; the partial stderr gets a timeout note.
     *
     * @param ctx accepted for API symmetry; callers must be off the main thread.
     */
    fun exec(ctx: Context? = null, cmd: String, timeoutMs: Long = 30_000): ExecResult {
        val su = suBinary()
            ?: return ExecResult(CODE_NO_SU, "", "su не найден: устройство не рутировано")
        return runCommand(listOf(su, "-c", cmd), timeoutMs)
    }

    // --------------------------------------------------------------- probing

    private fun probeSu(): String? {
        for (candidate in SU_CANDIDATES) {
            val file = File(candidate)
            if (file.exists() && file.canExecute()) return candidate
        }
        // Last resort: `su` somewhere on the inherited PATH.
        val path = System.getenv("PATH").orEmpty()
        for (dir in path.split(':')) {
            if (dir.isBlank()) continue
            val file = File(dir, "su")
            if (file.exists() && file.canExecute()) return file.absolutePath
        }
        return null
    }

    private fun probeState(): RootState {
        val su = suBinary() ?: return RootState.Denied("su не найден: устройство не рутировано")
        val result = runCommand(listOf(su, "-c", "id"), PROBE_TIMEOUT_MS)
        when {
            result.code == CODE_TIMEOUT -> return RootState.Unknown
            result.ok && result.stdout.contains("uid=0") -> return RootState.Available(su, 0)
            result.ok -> return RootState.Unknown
        }
        val tail = (result.stderr.ifBlank { result.stdout }).trim().lineSequence().firstOrNull().orEmpty()
        return RootState.Denied(
            if (tail.isEmpty()) "su вернул код ${result.code}" else "su отклонил запрос: $tail",
        )
    }

    private fun probeMount(): Boolean {
        val su = suBinary() ?: return false
        val cmd = "PATH=/system/bin:/system/xbin:/sbin:/vendor/bin:\$PATH; " +
            "command -v unshare >/dev/null 2>&1 && " +
            "(unshare -m true || unshare --mount true)"
        return runCommand(listOf(su, "-c", cmd), MOUNT_PROBE_TIMEOUT_MS).ok
    }

    /** `unshare -p` refuses to run without `-f`; the fork is what makes the probe real. */
    private fun probePidNamespace(): Boolean {
        val su = suBinary() ?: return false
        val cmd = "PATH=/system/bin:/system/xbin:/sbin:/vendor/bin:\$PATH; " +
            "unshare -m -p -f true >/dev/null 2>&1"
        return runCommand(listOf(su, "-c", cmd), MOUNT_PROBE_TIMEOUT_MS).ok
    }

    // -------------------------------------------------------------- processes

    /**
     * Run an arbitrary host command (no `su`) with captured output and a hard
     * timeout. Shared with [Bootstrap] so the module has one process runner.
     * Callers must be off the main thread.
     */
    fun runCommand(command: List<String>, timeoutMs: Long): ExecResult {
        val builder = ProcessBuilder(command)
        builder.redirectErrorStream(false)
        val process = try {
            builder.start()
        } catch (e: IOException) {
            return ExecResult(CODE_NO_SU, "", "не удалось запустить ${command.firstOrNull()}: ${e.message}")
        }

        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val stdoutReader = reader(process.inputStream, stdout)
        val stderrReader = reader(process.errorStream, stderr)

        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            false
        }
        if (!finished) {
            process.destroy()
            if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
            stdoutReader.join(1_000)
            stderrReader.join(1_000)
            return ExecResult(
                CODE_TIMEOUT,
                snapshot(stdout),
                snapshot(stderr) + "\n[timeout ${timeoutMs}ms]",
            )
        }
        stdoutReader.join(2_000)
        stderrReader.join(2_000)
        return ExecResult(process.exitValue(), snapshot(stdout), snapshot(stderr))
    }

    private fun reader(input: InputStream, sink: StringBuilder): Thread {
        val thread = Thread {
            try {
                input.use { stream ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        synchronized(sink) {
                            if (sink.length < MAX_CAPTURED_CHARS) {
                                sink.append(String(buffer, 0, read, Charsets.UTF_8))
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Process died or the stream was closed by destroy(): nothing to do.
            }
        }
        thread.isDaemon = true
        thread.start()
        return thread
    }

    private fun snapshot(sink: StringBuilder): String = synchronized(sink) { sink.toString() }
}