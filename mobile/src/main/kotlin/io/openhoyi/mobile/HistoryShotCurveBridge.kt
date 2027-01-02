package io.openhoyi.mobile

import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap

/**
 * Android navigation & sample-loading bridge between History detail screens and [CurveEditorActivity]
 * for manual-shot curve extraction and history-based advanced curve tuning.
 */
internal object HistoryShotCurveBridge {
    const val EXTRA_SHOT_EDITOR_MODE = "io.openhoyi.mobile.shot_editor_mode"
    const val EXTRA_SOURCE_SHOT_ID = "io.openhoyi.mobile.source_shot_id"
    const val EXTRA_SOURCE_SHOT_STARTED_AT_MS = "io.openhoyi.mobile.source_shot_started_at_ms"
    const val EXTRA_SOURCE_SHOT_BEAN_NAME = "io.openhoyi.mobile.source_shot_bean_name"

    const val MODE_MANUAL_EXTRACT = "manual_extract"
    const val MODE_HISTORY_TUNE = "history_tune"

    private data class CachedShot(
        val points: List<ShotPoint>,
        val stageMarkers: List<ShotStageMarker>,
    )

    private val recentCache = ConcurrentHashMap<String, CachedShot>()

    private fun cacheShot(shotId: String, points: List<ShotPoint>, markers: List<ShotStageMarker>) {
        if (recentCache.size >= 4) recentCache.clear()
        recentCache[shotId] = CachedShot(points, markers)
    }

    fun manualExtractIntent(
        context: Context,
        entry: ShotHistory.Entry,
        beanName: String?,
        points: List<ShotPoint>,
    ): Intent {
        cacheShot(entry.id, points, emptyList())
        return Intent(context, CurveEditorActivity::class.java)
            .putExtra(EXTRA_SHOT_EDITOR_MODE, MODE_MANUAL_EXTRACT)
            .putExtra(EXTRA_SOURCE_SHOT_ID, entry.id)
            .putExtra(EXTRA_SOURCE_SHOT_STARTED_AT_MS, entry.startedAtMs)
            .apply {
                beanName?.takeIf { it.isNotBlank() }?.let { putExtra(EXTRA_SOURCE_SHOT_BEAN_NAME, it) }
            }
    }

    fun tuneAdvancedIntent(
        context: Context,
        entry: ShotHistory.Entry,
        points: List<ShotPoint>,
        markers: List<ShotStageMarker>,
    ): Intent {
        cacheShot(entry.id, points, markers)
        return Intent(context, CurveEditorActivity::class.java)
            .putExtra(CurveEditorActivity.CURVE_ID, entry.curveId)
            .putExtra(EXTRA_SHOT_EDITOR_MODE, MODE_HISTORY_TUNE)
            .putExtra(EXTRA_SOURCE_SHOT_ID, entry.id)
    }

    fun stageLabels(context: Context): ExtractedStageLabels = ExtractedStageLabels(
        preinfuse = context.getString(R.string.manual_extract_stage_preinfuse),
        bloom = context.getString(R.string.manual_extract_stage_bloom),
        main = context.getString(R.string.manual_extract_stage_main),
        taper = context.getString(R.string.manual_extract_stage_taper),
        finish = context.getString(R.string.manual_extract_stage_finish),
    )

    data class ManualExtractSession(
        val shotId: String,
        val points: List<ShotPoint>,
        val startedAtMs: Long,
        val beanName: String?,
        val initialResult: ManualShotCurveExtractor.ExtractionResult,
        val seedDocument: CustomCurveDocument,
    )

    data class HistoryTuneSession(
        val shotId: String,
        val overlayTrace: ActualShotOverlayTrace?,
    )

    fun loadManualExtractSession(
        activity: ThemedActivity,
        intent: Intent,
        draftId: String,
        granularity: ExtractionGranularity,
    ): ManualExtractSession? {
        if (intent.getStringExtra(EXTRA_SHOT_EDITOR_MODE) != MODE_MANUAL_EXTRACT) return null
        val shotId = intent.getStringExtra(EXTRA_SOURCE_SHOT_ID)?.takeIf { it.isNotBlank() } ?: return null
        val startedAtMs = intent.getLongExtra(EXTRA_SOURCE_SHOT_STARTED_AT_MS, 0L)
        val beanName = intent.getStringExtra(EXTRA_SOURCE_SHOT_BEAN_NAME)
        val app = activity.application as MobileApplication
        val points = recentCache[shotId]?.points ?: runCatching { app.samples.load(shotId) }.getOrNull().orEmpty()
        val result = ManualShotCurveExtractor.extractFromPoints(
            points = points,
            granularity = granularity,
            startedAtMs = startedAtMs,
            beanName = beanName,
            namePrefix = activity.getString(R.string.manual_extract_name_prefix),
            stageLabels = stageLabels(activity),
        ) ?: return null
        return ManualExtractSession(
            shotId = shotId,
            points = points,
            startedAtMs = startedAtMs,
            beanName = beanName,
            initialResult = result,
            seedDocument = result.toDraftDocument(id = draftId),
        )
    }

    fun reextract(
        activity: ThemedActivity,
        session: ManualExtractSession,
        granularity: ExtractionGranularity,
    ): ManualShotCurveExtractor.ExtractionResult? =
        ManualShotCurveExtractor.extractFromPoints(
            points = session.points,
            granularity = granularity,
            startedAtMs = session.startedAtMs,
            beanName = session.beanName,
            namePrefix = activity.getString(R.string.manual_extract_name_prefix),
            stageLabels = stageLabels(activity),
        )

    fun loadHistoryTuneSession(
        activity: ThemedActivity,
        intent: Intent,
    ): HistoryTuneSession? {
        if (intent.getStringExtra(EXTRA_SHOT_EDITOR_MODE) != MODE_HISTORY_TUNE) return null
        val shotId = intent.getStringExtra(EXTRA_SOURCE_SHOT_ID)?.takeIf { it.isNotBlank() } ?: return null
        val app = activity.application as MobileApplication
        val cached = recentCache[shotId]
        val points = cached?.points ?: runCatching { app.samples.load(shotId) }.getOrNull().orEmpty()
        val markers = cached?.stageMarkers ?: runCatching { app.samples.loadStageMarkers(shotId) }.getOrDefault(emptyList())
        val overlay = ActualShotOverlayTrace.fromShotPoints(
            points = points,
            stageMarkersMs = markers.map { it.elapsedMs },
        )
        return HistoryTuneSession(shotId = shotId, overlayTrace = overlay)
    }

    /**
     * Resolves eligibility once shot samples are loaded and attaches either "Extract Advanced Curve"
     * or "Tune from Shot" right next to AI Review, keeping ineligible shots untouched in the view tree.
     */
    fun bindHistoryAction(
        activity: ThemedActivity,
        entry: ShotHistory.Entry,
        notes: BrewJournal.Notes?,
        points: List<ShotPoint>,
        persistedMarkers: List<ShotStageMarker>,
        compactLabel: Boolean,
        applyButton: (Triple<Int, Int, () -> Unit>?) -> Unit,
    ) {
        val app = activity.application as MobileApplication
        val actionKind = ShotCurveActionEligibility.resolve(entry, points) { id ->
            runCatching { app.curves.find(id) }.getOrNull()
        }
        when (actionKind) {
            HistoryCurveActionKind.NONE -> applyButton(null)
            HistoryCurveActionKind.EXTRACT_MANUAL -> {
                val resolvedBean = notes?.beanName?.takeIf { it.isNotBlank() }?.let {
                    app.beanDisplayNameFor(notes.beanId, it)
                }
                applyButton(
                    Triple(
                        if (compactLabel) R.string.history_extract_curve_compact else R.string.history_extract_curve,
                        R.string.history_extract_curve,
                        { activity.startActivity(manualExtractIntent(activity, entry, resolvedBean, points)) },
                    ),
                )
            }
            HistoryCurveActionKind.TUNE_ADVANCED -> {
                applyButton(
                    Triple(
                        if (compactLabel) R.string.history_tune_advanced_curve_compact else R.string.history_tune_advanced_curve,
                        R.string.history_tune_advanced_curve,
                        { activity.startActivity(tuneAdvancedIntent(activity, entry, points, persistedMarkers)) },
                    ),
                )
            }
        }
    }
}
