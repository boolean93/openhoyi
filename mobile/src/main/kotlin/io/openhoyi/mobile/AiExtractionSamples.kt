package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject

/** Read-only samples for journal members or the one native record explicitly selected for review. */
internal object AiExtractionSamples {
    const val MAX_OUTPUT_CHARS = 32_000
    const val DEFAULT_OVERVIEW_POINTS = 64
    private const val MAX_TRANSITION_ANCHORS = 16
    fun validId(id: String) = id.matches(Regex("[A-Za-z0-9-]{1,64}"))

    fun read(shotId: String, offset: Int, limit: Int,
        observations: () -> List<BrewJournal.Observation>, load: (String) -> List<ShotPoint>,
        selectedHistoryId: String? = null, authorizedShotId: String? = null): JSONObject {
        if (!validId(shotId) || offset !in 0..ShotSeries.MAX_POINTS || limit !in 1..100)
            return status("invalid_arguments")
        return try {
            if (!allowed(shotId, observations, selectedHistoryId, authorizedShotId)) return status("not_found")
            val points = load(shotId)
            if (points.isEmpty()) status("samples_unavailable") else page(shotId, points, offset, limit)
        } catch (_: Exception) { status("unavailable") }
    }

    fun overview(shotId: String,
        observations: () -> List<BrewJournal.Observation>, load: (String) -> List<ShotPoint>,
        selectedHistoryId: String? = null, authorizedShotId: String? = null,
        maxPoints: Int = DEFAULT_OVERVIEW_POINTS): JSONObject {
        if (!validId(shotId) || maxPoints !in 2..100) return status("invalid_arguments")
        return try {
            if (!allowed(shotId, observations, selectedHistoryId, authorizedShotId)) return status("not_found")
            val points = load(shotId)
            if (points.isEmpty()) status("samples_unavailable") else overviewPage(shotId, points, maxPoints)
        } catch (_: Exception) { status("unavailable") }
    }

    private fun allowed(shotId: String, observations: () -> List<BrewJournal.Observation>,
        selectedHistoryId: String?, authorizedShotId: String?): Boolean = when {
        selectedHistoryId != null -> shotId == selectedHistoryId
        authorizedShotId != null && shotId == authorizedShotId -> true
        else -> observations().any { it.id == shotId }
    }

    private fun status(value: String) = JSONObject().put("status", value).put("dataOnly", true)

    private fun pointJson(point: ShotPoint): JSONObject =
        JSONObject().put("elapsedMs", point.elapsedMs)
            .put("pressureBar", point.pressureTenthsBar / 10.0)
            .put("machineFlowMlPerSecond", point.machineFlowTenthsMlPerSecond / 10.0)
            .put("waterMl", point.waterTenthsMl / 10.0)
            .put("temperatureC", point.temperatureHundredthsC / 100.0)
            .put("scaleWeightGrams", point.weightHundredthsGram?.div(100.0) ?: JSONObject.NULL)
            .put("estimatedScaleFlowGramsPerSecond", point.scaleFlowHundredths?.div(100.0) ?: JSONObject.NULL)
            .put("brewing", point.brewing ?: JSONObject.NULL)
            .put("statusBits", point.statusBits ?: JSONObject.NULL)
            .put("beverageWeightGrams", point.beverageHundredthsGram?.div(100.0) ?: JSONObject.NULL)
            .put("beverageWeightSource", point.beverageSource?.name ?: JSONObject.NULL)
            .put("beverageSegmentId", point.beverageSegmentId ?: JSONObject.NULL)

    fun page(shotId: String, points: List<ShotPoint>, offset: Int, limit: Int): JSONObject {
        val selected = points.drop(offset).take(limit).map(::pointJson).toMutableList()
        fun result(): JSONObject {
            val end = offset + selected.size
            val more = end < points.size
            return status("available").put("shotId", shotId)
                .put("valueKind", "saved_historical_observations_not_current_status")
                .put("timeBasis", "elapsedMs is monotonic offset from sample-series start, not machine extraction timer")
                .put("sampling", "Stored observations only; recorder may thin at 2000 points. No interpolation or reconstruction.")
                .put("scaleEvidence", "scaleWeightGrams is raw scale weight, not necessarily this cup net weight. beverageWeightGrams carries source and segment; do not connect across beverageSegmentId.")
                .put("items", JSONArray(selected)).put("offset", offset).put("total", points.size)
                .put("truncated", more).put("nextOffset", if (more && selected.isNotEmpty()) end else JSONObject.NULL)
        }
        var result = result()
        while (result.toString().length > MAX_OUTPUT_CHARS && selected.isNotEmpty()) {
            selected.removeAt(selected.lastIndex)
            result = result()
        }
        return result
    }

    internal fun overviewPage(shotId: String, points: List<ShotPoint>, maxPoints: Int = DEFAULT_OVERVIEW_POINTS): JSONObject {
        val indices = selectOverviewIndices(points, maxPoints)
        val selected = indices.map { pointJson(points[it]) }.toMutableList()
        fun result(): JSONObject {
            val thinned = selected.size < points.size
            return status("available").put("shotId", shotId)
                .put("mode", "overview")
                .put("thinned", thinned)
                .put("returnedCount", selected.size)
                .put("valueKind", "saved_historical_observations_not_current_status")
                .put("timeBasis", "elapsedMs is monotonic offset from sample-series start, not machine extraction timer")
                .put("sampling", if (thinned)
                    "Selected real stored observations spanning the full shot without interpolation (${selected.size} of ${points.size} points); recorder may also thin at 2000 points. Pass explicit offset and limit to inspect a raw unthinned slice."
                else
                    "All stored observations included without thinning; recorder may thin at 2000 points. No interpolation or reconstruction.")
                .put("scaleEvidence", "scaleWeightGrams is raw scale weight, not necessarily this cup net weight. beverageWeightGrams carries source and segment; do not connect across beverageSegmentId.")
                .put("items", JSONArray(selected)).put("offset", 0).put("total", points.size)
                .put("truncated", false).put("nextOffset", JSONObject.NULL)
        }
        var result = result()
        while (result.toString().length > MAX_OUTPUT_CHARS && selected.size > 2) {
            selected.removeAt(selected.size / 2)
            result = result()
        }
        return result
    }

    private fun selectOverviewIndices(points: List<ShotPoint>, maxPoints: Int): List<Int> {
        if (points.size <= maxPoints) return points.indices.toList()
        val last = points.lastIndex
        val anchors = linkedSetOf(0, last)
        val brewingIndices = points.indices.filter { points[it].brewing == true }
        val peakPool = brewingIndices.ifEmpty { points.indices.toList() }
        brewingIndices.firstOrNull()?.let(anchors::add)
        brewingIndices.lastOrNull()?.let(anchors::add)
        peakPool.maxByOrNull { points[it].pressureTenthsBar }?.let(anchors::add)
        peakPool.maxByOrNull { points[it].machineFlowTenthsMlPerSecond }?.let(anchors::add)
        var transitions = 0
        for (i in 1..last) {
            if (transitions >= MAX_TRANSITION_ANCHORS) break
            val prev = points[i - 1]
            val cur = points[i]
            if (prev.brewing != cur.brewing || prev.statusBits != cur.statusBits || prev.beverageSegmentId != cur.beverageSegmentId) {
                if (anchors.add(i)) transitions++
            }
        }
        val cappedAnchors = anchors.take(maxPoints).toSet()
        val grid = (0 until maxPoints).map { slot -> slot * last / (maxPoints - 1) }.toMutableSet()
        for (anchor in cappedAnchors) {
            if (anchor in grid) continue
            val victim = grid.filterNot { it in cappedAnchors }
                .minByOrNull { kotlin.math.abs(it - anchor) } ?: break
            grid.remove(victim)
            grid.add(anchor)
        }
        return grid.sorted()
    }
}
