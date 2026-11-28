package dev.mshq.harness

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationManagerCompat
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Ответ готов" notification, posted from the WebView bridge when the agent stops
 * generating (the service cannot know: the turn lives in the page).
 *
 * Design notes, all of them from user-visible bugs:
 *  - one notification id per turn instead of a single reused slot: the second answer
 *    used to silently overwrite the first banner;
 *  - `setOnlyAlertOnce(false)`: every finished turn may buzz, a reused notification
 *    with `true` only ever buzzed once per app run;
 *  - grouped per session, so a long session collapses into one stack in the shade;
 *  - the icon is the dedicated status-bar silhouette, not a chat emoji, and the title
 *    is masked (a provider error or a pasted key can end up in it).
 *
 * The foreground "харнесс работает" notification is owned by HarnessService (it must
 * use [App.NOTIFICATION_ID] because the system tracks that one); its channel is
 * [App.CHANNEL_ID] (LOW, silent, indeterminate progress while the child streams).
 */
object Notifications {

    /** Set by MainActivity onResume/onPause; true means the answer is already on screen. */
    @Volatile
    var foreground: Boolean = false

    /** Group used when the page does not tell us which chat the turn belongs to. */
    private const val DEFAULT_GROUP = "agent_finished"

    /** First id above the foreground-service id, so the two can never collide. */
    private const val FIRST_TURN_ID = 0x4453

    private val turnIds = AtomicInteger(0)

    /**
     * @param sessionId optional chat/session id from the page: notifications of one
     *        session are grouped together and do not mix with another session's.
     */
    fun agentFinished(ctx: Context, title: String?, sessionId: String? = null) {
        // The user is looking at the chat: a banner would be noise.
        if (foreground) return

        val safeTitle = maskSecrets(title?.trim().orEmpty()).ifBlank { "DeepSeek Harness" }
        val group = sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { "agent_$it" } ?: DEFAULT_GROUP
        val id = nextTurnId()

        val content = Intent(ctx, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        val contentIntent = PendingIntent.getActivity(
            ctx,
            id,
            content,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(ctx, App.CHANNEL_AGENT_ID)
            .setSmallIcon(R.drawable.ic_stat_harness)
            .setContentTitle(safeTitle)
            .setContentText(ctx.getString(R.string.agent_finished))
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setGroup(group)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(contentIntent)
            .build()

        // POST_NOTIFICATIONS is a runtime grant from API 33; without it notify() throws
        // SecurityException, which runCatching would turn into a silent no-banner.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching { NotificationManagerCompat.from(ctx).notify(id, notification) }
    }

    /** Turn-unique id, above [App.NOTIFICATION_ID] and never reused. */
    private fun nextTurnId(): Int {
        val raw = FIRST_TURN_ID + turnIds.incrementAndGet()
        return if (raw > 0) raw else FIRST_TURN_ID + 1
    }
}