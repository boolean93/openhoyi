package io.openhoyi.mobile

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout

/** Pure home layout: live controls and readings stay outside the machine illustration. */
internal class MachineHomeView(
    context: Context, private val compactLandscape: Boolean, private val onOpenAi: (() -> Unit)? = null,
) : LinearLayout(context) {
    private var landscapeHeightBudget: Int? = null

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
    private val machineHero = createMachineHero()
    private val boilers = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    init {
        orientation = if(portrait) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val heroParams = if (portrait) LayoutParams(-1, dp(156)).apply { bottomMargin = dp(12) }
            else LayoutParams(0, -1)
        addView(machineHero, heroParams)
        addView(boilers, LayoutParams(-1, -2))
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
        val hint = style.text("$title ↗", TaskProductVisualStyle.Type(14, 500, 20)).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(2), dp(10), dp(2))
            background = style.shape(style.surface, outline = true)
            keepOwnBackdropTreatment()
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        photo.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        return object : LinearLayout(context) {
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }.apply {
            tag = heroTag
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "$description · $title"
            tooltipText = title
            style.clickable(this)
            // Give the caption its natural height; only the illustration yields space.
            addView(photo, LayoutParams(-1, 0, 1f))
            addView(hint, LayoutParams(-2, -2).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            })
            setOnClickListener { open() }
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
        (boilers.layoutParams as LayoutParams).apply {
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
            card.setPadding(dp(budget.cardPadding), card.paddingTop, dp(budget.cardPadding), card.paddingBottom)
            (card.layoutParams as LayoutParams).apply {
                this.width = if (stackCards) -1 else 0
                weight = if (stackCards) 0f else 1f
                marginStart = if (!stackCards && index > 0) dp(budget.cardGap) else 0
                topMargin = if (stackCards && index > 0) dp(8) else 0
                resolveLayoutDirection(card.layoutDirection)
            }
            card.measure(MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            naturalCardHeight = if (stackCards) naturalCardHeight + card.measuredHeight + (if (index > 0) dp(8) else 0)
                else maxOf(naturalCardHeight, card.measuredHeight)
        }
        val stackedImageHeight = if (budget.stacked) dp(188) else 0
        val naturalHeight = naturalCardHeight + stackedImageHeight + paddingTop + paddingBottom
        // Center the tools above the bottom shortcuts when there is room.
        // If the instruments need more than the viewport, keep their natural
        // height and let the page scroll.
        val availableHeight = landscapeHeightBudget ?: if (compactLandscape) 0 else dp(340)
        val desiredHeight = maxOf(availableHeight, naturalHeight)
        val measuredHeight = resolveSize(desiredHeight, heightMeasureSpec)
        val heroHeight = if (compactLandscape) minOf(naturalCardHeight, measuredHeight) else measuredHeight
        machineHero.layoutParams.height = if (budget.stacked) dp(180) else (minOf(heroHeight, dp(340)) * .99f).toInt()
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY))
    }

    fun addBoiler(card: View) {
        boilers.addView(card, LayoutParams(0, -2, 1f).apply {
            if (boilers.childCount > 0) marginStart = dp(8)
        })
    }
}
