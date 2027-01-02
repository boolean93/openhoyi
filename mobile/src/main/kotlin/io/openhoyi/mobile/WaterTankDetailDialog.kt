package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Water-tank level detail & instant visual calibration modal:
 * - Tablet: centered dialog (`maxWidthDp = 420`)
 * - Phone portrait: bottom-anchored sheet
 *
 * Implements designer v2 spec:
 * - Header: `水箱水位` + `容量设置 ›` + vector `×`
 * - Optional subtle warm amber offline `cupCount` drift hint
 * - Hero card: tabular remaining (10 mL precision) + `%` + 10dp progress bar with 1.5dp threshold tick
 * - Meta row: `本箱已用` + `上次加满`
 * - Visual calibration: 4 equal monochrome pills (`满水` / `3/4` / `半箱` / `1/4`) + 50 mL continuous slider (instant apply)
 * - Full-width primary CTA: `已加满水 · 重置为 1,800 mL`
 * - Honest disclaimer footer
 */
internal class WaterTankDetailDialog(
    private val activity: Activity,
    private val address: String,
    private val store: WaterTankStore,
    private val liveStateProvider: () -> WaterTankDisplayState?,
    private val onOpenCapacitySettings: () -> Unit,
    private val onDismissed: () -> Unit = {},
) {
    private val style = TaskProductVisualStyle(activity)
    private val palette = WaterTankPalette(activity, style)
    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val isPhonePortrait: Boolean =
        activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
            activity.resources.configuration.smallestScreenWidthDp < 600

    private val driftBanner: TextView
    private val heroVolume: TextView
    private val heroPercent: TextView
    private val heroProgress: WaterTankProgressBarView
    private val dispensedValue: TextView
    private val lastRefillValue: TextView
    private val presetButtons = mutableListOf<Pair<Float, Button>>()
    private val slider: SeekBar
    private val sliderLabel: TextView
    private val refillCta: Button

    private var updatingSlider = false
    private var unsubscribe: (() -> Unit)? = null
    val dialog: AlertDialog

    init {
        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "water-tank-detail-shell"
            background = GradientDrawable().apply {
                setColor(style.surface)
                val r = dp(20).toFloat()
                if (isPhonePortrait) {
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = r
                }
                if (style.studio) setStroke(dp(1).coerceAtLeast(1), style.border)
            }
        }

        // Header: title + 容量设置 › + ×
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setPadding(dp(20), dp(12), dp(8), dp(8))
        }
        val title = style.text(
            activity.getString(R.string.water_tank_detail_title),
            TaskProductVisualStyle.section,
            "water-tank-detail/title",
        )
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))

        val settingsTrigger = LinearLayout(activity).apply {
            tag = "water-tank-detail/capacity-settings"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(10), 0, dp(6), 0)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.WHITE)
                },
            )
            addView(
                style.text(
                    activity.getString(R.string.water_tank_capacity_settings_action),
                    TaskProductVisualStyle.Type(13, 500, 18),
                    secondary = true,
                ).apply { includeFontPadding = false },
                LinearLayout.LayoutParams(-2, -2),
            )
            addView(
                ImageView(activity).apply {
                    setImageDrawable(WaterTankChevronDrawable(density, style.muted, sizeDp = 12f))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginStart = dp(3) },
            )
        }
        header.addView(settingsTrigger, LinearLayout.LayoutParams(-2, dp(48)))

        val closeButton = Button(activity).apply {
            tag = "water-tank-detail/close"
            text = ""
            contentDescription = activity.getString(R.string.live_recipe_sheet_close)
            minWidth = dp(48); minimumWidth = dp(48); minHeight = dp(48); minimumHeight = dp(48)
            setPadding(0, 0, 0, 0)
            stateListAnimator = null; elevation = 0f
            val disc = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.cardInnerSurface)
                setStroke(dp(1).coerceAtLeast(1), style.border)
            }
            val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            background = InsetDrawable(RippleDrawable(ColorStateList.valueOf(style.selected), disc, mask), dp(8), dp(8), dp(8), dp(8))
            foreground = WaterTankCloseDrawable(density, style.muted)
        }
        header.addView(closeButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        shell.addView(header, LinearLayout.LayoutParams(-1, -2))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(20))
        }

        // Offline drift hint (hidden unless offlineDriftCups > 0)
        driftBanner = style.text(
            "",
            TaskProductVisualStyle.Type(13, 500, 18),
            "water-tank-detail/drift-banner",
        ).apply {
            setTextColor(palette.lowAmber)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(palette.lowAmberSoftFill)
                setStroke(dp(1).coerceAtLeast(1), palette.lowAmberStroke)
            }
            visibility = View.GONE
        }
        body.addView(driftBanner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // Hero card
        val heroCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(palette.cardInnerSurface)
                setStroke(dp(1).coerceAtLeast(1), style.border)
            }
        }
        val heroTop = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            isBaselineAligned = false
        }
        heroVolume = style.text("", TaskProductVisualStyle.Type(28, 700, 34), "water-tank-detail/hero-volume").apply {
            fontFeatureSettings = "tnum"
            includeFontPadding = false
        }
        heroPercent = style.text("", TaskProductVisualStyle.Type(14, 550, 20), "water-tank-detail/hero-percent", secondary = true).apply {
            fontFeatureSettings = "tnum"
            includeFontPadding = false
        }
        heroTop.addView(heroVolume, LinearLayout.LayoutParams(0, -2, 1f))
        heroTop.addView(heroPercent, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        heroCard.addView(heroTop, LinearLayout.LayoutParams(-1, -2))

        heroProgress = WaterTankProgressBarView(activity, barHeightDp = 10f, showThresholdTick = true).apply {
            tag = "water-tank-detail/progress"
        }
        heroCard.addView(heroProgress, LinearLayout.LayoutParams(-1, dp(16)).apply {
            topMargin = dp(10)
            bottomMargin = dp(12)
        })

        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun metaColumn(labelRes: Int, tagName: String): TextView {
            val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            col.addView(
                style.text(activity.getString(labelRes), TaskProductVisualStyle.Type(12, 400, 16), secondary = true),
                LinearLayout.LayoutParams(-1, -2),
            )
            val valView = style.text("—", TaskProductVisualStyle.Type(14, 550, 20), tagName).apply {
                fontFeatureSettings = "tnum"
            }
            col.addView(valView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            metaRow.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            return valView
        }
        dispensedValue = metaColumn(R.string.water_tank_meta_dispensed, "water-tank-detail/dispensed")
        lastRefillValue = metaColumn(R.string.water_tank_meta_last_refill, "water-tank-detail/last-refill")
        heroCard.addView(metaRow, LinearLayout.LayoutParams(-1, -2))
        body.addView(heroCard, LinearLayout.LayoutParams(-1, -2))

        // Visual calibration section: 4 equal pills + continuous 50 mL slider
        val calHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        calHeader.addView(
            style.text(activity.getString(R.string.water_tank_quick_calibrate_title), TaskProductVisualStyle.Type(13, 550, 18), secondary = true),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        sliderLabel = style.text("", TaskProductVisualStyle.Type(13, 550, 18), "water-tank-detail/slider-label").apply {
            fontFeatureSettings = "tnum"
        }
        calHeader.addView(sliderLabel, LinearLayout.LayoutParams(-2, -2))
        body.addView(calHeader, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(16)
            bottomMargin = dp(8)
        })

        val pillRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val presets = listOf(
            1.0f to R.string.water_tank_preset_full,
            0.75f to R.string.water_tank_preset_three_quarters,
            0.5f to R.string.water_tank_preset_half,
            0.25f to R.string.water_tank_preset_quarter,
        )
        presets.forEachIndexed { index, (fraction, labelRes) ->
            val btn = Button(activity).apply {
                tag = "water-tank-detail/preset-$index"
                text = activity.getString(labelRes)
                isAllCaps = false
                stateListAnimator = null
                elevation = 0f
                style.apply(this, TaskProductVisualStyle.Type(13, 550, 18))
                gravity = Gravity.CENTER
                includeFontPadding = false
                minHeight = dp(44)
                minimumHeight = dp(44)
                setPadding(dp(4), 0, dp(4), 0)
                setOnClickListener {
                    val rec = store.recordFor(address)
                    val targetMl = ((rec.capacityMl * fraction) / 50f).roundToInt() * 50
                    store.calibrateRemainingMl(address, targetMl.coerceIn(0, rec.capacityMl))
                }
            }
            presetButtons += fraction to btn
            pillRow.addView(btn, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                if (index > 0) marginStart = dp(8)
            })
        }
        body.addView(pillRow, LinearLayout.LayoutParams(-1, -2))

        slider = SeekBar(activity).apply {
            tag = "water-tank-detail/slider"
            minimumHeight = dp(48)
            progressTintList = ColorStateList.valueOf(palette.normalFill)
            thumbTintList = ColorStateList.valueOf(palette.normalFill)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || updatingSlider) return
                    val rec = store.recordFor(address)
                    val ml = (progress * WaterTankPolicy.CAPACITY_STEP_ML).coerceIn(0, rec.capacityMl)
                    store.calibrateRemainingMl(address, ml)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        body.addView(slider, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // Bottom full-width primary CTA
        refillCta = Button(activity).apply {
            tag = "water-tank-detail/refill-cta"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            style.apply(this, TaskProductVisualStyle.Type(15, 550, 20))
            gravity = Gravity.CENTER
            includeFontPadding = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setTextColor(palette.primaryPillText)
            val radius = dp(999).toFloat()
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(palette.primaryPillFill)
                },
                GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener {
                store.markRefilled(address, armUndo = false)
                render()
            }
        }
        body.addView(refillCta, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(14) })

        // Bottom honest disclaimer
        val disclaimer = style.text(
            activity.getString(R.string.water_tank_disclaimer),
            TaskProductVisualStyle.Type(12, 400, 17),
            "water-tank-detail/disclaimer",
            secondary = true,
        ).apply {
            gravity = Gravity.CENTER
            alpha = 0.78f
        }
        body.addView(disclaimer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val scroller = ScrollView(activity).apply {
            isFillViewport = false
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))

        dialog = AlertDialog.Builder(activity).setView(shell).create()
        closeButton.setOnClickListener { dialog.dismiss() }
        settingsTrigger.setOnClickListener {
            dialog.dismiss()
            onOpenCapacitySettings()
        }
        dialog.setOnShowListener {
            val window = dialog.window ?: return@setOnShowListener
            window.setBackgroundDrawableResource(android.R.color.transparent)
            if (isPhonePortrait) {
                window.setGravity(Gravity.BOTTOM)
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
                window.decorView.setPadding(0, 0, 0, 0)
            } else {
                AppDialog.size(dialog, activity, style, maxWidthDp = 420)
            }
        }
        dialog.setOnDismissListener {
            unsubscribe?.invoke()
            unsubscribe = null
            onDismissed()
        }
        unsubscribe = store.observe { activity.runOnUiThread { if (dialog.isShowing) render() } }
        render()
        dialog.show()
    }

    fun render() {
        val display = liveStateProvider()
        val rec = display?.record ?: store.recordFor(address)
        val visualState = display?.visualState ?: when {
            !rec.calibrated -> WaterTankVisualState.UNCALIBRATED
            rec.remainingTenthsMl <= 0 -> WaterTankVisualState.EMPTY
            rec.isLowByPrediction -> WaterTankVisualState.LOW
            else -> WaterTankVisualState.NORMAL
        }
        val isEmpty = visualState == WaterTankVisualState.EMPTY
        val isLow = visualState == WaterTankVisualState.LOW || visualState == WaterTankVisualState.TAIL_WATER_C16
        val isUncalibrated = visualState == WaterTankVisualState.UNCALIBRATED

        if (rec.offlineDriftCups > 0) {
            driftBanner.visibility = View.VISIBLE
            driftBanner.text = activity.getString(R.string.water_tank_drift_hint, rec.offlineDriftCups)
        } else {
            driftBanner.visibility = View.GONE
        }

        heroVolume.text = if (isUncalibrated) {
            activity.getString(R.string.water_tank_state_uncalibrated_short)
        } else {
            WaterTankFormatter.formatDetailRemainingMl(rec.remainingTenthsMl)
        }
        heroVolume.setTextColor(
            when {
                isEmpty -> palette.emptyRed
                isLow -> palette.lowAmber
                isUncalibrated -> style.muted
                else -> style.ink
            },
        )
        heroPercent.text = if (isUncalibrated) "" else "${rec.percentInt}%"

        val fillColor = when {
            isEmpty -> palette.emptyRed
            isLow -> palette.lowAmber
            else -> palette.normalFill
        }
        heroProgress.render(
            fraction = if (isEmpty || isUncalibrated) 0f else rec.fillFraction,
            fillColor = fillColor,
            trackColor = if (isEmpty) palette.emptyRedTrackTint else palette.normalTrack,
            dashedEmpty = isUncalibrated,
            dashedStrokeColor = palette.dashedTrackStroke,
            thresholdFraction = if (rec.lowThresholdPercent > 0) rec.lowThresholdPercent / 100f else 0f,
            tickColor = palette.thresholdTickUncovered,
            coveredTickColor = palette.thresholdTickCovered,
            animate = true,
        )

        dispensedValue.text = WaterTankFormatter.formatDispensedVolume(rec.cycleDispensedTenthsMl)
        lastRefillValue.text = formatLastRefill(rec.lastRefillAtMs)

        // Update 4 quick calibration pills
        val currentRounded50 = ((rec.remainingTenthsMl / 10.0) / 50.0).roundToInt() * 50
        val pillRadius = dp(999).toFloat()
        presetButtons.forEach { (fraction, btn) ->
            val targetMl = ((rec.capacityMl * fraction) / 50f).roundToInt() * 50
            val selected = rec.calibrated && abs(currentRounded50 - targetMl) <= 25
            btn.setTextColor(if (selected) palette.primaryPillText else style.ink)
            btn.background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                GradientDrawable().apply {
                    cornerRadius = pillRadius
                    setColor(if (selected) palette.primaryPillFill else palette.secondaryPillFill)
                    if (!selected) setStroke(dp(1).coerceAtLeast(1), palette.secondaryPillStroke)
                },
                GradientDrawable().apply {
                    cornerRadius = pillRadius
                    setColor(Color.WHITE)
                },
            )
        }

        // Update 50 mL step slider
        val maxSteps = (rec.capacityMl / WaterTankPolicy.CAPACITY_STEP_ML).coerceAtLeast(1)
        val curSteps = (currentRounded50 / WaterTankPolicy.CAPACITY_STEP_ML).coerceIn(0, maxSteps)
        updatingSlider = true
        if (slider.max != maxSteps) slider.max = maxSteps
        if (slider.progress != curSteps) slider.progress = curSteps
        updatingSlider = false
        sliderLabel.text = if (isUncalibrated) "0 / ${WaterTankFormatter.formatExactCapacityMl(rec.capacityMl)}"
        else "${WaterTankFormatter.formatDetailRemainingMl(rec.remainingTenthsMl)} / ${WaterTankFormatter.formatExactCapacityMl(rec.capacityMl)}"

        refillCta.text = activity.getString(
            R.string.water_tank_action_full_reset,
            WaterTankFormatter.formatExactCapacityMl(rec.capacityMl),
        )
    }

    private fun formatLastRefill(wallMs: Long?): String {
        if (wallMs == null || wallMs <= 0L) return activity.getString(R.string.water_tank_meta_never)
        val locale = (activity.application as? MobileApplication)?.languagePreferences?.current?.locale
            ?: activity.resources.configuration.locales[0]
        val date = Date(wallMs)
        return if (DateUtils.isToday(wallMs)) {
            DateFormat.getTimeInstance(DateFormat.SHORT, locale).format(date)
        } else {
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(date)
        }
    }
}
