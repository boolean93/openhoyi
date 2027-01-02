package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject

/** Read-only samples for journal members or the one native record explicitly selected for review. */
internal object AiExtractionSamples {
    const val MAX_OUTPUT_CHARS = 32_000
    const val MAX_LIMIT = 500
    val COLUMNS = listOf(
        "elapsedMs",
        "pressureBar",
        "machineFlowMlPerSecond",
        "waterMl",
        "temperatureC",
        "scaleWeightGrams",
        "estimatedScaleFlowGramsPerSecond",
        "brewing",
        "statusBits",
        "beverageWeightGrams",
        "beverageWeightSource",
        "beverageSegmentId",
    )
    fun validId(id: String) = id.matches(Regex("[A-Za-z0-9-]{1,64}"))

    fun read(
        shotId: String,
        offset: Int,
        limit: Int,
        observations: () -> List<BrewJournal.Observation>,
        load: (String) -> List<ShotPoint>,
        selectedHistoryId: String? = null,
        authorizedShotId: String? = null,
        loadStageMarkers: (String) -> List<ShotStageMarker> = { emptyList() },
    ): JSONObject {
        if (!validId(shotId) || offset !in 0..ShotSeries.MAX_POINTS || limit !in 1..MAX_LIMIT)
            return status("invalid_arguments")
        return try {
            if (!allowed(shotId, observations, selectedHistoryId, authorizedShotId)) return status("not_found")
            val points = load(shotId)
            if (points.isEmpty()) status("samples_unavailable")
            else {
                val markers = runCatching { loadStageMarkers(shotId) }.getOrDefault(emptyList())
                page(shotId, points, offset, limit, markers)
            }
        } catch (_: Exception) { status("unavailable") }
    }

    private fun allowed(shotId: String, observations: () -> List<BrewJournal.Observation>,
        selectedHistoryId: String?, authorizedShotId: String?): Boolean = when {
        selectedHistoryId != null -> shotId == selectedHistoryId
        authorizedShotId != null && shotId == authorizedShotId -> true
        else -> observations().any { it.id == shotId }
    }

    private fun status(value: String) = JSONObject().put("status", value).put("dataOnly", true)

    private fun rowArray(point: ShotPoint): JSONArray = JSONArray()
        .put(point.elapsedMs)
        .put(point.pressureTenthsBar / 10.0)
        .put(point.machineFlowTenthsMlPerSecond / 10.0)
        .put(point.waterTenthsMl / 10.0)
        .put(point.displayTemperatureHundredthsC / 100.0)
        .put(point.weightHundredthsGram?.div(100.0) ?: JSONObject.NULL)
        .put(point.scaleFlowHundredths?.div(100.0) ?: JSONObject.NULL)
        .put(point.brewing ?: JSONObject.NULL)
        .put(point.statusBits ?: JSONObject.NULL)
        .put(point.beverageHundredthsGram?.div(100.0) ?: JSONObject.NULL)
        .put(point.beverageSource?.name ?: JSONObject.NULL)
        .put(point.beverageSegmentId ?: JSONObject.NULL)

    fun page(
        shotId: String,
        points: List<ShotPoint>,
        offset: Int,
        limit: Int,
        stageMarkers: List<ShotStageMarker> = emptyList(),
    ): JSONObject {
        val selected = points.drop(offset).take(limit).map(::rowArray).toMutableList()
        val markersJson = if (stageMarkers.isNotEmpty()) {
            JSONArray(stageMarkers.map { m ->
                JSONObject()
                    .put("stageNumber", m.stageNumber)
                    .put("elapsedMs", m.elapsedMs)
                    .put("summary", m.summary)
            })
        } else null
        fun result(): JSONObject {
            val end = offset + selected.size
            val more = end < points.size
            return status("available").put("shotId", shotId)
                .put("valueKind", "saved_historical_observations_not_current_status")
                .put("timeBasis", "elapsedMs is monotonic offset from sample-series start, not machine extraction timer")
                .put("sampling", "Stored observations only; recorder may thin at 2000 points. No interpolation or reconstruction.")
                .put("scaleEvidence", "scaleWeightGrams is raw scale weight, not necessarily this cup net weight. beverageWeightGrams carries source and segment; do not connect across beverageSegmentId.")
                .put("columns", JSONArray(COLUMNS))
                .put("rows", JSONArray(selected)).put("offset", offset).put("total", points.size)
                .put("truncated", more).put("nextOffset", if (more && selected.isNotEmpty()) end else JSONObject.NULL)
                .also { json ->
                    if (markersJson != null) json.put("stageMarkers", markersJson)
                }
        }
        var result = result()
        while (result.toString().length > MAX_OUTPUT_CHARS && selected.isNotEmpty()) {
            selected.removeAt(selected.lastIndex)
            result = result()
        }
        return result
    }
}
