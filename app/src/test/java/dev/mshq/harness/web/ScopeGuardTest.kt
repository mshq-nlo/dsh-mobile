package dev.mshq.harness.web

import dev.mshq.harness.ScopeConfig
import dev.mshq.harness.ScopeMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the rule that decides when `setScope` needs a native confirmation.
 *
 * This is the security decision behind the dialog: the page's own "ack" flag is
 * ignored, and `ScopeGuard` is what turns a payload into "ask the human" or "apply
 * silently". Pure Kotlin, so it runs on the JVM without an Android runtime.
 */
class ScopeGuardTest {

    private fun scope(
        mode: ScopeMode = ScopeMode.SDCARD,
        allowed: List<String> = emptyList(),
        denied: List<String> = emptyList(),
        includeHome: Boolean = false,
        root: Boolean = false,
    ) = ScopeConfig(
        mode = mode,
        allowedPaths = allowed,
        deniedPaths = denied,
        includeHome = includeHome,
        rootEnabled = root,
    )

    @Test
    fun wideningTowardsFullNeedsConfirmation() {
        assertTrue(ScopeGuard.requiresConfirmation(scope(), scope(mode = ScopeMode.FULL)))
        assertTrue(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.SINGLE_DIR, allowed = listOf("/data/x")),
                scope(mode = ScopeMode.SDCARD),
            ),
        )
    }

    @Test
    fun narrowingNeedsNoConfirmation() {
        assertFalse(ScopeGuard.requiresConfirmation(scope(mode = ScopeMode.FULL), scope()))
        assertFalse(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.SDCARD),
                scope(mode = ScopeMode.SINGLE_DIR, allowed = listOf("/data/x")),
            ),
        )
    }

    @Test
    fun identicalScopeNeedsNoConfirmation() {
        val config = scope(mode = ScopeMode.WHITELIST, allowed = listOf("/data/a"))
        assertFalse(ScopeGuard.requiresConfirmation(config, config.copy()))
    }

    @Test
    fun enablingHomeNeedsConfirmation() {
        assertTrue(
            ScopeGuard.requiresConfirmation(
                scope(includeHome = false),
                scope(includeHome = true),
            ),
        )
        // ...and turning it off again does not.
        assertFalse(
            ScopeGuard.requiresConfirmation(
                scope(includeHome = true),
                scope(includeHome = false),
            ),
        )
    }

    @Test
    fun enablingRootNeedsConfirmation() {
        assertTrue(ScopeGuard.requiresConfirmation(scope(), scope(root = true)))
        assertFalse(ScopeGuard.requiresConfirmation(scope(root = true), scope()))
    }

    @Test
    fun newWhitelistPathNeedsConfirmation() {
        assertTrue(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.WHITELIST, allowed = listOf("/data/a")),
                scope(mode = ScopeMode.WHITELIST, allowed = listOf("/data/a", "/data/b")),
            ),
        )
        assertFalse(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.WHITELIST, allowed = listOf("/data/a", "/data/b")),
                scope(mode = ScopeMode.WHITELIST, allowed = listOf("/data/a")),
            ),
        )
    }

    @Test
    fun newSingleDirNeedsConfirmation() {
        assertTrue(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.SINGLE_DIR, allowed = listOf("/data/a")),
                scope(mode = ScopeMode.SINGLE_DIR, allowed = listOf("/data/b")),
            ),
        )
    }

    @Test
    fun removingADeniedPathNeedsConfirmation() {
        assertTrue(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.BLACKLIST, denied = listOf("/data/x", "/data/y")),
                scope(mode = ScopeMode.BLACKLIST, denied = listOf("/data/x")),
            ),
        )
        // Adding a denial hides more: no dialog.
        assertFalse(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.BLACKLIST, denied = listOf("/data/x")),
                scope(mode = ScopeMode.BLACKLIST, denied = listOf("/data/x", "/data/y")),
            ),
        )
    }

    @Test
    fun pathListsAreIgnoredWhileTheModeIsWider() {
        // SDCARD/FULL do not use the lists at all, so editing them there opens nothing.
        assertFalse(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.SDCARD),
                scope(mode = ScopeMode.SDCARD, allowed = listOf("/data/a")),
            ),
        )
        assertFalse(
            ScopeGuard.requiresConfirmation(
                scope(mode = ScopeMode.FULL),
                scope(mode = ScopeMode.FULL, denied = listOf("/data/a")),
            ),
        )
    }

    @Test
    fun summaryNamesTheFullModeDanger() {
        val summary = ScopeGuard.expansionSummary(scope(), scope(mode = ScopeMode.FULL))
        assertNotNull(summary)
        assertTrue(summary!!.contains("FULL"))
    }

    @Test
    fun summaryIsNullWhenNothingOpens() {
        assertNull(ScopeGuard.expansionSummary(scope(), scope()))
        assertNull(ScopeGuard.expansionSummary(scope(mode = ScopeMode.FULL), scope()))
    }

    @Test
    fun summaryNamesTheModeTransitionAndExtras() {
        val summary = ScopeGuard.expansionSummary(
            scope(includeHome = false),
            scope(mode = ScopeMode.FULL, includeHome = true, root = true),
        )!!
        assertTrue(summary.contains("FULL"))
        assertTrue(summary.contains("домашн"))
        assertTrue(summary.contains("root"))
    }

    @Test
    fun summaryListsTheOpenedPathsAndTruncates() {
        val opened = (1..9).map { "/data/p$it" }
        val summary = ScopeGuard.expansionSummary(
            scope(mode = ScopeMode.WHITELIST),
            scope(mode = ScopeMode.WHITELIST, allowed = opened),
        )!!
        assertTrue(summary.contains("/data/p1"))
        assertTrue(summary.contains("/data/p6"))
        assertFalse(summary.contains("/data/p7"))
        assertTrue(summary.contains("ещё 3"))
    }

    @Test
    fun summaryListsOpenedBlacklistPaths() {
        val summary = ScopeGuard.expansionSummary(
            scope(mode = ScopeMode.BLACKLIST, denied = listOf("/data/x", "/data/y")),
            scope(mode = ScopeMode.BLACKLIST, denied = listOf("/data/x")),
        )!!
        assertTrue(summary.contains("/data/y"))
    }
}