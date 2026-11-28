package dev.mshq.harness.providers

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Android Keystore is empty in local unit tests, so [SecretPrefs] itself is
 * not exercised here; [SecretBox] is the pure serialization seam it uses and is
 * tested with a plain JVM AES key of the same shape (256-bit AES, GCM, 128-bit tag).
 */
class SecretBoxTest {

    private fun aesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun roundTripRestoresPlaintext() {
        val key = aesKey()
        val sealed = SecretBox.seal(key, "sk-provider-1234567890")
        assertNotEquals("sk-provider-1234567890", sealed)
        assertEquals("sk-provider-1234567890", SecretBox.open(key, sealed))
    }

    @Test
    fun payloadIsVersionedAndBase64() {
        val sealed = SecretBox.seal(aesKey(), "x")
        assertTrue("must start with the format version", sealed.startsWith("v1:"))
        assertFalse("no whitespace in the prefs value", sealed.any { it.isWhitespace() })
        assertNull("unversioned plaintext is not accepted as a payload", SecretBox.open(aesKey(), "x"))
    }

    @Test
    fun samePlaintextGetsDifferentCiphertext() {
        val key = aesKey()
        val first = SecretBox.seal(key, "same-secret")
        val second = SecretBox.seal(key, "same-secret")
        assertNotEquals("random IV per record", first, second)
        assertEquals("same-secret", SecretBox.open(key, first))
        assertEquals("same-secret", SecretBox.open(key, second))
    }

    @Test
    fun tamperedPayloadIsRejected() {
        val key = aesKey()
        val sealed = SecretBox.seal(key, "secret-value")
        val tampered = sealed.dropLast(1) + if (sealed.last() == 'A') 'B' else 'A'
        assertNull(SecretBox.open(key, tampered))
    }

    @Test
    fun wrongKeyIsRejected() {
        val sealed = SecretBox.seal(aesKey(), "secret-value")
        assertNull(SecretBox.open(aesKey(), sealed))
    }

    @Test
    fun malformedPayloadsAreRejected() {
        val key = aesKey()
        assertNull(SecretBox.open(key, ""))
        assertNull(SecretBox.open(key, "v1:"))
        assertNull(SecretBox.open(key, "v1:%%%not-base64%%%"))
        assertNull(SecretBox.open(key, "v1:AAAA"))
        assertNull(SecretBox.open(key, "v2:AAAA"))
    }
}