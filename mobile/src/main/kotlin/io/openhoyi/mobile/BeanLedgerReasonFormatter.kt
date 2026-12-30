package io.openhoyi.mobile

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.openhoyi.bean.InventoryEvent
import io.openhoyi.bean.InventoryEventKind

/**
 * Pure-Kotlin formatter and tail-preserving UI renderer for BeanInventory ledger event reasons.
 *
 * Keeps `bean_inventory_v1.bin` untouched (zero binary schema change) while attributing `CONSUME`
 * events via `"shot-dose:$shotId"` back to `ShotHistory` (recent 30 days with `slot`) and
 * `BrewJournal` (permanent archive with v6 `slot` + heuristic fallback for legacy trimmed rows).
 */
internal object BeanLedgerReasonFormatter {
    const val SHOT_DOSE_PREFIX: String = "shot-dose:"

    private val PASSIVE_LEVER_REASONS = setOf(
        "目标液重停机",
        "手动停止",
        "机器待机回报",
        "右拨杆自动萃取",
    )

    data class ShotOrigin(
        val curveId: String,
        val slot: Int? = null,
        val reason: String? = null,
    )

    data class Labels(
        val physicalLever: String,
        val leverSuffix: String,
        val genericConsume: String,
        val emptyDash: String = "—",
    ) {
        companion object {
            fun from(context: Context): Labels = Labels(
                physicalLever = context.getString(R.string.beans_ledger_source_lever),
                leverSuffix = " " + context.getString(R.string.beans_ledger_source_lever_suffix),
                genericConsume = context.getString(R.string.beans_ledger_source_generic_consume),
            )
        }
    }

    /**
     * Structured display reason so UI can truncate [primary] with ellipsis while strictly
     * preserving [suffix] (e.g. `" · 拨杆"`) on a single line.
     */
    data class Formatted(
        val primary: String,
        val suffix: String? = null,
    ) {
        val fullText: String
            get() = if (suffix.isNullOrEmpty()) primary else "$primary$suffix"
    }

    fun format(
        event: InventoryEvent,
        lookupShot: (String) -> ShotOrigin?,
        resolveCurveName: (String) -> String?,
        labels: Labels,
    ): Formatted {
        if (event.kind != InventoryEventKind.CONSUME) {
            val raw = event.reason?.trim()?.takeIf { it.isNotEmpty() }
            return Formatted(raw ?: labels.emptyDash)
        }
        val explicitReason = event.reason?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitReason != null) return Formatted(explicitReason)
        if (!event.eventId.startsWith(SHOT_DOSE_PREFIX)) {
            return Formatted(labels.genericConsume)
        }
        val shotId = event.eventId.removePrefix(SHOT_DOSE_PREFIX)
        if (shotId.isBlank()) return Formatted(labels.genericConsume)
        val origin = lookupShot(shotId) ?: return Formatted(labels.genericConsume)
        return formatShotOrigin(origin, resolveCurveName, labels)
    }

    fun formatShotOrigin(
        origin: ShotOrigin,
        resolveCurveName: (String) -> String?,
        labels: Labels,
    ): Formatted {
        if (origin.curveId == ShotHistory.MANUAL_CURVE_ID || origin.slot == 6) {
            return Formatted(labels.physicalLever)
        }
        if (origin.curveId == ShotHistory.LEVER_AUTO_CURVE_ID) {
            return Formatted(labels.physicalLever)
        }
        val isRightLeverKnownCurve = origin.slot == ShotHistory.RIGHT_LEVER_SLOT ||
            (origin.slot == null && origin.reason != null && origin.reason in PASSIVE_LEVER_REASONS)
        val curveName = resolveCurveName(origin.curveId)?.trim()?.takeIf { it.isNotEmpty() }
        return if (isRightLeverKnownCurve) {
            if (curveName != null) {
                Formatted(primary = curveName, suffix = labels.leverSuffix)
            } else {
                Formatted(labels.physicalLever)
            }
        } else {
            Formatted(curveName ?: origin.curveId)
        }
    }

    /** Builds a snapshot lookup map (ShotHistory first for recent 30d slots, BrewJournal fallback for permanent records). */
    fun buildLookup(app: MobileApplication): (String) -> ShotOrigin? {
        val byId = HashMap<String, ShotOrigin>()
        runCatching { app.journalResult.getOrNull()?.entries().orEmpty() }
            .getOrDefault(emptyList())
            .forEach { entry ->
                val obs = entry.observation
                byId[obs.id] = ShotOrigin(curveId = obs.curveId, slot = obs.slot, reason = obs.reason)
            }
        runCatching { app.history.entries }
            .getOrDefault(emptyList())
            .forEach { entry ->
                val prev = byId[entry.id]
                byId[entry.id] = ShotOrigin(
                    curveId = entry.curveId,
                    slot = entry.slot ?: prev?.slot,
                    reason = entry.reason ?: prev?.reason,
                )
            }
        return { shotId -> byId[shotId] }
    }

    fun resolveCurveName(app: MobileApplication, curveId: String): String? =
        runCatching { app.historicalCurveName(curveId) }.getOrNull()
            ?: CurveCatalog.find(curveId)?.name

    fun formatForApp(
        context: Context,
        app: MobileApplication,
        event: InventoryEvent,
        lookupShot: (String) -> ShotOrigin?,
        labels: Labels = Labels.from(context),
    ): Formatted = format(
        event = event,
        lookupShot = lookupShot,
        resolveCurveName = { id -> resolveCurveName(app, id) },
        labels = labels,
    )

    /**
     * Renders a reason cell that preserves the semantic tag on a [TextView] while guaranteeing that
     * any lever suffix (e.g. `" · 拨杆"`) is never ellipsized or pushed onto a second line.
     */
    fun createCellView(
        context: Context,
        style: TaskProductVisualStyle,
        formatted: Formatted,
        textTag: String? = null,
        maxLinesWhenPlain: Int = 2,
        prefixLabel: String = "",
        paddingStartPx: Int = 0,
        paddingEndPx: Int = 0,
    ): View {
        val suffix = formatted.suffix
        if (suffix.isNullOrEmpty()) {
            return style.text(prefixLabel + formatted.primary, TaskProductVisualStyle.body, textTag).apply {
                setPaddingRelative(paddingStartPx, 0, paddingEndPx, 0)
                maxLines = maxLinesWhenPlain
                ellipsize = TextUtils.TruncateAt.END
            }
        }
        val primaryView = style.text(prefixLabel + formatted.primary, TaskProductVisualStyle.body, textTag).apply {
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val suffixView = style.text(suffix, TaskProductVisualStyle.body, secondary = true).apply {
            setSingleLine(true)
            maxLines = 1
            ellipsize = null
        }
        return KeepSuffixReasonRow(context, primaryView, suffixView).apply {
            setPaddingRelative(paddingStartPx, 0, paddingEndPx, 0)
        }
    }
}

/**
 * Single-line row that allocates exact natural width to [suffixView] first, then constrains
 * [primaryView] to the remaining width with END ellipsis so short names stay flush and long
 * curve names never squeeze out `" · 拨杆"`.
 */
private class KeepSuffixReasonRow(
    context: Context,
    private val primaryView: TextView,
    private val suffixView: TextView,
) : LinearLayout(context) {
    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = true
        addView(primaryView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(suffixView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        if (widthMode == MeasureSpec.UNSPECIFIED) {
            (primaryView.layoutParams as LayoutParams).width = LayoutParams.WRAP_CONTENT
            (suffixView.layoutParams as LayoutParams).width = LayoutParams.WRAP_CONTENT
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        suffixView.measure(free, free)
        val suffixW = minOf(suffixView.measuredWidth, available)
        val maxPrimaryW = (available - suffixW).coerceAtLeast(0)
        primaryView.measure(free, free)
        val primaryLp = primaryView.layoutParams as LayoutParams
        primaryLp.width = if (primaryView.measuredWidth <= maxPrimaryW) LayoutParams.WRAP_CONTENT else maxPrimaryW
        primaryLp.weight = 0f
        val suffixLp = suffixView.layoutParams as LayoutParams
        suffixLp.width = suffixW
        suffixLp.weight = 0f
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
