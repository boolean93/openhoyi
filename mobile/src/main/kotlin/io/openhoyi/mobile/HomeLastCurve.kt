package io.openhoyi.mobile

internal sealed interface HomeLastCurve {
    data object Empty : HomeLastCurve
    data object DataUnavailable : HomeLastCurve
    enum class Reason { MISSING, NOT_STARTABLE, MUTABLE_DRAFT }
    data class Unavailable(val reason: Reason) : HomeLastCurve
    data class Ready(val item: CurveLibraryItem, val preview: CurveStageParameters.Preview?) : HomeLastCurve

    /** Keep the historical shot identity, even when two uses resolve to the same curve. */
    data class Reference(val latest: CurveUsage?, val recentObserved: CurveUsage?)

    companion object {
        fun from(latest: CurveUsage?, items: List<CurveLibraryItem>,
                 recentObserved: CurveUsage? = null,
                 canStart: (CurveLibraryItem) -> Boolean): HomeLastCurve {
            if (recentObserved != null && (latest == null ||
                    recentObserved.startedAtMs > latest.startedAtMs ||
                    (recentObserved.startedAtMs == latest.startedAtMs && recentObserved.shotId != latest.shotId)))
                return DataUnavailable
            val use = latest ?: return Empty
            val item = items.firstOrNull { it.id == use.curveId } ?: return Unavailable(Reason.MISSING)
            if (use.curveId.startsWith("draft-")) {
                val document = item.customDocument ?: return Unavailable(Reason.MUTABLE_DRAFT)
                val current = runCatching { CustomCurveFingerprint.of(document) }.getOrNull()
                if (use.fingerprint == null || current != use.fingerprint)
                    return Unavailable(Reason.MUTABLE_DRAFT)
            } else if (CurveSequenceDocument.isUserId(use.curveId)) {
                val sequence = item.sequenceDocument ?: return Unavailable(Reason.MUTABLE_DRAFT)
                val current = runCatching { CurveSequenceDocument.fingerprint(sequence) }.getOrNull()
                if (use.fingerprint == null || current != use.fingerprint)
                    return Unavailable(Reason.MUTABLE_DRAFT)
            }
            if (!canStart(item)) return Unavailable(Reason.NOT_STARTABLE)
            return Ready(item, CurveStageParameters.preview(item).takeIf { it.renderable })
        }
    }
}
