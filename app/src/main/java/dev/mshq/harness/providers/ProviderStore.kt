package dev.mshq.harness.providers

import android.content.Context
import android.util.Log
import dev.mshq.harness.ModelSpec
import dev.mshq.harness.ProviderKind
import dev.mshq.harness.ProviderSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent provider catalogue shared with the WebView bridge.
 *
 * Storage is a single SharedPreferences file ("providers") holding one JSON
 * array. The array element shape is exactly what the `providers()` bridge
 * method hands to the panel:
 *
 * ```json
 * [{"id","displayName","kind","api","baseURL","apiKeyEnv","headers":{},"models":[
 *    {"id","name","contextWindow","maxTokens","input":[]}]}]
 * ```
 *
 * `kind` is the [ProviderKind] enum name. API key *values* never live in this
 * file: [ConfigWriter] writes them into the harness credentials store, keyed by
 * [ProviderSpec.apiKeyEnv]. The panel-side key store is [setApiKey]: values are
 * AES/GCM-encrypted with a key that stays inside the Android Keystore
 * ([SecretPrefs]), in their own prefs file, so a `providers()` dump can be shown
 * in diagnostics without leaking a secret.
 */
object ProviderStore {

    private const val TAG = "ProviderStore"
    private const val PREFS_PROVIDERS = "providers"
    private const val KEY_PROVIDERS = "list"

    /** Built-in row id marking "sign in with the DeepSeek account" as the path. */
    const val ACCOUNT_PROVIDER_ID = "deepseek-account"

    // ------------------------------------------------------------ catalogue

    /** Reads the catalogue, healing missing built-in rows and corrupted JSON with [defaults]. */
    fun load(ctx: Context): List<ProviderSpec> {
        val prefs = prefs(ctx, PREFS_PROVIDERS)
        val raw = prefs.getString(KEY_PROVIDERS, null)
        if (raw.isNullOrBlank()) {
            val fresh = defaults(ctx)
            save(ctx, fresh)
            return fresh
        }

        val parsed = try {
            parse(JSONArray(raw))
        } catch (t: Throwable) {
            Log.w(TAG, "providers JSON is unreadable (${t.javaClass.simpleName}); restoring defaults")
            emptyList()
        }
        if (parsed.isEmpty()) {
            val fresh = defaults(ctx)
            save(ctx, fresh)
            return fresh
        }

        // Built-in rows must never disappear: the account sign-in depends on the
        // marker row, and a user cannot meaningfully "delete" an account, only
        // sign out of it.
        val merged = parsed.toMutableList()
        var healed = false
        for (builtIn in defaults(ctx)) {
            if (merged.none { it.id == builtIn.id }) {
                merged.add(builtIn)
                healed = true
            }
        }
        if (healed) {
            Log.i(TAG, "restored missing built-in provider rows")
            save(ctx, merged)
        }
        return merged
    }

    /** Replaces the catalogue atomically (single SharedPreferences edit, apply()). */
    fun save(ctx: Context, list: List<ProviderSpec>) {
        val seen = HashSet<String>()
        val array = JSONArray()
        for (provider in list) {
            val id = provider.id.trim()
            if (id.isEmpty() || !seen.add(id)) continue
            array.put(toJson(provider))
        }
        prefs(ctx, PREFS_PROVIDERS).edit().putString(KEY_PROVIDERS, array.toString()).apply()
    }

    /**
     * The rows the app ships with. Nothing else: custom providers are user-added.
     *
     * The DeepSeek account row intentionally carries an empty `baseURL` and no
     * `apiKeyEnv`: it is a marker telling the UI "this route is opened by
     * signing in, there is nothing to paste". [ConfigWriter] keeps the row out
     * of the YAML entirely (llm-pi-ai rejects a declared route that resolves no
     * models) and writes the account marker file instead.
     */
    fun defaults(ctx: Context): List<ProviderSpec> = listOf(
        ProviderSpec(
            id = ACCOUNT_PROVIDER_ID,
            displayName = "DeepSeek (аккаунт)",
            kind = ProviderKind.DEEPSEEK_ACCOUNT,
            api = "openai-completions",
            baseURL = "",
            apiKeyEnv = null,
            headers = emptyMap(),
            models = emptyList(),
        ),
    )

    // ------------------------------------------------------------ secrets

    /**
     * Secret for one provider route, or null when the user never entered one.
     * Values are AES/GCM-encrypted with a key that stays inside the Android
     * Keystore ([SecretPrefs]); the legacy plaintext prefs file is migrated and
     * cleared on first use. Key values never appear in the catalogue dump, in
     * logs or in `harness-mobile.json`.
     */
    fun apiKey(ctx: Context, apiKeyEnv: String?): String? {
        val env = apiKeyEnv?.trim().orEmpty()
        if (env.isEmpty()) return null
        return SecretPrefs.get(ctx, env)?.takeIf { it.isNotBlank() }
    }

    /** Stores (or, with null/blank, removes) a provider secret. */
    fun setApiKey(ctx: Context, apiKeyEnv: String, value: String?) {
        val env = apiKeyEnv.trim()
        if (env.isEmpty()) return
        SecretPrefs.put(ctx, env, value?.takeIf { it.isNotBlank() })
        Log.i(TAG, "secret for $env ${if (value.isNullOrBlank()) "cleared" else "updated"}")
    }

    /**
     * Deletes **every** saved provider key (encrypted store + the pre-migration
     * plaintext file). User-initiated only: the provider-keys button in the
     * providers section, or the optional choice offered while signing out.
     *
     * Signing out does not call this by itself — provider keys are provider
     * settings, not account state. Callers must ask the user first, and should run
     * `ConfigWriter.seed(ctx, SettingsStore.load(ctx), home)` right after, so the
     * keys already written into `.credentials.yaml` are dropped and the entries
     * become `MISSING_CREDENTIAL` warnings instead of stale values.
     */
    fun clearSecrets(ctx: Context) {
        SecretPrefs.clear(ctx)
        Log.i(TAG, "provider secrets cleared on user request")
    }

    // ------------------------------------------------------------ helpers

    internal fun prefs(ctx: Context, name: String) = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)

    /**
     * Masks a secret for logs: 4 leading characters plus the length, never the value.
     *
     * Public rather than `internal`: sibling files of this same module call it and the
     * Gradle compiler once rejected `internal` here ("Cannot access … it is internal"),
     * even though Kotlin should allow it inside one module. Kept public on purpose
     * until that module quirk is understood.
     */
    fun maskSecret(value: String?): String {
        if (value == null) return "<unset>"
        if (value.length <= 8) return "*** (${value.length} chars)"
        return value.substring(0, 4) + "… (${value.length} chars)"
    }

    private fun toJson(provider: ProviderSpec): JSONObject = JSONObject().apply {
        put("id", provider.id)
        put("displayName", provider.displayName)
        put("kind", provider.kind.name)
        put("api", provider.api)
        put("baseURL", provider.baseURL)
        if (provider.apiKeyEnv.isNullOrBlank()) put("apiKeyEnv", JSONObject.NULL) else put("apiKeyEnv", provider.apiKeyEnv)
        val headerJson = JSONObject()
        for ((name, value) in provider.headers) headerJson.put(name, value)
        put("headers", headerJson)
        val modelsJson = JSONArray()
        for (model in provider.models) {
            modelsJson.put(
                JSONObject().apply {
                    put("id", model.id)
                    put("name", model.name)
                    put("contextWindow", model.contextWindow)
                    put("maxTokens", model.maxTokens)
                    val inputJson = JSONArray()
                    for (modality in model.input) inputJson.put(modality)
                    put("input", inputJson)
                },
            )
        }
        put("models", modelsJson)
    }

    private fun parse(array: JSONArray): List<ProviderSpec> {
        val out = ArrayList<ProviderSpec>(array.length())
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            val spec = fromJson(json) ?: continue
            out.add(spec)
        }
        return out
    }

    /**
     * Decodes one row, or `null` when the row names a provider kind this build no
     * longer has. `kind` is only ever a [ProviderKind] name, so an unknown one can
     * only come from an older build's built-in row; dropping it keeps a removed
     * built-in route from reappearing as an editable custom provider on upgrade
     * (it would otherwise point at an endpoint that no longer exists).
     *
     * A missing or blank `kind` is old-but-valid data and stays [ProviderKind.CUSTOM].
     */
    private fun fromJson(json: JSONObject): ProviderSpec? {
        val rawKind = json.optString("kind", "").trim()
        val kind = if (rawKind.isEmpty()) {
            ProviderKind.CUSTOM
        } else {
            runCatching { ProviderKind.valueOf(rawKind.uppercase()) }.getOrNull() ?: return null
        }
        val headers = LinkedHashMap<String, String>()
        val headerJson = json.optJSONObject("headers")
        if (headerJson != null) {
            val keys = headerJson.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                headers[name] = headerJson.optString(name, "")
            }
        }

        val models = ArrayList<ModelSpec>()
        val modelsJson = json.optJSONArray("models")
        if (modelsJson != null) {
            for (index in 0 until modelsJson.length()) {
                val modelJson = modelsJson.optJSONObject(index) ?: continue
                val input = ArrayList<String>()
                val inputJson = modelJson.optJSONArray("input")
                if (inputJson != null) {
                    for (modalityIndex in 0 until inputJson.length()) {
                        val modality = inputJson.optString(modalityIndex, "").trim()
                        if (modality.isNotEmpty()) input.add(modality)
                    }
                }
                if (input.isEmpty()) input.add("text")
                val modelId = modelJson.optString("id", "").trim()
                if (modelId.isEmpty()) continue
                models.add(
                    ModelSpec(
                        id = modelId,
                        name = modelJson.optString("name", modelId).ifBlank { modelId },
                        contextWindow = modelJson.optInt("contextWindow", 200_000).coerceAtLeast(1),
                        maxTokens = modelJson.optInt("maxTokens", 32_000).coerceAtLeast(1),
                        input = input,
                    ),
                )
            }
        }

        return ProviderSpec(
            id = json.optString("id", "").trim(),
            displayName = json.optString("displayName", "").ifBlank { json.optString("id", "") },
            kind = kind,
            api = json.optString("api", "openai-completions").ifBlank { "openai-completions" },
            baseURL = json.optString("baseURL", ""),
            apiKeyEnv = json.optString("apiKeyEnv", "").trim().ifEmpty { null },
            headers = headers,
            models = models,
        )
    }
}