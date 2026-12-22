package io.openhoyi.mobile

import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView

/** Exact production rebudgeting, shared with the isolated component container. No storage or actions. */
internal object HomeViewportBudget {
    fun install(root: View, content: LinearLayout, boilerRow: MachineHomeView,
        boilerDials: List<BoilerTemperatureDial>, phoneHome: Boolean, compactType: Boolean,
        compactLandscapeStop: View?, phoneLandscapeHome: Boolean = false, quickRow: View? = null) {
        val resources = root.resources
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        run {
            val scroll=root.findViewWithTag<ScrollView>("product/home/page-scroll")
            val updateBudget=android.view.ViewTreeObserver.OnGlobalLayoutListener {
                val available=scroll.height
                if(available>0) {
                    // Weighted cards may differ by a pixel. Use one shared portrait budget so
                    // they cannot alternately resize the same hero and request another layout.
                    val portraitWidth = boilerDials.minOfOrNull { dial ->
                        val card = dial.parent as View
                        (card.width-card.paddingLeft-card.paddingRight-dp(4)).coerceAtLeast(0)
                    } ?: 0
                    val portraitBudget = if (phoneHome && compactType && portraitWidth > 0) HomePortraitBudget.fit(
                        (portraitWidth/resources.displayMetrics.density).toInt(),
                        (available/resources.displayMetrics.density).toInt(), resources.configuration.fontScale) else null
                    portraitBudget?.let { boilerRow.setPortraitHeroHeight(dp(it.hero)) }
                    // Reserve the measured header, quick curves, warnings and padding first.
                    // Content may be viewport-filled, so sum children rather than its height.
                    val nonBoilerHeight = (0 until content.childCount).sumOf { index ->
                        val child = content.getChildAt(index)
                        if (child === boilerRow || child.visibility == View.GONE) 0 else {
                            val params = child.layoutParams as LinearLayout.LayoutParams
                            child.height + params.topMargin + params.bottomMargin
                        }
                    } + (boilerRow.layoutParams as LinearLayout.LayoutParams).let { it.topMargin + it.bottomMargin }
                    val effectiveBottomPad = if (phoneLandscapeHome) {
                        val density = resources.displayMetrics.density
                        val naturalBoiler = boilerRow.naturalLandscapeHeight.takeIf { it > 0 } ?: boilerRow.height
                        val naturalTotalDp = ((content.paddingTop + nonBoilerHeight + naturalBoiler) / density).toInt()
                        val availableDp = (available / density).toInt()
                        val systemBottomInsetDp = (root.paddingBottom / density).toInt()
                        val targetBottomPad = dp(HomeLandscapeBudget.phoneLandscapeBottomPaddingDp(
                            availableHeightDp = availableDp,
                            naturalContentHeightDp = naturalTotalDp,
                            systemBottomInsetDp = systemBottomInsetDp,
                            shortcutsVisible = quickRow?.visibility == View.VISIBLE,
                        ))
                        if (content.paddingBottom != targetBottomPad) {
                            content.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, targetBottomPad)
                        }
                        targetBottomPad
                    } else {
                        content.paddingBottom
                    }
                    val otherHeight = content.paddingTop + effectiveBottomPad + nonBoilerHeight
                    val machineHeight = HomeLandscapeBudget.remainingHeight(available, otherHeight)
                    if (!phoneHome) boilerRow.setLandscapeHeightBudget(machineHeight)
                    val compactWithStop = compactLandscapeStop?.visibility == View.VISIBLE &&
                        boilerRow.orientation == LinearLayout.HORIZONTAL
                    boilerDials.forEach { dial ->
                        val parent=dial.parent as View
                        val cardWidth=(parent.width-parent.paddingLeft-parent.paddingRight-dp(4)).coerceAtLeast(0)
                        if (cardWidth == 0) return@forEach
                        val diameter = portraitBudget?.let { minOf(dp(it.dial), boilerRow.portraitDialLimit() ?: Int.MAX_VALUE) }
                            ?: if (!phoneHome) {
                                val supportingHeight = (parent.height - dial.height).coerceAtLeast(0)
                                dp(HomeLandscapeBudget.dial(
                                    (cardWidth / resources.displayMetrics.density).toInt(),
                                    (machineHeight / resources.displayMetrics.density).toInt(),
                                    (supportingHeight / resources.displayMetrics.density).toInt(),
                                    resources.configuration.fontScale,
                                    compactWithStop = compactWithStop))
                            } else minOf(dp(216), cardWidth.coerceAtLeast(dp(112)))
                        if(dial.layoutParams.width!=diameter) dial.layoutParams=(dial.layoutParams as LinearLayout.LayoutParams).apply {width=diameter;height=diameter}
                    }
                }
            }
            // A warning or active-cup transition can change children while the filled
            // viewport keeps identical outer bounds. Rebudget those layouts too.
            content.viewTreeObserver.addOnGlobalLayoutListener(updateBudget)
        }
    }
}
