package io.openhoyi.mobile

import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPrinterRegistry
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.PrinterConnectionPolicy
import io.openhoyi.printer.TransportKind
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.session.CupResetTracker
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ScaleSelectionPolicy
import io.openhoyi.session.SleepNowTracker

/**
 * Shared v3 minimalist visual primitives for all 6 Devices & Links detail panes.
 *
 * Visual rules:
 * - Frameless Hero header directly on workspace backdrop (never wrapped in a white card)
 * - Single-layer surface card (`surface` + `1dp border`, zero nested rounded inner boxes)
 * - `1dp` horizontal hairline dividers between rows inside cards
 * - Horizontal switch rows (`LinearLayout.HORIZONTAL`, `CENTER_VERTICAL`) so switches never wrap to line 2 on phones
 * - Quiet `6.5dp` status dots + muted inline status words (zero loud mint-green pills)
 * - Restrained button weights: at most one Primary solid CTA per screen (only for connect/choose when offline/unbound)
 */
internal object DeviceHubChrome {
    enum class StatusTone { LIVE, WARN, DANGER, NEUTRAL }

    fun dotColor(context: Context, style: TaskProductVisualStyle, tone: StatusTone): Int = when (tone) {
        StatusTone.LIVE -> context.getColor(R.color.mobile_success)
        StatusTone.WARN -> ScaleStudioChrome.toneColor(style, ScaleStatusTone.CAUTION)
        StatusTone.DANGER -> context.getColor(R.color.mobile_danger)
        StatusTone.NEUTRAL -> wallpaperTint(style.muted, 150)
    }

    fun statusTextColor(
        context: Context,
        style: TaskProductVisualStyle,
        warning: ExtractionHistoryVisualStyle,
        tone: StatusTone,
    ): Int = when (tone) {
        StatusTone.LIVE -> style.ink
        StatusTone.WARN -> warning.warningInk
        StatusTone.DANGER -> context.getColor(R.color.mobile_danger)
        StatusTone.NEUTRAL -> style.muted
    }

    data class StatusIndicator(
        val row: LinearLayout,
        val dot: View,
        val label: TextView,
        var lastColor: Int = Int.MIN_VALUE,
    )

    fun statusIndicator(
        context: Context,
        style: TaskProductVisualStyle,
        labelTag: String? = null,
        textSizeSp: Int = 13,
    ): StatusIndicator {
        val row = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val dotSize = style.dp(7)
        val dot = View(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val label = style.text("", TaskProductVisualStyle.Type(textSizeSp, 500, textSizeSp + 6), labelTag, secondary = true).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(dot, LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = style.dp(6) })
        row.addView(label, LinearLayout.LayoutParams(-2, -2))
        return StatusIndicator(row, dot, label)
    }

    fun styleStatus(
        indicator: StatusIndicator,
        context: Context,
        style: TaskProductVisualStyle,
        warning: ExtractionHistoryVisualStyle,
        text: String,
        tone: StatusTone,
        alwaysMutedText: Boolean = false,
    ) {
        updateText(indicator.label, text)
        val dotCol = dotColor(context, style, tone)
        if (indicator.lastColor != dotCol) {
            indicator.lastColor = dotCol
            indicator.dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotCol)
            }
        }
        val txtCol = if (alwaysMutedText && tone != StatusTone.DANGER && tone != StatusTone.WARN) {
            style.muted
        } else {
            statusTextColor(context, style, warning, tone)
        }
        if (indicator.label.currentTextColor != txtCol) {
            indicator.label.setTextColor(txtCol)
        }
    }

    fun isDark(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    fun hairlineColor(context: Context): Int =
        if (isDark(context)) 0x13FFFFFF else 0x130D0D0F

    fun cardStrokeColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0x1CFFFFFF
        isDark(context) -> 0x16FFFFFF
        photo -> 0x140D0D0F
        else -> 0x110D0D0F
    }

    fun heroIconStrokeColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0x1CFFFFFF
        isDark(context) -> 0x14FFFFFF
        photo -> 0x140D0D0F
        else -> 0x110D0D0F
    }

    private fun disabledFillColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0x12FFFFFF
        isDark(context) -> 0xFF18181B.toInt()
        photo -> 0x0D0D0D0F
        else -> 0xFFE8E8E3.toInt()
    }

    private fun disabledTextColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0x59FFFFFF
        isDark(context) -> 0xFF5A5A60.toInt()
        photo -> 0x590D0D0F
        else -> 0xFF9C9CA2.toInt()
    }

    private fun subtleFillColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0x1FFFFFFF
        isDark(context) -> 0x0EFFFFFF
        photo -> 0xADFFFFFF.toInt()
        else -> 0xDBFFFFFF.toInt()
    }

    private fun subtleStrokeColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0x29FFFFFF
        isDark(context) -> 0x21FFFFFF
        photo -> 0x1F0D0D0F
        else -> 0x1A0D0D0F
    }

    private fun subtleTextColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0xFFFFFFFF.toInt()
        isDark(context) -> 0xFFF5F5F7.toInt()
        else -> 0xFF0D0D0F.toInt()
    }

    private fun subtleRippleColor(context: Context): Int =
        if (isDark(context)) 0xFF26262C.toInt() else 0xFFE6E6E1.toInt()

    private fun cardSecondaryFillColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0x1FFFFFFF
        isDark(context) -> 0xFF1E1E22.toInt()
        photo -> 0xADFFFFFF.toInt()
        else -> 0xFFF7F7F5.toInt()
    }

    private fun cardSecondaryStrokeColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0x29FFFFFF
        isDark(context) -> 0x20FFFFFF
        photo -> 0x1F0D0D0F
        else -> 0x180D0D0F
    }

    private fun dangerTextColor(context: Context): Int =
        if (isDark(context)) 0xFFF07569.toInt() else 0xFFB9382C.toInt()

    private fun dangerRippleColor(context: Context): Int =
        if (isDark(context)) 0x21F07569 else 0x14B9382C

    private fun ghostTextColor(context: Context, photo: Boolean): Int = when {
        isDark(context) && photo -> 0xFFD4D4DA.toInt()
        isDark(context) -> 0xFFA1A1A8.toInt()
        photo -> 0xFF4D4C49.toInt()
        else -> 0xFF58585E.toInt()
    }

    private fun ghostRippleColor(context: Context): Int =
        if (isDark(context)) 0x14FFFFFF else 0x0F0D0D0F

    private fun pillShape(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = Color.TRANSPARENT,
        strokePx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = radiusPx
        if (strokePx > 0 && strokeColor != Color.TRANSPARENT) {
            setStroke(strokePx, strokeColor)
        }
    }

    private fun insetButtonBackground(
        enabledFill: Int,
        enabledStroke: Int,
        strokePx: Int,
        rippleColor: Int,
        disabledFill: Int?,
        radiusPx: Float,
        insetYPx: Int,
    ): StateListDrawable {
        val enabledDrawable = RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            InsetDrawable(pillShape(enabledFill, radiusPx, enabledStroke, strokePx), 0, insetYPx, 0, insetYPx),
            InsetDrawable(pillShape(Color.WHITE, radiusPx), 0, insetYPx, 0, insetYPx),
        )
        val disabledDrawable = if (disabledFill != null) {
            InsetDrawable(pillShape(disabledFill, radiusPx), 0, insetYPx, 0, insetYPx)
        } else {
            InsetDrawable(pillShape(Color.TRANSPARENT, radiusPx), 0, insetYPx, 0, insetYPx)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), disabledDrawable)
            addState(intArrayOf(), enabledDrawable)
        }
    }

    private fun resetButtonChrome(button: Button, style: TaskProductVisualStyle, spec: DeviceHubV3Policy.ActionButtonSpec) {
        style.apply(button, TaskProductVisualStyle.Type(spec.textSizeSp, spec.textWeight, spec.lineHeightSp))
        button.isAllCaps = false
        button.backgroundTintList = null
        button.stateListAnimator = null
        button.elevation = 0f
        button.gravity = Gravity.CENTER
        button.alpha = 1f
        val touchPx = style.dp(spec.touchHeightDp)
        button.minWidth = touchPx
        button.minimumWidth = touchPx
        button.minHeight = touchPx
        button.minimumHeight = touchPx
    }

    fun applyTopBarScanButtonStyle(
        button: Button,
        context: Context,
        style: TaskProductVisualStyle,
        photo: Boolean,
    ) {
        val spec = DeviceHubV3Policy.topBarScanPillPaddingDp
        style.apply(button, TaskProductVisualStyle.Type(spec.textSizeSp, spec.textWeight, spec.lineHeightSp))
        button.isAllCaps = false
        button.backgroundTintList = null
        button.stateListAnimator = null
        button.elevation = 0f
        button.gravity = Gravity.CENTER
        button.alpha = 1f
        val touchPx = style.dp(spec.touchHeightDp)
        button.minWidth = touchPx
        button.minimumWidth = touchPx
        button.minHeight = touchPx
        button.minimumHeight = touchPx
        button.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(disabledTextColor(context, photo), subtleTextColor(context, photo)),
            ),
        )
        button.background = insetButtonBackground(
            enabledFill = subtleFillColor(context, photo),
            enabledStroke = subtleStrokeColor(context, photo),
            strokePx = DeviceHubV3Policy.STROKE_WIDTH_PX,
            rippleColor = subtleRippleColor(context),
            disabledFill = disabledFillColor(context, photo),
            radiusPx = style.dp(spec.radiusDp).toFloat(),
            insetYPx = style.dp(spec.insetYDp),
        )
        // InsetDrawable reports (0, insetY, 0, insetY) intrinsic padding which View.setBackground()
        // applies by clobbering horizontal padding to 0. Re-apply explicit pill padding every time.
        button.setPaddingRelative(
            style.dp(spec.startDp),
            style.dp(spec.verticalDp),
            style.dp(spec.endDp),
            style.dp(spec.verticalDp),
        )
    }

    fun cleanCard(style: TaskProductVisualStyle, tag: String, photo: Boolean): LinearLayout =
        style.column(tag).apply {
            setPadding(style.dp(16), style.dp(2), style.dp(16), style.dp(2))
            keepOwnBackdropTreatment()
            applyCardSurface(this, style, photo)
        }

    fun applyCardSurface(card: View, style: TaskProductVisualStyle, photo: Boolean) {
        val fill = if (photo) wallpaperTint(style.surface, 208) else style.surface
        card.background = pillShape(
            fillColor = fill,
            radiusPx = style.dp(16).toFloat(),
            strokeColor = cardStrokeColor(card.context, photo),
            strokePx = DeviceHubV3Policy.STROKE_WIDTH_PX,
        )
    }

    fun hairline(style: TaskProductVisualStyle, parent: LinearLayout, tag: String? = null): View =
        View(parent.context).apply {
            this.tag = tag
            setBackgroundColor(hairlineColor(parent.context))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            parent.addView(this, LinearLayout.LayoutParams(-1, DeviceHubV3Policy.STROKE_WIDTH_PX))
        }

    fun warningBanner(
        style: TaskProductVisualStyle,
        warning: ExtractionHistoryVisualStyle,
        tag: String,
        isDanger: Boolean = false,
    ): TextView = style.text("", TaskProductVisualStyle.auxiliary, tag).apply {
        setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
        keepOwnBackdropTreatment()
        if (isDanger) {
            val danger = context.getColor(R.color.mobile_danger)
            setTextColor(danger)
            background = GradientDrawable().apply {
                setColor(wallpaperTint(danger, 26))
                cornerRadius = style.dp(12).toFloat()
                setStroke(DeviceHubV3Policy.STROKE_WIDTH_PX, wallpaperTint(danger, 92))
            }
        } else {
            setTextColor(warning.warningInk)
            background = GradientDrawable().apply {
                setColor(warning.warningSurface)
                cornerRadius = style.dp(12).toFloat()
                setStroke(DeviceHubV3Policy.STROKE_WIDTH_PX, warning.warningBorder)
            }
        }
    }

    fun heroIconTile(context: Context, style: TaskProductVisualStyle, iconRes: Int, photo: Boolean = false): FrameLayout =
        FrameLayout(context).apply {
            keepOwnBackdropTreatment()
            applyHeroIconSurface(this, style, photo)
            addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(style.ink)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(style.dp(26), style.dp(26), Gravity.CENTER),
            )
        }

    fun applyHeroIconSurface(tile: View, style: TaskProductVisualStyle, photo: Boolean) {
        val fill = if (photo) wallpaperTint(style.surface, 208) else style.surface
        tile.background = pillShape(
            fillColor = fill,
            radiusPx = style.dp(12).toFloat(),
            strokeColor = heroIconStrokeColor(tile.context, photo),
            strokePx = DeviceHubV3Policy.STROKE_WIDTH_PX,
        )
    }

    /** Frameless Hero header sitting directly on the workspace background (zero card wrapper). */
    fun heroHeader(
        visual: SettingsVisualStyle,
        iconTile: View,
        titleView: TextView,
        statusRow: View,
        subtitleView: TextView,
        actionsView: View,
        tag: String,
    ): View {
        val style = visual.palette
        val titleLine = SettingsWrappingActions(titleView.context, style.dp(10)).apply {
            centerRows = true
            addView(titleView)
            addView(statusRow)
        }
        val textCol = style.column().apply {
            addView(titleLine, LinearLayout.LayoutParams(-1, -2))
            style.add(this, subtitleView, 4)
        }
        val left = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(iconTile, LinearLayout.LayoutParams(style.dp(44), style.dp(44)).apply { marginEnd = style.dp(12) })
            addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return visual.pair(left, actionsView, tag, gapDp = 12).apply {
            setPadding(style.dp(2), style.dp(2), style.dp(2), style.dp(12))
        }
    }

    /**
     * Always-horizontal switch row so trailing switches remain vertically centered on the right
     * on narrow phone portrait widths instead of wrapping onto an empty second line.
     */
    fun switchRow(
        context: Context,
        style: TaskProductVisualStyle,
        title: String,
        desc: String?,
        switchView: HoyiSwitch,
        tag: String,
    ): LinearLayout {
        val row = style.row(tag).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(56)
            setPadding(0, style.dp(10), 0, style.dp(10))
        }
        val left = style.column().apply {
            addView(style.text(title, TaskProductVisualStyle.Type(15, 500, 21)), LinearLayout.LayoutParams(-1, -2))
            if (!desc.isNullOrBlank()) {
                style.add(this, style.text(desc, TaskProductVisualStyle.Type(12, 400, 17), secondary = true), 2)
            }
        }
        row.addView(left, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        row.addView(switchView, LinearLayout.LayoutParams(-2, -2))
        return row
    }

    fun kvRow(
        visual: SettingsVisualStyle,
        label: String,
        desc: String?,
        trailing: View,
        tag: String,
    ): View {
        val style = visual.palette
        val left = style.column().apply {
            addView(style.text(label, TaskProductVisualStyle.Type(15, 500, 21)), LinearLayout.LayoutParams(-1, -2))
            if (!desc.isNullOrBlank()) {
                style.add(this, style.text(desc, TaskProductVisualStyle.Type(12, 400, 17), secondary = true), 2)
            }
        }
        return visual.pair(left, trailing, tag, gapDp = 12).apply {
            minimumHeight = style.dp(54)
            setPadding(0, style.dp(10), 0, style.dp(10))
        }
    }

    data class DisclosureHeader(
        val row: LinearLayout,
        val chevron: ImageView,
        val title: TextView,
    )

    fun disclosureRow(
        context: Context,
        style: TaskProductVisualStyle,
        label: String,
        tag: String,
        onToggle: () -> Unit,
    ): DisclosureHeader {
        val row = style.row(tag).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(52)
            setPadding(0, style.dp(10), 0, style.dp(10))
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                GradientDrawable().apply { setColor(Color.WHITE) },
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onToggle() }
        }
        val title = style.text(label, TaskProductVisualStyle.Type(14, 500, 20), secondary = true)
        val chevron = ImageView(context).apply {
            setImageDrawable(HomeVisualIcon.drawable(context, "chevron", style.muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        row.addView(chevron, LinearLayout.LayoutParams(style.dp(16), style.dp(16)))
        return DisclosureHeader(row, chevron, title)
    }

    fun clickableNavRow(
        context: Context,
        style: TaskProductVisualStyle,
        title: String,
        desc: String?,
        tag: String,
        trailingText: String? = null,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = style.row(tag).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(56)
            setPadding(0, style.dp(10), 0, style.dp(10))
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                GradientDrawable().apply { setColor(Color.WHITE) },
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val left = style.column().apply {
            addView(style.text(title, TaskProductVisualStyle.Type(15, 500, 21)), LinearLayout.LayoutParams(-1, -2))
            if (!desc.isNullOrBlank()) {
                style.add(this, style.text(desc, TaskProductVisualStyle.Type(12, 400, 17), secondary = true), 2)
            }
        }
        val chevron = ImageView(context).apply {
            setImageDrawable(HomeVisualIcon.drawable(context, "chevron", style.muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(left, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        if (!trailingText.isNullOrBlank()) {
            row.addView(
                style.text(trailingText, TaskProductVisualStyle.Type(13, 500, 18), secondary = true).apply {
                    gravity = Gravity.CENTER_VERTICAL
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(4) },
            )
        }
        row.addView(chevron, LinearLayout.LayoutParams(style.dp(16), style.dp(16)))
        return row
    }

    fun applyPrimaryButtonStyle(
        button: Button,
        context: Context,
        style: TaskProductVisualStyle,
        photo: Boolean = false,
    ) {
        val spec = DeviceHubV3Policy.primaryButtonSpec
        resetButtonChrome(button, style, spec)
        val dark = isDark(context)
        val enabledFill = if (dark) 0xFFFFFFFF.toInt() else 0xFF111113.toInt()
        val enabledText = if (dark) 0xFF0D0D0F.toInt() else 0xFFFFFFFF.toInt()
        val ripple = if (dark) 0x260D0D0F else 0x33FFFFFF
        button.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(disabledTextColor(context, photo), enabledText),
            ),
        )
        button.background = insetButtonBackground(
            enabledFill = enabledFill,
            enabledStroke = Color.TRANSPARENT,
            strokePx = spec.strokePx,
            rippleColor = ripple,
            disabledFill = disabledFillColor(context, photo),
            radiusPx = style.dp(spec.radiusDp).toFloat(),
            insetYPx = style.dp(spec.insetYDp),
        )
        button.setPaddingRelative(
            style.dp(spec.paddingHDp),
            style.dp(spec.insetYDp),
            style.dp(spec.paddingHDp),
            style.dp(spec.insetYDp),
        )
    }

    fun applyOutlineButtonStyle(
        button: Button,
        context: Context,
        style: TaskProductVisualStyle,
        photo: Boolean = false,
        danger: Boolean = false,
    ) {
        val spec = DeviceHubV3Policy.secondaryButtonSpec
        resetButtonChrome(button, style, spec)
        button.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(
                    disabledTextColor(context, photo),
                    if (danger) dangerTextColor(context) else subtleTextColor(context, photo),
                ),
            ),
        )
        button.background = insetButtonBackground(
            enabledFill = subtleFillColor(context, photo),
            enabledStroke = subtleStrokeColor(context, photo),
            strokePx = spec.strokePx,
            rippleColor = if (danger) dangerRippleColor(context) else subtleRippleColor(context),
            disabledFill = disabledFillColor(context, photo),
            radiusPx = style.dp(spec.radiusDp).toFloat(),
            insetYPx = style.dp(spec.insetYDp),
        )
        button.setPaddingRelative(
            style.dp(spec.paddingHDp),
            style.dp(spec.insetYDp),
            style.dp(spec.paddingHDp),
            style.dp(spec.insetYDp),
        )
    }

    fun applyCardSecondaryButtonStyle(
        button: Button,
        context: Context,
        style: TaskProductVisualStyle,
        photo: Boolean = false,
        danger: Boolean = false,
    ) {
        val spec = DeviceHubV3Policy.cardSecondaryButtonSpec
        resetButtonChrome(button, style, spec)
        button.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(
                    disabledTextColor(context, photo),
                    if (danger) dangerTextColor(context) else subtleTextColor(context, photo),
                ),
            ),
        )
        button.background = insetButtonBackground(
            enabledFill = cardSecondaryFillColor(context, photo),
            enabledStroke = cardSecondaryStrokeColor(context, photo),
            strokePx = spec.strokePx,
            rippleColor = if (danger) dangerRippleColor(context) else subtleRippleColor(context),
            disabledFill = disabledFillColor(context, photo),
            radiusPx = style.dp(spec.radiusDp).toFloat(),
            insetYPx = style.dp(spec.insetYDp),
        )
        button.setPaddingRelative(
            style.dp(spec.paddingHDp),
            style.dp(spec.insetYDp),
            style.dp(spec.paddingHDp),
            style.dp(spec.insetYDp),
        )
    }

    fun applyGhostButtonStyle(
        button: Button,
        context: Context,
        style: TaskProductVisualStyle,
        photo: Boolean = false,
        danger: Boolean = false,
    ) {
        val spec = DeviceHubV3Policy.ghostButtonSpec
        resetButtonChrome(button, style, spec)
        button.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(
                    disabledTextColor(context, photo),
                    if (danger) dangerTextColor(context) else ghostTextColor(context, photo),
                ),
            ),
        )
        button.background = insetButtonBackground(
            enabledFill = Color.TRANSPARENT,
            enabledStroke = Color.TRANSPARENT,
            strokePx = spec.strokePx,
            rippleColor = if (danger) dangerRippleColor(context) else ghostRippleColor(context),
            disabledFill = null,
            radiusPx = style.dp(spec.radiusDp).toFloat(),
            insetYPx = style.dp(spec.insetYDp),
        )
        button.setPaddingRelative(
            style.dp(spec.paddingHDp),
            style.dp(spec.insetYDp),
            style.dp(spec.paddingHDp),
            style.dp(spec.insetYDp),
        )
    }

    fun primaryButton(context: Context, style: TaskProductVisualStyle, tag: String? = null, photo: Boolean = false): Button =
        Button(context).apply {
            this.tag = tag
            applyPrimaryButtonStyle(this, context, style, photo)
        }

    fun outlineButton(context: Context, style: TaskProductVisualStyle, tag: String? = null, photo: Boolean = false): Button =
        Button(context).apply {
            this.tag = tag
            applyOutlineButtonStyle(this, context, style, photo)
        }

    fun cardSecondaryButton(
        context: Context,
        style: TaskProductVisualStyle,
        tag: String? = null,
        photo: Boolean = false,
        danger: Boolean = false,
    ): Button = Button(context).apply {
        this.tag = tag
        applyCardSecondaryButtonStyle(this, context, style, photo, danger)
    }

    fun ghostButton(
        context: Context,
        style: TaskProductVisualStyle,
        tag: String? = null,
        danger: Boolean = false,
        photo: Boolean = false,
    ): Button = Button(context).apply {
        this.tag = tag
        applyGhostButtonStyle(this, context, style, photo, danger)
    }

    fun styleRestrainedButton(
        button: Button,
        context: Context,
        style: TaskProductVisualStyle,
        primary: Boolean,
        ghost: Boolean = false,
        danger: Boolean = false,
        photo: Boolean = false,
    ) {
        when {
            primary -> applyPrimaryButtonStyle(button, context, style, photo)
            ghost -> applyGhostButtonStyle(button, context, style, photo, danger)
            else -> applyOutlineButtonStyle(button, context, style, photo, danger)
        }
    }

    fun applySegmentedChip(button: Button, style: TaskProductVisualStyle, selected: Boolean) {
        style.apply(button, TaskProductVisualStyle.Type(13, if (selected) 550 else 400, 18), !selected)
        button.backgroundTintList = null
        button.stateListAnimator = null
        button.elevation = 0f
        button.isAllCaps = false
        button.gravity = Gravity.CENTER
        button.textAlignment = View.TEXT_ALIGNMENT_CENTER
        button.setCompoundDrawablesRelative(null, null, null, null)
        button.compoundDrawablePadding = 0
        button.minHeight = style.dp(48)
        button.minimumHeight = style.dp(48)
        button.minWidth = style.dp(48)
        button.minimumWidth = style.dp(48)
        button.setTextColor(if (selected) style.ink else style.muted)
        val insetY = style.dp(6)
        val radius = style.dp(10).toFloat()
        val bg = pillShape(
            fillColor = if (selected) style.selected else Color.TRANSPARENT,
            radiusPx = radius,
            strokeColor = if (selected) style.accent else cardStrokeColor(button.context, photo = false),
            strokePx = DeviceHubV3Policy.STROKE_WIDTH_PX,
        )
        button.background = RippleDrawable(
            ColorStateList.valueOf(style.selected),
            InsetDrawable(bg, 0, insetY, 0, insetY),
            InsetDrawable(pillShape(Color.WHITE, radius), 0, insetY, 0, insetY),
        )
        button.setPaddingRelative(style.dp(12), insetY, style.dp(12), insetY)
    }

    /**
     * Lightweight compact stepper key (`−` / `+`) with 40 dp visual pill height inside a 48 dp touch
     * target, harmonized across light, dark, photo wallpaper, and Classic themes.
     * Always applies typography BEFORE centering and touch bounds so `TaskProductVisualStyle.apply`
     * never overrides `Gravity.CENTER` or `minHeight`.
     */
    fun applyCompactStepperKeyStyle(
        button: Button,
        context: Context,
        style: TaskProductVisualStyle,
        photo: Boolean = false,
    ) {
        style.apply(button, TaskProductVisualStyle.Type(18, 500, 22))
        button.isAllCaps = false
        button.backgroundTintList = null
        button.stateListAnimator = null
        button.elevation = 0f
        button.gravity = Gravity.CENTER
        button.textAlignment = View.TEXT_ALIGNMENT_CENTER
        button.setCompoundDrawablesRelative(null, null, null, null)
        button.compoundDrawablePadding = 0
        val touchW = style.dp(44)
        val touchH = style.dp(48)
        val insetY = style.dp(4) // 48 dp touch target, 40 dp visual height
        button.minWidth = touchW
        button.minimumWidth = touchW
        button.minHeight = touchH
        button.minimumHeight = touchH
        button.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(disabledTextColor(context, photo), subtleTextColor(context, photo)),
            ),
        )
        button.background = insetButtonBackground(
            enabledFill = subtleFillColor(context, photo),
            enabledStroke = subtleStrokeColor(context, photo),
            strokePx = style.dp(1).coerceAtLeast(1),
            rippleColor = subtleRippleColor(context),
            disabledFill = disabledFillColor(context, photo),
            radiusPx = style.dp(10).toFloat(),
            insetYPx = insetY,
        )
        // Re-apply symmetric padding after InsetDrawable assignment so glyph stays optically centered.
        button.setPadding(0, insetY, 0, insetY)
    }

    fun updateText(view: TextView, next: String) {
        if (view.text.toString() != next) view.text = next
    }
}

/**
 * Responsive 2-column (`>= 480dp`) / 1-column (`< 480dp`) key-value parameter grid for inline machine readback.
 * Uses clean horizontal gutter without nested card borders to preserve the v3 minimalist aesthetic.
 */
internal class DeviceHubParameterGrid(
    context: Context,
    private val twoColumnMinWidthPx: Int,
    private val columnGapPx: Int,
) : ViewGroup(context) {
    private var columns = 1
    private val rowHeights = mutableListOf<Int>()

    override fun generateDefaultLayoutParams() = LayoutParams(-1, -2)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val usable = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        columns = if (usable >= twoColumnMinWidthPx) 2 else 1
        val totalGap = columnGapPx * (columns - 1)
        val cellWidth = ((usable - totalGap).coerceAtLeast(0)) / columns
        val widthSpec = MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY)
        val freeHeight = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
        rowHeights.clear()
        var totalHeight = 0
        visible.chunked(columns).forEach { row ->
            var maxH = 0
            row.forEach { child ->
                child.measure(widthSpec, freeHeight)
                maxH = maxOf(maxH, child.measuredHeight)
            }
            val exactH = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.EXACTLY)
            row.forEach { child -> child.measure(widthSpec, exactH) }
            rowHeights += maxH
            totalHeight += maxH
        }
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize(totalHeight + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var y = paddingTop
        visible.chunked(columns).forEachIndexed { rowIdx, row ->
            var x = 0
            row.forEach { child ->
                val left = if (rtl) width - paddingRight - x - child.measuredWidth else paddingLeft + x
                child.layout(left, y, left + child.measuredWidth, y + child.measuredHeight)
                x += child.measuredWidth + columnGapPx
            }
            y += rowHeights.getOrElse(rowIdx) { 0 }
        }
    }
}

/**
 * v3 Coffee Machine Detail Pane:
 * - Frameless Hero (`44dp` icon tile + `咖啡机` + quiet status dot + firmware/asleep meta + restrained actions)
 * - Fault alarm banner ONLY when an actual hardware alarm bit is active
 * - Card 1: Auto-reconnect switch
 * - Card 2: Structured inline active machine parameters (3 semantic groups, 2-column responsive grid on wide screens,
 *   clean empty placeholder before readback arrives; zero redundant popup dialog or hero/maintenance duplication)
 * - Card 3: Standalone flat `设备信息与维护` card (alarm, cup count + short `重置`, conditional filter status, optional MAC)
 */
internal class CoffeeDetailPane(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    parent: LinearLayout,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val app = host.application as MobileApplication
    private val presentation = MachineSettingsPresentation(host)

    private val heroIconTile: FrameLayout
    private val brewLockBanner: TextView
    private val faultBanner: TextView
    private val statusIndicator: DeviceHubChrome.StatusIndicator
    private val subtitleText: TextView
    private val changeBtn: Button
    private val primaryConnBtn: Button
    private var primaryConnWasPrimary: Boolean? = null
    private var photoMode = false

    private val mainCard: LinearLayout
    private val autoReconnectSwitch: HoyiSwitch
    private var updatingAutoSwitch = false

    private val paramsCard: LinearLayout
    private var renderedParamsState: DeviceHubV3Policy.CoffeeReadbackSnapshot? = null
    private var paramsRenderedOnce = false

    private val maintenanceCard: LinearLayout
    private val alarmIndicator: DeviceHubChrome.StatusIndicator
    private val cupCountDesc: TextView
    private val cupResetStatus: TextView
    private val cupResetBtn: Button
    private val recoveryCard: MachineRecoveryCard
    private val cupBlockedBanner: TextView
    private val filterDivider: View
    private val filterRow: View
    private val filterValue: TextView
    private val macDivider: View
    private val macRow: View
    private val macValue: TextView
    private var transientCupBlocked: String? = null

    init {
        heroIconTile = DeviceHubChrome.heroIconTile(host, style, R.drawable.ic_device_espresso_machine, photo = false)
        val titleView = style.text(
            host.getString(R.string.home_coffee),
            TaskProductVisualStyle.Type(22, 700, 28),
            "device-hub/coffee/title",
        )
        statusIndicator = DeviceHubChrome.statusIndicator(host, style, "device-hub/coffee/status-pill")
        subtitleText = style.text("", TaskProductVisualStyle.Type(13, 400, 19), "device-hub/coffee/subtitle", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }

        val headActions = SettingsWrappingActions(host, style.dp(DeviceHubV3Policy.ACTION_GROUP_GAP_DP))
        changeBtn = DeviceHubChrome.outlineButton(host, style, "device-hub/coffee/change").apply {
            text = host.getString(R.string.device_hub_action_change)
            setOnClickListener { host.openBleScanDialog(DeviceRole.COFFEE) }
        }
        primaryConnBtn = DeviceHubChrome.ghostButton(host, style, "device-hub/coffee/connect-toggle").apply {
            setOnClickListener { onPrimaryConnectionClick() }
        }
        headActions.addView(changeBtn)
        headActions.addView(primaryConnBtn)

        parent.addView(
            DeviceHubChrome.heroHeader(visual, heroIconTile, titleView, statusIndicator.row, subtitleText, headActions, "device-hub/coffee/head"),
            LinearLayout.LayoutParams(-1, -2),
        )

        brewLockBanner = DeviceHubChrome.warningBanner(style, warning, "device-hub/coffee/brew-lock").apply {
            text = host.getString(R.string.device_hub_extraction_ble_lock)
            visibility = View.GONE
        }
        style.add(parent, brewLockBanner, 0)

        faultBanner = DeviceHubChrome.warningBanner(style, warning, "device-hub/coffee/fault-banner", isDanger = true).apply {
            visibility = View.GONE
        }
        style.add(parent, faultBanner, 8)

        // Card 1: Auto-Reconnect only
        mainCard = DeviceHubChrome.cleanCard(style, "device-hub/coffee/status-card", photo = false)
        style.add(parent, mainCard, 4)

        autoReconnectSwitch = HoyiSwitch(host).apply {
            tag = "device-hub/coffee/auto-reconnect"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = host.getString(R.string.device_hub_coffee_auto_title)
            isChecked = app.autoConnect.enabled(DeviceRole.COFFEE)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingAutoSwitch) {
                    app.autoConnect.setEnabled(DeviceRole.COFFEE, checked)
                    host.refreshAll()
                }
            }
        }
        mainCard.addView(
            DeviceHubChrome.switchRow(
                host,
                style,
                host.getString(R.string.device_hub_coffee_auto_title),
                host.getString(R.string.device_hub_coffee_auto_desc),
                autoReconnectSwitch,
                "device-hub/coffee/auto-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )

        // Card 2: Structured Inline Active Machine Parameters (No modal popup)
        val paramsHeading = style.text(
            host.getString(R.string.device_hub_coffee_params_title),
            TaskProductVisualStyle.Type(12, 500, 16),
            "device-hub/coffee/params-heading",
            secondary = true,
        ).apply {
            setPadding(style.dp(4), 0, style.dp(4), 0)
        }
        parent.addView(
            paramsHeading,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = style.dp(16)
                bottomMargin = style.dp(8)
            },
        )

        paramsCard = DeviceHubChrome.cleanCard(style, "device-hub/coffee/params-card", photo = false).apply {
            setPadding(
                style.dp(DeviceHubV3Policy.PARAMS_CARD_PADDING_H_DP),
                style.dp(DeviceHubV3Policy.PARAMS_CARD_PADDING_V_DP),
                style.dp(DeviceHubV3Policy.PARAMS_CARD_PADDING_H_DP),
                style.dp(DeviceHubV3Policy.PARAMS_CARD_PADDING_V_DP),
            )
        }
        parent.addView(paramsCard, LinearLayout.LayoutParams(-1, -2))
        renderParamsCard(null)

        // Card 3: Standalone Flat Maintenance Card (No Folding, No Duplicate Firmware)
        val maintenanceHeading = style.text(
            host.getString(R.string.device_hub_coffee_info_maintenance_title),
            TaskProductVisualStyle.Type(12, 500, 16),
            "device-hub/coffee/maintenance-heading",
            secondary = true,
        ).apply {
            setPadding(style.dp(4), 0, style.dp(4), 0)
        }
        parent.addView(
            maintenanceHeading,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = style.dp(16)
                bottomMargin = style.dp(8)
            },
        )

        maintenanceCard = DeviceHubChrome.cleanCard(style, "device-hub/coffee/maintenance-card", photo = false)
        parent.addView(maintenanceCard, LinearLayout.LayoutParams(-1, -2))

        alarmIndicator = DeviceHubChrome.statusIndicator(host, style, "device-hub/coffee/alarm-value")
        maintenanceCard.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_coffee_alarm_label),
                host.getString(R.string.device_hub_coffee_alarm_desc),
                alarmIndicator.row,
                "device-hub/coffee/alarm-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, maintenanceCard)

        val cupsLeft = style.column()
        style.add(cupsLeft, style.text(host.getString(R.string.device_hub_coffee_cups_label), TaskProductVisualStyle.Type(15, 500, 21)))
        cupCountDesc = style.text(
            host.getString(R.string.device_hub_coffee_cups_desc),
            TaskProductVisualStyle.Type(12, 400, 17),
            "product/settings/machine/cup-count",
            secondary = true,
        ).apply { fontFeatureSettings = "tnum" }
        style.add(cupsLeft, cupCountDesc, 2)
        cupResetStatus = style.text("", TaskProductVisualStyle.Type(12, 400, 17), "device-hub/coffee/cup-reset-status", secondary = true).apply {
            visibility = View.GONE
        }
        style.add(cupsLeft, cupResetStatus, 2)
        cupResetBtn = DeviceHubChrome.cardSecondaryButton(host, style, "device-hub/coffee/cup-reset", danger = true).apply {
            text = host.getString(R.string.device_hub_action_reset)
            setOnClickListener { confirmCupReset() }
        }
        maintenanceCard.addView(
            visual.pair(cupsLeft, cupResetBtn, "device-hub/coffee/cups-row", gapDp = 12).apply {
                minimumHeight = style.dp(54)
                setPadding(0, style.dp(10), 0, style.dp(10))
            },
            LinearLayout.LayoutParams(-1, -2),
        )

        recoveryCard = MachineRecoveryCard(
            context = host,
            style = style,
            onConnect = { host.openBleScanDialog(DeviceRole.COFFEE) },
            onRefreshReadback = { host.currentService?.requestMachineSettingsReadback(includeMissingSchedule = true, force = true) },
            onAcknowledge = { showRecoveryConfirmDialog() },
            onOpenMaintenance = { host.openSettingsMachineSection() },
            onDismiss = {
                host.currentService?.dismissUnconfirmedWriteReminder()
                host.refreshAll()
            },
        )
        style.add(maintenanceCard, recoveryCard, 4)

        cupBlockedBanner = DeviceHubChrome.warningBanner(style, warning, "device-hub/coffee/cup-blocked").apply {
            visibility = View.GONE
        }
        style.add(maintenanceCard, cupBlockedBanner, 4)

        filterDivider = DeviceHubChrome.hairline(style, maintenanceCard).apply { visibility = View.GONE }
        filterValue = style.text("", TaskProductVisualStyle.Type(14, 500, 20), "device-hub/coffee/filter-value", secondary = true)
        filterRow = DeviceHubChrome.kvRow(
            visual,
            host.getString(R.string.device_hub_coffee_filter_label),
            null,
            filterValue,
            "device-hub/coffee/filter-row",
        ).apply { visibility = View.GONE }
        maintenanceCard.addView(filterRow, LinearLayout.LayoutParams(-1, -2))

        macDivider = DeviceHubChrome.hairline(style, maintenanceCard)
        macValue = style.text("", TaskProductVisualStyle.Type(13, 400, 18), "device-hub/coffee/mac-value", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }
        macRow = DeviceHubChrome.kvRow(
            visual,
            host.getString(R.string.device_hub_coffee_mac_label),
            null,
            macValue,
            "device-hub/coffee/mac-row",
        )
        maintenanceCard.addView(macRow, LinearLayout.LayoutParams(-1, -2))
    }

    fun setPhotoMode(photo: Boolean) {
        photoMode = photo
        DeviceHubChrome.applyHeroIconSurface(heroIconTile, style, photo)
        DeviceHubChrome.applyCardSurface(mainCard, style, photo)
        DeviceHubChrome.applyCardSurface(paramsCard, style, photo)
        DeviceHubChrome.applyCardSurface(maintenanceCard, style, photo)
        DeviceHubChrome.applyOutlineButtonStyle(changeBtn, host, style, photo)
        DeviceHubChrome.styleRestrainedButton(
            primaryConnBtn,
            host,
            style,
            primary = primaryConnWasPrimary == true,
            ghost = primaryConnWasPrimary != true,
            photo = photo,
        )
        DeviceHubChrome.applyCardSecondaryButtonStyle(cupResetBtn, host, style, photo, danger = true)
    }

    private fun renderParamsCard(readback: DeviceHubV3Policy.CoffeeReadbackSnapshot?) {
        if (paramsRenderedOnce && renderedParamsState == readback) return
        paramsRenderedOnce = true
        renderedParamsState = readback
        paramsCard.removeAllViews()

        if (readback == null) {
            val empty = style.text(
                host.getString(R.string.device_hub_coffee_params_empty),
                TaskProductVisualStyle.Type(13, 400, 19),
                "device-hub/coffee/params-empty",
                secondary = true,
            ).apply {
                setPadding(0, style.dp(14), 0, style.dp(14))
            }
            paramsCard.addView(empty, LinearLayout.LayoutParams(-1, -2))
            return
        }

        readback.groups.forEachIndexed { groupIdx, group ->
            if (groupIdx > 0) DeviceHubChrome.hairline(style, paramsCard)
            val groupTitle = style.text(
                host.getString(
                    when (group.key) {
                        DeviceHubV3Policy.CoffeeParamGroupKey.TEMPERATURE_HEATING -> R.string.device_hub_coffee_group_temp
                        DeviceHubV3Policy.CoffeeParamGroupKey.WATER_MODE -> R.string.device_hub_coffee_group_mode
                        DeviceHubV3Policy.CoffeeParamGroupKey.SLEEP_STANDBY -> R.string.device_hub_coffee_group_standby
                    },
                ),
                TaskProductVisualStyle.Type(12, 550, 16),
                "device-hub/coffee/params-group/${group.key.name}",
                secondary = true,
            ).apply {
                setPadding(
                    0,
                    style.dp(DeviceHubV3Policy.PARAMS_GROUP_TOP_DP),
                    0,
                    style.dp(DeviceHubV3Policy.PARAMS_GROUP_BOTTOM_DP),
                )
            }
            paramsCard.addView(groupTitle, LinearLayout.LayoutParams(-1, -2))

            val grid = DeviceHubParameterGrid(
                context = host,
                twoColumnMinWidthPx = style.dp(480),
                columnGapPx = style.dp(DeviceHubV3Policy.PARAMS_COLUMN_GAP_DP),
            ).apply {
                tag = "device-hub/coffee/params-grid/${group.key.name}"
                setPadding(0, 0, 0, style.dp(8))
            }
            group.items.forEach { entry ->
                val labelView = style.text(
                    paramLabel(entry.key),
                    TaskProductVisualStyle.Type(13, 400, 18),
                    secondary = true,
                )
                val mutedValue = entry.value is DeviceHubV3Policy.CoffeeParamValue.Toggle && !entry.value.enabled
                val valueView = style.text(
                    paramValueText(entry.value),
                    TaskProductVisualStyle.Type(14, 550, 19),
                    "device-hub/coffee/param/${entry.key.name}",
                    secondary = mutedValue,
                ).apply {
                    fontFeatureSettings = "tnum"
                }
                val cell = visual.pair(
                    labelView,
                    valueView,
                    "device-hub/coffee/param-cell/${entry.key.name}",
                    gapDp = 10,
                ).apply {
                    minimumHeight = style.dp(36)
                    setPadding(0, style.dp(7), 0, style.dp(7))
                }
                grid.addView(cell)
            }
            paramsCard.addView(grid, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun paramLabel(key: DeviceHubV3Policy.CoffeeParamItemKey): String = host.getString(
        when (key) {
            DeviceHubV3Policy.CoffeeParamItemKey.BREW_TEMP -> R.string.device_hub_coffee_param_brew_temp
            DeviceHubV3Policy.CoffeeParamItemKey.BREW_COMPENSATION -> R.string.device_hub_coffee_param_brew_comp
            DeviceHubV3Policy.CoffeeParamItemKey.STEAM_TEMP -> R.string.device_hub_coffee_param_steam_temp
            DeviceHubV3Policy.CoffeeParamItemKey.BREW_HEATING -> R.string.device_hub_coffee_param_brew_heat
            DeviceHubV3Policy.CoffeeParamItemKey.STEAM_HEATING -> R.string.device_hub_coffee_param_steam_heat
            DeviceHubV3Policy.CoffeeParamItemKey.WATER_SUPPLY -> R.string.device_hub_coffee_param_water
            DeviceHubV3Policy.CoffeeParamItemKey.LEVER_MODE -> R.string.device_hub_coffee_param_lever_mode
            DeviceHubV3Policy.CoffeeParamItemKey.RUN_MODE -> R.string.device_hub_coffee_param_run_mode
            DeviceHubV3Policy.CoffeeParamItemKey.LIGHTING -> R.string.device_hub_coffee_param_light
            DeviceHubV3Policy.CoffeeParamItemKey.SLEEP_SCHEDULE -> R.string.device_hub_coffee_param_sleep_schedule
            DeviceHubV3Policy.CoffeeParamItemKey.STANDBY_DELAY -> R.string.device_hub_coffee_param_standby_delay
            DeviceHubV3Policy.CoffeeParamItemKey.STANDBY_TEMP -> R.string.device_hub_coffee_param_standby_temp
        },
    )

    private fun paramValueText(value: DeviceHubV3Policy.CoffeeParamValue): String = when (value) {
        is DeviceHubV3Policy.CoffeeParamValue.Celsius -> "${value.value} °C"
        is DeviceHubV3Policy.CoffeeParamValue.TenthsCelsius -> "${value.tenths / 10.0} °C"
        is DeviceHubV3Policy.CoffeeParamValue.Toggle -> host.getString(if (value.enabled) R.string.setting_on else R.string.setting_off)
        is DeviceHubV3Policy.CoffeeParamValue.WaterSupply -> host.getString(if (value.piped) R.string.setting_water_piped else R.string.setting_water_tank)
        is DeviceHubV3Policy.CoffeeParamValue.LeverMode -> host.getString(
            when (value.mode) {
                DeviceHubV3Policy.CoffeeLeverModeValue.PRESSURE_CONSTANT -> R.string.device_hub_coffee_mode_pressure_constant
                DeviceHubV3Policy.CoffeeLeverModeValue.PRESSURE_FOLLOW -> R.string.device_hub_coffee_mode_pressure_follow
                DeviceHubV3Policy.CoffeeLeverModeValue.FLOW_SLOW -> R.string.device_hub_coffee_mode_flow_slow
                DeviceHubV3Policy.CoffeeLeverModeValue.FLOW_FAST -> R.string.device_hub_coffee_mode_flow_fast
            },
        )
        is DeviceHubV3Policy.CoffeeParamValue.RunMode -> host.getString(if (value.studio) R.string.setting_run_studio else R.string.setting_run_cafe)
        is DeviceHubV3Policy.CoffeeParamValue.StandbyMinutes -> when (value.minutes) {
            0 -> host.getString(R.string.machine_settings_standby_never)
            60 -> host.getString(R.string.settings_one_hour)
            120 -> host.getString(R.string.settings_two_hours)
            15, 30 -> host.getString(R.string.machine_settings_minutes, value.minutes.toString())
            else -> host.getString(R.string.settings_readback_standby_nonpreset, value.minutes.toString())
        }
    }

    fun render(service: MobileService?) {
        val snapshot = service?.snapshot
        val state = snapshot?.coffeeState ?: DeviceState.DISCONNECTED
        val ready = state == DeviceState.READY
        val extractionActive = host.isExtractionActive(service)
        val allowed = host.bleActionsAllowed(service)

        brewLockBanner.visibility = if (extractionActive) View.VISIBLE else View.GONE

        val displayCoffeeIdle = LiveTelemetry.machineDisplay(
            snapshot?.coffee,
            state,
            snapshot?.coffeeAt,
            MobileMonotonicClock.elapsedRealtime(),
        ) as? IdleTelemetry
        val coffeeDisplay = DeviceHubV3Policy.coffeeDisplayState(
            coffeeState = state,
            sleepNowState = service?.sleepNowState,
            freshSleepRaw = displayCoffeeIdle?.sleepStateRaw,
            lastSleepRaw = (snapshot?.coffee as? IdleTelemetry)?.sleepStateRaw,
        )

        val downlinkUnresponsive = service?.running == true &&
            service.coffeeDownlinkControlUnresponsive &&
            !TaskShellDeviceStatus.connecting(state)
        val statusLabel = when {
            downlinkUnresponsive -> host.getString(R.string.task_shell_machine_downlink_unresponsive)
            coffeeDisplay == DeviceHubV3Policy.CoffeeDisplayState.CONNECTED -> host.getString(R.string.device_hub_status_connected)
            coffeeDisplay == DeviceHubV3Policy.CoffeeDisplayState.ASLEEP -> host.getString(R.string.device_hub_status_connected_asleep)
            coffeeDisplay == DeviceHubV3Policy.CoffeeDisplayState.ENTERING_SLEEP -> host.getString(R.string.sleep_entering)
            else ->
                if (state == DeviceState.DISCONNECTED) host.getString(R.string.device_hub_status_disconnected)
                else DeviceStatusText.coffeeLabel(host, state, snapshot?.coffeeFailure)
        }
        val statusTone = when {
            downlinkUnresponsive -> DeviceHubChrome.StatusTone.DANGER
            coffeeDisplay == DeviceHubV3Policy.CoffeeDisplayState.CONNECTED -> DeviceHubChrome.StatusTone.LIVE
            coffeeDisplay == DeviceHubV3Policy.CoffeeDisplayState.ASLEEP -> DeviceHubChrome.StatusTone.NEUTRAL
            coffeeDisplay == DeviceHubV3Policy.CoffeeDisplayState.ENTERING_SLEEP -> DeviceHubChrome.StatusTone.WARN
            else -> when {
                state == DeviceState.FAILED || state == DeviceState.UNSUPPORTED -> DeviceHubChrome.StatusTone.DANGER
                TaskShellDeviceStatus.connecting(state) -> DeviceHubChrome.StatusTone.WARN
                else -> DeviceHubChrome.StatusTone.NEUTRAL
            }
        }
        DeviceHubChrome.styleStatus(statusIndicator, host, style, warning, statusLabel, statusTone)

        val fw = service?.coffeeFirmware
        val fwShort = fw?.let { "v${it.major}.${it.minor}.${it.patch}" }
        val autoOn = app.autoConnect.enabled(DeviceRole.COFFEE)
        val fwSegment = fwShort?.let { host.getString(R.string.device_hub_coffee_firmware_short, it) }
        val subText = when {
            coffeeDisplay == DeviceHubV3Policy.CoffeeDisplayState.ASLEEP -> listOfNotNull(
                fwSegment,
                host.getString(R.string.device_hub_coffee_asleep_hint),
            ).joinToString(" · ")
            fwSegment != null -> fwSegment
            !autoOn -> host.getString(R.string.device_hub_coffee_auto_off_meta)
            else -> ""
        }
        DeviceHubChrome.updateText(subtitleText, subText)
        subtitleText.visibility = if (subText.isEmpty()) View.GONE else View.VISIBLE

        val actionKind = CoffeeConnectionGuidance.actionKind(
            state = state,
            failure = snapshot?.coffeeFailure,
            hasRememberedCoffee = host.hasRememberedCoffee(),
        )
        val showChange = ready || (actionKind != CoffeeConnectionGuidance.CoffeeActionKind.CONNECT && host.hasRememberedCoffee())
        changeBtn.visibility = if (showChange) View.VISIBLE else View.GONE
        changeBtn.isEnabled = allowed

        val connIsPrimary = !ready
        if (primaryConnWasPrimary != connIsPrimary) {
            primaryConnWasPrimary = connIsPrimary
            DeviceHubChrome.styleRestrainedButton(
                primaryConnBtn,
                host,
                style,
                primary = connIsPrimary,
                ghost = !connIsPrimary,
                photo = photoMode,
            )
        }
        val connLabel = if (ready) {
            host.getString(R.string.device_hub_action_disconnect)
        } else {
            host.getString(
                when (actionKind) {
                    CoffeeConnectionGuidance.CoffeeActionKind.CONNECTING -> R.string.task_shell_action_connecting
                    CoffeeConnectionGuidance.CoffeeActionKind.CONNECT -> R.string.device_hub_scan_connect
                    CoffeeConnectionGuidance.CoffeeActionKind.REENTER_PASSWORD -> R.string.coffee_guide_password_reenter
                    CoffeeConnectionGuidance.CoffeeActionKind.RETRY -> R.string.coffee_connection_retry
                },
            )
        }
        DeviceHubChrome.updateText(primaryConnBtn, connLabel)
        primaryConnBtn.isEnabled = allowed && (ready || actionKind != CoffeeConnectionGuidance.CoffeeActionKind.CONNECTING)

        // Fault alarm banner appears when an actual alarm bit is raised or downlink control is unresponsive
        val hasAlarm = (snapshot?.alarmBits ?: 0) != 0
        val alarmText = MachineAlarms(host).describe(snapshot?.alarmBits, snapshot?.alarmAt, SystemClock.elapsedRealtime())
        if (hasAlarm) {
            DeviceHubChrome.updateText(faultBanner, alarmText)
            faultBanner.visibility = View.VISIBLE
        } else if (downlinkUnresponsive) {
            DeviceHubChrome.updateText(
                faultBanner,
                "${host.getString(R.string.downlink_unresponsive_dialog_title)} · ${host.getString(R.string.downlink_unresponsive_dialog_body)}",
            )
            faultBanner.visibility = View.VISIBLE
        } else {
            faultBanner.visibility = View.GONE
        }

        updatingAutoSwitch = true
        if (autoReconnectSwitch.isChecked != autoOn) autoReconnectSwitch.isChecked = autoOn
        autoReconnectSwitch.isEnabled = !BuildConfig.MANUAL_REAL_BLE_EXISTING_ID
        updatingAutoSwitch = false

        // Structured inline active machine parameters (no modal dialog)
        val reported = snapshot?.settings
        val readback = DeviceHubV3Policy.coffeeReadbackSnapshot(reported.takeIf { ready })
        renderParamsCard(readback)

        // Flat maintenance details
        DeviceHubChrome.styleStatus(
            alarmIndicator,
            host,
            style,
            warning,
            if (hasAlarm) alarmText else if (ready) host.getString(R.string.device_hub_status_normal) else alarmText,
            when {
                hasAlarm -> DeviceHubChrome.StatusTone.DANGER
                ready -> DeviceHubChrome.StatusTone.LIVE
                else -> DeviceHubChrome.StatusTone.NEUTRAL
            },
            alwaysMutedText = !hasAlarm,
        )

        val simulatedMock = BuildConfig.MOCK_MODE && service?.isFirmwareVmActive != true
        val cupCountFresh = ready && service?.machineSettingsFresh == true
        val cupsText = reported?.cupCount?.takeIf { cupCountFresh }?.let {
            host.resources.getQuantityString(R.plurals.settings_maintenance_cup_count, it, it)
        } ?: host.getString(R.string.settings_maintenance_no_cup_count)
        DeviceHubChrome.updateText(cupCountDesc, "$cupsText · ${host.getString(R.string.device_hub_coffee_cups_desc)}")

        val cupFeedback = SettingsOperationFeedback.cups(service?.cupResetState)
        if (cupFeedback != null) {
            DeviceHubChrome.updateText(
                cupResetStatus,
                host.getString(R.string.machine_settings_cup_status_prefix) + host.getString(cupFeedback),
            )
            cupResetStatus.visibility = View.VISIBLE
        } else {
            cupResetStatus.visibility = View.GONE
        }

        val now = SystemClock.elapsedRealtime()
        val idle = snapshot?.coffee as? io.openhoyi.protocol.IdleTelemetry
        val editable = snapshot != null && MachineSettingsEditGate.allowed(service, snapshot, now)
        val strictEditable = editable && service?.machineSettingQueueActive != true
        cupResetBtn.isEnabled = !simulatedMock && strictEditable &&
            reported?.cupCount?.let { it > 0 && it == idle?.cupCount } == true &&
            service?.sleepNowState !in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP)

        val recoveryGuide = if (simulatedMock) null else service?.machineRecoveryGuide()
        recoveryCard.present(recoveryGuide, presentation)
        val blockedMsg = transientCupBlocked?.takeIf { recoveryGuide == null }.orEmpty()
        cupBlockedBanner.visibility = if (blockedMsg.isEmpty()) View.GONE else View.VISIBLE
        if (blockedMsg.isNotEmpty()) DeviceHubChrome.updateText(cupBlockedBanner, blockedMsg)

        val filterInstalled = readback?.filterInstalled
        val showFilter = filterInstalled != null
        filterDivider.visibility = if (showFilter) View.VISIBLE else View.GONE
        filterRow.visibility = if (showFilter) View.VISIBLE else View.GONE
        if (filterInstalled != null) {
            DeviceHubChrome.updateText(
                filterValue,
                host.getString(if (filterInstalled) R.string.settings_filter_installed else R.string.settings_filter_absent),
            )
        }

        val rememberedMac = if (BuildConfig.MOCK_MODE) null else {
            host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, Context.MODE_PRIVATE)
                .getString("coffee", null)?.takeIf(String::isNotBlank)
        }
        val showMac = rememberedMac != null
        macDivider.visibility = if (showMac) View.VISIBLE else View.GONE
        macRow.visibility = if (showMac) View.VISIBLE else View.GONE
        if (rememberedMac != null) DeviceHubChrome.updateText(macValue, rememberedMac)
    }

    private fun onPrimaryConnectionClick() {
        val service = host.currentService
        val snapshot = service?.snapshot
        val state = snapshot?.coffeeState ?: DeviceState.DISCONNECTED
        if (!host.bleActionsAllowed(service)) {
            Toast.makeText(host, R.string.scale_active_guard, Toast.LENGTH_SHORT).show()
            return
        }
        if (state == DeviceState.READY) {
            service?.disconnect(DeviceRole.COFFEE)
            host.refreshAll()
            return
        }
        val kind = CoffeeConnectionGuidance.actionKind(
            state = state,
            failure = snapshot?.coffeeFailure,
            hasRememberedCoffee = host.hasRememberedCoffee(),
        )
        when (kind) {
            CoffeeConnectionGuidance.CoffeeActionKind.CONNECT -> host.openBleScanDialog(DeviceRole.COFFEE)
            CoffeeConnectionGuidance.CoffeeActionKind.REENTER_PASSWORD -> {
                val targetAddress = service?.lastAttemptedCoffeeAddress
                    ?: host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, Context.MODE_PRIVATE)
                        .getString("coffee", null)?.takeIf(BluetoothAdapter::checkBluetoothAddress)
                if (targetAddress != null) host.openBlePasswordDialog(targetAddress)
                else host.openBleScanDialog(DeviceRole.COFFEE)
            }
            else -> host.reconnectRememberedCoffee()
        }
    }

    private fun confirmCupReset() {
        val service = host.currentService
        val simulatedMock = BuildConfig.MOCK_MODE && service?.isFirmwareVmActive != true
        if (simulatedMock) {
            Toast.makeText(host, host.getString(R.string.machine_settings_mock_cup_unavailable), Toast.LENGTH_SHORT).show()
            return
        }
        val expected = service?.snapshot?.settings?.cupCount ?: return
        val input = EditText(host).apply {
            hint = host.getString(R.string.machine_settings_cup_input_hint, expected.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
            visual.input(this)
        }
        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(4))
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        val firstDialog = AlertDialog.Builder(host)
            .setTitle(R.string.machine_settings_cup_check_title)
            .setMessage(R.string.machine_settings_cup_check_message)
            .setView(box)
            .setPositiveButton(R.string.machine_settings_next, null)
            .setNegativeButton(R.string.machine_settings_cancel, null)
            .create()
        firstDialog.setOnShowListener {
            firstDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString().toIntOrNull() != expected) {
                    input.error = host.getString(R.string.machine_settings_cup_input_error, expected.toString())
                    return@setOnClickListener
                }
                firstDialog.dismiss()
                val secondDialog = AlertDialog.Builder(host)
                    .setTitle(R.string.machine_settings_cup_confirm_title)
                    .setMessage(host.getString(R.string.machine_settings_cup_confirm_message, expected.toString()))
                    .setPositiveButton(R.string.machine_settings_cup_send) { _, _ ->
                        transientCupBlocked = null
                        val blocked = host.currentService?.resetCupCount(expected)
                        if (blocked != null) transientCupBlocked = blocked
                        host.refreshAll()
                    }
                    .setNegativeButton(R.string.machine_settings_cancel, null)
                    .create()
                host.trackDialog(AppDialog.show(secondDialog))
            }
        }
        host.trackDialog(AppDialog.show(firstDialog))
    }

    private fun showRecoveryConfirmDialog() {
        val service = host.currentService ?: return
        if (service.manualSafetyMessage == null && service.splitRecoveryChoices.isNotEmpty()) {
            val first = service.splitRecoveryChoices.firstOrNull() ?: return
            val obs = service.splitObservation(first)
            val isSchedule = first.entry.kind == io.openhoyi.session.SplitMachineWriteJournal.Kind.SCHEDULE
            if (obs == null) {
                transientCupBlocked = host.getString(service.splitRecoveryMessage(first))
                host.refreshAll()
                return
            }
            val evidenceRes = if (first.entry.target == obs.observed)
                R.string.service_v2_split_observed_match else R.string.service_v2_split_observed_different
            val summary = if (isSchedule) {
                host.getString(
                    R.string.recovery_guide_current_machine_summary,
                    presentation.scheduleDays(service.snapshot.sleepFirst, service.snapshot.sleepSecond),
                )
            } else {
                service.snapshot.settings?.let {
                    host.getString(R.string.recovery_guide_current_machine_summary, presentation.overview(it))
                }.orEmpty()
            }
            val message = listOfNotNull(
                summary.takeIf { it.isNotBlank() },
                host.getString(evidenceRes),
                host.getString(R.string.recovery_guide_schedule_clear_note).takeIf { isSchedule },
            ).joinToString("\n\n")
            val dialog = AlertDialog.Builder(host)
                .setTitle(if (isSchedule) R.string.home_recovery_schedule_title else R.string.home_recovery_setting_title)
                .setMessage(message)
                .setPositiveButton(R.string.home_recovery_clear) { _, _ ->
                    if (!service.resolveSplitObservation(obs)) {
                        transientCupBlocked = host.getString(service.splitRecoveryMessage(first))
                    }
                    host.refreshAll()
                }
                .setNegativeButton(R.string.machine_settings_cancel, null)
                .create()
            host.trackDialog(AppDialog.show(dialog))
            return
        }
        val kind = if (service.manualSafetyMessage == null) service.machineWriteRecoveryKind else null
        val titleRes = when (kind) {
            io.openhoyi.session.MachineWriteRecoveryState.Kind.CUP_RESET -> R.string.home_recovery_cups_title
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING -> R.string.home_recovery_setting_title
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> R.string.home_recovery_schedule_title
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_NOW -> R.string.home_recovery_sleep_title
            io.openhoyi.session.MachineWriteRecoveryState.Kind.BREW_WAIT -> R.string.home_recovery_preheat_title
            else -> R.string.home_recovery_shot_title
        }
        val msgRes = when (kind) {
            io.openhoyi.session.MachineWriteRecoveryState.Kind.CUP_RESET -> R.string.home_recovery_cups_message
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING -> R.string.home_recovery_setting_message
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> R.string.home_recovery_schedule_message
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_NOW -> R.string.home_recovery_sleep_message
            io.openhoyi.session.MachineWriteRecoveryState.Kind.BREW_WAIT -> R.string.home_recovery_preheat_message
            else -> R.string.home_recovery_shot_message
        }
        val extra = if (kind == io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE) {
            "\n\n" + host.getString(
                R.string.recovery_guide_current_machine_summary,
                presentation.scheduleDays(service.snapshot.sleepFirst, service.snapshot.sleepSecond),
            ) + "\n\n" + host.getString(R.string.recovery_guide_schedule_clear_note)
        } else ""
        val dialog = AlertDialog.Builder(host)
            .setTitle(titleRes)
            .setMessage(host.getString(msgRes) + extra)
            .setPositiveButton(R.string.home_recovery_clear) { _, _ ->
                service.acknowledgeManualSafety()
                host.refreshAll()
            }
            .setNegativeButton(R.string.machine_settings_cancel, null)
            .create()
        host.trackDialog(AppDialog.show(dialog))
    }
}

/**
 * v3 Scale Detail Pane:
 * - Frameless Hero (`电子秤` + quiet status dot & `已连接` / `已连接 · 86%` + 1-line human capability summary)
 * - Single-layer card: Auto-reconnect switch, Display precision (0.1g / 0.01g), Open weighing page ›,
 *   and default-collapsed "查看支持能力 ›" revealing all 7 capabilities without loud green pills.
 */
internal class ScaleDetailPane(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    parent: LinearLayout,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val app = host.application as MobileApplication

    private val heroIconTile: FrameLayout
    private val brewLockBanner: TextView
    private val nonGramWarn: TextView
    private val cooldownBanner: LinearLayout
    private val cooldownText: TextView
    private val statusIndicator: DeviceHubChrome.StatusIndicator
    private val subtitleText: TextView
    private val changeBtn: Button
    private val primaryConnBtn: Button
    private var primaryConnWasPrimary: Boolean? = null
    private var photoMode = false

    private val mainCard: LinearLayout
    private val autoReconnectSwitch: HoyiSwitch
    private val precisionSwitch: HoyiSwitch
    private val capsHeader: DeviceHubChrome.DisclosureHeader
    private val capsBody: LinearLayout
    private var capsExpanded = false
    private var renderedCapKey = ""
    private var updatingAutoSwitch = false
    private var updatingPrecision = false

    init {
        heroIconTile = DeviceHubChrome.heroIconTile(host, style, R.drawable.ic_device_coffee_scale, photo = false)
        val titleView = style.text(
            host.getString(R.string.scale_title),
            TaskProductVisualStyle.Type(22, 700, 28),
            "device-hub/scale/title",
        )
        statusIndicator = DeviceHubChrome.statusIndicator(host, style, "device-hub/scale/status-pill")
        subtitleText = style.text("", TaskProductVisualStyle.Type(13, 400, 19), "device-hub/scale/subtitle", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }

        val headActions = SettingsWrappingActions(host, style.dp(DeviceHubV3Policy.ACTION_GROUP_GAP_DP))
        changeBtn = DeviceHubChrome.outlineButton(host, style, "device-hub/scale/change").apply {
            text = host.getString(R.string.device_hub_action_change)
            setOnClickListener { host.openBleScanDialog(DeviceRole.BOOKOO) }
        }
        primaryConnBtn = DeviceHubChrome.ghostButton(host, style, "device-hub/scale/connect-toggle").apply {
            setOnClickListener { onPrimaryClick() }
        }
        headActions.addView(changeBtn)
        headActions.addView(primaryConnBtn)

        parent.addView(
            DeviceHubChrome.heroHeader(visual, heroIconTile, titleView, statusIndicator.row, subtitleText, headActions, "device-hub/scale/head"),
            LinearLayout.LayoutParams(-1, -2),
        )

        brewLockBanner = DeviceHubChrome.warningBanner(style, warning, "device-hub/scale/brew-lock").apply {
            text = host.getString(R.string.device_hub_extraction_ble_lock)
            visibility = View.GONE
        }
        style.add(parent, brewLockBanner, 0)

        nonGramWarn = DeviceHubChrome.warningBanner(style, warning, "device-hub/scale/non-gram").apply {
            text = host.getString(R.string.device_state_scale_non_gram)
            visibility = View.GONE
        }
        style.add(parent, nonGramWarn, 8)

        cooldownBanner = style.row("device-hub/scale/cooldown").apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(12), style.dp(8), style.dp(8), style.dp(8))
            background = style.shape(warning.warningSurface, radius = 12).apply {
                setStroke(style.dp(1), warning.warningBorder)
            }
            keepOwnBackdropTreatment()
            visibility = View.GONE
            cooldownText = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/scale/cooldown-text").apply {
                setTextColor(warning.warningInk)
            }
            addView(cooldownText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            addView(DeviceHubChrome.primaryButton(host, style, "device-hub/scale/cooldown-reconnect").apply {
                text = host.getString(R.string.ux_scale_reconnect_now)
                setOnClickListener { host.reconnectRememberedScale() }
            }, LinearLayout.LayoutParams(-2, -2))
        }
        style.add(parent, cooldownBanner, 8)

        mainCard = DeviceHubChrome.cleanCard(style, "device-hub/scale/status-card", photo = false)
        style.add(parent, mainCard, 4)

        autoReconnectSwitch = HoyiSwitch(host).apply {
            tag = "device-hub/scale/auto-reconnect"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = host.getString(R.string.device_hub_scale_auto_title)
            isChecked = app.autoConnect.enabled(DeviceRole.BOOKOO)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingAutoSwitch) {
                    app.autoConnect.setEnabled(DeviceRole.BOOKOO, checked)
                    host.refreshAll()
                }
            }
        }
        mainCard.addView(
            DeviceHubChrome.switchRow(
                host,
                style,
                host.getString(R.string.device_hub_scale_auto_title),
                host.getString(R.string.device_hub_scale_auto_desc),
                autoReconnectSwitch,
                "device-hub/scale/auto-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        val scaleToolPrefs = host.getSharedPreferences("scale_tool", Context.MODE_PRIVATE)
        precisionSwitch = HoyiSwitch(host).apply {
            tag = "product/settings/scale/precision"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = host.getString(R.string.device_hub_scale_precision_title)
            isChecked = scaleToolPrefs.getBoolean("one_decimal", false)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingPrecision) {
                    scaleToolPrefs.edit().putBoolean("one_decimal", checked).apply()
                }
            }
        }
        mainCard.addView(
            DeviceHubChrome.switchRow(
                host,
                style,
                host.getString(R.string.device_hub_scale_precision_title),
                host.getString(R.string.device_hub_scale_precision_desc),
                precisionSwitch,
                "device-hub/scale/precision-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        mainCard.addView(
            DeviceHubChrome.clickableNavRow(
                host,
                style,
                host.getString(R.string.device_hub_scale_open_page),
                host.getString(R.string.device_hub_scale_open_page_desc),
                "device-hub/scale/open-tool",
            ) { host.openScaleTool() },
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        capsHeader = DeviceHubChrome.disclosureRow(
            host,
            style,
            host.getString(R.string.device_hub_scale_view_caps),
            "device-hub/scale/caps-toggle",
        ) {
            capsExpanded = !capsExpanded
            capsBody.visibility = if (capsExpanded) View.VISIBLE else View.GONE
            capsHeader.chevron.rotation = if (capsExpanded) 90f else 0f
        }
        mainCard.addView(capsHeader.row, LinearLayout.LayoutParams(-1, -2))

        capsBody = style.column("device-hub/scale/capabilities-chips").apply {
            visibility = View.GONE
            setPadding(0, 0, 0, style.dp(6))
        }
        mainCard.addView(capsBody, LinearLayout.LayoutParams(-1, -2))
    }

    fun setPhotoMode(photo: Boolean) {
        photoMode = photo
        DeviceHubChrome.applyHeroIconSurface(heroIconTile, style, photo)
        DeviceHubChrome.applyCardSurface(mainCard, style, photo)
        DeviceHubChrome.applyOutlineButtonStyle(changeBtn, host, style, photo)
        DeviceHubChrome.styleRestrainedButton(
            primaryConnBtn,
            host,
            style,
            primary = primaryConnWasPrimary == true,
            ghost = primaryConnWasPrimary != true,
            photo = photo,
        )
    }

    fun render(service: MobileService?) {
        val snapshot = service?.snapshot
        val state = snapshot?.scaleState ?: DeviceState.DISCONNECTED
        val ready = state == DeviceState.READY
        val extractionActive = host.isExtractionActive(service)
        val allowed = host.bleActionsAllowed(service)

        brewLockBanner.visibility = if (extractionActive) View.VISIBLE else View.GONE

        val battery = if (ready) service?.settingsScaleBatteryAt(MobileMonotonicClock.elapsedRealtime()) else null
        val lowBattery = battery != null && battery in 0..DeviceHubSummaryCalculator.LOW_BATTERY_THRESHOLD_PERCENT
        val baseLabel = DeviceStatusText.scaleConnectionLabel(host, state, snapshot?.scaleNonGramUnit)
        val statusText = if (ready && battery != null) "$baseLabel · $battery%" else baseLabel
        val statusTone = when {
            ready && lowBattery -> DeviceHubChrome.StatusTone.DANGER
            ready -> DeviceHubChrome.StatusTone.LIVE
            TaskShellDeviceStatus.connecting(state) -> DeviceHubChrome.StatusTone.WARN
            else -> DeviceHubChrome.StatusTone.NEUTRAL
        }
        DeviceHubChrome.styleStatus(statusIndicator, host, style, warning, statusText, statusTone)

        val devicePrefs = host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val protoId = devicePrefs.getString("scaleProtocol", null)
        val protoName = DeviceHubRouting.scaleProtocolDisplayName(protoId)
        val realScale = !BuildConfig.MOCK_MODE || service?.isFirmwareVmActive == true
        nonGramWarn.visibility = if (realScale && snapshot?.scaleNonGramUnit != null) View.VISIBLE else View.GONE

        val caps: ScaleCapabilities? = snapshot?.scaleCapabilities?.takeIf { ready && realScale }
            ?: protoId?.let(ScaleSelectionPolicy::adapter)?.capabilities
        val summaryLine = host.getString(
            when (DeviceHubV3Policy.scaleSummaryKind(caps)) {
                DeviceHubV3Policy.ScaleSummaryKind.FULL -> R.string.device_hub_scale_summary_full
                DeviceHubV3Policy.ScaleSummaryKind.MANUAL_STOP -> R.string.device_hub_scale_summary_manual_stop
                DeviceHubV3Policy.ScaleSummaryKind.TARE_ONLY -> R.string.device_hub_scale_summary_tare_only
                DeviceHubV3Policy.ScaleSummaryKind.SOFTWARE_TARE -> R.string.device_hub_scale_summary_software_tare
                DeviceHubV3Policy.ScaleSummaryKind.READ_ONLY -> R.string.device_hub_scale_summary_read_only
                DeviceHubV3Policy.ScaleSummaryKind.UNBOUND -> R.string.device_hub_scale_summary_unbound
            },
        )
        val fullSub = if (protoName != null) "$protoName · $summaryLine" else summaryLine
        DeviceHubChrome.updateText(subtitleText, fullSub)

        val rememberedScale = ScaleSelectionPolicy.remembered(
            devicePrefs.getString("scale", null),
            protoId,
        )?.takeIf { android.bluetooth.BluetoothAdapter.checkBluetoothAddress(it.address) }
        val reconnectPrimary = ScaleCooldownPresentation.shouldShowReconnectPrimary(state, rememberedScale != null)
        val scalePaused = !ready && app.autoConnect.paused(DeviceRole.BOOKOO)
        cooldownBanner.visibility = if (scalePaused) View.VISIBLE else View.GONE
        if (scalePaused) {
            val rem = app.autoConnect.remainingPauseMs(DeviceRole.BOOKOO)
            DeviceHubChrome.updateText(
                cooldownText,
                rem?.let { host.getString(R.string.ux_scale_cooldown_countdown, ScaleCooldownPresentation.formatRemaining(it)) }
                    ?: host.getString(R.string.ux_scale_cooldown_paused),
            )
        }

        changeBtn.visibility = if (ready || reconnectPrimary) View.VISIBLE else View.GONE
        DeviceHubChrome.updateText(
            changeBtn,
            host.getString(if (reconnectPrimary) R.string.ux_scale_secondary_scan_change else R.string.device_hub_action_change),
        )
        changeBtn.isEnabled = allowed

        val connIsPrimary = !ready
        if (primaryConnWasPrimary != connIsPrimary) {
            primaryConnWasPrimary = connIsPrimary
            DeviceHubChrome.styleRestrainedButton(
                primaryConnBtn,
                host,
                style,
                primary = connIsPrimary,
                ghost = !connIsPrimary,
                photo = photoMode,
            )
        }
        DeviceHubChrome.updateText(
            primaryConnBtn,
            host.getString(
                when {
                    ready -> R.string.device_hub_action_disconnect
                    reconnectPrimary -> R.string.ux_scale_primary_reconnect
                    else -> R.string.device_hub_scan_connect
                },
            ),
        )
        primaryConnBtn.isEnabled = allowed && (ready || !TaskShellDeviceStatus.connecting(state))

        val capKey = "$caps|$ready"
        if (capKey != renderedCapKey) {
            renderedCapKey = capKey
            capsBody.removeAllViews()
            val softwareTareOnly = caps?.let { !it.tare && it.softwareTare } == true
            val items = listOf(
                Triple(R.string.device_hub_scale_cap_weight, caps?.weight == true, false),
                Triple(R.string.device_hub_scale_cap_tare, caps?.supportsAnyTare == true, softwareTareOnly),
                Triple(R.string.device_hub_scale_cap_auto_tare, caps?.supportsAutomaticTare == true, softwareTareOnly),
                Triple(R.string.device_hub_scale_cap_target_stop, caps?.supportsTargetWeight == true, false),
                Triple(R.string.device_hub_scale_cap_flow, caps?.deviceFlow == true, false),
                Triple(R.string.device_hub_scale_cap_battery, caps?.battery == true, false),
                Triple(if (caps?.deviceTimer == true) R.string.device_hub_scale_cap_timer_hw else R.string.device_hub_scale_cap_timer_local, caps?.deviceTimer == true, false),
            )
            items.forEach { (labelRes, supported, isSoftware) ->
                DeviceHubChrome.hairline(style, capsBody)
                val ind = DeviceHubChrome.statusIndicator(host, style, textSizeSp = 12)
                DeviceHubChrome.styleStatus(
                    ind,
                    host,
                    style,
                    warning,
                    host.getString(
                        when {
                            isSoftware -> R.string.device_hub_cap_software_tare
                            supported -> R.string.device_hub_cap_supported
                            else -> R.string.device_hub_cap_unsupported
                        },
                    ),
                    if (supported) DeviceHubChrome.StatusTone.LIVE else DeviceHubChrome.StatusTone.NEUTRAL,
                    alwaysMutedText = true,
                )
                val row = style.row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = style.dp(40)
                    setPadding(0, style.dp(6), 0, style.dp(6))
                    addView(
                        style.text(host.getString(labelRes), TaskProductVisualStyle.Type(13, 400, 18)),
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
                    )
                    addView(ind.row, LinearLayout.LayoutParams(-2, -2))
                }
                capsBody.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
        }

        updatingAutoSwitch = true
        val autoOn = app.autoConnect.enabled(DeviceRole.BOOKOO)
        if (autoReconnectSwitch.isChecked != autoOn) autoReconnectSwitch.isChecked = autoOn
        autoReconnectSwitch.isEnabled = !BuildConfig.MANUAL_REAL_BLE_EXISTING_ID
        updatingAutoSwitch = false

        val scaleToolPrefs = host.getSharedPreferences("scale_tool", Context.MODE_PRIVATE)
        updatingPrecision = true
        val oneDecimal = scaleToolPrefs.getBoolean("one_decimal", false)
        if (precisionSwitch.isChecked != oneDecimal) precisionSwitch.isChecked = oneDecimal
        updatingPrecision = false
    }

    private fun onPrimaryClick() {
        val service = host.currentService
        val state = service?.snapshot?.scaleState ?: DeviceState.DISCONNECTED
        if (!host.bleActionsAllowed(service)) {
            Toast.makeText(host, R.string.scale_active_guard, Toast.LENGTH_SHORT).show()
            return
        }
        if (state == DeviceState.READY) {
            if (service?.disconnect(DeviceRole.BOOKOO) == true) {
                Toast.makeText(host, R.string.scale_manual_disconnect_pause_toast, Toast.LENGTH_SHORT).show()
            }
            host.refreshAll()
        } else {
            val devicePrefs = host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            val rememberedScale = ScaleSelectionPolicy.remembered(
                devicePrefs.getString("scale", null),
                devicePrefs.getString("scaleProtocol", null),
            )?.takeIf { android.bluetooth.BluetoothAdapter.checkBluetoothAddress(it.address) }
            if (rememberedScale != null) {
                host.reconnectRememberedScale()
            } else {
                host.openBleScanDialog(DeviceRole.BOOKOO)
            }
        }
    }
}

/**
 * v3 Label Printer Detail Pane (Supvan T50 Pro & Marklife P50S):
 * - Frameless Hero (`标签打印机` + quiet dot & `已绑定`/`未绑定`/`已连接`/`连接正常`/`暂锁` + 1-line calm sub)
 * - No top gray technical banner; extraction amber banner appears ONLY while brewing (locks ALL actions including unbind!)
 * - Single-layer card: restrained 4-level density chips, paper roll spec/remaining, optional P50S horizontal offset stepper
 *   (strictly matching Home StudioBoilerPanel's compact trough), Print Self-Test, secondary Test Connection
 */
internal class LabelPrinterDetailPane(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    parent: LinearLayout,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val app = host.application as MobileApplication
    private val manager = app.labelPrinters

    private val heroIconTile: FrameLayout
    private val titleText: TextView
    private val statusIndicator: DeviceHubChrome.StatusIndicator
    private val heroSub: TextView
    private val chooseBtn: Button
    private val rebindBtn: Button
    private val unbindBtn: Button
    private val extractionBanner: TextView
    private val errorLine: TextView

    private val mainCard: LinearLayout
    private val densityWrap: SettingsWrappingActions
    private val paperValue: TextView
    private val offsetDivider: View
    private val offsetRow: View
    private val offsetResetBtn: Button
    private val offsetMinusBtn: Button
    private val offsetValueText: TextView
    private val offsetPlusBtn: Button
    private val selfTestBtn: Button
    private val testConnDivider: View
    private val testConnRow: View
    private val testConnDescView: TextView
    private val primaryBtn: Button

    private var latestSnap: LabelPrinterSnapshot = manager.snapshot
    private var unobserve: (() -> Unit)? = null

    init {
        heroIconTile = DeviceHubChrome.heroIconTile(host, style, R.drawable.ic_device_label_printer, photo = false)
        titleText = style.text(
            host.getString(R.string.label_printer_settings_section),
            TaskProductVisualStyle.Type(22, 700, 28),
            "device-hub/label/title",
        )
        statusIndicator = DeviceHubChrome.statusIndicator(host, style, "device-hub/label/status-pill")
        heroSub = style.text(
            host.getString(R.string.device_hub_label_hero_sub),
            TaskProductVisualStyle.Type(13, 400, 19),
            "device-hub/label/hero-sub",
            secondary = true,
        )

        val headActions = SettingsWrappingActions(host, style.dp(DeviceHubV3Policy.ACTION_GROUP_GAP_DP))
        chooseBtn = DeviceHubChrome.primaryButton(host, style, "device-hub/label/choose").apply {
            text = host.getString(R.string.device_hub_label_choose)
            setOnClickListener { openPicker() }
        }
        rebindBtn = DeviceHubChrome.outlineButton(host, style, "device-hub/label/rebind").apply {
            text = host.getString(R.string.device_hub_action_change)
            setOnClickListener { openPicker() }
        }
        unbindBtn = DeviceHubChrome.ghostButton(host, style, "device-hub/label/unbind", danger = true).apply {
            text = host.getString(R.string.label_print_action_unbind)
            setOnClickListener {
                if (host.isExtractionActive(host.currentService) || manager.isExtractionActive()) return@setOnClickListener
                manager.unbindPrinter()
                host.refreshAll()
            }
        }
        headActions.addView(chooseBtn)
        headActions.addView(rebindBtn)
        headActions.addView(unbindBtn)

        parent.addView(
            DeviceHubChrome.heroHeader(visual, heroIconTile, titleText, statusIndicator.row, heroSub, headActions, "device-hub/label/head"),
            LinearLayout.LayoutParams(-1, -2),
        )

        extractionBanner = DeviceHubChrome.warningBanner(style, warning, "device-hub/label/banner").apply {
            text = host.getString(R.string.label_print_err_extraction_active)
            visibility = View.GONE
        }
        style.add(parent, extractionBanner, 0)

        errorLine = DeviceHubChrome.warningBanner(style, warning, "device-hub/label/error", isDanger = true).apply {
            visibility = View.GONE
        }
        style.add(parent, errorLine, 8)

        mainCard = DeviceHubChrome.cleanCard(style, "device-hub/label/status-card", photo = false)
        style.add(parent, mainCard, 4)

        densityWrap = SettingsWrappingActions(host, style.dp(6))
        mainCard.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.label_print_density_label),
                host.getString(R.string.device_hub_label_density_desc),
                densityWrap,
                "device-hub/label/density-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        paperValue = style.text("", TaskProductVisualStyle.Type(14, 500, 20), "device-hub/label/media", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }
        mainCard.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_label_paper_label),
                null,
                paperValue,
                "device-hub/label/paper-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )

        // Optional P50S horizontal alignment micro-offset row (directly above Print Self-Test)
        offsetDivider = DeviceHubChrome.hairline(style, mainCard, "device-hub/label/offset-divider")
        val offsetTrailing = style.row("device-hub/label/offset-controls").apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        offsetResetBtn = DeviceHubChrome.ghostButton(host, style, "device-hub/label/offset-reset").apply {
            text = host.getString(R.string.device_hub_label_offset_reset)
            visibility = View.GONE
            setOnClickListener { stepHorizontalOffsetTo(0) }
        }
        val offsetStepper = style.row("device-hub/label/offset-stepper").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val stepWidth = style.dp(44)
        val stepHeight = style.dp(48)
        fun createOffsetStepButton(symbol: String, descRes: Int, tag: String, deltaDots: Int): Button =
            Button(host).apply {
                this.tag = tag
                text = symbol
                contentDescription = host.getString(descRes)
                DeviceHubChrome.applyCompactStepperKeyStyle(this, host, style, photo = false)
                setOnClickListener {
                    val cur = manager.preferences.current().horizontalOffsetDots
                    stepHorizontalOffsetTo(cur + deltaDots)
                }
            }
        offsetMinusBtn = createOffsetStepButton(
            symbol = "−",
            descRes = R.string.device_hub_label_offset_decrease,
            tag = "device-hub/label/offset-decrease",
            deltaDots = -PrintJobConfig.HORIZONTAL_OFFSET_STEP_DOTS,
        )
        offsetValueText = style.text(
            "0.0 mm",
            TaskProductVisualStyle.Type(14, 500, 20),
            "device-hub/label/offset-value",
        ).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            minWidth = style.dp(64)
            minHeight = stepHeight
            setPadding(style.dp(6), 0, style.dp(6), 0)
        }
        offsetPlusBtn = createOffsetStepButton(
            symbol = "+",
            descRes = R.string.device_hub_label_offset_increase,
            tag = "device-hub/label/offset-increase",
            deltaDots = PrintJobConfig.HORIZONTAL_OFFSET_STEP_DOTS,
        )
        offsetStepper.addView(offsetMinusBtn, LinearLayout.LayoutParams(stepWidth, stepHeight))
        offsetStepper.addView(offsetValueText, LinearLayout.LayoutParams(-2, stepHeight))
        offsetStepper.addView(offsetPlusBtn, LinearLayout.LayoutParams(stepWidth, stepHeight))

        offsetTrailing.addView(
            offsetResetBtn,
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(4) },
        )
        offsetTrailing.addView(offsetStepper, LinearLayout.LayoutParams(-2, -2))

        offsetRow = DeviceHubChrome.kvRow(
            visual,
            host.getString(R.string.device_hub_label_offset_title),
            host.getString(R.string.device_hub_label_offset_desc),
            offsetTrailing,
            "device-hub/label/offset-row",
        )
        mainCard.addView(offsetRow, LinearLayout.LayoutParams(-1, -2))
        DeviceHubChrome.hairline(style, mainCard)

        selfTestBtn = DeviceHubChrome.outlineButton(host, style, "device-hub/label/self-test").apply {
            text = host.getString(R.string.device_hub_label_self_test_title)
            setOnClickListener {
                if (host.isExtractionActive(host.currentService) || manager.isExtractionActive()) return@setOnClickListener
                host.startActivity(LabelPrintActivity.intentForSelfTest(host))
            }
        }
        mainCard.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_label_self_test_title),
                host.getString(R.string.device_hub_label_self_test_desc),
                selfTestBtn,
                "device-hub/label/self-test-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )

        testConnDivider = DeviceHubChrome.hairline(style, mainCard)
        primaryBtn = DeviceHubChrome.outlineButton(host, style, "device-hub/label/primary").apply {
            setOnClickListener { onTestConnectClick() }
        }
        val testConnTrailing = style.row("device-hub/label/test-connect-trailing").apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            addView(primaryBtn, LinearLayout.LayoutParams(-2, -2))
        }
        val testConnLeft = style.column().apply {
            addView(
                style.text(
                    host.getString(R.string.device_hub_label_test_connect),
                    TaskProductVisualStyle.Type(15, 500, 21),
                ),
                LinearLayout.LayoutParams(-1, -2),
            )
            testConnDescView = style.text(
                host.getString(R.string.device_hub_label_test_connect_desc),
                TaskProductVisualStyle.Type(12, 400, 17),
                "device-hub/label/test-connect-desc",
                secondary = true,
            )
            style.add(this, testConnDescView, 2)
        }
        testConnRow = visual.pair(testConnLeft, testConnTrailing, "device-hub/label/test-connect-row", gapDp = 12).apply {
            minimumHeight = style.dp(56)
            setPadding(0, style.dp(10), 0, style.dp(10))
        }
        mainCard.addView(testConnRow, LinearLayout.LayoutParams(-1, -2))

        unobserve = manager.observe { snap ->
            latestSnap = snap
            render(host.currentService)
        }
    }

    fun setPhotoMode(photo: Boolean) {
        DeviceHubChrome.applyHeroIconSurface(heroIconTile, style, photo)
        DeviceHubChrome.applyCardSurface(mainCard, style, photo)
        DeviceHubChrome.applyPrimaryButtonStyle(chooseBtn, host, style, photo)
        DeviceHubChrome.applyOutlineButtonStyle(rebindBtn, host, style, photo)
        DeviceHubChrome.applyGhostButtonStyle(unbindBtn, host, style, photo, danger = true)
        DeviceHubChrome.applyGhostButtonStyle(offsetResetBtn, host, style, photo)
        DeviceHubChrome.applyCompactStepperKeyStyle(offsetMinusBtn, host, style, photo)
        DeviceHubChrome.applyCompactStepperKeyStyle(offsetPlusBtn, host, style, photo)
        DeviceHubChrome.applyOutlineButtonStyle(selfTestBtn, host, style, photo)
        DeviceHubChrome.applyOutlineButtonStyle(primaryBtn, host, style, photo)
    }

    fun close() {
        unobserve?.invoke()
        unobserve = null
    }

    fun render(service: MobileService?) {
        val current = manager.preferences.current()
        val snap = latestSnap
        val extractionActive = host.isExtractionActive(service) || manager.isExtractionActive()
        val family = current.resolvedFamily
        val caps = LabelPrinterRegistry.capabilitiesFor(family)
        val isEphemeral = current.isBound && caps.connectionPolicy == PrinterConnectionPolicy.EPHEMERAL_PER_JOB

        extractionBanner.visibility = if (extractionActive) View.VISIBLE else View.GONE

        val displayModel = if (current.isBound) {
            LabelPrinterPresentation.displayModelName(
                context = host,
                family = family,
                rawModelHint = snap.deviceInfo?.modelHint ?: current.boundModelHint,
                rawDeviceName = current.boundName,
            )
        } else null
        val headerName = if (displayModel != null) {
            "${host.getString(R.string.label_printer_settings_section)} · $displayModel"
        } else {
            host.getString(R.string.label_printer_settings_section)
        }
        DeviceHubChrome.updateText(titleText, headerName)
        DeviceHubChrome.updateText(
            heroSub,
            host.getString(
                if (isEphemeral) R.string.device_hub_label_p50s_disconnect_note
                else R.string.device_hub_label_hero_sub,
            ),
        )

        when {
            extractionActive -> DeviceHubChrome.styleStatus(
                statusIndicator, host, style, warning,
                host.getString(R.string.device_hub_status_locked),
                DeviceHubChrome.StatusTone.WARN,
            )
            snap.isConnected -> {
                val battery = if (caps.supportsBatteryQuery) {
                    snap.status?.batteryPercent?.let { " · $it%" }.orEmpty()
                } else ""
                DeviceHubChrome.styleStatus(
                    statusIndicator, host, style, warning,
                    "${host.getString(R.string.device_hub_status_connected)}$battery",
                    DeviceHubChrome.StatusTone.LIVE,
                )
            }
            snap.connectionState == LabelPrinterConnectionState.CONNECTING -> DeviceHubChrome.styleStatus(
                statusIndicator, host, style, warning,
                host.getString(R.string.device_state_connecting),
                DeviceHubChrome.StatusTone.WARN,
            )
            isEphemeral && snap.statusHint == LabelPrinterStatusHint.QUICK_TEST_OK -> DeviceHubChrome.styleStatus(
                statusIndicator, host, style, warning,
                host.getString(R.string.device_hub_label_test_connect_ok),
                DeviceHubChrome.StatusTone.LIVE,
            )
            current.isBound -> DeviceHubChrome.styleStatus(
                statusIndicator, host, style, warning,
                host.getString(R.string.device_hub_status_bound),
                DeviceHubChrome.StatusTone.NEUTRAL,
            )
            else -> DeviceHubChrome.styleStatus(
                statusIndicator, host, style, warning,
                host.getString(R.string.device_hub_status_unbound),
                DeviceHubChrome.StatusTone.NEUTRAL,
            )
        }

        val activeSpec = if (caps.supportsRfid) {
            (snap.detectedMedia as? DetectedMedia.RfidDetected)?.spec ?: current.lastManualSpec
        } else {
            current.lastManualSpec
        }
        val rfidRem = if (caps.supportsRfid) (snap.detectedMedia as? DetectedMedia.RfidDetected)?.remainingCount else null
        val paperSummary = when {
            isEphemeral -> activeSpec.displaySize
            snap.isConnected -> LabelPrinterPresentation.statusCapsuleText(host, snap, current, activeSpec)
            rfidRem != null && rfidRem > 0 -> "${activeSpec.displaySize} · $rfidRem"
            else -> activeSpec.displaySize
        }
        DeviceHubChrome.updateText(paperValue, paperSummary)

        val showOffset = current.isBound && caps.supportsHorizontalOffset
        offsetDivider.visibility = if (showOffset) View.VISIBLE else View.GONE
        offsetRow.visibility = if (showOffset) View.VISIBLE else View.GONE
        if (showOffset) {
            val dots = current.horizontalOffsetDots
            DeviceHubChrome.updateText(offsetValueText, LabelPrinterPresentation.formatHorizontalOffsetMm(dots))
            offsetResetBtn.visibility = if (dots != 0) View.VISIBLE else View.GONE
            offsetResetBtn.isEnabled = !extractionActive
            offsetMinusBtn.isEnabled = !extractionActive && dots > -PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS
            offsetPlusBtn.isEnabled = !extractionActive && dots < PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS
        }

        val actionState = LabelPrinterActionPolicy.evaluate(
            extractionActive = extractionActive,
            connecting = snap.connectionState == LabelPrinterConnectionState.CONNECTING,
            isBound = current.isBound,
        )
        chooseBtn.visibility = if (current.isBound) View.GONE else View.VISIBLE
        chooseBtn.isEnabled = !extractionActive
        rebindBtn.visibility = if (current.isBound) View.VISIBLE else View.GONE
        rebindBtn.isEnabled = actionState.rebindEnabled
        unbindBtn.visibility = if (current.isBound) View.VISIBLE else View.GONE
        unbindBtn.isEnabled = actionState.unbindEnabled
        selfTestBtn.isEnabled = actionState.selfTestEnabled

        testConnDivider.visibility = if (current.isBound) View.VISIBLE else View.GONE
        testConnRow.visibility = if (current.isBound) View.VISIBLE else View.GONE
        DeviceHubChrome.updateText(
            testConnDescView,
            host.getString(
                if (isEphemeral) R.string.device_hub_label_test_connect_desc_ephemeral
                else R.string.device_hub_label_test_connect_desc,
            ),
        )
        DeviceHubChrome.updateText(
            primaryBtn,
            host.getString(
                if (!isEphemeral && snap.isConnected) R.string.device_hub_action_disconnect
                else R.string.device_hub_label_test_connect,
            ),
        )
        primaryBtn.isEnabled = actionState.primaryEnabled

        val err = snap.lastError
        if (err != null) {
            DeviceHubChrome.updateText(errorLine, LabelPrinterPresentation.errorMessage(host, err))
            errorLine.visibility = View.VISIBLE
        } else {
            errorLine.visibility = View.GONE
        }

        renderDensityChips(current)
    }

    private fun stepHorizontalOffsetTo(targetDots: Int) {
        if (host.isExtractionActive(host.currentService) || manager.isExtractionActive()) return
        val clamped = targetDots.coerceIn(
            -PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS,
            PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS,
        )
        val current = manager.preferences.current()
        if (current.horizontalOffsetDots == clamped) return
        manager.preferences.save(current.copy(horizontalOffsetDots = clamped))
        render(host.currentService)
    }

    private fun renderDensityChips(current: LabelPrinterSettings) {
        densityWrap.removeAllViews()
        for (level in 1..4) {
            val selected = current.densityPreset == level
            val chip = Button(host).apply {
                text = LabelPrinterPresentation.densityLabel(host, level)
                DeviceHubChrome.applySegmentedChip(this, style, selected)
                setOnClickListener {
                    manager.preferences.save(current.copy(densityPreset = level))
                    render(host.currentService)
                    host.refreshAll()
                }
            }
            densityWrap.addView(chip)
        }
    }

    private fun onTestConnectClick() {
        if (host.isExtractionActive(host.currentService) || manager.isExtractionActive()) return
        val current = manager.preferences.current()
        val caps = LabelPrinterRegistry.capabilitiesFor(current.resolvedFamily)
        if (caps.connectionPolicy != PrinterConnectionPolicy.EPHEMERAL_PER_JOB && latestSnap.isConnected) {
            manager.disconnectIfIdle("manual_device_hub")
            return
        }
        if (current.isBound) {
            val missing = manager.missingPermissions()
            if (missing.isNotEmpty() && MockLabelPrinterSupport.mockDiscoveredPrinters().isEmpty()) {
                host.requestBlePermissions(missing.toTypedArray())
                return
            }
            manager.connectBound()
        } else {
            openPicker()
        }
    }

    private fun openPicker() {
        if (host.isExtractionActive(host.currentService) || manager.isExtractionActive()) return
        val missing = manager.missingPermissions()
        if (missing.isNotEmpty() && MockLabelPrinterSupport.mockDiscoveredPrinters().isEmpty()) {
            host.requestBlePermissions(missing.toTypedArray())
            return
        }
        val dialog = LabelPrinterPickerDialog.show(host, manager, style) { picked ->
            val preferred = when {
                MockLabelPrinterSupport.isMockAddress(picked.address) -> TransportKind.MOCK
                picked.supportsBle -> TransportKind.BLE_GATT
                picked.supportsClassicBonded -> TransportKind.CLASSIC_RFCOMM
                else -> TransportKind.BLE_GATT
            }
            manager.connectDevice(
                address = picked.address,
                displayName = picked.name,
                modelHint = picked.modelHint,
                preferredKind = preferred,
                protocolId = picked.protocolId,
            )
            host.refreshAll()
        }
        host.trackDialog(dialog)
    }
}

/**
 * v3 Thermal Receipt Printer Detail Pane:
 * - Frameless Hero (`热敏小票机` + quiet dot & `已绑定`/`未绑定`/`暂锁` + 1-line human sub)
 * - No engineering jargon (`ESC/POS`, `576/384 dots`, `2× PNG` removed from visible surface)
 * - Still strictly uses system-paired Bluetooth devices only (never Classic BT `startDiscovery()`),
 *   closes socket immediately after sending, locks during extraction, and disables Test Receipt when unbound!
 */
internal class ReceiptPrinterDetailPane(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    parent: LinearLayout,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val rawPrefs = host.getSharedPreferences("shot_print_preferences", Context.MODE_PRIVATE)
    private val preferences = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
        override fun read(key: String): String? = rawPrefs.getString(key, null)
        override fun write(values: Map<String, String?>): Boolean {
            val editor = rawPrefs.edit()
            values.forEach { (k, v) -> if (v == null) editor.remove(k) else editor.putString(k, v) }
            return editor.commit()
        }
    })
    private var options: ShotPrintOptions = preferences.current()
    private var printingTest = false

    private val heroIconTile: FrameLayout
    private val titleText: TextView
    private val statusIndicator: DeviceHubChrome.StatusIndicator
    private val selectBtn: Button
    private var selectWasPrimary: Boolean? = null
    private var photoMode = false
    private val testPrintBtn: Button
    private val extractionBanner: TextView
    private val statusLine: TextView

    private val mainCard: LinearLayout
    private val paperChoice: SettingsBinaryChoice
    private val signatureBtn: Button
    private val autoCutSwitch: HoyiSwitch
    private val flavorSwitch: HoyiSwitch
    private val notesSwitch: HoyiSwitch
    private val recipeSwitch: HoyiSwitch
    private val compactPriorityDivider: View
    private val compactPriorityRow: View
    private val compactPriorityBtn: Button
    private var updatingControls = false

    init {
        heroIconTile = DeviceHubChrome.heroIconTile(host, style, R.drawable.ic_device_receipt_printer, photo = false)
        titleText = style.text(
            host.getString(R.string.device_hub_receipt_title),
            TaskProductVisualStyle.Type(22, 700, 28),
            "device-hub/receipt/title",
        )
        statusIndicator = DeviceHubChrome.statusIndicator(host, style, "device-hub/receipt/status-pill")
        val heroSub = style.text(
            host.getString(R.string.device_hub_receipt_hero_sub),
            TaskProductVisualStyle.Type(13, 400, 19),
            "device-hub/receipt/hero-sub",
            secondary = true,
        )

        val actions = SettingsWrappingActions(host, style.dp(DeviceHubV3Policy.ACTION_GROUP_GAP_DP))
        selectBtn = DeviceHubChrome.primaryButton(host, style, "device-hub/receipt/select").apply {
            setOnClickListener {
                if (host.isExtractionActive(host.currentService)) return@setOnClickListener
                host.withBluetoothConnectPermission(::showPairedPrinterPicker)
            }
        }
        testPrintBtn = DeviceHubChrome.outlineButton(host, style, "device-hub/receipt/test-print").apply {
            text = host.getString(R.string.device_hub_receipt_test_print)
            setOnClickListener {
                if (!DeviceHubV3Policy.receiptTestPrintEnabled(
                        extractionActive = host.isExtractionActive(host.currentService),
                        printerAddress = options.printerAddress,
                        printing = printingTest,
                    )
                ) return@setOnClickListener
                host.withBluetoothConnectPermission(::performTestPrint)
            }
        }
        actions.addView(selectBtn)
        actions.addView(testPrintBtn)

        parent.addView(
            DeviceHubChrome.heroHeader(visual, heroIconTile, titleText, statusIndicator.row, heroSub, actions, "device-hub/receipt/head"),
            LinearLayout.LayoutParams(-1, -2),
        )

        extractionBanner = DeviceHubChrome.warningBanner(style, warning, "device-hub/receipt/banner").apply {
            text = host.getString(R.string.device_hub_extraction_receipt_lock)
            visibility = View.GONE
        }
        style.add(parent, extractionBanner, 0)

        statusLine = style.text("", TaskProductVisualStyle.Type(12, 400, 18), "device-hub/receipt/status", secondary = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(style.dp(2), 0, style.dp(2), style.dp(6))
            visibility = View.GONE
        }
        style.add(parent, statusLine, 4)

        mainCard = DeviceHubChrome.cleanCard(style, "device-hub/receipt/status-card", photo = false)
        style.add(parent, mainCard, 4)

        paperChoice = SettingsBinaryChoice(
            host,
            style,
            host.getString(R.string.device_hub_receipt_width_80),
            host.getString(R.string.device_hub_receipt_width_58),
        ) { select58 ->
            val next = if (select58) ThermalPaperSpec.PAPER_58MM else ThermalPaperSpec.PAPER_80MM
            saveOptions(options.copy(paper = next))
        }.apply { tag = "device-hub/receipt/paper-choice" }
        mainCard.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_receipt_width_title),
                null,
                paperChoice,
                "device-hub/receipt/paper-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        signatureBtn = DeviceHubChrome.ghostButton(host, style, "device-hub/receipt/signature").apply {
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true, iconSizeDp = 15, gapDp = 4)
            setOnClickListener { showSignatureDialog() }
        }
        mainCard.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.shot_print_shop_signature),
                host.getString(R.string.device_hub_receipt_signature_shared),
                signatureBtn,
                "device-hub/receipt/signature-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        autoCutSwitch = buildSwitch("device-hub/receipt/auto-cut", host.getString(R.string.shot_print_auto_cut)) { checked ->
            saveOptions(options.copy(autoCut = checked))
        }
        mainCard.addView(
            DeviceHubChrome.switchRow(
                host,
                style,
                host.getString(R.string.shot_print_auto_cut),
                host.getString(R.string.device_hub_receipt_auto_cut_desc),
                autoCutSwitch,
                "device-hub/receipt/auto-cut-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        flavorSwitch = buildSwitch("device-hub/receipt/flavor", host.getString(R.string.shot_print_include_bean_flavor)) { checked ->
            saveOptions(options.copy(includeBeanFlavor = checked))
        }
        mainCard.addView(
            DeviceHubChrome.switchRow(
                host,
                style,
                host.getString(R.string.shot_print_include_bean_flavor),
                null,
                flavorSwitch,
                "device-hub/receipt/flavor-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        notesSwitch = buildSwitch("device-hub/receipt/notes", host.getString(R.string.shot_print_include_notes)) { checked ->
            saveOptions(options.copy(includeNotes = checked))
        }
        mainCard.addView(
            DeviceHubChrome.switchRow(
                host,
                style,
                host.getString(R.string.shot_print_include_notes),
                null,
                notesSwitch,
                "device-hub/receipt/notes-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, mainCard)

        recipeSwitch = buildSwitch("device-hub/receipt/recipe", host.getString(R.string.shot_print_include_recipe)) { checked ->
            saveOptions(options.copy(includeRecipeInfo = checked))
        }
        mainCard.addView(
            DeviceHubChrome.switchRow(
                host,
                style,
                host.getString(R.string.shot_print_include_recipe),
                host.getString(R.string.device_hub_receipt_content_desc),
                recipeSwitch,
                "device-hub/receipt/recipe-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )

        compactPriorityDivider = DeviceHubChrome.hairline(style, mainCard).apply { visibility = View.GONE }
        compactPriorityBtn = DeviceHubChrome.ghostButton(host, style, "device-hub/receipt/compact-priority").apply {
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true, iconSizeDp = 15, gapDp = 4)
            setOnClickListener { showCompactPriorityDialog() }
        }
        compactPriorityRow = DeviceHubChrome.kvRow(
            visual,
            host.getString(R.string.shot_print_compact_priority),
            null,
            compactPriorityBtn,
            "device-hub/receipt/compact-priority-row",
        ).apply { visibility = View.GONE }
        mainCard.addView(compactPriorityRow, LinearLayout.LayoutParams(-1, -2))
    }

    private fun buildSwitch(tag: String, label: String, onToggle: (Boolean) -> Unit): HoyiSwitch =
        HoyiSwitch(host).apply {
            this.tag = tag
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = label
            setOnCheckedChangeListener { _, checked ->
                if (!updatingControls) onToggle(checked)
            }
        }

    fun setPhotoMode(photo: Boolean) {
        photoMode = photo
        DeviceHubChrome.applyHeroIconSurface(heroIconTile, style, photo)
        DeviceHubChrome.applyCardSurface(mainCard, style, photo)
        DeviceHubChrome.styleRestrainedButton(
            selectBtn,
            host,
            style,
            primary = selectWasPrimary == true,
            photo = photo,
        )
        DeviceHubChrome.applyOutlineButtonStyle(testPrintBtn, host, style, photo)
        DeviceHubChrome.applyGhostButtonStyle(signatureBtn, host, style, photo)
        DeviceHubChrome.applyGhostButtonStyle(compactPriorityBtn, host, style, photo)
    }

    private fun saveOptions(next: ShotPrintOptions) {
        options = next
        preferences.save(next)
        render(host.currentService)
        host.refreshAll()
    }

    fun render(service: MobileService?) {
        options = preferences.current()
        val extractionActive = host.isExtractionActive(service)
        val hasPrinter = !options.printerAddress.isNullOrBlank()

        extractionBanner.visibility = if (extractionActive) View.VISIBLE else View.GONE

        val printerName = options.printerName?.takeIf(String::isNotBlank)
        val fullTitle = if (printerName != null) {
            "${host.getString(R.string.device_hub_receipt_title)} · $printerName"
        } else {
            host.getString(R.string.device_hub_receipt_title)
        }
        DeviceHubChrome.updateText(titleText, fullTitle)

        when {
            extractionActive -> DeviceHubChrome.styleStatus(
                statusIndicator, host, style, warning,
                host.getString(R.string.device_hub_status_locked),
                DeviceHubChrome.StatusTone.WARN,
            )
            hasPrinter -> DeviceHubChrome.styleStatus(
                statusIndicator, host, style, warning,
                host.getString(R.string.device_hub_status_bound),
                DeviceHubChrome.StatusTone.NEUTRAL,
            )
            else -> DeviceHubChrome.styleStatus(
                statusIndicator, host, style, warning,
                host.getString(R.string.device_hub_status_unbound),
                DeviceHubChrome.StatusTone.NEUTRAL,
            )
        }

        val selectPrimary = !hasPrinter
        if (selectWasPrimary != selectPrimary) {
            selectWasPrimary = selectPrimary
            DeviceHubChrome.styleRestrainedButton(selectBtn, host, style, primary = selectPrimary, photo = photoMode)
        }
        DeviceHubChrome.updateText(
            selectBtn,
            host.getString(if (hasPrinter) R.string.device_hub_receipt_change else R.string.device_hub_receipt_choose),
        )
        selectBtn.isEnabled = !extractionActive && !printingTest

        val canTestPrint = DeviceHubV3Policy.receiptTestPrintEnabled(
            extractionActive = extractionActive,
            printerAddress = options.printerAddress,
            printing = printingTest,
        )
        testPrintBtn.isEnabled = canTestPrint

        updatingControls = true
        paperChoice.present(options.paper == ThermalPaperSpec.PAPER_58MM)
        DeviceHubChrome.updateText(
            signatureBtn,
            options.shopSignature.ifBlank { host.getString(R.string.shot_print_shop_signature_empty) },
        )
        if (autoCutSwitch.isChecked != options.autoCut) autoCutSwitch.isChecked = options.autoCut
        if (flavorSwitch.isChecked != options.includeBeanFlavor) flavorSwitch.isChecked = options.includeBeanFlavor
        if (notesSwitch.isChecked != options.includeNotes) notesSwitch.isChecked = options.includeNotes
        if (recipeSwitch.isChecked != options.includeRecipeInfo) recipeSwitch.isChecked = options.includeRecipeInfo

        val enabledPriorities = enabledCompactPriorities()
        val showCompact = options.paper == ThermalPaperSpec.PAPER_58MM && enabledPriorities.size >= 2
        compactPriorityDivider.visibility = if (showCompact) View.VISIBLE else View.GONE
        compactPriorityRow.visibility = if (showCompact) View.VISIBLE else View.GONE
        if (showCompact) {
            val active = options.compactPriority.takeIf { it in enabledPriorities } ?: enabledPriorities.first()
            DeviceHubChrome.updateText(compactPriorityBtn, priorityLabel(active))
        }
        updatingControls = false
    }

    private fun enabledCompactPriorities(): List<CompactTextPriority> = buildList {
        if (options.includeBeanFlavor) add(CompactTextPriority.BEAN_FLAVOR)
        if (options.includeNotes) add(CompactTextPriority.TASTING_NOTE)
        if (options.includeRecipeInfo) add(CompactTextPriority.RECIPE_INFO)
    }

    private fun priorityLabel(priority: CompactTextPriority): String = host.getString(
        when (priority) {
            CompactTextPriority.BEAN_FLAVOR -> R.string.shot_print_priority_flavor
            CompactTextPriority.TASTING_NOTE -> R.string.shot_print_priority_taste
            CompactTextPriority.RECIPE_INFO -> R.string.shot_print_priority_recipe
        },
    )

    private fun showCompactPriorityDialog() {
        val choices = enabledCompactPriorities()
        if (choices.size < 2) return
        val labels = choices.map(::priorityLabel).toTypedArray()
        val selected = choices.indexOf(options.compactPriority).coerceAtLeast(0)
        val dialog = AlertDialog.Builder(host)
            .setTitle(R.string.shot_print_compact_priority)
            .setSingleChoiceItems(labels, selected) { dlg, which ->
                choices.getOrNull(which)?.let { saveOptions(options.copy(compactPriority = it)) }
                dlg.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        host.trackDialog(AppDialog.show(dialog))
    }

    private fun showSignatureDialog() {
        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(24), style.dp(12), style.dp(24), style.dp(4))
        }
        val input = EditText(host).apply {
            style.apply(this, TaskProductVisualStyle.body)
            setText(options.shopSignature)
            setSelection(text.length)
            hint = host.getString(R.string.shot_print_shop_signature_hint)
            filters = arrayOf(InputFilter.LengthFilter(ShotPrintPreferences.MAX_SIGNATURE_CHARS))
            setSingleLine(true)
            visual.input(this)
        }
        box.addView(input, LinearLayout.LayoutParams(-1, -2))
        val dialog = AlertDialog.Builder(host)
            .setTitle(R.string.shot_print_shop_signature)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                saveOptions(options.copy(shopSignature = input.text?.toString().orEmpty()))
            }
            .setNeutralButton(R.string.shot_print_clear_signature) { _, _ ->
                saveOptions(options.copy(shopSignature = ""))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        host.trackDialog(AppDialog.show(dialog))
    }

    private fun showPairedPrinterPicker() {
        val result = ShotPrintTransport.listPairedPrinters(host)
        result.onFailure { err ->
            showStatus(err.message ?: host.getString(R.string.shot_print_bt_unavailable))
            return
        }
        val devices = result.getOrThrow()
        if (devices.isEmpty()) {
            val dialog = AlertDialog.Builder(host)
                .setTitle(R.string.shot_print_select_printer)
                .setMessage(R.string.shot_print_no_paired_printers)
                .setPositiveButton(R.string.shot_print_open_bt_settings) { _, _ ->
                    runCatching { host.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            host.trackDialog(AppDialog.show(dialog))
            return
        }
        val labels = devices.map { dev ->
            if (dev.likelyPrinter) "${dev.name} (${dev.address})" else "${dev.name} · ${dev.address}"
        }
        val dialog = AppDialog.choices(host, host.getString(R.string.shot_print_select_printer), labels) { idx ->
            val picked = devices.getOrNull(idx) ?: return@choices
            saveOptions(options.copy(printerAddress = picked.address, printerName = picked.name))
            showStatus(host.getString(R.string.shot_print_printer_selected, picked.name))
        }
        host.trackDialog(dialog)
    }

    private fun performTestPrint() {
        if (printingTest) return
        if (host.isExtractionActive(host.currentService)) {
            showStatus(host.getString(R.string.device_hub_extraction_receipt_lock))
            return
        }
        val address = options.printerAddress
        if (address.isNullOrBlank()) return
        if (BuildConfig.MOCK_MODE) {
            showStatus(host.getString(R.string.device_hub_receipt_test_mock))
            return
        }
        val targetName = options.printerName ?: address
        val model = ShotPrintTestReceiptFactory.buildTestModel(options)
        val currentOptions = options
        printingTest = true
        render(host.currentService)
        showStatus(host.getString(R.string.shot_print_sending, targetName))

        Thread({
            val result = ShotPrintTransport.sendEscPosOverBluetooth(host, address, model, currentOptions)
            host.runOnUiThread {
                if (host.isFinishing || host.isDestroyed) return@runOnUiThread
                printingTest = false
                render(host.currentService)
                result.onSuccess {
                    val ok = host.getString(R.string.shot_print_sent_ok, targetName)
                    showStatus(ok)
                    Toast.makeText(host, ok, Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    val detail = err.localizedMessage?.takeIf(String::isNotBlank) ?: err.javaClass.simpleName
                    showStatus(host.getString(R.string.shot_print_send_failed, detail))
                }
            }
        }, "device-hub-receipt-test").start()
    }

    private fun showStatus(message: String) {
        DeviceHubChrome.updateText(statusLine, message)
        statusLine.visibility = View.VISIBLE
    }
}
