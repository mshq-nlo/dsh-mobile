package dev.mshq.harness.providers

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES/GCM envelope for provider secrets, deliberately free of `android.*` types
 * so a JVM unit test can exercise it (the Android Keystore is not available in
 * local tests; [SecretPrefs] supplies the key).
 *
 * Payload: `v1:` + Base64(`iv` || ciphertext || tag), 96-bit random IV,
 * 128-bit tag. The prefix versions the format: a value that does not start with
 * it is not ours and must never be treated as plaintext.
 */
internal object SecretBox {

    private const val PREFIX = "v1:"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private val random = SecureRandom()

    fun seal(key: SecretKey, plain: String): String {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.getEncoder().encodeToString(iv + sealed)
    }

    /** Returns the plaintext, or null when the payload is malformed/tampered/foreign. */
    fun open(key: SecretKey, stored: String): String? {
        if (!stored.startsWith(PREFIX)) return null
        val bytes = try {
            Base64.getDecoder().decode(stored.removePrefix(PREFIX))
        } catch (t: IllegalArgumentException) {
            return null
        }
        // 12-byte IV + at least a 16-byte GCM tag: anything shorter cannot be ours.
        if (bytes.size < IV_BYTES + 16) return null
        val iv = bytes.copyOfRange(0, IV_BYTES)
        val ciphertext = bytes.copyOfRange(IV_BYTES, bytes.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        } catch (t: GeneralSecurityException) {
            null
        } catch (t: IllegalArgumentException) {
            null
        }
    }
}