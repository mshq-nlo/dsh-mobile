package dev.mshq.harness.web

import dev.mshq.harness.AppSettings
import dev.mshq.harness.AuthState
import dev.mshq.harness.HarnessState
import dev.mshq.harness.ModelSpec
import dev.mshq.harness.ProviderKind
import dev.mshq.harness.ProviderSpec
import dev.mshq.harness.RootState
import dev.mshq.harness.ScopeConfig
import dev.mshq.harness.ScopeMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * Every JSON shape crossing the WebView bridge, in one place. The JS panel and the
 * native dialogs both read these, so nothing else may invent its own keys.
 *
 * Shapes are supersets: aliases (`state`/`type`, `allowed`/`allowedPaths`, …) exist
 * because the panel and the settings screen were written against slightly different
 * drafts, and a missing alias breaks UI silently.
 */
object BridgeJson {

    const val OK = true

    fun err(message: String): String = JSONObject().apply {
        put("ok", false)
        put("error", message)
    }.toString()

    fun ok(): String = JSONObject().put("ok", OK).toString()

    // -------------------------------------------------------------- runtime

    fun runtimeJson(s: HarnessState, tail: List<String>): String {
        val o = JSONObject()
        o.put("tail", tail.joinToString("\n"))
        o.put("tailLog", JSONArray(tail))
        when (s) {
            is HarnessState.Stopped -> {
                o.put("state", "stopped"); o.put("type", "Stopped")
                o.put("url", ""); o.put("pid", 0); o.put("progress", 0.0); o.put("step", "")
            }
            is HarnessState.Bootstrapping -> {
                o.put("state", "bootstrapping"); o.put("type", "Bootstrapping")
                o.put("url", ""); o.put("pid", 0)
                o.put("progress", s.progress.toDouble()); o.put("step", s.step)
            }
            is HarnessState.Starting -> {
                o.put("state", "starting"); o.put("type", "Starting")
                o.put("url", ""); o.put("pid", s.pid.toLong())
                o.put("progress", 0.0); o.put("step", "запуск dsh web")
            }
            is HarnessState.Running -> {
                o.put("state", "running"); o.put("type", "Running")
                o.put("url", s.url); o.put("pid", s.pid.toLong())
                o.put("progress", 1.0); o.put("step", "работает")
            }
            is HarnessState.Failed -> {
                o.put("state", "failed"); o.put("type", "Failed")
                o.put("url", ""); o.put("pid", 0); o.put("progress", 0.0)
                o.put("step", s.message); o.put("message", s.message)
            }
        }
        o.put("ok", OK)
        return o.toString()
    }

    // ---------------------------------------------------------------- scope

    fun scopeJson(s: AppSettings, root: RootState, visible: List<String>): String {
        val o = JSONObject()
        val allowed = JSONArray(s.scope.allowedPaths)
        val denied = JSONArray(s.scope.deniedPaths)
        o.put("mode", s.scope.mode.name)
        o.put("allowed", allowed)
        o.put("allowedPaths", allowed)
        o.put("denied", denied)
        o.put("deniedPaths", denied)
        o.put("includeHome", s.scope.includeHome)
        o.put("root", s.scope.rootEnabled)
        o.put("rootEnabled", s.scope.rootEnabled)
        o.put("rootState", rootName(root))
        o.put("rootDetail", when (root) {
            is RootState.Available -> "su: ${root.suPath}"
            is RootState.Denied -> root.reason
            RootState.Unknown -> "не проверено"
        })
        o.put("paths", JSONArray(visible))
        o.put("visibleRoots", JSONArray(visible))
        o.put("ok", OK)
        return o.toString()
    }

    private fun rootName(root: RootState): String = when (root) {
        is RootState.Available -> "Available"
        is RootState.Denied -> "Denied"
        RootState.Unknown -> "Unknown"
    }

    /** Parses the `setScope` payload; unknown fields keep the fallback value. */
    fun scopeFromJson(json: String, fallback: ScopeConfig): ScopeConfig {
        val o = runCatching { JSONObject(json) }.getOrElse { return fallback }
        return fallback.copy(
            mode = o.optString("mode").takeIf { it.isNotBlank() }
                ?.let { runCatching { ScopeMode.valueOf(it.uppercase()) }.getOrNull() }
                ?: fallback.mode,
            allowedPaths = o.optJSONArray("allowed")?.let(::stringList)
                ?: o.optJSONArray("allowedPaths")?.let(::stringList)
                ?: fallback.allowedPaths,
            deniedPaths = o.optJSONArray("denied")?.let(::stringList)
                ?: o.optJSONArray("deniedPaths")?.let(::stringList)
                ?: fallback.deniedPaths,
            includeHome = if (o.has("includeHome")) o.optBoolean("includeHome") else fallback.includeHome,
            rootEnabled = when {
                o.has("root") -> o.optBoolean("root")
                o.has("rootEnabled") -> o.optBoolean("rootEnabled")
                else -> fallback.rootEnabled
            },
        )
    }

    // ------------------------------------------------------------ providers

    fun providerJson(p: ProviderSpec): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("displayName", p.displayName)
        put("kind", p.kind.name)
        put("api", p.api)
        put("baseURL", p.baseURL)
        put("apiKeyEnv", p.apiKeyEnv ?: JSONObject.NULL)
        put("headers", JSONObject(p.headers as Map<*, *>))
        put("models", JSONArray().apply {
            p.models.forEach { m ->
                put(JSONObject().apply {
                    put("id", m.id); put("name", m.name)
                    put("contextWindow", m.contextWindow)
                    put("maxTokens", m.maxTokens)
                    put("input", JSONArray(m.input))
                })
            }
        })
    }

    fun providersJson(list: List<ProviderSpec>): String =
        JSONArray().apply { list.forEach { put(providerJson(it)) } }.toString()

    fun providersEnvelope(list: List<ProviderSpec>): String = JSONObject().apply {
        put("ok", OK)
        put("providers", JSONArray().apply { list.forEach { put(providerJson(it)) } })
    }.toString()

    fun providerFromJson(s: String): ProviderSpec {
        val o = JSONObject(s)
        val headers = o.optJSONObject("headers")?.let { h ->
            buildMap { h.keys().forEach { k -> put(k, h.optString(k, "")) } }
        } ?: emptyMap()
        val models = ArrayList<ModelSpec>()
        o.optJSONArray("models")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("id").trim().ifBlank { continue }
                models += ModelSpec(
                    id = id,
                    name = m.optString("name").ifBlank { id },
                    contextWindow = m.optInt("contextWindow", 200_000),
                    maxTokens = m.optInt("maxTokens", 32_000),
                    input = m.optJSONArray("input")?.let(::stringList) ?: listOf("text"),
                )
            }
        }
        return ProviderSpec(
            id = o.optString("id").ifBlank { "provider-${System.currentTimeMillis()}" },
            displayName = o.optString("displayName").ifBlank { o.optString("id") },
            kind = runCatching { ProviderKind.valueOf(o.optString("kind", "CUSTOM").uppercase()) }
                .getOrDefault(ProviderKind.CUSTOM),
            api = o.optString("api").ifBlank { "openai-completions" },
            baseURL = o.optString("baseURL"),
            apiKeyEnv = o.optString("apiKeyEnv").takeIf { it.isNotBlank() && it != "null" },
            headers = headers,
            models = models,
        )
    }

    // ---------------------------------------------------------------- auth

    fun authJson(a: AuthState): String = JSONObject().apply {
        when (a) {
            AuthState.SignedOut -> { put("state", "signedout"); put("type", "SignedOut") }
            is AuthState.SigningIn -> {
                put("state", "signingin"); put("type", "SigningIn"); put("url", a.url)
            }
            is AuthState.SignedIn -> {
                put("state", "signedin"); put("type", "SignedIn")
                put("account", a.account ?: JSONObject.NULL)
                put("expiresAt", a.expiresAtEpochMs ?: 0L)
            }
            is AuthState.Error -> {
                put("state", "error"); put("type", "Error"); put("message", a.message)
            }
        }
        put("ok", OK)
    }.toString()

    // -------------------------------------------------------------- helpers

    private fun stringList(arr: JSONArray): List<String> {
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "").trim()
            if (v.isNotEmpty()) out += v
        }
        return out
    }
}