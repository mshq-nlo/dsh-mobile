package dev.mshq.harness.providers

import android.content.Context
import android.util.Log
import dev.mshq.harness.AppSettings
import dev.mshq.harness.ProviderKind
import dev.mshq.harness.ProviderSpec
import dev.mshq.harness.sandbox.Bootstrap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes the app-owned part of the DeepSeek Harness configuration.
 *
 * Verified against `@deepseek-ai/dsh` 0.2.1-rc.5 (downloaded tarballs; see the
 * report): settings no longer live in `settings.yaml`.
 * Each profile keeps its own document under the harness home:
 *
 *  - `profiles/web/cordis.patch.yml` — **the** place provider settings belong.
 *    It is a top-level YAML *array* of loader patch rows; the app owns one row,
 *    `- id: llm-pi-ai`, whose `config:` replaces that entry's configuration.
 *    `dsh web` boots profile `web` (`--profile` has no default in 0.2.1), and
 *    the launcher creates `profiles/web/package.json` from the shipped template
 *    on first boot. `SettingsForms`/`ConfigEditor` write the same file, so a
 *    seeded row is what the harness UI shows and edits.
 *  - `settings.yaml` — legacy (pre-0.2). 0.2.1 imports it into the active
 *    profile once and renames it to `settings.yaml.imported`
 *    (`dsh-settings` `importLegacyDocument`). The app therefore writes it
 *    **only before the profile exists** (a fresh device, pre-first-boot); after
 *    the profile is created the patch row is canonical and any stale generated
 *    block is stripped from the legacy file.
 *  - `.credentials.yaml` — version 1, with `refs:` (env name -> non-empty
 *    string) and `records:`. Provider keys are written as `refs:` entries and
 *    the file must be mode 0600 or `dsh-credentials-local` refuses to load it.
 *    Account grants (`deepseek-account-platform/default`) are `records:` and
 *    are never touched by the provider writer.
 *  - `harness-mobile.json` — what the app generated, for diagnostics and the
 *    native UI.
 *
 * The harness home is `$DSH_HOME`, which inside this app is the guest path
 * `/home/dsh/.dsh`; on the host that is `<spec.homeDir>/.dsh`
 * (`Sandbox` binds `app.homeDir` to `/home/dsh`). [AppSettings.dshHome], when
 * set, is already a `$DSH_HOME` value and is used verbatim.
 *
 * Rewriting rule (mandatory): the app never re-serializes a file it shares with
 * the user. It inserts or removes only the block delimited by
 * `# >>> harness-mobile generated >>>` / `# <<< harness-mobile generated <<<`.
 * For the patch layer an *unmarked* `- id: llm-pi-ai` row (written by the
 * harness UI or by the legacy import) is replaced rather than duplicated:
 * two rows with the same id would apply in sequence and the last one would
 * silently win. Every other row, comment and setting is preserved verbatim.
 */
object ConfigWriter {

    private const val TAG = "ConfigWriter"

    private const val BEGIN = "# >>> harness-mobile generated >>>"
    private const val END = "# <<< harness-mobile generated <<<"

    private const val SETTINGS_FILE = "settings.yaml"
    private const val CREDENTIALS_FILE = ".credentials.yaml"
    /**
     * `<dshHome>/.account`: the label file an older build wrote after a sign-in.
     *
     * It was written by the removed `harness://auth` deep-link handler, so nothing
     * produces it any more; it is still deleted on sign-out and read for the label
     * when an upgraded install has it. It was never the sign-in truth: [dev.mshq.harness.auth.AccountAuth.state]
     * treats the grant record `deepseek-account-platform/default` in
     * `.credentials.yaml` as authoritative.
     */
    private const val ACCOUNT_FILE = ".account"
    private const val SUMMARY_FILE = "harness-mobile.json"
    private const val PROFILE_DIR = "profiles/web"
    private const val PATCH_FILE = "cordis.patch.yml"

    /** The launcher writes this when it creates a profile from the shipped template. */
    private const val PROFILE_MANIFEST = "package.json"

    /** `$DSH_HOME` is `<home>/.dsh`; the guest HOME binds `app.homeDir` to `/home/dsh`. */
    private const val DSH_HOME_DIR = ".dsh"

    private const val PI_AI_SECTION = "llm-pi-ai"

    /** `.credentials.yaml` refs keys must be POSIX identifiers. */
    private val ENV_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    /** A provider id used as a YAML mapping key without quoting. */
    private val PLAIN_KEY = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]*$")

    /** A YAML plain scalar that needs no quoting. */
    private val PLAIN_SCALAR = Regex("^[A-Za-z0-9_./-]+$")

    // ------------------------------------------------------------ public API

    /**
     * Outcome of one [seed] run.
     *
     * [errors] is what the caller must show: a damaged document was left untouched,
     * a credential file could not be verified as 0600, a provider row was dropped by
     * the writer. [warnings] is informative (a provider skipped, an unsupported
     * `api` replaced) and safe to keep out of the user's face.
     *
     * The class exists so a caller cannot "accidentally" ignore the problems the way
     * an ignored `List<String>` return value invites: `report.ok` is the one check.
     */
    data class SeedReport(
        val errors: List<String>,
        val warnings: List<String> = emptyList(),
        val at: Long = System.currentTimeMillis(),
    ) {
        val ok: Boolean get() = errors.isEmpty()

        /** Errors as one line, ready for a log or a toast; empty when there are none. */
        fun text(): String = errors.joinToString("; ")
    }

    /** The report of the most recent [seed] in this process, or null before the first call. */
    @Volatile
    private var lastSeedReport: SeedReport? = null

    /** [lastSeedReport] for callers that cannot thread the return value (services, UI refresh). */
    fun lastReport(): SeedReport? = lastSeedReport

    /**
     * Writes provider rows, credentials and the diagnostics summary into
     * [homeDir]. Called on every settings change and after Bootstrap created
     * the harness home.
     *
     * @return the [SeedReport]. A damaged document is never rewritten: the file is
     *         left exactly as the user wrote it and the reason is in `report.errors`.
     */
    @Synchronized
    fun seed(ctx: Context, s: AppSettings, homeDir: String): SeedReport {
        val home = resolveHome(ctx, homeDir, s.dshHome)
        val warnings = ArrayList<String>()
        val failures = ArrayList<String>()
        try {
            ensureDir(home)
            ensureDir(File(home, "logs"))
            val providers = effectiveProviders(ctx, s.providers, warnings)
            writeProviderConfig(ctx, home, providers, warnings, failures)
            writeCredentials(ctx, home, providers, warnings, failures)
            writeSummary(ctx, home, providers, warnings, failures)
            Log.i(TAG, "seeded ${providers.size} provider row(s) and credentials into ${home.absolutePath}")
            for (warning in warnings) Log.w(TAG, warning)
            for (failure in failures) Log.e(TAG, failure)
        } catch (t: Throwable) {
            val message = "seed failed: ${t.javaClass.simpleName}: ${ProviderStore.maskSecret(t.message)}"
            failures.add(message)
            Log.e(TAG, message)
        }
        val report = SeedReport(failures.toList(), warnings.toList())
        lastSeedReport = report
        return report
    }

    // -------------------------------------------------- auth integration hooks

    /**
     * Resolves the harness home (`$DSH_HOME`). Order: explicit argument (already
     * a `$DSH_HOME` value), `$DSH_HOME` from the environment, then the path the
     * sandbox binds as the guest `$DSH_HOME`, `<homeDir>/.dsh`.
     *
     * Do not use `<filesDir>/dsh-home` directly: that host directory is mounted
     * as guest `/home/dsh` (HOME), while the harness keeps its state in
     * `/home/dsh/.dsh` (`GuestPaths.DSH`).
     */
    // Public rather than `internal`: `AccountAuth` (another package of this module)
    // resolves the same home, and the Gradle compiler once rejected `internal` here
    // ("Cannot access … it is internal") even though Kotlin should allow it.
    fun dshHome(ctx: Context, override: String?): File {
        val explicit = override?.trim().orEmpty()
        if (explicit.isNotEmpty()) return File(explicit)
        val fromEnvironment = System.getenv("DSH_HOME")?.trim().orEmpty()
        if (fromEnvironment.isNotEmpty()) return File(fromEnvironment)
        return File(hostHome(ctx), DSH_HOME_DIR)
    }

    /**
     * The host directory mounted as the guest HOME. `HarnessSpec.homeDir` is the
     * answer whenever Bootstrap has run; the literal path is the fallback that
     * matches [dev.mshq.harness.sandbox.Bootstrap]'s layout and
     * `ScopePolicy`'s.
     *
     * The fallback MUST be `<filesDir>/dsh-home` (guest `/home/dsh`), not
     * `<filesDir>/rootfs/dsh-home`: the rootfs is a disposable image that is
     * re-extracted on every reset/upgrade, so credentials written there vanish
     * and the next launch looks signed out.
     */
    private fun hostHome(ctx: Context): File =
        try {
            File(Bootstrap.spec(ctx).homeDir)
        } catch (t: Throwable) {
            fallbackHarnessHome(ctx.filesDir)
        }

    /** Pure seam for [hostHome]'s fallback, so a unit test can pin the path. */
    internal fun fallbackHarnessHome(filesDir: File): File = File(filesDir, HOME_DIR_NAME)

    /** Host HOME of the sandbox: bind-mounted as guest `/home/dsh`, survives reinstall. */
    private const val HOME_DIR_NAME = "dsh-home"

    /**
     * Sign-out cleanup: deletes `.account` and the app-owned generated block from
     * `.credentials.yaml`. Nothing outside that block is touched. API keys of
     * custom providers live in [ProviderStore]'s secret store, so removing the
     * block loses no input: the next [seed] regenerates it.
     *
     * This does **not** remove the DeepSeek account grant; [clearAccountGrant]
     * owns that, because the grant is a `records:` entry and mixing the two
     * concerns would risk deleting a record the harness still owns.
     */
    internal fun clearAccountArtifacts(ctx: Context, homeDir: String?) {
        val home = dshHome(ctx, homeDir)
        val marker = File(home, ACCOUNT_FILE)
        if (marker.exists() && !marker.delete()) {
            Log.w(TAG, "cannot delete ${marker.absolutePath}")
        }
        val credentials = File(home, CREDENTIALS_FILE)
        if (!credentials.exists()) return
        try {
            val original = readText(credentials)
            val stripped = when (val scan = scanGeneratedBlock(original)) {
                is GeneratedBlock.Ok -> scan.text
                is GeneratedBlock.Damaged -> {
                    Log.w(TAG, "${credentials.name}: ${scan.reason} — файл не тронут")
                    return
                }
            }
            if (stripped != original) {
                writeTextAtomic(credentials, ensureTrailingNewline(stripped), ownerOnly = true)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "cannot clean credentials on sign-out: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Deletes the DeepSeek account grant record from `.credentials.yaml`.
     *
     * Verified against 0.2.1-rc.5: `@deepseek-ai/dsh-deepseek-account-platform`
     * keeps its session in `records: deepseek-account-platform/default` as
     * `kind: grant`, `payload: {version: 1, token: <opaque>, issuer:
     * https://platform.deepseek.com}`. `dsh-credentials-local` watches the
     * document and the platform service reacts to `credentials/record-updated`,
     * so a running harness flips to signed-out without a restart.
     *
     * LIMITATION: the platform-side session is not revoked here — revocation is
     * the `deepseekAccount.signOut` RPC (host namespace `account`, transported
     * over the harness' own remote protocol), which this app cannot call. The
     * grant file is the only copy the device keeps; the browser-side platform
     * session, if any, expires on its own.
     *
     * @return true when the file changed.
     */
    internal fun clearAccountGrant(ctx: Context, homeDir: String?): Boolean {
        val file = File(dshHome(ctx, homeDir), CREDENTIALS_FILE)
        if (!file.isFile) return false
        val original = try {
            readText(file)
        } catch (t: Throwable) {
            Log.w(TAG, "cannot read credentials for sign-out: ${t.javaClass.simpleName}")
            return false
        }
        val text = compactEmptyRecords(stripGrantRecord(original))
        if (text == original) return false
        return try {
            writeTextAtomic(file, ensureTrailingNewline(text), ownerOnly = true)
            Log.i(TAG, "account grant removed from ${file.absolutePath}")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "cannot remove account grant: ${t.javaClass.simpleName}")
            false
        }
    }

    /** The one record the DeepSeek account platform stores its session in. */
    private const val ACCOUNT_RECORD_KEY = "deepseek-account-platform/default"

    /** Removes one `records:` child block (its key line plus deeper-indented lines). */
    private fun stripGrantRecord(text: String): String {
        if (text.isEmpty()) return text
        val keyLine = Regex("^(\\s+)" + Regex.escape(ACCOUNT_RECORD_KEY) + ":\\s*$")
        val lines = text.split("\n").toMutableList()
        var index = 0
        while (index < lines.size) {
            val match = keyLine.find(lines[index])
            if (match == null) {
                index += 1
                continue
            }
            val indent = match.groupValues[1].length
            var end = index + 1
            while (end < lines.size) {
                val line = lines[end]
                if (line.isBlank()) break
                val leading = line.takeWhile { it == ' ' }.length
                if (leading <= indent) break
                end += 1
            }
            for (position in end - 1 downTo index) lines.removeAt(position)
        }
        return lines.joinToString("\n")
    }

    /** `records:` without children parses as null; an empty mapping stays valid. */
    private fun compactEmptyRecords(text: String): String {
        val lines = text.split("\n").toMutableList()
        val recordsLine = lines.indexOfFirst { it.trimEnd() == "records:" }
        if (recordsLine < 0) return text
        var end = recordsLine + 1
        var hasChild = false
        while (end < lines.size) {
            val line = lines[end]
            if (line.isNotBlank() && !line.startsWith(" ") && !line.startsWith("\t")) break
            if (line.startsWith(" ")) hasChild = true
            end += 1
        }
        if (!hasChild) lines[recordsLine] = "records: {}"
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------ providers

    /**
     * Filters the catalogue down to rows llm-pi-ai can actually serve and
     * guarantees the account marker row exists with no `baseURL`.
     */
    private fun effectiveProviders(
        ctx: Context,
        fromSettings: List<ProviderSpec>,
        warnings: MutableList<String>,
    ): List<ProviderSpec> {
        val source = if (fromSettings.isNotEmpty()) fromSettings else ProviderStore.load(ctx)
        val defaults = ProviderStore.defaults(ctx)
        val defaultAccount = defaults.first { it.id == ProviderStore.ACCOUNT_PROVIDER_ID }

        val account = source.firstOrNull { it.id == ProviderStore.ACCOUNT_PROVIDER_ID }
            ?: source.firstOrNull { it.kind == ProviderKind.DEEPSEEK_ACCOUNT }
            ?: defaultAccount
        val customs = source.filter {
            it.id != ProviderStore.ACCOUNT_PROVIDER_ID &&
                it.kind != ProviderKind.DEEPSEEK_ACCOUNT
        }

        val out = ArrayList<ProviderSpec>(customs.size + 1)
        // The account row is a UI marker, not an endpoint: no baseURL, no key env.
        out.add(
            account.copy(
                kind = ProviderKind.DEEPSEEK_ACCOUNT,
                baseURL = "",
                apiKeyEnv = null,
                headers = emptyMap(),
                models = emptyList(),
            ),
        )
        for (custom in customs) {
            if (custom.id.isBlank()) continue
            val urlProblem = baseUrlProblem(custom.baseURL)
            if (urlProblem != null) {
                warnings.add(
                    "провайдер \"${custom.id}\" пропущен: $urlProblem " +
                        "(baseURL=\"${custom.baseURL}\"; llm-pi-ai принимает только http/https)",
                )
                continue
            }
            // A route that is not in the installed catalog is self-contained:
            // llm-pi-ai validates that it resolves at least one model and throws
            // "resolves no models" otherwise, which would fail the whole
            // `providers` section and hide every other provider.
            val usableModels = custom.models.filter { it.id.isNotBlank() }
            if (usableModels.isEmpty()) {
                warnings.add(
                    "провайдер \"${custom.id}\" пропущен: не задано ни одной модели " +
                        "(llm-pi-ai не принимает маршрут без models)",
                )
                continue
            }
            if (custom.api !in SUPPORTED_APIS) {
                warnings.add("провайдер \"${custom.id}\": api \"${custom.api}\" не поддерживается, использован openai-completions")
            }
            out.add(
                custom.copy(
                    api = if (custom.api in SUPPORTED_APIS) custom.api else "openai-completions",
                    displayName = custom.displayName.ifBlank { custom.id },
                    models = usableModels,
                ),
            )
        }
        return out
    }

    /** `api` values llm-pi-ai can serve (verified against its PROTOCOLS table). */
    private val SUPPORTED_APIS = setOf("openai-completions", "openai-responses", "anthropic-messages")

    /**
     * Why this `baseURL` must not be written, or `null` when it is a usable
     * `http://`/`https://` endpoint. `file:`, `javascript:`, `data:` and other
     * schemes are rejected: the value ends up in the harness config, and a
     * `file://` route is how a “provider” becomes a local file reader.
     *
     * Public because the native provider dialog validates with it too, so the
     * UI and the writer cannot disagree about what is acceptable.
     */
    fun baseUrlProblem(baseURL: String): String? {
        val raw = baseURL.trim()
        if (raw.isEmpty()) return "пустой baseURL"
        val uri = try {
            URI(raw)
        } catch (t: Throwable) {
            return "не разбирается как URL"
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: return "нет схемы, нужен http:// или https://"
        if (scheme != "http" && scheme != "https") {
            return "схема \"$scheme\" запрещена, только http/https"
        }
        if (uri.host.isNullOrBlank()) return "нет хоста"
        return null
    }

    // ------------------------------------------------------------ YAML emit

    private fun writeProviderConfig(
        ctx: Context,
        home: File,
        providers: List<ProviderSpec>,
        warnings: MutableList<String>,
        failures: MutableList<String>,
    ) {
        // The DeepSeek account row is a UI marker, not a route: llm-pi-ai
        // rejects a hand-declared route that resolves no models (verified in
        // lib/index.js `resolveRouteModels`: "resolves no models; the installed
        // catalog does not describe this route"). Emitting it would invalidate
        // the whole namespace, so it stays out of the YAML and appears only in
        // the catalogue and in harness-mobile.json.
        // DEVIATION from the plan\'s "skip only the baseURL line": the account
        // row is skipped entirely here, because one routeless `providers:` entry
        // fails config load and would take every other provider with it.
        val routeRows = providers.filter { it.kind != ProviderKind.DEEPSEEK_ACCOUNT }
        val profileDir = File(home, PROFILE_DIR)
        val legacySettings = File(home, SETTINGS_FILE)

        if (File(profileDir, PROFILE_MANIFEST).isFile) {
            // 0.2.1: the profile patch layer is the document the harness reads
            // and the one SettingsForms/ConfigEditor edit. A generated block
            // left in the legacy settings.yaml by an earlier app version is
            // stripped so it cannot be imported again later.
            applySettingsBlock(legacySettings, null, failures)

            val patchRows = providerRows(routeRows, baseIndent = 6)
            val patchBlock = if (patchRows.isBlank()) {
                null
            } else {
                buildString {
                    appendLine(BEGIN)
                    appendLine("- id: $PI_AI_SECTION")
                    appendLine("  config:")
                    appendLine("    providers:")
                    append(patchRows)
                    appendLine(END)
                }
            }
            applyPatchBlock(File(profileDir, PATCH_FILE), patchBlock, warnings, failures)
            return
        }

        // No profile yet (fresh device, before the first `dsh web` boot): the
        // launcher creates `profiles/<name>` from the shipped template and
        // 0.2.1 imports a legacy settings.yaml into the active profile exactly
        // once, then renames it to settings.yaml.imported
        // (`dsh-settings` importLegacyDocument). That import is the only
        // bootstrap channel available before the profile exists.
        val settingsRows = providerRows(routeRows, baseIndent = 4)
        val settingsBlock = if (settingsRows.isBlank()) {
            null
        } else {
            buildString {
                appendLine(BEGIN)
                appendLine("$PI_AI_SECTION:")
                appendLine("  providers:")
                append(settingsRows)
                appendLine(END)
            }
        }
        applySettingsBlock(legacySettings, settingsBlock, failures)
        if (settingsBlock != null) {
            warnings.add(
                "профиль profiles/web ещё не создан: провайдеры записаны в legacy settings.yaml " +
                    "(0.2.1 импортирует их в профиль при первом запуске, после чего файл будет переименован)",
            )
        }
    }

    /**
     * Emits one provider under a `providers:` mapping at [baseIndent].
     * Empty optional fields are omitted: llm-pi-ai rejects an empty `baseURL`
     * and an empty `displayName` outright.
     */
    private fun providerRows(providers: List<ProviderSpec>, baseIndent: Int): String {
        val pad = " ".repeat(baseIndent)
        val builder = StringBuilder()
        for (provider in providers) {
            if (provider.id.isBlank()) continue
            builder.append(pad).append(yamlKey(provider.id)).append(":\n")
            builder.append(pad).append("  displayName: ")
                .append(yamlString(provider.displayName.ifBlank { provider.id })).append('\n')
            val keyEnv = provider.apiKeyEnv?.trim().orEmpty()
            if (keyEnv.isNotEmpty()) {
                builder.append(pad).append("  apiKeyEnv: ").append(yamlString(keyEnv)).append('\n')
            }
            builder.append(pad).append("  api: ")
                .append(yamlString(provider.api.ifBlank { "openai-completions" })).append('\n')
            if (provider.baseURL.isNotBlank()) {
                builder.append(pad).append("  baseURL: ").append(yamlString(provider.baseURL)).append('\n')
            }
            if (provider.headers.isNotEmpty()) {
                builder.append(pad).append("  headers:\n")
                for ((name, value) in provider.headers) {
                    builder.append(pad).append("    ").append(yamlKey(name)).append(": ")
                        .append(yamlString(value)).append('\n')
                }
            }
            if (provider.models.isNotEmpty()) {
                builder.append(pad).append("  models:\n")
                for (model in provider.models) {
                    if (model.id.isBlank()) continue
                    builder.append(pad).append("    - id: ").append(yamlString(model.id)).append('\n')
                    builder.append(pad).append("      name: ")
                        .append(yamlString(model.name.ifBlank { model.id })).append('\n')
                    builder.append(pad).append("      contextWindow: ")
                        .append(model.contextWindow.coerceAtLeast(1)).append('\n')
                    builder.append(pad).append("      maxTokens: ")
                        .append(model.maxTokens.coerceAtLeast(1)).append('\n')
                    builder.append(pad).append("      input: [")
                        .append(model.input.joinToString(", ") { yamlScalarOrQuoted(it) })
                        .append("]\n")
                }
            }
        }
        return builder.toString()
    }

    private fun yamlKey(value: String): String =
        if (PLAIN_KEY.matches(value)) value else yamlString(value)

    private fun yamlScalarOrQuoted(value: String): String =
        if (PLAIN_SCALAR.matches(value)) value else yamlString(value)

    /** Double-quoted YAML scalar; UTF-8 text (Russian display names) stays literal. */
    private fun yamlString(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('"')
        for (character in value) {
            when (character) {
                '\\' -> builder.append("\\\\")
                '"' -> builder.append("\\\"")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> {
                    if (character.code < 0x20 || character.code == 0x7f) {
                        builder.append("\\u").append(String.format(Locale.US, "%04x", character.code))
                    } else {
                        builder.append(character)
                    }
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }

    // ------------------------------------------------- settings.yaml merging

    internal fun applySettingsBlock(file: File, block: String?, failures: MutableList<String>) {
        val original = if (file.exists()) readText(file) else ""
        val stripped = when (val scan = scanGeneratedBlock(original)) {
            is GeneratedBlock.Ok -> scan.text
            is GeneratedBlock.Damaged -> {
                failures.add("${file.name}: ${scan.reason} — файл не изменён, исправьте вручную")
                return
            }
        }
        var text = stripped

        if (block.isNullOrBlank()) {
            val result = ensureTrailingNewline(text)
            if (result != original) {
                if (result.isBlank() && original.isNotBlank()) {
                    // The file existed only to carry our generated block. An
                    // empty settings.yaml is a null legacy document; deleting it
                    // is cleaner than leaving a stub for `importLegacyDocument`.
                    if (!file.delete()) Log.w(TAG, "cannot delete empty ${file.absolutePath}")
                } else {
                    writeTextAtomic(file, result, ownerOnly = false)
                }
            }
            return
        }

        // A top-level YAML map cannot repeat a key, so an unmarked section left
        // by the harness settings UI is replaced rather than duplicated.
        text = removeTopLevelSection(text, PI_AI_SECTION)
        text = appendBlock(text, block)
        if (text != original) writeTextAtomic(file, text, ownerOnly = false)
    }

    private fun appendBlock(base: String, block: String): String {
        val trimmed = base.trimEnd()
        val prefix = if (trimmed.isEmpty()) "" else "$trimmed\n\n"
        return prefix + block.trimEnd() + "\n"
    }

    /**
     * Removes one top-level `key:` section (its key line plus every indented
     * continuation line). Comments and blank lines after the section are kept,
     * they may belong to the rest of the document.
     */
    private fun removeTopLevelSection(text: String, key: String): String {
        if (text.isEmpty()) return text
        val keyLine = Regex("^" + Regex.escape(key) + "\\s*:")
        val lines = text.split("\n").toMutableList()
        var removedAny = true
        while (removedAny) {
            removedAny = false
            val start = lines.indexOfFirst { keyLine.containsMatchIn(it) }
            if (start < 0) break
            var end = start + 1
            while (end < lines.size) {
                val line = lines[end]
                val continues = line.startsWith(" ") || line.startsWith("\t") || line.isBlank() || line.startsWith("#")
                if (!continues) break
                end += 1
            }
            while (end > start + 1 && (lines[end - 1].isBlank() || lines[end - 1].startsWith("#"))) end -= 1
            for (index in end - 1 downTo start) lines.removeAt(index)
            removedAny = true
        }
        return lines.joinToString("\n")
    }

    // -------------------------------------------- profiles/web patch merging

    internal fun applyPatchBlock(
        file: File,
        block: String?,
        warnings: MutableList<String>,
        failures: MutableList<String>,
    ) {
        val exists = file.exists()
        val original = if (exists) readText(file) else null
        val stripped = when (val scan = scanGeneratedBlock(original ?: "")) {
            is GeneratedBlock.Ok -> scan.text
            is GeneratedBlock.Damaged -> {
                failures.add("${file.name}: ${scan.reason} — файл не изменён, исправьте вручную")
                return
            }
        }
        var text = stripped

        if (block.isNullOrBlank()) {
            if (!exists) return
            val result = if (text.isBlank()) "[]\n" else ensureTrailingNewline(text.trimEnd())
            if (result != original) writeTextAtomic(file, result, ownerOnly = false)
            return
        }

        // One loader patch row per id: a row the harness UI (or the legacy
        // settings import) left behind would otherwise apply *after* ours and
        // silently win, so it is replaced instead of duplicated.
        val beforeRowStrip = text
        text = stripEntryRow(text, PI_AI_SECTION, warnings)
        if (text != beforeRowStrip) {
            warnings.add("cordis.patch.yml: строка - id: $PI_AI_SECTION заменена сгенерированной")
        }

        // The layer is a top-level YAML array. A bare `[]` document cannot be
        // followed by array items, so it is replaced; user rows are appended to.
        val meaningful = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (meaningful.isEmpty() || meaningful.all { it == "[]" }) {
            text = text.lineSequence()
                .filterNot { it.trim() == "[]" }
                .joinToString("\n")
                .trimEnd()
        }
        text = appendBlock(text, block)
        if (text != original) writeTextAtomic(file, ensureTrailingNewline(text), ownerOnly = false)
        if (original != null && meaningful.isNotEmpty() && !meaningful.all { it == "[]" }) {
            warnings.add("cordis.patch.yml уже содержит строки пользователя — блок добавлен после них")
        }
    }

    /**
     * Removes the top-level patch row `- id: <id>` (its item line plus every
     * indented continuation line). A row that carries `insert:` is left alone:
     * it inserts a new entry rather than overriding one, and removing it could
     * delete a plugin the user added. Comments and blank lines after the row are
     * preserved, they may belong to the next item.
     */
    private fun stripEntryRow(text: String, id: String, warnings: MutableList<String>): String {
        if (text.isEmpty()) return text
        val idLine = Regex("^-[ \\t]+id:[ \\t]*[\"']?" + Regex.escape(id) + "[\"']?[ \\t]*$")
        val lines = text.split("\n").toMutableList()
        var index = 0
        while (index < lines.size) {
            if (!idLine.matches(lines[index])) {
                index += 1
                continue
            }
            var end = index + 1
            var hasInsert = false
            while (end < lines.size) {
                val line = lines[end]
                val indented = line.startsWith(" ") || line.startsWith("\t")
                if (!indented) break
                if (line.trimStart().startsWith("insert:")) hasInsert = true
                end += 1
            }
            if (hasInsert) {
                warnings.add(
                    "cordis.patch.yml: пользовательская строка - id: $id с insert: оставлена как есть",
                )
                index = end
                continue
            }
            for (position in end - 1 downTo index) lines.removeAt(position)
        }
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------- credentials

    private fun writeCredentials(
        ctx: Context,
        home: File,
        providers: List<ProviderSpec>,
        warnings: MutableList<String>,
        failures: MutableList<String>,
    ) {
        val file = File(home, CREDENTIALS_FILE)
        val exists = file.exists()
        val original = if (exists) readText(file) else ""

        val managed = LinkedHashMap<String, String>()
        for (provider in providers) {
            val env = provider.apiKeyEnv?.trim().orEmpty()
            if (env.isEmpty()) continue
            if (!ENV_NAME.matches(env)) {
                warnings.add("apiKeyEnv \"$env\" (${provider.id}) не POSIX-идентификатор; ключ не записан")
                continue
            }
            val value = ProviderStore.apiKey(ctx, env)
            if (value.isNullOrBlank()) {
                warnings.add("нет ключа для $env (${provider.id}); маршрут вернёт MISSING_CREDENTIAL, пока ключ не введён")
                continue
            }
            managed[env] = value
        }

        val stripped = when (val scan = scanGeneratedBlock(original)) {
            is GeneratedBlock.Ok -> scan.text
            is GeneratedBlock.Damaged -> {
                failures.add("$CREDENTIALS_FILE: ${scan.reason} — файл не изменён, ключи не записаны")
                return
            }
        }
        var text = stripped
        if (managed.isEmpty()) {
            if (text != original) writeTextAtomic(file, ensureTrailingNewline(text), ownerOnly = true)
            return
        }

        val block = buildString {
            appendLine("  $BEGIN")
            for ((env, value) in managed) {
                append("  ").append(env).append(": ").append(yamlSingleQuoted(value)).append('\n')
            }
            appendLine("  $END")
        }

        if (!exists) {
            text = "version: 1\nrefs:\n$block"
            writeTextAtomic(file, ensureTrailingNewline(text), ownerOnly = true)
            return
        }
        // An existing but empty document gets the version-1 header; a flat
        // pre-release document is left alone (adding `version: 1` would turn its
        // flat keys into unknown top-level keys, which older builds reject).
        if (text.isBlank()) {
            text = "version: 1\nrefs:\n$block"
            writeTextAtomic(file, ensureTrailingNewline(text), ownerOnly = true)
            return
        }

        val versionPresent = text.split("\n").any { it.startsWith("version") }
        if (!versionPresent) {
            Log.w(TAG, "${CREDENTIALS_FILE} without a top-level version: 1 — harness may refuse it")
            warnings.add("${CREDENTIALS_FILE} без version: 1 — harness может его не прочитать")
        }

        val lines = text.split("\n").toMutableList()
        val refsIndex = findRefsLine(lines)
        when (refsIndex) {
            -1 -> {
                text = appendBlock(text, "refs:\n$block")
            }
            -2 -> {
                Log.w(TAG, "${CREDENTIALS_FILE}: refs: uses an inline mapping; refusing to edit it")
                warnings.add("${CREDENTIALS_FILE}: refs записан inline — ключи не добавлены (перепишите как блок)")
                return
            }
            else -> {
                val inlineValue = lines[refsIndex].substringAfter(':').trim()
                if (inlineValue == "{}" || inlineValue == "null" || inlineValue == "~") {
                    lines[refsIndex] = "refs:"
                }
                lines.add(refsIndex + 1, block.trimEnd())
                text = lines.joinToString("\n")
            }
        }
        writeTextAtomic(file, ensureTrailingNewline(text), ownerOnly = true)
    }

    /**
     * Locates the top-level `refs:` line.
     * @return its index, -1 when absent, -2 when it carries a non-empty inline
     *         mapping (which this writer must not rewrite blindly).
     */
    private fun findRefsLine(lines: List<String>): Int {
        for (index in lines.indices) {
            val line = lines[index]
            if (line.startsWith("#")) continue
            if (!line.startsWith("refs")) continue
            val trimmed = line.trimEnd()
            if (!trimmed.startsWith("refs")) continue
            val afterColon = trimmed.removePrefix("refs").trimStart()
            if (!afterColon.startsWith(":")) continue
            val value = afterColon.removePrefix(":").trim()
            if (value.isEmpty() || value.startsWith("#")) return index
            if (value == "{}" || value == "null" || value == "~") return index
            return -2
        }
        return -1
    }

    private fun yamlSingleQuoted(value: String): String {
        val sanitized = value.replace("\r", " ").replace("\n", " ")
        return "'" + sanitized.replace("'", "''") + "'"
    }

    // ------------------------------------------------------------ summary

    private fun writeSummary(
        ctx: Context,
        home: File,
        providers: List<ProviderSpec>,
        warnings: MutableList<String>,
        failures: MutableList<String>,
    ) {
        val summary = JSONObject()
        summary.put("generator", "harness-mobile")
        summary.put("generatedAt", isoNow())
        summary.put("dshHome", home.absolutePath)
        val providerArray = JSONArray()
        for (provider in providers) {
            providerArray.put(
                JSONObject().apply {
                    put("id", provider.id)
                    put("displayName", provider.displayName)
                    put("kind", provider.kind.name)
                    put("api", provider.api)
                    put("baseURL", if (provider.baseURL.isBlank()) JSONObject.NULL else provider.baseURL)
                    put("apiKeyEnv", provider.apiKeyEnv ?: JSONObject.NULL)
                    put("models", provider.models.size)
                },
            )
        }
        summary.put("providers", providerArray)
        summary.put("files", JSONObject().apply {
            put("profilePatch", File(home, "$PROFILE_DIR/$PATCH_FILE").isFile)
            put("profileManifest", File(home, "$PROFILE_DIR/$PROFILE_MANIFEST").isFile)
            put("legacySettings", File(home, SETTINGS_FILE).isFile)
            put("credentials", File(home, CREDENTIALS_FILE).isFile)
            put("accountMarker", File(home, ACCOUNT_FILE).isFile)
        })
        val warningArray = JSONArray()
        for (warning in warnings) warningArray.put(warning)
        summary.put("warnings", warningArray)
        // Hard failures are persisted too: logcat is gone after a reboot, and the
        // next step after "логин не работает" is reading this file.
        val errorArray = JSONArray()
        for (failure in failures) errorArray.put(failure)
        summary.put("errors", errorArray)
        writeTextAtomic(File(home, SUMMARY_FILE), summary.toString(2) + "\n", ownerOnly = false)
    }

    private fun isoNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date())

    // ------------------------------------------------------------- helpers

    /**
     * `homeDir` is the spec's HOME (the host path mounted as guest `/home/dsh`),
     * so the harness home is `<homeDir>/.dsh`. [AppSettings.dshHome], when set,
     * is a `$DSH_HOME` value and takes precedence verbatim.
     */
    private fun resolveHome(ctx: Context, homeDir: String?, settingsHome: String?): File {
        val explicit = settingsHome?.trim().orEmpty()
        if (explicit.isNotEmpty()) return File(explicit)
        val hostHome = homeDir?.trim().orEmpty()
        if (hostHome.isNotEmpty()) return File(hostHome, DSH_HOME_DIR)
        return dshHome(ctx, null)
    }

    private fun ensureDir(dir: File) {
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            Log.w(TAG, "cannot create ${dir.absolutePath}")
        }
    }

    private fun readText(file: File): String = file.readText(Charsets.UTF_8)

    /**
     * Atomic replace: write a sibling temp file, fsync, rename over the target.
     * A harness watcher therefore sees one complete document, never a partial
     * write.
     *
     * [ownerOnly] means "this file must be mode 0600" (`.credentials.yaml`).
     * The mode is applied to the **temp** file and verified *before* the rename,
     * so a chmod that silently fails aborts the write and leaves the previous
     * file untouched. There is deliberately no fallback that writes the target
     * with the default umask: `dsh-credentials-local` refuses such a file, and
     * the resulting error looks exactly like a broken sign-in.
     */
    private fun writeTextAtomic(file: File, text: String, ownerOnly: Boolean) {
        val parent = file.parentFile
        if (parent != null) ensureDir(parent)
        val temp = File(parent, file.name + ".hm-tmp")
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.flush()
                try {
                    stream.fd.sync()
                } catch (t: Throwable) {
                    // fsync is best effort on some storage backends
                }
            }
            if (ownerOnly) enforceOwnerOnly(temp)
            if (!temp.renameTo(file)) {
                if (ownerOnly) {
                    throw IOException(
                        "не удалось атомарно заменить ${file.absolutePath}; " +
                            "прямая запись без проверенных 0600 запрещена",
                    )
                }
                file.writeText(text, Charsets.UTF_8)
                temp.delete()
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    /** chmod 0600, then verify it; throws when the mode cannot be confirmed. */
    private fun enforceOwnerOnly(file: File) {
        setOwnerOnly(file)
        val perms = runCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull()
        val problem = ownerOnlyProblem(perms)
        if (problem != null) {
            throw IOException("${file.name}: не удалось выставить 0600 — $problem")
        }
    }

    /**
     * Pure check used by [enforceOwnerOnly] and pinned by a unit test:
     * `null` when the permissions are exactly `rw-------`, otherwise a reason.
     * `null` permissions (no POSIX metadata) is a failure too: without readable
     * bits we cannot promise `dsh-credentials-local` will load the file.
     */
    internal fun ownerOnlyProblem(perms: Set<PosixFilePermission>?): String? {
        if (perms == null) return "права доступа не читаются (нет POSIX-метаданных)"
        val expected = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        if (perms == expected) return null
        return "получены ${PosixFilePermissions.toString(perms)}, ожидались rw-------"
    }

    /** Attempts chmod 0600; failures are not swallowed — [enforceOwnerOnly] verifies the result. */
    private fun setOwnerOnly(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }.onFailure { Log.w(TAG, "chmod 0600 for ${file.name} failed: ${it.javaClass.simpleName}") }
    }

    private fun ensureTrailingNewline(text: String): String {
        if (text.isEmpty()) return text
        return if (text.endsWith("\n")) text else "$text\n"
    }

    /** Outcome of scanning a document the app shares with the user. */
    internal sealed class GeneratedBlock {
        /** The document with the generated block (if any) removed; every other line is verbatim. */
        class Ok(val text: String) : GeneratedBlock()

        /** The marker pair is damaged; the caller must not rewrite the file. */
        class Damaged(val reason: String) : GeneratedBlock()
    }

    /**
     * Scans [text] for the generated block (any indent) and returns either the
     * document with the block removed or the reason it must not be touched.
     *
     * Three cases are refused, because in each of them the writer would have to
     * guess where app-owned content ends and the user's begins:
     *  - `BEGIN` with no `END` before EOF (the old code deleted everything to EOF);
     *  - `END` with no `BEGIN` — a half-written or hand-edited pair;
     *  - a second `BEGIN` while a block is still open.
     *
     * Nothing is lost in a refusal: the caller only reports and returns, so the file
     * keeps every line it had.
     */
    internal fun scanGeneratedBlock(text: String): GeneratedBlock {
        if (text.isEmpty()) return GeneratedBlock.Ok(text)
        val kept = ArrayList<String>()
        var inside = false
        var damaged: String? = null
        for (line in text.split("\n")) {
            val trimmed = line.trim()
            if (inside) {
                when (trimmed) {
                    END -> inside = false
                    BEGIN -> damaged = damaged ?: "внутри незакрытого блока встретился второй \"$BEGIN\""
                    else -> Unit
                }
                continue
            }
            when (trimmed) {
                BEGIN -> inside = true
                END -> damaged = damaged ?: "маркер \"$END\" без \"$BEGIN\""
                else -> kept.add(line)
            }
        }
        if (damaged == null && inside) damaged = "маркер \"$BEGIN\" без \"$END\""
        return if (damaged == null) {
            GeneratedBlock.Ok(kept.joinToString("\n"))
        } else {
            GeneratedBlock.Damaged(damaged)
        }
    }

    /**
     * [scanGeneratedBlock] as `String?`: `null` when the document is damaged.
     * Kept for callers and tests that only need the stripped text.
     */
    internal fun stripGeneratedLines(text: String): String? =
        (scanGeneratedBlock(text) as? GeneratedBlock.Ok)?.text
}