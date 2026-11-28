package dev.mshq.harness.auth

import android.content.Context
import android.util.Log
import dev.mshq.harness.AuthState
import dev.mshq.harness.HARNESS_PORT
import dev.mshq.harness.providers.ConfigWriter
import org.json.JSONObject
import java.io.File

/**
 * "Sign in like the normal harness, no API key pasting."
 *
 * What `@deepseek-ai/dsh` 0.2.1-rc.5 actually does (verified in the downloaded
 * tarballs, not assumed):
 *
 *  - The running harness owns the flow
 *    (`@deepseek-ai/dsh-deepseek-account-platform`): it calls
 *    `deepseekAccount.startSignIn(client, callbackOrigin, loginSource)`, the
 *    platform (default origin `https://platform.deepseek.com`) returns an
 *    `authorize_url`/`authorize_id` pair, the browser redirects to a **loopback
 *    HTTP** `callbackOrigin` served by the host, the host exchanges the code and
 *    stores a grant. Attempt timeout is 10 minutes (`attemptTimeoutMs`).
 *  - The stored grant lives in `.credentials.yaml` as
 *    `records: deepseek-account-platform/default`, `kind: grant`,
 *    `payload: {version: 1, token: <opaque>, issuer: <platform origin>}`.
 *    There is also a `deepseek-account-platform/device` record carrying only a
 *    device id.
 *  - There is **no** `harness://` (or `dsh://`) deep link in that flow and no
 *    authorization code for this app to exchange: the callback is plain HTTP on
 *    loopback and the exchange is the host's job. The authorize URL only exists
 *    inside the host RPC (`account/startSignIn`, transported over the harness'
 *    own remote protocol — `connection.rpc` at `/api`, WebSocket-muxed — not a
 *    REST route this app could call with `HttpURLConnection`).
 *  - Google refuses OAuth in an embedded WebView, so the right UI is the
 *    harness' own "Sign in" button with `window.open` routed to Custom Tabs.
 *
 * Consequences for this class:
 *
 *  - [state] reads the **real grant** (a non-empty `token:` under
 *    `deepseek-account-platform/default`). The `.account` file is only the app's
 *    label cache; the app never treats its own marker as proof of sign-in.
 *  - [begin] returns the harness UI URL where the user presses "Sign in"; it
 *    never fabricates an authorize URL (that would send the user to a dead page).
 *  - [signOut] deletes the grant record and the app artifacts. The running
 *    harness watches `.credentials.yaml` (`credentials/record-updated`), so its
 *    account state flips to signed-out without a restart. Platform-side
 *    revocation needs the host `account/signOut` RPC and is not done here.
 *  - [cancel] resets this app's pending window. The host attempt itself expires
 *    after its own timeout, or the user closes the browser tab.
 */
object AccountAuth {

    private const val TAG = "AccountAuth"

    private const val PREFS = "auth"
    private const val KEY_BEGAN_AT = "beganAt"
    private const val KEY_PENDING_URL = "pendingUrl"

    /** The harness web UI address used when the caller does not pass the live port. */
    const val FALLBACK_URL = "http://127.0.0.1:$HARNESS_PORT"

    /**
     * How long [state] reports `SigningIn` after [begin]. The host's own attempt
     * lives 10 minutes (`attemptTimeoutMs`); once the grant appears [state]
     * switches to `SignedIn` regardless of this window.
     */
    private const val SIGNING_IN_WINDOW_MS = 10 * 60 * 1000L

    // ---------------------------------------------------------- grant format
    //
    // Verified from `@deepseek-ai/dsh-deepseek-account-platform` 0.2.1-rc.5:
    //   const KEY = credentialKey('deepseek-account-platform', 'default')
    //   const grant = z.object({ version: z.literal(1), token, issuer: z.url() })
    // and from a real 0.2.1 `.credentials.yaml` where the record reads
    //   deepseek-account-platform/default:
    //     kind: grant
    //     payload:
    //       version: 1
    //       token: <64 chars>
    //       issuer: https://platform.deepseek.com
    private const val ACCOUNT_RECORD_KEY = "deepseek-account-platform/default"
    private const val PLATFORM_ISSUER = "https://platform.deepseek.com"

    private val RECORD_KEY_LINE = Regex("^(\\s+)" + Regex.escape(ACCOUNT_RECORD_KEY) + ":\\s*$")
    private val RECORD_TOKEN = Regex("""(?m)^\s+token:\s*['"]?([^\s'"]+)""")
    private val RECORD_ISSUER = Regex("""(?m)^\s+issuer:\s*['"]?([^\s'"]+)""")

    // ------------------------------------------------------------ public API

    fun state(ctx: Context): AuthState {
        return try {
            val home = ConfigWriter.dshHome(ctx, null)
            val credentials = File(home, ".credentials.yaml")
            if (hasAccountGrant(credentials)) {
                // The grant carries no expiry epoch; the host refreshes it on
                // demand, so the app reports "unknown" rather than inventing one.
                return AuthState.SignedIn(readAccountLabel(File(home, ".account")), null)
            }

            val preferences = prefs(ctx)
            val beganAt = preferences.getLong(KEY_BEGAN_AT, 0L)
            if (beganAt > 0L && System.currentTimeMillis() - beganAt < SIGNING_IN_WINDOW_MS) {
                val pending = preferences.getString(KEY_PENDING_URL, null) ?: FALLBACK_URL
                return AuthState.SigningIn(pending)
            }
            AuthState.SignedOut
        } catch (t: Throwable) {
            Log.e(TAG, "cannot read auth state: ${t.javaClass.simpleName}")
            AuthState.Error("Не удалось прочитать состояние входа")
        }
    }

    /**
     * Remembers that a sign-in is expected and returns the harness UI address.
     *
     * `dsh web` owns the actual flow: the user presses "Sign in" in that UI, the
     * host asks the platform for an authorize page, the browser completes it and
     * the host stores the grant. This app cannot start that RPC itself (it is not
     * REST), so [begin] must not pretend to: the honest return value is the page
     * that can start it.
     *
     * @param port live harness port (`HarnessSpec.port`); 7801 is the default.
     */
    fun begin(ctx: Context, port: Int = HARNESS_PORT): String {
        val url = "http://127.0.0.1:${port.coerceIn(1, 65535)}"
        prefs(ctx).edit()
            .putLong(KEY_BEGAN_AT, System.currentTimeMillis())
            .putString(KEY_PENDING_URL, url)
            .apply()
        Log.i(TAG, "begin: sign-in must run in the harness UI at $url (no host RPC from the app)")
        return url
    }

    /**
     * Cancels this app's pending window. The host's own sign-in attempt is not
     * reachable from here; it expires after `attemptTimeoutMs` (10 min) or when
     * the user closes the browser tab.
     */
    fun cancel(ctx: Context) {
        prefs(ctx).edit()
            .putLong(KEY_BEGAN_AT, 0L)
            .remove(KEY_PENDING_URL)
            .apply()
        Log.i(TAG, "pending sign-in window cancelled locally")
    }

    /**
     * Signs out: removes the grant record from `.credentials.yaml`, deletes the
     * `.account` marker and the app-owned generated credential block, and clears
     * local state.
     *
     * Platform-side revocation (the host's `account/signOut` RPC, which also
     * asks the platform to invalidate the grant) is not performed; the local
     * copy is what the device keeps, and the harness drops to signed-out as soon
     * as it observes the record removal.
     */
    fun signOut(ctx: Context) {
        try {
            val grantRemoved = ConfigWriter.clearAccountGrant(ctx, null)
            ConfigWriter.clearAccountArtifacts(ctx, null)
            prefs(ctx).edit().clear().apply()
            Log.i(TAG, "signed out (grantRemoved=$grantRemoved)")
        } catch (t: Throwable) {
            Log.e(TAG, "sign-out failed: ${t.javaClass.simpleName}")
        }
    }

    // ---------------------------------------------------------- grant reader

    /**
     * True when `.credentials.yaml` holds the real DeepSeek account grant with a
     * non-empty token. Tolerant on purpose: the app does not own this document,
     * so an unknown extra field must not hide a valid grant; only a missing
     * record or an empty token means signed out. A grant whose issuer is a
     * custom platform origin (the harness allows one) is accepted too.
     */
    private fun hasAccountGrant(file: File): Boolean {
        if (!file.isFile) return false
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            Log.w(TAG, "cannot read credentials: ${t.javaClass.simpleName}")
            return false
        }
        val block = recordBlock(text) ?: return false
        val token = RECORD_TOKEN.find(block)?.groupValues?.get(1)?.trim().orEmpty()
        if (token.isEmpty()) return false
        val issuer = RECORD_ISSUER.find(block)?.groupValues?.get(1)?.trim().orEmpty()
        if (issuer.isEmpty()) return true
        if (issuer.startsWith(PLATFORM_ISSUER)) return true
        Log.i(TAG, "grant exists with a custom issuer ($issuer); treated as signed in")
        return issuer.startsWith("http")
    }

    /** The `deepseek-account-platform/default:` record with its indented body. */
    private fun recordBlock(text: String): String? {
        val lines = text.split("\n")
        val start = lines.indexOfFirst { RECORD_KEY_LINE.matches(it) }
        if (start < 0) return null
        val indent = lines[start].takeWhile { it == ' ' }.length
        val body = StringBuilder()
        var index = start + 1
        while (index < lines.size) {
            val line = lines[index]
            if (line.isBlank()) break
            val leading = line.takeWhile { it == ' ' }.length
            if (leading <= indent) break
            body.append(line).append('\n')
            index += 1
        }
        return body.toString()
    }

    /**
     * `.account` label of an install that already has the marker.
     *
     * The marker is **legacy**: the `harness://auth` intent-filter and the deep-link
     * handler that wrote it were removed (dsh has no such deep link — `startSignIn`
     * redirects to an HTTP callback on loopback, and no code is exchanged in this
     * app). The file is still read when present so an upgraded install keeps showing
     * the label it recorded before, and [signOut] still deletes it.
     */
    private fun readAccountLabel(marker: File): String {
        try {
            if (marker.isFile) {
                val trimmed = marker.readText(Charsets.UTF_8).trim()
                val label = if (trimmed.startsWith("{")) {
                    JSONObject(trimmed).optString("account", "").trim()
                } else {
                    trimmed
                }
                if (label.isNotBlank()) return label
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cannot read account marker: ${t.javaClass.simpleName}")
        }
        return "DeepSeek"
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}