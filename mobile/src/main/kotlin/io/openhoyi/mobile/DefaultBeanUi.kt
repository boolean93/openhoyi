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

    /** Warm-gray Studio Bento recessed slot fill (light #F6F6F3, OLED dark #222226). */
    fun warmSlotColor(context: Context, style: TaskProductVisualStyle): Int = when {
        !style.studio -> style.page
        isDarkTheme(context) -> Color.parseColor("#222226")
        else -> Color.parseColor("#F6F6F3")
    }

    fun warmSlotDrawable(context: Context, style: TaskProductVisualStyle, radiusDp: Int = 12): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = style.dp(radiusDp).toFloat()
            setColor(warmSlotColor(context, style))
            setStroke(style.dp(1).coerceAtLeast(1), style.border)
        }

    /**
     * Compact 18dp solid high-contrast "默认" / "Default" pill badge.
     * - Studio Light: #111113 fill, #FFFFFF text
     * - Studio Dark / OLED: #FFFFFF fill, #000000 text
     * - Classic Light/Dark: theme accent fill with adaptive high-contrast onAccent foreground
     */
    fun createDefaultBadge(
        context: Context,
        style: TaskProductVisualStyle,
        tag: String = "product/default-bean/badge",
        labelText: String = context.getString(R.string.default_bean_badge),
    ): TextView {
        val fillColor = style.accent
        val textColor = style.onAccent
        return TextView(context).apply {
            this.tag = tag
            text = labelText
            contentDescription = context.getString(R.string.default_bean_toggle_label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = TaskTypography.face(context, 500)
            includeFontPadding = false
            maxLines = 1
            gravity = Gravity.CENTER
            minHeight = style.dp(18)
            minimumHeight = style.dp(18)
            setPadding(style.dp(6), style.dp(1), style.dp(6), style.dp(1))
            setTextColor(textColor)
            fontFeatureSettings = "tnum"
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = style.dp(999).toFloat()
                setColor(fillColor)
            }
            keepOwnBackdropTreatment()
        }
    }

    fun createDefaultBadgeWithDose(
        context: Context,
        style: TaskProductVisualStyle,
        doseMg: Long,
        tag: String = "product/default-bean/badge",
    ): TextView = createDefaultBadge(
        context = context,
        style = style,
        tag = tag,
        labelText = context.getString(R.string.default_bean_badge_with_dose, BeanQuantity.formatGrams(doseMg)),
    )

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
            contentDescription = "${activity.getString(R.string.default_bean_toggle_label)} · $beanName"
        }
        val label = style.text(
            activity.getString(R.string.default_bean_toggle_label),
            TaskProductVisualStyle.body,
            "$tagPrefix/default-bean-label",
        )
        val toggle = HoyiSwitch(activity).apply {
            tag = "$tagPrefix/default-bean-switch"
            contentDescription = "${activity.getString(R.string.default_bean_toggle_label)} · $beanName"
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
     * Studio v2.1 dual warm-gray Bento slots for the Bean Detail "常用方案与冲煮记录" card:
     * - Upper slot: Default extraction bean flat toggle + crisp surface-white default-dose pill when ON.
     * - Lower slot: Default curve name & parameter summary + explicit surface-white action pill ("更换曲线 ›" / "选择曲线 ›").
     */
    fun addStudioBrewLoopSlots(
        activity: ThemedActivity,
        app: MobileApplication,
        style: TaskProductVisualStyle,
        parent: LinearLayout,
        beanId: String,
        batchId: String,
        beanName: String,
        boundCurveItem: CurveLibraryItem?,
        onPickCurve: () -> Unit,
        onChanged: () -> Unit,
    ) {
        val isDefault = app.defaultBeanPreferences.isDefaultBean(beanId)
        val upperSlot = style.column("product/inventory/default-bean-section").apply {
            background = warmSlotDrawable(activity, style, radiusDp = 12)
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            keepOwnBackdropTreatment()
        }
        val toggleRow = style.row("product/inventory/default-bean-row").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            isClickable = true
            isFocusable = true
            style.clickable(this)
            contentDescription = "${activity.getString(R.string.default_bean_toggle_label)} · $beanName"
        }
        val toggleLabel = style.text(
            activity.getString(R.string.default_bean_toggle_label),
            TaskProductVisualStyle.Type(14, 500, 20),
            "product/inventory/default-bean-label",
        )
        val toggle = HoyiSwitch(activity).apply {
            tag = "product/inventory/default-bean-switch"
            contentDescription = "${activity.getString(R.string.default_bean_toggle_label)} · $beanName"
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
        toggleRow.addView(toggleLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        toggleRow.addView(toggle, LinearLayout.LayoutParams(-2, -2))
        upperSlot.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))

        if (isDefault) {
            val doseMg = app.defaultBeanDoseMgFor(beanId)
            val doseLabel = activity.getString(R.string.default_bean_dose_chip, BeanQuantity.formatGrams(doseMg))
            val chipHost = style.row("product/inventory/default-bean-dose").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(48)
                isClickable = true
                isFocusable = true
                setPadding(0, style.dp(2), 0, style.dp(4))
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
                val fill = style.shape(style.surface, outline = true, radius = 999)
                val mask = style.shape(Color.WHITE, radius = 999)
                background = RippleDrawable(ColorStateList.valueOf(style.selected), fill, mask)
                keepOwnBackdropTreatment()
            }
            pill.addView(
                style.text(
                    doseLabel,
                    TaskProductVisualStyle.Type(13, 500, 18),
                    "product/inventory/default-bean-dose/value",
                ).apply {
                    fontFeatureSettings = "tnum"
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            pill.addView(
                style.text("▾", TaskProductVisualStyle.Type(12, 500, 16), secondary = true).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(6) },
            )
            chipHost.addView(pill, LinearLayout.LayoutParams(-2, -2))
            upperSlot.addView(chipHost, LinearLayout.LayoutParams(-1, -2))
        }
        style.add(parent, upperSlot, 8)

        val lowerSlot = style.row("product/inventory/default-curve").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(56)
            setPadding(style.dp(12), style.dp(10), style.dp(10), style.dp(10))
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                warmSlotDrawable(activity, style, radiusDp = 12),
                style.shape(Color.WHITE, radius = 12),
            )
            isClickable = true
            isFocusable = true
            keepOwnBackdropTreatment()
            setOnClickListener { onPickCurve() }
        }
        val curveCol = style.column()
        curveCol.addView(
            style.text(
                activity.getString(R.string.beans_default_curve_label),
                TaskProductVisualStyle.Type(12, 400, 16),
                secondary = true,
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        curveCol.addView(
            style.text(
                boundCurveItem?.name ?: activity.getString(R.string.beans_default_curve_unset),
                TaskProductVisualStyle.Type(14, 500, 20),
                "product/inventory/default-curve/value",
                secondary = boundCurveItem == null,
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) },
        )
        val curveSub = boundCurveItem?.let { CurveListRowSummary.format(activity, it, null).subtitle }
        if (!curveSub.isNullOrBlank()) {
            curveCol.addView(
                style.text(curveSub, TaskProductVisualStyle.Type(12, 400, 16), secondary = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) },
            )
        }
        val pillActionText = activity.getString(
            if (boundCurveItem != null) R.string.beans_default_curve_change_btn
            else R.string.beans_default_curve_choose_btn,
        )
        val actionPill = style.row("product/inventory/default-curve/action").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(34)
            setPadding(style.dp(10), style.dp(6), style.dp(8), style.dp(6))
            background = style.shape(style.surface, outline = true, radius = 999)
            keepOwnBackdropTreatment()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        actionPill.addView(
            style.text(pillActionText, TaskProductVisualStyle.Type(12, 500, 16)),
            LinearLayout.LayoutParams(-2, -2),
        )
        actionPill.addView(
            HomeVisualIcon(activity, "chevron", style.muted),
            LinearLayout.LayoutParams(style.dp(14), style.dp(14)).apply { marginStart = style.dp(2) },
        )
        lowerSlot.addView(curveCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(10) })
        lowerSlot.addView(actionPill, LinearLayout.LayoutParams(-2, -2))
        style.add(parent, lowerSlot, 8)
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
        val inlineForm = style.column("task-inline-form")
        val fields = style.column("bean-full-field")
        inlineForm.addView(fields, LinearLayout.LayoutParams(-1, -2))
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

        fun applyDelta(deltaMg: Long) {
            val current = runCatching { BeanQuantity.parseGrams(input.text.toString()) }.getOrNull()
                ?.takeIf { it > 0L }
            val next = DefaultDoseStepPolicy.step(current, deltaMg, BeanMetadataStore.MAX_DOSE_MG)
            val formatted = BeanQuantity.formatGrams(next)
            input.setText(formatted)
            input.setSelection(formatted.length)
        }
        val stepperRow = style.row("product/default-bean/dose-stepper-row").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        fun stepButton(label: String, tagName: String, deltaMg: Long): TextView =
            style.text(label, TaskProductVisualStyle.body.copy(weight = 500), tagName).apply {
                minHeight = style.dp(48)
                minWidth = style.dp(48)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
                background = style.shape(style.page, outline = true, radius = 999)
                keepOwnBackdropTreatment()
                isClickable = true
                isFocusable = true
                setOnClickListener { applyDelta(deltaMg) }
            }
        val minusBtn = stepButton("−0.5 g", "product/default-bean/dose-step-minus", -DefaultDoseStepPolicy.STEP_MG)
        val plusBtn = stepButton("+0.5 g", "product/default-bean/dose-step-plus", DefaultDoseStepPolicy.STEP_MG)
        stepperRow.addView(minusBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        stepperRow.addView(plusBtn, LinearLayout.LayoutParams(0, -2, 1f))

        QUICK_DOSE_PRESETS_MG.forEach { mg ->
            val chip = style.text(
                "${BeanQuantity.formatGrams(mg)} g",
                TaskProductVisualStyle.auxiliary.copy(weight = 500),
                "product/default-bean/dose-preset/$mg",
            ).apply {
                minHeight = style.dp(48)
                gravity = Gravity.CENTER
                includeFontPadding = false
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
        style.add(body, inlineForm, 12)
        style.add(body, stepperRow, 10)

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
