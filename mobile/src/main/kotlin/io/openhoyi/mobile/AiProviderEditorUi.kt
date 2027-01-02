package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/**
 * Reusable Studio visual builders for Provider Overview and Single Provider Configuration forms.
 * Shared by real AiKeyActivity (with FLAG_SECURE) and Mock offline preview (without touching real keys).
 * Strictly B&W / warm grey palette (no green), weights strictly 400/500/700.
 */
internal object AiProviderEditorUi {
    internal data class TestUiState(
        val running: Boolean = false,
        val successLatencyMs: Long? = null,
        val errorMessage: String? = null,
    )

    internal data class OverviewData(
        val configuredProviders: List<AiProviderConfig>,
        val activeProviderId: String,
        val selectedModelOf: (AiProviderConfig) -> String,
        val allPresets: List<AiProviderConfig>,
        val isConfigured: (AiProviderConfig) -> Boolean,
        val showReviewSection: Boolean,
        val reviewEnabled: Boolean,
        val reviewBindingLabel: String,
        val reviewBillingDisclosure: String,
        val reviewBindingUnavailable: Boolean,
        val reviewRevocationUnconfirmed: Boolean,
        val canToggleReview: Boolean,
    )

    internal data class OverviewCallbacks(
        val onSelectActive: (AiProviderConfig) -> Unit,
        val onEditProvider: (AiProviderConfig) -> Unit,
        val onAddCustom: () -> Unit,
        val onToggleReview: (Boolean) -> Unit,
        val onChangeReviewBinding: () -> Unit,
    )

    fun buildOverview(
        context: Context,
        visual: SettingsVisualStyle,
        container: LinearLayout,
        data: OverviewData,
        callbacks: OverviewCallbacks,
    ): Switch? {
        val style = visual.palette
        val english = AiChatProviderUi.isEnglish(context)
        container.removeAllViews()
        var reviewSwitchRef: Switch? = null

        fun cardContainer(tag: String): LinearLayout = style.column(tag).apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
            keepOwnBackdropTreatment()
            style.add(container, this, 12)
        }

        // Section 1: Configured providers (1-tap radio activation + tap row to edit)
        if (data.configuredProviders.isNotEmpty()) {
            val card = cardContainer("ai/providers/configured-card")
            card.addView(style.text(context.getString(R.string.ai_providers_configured_section), AiChatProviderUi.groupHeaderType, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })
            data.configuredProviders.forEachIndexed { index, provider ->
                if (index > 0) style.divider(card, top = 4, bottom = 4)
                val active = provider.id == data.activeProviderId
                val row = style.row("ai/providers/configured/${provider.id}").apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = style.dp(48)
                    setPadding(style.dp(4), style.dp(6), style.dp(4), style.dp(6))
                }
                // 48dp touch target radio button for 1-step activation
                val radioHost = LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    minimumWidth = style.dp(48)
                    minimumHeight = style.dp(48)
                    isClickable = true
                    isFocusable = true
                    tag = "ai/providers/radio/${provider.id}"
                    contentDescription = "${provider.displayName(english)} ${context.getString(R.string.ai_providers_use_this)}"
                    setOnClickListener { callbacks.onSelectActive(provider) }
                }
                val outerDot = View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (active) style.primary else Color.TRANSPARENT)
                        setStroke(style.dp(2).coerceAtLeast(2), if (active) style.primary else style.muted)
                    }
                }
                radioHost.addView(outerDot, LinearLayout.LayoutParams(style.dp(18), style.dp(18)))
                row.addView(radioHost, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))

                val infoCol = style.column().apply {
                    isClickable = true
                    isFocusable = true
                    minimumHeight = style.dp(48)
                    gravity = Gravity.CENTER_VERTICAL
                    setOnClickListener { callbacks.onEditProvider(provider) }
                }
                val titleRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
                titleRow.addView(style.text(provider.displayName(english), TaskProductVisualStyle.body).apply {
                    setSingleLine(false); maxLines = 2
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (active) {
                    titleRow.addView(AiChatProviderUi.monochromeBadge(context, style, context.getString(R.string.ai_providers_active_badge), inverted = true),
                        LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
                }
                infoCol.addView(titleRow, LinearLayout.LayoutParams(-1, -2))
                val modelId = data.selectedModelOf(provider)
                val sub = "${AiProviderCatalog.shortModelLabel(provider, modelId)} · ${AiChatProviderUi.providerCapabilityTag(context, provider)}"
                infoCol.addView(style.text(sub, AiChatProviderUi.monoHintType, secondary = true).apply {
                    setSingleLine(false); maxLines = 2
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
                row.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f))

                val chevron = style.text("›", TaskProductVisualStyle.body, secondary = true).apply {
                    gravity = Gravity.CENTER
                    minimumWidth = style.dp(32)
                    minimumHeight = style.dp(48)
                    isClickable = true
                    setOnClickListener { callbacks.onEditProvider(provider) }
                }
                row.addView(chevron, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(4) })
                card.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
        }

        // Section 2: Automatic Shot Review independent binding card
        if (data.showReviewSection) {
            val card = cardContainer("ai/providers/review-card")
            card.addView(style.text(context.getString(R.string.ai_providers_review_binding_title), AiChatProviderUi.groupHeaderType, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })
            if (data.reviewBindingUnavailable) {
                card.addView(warningBox(context, style, context.getString(R.string.ai_providers_review_binding_deleted_warning), danger = true),
                    LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })
            }
            var syncing = false
            val sw = Switch(context).apply {
                text = context.getString(R.string.shot_review_setting)
                style.apply(this, TaskProductVisualStyle.body)
                applyStudioSwitchStyle(this, style)
                minimumHeight = style.dp(48)
                tag = "ai/key/automatic-shot-review"
                isEnabled = data.canToggleReview
                syncing = true
                isChecked = data.canToggleReview && (data.reviewEnabled || data.reviewRevocationUnconfirmed)
                syncing = false
                setOnCheckedChangeListener { _, checked ->
                    if (!syncing) callbacks.onToggleReview(checked)
                }
            }
            reviewSwitchRef = sw
            card.addView(sw, LinearLayout.LayoutParams(-1, -2))
            val bindRow = style.row("ai/providers/review-binding-row").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(48)
                setPadding(0, style.dp(6), 0, style.dp(4))
            }
            bindRow.addView(style.text(data.reviewBindingLabel, TaskProductVisualStyle.auxiliary).apply {
                setSingleLine(false); maxLines = 2
            }, LinearLayout.LayoutParams(0, -2, 1f))
            bindRow.addView(style.button(Button(context), outline = true).apply {
                text = context.getString(R.string.ai_providers_review_binding_change)
                tag = "ai/providers/review-binding-change"
                isEnabled = data.configuredProviders.isNotEmpty()
                setSingleLine(false); maxLines = 2; ellipsize = null
                setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
                setOnClickListener { callbacks.onChangeReviewBinding() }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
            card.addView(bindRow, LinearLayout.LayoutParams(-1, -2))
            card.addView(style.text(data.reviewBillingDisclosure, AiChatProviderUi.monoHintType, secondary = true).apply {
                setSingleLine(false); maxLines = Int.MAX_VALUE
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        }

        // Section 3: 4 Preset groups
        val groups = listOf(
            AiProviderGroup.RECOMMENDED to R.string.ai_providers_group_recommended,
            AiProviderGroup.CHINA_DIRECT to R.string.ai_providers_group_china,
            AiProviderGroup.GLOBAL_AND_AGGREGATORS to R.string.ai_providers_group_global,
            AiProviderGroup.LOCAL_SELF_HOSTED to R.string.ai_providers_group_local,
        )
        groups.forEach { (group, titleRes) ->
            val items = data.allPresets.filter { it.group == group }
            if (items.isEmpty()) return@forEach
            val card = cardContainer("ai/providers/group/${group.name.lowercase()}")
            card.addView(style.text(context.getString(titleRes), AiChatProviderUi.groupHeaderType, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })
            items.forEachIndexed { idx, provider ->
                if (idx > 0) style.divider(card, top = 2, bottom = 2)
                val configured = data.isConfigured(provider)
                val row = style.row("ai/providers/preset/${provider.id}").apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = style.dp(48)
                    setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(8))
                    style.clickable(this)
                    setOnClickListener { callbacks.onEditProvider(provider) }
                }
                val textCol = style.column()
                textCol.addView(style.text(provider.displayName(english), TaskProductVisualStyle.body).apply {
                    setSingleLine(false); maxLines = 2
                }, LinearLayout.LayoutParams(-1, -2))
                val subtitle = when (provider.id) {
                    AiProviderCatalog.DEEPSEEK_ID -> context.getString(R.string.ai_providers_tag_native)
                    AiProviderCatalog.OLLAMA_ID -> context.getString(R.string.ai_providers_tag_local)
                    AiProviderCatalog.ARK_ID -> context.getString(R.string.ai_providers_ark_hint)
                    AiProviderCatalog.CLOUDFLARE_ID -> context.getString(R.string.ai_providers_cf_quota_hint)
                    else -> provider.defaultBaseUrl
                }
                textCol.addView(style.text(subtitle, AiChatProviderUi.monoHintType, secondary = true).apply {
                    setSingleLine(false); maxLines = 2
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
                row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(style.text(
                    context.getString(if (configured) R.string.ai_providers_status_configured else R.string.ai_providers_status_not_configured),
                    TaskProductVisualStyle.auxiliary,
                    secondary = !configured,
                ).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(10) })
                row.addView(style.text("›", TaskProductVisualStyle.body, secondary = true),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
                card.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
        }

        // Section 4: Add generic custom provider CTA
        style.action(
            parent = container,
            value = context.getString(R.string.ai_providers_add_custom),
            id = "ai/providers/add-custom",
            primary = false,
            outline = true,
            top = 14,
            onClick = callbacks.onAddCustom,
        ).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }

        return reviewSwitchRef
    }

    internal fun applyStudioSwitchStyle(sw: Switch, style: TaskProductVisualStyle) {
        if (!style.studio) return
        sw.thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(style.onPrimary, style.surface),
        )
        sw.trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(style.primary, style.border),
        )
    }

    internal fun warningBox(context: Context, style: TaskProductVisualStyle, text: String, danger: Boolean): TextView =
        style.text(text, TaskProductVisualStyle.auxiliary).apply {
            setTextColor(if (danger) AiChatProviderUi.dangerInk(context) else AiChatProviderUi.amberInk(context))
            background = GradientDrawable().apply {
                setColor(if (danger) AiChatProviderUi.dangerBg(context) else AiChatProviderUi.amberBg(context))
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), if (danger) AiChatProviderUi.dangerBorder(context) else AiChatProviderUi.amberBorder(context))
            }
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            setSingleLine(false); maxLines = Int.MAX_VALUE
        }

    internal fun testResultView(context: Context, style: TaskProductVisualStyle, state: TestUiState): TextView? {
        val text = when {
            state.running -> context.getString(R.string.ai_providers_test_running)
            state.successLatencyMs != null -> context.getString(R.string.ai_providers_test_ok, state.successLatencyMs)
            state.errorMessage != null -> state.errorMessage
            else -> null
        } ?: return null
        val isError = state.errorMessage != null
        return style.text(text, TaskProductVisualStyle.auxiliary).apply {
            tag = "ai/providers/test-result"
            // Pure B&W Studio monochrome for success (NO GREEN); semantic red for failure.
            setTextColor(if (isError) AiChatProviderUi.dangerInk(context) else style.ink)
            setPadding(style.dp(4), style.dp(6), style.dp(4), style.dp(2))
            setSingleLine(false); maxLines = Int.MAX_VALUE
        }
    }

    internal fun formatTestError(context: Context, result: AiConnectionTestResult.Failure): String = when {
        result.endpointReason == AiEndpointRejectReason.HTTPS_REQUIRED ||
            result.endpointReason == AiEndpointRejectReason.PUBLIC_HTTP_BLOCKED ->
            context.getString(R.string.ai_providers_test_fail_https)
        result.endpointReason != null -> context.getString(R.string.ai_providers_test_fail_url)
        result.problem == AiProblem.AUTH -> context.getString(R.string.ai_providers_test_fail_auth, result.httpStatus ?: 401)
        result.problem == AiProblem.RATE_LIMIT -> context.getString(R.string.ai_providers_test_fail_rate, result.httpStatus ?: 429)
        result.problem == AiProblem.MODEL_NOT_FOUND || result.problem == AiProblem.MODEL ->
            context.getString(R.string.ai_providers_test_fail_model)
        result.problem == AiProblem.KEY -> context.getString(R.string.ai_key_invalid)
        else -> context.getString(R.string.ai_providers_test_fail_network)
    }

    internal fun buildContextWindowPicker(
        context: Context,
        style: TaskProductVisualStyle,
        initialTokens: Long,
        onChanged: (Long) -> Unit,
    ): LinearLayout {
        val options = listOf(
            32_768L to "32K",
            65_536L to "64K",
            131_072L to "128K",
            262_144L to "256K+",
        )
        var selected = options.minByOrNull { kotlin.math.abs(it.first - initialTokens) }?.first ?: 131_072L
        val host = style.column("ai/providers/context-picker")
        host.addView(style.text(context.getString(R.string.ai_providers_context_label), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })
        val row = style.row()
        val buttons = mutableListOf<Pair<Long, Button>>()
        fun updateButtons() {
            buttons.forEach { (tokens, btn) ->
                val active = tokens == selected
                btn.setTextColor(if (active) style.onPrimary else style.ink)
                btn.background = style.shape(if (active) style.primary else style.surface, outline = !active, radius = 10)
            }
        }
        options.forEachIndexed { idx, (tokens, label) ->
            val btn = style.button(Button(context), outline = true).apply {
                text = label
                minimumHeight = style.dp(48)
                setPadding(style.dp(8), style.dp(6), style.dp(8), style.dp(6))
                setOnClickListener {
                    selected = tokens
                    updateButtons()
                    onChanged(tokens)
                }
            }
            buttons += tokens to btn
            row.addView(btn, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (idx > 0) marginStart = style.dp(6)
            })
        }
        updateButtons()
        host.addView(row, LinearLayout.LayoutParams(-1, -2))
        return host
    }

    internal fun buildMonospacePreview(context: Context, style: TaskProductVisualStyle, initialText: String): TextView =
        style.text(initialText, AiChatProviderUi.monoHintType, secondary = true).apply {
            typeface = Typeface.MONOSPACE
            setSingleLine(false); maxLines = 3
        }

    internal fun parseModelIds(raw: String): List<String> =
        raw.split(',', '\n', ';', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    internal fun createTextWatcher(onChanged: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) { onChanged(s?.toString().orEmpty()) }
    }

    internal fun buildCloudflarePreviewCard(
        context: Context,
        visual: SettingsVisualStyle,
        accountId: String,
        selectedModels: Set<String>,
        testState: TestUiState,
    ): LinearLayout {
        val style = visual.palette
        val card = style.column("ai/preview/cloudflare-form").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            setPadding(style.dp(18), style.dp(18), style.dp(18), style.dp(18))
            keepOwnBackdropTreatment()
        }
        card.addView(style.text("Cloudflare Workers AI", AiChatProviderUi.cardTitleType), LinearLayout.LayoutParams(-1, -2))
        card.addView(style.text(context.getString(R.string.ai_providers_cf_account_id), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        card.addView(EditText(context).apply {
            setText(accountId); isEnabled = false; visual.input(this)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        val urlText = if (accountId.isBlank()) context.getString(R.string.ai_providers_cf_url_placeholder)
        else context.getString(R.string.ai_providers_cf_url_preview, AiProviderCatalog.cloudflareBaseUrl(accountId))
        card.addView(buildMonospacePreview(context, style, urlText),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        card.addView(style.text(context.getString(R.string.ai_providers_cf_api_token), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        card.addView(EditText(context).apply {
            hint = context.getString(R.string.ai_key_input); isEnabled = false; visual.input(this)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        card.addView(style.text(context.getString(R.string.ai_providers_cf_recommended_models), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        AiProviderCatalog.cloudflareRecommendedModels.forEach { m ->
            card.addView(CheckBox(context).apply {
                text = "${m.label} (${m.id})"
                style.apply(this, TaskProductVisualStyle.auxiliary)
                isChecked = m.id in selectedModels
                isEnabled = false
                minimumHeight = style.dp(48)
            }, LinearLayout.LayoutParams(-1, -2))
        }
        card.addView(style.text(context.getString(R.string.ai_providers_cf_quota_hint), AiChatProviderUi.monoHintType, secondary = true).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        testResultView(context, style, testState)?.let {
            card.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        }
        return card
    }

    internal fun buildCustomFormPreviewCard(
        context: Context,
        visual: SettingsVisualStyle,
        name: String,
        baseUrl: String,
        hasKey: Boolean,
        models: String,
        allowLanHttp: Boolean,
        testState: TestUiState,
    ): LinearLayout {
        val style = visual.palette
        val card = style.column("ai/preview/custom-form").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            setPadding(style.dp(18), style.dp(18), style.dp(18), style.dp(18))
            keepOwnBackdropTreatment()
        }
        card.addView(style.text(name, AiChatProviderUi.cardTitleType), LinearLayout.LayoutParams(-1, -2))
        card.addView(style.text(context.getString(R.string.ai_providers_field_base_url), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
        card.addView(EditText(context).apply { setText(baseUrl); isEnabled = false; visual.input(this) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        card.addView(buildMonospacePreview(context, style, context.getString(R.string.ai_providers_endpoint_preview, AiProviderCatalog.normalizeChatCompletionsUrl(baseUrl))),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        card.addView(style.text(context.getString(R.string.ai_providers_field_models), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
        card.addView(EditText(context).apply { setText(models); isEnabled = false; visual.input(this) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        if (allowLanHttp && baseUrl.startsWith("http://", ignoreCase = true)) {
            val warnText = context.getString(if (hasKey) R.string.ai_providers_lan_red_warning else R.string.ai_providers_lan_amber_warning)
            card.addView(warningBox(context, style, warnText, danger = hasKey),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
        }
        testResultView(context, style, testState)?.let {
            card.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        }
        return card
    }
}
