package dev.mshq.harness

import android.content.Intent
import android.provider.Settings
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import dev.mshq.harness.auth.AccountAuth
import dev.mshq.harness.providers.ConfigWriter
import dev.mshq.harness.providers.ProviderStore
import dev.mshq.harness.sandbox.Bootstrap
import dev.mshq.harness.sandbox.RootShell
import dev.mshq.harness.sandbox.Sandbox
import dev.mshq.harness.ui.SettingsSections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Native settings screen: four sections (filesystem scope, providers, account,
 * runtime) built entirely in Kotlin — this module ships no XML layouts.
 *
 * Rules that shaped the code:
 *  - every mutation goes through [SettingsStore] and is followed by
 *    [ConfigWriter.seed] so the config on disk matches what the UI shows;
 *  - everything that can touch the disk, `su` or the network (`Bootstrap.spec`,
 *    `Sandbox.plan`, `RootShell.state`, `AccountAuth.*`) runs on
 *    `Dispatchers.IO` inside `runCatching`: before the first bootstrap most of
 *    them throw, and the settings screen must still open;
 *  - programmatic view updates are wrapped in [binding] so listeners do not feed
 *    their own changes back into persistence.
 */
class SettingsActivity : AppCompatActivity() {

    private var settings: AppSettings = AppSettings()

    /** True while views are populated from state: suppresses listener callbacks. */
    private var binding = false

    private val allowedPaths: MutableList<String> = mutableListOf()
    private val deniedPaths: MutableList<String> = mutableListOf()
    private val providers: MutableList<ProviderSpec> = mutableListOf()

    // scope
    private lateinit var scopeGroup: RadioGroup
    private val modeButtons = LinkedHashMap<ScopeMode, RadioButton>()
    private lateinit var fullWarning: TextView
    private lateinit var allowedList: ListView
    private lateinit var deniedList: ListView
    private lateinit var allowedAdapter: SettingsSections.PathAdapter
    private lateinit var deniedAdapter: SettingsSections.PathAdapter
    private lateinit var allowedTitle: TextView
    private lateinit var deniedTitle: TextView
    private lateinit var allowedHint: TextView
    private lateinit var deniedHint: TextView
    private lateinit var addAllowed: MaterialButton
    private lateinit var addDenied: MaterialButton
    private lateinit var pickDir: MaterialButton
    private lateinit var rootSwitch: MaterialSwitch
    private lateinit var autoRootSwitch: MaterialSwitch
    private lateinit var scopeStatus: TextView

    // providers
    private lateinit var providerList: ListView
    private lateinit var providerAdapter: SettingsSections.ProviderAdapter
    private lateinit var providerHint: TextView

    // account
    private lateinit var accountStatus: TextView

    // runtime
    private lateinit var runtimeState: TextView
    private lateinit var runtimeRootfs: TextView
    private lateinit var runtimeHome: TextView
    private lateinit var runtimeRoot: TextView
    private lateinit var runtimeBattery: TextView
    private lateinit var keepAwakeSwitch: MaterialSwitch
    private lateinit var startOnBootSwitch: MaterialSwitch
    private lateinit var restartOnCrashSwitch: MaterialSwitch

    private lateinit var pickTree: ActivityResultLauncher<Uri?>

    /**
     * SAF grants this screen still holds: tree URI string -> resolved host path.
     *
     * The system allows at most 128 persistable grants per app and they survive a
     * reboot, so a grant must be released as soon as its path leaves the scope
     * (removed row, replaced pick) or the user signs out — otherwise a long-lived
     * install quietly eats the table. Grants for paths that are still configured are
     * kept on purpose: they are what lets a boot-started harness read a tree on a
     * removable volume without the user picking it again.
     *
     * Only grants taken in this process are known here; grants from an earlier
     * session cannot be released without their URI.
     */
    private val treeGrants = LinkedHashMap<String, String>()

    private val seedMutex = Mutex()
    private var seedJob: Job? = null

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Harness)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        settings = runCatching { SettingsStore.load(this) }.getOrElse { AppSettings() }
        allowedPaths.clear()
        allowedPaths.addAll(settings.scope.allowedPaths)
        deniedPaths.clear()
        deniedPaths.addAll(settings.scope.deniedPaths)
        providers.clear()
        runCatching { ProviderStore.load(this) }.getOrDefault(emptyList()).forEach { providers.add(it) }

        pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            onTreePicked(uri)
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_bg))
        }
        content.addView(buildHeader())

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(32))
        }
        body.addView(buildScopeSection())
        body.addView(SettingsSections.divider(this))
        body.addView(buildProvidersSection())
        body.addView(SettingsSections.divider(this))
        body.addView(buildAccountSection())
        body.addView(SettingsSections.divider(this))
        body.addView(buildRuntimeSection())

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                body,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        content.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        setContentView(content)
        applyInsets(content)
        bindAll()
        observeRuntimeState()
    }

    override fun onResume() {
        super.onResume()
        refreshVisibleRoots()
        refreshProviders()
        refreshAccountState()
        refreshRuntimeEnvironment()
    }

    // --------------------------------------------------------------------- header

    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), dp(8))
            setMinimumHeight(dp(56))
        }
        val back = TextView(this).apply {
            text = getString(R.string.settings_back)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_text))
            setPadding(dp(12), dp(2), dp(16), dp(2))
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.settings_title)
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = getString(R.string.settings_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_text))
        }
        row.addView(back)
        row.addView(title)
        return row
    }

    private fun applyInsets(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
    }

    // -------------------------------------------------------------- section: files

    private fun buildScopeSection(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(SettingsSections.sectionTitle(this, R.string.section_files_title))
        box.addView(SettingsSections.note(this, getString(R.string.scope_desc)))

        scopeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        for (mode in ScopeMode.values()) {
            val radio = RadioButton(this).apply {
                id = View.generateViewId()
                text = getString(modeLabelRes(mode))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_text))
                setPadding(0, dp(4), 0, dp(4))
            }
            modeButtons[mode] = radio
            scopeGroup.addView(radio)
        }
        scopeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (binding) return@setOnCheckedChangeListener
            val mode = modeButtons.entries.firstOrNull { it.value.id == checkedId }?.key
                ?: return@setOnCheckedChangeListener
            requestMode(mode)
        }
        box.addView(scopeGroup)

        fullWarning = SettingsSections.warning(this, getString(R.string.scope_full_warning))
        box.addView(fullWarning)

        allowedTitle = SettingsSections.label(this, getString(R.string.scope_allowed_title))
        box.addView(allowedTitle)
        allowedList = ListView(this)
        SettingsSections.styleList(this, allowedList)
        allowedAdapter = SettingsSections.PathAdapter(this, allowedPaths) { index ->
            removePath(denied = false, index = index)
        }
        allowedList.adapter = allowedAdapter
        box.addView(allowedList)
        allowedHint = SettingsSections.note(this, getString(R.string.scope_no_paths))
        box.addView(allowedHint)
        addAllowed = SettingsSections.button(this, getString(R.string.scope_add_path), outlined = true) {
            addPathDialog(denied = false)
        }
        box.addView(addAllowed)

        deniedTitle = SettingsSections.label(this, getString(R.string.scope_denied_title))
        box.addView(deniedTitle)
        deniedList = ListView(this)
        SettingsSections.styleList(this, deniedList)
        deniedAdapter = SettingsSections.PathAdapter(this, deniedPaths) { index ->
            removePath(denied = true, index = index)
        }
        deniedList.adapter = deniedAdapter
        box.addView(deniedList)
        deniedHint = SettingsSections.note(this, getString(R.string.scope_no_paths))
        box.addView(deniedHint)
        addDenied = SettingsSections.button(this, getString(R.string.scope_add_path), outlined = true) {
            addPathDialog(denied = true)
        }
        box.addView(addDenied)

        pickDir = SettingsSections.button(this, getString(R.string.scope_pick_dir), outlined = true) {
            runCatching { pickTree.launch(null) }.onFailure {
                HarnessBus.appendLog("settings: document tree picker failed: ${it.message}")
            }
        }
        box.addView(pickDir)

        rootSwitch = MaterialSwitch(this).apply {
            setText(R.string.scope_root)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_text))
            setPadding(0, dp(10), 0, 0)
        }
        rootSwitch.setOnCheckedChangeListener { _, checked ->
            if (binding) return@setOnCheckedChangeListener
            onRootToggled(checked)
        }
        box.addView(rootSwitch)
        box.addView(SettingsSections.note(this, getString(R.string.scope_root_hint)))

        autoRootSwitch = MaterialSwitch(this).apply {
            setText(R.string.scope_auto_root)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_text))
            setPadding(0, dp(10), 0, 0)
        }
        autoRootSwitch.setOnCheckedChangeListener { _, checked ->
            if (binding) return@setOnCheckedChangeListener
            persist { current -> current.copy(autoRootFallback = checked) }
        }
        box.addView(autoRootSwitch)
        box.addView(SettingsSections.note(this, getString(R.string.scope_auto_root_hint)))

        scopeStatus = SettingsSections.status(this)
        box.addView(scopeStatus)
        return box
    }

    private fun modeLabelRes(mode: ScopeMode): Int = when (mode) {
        ScopeMode.SDCARD -> R.string.scope_mode_sdcard
        ScopeMode.FULL -> R.string.scope_mode_full
        ScopeMode.WHITELIST -> R.string.scope_mode_whitelist
        ScopeMode.BLACKLIST -> R.string.scope_mode_blacklist
        ScopeMode.SINGLE_DIR -> R.string.scope_mode_single
    }

    private fun requestMode(mode: ScopeMode) {
        if (mode == settings.scope.mode) return
        if (mode != ScopeMode.FULL) {
            persistScope { copy(mode = mode) }
            applyScopeToViews()
            refreshVisibleRoots()
            return
        }
        SettingsSections.confirm(
            this,
            getString(R.string.scope_full_title),
            getString(R.string.scope_full_message),
            onConfirm = {
                persistScope { copy(mode = ScopeMode.FULL) }
                applyScopeToViews()
                refreshVisibleRoots()
            },
            onCancel = { applyScopeToViews() },
        )
    }

    private fun applyScopeToViews() {
        binding = true
        try {
            modeButtons[settings.scope.mode]?.isChecked = true
            rootSwitch.isChecked = settings.scope.rootEnabled
            autoRootSwitch.isChecked = settings.autoRootFallback
        } finally {
            binding = false
        }
        updateScopeVisibility()
    }

    private fun updateScopeVisibility() {
        val mode = settings.scope.mode
        fullWarning.visibility = if (mode == ScopeMode.FULL) View.VISIBLE else View.GONE
        val allowedActive = mode == ScopeMode.WHITELIST || mode == ScopeMode.SINGLE_DIR
        val deniedActive = mode == ScopeMode.BLACKLIST
        updatePathBlock(allowedTitle, allowedList, allowedHint, addAllowed, allowedActive, allowedPaths.size)
        updatePathBlock(deniedTitle, deniedList, deniedHint, addDenied, deniedActive, deniedPaths.size)
        pickDir.isEnabled = allowedActive || deniedActive
        pickDir.alpha = if (pickDir.isEnabled) 1f else 0.4f
    }

    private fun updatePathBlock(
        title: TextView,
        list: ListView,
        hint: TextView,
        addButton: MaterialButton,
        active: Boolean,
        count: Int,
    ) {
        val alpha = if (active) 1f else 0.4f
        title.alpha = alpha
        list.alpha = alpha
        addButton.alpha = alpha
        addButton.isEnabled = active
        list.isEnabled = active
        hint.alpha = if (active) 1f else 0.55f
        hint.text = if (active) {
            getString(R.string.scope_no_paths)
        } else {
            getString(R.string.scope_list_inactive)
        }
        hint.visibility = if (!active || count == 0) View.VISIBLE else View.GONE
    }

    private fun onRootToggled(enabled: Boolean) {
        if (!enabled) {
            persistScope { copy(rootEnabled = false) }
            refreshVisibleRoots()
            refreshRuntimeEnvironment()
            return
        }
        rootSwitch.isEnabled = false
        lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) {
                runCatching { RootShell.state(this@SettingsActivity) }
                    .getOrElse { RootState.Unknown }
            }
            rootSwitch.isEnabled = true
            when (state) {
                is RootState.Available -> {
                    persistScope { copy(rootEnabled = true) }
                    SettingsSections.toast(this@SettingsActivity, getString(R.string.scope_root_available))
                }
                is RootState.Denied -> {
                    revertRootSwitch()
                    SettingsSections.alert(
                        this@SettingsActivity,
                        getString(R.string.root_denied_title),
                        getString(R.string.root_denied_message) + "\n\n" + state.reason,
                    )
                }
                RootState.Unknown -> {
                    revertRootSwitch()
                    SettingsSections.toast(this@SettingsActivity, getString(R.string.scope_root_unknown))
                }
            }
            updateScopeVisibility()
            refreshVisibleRoots()
            refreshRuntimeEnvironment()
        }
    }

    private fun revertRootSwitch() {
        binding = true
        try {
            rootSwitch.isChecked = false
        } finally {
            binding = false
        }
    }

    private fun addPathDialog(denied: Boolean) {
        SettingsSections.textInputDialog(
            this,
            getString(R.string.scope_add_path_title),
            getString(R.string.scope_path_hint),
        ) { raw ->
            addPath(denied, raw)
        }
    }

    private fun addPath(denied: Boolean, raw: String) {
        val path = SettingsSections.normalizePath(raw, SettingsSections.forbiddenRoots(this))
        if (path == null) {
            SettingsSections.toast(this, getString(R.string.scope_path_invalid))
            return
        }
        val target = if (denied) deniedPaths else allowedPaths
        if (target.none { it == path }) target.add(path)
        persistPathLists()
        SettingsSections.toast(this, getString(R.string.scope_path_added))
    }

    private fun removePath(denied: Boolean, index: Int) {
        val target = if (denied) deniedPaths else allowedPaths
        if (index !in target.indices) return
        target.removeAt(index)
        persistPathLists()
        SettingsSections.toast(this, getString(R.string.scope_path_removed))
    }

    private fun persistPathLists() {
        persistScope {
            copy(allowedPaths = allowedPaths.toList(), deniedPaths = deniedPaths.toList())
        }
        allowedAdapter.notifyDataSetChanged()
        deniedAdapter.notifyDataSetChanged()
        updateScopeVisibility()
        SettingsSections.fitList(allowedList, LIST_ROWS)
        SettingsSections.fitList(deniedList, LIST_ROWS)
        refreshVisibleRoots()
        // A removed/replaced path must not keep its SAF grant alive.
        releaseStaleTreeGrants()
    }

    private fun onTreePicked(uri: Uri?) {
        if (uri == null) return
        val path = SettingsSections.resolveTreePath(uri)
        if (path == null) {
            SettingsSections.toast(this, getString(R.string.scope_path_invalid))
            return
        }
        val key = uri.toString()
        val taken = runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess
        if (taken) treeGrants[key] = path
        addPath(denied = settings.scope.mode == ScopeMode.BLACKLIST, raw = path)
        // addPath -> persistPathLists -> releaseStaleTreeGrants(), and a path the user
        // just picked is in the saved list, so its own grant survives.
    }

    /**
     * Releases the SAF grants held for paths that are no longer in either scope list.
     * Called after every path-list write, so removal and "pick another folder" both
     * free the old grant.
     */
    private fun releaseStaleTreeGrants() {
        val live = (allowedPaths + deniedPaths).toSet()
        for ((key, path) in treeGrants.toList()) {
            if (path in live) continue
            treeGrants.remove(key)
            runCatching {
                contentResolver.releasePersistableUriPermission(
                    Uri.parse(key),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }.onFailure {
                HarnessBus.appendLog("settings: release SAF grant failed: ${it.message}")
            }
        }
    }

    /** Releases every grant this screen holds; used when signing out. */
    private fun releaseAllTreeGrants() {
        for (key in treeGrants.keys.toList()) {
            treeGrants.remove(key)
            runCatching {
                contentResolver.releasePersistableUriPermission(
                    Uri.parse(key),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
    }

    private fun refreshVisibleRoots() {
        scopeStatus.text = getString(R.string.shell_state_unknown)
        val snapshot = settings
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    val spec = Bootstrap.spec(this@SettingsActivity)
                    val plan = Sandbox.plan(this@SettingsActivity, snapshot, spec)
                    buildString {
                        append(getString(R.string.scope_visible_count, plan.visibleRoots.size))
                        val shown = plan.visibleRoots.take(6)
                        if (shown.isNotEmpty()) {
                            for (root in shown) append('\n').append(root)
                            if (plan.visibleRoots.size > shown.size) append("\n…")
                        }
                        if (plan.suWrapped) append('\n').append(getString(R.string.scope_root_mode))
                        for (warning in plan.warnings.take(2)) append('\n').append(warning)
                    }
                }.getOrElse {
                    getString(R.string.scope_visible_error, it.message ?: it.javaClass.simpleName)
                }
            }
            scopeStatus.text = text
        }
    }

    // ---------------------------------------------------------- section: providers

    private fun buildProvidersSection(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(SettingsSections.sectionTitle(this, R.string.section_providers_title))
        box.addView(SettingsSections.note(this, getString(R.string.providers_desc)))
        // Review 2.2: whatever the UI says about keys and sign-in tokens, they
        // physically sit in the harness $HOME inside the rootfs, which the guest
        // process (root in FULL/root mode) can read. Say it where providers are edited.
        box.addView(SettingsSections.note(this, getString(R.string.providers_secrets_warning)))

        providerList = ListView(this)
        SettingsSections.styleList(this, providerList)
        providerAdapter = SettingsSections.ProviderAdapter(this, providers)
        providerList.adapter = providerAdapter
        providerList.setOnItemClickListener { _, _, position, _ ->
            providers.getOrNull(position)?.let { showProviderDialog(it) }
        }
        providerList.setOnItemLongClickListener { _, _, position, _ ->
            showProviderRowMenu(position)
            true
        }
        box.addView(providerList)
        providerHint = SettingsSections.note(this, getString(R.string.providers_empty))
        box.addView(providerHint)
        box.addView(SettingsSections.button(this, getString(R.string.providers_add)) {
            showProviderDialog(null)
        })
        box.addView(
            SettingsSections.button(this, getString(R.string.providers_defaults), outlined = true) {
                restoreDefaults()
            },
        )
        box.addView(
            SettingsSections.button(this, getString(R.string.providers_clear_secrets_action), outlined = true) {
                confirmClearProviderKeys()
            },
        )
        return box
    }

    /**
     * Deletes every saved provider key. Explicitly user-initiated: signing out does
     * not do this by itself (see [confirmSignOut]), and provider rows stay — only the
     * secrets go. Re-seeds afterwards so the generated block in `.credentials.yaml`
     * stops carrying values that no longer exist.
     */
    private fun confirmClearProviderKeys() {
        SettingsSections.confirm(
            this,
            getString(R.string.providers_clear_secrets_action),
            getString(R.string.providers_clear_secrets_ask),
            positive = getString(R.string.action_delete),
            onConfirm = {
                ProviderStore.clearSecrets(this)
                // Rewrites .credentials.yaml without the deleted keys.
                seedConfig()
                SettingsSections.toast(this, getString(R.string.providers_clear_secrets_done))
            },
        )
    }

    private fun refreshProviders() {
        providerAdapter.notifyDataSetChanged()
        providerHint.visibility = if (providers.isEmpty()) View.VISIBLE else View.GONE
        SettingsSections.fitList(providerList, LIST_ROWS)
    }

    private fun showProviderRowMenu(position: Int) {
        val provider = providers.getOrNull(position) ?: return
        val options = arrayOf(
            getString(R.string.provider_menu_edit),
            getString(R.string.action_delete),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(provider.displayName.ifBlank { provider.id })
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showProviderDialog(provider)
                    else -> confirmProviderDelete(provider)
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showProviderDialog(initial: ProviderSpec?) {
        val existingIds = providers.map { it.id }.toSet()
        SettingsSections.providerDialog(this, initial, existingIds) { spec ->
            val index = providers.indexOfFirst { it.id == (initial?.id ?: spec.id) }
            if (index >= 0) providers[index] = spec else providers.add(spec)
            persistProviders()
            SettingsSections.toast(this, getString(R.string.provider_saved))
        }
    }

    private fun confirmProviderDelete(provider: ProviderSpec) {
        SettingsSections.confirm(
            this,
            getString(R.string.provider_delete_title),
            getString(R.string.provider_delete_message),
            positive = getString(R.string.action_delete),
            onConfirm = {
                providers.removeAll { it.id == provider.id }
                persistProviders()
                SettingsSections.toast(this, getString(R.string.provider_deleted))
            },
        )
    }

    private fun persistProviders() {
        val list = providers.toList()
        runCatching { ProviderStore.save(this, list) }.onFailure {
            HarnessBus.appendLog("settings: provider save failed: ${it.message}")
        }
        persist { it.copy(providers = list) }
        refreshProviders()
    }

    private fun restoreDefaults() {
        val defaults = runCatching { ProviderStore.defaults(this) }.getOrElse { emptyList() }
        providers.clear()
        providers.addAll(defaults)
        persistProviders()
        SettingsSections.toast(this, getString(R.string.provider_defaults_done))
    }

    // ----------------------------------------------------------- section: account

    private fun buildAccountSection(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(SettingsSections.sectionTitle(this, R.string.account_title))
        box.addView(SettingsSections.note(this, getString(R.string.account_replace_key)))
        accountStatus = SettingsSections.status(this)
        box.addView(accountStatus)
        box.addView(SettingsSections.button(this, getString(R.string.account_sign_in)) {
            signIn()
        })
        box.addView(
            SettingsSections.button(this, getString(R.string.account_sign_out), outlined = true) {
                confirmSignOut()
            },
        )
        return box
    }

    private fun refreshAccountState() {
        lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) {
                runCatching { AccountAuth.state(this@SettingsActivity) }.getOrNull()
            }
            accountStatus.text = when (state) {
                null -> getString(R.string.account_state_unknown)
                AuthState.SignedOut -> getString(R.string.account_state_signed_out)
                is AuthState.SigningIn -> getString(R.string.account_state_signing_in, state.url)
                is AuthState.SignedIn -> getString(
                    R.string.account_state_signed_in,
                    state.account ?: "—",
                )
                is AuthState.Error -> getString(R.string.account_state_error, state.message)
            }
        }
    }

    private fun signIn() {
        accountStatus.text = getString(R.string.account_state_signing_in, "…")
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val url = AccountAuth.begin(this@SettingsActivity)
                    url.ifBlank {
                        (AccountAuth.state(this@SettingsActivity) as? AuthState.SigningIn)
                            ?.url
                            .orEmpty()
                    }
                }
            }
            val url = outcome.getOrNull().orEmpty()
            if (url.isBlank()) {
                val reason = outcome.exceptionOrNull()?.message
                SettingsSections.toast(
                    this@SettingsActivity,
                    getString(
                        R.string.account_sign_in_failed,
                        reason?.takeIf { it.isNotBlank() }
                            ?: getString(R.string.account_state_unknown),
                    ),
                )
                refreshAccountState()
                return@launch
            }
            openInBrowser(url)
            refreshAccountState()
        }
    }

    /**
     * Sign-out is destructive-ish (the account grant and the app artifacts go away),
     * so it asks first. Provider keys are *not* deleted by signing out — they belong
     * to provider rows, not to the account — but the dialog offers it explicitly, with
     * the checkbox starting unchecked.
     */
    private fun confirmSignOut() {
        SettingsSections.confirmWithOption(
            this,
            title = getString(R.string.signout_ask_title),
            message = getString(R.string.signout_ask_message),
            optionText = getString(R.string.signout_ask_keys),
            optionChecked = false,
            positive = getString(R.string.account_sign_out),
            onConfirm = { deleteSecrets -> signOut(deleteSecrets) },
        )
    }

    private fun signOut(deleteSecrets: Boolean) {
        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    AccountAuth.signOut(this@SettingsActivity)
                    if (deleteSecrets) {
                        ProviderStore.clearSecrets(this@SettingsActivity)
                        // Re-seed: the generated block in .credentials.yaml pointed at the
                        // keys that just disappeared, so it has to be rewritten now, not
                        // on the next settings change.
                        ConfigWriter.seed(
                            this@SettingsActivity,
                            SettingsStore.load(this@SettingsActivity),
                            Bootstrap.spec(this@SettingsActivity).homeDir,
                        ).let { report ->
                            if (!report.ok) {
                                HarnessBus.appendLog("settings: sign-out reseed: ${report.text()}")
                            }
                        }
                    }
                }.exceptionOrNull()
            }
            if (error == null) {
                // The harness is signed out and stopped; nothing needs the SAF grants.
                releaseAllTreeGrants()
                SettingsSections.toast(this@SettingsActivity, getString(R.string.account_signed_out))
                if (deleteSecrets) {
                    SettingsSections.toast(this@SettingsActivity, getString(R.string.providers_clear_secrets_done))
                }
            } else {
                SettingsSections.toast(
                    this@SettingsActivity,
                    getString(
                        R.string.account_state_error,
                        error.message ?: error.javaClass.simpleName,
                    ),
                )
            }
            refreshAccountState()
            refreshProviders()
        }
    }

    /**
     * Opens the auth URL. Chrome Custom Tabs would be nicer but androidx.browser is
     * not a dependency, so this is a plain ACTION_VIEW with a Chrome preference.
     */
    private fun openInBrowser(url: String) {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val chrome = Intent(view).setPackage("com.android.chrome")
        val chromeAvailable = runCatching {
            packageManager.queryIntentActivities(chrome, 0)
        }.getOrNull().orEmpty().isNotEmpty()
        val target = if (chromeAvailable) chrome else view
        runCatching { startActivity(target) }.onFailure {
            SettingsSections.toast(this, getString(R.string.account_no_browser))
        }
    }

    // ----------------------------------------------------------- section: runtime

    private fun buildRuntimeSection(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(SettingsSections.sectionTitle(this, R.string.section_runtime_title))

        runtimeState = SettingsSections.status(
            this,
            getString(R.string.runtime_state, getString(R.string.boot_state_stopped)),
        )
        box.addView(runtimeState)

        val (dshRow, dshValue) = SettingsSections.infoRow(
            this,
            getString(R.string.runtime_dsh_version),
        )
        dshValue.text = BuildConfig.DSH_VERSION
        box.addView(dshRow)

        val (nodeRow, nodeValue) = SettingsSections.infoRow(
            this,
            getString(R.string.runtime_node_version),
        )
        nodeValue.text = BuildConfig.NODE_VERSION
        box.addView(nodeRow)

        val (rootfsRow, rootfsValue) = SettingsSections.infoRow(
            this,
            getString(R.string.runtime_rootfs),
        )
        runtimeRootfs = rootfsValue
        box.addView(rootfsRow)

        val (homeRow, homeValue) = SettingsSections.infoRow(
            this,
            getString(R.string.runtime_home),
        )
        runtimeHome = homeValue
        box.addView(homeRow)

        val (rootRow, rootValue) = SettingsSections.infoRow(
            this,
            getString(R.string.runtime_root),
        )
        rootValue.text = getString(R.string.runtime_root_unknown)
        runtimeRoot = rootValue
        box.addView(rootRow)

        box.addView(SettingsSections.button(this, getString(R.string.runtime_start)) {
            HarnessControl.start(this)
        })
        box.addView(SettingsSections.button(this, getString(R.string.runtime_stop), outlined = true) {
            HarnessControl.stop(this)
        })
        box.addView(
            SettingsSections.button(this, getString(R.string.runtime_restart), outlined = true) {
                HarnessControl.restart(this)
            },
        )
        box.addView(SettingsSections.button(this, getString(R.string.runtime_log_open), outlined = true) {
            showLogDialog()
        })
        box.addView(
            SettingsSections.button(this, getString(R.string.runtime_reset_env), outlined = true) {
                confirmReset()
            },
        )

        keepAwakeSwitch = MaterialSwitch(this).apply {
            setText(R.string.runtime_keep_awake)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_text))
            setPadding(0, dp(10), 0, 0)
        }
        keepAwakeSwitch.setOnCheckedChangeListener { _, checked ->
            if (binding) return@setOnCheckedChangeListener
            persist { it.copy(keepAwake = checked) }
        }
        box.addView(keepAwakeSwitch)

        startOnBootSwitch = MaterialSwitch(this).apply {
            setText(R.string.runtime_start_boot)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_text))
            setPadding(0, dp(6), 0, 0)
        }
        startOnBootSwitch.setOnCheckedChangeListener { _, checked ->
            if (binding) return@setOnCheckedChangeListener
            persist { it.copy(startOnBoot = checked) }
        }
        box.addView(startOnBootSwitch)

        restartOnCrashSwitch = MaterialSwitch(this).apply {
            // TODO(P2-10): move these literals to strings.xml (owned by service-settings).
            text = "Перезапускать после сбоя"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.harness_text))
            setPadding(0, dp(6), 0, 0)
        }
        restartOnCrashSwitch.setOnCheckedChangeListener { _, checked ->
            if (binding) return@setOnCheckedChangeListener
            // HarnessService answers START_STICKY only while this flag is on
            // (HarnessService.kt:134), so the value must land before the next crash.
            HarnessControl.setRestartOnCrash(this, checked)
        }
        box.addView(restartOnCrashSwitch)
        box.addView(
            SettingsSections.note(
                this,
                "Выключите, если падение должно просто останавливать харнесс, а не поднимать его заново. " +
                    "С включённым флагом цикл падений ограничивается счётчиком сервиса.",
            ),
        )

        val (batteryRow, batteryValue) = SettingsSections.infoRow(this, "Батарея")
        runtimeBattery = batteryValue
        box.addView(batteryRow)
        box.addView(
            SettingsSections.button(this, "Не оптимизировать батарею", outlined = true) {
                val opened = HarnessControl.requestIgnoreBatteryOptimizations(this)
                if (!opened) {
                    SettingsSections.toast(
                        this,
                        "Системный экран батареи недоступен на этой прошивке — " +
                            "включите исключение вручную в настройках Android",
                    )
                }
                refreshBatteryState()
            },
        )
        box.addView(
            SettingsSections.note(
                this,
                "Android может усыплять приложение и обрывать харнесс. Разрешите работу " +
                    "без оптимизации батареи — состояние выше обновляется по возвращении с системного экрана.",
            ),
        )
        box.addView(
            SettingsSections.note(
                this,
                "На Xiaomi/Huawei/OPPO/vivo/Samsung дополнительно включите автозапуск и снимите " +
                    "ограничение фоновой активности: Doze-исключения там действуют не полностью.",
            ),
        )
        refreshBatteryState()
        return box
    }

    private fun refreshBatteryState() {
        // TODO(P2-10): strings.xml.
        runtimeBattery.text = if (HarnessControl.isIgnoringBatteryOptimizations(this)) {
            "без ограничений"
        } else {
            "система ограничивает"
        }
    }

    private fun observeRuntimeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                HarnessBus.state.collect { state ->
                    runtimeState.text = getString(R.string.runtime_state, stateLabel(state))
                }
            }
        }
    }

    private fun stateLabel(state: HarnessState): String = when (state) {
        HarnessState.Stopped -> getString(R.string.boot_state_stopped)
        is HarnessState.Bootstrapping -> getString(R.string.boot_state_preparing) +
            " · " + (state.progress * 100).toInt() + "% · " + state.step
        is HarnessState.Starting -> getString(R.string.boot_state_starting) + " · pid " + state.pid
        is HarnessState.Running -> getString(R.string.boot_state_running) + " · pid " + state.pid
        is HarnessState.Failed -> getString(R.string.boot_state_failed) + ": " + state.message
    }

    private fun showLogDialog() {
        val lines = runCatching { HarnessBus.tail(300) }.getOrDefault(emptyList())
        val text = if (lines.isEmpty()) {
            getString(R.string.runtime_log_empty)
        } else {
            lines.joinToString("\n")
        }
        SettingsSections.textDialog(this, R.string.runtime_log_title, text)
    }

    private fun confirmReset() {
        SettingsSections.confirm(
            this,
            getString(R.string.runtime_reset_title),
            getString(R.string.runtime_reset_confirm),
            positive = getString(R.string.action_delete),
            onConfirm = { resetEnvironment() },
        )
    }

    private fun resetEnvironment() {
        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { Bootstrap.reset(this@SettingsActivity) }.exceptionOrNull()
            }
            if (error == null) {
                SettingsSections.toast(
                    this@SettingsActivity,
                    getString(R.string.runtime_reset_done),
                )
            } else {
                SettingsSections.toast(
                    this@SettingsActivity,
                    getString(
                        R.string.runtime_reset_failed,
                        error.message ?: error.javaClass.simpleName,
                    ),
                )
            }
            refreshRuntimeEnvironment()
        }
    }

    private fun refreshRuntimeEnvironment() {
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching {
                    // Primes the main-thread mirror HarnessService reads on restart.
                    ServicePrefs.prime(this@SettingsActivity)
                    val spec = Bootstrap.spec(this@SettingsActivity)
                    val root = runCatching { RootShell.state(this@SettingsActivity) }
                        .getOrElse { RootState.Unknown }
                    Triple(spec.rootfsDir, spec.homeDir, root)
                }.getOrNull()
            }
            if (info == null) {
                runtimeRootfs.text = getString(R.string.runtime_unavailable)
                runtimeHome.text = getString(R.string.runtime_unavailable)
                runtimeRoot.text = getString(R.string.runtime_root_unknown)
            } else {
                runtimeRootfs.text = info.first
                runtimeHome.text = info.second
                runtimeRoot.text = when (info.third) {
                    is RootState.Available -> getString(R.string.runtime_root_yes)
                    is RootState.Denied -> getString(R.string.runtime_root_no)
                    RootState.Unknown -> getString(R.string.runtime_root_unknown)
                }
            }
            // The user may have just come back from the system battery / crash settings.
            refreshBatteryState()
            binding = true
            try {
                restartOnCrashSwitch.isChecked = ServicePrefs.restartOnCrashCached()
            } finally {
                binding = false
            }
        }
    }

    // ---------------------------------------------------------------- state I/O

    private fun bindAll() {
        binding = true
        try {
            modeButtons[settings.scope.mode]?.isChecked = true
            rootSwitch.isChecked = settings.scope.rootEnabled
            autoRootSwitch.isChecked = settings.autoRootFallback
            keepAwakeSwitch.isChecked = settings.keepAwake
            startOnBootSwitch.isChecked = settings.startOnBoot
            restartOnCrashSwitch.isChecked = ServicePrefs.restartOnCrashCached()
        } finally {
            binding = false
        }
        updateScopeVisibility()
        refreshProviders()
        SettingsSections.fitList(allowedList, LIST_ROWS)
        SettingsSections.fitList(deniedList, LIST_ROWS)
    }

    /**
     * Persists through [SettingsStore.update] and then re-seeds the harness config
     * through [ConfigWriter] so what runs on disk matches the screen.
     *
     * The block is applied **inside** [SettingsStore.update], i.e. to the value read
     * under the store's lock, not to the in-memory snapshot this screen happens to
     * hold. That is what makes the read-modify-write atomic when the WebView bridge
     * or the service writes at the same moment: a block computed from a stale
     * snapshot and then written back would silently drop the other writer's change.
     */
    private fun persist(block: (AppSettings) -> AppSettings) {
        var failure: Throwable? = null
        val next = SettingsStore.update(this) { current ->
            runCatching { block(current) }.getOrElse { t ->
                failure = t
                current
            }
        }
        if (failure != null) return
        settings = next
        seedConfig()
    }

    private fun persistScope(block: ScopeConfig.() -> ScopeConfig) {
        val before = settings.scope.mode
        persist { current -> current.copy(scope = current.scope.block()) }
        val after = settings.scope.mode
        if (after != before && after != ScopeMode.SDCARD) promptAllFilesAccess()
    }

    /**
     * Broad scope on a scoped-storage platform needs `MANAGE_EXTERNAL_STORAGE`.
     *
     * The guest under root reads the bind mount as uid 0 and does not care, but the
     * non-root fallback and every host-side preview does. The app cannot grant it, only
     * open the right system screen, so the user gets the choice here instead of
     * wondering why `/storage/emulated/0` is empty.
     */
    private fun promptAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (Environment.isExternalStorageManager()) return
        SettingsSections.confirm(
            this,
            getString(R.string.storage_all_files_title),
            getString(R.string.storage_all_files_message),
            positive = getString(R.string.storage_all_files_open),
            onConfirm = {
                val direct = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    .setData(Uri.parse("package:$packageName"))
                if (runCatching { startActivity(direct) }.isFailure) {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
            },
        )
    }

    /**
     * Debounced off-main ConfigWriter.seed. The mutex serialises the writes because
     * two quick saves must not interleave inside the generated config files.
     */
    private fun seedConfig() {
        val snapshot = settings
        seedJob?.cancel()
        seedJob = lifecycleScope.launch {
            delay(120)
            val error = withContext(Dispatchers.IO) {
                seedMutex.withLock {
                    runCatching {
                        val spec = Bootstrap.spec(this@SettingsActivity)
                        ConfigWriter.seed(this@SettingsActivity, snapshot, spec.homeDir)
                    }
                        // A report that is not ok means the write was refused (a damaged
                        // generated block is never overwritten); without this the only trace
                        // would be inside harness-mobile.json.
                        .onSuccess { report ->
                            if (!report.ok) {
                                HarnessBus.appendLog("settings: config seed: ${report.text()}")
                            }
                        }
                        .exceptionOrNull()
                }
            }
            if (error != null) {
                HarnessBus.appendLog("settings: config seed failed: ${error.message}")
            }
        }
    }

    private fun dp(value: Int): Int = SettingsSections.dp(this, value)

    private companion object {
        /**
         * Rows a list shows before it scrolls internally. Deliberately generous:
         * a ListView nested in a ScrollView scrolls poorly, so normal lists grow
         * and the page itself scrolls instead.
         */
        private const val LIST_ROWS = 30
    }
}
