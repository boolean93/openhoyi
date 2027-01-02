package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.util.Log
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.CoffeeAlarmPolicy
import io.openhoyi.session.DeviceState
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** One Activity's display/audio owner. Configuration restoration restores text, never playback. */
internal class BrewFeedbackDialog(private val activity: Activity, saved: Bundle?) {
    private val app get() = activity.application as MobileApplication
    private val prefs = app.feedbackPreferences
    private val audioOwner = lazy { BrewFeedbackAudio(AndroidBrewFeedbackAudio(activity.applicationContext)) }
    private val audio by audioOwner
    private fun stopAudio() { if (audioOwner.isInitialized()) audio.stop() }
    private val reviewAccess get() = app.completionShotReviewAccess
    private var reviewObserver: Job? = null
    private var dialog: AlertDialog? = null
    private var activeCard: BrewCompletionDialog? = null
    private var shownId: String? = null
    private var shownHistoryId: String? = null
    private var shownResult: BrewFeedbackResult? = null
    private var variant = 0
    private var restoreId = saved?.getString(SHOT)
    private var restoreHistoryId = saved?.getString(HISTORY_ID)
    private var restoreVariant = saved?.getInt(VARIANT, 0)?.coerceIn(0, 3) ?: 0
    val isShowing: Boolean get() = dialog?.isShowing == true

    fun update(owner: MobileService?, visible: Boolean) {
        try { updateDisplay(owner, visible) } catch (_: RuntimeException) { stop() }
    }
    private fun updateDisplay(owner: MobileService?, visible: Boolean) {
        if (!visible || activity.isFinishing || activity.isDestroyed) { stop(); return }
        if (owner == null) { stop(); return }
        val result = owner.brewFeedbackResult
        val snapshot = owner.snapshot
        val eligible = prefs.enabled && result != null && snapshot.coffeeState == DeviceState.READY &&
            snapshot.coffee is IdleTelemetry &&
            snapshot.alarmBits != null && CoffeeAlarmPolicy.permitsNewControl(snapshot.alarmBits) &&
            owner.manualSafetyMessage == null && owner.machineWriteSafetyMessage == null
        if (!eligible) {
            stop(); restoreId = null; restoreHistoryId = null; owner.discardBrewFeedback(); return
        }
        if (isShowing && shownId == result!!.shotId) {
            val latestHistoryId = owner.brewFeedbackHistoryIdFor(result) ?: shownHistoryId
            if (latestHistoryId != null) {
                shownHistoryId = latestHistoryId
                refreshBeanSection(latestHistoryId, result)
            }
            return
        }
        stop()
        val restored = restoreId == result!!.shotId
        val savedHistoryId = if (restored) restoreHistoryId else null
        restoreId = null
        restoreHistoryId = null
        val value = if (restored) result else owner.claimBrewFeedback() ?: return
        val historyId = owner.brewFeedbackHistoryIdFor(value) ?: savedHistoryId
        show(value, historyId, if (restored) restoreVariant else Random.nextInt(4), autoplay = !restored)
    }
    fun start() {
        prefs.observe(this) { enabled -> if (!enabled) { restoreId = null; restoreHistoryId = null; stop() } }
    }
    fun leave(changingConfigurations: Boolean) {
        prefs.unobserve(this)
        if (changingConfigurations && isShowing) {
            restoreId = shownId
            restoreHistoryId = shownHistoryId
            restoreVariant = variant
        }
        stop()
    }
    fun save(out: Bundle) {
        val id = if (isShowing) shownId else restoreId
        val historyId = if (isShowing) shownHistoryId else restoreHistoryId
        if (id != null) {
            out.putString(SHOT, id)
            out.putInt(VARIANT, if (isShowing) variant else restoreVariant)
            if (historyId != null) out.putString(HISTORY_ID, historyId)
        }
    }
    fun stop() {
        val previous = dialog
        dialog = null; activeCard = null; shownId = null; shownHistoryId = null; shownResult = null
        reviewObserver?.cancel(); reviewObserver = null
        stopAudio()
        try { previous?.dismiss() } catch (_: RuntimeException) { /* Local window cleanup only. */ }
    }
    private fun undoActionFor(historyId: String?, summary: BrewCompletionDialog.BeanSummary?): (() -> Boolean)? =
        if (historyId != null && summary?.canRevert == true) {
            {
                runCatching {
                    val preparation = app.beanPreparationResult.getOrThrow()
                    val journal = app.journalResult.getOrThrow()
                    val inventory = app.beanInventoryResult.getOrThrow()
                    val outcome = DefaultBeanShotBinder.revertSettledShot(
                        shotId = historyId,
                        preparation = preparation,
                        inventory = inventory,
                        journal = journal,
                        preference = app.defaultBeanPreferences,
                        reason = activity.getString(R.string.dose_revert_ledger_reason),
                    )
                    outcome == BeanPreparation.RevertOutcome.REVERTED ||
                        outcome == BeanPreparation.RevertOutcome.ALREADY_REVERTED
                }.getOrDefault(false)
            }
        } else null
    private fun refreshBeanSection(historyId: String?, result: BrewFeedbackResult) {
        val card = activeCard ?: return
        val summary = resolveBeanSummary(historyId, result)
        card.refreshBeanSummary(summary, undoActionFor(historyId, summary))
        card.refreshTasteNote(historyId != null && app.journalResult.getOrNull()?.find(historyId) != null)
    }
    private fun resolveBeanSummary(historyId: String?, result: BrewFeedbackResult): BrewCompletionDialog.BeanSummary? {
        if (historyId == null) return null
        val notes = app.journalResult.getOrNull()?.find(historyId)?.notes ?: return null
        val rawName = notes.beanName?.takeIf { it.isNotBlank() } ?: return null
        val displayName = app.beanDisplayNameFor(notes.beanId, rawName)
        val doseMg = notes.doseMg?.takeIf { it > 0L }
        val weightHundredths = result.completionWeight?.hundredthsGram?.takeIf { it > 0 }
        val ratioText = if (doseMg != null && weightHundredths != null) {
            val ratio = (weightHundredths / 100.0) / (doseMg / 1000.0)
            String.format(Locale.ROOT, "1:%.1f", ratio)
        } else null
        val prep = app.beanPreparationResult.getOrNull()
        val inv = app.beanInventoryResult.getOrNull()
        val passiveClaimed = prep?.isPassiveClaimed(historyId) == true
        val stockDeducted = inv != null && prep?.hasDeductedShot(historyId, inv) == true
        val canRevert = inv != null && prep?.canRevertShot(historyId, inv) == true
        return BrewCompletionDialog.BeanSummary(
            beanName = displayName,
            doseMg = doseMg,
            ratioText = ratioText,
            passiveClaimed = passiveClaimed,
            stockDeducted = stockDeducted,
            canRevert = canRevert,
        )
    }
    private fun show(result: BrewFeedbackResult, historyId: String?, voice: Int, autoplay: Boolean) {
        variant = voice
        val beanSummary = resolveBeanSummary(historyId, result)
        val onUndoPassive = undoActionFor(historyId, beanSummary)
        val onTasteNote: (() -> Unit)? = {
            val targetId = shownHistoryId ?: historyId
            if (targetId != null) {
                stop()
                try {
                    activity.startActivity(
                        Intent(activity, BrewReviewActivity::class.java)
                            .putExtra(BrewReviewActivity.SHOT_ID, targetId)
                            .putExtra(BrewReviewActivity.ANALYTICS_ENTRY, "finish_dialog"),
                    )
                } catch (_: RuntimeException) {
                    /* Ignore if host cannot launch review screen. */
                }
            }
        }
        val card = BrewCompletionDialog(
            activity = activity,
            level = result.level,
            completionWeight = result.completionWeight,
            endCupCount = result.endCupCount,
            machineSeconds = result.machineSeconds,
            beanSummary = beanSummary,
            onUndoPassiveBean = onUndoPassive,
            onTasteNote = onTasteNote,
        ) {
            val ticket = reviewAccess.issue(result) ?: return@BrewCompletionDialog
            stop()
            try { activity.startActivity(AiChatActivity.completionReviewIntent(activity, ticket)) }
            catch (_: RuntimeException) { reviewAccess.abandon(ticket) }
        }
        val created = card.dialog
        var saveTimedOut = false
        fun refreshReview() {
            if (dialog !== created) return
            val hasKey = reviewAccess.hasConfiguredKey()
            val availability = reviewAccess.availability(result)
            card.refresh(hasKey, availability == CompletionShotReview.Availability.READY,
                availability == CompletionShotReview.Availability.SAVING && !saveTimedOut)
            val resolvedHistoryId = shownHistoryId ?: historyId
            refreshBeanSection(resolvedHistoryId, result)
        }
        dialog = created; activeCard = card; shownId = result.shotId; shownHistoryId = historyId; shownResult = result
        created.setOnDismissListener {
            // A delayed dismissal from an old dialog cannot cancel a newer request.
            if (dialog === created) {
                dialog = null; activeCard = null; shownId = null; shownHistoryId = null; shownResult = null
                reviewObserver?.cancel(); reviewObserver = null
                stopAudio()
            }
        }
        try {
            card.show()
            refreshReview()
            reviewObserver = CoroutineScope(Dispatchers.Main.immediate).launch {
                launch { reviewAccess.changes.collect { refreshReview() } }
                delay(5_000)
                saveTimedOut = true
                refreshReview()
            }
            if (autoplay && prefs.audioEnabled) {
                if (BuildConfig.MOCK_MODE) Log.i("OpenHoyiFeedback", "dialog.autoplay:${result.shotId}")
                audio.play(result.level, variant)
            }
        } catch (_: RuntimeException) { stop() }
    }
    private companion object {
        const val SHOT = "localFeedback.shot"
        const val HISTORY_ID = "localFeedback.historyId"
        const val VARIANT = "localFeedback.voice"
    }
}
