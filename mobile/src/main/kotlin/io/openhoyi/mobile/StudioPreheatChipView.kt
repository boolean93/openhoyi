package io.openhoyi.mobile

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.ExtractionState

/**
 * Compact 30dp visual (48dp touch target) preheat header chip for standalone secondary Activities
 * (BeanPreparationActivity, DeviceHubActivity, TodayBeanMenuActivity, MachineSettingsActivity).
 * Tapping opens an inline mini action popover: [Return to Extraction] + two-step [Cancel Preheat].
 */
internal class StudioPreheatChipView(
    private val activity: ThemedActivity,
    private val onReturnToExtraction: () -> Unit = { defaultReturnToExtraction(activity) },
) : FrameLayout(activity) {
    private val style = TaskProductVisualStyle(activity)
    private val handler = Handler(Looper.getMainLooper())
    private val twoStepCancel = TwoStepCancelController()
    private val resetArmTask = Runnable { refreshPopoverButtons() }

    private var wallpaperPhotoActive = false
    private var lastPhase = StudioPreheatNavPresentation.Phase.IDLE
    private var lastSnapshot = StudioPreheatNavPresentation.Snapshot(StudioPreheatNavPresentation.Phase.IDLE)
    private var lastOwner: MobileService? = null
    private var popover: PopupWindow? = null
    private var popoverTitle: TextView? = null
    private var popoverCancelBtn: Button? = null

    private val chipText = TextView(activity).apply {
        tag = "studio/preheat-chip/label"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = TaskTypography.face(activity, 550)
        fontFeatureSettings = "tnum"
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
        setOnClickListener { togglePopover() }

        observeActiveWallpaper((activity.application as MobileApplication).pageBackgrounds) { photo ->
            wallpaperPhotoActive = photo
            applyChipStyle(lastSnapshot)
        }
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
            coffeeState = snapshot?.coffeeState ?: io.openhoyi.session.DeviceState.DISCONNECTED,
            preparationState = owner?.brewPreparationState ?: BrewPreparation.State.IDLE,
            effectiveTargetC = owner?.effectivePreheatTargetC,
            correctedHundredthsC = owner?.displayCorrectedBrewTemperature(now) ?: owner?.currentCorrectedBrewTemperature(),
            curveName = curveName,
            canCancel = owner?.running == true && owner.manualShotActive != true && owner.brewWaitCancelBlock == null,
            shotActive = shotActive,
            sleepRaw = idle?.sleepStateRaw,
        )
        if (StudioPreheatNavPresentation.shouldTriggerReadyHaptic(lastPhase, model.phase, onExtractionScreen = false)) {
            performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
                else HapticFeedbackConstants.LONG_PRESS,
            )
        }
        lastPhase = model.phase
        lastSnapshot = model

        if (!model.active) {
            twoStepCancel.reset()
            dismissPopover()
            if (visibility != View.GONE) visibility = View.GONE
            return
        }
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        applyChipStyle(model)
        updatePopoverContent()
    }

    private fun applyChipStyle(model: StudioPreheatNavPresentation.Snapshot) {
        if (!model.active) return
        val dark = HoyiUi.dark(activity)
        val palette = StudioPreheatNavPresentation.colors(model.phase, style.studio, dark, wallpaperPhotoActive)
        val radius = style.dp(if (style.studio) 999 else 10).toFloat()
        val strokePx = style.dp(1).coerceAtLeast(1)
        val pill = GradientDrawable().apply {
            setColor(palette.background)
            cornerRadius = radius
            setStroke(strokePx, palette.border)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        val ripple = RippleDrawable(ColorStateList.valueOf(style.selected), pill, mask)
        background = InsetDrawable(ripple, 0, style.dp(9), 0, style.dp(9))
        chipText.setTextColor(palette.ink)

        val target = model.targetC ?: return
        val temp = model.formattedTemp()
        val label: CharSequence = when (model.phase) {
            StudioPreheatNavPresentation.Phase.READY -> activity.getString(R.string.preheat_chip_ready, target)
            StudioPreheatNavPresentation.Phase.COOLING -> {
                val raw = "● " + activity.getString(R.string.preheat_chip_cooling, temp, target)
                SpannableString(raw).apply {
                    setSpan(ForegroundColorSpan(palette.dot), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            StudioPreheatNavPresentation.Phase.HEATING -> {
                val raw = "● " + activity.getString(R.string.preheat_chip_heating, temp, target)
                SpannableString(raw).apply {
                    setSpan(ForegroundColorSpan(palette.dot), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            StudioPreheatNavPresentation.Phase.IDLE -> ""
        }
        if (chipText.text.toString() != label.toString()) {
            chipText.text = label
        }
        contentDescription = label.toString()
    }

    private fun togglePopover() {
        if (popover?.isShowing == true) {
            dismissPopover()
            return
        }
        if (!lastSnapshot.active || activity.isFinishing || activity.isDestroyed) return
        twoStepCancel.reset()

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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = TaskTypography.face(activity, 550)
            fontFeatureSettings = "tnum"
            setTextColor(style.ink)
        }
        val noteView = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = TaskTypography.face(activity, 400)
            setTextColor(style.muted)
            text = activity.getString(R.string.preheat_chip_pop_note)
        }
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val goBtn = Button(activity).apply {
            tag = "studio/preheat-chip/return-extraction"
            style.button(this, primary = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            text = activity.getString(R.string.preheat_nav_return_extraction)
            setOnClickListener {
                dismissPopover()
                onReturnToExtraction()
            }
        }
        val cancelBtn = Button(activity).apply {
            tag = "studio/preheat-chip/cancel"
            style.button(this, outline = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { handlePopoverCancelTap() }
        }
        btnRow.addView(goBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = style.dp(6)
        })
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        container.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        container.addView(noteView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        container.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        popoverTitle = titleView
        popoverCancelBtn = cancelBtn
        updatePopoverContent()

        val widthPx = style.dp(264).coerceAtMost((activity.resources.displayMetrics.widthPixels - style.dp(24)).coerceAtLeast(style.dp(200)))
        val popup = PopupWindow(container, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = style.dp(if (dark) 12 else 8).toFloat()
            setOnDismissListener {
                handler.removeCallbacks(resetArmTask)
                twoStepCancel.reset()
                if (popover === this) {
                    popover = null
                    popoverTitle = null
                    popoverCancelBtn = null
                }
            }
        }
        popover = popup
        val xOff = (width - widthPx).coerceAtMost(0)
        popup.showAsDropDown(this, xOff, style.dp(2))
    }

    private fun handlePopoverCancelTap() {
        val now = MobileMonotonicClock.elapsedRealtime()
        when (twoStepCancel.tap(now)) {
            TwoStepCancelController.Outcome.ARMED -> {
                refreshPopoverButtons()
                handler.removeCallbacks(resetArmTask)
                handler.postDelayed(resetArmTask, StudioPreheatBackgroundPolicy.TWO_STEP_ARM_TIMEOUT_MS)
            }
            TwoStepCancelController.Outcome.CONFIRMED -> {
                handler.removeCallbacks(resetArmTask)
                dismissPopover()
                lastOwner?.cancelBrewPreparation()
            }
        }
    }

    private fun updatePopoverContent() {
        val titleView = popoverTitle ?: return
        val target = lastSnapshot.targetC ?: return
        val temp = lastSnapshot.formattedTemp()
        titleView.text = when (lastSnapshot.phase) {
            StudioPreheatNavPresentation.Phase.READY -> activity.getString(R.string.preheat_chip_pop_ready, lastSnapshot.correctedHundredthsC?.let { temp } ?: lastSnapshot.formattedTargetTemp())
            StudioPreheatNavPresentation.Phase.COOLING -> activity.getString(R.string.preheat_chip_pop_cooling, target, temp)
            StudioPreheatNavPresentation.Phase.HEATING -> activity.getString(R.string.preheat_chip_pop_heating, target, temp)
            StudioPreheatNavPresentation.Phase.IDLE -> ""
        }
        refreshPopoverButtons()
    }

    private fun refreshPopoverButtons() {
        val cancelBtn = popoverCancelBtn ?: return
        val armed = twoStepCancel.isArmed(MobileMonotonicClock.elapsedRealtime())
        val dark = HoyiUi.dark(activity)
        val palette = StudioPreheatNavPresentation.colors(lastSnapshot.phase, style.studio, dark, wallpaperPhotoActive)
        cancelBtn.isEnabled = lastSnapshot.canCancel
        if (armed) {
            cancelBtn.text = activity.getString(R.string.preheat_nav_cancel_confirm)
            cancelBtn.setTextColor(palette.dangerInk)
            cancelBtn.background = GradientDrawable().apply {
                setColor(palette.dangerBg)
                cornerRadius = style.dp(if (style.studio) 14 else 12).toFloat()
            }
        } else {
            cancelBtn.text = activity.getString(R.string.preheat_nav_cancel)
            style.button(cancelBtn, outline = true)
            cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            cancelBtn.minHeight = style.dp(48)
            cancelBtn.minimumHeight = style.dp(48)
        }
    }

    fun dismissPopover() {
        handler.removeCallbacks(resetArmTask)
        popover?.dismiss()
        popover = null
        popoverTitle = null
        popoverCancelBtn = null
    }

    override fun onDetachedFromWindow() {
        dismissPopover()
        super.onDetachedFromWindow()
    }

    companion object {
        internal fun defaultReturnToExtraction(activity: ThemedActivity) {
            val intent = Intent(activity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_EXTRACTION, true)
            activity.startActivity(intent)
        }
    }
}
