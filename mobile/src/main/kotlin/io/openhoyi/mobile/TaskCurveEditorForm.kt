package io.openhoyi.mobile

import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONObject

/** Stable field parents, a single scroll surface and responsive, simultaneously visible stage cards. */
internal class TaskCurveEditorForm(private val activity: ThemedActivity, body: LinearLayout,
    private val style: TaskProductFormStyle) {
    private fun dp(value: Int) = style.dp(value)
    private fun cell() = style.visual.column("bean-full-field")
    private fun panel() = cell().apply {
        val studio = style.visual.studio
        background = style.visual.shape(style.visual.surface, true, if (studio) 16 else 12)
        setPadding(dp(16), dp(if (studio) 12 else 8), dp(16), dp(if (studio) 12 else 8))
    }
    private inner class MetadataCell : LinearLayout(activity) {
        init { tag = "bean-full-field"; orientation = HORIZONTAL; isBaselineAligned = false; gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 0)
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (tag == "curve-editor-title-host") {
                orientation = HORIZONTAL
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            val vertical = MeasureSpec.getSize(widthMeasureSpec) < dp((210 * resources.configuration.fontScale).toInt())
            orientation = if (vertical) VERTICAL else HORIZONTAL
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                (child.layoutParams as LayoutParams).apply {
                    width = if (vertical) -1 else if (i == 0) -2 else 0
                    weight = if (!vertical && i > 0) 1f else 0f
                    marginStart = if (!vertical && i > 0) dp(10) else 0
                    resolveLayoutDirection(this@MetadataCell.layoutDirection)
                }
                if (i == 0) child.setPadding(0, 0, 0, if (vertical) dp(6) else 0)
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    val metadata: List<LinearLayout> = List(3) { MetadataCell() }
    val headerCategoryHost = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
    }
    val globalModeHost = cell()
    val globalLogicHost = cell()
    val stageRows = List(4) { panel() }
    private val stageDots = mutableListOf<View>()
    private val stageTitles = List(4) { index -> style.visual.text(activity.getString(R.string.profiles_stage, index + 1), TaskProductVisualStyle.body).apply {
        typeface = TaskTypography.face(activity, 500)
    } }
    val stageHeader = style.visual.row()
    val stageModes = List(4) { style.visual.text("", TaskProductVisualStyle.body).apply {
        gravity = android.view.Gravity.CENTER; minimumHeight = dp(32); minHeight = dp(32)
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        if (android.os.Build.VERSION.SDK_INT >= 28) setLineHeight(AppTextUnits.pixels(resources, 17f).toInt())
        setPadding(dp(8), dp(2), dp(8), dp(2))
        tag = "curve-stage-mode-$it"
    } }
    val firstModeHost = cell()
    val waterLimit = cell()
    val actions = cell().apply {
        tag = "product/form/curve-editor/fixed-actions"
        setPadding(0, dp(8), 0, 0)
        setBackgroundColor(style.visual.page)
        tintPanelForWallpaper((activity.application as MobileApplication).pageBackgrounds,
            android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
    }
    val configurationFields = cell()
    val supportingBody = panel()
    val wideLandscape = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
        activity.resources.configuration.screenWidthDp >= 720
    private val settingsBody = panel()
    private val column = cell()
    private val contentScroll = ScrollView(activity).apply {
        tag = "product/form/curve-editor/content-scroll"; isFillViewport = true; addView(column)
    }
    // Historical restore keys map to the same single content surface; the final key is authoritative.
    private val stages = contentScroll
    private val metadataScroll = contentScroll
    private val host = LinearLayout(activity).apply {
        orientation = if (wideLandscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        tag = "task-inline-form"
        if (wideLandscape) {
            val previewWrap = ScrollView(activity).apply {
                isFillViewport = false
                addView(supportingBody, android.widget.FrameLayout.LayoutParams(-1, -2))
            }
            addView(previewWrap, LinearLayout.LayoutParams(dp(336), -1).apply { marginEnd = dp(12) })
            addView(contentScroll, LinearLayout.LayoutParams(0, -1, 1f))
        } else {
            addView(supportingBody, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            addView(contentScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
    }
    var productLayoutEvidence = JSONObject()
        private set
    private val add = style.visual.action(LinearLayout(activity), "+\n" + activity.getString(R.string.curve_editor_add_stage),
        "curve-stage-add", top = 0) {}.apply {
        (parent as ViewGroup).removeView(this)
        textSize = 18f; gravity = android.view.Gravity.CENTER
        minimumHeight = dp(132)
        if (style.visual.studio) setTextColor(style.visual.muted)
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(style.visual.surface); cornerRadius = dp(if (style.visual.studio) 16 else 14).toFloat()
            setStroke(dp(1), if (style.visual.studio) style.visual.border else style.visual.accent, dp(5).toFloat(), dp(4).toFloat())
        }
    }
    private val removes = mutableListOf<android.widget.Button>()
    private var activeCount = 2
    private var highlightedStage = -1
    private var changeCount: (Int) -> Unit = {}
    private var removeStage: (Int) -> Unit = { index ->
        if (activeCount > 1 && index == activeCount - 1) changeCount(activeCount - 1)
    }
    /** A measured grid: wraps cards rather than shrinking type or making stages a carousel. */
    private inner class CardGrid(private val minimumDp: Int, private val maxColumns: Int, private val measuredMinimum: (() -> Int)? = null) : ViewGroup(activity) {
        private var columns = 1
        private var rowHeights = emptyList<Int>()
        override fun generateDefaultLayoutParams() = LayoutParams(-1, -2)
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val gap = dp(12)
            val min = maxOf(dp((minimumDp * activity.resources.configuration.fontScale.coerceAtLeast(1f)).toInt()), measuredMinimum?.invoke() ?: 0)
            val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
            columns = ((width - paddingLeft - paddingRight + gap) / (min + gap)).coerceIn(1, maxColumns).coerceAtMost(visible.size.coerceAtLeast(1))
            val cellWidth = ((width - paddingLeft - paddingRight - gap * (columns - 1)) / columns).coerceAtLeast(0)
            visible.forEach { it.measure(MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)) }
            rowHeights = visible.chunked(columns).map { row -> row.maxOf { it.measuredHeight } }
            visible.forEachIndexed { index, child -> child.measure(MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(rowHeights[index / columns], MeasureSpec.EXACTLY)) }
            setMeasuredDimension(width, paddingTop + paddingBottom + rowHeights.sum() + gap * (rowHeights.size - 1).coerceAtLeast(0))
        }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val gap = dp(12); var top = paddingTop
            (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }.chunked(columns).forEachIndexed { rowIndex, row ->
                row.forEachIndexed { index, child ->
                    val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - (index + 1) * child.measuredWidth - index * gap else paddingLeft + index * (child.measuredWidth + gap)
                    child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
                }
                top += rowHeights[rowIndex] + gap
            }
        }
    }
    init {
        body.addView(host, LinearLayout.LayoutParams(-1, 0, 1f))
        // A sibling of the scrolling form: always above navigation bars and the IME insets.
        body.addView(actions, LinearLayout.LayoutParams(-1, -2))
        column.setPadding(0, 0, 0, dp(12))
        // The curve name is the title itself; retain the back/tools/details controls.
        val header = (body.tag as BeanPageRegions).header
        header.protectPhotoSection(style.visual)
        val words = (0 until header.childCount).map(header::getChildAt)
            .first { it is LinearLayout }
        val titleIndex = header.indexOfChild(words)
        header.removeView(words)
        metadata[0].apply {
            tag = "curve-editor-title-host"
            background = null
            setPadding(0, 0, 0, 0)
        }
        header.addView(metadata[0], titleIndex, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(headerCategoryHost, titleIndex + 1, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        header.contentDescription = null
        val toolbarCard = panel().apply {
            tag = "curve-editor-light-toolbar"
            keepOwnBackdropTreatment()
        }
        val toolbarFields = CardGrid(160, 2)
        listOf(metadata[1], metadata[2]).forEach(toolbarFields::addView)
        toolbarCard.addView(toolbarFields, LinearLayout.LayoutParams(-1, -2))
        val globalModeGrid = CardGrid(160, 2).apply {
            addView(globalModeHost)
            addView(globalLogicHost)
        }
        toolbarCard.addView(globalModeGrid, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        column.addView(toolbarCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2); bottomMargin = dp(10) })
        column.addView(stageHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val grid = CardGrid(240, 2) {
            dp(32 + 6 + 11 + 48) + maxOf(dp(96), (0 until firstModeHost.childCount).mapNotNull { firstModeHost.getChildAt(it) as? CurveEditorSegments }.maxOfOrNull { it.requiredWidth() } ?: 0) + stageTitles.maxOf { kotlin.math.ceil(android.text.Layout.getDesiredWidth(it.text, it.paint).toDouble()).toInt() }
        }.apply { tag = "curve-stage-cards" }
        stageRows.forEachIndexed { index, card ->
            card.tag = "curve-editor-stage-$index"
            card.keepOwnBackdropTreatment()
            val heading = object : ViewGroup(activity) {
                private var inline = true
                override fun generateDefaultLayoutParams() = LayoutParams(-2, -2)
                override fun onMeasure(w: Int, h: Int) {
                    val width = MeasureSpec.getSize(w)
                    val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    getChildAt(0).measure(MeasureSpec.makeMeasureSpec(dp(6), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(6), MeasureSpec.EXACTLY))
                    getChildAt(1).measure(free, free)
                    getChildAt(3).measure(MeasureSpec.makeMeasureSpec(dp(44), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(44), MeasureSpec.EXACTLY))
                    val modeBudget = width - dp(6 + 11 + 44) - getChildAt(1).measuredWidth
                    val needed = if (index == 0) maxOf(dp(96), (0 until firstModeHost.childCount).mapNotNull { firstModeHost.getChildAt(it) as? CurveEditorSegments }.maxOfOrNull { it.requiredWidth() } ?: 0) else dp(76)
                    inline = modeBudget >= needed
                    getChildAt(2).measure(MeasureSpec.makeMeasureSpec(if (inline) modeBudget else width, MeasureSpec.EXACTLY), free)
                    val rowHeight = maxOf(dp(44), getChildAt(1).measuredHeight)
                    setMeasuredDimension(width, if (inline) maxOf(rowHeight, getChildAt(2).measuredHeight) else rowHeight + getChildAt(2).measuredHeight)
                }
                override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                    val rowHeight = if (inline) height else maxOf(dp(44), getChildAt(1).measuredHeight)
                    fun place(child: View, start: Int, top: Int) {
                        val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - start - child.measuredWidth else start
                        child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
                    }
                    place(getChildAt(0), 0, (rowHeight - dp(6)) / 2)
                    place(getChildAt(1), dp(11), (rowHeight - getChildAt(1).measuredHeight) / 2)
                    place(getChildAt(3), width - dp(44), (rowHeight - dp(44)) / 2)
                    place(getChildAt(2), if (inline) dp(17) + getChildAt(1).measuredWidth else 0,
                        if (inline) (rowHeight - getChildAt(2).measuredHeight) / 2 else rowHeight)
                }
            }.apply { tag = "curve-stage-heading-$index" }
            val dot = View(activity).apply { background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(CurveEditorColors(activity).pressureInk)
            } }
            stageDots += dot
            heading.addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)))
            heading.addView(stageTitles[index])
            if (index == 0) {
                firstModeHost.addView(stageModes[0], LinearLayout.LayoutParams(-1, -2))
                heading.addView(firstModeHost)
            } else {
                heading.addView(stageModes[index])
            }
            val remove = style.visual.action(LinearLayout(activity), "×", "curve-stage-remove-$index", top = 0) {
                if (activeCount > 1 && index < activeCount) removeStage(index)
            }.apply {
                (parent as ViewGroup).removeView(this)
                heading.addView(this)
                contentDescription = activity.getString(R.string.curve_editor_remove_stage, index + 1)
                minWidth = dp(44); minimumWidth = dp(44); setPadding(0, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }
            removes += remove
            card.addView(heading, LinearLayout.LayoutParams(-1, -2))
            grid.addView(card)
        }
        add.setOnClickListener { if (activeCount < 4) changeCount(activeCount + 1) }
        grid.addView(add)
        column.addView(grid, LinearLayout.LayoutParams(-1, -2))
        style.visual.add(settingsBody, style.visual.text(activity.getString(R.string.curve_editor_more_settings), TaskProductVisualStyle.section))
        val settingsGrid = CardGrid(190, 2)
        settingsGrid.addView(waterLimit); settingsGrid.addView(configurationFields)
        settingsBody.addView(settingsGrid, LinearLayout.LayoutParams(-1, -2))
        settingsBody.keepOwnBackdropTreatment()
        column.addView(settingsBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }
    fun setStageType(index: Int, flow: Boolean) {
        val colors = CurveEditorColors(activity)
        stageDots[index].background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(colors.ink(flow))
        }
        stageModes[index].setTextColor(colors.ink(flow))
        stageModes[index].background = style.visual.shape(colors.tint(flow), false, if (style.visual.studio) 999 else 6)
        if (style.visual.studio) stageModes[index].setPadding(dp(10), dp(2), dp(10), dp(2))
    }
    fun onStageCountChanged(action: (Int) -> Unit) { changeCount = action }
    fun onStageRemoved(action: (Int) -> Unit) { removeStage = action }
    fun highlightStage(index: Int) {
        if (highlightedStage == index) return
        highlightedStage = index
        val studio = style.visual.studio
        val radius = dp(if (studio) 16 else 12).toFloat()
        stageRows.forEachIndexed { i, card ->
            card.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(style.visual.surface)
                cornerRadius = radius
                setStroke(
                    dp(if (i == index) 2 else 1).coerceAtLeast(1),
                    if (i == index) style.visual.accent else style.visual.border,
                )
            }
        }
    }
    fun scrollToStage(index: Int) {
        val target = stageRows.getOrNull(index) ?: return
        if (target.visibility != View.VISIBLE) return
        contentScroll.post {
            val top = target.top + (target.parent as? View)?.top.let { it ?: 0 }
            contentScroll.smoothScrollTo(0, (top - dp(8)).coerceAtLeast(0))
        }
    }
    fun setStageCount(count: Int) {
        activeCount = count
        stageRows.forEachIndexed { index, row -> row.visibility = if (index < count) View.VISIBLE else View.GONE }
        removes.forEachIndexed { index, button -> button.visibility = if (index < count && count > 1) View.VISIBLE else View.INVISIBLE }
        add.visibility = if (count < 4) View.VISIBLE else View.GONE
    }
    val productRestoreEvidence = JSONObject()
    fun save(state: Bundle, fields: Map<String, EditText>) {
        if (android.os.Build.VERSION.SDK_INT >= 30) host.rootWindowInsets?.let { insets ->
            state.putBoolean("editor-ime-visible", insets.isVisible(android.view.WindowInsets.Type.ime()))
        }
        state.putInt("form-scroll", stages.scrollY); state.putInt("metadata-scroll", metadataScroll.scrollY); state.putInt("editor-content-scroll", contentScroll.scrollY)
        fields.entries.firstOrNull { it.value.hasFocus() }?.let { (key, field) ->
            state.putString("form-focus", key); state.putInt("form-start", field.selectionStart); state.putInt("form-end", field.selectionEnd)
        }
    }
    fun restore(state: Bundle?, fields: Map<String, EditText>) {
        if (state == null) return
        val field = fields[state.getString("form-focus")]
        val savedIme = if (state.containsKey("editor-ime-visible")) state.getBoolean("editor-ime-visible") else null
        productRestoreEvidence.put("savedImeVisible", savedIme ?: JSONObject.NULL)
            .put("focusedFieldKey", state.getString("form-focus") ?: JSONObject.NULL).put("requestedIme", false)
            .put("status", "WAITING_FOR_NATIVE_WINDOW")
        var boundObserver: android.view.ViewTreeObserver? = null
        var pending = true
        var focusRestored = false
        var restorationStarted = false
        var hadWindowFocus = false
        val inputMethod = activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        var showRequested = false
        var resultCode: Int? = null
        var preDrawSequence = 0L
        var resultPreDrawSequence = -1L
        val sessionEvents = org.json.JSONArray()
        productRestoreEvidence.put("imeSessionEvents", sessionEvents)
        fun identity(value: Any?) = value?.let(System::identityHashCode) ?: JSONObject.NULL
        fun causalIdentity(): JSONObject {
            val token = field?.windowToken
            return JSONObject().put("elapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
                .put("pid", Process.myPid()).put("tid", Process.myTid())
                .put("activityIdentity", identity(activity)).put("fieldIdentity", identity(field))
                .put("decorIdentity", identity(activity.window.decorView)).put("fieldId", field?.id ?: JSONObject.NULL)
                .put("windowTokenIdentity", identity(token)).put("windowTokenText", token?.toString() ?: JSONObject.NULL)
        }
        fun sessionEvent(phase: String, active: Boolean? = null, result: Int? = null) {
            sessionEvents.put(causalIdentity().put("phase", phase).put("preDrawSequence", preDrawSequence)
                .put("callerSite", "TaskCurveEditorForm.restore")
                .put("resultCode", result ?: JSONObject.NULL)
                .put("fieldHasFocus", field?.hasFocus() ?: false).put("windowHasFocus", activity.hasWindowFocus())
                .put("fieldAttached", field?.isAttachedToWindow ?: false)
                .put("fieldWindowTokenIdentity", field?.windowToken?.let { System.identityHashCode(it) } ?: JSONObject.NULL)
                .put("inputMethodActive", active ?: JSONObject.NULL)
                .put("imeVisible", if (android.os.Build.VERSION.SDK_INT >= 30) host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) ?: JSONObject.NULL else JSONObject.NULL)
                .put("hostHeightPx", host.height).put("hostLayoutRequested", host.isLayoutRequested))
        }
        val activeImeAnimations = mutableSetOf<android.view.WindowInsetsAnimation>()
        val animationEvents = org.json.JSONArray()
        productRestoreEvidence.put("imeAnimationEvents", animationEvents)
        lateinit var drawListener: android.view.ViewTreeObserver.OnPreDrawListener
        lateinit var focusListener: android.view.ViewTreeObserver.OnGlobalFocusChangeListener
        lateinit var windowListener: android.view.ViewTreeObserver.OnWindowFocusChangeListener
        lateinit var attachListener: View.OnAttachStateChangeListener
        lateinit var lifecycle: android.app.Application.ActivityLifecycleCallbacks
        fun removeTree(tree: android.view.ViewTreeObserver?) {
            tree?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(drawListener); it.removeOnGlobalFocusChangeListener(focusListener)
                it.removeOnWindowFocusChangeListener(windowListener)
            }
        }
        fun unbindTree() {
            removeTree(boundObserver)
            if (host.viewTreeObserver !== boundObserver) removeTree(host.viewTreeObserver)
            boundObserver = null
        }
        fun bindTree() {
            val current = host.viewTreeObserver
            if (boundObserver === current) return
            unbindTree()
            if (current.isAlive) {
                current.addOnPreDrawListener(drawListener); current.addOnGlobalFocusChangeListener(focusListener)
                current.addOnWindowFocusChangeListener(windowListener)
                boundObserver = current
            }
        }
        fun finish(status: String) {
            if (!pending) return
            sessionEvent(status)
            pending = false
            productRestoreEvidence.put("status", status).put("activeImeAnimationsAtFinish", activeImeAnimations.size)
            if (android.os.Build.VERSION.SDK_INT >= 30) host.setWindowInsetsAnimationCallback(null)
            activeImeAnimations.clear()
            unbindTree()
            host.removeOnAttachStateChangeListener(attachListener)
            activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
        }
        focusListener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, next ->
            if (focusRestored && field != null && next !== field) finish("CANCELLED_FOCUS_CHANGED")
        }
        windowListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            sessionEvent(if (focused) "window_focus_gained" else "window_focus_lost")
            if (focused) { hadWindowFocus = true; host.invalidate() }
            else if (hadWindowFocus && restorationStarted) finish("CANCELLED_WINDOW_FOCUS_LOST")
        }
        attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (pending) { bindTree(); view.invalidate() }
            }
            override fun onViewDetachedFromWindow(view: View) {
                // TaskPageFrame reparents content while choosing its initial rail/bottom layout.
                // No restored input session exists before the first stable draw. Await its real attach
                // instead of losing the saved focus; genuine later detach still cancels restoration.
                if (pending && !restorationStarted && !showRequested &&
                    !activity.isFinishing && !activity.isDestroyed) {
                    sessionEvent("waiting_initial_reattach")
                    productRestoreEvidence.put("status", "WAITING_FOR_INITIAL_REATTACH")
                    unbindTree()
                } else finish("CANCELLED_DETACHED")
            }
        }
        lifecycle = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(owner: android.app.Activity, state: Bundle?) = Unit
            override fun onActivityStarted(owner: android.app.Activity) = Unit
            override fun onActivityResumed(owner: android.app.Activity) = Unit
            override fun onActivityPaused(owner: android.app.Activity) = Unit
            override fun onActivityStopped(owner: android.app.Activity) { if (owner === activity) finish("CANCELLED_STOPPED") }
            override fun onActivitySaveInstanceState(owner: android.app.Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(owner: android.app.Activity) { if (owner === activity) finish("CANCELLED_DESTROYED") }
        }
        drawListener = android.view.ViewTreeObserver.OnPreDrawListener {
            preDrawSequence++
            if (pending && host.isAttachedToWindow && activity.hasWindowFocus() && host.isLaidOut &&
                !host.isLayoutRequested && listOf(stages, metadataScroll, contentScroll).none { it.isLayoutRequested }) {
                restorationStarted = true
                hadWindowFocus = true
                if (!focusRestored) {
                    if (field != null && field.isEnabled && field.isShown) {
                        focusRestored = true
                        if (!field.requestFocus()) finish("CANCELLED_FOCUS_REJECTED")
                        else {
                            field.setSelection(state.getInt("form-start").coerceIn(0, field.length()), state.getInt("form-end").coerceIn(0, field.length()))
                        }
                    } else if (savedIme == true) finish("CANCELLED_SAVED_FOCUS_UNAVAILABLE")
                    else focusRestored = true
                }
                if (pending && savedIme == true && field != null && focusRestored && !showRequested) {
                    val active = inputMethod.isActive(field)
                    productRestoreEvidence.put("inputMethodActiveBeforeRequest", active)
                    if (active && field.hasFocus() && field.hasWindowFocus() && field.windowToken != null) {
                        showRequested = true
                        productRestoreEvidence.put("requestedIme", true).put("requestCount", 1)
                            .put("requestMethod", "InputMethodManager.showSoftInput(field,0,ResultReceiver)")
                        sessionEvent("show_request", true)
                        val receiver = object : android.os.ResultReceiver(android.os.Handler(android.os.Looper.getMainLooper())) {
                            override fun onReceiveResult(code: Int, data: android.os.Bundle?) {
                                sessionEvent("show_result_observed", result = code)
                                if (!pending) return
                                resultCode = code; resultPreDrawSequence = preDrawSequence
                                productRestoreEvidence.put("imeResultCode", code).put("imeResultAtPreDrawSequence", resultPreDrawSequence)
                                sessionEvent("show_result", result = code)
                                if (code != android.view.inputmethod.InputMethodManager.RESULT_SHOWN &&
                                    code != android.view.inputmethod.InputMethodManager.RESULT_UNCHANGED_SHOWN) finish("IME_SHOW_RESULT_NOT_SHOWN")
                                else host.invalidate()
                            }
                        }
                        val accepted = inputMethod.showSoftInput(field, 0, receiver)
                        sessionEvent("show_returned")
                        productRestoreEvidence.put("showSoftInputReturned", accepted)
                        if (!accepted) finish("IME_SHOW_REQUEST_REJECTED")
                    }
                }
                val observedIme = if (android.os.Build.VERSION.SDK_INT >= 30)
                    host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) else null
                productRestoreEvidence.put("observedImeVisible", observedIme ?: JSONObject.NULL)
                    .put("activeImeAnimationCount", activeImeAnimations.size)
                // An inherited visible inset is not confirmation for this new editor.
                // Wait for its active native input connection, one processed show request,
                // then a later real draw after any observed animation and pending layout.
                if (pending && activeImeAnimations.isEmpty() && (savedIme != true || (resultCode in setOf(android.view.inputmethod.InputMethodManager.RESULT_SHOWN,
                        android.view.inputmethod.InputMethodManager.RESULT_UNCHANGED_SHOWN) && preDrawSequence > resultPreDrawSequence &&
                        observedIme == true && field != null && inputMethod.isActive(field))) && !host.isLayoutRequested &&
                    listOf(stages, metadataScroll, contentScroll).none { it.isLayoutRequested }) {
                    sessionEvent(if (savedIme == true) "apply_scroll_after_native_result" else "apply_scroll_without_ime_request", if (field != null) inputMethod.isActive(field) else null)
                    val positions = org.json.JSONArray()
                    listOf(stages to "form-scroll", metadataScroll to "metadata-scroll", contentScroll to "editor-content-scroll").forEach { (scroll, key) ->
                        val viewport = (scroll.height.toLong() - scroll.paddingTop - scroll.paddingBottom).coerceAtLeast(0)
                        val range = ((scroll.getChildAt(0)?.height?.toLong() ?: 0L) - viewport).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                        val saved = state.getInt(key)
                        val before = scroll.scrollY
                        scroll.scrollTo(0, saved.coerceIn(0, range))
                        positions.put(JSONObject().put("tag", scroll.tag).put("savedY", saved).put("beforeY", before)
                            .put("rangePx", range).put("appliedY", scroll.scrollY))
                    }
                    productRestoreEvidence.put("scrolls", positions)
                    finish(if (savedIme == true) "RESTORED_AFTER_NATIVE_IME_RESULT_AND_LAYOUT" else "RESTORED_NATIVE_LAYOUT_WITHOUT_IME_REQUEST")
                }
            }
            true
        }
        activity.application.registerActivityLifecycleCallbacks(lifecycle)
        host.addOnAttachStateChangeListener(attachListener)
        bindTree()
        if (android.os.Build.VERSION.SDK_INT >= 30) host.setWindowInsetsAnimationCallback(
            object : android.view.WindowInsetsAnimation.Callback(android.view.WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                private fun ime(animation: android.view.WindowInsetsAnimation) =
                    animation.typeMask and android.view.WindowInsets.Type.ime() != 0
                private fun event(phase: String) {
                    animationEvents.put(causalIdentity().put("phase", phase).put("callerSite", "TaskCurveEditorForm.restore")
                        .put("activeImeAnimations", activeImeAnimations.size))
                }
                override fun onPrepare(animation: android.view.WindowInsetsAnimation) {
                    if (pending && ime(animation)) { activeImeAnimations.add(animation); event("prepare") }
                }
                override fun onStart(animation: android.view.WindowInsetsAnimation,
                    bounds: android.view.WindowInsetsAnimation.Bounds): android.view.WindowInsetsAnimation.Bounds {
                    if (pending && ime(animation)) { activeImeAnimations.add(animation); event("start") }
                    return bounds
                }
                override fun onProgress(insets: android.view.WindowInsets,
                    runningAnimations: MutableList<android.view.WindowInsetsAnimation>): android.view.WindowInsets {
                    if (pending) runningAnimations.filter(::ime).forEach { animation ->
                        if (activeImeAnimations.add(animation)) event("observed_running")
                    }
                    return insets
                }
                override fun onEnd(animation: android.view.WindowInsetsAnimation) {
                    if (pending && ime(animation)) {
                        activeImeAnimations.remove(animation); event("end")
                        // Invalidate schedules the next real draw; this callback never applies scroll.
                        host.invalidate()
                    }
                }
            })
        host.invalidate()
    }
}
