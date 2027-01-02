package io.openhoyi.mobile

import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.UUID

class UxAuditBatch1Test {
    @Test
    fun appearanceNativeOverlayUsesMonochromeInStudioAndPaletteInClassic() {
        val monochrome = AppAppearance(dark = false, palette = AppThemePalette.SEA_SALT, interfaceStyle = AppInterfaceStyle.STUDIO)
        assertEquals(R.style.MobilePaletteMonochrome, monochrome.resolvedNativeOverlay())

        val classic = AppAppearance(dark = false, palette = AppThemePalette.SEA_SALT, interfaceStyle = AppInterfaceStyle.CLASSIC)
        assertEquals(R.style.MobilePaletteSeaSalt, classic.resolvedNativeOverlay())
    }

    @Test
    fun brewFeedbackPreferenceMigrationPreservesLegacyOptInAndDefaultsFreshToCardOnAudioOff() {
        val fresh = BrewFeedbackPreferenceMigration.resolve(
            hasLegacyKey = false, legacyEnabled = false,
            hasCardKey = false, storedCardEnabled = true,
            hasAudioKey = false, storedAudioEnabled = false,
        )
        assertTrue(fresh.cardEnabled)
        assertFalse(fresh.audioEnabled)

        val legacyOn = BrewFeedbackPreferenceMigration.resolve(
            hasLegacyKey = true, legacyEnabled = true,
            hasCardKey = false, storedCardEnabled = true,
            hasAudioKey = false, storedAudioEnabled = false,
        )
        assertTrue(legacyOn.cardEnabled)
        assertTrue(legacyOn.audioEnabled)

        val legacyOff = BrewFeedbackPreferenceMigration.resolve(
            hasLegacyKey = true, legacyEnabled = false,
            hasCardKey = false, storedCardEnabled = true,
            hasAudioKey = false, storedAudioEnabled = false,
        )
        assertFalse(legacyOff.cardEnabled)
        assertFalse(legacyOff.audioEnabled)

        val explicitSplit = BrewFeedbackPreferenceMigration.resolve(
            hasLegacyKey = true, legacyEnabled = true,
            hasCardKey = true, storedCardEnabled = true,
            hasAudioKey = true, storedAudioEnabled = false,
        )
        assertTrue(explicitSplit.cardEnabled)
        assertFalse(explicitSplit.audioEnabled)
    }

    @Test
    fun brewFeedbackCompletionAllowsNonBlockingC16TailWaterWarning() {
        val c16TailWaterBit = 1 shl 14
        assertTrue(
            BrewFeedbackCompletion.allowed(
                observedEnd = true,
                coffeeState = DeviceState.READY,
                alarmBits = c16TailWaterBit,
                stopReason = StopReason.STAGE_COMPLETE,
            ),
        )
        // Blocking hardware alarm (e.g., C1 bit 0) combined with C16 still blocks.
        assertFalse(
            BrewFeedbackCompletion.allowed(
                observedEnd = true,
                coffeeState = DeviceState.READY,
                alarmBits = c16TailWaterBit or 1,
                stopReason = StopReason.STAGE_COMPLETE,
            ),
        )
    }

    @Test
    fun extractionScaleTarePolicyEnforcesVerifiedCapabilitiesAndStateGates() {
        val verifiedHw = ScaleCapabilities(tare = true, softwareTare = false, unitVerified = true)
        val verifiedSw = ScaleCapabilities(tare = false, softwareTare = true, unitVerified = true)
        val unverifiedSw = ScaleCapabilities(tare = false, softwareTare = true, unitVerified = false)
        val readOnly = ScaleCapabilities(tare = false, softwareTare = false, unitVerified = true)

        assertTrue(ExtractionScaleTarePolicy.hasVerifiedTareCapability(verifiedHw))
        assertTrue(ExtractionScaleTarePolicy.hasVerifiedTareCapability(verifiedSw))
        assertFalse(ExtractionScaleTarePolicy.hasVerifiedTareCapability(unverifiedSw))
        assertFalse(ExtractionScaleTarePolicy.hasVerifiedTareCapability(readOnly))

        // Idle + verified tare => allowed
        assertTrue(
            ExtractionScaleTarePolicy.isAllowed(
                scaleState = DeviceState.READY,
                capabilities = verifiedHw,
                shotState = ExtractionState.IDLE,
                manualShotActive = false,
                scalePreflight = false,
                rightLeverAutoActive = false,
                scaleWeightControlActive = false,
                tareBusy = false,
            ),
        )
        // Pure manual lever (NOT stop-by-weight protected) + verified tare => allowed
        assertTrue(
            ExtractionScaleTarePolicy.isAllowed(
                scaleState = DeviceState.READY,
                capabilities = verifiedSw,
                shotState = ExtractionState.IDLE,
                manualShotActive = true,
                scalePreflight = false,
                rightLeverAutoActive = false,
                scaleWeightControlActive = false,
                tareBusy = false,
            ),
        )
        // Stop-by-weight protection or active app shot => blocked
        assertFalse(
            ExtractionScaleTarePolicy.isAllowed(
                scaleState = DeviceState.READY,
                capabilities = verifiedHw,
                shotState = ExtractionState.RUNNING,
                manualShotActive = false,
                scalePreflight = false,
                rightLeverAutoActive = false,
                scaleWeightControlActive = false,
                tareBusy = false,
            ),
        )
        assertFalse(
            ExtractionScaleTarePolicy.isAllowed(
                scaleState = DeviceState.READY,
                capabilities = verifiedHw,
                shotState = ExtractionState.IDLE,
                manualShotActive = true,
                scalePreflight = false,
                rightLeverAutoActive = false,
                scaleWeightControlActive = true,
                tareBusy = false,
            ),
        )
        // Unverified scale => blocked even when idle
        assertFalse(
            ExtractionScaleTarePolicy.isAllowed(
                scaleState = DeviceState.READY,
                capabilities = unverifiedSw,
                shotState = ExtractionState.IDLE,
                manualShotActive = false,
                scalePreflight = false,
                rightLeverAutoActive = false,
                scaleWeightControlActive = false,
                tareBusy = false,
            ),
        )
    }

    @Test
    fun aiSessionCodecPersistsCommittedAndUndoneProposalStatesWithBackwardCompat() {
        val epoch = UUID.randomUUID().toString()
        val session = AiSession(
            epoch = epoch,
            lines = emptyList(),
            protocol = AiProtocolHistory.empty(),
            draft = "",
            usage = AiUsageSnapshot(),
            committedActionFingerprints = setOf("fp-committed-1", "fp-committed-2"),
            undoneActionFingerprints = setOf("fp-undone-1"),
        )
        val encoded = AiSessionCodec.encode(session)
        val json = encoded.toString(Charsets.UTF_8)
        assertTrue(json.contains("\"schema\":10"))
        val restored = AiSessionCodec.decode(encoded)
        assertEquals(setOf("fp-committed-1", "fp-committed-2"), restored.committedActionFingerprints)
        assertEquals(setOf("fp-undone-1"), restored.undoneActionFingerprints)

        // Empty action states stay on legacy schema 6 for full backward compatibility.
        val plain = AiSession(epoch, emptyList(), AiProtocolHistory.empty(), "", AiUsageSnapshot())
        assertTrue(AiSessionCodec.encode(plain).toString(Charsets.UTF_8).contains("\"schema\":6"))
    }

    @Test
    fun unsavedFormGuardDetectsDirtyChanges() {
        val initial = UnsavedFormGuard.fingerprint(listOf("bean-1", "18.0", "balanced"))
        assertFalse(UnsavedFormGuard.isDirty(initial, UnsavedFormGuard.fingerprint(listOf("bean-1", "18.0", "balanced"))))
        assertTrue(UnsavedFormGuard.isDirty(initial, UnsavedFormGuard.fingerprint(listOf("bean-1", "18.5", "balanced"))))
        assertFalse(UnsavedFormGuard.isDirty(null, initial))
    }

    @Test
    fun sequenceStepEditorUpdatesWaterFlowAndTempWithinBounds() {
        val doc = CustomCurveDocument(
            id = "draft-step-test",
            name = "Bloom",
            temperatureC = 92,
            targetHundredthsGram = 0,
            controlMode = CustomCurveDocument.ControlMode.FLOW,
            stages = listOf(
                CustomCurveDocument.Stage(30, 200),
                CustomCurveDocument.Stage(30, 200),
            ),
            totalWaterLimitMl = 40,
        )
        val moreWater = SequenceStepEditorHelper.updateWaterMl(doc, 60)
        assertEquals(60, moreWater.totalWaterLimitMl)
        assertEquals(600, moreWater.stages.sumOf { it.waterTenthsMl })

        val fasterFlow = SequenceStepEditorHelper.updatePrimaryTargetTenths(doc, 45)
        assertTrue(fasterFlow.stages.all { it.target == 45 })

        val hotter = SequenceStepEditorHelper.updateTemperatureC(doc, 96)
        assertEquals(96, hotter.temperatureC)
    }

    @Test
    fun deviceHubPrinterTileAndScaleCooldownAndHomeOfflinePoliciesWork() {
        assertEquals(
            DeviceHubSection.RECEIPT_PRINTER,
            DeviceHubPrinterTilePolicy.targetSection(labelBound = false, receiptBound = true),
        )
        assertEquals(
            DeviceHubSection.LABEL_PRINTER,
            DeviceHubPrinterTilePolicy.targetSection(labelBound = true, receiptBound = true),
        )
        assertEquals(
            DeviceHubSection.LABEL_PRINTER,
            DeviceHubPrinterTilePolicy.targetSection(labelBound = false, receiptBound = false),
        )

        assertEquals("5:00", ScaleCooldownPresentation.formatRemaining(300_000L))
        assertEquals("0:05", ScaleCooldownPresentation.formatRemaining(4_200L))
        assertTrue(ScaleCooldownPresentation.shouldShowReconnectPrimary(DeviceState.DISCONNECTED, hasRememberedScale = true))
        assertFalse(ScaleCooldownPresentation.shouldShowReconnectPrimary(DeviceState.READY, hasRememberedScale = true))

        assertEquals("OpenHOYI  [离线]", NavHomeWordmark.homeBadgeText(online = false, studioRunMode = true, railNavigation = false, offlineLabel = "离线"))
        assertEquals("[Offline]", NavHomeWordmark.homeBadgeText(online = false, studioRunMode = true, railNavigation = true, offlineLabel = "Offline"))
        assertEquals("OpenHOYI  [Studio]", NavHomeWordmark.homeBadgeText(online = true, studioRunMode = true, railNavigation = false, offlineLabel = "离线"))

        assertTrue(
            HomeReconnectBannerPolicy.shouldShowReturningReconnectBar(
                coffeeState = DeviceState.DISCONNECTED,
                hasConnectedCoffeeBefore = true,
                shotActive = false,
                manualShotActive = false,
                hasRecoveryUi = false,
            ),
        )
        assertFalse(
            HomeReconnectBannerPolicy.shouldShowReturningReconnectBar(
                coffeeState = DeviceState.DISCONNECTED,
                hasConnectedCoffeeBefore = false,
                shotActive = false,
                manualShotActive = false,
                hasRecoveryUi = false,
            ),
        )
    }

    @Test
    fun backPressExitPolicyRequiresSecondPressWithinWindow() {
        val policy = BackPressExitPolicy(windowMs = 2_000L)
        assertFalse(policy.onBackPressed(1_000L))
        assertTrue(policy.onBackPressed(2_500L))
        // After exit triggered, state resets.
        assertFalse(policy.onBackPressed(2_600L))
        // After window expires, does not exit on single press.
        assertFalse(policy.onBackPressed(5_000L))
        assertTrue(policy.onBackPressed(6_900L))
    }

    @Test
    fun defaultDoseStepPolicyClampsToHalfGramIncrements() {
        assertEquals(18_500L, DefaultDoseStepPolicy.step(18_000L, +500L, 100_000L))
        assertEquals(17_500L, DefaultDoseStepPolicy.step(18_000L, -500L, 100_000L))
        assertEquals(500L, DefaultDoseStepPolicy.step(500L, -500L, 100_000L))
    }

    @Test
    fun labelRestingDaysUsesEffectiveRoastedDate() {
        val today = LocalDate.of(2027, 1, 10)
        assertEquals(7L, BeanJarLabelModel.computeRestingDays(LocalDate.of(2027, 1, 3), today))
        assertEquals(null, BeanJarLabelModel.computeRestingDays(null, today))
    }

    @Test
    fun aiCurveDiagramColorsFollowUnitStrictly() {
        val pressureColor = 0xFF112233.toInt()
        val flowColor = 0xFF445566.toInt()
        assertEquals(pressureColor, AiCurveRecipeDiagramColors.stageColor(CurveStageParameters.Unit.PRESSURE_BAR, pressureColor, flowColor))
        assertEquals(flowColor, AiCurveRecipeDiagramColors.stageColor(CurveStageParameters.Unit.FLOW_ML_PER_SECOND, pressureColor, flowColor))
    }

    @Test
    fun chartGesturePolicyRequiresHorizontalDominanceOverTouchSlop() {
        val slop = 24
        // Sub-slop movement never starts scrub or yields.
        assertFalse(ChartGesturePolicy.shouldStartHorizontalScrub(10f, 5f, slop))
        assertFalse(ChartGesturePolicy.shouldYieldVerticalScroll(10f, 5f, slop))
        // Vertical scroll clearly yields to parent ScrollView.
        assertFalse(ChartGesturePolicy.shouldStartHorizontalScrub(20f, 40f, slop))
        assertTrue(ChartGesturePolicy.shouldYieldVerticalScroll(20f, 40f, slop))
        // Diagonal 45-degree swipe yields to vertical scroll rather than trapping ScrollView.
        assertFalse(ChartGesturePolicy.shouldStartHorizontalScrub(30f, 30f, slop))
        assertTrue(ChartGesturePolicy.shouldYieldVerticalScroll(30f, 30f, slop))
        // Unambiguous horizontal drag claims scrubbing.
        assertTrue(ChartGesturePolicy.shouldStartHorizontalScrub(40f, 15f, slop))
        assertFalse(ChartGesturePolicy.shouldYieldVerticalScroll(40f, 15f, slop))
    }
}
