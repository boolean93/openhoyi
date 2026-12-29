package io.openhoyi.mobile

import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.AdapterView
import android.widget.TextView
import io.openhoyi.bean.BatchBalance

/** Fixed page regions: only collections and dialog text own a scroll range. */
internal data class BeanPageRegions(val actions: LinearLayout, val header: LinearLayout)

/** Retain the page heading and let the inventory summary wrap below it when space runs out. */
internal fun LinearLayout.installInventorySummary(
    style: TaskProductVisualStyle,
    batches: List<BatchBalance>,
    cupSummary: BeanCupEstimate.InventoryCupSummary? = null,
) {
    val words = (0 until childCount).asSequence().map { getChildAt(it) }.filterIsInstance<LinearLayout>()
        .first { it.getChildAt(0) is TextView }
    val title = words.getChildAt(0) as TextView
    val index = indexOfChild(words)
    val params = words.layoutParams
    words.removeView(title)
    removeView(words)
    title.tag = "product/inventory/header-title"
    val total = BeanQuantity.formatGrams(batches.sumOf { it.balanceMg })
    val count = batches.distinctBy { it.batch.bean.id }.size
    val remainingText = context.getString(R.string.beans_balance, total)
    val summaryText = when {
        cupSummary == null || batches.isEmpty() ->
            context.getString(R.string.inventory_visual_summary, count, remainingText)
        cupSummary.isLessThanOneCup ->
            context.getString(R.string.inventory_visual_summary_less_than_one_cup, count, remainingText)
        cupSummary.totalRemainingCups == 1 ->
            context.getString(R.string.inventory_visual_summary_with_one_cup, count, remainingText, 1)
        else ->
            context.getString(R.string.inventory_visual_summary_with_cups, count, remainingText, cupSummary.totalRemainingCups)
    }
    val summary = style.text(summaryText, TaskProductVisualStyle.auxiliary,
        "product/inventory/header-summary", true)
    val gap = style.dp(16)
    val headerWords = object : LinearLayout(context) {
        init {
            tag = "product/inventory/header-words"
            gravity = android.view.Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            addView(title, LayoutParams(-2, -2))
            addView(summary, LayoutParams(-2, -2))
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            title.measure(natural, natural)
            summary.measure(natural, natural)
            val stacked = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
                title.measuredWidth + gap + summary.measuredWidth > MeasureSpec.getSize(widthMeasureSpec)
            orientation = if (stacked) VERTICAL else HORIZONTAL
            (title.layoutParams as LayoutParams).width = if (stacked) -1 else -2
            val direction = layoutDirection
            (summary.layoutParams as LayoutParams).apply {
                width = if (stacked) -1 else -2
                marginStart = if (stacked) 0 else gap
                topMargin = if (stacked) style.dp(4) else 0
                resolveLayoutDirection(direction)
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    addView(headerWords, index, params)
}

/**
 * Replaces the standard header row with an adaptive bar that places action buttons inline
 * whenever the available width fits both the heading/summary and the actions cleanly,
 * wrapping actions onto a second right-aligned row only on narrow screens or large font scales.
 */
internal fun LinearLayout.installInventoryHeader(
    style: TaskProductVisualStyle,
    batches: List<BatchBalance>,
    tools: View?,
    cupSummary: BeanCupEstimate.InventoryCupSummary? = null,
): LinearLayout {
    installInventorySummary(style, batches, cupSummary)
    if (tools == null) return this
    val hostParent = parent as? ViewGroup ?: return this
    val index = hostParent.indexOfChild(this)
    val savedParams = layoutParams
    val bar = BeanInventoryHeaderBar(context, style, tools).apply {
        tag = this@installInventoryHeader.tag
        contentDescription = this@installInventoryHeader.contentDescription
    }
    val existing = (0 until childCount).map(::getChildAt)
    removeAllViews()
    existing.forEach { child -> bar.addView(child) }
    bar.addView(tools)
    hostParent.removeViewAt(index)
    hostParent.addView(bar, index, savedParams)
    return bar
}

private class BeanInventoryHeaderBar(
    context: android.content.Context,
    private val style: TaskProductVisualStyle,
    private val tools: View,
) : LinearLayout(context) {
    private val rects = mutableMapOf<View, android.graphics.Rect>()

    init {
        orientation = HORIZONTAL
        isBaselineAligned = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val hasBoundedWidth = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
        val words = (0 until childCount).map(::getChildAt).firstOrNull { it.tag == "product/inventory/header-words" }
        val chrome = (0 until childCount).map(::getChildAt)
            .filter { it !== words && it !== tools && it.visibility != View.GONE }
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var chromeWidth = 0
        var chromeHeight = 0
        chrome.forEach { child ->
            val lp = child.layoutParams
            val wSpec = if (lp != null && lp.width > 0) MeasureSpec.makeMeasureSpec(lp.width, MeasureSpec.EXACTLY) else natural
            val hSpec = if (lp != null && lp.height > 0) MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY) else natural
            child.measure(wSpec, hSpec)
            chromeWidth += child.measuredWidth
            chromeHeight = maxOf(chromeHeight, child.measuredHeight)
        }

        val toolsVisible = tools.visibility != View.GONE
        val toolsNaturalWidth = if (toolsVisible) {
            tools.measure(natural, natural)
            tools.measuredWidth
        } else 0

        val minWordsWidth = if (words is ViewGroup && words.visibility != View.GONE) {
            var maxLine = 0
            for (i in 0 until words.childCount) {
                val child = words.getChildAt(i)
                if (child.visibility == View.GONE) continue
                child.measure(natural, natural)
                maxLine = maxOf(maxLine, child.measuredWidth)
            }
            maxLine
        } else 0

        val inlineGap = if (toolsVisible) style.dp(12) else 0
        val chromeGap = if (toolsVisible && chrome.isNotEmpty()) style.dp(4) else 0
        val inline = !toolsVisible || (hasBoundedWidth &&
            available >= minWordsWidth + inlineGap + toolsNaturalWidth + chromeGap + chromeWidth)

        rects.clear()
        val startX = paddingLeft
        val startY = paddingTop
        if (inline) {
            val wordsWidth = if (hasBoundedWidth) {
                (available - inlineGap - toolsNaturalWidth - chromeGap - chromeWidth).coerceAtLeast(0)
            } else {
                minWordsWidth
            }
            var rowHeight = chromeHeight
            if (words != null && words.visibility != View.GONE) {
                words.measure(
                    if (hasBoundedWidth) MeasureSpec.makeMeasureSpec(wordsWidth, MeasureSpec.EXACTLY) else natural,
                    natural,
                )
                rowHeight = maxOf(rowHeight, words.measuredHeight)
            }
            if (toolsVisible) rowHeight = maxOf(rowHeight, tools.measuredHeight)

            var x = startX
            if (words != null && words.visibility != View.GONE) {
                val top = startY + (rowHeight - words.measuredHeight) / 2
                rects[words] = android.graphics.Rect(x, top, x + words.measuredWidth, top + words.measuredHeight)
                x += words.measuredWidth
            }
            if (toolsVisible) {
                x += inlineGap
                val top = startY + (rowHeight - tools.measuredHeight) / 2
                rects[tools] = android.graphics.Rect(x, top, x + tools.measuredWidth, top + tools.measuredHeight)
                x += tools.measuredWidth + chromeGap
            }
            chrome.forEach { child ->
                val top = startY + (rowHeight - child.measuredHeight) / 2
                rects[child] = android.graphics.Rect(x, top, x + child.measuredWidth, top + child.measuredHeight)
                x += child.measuredWidth
            }
            val measuredW = if (hasBoundedWidth) MeasureSpec.getSize(widthMeasureSpec) else x + paddingRight
            setMeasuredDimension(measuredW, startY + rowHeight + paddingBottom)
        } else {
            val wordsWidth = if (hasBoundedWidth) (available - chromeWidth).coerceAtLeast(0) else minWordsWidth
            var row1Height = chromeHeight
            if (words != null && words.visibility != View.GONE) {
                words.measure(
                    if (hasBoundedWidth) MeasureSpec.makeMeasureSpec(wordsWidth, MeasureSpec.EXACTLY) else natural,
                    natural,
                )
                row1Height = maxOf(row1Height, words.measuredHeight)
            }
            var x = startX
            if (words != null && words.visibility != View.GONE) {
                val top = startY + (row1Height - words.measuredHeight) / 2
                rects[words] = android.graphics.Rect(x, top, x + words.measuredWidth, top + words.measuredHeight)
                x += words.measuredWidth
            }
            chrome.forEach { child ->
                val top = startY + (row1Height - child.measuredHeight) / 2
                rects[child] = android.graphics.Rect(x, top, x + child.measuredWidth, top + child.measuredHeight)
                x += child.measuredWidth
            }
            val row2Top = startY + row1Height + style.dp(8)
            tools.measure(
                if (hasBoundedWidth) MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST) else natural,
                natural,
            )
            val toolsLeft = startX + (available - tools.measuredWidth).coerceAtLeast(0)
            rects[tools] = android.graphics.Rect(toolsLeft, row2Top, toolsLeft + tools.measuredWidth, row2Top + tools.measuredHeight)
            val measuredW = if (hasBoundedWidth) MeasureSpec.getSize(widthMeasureSpec) else maxOf(x, toolsLeft + tools.measuredWidth) + paddingRight
            setMeasuredDimension(measuredW, row2Top + tools.measuredHeight + paddingBottom)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        rects.forEach { (child, rect) ->
            if (rtl) child.layout(width - rect.right, rect.top, width - rect.left, rect.bottom)
            else child.layout(rect.left, rect.top, rect.right, rect.bottom)
        }
    }
}

internal class BeanActionRows(private val activity: ThemedActivity) : LinearLayout(activity) {
    private var row: LinearLayout? = null
    init { orientation = VERTICAL }
    private fun attachRow(view: LinearLayout) { super.addView(view, -1, LayoutParams(-1, -2)) }
    override fun removeAllViews() { row = null; super.removeAllViews() }
    override fun addView(child: View, index: Int, params: ViewGroup.LayoutParams?) {
        if (child !is Button) { super.addView(child, index, params); return }
        val current = row?.takeIf { it.childCount < 2 } ?: LinearLayout(context).apply {
            orientation = HORIZONTAL
            isBaselineAligned = false
            this@BeanActionRows.attachRow(this)
            row = this
        }
        current.addView(child, LayoutParams(0, -2, 1f).apply {
            topMargin = HoyiUi.dp(activity, 6)
            if (current.childCount > 0) marginStart = HoyiUi.dp(activity, 8)
        })
    }
}

internal fun ThemedActivity.beanActions(body: LinearLayout): LinearLayout =
    (body.tag as? BeanPageRegions)?.actions ?: body

internal fun ThemedActivity.beanWorkspace(body: LinearLayout): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    body.addView(this, LinearLayout.LayoutParams(-1, 0, 1f))
}

internal fun ThemedActivity.beanList(body: LinearLayout): LinearLayout {
    val scroll = ScrollView(this).apply { isFillViewport = true }
    body.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    return LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; scroll.addView(this) }
}

/** Table separators still show, but a heading need not paint over the shared photo panel. */
internal fun View.useParentBeanWallpaper(activity: ThemedActivity) {
    tintPanelForWallpaper((activity.application as MobileApplication).pageBackgrounds,
        android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
}

/** Short sections follow their content height; only explicit multiline editors fill the workspace.
 * Each section stays alive while another section is selected, preserving unsaved text. */
internal class BeanSections(private val activity: ThemedActivity, body: LinearLayout,
    labels: List<String>, selected: Int = 0, elasticPanels: Set<Int> = emptySet(), changed: (Int) -> Unit = {}) {
    val panels: List<LinearLayout>
    val selector: Spinner
    private val frame: FrameLayout
    init {
        val host = activity.beanWorkspace(body)
        selector = Spinner(activity).apply {
            tag = "bean-sections"
            adapter = HoyiUi.spinnerAdapter(activity, labels)
            contentDescription = labels.joinToString(" / ")
            minimumHeight = HoyiUi.dp(activity, 48)
            host.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        frame = FrameLayout(activity)
        host.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        panels = labels.mapIndexed { index, _ ->
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(HoyiUi.dp(activity, 12), 0, HoyiUi.dp(activity, 12), HoyiUi.dp(activity, 8))
                background = HoyiUi.shape(activity, R.color.mobile_surface, 12, R.color.mobile_border)
                tag = if (index in elasticPanels) "bean-elastic-section" else "bean-short-section"
                frame.addView(this, FrameLayout.LayoutParams(-1,
                    if (index in elasticPanels) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT))
                visibility = View.GONE
            }
        }
        selector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                panels.forEachIndexed { index, panel -> panel.visibility = if (index == position) View.VISIBLE else View.GONE }
                changed(position)
            }
        }
        val initial = selected.coerceIn(0, panels.lastIndex)
        panels[initial].visibility = View.VISIBLE
        selector.setSelection(initial)
    }
}

/** Paired native field cells on tablets; compact screens keep a single readable column. */
internal fun ThemedActivity.beanFieldCell(parent: LinearLayout): LinearLayout {
    if (!HoyiUi.wide(this) || parent.tag == "bean-full-field") return parent
    val row = (if (parent.childCount > 0) parent.getChildAt(parent.childCount - 1) as? LinearLayout else null)
        ?.takeIf { it.tag == "bean-field-row" && it.childCount < 2 }
        ?: LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = "bean-field-row"
            parent.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        row.addView(this, LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (row.childCount > 0) marginStart = HoyiUi.dp(this@beanFieldCell, 12)
        })
    }
}

internal fun ThemedActivity.beanDetails(title: String, value: String) {
    val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 16) }
    HoyiUi.label(this, content, value, 16).apply { setTextIsSelectable(true) }
    beanShowDialog(AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(content) })
        .setPositiveButton(android.R.string.ok, null).create())
}

/** Focused fields keep usable space above the IME; low-height tablets also focus multiline editors.
 * Every keystroke also updates the durable page draft used by onSaveInstanceState. */
internal fun ThemedActivity.beanCompactEditor(field: android.widget.EditText, label: String) {
    var ancestor = field.parent
    while (ancestor is View) {
        if (ancestor.tag == "task-inline-form") return
        ancestor = ancestor.parent
    }
    if (HoyiUi.wide(this) && resources.configuration.screenHeightDp > 720) return
    field.showSoftInputOnFocus = false
    // Callers finish configuring multiline input after creating this field.
    // Modal fields must activate on their first tap, not spend that tap taking
    // touch focus. Keyboard/accessibility activation remains available.
    field.post {
        val inline = field.inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0 && !HoyiUi.wide(this)
        field.isFocusableInTouchMode = inline
        field.isFocusable = true
        field.showSoftInputOnFocus = inline
    }
    var dialog: AlertDialog? = null
    fun edit() {
        val multiline = field.inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
        if (multiline && !HoyiUi.wide(this)) {
            field.showSoftInputOnFocus = true
            (getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            return
        }
        if (dialog != null || isFinishing || isDestroyed) return
        val initialSelectionStart = field.selectionStart.coerceIn(0, field.text.length)
        val initialSelectionEnd = field.selectionEnd.coerceIn(0, field.text.length)
        val editor = object : android.widget.EditText(this) {
            // EditText can call this override while its superclass is constructing.
            var trackSelection = false
            override fun onSelectionChanged(start: Int, end: Int) {
                super.onSelectionChanged(start, end)
                if (trackSelection && start >= 0 && end >= 0) field.setSelection(
                    start.coerceAtMost(field.text.length), end.coerceAtMost(field.text.length))
            }
        }.apply {
            inputType = field.inputType
            filters = field.filters
            textSize = 18f
            setText(field.text.toString())
            setSelectAllOnFocus(!multiline)
            minimumHeight = HoyiUi.dp(this@beanCompactEditor, if (multiline) 128 else 52)
            if (multiline) {
                setSingleLine(false)
                minLines = 4
                maxLines = 6
                gravity = android.view.Gravity.TOP
                isVerticalScrollBarEnabled = true
                setSelection(initialSelectionStart, initialSelectionEnd)
            }
            setTextColor(getColor(R.color.mobile_text))
            setPadding(HoyiUi.dp(this@beanCompactEditor, 12), HoyiUi.dp(this@beanCompactEditor, 8), HoyiUi.dp(this@beanCompactEditor, 12), HoyiUi.dp(this@beanCompactEditor, 8))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { field.setText(s) }
                override fun afterTextChanged(s: android.text.Editable?) {
                    field.setSelection(selectionStart.coerceIn(0, field.text.length), selectionEnd.coerceIn(0, field.text.length))
                }
            })
            trackSelection = true
        }
        dialog = AlertDialog.Builder(this).setTitle(label).setView(editor)
            .setPositiveButton(android.R.string.ok, null).create().also { focused ->
                focused.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

                focused.setOnShowListener {
                    editor.requestFocus()
                    focused.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                }
                beanShowDialog(focused) {
                    val start = editor.selectionStart.coerceIn(0, field.text.length)
                    val end = editor.selectionEnd.coerceIn(0, field.text.length)
                    editor.trackSelection = false
                    // Move focus to the actual page root, not an editable descendant.
                    // Closing an editor must not reactivate it through focus recovery.
                    findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)?.requestFocus()
                    field.clearFocus()
                    field.setSelection(start, end)
                    (getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .hideSoftInputFromWindow(window.decorView.windowToken, 0)
                    dialog = null
                }
            }
    }
    field.setOnClickListener { edit() }
    // Only explicit activation opens a modal editor; transient layout/window focus does not.
}

/** A helper-created dialog cannot outlive its Activity or retain the old draft after rotation. */
internal fun ThemedActivity.beanShowDialog(dialog: AlertDialog, dismissed: () -> Unit = {}) {
    val lifecycle = object : android.app.Application.ActivityLifecycleCallbacks {
        override fun onActivityDestroyed(activity: android.app.Activity) { if (activity === this@beanShowDialog) dialog.dismiss() }
        override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
        override fun onActivityStarted(activity: android.app.Activity) = Unit
        override fun onActivityResumed(activity: android.app.Activity) = Unit
        override fun onActivityPaused(activity: android.app.Activity) = Unit
        override fun onActivityStopped(activity: android.app.Activity) = Unit
        override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
    }
    application.registerActivityLifecycleCallbacks(lifecycle)
    dialog.setOnDismissListener { application.unregisterActivityLifecycleCallbacks(lifecycle); dismissed() }
    if (this is MainActivity) trackDialog(dialog)
    AppDialog.show(dialog)
}

/** Selected names are bounded; opening the native dropdown exposes each complete label. */
internal fun ThemedActivity.beanChoiceAdapter(labels: List<String>, selectedLabels: List<String> = labels,
    selectedMaxLines: Int = 2): android.widget.ArrayAdapter<String> =
    object : android.widget.ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, labels) {
        init { require(selectedLabels.size == labels.size); require(selectedMaxLines > 0) }
        private fun readable(view: View, selected: Boolean): View = view.apply {
            if (this is android.widget.TextView) {
                setSingleLine(false)
                maxLines = if (selected) selectedMaxLines else Int.MAX_VALUE
                ellipsize = if (selected && selectedMaxLines != Int.MAX_VALUE) android.text.TextUtils.TruncateAt.END else null
                minHeight = HoyiUi.dp(this@beanChoiceAdapter, 48)
                val studioStyle = if (this@beanChoiceAdapter.isStudioStyle()) TaskProductVisualStyle(this@beanChoiceAdapter) else null
                setTextColor(studioStyle?.ink ?: getColor(R.color.mobile_text))
                setBackgroundColor(studioStyle?.surface ?: getColor(R.color.mobile_surface))
                contentDescription = text
                if (selected) tag = "full-text-details"
                layoutParams = layoutParams?.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            }
        }
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = readable(super.getView(position, convertView, parent), true).apply {
            if (this is android.widget.TextView) {
                text = selectedLabels[position]
                contentDescription = labels[position]
            }
        }
        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View = readable(super.getDropDownView(position, convertView, parent), false)
    }

internal fun ThemedActivity.beanCompactSummary(parent: LinearLayout, value: String): android.widget.TextView {
    val summary = HoyiUi.label(this, parent, value, 18, true).apply {
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        contentDescription = value
        tag = "full-text-details"
    }
    HoyiUi.button(this, parent, getString(R.string.ui_full_details)) { beanDetails(getString(R.string.ui_full_details), value) }
    return summary
}

/**
 * Shared modal editor for updating a bean's flavor description from inventory or batch detail screens.
 */
internal fun ThemedActivity.showBeanFlavorEditorDialog(
    beanId: String,
    beanName: String,
    initialDraft: String? = null,
    onEditorCreated: ((android.widget.EditText) -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    validateBeforeSave: (() -> Boolean)? = null,
    validationErrorRes: Int = R.string.beans_flavor_save_failed,
    onSaved: () -> Unit,
): AlertDialog {
    val app = application as MobileApplication
    val formStyle = TaskProductFormStyle(this)
    val visual = formStyle.visual
    val existing = app.beanFlavorFor(beanId).orEmpty()
    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(visual.dp(20), visual.dp(12), visual.dp(20), visual.dp(8))
    }
    visual.add(container, visual.text(beanName, TaskProductVisualStyle.auxiliary, secondary = true))
    val editor = android.widget.EditText(this).apply {
        tag = "product/bean/flavor-editor-input"
        hint = getString(R.string.beans_flavor_hint)
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        setSingleLine(false)
        minLines = 3
        maxLines = 5
        gravity = android.view.Gravity.TOP
        filters = arrayOf(android.text.InputFilter.LengthFilter(BeanMetadataStore.MAX_FLAVOR_CHARS))
        formStyle.input(this, "bean-flavor", "notes")
        setText(initialDraft ?: existing)
        setSelection(text.length)
    }
    container.addView(editor, LinearLayout.LayoutParams(-1, -2).apply { topMargin = visual.dp(10) })
    val errorView = formStyle.error(HoyiUi.label(this, container, "", 14).apply {
        setTextColor(getColor(R.color.mobile_danger))
        visibility = View.GONE
    })
    onEditorCreated?.invoke(editor)

    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.beans_flavor_edit)
        .setView(ScrollView(this).apply { addView(container) })
        .setNegativeButton(R.string.beans_cancel, null)
        .setPositiveButton(R.string.beans_flavor_save, null)
        .create()
    dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.setOnShowListener {
        editor.requestFocus()
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        saveButton.setOnClickListener {
            errorView.visibility = View.GONE
            errorView.text = ""
            val normalized = runCatching { BeanMetadataStore.normalizeFlavor(editor.text.toString()) }.getOrElse {
                errorView.setText(R.string.beans_flavor_too_long)
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            if (validateBeforeSave != null && !validateBeforeSave()) {
                errorView.setText(validationErrorRes)
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            saveButton.isEnabled = false
            val saved = runCatching {
                app.beanMetadataResult.getOrThrow().setFlavor(beanId, normalized, updatedAtMs = System.currentTimeMillis())
            }
            if (saved.isSuccess) {
                dialog.dismiss()
                onSaved()
            } else {
                errorView.setText(R.string.beans_flavor_save_failed)
                errorView.visibility = View.VISIBLE
                saveButton.isEnabled = true
            }
        }
    }
    beanShowDialog(dialog) { onDismiss?.invoke() }
    return dialog
}

internal fun beanRestingDaysText(context: android.content.Context, roastedOn: java.time.LocalDate?): String? {
    val roasted = roastedOn ?: return null
    val days = java.time.temporal.ChronoUnit.DAYS.between(roasted, java.time.LocalDate.now())
    if (days < 0) return null
    return if (days == 0L) context.getString(R.string.beans_resting_today)
    else context.getString(R.string.beans_resting_days, days.toInt())
}

internal fun ThemedActivity.showBeanRenameDialog(
    beanId: String,
    currentName: String,
    onSaved: () -> Unit,
): AlertDialog {
    val app = application as MobileApplication
    val formStyle = TaskProductFormStyle(this)
    val visual = formStyle.visual
    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(visual.dp(20), visual.dp(12), visual.dp(20), visual.dp(8))
    }
    val editor = android.widget.EditText(this).apply {
        tag = "product/bean/rename-input"
        hint = getString(R.string.beans_rename_hint)
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        setSingleLine(true)
        filters = arrayOf(android.text.InputFilter.LengthFilter(BeanMetadataStore.MAX_DISPLAY_NAME_CHARS))
        formStyle.input(this, "bean-rename", "name")
        setText(currentName)
        setSelection(text.length)
    }
    container.addView(editor, LinearLayout.LayoutParams(-1, -2))
    val errorView = formStyle.error(HoyiUi.label(this, container, "", 14).apply {
        setTextColor(getColor(R.color.mobile_danger))
        visibility = View.GONE
    })
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.beans_rename)
        .setView(ScrollView(this).apply { addView(container) })
        .setNegativeButton(R.string.beans_cancel, null)
        .setPositiveButton(R.string.beans_rename_save, null)
        .create()
    dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.setOnShowListener {
        editor.requestFocus()
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        saveButton.setOnClickListener {
            errorView.visibility = View.GONE
            errorView.text = ""
            val normalized = runCatching { BeanMetadataStore.normalizeDisplayName(editor.text.toString()) }
                .getOrNull()?.takeIf { it.isNotEmpty() }
            if (normalized == null) {
                errorView.setText(R.string.beans_rename_invalid)
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            saveButton.isEnabled = false
            val saved = runCatching {
                app.beanMetadataResult.getOrThrow().setDisplayName(beanId, normalized, updatedAtMs = System.currentTimeMillis())
            }
            if (saved.isSuccess) {
                dialog.dismiss()
                onSaved()
            } else {
                errorView.setText(R.string.beans_rename_save_failed)
                errorView.visibility = View.VISIBLE
                saveButton.isEnabled = true
            }
        }
    }
    beanShowDialog(dialog)
    return dialog
}

internal fun ThemedActivity.showBeanOpenedDatePicker(
    batchId: String,
    currentOpenedOn: java.time.LocalDate?,
    onSaved: () -> Unit,
) {
    val app = application as MobileApplication
    fun saveDate(date: java.time.LocalDate?) {
        val saved = runCatching { app.beanMetadataResult.getOrThrow().setOpenedOn(batchId, date) }
        if (saved.isSuccess) onSaved()
        else android.widget.Toast.makeText(this, R.string.beans_opened_save_failed, android.widget.Toast.LENGTH_SHORT).show()
    }
    fun openCalendar() {
        val base = currentOpenedOn ?: java.time.LocalDate.now()
        android.app.DatePickerDialog(this, { _, y, m, d ->
            saveDate(java.time.LocalDate.of(y, m + 1, d))
        }, base.year, base.monthValue - 1, base.dayOfMonth).show()
    }
    val options = mutableListOf(
        getString(R.string.beans_opened_today),
        getString(R.string.beans_opened_pick_date),
    )
    if (currentOpenedOn != null) options += getString(R.string.beans_opened_clear)
    val dialog = AppDialog.choices(this, getString(R.string.beans_opened_edit), options) { index ->
        when (index) {
            0 -> saveDate(java.time.LocalDate.now())
            1 -> openCalendar()
            2 -> saveDate(null)
        }
    }
    if (this is MainActivity) trackDialog(dialog)
}

internal fun ThemedActivity.showBeanCurvePickerDialog(
    currentCurveId: String?,
    allowClear: Boolean = true,
    onSelected: (String?) -> Unit,
): android.app.AlertDialog {
    val app = application as MobileApplication
    val startable = app.curves.items.filter { app.curves.canStart(it) }
    val items = app.curveUsageResult.getOrNull()?.let { ledger ->
        CurveOrdering.sort(startable, CurveSortMode.RECENT, ledger)
    } ?: startable
    val labels = mutableListOf<String>()
    val ids = mutableListOf<String?>()
    if (allowClear) {
        labels += getString(R.string.beans_default_curve_clear)
        ids += null
    }
    items.forEach { item ->
        val summary = CurveListRowSummary.format(this, item, null).subtitle
        val mark = if (item.id == currentCurveId) "✓ " else ""
        labels += if (summary.isNotBlank()) "$mark${item.name}\n$summary" else "$mark${item.name}"
        ids += item.id
    }
    val dialog = AppDialog.choices(this, getString(R.string.beans_default_curve_picker_title), labels) { index ->
        onSelected(ids[index])
    }
    if (this is MainActivity) trackDialog(dialog)
    return dialog
}

internal object BeanEventTimeFormat {
    fun formatTableCell(
        epochMs: Long?,
        nowEpochMs: Long = System.currentTimeMillis(),
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): String {
        if (epochMs == null) return "—"
        val eventCal = java.util.Calendar.getInstance(timeZone).apply { timeInMillis = epochMs }
        val nowCal = java.util.Calendar.getInstance(timeZone).apply { timeInMillis = nowEpochMs }
        val pattern = if (eventCal.get(java.util.Calendar.YEAR) == nowCal.get(java.util.Calendar.YEAR)) {
            "MM-dd HH:mm"
        } else {
            "yyyy-MM-dd HH:mm"
        }
        return java.text.SimpleDateFormat(pattern, java.util.Locale.ROOT).apply {
            this.timeZone = timeZone
        }.format(java.util.Date(epochMs))
    }

    fun formatList(
        epochMs: Long?,
        unknownLabel: String,
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): String {
        if (epochMs == null) return unknownLabel
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT).apply {
            this.timeZone = timeZone
        }.format(java.util.Date(epochMs))
    }

    fun formatDetail(
        epochMs: Long?,
        unknownLabel: String,
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): String {
        if (epochMs == null) return unknownLabel
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).apply {
            this.timeZone = timeZone
        }.format(java.util.Date(epochMs))
    }

    fun rowLabel(
        context: android.content.Context,
        epochMs: Long?,
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): String = context.getString(
        R.string.beans_event_time,
        formatList(epochMs, context.getString(R.string.beans_event_time_unknown), timeZone),
    )

    fun detailLabel(
        context: android.content.Context,
        epochMs: Long?,
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): String = context.getString(
        R.string.beans_event_time,
        formatDetail(epochMs, context.getString(R.string.beans_event_time_unknown), timeZone),
    )

    fun deductedLabel(
        context: android.content.Context,
        epochMs: Long?,
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): String? = epochMs?.let {
        context.getString(
            R.string.beans_event_deducted_time,
            formatTableCell(it, timeZone = timeZone),
        )
    }
}
