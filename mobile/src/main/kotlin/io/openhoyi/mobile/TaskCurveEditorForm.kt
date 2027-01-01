package io.openhoyi.mobile

import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONObject

/**
 * Hero interactive profile canvas + single unified bottom inspector + collapsible advanced drawer.
 * Keeps all EditText instances permanently attached (switching stages toggles visibility, never reparents)
 * so focus/IME/draft restoration stays rock-solid across configuration & font-size changes.
 */
internal class TaskCurveEditorForm(
    private val activity: ThemedActivity,
    body: LinearLayout,
    private val style: TaskProductFormStyle,
) {
    private fun dp(value: Int) = style.dp(value)
    private fun cell() = style.visual.column("bean-full-field")
    private fun cardPanel() = cell().apply {
        val studio = style.visual.studio
        background = style.visual.shape(style.visual.surface, true, if (studio) 16 else 12)
        setPadding(dp(16), dp(if (studio) 12 else 10), dp(16), dp(if (studio) 12 else 10))
        keepOwnBackdropTreatment()
    }
    private fun vDivider() = View(activity).apply {
        setBackgroundColor(style.visual.border)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun hDivider() = View(activity).apply {
        setBackgroundColor(style.visual.border)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    val wideLandscape = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
        activity.resources.configuration.screenWidthDp >= 720 &&
        activity.resources.configuration.screenHeightDp >= 480

    val metadata: List<LinearLayout> = listOf(
        LinearLayout(activity).apply {
            tag = "curve-editor-title-host"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        },
        cell(),
        cell(),
    )
    val headerCategoryHost = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val headerTemplateHost = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    var headerInfoButton: View? = null
        private set
    val editorModeHost = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val globalModeHost = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val globalLogicHost = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val advancedBodyHost = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        tag = "product/form/curve-editor/advanced-body-host"
        visibility = View.GONE
    }
    private var headerModesRow: LinearLayout? = null
    val stageSelectorHost = cell()
    val stageRows: List<LinearLayout> = List(4) { index ->
        LinearLayout(activity).apply {
            tag = "curve-editor-stage-$index"
            orientation = LinearLayout.VERTICAL
            isBaselineAligned = false
            visibility = if (index == 0) View.VISIBLE else View.GONE
        }
    }
    val stageHeader = style.visual.row()
    val firstModeHost = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    val waterLimit = cell()
    val configurationFields = cell()
    val supportingBody = cardPanel()
    val inspectorBody = cardPanel()
    val settingsBody = cardPanel().apply {
        tag = "product/form/curve-editor/advanced-drawer"
        visibility = View.GONE
    }
    val actions = cell().apply {
        tag = "product/form/curve-editor/fixed-actions"
        setPadding(0, dp(8), 0, 0)
        setBackgroundColor(style.visual.page)
        tintPanelForWallpaper(
            (activity.application as MobileApplication).pageBackgrounds,
            android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT),
        )
    }

    private val stageStack = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        stageRows.forEach { addView(it, LinearLayout.LayoutParams(-1, -2)) }
    }
    private val column = cell()
    private val contentScroll = ScrollView(activity).apply {
        tag = "product/form/curve-editor/content-scroll"
        isFillViewport = true
        addView(column)
    }
    private val stages = contentScroll
    private val metadataScroll = contentScroll
    private val host = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        tag = "task-inline-form"
    }

    var productLayoutEvidence = JSONObject()
        private set

    private var activeCount = 2
    private var selectedStage = 0

    init {
        // 1. Header: [Back] [Editable Curve Name] [Mode/Logic (wide only)] [Category Pill] [Tools]
        val header = (body.tag as BeanPageRegions).header
        header.protectPhotoSection(style.visual)
        val words = (0 until header.childCount).map(header::getChildAt).first { it is LinearLayout }
        val titleIndex = header.indexOfChild(words)
        header.removeView(words)
        header.addView(metadata[0], titleIndex, LinearLayout.LayoutParams(0, -2, 1f))
        val infoBtn = (0 until header.childCount).map(header::getChildAt).firstOrNull {
            it is android.widget.Button && it.text?.toString() == "ⓘ"
        }
        headerInfoButton = infoBtn
        if (wideLandscape) {
            val headerModes = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(globalModeHost, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
                addView(globalLogicHost, LinearLayout.LayoutParams(-2, -2))
            }.also { headerModesRow = it }
            header.addView(editorModeHost, titleIndex + 1, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            header.addView(headerModes, titleIndex + 2, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            header.addView(headerCategoryHost, titleIndex + 3, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            header.addView(headerTemplateHost, titleIndex + 4, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        } else {
            // Phone portrait / short landscape: keep top bar spacious with [Back] [Title] [Traditional|Advanced] only;
            // move category chip and info button into the second-row tool strip to eliminate title clipping.
            if (infoBtn != null) {
                header.removeView(infoBtn)
                headerCategoryHost.addView(infoBtn, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                    marginStart = dp(6)
                })
            }
            header.addView(editorModeHost, titleIndex + 1, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        header.contentDescription = null

        // 2. Unified Inspector Bar (zero nested grey boxes; hairline dividers separate logical sections)
        if (wideLandscape) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            row.addView(stageSelectorHost, LinearLayout.LayoutParams(dp(180), -2))
            row.addView(vDivider(), LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(54)).apply {
                marginStart = dp(14); marginEnd = dp(14)
            })
            row.addView(stageStack, LinearLayout.LayoutParams(0, -2, 1.35f))
            row.addView(vDivider(), LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(54)).apply {
                marginStart = dp(14); marginEnd = dp(14)
            })
            val globalRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(metadata[1], LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(18) })
                addView(metadata[2], LinearLayout.LayoutParams(0, -2, 1f))
            }
            row.addView(globalRow, LinearLayout.LayoutParams(0, -2, 1.0f))
            inspectorBody.addView(row, LinearLayout.LayoutParams(-1, -2))
        } else {
            inspectorBody.addView(headerCategoryHost, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            val modeBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(globalModeHost, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
                addView(globalLogicHost, LinearLayout.LayoutParams(0, -2, 1f))
            }
            inspectorBody.addView(modeBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            inspectorBody.addView(hDivider(), LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(10) })
            inspectorBody.addView(stageSelectorHost, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            inspectorBody.addView(stageStack, LinearLayout.LayoutParams(-1, -2))
            inspectorBody.addView(hDivider(), LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply {
                topMargin = dp(10); bottomMargin = dp(10)
            })
            val globalRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(metadata[1], LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
                addView(metadata[2], LinearLayout.LayoutParams(0, -2, 1f))
            }
            inspectorBody.addView(globalRow, LinearLayout.LayoutParams(-1, -2))
        }

        // 3. Collapsible Advanced Settings Drawer (sleek 4-column row on wide landscape)
        if (wideLandscape) {
            configurationFields.orientation = LinearLayout.HORIZONTAL
            configurationFields.isBaselineAligned = false
        }
        val advRow = LinearLayout(activity).apply {
            orientation = if (wideLandscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            isBaselineAligned = false
            if (wideLandscape) {
                addView(waterLimit, LinearLayout.LayoutParams(0, -2, 1.15f).apply { marginEnd = dp(14) })
                addView(configurationFields, LinearLayout.LayoutParams(0, -2, 2.85f))
            } else {
                addView(waterLimit, LinearLayout.LayoutParams(-1, -2))
                addView(configurationFields, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            }
        }
        settingsBody.addView(advRow, LinearLayout.LayoutParams(-1, -2))

        // 4. Assemble main body
        if (wideLandscape) {
            // Single-screen zero-void workbench: Hero canvas stretches to fill remaining height;
            // Inspector + optional advanced drawer sit cleanly right below.
            column.setPadding(0, dp(2), 0, dp(4))
            column.addView(supportingBody, LinearLayout.LayoutParams(-1, 0, 1f))
            column.addView(stageHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            column.addView(inspectorBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            column.addView(settingsBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            host.addView(contentScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            column.setPadding(0, dp(2), 0, dp(12))
            column.addView(supportingBody, LinearLayout.LayoutParams(-1, -2))
            column.addView(stageHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            column.addView(inspectorBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            column.addView(settingsBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            host.addView(contentScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        host.addView(advancedBodyHost, LinearLayout.LayoutParams(-1, 0, 1f))

        body.addView(host, LinearLayout.LayoutParams(-1, 0, 1f))
        body.addView(actions, LinearLayout.LayoutParams(-1, -2))
    }

    fun setAdvancedMode(enabled: Boolean) {
        contentScroll.visibility = if (enabled) View.GONE else View.VISIBLE
        advancedBodyHost.visibility = if (enabled) View.VISIBLE else View.GONE
        headerModesRow?.visibility = if (enabled) View.GONE else View.VISIBLE
        headerTemplateHost.visibility = if (enabled && wideLandscape) View.VISIBLE else View.GONE
        if (wideLandscape) {
            // Tablet Advanced top bar already hosts [仅 App ⓘ]; hide the redundant rightmost standalone ⓘ.
            headerInfoButton?.visibility = if (enabled) View.GONE else View.VISIBLE
        }
    }

    fun setStageCount(count: Int) {
        activeCount = count.coerceIn(1, 4)
        selectStage(selectedStage.coerceAtMost(activeCount - 1))
    }

    fun selectStage(index: Int) {
        selectedStage = index.coerceIn(0, (activeCount - 1).coerceAtLeast(0))
        stageRows.forEachIndexed { i, row ->
            row.visibility = if (i == selectedStage) View.VISIBLE else View.GONE
        }
    }

    fun setAdvancedExpanded(expanded: Boolean) {
        settingsBody.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) {
            contentScroll.post { contentScroll.smoothScrollTo(0, column.bottom) }
        }
    }

    val productRestoreEvidence = JSONObject()
    fun save(state: Bundle, fields: Map<String, EditText>) {
        if (android.os.Build.VERSION.SDK_INT >= 30) host.rootWindowInsets?.let { insets ->
            state.putBoolean("editor-ime-visible", insets.isVisible(android.view.WindowInsets.Type.ime()))
        }
        state.putInt("form-scroll", stages.scrollY)
        state.putInt("metadata-scroll", metadataScroll.scrollY)
        state.putInt("editor-content-scroll", contentScroll.scrollY)
        fields.entries.firstOrNull { it.value.hasFocus() }?.let { (key, field) ->
            state.putString("form-focus", key)
            state.putInt("form-start", field.selectionStart)
            state.putInt("form-end", field.selectionEnd)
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
                        host.invalidate()
                    }
                }
            })
        host.invalidate()
    }
}
