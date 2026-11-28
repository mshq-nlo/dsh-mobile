package dev.mshq.harness

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.annotation.SuppressLint
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process as OsProcess
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.mshq.harness.providers.ConfigWriter
import dev.mshq.harness.sandbox.Bootstrap
import dev.mshq.harness.sandbox.RootShell
import dev.mshq.harness.sandbox.Sandbox
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns the single harness process: bootstrap -> plan -> spawn -> ready line.
 *
 * The service is the only writer of [HarnessBus.state]; the UI and the WebView
 * bridge only read it. Every start/stop bumps [generation] so that coroutines
 * belonging to a previous run stop touching shared state (and stop pushing
 * notifications) the moment a new run begins.
 *
 * Threading rule: the main thread only dispatches commands and calls
 * `startForeground`. Process killing, `/proc` walking and all lifecycle work run
 * on [cleanupScope] / [scope].
 */
class HarnessService : Service() {

    @Volatile
    private var process: Process? = null

    @Volatile
    private var pid: Int = -1

    /** Coroutines of the run in flight (stdout drainer, watchers). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Teardown (kill tree, `/proc` walk). Separate scope on purpose:
     * [onDestroy] cancels [scope], but the kill must still complete after that.
     */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Monotonic run id; stale readers compare against it and bail out. */
    @Volatile
    private var generation: Int = 0

    /** Copy of [AppSettings.keepAwake] for the run in flight. */
    @Volatile
    private var keepAwakeEnabled: Boolean = false

    /** PARTIAL_WAKE_LOCK held only while the harness is [HarnessState.Running]. */
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Renews the wake lock and re-reads [AppSettings.keepAwake] while the harness runs,
     * so toggling the setting takes effect without a restart.
     */
    private var wakeLockJob: Job? = null

    /**
     * The stdout/stderr drainer. It is intentionally kept alive past the ready
     * line: closing the read end of the pipe would make every later `write()` in
     * node (proot's child) fail with EPIPE.
     */
    @Volatile
    private var readerJob: Job? = null

    /** Automatic restarts already attempted for the current failure episode. */
    @Volatile
    private var retryAttempt: Int = 0

    /** Pending backoff restart; cancelled by STOP/RESTART/onDestroy. */
    private var retryJob: Job? = null

    /** argv[0] of the launched command; used by the `/proc` pid fallback. */
    @Volatile
    private var expectedCommand: String? = null

    /** `<filesDir>/logs/harness.log`, bounded by rotation (see [RotatingLogFile]). */
    private val serviceLog by lazy {
        RotatingLogFile(File(File(filesDir, "logs"), "harness.log"))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // onStartCommand answers START_STICKY on the main thread, so the preference
        // mirror is primed here, on a background thread, instead of a disk read there.
        cleanupScope.launch { ServicePrefs.prime(this@HarnessService) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            HarnessControl.ACTION_STOP -> stopHarness()
            HarnessControl.ACTION_RESTART -> restartHarness()
            HarnessControl.ACTION_START -> startHarness()
            // A null intent means the system recreated the service after a kill
            // (START_STICKY). Whether that is wanted is a preference, and reading
            // SharedPreferences here would block the main thread: decide off it.
            null -> onSystemRestart()
            else -> startHarness()
        }
        // START_STICKY unless the user disabled crash restarts: after a low-memory kill,
        // an OEM cleaner or a process crash the harness must come back on its own --
        // requiring the user to open the app again is how a background agent dies.
        // The old condition (`startOnBoot`) tied stickiness to an unrelated toggle.
        // Answered from the in-memory mirror, never from the disk: while the mirror is
        // still cold it returns the same default the old synchronous read fell back to.
        return if (ServicePrefs.restartOnCrashCached()) Service.START_STICKY else Service.START_NOT_STICKY
    }

    /**
     * START_STICKY recreation after a system kill (null intent).
     *
     * The decision must not run on the main thread, and it must not trust a cold
     * mirror either: the preference is read on the background scope, so a disabled
     * auto-restart stops the service instead of launching a harness nobody asked for.
     */
    private fun onSystemRestart() {
        cleanupScope.launch {
            val wantsRestart = runCatching { ServicePrefs.restartOnCrash(this@HarnessService) }
                .getOrDefault(true)
            if (wantsRestart) startHarness() else teardown(stopService = true)
        }
    }

    // ------------------------------------------------------------------ start

    /**
     * @param fromRetry true when this call comes from the backoff restart: the retry
     *        budget must survive, a manual START/RESTART resets it.
     */
    private fun startHarness(fromRetry: Boolean = false) {
        if (!fromRetry) {
            // A user-initiated start is a fresh failure episode: full retry budget.
            retryAttempt = 0
            retryJob?.cancel()
            retryJob = null
        }
        if (process?.isAlive == true) {
            // Already running: just make sure we are foreground (a START may have
            // arrived through startForegroundService) and do not restart anything.
            runCatching {
                startForeground(
                    App.NOTIFICATION_ID,
                    notification(getString(R.string.service_notification_running), null),
                )
            }.onFailure {
                HarnessBus.appendLog("foreground refresh: ${it.javaClass.simpleName}: ${it.message}")
            }
            // keepAwake may have been toggled in Settings while the harness is running;
            // the loop re-reads it on its next tick, restarting it applies it right away.
            startWakeLockLoop()
            return
        }

        // 5 s deadline: this is the first thing startHarness does. No settings load,
        // no bootstrap, no process spawn, no blocking IO happens before it.
        // A denial (e.g. Android 15+ BOOT_COMPLETED + dataSync) aborts the launch
        // with state Stopped instead of crashing.
        if (!enterForeground(getString(R.string.service_notification_preparing), null)) return

        scope.launch {
            val gen = ++generation
            try {
                val settings = SettingsStore.load(this@HarnessService)
                keepAwakeEnabled = settings.keepAwake
                // The guest runs as root and can leave `files/` owned by root; the app
                // then cannot enter its own data dir and the launch dies with EACCES
                // before `su` runs. Repair on every start, not only when installing:
                // with an installed image [Bootstrap.ensure] is skipped.
                runCatching { Bootstrap.repair(this@HarnessService) }
                    .onFailure { HarnessBus.appendLog("repair dirs: ${it.message}") }
                var spec = Bootstrap.spec(this@HarnessService)
                if (!Bootstrap.isReady(this@HarnessService)) {
                    HarnessBus.post(HarnessState.Bootstrapping("bootstrap", 0f))
                    spec = Bootstrap.ensure(this@HarnessService) { step, p ->
                        if (gen == generation) {
                            HarnessBus.post(HarnessState.Bootstrapping(step, p))
                            updateNotification(
                                getString(R.string.service_notification_bootstrap_step, step),
                                null,
                                p,
                            )
                        }
                    }
                }
                if (gen != generation) return@launch

                runCatching { ConfigWriter.seed(this@HarnessService, settings, spec.homeDir) }
                    .onSuccess { report -> if (!report.ok) HarnessBus.appendLog("config seed: ${report.text()}") }
                    .onFailure { HarnessBus.appendLog("config seed: ${it.message}") }

                // OpenCode Zen shim was removed on purpose (free tier answers 429 without a session); nothing starts it any more.

                val plan = Sandbox.plan(this@HarnessService, settings, spec)
                plan.warnings.forEach { HarnessBus.appendLog("plan: $it") }
                plan.blockingReason?.let { reason ->
                    // No launcher can work on this device (e.g. proot cannot execve a
                    // guest binary and root is off): say it plainly instead of letting a
                    // doomed child fail with a cryptic exit code.
                    HarnessBus.appendLog("plan: launch blocked: $reason")
                    reportFailure(reason)
                    return@launch
                }
                HarnessBus.appendLog(
                    "visible: ${plan.visibleRoots.joinToString()} " +
                        "hidden: ${plan.hiddenRoots.joinToString()}",
                )

                val argv = Sandbox.argv(plan, spec)
                val env = Sandbox.env(plan, spec)
                killOrphans(argv)
                // A bind is the only honest "the port is free" proof: `plan` already
                // warned before the orphan kill, so re-check here and do not spawn a
                // child that is guaranteed to die with EADDRINUSE.
                Sandbox.portWarning(spec)?.let { busy ->
                    HarnessBus.appendLog("plan: launch blocked: $busy")
                    reportFailure(busy)
                    return@launch
                }
                HarnessBus.appendLog("exec: ${argv.joinToString(" ")}")

                val pb = ProcessBuilder(argv)
                pb.redirectErrorStream(true)
                pb.environment().putAll(env)
                // Deliberately no `pb.directory(...)`: the guest runs as root and can
                // leave $HOME owned by root, and a child whose working directory it
                // cannot enter dies with `IOException ... error=13` before `su` even
                // runs (that is exactly how the app locked itself out once). The launch
                // script sets its own cwd (`cd $ROOT/work`, `proot -w /work`), so
                // inheriting the app's cwd is both safe and sufficient.

                expectedCommand = argv.firstOrNull()
                val p = pb.start()
                process = p
                pid = pidOf(p)
                if (gen != generation) {
                    // A newer run may already own `process`/`readerJob`: touch only p.
                    runCatching { killTree(p) }
                    runCatching { p.inputStream.close() }
                    return@launch
                }

                HarnessBus.post(HarnessState.Starting(pid))
                updateNotification(getString(R.string.service_notification_starting), null)

                val ready = awaitReadyUrl(p, gen)
                if (gen != generation) return@launch

                val current = process
                if (current == null || !current.isAlive) {
                    val code = runCatching { current?.exitValue() }.getOrNull()
                    abortChild(current, gen)
                    reportFailure(getString(R.string.service_failure_exit_code, code?.toString() ?: "null"))
                    return@launch
                }

                if (ready != null) {
                    // A healthy run resets the backoff budget: a later crash gets the
                    // full 1/4/15 s ladder again instead of the leftover zeros.
                    retryAttempt = 0
                    HarnessBus.post(HarnessState.Running(ready, pid))
                    startWakeLockLoop()
                    updateNotification(getString(R.string.service_notification_running), ready)
                    watchChildExit(p, gen)
                } else {
                    // No ready line within 180 s: the child is wedged. Kill it so it
                    // cannot keep holding the port, but keep the service (and the
                    // error notification) alive for the user.
                    abortChild(p, gen)
                    reportFailure(
                        getString(R.string.service_failure_ready_timeout, READY_TIMEOUT_MS / 1000),
                    )
                }
            } catch (t: Throwable) {
                if (gen != generation) return@launch
                abortChild(process, gen)
                HarnessBus.appendLog("start failed: ${t.javaClass.simpleName}: ${t.message}")
                reportFailure(describeLaunchFailure(t))
            }
        }
    }

    /**
     * Turns the two launcher failures that are not the user's fault into text they
     * can act on. Everything else keeps the raw message on purpose: it is the only
     * hint when the guest itself is broken.
     */
    private fun describeLaunchFailure(t: Throwable): String {
        val raw = t.message ?: t.javaClass.simpleName
        val looksLikeNoExec = raw.contains("error=13") || raw.contains("Permission denied")
        if (!looksLikeNoExec) return raw
        // The one case seen in the field: the guest (root) leaves $HOME or an ancestor
        // owned by root with mode 0700, so the app cannot enter its own data dir and
        // `su` is never executed. [Bootstrap.ensure] now repairs that on every start,
        // so this message fires only if the repair itself could not run (no root).
        return if (RootShell.suBinary() == null) {
            getString(R.string.service_failure_no_root)
        } else {
            getString(R.string.service_failure_su_broken)
        }
    }

    /**
     * Publishes [HarnessState.Failed] and schedules an automatic restart with the
     * 1 s / 4 s / 15 s backoff from [ServicePolicy].
     *
     * Nothing is silent: the error lands on the audible [App.CHANNEL_ERROR_ID]
     * channel (the ongoing-notification channel is LOW, so an error there was
     * invisible on the lock screen) and every attempt is in the journal.
     *
     * When the budget is spent, the service stops itself. It does not keep a
     * foreground notification alive for a harness that cannot run: the UI still
     * shows the Failed state and its "Запустить" button works, and a later
     * `startForegroundService` recreates the service. With
     * [ServicePrefs.restartOnCrash] switched off, the first failure stops it.
     */
    private fun reportFailure(message: String) {
        // A failed launch may mean a launcher probe is stale (root granted between two
        // launches, proot re-installed): let the next attempt probe again.
        runCatching { Sandbox.invalidateProotProbe() }
        HarnessBus.post(HarnessState.Failed(message, HarnessBus.tail(40).joinToString("\n")))
        stopWakeLock()

        val wantsRestart = runCatching { ServicePrefs.restartOnCrash(this) }.getOrDefault(true)
        val attempt = retryAttempt + 1
        if (!wantsRestart || !ServicePolicy.hasRetriesLeft(retryAttempt)) {
            HarnessBus.appendLog(
                if (wantsRestart) {
                    getString(
                        R.string.service_log_retries_exhausted,
                        retryAttempt,
                        ServicePolicy.MAX_RETRIES,
                    )
                } else {
                    getString(R.string.service_log_restart_disabled)
                },
            )
            retryAttempt = 0
            updateNotification(
                getString(R.string.service_notification_error, message),
                null,
                channelId = App.CHANNEL_ERROR_ID,
                alert = true,
            )
            // The service has nothing left to do: drop foreground and stop, so the
            // FGS notification does not outlive the process it describes.
            stopForegroundCompat()
            stopSelf()
            return
        }

        retryAttempt = attempt
        val delayMs = ServicePolicy.retryDelayMs(attempt)
        HarnessBus.appendLog(
            getString(
                R.string.service_log_retry_wait,
                attempt,
                ServicePolicy.MAX_RETRIES,
                delayMs / 1000,
                message,
            ),
        )
        updateNotification(
            getString(
                R.string.service_notification_retry,
                message,
                attempt,
                ServicePolicy.MAX_RETRIES,
                delayMs / 1000,
            ),
            null,
            channelId = App.CHANNEL_ERROR_ID,
            alert = true,
        )

        val gen = generation
        retryJob?.cancel()
        retryJob = cleanupScope.launch {
            delay(delayMs)
            if (gen != generation) return@launch
            HarnessBus.appendLog(getString(R.string.service_log_retry_now, attempt))
            startHarness(fromRetry = true)
        }
    }

    /** Stops the reader of [gen] and detaches the child of this run. */
    private fun abortChild(p: Process?, gen: Int) {
        if (p == null) return
        // Only reset the shared fields when this child is still the current one:
        // a stale start coroutine must not clobber a newer run.
        val owned = process === p
        if (owned) {
            process = null
            pid = -1
        }
        // expectedCommand must still be set here: killTree's /proc fallback needs it.
        runCatching { killTree(p) }
        if (owned) {
            expectedCommand = null
            stopReading(p, gen)
        } else {
            runCatching { p.inputStream.close() }
        }
    }

    /** Turns the exit of an otherwise healthy child into a visible Failed state. */
    private fun watchChildExit(p: Process, gen: Int) {
        scope.launch(Dispatchers.IO) {
            runCatching { p.waitFor() }
            if (gen != generation) return@launch
            val code = runCatching { p.exitValue() }.getOrNull()
            process = null
            pid = -1
            expectedCommand = null
            stopReading(p, gen)
            reportFailure(getString(R.string.service_failure_exit_code, code?.toString() ?: "null"))
        }
    }

    // ------------------------------------------------------------------- stop

    private fun stopHarness() {
        // STOP arrives on the main thread: the /proc walk and the signals stay off it.
        cleanupScope.launch { teardown(stopService = true) }
    }

    /**
     * RESTART must not reuse [stopHarness]: `stopSelf()` would tear the service
     * down while the new coroutine is starting, so the restart would silently end
     * up as a stop. Foreground first (5 s deadline), then tear down and start
     * again strictly in that order, off the main thread.
     */
    private fun restartHarness() {
        if (!enterForeground(getString(R.string.service_notification_restarting), null)) return
        cleanupScope.launch {
            teardown(stopService = false)
            startHarness()
        }
    }

    /**
     * Kills the child tree, releases the wake lock and resets the run state.
     * Runs on [cleanupScope] (never on the main thread).
     *
     * @param stopService true for STOP (drop foreground + stopSelf),
     *        false for RESTART (stay foreground and reuse this instance).
     */
    private fun teardown(stopService: Boolean) {
        generation++
        keepAwakeEnabled = false
        releaseWakeLock()
        val child = process
        process = null
        pid = -1
        child?.let { p ->
            runCatching { killTree(p) }
            stopReading(p, generation)
        }
        expectedCommand = null
        HarnessBus.post(HarnessState.Stopped)
        if (stopService) {
            stopForegroundCompat()
            stopSelf()
        }
    }

    override fun onDestroy() {
        generation++
        keepAwakeEnabled = false
        expectedCommand = null
        releaseWakeLock()
        scope.cancel()
        val child = process
        process = null
        pid = -1
        // off the main thread; cleanupScope deliberately survives scope.cancel()
        cleanupScope.launch {
            child?.let { p ->
                runCatching { killTree(p) }
                // Teardown: cancel the drainer regardless of generation.
                stopReading(p, gen = generation)
            }
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------- wake lock

    /**
     * Keeps the wake lock in sync with [AppSettings.keepAwake] while a run is alive.
     *
     * The lock is renewed on every tick instead of being held forever: a process killed
     * between acquire and release cannot pin the phone awake, because the timeout runs
     * out by itself. The same tick re-reads the setting, so toggling "keep awake" in
     * Settings takes effect without restarting the harness.
     */
    private fun startWakeLockLoop() {
        wakeLockJob?.cancel()
        wakeLockJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val keep = runCatching { SettingsStore.load(this@HarnessService).keepAwake }
                    .getOrDefault(false)
                keepAwakeEnabled = keep
                if (keep) acquireWakeLock() else releaseWakeLock()
                delay(WAKE_LOCK_TICK_MS)
            }
        }
    }

    /** Stops the renewal loop and drops the lock; safe to call twice. */
    private fun stopWakeLock() {
        wakeLockJob?.cancel()
        wakeLockJob = null
        keepAwakeEnabled = false
        releaseWakeLock()
    }

    /** Held only while the harness is Running and the user asked for keepAwake. */
    @Synchronized
    private fun acquireWakeLock() {
        if (!keepAwakeEnabled) return
        runCatching {
            var lock = wakeLock
            if (lock == null) {
                val pm = getSystemService(PowerManager::class.java)
                if (pm != null) {
                    lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    lock.setReferenceCounted(false)
                    wakeLock = lock
                }
            }
            if (lock != null) {
                if (lock.isHeld) lock.release()
                lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.onFailure { HarnessBus.appendLog("wakelock acquire: ${it.javaClass.simpleName}: ${it.message}") }
    }

    @Synchronized
    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { lock ->
                if (lock.isHeld) {
                    lock.release()
                    HarnessBus.appendLog("wakelock: released")
                }
            }
            wakeLock = null
        }.onFailure { HarnessBus.appendLog("wakelock release: ${it.javaClass.simpleName}: ${it.message}") }
    }

    // ---------------------------------------------------- foreground service

    /**
     * Calls [startForeground] and converts a denial into a clean, logged stop.
     *
     * Android 14+ throws `ForegroundServiceStartNotAllowedException` when an app
     * without a background-start exemption tries to go foreground; Android 15+
     * additionally forbids the `dataSync` type for services started from
     * `BOOT_COMPLETED`. Either way we must not crash: log, publish
     * [HarnessState.Stopped] (so the UI offers a manual start and
     * MainActivity.autoStartIfStopped() retries on the next app open) and stop
     * the service *before* the 5 s deadline, otherwise the system kills the
     * process with `RemoteServiceException`.
     *
     * @return true when the service is now foreground and the launch may continue.
     */
    private fun enterForeground(text: String, url: String?): Boolean =
        try {
            startForeground(App.NOTIFICATION_ID, notification(text, url))
            true
        } catch (t: Throwable) {
            onForegroundDenied(t)
            false
        }

    private fun onForegroundDenied(t: Throwable) {
        HarnessBus.appendLog(
            "foreground denied (API ${Build.VERSION.SDK_INT}): " +
                "${t.javaClass.simpleName}: ${t.message}",
        )
        HarnessBus.appendLog(getString(R.string.service_log_foreground_denied_hint))
        // Manual start from MainActivity is the recovery path; leave a clean state.
        HarnessBus.post(HarnessState.Stopped)
        stopForegroundCompat()
        // Also cancels the startForegroundService() 5 s deadline (RemoteServiceException).
        stopSelf()
    }

    // ------------------------------------------------------- stdout drainer

    /**
     * Starts the coroutine that owns the child's stdout/stderr.
     *
     * The stream is deliberately NOT wrapped in `use {}` and is never closed while
     * the harness runs: closing the read end makes node's next stdout write fail
     * with EPIPE (lost logs, hung or crashed CLI). The reader lives until EOF —
     * i.e. until the whole process tree is gone — and is only cancelled by
     * [stopReading] after [killTree] has destroyed the tree. [ready] carries the
     * first ready URL to [awaitReadyUrl].
     */
    private fun startReader(p: Process, ready: CompletableDeferred<String?>, gen: Int) {
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                val reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
                while (true) {
                    val line = reader.readLine() ?: break
                    HarnessBus.appendLog("ds[h] $line")
                    if (!ready.isCompleted) {
                        val found = readyUrlIn(line)
                        if (found != null && gen == generation) ready.complete(found)
                    }
                }
            } catch (_: Throwable) {
                // EOF, killed process or a closed pipe: the run is over.
            } finally {
                ready.complete(null)
            }
        }
    }

    /** Cancels the drainer and closes the (now dead) child's stdout in teardown. */
    private fun stopReading(p: Process?, gen: Int) {
        // A STOP followed by a START spawns a new drainer; the teardown of the old run
        // must not cancel the new job, otherwise node blocks on a full stdout pipe.
        if (gen == generation) {
            readerJob?.cancel()
            readerJob = null
        }
        // Closing after the tree is dead is safe and unblocks a reader still stuck in
        // readLine() because some grandchild kept a copy of the pipe's write end.
        runCatching { p?.inputStream?.close() }
    }

    /**
     * Waits for the ready URL on a [CompletableDeferred] fed by [startReader].
     *
     * Returns `null` on timeout or when the process dies first. The reader is NOT
     * cancelled here — it keeps draining stdout so the child never sees EPIPE;
     * teardown stops it.
     */
    private suspend fun awaitReadyUrl(p: Process, gen: Int): String? {
        val ready = CompletableDeferred<String?>()
        startReader(p, ready, gen)

        val watcher = scope.launch(Dispatchers.IO) {
            try {
                while (gen == generation && ready.isActive) {
                    if (!p.isAlive) {
                        ready.complete(null)
                        break
                    }
                    delay(WATCHDOG_STEP_MS)
                }
            } catch (_: Throwable) {
                ready.complete(null)
            }
        }

        val url = withTimeoutOrNull(READY_TIMEOUT_MS) { ready.await() }
        watcher.cancel()
        return url
    }

    /** First match wins: the explicit `dsh web:` line, then a plausible URL. */
    private fun readyUrlIn(line: String): String? {
        READY_URL.find(line)?.let { return it.groupValues[1] }
        val loose = FALLBACK_URL.find(line) ?: return null
        val lower = line.lowercase()
        return if (lower.contains("listen") || lower.contains("ready") || lower.contains("dsh web")) {
            loose.value
        } else {
            null
        }
    }

    // ------------------------------------------------------------------- pid

    /**
     * pid of the spawned child.
     *
     * `java.lang.Process.pid()` is NOT part of the Android API: the android.jar of
     * compileSdk 36 (and the API 37 preview) declares only `waitFor/exitValue/
     * destroy/destroyForcibly/isAlive` — the Java 9 `pid()` method is absent, so it
     * cannot be called directly at all. The runtime implementation offers no
     * stable accessor, hence this chain:
     *
     *  1. a runtime `pid()` method, if the ROM's Process implementation has one
     *     (reflection, so no compile-time dependency);
     *  2. the AOSP `ProcessManager$ProcessImpl.pid`/`mPid` field (reflection);
     *  3. `/proc`: our own direct child whose `cmdline[0]` matches the argv[0] we
     *     launched — works even when hidden-API reflection is blocked.
     *
     * If everything fails the tree will not be walkable: we say so explicitly
     * instead of silently leaving proot/node/MCP orphans behind.
     */
    private fun pidOf(p: Process): Int {
        reflectedPidMethod(p)?.let { return it }
        reflectedPidField(p)?.let { return it }
        childPidFromProc()?.let { return it }
        HarnessBus.appendLog(getString(R.string.service_log_pid_unknown))
        return -1
    }

    /** (1) `pid()` via reflection, in case the ROM implements the Java 9 API. */
    private fun reflectedPidMethod(p: Process): Int? {
        val value = runCatching {
            p.javaClass.getMethod("pid").apply { isAccessible = true }.invoke(p)
        }.getOrNull()
        return when (value) {
            is Int -> value.takeIf { it > 0 }
            is Long -> if (value > 0) value.toInt() else null
            else -> null
        }
    }

    /** (2) AOSP keeps the pid in a private field of the Process implementation. */
    private fun reflectedPidField(p: Process): Int? {
        var type: Class<*>? = p.javaClass
        while (type != null) {
            val cls = type
            for (name in PID_FIELDS) {
                val value = runCatching {
                    val field = cls.getDeclaredField(name)
                    field.isAccessible = true
                    field.get(p) as? Int
                }.getOrNull()
                if (value != null && value > 0) return value
            }
            type = cls.superclass
        }
        return null
    }

    /**
     * (3) `/proc` fallback: the direct child of this process whose cmdline starts
     * with the command we launched. If several candidates match (or the command is
     * unknown) the newest pid wins, which is the one we just spawned.
     */
    private fun childPidFromProc(): Int? {
        val self = OsProcess.myPid()
        val expected = expectedCommand
        val candidates = ArrayList<Int>(4)
        val entries = File("/proc").listFiles() ?: return null
        for (entry in entries) {
            val candidate = entry.name.toIntOrNull() ?: continue
            if (candidate == self || candidate <= 1) continue
            if (runCatching { parentPidOf(candidate) }.getOrDefault(-1) != self) continue
            candidates.add(candidate)
        }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        if (expected != null) {
            for (candidate in candidates) {
                if (cmdlineMatches(candidate, expected)) return candidate
            }
        }
        return candidates.maxOrNull()
    }

    private fun cmdlineMatches(candidate: Int, expected: String): Boolean {
        val raw = runCatching { File("/proc/$candidate/cmdline").readText() }.getOrDefault("")
        val first = raw.split('\u0000').firstOrNull { it.isNotBlank() } ?: return false
        return first == expected || first.endsWith(expected) || expected.endsWith(first)
    }

    // --------------------------------------------------------- orphan cleanup

    /**
     * Kills a harness that survived an `am force-stop` (or a crash) of the app.
     *
     * `force-stop` kills this process, but not the child spawned through `su`:
     * node keeps running as uid 0, gets reparented to init and keeps listening on
     * 7801. The next launch then dies with `EADDRINUSE` and the user sees
     * "харнесс завершился (код 1)" until the device is rebooted. So before spawning
     * a new child we look for the old listener (same entry script, same port),
     * kill its tree and wait for the pid to disappear.
     *
     * Runs on `Dispatchers.IO`. Never touches our own pid or the pid we are about to
     * replace (dead or not).
     */
    private suspend fun killOrphans(argv: List<String>) {
        val port = argv.indexOf("--port").let { at -> if (at >= 0) argv.getOrNull(at + 1) else null }
        val su = RootShell.suBinary()
        val self = OsProcess.myPid()
        val current = pid
        val targets = LinkedHashSet<Int>(4)

        // (1) /proc of this uid: finds proot leftovers (they run as our uid).
        for (candidate in procPids()) {
            if (candidate == self || candidate == current) continue
            if (isOrphanHarness(cmdlineOf(candidate), port)) targets.add(candidate)
        }
        // (2) with root, `ps` sees the uid-0 tree. This is mandatory on Android:
        // hidepid makes /proc/<pid> of another uid invisible to the app, so both
        // the scan and every later liveness check must go through `su`.
        if (su != null) targets.addAll(scanPsOrphans(su, self, current, port))
        if (targets.isEmpty()) return

        logFile(getString(R.string.service_log_orphan_found, targets.joinToString()))
        for (target in targets) {
            for (victim in descendantsLeafFirst(target)) {
                if (victim > 1 && victim != self) runCatching { OsProcess.sendSignal(victim, KILL_SIGNAL) }
            }
            runCatching { OsProcess.sendSignal(target, KILL_SIGNAL) }
        }
        // uid 0 ignores our signal; do not wait for `isAlive` to tell us that -
        // /proc/<pid> of a root process is invisible here and would lie "dead".
        var escalations = 0
        if (su != null) {
            runCatching { RootShell.exec(this, "kill -9 ${targets.joinToString(" ")}", ORPHAN_KILL_TIMEOUT_MS) }
            escalations++
        }

        var left: List<Int> = emptyList()
        var waited = 0L
        while (true) {
            left = if (su != null) scanPsOrphans(su, self, current, port) else targets.filter { isAlive(it) }
            if (left.isEmpty() || waited >= ORPHAN_WAIT_MS) break
            if (su != null && escalations < ORPHAN_MAX_ESCALATIONS) {
                runCatching { RootShell.exec(this, "kill -9 ${left.joinToString(" ")}", ORPHAN_KILL_TIMEOUT_MS) }
                escalations++
            }
            delay(ORPHAN_POLL_MS)
            waited += ORPHAN_POLL_MS
        }

        if (left.isEmpty()) {
            logFile(getString(R.string.service_log_orphan_stopped))
        } else {
            logFile(getString(R.string.service_log_orphan_failed, left.joinToString(), port ?: "?"))
        }
    }

    /** Orphans visible in `ps -A` (root view; the only reliable one on Android). */
    private fun scanPsOrphans(su: String, self: Int, current: Int, port: String?): List<Int> {
        val ps = runCatching { RootShell.exec(this, "ps -A -o PID,ARGS", ORPHAN_PS_TIMEOUT_MS) }
            .getOrNull() ?: return emptyList()
        val text = ps.stdout + "\n" + ps.stderr
        val out = ArrayList<Int>(2)
        for (line in text.lineSequence()) {
            val candidate = line.trim().substringBefore(' ').toIntOrNull() ?: continue
            if (candidate <= 1 || candidate == self || candidate == current) continue
            if (isOrphanHarness(line, port)) out.add(candidate)
        }
        return out
    }

    /** Pids present in `/proc` right now (this uid can always see its own). */
    private fun procPids(): List<Int> {
        val entries = File("/proc").listFiles() ?: return emptyList()
        val out = ArrayList<Int>(entries.size)
        for (entry in entries) {
            val candidate = entry.name.toIntOrNull() ?: continue
            if (candidate > 1) out.add(candidate)
        }
        return out
    }

    private fun cmdlineOf(pid: Int): String =
        runCatching { File("/proc/$pid/cmdline").readText().replace('\u0000', ' ') }.getOrDefault("")

    /**
     * True when this cmdline is the harness of this app: the production entry
     * path (`@deepseek-ai/dsh/lib/bin.js`), optionally restricted to our port.
     */
    private fun isOrphanHarness(cmdline: String, port: String?): Boolean {
        if (cmdline.isEmpty() || !cmdline.contains(HARNESS_ENTRY_MARKER)) return false
        if (port == null) return true
        return cmdline.contains("--port $port ") || cmdline.endsWith("--port $port")
    }

    private fun isAlive(candidate: Int): Boolean = File("/proc/$candidate").exists()

    /**
     * Appends [line] to `<filesDir>/logs/harness.log` as well as to [HarnessBus].
     *
     * logcat is a ring buffer that is gone after a crash or a reboot, and the
     * orphan kill is exactly the event one wants to read the morning after. The
     * file is best effort: a read-only or full data partition must not break the
     * launch. [serviceLog] keeps it bounded (rotation by size and day).
     */
    private fun logFile(line: String) {
        HarnessBus.appendLog(line)
        runCatching {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            serviceLog.append("$stamp $line\n")
        }
    }

    // ------------------------------------------------------------ kill tree

    private fun killTree(p: Process) {
        runCatching {
            val rootPid = pidOf(p)
            if (rootPid > 1) {
                val victims = descendantsLeafFirst(rootPid)
                val self = OsProcess.myPid()
                for (victim in victims) {
                    if (victim <= 1 || victim == self || victim == rootPid) continue
                    runCatching { OsProcess.sendSignal(victim, KILL_SIGNAL) }
                }
            }
        }
        runCatching { p.destroyForcibly() }
    }

    /** Descendants of [root], children before their parents (root excluded). */
    private fun descendantsLeafFirst(root: Int): List<Int> {
        val children = HashMap<Int, MutableList<Int>>()
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return emptyList()
        for (entry in entries) {
            val child = entry.name.toIntOrNull() ?: continue
            val parent = runCatching { parentPidOf(child) }.getOrDefault(-1)
            if (parent > 0) children.getOrPut(parent) { ArrayList(2) }.add(child)
        }

        val order = ArrayList<Int>(16)
        val seen = HashSet<Int>(16)
        val queue = ArrayDeque<Int>()
        queue.addLast(root)
        seen.add(root)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            order.add(cur)
            val kids = children[cur] ?: continue
            for (kid in kids) {
                if (seen.add(kid)) queue.addLast(kid)
            }
        }
        if (order.size <= 1) return emptyList()
        return order.subList(1, order.size).asReversed().toList()
    }

    /** ppid of [pid] from `/proc/<pid>/stat` (field 4, after the comm field). */
    private fun parentPidOf(pid: Int): Int {
        val stat = File("/proc/$pid/stat").readText()
        // field 2 (comm) is parenthesised and may contain spaces or ')' itself,
        // so the safe split point is the last ')'.
        val close = stat.lastIndexOf(')')
        if (close < 0) return -1
        val fields = stat.substring(close + 1).trim().split(WHITESPACE)
        // fields[0] = state (field 3), fields[1] = ppid (field 4)
        return fields.getOrNull(1)?.toIntOrNull() ?: -1
    }

    // ------------------------------------------------------- notifications

    private fun notification(
        text: String,
        url: String?,
        progress: Float? = null,
        channelId: String = App.CHANNEL_ID,
        alert: Boolean = false,
    ): Notification {
        val open = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, HarnessService::class.java).setAction(HarnessControl.ACTION_STOP)
        val stop = PendingIntent.getService(
            this,
            REQ_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_stat_harness)
            .setContentTitle("Harness")
            .setContentText(text)
            .setOngoing(true)
            // A launch failure is worth a sound; the steady "работает" text is not.
            .setOnlyAlertOnce(!alert)
            .setSilent(!alert)
            .setShowWhen(false)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notification_action_stop), stop)

        // The ready line carries a live token in the fragment (`#token=...`); the lock
        // screen and the notification shade must not show it, so only the bare origin is
        // visible. The full URL still goes into the content intent above.
        if (url != null) builder.setSubText(maskUrl(url))
        if (progress != null) {
            builder.setProgress(100, (progress * 100f).toInt().coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun updateNotification(text: String, url: String?) = updateNotification(text, url, null)

    // canPostNotifications() is the permission check; lint cannot see through the helper,
    // hence the explicit suppression instead of a bogus inline checkPermission call.
    @SuppressLint("MissingPermission")
    private fun updateNotification(
        text: String,
        url: String?,
        progress: Float? = null,
        channelId: String = App.CHANNEL_ID,
        alert: Boolean = false,
    ) {
        if (!canPostNotifications()) return
        runCatching {
            NotificationManagerCompat.from(this).notify(
                App.NOTIFICATION_ID,
                notification(text, url, progress, channelId, alert),
            )
        }
    }

    /**
     * POST_NOTIFICATIONS is a runtime grant from API 33. Without it `notify` throws a
     * SecurityException: [runCatching] would swallow it and the "харнесс работает"
     * notification would silently never appear while the FGS stayed alive.
     */
    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } else {
                stopForeground(true)
            }
        }
    }

    // ------------------------------------------------------------ companion

    companion object {
        private const val REQ_OPEN = 100
        private const val REQ_STOP = 101
        private const val KILL_SIGNAL = 9
        private const val READY_TIMEOUT_MS = 180_000L
        private const val WATCHDOG_STEP_MS = 250L
        private const val WAKE_LOCK_TAG = "harness:dsh"

        /** How often the wake-lock loop re-reads the setting and renews the lock. */
        private const val WAKE_LOCK_TICK_MS = 60_000L

        /** The lock itself expires; the loop is what keeps it alive. */
        private const val WAKE_LOCK_TIMEOUT_MS = 5 * 60_000L

        /** Production entry of the bundled CLI (`node_modules/@deepseek-ai/dsh/lib/bin.js`). */
        private const val HARNESS_ENTRY_MARKER = "dsh/lib/bin.js"

        /** How long to wait for an orphaned harness to disappear before spawning a new one. */
        private const val ORPHAN_WAIT_MS = 3_000L
        private const val ORPHAN_POLL_MS = 150L
        private const val ORPHAN_MAX_ESCALATIONS = 3
        private const val ORPHAN_PS_TIMEOUT_MS = 5_000L
        private const val ORPHAN_KILL_TIMEOUT_MS = 5_000L

        private val PID_FIELDS = listOf("pid", "mPid")
        private val WHITESPACE = Regex("""\s+""")

        /**
     * Notification-safe form of a ready URL: scheme://host:port, without the query or
     * the fragment that carries the harness token.
     */
    private fun maskUrl(url: String): String {
        val cut = url.indexOfAny(charArrayOf('#', '?'))
        return if (cut < 0) url else url.substring(0, cut)
    }

    /** `dsh web: http://127.0.0.1:7801/#token=...` — keep the whole tokenized URL. */
        private val READY_URL = Regex("""dsh web:\s*(https?://\S+)""")

        /** Fallback: a loopback URL, but only on a line that looks like a listen/ready banner. */
        private val FALLBACK_URL = Regex("""https?://(?:127\.0\.0\.1|localhost):(\d+)""")

        fun start(ctx: Context) = send(ctx, HarnessControl.ACTION_START)

        fun stop(ctx: Context) = send(ctx, HarnessControl.ACTION_STOP)

        fun restart(ctx: Context) = send(ctx, HarnessControl.ACTION_RESTART)

        private fun send(ctx: Context, action: String) {
            val intent = Intent(ctx, HarnessService::class.java).setAction(action)
            val wantsForeground =
                action == HarnessControl.ACTION_START || action == HarnessControl.ACTION_RESTART

            val failure = runCatching {
                if (wantsForeground) {
                    ContextCompat.startForegroundService(ctx, intent)
                } else {
                    ctx.startService(intent)
                }
            }.exceptionOrNull()

            if (failure == null) return

            HarnessBus.appendLog(
                "startService($action) failed: ${failure.javaClass.simpleName}: ${failure.message}",
            )
            // ROMs that forbid the FGS entry point still accept a plain start; the
            // service itself reports the real outcome from startForeground().
            val fallback = runCatching { ctx.startService(intent) }.exceptionOrNull()
            if (fallback != null) {
                HarnessBus.appendLog(
                    "cannot start service: ${fallback.javaClass.simpleName}: ${fallback.message}",
                )
                // No service instance will run: leave a state the UI can act on
                // (MainActivity.autoStartIfStopped() retries on the next open).
                if (HarnessBus.state.value !is HarnessState.Running) {
                    HarnessBus.post(HarnessState.Stopped)
                }
            }
        }
    }
}