package dev.mshq.harness.web

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Message
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import dev.mshq.harness.BuildConfig
import dev.mshq.harness.R
import dev.mshq.harness.sandbox.Sandbox
import org.json.JSONObject
import java.io.ByteArrayInputStream
import kotlin.math.roundToInt

/**
 * Programmatic WebView shell for the harness GUI.
 *
 * The activity is passed in instead of a plain Context because the file chooser
 * needs an ActivityResult launcher registered against the host activity, and the
 * bridge is constructed from it.
 *
 * Navigation and privilege are pinned to a single origin: exactly
 * `http://127.0.0.1:<Sandbox.DEFAULT_PORT>`. Pages on that origin stay inside the
 * view and get the JS bridge; every other http(s) URL is handed to the system
 * (Chrome first, so it behaves like a Custom Tab), and everything else is blocked.
 * The page reaches the app through a `WebMessagePort` pair that is opened for the
 * trusted origin only (see [attachBridge]), and every request must carry the
 * per-load token the skin received in its closure (see [BridgeToken]) — a page that
 * talks the view into going elsewhere, or HTML the model rendered, never inherits
 * usable authority.
 */
class WebShellView(activity: ComponentActivity) : FrameLayout(activity) {

    private val host: ComponentActivity = activity

    /** Exposed for callers that need to touch the raw view. */
    var webView: WebView = WebView(activity)
        private set

    /**
     * Called when the WebView renderer dies (a long chat OOMs it on a 2-3 GB phone).
     *
     * Without a handler Android kills the whole process; the activity installs one and
     * shows a "reload the GUI" card, and [rebuildShell] puts a fresh WebView in place.
     */
    var onShellCrashed: ((String) -> Unit)? = null

    /** True after [onRenderProcessGone]; the old [webView] must not be touched again. */
    private var rendererDead = false

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    /**
     * Long-lived JS bridge; this view owns its lifetime.
     *
     * MUST be declared before the `init` block: property initializers and init blocks
     * run in declaration order, and [configureWebView] already touches the bridge.
     * (Declared after `init` the field is still null there -> NPE on startup.)
     */
    private val bridge = NativeBridge(host)

    /** Set by [destroy]; every public entry point becomes a no-op afterwards. */
    private var released = false

    /** First trusted paint is faded in so the shell does not flash a white frame. */
    private var firstPaintDone = false

    /**
     * Page state saved by the host across an Activity/process recreation (P2-4): the
     * conversation id and the scroll offset, in the JSON shape the skin produced.
     * `null` means "nothing to restore" — also after a sign-out wiped the page data.
     */
    private var pendingShellState: String? = null

    /** true while the page channel is armed for the trusted origin; see [attachBridge]. */
    private var bridgeAttached = false

    /** Secret of the current page load; a call without it is refused. See [BridgeToken]. */
    private val bridgeToken = BridgeToken()

    /** App side of the page channel, and whether the page confirmed it arrived. */
    private var pagePort: WebMessagePort? = null
    private var channelReady = false

    /** Cached chat-skin assets; null until read (or when the asset is absent). */
    private var skinCss: String? = null
    private var skinJs: String? = null

    private val fileChooserLauncher: ActivityResultLauncher<Intent> =
        host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback
            fileChooserCallback = null
            if (callback == null) return@registerForActivityResult
            callback.onReceiveValue(
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data),
            )
        }

    private val errorStrip: TextView = TextView(activity)

    // ------------------------------------------------------ trusted origin gate

    /**
     * The one origin allowed to stay inside the view: loopback on the harness port.
     * The port comes from [Sandbox.DEFAULT_PORT], the same constant the launcher
     * builds `--port` from, so the two can never drift apart.
     *
     * `localhost` and `[::1]` are accepted as well as `127.0.0.1`: the ready line the
     * service prints can name any of them, and refusing two of the three spellings made
     * the GUI load without a bridge and without a skin (every link went to Chrome).
     */
    private fun isTrustedOrigin(uri: Uri?): Boolean {
        if (uri == null) return false
        if (!TRUSTED_SCHEME.equals(uri.scheme, ignoreCase = true)) return false
        val host = uri.host?.lowercase().orEmpty()
        if (host !in TRUSTED_HOSTS) return false
        return uri.port == Sandbox.DEFAULT_PORT
    }

    /**
     * Arms the bridge for the document that is loading, and starts it from scratch.
     *
     * No Java object is exposed to the page: the app side of a `WebMessagePort` pair is
     * created in [openChannel] after the skin has been injected, and a request is
     * accepted only when [isTrustedOrigin] still holds for the current URL, the method
     * is in [BridgeProtocol.METHODS] and it carries the per-load token of [bridgeToken].
     *
     * The port is not a secret — a script that captures the handshake cannot read the
     * token, which lives in the injected skin's closure — so stealing the channel buys
     * an attacker the ability to send requests that are refused and logged. That is
     * the part of the review's `addWebMessageListener` requirement that survives the
     * offline build: `WebViewCompat.addWebMessageListener(allowedOriginRules, isMainFrame)`
     * needs `androidx.webkit`, which is not in this build's dependency set; the port
     * pair gives the same origin/main-frame binding without it.
     *
     * Every new document closes the old channel and drops the old token, so a request
     * captured before a reload ("reused token") is refused.
     */
    private fun attachBridge() {
        if (released) return
        if (!bridgeAttached) {
            bridgeAttached = true
            bridge.setTrustedPage(true)
            Log.d(TAG, "bridge armed for the trusted origin")
        }
        closeChannel()
        bridgeToken.clear()
    }

    /** Drops the channel before anything outside the trusted origin is shown. */
    private fun detachBridge() {
        if (!bridgeAttached) return
        bridgeAttached = false
        bridge.setTrustedPage(false)
        closeChannel()
        bridgeToken.clear()
        Log.d(TAG, "bridge detached")
    }

    /**
     * Creates the app side of a fresh page channel and hands the page side over.
     *
     * `postWebMessage` targets the main frame only, so a subframe cannot even receive
     * the port; the origin is the one [isTrustedOrigin] accepts.
     */
    private fun openChannel() {
        if (released || !bridgeAttached) return
        closeChannel()
        val ports = runCatching { webView.createWebMessageChannel() }.getOrElse {
            Log.w(TAG, "page channel unavailable: ${it.message}")
            return
        }
        val appSide = ports[0]
        val pageSide = ports[1]
        appSide.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                onPageMessage(port, message.data)
            }
        })
        val posted = runCatching {
            webView.postWebMessage(WebMessage(CHANNEL_HELLO, arrayOf(pageSide)), Uri.parse("*"))
        }.isSuccess
        if (!posted) {
            Log.w(TAG, "page channel post failed")
            runCatching { pageSide.close() }
            runCatching { appSide.close() }
            return
        }
        pagePort = appSide
        Log.d(TAG, "page channel opened")
    }

    private fun closeChannel() {
        channelReady = false
        val port = pagePort ?: return
        pagePort = null
        runCatching { port.close() }.onFailure { Log.w(TAG, "page channel close failed: ${it.message}") }
    }

    /** Schedules one retry of the handshake; see [onPageFinished]. */
    private fun retryChannel() {
        if (released) return
        runCatching {
            postDelayed(
                {
                    if (!released && bridgeAttached && !channelReady) {
                        Log.d(TAG, "page channel handshake retry")
                        openChannel()
                    }
                },
                CHANNEL_RETRY_MS,
            )
        }
    }

    /** Handles one raw page message; always on the UI thread. */
    private fun onPageMessage(port: WebMessagePort, raw: String?) {
        // A message on a port we no longer own: a document that was replaced, or a page
        // that kept a reference across a reload. Answering it as if the channel were
        // live would let an old document talk to the current one's bridge, so it is
        // refused — and said out loud, because a silent drop looks like a hung UI.
        val live = pagePort
        if (live == null || port !== live) {
            val incoming = if (raw.isNullOrEmpty()) null else BridgeProtocol.parse(raw)
            Log.w(TAG, "page channel: message on a foreign port (${incoming?.javaClass?.simpleName})")
            if (incoming is BridgeProtocol.Incoming.Call) {
                answer(port, incoming.id, BridgeJson.err("untrusted"))
                reportBridgeRejection("запрос пришёл не от текущей страницы")
            }
            return
        }
        when (val incoming = BridgeProtocol.parse(raw)) {
            null -> Log.w(TAG, "page channel: unreadable message")
            BridgeProtocol.Incoming.Ready -> {
                channelReady = true
                Log.d(TAG, "page channel ready")
            }
            is BridgeProtocol.Incoming.Call -> handleCall(port, incoming)
        }
    }

    /**
     * The one place a page request is authorised.
     *
     * Origin, token and method are checked before [NativeBridge.dispatch] sees anything;
     * a refusal answers `{"error":"untrusted"}` and leaves a warning in logcat, so a
     * forgery attempt is visible instead of silent.
     */
    private fun handleCall(port: WebMessagePort, call: BridgeProtocol.Incoming.Call) {
        val current = webView.url
        if (!bridgeAttached || !isTrustedOrigin(current?.let { Uri.parse(it) })) {
            Log.w(TAG, "refused '${call.method}': the page is not the trusted origin")
            answer(port, call.id, BridgeJson.err("untrusted"))
            reportBridgeRejection("страница не входит в доверенный источник")
            return
        }
        if (!bridgeToken.matches(call.token)) {
            Log.w(TAG, "refused '${call.method}': missing, foreign or replayed token")
            answer(port, call.id, BridgeJson.err("untrusted"))
            reportBridgeRejection("токен не от текущей загрузки")
            return
        }
        if (call.method !in BridgeProtocol.METHODS) {
            Log.w(TAG, "refused unknown bridge method '${call.method}'")
            answer(port, call.id, BridgeJson.err("unknown method"))
            return
        }
        bridge.dispatch(call.method, call.arg) { payload -> answer(port, call.id, payload) }
    }

    /**
     * Makes a refused channel message visible (review item P1: "reject the token/port
     * that does not belong to this instance *and* say so").
     *
     * Two surfaces, because neither alone covers every case: the skin's own strip (the
     * event reaches the live page, which is the honest place to show it) and the native
     * strip (shown when the page itself is gone or never got the skin). Best effort
     * throughout: with no live page the event is a no-op and the native strip is what
     * the user sees.
     */
    private fun reportBridgeRejection(reason: String) {
        if (released) return
        postEvent("onBridgeRejected", JSONObject().put("reason", reason).toString())
        errorStrip.text = "Запрос к приложению отклонён: $reason. Нажмите, чтобы перезагрузить"
        errorStrip.visibility = View.VISIBLE
    }

    /** Answers one call; safe from any thread, never throws. */
    private fun answer(port: WebMessagePort, id: Long, payload: String) {
        postToPage(port) { BridgeProtocol.reply(id, payload) }
    }

    /**
     * Pushes one event (`onScopeApplied`, `onPathPicked`, …) into the page; called by
     * [NativeBridge] through its onEvent hook from any thread.
     */
    private fun postEvent(method: String, payloadJson: String) {
        if (released || !bridgeAttached) return
        val port = pagePort ?: return
        postToPage(port) { BridgeProtocol.event(method, payloadJson) }
    }

    private fun postToPage(port: WebMessagePort, build: () -> String) {
        host.runOnUiThread {
            runCatching { port.postMessage(WebMessage(build())) }
                .onFailure { Log.w(TAG, "page channel post failed: ${it.message}") }
        }
    }

    /**
     * `blob:`, `data:` and `about:` frames come from the page itself: they inherit
     * its origin (or are opaque) and cannot load a foreign document, so they are not
     * a way around the gate and are left to the WebView.
     */
    private fun isInheritedFrame(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        return scheme == "blob" || scheme == "data" || scheme == "about"
    }

    /**
     * true when a request may be a document a frame (iframe/embed/object) is about to
     * render — that is, a foreign page that would end up embedded in ours.
     *
     * The gate fails **closed**. `Sec-Fetch-Dest` names the destination exactly, but
     * older WebView builds send no `Sec-Fetch-*` header at all, and treating "header
     * absent" as "not a frame document" is what let a cross-origin iframe load on those
     * builds. `Accept` is the fallback: every build sends it, and only a document
     * request asks for html. A request that is not document-shaped (image, font, script,
     * XHR, CSS) cannot render a foreign document, so refusing it would blind the local
     * GUI without closing anything.
     *
     * Exception list — a cross-origin request is allowed only when one of these holds,
     * everything else is refused:
     *   1. the harness origin itself (`http://127.0.0.1:<Sandbox.DEFAULT_PORT>`); its
     *      own `/assets/…` and API paths are the same origin, and the caller checks it
     *      before this runs;
     *   2. opaque frames the page creates itself — `blob:`, `data:`, `about:` (see
     *      [isInheritedFrame]): they inherit the page's origin and cannot load a foreign
     *      document;
     *   3. a `Sec-Fetch-Dest` from [NON_DOCUMENT_DESTINATIONS] (a subresource);
     *   4. no `Sec-Fetch-Dest` and an `Accept` that cannot be a document.
     * Two things are deliberately *not* on the list: no OAuth/redirect host (sign-in
     * leaves the view — the system browser opens the authorize URL and the loopback
     * callback is the harness origin), and no `file:///android_asset` loader (nothing
     * loads such a URL: `allowFileAccess` is false and [load] only ever receives the
     * harness URL).
     */
    private fun isFrameDocumentRequest(request: WebResourceRequest): Boolean {
        val headers = request.requestHeaders
        val destination = headers.entries
            .firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
            ?.value
            ?.lowercase()
        when (destination) {
            null, "" -> Unit // header absent (older WebView) or empty: use the Accept hint
            in NON_DOCUMENT_DESTINATIONS -> return false
            else -> return true // iframe/frame/embed/object/document, and anything unknown
        }
        val accept = headers.entries
            .firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value
            ?.lowercase()
            .orEmpty()
        return accept.contains("text/html") || accept.contains("application/xhtml")
    }

    /** Empty 403 answer used to stop a foreign document from being framed. */
    private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Forbidden",
        emptyMap<String, String>(),
        ByteArrayInputStream(ByteArray(0)),
    )

    private val shellClient = object : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            if (isTrustedOrigin(uri)) return false
            if (!request.isForMainFrame) {
                // A frame may only ever show our own page (or its own blob/data).
                if (isInheritedFrame(uri)) return false
                Log.w(TAG, "blocked foreign subframe navigation: $uri")
                return true
            }
            // The main frame never leaves the harness: it is handed to the system
            // instead, so the trusted page (and its bridge) stays in the view.
            // onPageStarted is what drops the bridge if it ever does navigate.
            val scheme = uri.scheme?.lowercase()
            if (scheme == null || scheme !in EXTERNAL_SCHEMES) {
                // intent:, file:, content: and friends are not links this GUI has any
                // business opening from a remote page.
                Log.w(TAG, "blocked navigation to unsupported scheme: $uri")
                return true
            }
            openExternal(uri)
            return true
        }

        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? {
            if (request.isForMainFrame) return null
            if (isTrustedOrigin(request.url)) return null
            if (isInheritedFrame(request.url)) return null
            if (!isFrameDocumentRequest(request)) return null
            // Belt and braces: shouldOverrideUrlLoading is not guaranteed for frame
            // navigations on every WebView build, so the document request is refused.
            // See [isFrameDocumentRequest] for the deny-by-default rule and the
            // exception list this branch is the last step of.
            Log.w(TAG, "blocked foreign subframe document: ${request.url}")
            return blockedResponse()
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            val trusted = isTrustedOrigin(url?.let { Uri.parse(it) })
            if (trusted) attachBridge() else detachBridge()
            Log.d(TAG, "page started trusted=$trusted url=$url")
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (released) return
            if (!isTrustedOrigin(Uri.parse(url))) {
                Log.d(TAG, "page outside the trusted origin, skin skipped: $url")
                return
            }
            attachBridge()
            view.evaluateJavascript(BOOT_JS, null)
            injectSkin(view, url)
            // After the skin exists: a restored conversation/scroll from the previous
            // instance is handed back before the user sees the page.
            applyPendingShellState()
            // The page side of the channel can only be delivered once the skin's
            // listener exists; one retry covers a handshake that raced the injection.
            openChannel()
            retryChannel()
            if (!firstPaintDone) {
                firstPaintDone = true
                fadeInFirstPaint()
            }
        }

        /**
         * One-shot 180 ms fade of the whole shell on the first trusted page.
         *
         * A WebView that is already visible when the first frame paints flashes
         * the theme background and then the page; that hard cut is what reads as
         * "browser" instead of "app". Later reloads and the renderer-restart
         * path keep their own feedback.
         */
        private fun fadeInFirstPaint() {
            val scale = try {
                android.provider.Settings.Global.getFloat(
                    host.contentResolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
            } catch (e: Exception) {
                1f
            }
            if (scale == 0f) {
                alpha = 1f
                return
            }
            alpha = 0f
            animate()
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f))
                .start()
        }
        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (!request.isForMainFrame) return
            val description = errorResponse.reasonPhrase ?: "HTTP"
            showErrorStrip(description, errorResponse.statusCode)
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (!request.isForMainFrame) return
            showErrorStrip(error.description?.toString().orEmpty(), error.errorCode)
        }

        /**
         * The renderer is gone (OOM on a long chat, or a Chromium crash).
         *
         * Returning `true` tells the framework "we handled it": without this override
         * the default handler kills the host process, so a 3 GB phone losing one tab of
         * messages took the whole harness down. The dead view is dropped here and a
         * replacement is installed by [rebuildShell] once the user taps reload.
         */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            rendererDead = true
            val reason = if (detail.didCrash()) "крэш рендерера" else "система убила рендерер (OOM)"
            Log.w(TAG, "renderer gone: $reason, didCrash=${detail.didCrash()}")
            // detachBridge() closes the page channel, clears the token and the trusted
            // flag, and forgets the dead view, so nothing can call into it before
            // rebuildShell() runs.
            runCatching { detachBridge() }
            runCatching { removeView(view) }
            runCatching { view.destroy() }
            runCatching { onShellCrashed?.invoke(reason) }
            return true
        }
    }

    private val shellChrome = object : WebChromeClient() {

        override fun onShowFileChooser(
            view: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean {
            fileChooserCallback?.onReceiveValue(null)
            fileChooserCallback = filePathCallback
            val accepted = fileChooserParams.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                // ACTION_OPEN_DOCUMENT takes one type plus EXTRA_MIME_TYPES for the rest.
                type = if (accepted.size == 1) accepted.first() else "*/*"
                if (accepted.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, accepted.toTypedArray())
                if (fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
            }
            return try {
                fileChooserLauncher.launch(intent)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "file chooser failed: ${t.message}")
                fileChooserCallback = null
                filePathCallback.onReceiveValue(null)
                false
            }
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            // The local GUI never needs camera or microphone.
            request.deny()
        }

        override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
            Log.d(TAG, msg.message())
            return true
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            // Popups are off in [configureWebView]; this is the belt to that brace. A
            // `target="_blank"` link therefore never opens a window we do not manage.
            Log.d(TAG, "onCreateWindow blocked dialog=$isDialog gesture=$isUserGesture")
            return false
        }

        /**
         * `alert`/`confirm`/`prompt` from the page.
         *
         * Without these overrides WebView silently cancels every dialog, so a "удалить
         * чат?" confirmation in the GUI vanished without deleting anything and without
         * an error — the button just did nothing. They run on the UI thread already.
         */
        override fun onJsAlert(
            view: WebView,
            url: String,
            message: String,
            result: JsResult,
        ): Boolean {
            if (!isTrustedOrigin(Uri.parse(url))) return super.onJsAlert(view, url, message, result)
            AlertDialog.Builder(activity)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }

        override fun onJsConfirm(
            view: WebView,
            url: String,
            message: String,
            result: JsResult,
        ): Boolean {
            if (!isTrustedOrigin(Uri.parse(url))) return super.onJsConfirm(view, url, message, result)
            AlertDialog.Builder(activity)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }

        override fun onJsPrompt(
            view: WebView,
            url: String,
            message: String,
            defaultValue: String?,
            result: JsPromptResult,
        ): Boolean {
            if (!isTrustedOrigin(Uri.parse(url))) {
                return super.onJsPrompt(view, url, message, defaultValue, result)
            }
            val input = EditText(activity).apply {
                setText(defaultValue.orEmpty())
                setSingleLine()
                setSelection(text.length)
            }
            val padding = (16 * host.resources.displayMetrics.density).toInt()
            val container = FrameLayout(activity).apply {
                setPadding(padding, padding / 2, padding, 0)
                addView(input)
            }
            AlertDialog.Builder(activity)
                .setMessage(message)
                .setView(container)
                .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }

        /**
         * Downloads are what "скачать артефакт" ends up doing when the harness serves a
         * file: without a listener Chromium drops the request and the tap does nothing.
         * Only http(s) can be handed to DownloadManager; `blob:`/`data:` cannot, and the
         * user gets an explanation instead of a silent no-op.
         */
        fun onDownloadStart(
            url: String,
            userAgent: String,
            contentDisposition: String,
            mimeType: String,
            contentLength: Long,
        ) {
            handleDownloadStart(url, contentDisposition, mimeType)
        }
    }

    init {
        setBackgroundColor(0xFF0B0D10.toInt())
        webView.layoutParams =
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        addView(webView)
        configureWebView()
        configureErrorStrip()
    }

    // ------------------------------------------------------------- internals

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            // The GUI is a local page: it never embeds content:// or pdf viewers, and a
            // second window would escape the per-page bridge/permission model.
            allowContentAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            useWideViewPort = false
            loadWithOverviewMode = false
            cacheMode = WebSettings.LOAD_DEFAULT
            // Honour the system font scale: the skin hardcodes px in places, and the
            // WebView zoom is the only lever that scales all of them at once.
            textZoom = (100 * host.resources.configuration.fontScale.coerceIn(0.8f, 2f))
                .roundToInt()
            applyDarkMode(this)
        }
        webView.setBackgroundColor(0xFF0B0D10.toInt())
        // Debug builds only: exposes this WebView to `adb forward` + chrome://inspect so
        // the live DOM can be read when the page expands a tool call and the body stays
        // empty. A debuggable WebView is a local debugging surface; release keeps it off.
        if (BuildConfig.DEBUG) {
            runCatching { WebView.setWebContentsDebuggingEnabled(true) }
                .onFailure { Log.w(TAG, "WebView debugging unavailable: ${it.message}") }
        }
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            // Only the loopback origin talks to us; third-party cookies would only widen
            // what a rendered page can carry between hosts.
            setAcceptThirdPartyCookies(webView, false)
        }
        webView.setDownloadListener { url, userAgent, disposition, mimeType, length ->
            shellChrome.onDownloadStart(url, userAgent, disposition, mimeType, length)
        }
        // Reference for the async callbacks the bridge pushes back into the page. The
        // channel itself is opened per trusted document by [attachBridge], so it cannot
        // be reached while the view is showing anything but the trusted origin.
        bridge.onEvent = { method, payload -> postEvent(method, payload) }
        webView.webViewClient = shellClient
        webView.webChromeClient = shellChrome
    }

    /**
     * Asks the skin for its current `{session, scroll}` snapshot.
     *
     * Async by nature (`evaluateJavascript`), so a host that needs the value inside
     * `onSaveInstanceState` captures it on `onPause` and remembers the last answer —
     * which is exactly what [dev.mshq.harness.MainActivity] does. `onResult` gets
     * the raw JSON, or `null` when there is no trusted page (yet).
     */
    fun captureShellState(onResult: (String?) -> Unit) {
        if (released || rendererDead || !isTrustedOrigin(webView.url?.let { Uri.parse(it) })) {
            onResult(null)
            return
        }
        runCatching {
            webView.evaluateJavascript(SHELL_SNAPSHOT_JS) { value ->
                onResult(value?.takeIf { it != "null" && it.isNotBlank() })
            }
        }.onFailure { onResult(null) }
    }

    /**
     * Hands a snapshot back to the skin, which restores the scroll offset and, when the
     * conversation is still the same, the reading position. Applied again after every
     * later trusted page load until [clearShellState] drops it, so a reload caused by a
     * font-scale or low-memory recreation lands where the user was.
     */
    fun restoreShellState(state: String?) {
        if (released) return
        pendingShellState = state
        applyPendingShellState()
    }

    /** Forgets a saved snapshot: it belonged to page data that [clearWebData] wiped. */
    fun clearShellState() {
        pendingShellState = null
    }

    private fun applyPendingShellState() {
        val state = pendingShellState ?: return
        if (released || rendererDead) return
        if (!isTrustedOrigin(webView.url?.let { Uri.parse(it) })) return
        // Quoted, so the snapshot travels as a *string* argument and no content of it
        // can become JavaScript source.
        val call = "window.__hxMobileSkin&&window.__hxMobileSkin.restore" +
            "?window.__hxMobileSkin.restore(${JSONObject.quote(state)}):0"
        runCatching { webView.evaluateJavascript(call, null) }
            .onFailure { Log.w(TAG, "shell state restore failed: ${it.message}") }
    }

    /**
     * Wipes everything the shell origin left on the device: cookies, DOM storage and
     * the WebView cache. The account sign-out is a native button that deletes the
     * grant and the app artifacts, but nothing used to clear the page's own state, so
     * a next sign-in inherited the previous session's DOM storage and cookies.
     *
     * The sign-out button lives in [dev.mshq.harness.SettingsActivity], which
     * should call this right after `AccountAuth.signOut(...)`.
     */
    @Suppress("DEPRECATION")
    fun clearWebData() {
        if (released) return
        // A saved conversation belongs to the account that is leaving.
        clearShellState()
        closeChannel()
        runCatching { CookieManager.getInstance().removeAllCookies(null) }
            .onFailure { Log.w(TAG, "cookie wipe failed: ${it.message}") }
        runCatching { CookieManager.getInstance().flush() }
            .onFailure { Log.w(TAG, "cookie flush failed: ${it.message}") }
        runCatching { WebStorage.getInstance().deleteAllData() }
            .onFailure { Log.w(TAG, "web storage wipe failed: ${it.message}") }
        runCatching { webView.clearCache(true) }
            .onFailure { Log.w(TAG, "cache wipe failed: ${it.message}") }
        runCatching { webView.clearHistory() }
        runCatching { webView.clearFormData() }
        Log.d(TAG, "web data wiped")
    }

    /** Re-applies the system font scale after a configuration change. */
    fun applyFontScale() {        if (released) return
        runCatching {
            webView.settings.textZoom =
                (100 * host.resources.configuration.fontScale.coerceIn(0.8f, 2f)).roundToInt()
        }
    }

    /**
     * Dark-mode policy for the page (P2-14).
     *
     * API 33+: `setAlgorithmicDarkeningAllowed(true)` is the documented switch — the
     * WebView applies the app's theme to pages that do not opt out with `color-scheme`.
     *
     * API 29..31 used to get `WebSettings.FORCE_DARK_ON`. That is gone: force-dark is
     * the legacy "invert whatever the page paints" mode, it double-darkens a page that
     * already ships a dark palette (the harness GUI does) and it was deprecated in API
     * 33 exactly because it fights the page's own colours. On API 26..32 the page keeps
     * its own colours, and since the shell background is dark too nothing flashes white
     * while it loads.
     */
    private fun applyDarkMode(settings: WebSettings) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            settings.setAlgorithmicDarkeningAllowed(true)
        }
    }

    private fun configureErrorStrip() {
        errorStrip.apply {
            textSize = 13f
            setTextColor(ContextCompat.getColor(host, R.color.harness_danger))
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(0f, 1.1f)
            visibility = View.GONE
            setOnClickListener {
                visibility = View.GONE
                reload()
            }
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ).apply {
                topMargin = dp(8)
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        }
        addView(errorStrip)
    }

    // -------------------------------------------------------------- chat skin

    /**
     * Injects the optional mobile chat skin after the page finished loading.
     *
     * CSS goes in first (wrapped in a `<style>` with a fixed id so a reload cannot
     * stack duplicates), then the layout shim. Both assets are read from
     * `assets/skin/` once and cached; a missing asset only logs a warning — the
     * stock desktop GUI stays fully usable, which is the point of the skin's
     * defensive selectors.
     *
     * The bridge is not needed for the assets themselves: it is attached for the
     * trusted origin in [attachBridge] before this method runs, and the injection
     * only ever reaches a page that passed [isTrustedOrigin].
     */
    private fun injectSkin(view: WebView, url: String) {
        if (!isTrustedOrigin(Uri.parse(url))) return
        val css = skinCss ?: readSkinAsset(CSS_ASSET)?.also { skinCss = it } ?: return
        val cssScript = buildString {
            append("(function(){try{")
            append("var id=").append(JSONObject.quote(CSS_STYLE_ID)).append(';')
            append("var old=document.getElementById(id);")
            append("if(old&&old.parentNode){old.parentNode.removeChild(old);}")
            append("var s=document.createElement('style');s.id=id;s.textContent=")
            append(JSONObject.quote(css)).append(';')
            append("(document.head||document.documentElement).appendChild(s);")
            append("}catch(e){console.log('[skin] css inject failed',e&&e.message);}})();")
        }
        runCatching { view.evaluateJavascript(cssScript, null) }
            .onFailure { Log.w(TAG, "skin css inject failed: ${it.message}") }
        val js = skinJs ?: readSkinAsset(JS_ASSET)?.also { skinJs = it } ?: return
        // The token is a literal inside the skin's own closure: the page can call the
        // bridge, but no script that merely runs on the page — including HTML the model
        // rendered — can read the secret and act as the skin. A missing token (no skin
        // injected) leaves the gate closed, because a call without it is refused.
        val token = bridgeToken.rotate()
        val wrapped = buildString {
            append("(function(").append(SKIN_TOKEN_ARG).append("){")
            append(js)
            // The asset may end in a line comment: keep the closing brace on its own line.
            append("\n})(").append(JSONObject.quote(token)).append(");")
        }
        runCatching { view.evaluateJavascript(wrapped, null) }
            .onFailure { Log.w(TAG, "skin js inject failed: ${it.message}") }
    }

    /** Reads one optional skin asset; never throws and never blanks the page. */
    private fun readSkinAsset(name: String): String? = runCatching {
        host.assets.open(name).bufferedReader().use { it.readText() }
    }.onFailure {
        Log.w(TAG, "skin asset missing: $name (${it.message})")
    }.getOrNull()

    private fun showErrorStrip(description: String, code: Int) {
        if (released) return
        val text = description.ifBlank { "неизвестная ошибка" }
        errorStrip.text = "Ошибка: $text ($code) — нажмите, чтобы перезагрузить"
        errorStrip.visibility = View.VISIBLE
    }

    private fun openExternal(uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            // Prefer Chrome: with FLAG_ACTIVITY_NEW_TASK it opens like a Custom Tab.
            if (tryStart(Intent(view).setPackage(CHROME_PACKAGE))) return
        }
        if (!tryStart(view)) Log.w(TAG, "no activity for external url: $uri")
    }

    private fun tryStart(intent: Intent): Boolean = try {
        host.startActivity(intent)
        true
    } catch (t: Throwable) {
        // ActivityNotFoundException or a security denial on locked-down ROMs.
        false
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    // ------------------------------------------------------------ public API

    /**
     * Loads [url]; blank urls are ignored so a half-built state cannot blank the shell.
     *
     * The service builds this URL from the child's ready line. A mismatched origin
     * is still loaded (so the failure is visible instead of a blank screen), but the
     * bridge and the skin stay off for it — see [isTrustedOrigin].
     */
    fun load(url: String) {
        if (released || rendererDead || url.isBlank()) return
        val trusted = isTrustedOrigin(Uri.parse(url))
        if (trusted) {
            // Attach before the document starts: the page may call into the bridge as
            // soon as its own scripts run, and the skin is injected later.
            attachBridge()
        } else {
            Log.w(TAG, "load: url is outside the trusted harness origin: $url")
            detachBridge()
        }
        errorStrip.visibility = View.GONE
        webView.loadUrl(url)
    }

    /** Reloads the current page and clears the native error strip. */
    fun reload() {
        if (released || rendererDead) return
        if (isTrustedOrigin(webView.url?.let { Uri.parse(it) })) attachBridge() else detachBridge()
        errorStrip.visibility = View.GONE
        webView.reload()
    }

    /**
     * Replaces a dead WebView with a fresh one and re-applies every setting.
     *
     * Used after [onRenderProcessGone]: the old instance cannot be reused, but the
     * activity's view tree, the bridge and the skin injection all keep working on the
     * replacement. Nothing here touches the harness process.
     *
     * @return false when the shell was already released (activity is going away).
     */
    fun rebuildShell(): Boolean {
        if (released) return false
        val old = webView
        rendererDead = false
        bridgeAttached = false
        runCatching { removeView(old) }
        runCatching { old.stopLoading() }
        runCatching { old.destroy() }
        val fresh = WebView(host)
        fresh.layoutParams = LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        webView = fresh
        // Index 0 keeps the error strip (added in init) on top of the page.
        addView(fresh, 0)
        configureWebView()
        errorStrip.visibility = View.GONE
        Log.d(TAG, "shell rebuilt after a renderer crash")
        return true
    }

    /**
     * Goes one history step back when possible.
     * @return true when the WebView consumed the gesture, false when the caller should finish.
     */
    fun goBackOrFinish(): Boolean {
        if (released || rendererDead || !webView.canGoBack()) return false
        webView.goBack()
        return true
    }

    /**
     * Tears the WebView down; expected from host.onDestroy.
     *
     * Idempotent: a second call (or a state emission racing the teardown) must not
     * touch an already destroyed WebView.
     */
    fun destroy() {
        if (released) return
        released = true
        runCatching { fileChooserCallback?.onReceiveValue(null) }
        fileChooserCallback = null
        // One runCatching per call: a WebView that died with its renderer throws on the
        // first call, and a single block would skip the bridge teardown behind it.
        runCatching { webView.stopLoading() }
        runCatching { webView.loadUrl("about:blank") }
        detachBridge()
        bridge.destroy()
        runCatching { webView.destroy() }
    }

    /**
     * Hands an http(s) download to the system DownloadManager.
     *
     * A failed enqueue must not look like a successful tap, hence the toast instead of a
     * silent return: the page cannot know the difference.
     */
    private fun handleDownloadStart(url: String, contentDisposition: String, mimeType: String) {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        if (scheme != "http" && scheme != "https") {
            toastDownloadUnsupported()
            return
        }
        val manager = host.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (manager == null) {
            toastDownloadUnsupported()
            return
        }
        val name = suggestedFileName(contentDisposition, url, mimeType)
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(host, Environment.DIRECTORY_DOWNLOADS, name)
        if (mimeType.isNotBlank()) request.setMimeType(mimeType)
        runCatching { manager.enqueue(request) }
            .onFailure {
                Log.w(TAG, "download failed: ${it.message}")
                toastDownloadUnsupported()
            }
    }

    /**
     * Name for a download: `Content-Disposition` first, then the last path segment of
     * the URL, then a timestamped default. Anything outside a conservative charset is
     * replaced, so a hostile header cannot walk out of the Downloads directory.
     */
    private fun suggestedFileName(contentDisposition: String, url: String, mimeType: String): String {
        val fromHeader = Regex("""filename\*?=(?:UTF-8'')?"?([^";]+)"?""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)?.groupValues?.getOrNull(1)
        val fromUrl = runCatching {
            Uri.parse(url).lastPathSegment?.substringAfterLast('/')
        }.getOrNull()
        val raw = fromHeader?.takeIf { it.isNotBlank() } ?: fromUrl?.takeIf { it.isNotBlank() }
        val cleaned = raw?.let { sanitizeFileName(it) }.orEmpty()
        if (cleaned.isNotEmpty() && cleaned != "." && cleaned != "..") return cleaned
        return "download-" + System.currentTimeMillis() + extensionForMime(mimeType)
    }

    private fun sanitizeFileName(name: String): String {
        val decoded = runCatching { java.net.URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
        val trimmed = decoded.substringAfterLast('/').substringAfterLast('\\')
        val safe = trimmed.replace(Regex("""[^\p{L}\p{N}._ ()\[\]-]"""), "_").trim()
        return if (safe.length > 120) safe.take(120) else safe
    }

    private fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
        "text/plain" -> ".txt"
        "application/json" -> ".json"
        "application/zip" -> ".zip"
        "application/pdf" -> ".pdf"
        "image/png" -> ".png"
        "image/jpeg" -> ".jpg"
        else -> ""
    }

    /** A failed enqueue must not look like a successful tap. */
    private fun toastDownloadUnsupported() {
        runCatching {
            Toast.makeText(host, R.string.download_unsupported, Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        private const val TAG = "DSHWeb"
        private const val CHROME_PACKAGE = "com.android.chrome"

        /** Handshake body; the page recognises the channel by the port it carries. */
        private const val CHANNEL_HELLO = "dsh-harness-hello"

        /** Parameter name of the per-load token inside the injected skin closure. */
        private const val SKIN_TOKEN_ARG = "hxBridgeToken"

        /** One handshake retry, for a port posted before the skin's listener existed. */
        private const val CHANNEL_RETRY_MS = 600L

        /**
         * Scheme and host of the one trusted origin; the port is taken from
         * [Sandbox.DEFAULT_PORT] so it matches what the launcher passes to `dsh web`.
         */
        private const val TRUSTED_SCHEME = "http"
        private val TRUSTED_HOSTS = setOf("127.0.0.1", "localhost", "::1")

        /**
         * `Sec-Fetch-Dest` values that cannot render a foreign *document*, so refusing
         * them would only break the local GUI. Anything else — `iframe`, `frame`,
         * `embed`, `object`, `document`, and values this build has never heard of — is
         * treated as a potential frame document and refused cross-origin.
         */
        private val NON_DOCUMENT_DESTINATIONS = setOf(
            "audio",
            "empty",
            "font",
            "image",
            "manifest",
            "report",
            "script",
            "serviceworker",
            "sharedworker",
            "style",
            "track",
            "video",
            "worker",
            "xslt",
        )

        /** Schemes a page may hand to the system; everything else is refused. */
        private val EXTERNAL_SCHEMES = setOf("http", "https", "mailto", "tel")

        /** Optional chat-skin assets; missing files are logged and ignored. */
        private const val CSS_ASSET = "skin/mobile-chat.css"
        private const val JS_ASSET = "skin/mobile-chat.js"

        /** Id of the injected `<style>` node, so reloads replace instead of stack. */
        private const val CSS_STYLE_ID = "hx-mobile-chat-skin"

        /** Marks the page as hosted in the app and lets the panel know it can call the bridge. */
        private const val BOOT_JS =
            "window.__HARNESS_MOBILE__=true;document.dispatchEvent(new Event('harness-mobile-ready'));"

        /**
         * Asks the skin for its save-state snapshot (see [captureShellState]); the skin
         * answers with a JSON object or `null` when it is not there.
         */
        private const val SHELL_SNAPSHOT_JS =
            "window.__hxMobileSkin&&window.__hxMobileSkin.snapshot?window.__hxMobileSkin.snapshot():null"
    }
}
