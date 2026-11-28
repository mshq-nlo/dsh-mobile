package dev.mshq.harness

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.mshq.harness.auth.AccountAuth
import dev.mshq.harness.web.WebShellView
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * The only screen of the app: boots the harness, mirrors its state and hosts the
 * local GUI inside [WebShellView]. Every view is built in code on purpose - this
 * project ships no XML layouts.
 *
 * The activity never recreates itself for configuration changes (the manifest
 * declares the matching configChanges), so the WebView keeps a single instance.
 *
 * Edge-to-edge: the window draws behind the system bars
 * ([WindowCompat.setDecorFitsSystemWindows] with `false`, set before the content
 * view) and [applyInsets] places every child inside the safe area. Nothing is
 * padded from inside `onApplyWindowInsets` itself, so the inset dispatch cannot
 * loop; the values are only touched when they actually change.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var root: FrameLayout
    private lateinit var webShell: WebShellView

    /** Scrollable host of the boot/failure overlay: the buttons stay reachable on tiny screens. */
    private lateinit var overlayScroll: ScrollView
    private lateinit var overlay: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var stepView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var errorCard: LinearLayout
    private lateinit var errorMessage: TextView
    private lateinit var errorToggle: TextView
    private lateinit var errorScroll: ScrollView
    private lateinit var errorTail: TextView
    private lateinit var settingsFab: TextView

    /**
     * The overlay's action row. The app is not a launcher (the user asked for the web
     * GUI to own the screen), but a screen that says "press Start" without a Start
     * button is a dead end: these are the only controls on the boot/failure cards.
     */
    private lateinit var actionsRow: LinearLayout
    private lateinit var btnPrimary: TextView
    private lateinit var btnStop: TextView
    private lateinit var btnBrowser: TextView
    private lateinit var btnCopy: TextView

    /** Last state seen by [render]; the action row is laid out from it. */
    private var lastState: HarnessState? = null

    /** Last harness URL we know about, so "open in browser"/"copy" work while stopped. */
    private var lastKnownUrl: String = ""

    /** True after the WebView renderer died; the overlay then offers a reload. */
    private var guiCrashed = false
    private var crashReason: String = ""

    /** Palette captured once in [buildUi] so [render] does not re-resolve resources. */
    private var colorText = 0
    private var colorDim = 0
    private var colorDanger = 0

    /** Last URL handed to the WebView, so a repeated Running state does not reload. */
    private var lastLoadedUrl: String? = null

    /** Whether the failure tail under the error message is expanded. */
    private var logExpanded = false

    /** Account state before the settings screen ran; see [onSettingsClosed]. */
    private var signedInBeforeSettings = false

    /**
     * Signing out is a native button in the settings screen, and coming back is where
     * the shell origin gets wiped: a callback keeps that decision here instead of
     * making every resume read the account file.
     */
    private val settingsScreen =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            onSettingsClosed()
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            // The callback can land while the activity is being torn down.
            if (isFinishing || isDestroyed) return@registerForActivityResult
            HarnessBus.appendLog("notifications ${if (granted) "granted" else "denied"}")
            // The storage prompt is offered only after the notification dialog is gone,
            // otherwise starting another permission screen cancels this one.
            requestBroadStorageIfNeeded()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Must happen before setContentView: from here on the app owns the insets.
        WindowCompat.setDecorFitsSystemWindows(window, false)

        buildUi()
        setContentView(root)
        applyWindowChrome()
        installInsets()

        observeState()

        onBackPressedDispatcher.addCallback(this) {
            if (!webShell.goBackOrFinish()) finish()
        }

        if (savedInstanceState == null) {
            requestFirstRunPermissions()
            askAutoRootConsentOnce()
            autoStartIfStopped()
        } else {
            // A recreation (process death, or a config change we do not intercept) must
            // not ask a second time: the answer is already in the settings file.
            restoreShellState(savedInstanceState)
        }

        render(HarnessBus.state.value)
    }

    /** Where the shell's `{session, scroll}` snapshot travels across a recreation. */
    private var shellStateJson: String? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Written by onPause, i.e. always before this call: evaluateJavascript is async
        // and this method cannot wait for it.
        shellStateJson?.let { outState.putString(STATE_SHELL, it) }
    }

    private fun restoreShellState(bundle: Bundle) {
        val json = bundle.getString(STATE_SHELL) ?: return
        shellStateJson = json
        if (::webShell.isInitialized) webShell.restoreShellState(json)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // "Ответ готов" is only worth a notification when the answer is not already
        // on screen; the flag is flipped here and read by Notifications.
        Notifications.foreground = true
        // Settings may have changed while SettingsActivity was on top.
        applyKeepScreenOn(HarnessBus.state.value)
    }

    override fun onPause() {
        Notifications.foreground = false
        super.onPause()
    }

    /**
     * The manifest keeps this Activity through `fontScale` changes, so the WebView has
     * to pick the new system font size up itself; otherwise text stays at the old zoom
     * until the process restarts.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::webShell.isInitialized) webShell.applyFontScale()
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // destroy() is idempotent; the guard also covers a half-built UI.
        if (::webShell.isInitialized) webShell.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- layout

    private fun buildUi() {
        val bg = ContextCompat.getColor(this, R.color.harness_bg)
        val surfaceAlt = ContextCompat.getColor(this, R.color.harness_surface_alt)
        val accent = ContextCompat.getColor(this, R.color.harness_accent)
        colorText = ContextCompat.getColor(this, R.color.harness_text)
        colorDim = ContextCompat.getColor(this, R.color.harness_text_dim)
        colorDanger = ContextCompat.getColor(this, R.color.harness_danger)

        root = FrameLayout(this).apply {
            // No fitsSystemWindows: insets are applied explicitly in applyInsets().
            setBackgroundColor(bg)
        }

        webShell = WebShellView(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            visibility = View.GONE
        }
        // A renderer OOM used to take the whole process down with the WebView; the
        // shell now reports it and the overlay offers a reload instead.
        webShell.onShellCrashed = { reason -> showGuiCrashed(reason) }
        root.addView(webShell)

        val title = TextView(this).apply {
            text = "Harness Mobile"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(colorText)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(colorDim)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }

        stepView = TextView(this).apply {
            textSize = 12f
            setTextColor(colorDim)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(accent)
            indeterminateTintList = ColorStateList.valueOf(accent)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(6)).apply { topMargin = dp(16) }
        }

        buildErrorCard(colorDim)

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // fillViewport stretches this view to the screen height, so CENTER_VERTICAL
            // keeps the short states centered and tall failure states scroll.
            gravity = Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL
            setPadding(dp(OVERLAY_PADDING_DP), dp(OVERLAY_PADDING_DP), dp(OVERLAY_PADDING_DP), dp(OVERLAY_PADDING_DP))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(statusView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(stepView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(progress)
            addView(buildActions())
            addView(errorCard)
        }

        overlayScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setBackgroundColor(bg)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            // NB: unqualified `overlay` here resolves to ViewGroup.getOverlay(), not our
            // lateinit LinearLayout — that is why the receiver is qualified explicitly.
            addView(this@MainActivity.overlay)
        }
        root.addView(overlayScroll)

        settingsFab = TextView(this).apply {
            text = getString(R.string.shell_menu)
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(colorText)
            setBackgroundResource(R.drawable.bg_overlay_chip)
            contentDescription = getString(R.string.settings_title)
            // Top-end, not bottom-end: the mobile chat skin pins the composer to the
            // bottom of the web view and its send button sits in the bottom-right
            // corner, so a bottom-aligned FAB would cover it (and would ride up with
            // the keyboard once adjustResize kicks in).
            layoutParams = FrameLayout.LayoutParams(dp(FAB_SIZE_DP), dp(FAB_SIZE_DP), Gravity.TOP or Gravity.END).apply {
                marginEnd = dp(FAB_MARGIN_DP)
                topMargin = dp(FAB_MARGIN_DP)
            }
            setOnClickListener { openSettings() }
        }
        root.addView(settingsFab)
    }

    /**
     * Builds the two action rows: (start/retry/stop) and (open in browser / copy URL).
     * Two rows instead of one because three chips with Russian labels do not fit the
     * 471 px content width of the target phone without truncating.
     */
    private fun buildActions(): LinearLayout {
        actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        }

        btnPrimary = chipButton(R.string.boot_action_start) { onPrimaryAction() }
        btnStop = chipButton(R.string.boot_action_stop) { HarnessControl.stop(this) }
        btnBrowser = chipButton(R.string.boot_open_browser) { openHarnessInBrowser() }
        btnCopy = chipButton(R.string.boot_action_copy_url) { copyHarnessUrl() }

        val first = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnPrimary)
            addView(btnStop)
        }
        val second = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
            addView(btnBrowser)
            addView(btnCopy)
        }
        actionsRow.addView(first, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        actionsRow.addView(second)
        return actionsRow
    }

    /** One 48dp chip, styled like the settings FAB so the overlay looks like one surface. */
    private fun chipButton(@StringRes label: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        setText(label)
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(colorText)
        setBackgroundResource(R.drawable.bg_overlay_chip)
        isClickable = true
        isFocusable = true
        minHeight = dp(ACTION_HEIGHT_DP)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
    }

    /**
     * What the primary button does depends on why the overlay is up: reload a crashed
     * GUI, retry a failed start, or start a stopped harness. While a start is already
     * in flight it does nothing, so a double tap cannot queue two launches.
     */
    private fun onPrimaryAction() {
        if (guiCrashed) {
            reloadGui()
            return
        }
        when (lastState) {
            is HarnessState.Starting, is HarnessState.Bootstrapping -> Unit
            else -> HarnessControl.start(this)
        }
    }

    private fun openHarnessInBrowser() {
        val url = harnessUrl()
        if (url.isBlank()) {
            toast(getString(R.string.boot_open_browser_failed))
            return
        }
        runCatching {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure {
            HarnessBus.appendLog("open in browser failed: ${it.message}")
            toast(getString(R.string.boot_open_browser_failed))
        }
    }

    private fun copyHarnessUrl() {
        val url = harnessUrl()
        if (url.isBlank()) {
            toast(getString(R.string.boot_copy_url_failed))
            return
        }
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.boot_title), url))
            toast(getString(R.string.boot_url_copied))
        }.onFailure {
            HarnessBus.appendLog("copy url failed: ${it.message}")
            toast(getString(R.string.boot_copy_url_failed))
        }
    }

    private fun harnessUrl(): String =
        lastKnownUrl.ifBlank { (lastState as? HarnessState.Running)?.url.orEmpty() }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    /**
     * Recreates the WebView after a renderer crash and reloads the GUI. The harness
     * process itself was never touched: only the view died.
     */
    private fun reloadGui() {
        val url = harnessUrl()
        if (!webShell.rebuildShell()) {
            HarnessBus.appendLog("gui reload: shell already released")
            return
        }
        guiCrashed = false
        crashReason = ""
        if (url.isNotBlank()) {
            lastLoadedUrl = null
            webShell.load(url)
            showOverlay(false)
            webShell.visibility = View.VISIBLE
        } else {
            // No URL yet: ask the service to re-publish its ready state.
            HarnessControl.restart(this)
        }
    }

    /** Shown when the WebView renderer dies instead of letting the app crash. */
    private fun showGuiCrashed(reason: String) {
        if (isFinishing || isDestroyed) return
        guiCrashed = true
        crashReason = reason
        showOverlay(true)
        webShell.visibility = View.GONE
        statusView.setTextColor(colorDanger)
        statusView.text = getString(R.string.boot_gui_crashed)
        stepView.text = getString(R.string.boot_gui_crashed_hint, reason)
        setIndeterminate(false)
        progress.visibility = View.GONE
        hideErrorCard()
        renderActions(lastState)
    }

    /** Lays out the action chips for [state] (and for the crashed-GUI card). */
    private fun renderActions(state: HarnessState?) {
        if (!::actionsRow.isInitialized) return
        if (guiCrashed) {
            show(actionsRow, true)
            show(btnPrimary, true)
            btnPrimary.setText(R.string.boot_action_reload_gui)
            show(btnStop, false)
            show(btnBrowser, false)
            show(btnCopy, false)
            return
        }
        val urlKnown = harnessUrl().isNotBlank()
        when (state) {
            is HarnessState.Stopped -> {
                show(actionsRow, true)
                show(btnPrimary, true)
                btnPrimary.setText(R.string.boot_action_start)
                show(btnStop, false)
                show(btnBrowser, urlKnown)
                show(btnCopy, urlKnown)
            }

            is HarnessState.Bootstrapping, is HarnessState.Starting -> {
                show(actionsRow, true)
                show(btnPrimary, false)
                show(btnStop, true)
                show(btnBrowser, false)
                show(btnCopy, false)
            }

            is HarnessState.Failed -> {
                show(actionsRow, true)
                show(btnPrimary, true)
                btnPrimary.setText(R.string.boot_action_retry)
                show(btnStop, false)
                show(btnBrowser, urlKnown)
                show(btnCopy, urlKnown)
            }

            // Running: the overlay (and therefore the chips) is hidden anyway.
            else -> {
                show(actionsRow, false)
            }
        }
    }

    private fun show(view: View, visible: Boolean) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun buildErrorCard(dim: Int) {
        errorMessage = TextView(this).apply {
            textSize = 13f
            setTextColor(colorDanger)
        }
        errorToggle = TextView(this).apply {
            text = getString(R.string.boot_error_show)
            textSize = 12f
            setTextColor(dim)
            // Generous touch target: the log is one tap away, never a hunt.
            setPadding(0, dp(10), 0, dp(8))
            setOnClickListener { toggleLog() }
        }
        errorTail = TextView(this).apply {
            textSize = 11f
            setTextColor(dim)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        errorScroll = ScrollView(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(LOG_HEIGHT_DP)).apply { topMargin = dp(4) }
            // The log sits inside the outer boot/failure scroller: claim the gesture so
            // a drag over the log scrolls the log instead of the page behind it.
            setOnTouchListener { v, _ ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
            addView(errorTail)
        }
        errorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) }
            addView(errorMessage, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(errorToggle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(errorScroll)
        }
    }

    // ------------------------------------------------------------ edge-to-edge

    /**
     * Single inset listener for the whole screen.
     *
     * It never pads the view the listener is attached to (that is the classic
     * requestLayout -> inset -> setPadding feedback loop); it only adjusts children,
     * and only when a value really changed.
     */
    private fun installInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            applyInsets(insets)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun applyInsets(insets: WindowInsetsCompat) {
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val navigation = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())

        // The page has to make room for the keyboard too: with edge-to-edge enabled
        // the window no longer resizes itself (adjustResize only reports the inset).
        val pageBottom = maxOf(bars.bottom, ime.bottom)

        applyPadding(webShell, bars.left, bars.top, bars.right, pageBottom)
        applyPadding(
            overlay,
            dp(OVERLAY_PADDING_DP) + bars.left,
            dp(OVERLAY_PADDING_DP) + bars.top,
            dp(OVERLAY_PADDING_DP) + bars.right,
            dp(OVERLAY_PADDING_DP) + bars.bottom,
        )

        // The floating chip lives in the window (not in the padded content), so it
        // adds the navigation-bar inset itself and never sits on top of the GUI's
        // bottom row.
        val lp = settingsFab.layoutParams as FrameLayout.LayoutParams
        val end = dp(FAB_MARGIN_DP) + navigation.right
        val bottom = dp(FAB_MARGIN_DP) + navigation.bottom
        if (lp.marginEnd != end || lp.bottomMargin != bottom) {
            lp.marginEnd = end
            lp.bottomMargin = bottom
            settingsFab.layoutParams = lp
        }
    }

    private fun applyPadding(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        if (view.paddingLeft == left && view.paddingTop == top &&
            view.paddingRight == right && view.paddingBottom == bottom
        ) {
            return
        }
        view.setPadding(left, top, right, bottom)
    }

    @Suppress("DEPRECATION")
    private fun applyWindowChrome() {
        val controller: WindowInsetsControllerCompat = WindowCompat.getInsetsController(window, root)
        // Nothing is hidden; only the bar icon tint is forced to the light variant
        // because the whole app is permanently dark.
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        // The theme XML cannot carry these: windowLightNavigationBar is API 27 and the
        // *Contrast flags are API 29, while minSdk is 26. The contrast scrims would paint
        // grey scrims over the edge-to-edge dark background on phones with gesture
        // navigation, so they are turned off here, where the version guard is free.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { window.isNavigationBarContrastEnforced = false }
            runCatching { window.isStatusBarContrastEnforced = false }
        }
    }

    // ---------------------------------------------------------------- state

    private fun observeState() {
        // lifecycleScope == Dispatchers.Main.immediate, so every collector touches the
        // views on the main thread only. repeatOnLifecycle cancels them at STOPPED,
        // i.e. before onDestroy, so nothing can touch a released WebView.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { HarnessBus.state.collect { state -> render(state) } }
                // The log is only painted while the error card is expanded; the flow
                // itself is cheap and keeps the tail live while the user reads it.
                launch {
                    HarnessBus.log.collect { lines ->
                        if (logExpanded) errorTail.text = lines.takeLast(MAX_TAIL_LINES).joinToString("\n")
                    }
                }
            }
        }
    }

    private fun render(state: HarnessState) {
        // Belt and braces: a stray emission during teardown must not touch dead views.
        if (isFinishing || isDestroyed) return
        lastState = state
        if (state is HarnessState.Running && state.url.isNotBlank()) lastKnownUrl = state.url
        if (guiCrashed) {
            // A dead renderer stays dead until the user reloads it: do not hide the
            // crash card behind a fresh Running emission from the service.
            renderActions(state)
            return
        }
        when (state) {
            is HarnessState.Stopped -> {
                showOverlay(true)
                webShell.visibility = View.GONE
                statusView.setTextColor(colorDim)
                statusView.text = getString(R.string.boot_state_stopped)
                stepView.text = getString(R.string.boot_hint_stopped)
                setIndeterminate(false)
                progress.visibility = View.GONE
                hideErrorCard()
            }

            is HarnessState.Bootstrapping -> {
                showOverlay(true)
                webShell.visibility = View.GONE
                statusView.setTextColor(colorDim)
                statusView.text = getString(R.string.boot_state_preparing)
                stepView.text = state.step
                setIndeterminate(false)
                progress.progress = (state.progress.coerceIn(0f, 1f) * 100f).roundToInt()
                progress.visibility = View.VISIBLE
                hideErrorCard()
            }

            is HarnessState.Starting -> {
                showOverlay(true)
                webShell.visibility = View.GONE
                statusView.setTextColor(colorDim)
                statusView.text = getString(R.string.boot_state_starting)
                stepView.text = if (state.pid > 0) getString(R.string.boot_step_pid, state.pid) else getString(R.string.boot_step_starting)
                setIndeterminate(true)
                progress.visibility = View.VISIBLE
                hideErrorCard()
            }

            is HarnessState.Running -> {
                showOverlay(false)
                webShell.visibility = View.VISIBLE
                statusView.setTextColor(colorDim)
                statusView.text = getString(R.string.boot_state_running)
                stepView.text = state.url
                setIndeterminate(false)
                progress.visibility = View.GONE
                hideErrorCard()
                if (state.url.isNotBlank() && state.url != lastLoadedUrl) {
                    lastLoadedUrl = state.url
                    webShell.load(state.url)
                }
            }

            is HarnessState.Failed -> {
                showOverlay(true)
                webShell.visibility = View.GONE
                statusView.setTextColor(colorDanger)
                statusView.text = getString(R.string.boot_state_failed)
                stepView.text = state.message
                setIndeterminate(false)
                progress.visibility = View.GONE
                showErrorCard(state.message, state.tailLog)
            }
        }
        // The gear stays available in every state, Running included: the native settings
        // (scope, root, providers, auto-root) have to be reachable while the harness is
        // up, because that is when a wrong scope is actually discovered. The chip sits in
        // the top corner, above the web UI and clear of the composer at the bottom.
        settingsFab.visibility = View.VISIBLE
        renderActions(state)
        applyKeepScreenOn(state)
    }

    private fun showOverlay(visible: Boolean) {
        if (visible) {
            if (overlayScroll.visibility != View.VISIBLE) fadeIn(overlayScroll)
        } else if (overlayScroll.visibility == View.VISIBLE) {
            fadeOut(overlayScroll)
        }
    }

    /**
     * Motion helpers for the native surfaces.
     *
     * The boot overlay used to appear and vanish with a hard cut, which is the
     * one transition the user sees on every launch. Only alpha is animated, and
     * the system animation scale is honoured: `0x` in developer options means
     * "no animations anywhere", so the state is applied instantly.
     */
    private fun fadeIn(view: View, duration: Long = 180L) {
        if (animationsDisabled()) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
            return
        }
        view.animate().cancel()
        view.alpha = 0f
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .setDuration(duration)
            .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f))
            .start()
    }

    private fun fadeOut(view: View, duration: Long = 140L) {
        if (animationsDisabled()) {
            view.alpha = 1f
            view.visibility = View.GONE
            return
        }
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .setDuration(duration)
            .setInterpolator(android.view.animation.PathInterpolator(0.4f, 0f, 1f, 1f))
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
            }
            .start()
    }

    private fun animationsDisabled(): Boolean = try {
        android.provider.Settings.Global.getFloat(
            contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    } catch (e: Exception) {
        false
    }

    private fun setIndeterminate(indeterminate: Boolean) {
        if (progress.isIndeterminate != indeterminate) progress.isIndeterminate = indeterminate
    }

    private fun showErrorCard(message: String, tail: String) {
        errorMessage.text = message
        val lines = tail.lineSequence().filter { it.isNotBlank() }.toList()
        val shown = if (lines.isNotEmpty()) lines.takeLast(MAX_TAIL_LINES) else HarnessBus.tail(MAX_TAIL_LINES)
        errorTail.text = shown.joinToString("\n")
        errorToggle.text = getString(
            if (logExpanded) R.string.boot_error_hide else R.string.boot_error_show,
        )
        errorScroll.visibility = if (logExpanded) View.VISIBLE else View.GONE
        errorCard.visibility = View.VISIBLE
    }

    private fun hideErrorCard() {
        errorCard.visibility = View.GONE
        errorScroll.visibility = View.GONE
        logExpanded = false
        errorToggle.text = getString(R.string.boot_error_show)
    }

    private fun toggleLog() {
        logExpanded = !logExpanded
        errorToggle.text = getString(
            if (logExpanded) R.string.boot_error_hide else R.string.boot_error_show,
        )
        errorScroll.visibility = if (logExpanded) View.VISIBLE else View.GONE
        if (logExpanded) {
            val tail = HarnessBus.tail(MAX_TAIL_LINES)
            if (tail.isNotEmpty()) errorTail.text = tail.joinToString("\n")
        }
    }

    private fun applyKeepScreenOn(state: HarnessState) {
        val keep = state is HarnessState.Running &&
            runCatching { App.instance.settings.value.keepAwake }.getOrDefault(true)
        if (keep) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---------------------------------------------------------------- first run

    private fun autoStartIfStopped() {
        // Never start twice: a rotation or a return to the activity must not
        // kick a second bootstrapping run.
        if (HarnessBus.state.value !is HarnessState.Stopped) return
        HarnessBus.appendLog("MainActivity: auto-start")
        HarnessControl.start(this)
    }

    private fun requestFirstRunPermissions() {
        val needsNotifications = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsNotifications) {
            runCatching { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
                .onFailure { askAutoRootConsentOnce() }
        } else {
            askAutoRootConsentOnce()
        }
    }

    /**
     * The one-time auto-root question.
     *
     * On the kernels this app is tested against, proot cannot `execve` a guest binary,
     * so the harness can only come up through `su` + `chroot`. [AppSettings.autoRootFallback]
     * defaults to `true`, which means the app escalates on its own the first time — this
     * is the one moment the user gets to say whether that is acceptable. "Разрешить"
     * keeps the fallback, "Выключить" turns it off and a start then fails with
     * `PROOT_BROKEN_NEEDS_ROOT`, which names the real reason instead of hanging.
     *
     * Only [AppSettings.autoRootConsentAsked] is set here; the answer is written to the
     * settings file, so the switch in the settings screen stays the single source of
     * truth. Dismissing the dialog is *not* an answer: it is asked again next launch,
     * because silently keeping a root fallback the user never agreed to is exactly the
     * bug this fixes. The storage screen is chained behind this, never in front of it.
     */
    private fun askAutoRootConsentOnce() {
        val settings = App.settingsOf(this)
        if (settings.autoRootConsentAsked) {
            requestBroadStorageIfNeeded()
            return
        }
        val built = runCatching {
            AlertDialog.Builder(this)
                .setTitle(R.string.scope_auto_root)
                .setMessage(R.string.scope_auto_root_hint)
                .setCancelable(true)
                .setPositiveButton(R.string.scope_auto_root_allow) { _, _ -> answerAutoRootConsent(true) }
                .setNegativeButton(R.string.scope_auto_root_deny) { _, _ -> answerAutoRootConsent(false) }
                .setOnCancelListener { requestBroadStorageIfNeeded() }
                .show()
        }
        if (built.isFailure) {
            HarnessBus.appendLog("main: auto-root dialog failed: ${built.exceptionOrNull()?.message}")
            requestBroadStorageIfNeeded()
            return
        }
        HarnessBus.appendLog("main: asking about the automatic root fallback")
    }

    private fun answerAutoRootConsent(allow: Boolean) {
        val saved = runCatching {
            SettingsStore.update(this) { it.copy(autoRootFallback = allow, autoRootConsentAsked = true) }
        }.onFailure {
            HarnessBus.appendLog("main: auto-root answer not saved: ${it.message}")
        }.getOrNull()
        // The running process reads the flow, not the file: without this the setting
        // would only take effect after a restart.
        if (saved != null) App.instance.settings.value = saved
        HarnessBus.appendLog("main: automatic root fallback ${if (allow) "kept" else "disabled"}")
        requestBroadStorageIfNeeded()
    }

    /**
     * Broad scopes need storage access; SDCARD does not, so the default mode never
     * prompts.
     *
     * The app targets SDK 34, so `READ/WRITE_EXTERNAL_STORAGE` no longer open
     * `/storage/emulated/0` (scoped storage): on API 30+ the only way is
     * `MANAGE_EXTERNAL_STORAGE`, which the user grants in system settings and the app
     * can only open the right screen for. Older platforms still use the runtime pair
     * (WRITE exists up to API 29 only).
     *
     * With root the prompt is cosmetic: the guest runs as uid 0 and reads the
     * bind-mounted storage itself. The app's own previews and the non-root fallback do
     * need the grant, so it is still requested whenever a broad mode is active.
     */
    private fun requestBroadStorageIfNeeded() {
        val mode = App.settingsOf(this).scope.mode
        val broad = mode == ScopeMode.FULL ||
            mode == ScopeMode.WHITELIST ||
            mode == ScopeMode.BLACKLIST ||
            mode == ScopeMode.SINGLE_DIR
        if (!broad) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) return
            val direct = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                .setData(Uri.parse("package:$packageName"))
            if (runCatching { startActivity(direct) }.isFailure) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
            return
        }
        val wanted = buildList {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return
        runCatching { requestPermissions(missing.toTypedArray(), STORAGE_REQUEST_CODE) }
    }

    // ---------------------------------------------------------------- misc


    private fun openSettings() {
        // Remember whether there was a session to lose; [onSettingsClosed] compares.
        signedInBeforeSettings =
            runCatching { AccountAuth.state(this) }.getOrNull() is AuthState.SignedIn
        settingsScreen.launch(Intent(this, SettingsActivity::class.java))
    }

    /**
     * Wipes the shell origin when the settings screen signed the account out.
     *
     * The sign-out is a native button that deletes the grant and stops the harness,
     * but nothing used to clear the page's own state: the WebView kept the previous
     * session's cookies, DOM storage and cache, so the next sign-in inherited them.
     * The reload makes the page start from scratch instead of showing the old chat.
     */
    private fun onSettingsClosed() {
        // The callback can land while the activity is being torn down.
        if (isFinishing || isDestroyed) return
        val wasSignedIn = signedInBeforeSettings
        signedInBeforeSettings = false
        if (!wasSignedIn || !::webShell.isInitialized) return
        val stillSignedIn = runCatching { AccountAuth.state(this) }.getOrNull() is AuthState.SignedIn
        if (stillSignedIn) return
        HarnessBus.appendLog("account signed out: wiping the shell origin")
        webShell.clearWebData()
        reloadGui()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT

        /** The error card shows at most this many log lines. */
        private const val MAX_TAIL_LINES = 40

        private const val OVERLAY_PADDING_DP = 24
        private const val FAB_SIZE_DP = 44
        private const val FAB_MARGIN_DP = 16
        private const val LOG_HEIGHT_DP = 140

        /** Touch height of an overlay action chip (Android's 48dp guideline). */
        private const val ACTION_HEIGHT_DP = 48

        /** Request code for the legacy storage permission pair (broad scopes only). */
        private const val STORAGE_REQUEST_CODE = 0x5301

        /**
         * Bundle key for the shell's `{session, scroll}` snapshot.
         *
         * Written from the skin's reply and read back in `restoreShellState`; the name is
         * namespaced because the same bundle may be read by a future version of the shell.
         */
        private const val STATE_SHELL = "hx.shell.state"
    }
}