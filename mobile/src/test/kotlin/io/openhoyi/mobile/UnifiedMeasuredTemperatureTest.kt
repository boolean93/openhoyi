package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.protocol.Settings
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class UnifiedMeasuredTemperatureTest {
    private val empty = ByteFrame(byteArrayOf())

    private fun shotPoint(
        elapsedMs: Long,
        rawTempHundredthsC: Int,
        compTenthsC: Int?,
        brewing: Boolean = true,
    ) = ShotPoint(
        elapsedMs = elapsedMs,
        pressureTenthsBar = 90,
        machineFlowTenthsMlPerSecond = 20,
        waterTenthsMl = (elapsedMs / 100).toInt(),
        temperatureHundredthsC = rawTempHundredthsC,
        weightHundredthsGram = (elapsedMs / 10).toInt(),
        scaleFlowHundredths = 180,
        brewing = brewing,
        statusBits = if (brewing) 65 else 0,
        beverageHundredthsGram = (elapsedMs / 10).toInt(),
        beverageSource = BeverageWeightSource.CONFIRMED,
        beverageSegmentId = 0,
        brewCompensationTenthsC = compTenthsC,
    )

    @Test
    fun liveChartProjectionAndInspectionUseCorrectedTempWhileAxisSeedKeepsTargetTempUntouched() {
        // Target is 95 °C, compensation is +1.0 °C (10 tenths), so firmware heats to raw 96.0 °C.
        val expectedRanges = ChartAxisSeed.ranges(
            peakPressureTenthsBar = 90,
            targetWeightHundredthsGram = 3600,
            temperatureC = 95,
            maximumWaterMl = 60,
        )
        // Target temperature seed MUST stay centered on 95 °C (93..97), NEVER subtracted by compensation.
        assertEquals(ChartRange(93f, 97f), expectedRanges.getValue(ChartMetric.TEMPERATURE))

        val points = listOf(
            shotPoint(0L, rawTempHundredthsC = 9800, compTenthsC = 30),
            shotPoint(1000L, rawTempHundredthsC = 9820, compTenthsC = 30),
            shotPoint(2000L, rawTempHundredthsC = 9780, compTenthsC = 30),
        )
        val projection = FourMetricChartProjection.build(
            points = points,
            reference = emptyList(),
            previousRanges = expectedRanges,
            liveFlow = true,
            expectedLiveRanges = expectedRanges,
        )
        val tempSeries = projection.series.first { it.metric == ChartMetric.TEMPERATURE }
        val plottedValues = tempSeries.current.flatten().map { it.value }
        assertEquals(listOf(95.0f, 95.2f, 94.8f), plottedValues)
        // Corrected curve stays inside the 93..97 °C recipe seed without forcing upward Y expansion.
        assertEquals(ChartRange(93f, 97f), tempSeries.range)

        // Contrast: uncompensated raw 98 °C points would break past the 97 °C ceiling.
        val uncompensatedProjection = FourMetricChartProjection.build(
            points = points.map { it.copy(brewCompensationTenthsC = null) },
            reference = emptyList(),
            previousRanges = expectedRanges,
            liveFlow = true,
            expectedLiveRanges = expectedRanges,
        )
        assertTrue(uncompensatedProjection.series.first { it.metric == ChartMetric.TEMPERATURE }.range.high >= 98f)

        val inspected = ChartInspection.values(points[1], liveFlow = true, flow = 1.8f)
        assertEquals(95.2f, inspected.getValue(ChartMetric.TEMPERATURE)!!, 0.001f)

        // +5.0 °C compensation (50 tenths) and -1.0 °C negative compensation (-10 tenths).
        val plusFive = shotPoint(0L, rawTempHundredthsC = 10000, compTenthsC = 50)
        val minusOne = shotPoint(0L, rawTempHundredthsC = 9400, compTenthsC = -10)
        assertEquals(95.0f, ChartInspection.values(plusFive).getValue(ChartMetric.TEMPERATURE)!!, 0.001f)
        assertEquals(95.0f, ChartInspection.values(minusOne).getValue(ChartMetric.TEMPERATURE)!!, 0.001f)
    }

    @Test
    fun twoCupComparisonAndDifferencesAlignNewCupsWithDifferentCompAndStayCompatWithLegacy() {
        val cupPlus1 = listOf(
            shotPoint(0L, rawTempHundredthsC = 9600, compTenthsC = 10),
            shotPoint(1000L, rawTempHundredthsC = 9600, compTenthsC = 10),
        )
        val cupPlus3 = listOf(
            shotPoint(0L, rawTempHundredthsC = 9800, compTenthsC = 30),
            shotPoint(1000L, rawTempHundredthsC = 9800, compTenthsC = 30),
        )
        val cupMinus1 = listOf(
            shotPoint(0L, rawTempHundredthsC = 9400, compTenthsC = -10),
            shotPoint(1000L, rawTempHundredthsC = 9400, compTenthsC = -10),
        )
        val legacyCup = listOf(
            shotPoint(0L, rawTempHundredthsC = 9500, compTenthsC = null),
            shotPoint(1000L, rawTempHundredthsC = 9500, compTenthsC = null),
        )

        val summaryPlus1 = ComparisonDifferences.summarize("ENDED", cupPlus1)
        val summaryPlus3 = ComparisonDifferences.summarize("ENDED", cupPlus3)
        val summaryMinus1 = ComparisonDifferences.summarize("ENDED", cupMinus1)
        val summaryLegacy = ComparisonDifferences.summarize("ENDED", legacyCup)

        assertEquals(ComparisonDifferences.Reading.Value(950), summaryPlus1[ComparisonDifferences.Metric.TEMPERATURE])
        assertEquals(ComparisonDifferences.Reading.Value(950), summaryPlus3[ComparisonDifferences.Metric.TEMPERATURE])
        assertEquals(ComparisonDifferences.Reading.Value(950), summaryMinus1[ComparisonDifferences.Metric.TEMPERATURE])
        assertEquals(ComparisonDifferences.Reading.Value(950), summaryLegacy[ComparisonDifferences.Metric.TEMPERATURE])

        // New vs new (different compensation) and new vs legacy (null compensation) both show 0.0 °C diff.
        assertEquals(
            0L,
            ComparisonDifferences.difference(
                summaryPlus1.getValue(ComparisonDifferences.Metric.TEMPERATURE),
                summaryPlus3.getValue(ComparisonDifferences.Metric.TEMPERATURE),
            )?.displayUnits,
        )
        assertEquals(
            0L,
            ComparisonDifferences.difference(
                summaryPlus1.getValue(ComparisonDifferences.Metric.TEMPERATURE),
                summaryLegacy.getValue(ComparisonDifferences.Metric.TEMPERATURE),
            )?.displayUnits,
        )

        // TwoCupComparisonData projects both cups at 95.0 °C.
        val chartData = TwoCupComparisonData(cupPlus1, cupPlus3)
        val tempSeries = chartData.projection.series.first { it.metric == ChartMetric.TEMPERATURE }
        assertEquals(listOf(95.0f, 95.0f), tempSeries.current.flatten().map { it.value })
        assertEquals(listOf(95.0f, 95.0f), tempSeries.reference.flatten().map { it.value })
    }

    @Test
    fun archiveShareCsvPrintReceiptAndAiReviewAndSamplesAllReportCorrectedTemperature() {
        val entry = ShotHistory.Entry(
            id = "shot-comp-1",
            curveId = "factory-v3-001",
            startedAtMs = 1_764_633_600_000L,
            endedAtMs = 1_764_633_625_000L,
            elapsedMs = 25_000L,
            status = ShotHistory.Status.ENDED,
            reason = null,
            weightHundredthsGram = 3600,
            observedMachineElapsedSeconds = 25,
            timingEvidenceVersion = 1,
        )
        val compensatedPoints = listOf(
            shotPoint(0L, rawTempHundredthsC = 9620, compTenthsC = 10),
            shotPoint(5_000L, rawTempHundredthsC = 9600, compTenthsC = 10),
        )
        val legacyPoints = listOf(
            shotPoint(0L, rawTempHundredthsC = 9500, compTenthsC = null),
            shotPoint(5_000L, rawTempHundredthsC = 9500, compTenthsC = null),
        )

        // 1. Archive ZIP + TSV
        val zipOut = ByteArrayOutputStream()
        ShotHistoryArchive.write(
            listOf(entry, entry.copy(id = "shot-legacy")),
            { id -> if (id == "shot-comp-1") compensatedPoints else legacyPoints },
            zipOut,
        )
        val archiveFiles = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(zipOut.toByteArray())).use { zip ->
            while (true) {
                val item = zip.nextEntry ?: break
                archiveFiles[item.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(archiveFiles.getValue("shots/0001.tsv").contains("\t9520\t"))
        assertTrue(archiveFiles.getValue("shots/0001.tsv").contains("\t9500\t"))
        assertFalse(archiveFiles.getValue("shots/0001.tsv").contains("\t9620\t"))
        assertTrue(archiveFiles.getValue("shots/0002.tsv").contains("\t9500\t"))

        // 2. Share CSV
        val csv = ShotShareCardRenderer.formatShotCsv(compensatedPoints)
        assertTrue(csv.contains(",95.2"))
        assertTrue(csv.contains(",95.0"))
        assertFalse(csv.contains(",96.2"))

        // 3. Print Receipt / Share Card / Label Print model
        val model = ShotPrintReceiptBuilder.build(
            entry = entry,
            curveTitle = "Test Curve",
            points = compensatedPoints,
            notes = null,
            recipeSummaryHeadline = "95 °C · 36.0 g",
            recipeAdvice = null,
            statusBadge = null,
            options = ShotPrintOptions(),
        )
        assertEquals("95.0 °C", model.temperatureSummary)
        assertEquals(listOf(95.2f, 95.0f), model.temperatureSegments.flatten().map { it.value })

        // 4. Automatic AI Shot Review request
        val reviewJson = requireNotNull(ShotReviewWire.request(compensatedPoints, 25, AppLanguage.ENGLISH))
        val userContent = Json.parseToJsonElement(reviewJson)
            .jsonObject["messages"]!!.jsonArray[1]
            .jsonObject["content"]!!.jsonPrimitive.content
        val observations = Json.parseToJsonElement(userContent).jsonObject["observations"]!!.jsonArray
        assertEquals(95.2, observations[0].jsonObject["machineTemperatureC"]!!.jsonPrimitive.double, 0.001)
        assertEquals(95.0, observations[1].jsonObject["machineTemperatureC"]!!.jsonPrimitive.double, 0.001)

        // 5. AI Read-Only Extraction Samples
        val obs = BrewJournal.Observation("shot-comp-1", "factory-v3-001", 1L, 2L, 1L, "ENDED", null, 3600)
        val samplePage = AiExtractionSamples.read("shot-comp-1", 0, 100, { listOf(obs) }, { compensatedPoints })
        val tempCol = AiExtractionSamples.COLUMNS.indexOf("temperatureC")
        val rows = samplePage.getJSONArray("rows")
        assertEquals(95.2, rows.getJSONArray(0).getDouble(tempCol), 0.001)
        assertEquals(95.0, rows.getJSONArray(1).getDouble(tempCol), 0.001)
    }

    @Test
    fun aiCurrentStatusAppliesTrustedCompensationAndBlanksWhenSettingsUnavailable() {
        val idle = IdleTelemetry(9620, 12500, 5, 12, 0, 0, 10, 0, empty)
        val extraction = ExtractionTelemetry(1, 10, 90, 200, 9620, 18, 65, 0, empty)
        fun settings(compTenthsC: Int) = Settings(
            firmwareMajor = 1, firmwareMinor = 1, firmwarePatch = 5,
            flags = 0x34, brewTemperatureC = 95, brewCompensationTenthsC = compTenthsC,
            steamTemperatureC = 125, standbyMinutes = 30, standbyTemperatureC = 80,
            cupCount = 10, filterFlags = 0, raw = empty,
        )

        // Trusted +1.0 °C compensation on Idle & Extraction
        val idleStatus = AiReadOnlyQuery.currentStatus(
            MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idle,
                coffeeAt = 1000L,
                settings = settings(10),
                settingsAt = 900L,
            ),
            now = 1200L,
            capturedAtEpochMs = 5000L,
        )
        val idleMachine = idleStatus.getJSONObject("machine")
        assertEquals(95.2, idleMachine.getDouble("brewTemperatureC"), 0.001)
        assertEquals(125.0, idleMachine.getDouble("steamTemperatureC"), 0.001)

        val extStatus = AiReadOnlyQuery.currentStatus(
            MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = extraction,
                coffeeAt = 1000L,
                settings = settings(50),
                settingsAt = 900L,
            ),
            now = 1200L,
            capturedAtEpochMs = 5000L,
        )
        assertEquals(91.2, extStatus.getJSONObject("machine").getDouble("brewTemperatureC"), 0.001)

        // Negative compensation (-1.0 °C)
        val negStatus = AiReadOnlyQuery.currentStatus(
            MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idle,
                coffeeAt = 1000L,
                settings = settings(-10),
                settingsAt = 900L,
            ),
            now = 1200L,
            capturedAtEpochMs = 5000L,
        )
        assertEquals(97.2, negStatus.getJSONObject("machine").getDouble("brewTemperatureC"), 0.001)

        // Missing trusted 0x83 (settings == null or settingsAt == null): brewTemperatureC is null (never guess 0).
        val missingSettingsStatus = AiReadOnlyQuery.currentStatus(
            MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idle,
                coffeeAt = 1000L,
                settings = null,
                settingsAt = null,
            ),
            now = 1200L,
            capturedAtEpochMs = 5000L,
        )
        assertTrue(missingSettingsStatus.getJSONObject("machine").isNull("brewTemperatureC"))
        assertEquals(125.0, missingSettingsStatus.getJSONObject("machine").getDouble("steamTemperatureC"), 0.001)

        val untrustedSettingsStatus = AiReadOnlyQuery.currentStatus(
            MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = extraction,
                coffeeAt = 1000L,
                settings = settings(10),
                settingsAt = null,
            ),
            now = 1200L,
            capturedAtEpochMs = 5000L,
        )
        assertTrue(untrustedSettingsStatus.getJSONObject("machine").isNull("brewTemperatureC"))
    }

    @Test
    fun mockDeviceRuntimeWithNonZeroCompensationMatchesAllLiveDisplaysAndNeverSubtractsTarget() {
        val mock = MockDeviceRuntime { "" }
        assertNull(mock.changeSetting(MachineSettingChange.RunMode(studio = true)))
        assertNull(mock.changeSetting(MachineSettingChange.BrewCompensation(1))) // 1.0 °C -> 10 tenths
        assertNull(mock.beginPreheat(95, now = 1_000L))

        val mid = mock.sample(3_500L)
        val midSettings = requireNotNull(mid.settings)
        val midIdle = requireNotNull(mid.coffee as? IdleTelemetry)
        assertEquals(10, midSettings.brewCompensationTenthsC)
        val expectedCorrected = BrewPreparation.correctedTemperature(
            midIdle.brewTemperatureHundredthsC,
            midSettings.brewCompensationTenthsC,
        )
        // Header, Home readings, and Preheat policy all agree on exact same corrected temperature.
        assertEquals(
            "${BrewTemperatureDisplay.formatOneDecimal(expectedCorrected)} °C",
            ExtractionHeaderTemperature.format(midIdle, midSettings.brewCompensationTenthsC).text,
        )
        assertEquals(
            "${BrewTemperatureDisplay.formatTwoDecimals(expectedCorrected)} °C",
            MachineHomeReadings.from(midIdle, midSettings.brewCompensationTenthsC).brewTemperature,
        )

        // When preheat arrives at target 95 °C, firmware raw temperature is 96.0 °C (target + comp),
        // while all unified UI displays show 95.0 °C.
        val arrived = mock.sample(10_000L)
        val arrivedIdle = requireNotNull(arrived.coffee as? IdleTelemetry)
        assertEquals(9600, arrivedIdle.brewTemperatureHundredthsC)
        assertEquals("95.0 °C", ExtractionHeaderTemperature.format(arrivedIdle, midSettings.brewCompensationTenthsC).text)
        assertEquals("95.00 °C", MachineHomeReadings.from(arrivedIdle, midSettings.brewCompensationTenthsC).brewTemperature)
        assertEquals(9500, BrewTemperatureDisplay.correctedOrNull(arrivedIdle, midSettings.brewCompensationTenthsC))
    }
}
