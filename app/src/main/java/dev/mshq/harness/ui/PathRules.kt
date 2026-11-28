package dev.mshq.harness.ui

/**
 * Pure path rules for the scope editor.
 *
 * Lives apart from [SettingsSections] so the rules can be unit tested on a plain JVM
 * (no `Context`, no `Uri`, no views) and so the WebView bridge can apply exactly the
 * same canonicalisation as the native screen.
 */
internal object PathRules {

    /** Roots the harness guest must never see, whatever the scope mode says. */
    private val BLOCKED_ROOTS = listOf("/proc", "/sys", "/dev", "/system", "/data")

    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private const val PRIMARY_VOLUME = "primary"
    private const val HOME_VOLUME = "home"
    private const val INTERNAL_STORAGE = "/storage/emulated/0"
    private val VOLUME_ID = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")

    /**
     * Canonicalises a typed absolute path and refuses what must never become a scope
     * entry. Rules (the WebView bridge mirrors them one to one):
     *
     *  1. must be absolute (`/`); NUL, control characters and DEL are refused;
     *  2. `.` segments are dropped, `..` is resolved; a `..` that would walk above
     *     `/` is refused outright instead of being clamped;
     *  3. repeated `/` collapse and a trailing `/` is dropped (`/a//b/` -> `/a/b`);
     *  4. `/` itself, `/proc`, `/sys`, `/dev`, `/system` and `/data` (and anything
     *     below them) are refused;
     *  5. every path in [forbiddenRoots] is refused together with its children.
     *
     * @return the canonical path, or null when the input must be rejected.
     */
    fun normalizePath(raw: String, forbiddenRoots: List<String> = emptyList()): String? {
        val canonical = canonicalize(raw) ?: return null
        if (BLOCKED_ROOTS.any { canonical == it || canonical.startsWith("$it/") }) return null
        for (root in forbiddenRoots) {
            val clean = canonicalize(root) ?: continue
            if (canonical == clean || canonical.startsWith("$clean/")) return null
        }
        return canonical
    }

    /** Segments of an absolute path, with `.`/`..` resolved; null when unusable. */
    fun canonicalize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("/")) return null
        if (trimmed.any { it == '\u0000' || it.code < 0x20 || it == '\u007f' }) return null
        val segments = ArrayList<String>()
        for (segment in trimmed.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isEmpty()) return null else segments.removeAt(segments.size - 1)
                else -> segments.add(segment)
            }
        }
        if (segments.isEmpty()) return null // "/" is the whole filesystem
        return "/" + segments.joinToString("/")
    }

    /**
     * Document-tree URI parts -> host path.
     *
     * A tree URI looks like
     * `content://com.android.externalstorage.documents/tree/primary%3ADownload`; the
     * volume is the part of the document id before `:`:
     *  - `primary` -> `/storage/emulated/0`
     *  - `home`    -> `/storage/emulated/0/Documents`
     *  - a `XXXX-XXXX` volume id -> `/storage/XXXX-XXXX`
     *
     * @param authority the URI authority (null for a relative/opaque URI).
     * @param documentId the tree document id, i.e. `DocumentsContract.getTreeDocumentId(uri)`;
     *        null when the URI is not a tree URI (a plain document URI throws there).
     * @return the host path, or null when the volume is unknown.
     */
    fun treePathFor(authority: String?, documentId: String?): String? {
        if (!EXTERNAL_STORAGE_AUTHORITY.equals(authority, ignoreCase = true)) return null
        val id = documentId ?: return null
        val volume = id.substringBefore(':', missingDelimiterValue = "")
        val relative = id.substringAfter(':', missingDelimiterValue = "").trim('/')
        val root = when {
            volume.equals(PRIMARY_VOLUME, ignoreCase = true) -> INTERNAL_STORAGE
            volume.equals(HOME_VOLUME, ignoreCase = true) -> "$INTERNAL_STORAGE/Documents"
            VOLUME_ID.matches(volume) -> "/storage/$volume"
            else -> return null
        }
        return if (relative.isEmpty()) root else "$root/$relative"
    }
}
