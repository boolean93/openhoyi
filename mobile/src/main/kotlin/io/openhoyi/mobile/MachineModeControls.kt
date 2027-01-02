package io.openhoyi.mobile

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import io.openhoyi.protocol.MachineSettingChange

/** Two independent wire bits. Missing readback uses disabled labels, never a writable default. */
internal class MachineModeControls(context: Context, private val submit: (MachineSettingChange.LeverMode) -> Unit, private val settingsPanel: Boolean) : LinearLayout(context) {
    constructor(context: Context, submit: (MachineSettingChange.LeverMode) -> Unit) : this(context, submit, false)
    constructor(context: Context, settingsPanel: Boolean, submit: (MachineSettingChange.LeverMode) -> Unit) :
        this(context, submit, settingsPanel)
    private var rendering = false
    private var widePanel = false
    internal var bentoFillRow = false
    private val light = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK !=
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    fun setWidePanel(wide: Boolean) {
        if (!settingsPanel || widePanel == wide) return
        widePanel = wide
        paintSettingsSegments()
    }
    private fun paintSettingsSegments() {
        listOf(mode, logic).forEach {
            if (style.studio) it.colors(style.primary, style.primary, ink = style.onPrimary)
            else if (widePanel && light) it.colors(style.selected, style.selected, ink = style.ink, stroke = style.accent)
            else it.colors(style.primary, style.primary)
        }
    }
    private val style = TaskProductVisualStyle(context)
    private val palette = CurveEditorColors(context)
    private var pressure = false
    private var flow = false
    private var pressureBeforeFlow = false
    private val mode: CurveEditorSegments = toggle("machine-mode/control", R.string.curve_control_pressure, R.string.curve_control_flow) { selected ->
        val next = CurveModeSelection(flow, pressure, pressureBeforeFlow).selectFlow(selected)
        pressureBeforeFlow = next.pressureBeforeFlow
        submit(MachineSettingChange.LeverMode(next.pressure, next.flow))
    }
    private val logic: CurveEditorSegments = toggle("machine-mode/logic", R.string.curve_control_constant, R.string.curve_control_follow) { selected -> submit(MachineSettingChange.LeverMode(selected, flow)) }
    private val row = LinearLayout(context).apply { orientation = HORIZONTAL; isBaselineAligned = false }
    private val status = android.widget.TextView(context).apply {
        textSize = 12f; setTextColor(context.getColor(R.color.mobile_muted))
        visibility = View.GONE
    }
    init {
        orientation = VERTICAL
        isBaselineAligned = false
        tag = "machine-mode-controls"
        addView(row, LayoutParams(-1, -2))
        row.addView(mode, LayoutParams(-2, -2))
        row.addView(logic, LayoutParams(-2, -2).apply { marginStart = dp(12) })
        addView(status, LayoutParams(-1, -2))
    }
    fun preserveHomeBackdrop() {
        // Each segment already owns a rounded track. Only the transient bare status needs a shield.
        mode.keepOwnBackdropTreatment()
        logic.keepOwnBackdropTreatment()
        status.protectRoundedBackdropContent(style.surface, dp(8), horizontalOutset = dp(4))
    }
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun toggle(key: String, first: Int, second: Int, change: (Boolean) -> Unit): CurveEditorSegments =
        CurveEditorSegments(context, style, context.getString(first), context.getString(second)).apply {
            tag = key; compact()
            onSelected = { checked ->
                if (!rendering && isEnabled) {
                    // Keep the observed selection until the machine acknowledges the write.
                    select(if (key.endsWith("control")) flow else pressure)
                    mode.isEnabled = false
                    logic.isEnabled = false
                    change(checked)
                }
            }
        }
    private fun android.widget.TextView.showLabel(value: String) {
        if (text.toString() != value) text = value
    }
    fun render(owner: MobileService?) {
        val settings = owner?.snapshot?.settings
        rendering = true
        pressure = settings?.flags?.and(0x80) != 0 && settings != null
        flow = settings?.flags?.and(0x40) != 0 && settings != null
        mode.select(flow); logic.select(pressure)
        if (style.studio) mode.colors(style.primary, style.primary, ink = style.onPrimary)
        else if (!settingsPanel) mode.colors(palette.pressureFill, palette.flowFill)
        logic.labels(context.getString(if (flow) R.string.curve_control_slow else R.string.curve_control_constant),
            context.getString(if (flow) R.string.curve_control_fast else R.string.curve_control_follow))
        if (style.studio) logic.colors(style.primary, style.primary, ink = style.onPrimary)
        else if (settingsPanel) paintSettingsSegments() else logic.colors(palette.fill(flow), palette.fill(flow))
        val known = settings != null
        val enabled = known && if (settingsPanel) {
            MachineSettingsEditGate.canQueueSetting(owner, MachineSettingsWriteQueue.Slot.LEVER_MODE)
        } else {
            MachineSettingsEditGate.allowed(owner)
        }
        listOf(mode, logic).forEach { toggle ->
            if (settingsPanel) toggle.setSelectionVisible(known)
            toggle.isEnabled = enabled
            toggle.contentDescription = if (known)
                context.getString(R.string.machine_mode_title) + " · " + toggle.text
            else context.getString(R.string.machine_mode_missing)
            if (android.os.Build.VERSION.SDK_INT >= 30) toggle.stateDescription =
                if (known) null else context.getString(R.string.machine_mode_missing)
        }
        val state = if (owner?.pendingSetting is MachineSettingChange.LeverMode)
            SettingsOperationFeedback.lever(owner.settingWriteState) else null
        status.visibility = if (state == null) View.GONE else View.VISIBLE
        status.showLabel(state?.let(context::getString).orEmpty())
        contentDescription = context.getString(R.string.machine_mode_title) + (state?.let { " · " + context.getString(it) } ?: "")
        rendering = false
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        mode.layoutParams.width = mode.requiredWidth()
        logic.layoutParams.width = logic.requiredWidth()
        mode.measure(MeasureSpec.makeMeasureSpec(mode.requiredWidth(), MeasureSpec.EXACTLY), free)
        logic.measure(MeasureSpec.makeMeasureSpec(logic.requiredWidth(), MeasureSpec.EXACTLY), free)
        val gapDp = if (bentoFillRow) 8 else 12
        val vertical = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            mode.measuredWidth + logic.measuredWidth + dp(gapDp) > available
        row.orientation = if (vertical) VERTICAL else HORIZONTAL
        (logic.layoutParams as LayoutParams).apply { marginStart = if (vertical) 0 else dp(gapDp) }
        if (settingsPanel || bentoFillRow) {
            val equal = !vertical && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
                maxOf(mode.requiredWidth(), logic.requiredWidth()) * 2 + dp(gapDp) <= available
            listOf(mode, logic).forEach { choice ->
                (choice.layoutParams as LayoutParams).apply {
                    width = if (equal) 0 else choice.requiredWidth()
                    weight = if (equal) 1f else 0f
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Keeps the machine heading in place; narrow windows put controls below it. */
internal class MachineModeHeader(
    context: Context,
    private val heading: LinearLayout,
    private val controls: MachineModeControls,
    private val trailingAction: View? = null,
) : LinearLayout(context) {
    private val trailingRow = if (trailingAction != null) LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END
        isBaselineAligned = false
        addView(controls, LayoutParams(-2, -2))
        addView(trailingAction, LayoutParams(trailingAction.minimumWidth, trailingAction.minimumHeight).apply {
            marginStart = (resources.displayMetrics.density * 4).toInt()
        })
    } else null

    init {
        tag = "product/home/machine-status"; gravity = android.view.Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        addView(heading, LayoutParams(0, -2, 1f))
        addView(trailingRow ?: controls, LayoutParams(-2, -2))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rightView: View = trailingRow ?: controls
        gravity = android.view.Gravity.CENTER_VERTICAL or
            (if (heading.visibility == View.GONE) android.view.Gravity.END else android.view.Gravity.START)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        heading.measure(free, free); rightView.measure(free, free)
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val stacked = (if (heading.visibility == View.GONE) 0 else heading.measuredWidth) + rightView.measuredWidth + (resources.displayMetrics.density * 12).toInt() > available
        orientation = if (stacked) VERTICAL else HORIZONTAL
        (heading.layoutParams as LayoutParams).apply { width = if (stacked) -1 else 0; weight = if (stacked) 0f else 1f }
        (rightView.layoutParams as LayoutParams).apply {
            width = if (stacked) -1 else -2; marginStart = if (stacked) 0 else (resources.displayMetrics.density * 12).toInt()
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
