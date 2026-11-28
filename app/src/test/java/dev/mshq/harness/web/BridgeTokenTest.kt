package dev.mshq.harness.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the per-load token that authorises page -> app calls (review P0-2, item 3).
 *
 * What this proves without a device: the gate is closed before a token is issued, a
 * token is only good for the document it was issued to, and a captured value does not
 * survive a reload. What it cannot prove here is delivery — that the token really only
 * reaches the injected skin's closure — which needs a WebView (CDP, see the report).
 */
class BridgeTokenTest {

    @Test
    fun gateIsClosedBeforeAnyTokenIsIssued() {
        val token = BridgeToken()
        assertFalse(token.matches(null))
        assertFalse(token.matches(""))
        assertFalse(token.matches("anything"))
    }

    @Test
    fun issuedTokenMatchesItself() {
        val token = BridgeToken()
        val value = token.rotate()
        assertTrue(token.matches(value))
    }

    @Test
    fun tokenIsLongAndRandom() {
        val token = BridgeToken()
        val a = token.rotate()
        val b = token.rotate()
        assertEquals(48, a.length)
        assertTrue(a.matches(Regex("^[0-9a-f]{48}$")))
        assertNotEquals(a, b)
    }

    @Test
    fun foreignTokenIsRefused() {
        val token = BridgeToken()
        token.rotate()
        // A token minted by a different page, or guessed: a valid-looking hex string of
        // the right length is still not the current one.
        assertFalse(token.matches("0123456789abcdef0123456789abcdef0123456789abcdef"))
        assertFalse(token.matches("short"))
    }

    @Test
    fun rotationInvalidatesThePreviousToken() {
        val token = BridgeToken()
        val first = token.rotate()
        val second = token.rotate()
        assertFalse(token.matches(first))
        assertTrue(token.matches(second))
    }

    @Test
    fun clearClosesTheGate() {
        val token = BridgeToken()
        val value = token.rotate()
        token.clear()
        assertFalse(token.matches(value))
        // And a cleared bridge stays closed until the next load issues a new value.
        assertFalse(token.matches(null))
    }

    @Test
    fun clearingTwiceIsHarmless() {
        val token = BridgeToken()
        token.rotate()
        token.clear()
        token.clear()
        assertFalse(token.matches("anything"))
    }

    @Test
    fun rejectsPrefixAndAlmostMatches() {
        val token = BridgeToken()
        val value = token.rotate()
        val shorter = value.substring(0, value.length - 1)
        val longer = value + "0"
        assertFalse(token.matches(shorter))
        assertFalse(token.matches(longer))
        // A same-length value that differs in the last character must not pass either:
        // the comparison is over the whole string, not a prefix.
        val flipped = value.dropLast(1) + if (value.last() == 'a') "b" else "a"
        assertFalse(token.matches(flipped))
    }

    @Test
    fun tokensFromTwoPagesAreIndependent() {
        val pageA = BridgeToken()
        val pageB = BridgeToken()
        val a = pageA.rotate()
        val b = pageB.rotate()
        assertTrue(pageA.matches(a))
        assertFalse(pageA.matches(b))
        assertTrue(pageB.matches(b))
        assertFalse(pageB.matches(a))
    }

    // ------------------------------------------------------------ protocol

    /**
     * `org.json` comes from the mocked `android.jar` in a plain JVM unit test unless a
     * real implementation is on the test classpath, and then every call throws. The
     * protocol tests are skipped in that case instead of failing the build; add
     * `testImplementation("org.json:json:20240303")` and they run.
     */
    private fun jsonAvailable(): Boolean = try {
        org.json.JSONObject("""{"ok":true}""").optBoolean("ok", false)
    } catch (t: Throwable) {
        false
    }

    private fun requireJson() {
        org.junit.Assume.assumeTrue("org.json is stubbed in this unit test JVM", jsonAvailable())
    }

    @Test
    fun parsesACallWithToken() {
        requireJson()
        val incoming = BridgeProtocol.parse(
            """{"type":"dsh-harness-call","id":7,"method":"scopeState","arg":null,"token":"abc"}""",
        )
        assertTrue(incoming is BridgeProtocol.Incoming.Call)
        val call = incoming as BridgeProtocol.Incoming.Call
        assertEquals(7L, call.id)
        assertEquals("scopeState", call.method)
        assertEquals("abc", call.token)
        assertNull(call.arg)
    }

    @Test
    fun parsesACallWithAnArgument() {
        requireJson()
        val call = BridgeProtocol.parse(
            """{"type":"dsh-harness-call","id":1,"method":"setScope","arg":"{\"mode\":\"FULL\"}","token":"t"}""",
        ) as BridgeProtocol.Incoming.Call
        assertEquals("""{"mode":"FULL"}""", call.arg)
    }

    @Test
    fun parsesTheReadyHandshake() {
        requireJson()
        assertTrue(BridgeProtocol.parse("""{"type":"dsh-harness-ready"}""") is BridgeProtocol.Incoming.Ready)
    }

    @Test
    fun rejectsJunkAndForeignMessages() {
        requireJson()
        assertNull(BridgeProtocol.parse(null))
        assertNull(BridgeProtocol.parse(""))
        assertNull(BridgeProtocol.parse("   "))
        assertNull(BridgeProtocol.parse("not json"))
        assertNull(BridgeProtocol.parse("""{"type":"something-else"}"""))
    }

    @Test
    fun aCallWithoutATokenParsesButCarriesNoToken() {
        requireJson()
        // Parsing must not enforce the gate: the refusal belongs to the one place that
        // sees the origin too, and it must log "missing token" rather than "bad json".
        val call = BridgeProtocol.parse(
            """{"type":"dsh-harness-call","id":3,"method":"setScope","arg":"{\"mode\":\"FULL\"}"}""",
        ) as BridgeProtocol.Incoming.Call
        assertNull(call.token)
        assertEquals("setScope", call.method)
    }

    @Test
    fun repliesCarryTheRequestIdAndPayload() {
        requireJson()
        val reply = BridgeProtocol.reply(9, """{"ok":true}""")
        assertTrue(reply.contains("\"type\":\"dsh-harness-reply\""))
        assertTrue(reply.contains("\"id\":9"))
        assertTrue(reply.contains("ok"))
    }

    @Test
    fun eventsCarryAStructuredPayload() {
        requireJson()
        val event = BridgeProtocol.event("onPathPicked", """{"path":"/storage/emulated/0/Download"}""")
        assertTrue(event.contains("\"type\":\"dsh-harness-event\""))
        assertTrue(event.contains("\"method\":\"onPathPicked\""))
        // The payload is an object on the page, not a JSON string of an object.
        assertTrue(event.contains("\"payload\":{"))
        assertFalse(event.contains("\\\"path\\\""))
    }

    @Test
    fun unreadableEventPayloadDoesNotThrow() {
        requireJson()
        assertNotNull(BridgeProtocol.event("onPathPicked", "{not json"))
    }

    @Test
    fun allowListHoldsEveryMethodTheSkinCalls() {
        // Kept in sync by hand with NativeBridge.dispatch; a new method must be added
        // here or the page cannot reach it at all. No org.json involved.
        assertEquals(
            setOf(
                "runtimeState",
                "startHarness",
                "stopHarness",
                "restartHarness",
                "scopeState",
                "setScope",
                "logTail",
                "agentFinished",
                "pickPath",
            ),
            BridgeProtocol.METHODS,
        )
    }
}