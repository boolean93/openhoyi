package io.openhoyi.mobile

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** Compact inline bean and dose presentation beside the curve title in the extraction header. */
internal object ExtractionHeaderBean {
    data class Display(
        val label: String,
        val summary: String,
        val unconfirmed: Boolean,
    )

    data class WidthAllocation(
        val identityWidth: Int,
        val beanWidth: Int,
    )

    fun resolve(
        observedCup: Boolean,
        cupBeanName: String?,
        cupDoseMg: Long?,
        preparedBeanName: String?,
        preparedDoseMg: Long?,
        preparedConfirmed: Boolean,
    ): Display? {
        val rawName = if (observedCup) cupBeanName else preparedBeanName
        val name = rawName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val doseMg = (if (observedCup) cupDoseMg else preparedDoseMg)?.takeIf { it > 0L }
        val compactDose = doseMg?.let { "${BeanQuantity.formatGrams(it)}g" }
        val summaryDose = doseMg?.let { "${BeanQuantity.formatGrams(it)} g" }
        val label = if (compactDose != null) "· $name $compactDose" else "· $name"
        val summary = if (summaryDose != null) "$name · $summaryDose" else name
        return Display(
            label = label,
            summary = summary,
            unconfirmed = !observedCup && !preparedConfirmed,
        )
    }

    /**
     * Shares available horizontal title space between the curve name and inline bean label without
     * letting either starve the other when both are long.
     */
    fun allocateWidths(
        availableWidth: Int,
        gap: Int,
        identityWidth: Int,
        beanWidth: Int,
    ): WidthAllocation {
        val safeAvailable = availableWidth.coerceAtLeast(0)
        val safeGap = gap.coerceAtLeast(0)
        val safeIdentity = identityWidth.coerceAtLeast(0)
        val safeBean = beanWidth.coerceAtLeast(0)
        if (safeBean == 0) {
            return WidthAllocation(identityWidth = minOf(safeIdentity, safeAvailable), beanWidth = 0)
        }
        if (safeIdentity + safeGap + safeBean <= safeAvailable) {
            return WidthAllocation(identityWidth = safeIdentity, beanWidth = safeBean)
        }
        val usable = (safeAvailable - safeGap).coerceAtLeast(0)
        val minIdentity = minOf(safeIdentity, (usable * 55) / 100)
        val maxBeanForMinIdentity = (usable - minIdentity).coerceAtLeast(0)
        val allocatedIdentity = if (safeBean <= maxBeanForMinIdentity) {
            minOf(safeIdentity, (usable - safeBean).coerceAtLeast(0))
        } else {
            minIdentity
        }
        val allocatedBean = minOf(safeBean, (usable - allocatedIdentity).coerceAtLeast(0))
        return WidthAllocation(identityWidth = allocatedIdentity, beanWidth = allocatedBean)
    }
}

/** Keeps the curve title and optional compact bean cue on one row with bounded truncation. */
internal class ExtractionIdentityRow(
    context: Context,
    private val identity: TextView,
    private val bean: TextView,
    private val gapPx: Int,
) : ViewGroup(context) {
    init {
        addView(identity)
        addView(bean)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val padH = paddingLeft + paddingRight
        val padV = paddingTop + paddingBottom
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val maxWidth = (MeasureSpec.getSize(widthMeasureSpec) - padH).coerceAtLeast(0)
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        if (bean.visibility == View.GONE) {
            val idSpec = if (widthMode == MeasureSpec.UNSPECIFIED) natural
            else MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST)
            identity.measure(idSpec, natural)
            setMeasuredDimension(
                resolveSize(identity.measuredWidth + padH, widthMeasureSpec),
                resolveSize(identity.measuredHeight + padV, heightMeasureSpec),
            )
            return
        }
        identity.measure(natural, natural)
        bean.measure(natural, natural)
        if (widthMode == MeasureSpec.UNSPECIFIED) {
            val w = identity.measuredWidth + gapPx + bean.measuredWidth + padH
            val h = maxOf(identity.measuredHeight, bean.measuredHeight) + padV
            setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
            return
        }
        val alloc = ExtractionHeaderBean.allocateWidths(
            availableWidth = maxWidth,
            gap = gapPx,
            identityWidth = identity.measuredWidth,
            beanWidth = bean.measuredWidth,
        )
        if (identity.measuredWidth != alloc.identityWidth) {
            identity.measure(MeasureSpec.makeMeasureSpec(alloc.identityWidth, MeasureSpec.EXACTLY), natural)
        }
        if (bean.measuredWidth != alloc.beanWidth) {
            bean.measure(MeasureSpec.makeMeasureSpec(alloc.beanWidth, MeasureSpec.EXACTLY), natural)
        }
        val usedWidth = identity.measuredWidth + (if (bean.measuredWidth > 0) gapPx + bean.measuredWidth else 0) + padH
        val usedHeight = maxOf(identity.measuredHeight, bean.measuredHeight) + padV
        setMeasuredDimension(resolveSize(usedWidth, widthMeasureSpec), resolveSize(usedHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val innerHeight = (b - t - paddingTop - paddingBottom).coerceAtLeast(0)
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val idTop = paddingTop + (innerHeight - identity.measuredHeight) / 2
        if (!rtl) {
            val idLeft = paddingLeft
            identity.layout(idLeft, idTop, idLeft + identity.measuredWidth, idTop + identity.measuredHeight)
            if (bean.visibility != View.GONE && bean.measuredWidth > 0) {
                val beanLeft = idLeft + identity.measuredWidth + gapPx
                val beanTop = paddingTop + (innerHeight - bean.measuredHeight) / 2
                bean.layout(beanLeft, beanTop, beanLeft + bean.measuredWidth, beanTop + bean.measuredHeight)
            }
        } else {
            val idRight = (r - l) - paddingRight
            identity.layout(idRight - identity.measuredWidth, idTop, idRight, idTop + identity.measuredHeight)
            if (bean.visibility != View.GONE && bean.measuredWidth > 0) {
                val beanRight = idRight - identity.measuredWidth - gapPx
                val beanTop = paddingTop + (innerHeight - bean.measuredHeight) / 2
                bean.layout(beanRight - bean.measuredWidth, beanTop, beanRight, beanTop + bean.measuredHeight)
            }
        }
    }
}
