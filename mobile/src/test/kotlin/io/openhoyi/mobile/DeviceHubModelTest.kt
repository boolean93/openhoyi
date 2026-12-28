package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.Settings
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.SleepNowTracker
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceHubModelTest {
    @Test fun legacySettingsRoutesPreserveFirstLevelMachineAndSchedule() {
        assertNull(DeviceHubRouting.hubSectionForSettingsRoute("devices"))
        assertNull(DeviceHubRouting.hubSectionForSettingsRoute("machine"))
        assertNull(DeviceHubRouting.hubSectionForSettingsRoute("schedule"))
        assertNull(DeviceHubRouting.hubSectionForSettingsRoute("maintenance"))
        assertNull(DeviceHubRouting.hubSectionForSettingsRoute("appearance"))
        assertNull(DeviceHubRouting.hubSectionForSettingsRoute("ai"))

        assertEquals(DeviceHubSection.SCALE, DeviceHubRouting.hubSectionForSettingsRoute("scale"))
        assertEquals(DeviceHubSection.LABEL_PRINTER, DeviceHubRouting.hubSectionForSettingsRoute("printer"))
        assertEquals(DeviceHubSection.RECEIPT_PRINTER, DeviceHubRouting.hubSectionForSettingsRoute("receipt"))
        assertEquals(DeviceHubSection.BEANSHELF, DeviceHubRouting.hubSectionForSettingsRoute("sync"))
        assertEquals(DeviceHubSection.OPEN_MCP, DeviceHubRouting.hubSectionForSettingsRoute("mcp"))
    }

    @Test fun initialHubSectionResolvesAliasesAndDefaultsToCoffee() {
        assertEquals(DeviceHubSection.COFFEE, DeviceHubRouting.initialHubSectionForKey("devices"))
        assertEquals(DeviceHubSection.COFFEE, DeviceHubRouting.initialHubSectionForKey("coffee"))
        assertEquals(DeviceHubSection.SCALE, DeviceHubRouting.initialHubSectionForKey("scale"))
        assertEquals(DeviceHubSection.LABEL_PRINTER, DeviceHubRouting.initialHubSectionForKey("label"))
        assertEquals(DeviceHubSection.LABEL_PRINTER, DeviceHubRouting.initialHubSectionForKey("printer"))
        assertEquals(DeviceHubSection.RECEIPT_PRINTER, DeviceHubRouting.initialHubSectionForKey("receipt"))
        assertEquals(DeviceHubSection.BEANSHELF, DeviceHubRouting.initialHubSectionForKey("sync"))
        assertEquals(DeviceHubSection.OPEN_MCP, DeviceHubRouting.initialHubSectionForKey("mcp"))
        assertEquals(DeviceHubSection.COFFEE, DeviceHubRouting.initialHubSectionForKey(null))
        assertEquals(DeviceHubSection.COFFEE, DeviceHubRouting.initialHubSectionForKey("unknown"))
    }

    @Test fun responsiveBreakpointsMatch800DpContract() {
        assertFalse(DeviceHubRouting.usesSplitPane(360))
        assertFalse(DeviceHubRouting.usesSplitPane(799))
        assertTrue(DeviceHubRouting.usesSplitPane(800))
        assertTrue(DeviceHubRouting.usesSplitPane(1280))

        assertEquals(2, DeviceHubRouting.overviewTileColumns(390))
        assertEquals(2, DeviceHubRouting.overviewTileColumns(799))
        assertEquals(4, DeviceHubRouting.overviewTileColumns(800))
        assertEquals(4, DeviceHubRouting.overviewTileColumns(1024))

        assertEquals(280, DeviceHubRouting.masterRailWidthDp(800))
        assertEquals(280, DeviceHubRouting.masterRailWidthDp(899))
        assertEquals(304, DeviceHubRouting.masterRailWidthDp(900))
        assertEquals(304, DeviceHubRouting.masterRailWidthDp(1280))
    }

    @Test fun summaryComputesCountsAttentionAndExtractionLocks() {
        val summary = DeviceHubSummaryCalculator.compute(
            DeviceHubSummaryInput(
                coffeeState = DeviceState.READY,
                scaleState = DeviceState.READY,
                scaleBatteryPercent = 18,
                labelBound = true,
                receiptBound = true,
                beanShelfRunning = true,
                beanShelfPendingPairCount = 1,
                openMcpRunning = true,
                openMcpPendingProposalCount = 2,
                extractionActive = true,
            ),
        )
        assertEquals(2, summary.coreBleOnlineCount)
        assertEquals(2, summary.configuredPrinterCount)
        assertEquals(2, summary.lanRunningCount)
        assertEquals(1, summary.pendingPairCount)
        assertEquals(2, summary.pendingProposalCount)
        assertEquals(DeviceHubSection.OPEN_MCP, summary.lanAttentionTarget)
        assertTrue(summary.scaleLowBattery)
        assertTrue(summary.bleActionsLocked)
        assertTrue(summary.printerActionsLocked)
    }

    @Test fun summaryTargetsBeanShelfWhenBeanShelfHasPendingPairAndNoMcpPending() {
        val summary = DeviceHubSummaryCalculator.compute(
            DeviceHubSummaryInput(
                coffeeState = DeviceState.DISCONNECTED,
                scaleState = DeviceState.CONNECTING,
                scaleBatteryPercent = 85,
                labelBound = false,
                receiptBound = true,
                beanShelfRunning = true,
                beanShelfPendingPairCount = 1,
                openMcpRunning = false,
                extractionActive = false,
            ),
        )
        assertEquals(0, summary.coreBleOnlineCount)
        assertEquals(1, summary.configuredPrinterCount)
        assertEquals(1, summary.lanRunningCount)
        assertEquals(DeviceHubSection.BEANSHELF, summary.lanAttentionTarget)
        assertFalse(summary.scaleLowBattery)
        assertFalse(summary.bleActionsLocked)
        assertFalse(summary.printerActionsLocked)
    }

    @Test fun autoConnectPreferencesExposeCoffeeAndScaleKeysAndManualOverride() {
        assertEquals("coffeeAutoEnabled", DeviceAutoConnectPreferences.keyFor(DeviceRole.COFFEE))
        assertEquals("scaleAutoEnabled", DeviceAutoConnectPreferences.keyFor(DeviceRole.BOOKOO))

        val store = mutableMapOf<String, Boolean>()
        val read: (String, Boolean) -> Boolean = { key, default -> store[key] ?: default }

        assertTrue(DeviceAutoConnectPreferences.isEnabled(read, DeviceRole.COFFEE))
        assertTrue(DeviceAutoConnectPreferences.isEnabled(read, DeviceRole.BOOKOO))

        store["coffeeAutoEnabled"] = false
        assertFalse(DeviceAutoConnectPreferences.isEnabled(read, DeviceRole.COFFEE))
        assertTrue(DeviceAutoConnectPreferences.isEnabled(read, DeviceRole.BOOKOO))

        store["coffeeAutoEnabled"] = true
        assertFalse(DeviceAutoConnectPreferences.isEnabled(read, DeviceRole.COFFEE, manualRealBleExistingId = true))
    }

    @Test fun thermalReceiptPreferencesAndTestReceiptFactoryHonorOptions() {
        val map = mutableMapOf<String, String?>()
        val prefs = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = map[key]
            override fun write(values: Map<String, String?>): Boolean {
                values.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
        })

        val saved = ShotPrintOptions(
            paper = ThermalPaperSpec.PAPER_58MM,
            shopSignature = "HOYI LAB",
            includeBeanFlavor = true,
            includeNotes = false,
            includeRecipeInfo = true,
            compactPriority = CompactTextPriority.RECIPE_INFO,
            autoCut = false,
            printerAddress = "AA:BB:CC:DD:EE:FF",
            printerName = "GP-58MB",
        )
        assertTrue(prefs.save(saved))
        val restored = prefs.current()
        assertEquals(saved, restored)

        val model = ShotPrintTestReceiptFactory.buildTestModel(restored, nowMs = 1_700_000_000_000L)
        assertEquals("HOYI LAB", model.shopSignature)
        assertEquals(CompactTextPriority.RECIPE_INFO, model.compactPriority)
        assertTrue(model.hasChartSamples)
        assertEquals("Floral · Citrus · Honey", model.beanFlavor)
        assertNull(model.tastingNote)
    }

    @Test fun sectionsUseTwoHumanGroups() {
        assertEquals(
            listOf(
                DeviceHubSection.COFFEE,
                DeviceHubSection.SCALE,
                DeviceHubSection.LABEL_PRINTER,
                DeviceHubSection.RECEIPT_PRINTER,
            ),
            DeviceHubSection.entries.filter { it.group == DeviceHubGroup.DEVICES },
        )
        assertEquals(
            listOf(DeviceHubSection.BEANSHELF, DeviceHubSection.OPEN_MCP),
            DeviceHubSection.entries.filter { it.group == DeviceHubGroup.LAN_LINKS },
        )
    }

    @Test fun v3ReceiptTestPrintDisabledWhenUnboundExtractingOrPrinting() {
        assertFalse(DeviceHubV3Policy.receiptTestPrintEnabled(extractionActive = false, printerAddress = null, printing = false))
        assertFalse(DeviceHubV3Policy.receiptTestPrintEnabled(extractionActive = false, printerAddress = "   ", printing = false))
        assertFalse(DeviceHubV3Policy.receiptTestPrintEnabled(extractionActive = true, printerAddress = "AA:BB:CC:DD:EE:FF", printing = false))
        assertFalse(DeviceHubV3Policy.receiptTestPrintEnabled(extractionActive = false, printerAddress = "AA:BB:CC:DD:EE:FF", printing = true))
        assertTrue(DeviceHubV3Policy.receiptTestPrintEnabled(extractionActive = false, printerAddress = "AA:BB:CC:DD:EE:FF", printing = false))
    }

    @Test fun v3ScaleSummaryKindReflectsCapabilityGapsHonestly() {
        assertEquals(DeviceHubV3Policy.ScaleSummaryKind.UNBOUND, DeviceHubV3Policy.scaleSummaryKind(null))
        assertEquals(
            DeviceHubV3Policy.ScaleSummaryKind.FULL,
            DeviceHubV3Policy.scaleSummaryKind(
                ScaleCapabilities(weight = true, tare = true, automaticTare = true, validatedWeightControl = true),
            ),
        )
        assertEquals(
            DeviceHubV3Policy.ScaleSummaryKind.MANUAL_STOP,
            DeviceHubV3Policy.scaleSummaryKind(
                ScaleCapabilities(weight = true, tare = true, automaticTare = false, protocolSupportedWeightControl = true),
            ),
        )
        assertEquals(
            DeviceHubV3Policy.ScaleSummaryKind.TARE_ONLY,
            DeviceHubV3Policy.scaleSummaryKind(
                ScaleCapabilities(weight = true, tare = true, automaticTare = false, validatedWeightControl = false),
            ),
        )
        assertEquals(
            DeviceHubV3Policy.ScaleSummaryKind.SOFTWARE_TARE,
            DeviceHubV3Policy.scaleSummaryKind(
                ScaleCapabilities(weight = true, tare = false, softwareTare = true, unitVerified = false),
            ),
        )
        assertEquals(
            DeviceHubV3Policy.ScaleSummaryKind.READ_ONLY,
            DeviceHubV3Policy.scaleSummaryKind(
                ScaleCapabilities(weight = true, tare = false, automaticTare = false, validatedWeightControl = false),
            ),
        )
    }

    @Test fun labelPrinterActionPolicyLocksUnbindAndAllPrintControlsDuringExtraction() {
        val lockedBound = LabelPrinterActionPolicy.evaluate(
            extractionActive = true,
            connecting = false,
            isBound = true,
        )
        assertFalse(lockedBound.primaryEnabled)
        assertFalse(lockedBound.rebindEnabled)
        assertFalse(lockedBound.unbindEnabled)
        assertFalse(lockedBound.selfTestEnabled)

        val idleBound = LabelPrinterActionPolicy.evaluate(
            extractionActive = false,
            connecting = false,
            isBound = true,
        )
        assertTrue(idleBound.primaryEnabled)
        assertTrue(idleBound.rebindEnabled)
        assertTrue(idleBound.unbindEnabled)
        assertTrue(idleBound.selfTestEnabled)

        val connectingBound = LabelPrinterActionPolicy.evaluate(
            extractionActive = false,
            connecting = true,
            isBound = true,
        )
        assertFalse(connectingBound.primaryEnabled)
        assertTrue(connectingBound.rebindEnabled)
        assertTrue(connectingBound.unbindEnabled)
        assertTrue(connectingBound.selfTestEnabled)

        val idleUnbound = LabelPrinterActionPolicy.evaluate(
            extractionActive = false,
            connecting = false,
            isBound = false,
        )
        assertTrue(idleUnbound.primaryEnabled)
        assertFalse(idleUnbound.rebindEnabled)
        assertFalse(idleUnbound.unbindEnabled)
        assertTrue(idleUnbound.selfTestEnabled)
    }

    @Test fun topBarScanActionAlwaysVisibleAndHonorsExtractionGate() {
        val idle = DeviceHubV3Policy.topBarScanAction(bleActionsAllowed = true)
        assertTrue(idle.visible)
        assertTrue(idle.enabled)

        val extracting = DeviceHubV3Policy.topBarScanAction(bleActionsAllowed = false)
        assertTrue(extracting.visible)
        assertFalse(extracting.enabled)
    }

    @Test fun coffeeDisplayStateAlignsWithSleepAndConnectionState() {
        assertEquals(
            DeviceHubV3Policy.CoffeeDisplayState.NOT_READY,
            DeviceHubV3Policy.coffeeDisplayState(
                coffeeState = DeviceState.DISCONNECTED,
                sleepNowState = SleepNowTracker.State.CONFIRMED,
                freshSleepRaw = null,
                lastSleepRaw = 1,
            ),
        )
        assertEquals(
            DeviceHubV3Policy.CoffeeDisplayState.CONNECTED,
            DeviceHubV3Policy.coffeeDisplayState(
                coffeeState = DeviceState.READY,
                sleepNowState = SleepNowTracker.State.IDLE,
                freshSleepRaw = 0,
                lastSleepRaw = 0,
            ),
        )
        assertEquals(
            DeviceHubV3Policy.CoffeeDisplayState.ENTERING_SLEEP,
            DeviceHubV3Policy.coffeeDisplayState(
                coffeeState = DeviceState.READY,
                sleepNowState = SleepNowTracker.State.WAITING_ASLEEP,
                freshSleepRaw = 0,
                lastSleepRaw = 0,
            ),
        )
        assertEquals(
            DeviceHubV3Policy.CoffeeDisplayState.ASLEEP,
            DeviceHubV3Policy.coffeeDisplayState(
                coffeeState = DeviceState.READY,
                sleepNowState = SleepNowTracker.State.IDLE,
                freshSleepRaw = 1,
                lastSleepRaw = 1,
            ),
        )
        assertEquals(
            DeviceHubV3Policy.CoffeeDisplayState.ASLEEP,
            DeviceHubV3Policy.coffeeDisplayState(
                coffeeState = DeviceState.READY,
                sleepNowState = SleepNowTracker.State.CONFIRMED,
                freshSleepRaw = null,
                lastSleepRaw = 1,
            ),
        )
        assertEquals(
            DeviceHubV3Policy.CoffeeDisplayState.CONNECTED,
            DeviceHubV3Policy.coffeeDisplayState(
                coffeeState = DeviceState.READY,
                sleepNowState = SleepNowTracker.State.CONFIRMED,
                freshSleepRaw = 0,
                lastSleepRaw = 0,
            ),
        )
    }

    @Test fun topBarUsesAlwaysVisibleScanEntryAndVectorOverflowIcon() {
        val hubSource = File("src/main/kotlin/io/openhoyi/mobile/DeviceHubActivity.kt").readText()
        val topBarBlock = hubSource.substringAfter("private fun buildTopBar(): LinearLayout {")
            .substringBefore("private fun applyTopScanStyle(")
        assertTrue(topBarBlock.contains("device-hub/action/scan"))
        assertTrue(topBarBlock.contains("openBleScanDialog(null)"))
        assertTrue(topBarBlock.contains("device-hub/action/more"))
        assertTrue(topBarBlock.contains("R.drawable.ic_more_vert"))
        assertFalse(topBarBlock.contains("text = \"···\""))

        val vectorFile = File("src/main/res/drawable/ic_more_vert.xml")
        assertTrue(vectorFile.isFile)
        val vectorXml = vectorFile.readText()
        assertTrue(vectorXml.contains("android:width=\"24dp\""))
        assertTrue(vectorXml.contains("android:height=\"24dp\""))

        val metrics = DeviceHubV3Policy.topBarScanPillPaddingDp
        val legalWeights = setOf(300, 400, 500, 550, 700)
        assertEquals(48, metrics.touchHeightDp)
        assertEquals(34, metrics.visualHeightDp)
        assertEquals(17, metrics.radiusDp)
        assertEquals(12, metrics.startDp)
        assertEquals(14, metrics.endDp)
        assertEquals(7, metrics.verticalDp)
        assertEquals(14, metrics.iconSizeDp)
        assertEquals(4, metrics.marginEndDp)
        assertTrue(metrics.textWeight in legalWeights)

        val scanStyleBlock = hubSource.substringAfter("private fun applyTopScanStyle(photo: Boolean) {")
            .substringBefore("/** Frameless 2-group left rail")
        assertTrue(scanStyleBlock.contains("DeviceHubChrome.applyTopBarScanButtonStyle("))
        assertFalse(hubSource.contains("topScanBtn.alpha"))

        val panesSource = File("src/main/kotlin/io/openhoyi/mobile/DeviceHubDetailPanes.kt").readText()
        val topScanFn = panesSource.substringAfter("fun applyTopBarScanButtonStyle(")
            .substringBefore("fun cleanCard(")
        val bgAssignIndex = topScanFn.indexOf("button.background =")
        val paddingAssignIndex = topScanFn.indexOf("button.setPaddingRelative(")
        assertTrue(bgAssignIndex >= 0)
        assertTrue(paddingAssignIndex > bgAssignIndex)

        // Scheme B button family specs: 36dp/34dp visual heights, 48dp touch, 1px hairline stroke, legal weights
        assertEquals(1, DeviceHubV3Policy.STROKE_WIDTH_PX)
        assertEquals(8, DeviceHubV3Policy.ACTION_GROUP_GAP_DP)
        assertEquals(18, DeviceHubV3Policy.PARAMS_CARD_PADDING_H_DP)
        assertEquals(4, DeviceHubV3Policy.PARAMS_CARD_PADDING_V_DP)
        assertEquals(36, DeviceHubV3Policy.PARAMS_COLUMN_GAP_DP)
        assertEquals(14, DeviceHubV3Policy.PARAMS_GROUP_TOP_DP)
        assertEquals(6, DeviceHubV3Policy.PARAMS_GROUP_BOTTOM_DP)

        val primary = DeviceHubV3Policy.primaryButtonSpec
        assertEquals(48, primary.touchHeightDp)
        assertEquals(36, primary.visualHeightDp)
        assertEquals(10, primary.radiusDp)
        assertEquals(16, primary.paddingHDp)
        assertEquals(0, primary.strokePx)
        assertTrue(primary.textWeight in legalWeights)

        val secondary = DeviceHubV3Policy.secondaryButtonSpec
        assertEquals(48, secondary.touchHeightDp)
        assertEquals(36, secondary.visualHeightDp)
        assertEquals(10, secondary.radiusDp)
        assertEquals(14, secondary.paddingHDp)
        assertEquals(1, secondary.strokePx)
        assertTrue(secondary.textWeight in legalWeights)

        val cardSecondary = DeviceHubV3Policy.cardSecondaryButtonSpec
        assertEquals(48, cardSecondary.touchHeightDp)
        assertEquals(34, cardSecondary.visualHeightDp)
        assertEquals(9, cardSecondary.radiusDp)
        assertEquals(13, cardSecondary.paddingHDp)
        assertEquals(1, cardSecondary.strokePx)
        assertTrue(cardSecondary.textWeight in legalWeights)

        val ghost = DeviceHubV3Policy.ghostButtonSpec
        assertEquals(48, ghost.touchHeightDp)
        assertEquals(36, ghost.visualHeightDp)
        assertEquals(10, ghost.radiusDp)
        assertEquals(12, ghost.paddingHDp)
        assertEquals(0, ghost.strokePx)
        assertEquals(500, ghost.textWeight)
        assertTrue(ghost.textWeight in legalWeights)
    }

    @Test fun coffeeReadbackSnapshotGroupsFieldsWithoutDuplicatingHeroOrMaintenance() {
        assertNull(DeviceHubV3Policy.coffeeReadbackSnapshot(null))

        // Firmware 1.1.3 (< 1.1.4) omits filterInstalled
        val v113 = Settings(
            firmwareMajor = 1,
            firmwareMinor = 1,
            firmwarePatch = 3,
            flags = 0x20 or 0x10 or 0x01, // brewHeating + steamHeating + sleepSchedule, tank, pressure constant, cafe, light off
            brewTemperatureC = 93,
            brewCompensationTenthsC = 5,
            steamTemperatureC = 120,
            standbyMinutes = 30,
            standbyTemperatureC = 80,
            cupCount = 42,
            filterFlags = 0x02,
            raw = ByteFrame(ByteArray(13)),
        )
        val snap113 = DeviceHubV3Policy.coffeeReadbackSnapshot(v113)!!
        assertNull(snap113.filterInstalled)
        assertEquals(
            listOf(
                DeviceHubV3Policy.CoffeeParamGroupKey.TEMPERATURE_HEATING,
                DeviceHubV3Policy.CoffeeParamGroupKey.WATER_MODE,
                DeviceHubV3Policy.CoffeeParamGroupKey.SLEEP_STANDBY,
            ),
            snap113.groups.map { it.key },
        )
        val allEntries = snap113.groups.flatMap { it.items }.associate { it.key to it.value }
        assertEquals(12, allEntries.size)
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.Celsius(93), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.BREW_TEMP])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.TenthsCelsius(5), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.BREW_COMPENSATION])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.Celsius(120), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.STEAM_TEMP])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.Toggle(true), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.BREW_HEATING])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.Toggle(true), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.STEAM_HEATING])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.WaterSupply(false), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.WATER_SUPPLY])
        assertEquals(
            DeviceHubV3Policy.CoffeeParamValue.LeverMode(DeviceHubV3Policy.CoffeeLeverModeValue.PRESSURE_CONSTANT),
            allEntries[DeviceHubV3Policy.CoffeeParamItemKey.LEVER_MODE],
        )
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.RunMode(false), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.RUN_MODE])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.Toggle(false), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.LIGHTING])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.Toggle(true), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.SLEEP_SCHEDULE])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.StandbyMinutes(30), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.STANDBY_DELAY])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.Celsius(80), allEntries[DeviceHubV3Policy.CoffeeParamItemKey.STANDBY_TEMP])

        // Firmware 1.1.4+ reports filterInstalled and flow-fast + piped + studio + lighting
        val v114 = v113.copy(
            firmwarePatch = 4,
            flags = 0x80 or 0x40 or 0x08 or 0x04 or 0x02,
            filterFlags = 0x02,
        )
        val snap114 = DeviceHubV3Policy.coffeeReadbackSnapshot(v114)!!
        assertEquals(true, snap114.filterInstalled)
        val entries114 = snap114.groups.flatMap { it.items }.associate { it.key to it.value }
        assertEquals(
            DeviceHubV3Policy.CoffeeParamValue.LeverMode(DeviceHubV3Policy.CoffeeLeverModeValue.FLOW_FAST),
            entries114[DeviceHubV3Policy.CoffeeParamItemKey.LEVER_MODE],
        )
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.WaterSupply(true), entries114[DeviceHubV3Policy.CoffeeParamItemKey.WATER_SUPPLY])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.RunMode(true), entries114[DeviceHubV3Policy.CoffeeParamItemKey.RUN_MODE])
        assertEquals(DeviceHubV3Policy.CoffeeParamValue.Toggle(true), entries114[DeviceHubV3Policy.CoffeeParamItemKey.LIGHTING])
    }

    @Test fun coffeeDetailPaneRemovesRawDiagnosticsModalAndDuplicateFirmwareRow() {
        val panesSource = File("src/main/kotlin/io/openhoyi/mobile/DeviceHubDetailPanes.kt").readText()
        assertFalse(panesSource.contains("showRawDiagnosticsDialog"))
        assertFalse(panesSource.contains("device-hub/coffee/readback-toggle"))
        assertFalse(panesSource.contains("device-hub/coffee/raw-readback"))
        assertFalse(panesSource.contains("device-hub/coffee/firmware-row"))
        assertTrue(panesSource.contains("device-hub/coffee/params-card"))
        assertTrue(panesSource.contains("device-hub/coffee/filter-row"))
    }
}
