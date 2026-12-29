package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Shared UI helpers for the persistent default extraction coffee bean across bean list, detail, and dialogs. */
internal object DefaultBeanUi {
    private val QUICK_DOSE_PRESETS_MG = listOf(15_000L, 18_000L, 19_000L, 20_000L)

    fun isDarkTheme(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /**
     * Compact 18dp solid high-contrast "默认" / "Default" pill badge.
     * - Studio Light: #111113 fill, #FFFFFF text
     * - Studio Dark / OLED: #FFFFFF fill, #000000 text
     * - Classic: accent fill, #FFFFFF text
     */
    fun createDefaultBadge(
        context: Context,
        style: TaskProductVisualStyle,
        tag: String = "product/default-bean/badge",
    ): TextView {
        val dark = isDarkTheme(context)
        val fillColor = when {
            style.studio && dark -> Color.WHITE
            style.studio -> Color.parseColor("#111113")
            else -> style.accent
        }
        val textColor = when {
            style.studio && dark -> Color.BLACK
            else -> Color.WHITE
        }
        return TextView(context).apply {
            this.tag = tag
            text = context.getString(R.string.default_bean_badge)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = TaskTypography.face(context, 500)
            includeFontPadding = false
            maxLines = 1
            gravity = Gravity.CENTER
            minHeight = style.dp(18)
            minimumHeight = style.dp(18)
            setPadding(style.dp(6), style.dp(1), style.dp(6), style.dp(1))
            setTextColor(textColor)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = style.dp(999).toFloat()
                setColor(fillColor)
            }
            keepOwnBackdropTreatment()
        }
    }

    /**
     * Wraps a single-line bean name alongside the solid "默认" badge so long bean names ellipsize
     * without ever clipping or pushing out the badge.
     */
    fun createNameWithDefaultBadge(
        context: Context,
        style: TaskProductVisualStyle,
        nameView: TextView,
        badgeTag: String,
    ): LinearLayout {
        nameView.maxLines = 1
        nameView.ellipsize = TextUtils.TruncateAt.END
        val badge = createDefaultBadge(context, style, badgeTag)
        val gap = style.dp(6)
        return object : LinearLayout(context) {
            init {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(nameView, LayoutParams(-2, -2))
                addView(badge, LayoutParams(-2, -2).apply { marginStart = gap })
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val widthMode = MeasureSpec.getMode(widthMeasureSpec)
                if (widthMode == MeasureSpec.UNSPECIFIED) {
                    (nameView.layoutParams as LayoutParams).apply { width = -2; weight = 0f }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }
                val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                badge.measure(free, free)
                nameView.measure(free, free)
                val badgeSlot = badge.measuredWidth + gap
                val fitsNaturally = nameView.measuredWidth + badgeSlot <= available
                (nameView.layoutParams as LayoutParams).apply {
                    width = if (fitsNaturally) -2 else (available - badgeSlot).coerceAtLeast(0)
                    weight = 0f
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
    }

    /**
     * Adds the inline "默认萃取豆" toggle row (and on-state default dose pill) inside an existing
     * bean detail card without introducing any extra card wrapper.
     */
    fun addDefaultBeanRow(
        activity: ThemedActivity,
        app: MobileApplication,
        style: TaskProductVisualStyle,
        parent: LinearLayout,
        beanId: String,
        batchId: String,
        beanName: String,
        tagPrefix: String,
        onChanged: () -> Unit,
    ) {
        val isDefault = app.defaultBeanPreferences.isDefaultBean(beanId)
        val container = style.column("$tagPrefix/default-bean-section")

        val toggleRow = style.row("$tagPrefix/default-bean-row").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            setPadding(style.dp(4), style.dp(4), style.dp(2), style.dp(4))
            isClickable = true
            isFocusable = true
            style.clickable(this)
        }
        val label = style.text(
            activity.getString(R.string.default_bean_toggle_label),
            TaskProductVisualStyle.body,
            "$tagPrefix/default-bean-label",
        )
        val toggle = HoyiSwitch(activity).apply {
            tag = "$tagPrefix/default-bean-switch"
            contentDescription = activity.getString(R.string.default_bean_toggle_label)
            isChecked = isDefault
            jumpDrawablesToCurrentState()
        }
        var handling = false
        fun applyChecked(checked: Boolean) {
            if (handling) return
            handling = true
            if (checked) {
                app.setDefaultExtractionBean(beanId = beanId, preferredBatchId = batchId)
            } else if (app.defaultBeanPreferences.isDefaultBean(beanId)) {
                app.clearDefaultExtractionBean()
            }
            handling = false
            onChanged()
        }
        toggle.setOnCheckedChangeListener { _, checked -> applyChecked(checked) }
        toggleRow.setOnClickListener { toggle.isChecked = !toggle.isChecked }
        toggleRow.addView(label, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        toggleRow.addView(toggle, LinearLayout.LayoutParams(-2, -2))
        container.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))

        if (isDefault) {
            val doseMg = app.defaultBeanDoseMgFor(beanId)
            val doseLabel = activity.getString(R.string.default_bean_dose_chip, BeanQuantity.formatGrams(doseMg))
            val chipHost = style.row("$tagPrefix/default-bean-dose").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(48)
                isClickable = true
                isFocusable = true
                setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(6))
                contentDescription = "$doseLabel · ${activity.getString(R.string.default_bean_dose_dialog_title)}"
                setOnClickListener {
                    showDefaultDoseDialog(
                        activity = activity,
                        style = style,
                        beanName = beanName,
                        currentDoseMg = doseMg,
                    ) { newMg ->
                        app.updateDefaultBeanDose(beanId, newMg)
                        onChanged()
                    }
                }
            }
            val pill = style.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(style.dp(12), style.dp(6), style.dp(10), style.dp(6))
                val fill = style.shape(style.page, outline = true, radius = 999)
                val mask = style.shape(Color.WHITE, radius = 999)
                background = RippleDrawable(ColorStateList.valueOf(style.selected), fill, mask)
                keepOwnBackdropTreatment()
            }
            pill.addView(
                style.text(
                    doseLabel,
                    TaskProductVisualStyle.auxiliary.copy(weight = 500),
                    "$tagPrefix/default-bean-dose/value",
                ).apply {
                    fontFeatureSettings = "tnum"
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            pill.addView(
                HomeVisualIcon(activity, "chevron", style.muted).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(style.dp(14), style.dp(14)).apply { marginStart = style.dp(4) },
            )
            chipHost.addView(pill, LinearLayout.LayoutParams(-2, -2))
            container.addView(chipHost, LinearLayout.LayoutParams(-1, -2))
        }

        style.add(parent, container, 4)
    }

    /**
     * Inline default-dose adjuster dialog with quick presets (15 / 18 / 19 / 20 g) + custom numeric input.
     */
    fun showDefaultDoseDialog(
        activity: ThemedActivity,
        style: TaskProductVisualStyle,
        beanName: String,
        currentDoseMg: Long,
        onSave: (Long) -> Unit,
    ): AlertDialog {
        val formStyle = TaskProductFormStyle(activity)
        val body = style.column("product/default-bean/dose-dialog-body").apply {
            setPadding(0, style.dp(4), 0, style.dp(4))
        }
        style.add(
            body,
            style.text(
                beanName,
                TaskProductVisualStyle.body.copy(weight = 500),
                "product/default-bean/dose-dialog-bean",
            ),
        )
        style.add(
            body,
            style.text(
                activity.getString(R.string.default_bean_dose_dialog_hint),
                TaskProductVisualStyle.auxiliary,
                secondary = true,
            ),
            4,
        )

        val quickRow = ShareChipFlowLayout(activity, style.dp(8), style.dp(6)).apply {
            tag = "product/default-bean/dose-dialog-presets"
        }
        val fields = style.column("bean-full-field")
        val input: EditText = activity.beanInput(fields, R.string.dose_amount, numeric = true).apply {
            formStyle.input(this, "default-dose", "amount")
            setText(BeanQuantity.formatGrams(currentDoseMg))
            setSelection(text.length)
        }
        (0 until fields.childCount).map(fields::getChildAt)
            .filterIsInstance<TextView>()
            .firstOrNull { it.labelFor == input.id }
            ?.let { formStyle.label(it, belowGap = true) }
        formStyle.unit(input, "g", "default-dose", "amount")

        QUICK_DOSE_PRESETS_MG.forEach { mg ->
            val chip = style.text(
                "${BeanQuantity.formatGrams(mg)} g",
                TaskProductVisualStyle.auxiliary.copy(weight = 500),
                "product/default-bean/dose-preset/$mg",
            ).apply {
                minHeight = style.dp(40)
                gravity = Gravity.CENTER
                setPadding(style.dp(14), style.dp(8), style.dp(14), style.dp(8))
                background = style.shape(style.page, outline = true, radius = 999)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val formatted = BeanQuantity.formatGrams(mg)
                    input.setText(formatted)
                    input.setSelection(formatted.length)
                }
            }
            quickRow.addView(chip)
        }
        style.add(body, quickRow, 12)
        style.add(body, fields, 12)

        val errorView = formStyle.error(activity.beanError(body))

        val dialog = AppDialog.show(
            context = activity,
            title = activity.getString(R.string.default_bean_dose_dialog_title),
            body = body,
            positive = AppDialog.Action(activity.getString(R.string.default_bean_dose_save)) {},
            negative = AppDialog.Action(activity.getString(android.R.string.cancel)) {},
        )
        // Rebind positive button so invalid input keeps the dialog open with inline error.
        dialog.findViewById<View>(android.R.id.content)?.findViewWithTag<View>("app-dialog-positive")
            ?.setOnClickListener {
                val parsed = runCatching { BeanQuantity.parseGrams(input.text.toString()) }
                    .getOrNull()
                    ?.takeIf { it in 1L..BeanMetadataStore.MAX_DOSE_MG }
                if (parsed == null) {
                    errorView.setText(R.string.default_bean_dose_invalid)
                    return@setOnClickListener
                }
                dialog.dismiss()
                onSave(parsed)
            }
        return dialog
    }
}
