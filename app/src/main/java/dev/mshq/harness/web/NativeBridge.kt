package dev.mshq.harness.web

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import dev.mshq.harness.HarnessBus
import dev.mshq.harness.HarnessControl
import dev.mshq.harness.Notifications
import dev.mshq.harness.R
import dev.mshq.harness.RootState
import dev.mshq.harness.ScopeMode
import dev.mshq.harness.SettingsStore
import dev.mshq.harness.providers.ConfigWriter
import dev.mshq.harness.sandbox.Bootstrap
import dev.mshq.harness.sandbox.RootShell
import dev.mshq.harness.sandbox.Sandbox
import dev.mshq.harness.ui.SettingsSections
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The app side of the page bridge: every request that comes out of the WebView is
 * decoded by [BridgeProtocol], checked by [WebShellView] (trusted origin, per-load
 * token, method allow-list) and handed to [dispatch]. No method returns a value to
 * its caller any more — the answer travels back over the page channel through the
 * `reply` callback, so slow work never blocks the UI thread.
 *
 * Privilege model, tightened after the 11.2026 review:
 *  - the channel exists only while the trusted harness origin owns the view, and a
 *    request that arrives after the page navigated away answers
 *    `{"error":"untrusted"}` instead of acting with the app's authority;
 *  - every request carries the per-load token the skin received in its closure
 *    (see [BridgeToken]); a missing, foreign or replayed token is refused and logged;
 *  - a page **cannot** widen its own scope, run/stop the harness or open the folder
 *    picker: those need a native `AlertDialog` confirmation, and the JS-side "ack"
 *    flag the skin keeps has no say in it;
 *  - log text handed to the page is redacted, because the harness log carries the
 *    ready line with `#token=…` and provider keys.
 */
class NativeBridge(private val host: ComponentActivity) {

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "bridge-io").apply { isDaemon = true } }

    /**
     * Runs one request away from the UI thread.
     *
     * Deliberately separate from [io]: [scopeState] and [applyScope] call [ioCall],
     * which waits on [io], and running them on [io] itself used to deadlock the
     * probe until its 3 s timeout (an empty root list after a confirmed change).
     */
    private val work = Executors.newCachedThreadPool { r -> Thread(r, "bridge-work").apply { isDaemon = true } }

    /** true while a folder picker is open; guards against a second launch from JS. */
    @Volatile
    private var pickerBusy = false

    /**
     * true only while the trusted harness page owns the view. Set by [WebShellView]
     * together with the interface registration.
     */
    @Volatile
    private var trustedPage = false

    /** Scope payload waiting for a native confirmation, plus what the dialog says. */
    @Volatile
    private var pendingScopeJson: String? = null
    private var pendingScopeSummary: String? = null
    private var scopeDialogBusy = false

    /** The confirmation dialog on screen, so leaving the page can dismiss it. */
    private var scopeDialog: AlertDialog? = null

    /**
     * Persistable SAF grants this bridge took for folder picks, main thread only.
     *
     * The harness reads host paths directly, so the grant is not needed after the
     * path has been resolved; it is released when the pick is cancelled, when the
     * tree is rejected, or when a newer pick replaces it.
     */
    private val pickedGrants = mutableSetOf<String>()

    /**
     * A pending native confirmation for a dangerous request.
     *
     * [action] runs off the UI thread when the human agrees and returns the payload
     * for the page; [reply] delivers that payload — or the refusal — back over the
     * page channel. While one is parked, further confirmations are refused, so a
     * second call cannot ride on an approval the user gave to something else.
     */
    private class Confirmation(
        val title: CharSequence,
        val message: CharSequence,
        val positive: CharSequence,
        val action: () -> String,
        val reply: (String) -> Unit,
    )

    @Volatile
    private var confirmation: Confirmation? = null
    @Volatile
    private var confirmationDialog: AlertDialog? = null

    /**
     * Set by [WebShellView]: pushes one event (`onScopeApplied`, `onPathPicked`, …)
     * into the page. The transport sends it over the page channel; nothing else in
     * this class knows how the page is reached.
     */
    @Volatile
    internal var onEvent: ((String, String) -> Unit)? = null

    /** Called by [WebShellView] when the trusted page (de)attaches the channel. */
    fun setTrustedPage(trusted: Boolean) {
        trustedPage = trusted
        if (!trusted) {
            pendingScopeJson = null
            pendingScopeSummary = null
            scopeDialogBusy = false
            // A page that asked and then left must not be granted anything, and its
            // promise should settle instead of hanging until the port dies.
            val parked = confirmation
            confirmation = null
            host.runOnUiThread {
                runCatching { scopeDialog?.dismiss() }
                runCatching { confirmationDialog?.dismiss() }
                scopeDialog = null
                confirmationDialog = null
            }
            parked?.let { it.reply(BridgeJson.err("cancelled")) }
        }
    }

    fun destroy() {
        onEvent = null
        pickerBusy = false
        // Best effort: the grants were only needed until a path was resolved.
        releasePickedGrants()
        io.shutdownNow()
        work.shutdownNow()
    }

    // ------------------------------------------------------------ dispatch

    /**
     * Runs one allowed page request; the answer goes back through [reply].
     *
     * [WebShellView] has already checked the origin, the per-load token and the
     * method allow-list, so this is the routing table only — but it re-checks
     * [trustedPage] and wraps the whole body, because a wrong answer must never be
     * an exception in a WebView callback.
     */
    internal fun dispatch(method: String, arg: String?, reply: (String) -> Unit) = work.execute {
        if (!trustedPage) {
            Log.w("NativeBridge", "dispatch '$method' refused: page is not trusted")
            reply(BridgeJson.err(UNTRUSTED))
            return@execute
        }
        try {
            when (method) {
                "runtimeState" -> reply(runtimeState())
                "scopeState" -> reply(scopeState())
                "startHarness" -> requestRuntime(RuntimeAction.START, reply)
                "stopHarness" -> requestRuntime(RuntimeAction.STOP, reply)
                "restartHarness" -> requestRuntime(RuntimeAction.RESTART, reply)
                "setScope" -> reply(setScope(arg))
                "logTail" -> reply(logTail(arg?.trim()?.toIntOrNull() ?: 0))
                "agentFinished" -> reply(agentFinished(arg))
                "pickPath" -> requestPick(reply)
                else -> {
                    Log.w("NativeBridge", "dispatch refused: unknown method '$method'")
                    reply(BridgeJson.err("unknown method"))
                }
            }
        } catch (t: Throwable) {
            Log.w("NativeBridge", "dispatch '$method': ${t.javaClass.simpleName}: ${t.message}")
            reply(BridgeJson.err(t.message ?: t.javaClass.simpleName))
        }
    }

    private enum class RuntimeAction { START, STOP, RESTART }

    private val picker = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        onTreePicked(uri)
    }

    // ------------------------------------------------------------ runtime

    private fun runtimeState(): String = guard {
        BridgeJson.runtimeJson(HarnessBus.state.value, safeTail(20))
    }

    private fun runtimeStateNow(): String =
        BridgeJson.runtimeJson(HarnessBus.state.value, safeTail(20))

    /**
     * Starts, stops or restarts the harness after a native confirmation.
     *
     * A script on the page must not be able to kill a running harness or bring one up
     * on its own, so nothing is executed before the human agrees. `restartHarness` is
     * confirmed as well: it is a stop plus a start, and leaving it out would be a way
     * around the gate.
     */
    private fun requestRuntime(action: RuntimeAction, reply: (String) -> Unit) {
        // TODO(P2-10): the literals below move to strings.xml with the other dialogs.
        val (message, positive) = when (action) {
            RuntimeAction.START -> "Запустить харнесс с текущей областью доступа?" to
                host.getString(R.string.boot_action_start)
            RuntimeAction.STOP -> "Остановить харнесс? Текущий ход агента будет прерван." to
                host.getString(R.string.boot_action_stop)
            RuntimeAction.RESTART -> "Перезапустить харнесс? Текущий ход агента будет прерван." to
                "Перезапустить"
        }
        askConfirmation("Подтвердите действие", message, positive, reply) {
            when (action) {
                RuntimeAction.START -> HarnessControl.start(host)
                RuntimeAction.STOP -> HarnessControl.stop(host)
                RuntimeAction.RESTART -> HarnessControl.restart(host)
            }
            runtimeStateNow()
        }
    }

    /**
     * Parks [reply] behind a native dialog; after the human agrees, [action] runs off
     * the UI thread and the string it returns is the answer.
     *
     * Every other outcome — denied, dismissed, page gone, another dialog already open
     * — answers with an error, so the page's promise always settles and a second
     * request can never ride on an approval given to a different one.
     */
    private fun askConfirmation(
        title: CharSequence,
        message: CharSequence,
        positive: CharSequence,
        reply: (String) -> Unit,
        action: () -> String,
    ) {
        if (!trustedPage) {
            reply(BridgeJson.err(UNTRUSTED))
            return
        }
        if (confirmation != null || scopeDialogBusy) {
            Log.w("NativeBridge", "confirmation refused: another dialog is already open")
            reply(BridgeJson.err(CONFIRM_BUSY))
            return
        }
        val parked = Confirmation(title, message, positive, action, reply)
        confirmation = parked
        host.runOnUiThread {
            if (host.isFinishing || host.isDestroyed || !trustedPage) {
                confirmation = null
                confirmationDialog = null
                reply(BridgeJson.err("cancelled"))
                return@runOnUiThread
            }
            confirmationDialog = AlertDialog.Builder(host)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(positive) { _, _ ->
                    confirmation = null
                    confirmationDialog = null
                    // The page may have navigated away while the dialog was up.
                    if (!trustedPage) {
                        parked.reply(BridgeJson.err("cancelled"))
                        return@setPositiveButton
                    }
                    work.execute {
                        val answer = runCatching { parked.action() }
                            .getOrElse { BridgeJson.err(it.message ?: "не удалось выполнить") }
                        parked.reply(answer)
                    }
                }
                .setNegativeButton(R.string.action_cancel) { _, _ -> denyConfirmation() }
                .setOnCancelListener { denyConfirmation() }
                .show()
        }
    }

    private fun denyConfirmation() {
        val parked = confirmation
        confirmation = null
        confirmationDialog = null
        Log.d("NativeBridge", "confirmation denied by the user")
        parked?.let { it.reply(BridgeJson.err("cancelled")) }
    }

    // -------------------------------------------------------------- scope

    private fun scopeState(): String = guard { scopeStateNow() }

    private fun scopeStateNow(): String {
        val settings = SettingsStore.load(host)
        val root = ioCall(3_000) { RootShell.state(host) } ?: RootState.Unknown
        val visible = ioCall(3_000) {
            val spec = Bootstrap.spec(host)
            Sandbox.plan(host, settings, spec).visibleRoots
        } ?: emptyList()
        return BridgeJson.scopeJson(settings, root, visible)
    }

    /**
     * Applies a scope change coming from the page.
     *
     * Any move that *widens* access is not applied here: [ScopeGuard] decides, the
     * request is parked and a native dialog asks the human what exactly will open. The
     * page gets `{"confirm":true}` immediately and the outcome later through
     * `window.HarnessUI.onScopeApplied` / `onScopeDenied`, because the JS-side "ack"
     * flag the skin keeps cannot be trusted to widen the sandbox on its own.
     */
    private fun setScope(json: String?): String = guard {
        val raw = json ?: "{}"
        val current = SettingsStore.load(host).scope
        val requested = BridgeJson.scopeFromJson(raw, current)
        val summary = ScopeGuard.expansionSummary(current, requested)
        if (summary != null) {
            if (scopeDialogBusy || confirmation != null) {
                return@guard BridgeJson.err(CONFIRM_BUSY)
            }
            pendingScopeJson = raw
            pendingScopeSummary = summary
            scopeDialogBusy = true
            host.runOnUiThread { showScopeDialog() }
            return@guard JSONObject()
                .put("ok", true)
                .put("confirm", true)
                .toString()
        }
        applyScope(raw)
    }

    /** Writes the scope, reseeds the harness config and answers with the new state. */
    private fun applyScope(raw: String): String {
        SettingsStore.update(host) { it.copy(scope = BridgeJson.scopeFromJson(raw, it.scope)) }
        reseed()
        return scopeStateNow()
    }

    /**
     * Native confirmation for a scope change that widens access.
     *
     * The text comes from [ScopeGuard.expansionSummary], so the dialog names what will
     * open instead of a generic "вы уверены". The answer applies the parked payload off
     * the main thread and reports the result to the page.
     */
    private fun showScopeDialog() {
        if (host.isFinishing || host.isDestroyed) {
            scopeDialogBusy = false
            pendingScopeJson = null
            pendingScopeSummary = null
            return
        }
        val request = pendingScopeJson
        val current = SettingsStore.load(host).scope
        val requested = request?.let { BridgeJson.scopeFromJson(it, current) }
        val full = requested?.mode == ScopeMode.FULL && current.mode != ScopeMode.FULL
        val summary = pendingScopeSummary ?: host.getString(R.string.scope_full_message)
        val message = if (full) host.getString(R.string.scope_full_message) + "\n\n" + summary else summary
        scopeDialog = AlertDialog.Builder(host)
            .setTitle(if (full) R.string.scope_full_title else R.string.scope_confirm_title)
            .setMessage(message)
            .setPositiveButton(if (full) R.string.scope_full_warning else R.string.action_ok) { _, _ ->
                // The page may have navigated away while the dialog was up.
                if (!trustedPage) {
                    denyScope()
                    return@setPositiveButton
                }
                val raw = request ?: "{}"
                work.execute {
                    val result = runCatching { applyScope(raw) }
                        .getOrElse { BridgeJson.err(it.message ?: "не удалось применить") }
                    scopeDialogBusy = false
                    pendingScopeJson = null
                    pendingScopeSummary = null
                    emit("onScopeApplied", envelope(result))
                }
            }
            .setNegativeButton(R.string.action_cancel) { _, _ -> denyScope() }
            .setOnCancelListener { denyScope() }
            .show()
    }

    /**
     * Wraps a raw scope JSON into the `{ok, data}` envelope the rest of the bridge uses.
     *
     * Without this the skin receives a bare scope object, `result.data` is undefined and
     * the panel renders "Загружаю область видимости…" forever after a confirmed change.
     */
    private fun envelope(rawScope: String): String {
        val parsed = runCatching { JSONObject(rawScope) }.getOrNull()
            ?: return BridgeJson.err("плохой ответ")
        return if (parsed.optBoolean("ok", false)) {
            JSONObject().put("ok", true).put("data", parsed).toString()
        } else {
            BridgeJson.err(parsed.optString("error").ifBlank { "не удалось применить" })
        }
    }

    private fun denyScope() {
        scopeDialogBusy = false
        pendingScopeJson = null
        pendingScopeSummary = null
        emit("onScopeDenied", JSONObject.quote("отменено на телефоне"))
    }

    private fun logTail(lines: Int): String = guard {
        val tail = safeTail(if (lines <= 0) 100 else lines.coerceAtMost(400))
        JSONObject()
            .put("ok", true)
            .put("lines", JSONArray(tail))
            .put("tail", tail.joinToString("\n"))
            .toString()
    }

    /**
     * Called by the skin when the agent stops generating. The page knows this
     * (the composer switches its stop button back to send); the service does not,
     * so the notification is driven from here.
     */
    private fun agentFinished(title: String?): String = guard {
        Notifications.agentFinished(host, title?.takeIf { it.isNotBlank() })
        BridgeJson.ok()
    }

    /**
     * Opens the system folder picker, after a native confirmation.
     *
     * The chosen folder becomes visible to the agent, so the human agrees first; the
     * launch itself is posted to the main thread and the resolved path is pushed back
     * later through `window.HarnessUI.onPathPicked`, which is why the answer here is
     * immediate once the dialog closes.
     */
    private fun requestPick(reply: (String) -> Unit) {
        if (pickerBusy) {
            reply(BridgeJson.err("выбор папки уже открыт"))
            return
        }
        // TODO(P2-10): the two literals below move to strings.xml with the other dialogs.
        askConfirmation(
            title = "Открыть выбор папки?",
            message = "Выбранная папка станет видимой агенту после подтверждения.",
            positive = host.getString(R.string.scope_pick_dir),
            reply = reply,
        ) {
            pickerBusy = true
            host.runOnUiThread {
                try {
                    picker.launch(null)
                } catch (t: Throwable) {
                    pickerBusy = false
                    Log.w("NativeBridge", "picker launch failed: ${t.javaClass.simpleName}: ${t.message}")
                    notifyPickFailed("Не удалось открыть системный выбор папки")
                }
            }
            BridgeJson.ok()
        }
    }

    // ------------------------------------------------------------ internals

    /** Activity-result callback; always on the main thread. */
    private fun onTreePicked(uri: Uri?) {
        pickerBusy = false
        if (uri == null) {
            // Cancelled: no grant was handed out for this attempt, and the one left
            // over from the previous pick is not needed any more.
            releasePickedGrants()
            Log.d("NativeBridge", "tree pick cancelled")
            return
        }
        val path = treeUriToPath(uri)
        if (path == null) {
            releaseGrant(uri)
            Log.w("NativeBridge", "unsupported tree uri: $uri")
            notifyPickFailed("Эта папка не на внутреннем накопителе — выберите «Внутренняя память».")
            return
        }
        takeGrant(uri)
        emit("onPathPicked", JSONObject().put("path", path).toString())
        Log.d("NativeBridge", "picked tree -> $path")
    }

    /**
     * Resolves a picked tree to a host path, or `null` when the provider cannot
     * give one.
     *
     * `/tree/primary:data/local/tmp` (ExternalStorageProvider) becomes
     * `/storage/emulated/0/data/local/tmp`. Only internal storage is accepted:
     * Downloads/Drive/MTP providers do not expose a filesystem path, and handing
     * their URI to the scope as a "path" would add an entry the harness can never
     * open. The caller turns `null` into a user-facing error.
     *
     * The rules live in [SettingsSections.resolveTreePath] because the settings screen
     * resolves the very same URIs: two resolvers used to accept slightly different
     * grants, so a folder could be added from one screen and silently rejected by the
     * other.
     */
    private fun treeUriToPath(uri: Uri): String? = SettingsSections.resolveTreePath(uri)

    /** Takes the SAF grant the picker handed out; released again below. */
    private fun takeGrant(uri: Uri) {
        val key = uri.toString()
        releasePickedGrants(keep = key)
        val taken = runCatching {
            host.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess
        if (taken) pickedGrants.add(key)
    }

    /** Releases one grant; harmless when nothing was taken for [uri]. */
    private fun releaseGrant(uri: Uri) {
        pickedGrants.remove(uri.toString())
        runCatching {
            host.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Releases the grants this bridge still holds, keeping [keep] (an URI string)
     * when given. The harness opens host paths, so a stale SAF grant only wastes a
     * slot in the system's persistable-grant table.
     */
    private fun releasePickedGrants(keep: String? = null) {
        for (key in pickedGrants.toList()) {
            if (key == keep) continue
            pickedGrants.remove(key)
            runCatching {
                host.contentResolver.releasePersistableUriPermission(
                    Uri.parse(key),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
    }

    /** Tells the skin (and the user) why the picker produced no path. */
    private fun notifyPickFailed(message: String) {
        emit("onPathPicked", JSONObject().put("error", message).toString())
        host.runOnUiThread {
            runCatching { Toast.makeText(host, message, Toast.LENGTH_LONG).show() }
        }
    }

    private fun reseed() {
        good {
            val home = Bootstrap.spec(host).homeDir
            // The report carries per-file reasons; without this they only ever reached
            // harness-mobile.json and the UI kept saying everything is fine.
            ConfigWriter.seed(host, SettingsStore.load(host), home)
                .errors.forEach { HarnessBus.appendLog("bridge: config seed: $it") }
        }
    }
    /**
     * Log tail for the page, with secrets masked.
     *
     * The harness prints its ready line with `#token=…` and provider keys can end up in
     * streamed errors, so the raw buffer never leaves the app.
     */
    private fun safeTail(n: Int): List<String> = HarnessBus.tail(n).map { redactSecrets(it) }

    /**
     * Pushes one event into the page, through the transport [WebShellView] installed.
     *
     * [payloadJson] must already be valid JSON: the transport decodes it so the page
     * handler receives a value, not a string of JSON.
     */
    private fun emit(method: String, payloadJson: String) {
        val hook = onEvent ?: return
        runCatching { hook(method, payloadJson) }
            .onFailure { Log.w("NativeBridge", "event '$method' failed: ${it.message}") }
    }

    private inline fun good(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w("NativeBridge", "background: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** io call with a hard timeout; null on timeout or failure. */
    private fun <T> ioCall(timeoutMs: Long, block: () -> T): T? = try {
        io.submit(Callable { block() }).get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (t: Throwable) {
        Log.w("NativeBridge", "ioCall: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    /** Never let an exception escape into the WebView, and never answer an untrusted page. */
    private inline fun guard(block: () -> String): String {
        if (!trustedPage) return BridgeJson.err(UNTRUSTED)
        return try {
            block()
        } catch (t: Throwable) {
            Log.w("NativeBridge", "guard: ${t.javaClass.simpleName}: ${t.message}")
            BridgeJson.err(t.message ?: t.javaClass.simpleName)
        }
    }

    private companion object {
        /** Answer for a page that is not the trusted harness origin. */
        private const val UNTRUSTED = "untrusted"

        /** Answer while another native confirmation is still on screen. */
        private const val CONFIRM_BUSY = "подтверждение уже открыто"

        // The ExternalStorageProvider tricks (authority, `primary:`/`home:` volumes,
        // `ABCD-1234` cards) moved to SettingsSections.resolveTreePath, so the bridge
        // and the settings screen cannot drift apart again.
    }
}

/** `sk-…` style provider keys (OpenAI, DeepSeek and most clones). */
private val SECRET_KEY_PATTERN = Regex("""\bsk-[A-Za-z0-9_\-]{8,}""")

/** `token=…`, `api_key: …`, `password=…` — the ready line carries `#token=…`. */
private val SECRET_ASSIGN_PATTERN = Regex(
    """(?i)\b(api[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|password)\b\s*[:=]\s*["']?[^\s"'&,;)»]+""",
)

/** `Authorization: Bearer …`. */
private val SECRET_BEARER_PATTERN = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-]+""")

/**
 * Environment-style names: `OPENAI_API_KEY=…`, `MY_SERVICE_TOKEN=…`, `APP_SECRET=…`.
 *
 * The assign pattern above misses these because there is no word boundary before the
 * `API_KEY` part of `OPENAI_API_KEY` (the leading `_` is a word character), and the
 * log tail of a harness that reads its provider keys from the environment is exactly
 * where such a name shows up.
 *
 * A bare `key` is deliberately *not* an alternative here: `provider key: sk-***` is a
 * pinned expectation elsewhere in this file, and prose "key:" is not a credential.
 * Query strings are covered by [SECRET_QUERY_KEY_PATTERN] instead.
 */
private val SECRET_ENV_PATTERN = Regex(
    """(?i)\b((?:[A-Z0-9]+_)+(?:KEY|TOKEN|SECRET|PASSWORD))\b\s*[:=]\s*["']?[^\s"'&,;)»]+""",
)

/**
 * `?key=…` / `&api_key=…` in a logged URL: the value of a query parameter is a
 * credential far more often than the word before a colon is. Anchored on the `?`/`&`
 * so ordinary text ("provider key: sk-***") is never touched.
 */
private val SECRET_QUERY_KEY_PATTERN = Regex(
    """(?i)([?&](?:key|api[_-]?key|access[_-]?token|refresh[_-]?token))=[^&\s"'»]+""",
)

/**
 * Masks credentials in any text that leaves the app towards the page (the log tail).
 *
 * Deliberately conservative: it rewrites the value, keeps the key name, so a log stays
 * readable ("token=***") while the secret itself cannot be scraped from the GUI — or
 * from a screenshot of it. Mirrored by `app/src/test/.../BridgeRedactionTest.kt`.
 */
internal fun redactSecrets(text: String): String {
    if (text.isEmpty()) return text
    var out = SECRET_KEY_PATTERN.replace(text, "sk-***")
    out = SECRET_BEARER_PATTERN.replace(out, "Bearer ***")
    out = SECRET_ASSIGN_PATTERN.replace(out) { match ->
        val key = match.groupValues[1]
        "$key=***"
    }
    out = SECRET_ENV_PATTERN.replace(out) { match ->
        val key = match.groupValues[1]
        "$key=***"
    }
    out = SECRET_QUERY_KEY_PATTERN.replace(out) { match ->
        val key = match.groupValues[1]
        "$key=***"
    }
    return out
}
