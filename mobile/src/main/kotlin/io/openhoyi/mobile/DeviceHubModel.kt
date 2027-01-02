package io.openhoyi.mobile

import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.Settings
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.SleepNowTracker

/** v3 two-group human taxonomy for the Devices & Links workbench. */
internal enum class DeviceHubGroup {
    DEVICES,
    LAN_LINKS,
}

internal enum class DeviceHubSection(val key: String, val group: DeviceHubGroup) {
    COFFEE("coffee", DeviceHubGroup.DEVICES),
    SCALE("scale", DeviceHubGroup.DEVICES),
    LABEL_PRINTER("label", DeviceHubGroup.DEVICES),
    RECEIPT_PRINTER("receipt", DeviceHubGroup.DEVICES),
    BEANSHELF("beanshelf", DeviceHubGroup.LAN_LINKS),
    OPEN_MCP("mcp", DeviceHubGroup.LAN_LINKS);

    companion object {
        fun fromKey(key: String?): DeviceHubSection? =
            entries.firstOrNull { it.key == key }
    }
}

/**
 * Compatibility routing and responsive layout rules for Devices & Links.
 *
 * Cross-page compatibility guarantees:
 * - `"machine"` and `"schedule"` stay first-level in `AppSettingsFragment`.
 * - `"devices"` anchors the compact Devices & Links strip card at the top of `AppSettingsFragment`.
 * - `"scale"`, `"printer"`, `"receipt"`, `"sync"`, `"mcp"` open `DeviceHubActivity` at the matching pane.
 */
internal object DeviceHubRouting {
    const val SPLIT_BREAKPOINT_DP = 800
    const val WIDE_SPLIT_BREAKPOINT_DP = 900
    const val MASTER_RAIL_WIDTH_DP = 280
    const val WIDE_MASTER_RAIL_WIDTH_DP = 304

    fun hubSectionForSettingsRoute(key: String): DeviceHubSection? = when (key) {
        "scale" -> DeviceHubSection.SCALE
        "printer", "label" -> DeviceHubSection.LABEL_PRINTER
        "receipt" -> DeviceHubSection.RECEIPT_PRINTER
        "sync", "beanshelf" -> DeviceHubSection.BEANSHELF
        "mcp" -> DeviceHubSection.OPEN_MCP
        else -> null
    }

    fun initialHubSectionForKey(key: String?): DeviceHubSection = when (key) {
        "devices", "coffee" -> DeviceHubSection.COFFEE
        "scale" -> DeviceHubSection.SCALE
        "printer", "label" -> DeviceHubSection.LABEL_PRINTER
        "receipt" -> DeviceHubSection.RECEIPT_PRINTER
        "sync", "beanshelf" -> DeviceHubSection.BEANSHELF
        "mcp" -> DeviceHubSection.OPEN_MCP
        else -> DeviceHubSection.COFFEE
    }

    fun usesSplitPane(usableWidthDp: Int): Boolean = usableWidthDp >= SPLIT_BREAKPOINT_DP

    fun masterRailWidthDp(usableWidthDp: Int): Int =
        if (usableWidthDp >= WIDE_SPLIT_BREAKPOINT_DP) WIDE_MASTER_RAIL_WIDTH_DP else MASTER_RAIL_WIDTH_DP

    fun overviewTileColumns(usableWidthDp: Int): Int =
        if (usableWidthDp >= SPLIT_BREAKPOINT_DP) 4 else 2

    fun scaleProtocolDisplayName(protocolId: String?): String? = when (protocolId) {
        "bookoo" -> "Bookoo"
        "bookoo-ultra-legacy" -> "Bookoo Ultra"
        "felicita-ascii-legacy", "felicita-ascii-read-only" -> "Felicita"
        "timemore-dot" -> "Timemore DOT"
        "timemore-basic-link" -> "Timemore Basic 3"
        "timemore-esp" -> "Timemore ESP"
        "timemore-legacy-read-only" -> "Timemore Legacy"
        "acaia-ap-legacy" -> "Acaia Pearl/Lunar"
        "acaia-a-legacy" -> "Acaia"
        "difluid-ee-legacy" -> "DiFluid"
        "difluid-dd-legacy" -> "DiFluid Ti"
        null, "" -> null
        else -> protocolId
    }
}

/** Pure auto-connect preference key mapping, aligned with `DeviceAutoConnectOwner`. */
internal object DeviceAutoConnectPreferences {
    const val PREFS_NAME = "devices"
    const val KEY_COFFEE_AUTO = "coffeeAutoEnabled"
    const val KEY_SCALE_AUTO = "scaleAutoEnabled"

    fun keyFor(role: DeviceRole): String =
        if (role == DeviceRole.COFFEE) KEY_COFFEE_AUTO else KEY_SCALE_AUTO

    fun isEnabled(
        readBoolean: (String, Boolean) -> Boolean,
        role: DeviceRole,
        manualRealBleExistingId: Boolean = false,
    ): Boolean = !manualRealBleExistingId && readBoolean(keyFor(role), true)
}

internal data class DeviceHubSummaryInput(
    val coffeeState: DeviceState = DeviceState.DISCONNECTED,
    val coffeeBrewTempC: Int? = null,
    val coffeeSteamTempC: Int? = null,
    val coffeeStandbyMinutes: Int? = null,
    val scaleState: DeviceState = DeviceState.DISCONNECTED,
    val scaleBatteryPercent: Int? = null,
    val scaleModelLabel: String? = null,
    val scaleOneDecimal: Boolean = false,
    val labelBound: Boolean = false,
    val labelDisplayName: String? = null,
    val labelConnected: Boolean = false,
    val labelDensityPreset: Int = 2,
    val receiptBound: Boolean = false,
    val receiptPrinterName: String? = null,
    val receiptPaper: ThermalPaperSpec = ThermalPaperSpec.PAPER_80MM,
    val beanShelfEnabled: Boolean = false,
    val beanShelfRunning: Boolean = false,
    val beanShelfPendingPairCount: Int = 0,
    val openMcpEnabled: Boolean = false,
    val openMcpRunning: Boolean = false,
    val openMcpPendingPairCount: Int = 0,
    val openMcpPendingProposalCount: Int = 0,
    val extractionActive: Boolean = false,
)

internal data class DeviceHubSummary(
    val coreBleOnlineCount: Int,
    val configuredPrinterCount: Int,
    val lanRunningCount: Int,
    val pendingPairCount: Int,
    val pendingProposalCount: Int,
    val lanAttentionTarget: DeviceHubSection,
    val scaleLowBattery: Boolean,
    val bleActionsLocked: Boolean,
    val printerActionsLocked: Boolean,
)

internal object DeviceHubSummaryCalculator {
    const val LOW_BATTERY_THRESHOLD_PERCENT = 20

    fun compute(input: DeviceHubSummaryInput): DeviceHubSummary {
        val coreOnline = (if (input.coffeeState == DeviceState.READY) 1 else 0) +
            (if (input.scaleState == DeviceState.READY) 1 else 0)
        val printers = (if (input.labelBound) 1 else 0) + (if (input.receiptBound) 1 else 0)
        val lanRunning = (if (input.beanShelfRunning) 1 else 0) + (if (input.openMcpRunning) 1 else 0)
        val pendingPairs = (input.beanShelfPendingPairCount.coerceAtLeast(0)) +
            (input.openMcpPendingPairCount.coerceAtLeast(0))
        val pendingProposals = input.openMcpPendingProposalCount.coerceAtLeast(0)
        val lanTarget = when {
            pendingProposals > 0 || input.openMcpPendingPairCount > 0 -> DeviceHubSection.OPEN_MCP
            input.beanShelfPendingPairCount > 0 -> DeviceHubSection.BEANSHELF
            input.openMcpRunning && !input.beanShelfRunning -> DeviceHubSection.OPEN_MCP
            else -> DeviceHubSection.BEANSHELF
        }
        return DeviceHubSummary(
            coreBleOnlineCount = coreOnline,
            configuredPrinterCount = printers,
            lanRunningCount = lanRunning,
            pendingPairCount = pendingPairs,
            pendingProposalCount = pendingProposals,
            lanAttentionTarget = lanTarget,
            scaleLowBattery = input.scaleBatteryPercent != null &&
                input.scaleBatteryPercent in 0..LOW_BATTERY_THRESHOLD_PERCENT,
            bleActionsLocked = input.extractionActive,
            printerActionsLocked = input.extractionActive,
        )
    }
}

/** Pure extraction-lock action availability for the on-demand Supvan label printer pane. */
internal data class LabelPrinterActionState(
    val primaryEnabled: Boolean,
    val rebindEnabled: Boolean,
    val unbindEnabled: Boolean,
    val selfTestEnabled: Boolean,
)

internal object LabelPrinterActionPolicy {
    fun evaluate(
        extractionActive: Boolean,
        connecting: Boolean,
        isBound: Boolean,
    ): LabelPrinterActionState = LabelPrinterActionState(
        primaryEnabled = !extractionActive && !connecting,
        rebindEnabled = isBound && !extractionActive,
        unbindEnabled = isBound && !extractionActive,
        selfTestEnabled = !extractionActive,
    )
}

/** Pure v3 action and copy policies shared across left rail and detail panes. */
internal object DeviceHubV3Policy {
    enum class ScaleSummaryKind { FULL, MANUAL_STOP, TARE_ONLY, SOFTWARE_TARE, READ_ONLY, UNBOUND }

    enum class CoffeeDisplayState { NOT_READY, CONNECTED, ENTERING_SLEEP, ASLEEP }

    enum class CoffeeParamGroupKey {
        TEMPERATURE_HEATING,
        WATER_MODE,
        SLEEP_STANDBY,
    }

    enum class CoffeeParamItemKey {
        BREW_TEMP,
        BREW_COMPENSATION,
        STEAM_TEMP,
        BREW_HEATING,
        STEAM_HEATING,
        WATER_SUPPLY,
        WATER_TANK_LEVEL,
        LEVER_MODE,
        RUN_MODE,
        LIGHTING,
        SLEEP_SCHEDULE,
        STANDBY_DELAY,
        STANDBY_TEMP,
    }

    enum class CoffeeLeverModeValue {
        PRESSURE_CONSTANT,
        PRESSURE_FOLLOW,
        FLOW_SLOW,
        FLOW_FAST,
    }

    sealed interface CoffeeParamValue {
        data class Celsius(val value: Int) : CoffeeParamValue
        data class TenthsCelsius(val tenths: Int) : CoffeeParamValue
        data class Toggle(val enabled: Boolean) : CoffeeParamValue
        data class WaterSupply(val piped: Boolean) : CoffeeParamValue
        data class WaterTankLevel(val summary: String) : CoffeeParamValue
        data class LeverMode(val mode: CoffeeLeverModeValue) : CoffeeParamValue
        data class RunMode(val studio: Boolean) : CoffeeParamValue
        data class StandbyMinutes(val minutes: Int) : CoffeeParamValue
    }

    data class CoffeeParamEntry(
        val key: CoffeeParamItemKey,
        val value: CoffeeParamValue,
    )

    data class CoffeeParamGroup(
        val key: CoffeeParamGroupKey,
        val items: List<CoffeeParamEntry>,
    )

    data class CoffeeReadbackSnapshot(
        val groups: List<CoffeeParamGroup>,
        val filterInstalled: Boolean?,
    )

    /**
     * Projects decoded 0x83 `Settings` into structured, non-duplicated inline groups for `CoffeeDetailPane`.
     * Firmware version stays in the Hero subtitle and cumulative cup count stays in Maintenance.
     */
    fun coffeeReadbackSnapshot(
        settings: Settings?,
        waterTankSummary: String? = null,
    ): CoffeeReadbackSnapshot? {
        if (settings == null) return null
        val pressure = settings.flags and 0x80 != 0
        val flow = settings.flags and 0x40 != 0
        val piped = settings.flags and 0x02 != 0
        val leverMode = when {
            flow && pressure -> CoffeeLeverModeValue.FLOW_FAST
            flow -> CoffeeLeverModeValue.FLOW_SLOW
            pressure -> CoffeeLeverModeValue.PRESSURE_FOLLOW
            else -> CoffeeLeverModeValue.PRESSURE_CONSTANT
        }
        val waterModeItems = buildList {
            add(CoffeeParamEntry(CoffeeParamItemKey.WATER_SUPPLY, CoffeeParamValue.WaterSupply(piped)))
            if (!piped && !waterTankSummary.isNullOrBlank()) {
                add(CoffeeParamEntry(CoffeeParamItemKey.WATER_TANK_LEVEL, CoffeeParamValue.WaterTankLevel(waterTankSummary)))
            }
            add(CoffeeParamEntry(CoffeeParamItemKey.LEVER_MODE, CoffeeParamValue.LeverMode(leverMode)))
            add(CoffeeParamEntry(CoffeeParamItemKey.RUN_MODE, CoffeeParamValue.RunMode(settings.flags and 0x04 != 0)))
            add(CoffeeParamEntry(CoffeeParamItemKey.LIGHTING, CoffeeParamValue.Toggle(settings.flags and 0x08 != 0)))
        }
        return CoffeeReadbackSnapshot(
            groups = listOf(
                CoffeeParamGroup(
                    key = CoffeeParamGroupKey.TEMPERATURE_HEATING,
                    items = listOf(
                        CoffeeParamEntry(CoffeeParamItemKey.BREW_TEMP, CoffeeParamValue.Celsius(settings.brewTemperatureC)),
                        CoffeeParamEntry(CoffeeParamItemKey.BREW_COMPENSATION, CoffeeParamValue.TenthsCelsius(settings.brewCompensationTenthsC)),
                        CoffeeParamEntry(CoffeeParamItemKey.STEAM_TEMP, CoffeeParamValue.Celsius(settings.steamTemperatureC)),
                        CoffeeParamEntry(CoffeeParamItemKey.BREW_HEATING, CoffeeParamValue.Toggle(settings.flags and 0x20 != 0)),
                        CoffeeParamEntry(CoffeeParamItemKey.STEAM_HEATING, CoffeeParamValue.Toggle(settings.flags and 0x10 != 0)),
                    ),
                ),
                CoffeeParamGroup(
                    key = CoffeeParamGroupKey.WATER_MODE,
                    items = waterModeItems,
                ),
                CoffeeParamGroup(
                    key = CoffeeParamGroupKey.SLEEP_STANDBY,
                    items = listOf(
                        CoffeeParamEntry(CoffeeParamItemKey.SLEEP_SCHEDULE, CoffeeParamValue.Toggle(settings.flags and 0x01 != 0)),
                        CoffeeParamEntry(CoffeeParamItemKey.STANDBY_DELAY, CoffeeParamValue.StandbyMinutes(settings.standbyMinutes)),
                        CoffeeParamEntry(CoffeeParamItemKey.STANDBY_TEMP, CoffeeParamValue.Celsius(settings.standbyTemperatureC)),
                    ),
                ),
            ),
            filterInstalled = settings.filterInstalled,
        )
    }

    const val STROKE_WIDTH_PX = 1
    const val ACTION_GROUP_GAP_DP = 8
    const val PARAMS_CARD_PADDING_H_DP = 18
    const val PARAMS_CARD_PADDING_V_DP = 4
    const val PARAMS_COLUMN_GAP_DP = 36
    const val PARAMS_GROUP_TOP_DP = 14
    const val PARAMS_GROUP_BOTTOM_DP = 6

    data class TopBarScanActionState(
        val visible: Boolean,
        val enabled: Boolean,
    )

    data class TopBarScanPillPaddingDp(
        val touchHeightDp: Int = 48,
        val insetYDp: Int = 7,
        val radiusDp: Int = 17,
        val startDp: Int = 12,
        val endDp: Int = 14,
        val verticalDp: Int = 7,
        val iconSizeDp: Int = 14,
        val iconGapDp: Int = 5,
        val iconStrokeDp: Float = 1.35f,
        val textSizeSp: Int = 13,
        val textWeight: Int = 550,
        val lineHeightSp: Int = 18,
        val marginEndDp: Int = 4,
    ) {
        val visualHeightDp: Int get() = touchHeightDp - insetYDp * 2
    }

    data class ActionButtonSpec(
        val touchHeightDp: Int,
        val insetYDp: Int,
        val radiusDp: Int,
        val paddingHDp: Int,
        val strokePx: Int,
        val textSizeSp: Int,
        val textWeight: Int,
        val lineHeightSp: Int,
    ) {
        val visualHeightDp: Int get() = touchHeightDp - insetYDp * 2
    }

    val topBarScanPillPaddingDp = TopBarScanPillPaddingDp()
    val primaryButtonSpec = ActionButtonSpec(
        touchHeightDp = 48,
        insetYDp = 6,
        radiusDp = 10,
        paddingHDp = 16,
        strokePx = 0,
        textSizeSp = 14,
        textWeight = 550,
        lineHeightSp = 18,
    )
    val secondaryButtonSpec = ActionButtonSpec(
        touchHeightDp = 48,
        insetYDp = 6,
        radiusDp = 10,
        paddingHDp = 14,
        strokePx = STROKE_WIDTH_PX,
        textSizeSp = 14,
        textWeight = 550,
        lineHeightSp = 18,
    )
    val cardSecondaryButtonSpec = ActionButtonSpec(
        touchHeightDp = 48,
        insetYDp = 7,
        radiusDp = 9,
        paddingHDp = 13,
        strokePx = STROKE_WIDTH_PX,
        textSizeSp = 13,
        textWeight = 550,
        lineHeightSp = 18,
    )
    val ghostButtonSpec = ActionButtonSpec(
        touchHeightDp = 48,
        insetYDp = 6,
        radiusDp = 10,
        paddingHDp = 12,
        strokePx = 0,
        textSizeSp = 14,
        textWeight = 500,
        lineHeightSp = 18,
    )

    /**
     * Top-bar BLE scan entry stays visible regardless of how many devices are already bound or connected,
     * and disables only while core BLE actions are locked (e.g. during an unsettled extraction).
     */
    fun topBarScanAction(bleActionsAllowed: Boolean): TopBarScanActionState = TopBarScanActionState(
        visible = true,
        enabled = bleActionsAllowed,
    )

    /**
     * Aligns Devices & Links coffee status with `TaskShellDeviceStatus` / `SleepPresentation`:
     * BLE stays connected (`DeviceState.READY`) while the machine is asleep (`sleepStateRaw == 1`),
     * so UI surfaces report sleep rather than claiming plain active connection.
     */
    fun coffeeDisplayState(
        coffeeState: DeviceState,
        sleepNowState: SleepNowTracker.State?,
        freshSleepRaw: Int?,
        lastSleepRaw: Int?,
    ): CoffeeDisplayState = when {
        coffeeState != DeviceState.READY -> CoffeeDisplayState.NOT_READY
        sleepNowState == SleepNowTracker.State.WRITING ||
            sleepNowState == SleepNowTracker.State.WAITING_ASLEEP -> CoffeeDisplayState.ENTERING_SLEEP
        freshSleepRaw == 1 ||
            (sleepNowState == SleepNowTracker.State.CONFIRMED && freshSleepRaw == null && lastSleepRaw == 1) ->
            CoffeeDisplayState.ASLEEP
        else -> CoffeeDisplayState.CONNECTED
    }

    fun receiptTestPrintEnabled(
        extractionActive: Boolean,
        printerAddress: String?,
        printing: Boolean,
    ): Boolean = !extractionActive && !printing && !printerAddress.isNullOrBlank()

    fun scaleSummaryKind(capabilities: ScaleCapabilities?): ScaleSummaryKind = when {
        capabilities == null -> ScaleSummaryKind.UNBOUND
        capabilities.automaticTare && capabilities.supportsTargetWeight -> ScaleSummaryKind.FULL
        capabilities.tare && capabilities.supportsTargetWeight -> ScaleSummaryKind.MANUAL_STOP
        capabilities.tare -> ScaleSummaryKind.TARE_ONLY
        capabilities.softwareTare && capabilities.supportsTargetWeight -> ScaleSummaryKind.SOFTWARE_TARE
        else -> ScaleSummaryKind.READ_ONLY
    }
}

/** Builds a deterministic sample receipt model for the Device Hub thermal printer test action. */
internal object ShotPrintTestReceiptFactory {
    fun buildTestModel(options: ShotPrintOptions, nowMs: Long = System.currentTimeMillis()): ShotPrintModel {
        val sampleEntry = ShotHistory.Entry(
            id = "test-receipt",
            curveId = "test-curve",
            startedAtMs = nowMs,
            endedAtMs = nowMs + 28_000L,
            elapsedMs = 28_000L,
            status = ShotHistory.Status.ENDED,
            reason = null,
            weightHundredthsGram = 3650,
            observedRunning = true,
            observedMachineElapsedSeconds = 28,
        )
        val samplePoints = listOf(
            ShotPoint(0L, 15, 25, 0, 9300, null, null, brewing = true),
            ShotPoint(4_000L, 35, 32, 40, 9300, 0, 0, brewing = true),
            ShotPoint(8_000L, 90, 22, 120, 9310, 450, 120, brewing = true),
            ShotPoint(16_000L, 88, 18, 320, 9300, 1850, 180, brewing = true),
            ShotPoint(24_000L, 72, 15, 490, 9280, 3150, 150, brewing = true),
            ShotPoint(28_000L, 55, 12, 580, 9260, 3650, 110, brewing = true),
        )
        val sampleNotes = BrewJournal.Notes(
            beanName = "Ethiopia Guji Washed",
            doseMg = 18_000L,
            grind = "1.8",
            taste = "Jasmine, bergamot, silky finish",
        )
        return ShotPrintReceiptBuilder.build(
            entry = sampleEntry,
            curveTitle = "OpenHOYI Test Receipt",
            points = samplePoints,
            notes = sampleNotes,
            recipeSummaryHeadline = "93 °C · 36.5 g · 3 stages",
            recipeAdvice = "Balanced extraction test receipt",
            statusBadge = null,
            options = options,
            beanFlavor = "Floral · Citrus · Honey",
        )
    }
}
