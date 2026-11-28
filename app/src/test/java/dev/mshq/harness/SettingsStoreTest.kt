package dev.mshq.harness

import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Guards the lost-update fix in [SettingsStore].
 *
 * `update()` itself needs an Android `Context`, so the test drives the exact step it
 * shares with production — [SettingsStore.readModifyWrite] with the same monitor
 * semantics. `counter` below is deliberately a plain, non-atomic variable: without
 * the guard the increments overlap and the total comes out short.
 */
class SettingsStoreTest {

    @Test
    fun concurrentUpdatesDoNotLoseWrites() {
        val guard = Any()
        var counter = 0
        val threads = 8
        val perThread = 250
        val start = CountDownLatch(1)
        val workers = (1..threads).map {
            Thread {
                start.await()
                repeat(perThread) {
                    SettingsStore.readModifyWrite<Int>(
                        guard = guard,
                        read = { counter },
                        write = { counter = it },
                        block = { it + 1 },
                    )
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(30_000) }
        assertEquals(threads * perThread, counter)
    }

    @Test
    fun blockSeesTheValueWrittenByThePreviousUpdate() {
        val guard = Any()
        var stored = ""
        fun update(block: (String) -> String) =
            SettingsStore.readModifyWrite<String>(guard, { stored }, { stored = it }, block)

        update { it + "a" }
        update { it + "b" }
        update { it.uppercase() }
        assertEquals("AB", stored)
    }

    @Test
    fun guardIsSerialisingDifferentCallers() {
        // Two independent "screens" updating their own field of the same document must
        // not clobber each other: with one guard the result is deterministic.
        val guard = Any()
        var document = ""
        val a = Thread {
            repeat(500) {
                SettingsStore.readModifyWrite<String>(guard, { document }, { document = it }) { it + "a" }
            }
        }
        val b = Thread {
            repeat(500) {
                SettingsStore.readModifyWrite<String>(guard, { document }, { document = it }) { it + "b" }
            }
        }
        a.start(); b.start(); a.join(30_000); b.join(30_000)
        assertEquals(1000, document.length)
        assertEquals(500, document.count { it == 'a' })
        assertEquals(500, document.count { it == 'b' })
    }
}
