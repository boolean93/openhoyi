package io.openhoyi.mobile

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-width Settings -> Machine configuration card for water-tank prediction.
 *
 * Implements designer v2 spec:
 * - Master toggle (`启用水位预测`)
 * - Collapses cleanly to a single muted line when plumbed (`PLUMBED`)
 * - Offline-capable current estimate readout with `校准` and `已加满` actions
 * - Capacity presets (`1500` / `1800 mL` / `2000` / `自定义`) + inline `[- 1800 mL +]` stepper (`500–5000 mL`, step `50 mL`)
 * - Conditional filter hint when firmware >= 1.1.4 reports `filterInstalled == true` and capacity is still 1800 mL
 * - Low-water alert threshold chips (`15%` / `20%` / `25%` / `关闭`) with dynamic mL preview
 */
internal class WaterTankSettingsCard(
    private val host: ThemedActivity,
    private val visual: SettingsVisualStyle,
    private val onOpenDetail: (String) -> Unit,
) : LinearLayout(host) {
    private val style = visual.palette
    private val palette = WaterTankPalette(host, style)
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val store: WaterTankStore get() = (host.application as MobileApplication).waterTankStore

    private val enableSwitch: HoyiSwitch
    private val plumbedNotice: TextView
    private val bodyContainer: LinearLayout
    private val currentReadout: TextView
    private val calibrateBtn: Button
    private val refillBtn: Button
    private val capacityPresetButtons = linkedMapOf<Int?, Button>()
    private val customStepperRow: LinearLayout
    private val capacityMinusBtn: Button
    private val capacityValueView: TextView
    private val capacityPlusBtn: Button
    private val filterHintView: TextView
    private val thresholdSubLabel: TextView
    private val thresholdButtons = linkedMapOf<Int, Button>()

    private var currentAddress: String? = null
    private var liveSupplyMode: WaterSupplyMode = WaterSupplyMode.UNKNOWN
    private var liveFilterInstalled: Boolean? = null
    private var customCapacityExpanded: Boolean = false
    private var syncingSwitch: Boolean = false

    init {
        tag = "settings/machine/water-tank-card"
        orientation = VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = style.shape(style.surface, outline = true, radius = 16)
        markSettingsGroupMaterial(style)

        // Header row: title + master switch
        val header = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            style.text(
                host.getString(R.string.water_tank_section_title),
                TaskProductVisualStyle.Type(16, 700, 22),
                "settings/machine/water-tank/title",
            ),
            LayoutParams(0, -2, 1f),
        )
        enableSwitch = HoyiSwitch(host).apply {
            tag = "settings/machine/water-tank/enabled"
            visual.switch(this, 48)
            switchPadding = 0
            useSettingsPanelInk()
            text = ""
            contentDescription = host.getString(R.string.water_tank_settings_enable)
            setOnCheckedChangeListener { _, checked ->
                if (!syncingSwitch) {
                    resolveTargetAddress()?.let { addr ->
                        store.setEnabled(addr, checked)
                        renderInternal()
                    }
                }
            }
        }
        header.addView(enableSwitch, LayoutParams(-2, -2))
        addView(header, LayoutParams(-1, -2))

        // Plumbed single-line collapsed notice
        plumbedNotice = style.text(
            host.getString(R.string.water_tank_settings_plumbed_paused),
            TaskProductVisualStyle.Type(13, 400, 18),
            "settings/machine/water-tank/plumbed-notice",
            secondary = true,
        ).apply {
            visibility = View.GONE
        }
        addView(plumbedNotice, LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // Expanded settings body
        bodyContainer = LinearLayout(host).apply { orientation = VERTICAL }
        addView(bodyContainer, LayoutParams(-1, -2))

        // Row 1: current estimated remaining + quick actions (校准 / 已加满)
        style.divider(bodyContainer, top = 10, bottom = 10)
        val statusRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusCol = LinearLayout(host).apply { orientation = VERTICAL }
        statusCol.addView(
            style.text(host.getString(R.string.water_tank_settings_current_label), TaskProductVisualStyle.Type(12, 400, 16), secondary = true),
            LayoutParams(-1, -2),
        )
        currentReadout = style.text("—", TaskProductVisualStyle.Type(15, 550, 20), "settings/machine/water-tank/readout").apply {
            fontFeatureSettings = "tnum"
        }
        statusCol.addView(currentReadout, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        statusRow.addView(statusCol, LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })

        calibrateBtn = compactActionPill(
            label = host.getString(R.string.water_tank_action_calibrate),
            tagName = "settings/machine/water-tank/calibrate",
            primary = false,
        ) {
            resolveTargetAddress()?.let(onOpenDetail)
        }
        refillBtn = compactActionPill(
            label = host.getString(R.string.water_tank_action_filled),
            tagName = "settings/machine/water-tank/refill",
            primary = true,
        ) {
            resolveTargetAddress()?.let { addr ->
                store.markRefilled(addr, armUndo = false)
                renderInternal()
            }
        }
        statusRow.addView(calibrateBtn, LayoutParams(-2, dp(40)).apply { marginEnd = dp(8) })
        statusRow.addView(refillBtn, LayoutParams(-2, dp(40)))
        bodyContainer.addView(statusRow, LayoutParams(-1, -2))

        // Row 2: Capacity presets + inline [- 1800 mL +] stepper
        style.divider(bodyContainer, top = 12, bottom = 10)
        bodyContainer.addView(
            style.text(host.getString(R.string.water_tank_settings_capacity_label), TaskProductVisualStyle.Type(14, 550, 20)),
            LayoutParams(-1, -2).apply { bottomMargin = dp(8) },
        )
        val capacityRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val capOptions: List<Pair<Int?, String>> = listOf(
            1500 to "1500",
            1800 to "1800 mL",
            2000 to "2000",
            null to host.getString(R.string.water_tank_settings_capacity_custom),
        )
        capOptions.forEachIndexed { idx, (ml, label) ->
            val chip = optionChip(label, "settings/machine/water-tank/cap-${ml ?: "custom"}") {
                val addr = resolveTargetAddress() ?: return@optionChip
                if (ml != null) {
                    customCapacityExpanded = false
                    store.setCapacityMl(addr, ml)
                } else {
                    customCapacityExpanded = true
                }
                renderInternal()
            }
            capacityPresetButtons[ml] = chip
            capacityRow.addView(chip, LayoutParams(0, dp(44), 1f).apply {
                if (idx > 0) marginStart = dp(8)
            })
        }
        bodyContainer.addView(capacityRow, LayoutParams(-1, -2))

        // Inline [- 1800 mL +] stepper matching SettingsBoilerTargetRow / StudioBoilerPanel
        customStepperRow = LinearLayout(host).apply {
            tag = "settings/machine/water-tank/custom-stepper"
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(style.page)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1).coerceAtLeast(1), style.border)
            }
            visibility = View.GONE
        }
        capacityMinusBtn = stepperButton("−", R.string.water_tank_settings_capacity_decrease, "settings/machine/water-tank/cap-minus") {
            resolveTargetAddress()?.let { addr ->
                val cur = store.recordFor(addr).capacityMl
                store.setCapacityMl(addr, cur - WaterTankPolicy.CAPACITY_STEP_ML)
                renderInternal()
            }
        }
        capacityValueView = style.text("1800 mL", TaskProductVisualStyle.Type(15, 550, 20), "settings/machine/water-tank/cap-value").apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        capacityPlusBtn = stepperButton("+", R.string.water_tank_settings_capacity_increase, "settings/machine/water-tank/cap-plus") {
            resolveTargetAddress()?.let { addr ->
                val cur = store.recordFor(addr).capacityMl
                store.setCapacityMl(addr, cur + WaterTankPolicy.CAPACITY_STEP_ML)
                renderInternal()
            }
        }
        customStepperRow.addView(capacityMinusBtn, LayoutParams(dp(48), dp(44)))
        customStepperRow.addView(capacityValueView, LayoutParams(0, -2, 1f))
        customStepperRow.addView(capacityPlusBtn, LayoutParams(dp(48), dp(44)))
        bodyContainer.addView(customStepperRow, LayoutParams(-1, -2).apply { topMargin = dp(8) })

        filterHintView = style.text(
            host.getString(R.string.water_tank_settings_filter_hint),
            TaskProductVisualStyle.Type(12, 400, 17),
            "settings/machine/water-tank/filter-hint",
            secondary = true,
        ).apply {
            visibility = View.GONE
        }
        bodyContainer.addView(filterHintView, LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // Row 3: Low-water alert threshold [15% | 20% | 25% | 关闭] + dynamic mL preview
        style.divider(bodyContainer, top = 12, bottom = 10)
        val thresholdHead = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        thresholdHead.addView(
            style.text(host.getString(R.string.water_tank_settings_threshold_label), TaskProductVisualStyle.Type(14, 550, 20)),
            LayoutParams(0, -2, 1f),
        )
        thresholdSubLabel = style.text("", TaskProductVisualStyle.Type(12, 500, 16), "settings/machine/water-tank/threshold-ml", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }
        thresholdHead.addView(thresholdSubLabel, LayoutParams(-2, -2))
        bodyContainer.addView(thresholdHead, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val thresholdRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        WaterTankPolicy.LOW_THRESHOLD_PRESETS.forEachIndexed { idx, pct ->
            val label = if (pct == 0) host.getString(R.string.water_tank_settings_threshold_off) else "$pct%"
            val chip = optionChip(label, "settings/machine/water-tank/threshold-$pct") {
                resolveTargetAddress()?.let { addr ->
                    store.setLowThresholdPercent(addr, pct)
                    renderInternal()
                }
            }
            thresholdButtons[pct] = chip
            thresholdRow.addView(chip, LayoutParams(0, dp(44), 1f).apply {
                if (idx > 0) marginStart = dp(8)
            })
        }
        bodyContainer.addView(thresholdRow, LayoutParams(-1, -2))
    }

    private fun compactActionPill(label: String, tagName: String, primary: Boolean, onClick: () -> Unit): Button =
        Button(host).apply {
            tag = tagName
            text = label
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            style.apply(this, TaskProductVisualStyle.Type(13, 550, 18))
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(56)
            minimumWidth = dp(56)
            minHeight = dp(40)
            minimumHeight = dp(40)
            setPadding(dp(12), 0, dp(12), 0)
            setTextColor(if (primary) palette.primaryPillText else style.ink)
            val radius = dp(999).toFloat()
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(if (primary) palette.primaryPillFill else palette.secondaryPillFill)
                    if (!primary) setStroke(dp(1).coerceAtLeast(1), palette.secondaryPillStroke)
                },
                GradientDrawable().apply { cornerRadius = radius; setColor(Color.WHITE) },
            )
            setOnClickListener { onClick() }
        }

    private fun optionChip(label: String, tagName: String, onClick: () -> Unit): Button =
        Button(host).apply {
            tag = tagName
            text = label
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            style.apply(this, TaskProductVisualStyle.Type(13, 550, 18))
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { onClick() }
        }

    private fun stepperButton(symbol: String, cdRes: Int, tagName: String, onClick: () -> Unit): Button =
        Button(host).apply {
            tag = tagName
            text = symbol
            contentDescription = host.getString(cdRes)
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            style.apply(this, TaskProductVisualStyle.Type(18, 550, 22))
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(0, 0, 0, 0)
            setTextColor(
                ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                    intArrayOf(style.onDisabled, style.ink),
                ),
            )
            val fill = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = dp(9).toFloat()
                setStroke(dp(1).coerceAtLeast(1), style.border)
            }
            background = RippleDrawable(ColorStateList.valueOf(style.selected), fill, fill)
            setOnClickListener { onClick() }
        }

    private fun resolveTargetAddress(): String? =
        currentAddress
            ?: store.lastActiveMachineAddress()
            ?: host.getSharedPreferences("devices", android.content.Context.MODE_PRIVATE)
                .getString("coffee", null)
                ?.let(WaterTankMeter::normalizeAddressOrNull)

    fun render(service: MobileService?) {
        currentAddress = service?.waterTankAddress
            ?: store.lastActiveMachineAddress()
            ?: host.getSharedPreferences("devices", android.content.Context.MODE_PRIVATE)
                .getString("coffee", null)
                ?.let(WaterTankMeter::normalizeAddressOrNull)
        val settings = service?.snapshot?.settings
        liveSupplyMode = when {
            settings != null -> if (settings.flags and 0x02 != 0) WaterSupplyMode.PLUMBED else WaterSupplyMode.TANK
            else -> currentAddress?.let { store.recordFor(it).lastWaterSupply } ?: WaterSupplyMode.UNKNOWN
        }
        liveFilterInstalled = settings?.filterInstalled
            ?: currentAddress?.let { store.recordFor(it).lastFilterInstalled }
        renderInternal()
    }

    private fun renderInternal() {
        val addr = resolveTargetAddress()
        val rec = addr?.let(store::recordFor) ?: WaterTankRecord(address = "00:00:00:00:00:00")
        val plumbed = liveSupplyMode == WaterSupplyMode.PLUMBED

        syncingSwitch = true
        enableSwitch.isEnabled = addr != null && !plumbed
        if (enableSwitch.isChecked != rec.enabled) enableSwitch.isChecked = rec.enabled
        syncingSwitch = false

        if (plumbed) {
            plumbedNotice.visibility = View.VISIBLE
            bodyContainer.visibility = View.GONE
            return
        }
        plumbedNotice.visibility = View.GONE
        bodyContainer.visibility = if (rec.enabled && addr != null) View.VISIBLE else View.GONE
        if (bodyContainer.visibility != View.VISIBLE) return

        // Current readout
        currentReadout.text = when {
            !rec.calibrated -> host.getString(R.string.water_tank_state_uncalibrated_short)
            rec.remainingTenthsMl <= 0 -> host.getString(R.string.water_tank_state_empty)
            else -> host.getString(
                R.string.water_tank_state_approx_percent,
                WaterTankFormatter.formatHonestVolume(rec.remainingTenthsMl),
                rec.percentInt,
            )
        }

        // Capacity chips + custom stepper
        val isPreset = rec.capacityMl in WaterTankPolicy.CAPACITY_PRESETS_ML
        val showStepper = customCapacityExpanded || !isPreset
        val chipRadius = dp(10).toFloat()
        capacityPresetButtons.forEach { (ml, btn) ->
            val selected = if (ml == null) showStepper else (!showStepper && rec.capacityMl == ml)
            styleChip(btn, selected, chipRadius)
        }
        customStepperRow.visibility = if (showStepper) View.VISIBLE else View.GONE
        capacityValueView.text = "${rec.capacityMl} mL"
        capacityMinusBtn.isEnabled = rec.capacityMl > WaterTankPolicy.MIN_CAPACITY_ML
        capacityPlusBtn.isEnabled = rec.capacityMl < WaterTankPolicy.MAX_CAPACITY_ML

        // Conditional filter hint (firmware >= 1.1.4 filterInstalled == true && capacity == 1800)
        val showFilterHint = liveFilterInstalled == true && rec.capacityMl == WaterTankPolicy.DEFAULT_CAPACITY_ML
        filterHintView.visibility = if (showFilterHint) View.VISIBLE else View.GONE

        // Threshold chips + mL preview
        thresholdButtons.forEach { (pct, btn) ->
            styleChip(btn, rec.lowThresholdPercent == pct, chipRadius)
        }
        if (rec.lowThresholdPercent > 0) {
            thresholdSubLabel.visibility = View.VISIBLE
            thresholdSubLabel.text = host.getString(
                R.string.water_tank_settings_threshold_volume,
                WaterTankFormatter.formatThresholdMl(rec.capacityMl, rec.lowThresholdPercent),
            )
        } else {
            thresholdSubLabel.visibility = View.GONE
        }
    }

    private fun styleChip(btn: Button, selected: Boolean, radiusPx: Float) {
        btn.setTextColor(if (selected) palette.primaryPillText else style.ink)
        btn.background = RippleDrawable(
            ColorStateList.valueOf(style.selected),
            GradientDrawable().apply {
                cornerRadius = radiusPx
                setColor(if (selected) palette.primaryPillFill else palette.secondaryPillFill)
                if (!selected) setStroke(dp(1).coerceAtLeast(1), palette.secondaryPillStroke)
            },
            GradientDrawable().apply { cornerRadius = radiusPx; setColor(Color.WHITE) },
        )
    }
}
