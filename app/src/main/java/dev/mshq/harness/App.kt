package dev.mshq.harness

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/**
 * Process-wide harness state. Written by HarnessService, read by the UI.
 *
 * Kept in the root package on purpose: everything imports it without a cycle.
 *
 * Two things matter here beyond holding state:
 *  - every line is passed through [maskSecrets] before it reaches the on-screen
 *    journal, the StateFlow or logcat, because the ready URL carries `#token=…`;
 *  - the journal is a fixed-size ring buffer, not a list rebuilt on every append,
 *    and `log` is published at most every [PUBLISH_MIN_INTERVAL_MS] so a chatty
 *    child cannot make the UI collect a 400-element list per output line.
 */
object HarnessBus {
    val state = MutableStateFlow<HarnessState>(HarnessState.Stopped)
    val log = MutableStateFlow<List<String>>(emptyList())

    private const val MAX_LINES = 400
    private const val MAX_LINE_CHARS = 2_000
    private const val PUBLISH_MIN_INTERVAL_MS = 250L

    /** Fixed-size ring: index [head] is the next slot to overwrite, [filled] is the count. */
    private val ring = arrayOfNulls<String>(MAX_LINES)
    private var head = 0
    private var filled = 0
    private var lastPublishAt = 0L

    /**
     * Lines worth mirroring into logcat. Everything else (`ds[h] …`, one line per
     * stdout row of the child) stays in the ring only: flooding logcat is how the
     * one line that matters gets lost.
     */
    private val LOGCAT_PREFIXES = arrayOf(
        "state:",
        "plan:",
        "exec:",
        "orphan:",
        "start failed",
        "foreground denied",
        "cannot start",
        "settings load failed",
        "FATAL ",
    )

    fun post(s: HarnessState) {
        state.value = s
        val line = when (s) {
            is HarnessState.Stopped -> "state: stopped"
            is HarnessState.Bootstrapping -> "state: bootstrap ${s.step} ${(s.progress * 100).toInt()}%"
            is HarnessState.Starting -> "state: starting pid=${s.pid}"
            is HarnessState.Running -> "state: running pid=${s.pid} url=${maskUrl(s.url)}"
            is HarnessState.Failed -> "state: failed ${s.message}"
        }
        append(line, forcePublish = true)
    }

    /** Appends one line; the caller never needs to mask it first. */
    @Synchronized
    fun appendLog(line: String) {
        append(line, forcePublish = false)
    }

    @Synchronized
    private fun append(line: String, forcePublish: Boolean) {
        val masked = maskSecrets(line)
        val clean = if (masked.length > MAX_LINE_CHARS) masked.substring(0, MAX_LINE_CHARS) + "…" else masked
        ring[head] = "${java.time.LocalTime.now().withNano(0)}  $clean"
        head = (head + 1) % MAX_LINES
        if (filled < MAX_LINES) filled++

        val now = SystemClock.uptimeMillis()
        if (forcePublish || filled == 1 || now - lastPublishAt >= PUBLISH_MIN_INTERVAL_MS) {
            lastPublishAt = now
            log.value = snapshot()
        }
        if (mirrorsToLogcat(clean)) {
            // logcat is the only thing left after a crash; keep it to the handful of
            // lines that describe a launch.
            runCatching { Log.i("HarnessBus", clean) }
        }
    }

    /** Chronological copy of the ring. Only called on publish/tail, not per line. */
    private fun snapshot(): List<String> {
        if (filled == 0) return emptyList()
        val start = if (filled == MAX_LINES) head else 0
        val out = ArrayList<String>(filled)
        for (i in 0 until filled) {
            val line = ring[(start + i) % MAX_LINES] ?: continue
            out.add(line)
        }
        return out
    }

    private fun mirrorsToLogcat(line: String): Boolean {
        for (prefix in LOGCAT_PREFIXES) if (line.startsWith(prefix)) return true
        return false
    }

    @Synchronized
    fun tail(n: Int): List<String> {
        val want = n.coerceIn(0, filled)
        if (want == 0) return emptyList()
        val all = snapshot()
        return all.subList(all.size - want, all.size)
    }

    @Synchronized
    fun clearLog() {
        java.util.Arrays.fill(ring, null)
        head = 0
        filled = 0
        lastPublishAt = 0L
        log.value = emptyList()
    }
}

/**
 * Read-through cache for a boolean preference.
 *
 * The service decides `START_STICKY` inside `onStartCommand` (main thread) and a
 * `BroadcastReceiver` has ~10 s for everything it does on that thread: neither may
 * wait for a SharedPreferences disk read. [prime] fills the cache off the main
 * thread, [get] falls back to the loader only while the cache is cold, and [set]
 * keeps the mirror in sync with a write that is already async.
 *
 * Pure Kotlin on purpose: the policy is pinned by `BooleanPrefCacheTest`.
 */
class BooleanPrefCache(private val defaultValue: Boolean) {

    @Volatile
    private var value: Boolean? = null

    /** Current value without I/O: [defaultValue] until the first [prime] or [set]. */
    val cached: Boolean get() = value ?: defaultValue

    /** Loads the persisted value off the main thread; a failure keeps [defaultValue]. */
    fun prime(load: () -> Boolean) {
        if (value != null) return
        value = runCatching { load() }.getOrDefault(defaultValue)
    }

    /** Cached read; [load] runs only while the cache is cold. */
    fun get(load: () -> Boolean): Boolean {
        value?.let { return it }
        val loaded = runCatching { load() }.getOrDefault(defaultValue)
        value = loaded
        return loaded
    }

    fun set(newValue: Boolean) {
        value = newValue
    }
}

/**
 * Toggles that belong to the service rather than to the user-facing settings screen.
 *
 * Only one today: whether a crashed/killed harness should be brought back
 * automatically. Default `true` — the service returns `START_STICKY` in that case.
 *
 * Source of truth stays the `dsh_service` SharedPreferences file. The in-memory
 * [mirror] exists because the `START_STICKY` decision happens on the main thread:
 * it is primed off the main thread ([prime]), writes update it synchronously, and
 * while it is cold reads answer [DEFAULT_RESTART_ON_CRASH] — the same value the old
 * synchronous `getBoolean(..., true)` fell back to — instead of blocking on disk.
 */
object ServicePrefs {
    private const val PREFS = "dsh_service"
    private const val KEY_RESTART_ON_CRASH = "restart_on_crash"

    /** Historical fallback of [KEY_RESTART_ON_CRASH] and [restartOnCrashCached]. */
    const val DEFAULT_RESTART_ON_CRASH = true

    private val mirror = BooleanPrefCache(DEFAULT_RESTART_ON_CRASH)

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Primes the mirror; meant to be called off the main thread. Safe to repeat. */
    fun prime(ctx: Context) = mirror.prime {
        prefs(ctx).getBoolean(KEY_RESTART_ON_CRASH, DEFAULT_RESTART_ON_CRASH)
    }

    /** Main-thread-safe answer that never touches the disk. */
    fun restartOnCrashCached(): Boolean = mirror.cached

    /** Off-main read; falls back to the disk only while the mirror is cold. */
    fun restartOnCrash(ctx: Context): Boolean = mirror.get {
        prefs(ctx).getBoolean(KEY_RESTART_ON_CRASH, DEFAULT_RESTART_ON_CRASH)
    }

    fun setRestartOnCrash(ctx: Context, restart: Boolean) {
        mirror.set(restart)
        // apply(), not commit(): the mirror above is already up to date, so nobody has
        // to wait for the disk write.
        runCatching { prefs(ctx).edit { putBoolean(KEY_RESTART_ON_CRASH, restart) } }
    }
}

/** Start/stop entry points. HarnessService reads the same action strings. */
object HarnessControl {
    const val ACTION_START = "dev.mshq.harness.action.START"
    const val ACTION_STOP = "dev.mshq.harness.action.STOP"
    const val ACTION_RESTART = "dev.mshq.harness.action.RESTART"

    fun start(ctx: Context) = send(ctx, ACTION_START)
    fun stop(ctx: Context) = send(ctx, ACTION_STOP)
    fun restart(ctx: Context) = send(ctx, ACTION_RESTART)

    /** True when the app is exempt from Doze/battery optimisation. */
    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean = runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm != null && pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }.getOrDefault(false)

    /**
     * Asks the system for an exemption from Doze/battery optimisation.
     *
     * Called from the settings screen (Lead's file). Some ROMs do not have the direct
     * dialog; then the battery-optimisation list is opened instead, so the user can
     * whitelist the app manually. A missing activity is not an error: it only means
     * the ROM hides that screen.
     */
    fun requestIgnoreBatteryOptimizations(ctx: Context): Boolean {
        if (isIgnoringBatteryOptimizations(ctx)) return true
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val openedDirectly = runCatching { ctx.startActivity(direct) }.isSuccess
        if (openedDirectly) return true
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(fallback) }.isSuccess
    }

    fun restartOnCrash(ctx: Context): Boolean = ServicePrefs.restartOnCrash(ctx)

    fun setRestartOnCrash(ctx: Context, restart: Boolean) =
        ServicePrefs.setRestartOnCrash(ctx, restart)

    private fun send(ctx: Context, action: String) {
        val intent = Intent(ctx, HarnessService::class.java).setAction(action)
        try {
            if (action == ACTION_START || action == ACTION_RESTART) {
                ContextCompat.startForegroundService(ctx, intent)
            } else {
                ctx.startService(intent)
            }
        } catch (t: Throwable) {
            // Foreground service start restrictions on some OEM ROMs: fall back to a plain start.
            Log.w("HarnessControl", "startService($action) failed: ${t.message}")
            try {
                ctx.startService(intent)
            } catch (t2: Throwable) {
                HarnessBus.appendLog("cannot start service: ${t2.message}")
            }
        }
    }
}

class App : Application() {
    val settings = MutableStateFlow(AppSettings())

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannels()

        // No remote debugging, ever. The app ships as a debug build (that is the only
        // build this device can install), and WebView turns DevTools on automatically
        // for debuggable apps — which means anyone with the cable can read and drive
        // the chat through `adb forward` + CDP. That was a development backdoor, not a
        // feature: it is switched off explicitly here so a debug build behaves like a
        // release one.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.WEBVIEW_DEBUG)

        // Deliberately synchronous: the panel and the activities read [settings] right
        // after startup, so loading it on a background thread would only move the
        // moment the setting values become ready and flash the defaults meanwhile.
        // The service/receiver paths that must not block the main thread use their own
        // off-main reads (ServicePrefs.prime, BootReceiver's worker).
        settings.value = runCatching { SettingsStore.load(this) }.getOrElse {
            HarnessBus.appendLog("settings load failed: ${it.message}")
            AppSettings()
        }

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            HarnessBus.appendLog("FATAL ${thread.name}: ${error.javaClass.simpleName}: ${error.message}")
            error.stackTrace.take(6).forEach { HarnessBus.appendLog("  at $it") }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * Three channels, three very different volumes:
     *  - [CHANNEL_ID] (LOW): the ongoing foreground notification. Silent by design —
     *    it changes on every bootstrap step and must never buzz.
     *  - [CHANNEL_ERROR_ID] (DEFAULT): launch failures and restart attempts. This is
     *    the one that has to be visible: on LOW nothing shows on the lock screen.
     *  - [CHANNEL_AGENT_ID] (DEFAULT): "ответ готов", posted by [Notifications].
     *
     * Channel importance is immutable after creation, so the names/ids above must not
     * change: an edited channel does not raise its importance on existing installs.
     */
    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return

        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_harness_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.channel_harness_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            mgr.createNotificationChannel(channel)
        }

        if (mgr.getNotificationChannel(CHANNEL_ERROR_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ERROR_ID,
                getString(R.string.channel_error_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.channel_error_desc)
                setShowBadge(true)
            }
            mgr.createNotificationChannel(channel)
        }

        if (mgr.getNotificationChannel(CHANNEL_AGENT_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_AGENT_ID,
                getString(R.string.agent_finished),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.channel_agent_desc)
                setShowBadge(true)
                enableVibration(true)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    /** App-private directory, created on demand. */
    fun appDir(name: String): File = File(filesDir, name).also { it.mkdirs() }

    companion object {
        /** Ongoing foreground-service notification (silent, LOW). */
        const val CHANNEL_ID = "harness"

        /** Launch failures / restart attempts (audible, DEFAULT). */
        const val CHANNEL_ERROR_ID = "agent_error"

        /** "Ответ готов" (audible, DEFAULT). */
        const val CHANNEL_AGENT_ID = "agent_finished"

        /** Stable id of the foreground notification: the system tracks it. */
        const val NOTIFICATION_ID = 1001

        @Volatile
        lateinit var instance: App
            private set

        fun settingsOf(ctx: Context): AppSettings = runCatching { SettingsStore.load(ctx) }.getOrElse { AppSettings() }
    }
}