package io.openhoyi.mobile

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState

/**
 * Minimal header chip for standalone secondary Activities (`BeanPreparationActivity`,
 * `DeviceHubActivity`, `TodayBeanMenuActivity`).
 *
 * Visible ONLY while Studio preheat is actively warming (not yet at target): renders a compact
 * neutral `● 预热中` / `● Preheating` pill (30dp visual / 48dp touch target, zero header expansion).
 * Automatically hides once target temperature is reached (`READY`) or preheat ends.
 * Tapping opens a lightweight info popover showing live/target temp & curve name + direct 1-tap cancel.
 */
internal class StudioPreheatChipView(
    private val activity: ThemedActivity,
) : FrameLayout(activity) {
    private val style = TaskProductVisualStyle(activity)
    private var lastSnapshot = StudioPreheatNavPresentation.Snapshot(StudioPreheatNavPresentation.Mode.STANDBY)
    private var lastOwner: MobileService? = null
    private var popover: PopupWindow? = null
    private var popoverDetail: TextView? = null
    private var popoverCancelBtn: Button? = null

    private val chipText = TextView(activity).apply {
        tag = "studio/preheat-chip/label"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = TaskTypography.face(activity, 500)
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
        val spanned = SpannableString("● $label").apply {
            setSpan(
                ForegroundColorSpan(StudioPreheatNavPresentation.amberDotColor(dark)),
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
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "studio/preheat-chip/popover"
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = cardRadius
                setStroke(strokePx, style.border)
            }
            elevation = style.dp(8).toFloat()
            keepOwnBackdropTreatment()
        }
        val titleView = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = TaskTypography.face(activity, 550)
            setTextColor(style.ink)
            text = activity.getString(R.string.preheat_info_title)
        }
        val detailView = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(activity, 400)
            fontFeatureSettings = "tnum"
            setTextColor(style.muted)
        }
        val cancelBtn = Button(activity).apply {
            tag = "studio/preheat-chip/cancel"
            style.button(this, outline = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            text = activity.getString(R.string.preheat_nav_cancel)
            setOnClickListener {
                dismissPopover()
                lastOwner?.cancelBrewPreparation()
            }
        }

        container.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        container.addView(detailView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        container.addView(cancelBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        popoverDetail = detailView
        popoverCancelBtn = cancelBtn
        updatePopoverContent()

        val widthPx = style.dp(248).coerceAtMost((activity.resources.displayMetrics.widthPixels - style.dp(24)).coerceAtLeast(style.dp(196)))
        val popup = PopupWindow(container, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = style.dp(if (dark) 12 else 8).toFloat()
            setOnDismissListener {
                if (popover === this) {
                    popover = null
                    popoverDetail = null
                    popoverCancelBtn = null
                }
            }
        }
        popover = popup
        val xOff = (width - widthPx).coerceAtMost(0)
        popup.showAsDropDown(this, xOff, style.dp(2))
    }

    private fun updatePopoverContent() {
        val detail = popoverDetail ?: return
        val target = lastSnapshot.targetC ?: return
        val temp = lastSnapshot.formattedTemp()
        detail.text = lastSnapshot.curveName?.let { name ->
            activity.getString(R.string.preheat_info_body_with_curve, name, temp, target)
        } ?: activity.getString(R.string.preheat_info_body_no_curve, temp, target)
        popoverCancelBtn?.isEnabled = lastSnapshot.canCancel
    }

    fun dismissPopover() {
        popover?.dismiss()
        popover = null
        popoverDetail = null
        popoverCancelBtn = null
    }

    override fun onDetachedFromWindow() {
        dismissPopover()
        super.onDetachedFromWindow()
    }
}
