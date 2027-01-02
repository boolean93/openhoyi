package io.openhoyi.mobile

import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Settings is only an entry point; credential, session and consent owners stay unchanged. */
internal object AiSettingsCard {
    internal data class Summary(
        val providerStatus: String,
        val configuredCountText: String,
        val modelSummary: String,
        val thinkingLabelRes: Int?,
        val thinkingValue: String?,
        val reviewSummary: String?,
        val reviewSubtitle: String?,
        val canOpenReviewDirectly: Boolean,
    )

    fun create(activity: MainActivity, style: TaskProductVisualStyle): View {
        val refresh = mutableListOf<() -> Unit>()
        val registry = AiProviderRegistry.get(activity)
        val credentials = AiProviderKeyStore(activity)
        val card = object : LinearLayout(activity) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) {
                    registry.invalidateCache()
                    refresh.forEach { it() }
                }
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            tag = "settings/ai/config"
            setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12))
            background = style.shape(style.surface, true, 16)
            markSettingsGroupMaterial(style)
        }
        fun openChat(action: String? = null) {
            activity.startActivity(Intent(activity, AiChatActivity::class.java)
                .apply { action?.let { putExtra(AiChatActivity.SETTINGS_ENTRY, it) } })
        }
        fun openKey(review: Boolean = false) {
            activity.startActivity(Intent(activity, AiKeyActivity::class.java)
                .apply { if (review) putExtra(AiKeyActivity.SETTINGS_REVIEW, true) })
        }
        fun computeSummary(): Summary {
            val english = AiChatProviderUi.isEnglish(activity)
            val configured = registry.configuredProviders(credentials)
            val active = registry.activeProvider(credentials)
            val activeModel = registry.selectedModel(active)
            val activeReady = registry.isConfigured(active, credentials)
            val activeStatus = when {
                credentials.status(active.id) == AiKeyStatus.UNAVAILABLE -> activity.getString(R.string.settings_ai_key_unavailable)
                activeReady -> "${AiProviderCatalog.shortProviderLabel(active, english)} · ${activity.getString(R.string.ai_providers_status_configured)}"
                else -> activity.getString(R.string.settings_ai_not_set)
            }
            val modelSummary = if (activeReady) {
                "${AiProviderCatalog.shortProviderLabel(active, english)} · ${AiProviderCatalog.shortModelLabel(active, activeModel.id)}"
            } else {
                activity.getString(if (credentials.status(active.id) == AiKeyStatus.UNAVAILABLE)
                    R.string.settings_ai_key_unavailable else R.string.settings_ai_not_set)
            }
            val (thinkingTitle, thinkingVal) = when (activeModel.thinking) {
                AiThinkingControl.NONE -> null to null
                AiThinkingControl.EFFORT_LOW_HIGH_MAX ->
                    R.string.ai_reasoning_title to activity.getString(AiReasoningPreference.read(activity).label)
                AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH -> {
                    val effort = AiReasoningPreference.read(activity)
                    val label = when (effort) {
                        AiReasoningEffort.LOW -> activity.getString(R.string.ai_reasoning_low)
                        AiReasoningEffort.HIGH -> activity.getString(R.string.ai_providers_reasoning_medium)
                        AiReasoningEffort.MAX -> activity.getString(R.string.ai_reasoning_high)
                    }
                    R.string.ai_reasoning_title to label
                }
                AiThinkingControl.TOGGLE_ENABLE_THINKING, AiThinkingControl.TOGGLE_THINKING_OBJECT -> {
                    val on = registry.isThinkingEnabled(active.id)
                    R.string.ai_providers_thinking_mode_title to activity.getString(
                        if (on) R.string.ai_providers_thinking_mode_on else R.string.ai_providers_thinking_mode_off,
                    )
                }
            }
            val reviews = if (!BuildConfig.MOCK_MODE) (activity.application as MobileApplication).shotReviews else null
            val reviewSummary = reviews?.let { r ->
                val ref = r.binding()
                val boundProvider = registry.resolveProvider(ref.providerId)
                val boundName = boundProvider?.let {
                    "${AiProviderCatalog.shortProviderLabel(it, english)} ${AiProviderCatalog.shortModelLabel(it, ref.modelId)}"
                } ?: ref.modelId
                when {
                    r.revocationUnconfirmed -> activity.getString(R.string.shot_review_revoke_failed)
                    r.bindingUnavailable() -> activity.getString(R.string.ai_providers_review_binding_reselect)
                    configured.isEmpty() -> activity.getString(R.string.settings_hig_ai_configure_key)
                    r.enabled() -> activity.getString(R.string.ai_providers_review_binding_summary, boundName)
                    else -> activity.getString(R.string.settings_ai_off)
                }
            }
            return Summary(
                providerStatus = activeStatus,
                configuredCountText = activity.getString(R.string.ai_providers_configured_count, configured.size),
                modelSummary = modelSummary,
                thinkingLabelRes = thinkingTitle,
                thinkingValue = thinkingVal,
                reviewSummary = reviewSummary,
                reviewSubtitle = if (reviews != null) activity.getString(R.string.ai_providers_review_binding_subtitle) else null,
                canOpenReviewDirectly = configured.isNotEmpty(),
            )
        }
        return buildCard(
            context = activity,
            style = style,
            card = card,
            summaryProvider = ::computeSummary,
            refreshCallbacks = refresh,
            showReview = !BuildConfig.MOCK_MODE,
            showMockPreview = BuildConfig.MOCK_MODE,
            onOpenChat = ::openChat,
            onOpenKey = ::openKey,
            onOpenPreview = {
                activity.startActivity(Intent().setClassName(activity, "io.openhoyi.mobile.AiChatPreviewActivity"))
            },
        )
    }

    /** Shared visual builder reused by both real Settings and Mock offline preview. */
    fun buildCard(
        context: Context,
        style: TaskProductVisualStyle,
        card: LinearLayout,
        summaryProvider: () -> Summary,
        refreshCallbacks: MutableList<() -> Unit> = mutableListOf(),
        showReview: Boolean = true,
        showMockPreview: Boolean = false,
        onOpenChat: (String?) -> Unit = {},
        onOpenKey: (Boolean) -> Unit = {},
        onOpenPreview: () -> Unit = {},
    ): View {
        fun addRow(
            id: String,
            titleProvider: () -> String?,
            subtitleProvider: (() -> String?)? = null,
            valueProvider: (() -> String?)? = null,
            click: () -> Unit,
        ) {
            val divider: View? = if (card.childCount > 0) {
                View(context).apply { setBackgroundColor(style.border) }.also {
                    card.addView(it, LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                        topMargin = style.dp(1); bottomMargin = style.dp(1)
                    })
                }
            } else null
            val entry = style.row(id).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(8))
                style.clickable(this)
                setOnClickListener { click() }
            }
            val titleCol = style.column()
            val titleView = style.text("", TaskProductVisualStyle.body).apply {
                setSingleLine(false); maxLines = Int.MAX_VALUE
            }
            titleCol.addView(titleView, LinearLayout.LayoutParams(-1, -2))
            val subView: TextView? = subtitleProvider?.let {
                style.text("", AiChatProviderUi.monoHintType, secondary = true).apply {
                    setSingleLine(false); maxLines = 2
                    titleCol.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
                }
            }
            entry.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
            val detail: TextView? = valueProvider?.let {
                style.text("", TaskProductVisualStyle.auxiliary, secondary = true).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    setSingleLine(false); maxLines = 2
                    entry.addView(this, LinearLayout.LayoutParams(0, -2, 0.85f).apply { marginStart = style.dp(12) })
                }
            }
            entry.addView(style.text("›", TaskProductVisualStyle.body, secondary = true),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(10) })
            fun update() {
                val title = titleProvider()
                val visible = !title.isNullOrEmpty()
                entry.visibility = if (visible) View.VISIBLE else View.GONE
                divider?.visibility = if (visible) View.VISIBLE else View.GONE
                if (!visible) return
                titleView.text = title
                val sub = subtitleProvider?.invoke()
                subView?.text = sub.orEmpty()
                subView?.visibility = if (sub.isNullOrBlank()) View.GONE else View.VISIBLE
                val current = valueProvider?.invoke()
                detail?.text = current.orEmpty()
                entry.contentDescription = listOfNotNull(title, sub, current).filter { it.isNotBlank() }.joinToString(", ")
            }
            for (index in 0 until entry.childCount) {
                entry.getChildAt(index).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            refreshCallbacks += ::update
            update()
            style.add(card, entry)
        }

        style.action(card, context.getString(R.string.settings_ai_open), "settings/ai-assistant", top = 0) { onOpenChat(null) }
            .apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        addRow(
            id = "settings/ai/key",
            titleProvider = { context.getString(R.string.ai_providers_title) },
            subtitleProvider = { summaryProvider().configuredCountText },
            valueProvider = { summaryProvider().providerStatus },
        ) { onOpenKey(false) }
        addRow(
            id = "settings/ai/model",
            titleProvider = { context.getString(R.string.settings_ai_model) },
            valueProvider = { summaryProvider().modelSummary },
        ) { onOpenChat(AiChatActivity.SETTINGS_MODEL) }
        addRow(
            id = "settings/ai/reasoning",
            titleProvider = { summaryProvider().thinkingLabelRes?.let(context::getString) },
            valueProvider = { summaryProvider().thinkingValue },
        ) { onOpenChat(AiChatActivity.SETTINGS_REASONING) }
        if (showReview) {
            addRow(
                id = "settings/ai/review",
                titleProvider = { context.getString(R.string.settings_ai_review) },
                subtitleProvider = { summaryProvider().reviewSubtitle },
                valueProvider = { summaryProvider().reviewSummary },
            ) { onOpenKey(summaryProvider().canOpenReviewDirectly) }
        }
        addRow(
            id = "settings/ai/usage",
            titleProvider = { context.getString(R.string.ai_usage_title) },
        ) { onOpenChat(AiChatActivity.SETTINGS_USAGE) }
        if (showMockPreview) {
            style.divider(card, top = 1, bottom = 4)
            style.action(card, context.getString(R.string.ai_preview_title), "settings/ai-chat-preview", top = 0) {
                onOpenPreview()
            }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        }
        return card
    }
}

/** Matches the fresh conversation's actual model; unreadable history is not empty. */
internal fun settingsObservedModel(session: AiSessionLoad): String? {
    val id = when (session) {
        AiSessionLoad.Empty -> AiProtocolHistory.empty().modelId
        is AiSessionLoad.Ready -> session.session.modelId
        AiSessionLoad.Unavailable -> return null
    }
    return AiModelPolicy.models.firstOrNull { it.id == id }?.label ?: id
}
