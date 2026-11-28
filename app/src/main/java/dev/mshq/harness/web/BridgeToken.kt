package dev.mshq.harness.web

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Per-load secret that authorises page -> app calls.
 *
 * The page never learns this value through an observable channel (no window
 * property, no handshake message): [WebShellView] embeds it into the skin it
 * evaluates as its own script, so the token lives only in that script's closure.
 * A script that merely runs on the page — including HTML the model rendered — can
 * send bridge requests but cannot read the token, and every request without the
 * current token is refused and logged.
 *
 * A token is rotated for every trusted page load: values from an earlier document
 * (a replayed or cached request) no longer match, which is the "reused token" case
 * the review asks to reject. Comparison is constant-time so a wrong token cannot be
 * guessed byte-by-byte from timing.
 */
internal class BridgeToken {

    @Volatile
    private var current: String? = null

    private val random = SecureRandom()

    /** Issues a fresh token and invalidates the previous one. */
    fun rotate(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        val value = hex(bytes)
        current = value
        return value
    }

    /** true only for the token handed out for the page that is on screen now. */
    fun matches(candidate: String?): Boolean {
        val expected = current ?: return false
        if (candidate.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8),
        )
    }

    /** Closes the gate: while no token is issued, every call is refused. */
    fun clear() {
        current = null
    }

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    private companion object {
        /** 24 random bytes = 48 hex chars: plenty for a value that lives one page. */
        const val TOKEN_BYTES = 24

        const val HEX = "0123456789abcdef"
    }
}
