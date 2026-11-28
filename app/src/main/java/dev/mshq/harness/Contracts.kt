package dev.mshq.harness

/**
 * SINGLE SOURCE OF TRUTH for every cross-module type in the app.
 *
 * Rule for every module and every subagent: implement against these
 * declarations, do not change them without a note in your report.
 * Everything below must stay free of Android framework imports so the
 * scope/plan logic can be unit tested on a plain JVM.
 */

/**
 * Loopback port `dsh web` listens on. One constant for the launcher, the WebView
 * origin gate and the auth fallback: if they ever disagree, the trusted-origin check
 * silently stops matching and the mobile skin plus the JS bridge vanish from the page.
 * Lives here on purpose - this file has no Android imports, so the scope tests stay
 * plain-JVM.
 */
const val HARNESS_PORT = 7801

// ---------------------------------------------------------------- scope

enum class ScopeMode {
    /** /storage/emulated/0 only (plus the harness home). */
    SDCARD,

    /** everything the process can read or root can reach — RISK. */
    FULL,

    /** only the listed paths. */
    WHITELIST,

    /** everything except the listed paths. */
    BLACKLIST,

    /** exactly one directory, its siblings are invisible. */
    SINGLE_DIR,
}

data class ScopeConfig(
    val mode: ScopeMode = ScopeMode.SDCARD,
    val allowedPaths: List<String> = emptyList(),
    val deniedPaths: List<String> = emptyList(),
    /** always expose ~/.dsh, ~/.config, /tmp, the termux-like home. */
    val includeHome: Boolean = true,
    val rootEnabled: Boolean = false,
)

/** One filesystem visibility decision produced by the policy engine. */
sealed interface MountOp {
    /** make [src] appear at [dst] inside the sandbox. */
    data class Bind(val src: String, val dst: String = src, val readOnly: Boolean = false) : MountOp

    /** parent dir stays visible, but an empty tmpfs covers [dst] so [maskedChildren] vanish. */
    data class Hide(val dst: String, val maskedChildren: List<String>) : MountOp

    /** single file/dir replaced by an empty placeholder. */
    data class Mask(val dst: String) : MountOp
}

data class LaunchPlan(
    /**
     * Full argv for the launcher, starting after the launcher binary itself: the
     * proot flags on the non-root path, and empty on the root/chroot path, where the
     * launcher is assembled from [env] (see `Sandbox.argv`).
     */
    val prootArgs: List<String>,
    val env: Map<String, String>,
    /** true when the plan must be executed through `su -c` (root/chroot path). */
    val suWrapped: Boolean,
    val visibleRoots: List<String>,
    val hiddenRoots: List<String>,
    val warnings: List<String> = emptyList(),
    /**
     * Non-null when the launch must not be attempted at all, because the only
     * available launcher cannot work on this device (e.g. proot cannot `execve` a
     * guest binary and root is not available). The text is user-facing and is shown
     * as the failure reason.
     */
    val blockingReason: String? = null,
)

// ---------------------------------------------------------------- shell

data class ExecResult(val code: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = code == 0
    fun combined(): String = stdout.ifBlank { stderr }
}

sealed interface RootState {
    data class Available(val suPath: String, val uid: Int) : RootState
    data class Denied(val reason: String) : RootState
    data object Unknown : RootState
}

// ---------------------------------------------------------------- runtime

data class HarnessSpec(
    val host: String = "127.0.0.1",
    val port: Int = HARNESS_PORT,
    /** app-private dir that holds the Linux userland. */
    val rootfsDir: String,
    /** $HOME inside the sandbox. */
    val homeDir: String,
    val nodeBin: String,
    /** entry script of the dsh CLI inside the rootfs. */
    val dshEntry: String,
    /**
     * Host proot executable. Empty means `<filesDir>/proot/bin/proot`; the bootstrap
     * fills it with `nativeLibraryDir/libproot.so` when the APK ships one, because
     * Android 10+ (targetSdk >= 29) refuses `execve` on anything inside app data.
     */
    val prootBin: String = "",
    /**
     * `LD_LIBRARY_PATH` for that proot, already `:`-joined. Empty means
     * `<filesDir>/proot/lib`.
     */
    val prootLibPath: String = "",
)

sealed interface HarnessState {
    data object Stopped : HarnessState
    data class Bootstrapping(val step: String, val progress: Float) : HarnessState
    data class Starting(val pid: Int) : HarnessState
    data class Running(val url: String, val pid: Int) : HarnessState
    data class Failed(val message: String, val tailLog: String) : HarnessState
}

// ---------------------------------------------------------------- providers

enum class ProviderKind { CUSTOM, DEEPSEEK_ACCOUNT }

data class ModelSpec(
    val id: String,
    val name: String,
    val contextWindow: Int = 200_000,
    val maxTokens: Int = 32_000,
    val input: List<String> = listOf("text"),
)

data class ProviderSpec(
    val id: String,
    val displayName: String,
    val kind: ProviderKind = ProviderKind.CUSTOM,
    val api: String = "openai-completions",
    val baseURL: String,
    val apiKeyEnv: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val models: List<ModelSpec> = emptyList(),
)

// ---------------------------------------------------------------- auth

sealed interface AuthState {
    data object SignedOut : AuthState
    data class SigningIn(val url: String) : AuthState
    data class SignedIn(val account: String?, val expiresAtEpochMs: Long?) : AuthState
    data class Error(val message: String) : AuthState
}

// ---------------------------------------------------------------- settings

data class AppSettings(
    val scope: ScopeConfig = ScopeConfig(),
    val providers: List<ProviderSpec> = emptyList(),
    /** raw dsh home, defaults to <filesDir>/dsh-home. */
    val dshHome: String? = null,
    /**
     * Hold a PARTIAL_WAKE_LOCK while the harness runs.
     *
     * Defaults to `false` on purpose: a permanent wake lock is a battery decision the
     * user must make, and a service that pins the CPU by default is exactly the kind of
     * thing an app is uninstalled for. The service takes the lock with a timeout and
     * renews it while the harness is running (see HarnessService).
     */
    val keepAwake: Boolean = false,
    val startOnBoot: Boolean = false,
    /**
     * Fall back to root when proot cannot `execve` a guest binary and the user left the
     * "Root" switch off.
     *
     * Defaults to **true**, because on the tested Android 16 kernels proot cannot run a
     * guest binary at all: with this off the app installs and then never starts, and the
     * user is left hunting for the switch. The trust-model decision is still explicit —
     * the fallback only happens when proot is proven broken *and* a private mount
     * namespace works, it is reported as a warning, and the first run asks once
     * ([autoRootConsentAsked]) with "turn it off" one tap away. What the review found
     * (escalation while the user had root switched off) is closed by that gate, not by
     * the default value.
     */
    val autoRootFallback: Boolean = true,
    /**
     * Whether the first-run explanation for [autoRootFallback] has been shown.
     *
     * Only the *question* is remembered — the answer lives in [autoRootFallback]. So a
     * user who declined is not asked on every launch, while a user who accepted keeps
     * working, and the app still explains why nothing starts when proot is broken and
     * root is off (see `Sandbox.PROOT_BROKEN_NEEDS_ROOT`).
     */
    val autoRootConsentAsked: Boolean = false,
)

// ------------------------------------------------------------ secrets

/** What [maskUrl] / [maskSecrets] put instead of a secret value. */
const val MASK = "***"

/**
 * Query/fragment parameters that carry secrets.
 *
 * Matches after `?`, `&`, `#`, `;` or at a word boundary, so both a GUI fragment
 * (`http://127.0.0.1:7801/#token=…`) and a header dump (`api_key: …`) are covered.
 * The value runs until the next URL separator, whitespace or quote.
 */
private val SECRET_URL_PARAM = Regex(
    """(?i)((?:[?&#;]|\b)(?:access_token|refresh_token|id_token|token|api[_-]?key|apikey|client_secret|secret|password|passwd|session_id|session|auth|signature|sig|key)=)[^&#\s"'<>]*""",
)

/** `Authorization: Bearer <token>` — the scheme word is cheap and the value is a secret. */
private val BEARER_TOKEN = Regex("""(?i)\b(Bearer)\s+[A-Za-z0-9._~+/=-]+""")

/** DeepSeek-style API keys that leak into provider errors or config dumps. */
private val API_KEY_LITERAL = Regex("""\bsk-[A-Za-z0-9_-]{8,}""")

/**
 * Masks secret values inside a URL (or any line that contains one).
 *
 * This is the ONLY masking entry point: the ready URL of `dsh web` carries
 * `#token=…`, and that URL ends up in the on-screen journal, in the log file, on
 * the lock screen through the notification `subText`, and in logcat.
 *
 * Pure Kotlin on purpose (this file must stay Android-free): `UrlMaskTest` runs it
 * on the JVM.
 */
fun maskUrl(url: String): String {
    if (url.isEmpty()) return url
    return SECRET_URL_PARAM.replace(url) { match -> match.groupValues[1] + MASK }
}

/**
 * [maskUrl] for free-form text (a log line, an error message, a notification body),
 * plus bearer tokens and `sk-…` API keys.
 */
fun maskSecrets(text: String): String {
    if (text.isEmpty()) return text
    var out = maskUrl(text)
    out = BEARER_TOKEN.replace(out) { match -> match.groupValues[1] + " " + MASK }
    out = API_KEY_LITERAL.replace(out, "sk-$MASK")
    return out
}

// ------------------------------------------------------------ retry policy

/**
 * How often the service restarts a failed harness before giving up.
 *
 * Kept here (and pure) so `ServicePolicyTest` can pin the backoff sequence without
 * an Android device: 1 s -> 4 s -> 15 s, then a `Failed` state and `stopSelf()`.
 */
object ServicePolicy {
    /** Retries after the first failure. */
    const val MAX_RETRIES = 3

    private val RETRY_DELAYS_MS = longArrayOf(1_000L, 4_000L, 15_000L)

    /** Delay before retry number [attempt] (1-based); -1 when the budget is spent. */
    fun retryDelayMs(attempt: Int): Long =
        if (attempt in 1..RETRY_DELAYS_MS.size) RETRY_DELAYS_MS[attempt - 1] else -1L

    /** True while another automatic retry is allowed after [uses] attempts. */
    fun hasRetriesLeft(uses: Int): Boolean = uses < MAX_RETRIES
}