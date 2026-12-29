package io.openhoyi.mobile

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import kotlin.math.roundToInt

/**
 * Replaces the CJK `●` glyph with an exact geometrically centered circle (`6~6.5dp`) while keeping
 * `"● <label>"` intact as the underlying CharSequence text for accessibility and UI tests.
 */
internal class StatusDotSpan(
    private val diameterPx: Float,
    val color: Int,
) : ReplacementSpan() {
    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int = diameterPx.roundToInt()

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        val oldColor = paint.color
        val oldStyle = paint.style
        val oldAntiAlias = paint.isAntiAlias
        val fm = paint.fontMetrics
        val cy = y + (fm.ascent + fm.descent) * 0.5f
        val r = diameterPx * 0.5f
        paint.color = color
        paint.style = Paint.Style.FILL
        paint.isAntiAlias = true
        canvas.drawCircle(x + r, cy, r, paint)
        paint.color = oldColor
        paint.style = oldStyle
        paint.isAntiAlias = oldAntiAlias
    }
}

/**
 * Minimal header chip for standalone secondary Activities (`BeanPreparationActivity`,
 * `DeviceHubActivity`, `TodayBeanMenuActivity`).
 *
 * Visible ONLY while Studio preheat is actively warming (not yet at target): renders a compact
 * neutral `● 预热中` / `● Preheating` pill (30dp visual / 48dp touch target, zero header expansion).
 * Automatically hides once target temperature is reached (`READY`) or preheat ends.
 * Tapping opens a crisp, elevated 2-line info popover (Line 1: curve name, Line 2: live & target
 * temperature) + direct 1-tap danger-outlined cancel button.
 */
internal class StudioPreheatChipView(
    private val activity: ThemedActivity,
) : FrameLayout(activity) {
    private val style = TaskProductVisualStyle(activity)
    private var lastSnapshot = StudioPreheatNavPresentation.Snapshot(StudioPreheatNavPresentation.Mode.STANDBY)
    private var lastOwner: MobileService? = null
    private var popover: PopupWindow? = null
    private var popoverCurveView: TextView? = null
    private var popoverTempView: TextView? = null
    private var popoverCancelBtn: Button? = null

    private val chipText = TextView(activity).apply {
        tag = "studio/preheat-chip/label"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = TaskTypography.face(activity, 500)
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setPadding(style.dp(10), 0, style.dp(10), 0)
    }

    init {
        tag = "studio/preheat-chip"
        visibility = View.GONE
        minimumHeight = style.dp(48)
        minimumWidth = style.dp(48)
        isClickable = true
        isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        keepOwnBackdropTreatment()

        addView(
            chipText,
            LayoutParams(LayoutParams.WRAP_CONTENT, style.dp(30), Gravity.CENTER),
        )
        applyChipVisuals()
        setOnClickListener { togglePopover() }
    }

    private fun applyChipVisuals() {
        val dark = HoyiUi.dark(activity)
        val radius = style.dp(if (style.studio) 999 else 10).toFloat()
        val strokePx = style.dp(1).coerceAtLeast(1)
        val pill = GradientDrawable().apply {
            setColor(style.surface)
            cornerRadius = radius
            setStroke(strokePx, style.border)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        val ripple = RippleDrawable(ColorStateList.valueOf(style.selected), pill, mask)
        background = InsetDrawable(ripple, 0, style.dp(9), 0, style.dp(9))
        chipText.setTextColor(style.ink)

        val label = activity.getString(R.string.preheat_chip_warming)
        val dotPx = 6f * activity.resources.displayMetrics.density
        val spanned = SpannableString("● $label").apply {
            setSpan(
                StatusDotSpan(diameterPx = dotPx, color = StudioPreheatNavPresentation.amberDotColor(dark)),
                0,
                1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        chipText.text = spanned
        contentDescription = label
    }

    fun present(owner: MobileService?) {
        lastOwner = owner
        val snapshot = owner?.snapshot
        val now = MobileMonotonicClock.elapsedRealtime()
        val idle = snapshot?.let {
            LiveTelemetry.machineDisplay(it.coffee, it.coffeeState, it.coffeeAt, now) as? IdleTelemetry
        }
        val shotActive = owner?.manualShotActive == true || owner?.shotState in setOf(
            ExtractionState.STARTING,
            ExtractionState.RUNNING,
            ExtractionState.STOP_REQUESTED,
        )
        val app = activity.application as MobileApplication
        val curveName = owner?.effectivePreheatProfileId?.let { id ->
            runCatching { app.curves.find(id)?.name }.getOrNull()
        }
        val model = StudioPreheatNavPresentation.resolve(
            running = owner?.running == true,
            coffeeState = snapshot?.coffeeState ?: DeviceState.DISCONNECTED,
            preparationState = owner?.brewPreparationState ?: BrewPreparation.State.IDLE,
            effectiveTargetC = owner?.effectivePreheatTargetC,
            correctedHundredthsC = owner?.displayCorrectedBrewTemperature(now) ?: owner?.currentCorrectedBrewTemperature(),
            curveName = curveName,
            canCancel = owner?.running == true && owner.manualShotActive != true && owner.brewWaitCancelBlock == null,
            shotActive = shotActive,
            sleepRaw = idle?.sleepStateRaw,
        )
        lastSnapshot = model

        if (!model.showsSecondaryChip) {
            dismissPopover()
            if (visibility != View.GONE) visibility = View.GONE
            return
        }
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        updatePopoverContent()
    }

    private fun togglePopover() {
        if (popover?.isShowing == true) {
            dismissPopover()
            return
        }
        if (!lastSnapshot.isWarming || activity.isFinishing || activity.isDestroyed) return

        val dark = HoyiUi.dark(activity)
        val cardRadius = style.dp(14).toFloat()
        val strokePx = style.dp(1).coerceAtLeast(1)
        val elevatedFill = if (dark) 0xFF202227.toInt() else style.surface
        val crispBorder = ColorUtils.setAlphaComponent(style.ink, if (dark) 64 else 38)

        val shadowWrap = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(12))
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "studio/preheat-chip/popover"
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            background = GradientDrawable().apply {
                setColor(elevatedFill)
                cornerRadius = cardRadius
                setStroke(strokePx, crispBorder)
            }
            elevation = style.dp(14).toFloat()
            keepOwnBackdropTreatment()
        }
        val headerView = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(activity, 500)
            includeFontPadding = false
            setTextColor(style.muted)
            text = activity.getString(R.string.preheat_info_title)
        }
        val curveView = TextView(activity).apply {
            tag = "studio/preheat-chip/curve"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = TaskTypography.face(activity, 550)
            includeFontPadding = false
            setTextColor(style.ink)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val tempView = TextView(activity).apply {
            tag = "studio/preheat-chip/temp"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(activity, 400)
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            setTextColor(style.muted)
            setSingleLine(false)
            maxLines = Int.MAX_VALUE
            ellipsize = null
        }
        val cancelBtn = Button(activity).apply {
            tag = "studio/preheat-chip/cancel"
            style.button(this, outline = true)
            setTextColor(ColorStateList.valueOf(activity.getColor(R.color.mobile_danger)))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            text = activity.getString(R.string.preheat_nav_cancel)
            setOnClickListener {
                dismissPopover()
                lastOwner?.cancelBrewPreparation()
            }
        }

        container.addView(headerView, LinearLayout.LayoutParams(-1, -2))
        container.addView(curveView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        container.addView(tempView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        container.addView(cancelBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        shadowWrap.addView(container, LayoutParams(-1, -2))

        popoverCurveView = curveView
        popoverTempView = tempView
        popoverCancelBtn = cancelBtn
        updatePopoverContent()

        val cardWidthPx = style.dp(256).coerceAtMost((activity.resources.displayMetrics.widthPixels - style.dp(24)).coerceAtLeast(style.dp(204)))
        val popupWidthPx = cardWidthPx + style.dp(16)
        val popup = PopupWindow(shadowWrap, popupWidthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 0f
            setOnDismissListener {
                if (popover === this) {
                    popover = null
                    popoverCurveView = null
                    popoverTempView = null
                    popoverCancelBtn = null
                }
            }
        }
        popover = popup
        val xOff = (width - popupWidthPx + style.dp(8)).coerceAtMost(style.dp(8))
        popup.showAsDropDown(this, xOff, style.dp(2))
    }

    private fun updatePopoverContent() {
        val target = lastSnapshot.targetC ?: return
        val temp = lastSnapshot.formattedTemp()
        val curve = lastSnapshot.curveName?.takeIf { it.isNotBlank() }
        popoverCurveView?.let { view ->
            if (curve != null) {
                view.text = curve
                view.visibility = View.VISIBLE
            } else {
                view.visibility = View.GONE
            }
        }
        popoverTempView?.text = activity.getString(R.string.preheat_info_body_no_curve, temp, target)
        popoverCancelBtn?.isEnabled = lastSnapshot.canCancel
    }

    fun dismissPopover() {
        popover?.dismiss()
        popover = null
        popoverCurveView = null
        popoverTempView = null
        popoverCancelBtn = null
    }

    override fun onDetachedFromWindow() {
        dismissPopover()
        super.onDetachedFromWindow()
    }
}
