package io.openhoyi.mobile

import android.graphics.Color
import io.openhoyi.session.CoffeeAlarmCatalog
import io.openhoyi.session.CoffeeAlarmPolicy
import java.util.Locale

/**
 * Pure priority queue & state machine for P0-4 Extraction Page "Dynamic Island" micro-capsule.
 *
 * Strict priority: P1 Critical Alarm > P2 Unknown Write > P3 Unconfirmed Dose > P4 Cooling Guide.
 * Normal idle produces an empty list (0 capsules, 0px height).
 * Only 1 capsule is ever rendered at a time; remaining items are folded into `+N ▾`.
 */
internal object ExtractionIslandQueue {
    enum class Priority(val rank: Int) {
        P1_CRITICAL_ALARM(1),
        P1_CONTROL_UNRESPONSIVE(2),
        P1_ADVANCED_SCALE_DISCONNECTED(3),
        P1_START_UNRESPONSIVE(4),
        P2_UNKNOWN_WRITE(5),
        P2_ADVANCED_SCALE_REQUIRED(6),
        P3_UNCONFIRMED_DOSE(7),
        P4_COOLING_GUIDE(8),
        P5_RECONNECTED_NOTICE(9),
    }

    enum class Tone { CRIT, WARN, COOL, CALM }

    enum class Viewport { TABLET, PHONE_PORTRAIT, COMPACT_LANDSCAPE }

    enum class UnknownWriteKind { PREHEAT, SLEEP, SETTING, GENERIC }

    sealed class Item(
        val id: String,
        val priority: Priority,
        val tone: Tone,
        val dismissible: Boolean,
    ) {
        data class CriticalAlarm(
            val code: String,
            val shortLabel: String,
            val isWaterTankEmpty: Boolean,
            val detail: String,
        ) : Item("alarm", Priority.P1_CRITICAL_ALARM, Tone.CRIT, dismissible = false)

        data object ControlUnresponsive :
            Item("downlink_unresponsive", Priority.P1_CONTROL_UNRESPONSIVE, Tone.CRIT, dismissible = false)

        data object StartUnresponsive :
            Item("start_unresponsive", Priority.P1_START_UNRESPONSIVE, Tone.WARN, dismissible = false)

        data class UnknownWrite(
            val isPreheatRecovery: Boolean,
            val detail: String,
            val kind: UnknownWriteKind = if (isPreheatRecovery) UnknownWriteKind.PREHEAT else UnknownWriteKind.GENERIC,
        ) : Item("unknown", Priority.P2_UNKNOWN_WRITE, Tone.WARN, dismissible = false)

        data class UnconfirmedDose(
            val beanName: String,
            val amountMg: Long,
        ) : Item("dose", Priority.P3_UNCONFIRMED_DOSE, Tone.WARN, dismissible = true) {
            val formattedGrams: String get() = BeanQuantity.formatGrams(amountMg)
        }

        data class CoolingGuide(
            val correctedHundredthsC: Int,
            val targetTempC: Int,
        ) : Item("cooling", Priority.P4_COOLING_GUIDE, Tone.COOL, dismissible = true) {
            val formattedCurrentC: String
                get() = String.format(Locale.ROOT, "%.1f", correctedHundredthsC / 100.0)
        }

        data object ReconnectedNotice :
            Item("downlink_reconnected", Priority.P5_RECONNECTED_NOTICE, Tone.CALM, dismissible = true)

        data object AdvancedScaleDisconnected :
            Item("advanced_scale_disconnected", Priority.P1_ADVANCED_SCALE_DISCONNECTED, Tone.CRIT, dismissible = false)

        data object ScaleRequiredForAdvanced :
            Item("advanced_scale_required", Priority.P2_ADVANCED_SCALE_REQUIRED, Tone.WARN, dismissible = false)
    }

    data class Facts(
        val extracting: Boolean,
        val observeOnly: Boolean,
        val running: Boolean,
        val alarmBits: Int?,
        val primaryAlarmShortLabel: String?,
        val alarmDetail: String?,
        val preheatRecoveryUnknown: Boolean,
        val genericWriteUnknown: Boolean,
        val unknownDetail: String?,
        val unknownKind: UnknownWriteKind? = null,
        val unconfirmedDoseBeanName: String?,
        val unconfirmedDoseAmountMg: Long?,
        val studio: Boolean,
        val targetTempC: Int?,
        val correctedTempHundredthsC: Int?,
        val controlUnresponsive: Boolean = false,
        val startUnresponsive: Boolean = false,
        val reconnectedNotice: Boolean = false,
        val advancedScaleRequired: Boolean = false,
        val advancedScaleDisconnected: Boolean = false,
    )

    fun build(facts: Facts): List<Item> {
        val items = ArrayList<Item>(6)

        // P1: Blocking hardware alarm (C1..C14, unknown bit15; C16 advisory is non-blocking)
        val bits = facts.alarmBits
        if (facts.running && bits != null && !CoffeeAlarmPolicy.permitsNewControl(bits)) {
            val firstBit = CoffeeAlarmPolicy.firstBlockingBit(bits)
            val code = firstBit?.let(CoffeeAlarmCatalog::codeForBit).orEmpty()
            val shortLabel = facts.primaryAlarmShortLabel?.takeIf { it.isNotBlank() } ?: code
            val isWaterEmpty = firstBit == 9 || firstBit == 10 // C10 / C11
            items += Item.CriticalAlarm(
                code = code,
                shortLabel = shortLabel,
                isWaterTankEmpty = isWaterEmpty,
                detail = facts.alarmDetail.orEmpty(),
            )
        }

        // P1: Confirmed BLE downlink control unresponsive (requires power cycle or reconnect)
        if (!facts.observeOnly && facts.running && facts.controlUnresponsive) {
            items += Item.ControlUnresponsive
        }

        // P1: Mid-shot Bluetooth scale disconnect while running a scale-dependent advanced curve
        if (!facts.observeOnly && facts.running && facts.advancedScaleDisconnected) {
            items += Item.AdvancedScaleDisconnected
        }

        // High-priority: Start command sent, zero 0x80 response past threshold (not scale issue)
        if (!facts.observeOnly && facts.running && !facts.controlUnresponsive && facts.startUnresponsive) {
            items += Item.StartUnresponsive
        }

        // P2: Unknown write / disconnect protection recovery (replaces full-width preheatRecoveryBanner).
        // Quiet non-safety writes (SETTING / SLEEP) never surface an orange capsule.
        if (!facts.observeOnly && facts.running && (facts.preheatRecoveryUnknown || facts.genericWriteUnknown)) {
            val resolvedKind = facts.unknownKind ?: if (facts.preheatRecoveryUnknown) {
                UnknownWriteKind.PREHEAT
            } else {
                UnknownWriteKind.GENERIC
            }
            if (resolvedKind != UnknownWriteKind.SETTING && resolvedKind != UnknownWriteKind.SLEEP) {
                items += Item.UnknownWrite(
                    isPreheatRecovery = facts.preheatRecoveryUnknown || resolvedKind == UnknownWriteKind.PREHEAT,
                    detail = facts.unknownDetail.orEmpty(),
                    kind = resolvedKind,
                )
            }
        }

        // P2: Advanced curve requires a connected Bluetooth scale before starting (idle only)
        if (!facts.observeOnly && !facts.extracting && facts.running &&
            facts.advancedScaleRequired && !facts.advancedScaleDisconnected
        ) {
            items += Item.ScaleRequiredForAdvanced
        }

        // P3: Unconfirmed prepared dose (auto-hidden when EXTRACTING)
        if (!facts.observeOnly && !facts.extracting && facts.unconfirmedDoseAmountMg != null) {
            items += Item.UnconfirmedDose(
                beanName = facts.unconfirmedDoseBeanName.orEmpty(),
                amountMg = facts.unconfirmedDoseAmountMg,
            )
        }

        // P4: Overheat cooling guide (> target + 1.0°C using corrected measured temperature; auto-hidden when EXTRACTING)
        val target = facts.targetTempC
        val current = facts.correctedTempHundredthsC
        if (!facts.observeOnly && !facts.extracting && facts.studio &&
            target != null && current != null && isOverheatedForCooling(current, target)
        ) {
            items += Item.CoolingGuide(
                correctedHundredthsC = current,
                targetTempC = target,
            )
        }

        // P5: Lightweight reconnected notice (only after user-perceived fault, auto-hidden when EXTRACTING)
        if (!facts.observeOnly && facts.running && !facts.extracting &&
            !facts.controlUnresponsive && !facts.startUnresponsive && facts.reconnectedNotice
        ) {
            items += Item.ReconnectedNotice
        }

        return items
    }

    /** Strictly above target + 1.00 °C (matching AutoPreheatPresentation & BrewTemperaturePolicy). */
    fun isOverheatedForCooling(correctedHundredthsC: Int, targetTempC: Int): Boolean =
        correctedHundredthsC > targetTempC * 100 + 100
}

/** Stateful UI controller for collapse / expand / popover behavior of the single-pill island. */
internal class ExtractionIslandController {
    data class State(
        val items: List<ExtractionIslandQueue.Item>,
        val collapsed: Boolean,
        val popoverOpen: Boolean,
    ) {
        val visible: Boolean get() = items.isNotEmpty()
        val top: ExtractionIslandQueue.Item? get() = items.firstOrNull()
        val moreCount: Int get() = (items.size - 1).coerceAtLeast(0)
        val showInlineConfirm: Boolean
            get() = !collapsed && moreCount == 0 && top is ExtractionIslandQueue.Item.UnconfirmedDose
        val showInlineConnectScale: Boolean
            get() = !collapsed && moreCount == 0 && top is ExtractionIslandQueue.Item.ScaleRequiredForAdvanced
    }

    private var collapsedItemId: String? = null
    private var popoverOpen: Boolean = false
    private var lastItems: List<ExtractionIslandQueue.Item> = emptyList()

    fun update(items: List<ExtractionIslandQueue.Item>): State {
        lastItems = items
        if (items.isEmpty()) {
            collapsedItemId = null
            popoverOpen = false
            return State(items, collapsed = false, popoverOpen = false)
        }
        val top = items.first()
        if (items.size > 1 || !top.dismissible || collapsedItemId != top.id) {
            collapsedItemId = null
        }
        return State(
            items = items,
            collapsed = collapsedItemId == top.id && top.dismissible && items.size == 1,
            popoverOpen = popoverOpen,
        )
    }

    fun collapseTop(): State {
        val top = lastItems.firstOrNull()
        if (top != null && top.dismissible && lastItems.size == 1) {
            collapsedItemId = top.id
            popoverOpen = false
        }
        return update(lastItems)
    }

    fun expandFromMini(): State {
        collapsedItemId = null
        return update(lastItems)
    }

    fun togglePopover(): State {
        if (lastItems.isEmpty()) return update(lastItems)
        if (collapsedItemId != null) {
            collapsedItemId = null
            popoverOpen = false
            return update(lastItems)
        }
        popoverOpen = !popoverOpen
        return update(lastItems)
    }

    fun closePopover(): State {
        popoverOpen = false
        return update(lastItems)
    }

    fun reset() {
        collapsedItemId = null
        popoverOpen = false
        lastItems = emptyList()
    }
}

/**
 * Pure visibility & fade animation transition coordinator for `ExtractionDynamicIslandView`.
 *
 * Prevents the 140ms fade-out race where a new non-empty alert arrives while `alpha` is animating
 * toward `0f`: the coordinator advances a monotonic generation token, cancels the outgoing fade,
 * and ensures steady-state `VISIBLE + alpha = 1f` while ignoring stale `withEndAction` callbacks.
 */
internal class ExtractionIslandVisibilityState {
    enum class Phase { HIDDEN, FADING_IN, SHOWN, FADING_OUT }

    sealed interface Action {
        data object None : Action
        data class FadeIn(val token: Long, val resetAlphaToZero: Boolean) : Action
        data class FadeOut(val token: Long) : Action
        data class SnapGone(val token: Long) : Action
    }

    var phase: Phase = Phase.HIDDEN
        private set
    var token: Long = 0L
        private set

    fun transition(shouldBeVisible: Boolean, immediateHide: Boolean = false): Action {
        if (!shouldBeVisible) {
            return when (phase) {
                Phase.HIDDEN -> Action.None
                Phase.FADING_OUT -> if (immediateHide) {
                    phase = Phase.HIDDEN
                    Action.SnapGone(++token)
                } else {
                    Action.None
                }
                Phase.FADING_IN, Phase.SHOWN -> if (immediateHide) {
                    phase = Phase.HIDDEN
                    Action.SnapGone(++token)
                } else {
                    phase = Phase.FADING_OUT
                    Action.FadeOut(++token)
                }
            }
        }
        return when (phase) {
            Phase.HIDDEN -> {
                phase = Phase.FADING_IN
                Action.FadeIn(++token, resetAlphaToZero = true)
            }
            Phase.FADING_OUT -> {
                // Critical P1 fix: interrupt outgoing 140ms fade-out from current alpha back to 1f.
                phase = Phase.FADING_IN
                Action.FadeIn(++token, resetAlphaToZero = false)
            }
            Phase.FADING_IN, Phase.SHOWN -> Action.None
        }
    }

    fun onFadeInEnd(actionToken: Long): Boolean {
        if (actionToken != token || phase != Phase.FADING_IN) return false
        phase = Phase.SHOWN
        return true
    }

    fun onFadeOutEnd(actionToken: Long): Boolean {
        if (actionToken != token || phase != Phase.FADING_OUT) return false
        phase = Phase.HIDDEN
        return true
    }

    fun onDetached() {
        ++token
        phase = when (phase) {
            Phase.FADING_OUT, Phase.HIDDEN -> Phase.HIDDEN
            Phase.FADING_IN, Phase.SHOWN -> Phase.SHOWN
        }
    }
}

/**
 * Pure policies governing Dynamic Island coexistence with `PreheatToast`, the top-right Tools dot,
 * and the primary bottom start button during blocking hardware alarms.
 */
internal object ExtractionIslandPolicy {
    enum class ToolBadge { NONE, CRITICAL }

    /** Suppress bottom `PreheatToast` whenever the Extraction Dynamic Island already surfaces the state. */
    fun shouldSuppressPreheatToast(facts: ExtractionIslandQueue.Facts): Boolean =
        ExtractionIslandQueue.build(facts).isNotEmpty()

    /**
     * Outer `6dp` Tools dot rule:
     * - Show a minimal red dot ONLY for P1 blocking hardware alarms or CRITICAL conditions that are
     *   not already represented as the sole item in the Dynamic Island.
     * - Never show a yellow badge for idle, P4 cooling, P3 dose, Mock hints, or advisory notices.
     */
    fun toolsBadgeDot(
        signals: List<ExtractionStatusPresentation.Signal>,
        islandItems: List<ExtractionIslandQueue.Item>,
    ): ToolBadge {
        val hasP1Blocking = islandItems.any {
            it is ExtractionIslandQueue.Item.CriticalAlarm ||
                it is ExtractionIslandQueue.Item.ControlUnresponsive
        } || signals.any {
            it.kind == ExtractionStatusPresentation.Kind.ALARM &&
                it.severity == ExtractionStatusPresentation.Severity.CRITICAL
        }
        if (hasP1Blocking) return ToolBadge.CRITICAL

        val criticalSignals = signals.filter { it.severity == ExtractionStatusPresentation.Severity.CRITICAL }
        if (criticalSignals.isEmpty()) return ToolBadge.NONE

        // A single P2 UnknownWrite island item already owns write/prep/safety unknown presentation.
        val soleUnknownIsland = islandItems.size == 1 && islandItems.first() is ExtractionIslandQueue.Item.UnknownWrite
        val soleStartUnresponsive = islandItems.size == 1 && islandItems.first() is ExtractionIslandQueue.Item.StartUnresponsive
        val islandHandledKinds = setOf(
            ExtractionStatusPresentation.Kind.PREPARATION,
            ExtractionStatusPresentation.Kind.MACHINE_SAFETY,
            ExtractionStatusPresentation.Kind.MANUAL_SAFETY,
            ExtractionStatusPresentation.Kind.WRITE,
        )
        val hasUncoveredCritical = when {
            soleUnknownIsland -> criticalSignals.any { it.kind !in islandHandledKinds }
            soleStartUnresponsive -> criticalSignals.any { it.kind != ExtractionStatusPresentation.Kind.GUIDANCE }
            else -> true
        }
        return if (hasUncoveredCritical) ToolBadge.CRITICAL else ToolBadge.NONE
    }

    /** Primary bottom button label override when a P1 blocking hardware alarm is active. */
    fun hardwareAlarmStartLabelRes(running: Boolean, alarmBits: Int?): Int? =
        if (running && alarmBits != null && !CoffeeAlarmPolicy.permitsNewControl(alarmBits)) {
            R.string.extraction_start_blocked_alarm
        } else {
            null
        }

    /** Primary bottom button label override for P1 blocking states (hardware alarm or control unresponsive). */
    fun p1BlockedStartLabelRes(
        running: Boolean,
        alarmBits: Int?,
        controlUnresponsive: Boolean,
    ): Int? = hardwareAlarmStartLabelRes(running, alarmBits)
        ?: if (running && controlUnresponsive) R.string.extraction_start_button_blocked_downlink else null
}

/**
 * Popover typography & safe scroll bounds for `ExtractionDynamicIslandView`.
 * Popover detail lines must never hard-truncate actionable explanations at 2 lines (`…`),
 * while multi-alert stacks remain bounded above the bottom `actionDock`.
 */
internal object ExtractionIslandPopoverPolicy {
    const val TITLE_MAX_LINES = 2
    const val DESC_MAX_LINES = Int.MAX_VALUE
    const val DESC_ELLIPSIZE_ENABLED = false
    const val MAX_POPOVER_WIDTH_DP = 360
    const val MIN_POPOVER_WIDTH_DP = 260
    const val HORIZONTAL_MARGIN_DP = 24
    const val MAX_LIST_HEIGHT_DP = 280
    const val MIN_LIST_HEIGHT_DP = 112
    const val DOCK_CLEARANCE_DP = 84

    fun popoverWidthPx(parentWidthPx: Int, density: Float): Int {
        fun dp(v: Int) = (v * density).toInt()
        val available = (parentWidthPx - dp(HORIZONTAL_MARGIN_DP)).coerceAtLeast(dp(MIN_POPOVER_WIDTH_DP))
        return dp(MAX_POPOVER_WIDTH_DP).coerceAtMost(available)
    }

    fun maxScrollListHeightPx(
        parentHeightPx: Int,
        anchorBottomPx: Int,
        density: Float,
    ): Int {
        fun dp(v: Int) = (v * density).toInt()
        val chromeReserve = dp(48) + dp(DOCK_CLEARANCE_DP)
        val available = (parentHeightPx - anchorBottomPx - chromeReserve).coerceAtLeast(dp(MIN_LIST_HEIGHT_DP))
        return dp(MAX_LIST_HEIGHT_DP).coerceAtMost(available)
    }
}

/** Exact 4-theme frosted translucent tokens matching studio-island-spec-v1.html. */
internal object ExtractionIslandColors {
    data class Palette(
        val fill: Int,
        val border: Int,
        val ink: Int,
        val dot: Int,
        val dotHalo: Int,
        val quickBtnFill: Int,
        val quickBtnInk: Int,
        val popoverFill: Int,
    )

    fun resolve(
        tone: ExtractionIslandQueue.Tone,
        studio: Boolean,
        dark: Boolean,
        photoWallpaper: Boolean,
    ): Palette {
        val popoverFill = when {
            photoWallpaper && studio && dark -> 0xF51E1A18.toInt()
            dark -> 0xF51A1A1E.toInt()
            !studio -> 0xFAFFFFFF.toInt()
            else -> 0xF5FFFFFF.toInt()
        }
        if (photoWallpaper && studio) {
            return when (tone) {
                ExtractionIslandQueue.Tone.CRIT -> Palette(
                    fill = (if (dark) 0xED2E1718 else 0xF2FFF1F0).toInt(),
                    border = (if (dark) 0xFF9E4240 else 0xFFE5A3A2).toInt(),
                    ink = (if (dark) 0xFFFF9C9A else 0xFFB5302D).toInt(),
                    dot = (if (dark) 0xFFFF7772 else 0xFFC73D38).toInt(),
                    dotHalo = 0x2EC73D38,
                    quickBtnFill = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt(),
                    quickBtnInk = (if (dark) 0xFF16120D else 0xFFFFFFFF).toInt(),
                    popoverFill = popoverFill,
                )
                ExtractionIslandQueue.Tone.WARN -> Palette(
                    fill = (if (dark) 0xED362A1B else 0xF2FFF5E8).toInt(),
                    border = (if (dark) 0xFFB39256 else 0xFFD7B782).toInt(),
                    ink = (if (dark) 0xFFF2D694 else 0xFF795119).toInt(),
                    dot = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt(),
                    dotHalo = 0x2EE58517,
                    quickBtnFill = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt(),
                    quickBtnInk = (if (dark) 0xFF16120D else 0xFFFFFFFF).toInt(),
                    popoverFill = popoverFill,
                )
                ExtractionIslandQueue.Tone.COOL -> Palette(
                    fill = (if (dark) 0xED152536 else 0xF2EEF5FF).toInt(),
                    border = (if (dark) 0xFF3E6B9C else 0xFF97BFE9).toInt(),
                    ink = (if (dark) 0xFF9BCEFF else 0xFF185296).toInt(),
                    dot = (if (dark) 0xFF6EA8FF else 0xFF2574DB).toInt(),
                    dotHalo = 0x2E2574DB,
                    quickBtnFill = (if (dark) 0xFF6EA8FF else 0xFF2574DB).toInt(),
                    quickBtnInk = 0xFFFFFFFF.toInt(),
                    popoverFill = popoverFill,
                )
                ExtractionIslandQueue.Tone.CALM -> Palette(
                    fill = (if (dark) 0xED172922 else 0xF2EEF8F2).toInt(),
                    border = (if (dark) 0xFF3B6E57 else 0xFF9AC9B0).toInt(),
                    ink = (if (dark) 0xFFA2DFC0 else 0xFF1F5D40).toInt(),
                    dot = (if (dark) 0xFF5CCB92 else 0xFF2E8B5B).toInt(),
                    dotHalo = 0x2E2E8B5B,
                    quickBtnFill = (if (dark) 0xFF5CCB92 else 0xFF2E8B5B).toInt(),
                    quickBtnInk = 0xFFFFFFFF.toInt(),
                    popoverFill = popoverFill,
                )
            }
        }
        val lightAlpha = if (studio) 0xEB else 0xF0
        val darkAlpha = if (studio) 0xE6 else 0xEB
        fun argb(alpha: Int, rgbHex: Int): Int = (alpha shl 24) or (rgbHex and 0x00FFFFFF)
        return when (tone) {
            ExtractionIslandQueue.Tone.CRIT -> Palette(
                fill = if (dark) argb(darkAlpha, 0x2C1819) else argb(lightAlpha, 0xFFF1F0),
                border = (if (dark) 0xFF8A3331 else 0xFFE5A3A2).toInt(),
                ink = (if (dark) 0xFFF08A88 else 0xFFB5302D).toInt(),
                dot = (if (dark) 0xFFFF7772 else 0xFFC73D38).toInt(),
                dotHalo = 0x2EC73D38,
                quickBtnFill = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt(),
                quickBtnInk = (if (dark) 0xFF16120D else 0xFFFFFFFF).toInt(),
                popoverFill = popoverFill,
            )
            ExtractionIslandQueue.Tone.WARN -> Palette(
                fill = if (dark) argb(darkAlpha, 0x382F22) else argb(lightAlpha, 0xFFF5E8),
                border = (if (dark) 0xFFA78B52 else 0xFFD7B782).toInt(),
                ink = (if (dark) 0xFFEACB87 else 0xFF795119).toInt(),
                dot = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt(),
                dotHalo = 0x2EE58517,
                quickBtnFill = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt(),
                quickBtnInk = (if (dark) 0xFF16120D else 0xFFFFFFFF).toInt(),
                popoverFill = popoverFill,
            )
            ExtractionIslandQueue.Tone.COOL -> Palette(
                fill = if (dark) argb(darkAlpha, 0x162638) else argb(lightAlpha, 0xEEF5FF),
                border = (if (dark) 0xFF345C88 else 0xFF97BFE9).toInt(),
                ink = (if (dark) 0xFF8DC3FF else 0xFF185296).toInt(),
                dot = (if (dark) 0xFF6EA8FF else 0xFF2574DB).toInt(),
                dotHalo = 0x2E2574DB,
                quickBtnFill = (if (dark) 0xFF6EA8FF else 0xFF2574DB).toInt(),
                quickBtnInk = 0xFFFFFFFF.toInt(),
                popoverFill = popoverFill,
            )
            ExtractionIslandQueue.Tone.CALM -> Palette(
                fill = if (dark) argb(darkAlpha, 0x172922) else argb(lightAlpha, 0xEEF8F2),
                border = (if (dark) 0xFF35634E else 0xFF9AC9B0).toInt(),
                ink = (if (dark) 0xFF98D8B7 else 0xFF1F5D40).toInt(),
                dot = (if (dark) 0xFF5CCB92 else 0xFF2E8B5B).toInt(),
                dotHalo = 0x2E2E8B5B,
                quickBtnFill = (if (dark) 0xFF5CCB92 else 0xFF2E8B5B).toInt(),
                quickBtnInk = 0xFFFFFFFF.toInt(),
                popoverFill = popoverFill,
            )
        }
    }
}

/**
 * Complete visual render key for `ExtractionFragment`'s `chartTools` header capsule.
 * Guards `compactChartControls()` so repeated layout passes with unchanged inputs
 * never rebuild `InsetDrawable`/`RippleDrawable` or re-trigger `requestLayout()`.
 */
internal data class ExtractionToolsCapsuleKey(
    val compact: Boolean,
    val smallPill: Boolean,
    val toolLabel: String,
    val studio: Boolean,
    val dark: Boolean,
    val fillColor: Int,
    val borderColor: Int,
    val selectedColor: Int,
    val borderWidthPx: Int,
    val density: Float,
    val fontScale: Float,
)

/**
 * Complete visual render key for `ExtractionDynamicIslandView`.
 * Guards 250ms periodic `render()` ticks so unchanged visible islands never recreate
 * Drawables, call `setPadding`/`requestLayout`, or emit redundant accessibility churn.
 */
internal data class ExtractionIslandRenderKey(
    val state: ExtractionIslandController.State,
    val dark: Boolean,
    val studio: Boolean,
    val wallpaperPhotoActive: Boolean,
    val compactLandscape: Boolean,
    val portraitViewport: Boolean,
    val parentWidthPx: Int,
    val fontScale: Float,
    val localeTag: String,
    val selectedColor: Int,
)
