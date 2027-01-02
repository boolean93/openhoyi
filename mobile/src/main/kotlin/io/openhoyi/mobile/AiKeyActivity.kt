package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.ClipboardManager
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Multi-provider & write-only credential manager.
 * Retains FLAG_SECURE across all screens, write-only API key input with no autofill/selection/copy,
 * clears unsaved drafts onPause/onSaveInstanceState, and preserves legacy DeepSeek storage untouched.
 */
class AiKeyActivity : ThemedActivity() {
    companion object {
        internal const val SETTINGS_REVIEW = "io.openhoyi.mobile.ai.settings-review"
        internal const val EXTRA_PROVIDER_ID = "io.openhoyi.mobile.ai.provider-id"
        internal const val EXTRA_ADD_CUSTOM = "io.openhoyi.mobile.ai.add-custom"
    }

    private lateinit var input: EditText
    private lateinit var status: TextView
    private var shotReviewSwitch: Switch? = null
    private lateinit var visual: SettingsVisualStyle
    private lateinit var contentHost: LinearLayout
    private var currentProviderId: String? = null
    private var addingCustom = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var testJob: Job? = null
    private var activeDialog: AlertDialog? = null

    private val reviews get() = (application as MobileApplication).shotReviews
    private val registry by lazy { AiProviderRegistry.get(this) }
    private val providerKeys by lazy { AiProviderKeyStore(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        visual = SettingsVisualStyle(this)
        val body = visual.page(this, R.string.ai_providers_title, R.string.ai_key_help, 640, "ai-key")
        contentHost = visual.palette.column("ai/providers/content-host")
        visual.palette.add(body, contentHost, 8)
        input = createSecureKeyInput()
        status = visual.palette.text("", TaskProductVisualStyle.body)

        val requestedProvider = intent.getStringExtra(EXTRA_PROVIDER_ID)
        val requestedAdd = intent.getBooleanExtra(EXTRA_ADD_CUSTOM, false)
        when {
            requestedAdd -> showProviderForm(provider = null, isNewCustom = true)
            !requestedProvider.isNullOrBlank() -> {
                val target = registry.resolveProvider(requestedProvider)
                if (target != null) showProviderForm(target, isNewCustom = false)
                else showOverview()
            }
            else -> showOverview()
        }
        if (intent.getBooleanExtra(SETTINGS_REVIEW, false)) {
            shotReviewSwitch?.requestFocus()
        }
    }

    @Deprecated("Back navigation")
    override fun onBackPressed() {
        if ((currentProviderId != null || addingCustom) &&
            intent.getStringExtra(EXTRA_PROVIDER_ID).isNullOrBlank() &&
            !intent.getBooleanExtra(EXTRA_ADD_CUSTOM, false)
        ) {
            clearUnsavedKey()
            showOverview()
            return
        }
        super.onBackPressed()
    }

    private fun createSecureKeyInput(hintRes: Int = R.string.ai_key_input): EditText = EditText(this).apply {
        hint = getString(hintRes)
        contentDescription = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
        filters = arrayOf(InputFilter.LengthFilter(512))
        isSaveEnabled = false; isSaveFromParentEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isLongClickable = false; setTextIsSelectable(false)
        val noSelection = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode?, menu: Menu?) = false
            override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?) = false
            override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?) = false
            override fun onDestroyActionMode(mode: ActionMode?) = Unit
        }
        customSelectionActionModeCallback = noSelection
        customInsertionActionModeCallback = noSelection
        visual.input(this)
    }

    private fun showOverview() {
        testJob?.cancel()
        currentProviderId = null
        addingCustom = false
        clearUnsavedKey()
        registry.invalidateCache()
        val english = AiChatProviderUi.isEnglish(this)
        val configured = registry.configuredProviders(providerKeys)
        val active = registry.activeProvider(providerKeys)
        val presets = AiProviderCatalog.presets.mapNotNull { registry.resolveProvider(it.id) }
        val reviewRef = if (!BuildConfig.MOCK_MODE) reviews.binding() else AiProviderModelRef(AiProviderCatalog.DEEPSEEK_ID, AiModelPolicy.FLASH)
        val boundProvider = registry.resolveProvider(reviewRef.providerId)
        val boundProviderName = boundProvider?.displayName(english) ?: reviewRef.providerId
        val boundModelLabel = boundProvider?.let { AiProviderCatalog.shortModelLabel(it, reviewRef.modelId) } ?: reviewRef.modelId
        val overviewData = AiProviderEditorUi.OverviewData(
            configuredProviders = configured,
            activeProviderId = active.id,
            selectedModelOf = { p -> registry.selectedModelId(p) },
            allPresets = presets,
            isConfigured = { p -> registry.isConfigured(p, providerKeys) },
            showReviewSection = !BuildConfig.MOCK_MODE,
            reviewEnabled = !BuildConfig.MOCK_MODE && reviews.enabled(),
            reviewBindingLabel = "$boundProviderName · $boundModelLabel",
            reviewBillingDisclosure = getString(R.string.ai_providers_review_binding_billing, boundProviderName, boundModelLabel),
            reviewBindingUnavailable = !BuildConfig.MOCK_MODE && reviews.bindingUnavailable(),
            reviewRevocationUnconfirmed = !BuildConfig.MOCK_MODE && reviews.revocationUnconfirmed,
            canToggleReview = !BuildConfig.MOCK_MODE && (reviews.isBindingReady() || reviews.enabled() || reviews.revocationUnconfirmed),
        )
        shotReviewSwitch = AiProviderEditorUi.buildOverview(
            context = this,
            visual = visual,
            container = contentHost,
            data = overviewData,
            callbacks = AiProviderEditorUi.OverviewCallbacks(
                onSelectActive = { provider ->
                    registry.setActive(provider.id)
                    showOverview()
                },
                onEditProvider = { provider -> showProviderForm(provider, isNewCustom = false) },
                onAddCustom = { showProviderForm(provider = null, isNewCustom = true) },
                onToggleReview = { checked ->
                    if (!BuildConfig.MOCK_MODE) {
                        if (!reviews.setEnabled(checked)) {
                            showInfoDialog(getString(if (checked) R.string.ai_key_failed else R.string.shot_review_revoke_failed))
                        }
                        showOverview()
                    }
                },
                onChangeReviewBinding = ::showReviewBindingPicker,
            ),
        )
    }

    private fun showReviewBindingPicker() {
        if (BuildConfig.MOCK_MODE) return
        val english = AiChatProviderUi.isEnglish(this)
        val configured = registry.configuredProviders(providerKeys)
        if (configured.isEmpty()) return
        val options = configured.flatMap { p ->
            p.models.map { m ->
                AiProviderModelRef(p.id, m.id) to "${p.displayName(english)} · ${AiProviderCatalog.shortModelLabel(p, m.id)}"
            }
        }
        val currentRef = reviews.binding()
        val checkedIdx = options.indexOfFirst { it.first == currentRef }.coerceAtLeast(0)
        activeDialog?.dismiss()
        activeDialog = AlertDialog.Builder(this)
            .setTitle(R.string.ai_providers_review_binding_title)
            .setSingleChoiceItems(options.map { it.second }.toTypedArray(), checkedIdx) { dialog, at ->
                val chosen = options[at].first
                val provider = registry.resolveProvider(chosen.providerId)
                dialog.dismiss()
                if (provider != null) {
                    val wasEnabled = reviews.enabled()
                    val pName = provider.displayName(english)
                    val mLabel = AiProviderCatalog.shortModelLabel(provider, chosen.modelId)
                    activeDialog = AlertDialog.Builder(this)
                        .setTitle(R.string.ai_providers_review_binding_title)
                        .setMessage(getString(R.string.ai_providers_review_binding_billing, pName, mLabel))
                        .setNegativeButton(R.string.ai_cancel, null)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            registry.setAutoShotReviewBinding(chosen)
                            if (wasEnabled) reviews.setEnabled(true, chosen)
                            else reviews.clearBindingLostNotice()
                            showOverview()
                        }
                        .create().also { it.show(); visual.dialog(it) }
                }
            }
            .setNegativeButton(R.string.ai_cancel, null)
            .create().also { it.show(); visual.dialog(it) }
    }

    private fun showProviderForm(provider: AiProviderConfig?, isNewCustom: Boolean) {
        testJob?.cancel()
        addingCustom = isNewCustom
        currentProviderId = provider?.id
        shotReviewSwitch = null
        contentHost.removeAllViews()
        val style = visual.palette
        val english = AiChatProviderUi.isEnglish(this)
        val isDeepSeek = provider?.id == AiProviderCatalog.DEEPSEEK_ID
        val isCloudflare = provider?.id == AiProviderCatalog.CLOUDFLARE_ID
        val isOllama = provider?.id == AiProviderCatalog.OLLAMA_ID
        val isCustom = isNewCustom || (provider?.custom == true)

        val card = style.column("ai/providers/editor-card").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            setPadding(style.dp(18), style.dp(18), style.dp(18), style.dp(18))
            keepOwnBackdropTreatment()
            style.add(contentHost, this, 8)
        }

        // Top back-to-overview button (unless launched directly for a specific provider)
        if (intent.getStringExtra(EXTRA_PROVIDER_ID).isNullOrBlank() && !intent.getBooleanExtra(EXTRA_ADD_CUSTOM, false)) {
            style.button(Button(this), outline = false).apply {
                text = "‹ ${getString(R.string.ai_providers_title)}"
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(4), style.dp(8), style.dp(4))
                setOnClickListener { clearUnsavedKey(); showOverview() }
                card.addView(this, LinearLayout.LayoutParams(-2, -2))
            }
        }

        val formTitle = when {
            isNewCustom -> getString(R.string.ai_providers_add_custom).removePrefix("+ ")
            provider != null -> provider.displayName(english)
            else -> getString(R.string.ai_providers_title)
        }
        card.addView(style.text(formTitle, AiChatProviderUi.cardTitleType).apply {
            setSingleLine(false); maxLines = 2
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })

        // Capability badge
        val capBadgeText = when {
            isDeepSeek -> getString(R.string.ai_providers_tag_native)
            isOllama -> getString(R.string.ai_providers_tag_local)
            else -> getString(R.string.ai_providers_tag_openai)
        }
        card.addView(AiChatProviderUi.monochromeBadge(this, style, capBadgeText),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(6) })

        status = style.text("", TaskProductVisualStyle.auxiliary, secondary = true).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE
        }
        card.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        // Form fields state
        val nameInput: EditText? = if (isCustom) EditText(this).apply {
            hint = getString(R.string.ai_providers_field_name)
            setText(provider?.name.orEmpty())
            filters = arrayOf(InputFilter.LengthFilter(80))
            visual.input(this)
        } else null

        val cfAccountInput: EditText? = if (isCloudflare) EditText(this).apply {
            hint = getString(R.string.ai_providers_cf_account_id)
            setText(provider?.accountId.orEmpty())
            filters = arrayOf(InputFilter.LengthFilter(64))
            visual.input(this)
        } else null

        val cfUrlPreview: TextView? = if (isCloudflare) {
            val initial = provider?.accountId.orEmpty()
            AiProviderEditorUi.buildMonospacePreview(
                this, style,
                if (initial.isBlank()) getString(R.string.ai_providers_cf_url_placeholder)
                else getString(R.string.ai_providers_cf_url_preview, AiProviderCatalog.cloudflareBaseUrl(initial)),
            )
        } else null

        var allowLanHttp = when {
            isOllama -> true
            provider != null -> provider.allowInsecureLanHttp
            else -> false
        }
        var visionEnabled = when {
            isOllama -> registry.state().presetVisionOverrides[AiProviderCatalog.OLLAMA_ID] ?: false
            isCustom && provider != null -> provider.models.firstOrNull()?.images ?: true
            isCustom -> true
            else -> provider?.models?.firstOrNull()?.images ?: true
        }
        var contextTokens = when {
            isOllama -> registry.state().presetContextOverrides[AiProviderCatalog.OLLAMA_ID] ?: 32_768L
            isCustom && provider != null -> provider.models.firstOrNull()?.contextTokens ?: 131_072L
            isCustom -> 131_072L
            else -> provider?.models?.firstOrNull()?.contextTokens ?: 131_072L
        }

        val baseUrlInput: EditText? = when {
            isDeepSeek || isCloudflare -> null
            isOllama -> EditText(this).apply {
                hint = AiProviderCatalog.OLLAMA_PLACEHOLDER_URL
                setText(provider?.baseUrl.orEmpty())
                filters = arrayOf(InputFilter.LengthFilter(512))
                visual.input(this)
            }
            isCustom -> EditText(this).apply {
                hint = "https://api.example.com/v1"
                setText(provider?.baseUrl.orEmpty())
                filters = arrayOf(InputFilter.LengthFilter(512))
                visual.input(this)
            }
            else -> EditText(this).apply {
                hint = provider?.defaultBaseUrl.orEmpty()
                setText(registry.state().presetBaseUrlOverrides[provider?.id].orEmpty())
                filters = arrayOf(InputFilter.LengthFilter(512))
                visual.input(this)
            }
        }

        val endpointPreview: TextView? = if (isCustom || isOllama) {
            AiProviderEditorUi.buildMonospacePreview(
                this, style,
                getString(R.string.ai_providers_endpoint_preview, AiProviderCatalog.normalizeChatCompletionsUrl(baseUrlInput?.text?.toString().orEmpty())),
            )
        } else null

        val keyHintRes = when {
            isCloudflare -> R.string.ai_providers_cf_api_token
            isOllama || isCustom -> R.string.ai_providers_field_api_key_optional
            else -> R.string.ai_key_input
        }
        input = createSecureKeyInput(keyHintRes)

        val cfCheckboxes = mutableMapOf<String, CheckBox>()
        val cfCustomModelInput: EditText? = if (isCloudflare) EditText(this).apply {
            hint = getString(R.string.ai_providers_cf_custom_model)
            val existingExtra = provider?.models?.map { it.id }?.filter { id ->
                AiProviderCatalog.cloudflareRecommendedModels.none { it.id == id }
            }.orEmpty()
            setText(existingExtra.joinToString(", "))
            visual.input(this)
        } else null

        val modelsInput: EditText? = if (!isDeepSeek && !isCloudflare) EditText(this).apply {
            hint = getString(R.string.ai_providers_field_models_hint)
            val initial = provider?.models?.joinToString(", ") { it.id }.orEmpty()
            setText(initial)
            minLines = 1; maxLines = 3
            visual.input(this)
        } else null

        // Tiered LAN plaintext HTTP warning host (amber for keyless, semantic red when key non-empty)
        val lanWarningHost = style.column("ai/providers/lan-warning-host")
        fun refreshLanWarning() {
            lanWarningHost.removeAllViews()
            val urlNow = baseUrlInput?.text?.toString()?.trim().orEmpty()
            if (allowLanHttp && urlNow.startsWith("http://", ignoreCase = true)) {
                val hasKeyNow = input.text.toString().isNotBlank() ||
                    (provider != null && providerKeys.hasSavedKey(provider.id))
                val msg = getString(if (hasKeyNow) R.string.ai_providers_lan_red_warning else R.string.ai_providers_lan_amber_warning)
                lanWarningHost.addView(AiProviderEditorUi.warningBox(this, style, msg, danger = hasKeyNow),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            }
        }

        // Render primary fields per provider type
        if (nameInput != null) {
            card.addView(style.text(getString(R.string.ai_providers_field_name), TaskProductVisualStyle.auxiliary, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
            card.addView(nameInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        }
        if (isDeepSeek) {
            card.addView(style.text(getString(R.string.ai_providers_field_base_url_locked), TaskProductVisualStyle.auxiliary, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
            card.addView(AiProviderEditorUi.buildMonospacePreview(this, style, AiProviderCatalog.DEEPSEEK_BASE_URL),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
        }
        if (isCloudflare && cfAccountInput != null && cfUrlPreview != null) {
            card.addView(style.text(getString(R.string.ai_providers_cf_account_id), TaskProductVisualStyle.auxiliary, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
            card.addView(cfAccountInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
            card.addView(cfUrlPreview, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
            cfAccountInput.addTextChangedListener(AiProviderEditorUi.createTextWatcher { text ->
                val clean = text.trim()
                cfUrlPreview.text = if (clean.isEmpty()) getString(R.string.ai_providers_cf_url_placeholder)
                else getString(R.string.ai_providers_cf_url_preview, AiProviderCatalog.cloudflareBaseUrl(clean))
            })
        }
        if ((isCustom || isOllama) && baseUrlInput != null) {
            card.addView(style.text(getString(R.string.ai_providers_field_base_url), TaskProductVisualStyle.auxiliary, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
            card.addView(baseUrlInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
            endpointPreview?.let { preview ->
                card.addView(preview, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
                baseUrlInput.addTextChangedListener(AiProviderEditorUi.createTextWatcher { text ->
                    preview.text = getString(R.string.ai_providers_endpoint_preview, AiProviderCatalog.normalizeChatCompletionsUrl(text))
                    refreshLanWarning()
                })
            }
        }

        // Write-only API Key section
        card.addView(style.text(getString(if (isCloudflare) R.string.ai_providers_cf_api_token else R.string.ai_key_action), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        card.addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        input.addTextChangedListener(AiProviderEditorUi.createTextWatcher { refreshLanWarning() })

        HoyiUi.button(this, card, getString(R.string.ai_key_paste)) {
            val value = runCatching {
                getSystemService(ClipboardManager::class.java).primaryClip
                    ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
            }.getOrNull()
            if (value == null || !AiKeyCodec.valid(value)) {
                status.setText(R.string.ai_key_invalid)
            } else {
                input.setText(value)
                input.setSelection(input.length())
                input.requestFocus()
                refreshLanWarning()
            }
        }.also { visual.action(it, outline = true); it.setSingleLine(false); it.maxLines = Int.MAX_VALUE; it.ellipsize = null }

        // Models section
        if (isCloudflare) {
            card.addView(style.text(getString(R.string.ai_providers_cf_recommended_models), TaskProductVisualStyle.auxiliary, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })
            val currentIds = provider?.models?.map { it.id }?.toSet()
                ?: AiProviderCatalog.cloudflareRecommendedModels.map { it.id }.toSet()
            AiProviderCatalog.cloudflareRecommendedModels.forEach { m ->
                val cb = CheckBox(this).apply {
                    text = "${m.label}\n${m.id}"
                    style.apply(this, TaskProductVisualStyle.auxiliary)
                    isChecked = m.id in currentIds
                    minimumHeight = style.dp(48)
                }
                cfCheckboxes[m.id] = cb
                card.addView(cb, LinearLayout.LayoutParams(-1, -2))
            }
            cfCustomModelInput?.let { extra ->
                card.addView(style.text(getString(R.string.ai_providers_cf_custom_model), TaskProductVisualStyle.auxiliary, secondary = true),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
                card.addView(extra, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
            }
            card.addView(style.text(getString(R.string.ai_providers_cf_quota_hint), AiChatProviderUi.monoHintType, secondary = true).apply {
                setSingleLine(false); maxLines = Int.MAX_VALUE
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        } else if (modelsInput != null) {
            card.addView(style.text(getString(R.string.ai_providers_field_models), TaskProductVisualStyle.auxiliary, secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
            if (provider?.id == AiProviderCatalog.ARK_ID) {
                card.addView(style.text(getString(R.string.ai_providers_ark_hint), AiChatProviderUi.monoHintType, secondary = true),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
            }
            card.addView(modelsInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        }

        // Collapsible Advanced Settings (default collapsed)
        if (!isDeepSeek && !isCloudflare) {
            val advancedBody = style.column("ai/providers/advanced-body").apply { visibility = View.GONE }
            val advancedToggle = style.button(Button(this), outline = false).apply {
                text = "${getString(R.string.ai_providers_advanced_toggle)} ▸"
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(8), style.dp(8), style.dp(8))
                setOnClickListener {
                    val expand = advancedBody.visibility != View.VISIBLE
                    advancedBody.visibility = if (expand) View.VISIBLE else View.GONE
                    text = "${getString(R.string.ai_providers_advanced_toggle)} ${if (expand) "▾" else "▸"}"
                }
            }
            card.addView(advancedToggle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            card.addView(advancedBody, LinearLayout.LayoutParams(-1, -2))

            if (!isCustom && !isOllama && baseUrlInput != null) {
                advancedBody.addView(style.text(getString(R.string.ai_providers_field_base_url_override), TaskProductVisualStyle.auxiliary, secondary = true),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
                advancedBody.addView(baseUrlInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
            }
            if (isCustom || isOllama) {
                val visionSwitch = Switch(this).apply {
                    text = getString(R.string.ai_providers_vision_switch)
                    style.apply(this, TaskProductVisualStyle.auxiliary)
                    AiProviderEditorUi.applyStudioSwitchStyle(this, style)
                    minimumHeight = style.dp(48)
                    isChecked = visionEnabled
                    setOnCheckedChangeListener { _, checked -> visionEnabled = checked }
                }
                advancedBody.addView(visionSwitch, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
                advancedBody.addView(AiProviderEditorUi.buildContextWindowPicker(this, style, contextTokens) { contextTokens = it },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            }
            if (isCustom) {
                var syncingLan = false
                val lanSwitch = Switch(this).apply {
                    text = getString(R.string.ai_providers_lan_http_switch)
                    style.apply(this, TaskProductVisualStyle.auxiliary)
                    AiProviderEditorUi.applyStudioSwitchStyle(this, style)
                    minimumHeight = style.dp(48)
                    isChecked = allowLanHttp
                    setOnCheckedChangeListener { _, checked ->
                        if (syncingLan) return@setOnCheckedChangeListener
                        if (checked) {
                            activeDialog?.dismiss()
                            activeDialog = AlertDialog.Builder(this@AiKeyActivity)
                                .setTitle(R.string.ai_providers_lan_http_confirm_title)
                                .setMessage(R.string.ai_providers_lan_http_confirm_body)
                                .setNegativeButton(R.string.ai_cancel) { _, _ ->
                                    syncingLan = true; isChecked = false; syncingLan = false
                                    allowLanHttp = false; refreshLanWarning()
                                }
                                .setPositiveButton(android.R.string.ok) { _, _ ->
                                    allowLanHttp = true; refreshLanWarning()
                                }
                                .setOnCancelListener {
                                    syncingLan = true; isChecked = false; syncingLan = false
                                    allowLanHttp = false; refreshLanWarning()
                                }
                                .create().also { it.show(); visual.dialog(it) }
                        } else {
                            allowLanHttp = false
                            refreshLanWarning()
                        }
                    }
                }
                advancedBody.addView(lanSwitch, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            }
        }

        card.addView(lanWarningHost, LinearLayout.LayoutParams(-1, -2))
        refreshLanWarning()

        // Helper to collect current effective endpoint & model list for saving or testing
        fun effectiveUrl(): String = when {
            isDeepSeek -> AiProviderCatalog.DEEPSEEK_BASE_URL
            isCloudflare -> {
                val acct = cfAccountInput?.text?.toString()?.trim().orEmpty()
                if (acct.isEmpty()) "" else AiProviderCatalog.cloudflareBaseUrl(acct)
            }
            isCustom || isOllama -> AiProviderCatalog.normalizeBaseUrl(baseUrlInput?.text?.toString().orEmpty())
            else -> {
                val override = AiProviderCatalog.normalizeBaseUrl(baseUrlInput?.text?.toString().orEmpty())
                override.ifEmpty { provider?.defaultBaseUrl.orEmpty() }
            }
        }
        fun effectiveModels(): List<String> = when {
            isDeepSeek -> AiModelPolicy.models.map { it.id }
            isCloudflare -> {
                val checked = cfCheckboxes.filterValues { it.isChecked }.keys.toList()
                val extra = AiProviderEditorUi.parseModelIds(cfCustomModelInput?.text?.toString().orEmpty())
                (checked + extra).distinct()
            }
            else -> AiProviderEditorUi.parseModelIds(modelsInput?.text?.toString().orEmpty())
        }

        // Lightweight "Test connection" button + result display
        val testResultHost = style.column("ai/providers/test-result-host")
        fun renderTestState(state: AiProviderEditorUi.TestUiState) {
            testResultHost.removeAllViews()
            AiProviderEditorUi.testResultView(this, style, state)?.let {
                testResultHost.addView(it, LinearLayout.LayoutParams(-1, -2))
            }
        }
        val testButton = HoyiUi.button(this, card, getString(R.string.ai_providers_test_button)) {
            testJob?.cancel()
            val rawUrl = effectiveUrl()
            val models = effectiveModels()
            val testModel = models.firstOrNull()
            if (rawUrl.isBlank() || testModel == null) {
                renderTestState(AiProviderEditorUi.TestUiState(errorMessage = getString(
                    if (rawUrl.isBlank()) R.string.ai_providers_config_invalid_url else R.string.ai_providers_config_invalid_models,
                )))
                return@button
            }
            val typedKey = input.text.toString().trim()
            val allowOpt = isOllama || isCustom
            val hasStoredKey = provider != null && providerKeys.hasSavedKey(provider.id)
            if (typedKey.isNotEmpty() && !AiKeyCodec.valid(typedKey)) {
                renderTestState(AiProviderEditorUi.TestUiState(errorMessage = getString(R.string.ai_key_invalid)))
                return@button
            }
            if (!allowOpt && typedKey.isEmpty() && !hasStoredKey) {
                renderTestState(AiProviderEditorUi.TestUiState(errorMessage = getString(R.string.ai_key_invalid)))
                return@button
            }
            val debugOverride = provider?.let { AiDebugProxyOverride.resolveBaseUrl(this, it.id) }
            val endpoint = AiTransportEndpoint(
                chatEndpoint = AiProviderCatalog.normalizeChatCompletionsUrl(debugOverride ?: rawUrl),
                searchEndpoint = null,
                protocol = if (isDeepSeek) AiWireProtocol.DEEPSEEK_NATIVE else AiWireProtocol.OPENAI_COMPATIBLE,
                allowOptionalKey = allowOpt,
                allowInsecureLanHttp = allowLanHttp || debugOverride != null,
                extraHeaders = provider?.extraHeaders.orEmpty(),
            )
            val useMaxCompletion = provider?.resolveModel(testModel)?.useMaxCompletionTokens == true
            val credentialProvider: () -> String = {
                when {
                    typedKey.isNotEmpty() -> typedKey
                    provider != null && providerKeys.hasSavedKey(provider.id) ->
                        providerKeys.readForRequest(provider.id, allowMissing = allowOpt)
                    else -> ""
                }
            }
            renderTestState(AiProviderEditorUi.TestUiState(running = true))
            testJob = scope.launch {
                val result = AiConnectionTester.test(endpoint, testModel, credentialProvider, useMaxCompletion)
                if (isFinishing || isDestroyed) return@launch
                when (result) {
                    is AiConnectionTestResult.Success ->
                        renderTestState(AiProviderEditorUi.TestUiState(successLatencyMs = result.latencyMillis))
                    is AiConnectionTestResult.Failure ->
                        renderTestState(AiProviderEditorUi.TestUiState(errorMessage = AiProviderEditorUi.formatTestError(this@AiKeyActivity, result)))
                }
            }
        }.also {
            visual.action(it, outline = true)
            it.tag = "ai/providers/test-connection"
            it.setSingleLine(false); it.maxLines = Int.MAX_VALUE; it.ellipsize = null
        }
        card.addView(testResultHost, LinearLayout.LayoutParams(-1, -2))

        // Primary Save button (keeps R.string.ai_key_save on DeepSeek for backward compat + clear action)
        val saveLabel = getString(if (isDeepSeek) R.string.ai_key_save else R.string.ai_providers_save_config)
        HoyiUi.button(this, card, saveLabel) {
            val hadConfiguredActive = registry.isConfigured(registry.activeProvider(providerKeys), providerKeys)
            val typedKey = input.text.toString().trim()
            if (isDeepSeek) {
                if (!AiKeyCodec.valid(typedKey)) { status.setText(R.string.ai_key_invalid); return@button }
                val saved = providerKeys.save(AiProviderCatalog.DEEPSEEK_ID, typedKey)
                input.text.clear()
                if (saved && !hadConfiguredActive) {
                    registry.setActive(AiProviderCatalog.DEEPSEEK_ID, AiModelPolicy.FLASH)
                }
                status.setText(if (saved) R.string.ai_key_saved else R.string.ai_key_failed)
                return@button
            }
            if (isCloudflare) {
                val acct = cfAccountInput?.text?.toString()?.trim().orEmpty()
                if (!AiProviderCatalog.validAccountId(acct)) {
                    status.setText(R.string.ai_providers_config_invalid_cf_account); return@button
                }
            }
            val url = effectiveUrl()
            val validatedUrl = runCatching { AiEndpointPolicy.validateUrl(url, allowLanHttp) }.getOrNull()
            if (validatedUrl == null) {
                status.setText(R.string.ai_providers_config_invalid_url); return@button
            }
            val models = effectiveModels().filter(AiProviderCatalog::validModelId)
            if (models.isEmpty()) {
                status.setText(R.string.ai_providers_config_invalid_models); return@button
            }
            val targetId = when {
                isNewCustom -> AiProviderRegistry.newCustomId()
                else -> requireNotNull(provider).id
            }
            val requiresKey = !isOllama && !isCustom
            val alreadyHasKey = !isNewCustom && providerKeys.hasSavedKey(targetId)
            if (typedKey.isNotEmpty() && !AiKeyCodec.valid(typedKey)) {
                status.setText(R.string.ai_key_invalid); return@button
            }
            if (requiresKey && typedKey.isEmpty() && !alreadyHasKey) {
                status.setText(R.string.ai_key_invalid); return@button
            }
            val keySaved = if (typedKey.isNotEmpty()) providerKeys.save(targetId, typedKey) else true
            input.text.clear()
            if (!keySaved) { status.setText(R.string.ai_key_failed); return@button }
            val metaSaved = if (isCustom) {
                val record = AiCustomProviderRecord(
                    id = targetId,
                    name = nameInput?.text?.toString()?.trim().orEmpty(),
                    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                    baseUrl = url,
                    models = models,
                    images = visionEnabled,
                    contextTokens = contextTokens,
                    allowInsecureLanHttp = allowLanHttp,
                )
                registry.saveCustomProvider(record)
            } else {
                registry.savePresetConfig(
                    providerId = targetId,
                    baseUrlOverride = if (isCloudflare) null else AiProviderCatalog.normalizeBaseUrl(baseUrlInput?.text?.toString().orEmpty()).takeIf { it.isNotEmpty() },
                    accountId = if (isCloudflare) cfAccountInput?.text?.toString()?.trim() else null,
                    enabledModels = models,
                    visionOverride = if (isOllama) visionEnabled else null,
                    contextOverride = if (isOllama) contextTokens else null,
                    markConfigured = true,
                )
            }
            if (metaSaved) {
                if (isOllama || isCustom) providerKeys.credentialEpoch(targetId, createIfMissing = true)
                status.setText(R.string.ai_providers_config_saved)
                if (isNewCustom || !hadConfiguredActive) {
                    registry.setActive(targetId, models.first())
                }
                if (isNewCustom) {
                    showOverview()
                } else {
                    refreshStatusText(targetId)
                    refreshLanWarning()
                }
            } else {
                status.setText(R.string.ai_key_failed)
            }
        }.also {
            if (style.studio) style.button(it, primary = true) else visual.action(it)
            it.setSingleLine(false); it.maxLines = Int.MAX_VALUE; it.ellipsize = null
        }

        // Delete Key / Delete Custom Provider button
        if (!isNewCustom && provider != null) {
            if (isCustom) {
                HoyiUi.button(this, card, getString(R.string.ai_providers_delete_custom)) {
                    activeDialog?.dismiss()
                    activeDialog = AlertDialog.Builder(this)
                        .setTitle(R.string.ai_providers_delete_custom)
                        .setMessage(R.string.ai_providers_delete_custom_confirm)
                        .setNegativeButton(R.string.ai_cancel, null)
                        .setPositiveButton(R.string.ai_providers_delete_custom) { _, _ ->
                            input.text.clear()
                            val id = provider.id
                            val customEpoch = providerKeys.credentialEpoch(id, createIfMissing = false)
                            val orphanAttachments = if (customEpoch != null) {
                                collectProviderAttachments(id, customEpoch)
                            } else emptyList()
                            reviews.handleProviderRemoved(id)
                            registry.deleteCustomProvider(id)
                            AiSessionStore.deleteProviderSession(this, id)
                            providerKeys.removeCustomProvider(id)
                            if (customEpoch != null && orphanAttachments.isNotEmpty()) {
                                val appCtx = applicationContext
                                CoroutineScope(Dispatchers.IO).launch {
                                    val vault = AiAttachmentVault(appCtx, customEpoch)
                                    orphanAttachments.forEach { runCatching { vault.remove(it) } }
                                }
                            }
                            showOverview()
                        }
                        .create().also { it.show(); visual.dialog(it) }
                }.also { visual.action(it, outline = true); it.setSingleLine(false); it.maxLines = Int.MAX_VALUE; it.ellipsize = null }
            } else {
                HoyiUi.button(this, card, getString(R.string.ai_key_delete)) {
                    input.text.clear()
                    val deleted = providerKeys.delete(provider.id)
                    if (!isDeepSeek) registry.clearPresetConfig(provider.id)
                    reviews.handleProviderRemoved(provider.id)
                    status.setText(if (deleted) R.string.ai_key_missing else R.string.ai_key_failed)
                    refreshLanWarning()
                }.also { visual.action(it, outline = true); it.setSingleLine(false); it.maxLines = Int.MAX_VALUE; it.ellipsize = null }
            }
            refreshStatusText(provider.id)
        } else {
            status.setText(R.string.ai_providers_status_not_configured)
        }
        // Keep reference to avoid unused warning
        testButton.isEnabled = true
    }

    private fun collectProviderAttachments(providerId: String, epoch: String): List<AiAttachment> {
        if (providerId == AiProviderCatalog.DEEPSEEK_ID) return emptyList()
        return runCatching {
            val loaded = AiSessionStore.forProvider(this, providerId).load(epoch) as? AiSessionLoad.Ready
                ?: return emptyList()
            fun fromSession(s: AiSession): List<AiAttachment> =
                s.lines.flatMap { it.attachments } + s.draftAttachments +
                    s.unfinished?.attachments.orEmpty() + s.otherDraft?.attachments.orEmpty() +
                    s.ocr.flatMap { listOfNotNull(it.original, it.extracted) }
            (fromSession(loaded.session) + loaded.session.inactive.flatMap(::fromSession)).distinctBy { it.id }
        }.getOrDefault(emptyList())
    }

    private fun refreshStatusText(providerId: String) {
        val st = providerKeys.status(providerId)
        val provider = registry.resolveProvider(providerId)
        status.setText(when {
            st == AiKeyStatus.UNAVAILABLE -> R.string.ai_key_unavailable
            st == AiKeyStatus.SAVED -> R.string.ai_key_saved
            provider != null && registry.isConfigured(provider, providerKeys) -> R.string.ai_providers_status_configured
            else -> R.string.ai_key_missing
        })
    }

    private fun showInfoDialog(message: String) {
        activeDialog?.dismiss()
        activeDialog = AlertDialog.Builder(this).setMessage(message)
            .setPositiveButton(android.R.string.ok, null).create().also { it.show(); visual.dialog(it) }
    }

    private fun clearUnsavedKey() {
        if (::input.isInitialized) input.text.clear()
    }

    override fun onPause() {
        clearUnsavedKey()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        clearUnsavedKey()
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        testJob?.cancel()
        activeDialog?.dismiss()
        activeDialog = null
        scope.cancel()
        super.onDestroy()
    }
}
