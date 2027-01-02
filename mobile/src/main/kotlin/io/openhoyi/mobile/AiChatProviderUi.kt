package io.openhoyi.mobile

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal data class AiActionBanner(
    val message: String,
    val actionLabel: String,
    val isDanger: Boolean = false,
    val tag: String = "ai/chat/action-banner",
    val onAction: () -> Unit = {},
)

/**
 * Modular Studio UI builders for multi-provider chat chrome:
 * - Opaque bottom-sheet grouped switcher
 * - First-time no-key onboarding card
 * - Recoverable error / capability degradation action bar
 * - Dynamic per-provider consent dialog & thinking-mode dialog
 * Strictly B&W / warm grey Studio palette (no green), weights strictly 400/500/700.
 */
internal object AiChatProviderUi {
    fun isDark(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    fun isEnglish(context: Context): Boolean =
        context.resources.configuration.locales[0].language != "zh"

    fun dangerInk(context: Context): Int = Color.parseColor(if (isDark(context)) "#F87171" else "#B91C1C")
    fun dangerBg(context: Context): Int = Color.parseColor(if (isDark(context)) "#2B181A" else "#FEF2F2")
    fun dangerBorder(context: Context): Int = Color.parseColor(if (isDark(context)) "#7F1D1D" else "#FECACA")

    fun amberInk(context: Context): Int = Color.parseColor(if (isDark(context)) "#FBBF24" else "#92400E")
    fun amberBg(context: Context): Int = Color.parseColor(if (isDark(context)) "#292112" else "#FFFBEB")
    fun amberBorder(context: Context): Int = Color.parseColor(if (isDark(context)) "#78350F" else "#FDE68A")

    val headerSubtitleType = TaskProductVisualStyle.Type(13, 400, 18)
    val badgeType = TaskProductVisualStyle.Type(12, 500, 16)
    val groupHeaderType = TaskProductVisualStyle.Type(13, 500, 18)
    val cardTitleType = TaskProductVisualStyle.Type(18, 700, 24)
    val monoHintType = TaskProductVisualStyle.Type(12, 400, 18)

    fun monochromeBadge(context: Context, style: TaskProductVisualStyle, text: String, inverted: Boolean = false): TextView =
        style.text(text, badgeType).apply {
            setTextColor(if (inverted) style.onPrimary else style.muted)
            background = GradientDrawable().apply {
                setColor(if (inverted) style.primary else style.selected)
                cornerRadius = style.dp(999).toFloat()
            }
            setPadding(style.dp(10), style.dp(3), style.dp(10), style.dp(3))
            gravity = Gravity.CENTER
            setSingleLine(true)
        }

    fun providerCapabilityTag(context: Context, provider: AiProviderConfig): String = when {
        provider.id == AiProviderCatalog.DEEPSEEK_ID -> context.getString(R.string.ai_providers_tag_native_short)
        provider.allowInsecureLanHttp -> context.getString(R.string.ai_providers_tag_local_short)
        else -> context.getString(R.string.ai_providers_tag_openai)
    }

    fun headerLabel(context: Context, provider: AiProviderConfig, modelId: String): String {
        val english = isEnglish(context)
        val pLabel = AiProviderCatalog.shortProviderLabel(provider, english)
        val mLabel = AiProviderCatalog.shortModelLabel(provider, modelId)
        return "$pLabel · $mLabel ▾"
    }

    fun thinkingMenuTitle(
        context: Context,
        provider: AiProviderConfig,
        model: AiProviderModel,
        registry: AiProviderRegistry,
    ): String? = when (model.thinking) {
        AiThinkingControl.NONE -> null
        AiThinkingControl.EFFORT_LOW_HIGH_MAX -> {
            val effort = AiReasoningPreference.read(context)
            context.getString(R.string.ai_reasoning_current, context.getString(effort.label))
        }
        AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH -> {
            val effort = AiReasoningPreference.read(context)
            val label = when (effort) {
                AiReasoningEffort.LOW -> context.getString(R.string.ai_reasoning_low)
                AiReasoningEffort.HIGH -> context.getString(R.string.ai_providers_reasoning_medium)
                AiReasoningEffort.MAX -> context.getString(R.string.ai_reasoning_high)
            }
            context.getString(R.string.ai_reasoning_current, label)
        }
        AiThinkingControl.TOGGLE_ENABLE_THINKING, AiThinkingControl.TOGGLE_THINKING_OBJECT -> {
            val on = registry.isThinkingEnabled(provider.id)
            context.getString(
                R.string.ai_providers_thinking_mode_current,
                context.getString(if (on) R.string.ai_providers_thinking_mode_on else R.string.ai_providers_thinking_mode_off),
            )
        }
    }

    fun showThinkingDialog(
        context: Context,
        visual: SettingsVisualStyle,
        provider: AiProviderConfig,
        model: AiProviderModel,
        registry: AiProviderRegistry,
        onChanged: () -> Unit,
        onSaveFailed: () -> Unit = {},
    ): AlertDialog? = when (model.thinking) {
        AiThinkingControl.NONE -> null
        AiThinkingControl.EFFORT_LOW_HIGH_MAX -> {
            val current = AiReasoningPreference.read(context)
            AlertDialog.Builder(context).setTitle(R.string.ai_reasoning_title)
                .setSingleChoiceItems(AiReasoningEffort.entries.map { context.getString(it.label) }.toTypedArray(), current.ordinal) { dialog, at ->
                    if (!AiReasoningPreference.save(context, AiReasoningEffort.entries[at])) onSaveFailed()
                    else onChanged()
                    dialog.dismiss()
                }.create().also { it.show(); visual.dialog(it) }
        }
        AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH -> {
            val current = AiReasoningPreference.read(context)
            val labels = arrayOf(
                context.getString(R.string.ai_reasoning_low),
                context.getString(R.string.ai_providers_reasoning_medium),
                context.getString(R.string.ai_reasoning_high),
            )
            AlertDialog.Builder(context).setTitle(R.string.ai_reasoning_title)
                .setSingleChoiceItems(labels, current.ordinal) { dialog, at ->
                    if (!AiReasoningPreference.save(context, AiReasoningEffort.entries[at])) onSaveFailed()
                    else onChanged()
                    dialog.dismiss()
                }.create().also { it.show(); visual.dialog(it) }
        }
        AiThinkingControl.TOGGLE_ENABLE_THINKING, AiThinkingControl.TOGGLE_THINKING_OBJECT -> {
            val enabled = registry.isThinkingEnabled(provider.id)
            val labels = arrayOf(
                context.getString(R.string.ai_providers_thinking_mode_on),
                context.getString(R.string.ai_providers_thinking_mode_off),
            )
            AlertDialog.Builder(context).setTitle(R.string.ai_providers_thinking_mode_title)
                .setSingleChoiceItems(labels, if (enabled) 0 else 1) { dialog, at ->
                    if (!registry.setThinkingEnabled(provider.id, at == 0)) onSaveFailed()
                    else onChanged()
                    dialog.dismiss()
                }.create().also { it.show(); visual.dialog(it) }
        }
    }

    private class MaxHeightLinearLayout(
        context: Context,
        private val maxHeightPx: Int,
    ) : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val boundedHeightSpec = if (maxHeightPx > 0) {
                val mode = MeasureSpec.getMode(heightMeasureSpec)
                val size = MeasureSpec.getSize(heightMeasureSpec)
                val limit = if (mode == MeasureSpec.UNSPECIFIED) maxHeightPx else minOf(size, maxHeightPx)
                MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST)
            } else heightMeasureSpec
            super.onMeasure(widthMeasureSpec, boundedHeightSpec)
        }
    }

    /** Studio opaque bottom-sheet switcher preventing wallpaper bleed-through. */
    fun buildSwitcherSheetContent(
        context: Context,
        style: TaskProductVisualStyle,
        providers: List<AiProviderConfig>,
        activeProviderId: String,
        activeModelId: String,
        onSelect: (AiProviderConfig, AiProviderModel) -> Unit,
        onManageProviders: () -> Unit,
        onDismiss: () -> Unit = {},
        maxHeightPx: Int = 0,
    ): LinearLayout {
        val english = isEnglish(context)
        val sheet = MaxHeightLinearLayout(context, maxHeightPx).apply {
            orientation = LinearLayout.VERTICAL
            tag = "ai/chat/switcher-sheet"
            background = GradientDrawable().apply {
                setColor(style.surface)
                val r = style.dp(16).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
            setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(16))
            keepOwnBackdropTreatment()
        }
        // Subtle monochrome drag handle
        sheet.addView(View(context).apply {
            background = style.shape(style.border, radius = 999)
        }, LinearLayout.LayoutParams(style.dp(36), style.dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = style.dp(12)
        })
        // Title row + Manage providers CTA
        val topRow = style.row("ai/chat/switcher-header").apply { gravity = Gravity.CENTER_VERTICAL }
        topRow.addView(style.text(context.getString(R.string.ai_providers_switcher_title), cardTitleType).apply {
            setSingleLine(false); maxLines = 2
        }, LinearLayout.LayoutParams(0, -2, 1f))
        topRow.addView(style.button(Button(context), outline = false).apply {
            text = context.getString(R.string.ai_providers_manage)
            tag = "ai/chat/switcher-manage"
            setPadding(style.dp(12), style.dp(8), style.dp(8), style.dp(8))
            setOnClickListener { onDismiss(); onManageProviders() }
        }, LinearLayout.LayoutParams(-2, -2))
        sheet.addView(topRow, LinearLayout.LayoutParams(-1, -2))

        val listColumn = style.column("ai/chat/switcher-list")
        if (providers.isEmpty()) {
            listColumn.addView(style.text(context.getString(R.string.ai_providers_switcher_empty), TaskProductVisualStyle.body, secondary = true).apply {
                setPadding(style.dp(4), style.dp(20), style.dp(4), style.dp(20))
            }, LinearLayout.LayoutParams(-1, -2))
        } else {
            providers.forEachIndexed { pIndex, provider ->
                if (pIndex > 0) style.divider(listColumn, top = 8, bottom = 8)
                val groupRow = style.row("ai/chat/switcher-group/${provider.id}").apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(4))
                }
                groupRow.addView(style.text(provider.displayName(english), groupHeaderType).apply {
                    setTextColor(style.ink)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                groupRow.addView(monochromeBadge(context, style, providerCapabilityTag(context, provider), inverted = false),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
                listColumn.addView(groupRow, LinearLayout.LayoutParams(-1, -2))

                provider.models.forEach { model ->
                    val selected = provider.id == activeProviderId && model.id == activeModelId
                    val row = style.row("ai/chat/switcher-model/${provider.id}/${model.id}").apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                        background = if (selected) style.shape(style.selected, outline = true, radius = 12)
                        else style.shape(Color.TRANSPARENT, radius = 12)
                        minimumHeight = style.dp(48)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            onDismiss()
                            onSelect(provider, model)
                        }
                    }
                    val textCol = style.column()
                    val title = if (model.label == model.id) model.id else "${model.label}  (${model.id})"
                    textCol.addView(style.text(title, if (selected) TaskProductVisualStyle.action else TaskProductVisualStyle.body).apply {
                        setSingleLine(false); maxLines = 3
                    }, LinearLayout.LayoutParams(-1, -2))
                    val capNote = buildList {
                        add(context.getString(if (model.images) R.string.ai_providers_cap_vision else R.string.ai_providers_cap_text_only))
                        if (model.contextTokens >= 1_000_000L) add("1M")
                        else add("${(model.contextTokens / 1024L).coerceAtLeast(1)}K")
                    }.joinToString(" · ")
                    textCol.addView(style.text(capNote, monoHintType, secondary = true), LinearLayout.LayoutParams(-1, -2))
                    row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
                    if (selected) {
                        row.addView(monochromeBadge(context, style, context.getString(R.string.ai_providers_active_badge), inverted = true),
                            LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
                    }
                    listColumn.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
                }
            }
        }
        val scroller = ScrollView(context).apply {
            addView(listColumn, ViewGroup.LayoutParams(-1, -2))
        }
        sheet.addView(scroller, LinearLayout.LayoutParams(-1, -2, 1f).apply { topMargin = style.dp(8) })
        sheet.addView(style.text(context.getString(R.string.ai_providers_switcher_footer), monoHintType, secondary = true).apply {
            setPadding(style.dp(4), style.dp(10), style.dp(4), 0)
        }, LinearLayout.LayoutParams(-1, -2))
        return sheet
    }

    fun showSwitcherBottomSheet(
        context: Context,
        style: TaskProductVisualStyle,
        providers: List<AiProviderConfig>,
        activeProviderId: String,
        activeModelId: String,
        onSelect: (AiProviderConfig, AiProviderModel) -> Unit,
        onManageProviders: () -> Unit,
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val maxHeight = (context.resources.displayMetrics.heightPixels * 0.72f).toInt().coerceAtLeast(style.dp(320))
        val maxWidth = minOf(context.resources.displayMetrics.widthPixels, style.dp(640))
        val content = buildSwitcherSheetContent(
            context = context,
            style = style,
            providers = providers,
            activeProviderId = activeProviderId,
            activeModelId = activeModelId,
            onSelect = onSelect,
            onManageProviders = onManageProviders,
            onDismiss = { dialog.dismiss() },
            maxHeightPx = maxHeight,
        )
        dialog.setContentView(content, ViewGroup.LayoutParams(maxWidth, WindowManager.LayoutParams.WRAP_CONTENT))
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            setLayout(maxWidth, WindowManager.LayoutParams.WRAP_CONTENT)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
        }
        dialog.show()
        return dialog
    }

    fun buildOnboardingCard(
        context: Context,
        style: TaskProductVisualStyle,
        onConfigure: () -> Unit,
    ): LinearLayout = style.column("ai/chat/onboarding-card").apply {
        background = style.shape(style.surface, outline = true, radius = 16)
        setPadding(style.dp(20), style.dp(20), style.dp(20), style.dp(20))
        keepOwnBackdropTreatment()
        addView(style.text(context.getString(R.string.ai_providers_onboarding_title), cardTitleType).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE
        }, LinearLayout.LayoutParams(-1, -2))
        addView(style.text(context.getString(R.string.ai_providers_onboarding_body), TaskProductVisualStyle.body, secondary = true).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        style.action(
            parent = this,
            value = context.getString(R.string.ai_providers_onboarding_cta),
            id = "ai/chat/onboarding-cta",
            primary = true,
            top = 16,
            onClick = onConfigure,
        ).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
    }

    fun buildActionBannerView(
        context: Context,
        style: TaskProductVisualStyle,
        banner: AiActionBanner,
    ): LinearLayout = style.row(banner.tag).apply {
        gravity = Gravity.CENTER_VERTICAL
        val fill = if (banner.isDanger) dangerBg(context) else style.surface
        val stroke = if (banner.isDanger) dangerBorder(context) else style.border
        background = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = style.dp(14).toFloat()
            setStroke(style.dp(1).coerceAtLeast(1), stroke)
        }
        setPadding(style.dp(14), style.dp(10), style.dp(10), style.dp(10))
        keepOwnBackdropTreatment()
        addView(style.text(banner.message, TaskProductVisualStyle.auxiliary).apply {
            setTextColor(if (banner.isDanger) dangerInk(context) else style.ink)
            setSingleLine(false); maxLines = Int.MAX_VALUE
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(style.button(Button(context), outline = true).apply {
            text = banner.actionLabel
            tag = "${banner.tag}/action"
            setSingleLine(false); maxLines = 2; ellipsize = null
            setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
            setOnClickListener { banner.onAction() }
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(10) })
    }

    fun showDynamicConsentDialog(
        context: Context,
        visual: SettingsVisualStyle,
        provider: AiProviderConfig,
        onCancelled: () -> Unit,
        onAgreed: () -> Unit,
    ): AlertDialog {
        val english = isEnglish(context)
        val displayName = provider.displayName(english)
        val host = AiEndpointPolicy.normalizedHostKey(provider.baseUrl).ifBlank { provider.baseUrl }
        val (title, body) = when {
            provider.id == AiProviderCatalog.DEEPSEEK_ID ->
                context.getString(R.string.ai_consent_title) to context.getString(R.string.ai_consent_body, AiChatPolicy.SEARCH_CALLS)
            provider.allowInsecureLanHttp ->
                context.getString(R.string.ai_providers_consent_local_title, displayName) to
                    context.getString(R.string.ai_providers_consent_local_body, host)
            else ->
                context.getString(R.string.ai_providers_consent_cloud_title, displayName) to
                    context.getString(R.string.ai_providers_consent_cloud_body, displayName, host)
        }
        var agreed = false
        return AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(body)
            .setNegativeButton(R.string.ai_cancel, null)
            .setPositiveButton(R.string.ai_agree) { _, _ ->
                AiConsentPolicy.recordConsent(context, provider)
                agreed = true
                onAgreed()
            }
            .create().also { dialog ->
                dialog.setOnDismissListener { if (!agreed) onCancelled() }
                dialog.show(); visual.dialog(dialog)
                listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE).forEach { which ->
                    dialog.getButton(which)?.apply { setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null }
                }
            }
    }
}
