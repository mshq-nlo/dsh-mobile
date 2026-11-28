package dev.mshq.harness.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract-level coverage for [SecretPrefs]' destructive path.
 *
 * The object itself needs an Android `Context` (SharedPreferences + AndroidKeyStore),
 * so the parts pinned here are exactly the pure decisions the destructive path makes:
 * which keys `clear()` removes must never include the migration marker, otherwise the
 * next read re-imports the (emptied) legacy file and reports a store that was never
 * migrated. `ProviderStore.clearSecrets` is a one-line delegate to `clear()` and is
 * covered by the same contract.
 */
class SecretPrefsTest {

    @Test
    fun clearKeepsTheMigrationMarker() {
        val stored = setOf("OPENAI_API_KEY", "ANTHROPIC_API_KEY", SecretPrefs.MIGRATED_KEY)
        assertEquals(
            setOf("OPENAI_API_KEY", "ANTHROPIC_API_KEY"),
            SecretPrefs.secretKeysToClear(stored),
        )
    }

    @Test
    fun clearOnAnEmptyStoreRemovesNothing() {
        assertTrue(SecretPrefs.secretKeysToClear(emptySet()).isEmpty())
        assertTrue(SecretPrefs.secretKeysToClear(setOf(SecretPrefs.MIGRATED_KEY)).isEmpty())
    }

    @Test
    fun clearRemovesEveryNonMarkerKeyEvenWithOddNames() {
        val stored = setOf("A", "B", "\$", "hm:migrated-v1-other", SecretPrefs.MIGRATED_KEY)
        val removed = SecretPrefs.secretKeysToClear(stored)
        assertTrue(removed.contains("\$"))
        assertTrue(removed.contains("hm:migrated-v1-other"))
        assertFalse(removed.contains(SecretPrefs.MIGRATED_KEY))
        assertEquals(4, removed.size)
    }
}