package dev.mshq.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ServicePrefs] needs an Android `Context`, but the policy that keeps
 * SharedPreferences off the main thread is [BooleanPrefCache] and is pure.
 */
class BooleanPrefCacheTest {

    @Test
    fun coldCacheAnswersWithTheDefault() {
        val mirror = BooleanPrefCache(defaultValue = true)

        assertTrue("the cold value is the default", mirror.cached)
        assertTrue(mirror.cached)
        assertFalse(BooleanPrefCache(defaultValue = false).cached)
    }

    @Test
    fun getLoadsOnceAndRemembersTheValue() {
        var loads = 0
        val mirror = BooleanPrefCache(defaultValue = true)

        assertFalse(mirror.get { loads++; false })
        assertEquals(1, loads)
        assertFalse("the second read comes from the mirror", mirror.get { loads++; true })
        assertEquals(1, loads)
        assertFalse(mirror.cached)
    }

    @Test
    fun primeIsIdempotentAndKeepsTheDefaultOnFailure() {
        var loads = 0
        val mirror = BooleanPrefCache(defaultValue = false)

        mirror.prime { loads++; true }
        mirror.prime { loads++; false }
        assertEquals("the second prime is a no-op", 1, loads)
        assertTrue(mirror.cached)

        val failing = BooleanPrefCache(defaultValue = true)
        failing.prime { error("prefs unavailable") }
        assertTrue("a failed load keeps the default", failing.cached)
    }

    @Test
    fun getKeepsTheDefaultWhenTheLoaderFails() {
        val mirror = BooleanPrefCache(defaultValue = true)
        assertTrue(mirror.get { error("prefs unavailable") })
    }

    @Test
    fun setWinsOverLaterLoads() {
        var loads = 0
        val mirror = BooleanPrefCache(defaultValue = true)

        mirror.set(false)
        assertFalse(mirror.cached)
        assertFalse("a warm mirror never touches the loader", mirror.get { loads++; true })
        assertEquals(0, loads)
    }
}
