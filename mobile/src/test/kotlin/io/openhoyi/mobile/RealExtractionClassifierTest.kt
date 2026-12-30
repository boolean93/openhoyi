package io.openhoyi.mobile

import io.openhoyi.session.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealExtractionClassifierTest {

    private fun brewingPoints(
        durationSec: Int,
        pressureTenths: Int = 90,
        flowTenths: Int = 20,
        waterPerSecTenths: Int = 25,
        beverageEndHundredths: Int? = null,
        beverageSource: BeverageWeightSource? = null,
        startSec: Int = 0,
    ): List<ShotPoint> = (0..durationSec).map { sec ->
        val progress = if (durationSec == 0) 1.0 else sec.toDouble() / durationSec.toDouble()
        val beverage = beverageEndHundredths?.let { (it * progress).toInt() }
        ShotPoint(
            elapsedMs = (startSec + sec) * 1000L,
            pressureTenthsBar = pressureTenths,
            machineFlowTenthsMlPerSecond = flowTenths,
            waterTenthsMl = sec * waterPerSecTenths,
            temperatureHundredthsC = 9300,
            weightHundredthsGram = beverage,
            scaleFlowHundredths = null,
            brewing = true,
            statusBits = 0x40,
            beverageHundredthsGram = beverage,
            beverageSource = if (beverage != null) beverageSource ?: BeverageWeightSource.CONFIRMED else null,
        )
    }

    private fun blindBasketBackflushPoints(
        durationSec: Int,
        withScaleZero: Boolean = false,
        preFillTenthsMl: Int = 120,
    ): List<ShotPoint> = (0..durationSec).map { sec ->
        val filling = sec <= 3
        val pressure = if (filling) sec * 30 else 90
        val flow = if (filling) 30 else 0
        val water = if (filling) (preFillTenthsMl * sec) / 3 else preFillTenthsMl
        ShotPoint(
            elapsedMs = sec * 1000L,
            pressureTenthsBar = pressure,
            machineFlowTenthsMlPerSecond = flow,
            waterTenthsMl = water,
            temperatureHundredthsC = 9300,
            weightHundredthsGram = if (withScaleZero) 0 else null,
            scaleFlowHundredths = null,
            brewing = true,
            statusBits = 0x40,
            beverageHundredthsGram = if (withScaleZero) 0 else null,
            beverageSource = if (withScaleZero) BeverageWeightSource.CONFIRMED else null,
        )
    }

    @Test
    fun normalEspressoAppCurveQualifiesWithAndWithoutScale() {
        val withScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-001",
                observedRunning = true,
                observedMachineElapsedSeconds = 28,
                points = brewingPoints(28, pressureTenths = 90, flowTenths = 20, beverageEndHundredths = 3600),
                completionWeight = ExtractionScaleReadout.CompletionWeight(3600, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertTrue(withScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.QUALIFIED, withScale.reason)

        val withoutScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-001",
                observedRunning = true,
                observedMachineElapsedSeconds = 28,
                points = brewingPoints(28, pressureTenths = 90, flowTenths = 20),
            ),
        )
        assertTrue(withoutScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.QUALIFIED, withoutScale.reason)
    }

    @Test
    fun turboShotAndRistrettoShortExtractionsAreNotFalseRejected() {
        // Turbo shot: 12s App curve, 6 bar, 45g yield
        val turbo = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-002",
                observedRunning = true,
                observedMachineElapsedSeconds = 12,
                points = brewingPoints(12, pressureTenths = 60, flowTenths = 38, waterPerSecTenths = 60, beverageEndHundredths = 4500),
                completionWeight = ExtractionScaleReadout.CompletionWeight(4500, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertTrue(turbo.isRealExtraction)

        // 15s Turbo shot on right lever auto
        val rightLeverTurbo = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = "factory-v3-002",
                observedRunning = true,
                observedMachineElapsedSeconds = 15,
                points = brewingPoints(15, pressureTenths = 60, flowTenths = 38, waterPerSecTenths = 55, beverageEndHundredths = 4500),
                completionWeight = ExtractionScaleReadout.CompletionWeight(4500, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertTrue(rightLeverTurbo.isRealExtraction)

        // Ristretto without scale: 15s, 9 bar, 22g yield (~55 mL total machine water)
        val ristrettoNoScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-003",
                observedRunning = true,
                observedMachineElapsedSeconds = 15,
                points = brewingPoints(15, pressureTenths = 90, flowTenths = 12, waterPerSecTenths = 35),
            ),
        )
        assertTrue(ristrettoNoScale.isRealExtraction)

        // Ultra-short 7s App extraction that already produced >= 5g real beverage on scale
        val shortWithBeverage = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-002",
                observedRunning = true,
                observedMachineElapsedSeconds = 7,
                points = brewingPoints(7, pressureTenths = 60, flowTenths = 30, beverageEndHundredths = 1200),
                completionWeight = ExtractionScaleReadout.CompletionWeight(1200, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertTrue(shortWithBeverage.isRealExtraction)
    }

    @Test
    fun multiStageLowPressurePourOverSequenceIsExemptFromLowPressureAndBackflushFilters() {
        val pour1 = brewingPoints(10, pressureTenths = 5, flowTenths = 40, waterPerSecTenths = 50, startSec = 0)
        val rest = (11..25).map { sec ->
            ShotPoint(
                elapsedMs = sec * 1000L,
                pressureTenthsBar = 0,
                machineFlowTenthsMlPerSecond = 0,
                waterTenthsMl = 500,
                temperatureHundredthsC = 9200,
                weightHundredthsGram = null,
                brewing = false,
                statusBits = 0x20,
            )
        }
        val pour2 = brewingPoints(15, pressureTenths = 6, flowTenths = 35, waterPerSecTenths = 45, startSec = 26)
        val result = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "seq-preset-v60",
                observedRunning = true,
                points = pour1 + rest + pour2,
            ),
        )
        assertTrue(result.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.QUALIFIED, result.reason)
        assertEquals(25, result.activeBrewingSeconds)
    }

    @Test
    fun threeSecondEmergencyStopIsRejectedWithAndWithoutScale() {
        val noScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-001",
                observedRunning = true,
                observedMachineElapsedSeconds = 3,
                points = brewingPoints(3, pressureTenths = 40, flowTenths = 20),
            ),
        )
        assertFalse(noScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.TOO_SHORT, noScale.reason)

        val withScaleZero = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-001",
                observedRunning = true,
                observedMachineElapsedSeconds = 3,
                points = brewingPoints(3, pressureTenths = 40, flowTenths = 20, beverageEndHundredths = 0),
                completionWeight = ExtractionScaleReadout.CompletionWeight(0, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(withScaleZero.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_BEVERAGE_WEIGHT, withScaleZero.reason)
    }

    @Test
    fun preheatOnlyAbortWithoutValveOpenFrameIsRejected() {
        val preheatOnly = (0..15).map { sec ->
            ShotPoint(
                elapsedMs = sec * 1000L,
                pressureTenthsBar = 0,
                machineFlowTenthsMlPerSecond = 0,
                waterTenthsMl = 0,
                temperatureHundredthsC = 9300,
                weightHundredthsGram = null,
                brewing = false,
                statusBits = 0x20,
            )
        }
        val result = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-001",
                observedRunning = false,
                points = preheatOnly,
            ),
        )
        assertFalse(result.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.NO_BREWING_OBSERVATION, result.reason)
    }

    @Test
    fun blindBasketBackflushIsRejectedAcrossAppAndPhysicalLeversWithAndWithoutScale() {
        // App curve with scale (0g)
        val appWithScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-001",
                observedRunning = true,
                observedMachineElapsedSeconds = 15,
                points = blindBasketBackflushPoints(15, withScaleZero = true),
                completionWeight = ExtractionScaleReadout.CompletionWeight(0, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(appWithScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_BEVERAGE_WEIGHT, appWithScale.reason)

        // App curve without scale (9 bar, <20 mL, zero tail flow)
        val appNoScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = "factory-v3-001",
                observedRunning = true,
                observedMachineElapsedSeconds = 15,
                points = blindBasketBackflushPoints(15, withScaleZero = false),
            ),
        )
        assertFalse(appNoScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.SUSPECTED_BACKFLUSH, appNoScale.reason)

        // Left lever manual without scale (even with 22 mL pre-fill before 9 bar dead-head)
        val manualNoScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 16,
                points = blindBasketBackflushPoints(16, withScaleZero = false, preFillTenthsMl = 220),
            ),
        )
        assertFalse(manualNoScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.SUSPECTED_BACKFLUSH, manualNoScale.reason)

        // Right lever auto without scale
        val rightLeverNoScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = ShotHistory.LEVER_AUTO_CURVE_ID,
                observedMachineElapsedSeconds = 15,
                points = blindBasketBackflushPoints(15, withScaleZero = false),
            ),
        )
        assertFalse(rightLeverNoScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.SUSPECTED_BACKFLUSH, rightLeverNoScale.reason)

        // Blind-basket backflush with ESTIMATED scale bump (no confirmed tare) is still rejected
        val backflushWithEstimatedBump = blindBasketBackflushPoints(16, withScaleZero = false).mapIndexed { idx, p ->
            p.copy(
                beverageHundredthsGram = if (idx >= 12) 800 else 0,
                beverageSource = BeverageWeightSource.ESTIMATED,
            )
        }
        val manualBackflushBump = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 16,
                points = backflushWithEstimatedBump,
            ),
        )
        assertFalse(manualBackflushBump.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.SUSPECTED_BACKFLUSH, manualBackflushBump.reason)
    }

    @Test
    fun leftLeverManualShortRinseAndFourteenSecondFlushAreRejected() {
        // Short rinse (< 12s)
        val shortRinse = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 8,
                machineTimingInterrupted = false,
                points = brewingPoints(8, pressureTenths = 0, flowTenths = 45),
            ),
        )
        assertFalse(shortRinse.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.SHORT_MANUAL_RINSE, shortRinse.reason)

        // 14s flush (below new 15s passive floor, even with pressure or scale)
        val fourteenSecFlush = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 14,
                machineTimingInterrupted = false,
                points = brewingPoints(14, pressureTenths = 80, flowTenths = 20, beverageEndHundredths = 3000),
                completionWeight = ExtractionScaleReadout.CompletionWeight(3000, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(fourteenSecFlush.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.TOO_SHORT, fourteenSecFlush.reason)

        // Long zero-pressure flush (>= 15s, no scale)
        val longZeroPressureFlush = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 18,
                machineTimingInterrupted = false,
                points = brewingPoints(18, pressureTenths = 0, flowTenths = 50, waterPerSecTenths = 50),
            ),
        )
        assertFalse(longZeroPressureFlush.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, longZeroPressureFlush.reason)

        // Long manual flush with scale reading 0g
        val flushWithScaleZero = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 15,
                points = brewingPoints(15, pressureTenths = 10, flowTenths = 40, beverageEndHundredths = 0),
                completionWeight = ExtractionScaleReadout.CompletionWeight(0, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(flushWithScaleZero.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_BEVERAGE_WEIGHT, flushWithScaleZero.reason)
    }

    @Test
    fun hotWaterCupWarmingOnScaleAndWaterHammerSpikeAreRejectedOnPhysicalLevers() {
        // 18s 0-bar hot-water flush into a cup sitting on the scale (50g water collected!)
        val leftHotWaterOnScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 18,
                points = brewingPoints(18, pressureTenths = 2, flowTenths = 60, waterPerSecTenths = 60, beverageEndHundredths = 5000),
                completionWeight = ExtractionScaleReadout.CompletionWeight(5000, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(leftHotWaterOnScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, leftHotWaterOnScale.reason)

        val rightHotWaterOnScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = ShotHistory.LEVER_AUTO_CURVE_ID,
                observedMachineElapsedSeconds = 16,
                points = brewingPoints(16, pressureTenths = 3, flowTenths = 55, waterPerSecTenths = 55, beverageEndHundredths = 5000),
                completionWeight = ExtractionScaleReadout.CompletionWeight(5000, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(rightHotWaterOnScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, rightHotWaterOnScale.reason)

        // 15s open-group flush with single-frame 2.5 bar water-hammer spike (no sustained >= 2.0 bar)
        val spikePoints = brewingPoints(15, pressureTenths = 2, flowTenths = 65, waterPerSecTenths = 65).mapIndexed { idx, p ->
            if (idx == 2) p.copy(pressureTenthsBar = 26) else p
        }
        val waterHammer = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 15,
                points = spikePoints,
            ),
        )
        assertFalse(waterHammer.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, waterHammer.reason)

        // High-flow low-resistance flush: 4 frames briefly hit 2.6 bar, but median pressure < 1.5 bar & >= 45mL water
        val highFlowLowRes = brewingPoints(16, pressureTenths = 8, flowTenths = 55, waterPerSecTenths = 55).mapIndexed { idx, p ->
            if (idx in 1..4) p.copy(pressureTenthsBar = 26) else p
        }
        val highFlowResult = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = ShotHistory.LEVER_AUTO_CURVE_ID,
                observedMachineElapsedSeconds = 16,
                points = highFlowLowRes,
            ),
        )
        assertFalse(highFlowResult.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, highFlowResult.reason)
    }

    @Test
    fun missingSamplesAndTransientEstimatedCupBumpDoNotAutoDeductOnPhysicalLevers() {
        // Missing sample points on passive lever with no confirmed scale beverage -> conservative reject
        val missingSamples = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedRunning = true,
                observedMachineElapsedSeconds = 20,
                points = emptyList(),
            ),
        )
        assertFalse(missingSamples.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, missingSamples.reason)

        // Transient ESTIMATED scale spike (bump to 40g at 8s, settles back to 0g at tail) -> rejected
        val bumpedPoints = (0..18).map { sec ->
            ShotPoint(
                elapsedMs = sec * 1000L,
                pressureTenthsBar = 85,
                machineFlowTenthsMlPerSecond = 20,
                waterTenthsMl = sec * 25,
                temperatureHundredthsC = 9300,
                weightHundredthsGram = if (sec == 8) 4000 else 0,
                brewing = true,
                statusBits = 0x40,
                beverageHundredthsGram = if (sec == 8) 4000 else 0,
                beverageSource = BeverageWeightSource.ESTIMATED,
            )
        }
        val estimatedBump = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 18,
                points = bumpedPoints,
            ),
        )
        assertFalse(estimatedBump.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_BEVERAGE_WEIGHT, estimatedBump.reason)
    }

    @Test
    fun leftLeverManualRealExtractionAndWhitelistedSlowPourOverQualify() {
        val qualifiedNoScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 16,
                machineTimingInterrupted = false,
                withinPassiveWindow = true,
                points = brewingPoints(16, pressureTenths = 85, flowTenths = 18, waterPerSecTenths = 35),
            ),
        )
        assertTrue(qualifiedNoScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.QUALIFIED, qualifiedNoScale.reason)

        // Manual slow pour-over: >= 25s, CONFIRMED >= 15g, avg flow <= 4.5 mL/s -> QUALIFIED
        val slowPourOver = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 28,
                points = brewingPoints(28, pressureTenths = 3, flowTenths = 32, waterPerSecTenths = 32, beverageEndHundredths = 2500, beverageSource = BeverageWeightSource.CONFIRMED),
                completionWeight = ExtractionScaleReadout.CompletionWeight(2500, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertTrue(slowPourOver.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.QUALIFIED, slowPourOver.reason)

        // 28s fast hot-water flush on scale (avg flow 6.0 mL/s) -> still REJECTED
        val fastHotWaterLong = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 28,
                points = brewingPoints(28, pressureTenths = 2, flowTenths = 60, waterPerSecTenths = 60, beverageEndHundredths = 6000, beverageSource = BeverageWeightSource.CONFIRMED),
                completionWeight = ExtractionScaleReadout.CompletionWeight(6000, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(fastHotWaterLong.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, fastHotWaterLong.reason)

        val outsideWindow = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
                curveId = ShotHistory.MANUAL_CURVE_ID,
                observedMachineElapsedSeconds = 26,
                machineTimingInterrupted = false,
                withinPassiveWindow = false,
                points = brewingPoints(26, pressureTenths = 90, flowTenths = 20, beverageEndHundredths = 3600),
                completionWeight = ExtractionScaleReadout.CompletionWeight(3600, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(outsideWindow.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.OUTSIDE_PASSIVE_WINDOW, outsideWindow.reason)
    }

    @Test
    fun rightLeverAutoTargetWeightStopRequiresRealPressureAndWhitelistsLowPressureRecipe() {
        val targetWeightFastShot = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = ShotHistory.LEVER_AUTO_CURVE_ID,
                observedMachineElapsedSeconds = 10,
                stopReason = StopReason.TARGET_WEIGHT.name,
                withinPassiveWindow = true,
                points = brewingPoints(10, pressureTenths = 75, flowTenths = 30, beverageEndHundredths = 1800),
                completionWeight = ExtractionScaleReadout.CompletionWeight(1800, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertTrue(targetWeightFastShot.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.QUALIFIED, targetWeightFastShot.reason)

        // 0-bar water catch triggering TARGET_WEIGHT stop before 15s -> REJECTED!
        val zeroBarTargetStop = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = ShotHistory.LEVER_AUTO_CURVE_ID,
                observedMachineElapsedSeconds = 9,
                stopReason = StopReason.TARGET_WEIGHT.name,
                withinPassiveWindow = true,
                points = brewingPoints(9, pressureTenths = 0, flowTenths = 60, beverageEndHundredths = 3000),
                completionWeight = ExtractionScaleReadout.CompletionWeight(3000, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(zeroBarTargetStop.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, zeroBarTargetStop.reason)

        // Localized Chinese terminal reason from MobileService with real pressure
        val chineseReasonStop = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = "factory-v3-001",
                observedMachineElapsedSeconds = 9,
                stopReason = "目标液重停机",
                withinPassiveWindow = true,
                points = brewingPoints(9, pressureTenths = 75, flowTenths = 25, beverageEndHundredths = 850),
                completionWeight = ExtractionScaleReadout.CompletionWeight(850, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertTrue(chineseReasonStop.isRealExtraction)

        // Below 8.0 g target stop before 15s is still rejected as too short
        val tooLightTargetStop = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = ShotHistory.LEVER_AUTO_CURVE_ID,
                observedMachineElapsedSeconds = 9,
                stopReason = StopReason.TARGET_WEIGHT.name,
                withinPassiveWindow = true,
                points = brewingPoints(9, pressureTenths = 75, flowTenths = 20, beverageEndHundredths = 600),
                completionWeight = ExtractionScaleReadout.CompletionWeight(600, ExtractionScaleReadout.Source.BEVERAGE),
            ),
        )
        assertFalse(tooLightTargetStop.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.TOO_SHORT, tooLightTargetStop.reason)

        // Right-lever whitelisted low-pressure recipe (>= 20s and >= 40 mL water, no scale) -> QUALIFIED
        val lowPressureRecipeNoScale = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = "draft-pourover-1",
                observedMachineElapsedSeconds = 22,
                isLowPressureProfile = true,
                withinPassiveWindow = true,
                points = brewingPoints(22, pressureTenths = 5, flowTenths = 30, waterPerSecTenths = 30),
            ),
        )
        assertTrue(lowPressureRecipeNoScale.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.QUALIFIED, lowPressureRecipeNoScale.reason)

        // Right lever auto without scale at 0 bar is rejected as low-pressure rinse
        val rightLeverEmptyFlush = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
                curveId = ShotHistory.LEVER_AUTO_CURVE_ID,
                observedMachineElapsedSeconds = 16,
                withinPassiveWindow = true,
                points = brewingPoints(16, pressureTenths = 0, flowTenths = 45),
            ),
        )
        assertFalse(rightLeverEmptyFlush.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE, rightLeverEmptyFlush.reason)
    }

    @Test
    fun nonEndedStatusesAreAlwaysRejected() {
        for (status in listOf(
            ShotHistory.Status.NOT_STARTED,
            ShotHistory.Status.STARTING,
            ShotHistory.Status.RUNNING,
            ShotHistory.Status.STOP_REQUESTED,
            ShotHistory.Status.UNKNOWN,
        )) {
            val result = RealExtractionClassifier.classify(
                RealExtractionClassifier.Input(
                    status = status,
                    source = RealExtractionClassifier.Source.APP_CURVE,
                    curveId = "factory-v3-001",
                    observedRunning = true,
                    observedMachineElapsedSeconds = 25,
                    points = brewingPoints(25, pressureTenths = 90, flowTenths = 20, beverageEndHundredths = 3600),
                    completionWeight = ExtractionScaleReadout.CompletionWeight(3600, ExtractionScaleReadout.Source.BEVERAGE),
                ),
            )
            assertFalse("Status $status must never auto-deduct", result.isRealExtraction)
            assertEquals(RealExtractionClassifier.Reason.NOT_ENDED, result.reason)
        }
    }

    @Test
    fun inferSourceDistinguishesAppRightLeverAndLeftLever() {
        assertEquals(
            RealExtractionClassifier.Source.LEFT_LEVER_MANUAL,
            RealExtractionClassifier.inferSource(ShotHistory.MANUAL_CURVE_ID, slot = 6, passiveClaimed = true),
        )
        assertEquals(
            RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
            RealExtractionClassifier.inferSource(ShotHistory.LEVER_AUTO_CURVE_ID, slot = 9, passiveClaimed = true),
        )
        assertEquals(
            RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
            RealExtractionClassifier.inferSource("factory-v3-001", slot = 9, passiveClaimed = true),
        )
        assertEquals(
            RealExtractionClassifier.Source.RIGHT_LEVER_AUTO,
            RealExtractionClassifier.inferSource("factory-v3-001", slot = null, passiveClaimed = true),
        )
        assertEquals(
            RealExtractionClassifier.Source.APP_CURVE,
            RealExtractionClassifier.inferSource("factory-v3-001", slot = 7, passiveClaimed = false),
        )
    }
}
