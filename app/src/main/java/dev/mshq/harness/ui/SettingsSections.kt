package dev.mshq.harness.ui

import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.provider.DocumentsContract
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.mshq.harness.ModelSpec
import dev.mshq.harness.ProviderKind
import dev.mshq.harness.ProviderSpec
import dev.mshq.harness.R
import dev.mshq.harness.providers.ConfigWriter
import java.io.File

/**
 * Programmatic Material 3 building blocks for [dev.mshq.harness.SettingsActivity].
 *
 * The settings screen is built entirely in Kotlin (there are no XML layouts in this
 * module), so every reusable visual piece lives here: section headers, labelled
 * fields, dialogs, list adapters and the provider form. The activity keeps only
 * state, persistence and background work.
 */
object SettingsSections {

    // ------------------------------------------------------------- geometry

    fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------- text bits

    /**
     * Section header. Styled here rather than through a theme style: the old
     * `HarnessSectionTitle` style was removed with the rest of the dead XML styles.
     */
    fun sectionTitle(ctx: Context, titleRes: Int): TextView = sectionTitle(ctx, ctx.getString(titleRes))

    fun sectionTitle(ctx: Context, text: CharSequence): TextView = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ContextCompat.getColor(ctx, R.color.harness_accent))
        letterSpacing = 0.03f
        setPadding(0, dp(ctx, 18), 0, dp(ctx, 6))
    }

    /** Normal explanatory paragraph. */
    fun body(ctx: Context, text: CharSequence): TextView = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(ContextCompat.getColor(ctx, R.color.harness_text))
        setPadding(0, 0, 0, dp(ctx, 6))
    }

    /** Small dimmed caption. */
    fun note(ctx: Context, text: CharSequence): TextView = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(ContextCompat.getColor(ctx, R.color.harness_text_dim))
        setPadding(0, 0, 0, dp(ctx, 4))
    }

    /** Field group label ("Разрешённые пути"). */
    fun label(ctx: Context, text: CharSequence): TextView = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(ContextCompat.getColor(ctx, R.color.harness_text_dim))
        setPadding(0, dp(ctx, 10), 0, dp(ctx, 4))
    }

    /** Red warning line (FULL mode, failures). */
    fun warning(ctx: Context, text: CharSequence): TextView = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(ContextCompat.getColor(ctx, R.color.harness_danger))
        setPadding(0, dp(ctx, 4), 0, dp(ctx, 6))
    }

    fun status(ctx: Context, text: CharSequence = ""): TextView = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(ContextCompat.getColor(ctx, R.color.harness_text_dim))
        setPadding(0, dp(ctx, 6), 0, dp(ctx, 2))
    }

    fun divider(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(ContextCompat.getColor(ctx, R.color.harness_divider))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(ctx, 1),
        ).apply { topMargin = dp(ctx, 14); bottomMargin = dp(ctx, 4) }
    }

    // ----------------------------------------------------------------- buttons

    fun button(
        ctx: Context,
        text: CharSequence,
        outlined: Boolean = false,
        onClick: () -> Unit,
    ): MaterialButton {
        val button = MaterialButton(ctx)
        button.text = text
        button.isAllCaps = false
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        button.setMinimumHeight(dp(ctx, 40))
        if (outlined) {
            button.setBackgroundColor(Color.TRANSPARENT)
            button.setTextColor(ContextCompat.getColor(ctx, R.color.harness_accent))
            button.setStrokeWidth(dp(ctx, 1))
            button.setStrokeColor(
                android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, R.color.harness_accent),
                ),
            )
            button.elevation = 0f
        }
        button.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(ctx, 6)
            bottomMargin = dp(ctx, 2)
        }
        button.setOnClickListener { onClick() }
        return button
    }

    // ------------------------------------------------------------ input fields

    /**
     * One Material text field. The activity reads it back with [textOf], which
     * also trims — dialog code should never touch the raw EditText.
     */
    fun textField(
        ctx: Context,
        hint: String,
        value: String? = null,
        multiline: Boolean = false,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        helper: String? = null,
    ): TextInputLayout {
        val layout = TextInputLayout(ctx)
        layout.hint = hint
        if (!helper.isNullOrBlank()) layout.setHelperText(helper)
        val edit = TextInputEditText(ctx)
        edit.inputType = if (multiline) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        } else {
            inputType
        }
        edit.setText(value.orEmpty())
        if (multiline) {
            edit.setMinLines(3)
            edit.gravity = Gravity.TOP or Gravity.START
            edit.setHorizontallyScrolling(false)
        }
        layout.addView(
            edit,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        layout.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(ctx, 8) }
        return layout
    }

    fun textOf(field: TextInputLayout): String =
        field.editText?.text?.toString()?.trim().orEmpty()

    /** Read-only "label — value" row; the activity keeps the value view to update it. */
    fun infoRow(ctx: Context, labelText: CharSequence): Pair<LinearLayout, TextView> {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(ctx, 6), 0, dp(ctx, 6))
        }
        val key = TextView(ctx).apply {
            text = labelText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ContextCompat.getColor(ctx, R.color.harness_text_dim))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }
        val value = TextView(ctx).apply {
            text = "…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ContextCompat.getColor(ctx, R.color.harness_text))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1.6f,
            )
        }
        row.addView(key)
        row.addView(value)
        return row to value
    }

    // ------------------------------------------------------------------ lists

    /**
     * A [ListView] inside a [ScrollView] only measures with a concrete height, so
     * after every data change we set its height to the sum of its rows (capped at
     * [maxRows]). Cheap enough for the handful of rows these lists hold.
     */
    fun fitList(list: ListView, maxRows: Int) {
        list.post {
            val adapter = list.adapter ?: return@post
            val context = list.context
            val width = if (list.width > 0) {
                list.width
            } else {
                context.resources.displayMetrics.widthPixels
            }
            val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            var total = 0
            val rows = minOf(adapter.count, maxRows)
            for (index in 0 until rows) {
                val child = adapter.getView(index, null, list)
                child.measure(widthSpec, heightSpec)
                total += child.measuredHeight
            }
            total += (rows + 1) * maxOf(list.dividerHeight, dp(context, 1))
            if (adapter.count == 0) total = dp(context, 44)
            val params = list.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    total,
                )
            params.height = total
            list.layoutParams = params
            list.requestLayout()
        }
    }

    fun styleList(ctx: Context, list: ListView) {
        list.divider = ColorDrawable(ContextCompat.getColor(ctx, R.color.harness_divider))
        list.dividerHeight = dp(ctx, 1)
        list.isNestedScrollingEnabled = true
        list.overScrollMode = View.OVER_SCROLL_NEVER
        list.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }

    // ----------------------------------------------------------------- dialogs

    fun toast(ctx: Context, message: CharSequence) {
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    fun alert(ctx: Context, title: String, message: String) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.action_ok, null)
            .show()
    }

    fun confirm(
        ctx: Context,
        title: String,
        message: String,
        positive: String = ctx.getString(R.string.action_ok),
        onConfirm: () -> Unit,
        onCancel: () -> Unit = {},
    ) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positive) { _, _ -> onConfirm() }
            .setNegativeButton(ctx.getString(R.string.action_cancel)) { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    /**
     * Confirmation dialog with one optional checkbox, which [confirm] cannot express
     * ("sign out" plus "also delete the saved provider keys").
     *
     * @param optionText label of the checkbox; null hides it entirely.
     * @param optionChecked initial state; keep it `false` for destructive options, so
     *        a fast double-tap on the positive button cannot delete by accident.
     * @param onConfirm receives the final checkbox state.
     */
    fun confirmWithOption(
        ctx: Context,
        title: String,
        message: String,
        optionText: String?,
        optionChecked: Boolean = false,
        positive: String = ctx.getString(R.string.action_ok),
        onConfirm: (optionChecked: Boolean) -> Unit,
        onCancel: () -> Unit = {},
    ) {
        val check = MaterialCheckBox(ctx).apply {
            text = optionText
            isChecked = optionChecked
            visibility = if (optionText == null) View.GONE else View.VISIBLE
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 20), 0, dp(ctx, 20), 0)
            addView(check)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setMessage(message)
            .setView(box)
            .setPositiveButton(positive) { _, _ -> onConfirm(check.isChecked) }
            .setNegativeButton(ctx.getString(R.string.action_cancel)) { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    /** Single-line text dialog used for "add path". */    fun textInputDialog(
        ctx: Context,
        title: String,
        hint: String,
        initial: String = "",
        onOk: (String) -> Unit,
    ) {
        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 20), dp(ctx, 4), dp(ctx, 20), 0)
        }
        val field = textField(ctx, hint, initial)
        form.addView(field)
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setView(form)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_add, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                onOk(textOf(field))
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /** Scrollable read-only text (runtime log). */
    fun textDialog(ctx: Context, titleRes: Int, text: CharSequence) {
        val view = TextView(ctx).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setTextColor(ContextCompat.getColor(ctx, R.color.harness_text_dim))
            setTextIsSelectable(true)
            setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8))
        }
        val scroll = ScrollView(ctx).apply {
            addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(titleRes)
            .setView(scroll)
            .setPositiveButton(R.string.panel_close, null)
            .show()
    }

    /**
     * Full provider editor. `existingIds` is used only for the duplicate check;
     * `base` (the row being edited) keeps `api` and the `input` modalities of its
     * models because those fields are not exposed in the form.
     */
    fun providerDialog(
        ctx: Context,
        initial: ProviderSpec?,
        existingIds: Set<String>,
        onSave: (ProviderSpec) -> Unit,
    ) {
        val base = initial ?: ProviderSpec(
            id = "",
            displayName = "",
            kind = ProviderKind.CUSTOM,
            api = "openai-completions",
            baseURL = "https://api.deepseek.com",
            apiKeyEnv = "DEEPSEEK_API_KEY",
        )

        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 20), dp(ctx, 4), dp(ctx, 20), 0)
        }

        val idField = textField(ctx, ctx.getString(R.string.provider_field_id), base.id)
        val nameField = textField(ctx, ctx.getString(R.string.provider_field_name), base.displayName)
        val urlField = textField(ctx, ctx.getString(R.string.provider_field_base_url), base.baseURL)
        val keyField = textField(ctx, ctx.getString(R.string.provider_field_key_env), base.apiKeyEnv.orEmpty())
        val headersField = textField(
            ctx,
            ctx.getString(R.string.provider_field_headers),
            formatHeaders(base.headers),
            multiline = true,
        )
        val modelsField = textField(
            ctx,
            ctx.getString(R.string.provider_field_models),
            formatModels(base.models),
            multiline = true,
        )

        val kinds = ProviderKind.values()
        val kindTitle = label(ctx, ctx.getString(R.string.provider_kind_label))
        val kindSpinner = Spinner(ctx).apply {
            adapter = ArrayAdapter(
                ctx,
                android.R.layout.simple_spinner_item,
                kinds.map { kindLabel(ctx, it) },
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(kinds.indexOf(base.kind).coerceAtLeast(0))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 8) }
        }

        form.addView(idField)
        form.addView(nameField)
        form.addView(urlField)
        form.addView(keyField)
        form.addView(kindTitle)
        form.addView(kindSpinner)
        form.addView(headersField)
        form.addView(modelsField)

        val scroll = ScrollView(ctx).apply {
            addView(
                form,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (initial == null) R.string.provider_new else R.string.provider_edit)
            .setView(scroll)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val id = textOf(idField)
                val baseURL = textOf(urlField)
                val initialId = initial?.id
                val selectedKind = kinds.getOrElse(kindSpinner.selectedItemPosition) {
                    ProviderKind.CUSTOM
                }
                // The account marker row legitimately has no base URL; it is opened
                // by signing in, not by pointing at an endpoint.
                val baseUrlRequired = selectedKind != ProviderKind.DEEPSEEK_ACCOUNT
                when {
                    id.isEmpty() -> {
                        toast(ctx, ctx.getString(R.string.provider_error_id))
                        return@setOnClickListener
                    }
                    baseUrlRequired && baseURL.isEmpty() -> {
                        toast(ctx, ctx.getString(R.string.provider_error_base_url))
                        return@setOnClickListener
                    }
                    id != initialId && existingIds.contains(id) -> {
                        toast(ctx, ctx.getString(R.string.provider_error_dup))
                        return@setOnClickListener
                    }
                }
                // Scheme check is blocking: a `file://`/`javascript:` route must never
                // reach the harness config, so it cannot be "saved anyway".
                if (baseUrlRequired) {
                    val problem = ConfigWriter.baseUrlProblem(baseURL)
                    if (problem != null) {
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("Некорректный baseURL")
                            .setMessage(
                                "baseURL «$baseURL» не будет сохранён:\n\n$problem.\n\n" +
                                    "Нужен адрес вида https://api.example.com/v1.",
                            )
                            .setPositiveButton(R.string.panel_close, null)
                            .show()
                        return@setOnClickListener
                    }
                }
                val headersReport = parseHeadersReport(textOf(headersField))
                val modelsReport = parseModelsReport(textOf(modelsField), base.models)
                val notes = headersReport.second + modelsReport.second
                val save: () -> Unit = {
                    onSave(
                        ProviderSpec(
                            id = id,
                            displayName = textOf(nameField).ifEmpty { id },
                            kind = selectedKind,
                            api = base.api.ifBlank { "openai-completions" },
                            baseURL = baseURL,
                            apiKeyEnv = textOf(keyField).ifBlank { null },
                            headers = headersReport.first,
                            models = modelsReport.first,
                        ),
                    )
                    dialog.dismiss()
                }
                if (notes.isEmpty()) {
                    save()
                    return@setOnClickListener
                }
                // Review 11.2026: silently dropping a broken header/model line is how
                // users lose models without noticing. Say what was dropped and why.
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Проверьте заголовки и модели")
                    .setMessage(notes.joinToString("\n") { "• $it" })
                    .setNegativeButton("Исправить", null)
                    .setPositiveButton("Сохранить без отклонённых строк") { _, _ -> save() }
                    .show()
            }
        }
        dialog.show()
    }

    // ------------------------------------------------------------- conversions

    fun kindLabel(ctx: Context, kind: ProviderKind): String = ctx.getString(
        when (kind) {
            ProviderKind.CUSTOM -> R.string.provider_kind_custom
            ProviderKind.DEEPSEEK_ACCOUNT -> R.string.provider_kind_account
        },
    )

    /**
     * `Key: Value` per line -> header map, plus one human-readable note per
     * rejected line. The notes are shown before saving instead of dropping the
     * line silently.
     */
    fun parseHeadersReport(text: String): Pair<Map<String, String>, List<String>> {
        val out = LinkedHashMap<String, String>()
        val notes = ArrayList<String>()
        var lineNumber = 0
        for (raw in text.lineSequence()) {
            lineNumber += 1
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val separator = line.indexOf(':')
            if (separator <= 0) {
                notes += "заголовки, строка $lineNumber: нет «Key: Value», строка пропущена"
                continue
            }
            val key = line.substring(0, separator).trim()
            if (key.isEmpty()) {
                notes += "заголовки, строка $lineNumber: пустое имя, строка пропущена"
                continue
            }
            if (key.any { it.isWhitespace() }) {
                notes += "заголовки, строка $lineNumber: в имени «$key» пробел, строка пропущена"
                continue
            }
            out[key] = line.substring(separator + 1).trim()
        }
        return out to notes
    }

    /** `Key: Value` per line -> header map; malformed lines are skipped. */
    fun parseHeaders(text: String): Map<String, String> = parseHeadersReport(text).first

    fun formatHeaders(headers: Map<String, String>): String =
        headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }

    /**
     * `id|name|ctx|max` per line -> models, plus notes for lines that were
     * dropped or silently defaulted. `previous` preserves the `input` modalities
     * of models that already existed (the form cannot edit them).
     */
    fun parseModelsReport(
        text: String,
        previous: List<ModelSpec> = emptyList(),
    ): Pair<List<ModelSpec>, List<String>> {
        val byId = previous.associateBy { it.id }
        val out = ArrayList<ModelSpec>()
        val notes = ArrayList<String>()
        val seen = HashSet<String>()
        var lineNumber = 0
        for (raw in text.lineSequence()) {
            lineNumber += 1
            val line = raw.trim()
            if (line.isEmpty()) continue
            val parts = line.split('|').map { it.trim() }
            val id = parts.getOrNull(0).orEmpty()
            if (id.isEmpty()) {
                notes += "модели, строка $lineNumber: пустой id, строка пропущена"
                continue
            }
            if (!seen.add(id)) {
                notes += "модели, строка $lineNumber: id «$id» повторяется, строка пропущена"
                continue
            }
            val contextRaw = parts.getOrNull(2)
            val contextWindow = contextRaw?.toIntOrNull()?.takeIf { it > 0 }
            if (!contextRaw.isNullOrEmpty() && contextWindow == null) {
                notes += "модели, строка $lineNumber: ctx «$contextRaw» не целое > 0, взято 200000"
            }
            val maxRaw = parts.getOrNull(3)
            val maxTokens = maxRaw?.toIntOrNull()?.takeIf { it > 0 }
            if (!maxRaw.isNullOrEmpty() && maxTokens == null) {
                notes += "модели, строка $lineNumber: max «$maxRaw» не целое > 0, взято 32000"
            }
            out += ModelSpec(
                id = id,
                name = parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: id,
                contextWindow = contextWindow ?: 200_000,
                maxTokens = maxTokens ?: 32_000,
                input = byId[id]?.input ?: listOf("text"),
            )
        }
        return out to notes
    }

    /** Models only; see [parseModelsReport] for the rejection notes. */
    fun parseModels(text: String, previous: List<ModelSpec> = emptyList()): List<ModelSpec> =
        parseModelsReport(text, previous).first

    fun formatModels(models: List<ModelSpec>): String =
        models.joinToString("\n") { "${it.id}|${it.name}|${it.contextWindow}|${it.maxTokens}" }

    /**
     * The single document-tree URI -> host path resolver, shared by the settings
     * screen and the WebView bridge (`NativeBridge.treeUriToPath` delegates here).
     *
     * A tree URI looks like
     * `content://com.android.externalstorage.documents/tree/primary%3ADownload`; the
     * volume lives in the document id before `:`:
     *  - `primary` -> `/storage/emulated/0`
     *  - `home`    -> `/storage/emulated/0/Documents`
     *  - a `XXXX-XXXX` volume id -> `/storage/XXXX-XXXX`
     *
     * @return the host path, or null when the URI is not a tree URI of a volume we
     *         know (a document URI throws in `getTreeDocumentId`, hence the runCatching).
     */
    fun resolveTreePath(uri: Uri): String? = PathRules.treePathFor(
        authority = uri.authority,
        documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull(),
    )

    /**
     * Roots the app must never hand to the guest, whatever the scope mode says:
     * its own `filesDir` (`/data/user/0/<pkg>/files`, where the sandbox, the
     * harness home and the credentials live) and the harness home inside it.
     */
    fun forbiddenRoots(ctx: Context): List<String> = listOf(
        ctx.filesDir.absolutePath,
        File(ctx.filesDir, "dsh-home").absolutePath,
    )

    /**
     * Canonicalises a typed absolute path and refuses what must never become a scope
     * entry. The same rules are mirrored by the WebView bridge, so a path typed by
     * hand and a path picked in the page end up identical:
     *
     *  1. must be absolute (`/`); NUL and control characters are refused;
     *  2. `.` segments are dropped, `..` is resolved; a `..` that would walk above
     *     `/` is refused outright instead of being clamped;
     *  3. repeated `/` collapse and a trailing `/` is dropped (`/a//b/` -> `/a/b`);
     *  4. `/` itself, `/proc`, `/sys`, `/dev`, `/system` and `/data` (and anything
     *     below them) are refused — the guest can write there, so one entry would
     *     hand it the device;
     *  5. everything in [forbiddenRoots] (see [forbiddenRoots]) is refused together
     *     with its children.
     *
     * @return the canonical path, or null when the input must be rejected.
     */
    fun normalizePath(raw: String, forbiddenRoots: List<String> = emptyList()): String? =
        PathRules.normalizePath(raw, forbiddenRoots)

    // --------------------------------------------------------------- adapters

    /** Paths list: one monospace path plus a red "×" that removes the row. */
    class PathAdapter(
        private val ctx: Context,
        private val items: MutableList<String>,
        private val onRemove: (Int) -> Unit,
    ) : BaseAdapter() {

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): Any = items[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 4), dp(ctx, 8), 0, dp(ctx, 8))
            }
            val path = TextView(ctx).apply {
                text = items.getOrNull(position).orEmpty()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ContextCompat.getColor(ctx, R.color.harness_text))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }
            val remove = TextView(ctx).apply {
                text = "×"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTextColor(ContextCompat.getColor(ctx, R.color.harness_danger))
                setPadding(dp(ctx, 12), dp(ctx, 2), dp(ctx, 10), dp(ctx, 2))
                isClickable = true
                contentDescription = ctx.getString(R.string.action_delete)
                setOnClickListener {
                    if (position in items.indices) onRemove(position)
                }
            }
            row.addView(path)
            row.addView(remove)
            return row
        }
    }

    /** Providers list: display name, base URL, id / kind / model count. */
    class ProviderAdapter(
        private val ctx: Context,
        private val items: MutableList<ProviderSpec>,
    ) : BaseAdapter() {

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): Any = items[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val provider = items[position]
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 4), dp(ctx, 8), dp(ctx, 4), dp(ctx, 8))
            }
            val title = TextView(ctx).apply {
                text = provider.displayName.ifBlank { provider.id }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(ctx, R.color.harness_text))
            }
            val subtitle = TextView(ctx).apply {
                text = provider.baseURL.ifBlank { "— (вход по аккаунту)" }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(ContextCompat.getColor(ctx, R.color.harness_text_dim))
            }
            val meta = TextView(ctx).apply {
                text = provider.id + " · " + kindLabel(ctx, provider.kind) + " · " +
                    ctx.getString(R.string.providers_count, provider.models.size)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(ContextCompat.getColor(ctx, R.color.harness_text_dim))
            }
            row.addView(title)
            row.addView(subtitle)
            row.addView(meta)
            return row
        }
    }
}