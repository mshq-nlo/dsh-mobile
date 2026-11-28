package dev.mshq.harness.web

import org.json.JSONObject
import org.json.JSONTokener

/**
 * The wire format of the page <-> app channel, in one place.
 *
 * Transport is a `WebMessagePort` pair (`WebView.createWebMessageChannel` +
 * `WebView.postWebMessage`, opened by [WebShellView]) or, where `androidx.webkit` is
 * available, `WebViewCompat.addWebMessageListener`; both carry the same JSON, so this
 * parser stays the single definition of it.
 *
 * Shapes:
 *  - page -> app call:  `{"type":"dsh-harness-call","id":7,"method":"scopeState","arg":null,"token":"…"}`
 *  - page -> app ready: `{"type":"dsh-harness-ready"}` (the port was received)
 *  - app -> page reply: `{"type":"dsh-harness-reply","id":7,"payload":"{…}"}`
 *  - app -> page event: `{"type":"dsh-harness-event","method":"onPathPicked","payload":{…}}`
 *
 * Pure Kotlin: the parser and the method allow-list are unit tested on the JVM, and
 * no Android class is loaded to validate a message.
 */
internal object BridgeProtocol {

    const val CALL = "dsh-harness-call"
    const val READY = "dsh-harness-ready"
    const val REPLY = "dsh-harness-reply"
    const val EVENT = "dsh-harness-event"

    /**
     * Every method the page may reach. The native dispatcher refuses anything else
     * before touching app state, so a new bridge method cannot be called by accident
     * just because it exists on [NativeBridge].
     */
    val METHODS: Set<String> = setOf(
        "runtimeState",
        "startHarness",
        "stopHarness",
        "restartHarness",
        "scopeState",
        "setScope",
        "logTail",
        "agentFinished",
        "pickPath",
    )

    /** One decoded page message. */
    sealed interface Incoming {
        /** The page installed its transport and is ready for events. */
        data object Ready : Incoming

        /** One method call; [token] is the per-load secret from the skin closure. */
        class Call(
            val id: Long,
            val method: String,
            val arg: String?,
            val token: String?,
        ) : Incoming
    }

    /** Decodes a raw page message; `null` when it is not our protocol or unreadable. */
    fun parse(raw: String?): Incoming? {
        if (raw.isNullOrBlank()) return null
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return when (o.optString("type")) {
            READY -> Incoming.Ready
            CALL -> Incoming.Call(
                id = o.optLong("id", -1L),
                method = o.optString("method"),
                // `arg` is always a string on the wire: the skin stringifies objects
                // and numbers, and a null arg keeps its "not passed" meaning.
                arg = o.optString("arg").takeIf { !o.isNull("arg") && it.isNotEmpty() },
                token = o.optString("token").takeIf { !o.isNull("token") && it.isNotEmpty() },
            )
            else -> null
        }
    }

    /** Answer for call [id]; [payload] is the JSON the native method returned. */
    fun reply(id: Long, payload: String): String = JSONObject()
        .put("type", REPLY)
        .put("id", id)
        .put("payload", payload)
        .toString()

    /** Unsolicited push into the page; [payloadJson] must already be valid JSON. */
    fun event(method: String, payloadJson: String): String {
        val payload = runCatching { JSONTokener(payloadJson).nextValue() }
            .getOrElse { JSONObject.NULL }
        return JSONObject()
            .put("type", EVENT)
            .put("method", method)
            .put("payload", payload)
            .toString()
    }
}
