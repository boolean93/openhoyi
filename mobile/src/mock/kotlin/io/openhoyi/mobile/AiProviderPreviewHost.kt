package io.openhoyi.mobile

import android.app.Activity
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * Mock-only offline visual preview for all multi-provider UI states.
 * Because AiKeyActivity keeps FLAG_SECURE (blackening adb screencap), QA & Design use this
 * offline preview host to inspect pixel-accurate Studio components across themes and font sizes
 * without ever reading real keys, sessions, or network state.
 */
internal class AiProviderPreviewHost(
    private val activity: Activity,
    private val context: Context,
    initialScene: String = SCENE_OVERVIEW,
) {
    companion object {
        const val EXTRA_SCENE = "previewMultiProvider"
        const val SCENE_SETTINGS = "settings_card"
        const val SCENE_OVERVIEW = "providers_overview"
        const val SCENE_FORMS = "provider_forms"
        const val SCENE_CHAT_ONBOARDING = "chat_onboarding"
        const val SCENE_CHAT_SWITCHER = "chat_switcher"
        const val SCENE_CHAT_ERRORS = "chat_errors"
    }

    private val visual = SettingsVisualStyle(context)
    private val style = visual.palette
    private val english = AiChatProviderUi.isEnglish(context)
    private var currentScene = initialScene
    private val contentHost = style.column("ai/preview/multi-provider-content")
    private var activePresentation: AiChatPresentation? = null

    val root: LinearLayout = style.column("ai/preview/multi-provider-root").apply {
        setBackgroundColor(style.page)
        val tabBar = style.row("ai/preview/multi-provider-tabs").apply {
            setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
            gravity = Gravity.CENTER_VERTICAL
        }
        val scenes = listOf(
            SCENE_SETTINGS to (if (english) "Settings" else "设置卡片"),
            SCENE_OVERVIEW to (if (english) "Overview" else "服务商总览"),
            SCENE_FORMS to (if (english) "CF & Custom" else "CF与自定义表单"),
            SCENE_CHAT_ONBOARDING to (if (english) "No-Key" else "无Key引导"),
            SCENE_CHAT_SWITCHER to (if (english) "Switcher" else "分组切换器"),
            SCENE_CHAT_ERRORS to (if (english) "Errors" else "错误动作条"),
        )
        scenes.forEachIndexed { idx, (sceneId, label) ->
            tabBar.addView(style.button(Button(context), outline = true).apply {
                text = label
                tag = "ai/preview/tab/$sceneId"
                setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
                setOnClickListener { renderScene(sceneId) }
            }, LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = style.dp(8) })
        }
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabBar, ViewGroup.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(-1, -2))
        addView(contentHost, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    init {
        renderScene(currentScene)
    }

    private fun sampleProviders(): List<AiProviderConfig> {
        val ds = AiProviderCatalog.deepSeekPreset()
        val cf = AiProviderCatalog.preset(AiProviderCatalog.CLOUDFLARE_ID)!!.copy(
            accountId = "a1b2c3d4e5f67890",
            baseUrl = AiProviderCatalog.cloudflareBaseUrl("a1b2c3d4e5f67890"),
        )
        val ollama = AiProviderCatalog.preset(AiProviderCatalog.OLLAMA_ID)!!.copy(
            baseUrl = "http://192.168.1.88:11434/v1",
        )
        val custom = AiCustomProviderRecord(
            id = "custom-preview01",
            name = "My OneAPI",
            baseUrl = "https://gateway.example.com/v1",
            models = listOf("gpt-4o", "claude-sonnet-4"),
            images = true,
            contextTokens = 131_072L,
            allowInsecureLanHttp = false,
        ).toProviderConfig()
        return listOf(ds, cf, ollama, custom)
    }

    private fun renderScene(scene: String) {
        currentScene = scene
        activePresentation?.dismissOptions()
        activePresentation?.closeImagePreviews()
        activePresentation = null
        contentHost.removeAllViews()
        when (scene) {
            SCENE_SETTINGS -> renderSettingsCard()
            SCENE_OVERVIEW -> renderOverview()
            SCENE_FORMS -> renderForms()
            SCENE_CHAT_ONBOARDING -> renderChatOnboarding()
            SCENE_CHAT_SWITCHER -> renderChatSwitcher()
            SCENE_CHAT_ERRORS -> renderChatErrors()
            else -> renderOverview()
        }
    }

    private fun scrollableContainer(): LinearLayout {
        val inner = style.column().apply {
            setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(24))
        }
        val scroller = ScrollView(context).apply { addView(inner, ViewGroup.LayoutParams(-1, -2)) }
        contentHost.addView(scroller, LinearLayout.LayoutParams(-1, -1))
        return inner
    }

    private fun renderSettingsCard() {
        val container = scrollableContainer()
        val card = style.column("settings/ai/config").apply {
            setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12))
            background = style.shape(style.surface, true, 16)
        }
        AiSettingsCard.buildCard(
            context = context,
            style = style,
            card = card,
            summaryProvider = {
                AiSettingsCard.Summary(
                    providerStatus = if (english) "DeepSeek · Configured" else "DeepSeek · 已配置",
                    configuredCountText = context.getString(R.string.ai_providers_configured_count, 4),
                    modelSummary = "DeepSeek · Flash",
                    thinkingLabelRes = R.string.ai_reasoning_title,
                    thinkingValue = context.getString(R.string.ai_reasoning_low),
                    reviewSummary = context.getString(R.string.ai_providers_review_binding_summary, "DeepSeek Flash"),
                    reviewSubtitle = context.getString(R.string.ai_providers_review_binding_subtitle),
                    canOpenReviewDirectly = true,
                )
            },
            showReview = true,
            showMockPreview = false,
        )
        container.addView(card, LinearLayout.LayoutParams(-1, -2))
    }

    private fun renderOverview() {
        val container = scrollableContainer()
        val configured = sampleProviders()
        val configuredIds = configured.map { it.id }.toSet()
        AiProviderEditorUi.buildOverview(
            context = context,
            visual = visual,
            container = container,
            data = AiProviderEditorUi.OverviewData(
                configuredProviders = configured,
                activeProviderId = AiProviderCatalog.DEEPSEEK_ID,
                selectedModelOf = { it.models.first().id },
                allPresets = AiProviderCatalog.presets,
                isConfigured = { it.id in configuredIds },
                showReviewSection = true,
                reviewEnabled = true,
                reviewBindingLabel = "DeepSeek · Flash",
                reviewBillingDisclosure = context.getString(R.string.ai_providers_review_binding_billing, "DeepSeek", "Flash"),
                reviewBindingUnavailable = false,
                reviewRevocationUnconfirmed = false,
                canToggleReview = true,
            ),
            callbacks = AiProviderEditorUi.OverviewCallbacks(
                onSelectActive = {},
                onEditProvider = {},
                onAddCustom = {},
                onToggleReview = {},
                onChangeReviewBinding = {},
            ),
        )
    }

    private fun renderForms() {
        val container = scrollableContainer()
        container.addView(
            AiProviderEditorUi.buildCloudflarePreviewCard(
                context = context,
                visual = visual,
                accountId = "a1b2c3d4e5f67890",
                selectedModels = setOf("@cf/qwen/qwen3-30b-a3b-fp8", "@cf/meta/llama-4-scout-17b-16e-instruct"),
                testState = AiProviderEditorUi.TestUiState(successLatencyMs = 142L),
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        container.addView(
            AiProviderEditorUi.buildCustomFormPreviewCard(
                context = context,
                visual = visual,
                name = if (english) "LAN Ollama (No Key · Amber Warning)" else "局域网自定义（免密钥 · 琥珀提示）",
                baseUrl = "http://192.168.1.88:11434/v1",
                hasKey = false,
                models = "qwen3:8b, qwen2.5:7b",
                allowLanHttp = true,
                testState = AiProviderEditorUi.TestUiState(successLatencyMs = 28L),
            ),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) },
        )
        container.addView(
            AiProviderEditorUi.buildCustomFormPreviewCard(
                context = context,
                visual = visual,
                name = if (english) "LAN HTTP with Key (Red Risk + Test Failure)" else "局域网明文带密钥（语义红强警示 + 测通失败）",
                baseUrl = "http://192.168.1.88:8000/v1",
                hasKey = true,
                models = "local-vllm-model",
                allowLanHttp = true,
                testState = AiProviderEditorUi.TestUiState(errorMessage = context.getString(R.string.ai_providers_test_fail_auth, 401)),
            ),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) },
        )
    }

    private fun renderChatOnboarding() {
        val presentation = AiChatPresentation(
            context = context,
            visual = visual,
            initialDraft = "",
            selectionStart = 0,
            selectionEnd = 0,
            onBack = { activity.finish() },
            onNewChat = {},
            onKey = { renderScene(SCENE_OVERVIEW) },
            onSendOrStop = {},
            onModel = { renderScene(SCENE_CHAT_SWITCHER) },
            onSelectTemplate = {},
        )
        activePresentation = presentation
        contentHost.addView(presentation.root, LinearLayout.LayoutParams(-1, -1))
        presentation.render(
            lines = emptyList(),
            draft = "",
            busy = false,
            statusText = "",
            noConfiguredProvider = true,
        )
    }

    private fun renderChatSwitcher() {
        val configured = sampleProviders()
        val sheet = AiChatProviderUi.buildSwitcherSheetContent(
            context = context,
            style = style,
            providers = configured,
            activeProviderId = AiProviderCatalog.CLOUDFLARE_ID,
            activeModelId = "@cf/qwen/qwen3-30b-a3b-fp8",
            onSelect = { _, _ -> },
            onManageProviders = { renderScene(SCENE_OVERVIEW) },
        )
        contentHost.addView(sheet, LinearLayout.LayoutParams(-1, -1))
    }

    private fun renderChatErrors() {
        val sampleLines = listOf(
            AiChatLine(true, if (english) "Analyze this extraction with Cloudflare Qwen3" else "用 Cloudflare Qwen3 分析这杯萃取"),
            AiChatLine(false, if (english) "Offline preview of real frameless header subtitle + recoverable action banners." else "离线预览：真实去框顶栏副标 + 可恢复错误与能力降级动作条。"),
        )
        val banners = listOf(
            AiActionBanner(context.getString(R.string.ai_error_auth), context.getString(R.string.ai_providers_go_configure_key), isDanger = true, tag = "ai/preview/banner-401"),
            AiActionBanner(context.getString(R.string.ai_error_rate), context.getString(R.string.ai_providers_switch_provider), isDanger = true, tag = "ai/preview/banner-429"),
            AiActionBanner(context.getString(R.string.ai_providers_error_model_not_found), context.getString(R.string.ai_providers_check_model_config), isDanger = true, tag = "ai/preview/banner-404"),
            AiActionBanner(context.getString(R.string.ai_providers_pdf_deepseek_only), context.getString(R.string.ai_providers_switch_to_deepseek), isDanger = false, tag = "ai/preview/banner-pdf"),
            AiActionBanner(context.getString(R.string.ai_model_image_unavailable), context.getString(R.string.ai_providers_switch_model), isDanger = false, tag = "ai/preview/banner-vision"),
            AiActionBanner(context.getString(R.string.ai_providers_error_context_too_small), context.getString(R.string.ai_providers_switch_model), isDanger = true, tag = "ai/preview/banner-window"),
        )
        var bannerIndex = 0
        lateinit var presentation: AiChatPresentation
        fun renderBannerAt(idx: Int) {
            bannerIndex = idx % banners.size
            val active = banners[bannerIndex]
            presentation.render(
                lines = sampleLines,
                draft = "",
                busy = false,
                statusText = "",
                headerSubtitle = "Cloudflare · qwen3-30b ▾",
                thinkingMenuTitle = null,
                documentOcrSupported = false,
                actionBanner = active.copy(onAction = { renderBannerAt(bannerIndex + 1) }),
            )
        }
        presentation = AiChatPresentation(
            context = context,
            visual = visual,
            initialDraft = "",
            selectionStart = 0,
            selectionEnd = 0,
            onBack = { activity.finish() },
            onNewChat = {},
            onKey = { renderScene(SCENE_OVERVIEW) },
            onSendOrStop = { renderBannerAt(bannerIndex + 1) },
            onModel = { renderScene(SCENE_CHAT_SWITCHER) },
            onSelectTemplate = {},
        )
        activePresentation = presentation
        contentHost.addView(presentation.root, LinearLayout.LayoutParams(-1, -1))
        renderBannerAt(0)
    }

    fun destroy() {
        activePresentation?.dismissOptions()
        activePresentation?.closeImagePreviews()
        activePresentation = null
    }
}
