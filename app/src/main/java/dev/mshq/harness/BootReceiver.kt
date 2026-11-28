package dev.mshq.harness

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Boots the harness at startup when the user asked for it. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        // LOCKED_BOOT_COMPLETED is not subscribed in the manifest: settings live in
        // credential-encrypted storage, which is still locked at that point.
        if (action != Intent.ACTION_BOOT_COMPLETED) return

        // A receiver that reads SharedPreferences on the main thread burns its ~10 s
        // budget on a disk hit (and on the Keystore work behind the provider list).
        // Keep the receiver alive with goAsync() and decide on a worker thread; the
        // prefs file stays the source of truth for "start on boot".
        val pending = goAsync()
        val appContext = context.applicationContext
        val worker = Thread {
            try {
                val settings = runCatching { SettingsStore.load(appContext) }.getOrElse { AppSettings() }
                if (settings.startOnBoot) {
                    HarnessBus.appendLog("boot: startOnBoot enabled, launching harness")
                    HarnessControl.start(appContext)
                }
            } finally {
                pending.finish()
            }
        }
        try {
            worker.start()
        } catch (t: Throwable) {
            // No worker, no decision: still release the receiver.
            pending.finish()
            HarnessBus.appendLog("boot: no worker thread: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}