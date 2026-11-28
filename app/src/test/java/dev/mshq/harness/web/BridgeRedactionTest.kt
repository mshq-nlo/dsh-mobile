package dev.mshq.harness.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the masking rules for `redactSecrets`: it is the only filter between the
 * harness log and the page, and that log carries the `dsh web` ready line with its
 * `#token=…` plus, potentially, provider keys streamed into error text.
 *
 * Pure-JVM test: `redactSecrets` is a set of five regexes at the top level of
 * `web/NativeBridge.kt`, so no Android class is loaded when these run.
 */
class BridgeRedactionTest {

    @Test
    fun masksSkKeys() {
        assertEquals("sk-***", redactSecrets("sk-1234567890abcdef"))
        assertEquals(
            "provider key: sk-***",
            redactSecrets("provider key: sk-proj-AbCdEf123456"),
        )
    }

    @Test
    fun masksTokenInUrl() {
        assertEquals(
            "http://127.0.0.1:7801/#token=***",
            redactSecrets("http://127.0.0.1:7801/#token=abc"),
        )
        assertEquals(
            "ready http://127.0.0.1:7801/?token=***",
            redactSecrets("ready http://127.0.0.1:7801/?token=abc123"),
        )
    }

    @Test
    fun masksApiKeyAssignment() {
        assertEquals("api_key=***", redactSecrets("api_key: xyz"))
        assertEquals("API-KEY=***", redactSecrets("API-KEY=xyz"))
    }

    @Test
    fun masksBearerHeader() {
        assertEquals("Authorization: Bearer ***", redactSecrets("Authorization: Bearer q"))
    }

    @Test
    fun masksPasswordAndSecret() {
        assertEquals("password=***", redactSecrets("password: hunter2"))
        assertEquals("secret=***", redactSecrets("secret=value-1"))
    }

    @Test
    fun keepsOrdinaryLogLinesIntact() {
        val line = "11:42:07 sandbox: proot started, pid 4242, step=boot"
        assertEquals(line, redactSecrets(line))
    }

    @Test
    fun emptyStringStaysEmpty() {
        assertEquals("", redactSecrets(""))
    }

    @Test
    fun masksEverySecretOnOneLine() {
        val masked = redactSecrets("sk-abcdefgh12345678 Bearer t-1 token=zzz api_key: k-2")
        assertEquals("sk-*** Bearer *** token=*** api_key=***", masked)
        assertFalse(masked.contains("abcdefgh12345678"))
        assertFalse(masked.contains("t-1"))
        assertFalse(masked.contains("zzz"))
        assertFalse(masked.contains("k-2"))
    }

    @Test
    fun doesNotOverMatchHarmlessText() {
        // Fewer than 8 characters after "sk-", a plural "tokens", and a word that
        // merely ends in "secret" must survive the filter untouched.
        assertEquals("ask-me later, sk-abc", redactSecrets("ask-me later, sk-abc"))
        assertEquals("tokens=abc", redactSecrets("tokens=abc"))
        assertEquals("mysecret=x", redactSecrets("mysecret=x"))
        assertTrue(redactSecrets("run: node dsh web --port=7801").contains("--port=7801"))
    }

    @Test
    fun masksEnvironmentStyleKeys() {
        // The pattern the review names: `*_KEY=…` in the harness log, where the plain
        // `api_key=` matcher finds no word boundary before its alternative.
        assertEquals("OPENAI_API_KEY=***", redactSecrets("OPENAI_API_KEY=sk-live-1234567890"))
        assertEquals("export DEEPSEEK_API_KEY=***", redactSecrets("export DEEPSEEK_API_KEY=abc123"))
        assertEquals("MY_SERVICE_TOKEN=***", redactSecrets("MY_SERVICE_TOKEN=zzz"))
        assertEquals("GITHUB_PASSWORD=***", redactSecrets("GITHUB_PASSWORD=hunter2"))
        assertEquals("APP_SECRET=***", redactSecrets("APP_SECRET=s3cr3t"))
    }

    @Test
    fun masksCredentialsInQueryStrings() {
        // A logged URL is where a bare `key=` actually carries a secret; the query
        // anchor keeps prose ("provider key: …") out of this rule.
        assertEquals("?key=***&x=1", redactSecrets("?key=AIzaSyExample&x=1"))
        assertEquals(
            "http://h/?api_key=***&other=1",
            redactSecrets("http://h/?api_key=abc&other=1"),
        )
        assertEquals("key=AIzaSyExample", redactSecrets("key=AIzaSyExample"))
        assertEquals("provider key: sk-***", redactSecrets("provider key: sk-proj-AbCdEf123456"))
    }

    @Test
    fun doesNotMaskWordsThatOnlyEndInKey() {
        // "monkey" and "hockey" end in "key" but are not assignment names.
        assertEquals("monkey=5", redactSecrets("monkey=5"))
        assertEquals("hockey=night", redactSecrets("hockey=night"))
    }

    @Test
    fun maskingIsIdempotent() {
        val once = redactSecrets("OPENAI_API_KEY=sk-live-1234567890 and token=abc")
        assertEquals(once, redactSecrets(once))
        assertFalse(once.contains("sk-live-1234567890"))
        assertFalse(once.contains("abc"))
    }
}