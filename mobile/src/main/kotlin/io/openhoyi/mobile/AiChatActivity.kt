package io.openhoyi.mobile

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.TextWatcher
import kotlinx.coroutines.delay
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.doOnLayout
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Visible state is retained for configuration changes; disk persistence is separately encrypted. */
internal class AiChatViewState : ViewModel() {
    val lines = mutableListOf<AiChatLine>()
    var providerId: String = AiProviderCatalog.DEEPSEEK_ID
    var usage = AiUsageLedger()
    var protocol = AiProtocolHistory.empty()
    val compactionCooldown = AiCompactionCooldown()
    var contextGeneration = 0L // Native pending approvals must bind this generation.
    var keyRevision: Long? = null
    var restored = false
    var credentialEpoch: String? = null
    val ocr = mutableListOf<AiOcrRecord>()
    val inactive = mutableListOf<AiSession>()
    val attachments = mutableListOf<AiAttachment>()
    var attachmentGeneration = 0L
    val submission = AiChatPendingDraft()
    var unfinished: AiUnfinishedTurn? = null
    var otherDraft: AiSavedComposer? = null
    var completionReviewTicket: String? = null
    var draft: String
        get() = submission.draft
        set(value) { submission.draft = value }
    var selectionStart = 0
    var selectionEnd = 0
    var focused = false
    var scrollY = 0
    var diagnostic: AiDiagnostic? = null
    var failureAttemptId: String? = null
    var failureNotice = 0
    var notice = 0
    var actionBanner: AiActionBanner? = null
    var selectedTemplateId: String? = null
    val committedActionFingerprints = mutableSetOf<String>()
    val undoneActionFingerprints = mutableSetOf<String>()
    val actionUndoTokens = mutableMapOf<String, AiActionUndoToken>()
    fun clearCurrent() {
        val allowCustom = providerId != AiProviderCatalog.DEEPSEEK_ID || !AiModelPolicy.isBuiltInDeepSeek(protocol.modelId)
        ocr.clear(); attachmentGeneration++; attachments.clear(); contextGeneration++; compactionCooldown.clear()
        usage = AiUsageLedger(); protocol = AiProtocolHistory.empty(protocol.modelId, allowCustomModel = allowCustom)
        lines.clear(); committedActionFingerprints.clear(); undoneActionFingerprints.clear(); actionUndoTokens.clear()
        submission.clear(); unfinished = null; otherDraft = null; selectedTemplateId = null
        selectionStart = 0; selectionEnd = 0; notice = 0; actionBanner = null; diagnostic = null; failureAttemptId = null; failureNotice = 0
    }
    fun clear(targetProviderId: String = providerId, targetModelId: String = AiModelPolicy.FLASH) {
        providerId = targetProviderId
        val allowCustom = targetProviderId != AiProviderCatalog.DEEPSEEK_ID || !AiModelPolicy.isBuiltInDeepSeek(targetModelId)
        clearCurrent(); inactive.clear(); protocol = AiProtocolHistory.empty(targetModelId, allowCustomModel = allowCustom)
    }
    override fun onCleared() = clear()
}

internal sealed class AiActionUndoToken {
    data class StockAdjust(val undo: BeanLifecycleOps.StockAdjustUndo) : AiActionUndoToken()
    data class Lifecycle(val undo: BeanLifecycleOps.LifecycleUndo) : AiActionUndoToken()
    data class DefaultBean(val undo: BeanLifecycleOps.DefaultBeanUndo) : AiActionUndoToken()
    data class Preparation(val undo: BeanLifecycleOps.PreparationUndo) : AiActionUndoToken()
    data class ShotCleanup(val undo: BeanLifecycleOps.ShotCleanupUndo) : AiActionUndoToken()
    data class CurveMeta(val before: CustomCurveDocument, val after: CustomCurveDocument) : AiActionUndoToken()
    data class CurveDelete(val deletion: CustomCurveStore.Deletion) : AiActionUndoToken()
    data class SequenceDelete(val deletion: CurveSequenceStore.Deletion) : AiActionUndoToken()
    data class PresetSlot(val slot: Int, val previousRaw: String?, val appliedRaw: String?) : AiActionUndoToken()
}

class AiChatActivity : ThemedActivity() {
    companion object {
        internal const val SETTINGS_ENTRY = "io.openhoyi.mobile.ai.settings-entry"
        internal const val SETTINGS_MODEL = "model"
        internal const val SETTINGS_REASONING = "reasoning"
        internal const val SETTINGS_USAGE = "usage"
        private const val COMPLETION_REVIEW_TICKET = "openhoyi.completion-review-ticket"
        private const val REQUEST_PICK_ATTACHMENT = 8417
        private const val REQUEST_SEQUENCE_EDITOR = 8418
        private const val REQUEST_CAPTURE_IMAGE = 8419
        private const val REQUEST_CAMERA_PERMISSION = 8420

        internal fun completionReviewIntent(context: Context, ticket: String): Intent =
            Intent(context, AiChatActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                .putExtra(COMPLETION_REVIEW_TICKET, ticket)
    }
    private val memory by lazy { ViewModelProvider(this)[AiChatViewState::class.java] }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requestDiagnostics by lazy { AiDiagnosticRecorder(record = { kind, fields -> (application as MobileApplication).logs.record(kind, fields) }) }
    private var diagnosticAttempt: AiDiagnosticRecorder.Attempt? = null
    private enum class CompactionStatus { IDLE, RUNNING, SAVED, FAILED }
    private var compactionStatus = CompactionStatus.IDLE
    private var retryProgress: AiRetryProgress? = null
    private var streamPreview = AiStreamPreview()
    private var request: Job? = null
    private var draftSave: Job? = null
    private val registry by lazy { AiProviderRegistry.get(this) }
    private val providerKeys by lazy { AiProviderKeyStore(this) }
    private var activeSessionStore: AiSessionStore? = null
    private var activeSessionStoreProviderId: String? = null
    private fun sessionStore(): AiSessionStore {
        val pid = memory.providerId
        val existing = activeSessionStore
        if (existing != null && activeSessionStoreProviderId == pid) return existing
        return AiSessionStore.forProvider(this, pid).also {
            activeSessionStore = it
            activeSessionStoreProviderId = pid
        }
    }
    private fun currentProvider(): AiProviderConfig =
        registry.resolveProvider(memory.providerId) ?: registry.activeProvider(providerKeys)
    private fun currentModelConfig(): AiProviderModel =
        currentProvider().resolveModel(memory.protocol.modelId)
    private fun currentKeyRevision(): Long = providerKeys.revision(memory.providerId)
    private fun currentCredentialEpoch(createIfMissing: Boolean = false): String? {
        val provider = currentProvider()
        return providerKeys.credentialEpoch(provider.id, createIfMissing = createIfMissing || provider.authMode == AiAuthMode.OPTIONAL_BEARER)
    }
    private var switcherDialog: android.app.Dialog? = null
    private var sessionLoaded = false
    private val sessionLock = Any()
    private class QuestionWrite { var started = false; var closed = false }
    private var questionWrite: QuestionWrite? = null // Flags guarded by sessionLock.
    private var sessionBase: AiSession? = null
    private var sessionUsage = AiUsageSnapshot()
    private var usageGeneration = 0L
    private val ocrFence = AiOperationFence()
    private var ocrRequest: Job? = null
    private var attachmentBusy = false
    private var attachmentDialog: AlertDialog? = null
    private var pickerEpoch: String? = null
    private var pickerGeneration = -1L
    private var pendingCameraFile: String? = null
    private var stickToBottomOnEntry = false
    private var busy = false
    private var pendingCompletionQuestion: String? = null
    private val completionReviewAccess get() = (application as MobileApplication).completionShotReviewAccess
    private var generation = 0L
    private var consentDialog: AlertDialog? = null
    private var linkDialog: AlertDialog? = null
    private var usageDialog: AlertDialog? = null
    private var recoveryDialog: AlertDialog? = null
    private var flavorDialog: AlertDialog? = null
    private var actionConfirmDialog: AlertDialog? = null
    private var lastCurveProposalError: String? = null
    private val curveSession = java.util.UUID.randomUUID().toString()
    private var curveCoordinator: AiCurveWriteCoordinator? = null
    private var actionCoordinator: AiActionProposalCoordinator? = null
    private fun curveEpoch(revision: Long = currentKeyRevision()) =
        AiCurveWriteCoordinator.Epoch("$curveSession:${memory.contextGeneration}", revision)
    private fun cancelCurveProposal() {
        curveCoordinator?.cancel()
        actionCoordinator?.cancel()
    }
    private var stopKeyObserver: (() -> Unit)? = null
    private lateinit var visual: SettingsVisualStyle
    private lateinit var transcript: LinearLayout
    private lateinit var input: EditText
    private lateinit var send: Button
    private lateinit var status: TextView
    private lateinit var presentation: AiChatPresentation
    private var scroll: ScrollView? = null
    private var service: MobileService? = null
    private val binding: VisibleServiceBinding by lazy {
        VisibleServiceBinding((application as MobileApplication).serviceAvailability,
            bind = {
                val accepted = bindService(Intent(this, MobileService::class.java), connection, 0)
                if (!accepted) unbindService(connection)
                accepted
            }, unbind = { unbindService(connection) }, onReleased = { service = null }, onAvailable = {})
    }
    private val connection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binding.bound) service = (binder as? MobileService.LocalBinder)?.service
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
        override fun onBindingDied(name: ComponentName?) { binding.release() }
        override fun onNullBinding(name: ComponentName?) { binding.release() }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val freshSession = !memory.restored
        restoreSession()
        if (savedInstanceState == null) memory.completionReviewTicket = intent.getStringExtra(COMPLETION_REVIEW_TICKET)
        pickerEpoch = savedInstanceState?.getString("ai-picker-epoch")
        pickerGeneration = savedInstanceState?.getLong("ai-picker-generation", -1L) ?: -1L
        pendingCameraFile = savedInstanceState?.getString("ai-camera-file")
            ?.takeIf(AiAttachmentCameraPolicy::isValidFileName)
        if (pendingCameraFile == null) {
            scope.launch(Dispatchers.IO) { AiAttachmentCameraCapture.cleanupStale(this@AiChatActivity) }
        }
        visual = SettingsVisualStyle(this)
        presentation = AiChatPresentation(this, visual, memory.draft, memory.selectionStart, memory.selectionEnd,
            onBack = { finish() },
            onNewChat = ::newConversation,
            onKey = { stop(); startActivity(Intent(this, AiKeyActivity::class.java)) },
            onSendOrStop = { if (busy) stop() else sendOrConfirm() },
            onOpenLink = ::confirmExternalLink,
            onUsage = ::showUsage, onChooseAttachment = ::chooseAttachment,
            onRemoveAttachment = ::removeAttachment, onModel = ::showModels, onReasoning = ::showReasoning,
            onOpenCurve = ::openCurveCard, curveAvailable = ::curveCardAvailable,
            onReviewCurve = ::reviewCurveCard, curveReviewable = ::curveCardReviewable,
            onViewCurve = ::viewCurveInLibrary, curveLibraryAvailable = ::curveLibraryAvailable,
            onReviewAction = ::reviewActionCard,
            onUndoAction = ::undoActionCard,
            actionReviewable = ::actionCardReviewable,
            actionCommitted = { card -> card.fingerprint in memory.committedActionFingerprints },
            actionUndone = { card -> card.fingerprint in memory.undoneActionFingerprints },
            actionCanUndo = { card -> card.fingerprint in memory.actionUndoTokens },
            resolveActionCurveName = { id -> (application as MobileApplication).historicalCurveName(id) ?: id },
            onSwapDraft = ::swapDraft, onSelectTemplate = ::selectPromptTemplate,
            pageBackgrounds = (application as MobileApplication).pageBackgrounds)
        transcript = presentation.transcript
        input = presentation.input
        send = presentation.send
        status = presentation.status
        scroll = presentation.scroll
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (memory.submission.pending != null && !canEditDuringReply()) return
                rememberInput()
                draftSave?.cancel()
                draftSave = scope.launch { delay(300); persistSession() }
            }
        })
        installPageBackdrop(presentation.root, visual.palette.page)
        setContentView(presentation.root)
        render()
        if (memory.focused) input.requestFocus()
        stopKeyObserver = providerKeys.observeAnyMutation {
            scope.launch {
                registry.invalidateCache()
                val desiredProvider = registry.activeProvider(providerKeys)
                val desiredModelId = registry.selectedModelId(desiredProvider)
                val activeProviderRemoved = registry.resolveProvider(memory.providerId) == null
                if (activeProviderRemoved || desiredProvider.id != memory.providerId) {
                    // Never clear & fence another provider's session (e.g. legacy DeepSeek) when a custom
                    // provider is deleted or active provider switched externally; load target cleanly from disk.
                    cancelOcr(false); stop(); clearStreamPreview()
                    switchToProviderModel(desiredProvider, desiredProvider.resolveModel(desiredModelId), persistCurrent = false)
                    return@launch
                }
                val activeRev = currentKeyRevision()
                // Only reset active chat when the currently active provider's own credential changed.
                if (memory.keyRevision != null && memory.keyRevision != activeRev) {
                    cancelOcr(false); stop(); clearStreamPreview()
                    memory.clear(desiredProvider.id, desiredModelId); input.text.clear()
                    memory.credentialEpoch = currentCredentialEpoch()
                    activeSessionStore = null; sessionLoaded = false
                    loadSessionFence()
                    configureUsage()
                    memory.keyRevision = activeRev
                }
                render()
            }
        }
        stickToBottomOnEntry = AiChatScrollPolicy.shouldScrollToLatestOnEntry(
            freshSession = freshSession,
            lineCount = memory.lines.size,
            hasUnfinished = memory.unfinished != null,
        )
        scroll?.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) stickToBottomOnEntry = false
            false
        }
        val keepLatest = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (stickToBottomOnEntry) scroll?.post { if (stickToBottomOnEntry) scrollToLatest() }
        }
        scroll?.addOnLayoutChangeListener(keepLatest)
        scroll?.getChildAt(0)?.addOnLayoutChangeListener(keepLatest)
        scroll?.doOnLayout {
            // A fresh entry with conversation history jumps straight to the latest messages.
            if (stickToBottomOnEntry) scrollToLatest()
            else it.scrollTo(0, memory.scrollY)
        }
        if (savedInstanceState == null) {
            val entry = intent.getStringExtra(SETTINGS_ENTRY)
            if (entry != null) presentation.root.post {
                if (!isFinishing && !isDestroyed) when (entry) {
                    SETTINGS_MODEL -> showModels()
                    SETTINGS_REASONING -> showReasoning()
                    SETTINGS_USAGE -> showUsage()
                    else -> Unit
                }
            }
        }
    }
    override fun onStart() {
        super.onStart()
        registry.invalidateCache()
        val desiredProvider = registry.activeProvider(providerKeys)
        val desiredModelId = registry.selectedModelId(desiredProvider)
        if (desiredProvider.id != memory.providerId) {
            switchToProviderModel(desiredProvider, desiredProvider.resolveModel(desiredModelId), persistCurrent = false)
        } else {
            val revision = currentKeyRevision()
            if (memory.keyRevision != null && memory.keyRevision != revision) {
                cancelOcr(false); stop(); clearStreamPreview()
                memory.clear(desiredProvider.id, desiredModelId); input.text.clear()
                memory.credentialEpoch = currentCredentialEpoch()
                activeSessionStore = null; sessionLoaded = false; loadSessionFence(); configureUsage(); render()
            } else if (!busy && !attachmentBusy && desiredProvider.models.none { it.id == memory.protocol.modelId }) {
                switchToProviderModel(desiredProvider, desiredProvider.resolveModel(desiredModelId))
            }
            memory.keyRevision = revision
        }
        if (consented()) binding.start()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Reuse the suspended chat when it opened the extraction page via a curve card.
        intent.getStringExtra(COMPLETION_REVIEW_TICKET)?.let { memory.completionReviewTicket = it }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (::presentation.isInitialized && !busy) render()
        val ticket = memory.completionReviewTicket ?: return
        if (!completionReviewAccess.hasConfiguredKey()) {
            abandonCompletionReview()
            memory.notice = R.string.ai_key_unavailable
            render()
            return
        }
        withChatConsent(onCancelled = {
            if (!isChangingConfigurations) abandonCompletionReview()
        }) {
            memory.completionReviewTicket = null
            val review = completionReviewAccess.consume(ticket, consent = true)
            if (review == null) {
                memory.notice = R.string.completion_card_unavailable
                render()
            } else {
                val question = if (review.fromHistory) R.string.history_ai_review_request else R.string.completion_card_request
                begin(review.line(getString(question)), review.keyRevision, review.historyId.takeIf { review.fromHistory })
            }
        }
    }

    private fun abandonCompletionReview() {
        memory.completionReviewTicket?.let(completionReviewAccess::abandon)
        memory.completionReviewTicket = null
    }

    private fun restoreSession() {
        if (!memory.restored) {
            memory.restored = true
            registry.invalidateCache()
            val provider = registry.activeProvider(providerKeys)
            val preferredModel = registry.selectedModelId(provider)
            val allowCustom = provider.id != AiProviderCatalog.DEEPSEEK_ID || !AiModelPolicy.isBuiltInDeepSeek(preferredModel)
            memory.providerId = provider.id
            memory.protocol = AiProtocolHistory.empty(preferredModel, allowCustomModel = allowCustom)
            memory.credentialEpoch = currentCredentialEpoch()
            val epoch = memory.credentialEpoch
            if (epoch == null) memory.notice = R.string.ai_session_unavailable
            else when (val loaded = sessionStore().load(epoch)) {
                is AiSessionLoad.Ready -> {
                    val state = loaded.session
                    memory.ocr.addAll(state.ocr); memory.inactive.addAll(state.inactive); memory.lines.addAll(state.lines); memory.protocol = state.protocol
                    restoreComposer(state)
                    memory.usage = AiUsageLedger(state.usage)
                    registry.setSelectedModel(provider.id, state.modelId)
                }
                AiSessionLoad.Unavailable -> memory.notice = R.string.ai_session_unavailable
                AiSessionLoad.Empty -> Unit
            }
            sessionLoaded = epoch != null
        } else loadSessionFence()
        configureUsage()
    }
    private fun restoreComposer(state: AiSession) {
        memory.otherDraft = state.otherDraft
        val savedDraft = AiSavedComposer(state.draft, state.draftAttachments)
        val attempt = state.unfinished
        memory.unfinished = attempt?.takeIf { it.writeStarted }
        if (attempt != null && !attempt.writeStarted && !attempt.completionReview) {
            if (savedDraft.text.isNotEmpty() || savedDraft.attachments.isNotEmpty()) memory.otherDraft = savedDraft
            loadComposer(AiSavedComposer(attempt.question, attempt.attachments))
        } else loadComposer(savedDraft)
    }
    private fun loadSessionFence() {
        if (sessionLoaded) return
        memory.credentialEpoch?.let {
            if (sessionStore().load(it) == AiSessionLoad.Unavailable) memory.notice = R.string.ai_session_unavailable
            sessionLoaded = true
        }
    }
    private fun configureUsage() {
        val initial = memory.usage.snapshot()
        val pid = memory.providerId
        val store = sessionStore()
        val usageToken = synchronized(sessionLock) {
            sessionUsage = initial
            sessionBase = memory.credentialEpoch?.let { sessionRecord(it, initial) }
            ++usageGeneration
        }
        memory.usage = AiUsageLedger(initial) { next ->
            // Transport callbacks run on IO. Use only immutable committed UI snapshots here.
            val saved = synchronized(sessionLock) {
                if (usageToken != usageGeneration) true
                else {
                    sessionUsage = next
                    val base = sessionBase
                    val success = base != null && providerKeys.credentialEpoch(pid) == base.epoch &&
                        store.save(base.withUsage(next))
                    if (!success) sessionUsage = next.copy(incomplete = true)
                    success
                }
            }
            if (!saved) scope.launch { memory.notice = R.string.ai_session_unavailable; render() }
            saved
        }
    }
    private fun sessionRecord(epoch: String, usage: AiUsageSnapshot): AiSession {
        // A completion review has its own question and never owns the ordinary composer attachments.
        val draftAttachments = if (memory.submission.pending == null) memory.attachments.toList() else emptyList()
        val pid = memory.providerId.takeUnless { it == AiProviderCatalog.DEEPSEEK_ID }
        return AiSession(epoch, memory.lines.toList(), memory.protocol, memory.draft, usage,
            draftAttachments, memory.inactive.toList(), memory.ocr.toList(),
            currentSubmission(questionWrite?.started == true) ?: memory.unfinished, memory.otherDraft,
            providerId = pid)
    }
    private fun persistSession(replacedUnfinished: List<AiAttachment> = emptyList()): Boolean {
        loadSessionFence()
        val epoch = memory.credentialEpoch
        val pid = memory.providerId
        val store = sessionStore()
        val saved = synchronized(sessionLock) {
            val state = epoch?.let { sessionRecord(it, sessionUsage) }
            state != null && AiSessionTransactions.commit(sessionLock, state,
                save = { providerKeys.credentialEpoch(pid) == epoch && store.save(it) },
                committed = { sessionBase = it })
        }
        if (!saved) {
            memory.notice = R.string.ai_session_unavailable
            if (::presentation.isInitialized) render()
        } else if (epoch != null && replacedUnfinished.isNotEmpty()) removeUnreferenced(epoch, replacedUnfinished)
        return saved
    }
    private fun newConversation() {
        stickToBottomOnEntry = false
        cancelOcr()
        stop()
        val epoch = memory.credentialEpoch
        val pid = memory.providerId
        val store = sessionStore()
        if (epoch == null) { memory.notice = R.string.ai_session_unavailable; render(); return }
        // Recheck the current file/alias before a destructive new-chat choice, including late key loss.
        synchronized(sessionLock) { store.load(epoch) }
        if (!store.needsRecovery()) {
            val oldAttachments = allAttachments()
            clearStreamPreview(); memory.clearCurrent(); configureUsage(); input.text.clear()
            if (persistSession()) removeUnreferenced(epoch, oldAttachments)
            render(); return
        }
        if (recoveryDialog != null) return
        recoveryDialog = AlertDialog.Builder(this).setTitle(R.string.ai_session_recovery_title)
            .setMessage(R.string.ai_session_recovery_body)
            .setNegativeButton(R.string.ai_cancel, null)
            .setPositiveButton(R.string.ai_session_recovery_action) { _, _ ->
                val saved = synchronized(sessionLock) {
                    val currentEpoch = memory.credentialEpoch
                    val initial = AiUsageSnapshot()
                    val defaultModel = registry.selectedModelId(currentProvider())
                    val allowCustom = pid != AiProviderCatalog.DEEPSEEK_ID || !AiModelPolicy.isBuiltInDeepSeek(defaultModel)
                    val recovered = currentEpoch != null && providerKeys.credentialEpoch(pid) == currentEpoch && store.recover(
                        AiSession(currentEpoch, emptyList(), AiProtocolHistory.empty(defaultModel, allowCustomModel = allowCustom), "", initial, providerId = pid.takeUnless { it == AiProviderCatalog.DEEPSEEK_ID }))
                    if (recovered) {
                        clearStreamPreview()
                        memory.clear(pid, defaultModel); memory.usage = AiUsageLedger(initial); configureUsage(); input.text.clear()
                    }
                    recovered
                }
                if (!saved) memory.notice = R.string.ai_session_unavailable
                render()
            }.create().also { dialog ->
                dialog.setOnDismissListener { recoveryDialog = null }
                dialog.show(); visual.dialog(dialog)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply { setSingleLine(false); maxLines = Int.MAX_VALUE }
            }
    }
    private fun removeUnreferenced(epoch: String, items: List<AiAttachment>) {
        val referenced = allAttachments().map { it.id }.toSet()
        val removed = items.distinctBy { it.id }.filter { it.id !in referenced }
        if (removed.isNotEmpty()) scope.launch(NonCancellable + Dispatchers.IO) {
            val vault = AiAttachmentVault(this@AiChatActivity, epoch)
            removed.forEach { vault.remove(it) }
        }
    }
    private fun consented() = AiConsentPolicy.isConsented(this, currentProvider())
    private fun showUsage() {
        if (usageDialog != null) return
        AiUsageDialog.create(this, memory.usage.snapshot(), AiUsageStore.get(this).snapshot(), showSearchRow = currentProvider().supportsWebSearch).also { dialog ->
            usageDialog = dialog
            dialog.setOnDismissListener { if (usageDialog === dialog) usageDialog = null }
            dialog.show(); visual.dialog(dialog)
        }
    }
    private fun confirmExternalLink(url: String) {
        if (linkDialog != null || !AiMarkdown.safeHttpUrl(url)) return
        AlertDialog.Builder(this).setTitle(R.string.ai_open_link_title).setMessage(url)
            .setNegativeButton(R.string.ai_cancel, null)
            .setPositiveButton(R.string.ai_open_link) { _, _ ->
                if (!AiMarkdown.safeHttpUrl(url)) return@setPositiveButton
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (_: ActivityNotFoundException) {
                    android.widget.Toast.makeText(this, R.string.ai_open_link_failed, android.widget.Toast.LENGTH_SHORT).show()
                } catch (_: SecurityException) {
                    android.widget.Toast.makeText(this, R.string.ai_open_link_failed, android.widget.Toast.LENGTH_SHORT).show()
                }
            }.create().also { dialog ->
                linkDialog = dialog
                dialog.setOnDismissListener { if (linkDialog === dialog) linkDialog = null }
                dialog.show(); visual.dialog(dialog)
            }
    }
    private fun allAttachments(): List<AiAttachment> {
        fun ocrItems(records: List<AiOcrRecord>) = records.flatMap { listOfNotNull(it.original, it.extracted) }
        return memory.lines.flatMap { it.attachments } + memory.attachments + memory.unfinished?.attachments.orEmpty() +
            memory.otherDraft?.attachments.orEmpty() + ocrItems(memory.ocr) + memory.inactive.flatMap { slot ->
                slot.lines.flatMap { it.attachments } + slot.draftAttachments + slot.unfinished?.attachments.orEmpty() +
                    slot.otherDraft?.attachments.orEmpty() + ocrItems(slot.ocr)
            }
    }
    private fun sendAttachments() = memory.attachments.map { item ->
        if (item.kind == AiAttachmentKind.DOCUMENT) memory.ocr.firstOrNull { it.original.id == item.id && it.status == AiOcrStatus.READY }?.extracted
            ?: throw AiAttachmentFailure(AiAttachmentProblem.DOCUMENT)
        else item
    }
    private fun ocrNotice(status: AiOcrStatus) = when(status) {
        AiOcrStatus.READY -> R.string.ai_ocr_ready
        AiOcrStatus.INCOMPLETE -> R.string.ai_ocr_incomplete
        AiOcrStatus.LIMIT -> R.string.ai_ocr_context_limit
        AiOcrStatus.IN_FLIGHT, AiOcrStatus.UNKNOWN, AiOcrStatus.FAILED -> R.string.ai_ocr_unknown
    }
    private fun cancelOcr(saveState: Boolean = true) {
        val job = ocrRequest ?: return
        memory.ocr.replaceAll { if (it.status == AiOcrStatus.IN_FLIGHT) AiOcrRecord(it.original, AiOcrStatus.UNKNOWN) else it }
        ocrFence.invalidate(); ocrRequest = null; attachmentBusy = false
        job.cancel()
        if (saveState) { memory.notice = R.string.ai_ocr_unknown; persistSession() }
    }
    private fun startOcr(document: AiAttachment, epoch: String, modelId: String, continueText: String? = null) {
        if (!currentProvider().supportsDocumentOcr) return
        if (memory.ocr.any { it.original.id == document.id }) return
        if (AiKeyStore(this).status() != AiKeyStatus.SAVED) { memory.notice = R.string.ai_key_unavailable; render(); return }
        val revision = AiKeyStore(this).revision()
        cancelCurveProposal(); memory.contextGeneration++
        val contextToken = memory.contextGeneration
        val operation = ocrFence.begin()
        memory.ocr.add(AiOcrRecord(document, AiOcrStatus.IN_FLIGHT))
        // Durable attempt before constructing any network connection. Recovery never resubmits it.
        if (!persistSession()) { memory.ocr.removeAll { it.original.id == document.id }; return }
        attachmentBusy = true; memory.notice = R.string.ai_ocr_waiting; render()
        ocrRequest = scope.launch {
            val vault = AiAttachmentVault(this@AiChatActivity, epoch)
            val client = AiDocumentOcr({ AiKeyStore(this@AiChatActivity).readForRequest(revision) }, { AiKeyStore(this@AiChatActivity).revision() == revision })
            val stopObserver = AiKeyStore(this@AiChatActivity).observeMutation(client::close)
            val created = java.util.concurrent.atomic.AtomicReference<AiAttachment?>()
            var referenced = false
            var shouldContinue = false
            fun current() = ocrFence.current(operation) && memory.credentialEpoch == epoch && memory.protocol.modelId == modelId && memory.contextGeneration == contextToken && AiKeyStore(this@AiChatActivity).revision() == revision
            try {
                val result = withContext(Dispatchers.IO) { vault.load(document).use { client.recognize(document, it.bytes) } }
                val extracted = withContext(Dispatchers.IO) {
                    val bytes = result.text.toByteArray(Charsets.UTF_8)
                    val item = AiAttachment(java.util.UUID.randomUUID().toString(), AiAttachmentPolicy.typedName(document.name + "-OCR", "text/plain"), "text/plain", bytes.size, AiAttachmentKind.OCR_TEXT)
                    AiPreparedAttachment(item, bytes).use { vault.save(it); created.set(item); item }
                }
                if (!current()) return@launch
                val status = if (result.incomplete) AiOcrStatus.INCOMPLETE else AiOcrStatus.READY
                memory.ocr.removeAll { it.original.id == document.id }
                memory.ocr.add(AiOcrRecord(document, status, extracted, result.pages, result.referenceInput, result.referenceOutput))
                referenced = true; memory.attachmentGeneration++; memory.contextGeneration++
                memory.notice = ocrNotice(status); persistSession()
                (application as MobileApplication).analytics.trackAiUsed("doc_ocr", success = true)
                shouldContinue = status == AiOcrStatus.READY && continueText != null
            } catch (_: CancellationException) {
                if (current()) {
                    memory.ocr.removeAll { it.original.id == document.id }; memory.ocr.add(AiOcrRecord(document, AiOcrStatus.UNKNOWN))
                    memory.notice = R.string.ai_ocr_unknown
                }
            } catch (failure: Exception) {
                (application as MobileApplication).analytics.trackAiUsed("doc_ocr", success = false)
                if (current()) {
                    val status = if (failure is AiOcrFailure && failure.problem == AiOcrProblem.LIMIT) AiOcrStatus.LIMIT else AiOcrStatus.UNKNOWN
                    memory.ocr.removeAll { it.original.id == document.id }; memory.ocr.add(AiOcrRecord(document, status))
                    memory.notice = ocrNotice(status)
                }
            } finally {
                stopObserver(); client.close()
                if (!referenced) created.get()?.let { item -> withContext(NonCancellable + Dispatchers.IO) { vault.remove(item) } }
                if (ocrFence.current(operation)) {
                    attachmentBusy = false; ocrRequest = null
                    if (current()) persistSession()
                    if (!isDestroyed) render()
                    if (shouldContinue && !isDestroyed && !isFinishing && !busy && !attachmentBusy &&
                        memory.credentialEpoch == epoch && memory.protocol.modelId == modelId &&
                        AiKeyStore(this@AiChatActivity).revision() == revision) {
                        val currentText = input.text.toString().ifBlank { if (memory.attachments.isNotEmpty()) getString(R.string.ai_attachment_question) else "" }
                        if (currentText == continueText && AiChatPolicy.accepts(memory.lines, currentText)) {
                            sendAfterConsent(currentText)
                        }
                    }
                }
            }
        }
    }
    private fun showReasoning() {
        if (busy || attachmentBusy || attachmentDialog != null) return
        val provider = currentProvider()
        val model = currentModelConfig()
        attachmentDialog = AiChatProviderUi.showThinkingDialog(
            context = this,
            visual = visual,
            provider = provider,
            model = model,
            registry = registry,
            onChanged = { render() },
            onSaveFailed = { memory.notice = R.string.ai_reasoning_save_failed; render() },
        )?.also { dialog ->
            dialog.setOnDismissListener { if (attachmentDialog === dialog) attachmentDialog = null }
        }
    }

    private fun openProviderSettings(providerId: String? = null) {
        stop()
        val intent = Intent(this, AiKeyActivity::class.java)
        if (!providerId.isNullOrBlank()) intent.putExtra(AiKeyActivity.EXTRA_PROVIDER_ID, providerId)
        startActivity(intent)
    }

    private fun showModels() {
        if (busy || attachmentBusy || switcherDialog != null) return
        registry.invalidateCache()
        val configured = registry.configuredProviders(providerKeys)
        switcherDialog = AiChatProviderUi.showSwitcherBottomSheet(
            context = this,
            style = visual.palette,
            providers = configured,
            activeProviderId = memory.providerId,
            activeModelId = memory.protocol.modelId,
            onSelect = { provider, model ->
                val target = model.id
                if (provider.id == memory.providerId) switchModel(target)
                else switchToProviderModel(provider, model)
            },
            onManageProviders = { openProviderSettings() },
        ).also { dialog ->
            dialog.setOnDismissListener { if (switcherDialog === dialog) switcherDialog = null }
        }
    }

    private fun switchModel(target: String) {
        val provider = currentProvider()
        switchToProviderModel(provider, provider.resolveModel(target))
    }

    private fun switchToProviderModel(targetProvider: AiProviderConfig, targetModel: AiProviderModel, persistCurrent: Boolean = true) {
        if (busy || attachmentBusy || isFinishing) return
        val sameProvider = targetProvider.id == memory.providerId
        if (sameProvider && targetModel.id == memory.protocol.modelId) return
        rememberInput(); cancelCurveProposal()
        if (sameProvider) {
            val epoch = memory.credentialEpoch ?: return
            val allowCustom = targetProvider.id != AiProviderCatalog.DEEPSEEK_ID || !AiModelPolicy.isBuiltInDeepSeek(targetModel.id)
            val current = sessionRecord(epoch, sessionUsage)
            val candidate = try {
                AiModelSessions.switch(current, targetModel.id, allowCustomModel = allowCustom)
            } catch (_: Exception) { memory.notice = R.string.ai_session_unavailable; render(); return }
            val store = sessionStore()
            val saved = AiSessionTransactions.commit(sessionLock, candidate,
                save = { providerKeys.credentialEpoch(targetProvider.id) == epoch && store.save(it) },
                committed = { usageGeneration++; sessionBase = it; sessionUsage = it.usage })
            if (!saved) { memory.notice = R.string.ai_session_unavailable; render(); return }
            registry.setSelectedModel(targetProvider.id, targetModel.id)
            clearStreamPreview()
            memory.clear(targetProvider.id, targetModel.id); memory.contextGeneration++
            memory.protocol = candidate.protocol; memory.lines.addAll(candidate.lines)
            restoreComposer(candidate)
            memory.ocr.addAll(candidate.ocr); memory.inactive.addAll(candidate.inactive); memory.usage = AiUsageLedger(candidate.usage)
            configureUsage(); render()
            if (memory.lines.isNotEmpty() || memory.unfinished != null) scrollToLatestSoon()
            else scroll?.scrollTo(0, 0)
            return
        }
        // Cross-provider switch: save old provider's isolated session first, NEVER clear old provider's attachments or epoch!
        if (persistCurrent && memory.credentialEpoch != null) {
            persistSession()
        }
        registry.setActive(targetProvider.id, targetModel.id)
        clearStreamPreview()
        memory.clear(targetProvider.id, targetModel.id); memory.contextGeneration++
        memory.credentialEpoch = providerKeys.credentialEpoch(targetProvider.id, createIfMissing = targetProvider.authMode == AiAuthMode.OPTIONAL_BEARER)
        memory.keyRevision = providerKeys.revision(targetProvider.id)
        activeSessionStore = null; sessionLoaded = false
        val newEpoch = memory.credentialEpoch
        if (newEpoch == null) {
            memory.notice = R.string.ai_session_unavailable
        } else {
            val loaded = sessionStore().load(newEpoch)
            sessionLoaded = true
            when (loaded) {
                is AiSessionLoad.Ready -> {
                    val allowCustom = targetProvider.id != AiProviderCatalog.DEEPSEEK_ID || !AiModelPolicy.isBuiltInDeepSeek(targetModel.id)
                    val state = if (loaded.session.modelId == targetModel.id) loaded.session
                    else runCatching { AiModelSessions.switch(loaded.session, targetModel.id, allowCustomModel = allowCustom) }.getOrElse { loaded.session }
                    memory.ocr.addAll(state.ocr); memory.inactive.addAll(state.inactive); memory.lines.addAll(state.lines); memory.protocol = state.protocol
                    restoreComposer(state)
                    memory.usage = AiUsageLedger(state.usage)
                }
                AiSessionLoad.Unavailable -> memory.notice = R.string.ai_session_unavailable
                AiSessionLoad.Empty -> loadComposer(AiSavedComposer("", emptyList()))
            }
        }
        configureUsage()
        if (consented()) binding.start()
        render()
        if (memory.lines.isNotEmpty() || memory.unfinished != null) scrollToLatestSoon()
        else scroll?.scrollTo(0, 0)
    }

    private fun showVisionUnsupportedBanner() {
        memory.notice = 0
        memory.actionBanner = AiActionBanner(
            message = getString(R.string.ai_model_image_unavailable),
            actionLabel = getString(R.string.ai_providers_switch_model),
            isDanger = false,
            tag = "ai/chat/banner-no-vision",
            onAction = { showModels() },
        )
        render()
    }

    private fun showPdfDeepSeekOnlyBanner() {
        memory.notice = 0
        memory.actionBanner = AiActionBanner(
            message = getString(R.string.ai_providers_pdf_deepseek_only),
            actionLabel = getString(R.string.ai_providers_switch_to_deepseek),
            isDanger = false,
            tag = "ai/chat/banner-pdf-deepseek-only",
            onAction = {
                val ds = registry.resolveProvider(AiProviderCatalog.DEEPSEEK_ID) ?: AiProviderCatalog.deepSeekPreset()
                if (registry.isConfigured(ds, providerKeys)) {
                    switchToProviderModel(ds, ds.resolveModel(AiModelPolicy.FLASH))
                } else {
                    openProviderSettings(AiProviderCatalog.DEEPSEEK_ID)
                }
            },
        )
        render()
    }
    private fun chooseAttachment(choice: AiAttachmentChoice) {
        when (choice) {
            AiAttachmentChoice.CAMERA -> takePhotoAttachment()
            AiAttachmentChoice.IMAGE -> pickAttachment(image = true)
            AiAttachmentChoice.DOCUMENT -> pickAttachment(image = false)
        }
    }
    private fun takePhotoAttachment() {
        when (AiAttachmentCameraPolicy.gate(
            busy = busy,
            attachmentBusy = attachmentBusy,
            dialogOpen = attachmentDialog != null,
            modelId = memory.protocol.modelId,
            existingCount = memory.attachments.size,
            hasEpoch = memory.credentialEpoch != null,
            modelSupportsImages = currentModelConfig().images,
        )) {
            AiAttachmentCameraPolicy.Gate.IGNORE -> return
            AiAttachmentCameraPolicy.Gate.MODEL_UNSUPPORTED -> {
                showVisionUnsupportedBanner(); return
            }
            AiAttachmentCameraPolicy.Gate.LIMIT_REACHED -> {
                memory.notice = R.string.ai_attachment_error_count; render(); scrollToLatestSoon(); return
            }
            AiAttachmentCameraPolicy.Gate.SESSION_UNAVAILABLE -> {
                memory.notice = R.string.ai_session_unavailable; render(); scrollToLatestSoon(); return
            }
            AiAttachmentCameraPolicy.Gate.READY -> Unit
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchCameraCapture()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA_PERMISSION)
        }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA_PERMISSION) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            launchCameraCapture()
        } else {
            memory.notice = R.string.ai_attachment_camera_permission_denied
            render()
            scrollToLatestSoon()
        }
    }
    private fun launchCameraCapture() {
        when (AiAttachmentCameraPolicy.gate(
            busy = busy,
            attachmentBusy = attachmentBusy,
            dialogOpen = attachmentDialog != null,
            modelId = memory.protocol.modelId,
            existingCount = memory.attachments.size,
            hasEpoch = memory.credentialEpoch != null,
            modelSupportsImages = currentModelConfig().images,
        )) {
            AiAttachmentCameraPolicy.Gate.IGNORE -> return
            AiAttachmentCameraPolicy.Gate.MODEL_UNSUPPORTED -> {
                showVisionUnsupportedBanner(); return
            }
            AiAttachmentCameraPolicy.Gate.LIMIT_REACHED -> {
                memory.notice = R.string.ai_attachment_error_count; render(); scrollToLatestSoon(); return
            }
            AiAttachmentCameraPolicy.Gate.SESSION_UNAVAILABLE -> {
                memory.notice = R.string.ai_session_unavailable; render(); scrollToLatestSoon(); return
            }
            AiAttachmentCameraPolicy.Gate.READY -> Unit
        }
        rememberInput()
        val target = runCatching { AiAttachmentCameraCapture.prepare(this, pendingCameraFile) }.getOrNull()
        if (target == null) {
            memory.notice = R.string.ai_attachment_camera_unavailable; render(); scrollToLatestSoon(); return
        }
        pickerEpoch = memory.credentialEpoch
        pickerGeneration = memory.attachmentGeneration
        pendingCameraFile = target.file.name
        try {
            startActivityForResult(target.intent, REQUEST_CAPTURE_IMAGE)
        } catch (_: Exception) {
            AiAttachmentCameraCapture.revoke(this, target.uri)
            AiAttachmentCameraCapture.deleteSilently(target.file)
            pickerEpoch = null
            pendingCameraFile = null
            memory.notice = R.string.ai_attachment_camera_unavailable
            render()
            scrollToLatestSoon()
        }
    }
    private fun pickAttachment(image: Boolean) {
        if (busy || attachmentBusy || attachmentDialog != null) return
        if (image && !currentModelConfig().images) {
            showVisionUnsupportedBanner(); return
        }
        rememberInput()
        pickerEpoch = memory.credentialEpoch; pickerGeneration = memory.attachmentGeneration
        if (pickerEpoch == null) { memory.notice = R.string.ai_session_unavailable; render() }
        else try { startActivityForResult(if (image) AiAttachmentPicker.imageIntent() else AiAttachmentPicker.documentIntent(), REQUEST_PICK_ATTACHMENT) }
        catch (_: Exception) { memory.notice = R.string.ai_attachment_unavailable; render() }
    }
    private fun selectPromptTemplate(template: AiPromptTemplate) {
        if (busy || attachmentBusy || attachmentDialog != null) return
        if (template.id == "bean_bag" && !currentModelConfig().images) {
            showVisionUnsupportedBanner()
            return
        }
        val text = getString(template.promptRes)
        when (AiPromptTemplates.applyAction(input.text.toString(), text)) {
            AiPromptTemplates.ApplyAction.NO_OP -> {
                val cursor = AiPromptTemplates.cursorIndex(text).coerceIn(0, input.length())
                input.requestFocus()
                input.setSelection(cursor)
            }
            AiPromptTemplates.ApplyAction.INSERT_DIRECTLY -> applyPromptTemplate(text, template.id)
            AiPromptTemplates.ApplyAction.CONFIRM_OVERWRITE -> {
                attachmentDialog = AlertDialog.Builder(this)
                    .setTitle(R.string.ai_template_replace_title)
                    .setMessage(R.string.ai_template_replace_body)
                    .setNegativeButton(R.string.ai_cancel, null)
                    .setPositiveButton(R.string.ai_template_replace_confirm) { _, _ ->
                        if (!busy && !attachmentBusy) applyPromptTemplate(text, template.id)
                    }
                    .create().also { dialog ->
                        dialog.setOnDismissListener { if (attachmentDialog === dialog) attachmentDialog = null }
                        dialog.show(); visual.dialog(dialog)
                    }
            }
        }
    }
    private fun applyPromptTemplate(text: String, templateId: String? = null) {
        memory.selectedTemplateId = templateId
        presentation.setDraftCapacity(AiChatPolicy.INPUT_CHARS)
        input.setText(text)
        val cursor = AiPromptTemplates.cursorIndex(text).coerceIn(0, input.length())
        input.requestFocus()
        input.setSelection(cursor)
        rememberInput()
    }
    private fun removeAttachment(item: AiAttachment) {
        if (busy || attachmentBusy) return
        val index = memory.attachments.indexOfFirst { it.id == item.id }
        if (index < 0) return
        // Retain copies referenced by history/checkpoints; rollback draft removal if persistence fails.
        memory.attachments.removeAt(index)
        memory.attachmentGeneration++; memory.contextGeneration++; cancelCurveProposal()
        if (persistSession()) {
            val epoch = memory.credentialEpoch
            if (epoch != null && allAttachments().none { it.id == item.id }) scope.launch(NonCancellable + Dispatchers.IO) {
                AiAttachmentVault(this@AiChatActivity, epoch).remove(item)
            }
        } else { memory.attachments.add(index, item) }
        render()
    }
    @Deprecated("System picker compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == AiCurveLibraryRoute.REQUEST_BROWSE) {
            // Explicit navigation away ends this return relationship, not the persisted chat.
            @Suppress("DEPRECATION")
            val forwarded = if (resultCode == RESULT_OK) runCatching {
                data?.getParcelableExtra<Intent>(AiCurveLibraryRoute.EXTRA_EXIT_INTENT)
            }.getOrNull() else null
            if (forwarded != null) {
                // Keep the original shell navigation extras, never an external component/launch flag.
                startActivity(Intent(forwarded).setClass(this, MainActivity::class.java)
                    .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                finish()
                return
            }
            val destination = AiCurveLibraryRoute.exitDestination(
                data?.getStringExtra(AiCurveLibraryRoute.EXTRA_EXIT_DESTINATION), resultCode == RESULT_OK)
            if (destination != null) {
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_INITIAL_DESTINATION, destination.name))
                finish()
            }
            return
        }
        if (requestCode == REQUEST_SEQUENCE_EDITOR) {
            if (::presentation.isInitialized && !busy) render()
            if (resultCode == RESULT_OK && data?.getBooleanExtra(CurveSequenceEditorActivity.USE_AFTER_SAVE, false) == true) {
                val savedId = data.getStringExtra(CurveEditorActivity.SAVED_CURVE_ID)
                val app = application as MobileApplication
                if (savedId != null && CurveSequenceDocument.isSequenceId(savedId) && app.curves.find(savedId)?.sequenceDocument != null) {
                    rememberInput()
                    if (persistSession() && getSharedPreferences("curves", MODE_PRIVATE).edit().putString("selected", savedId).commit()) {
                        cancelCurveProposal()
                        startActivity(Intent(this, MainActivity::class.java)
                            .putExtra(MainActivity.EXTRA_OPEN_EXTRACTION, true)
                            .putExtra(PresetSlots.EXTRA_SLOT, 7))
                    }
                }
            }
            return
        }
        if (requestCode == REQUEST_CAPTURE_IMAGE) {
            val fileName = pendingCameraFile
            pendingCameraFile = null
            val file = AiAttachmentCameraCapture.resolve(this, fileName)
            val uri = file?.let { runCatching { AiAttachmentCameraCapture.uriFor(this, it) }.getOrNull() }
            uri?.let { AiAttachmentCameraCapture.revoke(this, it) }
            if (resultCode != RESULT_OK) {
                AiAttachmentCameraCapture.deleteSilently(file)
                pickerEpoch = null
                return
            }
            if (file == null || uri == null || !file.isFile || file.length() <= 0L) {
                AiAttachmentCameraCapture.deleteSilently(file)
                pickerEpoch = null
                memory.notice = R.string.ai_attachment_unavailable
                render()
                scrollToLatestSoon()
                return
            }
            importAttachment(uri) { AiAttachmentCameraCapture.deleteSilently(file) }
            return
        }
        if (requestCode != REQUEST_PICK_ATTACHMENT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        importAttachment(uri)
    }
    private fun importAttachment(uri: Uri, onCleanup: () -> Unit = {}) {
        val epoch = pickerEpoch
        val version = pickerGeneration
        pickerEpoch = null
        if (epoch == null || epoch != memory.credentialEpoch || version != memory.attachmentGeneration || busy || attachmentBusy) {
            runCatching(onCleanup)
            return
        }
        val existing = memory.attachments.toList()
        attachmentBusy = true; render()
        scope.launch {
            val attachmentTrace = AiAttachmentTrace { kind, fields -> (application as MobileApplication).logs.record(kind, fields) }
            val created = java.util.concurrent.atomic.AtomicReference<AiAttachment?>()
            var referenced = false
            var attachmentFailed = false
            try {
                // Own and wipe bytes on IO. Cancellation closes provider streams and signals query/open.
                val item = withContext(Dispatchers.IO) {
                    suspendCancellableCoroutine<AiAttachment> { pending ->
                        val signal = android.os.CancellationSignal()
                        val stream = java.util.concurrent.atomic.AtomicReference<java.io.InputStream?>()
                        pending.invokeOnCancellation { signal.cancel(); runCatching { stream.getAndSet(null)?.close() } }
                        try {
                            AndroidAiAttachmentSource(this@AiChatActivity, trace = attachmentTrace).prepare(uri, existing, signal) { opened ->
                                stream.set(opened)
                                if (!pending.isActive) { opened.close(); throw CancellationException() }
                            }.use { prepared ->
                                if (!pending.isActive) throw CancellationException()
                                attachmentTrace.event(AiAttachmentStage.STORE, bytes = prepared.bytes.size)
                                AiAttachmentVault(this@AiChatActivity, epoch, attachmentTrace).save(prepared)
                                created.set(prepared.attachment)
                                if (pending.isActive) pending.resume(prepared.attachment)
                            }
                        } catch (e: Exception) { if (pending.isActive) pending.resumeWithException(e) }
                        finally { runCatching { stream.getAndSet(null)?.close() } }
                    }
                }
                if (epoch != memory.credentialEpoch || version != memory.attachmentGeneration || providerKeys.credentialEpoch(memory.providerId) != epoch) {
                    return@launch
                }
                if (item.kind == AiAttachmentKind.DOCUMENT && !currentProvider().supportsDocumentOcr) {
                    showPdfDeepSeekOnlyBanner()
                    return@launch
                }
                attachmentTrace.event(AiAttachmentStage.READY, bytes = item.size)
                memory.attachments.add(item); referenced = true; memory.attachmentGeneration++
                memory.contextGeneration++; cancelCurveProposal(); memory.actionBanner = null
                memory.notice = if (item.kind == AiAttachmentKind.DOCUMENT) R.string.ai_ocr_selected else R.string.ai_attachment_local
                persistSession()
            } catch (_: CancellationException) { throw CancellationException() }
            catch (failure: AiAttachmentFailure) {
                attachmentFailed = true
                attachmentTrace.failed(failure.problem, failure)
                memory.notice = when (failure.problem) {
                    AiAttachmentProblem.COUNT -> R.string.ai_attachment_error_count
                    AiAttachmentProblem.STORAGE_QUOTA -> R.string.ai_attachment_error_storage_quota
                    AiAttachmentProblem.TYPE -> R.string.ai_attachment_error_type
                    AiAttachmentProblem.SOURCE_SIZE -> R.string.ai_attachment_error_source_size
                    AiAttachmentProblem.PIXELS -> R.string.ai_attachment_error_pixels
                    AiAttachmentProblem.IMAGE -> R.string.ai_attachment_error_image
                    AiAttachmentProblem.TEXT -> R.string.ai_attachment_error_text
                    AiAttachmentProblem.DOCUMENT -> R.string.ai_attachment_error_document
                    AiAttachmentProblem.SIZE -> R.string.ai_attachment_error_size
                    AiAttachmentProblem.UNAVAILABLE -> R.string.ai_attachment_unavailable
                }
            }
            catch (_: Exception) { attachmentFailed = true; attachmentTrace.failed(AiAttachmentProblem.UNAVAILABLE); memory.notice = R.string.ai_attachment_unavailable }
            finally {
                withContext(NonCancellable + Dispatchers.IO) { runCatching(onCleanup) }
                if (!referenced) created.get()?.let { item -> withContext(NonCancellable + Dispatchers.IO) {
                    AiAttachmentVault(this@AiChatActivity, epoch).remove(item)
                } }
                attachmentBusy = false
                if (!isDestroyed) {
                    render()
                    if (attachmentFailed) scrollToLatestSoon()
                }
            }
        }
    }
    private fun sendOrConfirm() {
        if (busy || attachmentBusy) return
        val text = input.text.toString().ifBlank { if (memory.attachments.isNotEmpty()) getString(R.string.ai_attachment_question) else "" }
        if (!AiChatPolicy.accepts(memory.lines, text)) { memory.notice = if (text.length > AiChatPolicy.INPUT_CHARS || text.isBlank()) R.string.ai_input_limit else R.string.ai_storage_limit; render(); return }
        val provider = currentProvider()
        if (!registry.isConfigured(provider, providerKeys)) {
            memory.notice = R.string.ai_key_unavailable
            memory.actionBanner = AiActionBanner(
                message = getString(R.string.ai_key_unavailable),
                actionLabel = getString(R.string.ai_providers_go_configure_key),
                isDanger = true,
                tag = "ai/chat/banner-key",
                onAction = { openProviderSettings(provider.id) },
            )
            render(); return
        }
        withChatConsent { sendAfterConsent(text) }
    }

    private fun withChatConsent(onCancelled: () -> Unit = {}, onAuthorized: () -> Unit) {
        if (consented()) { onAuthorized(); return }
        if (consentDialog != null) return
        val provider = currentProvider()
        val english = AiChatProviderUi.isEnglish(this)
        val displayName = provider.displayName(english)
        val host = AiEndpointPolicy.normalizedHostKey(provider.baseUrl).ifBlank { provider.baseUrl }
        val (title, body) = when {
            provider.id == AiProviderCatalog.DEEPSEEK_ID ->
                getString(R.string.ai_consent_title) to getString(R.string.ai_consent_body, AiChatPolicy.SEARCH_CALLS)
            provider.allowInsecureLanHttp ->
                getString(R.string.ai_providers_consent_local_title, displayName) to
                    getString(R.string.ai_providers_consent_local_body, host)
            else ->
                getString(R.string.ai_providers_consent_cloud_title, displayName) to
                    getString(R.string.ai_providers_consent_cloud_body, displayName, host)
        }
        var agreed = false
        consentDialog = AlertDialog.Builder(this).setTitle(title).setMessage(body)
            .setNegativeButton(R.string.ai_cancel, null)
            .setPositiveButton(R.string.ai_agree) { _, _ ->
                AiConsentPolicy.recordConsent(this, provider)
                binding.start()
                agreed = true
                onAuthorized()
            }.create().also { dialog ->
                dialog.setOnDismissListener {
                    if (consentDialog === dialog) consentDialog = null
                    if (!agreed) onCancelled()
                }
                dialog.show(); visual.dialog(dialog)
                listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE).forEach { which ->
                    dialog.getButton(which)?.apply { setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null }
                }
            }
    }
    // First-use consent covers chat, attachments and document OCR without repeated cost dialogs.
    private fun sendAfterConsent(text: String) {
        if (busy || attachmentBusy) return
        val provider = currentProvider()
        val document = memory.attachments.firstOrNull { it.kind == AiAttachmentKind.DOCUMENT && memory.ocr.none { r -> r.original.id == it.id && r.status == AiOcrStatus.READY } }
        if (document != null) {
            if (!provider.supportsDocumentOcr) {
                showPdfDeepSeekOnlyBanner()
                return
            }
            val attempt = memory.ocr.firstOrNull { it.original.id == document.id }
            if (attempt == null) {
                val epoch = memory.credentialEpoch
                if (epoch == null) { memory.notice = R.string.ai_session_unavailable; render(); return }
                startOcr(document, epoch, memory.protocol.modelId, continueText = text)
            } else {
                memory.notice = ocrNotice(attempt.status); render()
            }
            return
        }
        val budget = AiContextBudget.forModel(currentModelConfig().contextTokens, currentModelConfig().maxOutputTokens)
        if (memory.attachments.any { it.kind == AiAttachmentKind.DOCUMENT } && AiContextPolicy.projected(AiProtocolHistory.empty(memory.protocol.modelId, allowCustomModel = provider.id != AiProviderCatalog.DEEPSEEK_ID), text, AiAttachmentConversation.tokens(listOf(AiAttachmentConversation.message(text, sendAttachments())))) > budget.inputTokens) {
            memory.notice = R.string.ai_ocr_context_limit; render(); return
        }
        begin(text)
    }
    private fun begin(text: String) = begin(AiChatLine(true, text, sendAttachments()))

    private fun begin(line: AiChatLine, expectedKeyRevision: Long? = null, selectedHistoryId: String? = null) {
        val text = line.wireText
        val attachments = line.attachments
        val preservesDraft = line.completionShotId != null
        val activeTemplateId = if (preservesDraft) null else memory.selectedTemplateId
        val hasImageAttachment = attachments.any { it.kind == AiAttachmentKind.IMAGE }
        val baseScene = when {
            line.completionShotId != null -> "cup_review"
            activeTemplateId == "bean_bag" -> "bag_ocr"
            activeTemplateId in setOf("custom_curve", "sequence") -> "recipe_edit"
            activeTemplateId != null -> "quick_chip"
            hasImageAttachment -> "bag_ocr"
            else -> "free_chat"
        }
        if (busy || attachmentBusy) return
        if (!AiChatPolicy.accepts(memory.lines, text)) {
            memory.notice = R.string.ai_storage_limit
            render()
            return
        }
        if (!preservesDraft) memory.selectedTemplateId = null
        if (preservesDraft) {
            // The completion question is not a draft and never inherits draft attachments.
            rememberInput()
            pendingCompletionQuestion = line.text
        } else if (!memory.submission.begin(line.text)) return
        cancelCurveProposal()
        stickToBottomOnEntry = false
        busy = true
        compactionStatus = CompactionStatus.IDLE
        streamPreview = AiStreamPreview()
        val write = QuestionWrite().also { questionWrite = it }
        presentation.resetStreamPreview()
        val preview = streamPreview
        val token = ++generation
        val activeProvider = currentProvider()
        val activeProviderId = activeProvider.id
        val retryKeyRevision = providerKeys.revision(activeProviderId)
        val reasoningEffort = AiReasoningPreference.read(this)
        val thinkingEnabled = registry.isThinkingEnabled(activeProviderId)
        memory.notice = 0
        memory.actionBanner = null
        memory.diagnostic = null
        memory.failureAttemptId = null; memory.failureNotice = 0; retryProgress = null
        if (!preservesDraft) {
            memory.selectionStart = input.selectionStart.coerceAtLeast(0)
            memory.selectionEnd = input.selectionEnd.coerceAtLeast(0)
            input.text.clear()
        }
        render()
        scrollToLatestSoon()
        // Checkpoint the draft before any request or tool can begin.
        if (!persistSession()) {
            closeQuestionWrite(); restoreUnsentSubmission(); busy = false; render(); return
        }
        if (!synchronized(sessionLock) { sessionBase?.let(AiSessionCodec::hasTurnHeadroom) == true }) {
            closeQuestionWrite(); restoreUnsentSubmission(); busy = false; memory.notice = R.string.ai_storage_limit
            persistSession(); render(); return
        }
        val initialization = AiDiagnostics()
        val attempt = requestDiagnostics.begin(memory.protocol.modelId)
        diagnosticAttempt = attempt
        request = scope.launch {
            val previousUnfinished = memory.unfinished?.attachments.orEmpty()
            try {
                val data = LocalAiReadOnlyData(this@AiChatActivity, selectedHistoryId, line.completionShotId) { service?.snapshot }
                val app = application as MobileApplication
                val coordinator = app.customCurvesResult.getOrNull()?.let { store ->
                    curveCoordinator ?: AiCurveWriteCoordinator(store, resolveFactory = { id -> app.curves.find(id) }) { id -> app.curveDeletionGuards.values.none { it(id) } }.also { curveCoordinator = it }
                }
                val presetPrefs = getSharedPreferences("presets", MODE_PRIVATE)
                val actionProposals = AiActionProposalCoordinator(
                    findBean = { id ->
                        app.beanInventoryResult.getOrNull()?.batches()
                            ?.firstOrNull { it.batch.bean.id == id && !app.isBatchDeleted(it.batch.id) }
                            ?.batch?.bean?.let { b ->
                                io.openhoyi.bean.Bean(b.id, app.beanDisplayNameFor(b.id, b.name))
                            }
                    },
                    beanFlavor = { id -> app.beanFlavorFor(id) },
                    findBatch = { id ->
                        app.beanInventoryResult.getOrNull()?.batches()
                            ?.firstOrNull { it.batch.id == id && !app.isBatchDeleted(it.batch.id) }
                            ?.batch
                    },
                    findBatchBalance = { id ->
                        app.beanInventoryResult.getOrNull()?.batches()
                            ?.firstOrNull { it.batch.id == id && !app.isBatchDeleted(it.batch.id) }
                    },
                    beanMetadata = { id -> app.beanMetadataFor(id) },
                    batchMetadata = { id -> app.beanBatchMetadataFor(id) },
                    isBatchInActiveExtraction = { id ->
                        BeanLifecycleOps.isBatchInActiveExtraction(id, app.beanPreparationResult.getOrNull())
                    },
                    shotCountForBean = { beanId ->
                        app.journalResult.getOrNull()?.entries()?.count { it.notes.beanId == beanId } ?: 0
                    },
                    currentDefaultBean = { app.defaultBeanPreferences.current() },
                    currentPreparation = { app.beanPreparationResult.getOrNull()?.current() },
                    findCustomCurve = { id -> app.customCurvesResult.getOrNull()?.find(id) },
                    findUserSequence = { id -> app.curveSequencesResult.getOrNull()?.find(id) },
                    findPresetSequence = { id -> app.curves.find(id)?.sequenceDocument?.takeIf { it.isPreset } },
                    findShot = { id -> app.journalResult.getOrNull()?.find(id) },
                    refundableMgForShot = { shotId ->
                        val prep = app.beanPreparationResult.getOrNull()
                        val inv = app.beanInventoryResult.getOrNull()
                        if (prep != null && inv != null && prep.canRevertShot(shotId, inv)) {
                            inv.events().firstOrNull {
                                it.eventId == BeanPreparation.consumeEventId(shotId) &&
                                    it.kind == io.openhoyi.bean.InventoryEventKind.CONSUME && it.deltaMg < 0L
                            }?.let { -it.deltaMg } ?: 0L
                        } else {
                            0L
                        }
                    },
                    isShotActive = { shotId ->
                        val prepCur = app.beanPreparationResult.getOrNull()?.current()
                        (prepCur != null && prepCur.shotId == shotId && !prepCur.associated) ||
                            app.history.isActive(shotId)
                    },
                    isCurveInUse = { id -> app.curveDeletionGuards.values.any { it(id) } },
                    affectedPresetSlotsForCurve = { id ->
                        PresetSlots.userFacing.filter { slot ->
                            PresetSlots.curveId(slot, presetPrefs.getString(PresetSlots.key(slot), null), app.curves) == id
                        }
                    },
                    currentPresetSlotCurveId = { slot ->
                        PresetSlots.curveId(slot, presetPrefs.getString(PresetSlots.key(slot), null), app.curves)
                    },
                    resolveBindableCurve = { id ->
                        when {
                            AiCurveDetail.validFactoryId(id) ->
                                app.curves.find(id)?.takeIf { it.id == id && it.factoryCurve != null }?.name
                            AiCurveDetail.validAdvancedPresetId(id) ->
                                app.curves.find(id)?.takeIf { it.id == id && it.isBuiltInAdvancedPreset }?.name
                            AiCurveDetail.validId(id) ->
                                app.customCurvesResult.getOrNull()?.find(id)?.takeIf { it.id == id }?.name
                            CurveSequenceDocument.isUserId(id) ->
                                app.curveSequencesResult.getOrNull()?.find(id)?.takeIf { it.id == id }?.name
                            CurveSequenceDocument.isPresetId(id) ->
                                app.curves.find(id)?.sequenceDocument?.takeIf { it.id == id && it.isPreset }?.name
                            else -> null
                        }
                    },
                    selectedHistoryId = selectedHistoryId,
                    otherPendingCount = { if (coordinator?.pending(curveEpoch()) != null) 1 else 0 },
                    enforceSeenAllowlist = true,
                ).also { actionCoordinator = it }
                lastCurveProposalError = null
                val sink = object : AiCurveProposalSink {
                    override fun propose(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus {
                        lastCurveProposalError = null
                        if (token != generation || providerKeys.revision(activeProviderId) != credentialRevision) return AiCurveProposalStatus.UNAVAILABLE
                        val c = coordinator ?: return AiCurveProposalStatus.UNAVAILABLE
                        if (c.pending(curveEpoch(credentialRevision)) != null) {
                            lastCurveProposalError = "A curve proposal is already staged in this turn"
                            return AiCurveProposalStatus.REQUIRES_CANCEL
                        }
                        if (actionProposals.snapshot(curveEpoch(credentialRevision)).size >= AiActionCard.MAX_CARDS_PER_TURN) {
                            lastCurveProposalError = "Maximum proposal cards per turn reached"
                            return AiCurveProposalStatus.REQUIRES_CANCEL
                        }
                        return try { c.propose(argumentsJson, curveEpoch(credentialRevision)); AiCurveProposalStatus.AWAITING_EDITOR }
                        catch (e: Exception) {
                            lastCurveProposalError = e.message?.take(220)
                            AiCurveProposalStatus.INVALID_ARGUMENTS
                        }
                    }
                    override fun lastError(credentialRevision: Long): String? =
                        if (token == generation && providerKeys.revision(activeProviderId) == credentialRevision) lastCurveProposalError else null
                    override fun readFactory(id: String, credentialRevision: Long): CurveLibraryItem? =
                        if (token == generation && providerKeys.revision(activeProviderId) == credentialRevision) {
                            app.curves.find(id)?.takeIf { it.factoryCurve != null || it.isBuiltInAdvancedPreset }
                        } else null
                    override fun readDocument(id: String, credentialRevision: Long): CustomCurveDocument? =
                        if (token == generation && providerKeys.revision(activeProviderId) == credentialRevision) coordinator?.readDocument(id) else null
                }
                val actionSink = object : AiActionProposalSink {
                    private fun valid(credentialRevision: Long): Boolean =
                        token == generation && providerKeys.revision(activeProviderId) == credentialRevision
                    override fun proposeBean(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeBean(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposeSequence(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeSequence(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposeReview(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeReview(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposeBeanStockAdjust(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeBeanStockAdjust(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposeBeanLifecycle(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeBeanLifecycle(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposeBeanPreparation(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeBeanPreparation(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposeShotCleanup(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeShotCleanup(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposeCurveMeta(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeCurveMeta(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposeCurveDelete(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposeCurveDelete(argumentsJson, curveEpoch(credentialRevision))
                    override fun proposePresetSlot(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus =
                        if (!valid(credentialRevision)) AiCurveProposalStatus.UNAVAILABLE
                        else actionProposals.proposePresetSlot(argumentsJson, curveEpoch(credentialRevision))
                    override fun lastError(credentialRevision: Long): String? =
                        if (valid(credentialRevision)) actionProposals.lastErrorMessage() else null
                    override fun recordSeenBatchIds(ids: Collection<String>) = actionProposals.recordSeenBatchIds(ids)
                    override fun recordSeenBeanIds(ids: Collection<String>) = actionProposals.recordSeenBeanIds(ids)
                    override fun recordSeenShotIds(ids: Collection<String>) = actionProposals.recordSeenShotIds(ids)
                    override fun recordSeenCurveIds(ids: Collection<String>) = actionProposals.recordSeenCurveIds(ids)
                    override fun recordSeenSequenceIds(ids: Collection<String>) = actionProposals.recordSeenSequenceIds(ids)
                }
                val result = AiChatEngine(this@AiChatActivity, data, memory.usage, sink, actionSink) { id -> app.curves.find(id) }.reply(memory.lines.toList(), text, memory.protocol, attachments, reasoningEffort = reasoningEffort, provider = activeProvider, thinkingEnabled = thinkingEnabled, onProgress = { delta ->
                    preview.append(delta)
                    scheduleStreamPreview(token, retryKeyRevision, preview)
                }, onToolStarted = {
                    preview.toolStarted()
                    scheduleStreamPreview(token, retryKeyRevision, preview)
                }, onRetry = { progress ->
                    scope.launch {
                        if (token == generation && busy && providerKeys.revision(activeProviderId) == retryKeyRevision) {
                            retryProgress = progress
                            progress?.takeIf { it.waitMillis > 0 }?.let { requestDiagnostics.retry(attempt, it) }
                            render()
                        }
                    }
                }, onCompactionStarted = {
                    if (token == generation) { compactionStatus = CompactionStatus.RUNNING; render() }
                }, onCompactionDegraded = { mode, diagnostic ->
                    if (token == generation) {
                        if (compactionStatus == CompactionStatus.RUNNING) {
                            compactionStatus = CompactionStatus.IDLE
                            render()
                        }
                        runCatching {
                            val fields = linkedMapOf("mode" to mode.name)
                            diagnostic?.let {
                                fields["stage"] = it.stage.name
                                fields["failureKind"] = it.kind.name
                                it.httpStatus?.takeIf { code -> code in 100..599 }?.let { code -> fields["httpStatus"] = code.toString() }
                            }
                            app.logs.record("ai.compaction.degraded", fields)
                        }
                    }
                }, compactionCooldown = memory.compactionCooldown, expectedKeyRevision = expectedKeyRevision, beforeQuestionWrite = { beginQuestionWrite(write) }) { compacted ->
                    if (token != generation || providerKeys.credentialEpoch(activeProviderId) != memory.credentialEpoch) false
                    else {
                        val previous = memory.protocol
                        memory.protocol = compacted
                        if (persistSession()) {
                            cancelCurveProposal()
                            memory.contextGeneration++
                            compactionStatus = CompactionStatus.SAVED
                            render()
                            true
                        } else {
                            memory.protocol = previous
                            false
                        }
                    }
                }
                if (token != generation) return@launch
                memory.lines += line
                memory.protocol = result.history
                val proposalCard = coordinator?.pending(curveEpoch())?.let { runCatching { AiCurveCard.proposal(it) }.getOrNull() }
                val actionCards = actionProposals.snapshot(curveEpoch())
                memory.lines += AiChatLine(false, result.text, curveCards = result.curveCards + listOfNotNull(proposalCard), actionCards = actionCards)
                memory.unfinished = null
                pendingCompletionQuestion = null
                if (!preservesDraft) {
                    memory.submission.release()
                    memory.attachments.clear()
                    memory.attachmentGeneration++
                }
                rememberInput()
                preview.finish()
                requestDiagnostics.succeeded(attempt)
                val resolvedScene = when {
                    line.completionShotId != null -> "cup_review"
                    actionCards.any { it.kind == AiActionCard.Kind.BEAN_CREATE || it.kind == AiActionCard.Kind.BEAN_ADD_BATCH } && hasImageAttachment -> "bag_ocr"
                    proposalCard != null || actionCards.any { it.domain == AiActionCard.Domain.SEQUENCE } -> "recipe_edit"
                    else -> baseScene
                }
                (application as MobileApplication).analytics.trackAiUsed(resolvedScene, success = true)
            } catch (_: CancellationException) {
                if (token == generation) { preview.interrupt(); memory.notice = R.string.ai_interrupted }
                requestDiagnostics.cancelled(attempt)
                // Explicit stop already updates the generation and visible state.
            } catch (failure: AiFailure) {
                requestDiagnostics.failed(attempt, failure.problem, failure.diagnostic)
                (application as MobileApplication).analytics.trackAiUsed(baseScene, success = false)
                if (token == generation) {
                    if (failure.problem == AiProblem.REFUSED) preview.clear() else preview.interrupt()
                    memory.diagnostic = failure.diagnostic
                    memory.notice = when (failure.problem) {
                    AiProblem.KEY -> R.string.ai_key_unavailable
                    AiProblem.AUTH -> R.string.ai_error_auth
                    AiProblem.RATE_LIMIT -> R.string.ai_error_rate
                    AiProblem.REFUSED -> R.string.ai_error_refused
                    AiProblem.LIMIT -> R.string.ai_limit
                    AiProblem.INPUT_LIMIT -> R.string.ai_input_limit
                    AiProblem.CONTEXT_LIMIT -> R.string.ai_context_limit
                    AiProblem.CONTEXT_WINDOW_TOO_SMALL -> R.string.ai_providers_error_context_too_small
                    AiProblem.RESPONSE_LIMIT -> when (failure.diagnostic?.kind) {
                        AiFailureKind.RESPONSE_SIZE_LIMIT -> R.string.ai_response_memory_limit
                        AiFailureKind.STREAM_WIRE_LIMIT -> R.string.ai_response_wire_limit
                        else -> R.string.ai_response_limit
                    }
                    AiProblem.TOOL_LIMIT -> when (AiErrorPresentation.semantic(failure.problem, failure.diagnostic)) {
                        AiErrorPresentation.Semantic.MODEL_BUDGET -> R.string.ai_model_request_budget
                        AiErrorPresentation.Semantic.SEARCH_BUDGET -> R.string.ai_search_budget
                        AiErrorPresentation.Semantic.TOOL_BUDGET -> R.string.ai_tool_call_budget
                        AiErrorPresentation.Semantic.TOOL_RESULT_BUDGET -> R.string.ai_tool_result_budget
                        AiErrorPresentation.Semantic.AGENT_BUDGET -> R.string.ai_agent_iteration_budget
                        else -> R.string.ai_tool_limit
                    }
                    AiProblem.REQUEST_LIMIT -> R.string.ai_request_limit
                    AiProblem.STORAGE_LIMIT -> R.string.ai_storage_limit
                    AiProblem.MODEL -> R.string.ai_model_incompatible
                    AiProblem.MODEL_NOT_FOUND -> R.string.ai_providers_error_model_not_found
                    AiProblem.ATTACHMENT -> R.string.ai_attachment_read_failed
                    AiProblem.COMPACT_FAILED -> R.string.ai_error_network
                    AiProblem.EMPTY -> R.string.ai_error_empty
                    AiProblem.NETWORK -> networkErrorNotice(failure.diagnostic)
                    AiProblem.PROTOCOL -> R.string.ai_error_protocol
                    }
                    memory.actionBanner = recoverableErrorBanner(failure.problem, failure.diagnostic, activeProviderId)
                    memory.failureAttemptId = attempt.id; memory.failureNotice = memory.notice
                }
            } catch (_: Exception) {
                requestDiagnostics.failed(attempt, AiProblem.NETWORK, initialization.failure(AiFailureKind.SDK))
                (application as MobileApplication).analytics.trackAiUsed(baseScene, success = false)
                if (token == generation) {
                    preview.interrupt()
                    memory.notice = R.string.ai_error_local_processing
                    memory.diagnostic = initialization.failure(AiFailureKind.SDK)
                    memory.failureAttemptId = attempt.id; memory.failureNotice = memory.notice
                }
            } finally {
                if (diagnosticAttempt === attempt) diagnosticAttempt = null
                if (token == generation) {
                    val sent = closeQuestionWrite()
                    if (compactionStatus == CompactionStatus.RUNNING) compactionStatus = CompactionStatus.FAILED
                    if (sent) preserveUnfinishedSubmission() else restoreUnsentSubmission()
                    if (!sent && memory.notice == R.string.ai_interrupted) memory.notice = R.string.ai_question_unsent
                    busy = false; request = null; retryProgress = null
                    // Partial/safety/error results may keep display evidence, never a live save action.
                    cancelCurveProposal()
                    persistSession(previousUnfinished); render()
                    scrollToLatestSoon()
                }
            }
        }
    }
    private fun scheduleStreamPreview(token: Long, revision: Long, preview: AiStreamPreview) {
        if (!preview.scheduleUpdate()) return
        presentation.root.postDelayed({
            preview.updateDelivered()
            if (token == generation && busy && streamPreview === preview &&
                currentKeyRevision() == revision) presentation.updateStreamPreview(preview.snapshot())
        }, 120L)
    }

    private fun clearStreamPreview() {
        streamPreview.clear()
        if (::presentation.isInitialized) presentation.resetStreamPreview()
    }
    private fun beginQuestionWrite(write: QuestionWrite) = synchronized(sessionLock) {
        if (write.closed) throw CancellationException()
        if (write.started) return@synchronized
        val checkpoint = sessionBase?.takeIf { it.unfinished != null }?.withWriteStarted()
            ?: throw AiFailure(AiProblem.STORAGE_LIMIT)
        // Save uncertainty before opening the output stream. A failed save must not send the question.
        if (providerKeys.credentialEpoch(memory.providerId) != checkpoint.epoch || !sessionStore().save(checkpoint))
            throw AiFailure(AiProblem.STORAGE_LIMIT)
        sessionBase = checkpoint
        write.started = true
    }

    private fun closeQuestionWrite(): Boolean = synchronized(sessionLock) {
        val write = questionWrite ?: return@synchronized false
        write.closed = true
        questionWrite = null
        write.started
    }

    private fun stop(): Boolean {
        cancelCurveProposal()
        if (!busy) return false
        rememberInput()
        val previousUnfinished = memory.unfinished?.attachments.orEmpty()
        val sent = closeQuestionWrite()
        streamPreview.interrupt()
        retryProgress = null
        compactionStatus = CompactionStatus.IDLE
        diagnosticAttempt?.let(requestDiagnostics::cancelled); diagnosticAttempt = null
        generation++; request?.cancel(); request = null; busy = false
        if (sent) preserveUnfinishedSubmission() else restoreUnsentSubmission()
        memory.diagnostic = null
        memory.notice = if (sent) R.string.ai_interrupted else R.string.ai_question_unsent
        persistSession(previousUnfinished)
        if (::input.isInitialized) render()
        return true
    }
    private fun curveCardAvailable(card: AiCurveCard): Boolean = runCatching {
        card.matches((application as MobileApplication).curves.find(card.id))
    }.getOrDefault(false)
    // Wired only when the root library receiver is integrated; never falls back to extraction.
    private fun curveLibraryAvailable(card: AiCurveCard): Boolean =
        AiCurveLibraryRoute.resolve(card) { (application as MobileApplication).curves.find(it) } != null
    private fun viewCurveInLibrary(card: AiCurveCard) {
        if (busy || attachmentBusy) return
        val reference = AiCurveLibraryRoute.resolve(card) { (application as MobileApplication).curves.find(it) }
        if (reference == null) {
            AlertDialog.Builder(this).setMessage(if (resources.configuration.locales[0].language == "zh")
                "来源曲线不存在或已变化，请重新获取曲线。" else "The source curve is missing or changed. Request the curve again.")
                .setPositiveButton(android.R.string.ok, null).create().also { it.show(); visual.dialog(it) }
            return
        }
        rememberInput(); if (!persistSession()) return
        cancelCurveProposal()
        startActivityForResult(Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_INITIAL_DESTINATION, TaskDestination.CURVES.name)
            .putExtra(AiCurveLibraryRoute.EXTRA_RETURN_TO_CHAT, true)
            .putExtra(AiCurveLibraryRoute.EXTRA_CARD, reference.encode().toString()), AiCurveLibraryRoute.REQUEST_BROWSE)
    }
    private fun openCurveCard(card: AiCurveCard) {
        if (busy || attachmentBusy) return
        if (!curveCardAvailable(card)) { render(); return }
        // This route only selects and opens slot 7. Never use shortcut/preheat/start helpers here.
        rememberInput(); if (!persistSession()) return
        if (!getSharedPreferences("curves", MODE_PRIVATE).edit().putString("selected", card.id).commit()) return
        cancelCurveProposal()
        startActivity(Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_EXTRACTION, true).putExtra(PresetSlots.EXTRA_SLOT, 7))
    }
    private fun curveCardReviewable(card: AiCurveCard): Boolean = !busy && card.kind != AiCurveCard.Kind.RECOMMENDATION &&
        memory.lines.any { line -> !line.user && !line.text.endsWith(AiContextPolicy.INCOMPLETE) && line.curveCards.any { it === card } }
    private fun reviewCurveCard(card: AiCurveCard) {
        if (!curveCardReviewable(card)) return
        rememberInput(); if (!persistSession()) return
        val app = application as MobileApplication
        val store = app.customCurvesResult.getOrNull() ?: return
        val origin = memory
        val contextVersion = memory.contextGeneration
        val epoch = memory.credentialEpoch
        val pid = memory.providerId
        val credentialRevision = providerKeys.revision(pid)
        var handoff: String? = null
        try {
            val draft = AiCurveEditorDraft.open(card, store, { id -> app.curves.find(id) }) {
                origin.contextGeneration == contextVersion && origin.credentialEpoch == epoch &&
                    origin.providerId == pid && AiProviderKeyStore(app).revision(pid) == credentialRevision
            }
            handoff = AiCurveEditorDrafts.put(draft)
            cancelCurveProposal()
            startActivity(Intent(this, CurveEditorActivity::class.java).putExtra(CurveEditorActivity.AI_DRAFT, handoff))
        } catch (_: Exception) {
            AiCurveEditorDrafts.remove(handoff)
            AlertDialog.Builder(this).setMessage(R.string.ai_curve_editor_expired).setPositiveButton(android.R.string.ok, null)
                .create().also { it.show(); visual.dialog(it) }
        }
    }
    private fun actionCardReviewable(card: AiActionCard): Boolean = !busy && !attachmentBusy &&
        card.fingerprint !in memory.committedActionFingerprints &&
        card.fingerprint !in memory.undoneActionFingerprints &&
        memory.lines.any { line -> !line.user && !line.text.endsWith(AiContextPolicy.INCOMPLETE) && line.actionCards.any { it === card } }
    private fun reviewActionCard(card: AiActionCard, selectedBatchIds: Set<String>? = null) {
        if (!actionCardReviewable(card)) return
        rememberInput(); if (!persistSession()) return
        val app = application as MobileApplication
        val origin = memory
        val contextVersion = memory.contextGeneration
        val epoch = memory.credentialEpoch
        val pid = memory.providerId
        val credentialRevision = providerKeys.revision(pid)
        fun originCurrent() = origin.contextGeneration == contextVersion && origin.credentialEpoch == epoch &&
            origin.providerId == pid && AiProviderKeyStore(app).revision(pid) == credentialRevision
        fun showExpired() {
            AlertDialog.Builder(this).setMessage(R.string.ai_action_draft_expired).setPositiveButton(android.R.string.ok, null)
                .create().also { it.show(); visual.dialog(it) }
        }
        fun showNotice(message: CharSequence) {
            AlertDialog.Builder(this).setMessage(message).setPositiveButton(android.R.string.ok, null)
                .create().also { it.show(); visual.dialog(it) }
        }
        fun commitDirect(undoToken: AiActionUndoToken) {
            origin.committedActionFingerprints += card.fingerprint
            origin.undoneActionFingerprints -= card.fingerprint
            origin.actionUndoTokens[card.fingerprint] = undoToken
            render()
        }
        when (card.kind) {
            AiActionCard.Kind.BEAN_CREATE, AiActionCard.Kind.BEAN_ADD_BATCH -> {
                var token: String? = null
                try {
                    val proposal = requireNotNull(card.beanProposal())
                    val inventory = app.beanInventoryResult.getOrThrow()
                    val draft = AiActionEditorDrafts.BeanDraft(
                        proposal = proposal,
                        beanExists = { id -> inventory.batches().any { it.batch.bean.id == id && !app.isBatchDeleted(it.batch.id) } },
                        originCurrent = ::originCurrent,
                        currentFlavor = { id -> app.beanFlavorFor(id) },
                        onCommitted = { origin.committedActionFingerprints += card.fingerprint },
                    )
                    token = AiActionEditorDrafts.putBean(draft)
                    cancelCurveProposal()
                    startActivity(Intent(this, BeanEntryActivity::class.java).putExtra(BeanEntryActivity.AI_DRAFT, token))
                } catch (_: Exception) {
                    AiActionEditorDrafts.removeBean(token)
                    showExpired()
                }
            }
            AiActionCard.Kind.BEAN_FLAVOR -> {
                try {
                    val proposal = requireNotNull(card.beanProposal())
                    val beanId = requireNotNull(proposal.beanId)
                    val inventory = app.beanInventoryResult.getOrThrow()
                    val bean = requireNotNull(inventory.batches().firstOrNull { it.batch.bean.id == beanId && !app.isBatchDeleted(it.batch.id) }?.batch?.bean)
                    fun baselineMatches(): Boolean = originCurrent() &&
                        card.fingerprint !in origin.committedActionFingerprints &&
                        inventory.batches().any { it.batch.bean.id == beanId && !app.isBatchDeleted(it.batch.id) } &&
                        app.beanFlavorFor(beanId).orEmpty() == proposal.previousFlavor.orEmpty()
                    if (!baselineMatches()) { showExpired(); return }
                    flavorDialog?.dismiss()
                    flavorDialog = showBeanFlavorEditorDialog(
                        beanId = bean.id,
                        beanName = app.beanDisplayNameFor(bean.id, bean.name),
                        initialDraft = proposal.flavorNotes,
                        onDismiss = { flavorDialog = null },
                        validateBeforeSave = ::baselineMatches,
                        validationErrorRes = R.string.ai_action_draft_expired,
                        onSaved = {
                            origin.committedActionFingerprints += card.fingerprint
                            render()
                        },
                    )
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.BEAN_EDIT -> {
                var token: String? = null
                try {
                    val proposal = requireNotNull(card.beanProposal())
                    val batchId = requireNotNull(proposal.batchId)
                    val inventory = app.beanInventoryResult.getOrThrow()
                    val metaStore = app.beanMetadataResult.getOrThrow()
                    val draft = AiActionEditorDrafts.BeanDraft(
                        proposal = proposal,
                        beanExists = { id -> inventory.batches().any { it.batch.bean.id == id && !app.isBatchDeleted(it.batch.id) } },
                        originCurrent = ::originCurrent,
                        currentFlavor = { id -> app.beanFlavorFor(id) },
                        currentEditSnapshot = { targetBatchId ->
                            inventory.batches()
                                .firstOrNull { it.batch.id == targetBatchId && !metaStore.isDeleted(it.batch.id) }
                                ?.batch?.let { batch ->
                                    AiActionCard.BeanEditSnapshot.from(
                                        batch,
                                        metaStore.metadataOf(batch.bean.id),
                                        metaStore.batchMetadataOf(batch.id),
                                    )
                                }
                        },
                        onCommitted = { origin.committedActionFingerprints += card.fingerprint },
                    )
                    token = AiActionEditorDrafts.putBean(draft)
                    cancelCurveProposal()
                    startActivity(
                        BeanEntryActivity.intentForEdit(this, batchId)
                            .putExtra(BeanEntryActivity.AI_DRAFT, token),
                    )
                } catch (_: Exception) {
                    AiActionEditorDrafts.removeBean(token)
                    showExpired()
                }
            }
            AiActionCard.Kind.BEAN_STOCK_ADJUST -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.stockAdjustProposal())
                    val inv = app.beanInventoryResult.getOrThrow()
                    val meta = app.beanMetadataResult.getOrThrow()
                    val prep = app.beanPreparationResult.getOrNull()
                    val undo = BeanLifecycleOps.adjustStock(
                        specs = proposal.items.map { item ->
                            BeanLifecycleOps.StockAdjustSpec(
                                batchId = item.batchId,
                                targetMg = item.targetMg,
                                reason = item.reason,
                                markDone = item.markDone,
                                expectedBalanceMg = item.currentMg,
                            )
                        },
                        inventory = inv,
                        metadata = meta,
                        preparation = prep,
                        defaultBean = app.defaultBeanPreferences,
                    )
                    commitDirect(AiActionUndoToken.StockAdjust(undo))
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.BEAN_MARK_DONE -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.beanLifecycleProposal())
                    val inv = app.beanInventoryResult.getOrThrow()
                    val meta = app.beanMetadataResult.getOrThrow()
                    val prep = app.beanPreparationResult.getOrNull()
                    val expectedBalances = proposal.items.associate { it.batchId to it.balanceMg }
                    val undo = BeanLifecycleOps.markDoneBatches(
                        batchIds = proposal.items.map { it.batchId },
                        zeroRemaining = proposal.zeroRemaining,
                        zeroReason = proposal.reason ?: getString(R.string.ai_card_done_zero_reason),
                        inventory = inv,
                        metadata = meta,
                        preparation = prep,
                        defaultBean = app.defaultBeanPreferences,
                        expectedBalances = expectedBalances,
                    )
                    commitDirect(AiActionUndoToken.Lifecycle(undo))
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.BEAN_RESTORE -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.beanLifecycleProposal())
                    val inv = app.beanInventoryResult.getOrThrow()
                    val meta = app.beanMetadataResult.getOrThrow()
                    val undo = BeanLifecycleOps.restoreBatches(
                        batchIds = proposal.items.map { it.batchId },
                        inventory = inv,
                        metadata = meta,
                    )
                    commitDirect(AiActionUndoToken.Lifecycle(undo))
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.BEAN_DELETE -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.beanLifecycleProposal())
                    val targetItems = if (proposal.items.size >= 2 && selectedBatchIds != null) {
                        proposal.items.filter { it.batchId in selectedBatchIds }
                    } else {
                        proposal.items
                    }
                    if (targetItems.isEmpty()) return
                    val totalMg = targetItems.sumOf { it.balanceMg }
                    val names = targetItems.joinToString("\n") {
                        "• ${it.beanName} (${BeanQuantity.formatGrams(it.balanceMg)} g)"
                    }
                    val message = getString(
                        R.string.ai_confirm_delete_beans_message,
                        targetItems.size,
                        BeanQuantity.formatGrams(totalMg),
                        names,
                    )
                    actionConfirmDialog?.dismiss()
                    actionConfirmDialog = AppDialog.confirm(
                        context = this,
                        title = getString(R.string.ai_confirm_delete_beans_title),
                        message = message,
                        action = AppDialog.Action(
                            label = getString(R.string.ai_card_action_delete_one),
                            danger = true,
                        ) {
                            actionConfirmDialog = null
                            try {
                                if (!originCurrent() || card.fingerprint in origin.committedActionFingerprints) {
                                    showExpired()
                                    return@Action
                                }
                                val inv = app.beanInventoryResult.getOrThrow()
                                val meta = app.beanMetadataResult.getOrThrow()
                                val prep = app.beanPreparationResult.getOrNull()
                                val undo = BeanLifecycleOps.softDeleteBatches(
                                    batchIds = targetItems.map { it.batchId },
                                    inventory = inv,
                                    metadata = meta,
                                    preparation = prep,
                                    defaultBean = app.defaultBeanPreferences,
                                )
                                commitDirect(AiActionUndoToken.Lifecycle(undo))
                            } catch (_: Exception) {
                                showExpired()
                            }
                        },
                    )
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.BEAN_DEFAULT -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.defaultBeanProposal())
                    val inv = app.beanInventoryResult.getOrThrow()
                    val meta = app.beanMetadataResult.getOrThrow()
                    val current = app.defaultBeanPreferences.current()
                    if (current?.beanId != proposal.previousBeanId || current?.preferredBatchId != proposal.previousBatchId) {
                        showExpired()
                        return
                    }
                    val undo = if (proposal.clear) {
                        BeanLifecycleOps.clearDefaultBean(app.defaultBeanPreferences, app.beanPreparationResult.getOrNull())
                    } else {
                        BeanLifecycleOps.setDefaultBean(
                            beanId = requireNotNull(proposal.beanId),
                            preferredBatchId = proposal.preferredBatchId,
                            explicitDoseMg = proposal.doseMg,
                            inventory = inv,
                            metadata = meta,
                            defaultBean = app.defaultBeanPreferences,
                            preparation = app.beanPreparationResult.getOrNull(),
                        )
                    }
                    commitDirect(AiActionUndoToken.DefaultBean(undo))
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.BEAN_PREPARATION -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.beanPreparationProposal())
                    val inv = app.beanInventoryResult.getOrThrow()
                    val meta = app.beanMetadataResult.getOrThrow()
                    val prep = app.beanPreparationResult.getOrThrow()
                    val current = prep.current()
                    if (current?.batchId != proposal.previousBatchId || current?.amountMg != proposal.previousDoseMg) {
                        showExpired()
                        return
                    }
                    val undo = if (proposal.clear) {
                        BeanLifecycleOps.clearPreparation(prep)
                    } else {
                        BeanLifecycleOps.prepareDose(
                            batchId = requireNotNull(proposal.batchId),
                            doseMg = requireNotNull(proposal.doseMg),
                            inventory = inv,
                            metadata = meta,
                            preparation = prep,
                        )
                    }
                    commitDirect(AiActionUndoToken.Preparation(undo))
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.SHOT_CLEANUP -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.shotCleanupProposal())
                    val refundTotalMg = proposal.items.sumOf { if (it.revertBeans) it.refundableMg else 0L }
                    val detailLines = proposal.items.joinToString("\n") { item ->
                        val refundText = if (item.revertBeans && item.refundableMg > 0L) {
                            " (+${BeanQuantity.formatGrams(item.refundableMg)} g)"
                        } else ""
                        "• ${item.curveName}${item.beanName?.let { " · $it" }.orEmpty()}$refundText"
                    }
                    val refundSuffix = if (refundTotalMg > 0L) {
                        getString(R.string.ai_confirm_cleanup_shots_refund_suffix, BeanQuantity.formatGrams(refundTotalMg))
                            .let { if (it.startsWith("(")) " $it" else it }
                    } else ""
                    val message = getString(
                        R.string.ai_confirm_cleanup_shots_message,
                        proposal.items.size,
                        refundSuffix,
                        detailLines,
                    )
                    actionConfirmDialog?.dismiss()
                    actionConfirmDialog = AppDialog.confirm(
                        context = this,
                        title = getString(R.string.ai_confirm_cleanup_shots_title),
                        message = message,
                        action = AppDialog.Action(
                            label = getString(R.string.ai_card_action_delete_one),
                            danger = true,
                        ) {
                            actionConfirmDialog = null
                            try {
                                if (!originCurrent() || card.fingerprint in origin.committedActionFingerprints) {
                                    showExpired()
                                    return@Action
                                }
                                val journal = app.journalResult.getOrThrow()
                                val inv = app.beanInventoryResult.getOrNull()
                                val prep = app.beanPreparationResult.getOrNull()
                                val undo = BeanLifecycleOps.cleanupShots(
                                    specs = proposal.items.map { BeanLifecycleOps.ShotCleanupSpec(it.shotId, it.revertBeans) },
                                    journal = journal,
                                    history = app.history,
                                    samplesRepository = app.samples,
                                    inventory = inv,
                                    preparation = prep,
                                    defaultBean = app.defaultBeanPreferences,
                                    revertReason = getString(R.string.ai_card_revert_reason_shot_cleanup),
                                )
                                app.updateShotReviewRetention(journal.entries().map { it.observation.id }.toSet())
                                commitDirect(AiActionUndoToken.ShotCleanup(undo))
                            } catch (_: Exception) {
                                showExpired()
                            }
                        },
                    )
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.CURVE_META -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.curveMetaProposal())
                    val store = app.customCurvesResult.getOrThrow()
                    val expectedDoc = CustomCurveDocument.fromJson(org.json.JSONObject(proposal.expectedDocumentJson))
                    val current = store.find(proposal.curveId)
                    if (current == null || current != expectedDoc) { showExpired(); return }
                    if (app.curveDeletionGuards.values.any { it(proposal.curveId) }) {
                        showNotice(getString(R.string.ai_card_curve_in_use))
                        return
                    }
                    val updated = current.copy(name = proposal.afterName, category = proposal.afterCategory)
                    store.save(updated, expected = current)
                    commitDirect(AiActionUndoToken.CurveMeta(before = current, after = updated))
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.CURVE_DELETE -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.curveDeleteProposal())
                    val slotsSuffix = if (proposal.affectedSlots.isNotEmpty()) {
                        getString(R.string.ai_confirm_delete_curve_slots_suffix)
                            .let { if (it.startsWith("(")) " $it" else it }
                    } else ""
                    val message = getString(R.string.ai_confirm_delete_curve_message, proposal.name, slotsSuffix)
                    actionConfirmDialog?.dismiss()
                    actionConfirmDialog = AppDialog.confirm(
                        context = this,
                        title = getString(R.string.ai_confirm_delete_curve_title),
                        message = message,
                        action = AppDialog.Action(
                            label = getString(R.string.ai_card_action_delete_one),
                            danger = true,
                        ) {
                            actionConfirmDialog = null
                            try {
                                if (!originCurrent() || card.fingerprint in origin.committedActionFingerprints) {
                                    showExpired()
                                    return@Action
                                }
                                if (app.curveDeletionGuards.values.any { it(proposal.targetId) }) {
                                    showNotice(getString(R.string.ai_card_curve_in_use))
                                    return@Action
                                }
                                val prefs = getSharedPreferences("presets", MODE_PRIVATE)
                                val bindings = (1..5).mapNotNull { slot -> prefs.getString(PresetSlots.key(slot), null)?.let { slot to it } }.toMap()
                                if (proposal.isSequence) {
                                    val expectedDoc = CurveSequenceDocument.fromJson(org.json.JSONObject(proposal.expectedDocumentJson))
                                    val deletion = app.curveSequencesResult.getOrThrow().delete(
                                        id = proposal.targetId,
                                        bindings = bindings,
                                        expected = expectedDoc,
                                        permitted = { app.curveDeletionGuards.values.none { it(proposal.targetId) } },
                                    )
                                    commitDirect(AiActionUndoToken.SequenceDelete(deletion))
                                } else {
                                    val expectedDoc = CustomCurveDocument.fromJson(org.json.JSONObject(proposal.expectedDocumentJson))
                                    val deletion = app.customCurvesResult.getOrThrow().delete(
                                        id = proposal.targetId,
                                        bindings = bindings,
                                        expected = expectedDoc,
                                        permitted = { app.curveDeletionGuards.values.none { it(proposal.targetId) } },
                                    )
                                    commitDirect(AiActionUndoToken.CurveDelete(deletion))
                                }
                            } catch (_: Exception) {
                                showExpired()
                            }
                        },
                    )
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.PRESET_SLOT -> {
                try {
                    if (!originCurrent()) { showExpired(); return }
                    val proposal = requireNotNull(card.presetSlotProposal())
                    val prefs = getSharedPreferences("presets", MODE_PRIVATE)
                    val previousRaw = prefs.getString(PresetSlots.key(proposal.slot), null)
                    val currentId = PresetSlots.curveId(proposal.slot, previousRaw, app.curves)
                        .takeUnless { it == PresetSlots.EMPTY }
                    if (currentId != proposal.beforeCurveId) { showExpired(); return }
                    val nextRaw = if (proposal.afterCurveId == null) {
                        PresetSlots.EMPTY
                    } else {
                        val item = app.curves.find(proposal.afterCurveId)
                        if (item == null || !PresetSlots.canAssign(item, app.curves)) {
                            showExpired()
                            return
                        }
                        PresetSlots.bind(proposal.afterCurveId)
                    }
                    if (!prefs.edit().putString(PresetSlots.key(proposal.slot), nextRaw).commit()) {
                        showExpired()
                        return
                    }
                    commitDirect(AiActionUndoToken.PresetSlot(proposal.slot, previousRaw, nextRaw))
                } catch (_: Exception) {
                    showExpired()
                }
            }
            AiActionCard.Kind.SEQUENCE_CREATE, AiActionCard.Kind.SEQUENCE_REPLACE, AiActionCard.Kind.SEQUENCE_COPY_PRESET -> {
                var token: String? = null
                try {
                    val proposal = requireNotNull(card.sequenceProposal())
                    val store = app.curveSequencesResult.getOrThrow()
                    val draft = AiActionEditorDrafts.SequenceDraft(
                        proposal = proposal,
                        store = store,
                        expectedRevision = store.revision,
                        originCurrent = ::originCurrent,
                        onCommitted = { origin.committedActionFingerprints += card.fingerprint },
                    )
                    token = AiActionEditorDrafts.putSequence(draft)
                    cancelCurveProposal()
                    startActivityForResult(
                        Intent(this, CurveSequenceEditorActivity::class.java).putExtra(CurveSequenceEditorActivity.AI_DRAFT, token),
                        REQUEST_SEQUENCE_EDITOR,
                    )
                } catch (_: Exception) {
                    AiActionEditorDrafts.removeSequence(token)
                    showExpired()
                }
            }
            AiActionCard.Kind.BREW_REVIEW -> {
                var token: String? = null
                try {
                    val proposal = requireNotNull(card.reviewProposal())
                    val journal = app.journalResult.getOrThrow()
                    val draft = AiActionEditorDrafts.ReviewDraft(
                        proposal = proposal,
                        journal = journal,
                        originCurrent = ::originCurrent,
                        onCommitted = { origin.committedActionFingerprints += card.fingerprint },
                    )
                    token = AiActionEditorDrafts.putReview(draft)
                    cancelCurveProposal()
                    startActivity(Intent(this, BrewReviewActivity::class.java)
                        .putExtra(BrewReviewActivity.SHOT_ID, proposal.shotId)
                        .putExtra(BrewReviewActivity.AI_DRAFT, token))
                } catch (_: Exception) {
                    AiActionEditorDrafts.removeReview(token)
                    showExpired()
                }
            }
        }
    }
    private fun undoActionCard(card: AiActionCard) {
        if (busy || attachmentBusy) return
        val token = memory.actionUndoTokens[card.fingerprint] ?: return
        val app = application as MobileApplication
        val ok = runCatching {
            when (token) {
                is AiActionUndoToken.StockAdjust -> {
                    BeanLifecycleOps.undoStockAdjust(
                        undo = token.undo,
                        undoReason = getString(R.string.ai_card_undo_reason_stock),
                        inventory = app.beanInventoryResult.getOrThrow(),
                        metadata = app.beanMetadataResult.getOrThrow(),
                        preparation = app.beanPreparationResult.getOrNull(),
                        defaultBean = app.defaultBeanPreferences,
                    )
                }
                is AiActionUndoToken.Lifecycle -> {
                    BeanLifecycleOps.undoLifecycle(
                        undo = token.undo,
                        undoReason = getString(R.string.ai_card_undo_reason_lifecycle),
                        inventory = app.beanInventoryResult.getOrThrow(),
                        metadata = app.beanMetadataResult.getOrThrow(),
                        preparation = app.beanPreparationResult.getOrNull(),
                        defaultBean = app.defaultBeanPreferences,
                    )
                }
                is AiActionUndoToken.DefaultBean -> {
                    BeanLifecycleOps.undoDefaultBean(
                        undo = token.undo,
                        metadata = app.beanMetadataResult.getOrThrow(),
                        defaultBean = app.defaultBeanPreferences,
                    )
                }
                is AiActionUndoToken.Preparation -> {
                    BeanLifecycleOps.undoPreparation(
                        undo = token.undo,
                        inventory = app.beanInventoryResult.getOrThrow(),
                        preparation = app.beanPreparationResult.getOrThrow(),
                    )
                }
                is AiActionUndoToken.ShotCleanup -> {
                    val journal = app.journalResult.getOrThrow()
                    BeanLifecycleOps.undoShotCleanup(
                        undo = token.undo,
                        undoReason = getString(R.string.ai_card_undo_reason_shot_cleanup),
                        journal = journal,
                        history = app.history,
                        samplesRepository = app.samples,
                        inventory = app.beanInventoryResult.getOrNull(),
                    ).also { restored ->
                        if (restored) {
                            app.updateShotReviewRetention(journal.entries().map { it.observation.id }.toSet())
                        }
                    }
                }
                is AiActionUndoToken.CurveMeta -> {
                    app.customCurvesResult.getOrThrow().save(token.before, expected = token.after)
                    true
                }
                is AiActionUndoToken.CurveDelete -> {
                    app.customCurvesResult.getOrThrow().undo(token.deletion)
                }
                is AiActionUndoToken.SequenceDelete -> {
                    app.curveSequencesResult.getOrThrow().undo(token.deletion)
                }
                is AiActionUndoToken.PresetSlot -> {
                    val prefs = getSharedPreferences("presets", MODE_PRIVATE)
                    if (prefs.getString(PresetSlots.key(token.slot), null) != token.appliedRaw) {
                        false
                    } else {
                        val editor = prefs.edit()
                        if (token.previousRaw == null) editor.remove(PresetSlots.key(token.slot))
                        else editor.putString(PresetSlots.key(token.slot), token.previousRaw)
                        editor.commit()
                    }
                }
            }
        }.getOrDefault(false)
        if (ok) {
            memory.actionUndoTokens.remove(card.fingerprint)
            memory.undoneActionFingerprints += card.fingerprint
            render()
        } else {
            AlertDialog.Builder(this).setMessage(R.string.ai_card_undo_failed).setPositiveButton(android.R.string.ok, null)
                .create().also { it.show(); visual.dialog(it) }
        }
    }
    private fun networkErrorNotice(diagnostic: AiDiagnostic?): Int = when (AiErrorPresentation.semantic(AiProblem.NETWORK, diagnostic)) {
        AiErrorPresentation.Semantic.PROTOCOL -> R.string.ai_error_protocol
        AiErrorPresentation.Semantic.ACCESS -> R.string.ai_error_auth
        AiErrorPresentation.Semantic.RATE -> R.string.ai_error_rate
        AiErrorPresentation.Semantic.MODEL_NOT_FOUND -> R.string.ai_providers_error_model_not_found
        AiErrorPresentation.Semantic.CONNECTION -> R.string.ai_error_connection
        AiErrorPresentation.Semantic.CONNECT_TIMEOUT -> R.string.ai_error_connect_timeout
        AiErrorPresentation.Semantic.READ_TIMEOUT -> R.string.ai_error_read_timeout
        AiErrorPresentation.Semantic.TIMEOUT -> R.string.ai_error_timeout
        AiErrorPresentation.Semantic.REPLY_TIMEOUT -> R.string.ai_reply_timeout
        AiErrorPresentation.Semantic.SERVICE -> R.string.ai_error_service
        AiErrorPresentation.Semantic.LOCAL_PROCESSING -> R.string.ai_error_local_processing
        else -> R.string.ai_error_unknown
    }

    private fun recoverableErrorBanner(problem: AiProblem, diagnostic: AiDiagnostic?, providerId: String): AiActionBanner? {
        return when (AiErrorPresentation.semantic(problem, diagnostic)) {
            AiErrorPresentation.Semantic.KEY, AiErrorPresentation.Semantic.ACCESS -> AiActionBanner(
                message = getString(if (problem == AiProblem.KEY) R.string.ai_key_unavailable else R.string.ai_error_auth),
                actionLabel = getString(R.string.ai_providers_go_configure_key),
                isDanger = true,
                tag = "ai/chat/banner-auth",
                onAction = { openProviderSettings(providerId) },
            )
            AiErrorPresentation.Semantic.RATE -> AiActionBanner(
                message = getString(R.string.ai_error_rate),
                actionLabel = getString(R.string.ai_providers_switch_provider),
                isDanger = true,
                tag = "ai/chat/banner-rate",
                onAction = {
                    if (registry.configuredProviders(providerKeys).size > 1) showModels()
                    else openProviderSettings()
                },
            )
            AiErrorPresentation.Semantic.MODEL_NOT_FOUND -> AiActionBanner(
                message = getString(R.string.ai_providers_error_model_not_found),
                actionLabel = getString(R.string.ai_providers_check_model_config),
                isDanger = true,
                tag = "ai/chat/banner-model-404",
                onAction = { openProviderSettings(providerId) },
            )
            AiErrorPresentation.Semantic.CONTEXT_WINDOW_TOO_SMALL -> AiActionBanner(
                message = getString(R.string.ai_providers_error_context_too_small),
                actionLabel = getString(R.string.ai_providers_switch_model),
                isDanger = true,
                tag = "ai/chat/banner-context-small",
                onAction = { showModels() },
            )
            else -> null
        }
    }
    private fun canEditDuringReply() = memory.otherDraft == null &&
        (compactionStatus == CompactionStatus.RUNNING || compactionStatus == CompactionStatus.SAVED)

    private fun currentSubmission(writeStarted: Boolean): AiUnfinishedTurn? {
        // The completion title is already the visible text; never checkpoint the wire text or shot ID.
        val completion = pendingCompletionQuestion
        val question = completion ?: memory.submission.pending ?: return null
        val attachments = if (completion == null) memory.attachments.toList() else emptyList()
        val preview = if (writeStarted) streamPreview.snapshot() else AiStreamPreview.Snapshot()
        return AiUnfinishedTurn(question, preview.content, preview.contentTruncated, attachments, writeStarted, completion != null)
    }

    private fun preserveUnfinishedSubmission() {
        memory.unfinished = currentSubmission(writeStarted = true) ?: return
        if (pendingCompletionQuestion != null) pendingCompletionQuestion = null
        else {
            memory.submission.release()
            memory.attachments.clear()
            memory.attachmentGeneration++
        }
        // The input already contains only the new draft. Keep its exact contents and selection.
        rememberInput()
    }

    private fun render() {
        val provider = currentProvider()
        val modelConfig = currentModelConfig()
        val configuredProviders = registry.configuredProviders(providerKeys)
        val noConfiguredProvider = configuredProviders.isEmpty() && memory.lines.isEmpty() && memory.unfinished == null
        val statusText = when {
            busy -> retryProgress?.let { progress ->
                if (progress.waitMillis > 0) getString(R.string.ai_retry_wait, progress.index, AiRetryPolicy.MAX_RETRIES, progress.waitMillis / 1000)
                else getString(R.string.ai_retry_connecting, progress.index, AiRetryPolicy.MAX_RETRIES)
            }.orEmpty()
            memory.notice != 0 -> getString(memory.notice) + if (BuildConfig.MOCK_MODE && memory.failureAttemptId != null && memory.failureNotice == memory.notice) {
                "\n" + AiErrorPresentation.mockDetails(BuildConfig.VERSION_CODE, memory.protocol.modelId, memory.diagnostic, memory.failureAttemptId)
            } else ""
            memory.unfinished != null -> getString(R.string.ai_interrupted)
            else -> ""
        }
        val ocrStatus = memory.ocr.filter { record -> memory.attachments.any { it.id == record.original.id } }.joinToString("\n") {
            it.original.name + ": " + getString(ocrNotice(it.status)) + (it.pages?.let { count -> "\n" + getString(R.string.ai_ocr_reference, count, it.referenceInput ?: 0, it.referenceOutput ?: 0) } ?: "")
        }
        val unfinished = memory.unfinished.takeUnless { busy }
        val headerSubtitle = if (noConfiguredProvider) null else AiChatProviderUi.headerLabel(this, provider, memory.protocol.modelId)
        val thinkingMenuTitle = AiChatProviderUi.thinkingMenuTitle(this, provider, modelConfig, registry)
        presentation.render(
            lines = memory.lines,
            draft = pendingCompletionQuestion ?: memory.submission.pending ?: memory.draft,
            busy = busy,
            statusText = listOf(statusText, ocrStatus).filter { it.isNotBlank() }.joinToString("\n"),
            attachments = memory.attachments,
            attachmentBusy = attachmentBusy,
            modelId = memory.protocol.modelId,
            ownerEpoch = memory.credentialEpoch,
            previewSession = "${memory.credentialEpoch}:${memory.protocol.modelId}:${memory.contextGeneration}",
            allowDraftWhileBusy = canEditDuringReply(),
            draftCapacity = memory.submission.remainingDraftCapacity(AiChatPolicy.INPUT_CHARS),
            pendingAttachments = if (pendingCompletionQuestion != null) emptyList() else memory.attachments,
            showResponseProgress = retryProgress == null,
            unfinished = unfinished,
            otherDraftAvailable = memory.otherDraft != null,
            headerSubtitle = headerSubtitle,
            thinkingMenuTitle = thinkingMenuTitle,
            documentOcrSupported = provider.supportsDocumentOcr,
            noConfiguredProvider = noConfiguredProvider,
            actionBanner = memory.actionBanner,
        )
        presentation.updateStreamPreview(unfinished?.preview() ?: streamPreview.snapshot())
    }
    private fun restoreUnsentSubmission() {
        pendingCompletionQuestion = null
        val question = memory.submission.release() ?: return
        if (memory.draft.isNotEmpty()) memory.otherDraft = AiSavedComposer(memory.draft, emptyList())
        loadComposer(AiSavedComposer(question, memory.attachments.toList()))
    }

    private fun loadComposer(draft: AiSavedComposer) {
        memory.draft = draft.text
        memory.attachments.clear()
        memory.attachments.addAll(draft.attachments)
        memory.attachmentGeneration++
        memory.selectionStart = draft.text.length
        memory.selectionEnd = draft.text.length
        if (::input.isInitialized) {
            presentation.setDraftCapacity(AiChatPolicy.INPUT_CHARS)
            input.setText(draft.text)
            input.setSelection(draft.text.length)
        }
    }

    private fun swapDraft() {
        if (busy || attachmentBusy) return
        val other = memory.otherDraft ?: return
        rememberInput()
        memory.otherDraft = AiSavedComposer(memory.draft, memory.attachments.toList())
            .takeIf { it.text.isNotEmpty() || it.attachments.isNotEmpty() }
        loadComposer(other)
        memory.notice = 0
        persistSession()
        render()
    }
    private fun rememberInput() {
        if (!::input.isInitialized) return
        if (memory.submission.pending == null || canEditDuringReply()) {
            memory.draft = input.text.toString()
            memory.selectionStart = input.selectionStart.coerceAtLeast(0)
            memory.selectionEnd = input.selectionEnd.coerceAtLeast(0)
        }
        memory.focused = input.hasFocus()
        memory.scrollY = scroll?.scrollY ?: 0
    }
    private fun scrollToLatest() {
        val view = scroll ?: return
        val child = view.getChildAt(0) ?: return
        view.scrollTo(0, AiChatScrollPolicy.bottomScrollY(child.height, view.height, view.paddingTop, view.paddingBottom))
    }
    private fun scrollToLatestSoon() {
        scroll?.post { scrollToLatest() }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        rememberInput()
        outState.putString("ai-picker-epoch", pickerEpoch)
        outState.putLong("ai-picker-generation", pickerGeneration)
        outState.putString("ai-camera-file", pendingCameraFile)
        super.onSaveInstanceState(outState)
    }
    override fun onPause() {
        // Cancel before another screen can replace/delete the key; never resume from the checkpoint.
        stickToBottomOnEntry = false
        rememberInput(); presentation.dismissOptions()
        val stopped = stop()
        cancelOcr(); draftSave?.cancel()
        if (!stopped) persistSession()
        super.onPause()
    }
    override fun onStop() {
        presentation.dismissOptions(); switcherDialog?.dismiss(); switcherDialog = null; attachmentDialog?.dismiss(); consentDialog?.dismiss(); linkDialog?.dismiss(); usageDialog?.dismiss(); recoveryDialog?.dismiss(); flavorDialog?.dismiss(); actionConfirmDialog?.dismiss(); binding.stop()
        super.onStop()
    }
    override fun onDestroy() {
        if (isFinishing) {
            abandonCompletionReview()
            AiAttachmentCameraCapture.deleteSilently(AiAttachmentCameraCapture.resolve(this, pendingCameraFile))
            pendingCameraFile = null
        }
        // A cancelled transport can finish on IO after this Activity has been replaced.
        synchronized(sessionLock) { usageGeneration++ }
        presentation.dismissOptions()
        presentation.closeImagePreviews()
        switcherDialog?.dismiss(); switcherDialog = null
        attachmentDialog?.dismiss()
        linkDialog?.dismiss()
        usageDialog?.dismiss()
        recoveryDialog?.dismiss()
        flavorDialog?.dismiss()
        actionConfirmDialog?.dismiss()
        stopKeyObserver?.invoke(); stopKeyObserver = null
        scope.cancel()
        super.onDestroy()
    }
}
