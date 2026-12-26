package io.openhoyi.mobile

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.view.Gravity
import android.view.View
import android.widget.*

internal class TaskNavigationView(private val activity: Activity, private val productVisualStyle: TaskProductVisualStyle? = null,
    private val destinationProvider: () -> TaskDestination? = { TaskNavigationModel.forPage(activity.javaClass.simpleName) },
    private val onDestination: (TaskDestination) -> Unit = { open(activity, it) }) : LinearLayout(activity) {
    private val chrome = TaskShellVisualStyle(activity)
    init {
        setBackgroundColor(chrome.surface)
        (activity as? ThemedActivity)?.installPageBackdrop(this, chrome.surface, navigation = true)
    }
    private data class RenderState(
        val mode: TaskNavigationMode,
        val includeTools: Boolean,
        val compactRailGapDp: Int?,
        val locked: Boolean,
        val visibility: NavigationVisibility,
    )
    private var rendered: RenderState? = null
    private var navigationLocked = false
    private var lockedToast: Toast? = null
    private var basePadding = SystemBarInsets.ZERO
    private var systemBarInsets = SystemBarInsets.ZERO

    fun setSystemBarInsets(insets: SystemBarInsets) {
        if (systemBarInsets == insets) return
        systemBarInsets = insets
        applyPadding()
    }

    private fun applyPadding() {
        val extra = if (rendered?.mode == TaskNavigationMode.BOTTOM) systemBarInsets else SystemBarInsets.ZERO
        val left = basePadding.left + extra.left
        val top = basePadding.top + extra.top
        val right = basePadding.right + extra.right
        val bottom = basePadding.bottom + extra.bottom
        if (paddingLeft != left || paddingTop != top || paddingRight != right || paddingBottom != bottom) {
            setPadding(left, top, right, bottom)
        }
    }
    /** Locks all top-level navigation items while live extraction is actively running. */
    fun setNavigationLocked(locked: Boolean) {
        if (navigationLocked == locked) return
        navigationLocked = locked
        if (!locked) {
            lockedToast?.cancel()
            lockedToast = null
        }
        rendered = null
        requestLayout()
    }
    private class WordmarkLineSpan(
        private val sizePx: Float,
        private val face: Typeface,
        private val spacingEm: Float,
    ) : MetricAffectingSpan() {
        override fun updateMeasureState(textPaint: TextPaint) {
            textPaint.textSize = sizePx
            textPaint.typeface = face
            textPaint.letterSpacing = spacingEm
            textPaint.isFakeBoldText = false
        }

        override fun updateDrawState(textPaint: TextPaint) {
            updateMeasureState(textPaint)
        }
    }

    private fun measureWordmarkLine(line: String, sizeSp: Float, weight: Int, letterSpacingEm: Float): Float =
        TextPaint().apply {
            textSize = AppTextUnits.pixels(activity.resources, sizeSp)
            typeface = NavHomeWordmark.latinWordmarkTypeface(weight)
            letterSpacing = letterSpacingEm
        }.measureText(line)

    private fun buildBrandRailWordmark(spec: NavHomeWordmark.RailSpec, tint: Int, active: Boolean): CharSequence {
        val text = NavHomeWordmark.RAIL_TEXT
        val split = NavHomeWordmark.RAIL_TOP_LINE.length
        val openLineEnd = split + 1 // Include '\n' so line 0 adopts the compact 9sp/8.5sp metrics.
        val openColor = NavHomeWordmark.openLineColor(tint, active)
        return SpannableStringBuilder(text).apply {
            setSpan(
                WordmarkLineSpan(
                    sizePx = AppTextUnits.pixels(activity.resources, spec.openSizeSp),
                    face = NavHomeWordmark.latinWordmarkTypeface(spec.openWeight),
                    spacingEm = spec.openLetterSpacingEm,
                ),
                0,
                openLineEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(ForegroundColorSpan(openColor), 0, split, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(
                WordmarkLineSpan(
                    sizePx = AppTextUnits.pixels(activity.resources, spec.hoyiSizeSp),
                    face = NavHomeWordmark.latinWordmarkTypeface(spec.hoyiWeight),
                    spacingEm = spec.hoyiLetterSpacingEm,
                ),
                openLineEnd,
                text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(ForegroundColorSpan(tint), openLineEnd, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** Keep translated labels intact at the selected app text size, without shrinking text. */
    fun requiredRailWidth(): Int {
        val compactStudioRail = chrome.studio && activity.isStudioCompactLandscape()
        val labelSp = if (compactStudioRail) 14f else 16f
        val paint = TextPaint().apply {
            textSize = AppTextUnits.pixels(activity.resources, labelSp)
            typeface = TaskTypography.face(activity, 500)
        }
        val widest = activity.navigationVisibility().visibleAll().maxOf { destination ->
            if (activity is MainActivity && destination == TaskDestination.BREW) {
                val spec = NavHomeWordmark.railSpec(compactStudioRail)
                maxOf(
                    measureWordmarkLine(NavHomeWordmark.RAIL_TOP_LINE, spec.openSizeSp, spec.openWeight, spec.openLetterSpacingEm),
                    measureWordmarkLine(NavHomeWordmark.RAIL_BOTTOM_LINE, spec.hoyiSizeSp, spec.hoyiWeight, spec.hoyiLetterSpacingEm),
                )
            } else {
                val id = when {
                    chrome.studio && destination == TaskDestination.SCALE -> R.string.task_scale_studio_tab
                    else -> label(destination)
                }
                paint.measureText(activity.getString(id))
            }
        }
        val extraDp = if (compactStudioRail) {
            val startDp = StudioCapsuleGeometry.iconPaddingDp(48f, 18f)
            val endDp = StudioCapsuleGeometry.textPaddingDp(48f, 10f)
            startDp + 18 + 6 + endDp + 12
        } else if (chrome.studio) {
            val startDp = StudioCapsuleGeometry.iconPaddingDp(50f, 22f)
            val endDp = StudioCapsuleGeometry.textPaddingDp(50f, 15f)
            startDp + 22 + 8 + endDp + 16
        } else 24 + 8 + 16
        return kotlin.math.ceil(widest + HoyiUi.dp(activity, extraDp)).toInt()
    }
    fun refreshSelection() { rendered = null; requestLayout() }
    fun render(mode: TaskNavigationMode, includeTools: Boolean, compactRailGapDp: Int? = null) {
        val visibility = activity.navigationVisibility()
        val next = RenderState(mode, includeTools, compactRailGapDp, navigationLocked, visibility)
        if (rendered == next) return
        rendered = next
        removeAllViews()
        orientation = if (mode == TaskNavigationMode.RAIL) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER
        val styledRail = productVisualStyle != null && mode == TaskNavigationMode.RAIL
        val studioRail = chrome.studio && mode == TaskNavigationMode.RAIL
        val compactStudioRail = studioRail && activity.isStudioCompactLandscape()
        val studioBottom = chrome.studio && mode == TaskNavigationMode.BOTTOM
        val shellRail = styledRail && activity is MainActivity
        val shortRail = shellRail && compactRailGapDp != null
        val railGap = HoyiUi.dp(activity, compactRailGapDp ?: if (compactStudioRail) 3 else if (studioRail) 6 else 8)
        basePadding = SystemBarInsets(
            if (compactStudioRail) HoyiUi.dp(activity, 6) else if (styledRail) HoyiUi.dp(activity, 8) else if (studioBottom) HoyiUi.dp(activity, 6) else 0,
            if (shellRail) railGap else if (styledRail) HoyiUi.dp(activity, 16) else if (studioBottom) HoyiUi.dp(activity, 4) else 0,
            if (compactStudioRail) HoyiUi.dp(activity, 6) else if (styledRail) HoyiUi.dp(activity, 8) else if (studioBottom) HoyiUi.dp(activity, 6) else 0,
            if (styledRail) railGap else if (studioBottom) HoyiUi.dp(activity, 4) else 0,
        )
        applyPadding()
        if (styledRail && !shellRail) addView(productVisualStyle!!.text("HOYI", TaskProductVisualStyle.action, "product/nav/brand").apply {
            gravity = Gravity.CENTER; minimumHeight = HoyiUi.dp(activity, 32)
        }, LayoutParams(-1, -2).apply { bottomMargin = HoyiUi.dp(activity, 16) })
        val visibleTools = visibility.visibleTools()
        val firstTool = if (includeTools) visibleTools.firstOrNull() else null
        val items = visibility.visible(includeTools)
        items.forEach { destination ->
            val brandHome = activity is MainActivity && destination == TaskDestination.BREW
            val labelId = if (brandHome) R.string.task_home_tab else label(destination)
            val accessibleLabel = if (brandHome) NavHomeWordmark.CONTENT_DESCRIPTION else activity.getString(labelId)
            if (mode == TaskNavigationMode.RAIL && destination == firstTool) {
                addView(View(activity), LayoutParams(-1, railGap))
                addView(View(activity), LayoutParams(-1, 0, 1f))
            }
            val active = destinationProvider() == destination
            val tint = if (active) chrome.selectedInk else if (chrome.studio) chrome.muted else chrome.ink
            val itemHeightDp = if (compactStudioRail) 48 else if (shellRail) if (shortRail) 48 else if (studioRail) 50 else 60 else if (styledRail) 64 else if (studioBottom) 48 else 48
            val glyphDp = if (compactStudioRail) 18 else if (studioRail) 22 else if (styledRail && (!shellRail || !shortRail)) 24 else 20
            val item = LinearLayout(activity).apply {
                tag = "task-nav:${destination.name}"
                orientation = if (mode == TaskNavigationMode.RAIL) HORIZONTAL else VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = HoyiUi.dp(activity, itemHeightDp)
                minimumWidth = HoyiUi.dp(activity, 48)
                if (studioRail) {
                    StudioCapsuleGeometry.applyTo(
                        this,
                        heightDp = itemHeightDp.toFloat(),
                        verticalPaddingDp = if (shortRail || compactStudioRail) 0 else 4,
                        baseTextMarginDp = if (compactStudioRail) 10f else 15f,
                        leadingIconDp = glyphDp.toFloat(),
                    )
                } else {
                    setPadding(0, HoyiUi.dp(activity, if (shortRail) 0 else 4), 0,
                        HoyiUi.dp(activity, if (shortRail) 0 else 4))
                }
                contentDescription = if (navigationLocked)
                    activity.getString(R.string.extraction_nav_locked, accessibleLabel)
                else accessibleLabel
                isSelected = active
                isEnabled = true
                isClickable = true
                isFocusable = true
                alpha = 1f
                background = chrome.navigationBackground(active, bottomBar = studioBottom)
                setOnClickListener {
                    if (navigationLocked) {
                        lockedToast?.cancel()
                        lockedToast = Toast.makeText(activity, R.string.extraction_nav_locked_toast, Toast.LENGTH_SHORT).also { it.show() }
                    } else {
                        onDestination(destination)
                    }
                }
            }
            val glyph: View = if (chrome.studio) {
                StudioNavIconView(activity, destination, tint).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            } else if (productVisualStyle != null) HomeVisualIcon(activity, when (destination) {
                TaskDestination.BREW -> "coffee"
                TaskDestination.CURVES -> "curve"
                TaskDestination.HISTORY -> "history"
                TaskDestination.BEANS -> "bean"
                TaskDestination.SCALE -> "scale"
                TaskDestination.SETTINGS -> "settings"
            }, tint, strokeDp = chrome.iconStrokeDp, solidAccents = chrome.solidIcons) else ImageView(activity).apply {
                setImageResource(icon(destination)); imageTintList = ColorStateList.valueOf(tint)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val glyphSize = HoyiUi.dp(activity, glyphDp)
            item.addView(glyph, LayoutParams(glyphSize, glyphSize))
            item.addView(TextView(activity).apply {
                if (brandHome && mode == TaskNavigationMode.RAIL) {
                    val spec = NavHomeWordmark.railSpec(compactStudioRail)
                    text = buildBrandRailWordmark(spec, tint, active)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, spec.hoyiSizeSp)
                    typeface = NavHomeWordmark.latinWordmarkTypeface(spec.hoyiWeight)
                    includeFontPadding = false
                    paint.isFakeBoldText = false
                    setLineSpacing(0f, NavHomeWordmark.RAIL_LINE_SPACING_MULTIPLIER)
                    minHeight = 0
                    maxLines = 2
                    ellipsize = null
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(tint)
                } else if (brandHome) {
                    val sizeSp = NavHomeWordmark.bottomSizeSp(studio = chrome.studio)
                    val weight = NavHomeWordmark.bottomWeight(studio = chrome.studio)
                    val lineSp = NavHomeWordmark.bottomLineHeightSp(studio = chrome.studio)
                    text = NavHomeWordmark.BOTTOM_TEXT
                    textSize = sizeSp
                    productVisualStyle?.apply(this, TaskProductVisualStyle.Type(sizeSp.toInt(), 700, lineSp))
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizeSp)
                    typeface = NavHomeWordmark.latinWordmarkTypeface(weight)
                    letterSpacing = NavHomeWordmark.BOTTOM_LETTER_SPACING_EM
                    paint.isFakeBoldText = false
                    // Keep maxLines=1 without setSingleLine(true), which resets minHeight(lineSp) to 1 line
                    // and caused a 2dp height mismatch vs adjacent 50dp Classic bottom tabs.
                    maxLines = 1
                    ellipsize = null
                    gravity = Gravity.CENTER
                    setTextColor(tint)
                } else {
                    text = activity.getString(when {
                        mode == TaskNavigationMode.BOTTOM && destination == TaskDestination.SCALE -> R.string.task_scale_bottom_tab
                        studioRail && destination == TaskDestination.SCALE -> R.string.task_scale_studio_tab
                        else -> labelId
                    }); textSize = if (compactStudioRail) 14f else if (mode == TaskNavigationMode.RAIL) 16f else if (studioBottom) 11f else 14f; gravity = Gravity.CENTER
                    productVisualStyle?.apply(this, TaskProductVisualStyle.Type(
                        if (compactStudioRail) 14 else if (mode == TaskNavigationMode.RAIL) 16 else if (studioBottom) 11 else 14, 500,
                        if (compactStudioRail) 20 else if (mode == TaskNavigationMode.RAIL) 24 else if (studioBottom) 16 else 22))
                    typeface = TaskTypography.face(activity, if ((studioRail || studioBottom) && active) 700 else 500)
                    if (shellRail) {
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (compactStudioRail) 14f else 16f)
                        val line = productVisualStyle!!.sp(if (compactStudioRail) 20 else 24).toInt()
                        if (android.os.Build.VERSION.SDK_INT >= 28) setLineHeight(line)
                        else setLineSpacing((line - paint.fontMetricsInt.descent + paint.fontMetricsInt.ascent)
                            .coerceAtLeast(0).toFloat(), 1f)
                        minHeight = line
                    }
                    gravity = Gravity.CENTER
                    setTextColor(tint)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(if (mode == TaskNavigationMode.RAIL) -2 else -1, -2).apply {
                if (mode == TaskNavigationMode.RAIL) marginStart = HoyiUi.dp(activity, if (compactStudioRail) 6 else 8)
            })
            addView(item, if (mode == TaskNavigationMode.RAIL) LayoutParams(if (studioRail) -2 else -1, -2).apply {
                if (studioRail) gravity = Gravity.CENTER_HORIZONTAL
                if (styledRail && destination != items.first() && destination != firstTool) topMargin = railGap
            } else LayoutParams(0, -2, 1f).apply {
                if (studioBottom) {
                    marginStart = HoyiUi.dp(activity, 2)
                    marginEnd = HoyiUi.dp(activity, 2)
                }
            })
        }
    }
    companion object {
        private fun label(destination: TaskDestination) = when (destination) {
            TaskDestination.BREW -> R.string.ui_brew
            TaskDestination.CURVES -> R.string.ui_curves
            TaskDestination.HISTORY -> R.string.ui_history
            TaskDestination.BEANS -> R.string.ui_beans
            TaskDestination.SCALE -> R.string.scale_title
            TaskDestination.SETTINGS -> R.string.ui_settings
        }
        private fun icon(destination: TaskDestination) = when (destination) {
            TaskDestination.BREW -> R.drawable.nav_home
            TaskDestination.CURVES -> R.drawable.nav_curves
            TaskDestination.HISTORY -> R.drawable.nav_history
            TaskDestination.BEANS -> R.drawable.nav_beans
            TaskDestination.SCALE -> R.drawable.nav_scale
            TaskDestination.SETTINGS -> R.drawable.nav_settings
        }
        private fun open(activity: Activity, destination: TaskDestination) {
            val target = when (destination) {
                TaskDestination.BREW -> HomeActivity::class.java
                TaskDestination.CURVES -> CurveActivity::class.java
                TaskDestination.HISTORY -> HistoryActivity::class.java
                TaskDestination.BEANS -> BeanInventoryActivity::class.java
                TaskDestination.SCALE -> ScaleActivity::class.java
                TaskDestination.SETTINGS -> AppSettingsActivity::class.java
            }
            if (activity.javaClass == target || destination == TaskDestination.BREW && activity is ExtractionActivity) return
            activity.startActivity(Intent(activity, target).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        fun createToolsHost(activity: Activity, onDestination: (TaskDestination) -> Unit = { open(activity, it) }): LinearLayout = LinearLayout(activity).apply {
            tag = "task-tools-host"; visibility = GONE
            addView(TextView(activity).apply {
                tag = "task-tools-menu"; text = activity.getString(R.string.task_tools); textSize = 14f
                gravity = Gravity.CENTER; minWidth = HoyiUi.dp(activity, 48); minHeight = HoyiUi.dp(activity, 48)
                setTextColor(if (activity.isStudioStyle()) TaskProductVisualStyle(activity).ink else activity.appColor(R.color.mobile_accent)); isClickable = true; isFocusable = true
                contentDescription = text
                setOnClickListener {
                    val options = activity.navigationVisibility().visibleTools()
                    val dialog = AppDialog.choices(activity, activity.getString(R.string.task_tools),
                        options.map { activity.getString(label(it)) }) { index ->
                        options.getOrNull(index)?.let(onDestination)
                    }
                    (activity as? MainActivity)?.trackDialog(dialog)
                }
            }, LayoutParams(-2, -2))
        }
    }
}
