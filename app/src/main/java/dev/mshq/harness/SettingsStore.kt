package dev.mshq.harness

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.mshq.harness.providers.ProviderStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistence for [AppSettings]. Providers are delegated to ProviderStore so the
 * list has exactly one owner.
 */
object SettingsStore {

    private const val PREFS = "dsh_mobile_settings"
    private const val KEY = "settings_json"

    /**
     * Serialises every read-modify-write of the settings document.
     *
     * Why a plain monitor and not a coroutine `Mutex`: [load]/[save]/[update] are
     * synchronous, non-suspending APIs and they are called from three different
     * places — the UI thread (`SettingsActivity.persist`), the WebView bridge
     * (`NativeBridge.applyScope`/`reseed`, which runs on the bridge's own executor)
     * and the service. A `Mutex` would force every one of them to become `suspend`.
     *
     * The critical sections are tiny (one prefs read, one prefs write, one StateFlow
     * assignment) and never call back into a caller that could already hold the same
     * monitor, so a monitor is sufficient and cannot deadlock. It is reentrant on the
     * JVM, which is what lets [update] hold it while calling [load] and [save].
     * Process-wide scope matches the single `SettingsStore` object and the fact that
     * SharedPreferences is itself process-wide; the app runs everything (activity,
     * bridge, foreground service) in one process.
     */
    private val lock = Any()

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(ctx: Context): AppSettings = synchronized(lock) {
        val raw = prefs(ctx).getString(KEY, null) ?: return AppSettings()
        return runCatching { fromJson(JSONObject(raw)) }
            .map { it.copy(providers = ProviderStore.load(ctx)) }
            .getOrElse { AppSettings(providers = ProviderStore.load(ctx)) }
    }

    fun save(ctx: Context, s: AppSettings) = synchronized(lock) {
        prefs(ctx).edit { putString(KEY, toJson(s).toString()) }
        App.instance.settings.value = s
    }

    fun update(ctx: Context, block: (AppSettings) -> AppSettings): AppSettings =
        readModifyWrite(lock, { load(ctx) }, { save(ctx, it) }, block)

    /**
     * The read-modify-write step of [update] with storage abstracted away, so a JVM
     * test can prove that concurrent updates do not lose each other's changes
     * (see `SettingsStoreTest`). Production code always passes [lock].
     */
    internal fun <T> readModifyWrite(
        guard: Any,
        read: () -> T,
        write: (T) -> Unit,
        block: (T) -> T,
    ): T = synchronized(guard) {
        val next = block(read())
        write(next)
        next
    }

    // ---------------------------------------------------------------- codec

    fun toJson(s: AppSettings): JSONObject = JSONObject().apply {
        put("scope", JSONObject().apply {
            put("mode", s.scope.mode.name)
            put("allowed", JSONArray(s.scope.allowedPaths))
            put("denied", JSONArray(s.scope.deniedPaths))
            put("includeHome", s.scope.includeHome)
            put("root", s.scope.rootEnabled)
        })
        put("dshHome", s.dshHome ?: JSONObject.NULL)
        put("keepAwake", s.keepAwake)
        put("startOnBoot", s.startOnBoot)
        put("autoRootFallback", s.autoRootFallback)
        put("autoRootConsentAsked", s.autoRootConsentAsked)
    }

    private fun fromJson(o: JSONObject): AppSettings {
        val scopeO = o.optJSONObject("scope")
        val scope = if (scopeO == null) ScopeConfig() else ScopeConfig(
            mode = runCatching { ScopeMode.valueOf(scopeO.optString("mode", ScopeMode.SDCARD.name)) }
                .getOrDefault(ScopeMode.SDCARD),
            allowedPaths = scopeO.optJSONArray("allowed").toStringList(),
            deniedPaths = scopeO.optJSONArray("denied").toStringList(),
            includeHome = scopeO.optBoolean("includeHome", true),
            rootEnabled = scopeO.optBoolean("root", false),
        )
        return AppSettings(
            scope = scope,
            providers = emptyList(),
            dshHome = o.optString("dshHome").takeIf { it.isNotBlank() && it != "null" },
            // Off by default: a permanent PARTIAL_WAKE_LOCK on a phone is a battery decision
            // the user has to make explicitly (Settings → «не гасить экран»).
            keepAwake = o.optBoolean("keepAwake", false),
            startOnBoot = o.optBoolean("startOnBoot", false),
            // Absent key means "the previous behaviour": the switch is on, because on the
            // kernels this app targets proot cannot exec a guest binary and an app that
            // installs but never starts is worse than a documented root fallback. A stored
            // `false` (the user turned it off) stays off.
            autoRootFallback = o.optBoolean("autoRootFallback", true),
            autoRootConsentAsked = o.optBoolean("autoRootConsentAsked", false),
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) {
            val v = optString(i, "").trim()
            if (v.isNotEmpty()) out += v
        }
        return out
    }
}