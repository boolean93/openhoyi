package io.openhoyi.mobile

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Pure home layout: live controls and readings stay outside the machine illustration. */
internal class MachineHomeView(
    context: Context,
    private val compactLandscape: Boolean,
    private val onOpenAi: (() -> Unit)? = null,
    private val compactTopAction: View? = null,
) : LinearLayout(context) {
    private var landscapeHeightBudget: Int? = null
    var naturalLandscapeHeight: Int = 0
        private set

    fun setLandscapeHeightBudget(height: Int) {
        if (portrait || landscapeHeightBudget == height) return
        landscapeHeightBudget = height
        requestLayout()
    }
    private var inlinePortrait = false
    private var tightInlinePortrait = false
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val portrait = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    private val studio = context.isStudioStyle()
    private val compactStudioLandscape = context.isStudioCompactLandscape()
    private val dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    private var studioBadge: TextView? = null
    private var machineOnline: Boolean = false
    private var studioRunMode: Boolean = true
    private var railNavigation: Boolean = !portrait && resources.configuration.screenWidthDp >= 600
    private val machineHero = createMachineHero()
    private val boilers = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val rightColumn: LinearLayout? = if (studio && !portrait) LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
    } else null
    private var studioFooter: View? = null

    init {
        orientation = if(portrait) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val heroParams = if (portrait) LayoutParams(-1, dp(156)).apply { bottomMargin = dp(12) }
            else LayoutParams(0, -1)
        addView(machineHero, heroParams)
        if (rightColumn != null) {
            rightColumn.addView(boilers, LayoutParams(-1, -2))
            addView(rightColumn, LayoutParams(0, -2, 1f))
        } else {
            addView(boilers, LayoutParams(-1, -2))
        }
    }

    fun setMachineRunMode(studioMode: Boolean) = setMachineConnection(online = true, studioMode = studioMode)

    fun setMachineConnection(online: Boolean, studioMode: Boolean) {
        val rail = resolveRailNavigation()
        if (machineOnline == online && studioRunMode == studioMode && railNavigation == rail) return
        machineOnline = online
        studioRunMode = studioMode
        railNavigation = rail
        updateStudioBadge()
    }

    private fun resolveRailNavigation(): Boolean {
        var cursor: Any? = parent
        while (cursor is View) {
            if (cursor is TaskPageFrame) return cursor.mode == TaskNavigationMode.RAIL
            cursor = cursor.parent
        }
        return !portrait && resources.configuration.screenWidthDp >= 600
    }

    private fun updateStudioBadge() {
        val badge = studioBadge ?: return
        val next = NavHomeWordmark.homeBadgeText(
            online = machineOnline,
            studioRunMode = studioRunMode,
            railNavigation = railNavigation,
            offlineLabel = context.getString(R.string.ux_home_offline_badge),
        )
        if (badge.text.toString() != next) badge.text = next
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val rail = resolveRailNavigation()
        if (railNavigation != rail) {
            railNavigation = rail
            updateStudioBadge()
        }
    }

    fun setStudioControlFooter(footer: View) {
        val col = rightColumn ?: return
        studioFooter?.let { col.removeView(it) }
        studioFooter = footer
        col.addView(footer, LayoutParams(-1, -2).apply { topMargin = dp(if (compactStudioLandscape) 6 else 12) })
    }

    private fun createMachineHero(): View {
        val description = context.getString(R.string.home_machine_description)
        val heroTag = "product/home/machine-hero"
        val photo = ImageView(context).apply {
            setImageResource(R.drawable.hoyi_machine)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val open = onOpenAi ?: return photo.apply {
            tag = heroTag
            contentDescription = description
        }
        val title = context.getString(R.string.ai_title)
        val style = TaskProductVisualStyle(context)
        val hint = style.text(
            "$title ↗",
            if (compactStudioLandscape) TaskProductVisualStyle.Type(12, 500, 16) else TaskProductVisualStyle.Type(14, 500, 20),
        ).apply {
            gravity = Gravity.CENTER
            if (style.studio) {
                if (compactStudioLandscape) {
                    StudioCapsuleGeometry.applyTo(this, heightDp = 24f, verticalPaddingDp = 3, baseTextMarginDp = 10f)
                } else {
                    StudioCapsuleGeometry.applyTo(this, heightDp = 30f, verticalPaddingDp = 5, baseTextMarginDp = 12f)
                }
            } else {
                setPadding(dp(10), dp(2), dp(10), dp(2))
            }
            background = style.shape(style.surface, outline = true, radius = if (style.studio) 999 else 12)
            keepOwnBackdropTreatment()
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        photo.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val heroCol = object : LinearLayout(context) {
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }.apply {
            tag = heroTag
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "$description · $title"
            tooltipText = title
            style.clickable(this)
            if (style.studio) {
                if (compactStudioLandscape) setPadding(dp(8), dp(4), dp(8), dp(4))
                else setPadding(dp(12), dp(10), dp(12), dp(10))
                background = object : android.graphics.drawable.Drawable() {
                    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    private val rect = android.graphics.RectF()
                    override fun draw(canvas: android.graphics.Canvas) {
                        val w = bounds.width().toFloat()
                        val h = bounds.height().toFloat()
                        if (w <= 0f || h <= 0f) return
                        val r = maxOf(w, h) * 0.56f
                        p.shader = android.graphics.RadialGradient(
                            w * 0.48f, h * 0.52f, r.coerceAtLeast(1f),
                            if (dark) intArrayOf(0x20FFFFFF, 0x08FFFFFF, 0x00000000)
                            else intArrayOf(0xE0FFFFFF.toInt(), 0x55FFFFFF, 0x00FFFFFF),
                            floatArrayOf(0f, 0.52f, 1f),
                            android.graphics.Shader.TileMode.CLAMP,
                        )
                        rect.set(0f, 0f, w, h)
                        canvas.drawRoundRect(rect, dp(18).toFloat(), dp(18).toFloat(), p)
                    }
                    override fun setAlpha(alpha: Int) { p.alpha = alpha }
                    override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
                    @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
                }
                val badge = style.text(
                    NavHomeWordmark.homeBadgeText(
                        online = machineOnline,
                        studioRunMode = studioRunMode,
                        railNavigation = railNavigation,
                        offlineLabel = context.getString(R.string.ux_home_offline_badge),
                    ),
                    TaskProductVisualStyle.Type(11, 700, 16),
                    "product/home/studio-badge",
                    secondary = true,
                ).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    letterSpacing = 0.04f
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    if (compactTopAction != null) {
                        minHeight = dp(if (compactStudioLandscape) 24 else 30)
                        setPaddingRelative(0, 0, dp(if (compactStudioLandscape) 78 else 96), 0)
                    }
                    background = null
                    keepOwnBackdropTreatment()
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                studioBadge = badge
                addView(badge, LayoutParams(-1, -2).apply {
                    bottomMargin = dp(if (compactTopAction != null && compactStudioLandscape) 2 else 4)
                })
            }
            // Give the caption its natural height; only the illustration yields space.
            addView(photo, LayoutParams(-1, 0, 1f))
            addView(hint, LayoutParams(-2, -2).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
                if (style.studio) topMargin = dp(4)
            })
            setOnClickListener { open() }
        }
        val overlayAction = compactTopAction ?: return heroCol
        return android.widget.FrameLayout(context).apply {
            addView(heroCol, android.widget.FrameLayout.LayoutParams(-1, -1))
            addView(
                overlayAction,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    overlayAction.minimumHeight,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    marginEnd = if (style.studio) dp(if (compactStudioLandscape) 0 else 4) else 0
                },
            )
        }
    }

    fun portraitDialLimit(): Int? = if (inlinePortrait)
        dp(HomePortraitBudget.inlineDialLimit(((width - paddingLeft - paddingRight) / density).toInt(), tightInlinePortrait)) else null

    fun setPortraitHeroHeight(height: Int) {
        if (!portrait || inlinePortrait) return
        if (machineHero.layoutParams.height != height) {
            machineHero.layoutParams = machineHero.layoutParams.apply { this.height = height }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rail = resolveRailNavigation()
        if (railNavigation != rail) {
            railNavigation = rail
            updateStudioBadge()
        }
        if (portrait && studio) {
            val width = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val contentWidthDp = (width / density).toInt()
            val narrowPortrait = contentWidthDp < 480
            val stackBoilers = contentWidthDp < 280 || resources.configuration.fontScale > 1.3f
            inlinePortrait = false
            tightInlinePortrait = false
            orientation = VERTICAL
            boilers.orientation = if (stackBoilers) VERTICAL else HORIZONTAL
            (machineHero.layoutParams as LayoutParams).apply {
                this.width = -1
                height = dp(if (narrowPortrait) 112 else if (stackBoilers) 164 else 188)
                marginEnd = 0
                bottomMargin = dp(if (narrowPortrait) 8 else 12)
            }
            (boilers.layoutParams as LayoutParams).apply {
                this.width = -1
                height = -2
                weight = 0f
            }
            val columnGap = dp(if (narrowPortrait) 8 else 12)
            for (index in 0 until boilers.childCount) {
                val card = boilers.getChildAt(index)
                card.setPadding(0, card.paddingTop, 0, card.paddingBottom)
                (card.layoutParams as LayoutParams).apply {
                    this.width = if (stackBoilers) -1 else 0
                    weight = if (stackBoilers) 0f else 1f
                    marginStart = if (!stackBoilers && index > 0) columnGap else 0
                    topMargin = if (stackBoilers && index > 0) dp(10) else 0
                    resolveLayoutDirection(card.layoutDirection)
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        if (portrait && HomePortraitBudget.compactTypography(
                resources.configuration.screenWidthDp, resources.configuration.screenHeightDp)) {
            val width = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val contentWidthDp = (width / density).toInt()
            tightInlinePortrait = HomePortraitBudget.tightInlineMachine(contentWidthDp, resources.configuration.fontScale)
            inlinePortrait = HomePortraitBudget.inlineMachine(contentWidthDp, resources.configuration.fontScale) || tightInlinePortrait
            for (index in 0 until boilers.childCount) {
                val card = boilers.getChildAt(index)
                val inset = dp(if (tightInlinePortrait) 4 else 8)
                card.setPadding(inset, card.paddingTop, inset, card.paddingBottom)
                (card.layoutParams as LayoutParams).apply {
                    marginStart = if (index == 0) 0 else dp(if (tightInlinePortrait) 4 else 8)
                    resolveLayoutDirection(card.layoutDirection)
                }
            }
            orientation = if (inlinePortrait) HORIZONTAL else VERTICAL
            (machineHero.layoutParams as LayoutParams).apply {
                this.width = if (inlinePortrait) dp(HomePortraitBudget.machineWidth(contentWidthDp)) else -1
                gravity = if (inlinePortrait) Gravity.TOP else -1
                if (inlinePortrait) height = this.width + dp(40)
                marginEnd = if (inlinePortrait) dp(if (tightInlinePortrait) 8 else 16) else 0
                bottomMargin = if (inlinePortrait) 0 else dp(12)
                resolveLayoutDirection(machineHero.layoutDirection)
            }
            (boilers.layoutParams as LayoutParams).apply {
                this.width = if (inlinePortrait) 0 else -1
                height = -2
                weight = if (inlinePortrait) 1f else 0f
            }
        }
        if (portrait) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        // Use this view's real width after shell/navigation padding, not display width.
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val textScale = resources.configuration.fontScale
        val budget = HomeLandscapeBudget.widths((width / density).toInt(), textScale, compactLandscape)
        setPadding(dp(budget.outer), paddingTop, dp(budget.outer), paddingBottom)
        orientation = if (budget.stacked) VERTICAL else HORIZONTAL
        val innerWidth = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val minimumCardWidth = dp(HomeLandscapeBudget.minimumDial(textScale) + 2 * budget.cardPadding + 4)
        val stackCards = budget.stacked && innerWidth < 2 * minimumCardWidth + dp(budget.cardGap)
        boilers.orientation = if (stackCards) VERTICAL else HORIZONTAL
        (machineHero.layoutParams as LayoutParams).apply {
            this.width = if (budget.stacked) innerWidth else dp(budget.image)
            height = if (budget.stacked) dp(180) else -1
            marginEnd = if (budget.stacked) 0 else dp(budget.imageGap)
            bottomMargin = if (budget.stacked) dp(8) else 0
            resolveLayoutDirection(machineHero.layoutDirection)
        }
        val controlsHost = rightColumn ?: boilers
        (controlsHost.layoutParams as LayoutParams).apply {
            this.width = if (budget.stacked) -1 else 0
            height = if (budget.stacked) -2 else -1
            weight = if (budget.stacked) 0f else 1f
        }
        val boilerWidth = if (budget.stacked) innerWidth else
            (innerWidth - dp(budget.image + budget.imageGap)).coerceAtLeast(0)
        val cardWidth = if (stackCards) boilerWidth else
            ((boilerWidth - dp(budget.cardGap) * (boilers.childCount - 1)) / boilers.childCount.coerceAtLeast(1)).coerceAtLeast(0)
        var naturalCardHeight = 0
        for (index in 0 until boilers.childCount) {
            val card = boilers.getChildAt(index)
            val cardPad = if (studio) dp(if (compactStudioLandscape) 2 else 4) else dp(budget.cardPadding)
            card.setPadding(cardPad, card.paddingTop, cardPad, card.paddingBottom)
            (card.layoutParams as LayoutParams).apply {
                this.width = if (stackCards) -1 else 0
                weight = if (stackCards) 0f else 1f
                marginStart = if (!stackCards && index > 0) dp(if (studio && !compactStudioLandscape) 12 else budget.cardGap) else 0
                topMargin = if (stackCards && index > 0) dp(8) else 0
                resolveLayoutDirection(card.layoutDirection)
            }
            card.measure(MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            naturalCardHeight = if (stackCards) naturalCardHeight + card.measuredHeight + (if (index > 0) dp(8) else 0)
                else maxOf(naturalCardHeight, card.measuredHeight)
        }
        val footerHeight = studioFooter?.let { footer ->
            footer.measure(MeasureSpec.makeMeasureSpec(boilerWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            footer.measuredHeight + dp(if (compactStudioLandscape) 6 else 12)
        } ?: 0
        val stackedImageHeight = if (budget.stacked) dp(188) else 0
        val naturalHeight = naturalCardHeight + footerHeight + stackedImageHeight + paddingTop + paddingBottom
        naturalLandscapeHeight = naturalHeight
        // Center the tools above the bottom shortcuts when there is room.
        // If the instruments need more than the viewport, keep their natural
        // height and let the page scroll.
        val availableHeight = landscapeHeightBudget ?: if (compactLandscape) 0 else dp(340)
        val desiredHeight = maxOf(availableHeight, naturalHeight)
        val measuredHeight = resolveSize(desiredHeight, heightMeasureSpec)
        val heroHeight = if (compactLandscape) minOf(naturalCardHeight + footerHeight, measuredHeight) else measuredHeight
        machineHero.layoutParams.height = if (budget.stacked) dp(180) else (minOf(heroHeight, dp(380)) * .99f).toInt()
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY))
    }

    fun addBoiler(card: View) {
        boilers.addView(card, LayoutParams(0, -2, 1f).apply {
            if (boilers.childCount > 0) marginStart = dp(8)
        })
    }
}
