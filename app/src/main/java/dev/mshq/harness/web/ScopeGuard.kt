package dev.mshq.harness.web

import dev.mshq.harness.ScopeConfig
import dev.mshq.harness.ScopeMode

/**
 * Security check for `setScope`: a payload that widens the harness view must be
 * confirmed natively, no matter what "ack" flag the page sends.
 *
 * Widening is one of:
 *  - the mode moves towards more access (FULL is the widest, SINGLE_DIR the
 *    narrowest of the five);
 *  - under WHITELIST/SINGLE_DIR a directory becomes visible that was not before;
 *  - under BLACKLIST a deny entry disappears, so that path becomes visible;
 *  - `includeHome` turns on (Termux/DSH home directories become visible);
 *  - `rootEnabled` turns on (the harness starts through su/chroot).
 *
 * Deliberately pure Kotlin (only the Contracts types): the rules are unit tested on
 * the JVM in `ScopeGuardTest`, without an Android runtime.
 */
object ScopeGuard {

    /** Higher means "sees less"; a move to a lower value moves towards FULL. */
    private val RESTRICTIVENESS = mapOf(
        ScopeMode.SINGLE_DIR to 5,
        ScopeMode.WHITELIST to 4,
        ScopeMode.BLACKLIST to 3,
        ScopeMode.SDCARD to 2,
        ScopeMode.FULL to 1,
    )

    /** How many paths the confirmation dialog lists before it truncates. */
    const val LISTED_PATHS = 6

    /** true when applying [next] over [current] opens something that was closed. */
    fun requiresConfirmation(current: ScopeConfig, next: ScopeConfig): Boolean {
        if (!current.includeHome && next.includeHome) return true
        if (!current.rootEnabled && next.rootEnabled) return true
        val before = RESTRICTIVENESS.getValue(current.mode)
        val after = RESTRICTIVENESS.getValue(next.mode)
        if (after < before) return true
        if (after > before) return false
        return when (next.mode) {
            ScopeMode.WHITELIST, ScopeMode.SINGLE_DIR ->
                (next.allowedPaths.toSet() - current.allowedPaths.toSet()).isNotEmpty()
            ScopeMode.BLACKLIST ->
                (current.deniedPaths.toSet() - next.deniedPaths.toSet()).isNotEmpty()
            ScopeMode.SDCARD, ScopeMode.FULL -> false
        }
    }

    /**
     * What the native confirmation dialog says exactly; `null` when [next] does not
     * widen anything and no dialog is needed.
     */
    fun expansionSummary(current: ScopeConfig, next: ScopeConfig): String? {
        if (!requiresConfirmation(current, next)) return null
        val lines = ArrayList<String>()
        if (next.mode == ScopeMode.FULL && current.mode != ScopeMode.FULL) {
            lines += "Режим FULL: харнесс увидит все файлы устройства, включая ключи " +
                "и данные приложений."
        } else if (RESTRICTIVENESS.getValue(next.mode) < RESTRICTIVENESS.getValue(current.mode)) {
            lines += "Область видимости расширится: ${current.mode.name} → ${next.mode.name}."
        }
        if (!current.includeHome && next.includeHome) {
            lines += "Появится доступ к домашнему каталогу харнесса и Termux."
        }
        if (!current.rootEnabled && next.rootEnabled) {
            lines += "Харнесс будет запущен с root через su (chroot вместо proot)."
        }
        if (next.mode == current.mode) {
            val opened = when (next.mode) {
                ScopeMode.WHITELIST, ScopeMode.SINGLE_DIR ->
                    (next.allowedPaths.toSet() - current.allowedPaths.toSet()).toList()
                ScopeMode.BLACKLIST ->
                    (current.deniedPaths.toSet() - next.deniedPaths.toSet()).toList()
                else -> emptyList()
            }
            if (opened.isNotEmpty()) lines += "Станут видны пути: " + formatPaths(opened)
        }
        return lines.joinToString("\n\n").ifBlank { "Область доступа расширится." }
    }

    private fun formatPaths(paths: List<String>): String {
        val head = paths.take(LISTED_PATHS)
        val rest = paths.size - head.size
        return (head + if (rest > 0) listOf("… ещё $rest") else emptyList()).joinToString(", ")
    }
}