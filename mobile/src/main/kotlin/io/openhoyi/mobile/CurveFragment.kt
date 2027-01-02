package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts

/** Browsing stays local; machine-recipe writes require a separate explicit confirmation. */
class CurveFragment : androidx.fragment.app.Fragment() {
    private val libraryDialogs = CurveLibraryDialogState()
    private var revealSavedCurve: (String, Boolean) -> Unit = { _, _ -> }
    private val editor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val savedId = result.data?.getStringExtra(CurveEditorActivity.SAVED_CURVE_ID) ?: return@registerForActivityResult
            val useAfterSave = result.data?.getBooleanExtra(CurveSequenceEditorActivity.USE_AFTER_SAVE, false) == true
            when (result.data?.getStringExtra(CurveImportPreviewActivity.IMPORT_STATUS)) {
                CurveImportPreviewActivity.STATUS_ALREADY_EXISTS ->
                    Toast.makeText(requireContext(), R.string.curve_import_already_exists_toast, Toast.LENGTH_SHORT).show()
                CurveImportPreviewActivity.STATUS_SAVED ->
                    Toast.makeText(requireContext(), R.string.curve_import_saved_toast, Toast.LENGTH_SHORT).show()
            }
            revealSavedCurve(savedId, useAfterSave)
        }
    }
    private val transientDialogs = mutableListOf<AlertDialog>()
    private fun showTransient(builder: AlertDialog.Builder) {
        transientDialogs += AppDialog.show(builder.create())
    }
    private val host get() = requireActivity() as MainActivity
    private val application get() = host.application
    private fun getColor(id:Int)=requireContext().getColor(id)
    private fun getSharedPreferences(name:String,mode:Int)=host.getSharedPreferences(name,mode)
    private val MODE_PRIVATE=android.content.Context.MODE_PRIVATE
    private data class RowViews(val title: TextView, val usage: TextView, val subtitle: TextView, val preview: CurveLibrarySparklineView, val cover: MorandiCoverBadgeView? = null)
    private lateinit var productStyle: TaskProductVisualStyle
    private lateinit var detailIdentity: LinearLayout
    val productLayoutEvidence = org.json.JSONObject()
    private lateinit var detailTitle: TextView
    private lateinit var previewMetrics: CurvePreviewMetrics
    private lateinit var detailCategory: TextView
    private lateinit var availability: TextView
    private lateinit var select: Button
    private lateinit var parameterShortcut: Button
    private lateinit var assignPreset: Button
    private lateinit var setLeverRecipe: Button
    private lateinit var editDraft: Button
    private lateinit var shareParameters: Button
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var curveList: ListView
    private lateinit var search: EditText
    private lateinit var recipePlan: CurveRecipePlanView
    private lateinit var usageDetails: TextView
    private lateinit var stageCaption: TextView
    private lateinit var browserPane: LinearLayout
    private lateinit var detailPanel: LinearLayout
    private lateinit var detailScroll: ScrollView
    private lateinit var collection: TaskCollectionLayout
    private lateinit var detailBack: Button
    private lateinit var detailToolbar: LinearLayout
    private lateinit var deletionUi: CurveDeletionUi
    private lateinit var detailActions: Button
    private lateinit var directEdit: Button
    private lateinit var directShare: Button
    private lateinit var stageHeading: TextView
    private lateinit var previewFallback: TextView
    private lateinit var previewFallbackScroll: ScrollView
    private lateinit var previewSpacer: Space
    private var shortPreview = false
    private val rawReasonMeasure by lazy { TextView(host).apply {
        productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
        text = getString(R.string.task_curve_library_no_pressure)
    } }
    private var compact = false
    private var category = CurveCategoryFilter.ALL
    private var sortMode = CurveSortMode.RECENT
    private var customOnly = false
    private var visibleItems = emptyList<CurveLibraryItem>()
    private var usageCounts: Map<String, Long> = emptyMap()
    private var sharedSparklineScale = CurveStageParameters.SharedScale(12f, 6f)
    private var selected: CurveLibraryItem? = null
    private var lastAssignedCurveId: String? = null
    private var lastAssignedSlot: Int? = null
    private var baseAvailabilityText = ""
    private lateinit var detailStatusBanner: LinearLayout
    private lateinit var slotFeedbackBadge: TextView
    private lateinit var channelingRiskBanner: TextView
    private lateinit var selectionDock: TaskActionDock
    private var detailBackCallback: android.window.OnBackInvokedCallback? = null
    private var lastRenderedFingerprint: TabRenderFingerprint.CurveTab? = null
    private lateinit var filterMenu: CurveLibraryMenu
    private var revealForBrowse: ((CurveLibraryItem) -> Unit)? = null
    private val library get() = (application as MobileApplication).curves

    private fun leverToolbarLabel(): String {
        val locale = resources.configuration.locales[0]
        val traditional = locale.language == "zh" &&
            (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO"))
        return getString(if (traditional) R.string.lever_toolbar_label_traditional else R.string.lever_toolbar_label)
    }

    private fun iconOnly(button: Button, kind: String, label: CharSequence) {
        productStyle.button(button)
        button.text = ""
        button.contentDescription = label
        button.tooltipText = label
        button.setPadding(dp(12), dp(12), dp(12), dp(12))
        button.compoundDrawablePadding = 0
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(
            HomeVisualIcon.drawable(button.context, kind, button.currentTextColor,
                currentTint = { button.currentTextColor }, strokeDp = 1.7f), null, null, null)
        button.minimumWidth = dp(48)
        button.minWidth = dp(48)
    }

    override fun onCreateView(inflater: android.view.LayoutInflater, container: android.view.ViewGroup?, savedInstanceState: Bundle?): View {
        libraryDialogs.read(savedInstanceState)
        productStyle = TaskProductVisualStyle(host)
        category = CurveCategoryFilter.restore(savedInstanceState?.getString("category"))
        sortMode = CurveSortMode.restore(getSharedPreferences("curves", MODE_PRIVATE).getString("sort", null))
        customOnly = getSharedPreferences("curves", MODE_PRIVATE).getBoolean("customOnly", false)
        // Initializes migration of existing positively observed shots, not selection events.
        runCatching { (application as MobileApplication).history }
        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/curve-library/root"
            setBackgroundColor(productStyle.page)
            host.installPageBackdrop(this, productStyle.page)
        }
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        collection = TaskCollectionLayout(host, browserFraction = .34f, retainTwoPaneDuringIme = true)
        body.addView(collection, LinearLayout.LayoutParams(-1, 0, 1f))
        compact = resources.configuration.screenWidthDp < 840
        browserPane = collection.browserBody
        deletionUi = CurveDeletionUi(host, browserPane) { refreshList() }
        detailPanel = collection.detailBody
        browserPane.tag = "product/curve-library/browser"; detailPanel.tag = "product/curve-library/detail"
        val browserTools = Any()
        val shieldRadius = dp(12)
        fun View.protectBrowserTools() = protectRoundedBackdropContent(productStyle.surface, shieldRadius,
            group = browserTools, photoFill = wallpaperTint(productStyle.surface))
        if (!productStyle.studio) collection.foreground = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = productStyle.border; strokeWidth = resources.displayMetrics.density }
            override fun draw(canvas: android.graphics.Canvas) {
                if (browserPane.visibility == View.VISIBLE && detailPanel.visibility == View.VISIBLE) {
                    val x = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) detailPanel.right + dp(12) else detailPanel.left - dp(12)
                    canvas.drawLine(x.toFloat(), 0f, x.toFloat(), bounds.bottom.toFloat(), paint)
                }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        val browser = browserPane
        val detailPane = detailPanel
        detailPane.protectRoundedBackdropContent(productStyle.surface, shieldRadius,
            photoFill = wallpaperTint(productStyle.surface), photoOnly = true)
        // All actions remain discoverable: wrap whole 48dp targets, never hide icons.
        detailToolbar = object : LinearLayout(host) {
            private val positions = mutableMapOf<View, android.graphics.Rect>()
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = MeasureSpec.getSize(widthMeasureSpec)
                val children = (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }
                val title = children.firstOrNull { it.tag == "full-text-details" }
                val actionWidths = children.filter { it !== title }.associateWith { child ->
                    if (child.tag == "curve-set-lever-recipe" || child.tag == "curve-assign-slot") {
                        child.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                            MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.EXACTLY))
                        maxOf(dp(48), child.measuredWidth)
                    } else dp(48)
                }
                val iconsWidth = actionWidths.values.sum()
                val titleWidth = (available - iconsWidth).takeIf { it >= dp(120) } ?: available
                var x = 0; var y = 0; var rowHeight = 0
                positions.clear()
                children.forEach { child ->
                    val w = if (child === title) titleWidth else actionWidths.getValue(child)
                    child.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(if (child === title) 0 else dp(48),
                            if (child === title) MeasureSpec.UNSPECIFIED else MeasureSpec.EXACTLY))
                    if (x > 0 && x + w > available) { y += rowHeight; x = 0; rowHeight = 0 }
                    positions[child] = android.graphics.Rect(x, y, x + w, y + child.measuredHeight)
                    x += w; rowHeight = maxOf(rowHeight, child.measuredHeight)
                }
                setMeasuredDimension(available, y + rowHeight)
            }
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                positions.forEach { (child, rect) ->
                    if (layoutDirection == View.LAYOUT_DIRECTION_RTL)
                        child.layout(width - rect.right, rect.top, width - rect.left, rect.bottom)
                    else child.layout(rect.left, rect.top, rect.right, rect.bottom)
                }
            }
        }.apply {
            isBaselineAligned = false
            protectRoundedBackdropContent(productStyle.surface, shieldRadius)
        }
        detailPanel.addView(detailToolbar, LinearLayout.LayoutParams(-1, -2))
        detailBack = HoyiUi.button(host, detailToolbar, getString(R.string.curve_back)) { if (!host.returnToAiCurveChat()) showBrowser() }.apply {
            iconOnly(this, "back", getString(R.string.curve_back))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        collection.onPresentationChanged = { twoPane, detailVisible ->
            compact = !twoPane
            detailBack.visibility = if (compact) View.VISIBLE else View.GONE
            if (compact && detailVisible) registerDetailBack() else unregisterDetailBack()
        }
        val searchTools = object : LinearLayout(host) {
            private var stacked = false
            init { orientation = HORIZONTAL; isBaselineAligned = false; gravity = android.view.Gravity.CENTER_VERTICAL }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (childCount == 2) {
                    val actions = getChildAt(1)
                    actions.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                    val narrow = MeasureSpec.getSize(widthMeasureSpec) - actions.measuredWidth - dp(8) < dp(120)
                    if (stacked != narrow) {
                        stacked = narrow
                        orientation = if (stacked) VERTICAL else HORIZONTAL
                        getChildAt(0).layoutParams = if (stacked) LayoutParams(-1, -2) else LayoutParams(0, -2, 1f)
                        actions.layoutParams = LayoutParams(-2, -2).apply {
                            if (stacked) topMargin = dp(8) else marginStart = dp(8)
                        }
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        searchTools.protectBrowserTools()
        browser.addView(searchTools, LinearLayout.LayoutParams(-1, -2))
        search = EditText(host).apply {
            hint = getString(R.string.curve_search_hint)
            contentDescription = getString(R.string.curve_search_hint) + " · " + getString(R.string.profiles_name)
            setSingleLine(true)
            TaskProductFormStyle(host).input(this, "curve-library", "search")
            if (productStyle.studio) {
                background = productStyle.shape(productStyle.surface, outline = false, radius = 999)
                StudioCapsuleGeometry.applyTo(this, heightDp = 48f, verticalPaddingDp = 8, baseTextMarginDp = 16f, leadingIconDp = 24f)
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(HomeVisualIcon.drawable(host, "search", productStyle.muted), null, null, null)
            compoundDrawablePadding = dp(8)
        }
        searchTools.addView(search, LinearLayout.LayoutParams(0, -2, 1f))
        val searchActions = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        searchTools.addView(searchActions, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        val customAvailable = (application as MobileApplication).customCurvesResult.isSuccess
        val sequencesAvailable = (application as MobileApplication).curveSequencesResult.isSuccess
        val creation = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        val newCurve = HoyiUi.button(host, searchActions, getString(R.string.curve_new_short)) {
            editor.launch(Intent(host, CurveEditorActivity::class.java))
        }.apply {
            isEnabled = customAvailable; iconOnly(this, "new", getString(R.string.profiles_new))
            tag = "product/curve-library/new"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) }
        }
        val newSequence = HoyiUi.button(host, searchActions, getString(R.string.sequence_new_action)) {
            editor.launch(Intent(host, CurveSequenceEditorActivity::class.java))
        }.apply {
            isEnabled = sequencesAvailable; iconOnly(this, "sequence", getString(R.string.sequence_new_action))
            tag = "product/curve-library/new-sequence"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) }
        }
        HoyiUi.button(host, searchActions, getString(R.string.ai_quick_entry)) {
            startActivity(Intent(host, AiChatActivity::class.java))
        }.apply {
            iconOnly(this, "spark", getString(R.string.ai_quick_entry))
            tag = "product/curve-library/ai-entry"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) }
        }
        val importCurve = HoyiUi.button(host, creation, getString(R.string.profiles_import)) {
            editor.launch(Intent(host, CurveImportActivity::class.java))
        }.apply { isEnabled = customAvailable; productStyle.button(this); layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { topMargin = dp(8) } }
        if (!customAvailable) HoyiUi.label(host, browser, getString(R.string.profiles_unavailable), 14, muted = true)
            .apply {
                productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
                protectBrowserTools()
            }
        val sort = CurveLibraryMenu(host, sortMode, customOnly) { chosenSort, chosenCustom ->
            sortMode = chosenSort
            customOnly = chosenCustom
            getSharedPreferences("curves", MODE_PRIVATE).edit()
                .putString("sort", sortMode.name).putBoolean("customOnly", customOnly).apply()
            refreshList()
        }.apply {
            filterMenu = this
            if (productStyle.studio) {
                productStyle.apply(this, TaskProductVisualStyle.Type(12, 500, 18))
                isAllCaps = false
                gravity = android.view.Gravity.CENTER
                setSingleLine(true)
                minHeight = dp(38)
                minimumHeight = dp(38)
                minimumWidth = dp(48)
                elevation = 0f; stateListAnimator = null; backgroundTintList = null
                setTextColor(productStyle.ink)
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(productStyle.selected),
                    productStyle.shape(productStyle.surface, outline = true, radius = 999),
                    productStyle.shape(android.graphics.Color.WHITE, radius = 999),
                )
                StudioCapsuleGeometry.applyTo(this, heightDp = 38f, verticalPaddingDp = 4, baseTextMarginDp = 13f)
                OpticalTextCentering.refineExistingPillPadding(this)
            } else {
                productStyle.button(this)
                setSingleLine(true)
            }
        }
        if ((application as MobileApplication).curveUsageResult.isFailure)
            HoyiUi.label(host, browser, getString(R.string.curve_usage_unavailable), 14, muted = true)
                .apply {
                    productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
                    protectBrowserTools()
                }
        val categories = CurveCategoryFilter.entries
        val filter = HorizontalScrollView(host).apply {
            isHorizontalScrollBarEnabled = false; tag = "product/curve-library/filter"
        }
        val filterRow = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        filter.addView(filterRow)
        val filterBar = object : LinearLayout(host) {
            private var stacked = false
            init {
                orientation = HORIZONTAL
                isBaselineAligned = false
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (childCount == 2 && filter.visibility != View.GONE && sort.visibility != View.GONE) {
                    sort.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                    val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                    val narrow = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
                        available - sort.measuredWidth - dp(8) < dp(140)
                    if (stacked != narrow) {
                        stacked = narrow
                        orientation = if (stacked) VERTICAL else HORIZONTAL
                        gravity = if (stacked) android.view.Gravity.START else android.view.Gravity.CENTER_VERTICAL
                        filter.layoutParams = if (stacked) LayoutParams(-1, -2) else LayoutParams(0, -2, 1f)
                        sort.layoutParams = LayoutParams(-2, -2).apply {
                            if (stacked) {
                                topMargin = dp(6)
                                gravity = android.view.Gravity.END
                            } else {
                                marginStart = dp(8)
                            }
                        }
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            protectBrowserTools()
            addView(filter, LinearLayout.LayoutParams(0, -2, 1f))
            addView(sort, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        browser.addView(filterBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val filterChips = mutableListOf<TextView>()
        fun updateFilterChips() {
            filterChips.forEachIndexed { index, chip ->
                val chosen = categories[index] == category
                chip.isSelected = chosen
                if (productStyle.studio) {
                    chip.setTextColor(if (chosen) productStyle.onPrimary else productStyle.muted)
                    chip.background = productStyle.shape(if (chosen) productStyle.primary else productStyle.surface, outline = false, radius = 999)
                } else {
                    chip.setTextColor(if (chosen) productStyle.accent else productStyle.muted)
                    chip.background = productStyle.shape(if (chosen) productStyle.selected else productStyle.surface, true, 10)
                }
                chip.contentDescription = getString(R.string.curve_filter_description, categories[index].label(host), if (chosen) getString(R.string.curve_filter_selected_suffix) else "")
            }
        }
        categories.forEach { name ->
            filterChips += TextView(host).apply {
                text = name.label(host)
                productStyle.apply(this, if (productStyle.studio) TaskProductVisualStyle.Type(12, 500, 18) else TaskProductVisualStyle.auxiliary)
                gravity = android.view.Gravity.CENTER
                minHeight = dp(if (productStyle.studio) 38 else 48)
                minimumHeight = dp(if (productStyle.studio) 38 else 48)
                minimumWidth = dp(48)
                if (productStyle.studio) {
                    StudioCapsuleGeometry.applyTo(this, heightDp = 38f, verticalPaddingDp = 4, baseTextMarginDp = 13f)
                } else {
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                }
                OpticalTextCentering.refineExistingPillPadding(this)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    category = name
                    updateFilterChips()
                    refreshList()
                }
                filterRow.addView(this, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(if (productStyle.studio) 6 else 8) })
            }
        }
        updateFilterChips()
        val legacy = HoyiUi.button(host, creation, getString(R.string.curve_legacy)) {
            startActivity(Intent(host, LegacyCurveActivity::class.java))
        }.apply { productStyle.button(this); contentDescription = getString(R.string.curve_legacy_description) }
        HoyiUi.button(host, searchActions, getString(R.string.task_curve_library_manage)) {
            showActions(searchActions.findViewWithTag("curve-library-management"), listOf(newCurve, newSequence, importCurve, legacy))
        }.apply {
            tag = "curve-library-management"
            iconOnly(this, "manage", getString(R.string.task_curve_library_manage))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        val list = ListView(host).apply {
            tag = "product/curve-library/results"
            protectRoundedBackdropContent(productStyle.surface, shieldRadius, clipContent = true, photoContentEnd = {
                if (childCount > 0 && lastVisiblePosition == count - 1) getChildAt(childCount - 1) else null
            })
            if (productStyle.studio) {
                divider = null
                dividerHeight = dp(4)
                selector = productStyle.shape(productStyle.selected, radius = 14)
            } else {
                divider = android.graphics.drawable.ColorDrawable(productStyle.border)
                dividerHeight = dp(1)
                selector = productStyle.shape(productStyle.selected)
            }
        }
        adapter = object : ArrayAdapter<String>(host, android.R.layout.simple_list_item_1, mutableListOf()) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val row = convertView as? LinearLayout ?: LinearLayout(host).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = dp(if (productStyle.studio) 68 else 64)
                    setPadding(dp(if (productStyle.studio) 12 else 16), dp(if (productStyle.studio) 8 else 6),
                        dp(if (productStyle.studio) 12 else 16), dp(if (productStyle.studio) 8 else 6))
                    val thumbnail = CurveLibrarySparklineView(host, productStyle, stageBars = true).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        if (productStyle.studio) visibility = View.GONE
                    }
                    val cover = if (productStyle.studio) MorandiCoverBadgeView(host).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        addView(this, LinearLayout.LayoutParams(dp(50), dp(50)).apply { marginEnd = dp(12) })
                    } else null
                    addView(thumbnail, LinearLayout.LayoutParams(dp(96), dp(40)).apply { marginEnd = dp(8) })
                    val words = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
                    addView(words, LinearLayout.LayoutParams(0, -2, 1f))
                    val topRow = LinearLayout(host).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        isBaselineAligned = false
                    }
                    words.addView(topRow, LinearLayout.LayoutParams(-1, -2))
                    val title = HoyiUi.label(host, topRow, "", 16, true).apply {
                        productStyle.apply(this, TaskProductVisualStyle.action)
                        maxLines = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) Int.MAX_VALUE else 2
                        ellipsize = if (maxLines == 2) android.text.TextUtils.TruncateAt.END else null
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    }
                    val usage = HoyiUi.label(host, topRow, "", 12, muted = true).apply {
                        productStyle.apply(this, TaskProductVisualStyle.Type(12, 400, 18), true)
                        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }
                    }
                    val subtitle = HoyiUi.label(host, words, "", 14, muted = true).apply {
                        productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, dp(4), 0, 0)
                    }
                    addView(HomeVisualIcon(host, "chevron", productStyle.muted),
                        LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(8) })
                    tag = RowViews(title, usage, subtitle, thumbnail, cover)
                }
                val item = visibleItems[position]
                val views = row.tag as RowViews
                views.title.text = item.name
                views.title.tag = "product/curve-library/list/${item.id}/name"
                views.usage.tag = "product/curve-library/list/${item.id}/usage"
                views.subtitle.tag = "product/curve-library/list/${item.id}/summary"
                val preview = CurveStageParameters.preview(item)
                val rowText = CurveListRowSummary.format(host, item, usageCounts[item.id], preview)
                views.usage.text = rowText.usageBadge?.let { CurveListRowSummary.styleUsageBadge(host, it) } ?: ""
                views.usage.visibility = if (rowText.usageBadge == null) View.GONE else View.VISIBLE
                views.subtitle.text = rowText.subtitle
                views.subtitle.visibility = if (rowText.subtitle.isEmpty()) View.GONE else View.VISIBLE
                views.preview.preview = preview
                views.preview.scale = sharedSparklineScale
                views.cover?.bindCurve(item)
                row.contentDescription = listOfNotNull(
                    item.name,
                    rowText.subtitle.takeIf { it.isNotEmpty() },
                    rowText.usageBadge,
                    getString(R.string.curve_row_summary,
                        if (item.customDocument != null) getString(R.string.profiles_category) else CurveCategoryFilter.display(host, item.category),
                        if (library.canStart(item)) getString(R.string.home_curve_startable) else getString(R.string.curve_browse_only)),
                ).joinToString(" · ")
                row.isSelected = item.id == selected?.id
                if (productStyle.studio) {
                    row.background = if (row.isSelected) productStyle.shape(productStyle.selected, outline = true, radius = 14)
                        else android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                    row.foreground = null
                } else {
                    row.background = android.graphics.drawable.ColorDrawable(if (row.isSelected) productStyle.selected else android.graphics.Color.TRANSPARENT)
                    row.foreground = if (!row.isSelected) null else object : android.graphics.drawable.Drawable() {
                        private val paint = android.graphics.Paint().apply { color = productStyle.accent }
                        override fun draw(canvas: android.graphics.Canvas) {
                            val x = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) bounds.right - dp(4) else 0
                            canvas.drawRect(x.toFloat(), 0f, (x + dp(4)).toFloat(), bounds.bottom.toFloat(), paint)
                        }
                        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
                        override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
                        @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
                    }
                }
                return row
            }
        }
        curveList = list
        list.adapter = adapter
        val listHolder = FrameLayout(host)
        browser.addView(listHolder, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        listHolder.addView(list, FrameLayout.LayoutParams(-1, -1))
        val emptyState = TextView(host).apply {
            text = getString(R.string.curve_empty)
            productStyle.apply(this, TaskProductVisualStyle.body, true)
            gravity = android.view.Gravity.CENTER
            protectRoundedBackdropContent(productStyle.surface, shieldRadius, photoFill = wallpaperTint(productStyle.surface))
        }
        listHolder.addView(emptyState, FrameLayout.LayoutParams(-1, -1, android.view.Gravity.CENTER))
        emptyState.observeActiveWallpaper((host.application as MobileApplication).pageBackgrounds) { photo ->
            val params = emptyState.layoutParams
            val height = if (photo) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            if (params.height != height) {
                params.height = height
                emptyState.layoutParams = params
            }
        }
        list.emptyView = emptyState
        list.setOnItemClickListener { _, _, position, _ -> show(visibleItems[position]) }

        // The continuous list and genuinely short preview fallback scroll locally, never the whole page.
        val portraitDetail = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        detailTitle = HoyiUi.label(host, if (portraitDetail) detailPane else detailToolbar, getString(R.string.curve_detail_initial), TaskVisualTokens.TITLE_SP, true).apply {
            productStyle.apply(this, TaskProductVisualStyle.title)
            if (productStyle.studio) visibility = if (portraitDetail) View.GONE else View.INVISIBLE
            layoutParams = if (portraitDetail) LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
                else LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(16) }
            maxLines = if (portraitDetail) Int.MAX_VALUE else 2
            ellipsize = if (portraitDetail) null else android.text.TextUtils.TruncateAt.END
            tag = "full-text-details"
            if (portraitDetail) protectRoundedBackdropContent(productStyle.surface, shieldRadius, horizontalOutset = dp(4))
        }
        val identityFacts = LinearLayout(host).apply { isBaselineAligned = false }
        detailIdentity = object : LinearLayout(host) {
            init { isBaselineAligned = false; tag = "product/curve-library/identity" }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
                detailCategory.measure(natural, natural)
                usageDetails.measure(natural, natural)
                availability.measure(natural, natural)
                val factsInline = usageDetails.visibility == View.GONE ||
                    detailCategory.measuredWidth + usageDetails.measuredWidth + dp(16) <= availableWidth
                identityFacts.orientation = if (factsInline) HORIZONTAL else VERTICAL
                (detailCategory.layoutParams as LayoutParams).width = if (factsInline) -2 else -1
                (usageDetails.layoutParams as LayoutParams).apply {
                    width = if (factsInline) -2 else -1
                    marginStart = if (factsInline && usageDetails.visibility == View.VISIBLE) dp(16) else 0
                    topMargin = if (factsInline) 0 else dp(8)
                }
                identityFacts.measure(MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST), natural)
                val inline = availability.visibility == View.GONE ||
                    identityFacts.measuredWidth + availability.measuredWidth + dp(16) <= availableWidth
                orientation = if (inline) HORIZONTAL else VERTICAL
                val direction = this.layoutDirection
                (identityFacts.layoutParams as LayoutParams).width = if (inline) -2 else -1
                (availability.layoutParams as LayoutParams).apply {
                    width = if (inline) -2 else -1; marginStart = if (inline) dp(16) else 0
                    marginEnd = 0; topMargin = if (inline) 0 else dp(8); resolveLayoutDirection(direction)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        detailIdentity.protectRoundedBackdropContent(productStyle.surface, shieldRadius)
        detailPane.addView(detailIdentity, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        detailIdentity.addView(identityFacts, LinearLayout.LayoutParams(-2, -2))
        detailCategory = HoyiUi.label(host, identityFacts, getString(R.string.curve_detail_hint), 14, muted = true)
            .apply { productStyle.apply(this, TaskProductVisualStyle.auxiliary, true) }
        usageDetails = productStyle.text("", TaskProductVisualStyle.auxiliary,
            "product/curve-library/usage-count", true).apply { visibility = View.GONE }
        identityFacts.addView(usageDetails, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(16) })
        availability = HoyiUi.label(host, detailIdentity, "", 14, true).apply {
            productStyle.apply(this, TaskProductVisualStyle.auxiliary)
            tag = "product/curve-library/availability"; visibility = View.GONE
        }
        detailStatusBanner = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/curve-library/status-banner"
            visibility = View.GONE
            protectRoundedBackdropContent(productStyle.surface, shieldRadius)
        }
        slotFeedbackBadge = productStyle.text("", TaskProductVisualStyle.auxiliary.copy(weight = 500),
            "product/curve-library/slot-feedback-badge").apply {
            visibility = View.GONE
            setTextColor(productStyle.accent)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = productStyle.shape(productStyle.selected, outline = true, radius = 12)
            keepOwnBackdropTreatment()
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        channelingRiskBanner = productStyle.text("", TaskProductVisualStyle.auxiliary.copy(weight = 500),
            "product/curve-library/channeling-risk-banner").apply {
            visibility = View.GONE
            setTextColor(getColor(R.color.mobile_danger))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = HoyiUi.shape(host, R.color.mobile_warning_surface, R.color.mobile_danger, dp(12))
            keepOwnBackdropTreatment()
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        detailStatusBanner.addView(slotFeedbackBadge, LinearLayout.LayoutParams(-1, -2))
        detailStatusBanner.addView(channelingRiskBanner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        detailPane.addView(detailStatusBanner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        previewMetrics = CurvePreviewMetrics(host, productStyle, waterSummary = true).apply {
            visibility=View.GONE; tag="curve-preview-metrics"
            protectRoundedBackdropContent(productStyle.surface, shieldRadius)
        }
        detailPane.addView(previewMetrics,LinearLayout.LayoutParams(-1,-2))
        stageHeading = HoyiUi.label(host, detailPane, getString(R.string.curve_library_stage_heading),
            TaskVisualTokens.SECTION_SP, true).apply {
            productStyle.apply(this, TaskProductVisualStyle.section)
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        recipePlan = CurveRecipePlanView(host, productStyle)
        detailScroll = ScrollView(host).apply {
            isFillViewport = false
            visibility = View.GONE
            isVerticalScrollBarEnabled = false
            addView(LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                if (productStyle.studio) setPadding(dp(4), dp(8), dp(4), dp(12))
                else setPadding(dp(16), dp(16), dp(16), dp(16))
                addView(recipePlan, LinearLayout.LayoutParams(-1, -2))
            }, FrameLayout.LayoutParams(-1, -2))
            if (!productStyle.studio) {
                background = productStyle.shape(productStyle.surface, true)
                keepOwnBackdropTreatment()
            }
        }
        detailPane.addView(detailScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        previewFallback = productStyle.text("", TaskProductVisualStyle.auxiliary, "product/curve-library/fallback", true)
        previewFallbackScroll = ScrollView(host).apply {
            tag = "curve-preview-fallback"
            visibility = View.GONE
            addView(previewFallback)
        }
        detailPane.addView(previewFallbackScroll, LinearLayout.LayoutParams(-1, -2))
        previewSpacer = Space(host).apply { visibility = View.GONE }
        detailPane.addView(previewSpacer, LinearLayout.LayoutParams(-1, 0, 1f))
        stageCaption = HoyiUi.label(host, detailPane, getString(R.string.curve_stage_caption), 14, muted = true)
            .apply { productStyle.apply(this, TaskProductVisualStyle.auxiliary, true); setPadding(0, dp(8), 0, 0); visibility = View.GONE }
        val secondary = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        shareParameters = HoyiUi.button(host, secondary, getString(R.string.profiles_share)) {
            selected?.let { startActivity(Intent(host, CurveShareActivity::class.java).putExtra(CurveShareActivity.CURVE_ID, it.id)) }
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { topMargin = dp(6) }
        }
        editDraft = HoyiUi.button(host, secondary, getString(R.string.profiles_edit_copy)) {
            selected?.let { item ->
                if (item.sequenceDocument != null) {
                    editor.launch(Intent(host, CurveSequenceEditorActivity::class.java).putExtra(CurveSequenceEditorActivity.SEQUENCE_ID, item.id))
                } else {
                    editor.launch(Intent(host, CurveEditorActivity::class.java).putExtra(CurveEditorActivity.CURVE_ID, item.id))
                }
            }
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6); topMargin = dp(6) }
        }
        assignPreset = HoyiUi.button(host, detailToolbar, getString(R.string.curve_assign_slot)) {
            val item = selected?.takeIf { PresetSlots.canAssign(it, library) } ?: return@button
            libraryDialogs.show(host, CurveLibraryDialogState.Kind.SLOT_CHOOSER, item, library,
                onAssigned = ::onSlotAssigned)
        }.apply {
            isEnabled = false; visibility = View.GONE
            productStyle.button(this)
            text = getString(R.string.slot_toolbar_label)
            contentDescription = getString(R.string.curve_assign_slot)
            tooltipText = contentDescription
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setSingleLine(true)
            includeFontPadding = false
            setPadding(dp(8), dp(8), dp(8), dp(8))
            minimumWidth = dp(48); minWidth = dp(48)
            tag = "curve-assign-slot"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        val parameterDetails = HoyiUi.button(host, secondary, getString(R.string.curve_plan_all_parameters)) { showParameterDetails() }
        directEdit = HoyiUi.button(host, detailToolbar, getString(R.string.profiles_edit)) { editDraft.performClick() }.apply {
            iconOnly(this, "edit", getString(R.string.profiles_edit)); visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) }
        }
        directShare = HoyiUi.button(host, detailToolbar, getString(R.string.profiles_share)) { shareParameters.performClick() }.apply {
            iconOnly(this, "share", getString(R.string.profiles_share)); visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) }
        }
        setLeverRecipe = HoyiUi.button(host, detailToolbar, getString(R.string.lever_set_title)) {
            selected?.let { item ->
                if (item.isAdvancedCurve) {
                    AppDialog.show(
                        AlertDialog.Builder(host)
                            .setTitle(R.string.advanced_lever_blocked_title)
                            .setMessage(R.string.advanced_lever_blocked_message)
                            .setPositiveButton(android.R.string.ok, null)
                            .create(),
                    )
                } else {
                    MachineLeverRecipeUi.confirm(host, item)
                }
            }
        }.apply {
            visibility = View.GONE; tag = "curve-set-lever-recipe"
            productStyle.button(this)
            text = leverToolbarLabel()
            contentDescription = getString(R.string.lever_set_title)
            tooltipText = contentDescription
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setSingleLine(true)
            includeFontPadding = false
            setPadding(dp(8), dp(8), dp(8), dp(8))
            minimumWidth = dp(48); minWidth = dp(48)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        detailToolbar.removeView(assignPreset)
        detailToolbar.addView(assignPreset)
        val deleteCurve = Button(host).apply {
            text = getString(R.string.curve_delete)
            tag = "curve-delete"
            setOnClickListener { selected?.let(deletionUi::confirm) }
        }
        detailActions = HoyiUi.button(host, detailToolbar, getString(R.string.task_curve_library_actions)) {
            deleteCurve.visibility = if ((selected?.customDocument != null && selected?.isBuiltInAdvancedPreset != true) || selected?.sequenceDocument?.isUserEditable == true) View.VISIBLE else View.GONE
            showActions(detailActions, listOf(parameterDetails, shareParameters, editDraft, deleteCurve))
        }.apply {
            iconOnly(this, "more", getString(R.string.task_curve_library_actions))
            tag = "curve-detail-actions"
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) }
        }
        selectionDock = TaskActionDock(host, edgeInsetDp = 0, fullWidthContent = true).apply {
            tag = "product/curve-library/dock"; setPadding(0, 0, 0, 0)
        }
        detailPane.addView(selectionDock, LinearLayout.LayoutParams(-1, -2))
        val footer = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        // Space belongs to the whole row: CENTER_VERTICAL adds a child's asymmetric
        // margin after centering, which can place its bounds outside this row.
        selectionDock.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        secondary.removeView(parameterDetails)
        parameterShortcut = parameterDetails.apply {
            productStyle.button(this, outline = productStyle.studio); HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true)
            tag = "product/curve-library/full-parameters"
            visibility = View.GONE
        }
        footer.addView(parameterShortcut, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        select = HoyiUi.button(host, footer, getString(R.string.curve_use), primary = true) {
            selected?.let { item ->
                host.useCurve(item.id, slot = 7)
            }
        }.apply {
            productStyle.button(this, primary = true); HomeVisualIcon.buttonIcon(this, "back", atEnd = true)
            keepOwnBackdropTreatment()
            tag = "product/curve-library/use"
            isEnabled = false; visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val phoneLandscapeDetail = !portraitDetail &&
            TaskLayoutPolicy.isPhone(resources.configuration.smallestScreenWidthDp)
        if (portraitDetail) {
            val continuous = detailScroll.getChildAt(0) as LinearLayout
            continuous.setPadding(dp(8), dp(16), dp(8), dp(16))
            listOf(detailTitle, detailIdentity, detailStatusBanner, previewMetrics).forEachIndexed { index, view ->
                (view.parent as android.view.ViewGroup).removeView(view)
                continuous.addView(view, index, LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = dp(8) })
            }
            previewFallbackScroll.removeView(previewFallback)
            continuous.addView(previewFallback, 4, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            (parameterShortcut.parent as android.view.ViewGroup).removeView(parameterShortcut)
            continuous.addView(parameterShortcut, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        } else if (phoneLandscapeDetail) {
            body.setPadding(dp(16), dp(4), dp(16), dp(4))
            (detailScroll.layoutParams as LinearLayout.LayoutParams).topMargin = dp(4)
            (footer.layoutParams as LinearLayout.LayoutParams).topMargin = dp(4)
            select.minHeight = dp(48)
            select.minimumHeight = dp(48)
            previewMetrics.setPadding(0, dp(4), 0, dp(4))
            val continuous = detailScroll.getChildAt(0) as LinearLayout
            continuous.setPadding(dp(12), dp(6), dp(12), dp(8))
            listOf(detailIdentity, detailStatusBanner, previewMetrics).forEachIndexed { index, view ->
                (view.parent as android.view.ViewGroup).removeView(view)
                continuous.addView(view, index, LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = dp(4) })
            }
            previewFallbackScroll.removeView(previewFallback)
            continuous.addView(previewFallback, 3, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            (recipePlan.layoutParams as LinearLayout.LayoutParams).topMargin = dp(4)
        }
        collection.onDetailSpaceAvailable = { width, height -> updatePreviewSpace(width, height) }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refreshList()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        search.setText(savedInstanceState?.getString("query").orEmpty())
        refreshList()
        savedInstanceState?.getParcelable<android.os.Parcelable>("listState")?.let { curveList.onRestoreInstanceState(it) }
        val initialId = savedInstanceState?.getString("selected")
            ?: getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
        initialId?.let(library::find)?.takeIf { it in visibleItems }?.let { item ->
            val detailRequested = savedInstanceState?.getBoolean("detailRequested",
                savedInstanceState.getBoolean("detailVisible")) == true
            renderPreview(item, detailRequested || libraryDialogs.hasRestoreFor(item), resetDetailScroll = true)
        }
        val revealInList: (CurveLibraryItem) -> Unit = { item ->
            val revealed = CurveSearch.filtersToReveal(item, category, search.text.toString(), customOnly)
            category = revealed.category
            if (customOnly != revealed.customOnly) {
                customOnly = revealed.customOnly
                filterMenu.syncState(sortMode, customOnly)
            }
            updateFilterChips()
            if (search.text.toString() != revealed.query) search.setText(revealed.query) else refreshList()
            show(item)
            val position = visibleItems.indexOf(item)
            if (position >= 0 && position !in curveList.firstVisiblePosition..curveList.lastVisiblePosition)
                curveList.setSelection(position)
        }
        revealForBrowse = revealInList
        revealSavedCurve = reveal@{ id, useAfterSave ->
            val item = library.find(id)?.takeIf { it.customDocument != null || it.sequenceDocument != null } ?: return@reveal
            revealInList(item)
            if (useAfterSave && library.canStart(item)) {
                host.scheduleUseCurveFromResult(item.id, slot = 7)
            }
        }
        // The collection already reads IME insets during resize; apply chrome changes after measure.
        collection.onImeVisibilityChanged = { visible ->
            val controlVisibility = if (visible) View.GONE else View.VISIBLE
            filterBar.visibility = controlVisibility
            sort.visibility = controlVisibility
            filter.visibility = controlVisibility
        }
        lastRenderedFingerprint = currentResumeFingerprint()
        return root
    }

    private fun currentResumeFingerprint(): TabRenderFingerprint.CurveTab {
        val app = application as MobileApplication
        val cfg = resources.configuration
        return TabRenderFingerprint.CurveTab(
            libraryRevision = app.libraryRevision,
            customCurvesAvailable = app.customCurvesResult.isSuccess,
            sequencesAvailable = app.curveSequencesResult.isSuccess,
            curveUsageRevision = app.curveUsageResult.getOrNull()?.revision,
            category = category,
            sortMode = sortMode,
            customOnly = customOnly,
            query = search.text.toString(),
            selectedCurveId = selected?.id,
            detailVisible = !compact || detailPanel.visibility == View.VISIBLE,
            detailRequested = collection.detailRequested,
            localeTag = cfg.locales[0].toLanguageTag(),
            fontScale = cfg.fontScale,
            uiMode = cfg.uiMode,
        )
    }

    override fun onResume() {
        super.onResume()
        if (!::adapter.isInitialized) return
        deletionUi.refresh()
        val current = currentResumeFingerprint()
        if (!TabRenderFingerprint.shouldSkipResumeRender(true, lastRenderedFingerprint, current)) {
            val previousId = selected?.id
            val wasVisible = !compact || detailPanel.visibility == View.VISIBLE
            val requested = collection.detailRequested
            refreshList()
            previousId?.let(library::find)?.takeIf { it in visibleItems }?.let {
                if (wasVisible) renderPreview(it, requested, resetDetailScroll = false)
                else { selected = it; adapter.notifyDataSetChanged() }
            }
            lastRenderedFingerprint = currentResumeFingerprint()
        }
        libraryDialogs.resume(host, selected, library, ::onSlotAssigned)
    }

    override fun onPause() {
        if (::deletionUi.isInitialized) deletionUi.pause()
        libraryDialogs.pause()
        transientDialogs.forEach { it.dismiss() }; transientDialogs.clear()
        clearAssignmentFeedback()
        super.onPause()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            if (::deletionUi.isInitialized) deletionUi.pause()
            libraryDialogs.clear()
        } else {
            if (::deletionUi.isInitialized) deletionUi.refresh()
        }
    }

    override fun onDestroyView() {
        lastRenderedFingerprint = null
        if (::deletionUi.isInitialized) deletionUi.pause()
        revealSavedCurve = { _, _ -> }
        libraryDialogs.clear()
        super.onDestroyView()
    }

    private fun onSlotAssigned(item: CurveLibraryItem, slot: Int) {
        lastAssignedCurveId = item.id
        lastAssignedSlot = slot
        updateAvailabilityFeedback()
        collection.requestLayout()
    }

    private fun clearAssignmentFeedback() {
        lastAssignedCurveId = null
        lastAssignedSlot = null
        if (::availability.isInitialized) {
            updateAvailabilityFeedback()
            if (::collection.isInitialized) collection.requestLayout()
        }
    }

    private fun updateAvailabilityFeedback() {
        val slot = lastAssignedSlot?.takeIf { lastAssignedCurveId == selected?.id }
        availability.text = if (slot == null) baseAvailabilityText else
            "$baseAvailabilityText · ${getString(R.string.curve_slot_assigned_latest, PresetSlots.label(slot))}"
        if (!::detailStatusBanner.isInitialized) return
        val identityHidden = productStyle.studio || shortPreview
        val showSlot = identityHidden && slot != null
        val showRisk = identityHidden && selected?.sequenceDocument?.hasHighPressureChannelingRisk == true
        slotFeedbackBadge.visibility = if (showSlot) View.VISIBLE else View.GONE
        if (showSlot) {
            slotFeedbackBadge.text = getString(R.string.curve_slot_assigned_latest, PresetSlots.label(requireNotNull(slot)))
        }
        channelingRiskBanner.visibility = if (showRisk) View.VISIBLE else View.GONE
        if (showRisk) {
            channelingRiskBanner.text = getString(R.string.sequence_availability_risky)
            (channelingRiskBanner.layoutParams as? LinearLayout.LayoutParams)?.topMargin = if (showSlot) dp(6) else 0
        }
        detailStatusBanner.visibility = if (showSlot || showRisk) View.VISIBLE else View.GONE
    }

    private fun showBrowser() {
        collection.detailRequested = false
        unregisterDetailBack()
    }

    private fun registerDetailBack() {
        // MainActivity dispatches Back to the currently visible Fragment.
    }

    private fun unregisterDetailBack() {
        // No Activity-level callback survives a tab switch.
    }

    fun consumeBack():Boolean {
        if (compact && detailPanel.visibility == View.VISIBLE) {showBrowser();return true}
        return false
    }

    override fun onDestroy() {
        unregisterDetailBack()
        super.onDestroy()
    }

    internal fun openAiCurveReference(reference: AiCurveCard) {
        val item = library.find(reference.id)?.takeIf { reference.matches(it) }
        if (item == null) {
            AlertDialog.Builder(requireContext()).setMessage(if (resources.configuration.locales[0].language == "zh")
                "来源曲线不存在或已变化，请返回聊天重新获取。" else "The source curve is missing or changed. Return to chat and request it again.")
                .setPositiveButton(android.R.string.ok, null).let(::showTransient)
            return
        }
        revealForBrowse?.invoke(item) ?: show(item) // Preview only: no selection preferences, editor or machine action.
    }

    private fun show(item: CurveLibraryItem) {
        renderPreview(item, requested = true, resetDetailScroll = true)
    }

    private fun renderPreview(item: CurveLibraryItem, requested: Boolean, resetDetailScroll: Boolean) {
        // Changing the preview must not move the independent library viewport.
        val viewport = curveList.onSaveInstanceState()
        if (lastAssignedCurveId != null && lastAssignedCurveId != item.id) {
            lastAssignedCurveId = null
            lastAssignedSlot = null
        }
        selected = item
        recipePlan.present(item)
        val preview = CurveStageParameters.preview(item)
        val draft = item.customDocument
        val sequence = item.sequenceDocument
        previewMetrics.present(item)
        usageDetails.text = host.curveUsageText(item.id)
        if (productStyle.studio) {
            detailIdentity.visibility = View.GONE
            previewMetrics.visibility = View.GONE
        } else {
            usageDetails.visibility = View.VISIBLE
            previewMetrics.visibility = View.VISIBLE
        }
        val hasPressureSchematic = preview.stages.isNotEmpty() || sequence != null
        val continuousDetail = TaskLayoutPolicy.continuousCurveDetail(
            resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT,
            resources.configuration.smallestScreenWidthDp,
        )
        shortPreview = false
        if (continuousDetail) {
            detailScroll.visibility = View.VISIBLE
            recipePlan.visibility = if (hasPressureSchematic) View.VISIBLE else View.GONE
            previewFallback.visibility = if (hasPressureSchematic) View.GONE else View.VISIBLE
            previewFallbackScroll.visibility = View.GONE
            previewSpacer.visibility = View.GONE
        } else {
            detailScroll.visibility = if (hasPressureSchematic) View.VISIBLE else View.GONE
            recipePlan.visibility = View.VISIBLE
            previewFallbackScroll.visibility = if (hasPressureSchematic) View.GONE else View.VISIBLE
            previewSpacer.visibility = if (hasPressureSchematic) View.GONE else View.VISIBLE
        }
        previewFallbackScroll.layoutParams = LinearLayout.LayoutParams(-1, -2)
        previewFallback.text = previewFallbackText(preview)
        stageCaption.visibility = View.GONE
        stageCaption.text = getString(when {
            preview.mixed -> R.string.curve_control_caption_mixed
            preview.hasFlow -> R.string.curve_control_caption_flow
            else -> R.string.profiles_stage_caption
        })
        stageHeading.text = getString(if (preview.hasFlow) R.string.curve_stage_caption
            else R.string.curve_library_stage_heading)
        collection.detailRequested = requested
        if (resetDetailScroll) detailScroll.scrollTo(0, 0)
        val canStart = library.canStart(item)
        detailTitle.text = item.name
        detailCategory.text = when {
            sequence != null -> "${CurveSequencePresentation.modeLabel(host, sequence)} · " +
                getString(if (sequence.isPreset) R.string.sequence_source_builtin else R.string.sequence_source_local)
            draft?.isAdvancedMode == true -> getString(R.string.advanced_mode_label)
            draft != null -> getString(R.string.profiles_category)
            else -> CurveCategoryFilter.display(host, item.category)
        }
        baseAvailabilityText = when {
            sequence != null -> getString(
                if (sequence.hasHighPressureChannelingRisk) R.string.sequence_availability_risky
                else R.string.sequence_availability_ready
            )
            draft != null -> host.profileExecutionSummary(draft)
            canStart -> getString(R.string.curve_verified)
            else -> getString(R.string.curve_unavailable)
        }
        updateAvailabilityFeedback()
        val copyable = if (sequence == null) runCatching { CustomCurveDocument.fromLibraryItem(item) }.getOrNull() else null
        editDraft.text = getString(
            if ((draft != null && !draft.isBuiltInPreset) || sequence?.isUserEditable == true) R.string.profiles_edit
            else R.string.profiles_edit_copy
        )
        editDraft.visibility = View.VISIBLE
        editDraft.isEnabled = if (sequence != null) {
            (application as MobileApplication).curveSequencesResult.isSuccess
        } else {
            (application as MobileApplication).customCurvesResult.isSuccess && copyable?.isEditable == true
        }
        shareParameters.visibility = View.VISIBLE
        shareParameters.isEnabled = copyable != null || sequence != null
        directEdit.contentDescription = editDraft.text
        directEdit.tooltipText = editDraft.text
        directEdit.isEnabled = editDraft.isEnabled
        directShare.isEnabled = shareParameters.isEnabled
        availability.setTextColor(
            if (sequence?.hasHighPressureChannelingRisk == true) getColor(R.color.mobile_danger)
            else if (canStart) productStyle.accent else productStyle.muted
        )
        availability.visibility = View.VISIBLE
        detailActions.visibility = View.VISIBLE
        select.isEnabled = canStart
        select.visibility = View.VISIBLE
        parameterShortcut.visibility = View.VISIBLE
        select.text = if (canStart) getString(R.string.curve_use) else getString(R.string.curve_cannot_start)
        assignPreset.visibility = if (item.factoryCurve != null || item.customDocument != null || sequence != null) View.VISIBLE else View.GONE
        assignPreset.isEnabled = PresetSlots.canAssign(item, library)
        setLeverRecipe.visibility = if (canStart && sequence == null) View.VISIBLE else View.GONE
        setLeverRecipe.isEnabled = canStart && sequence == null
        setLeverRecipe.alpha = if (item.isAdvancedCurve) 0.42f else 1f
        setLeverRecipe.contentDescription = getString(
            if (item.isAdvancedCurve) R.string.advanced_lever_blocked_title else R.string.lever_set_title,
        )
        adapter.notifyDataSetChanged()
        viewport?.let { curveList.onRestoreInstanceState(it) }
        lastRenderedFingerprint = currentResumeFingerprint()
    }

    /** Original actions and capability gates remain on stable buttons; menus only expose them. */
    private fun showActions(anchor: View, actions: List<Button>) {
        val visible = actions.filter { it.visibility != View.GONE }
        transientDialogs += AppDialog.choices(host, getString(R.string.task_tools), visible.map {
            when (it.tag) {
                "product/curve-library/new" -> getString(R.string.profiles_new)
                "product/curve-library/new-sequence" -> getString(R.string.sequence_new_action)
                else -> it.text
            }
        }) { index ->
            visible.getOrNull(index)?.takeIf { it.isEnabled }?.performClick()
        }
    }

    private fun updatePreviewSpace(width: Int, height: Int) {
        val item = selected ?: return
        if (!::recipePlan.isInitialized) return
        val preview = CurveStageParameters.preview(item)
        val hasPressure = preview.stages.isNotEmpty() || item.sequenceDocument != null
        val natural = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val portraitDetail = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        val continuousDetail = TaskLayoutPolicy.continuousCurveDetail(
            portraitDetail,
            resources.configuration.smallestScreenWidthDp,
        )
        val directWidth = dp(48) * (5 + if (compact) 1 else 0)
        val direct = true
        directEdit.visibility = View.VISIBLE
        directShare.visibility = View.VISIBLE
        if (continuousDetail) {
            shortPreview = false
            detailTitle.visibility = if (productStyle.studio) View.GONE else View.VISIBLE
            detailIdentity.visibility = if (productStyle.studio) View.GONE else View.VISIBLE
            previewMetrics.visibility = if (productStyle.studio) View.GONE else View.VISIBLE
            detailScroll.visibility = View.VISIBLE
            recipePlan.visibility = if (hasPressure) View.VISIBLE else View.GONE
            previewFallback.visibility = if (hasPressure) View.GONE else View.VISIBLE
            previewFallback.text = previewFallbackText(preview)
            previewFallbackScroll.visibility = View.GONE
            previewSpacer.visibility = View.GONE
            stageCaption.visibility = View.GONE; stageHeading.visibility = View.GONE
            productLayoutEvidence
                .put(if (portraitDetail) "portraitContinuousDetail" else "phoneLandscapeContinuousDetail", true)
                .put("shortPreview", false)
            return
        }
        val exactWidth = View.MeasureSpec.makeMeasureSpec(width.coerceAtLeast(0), View.MeasureSpec.EXACTLY)
        val naturalHeight = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        fun naturalHeightOf(child: View): Int {
            child.measure(exactWidth, naturalHeight)
            val params = child.layoutParams as LinearLayout.LayoutParams
            return child.measuredHeight + params.topMargin + params.bottomMargin
        }
        // Measure the full normal presentation, even when its metadata is currently in fallback.
        // Otherwise hiding metadata would make the next measure flip back into a too-short plot.
        val actionHeight = naturalHeightOf(detailToolbar) + naturalHeightOf(selectionDock)
        val metadataHeight = if (productStyle.studio) 0
            else listOf(detailIdentity, previewMetrics).sumOf(::naturalHeightOf) + if (portraitDetail) naturalHeightOf(detailTitle) else 0
        val contentMinimum = if (hasPressure) dp(160) + dp(8)
            else {
                rawReasonMeasure.measure(exactWidth, naturalHeight)
                rawReasonMeasure.measuredHeight
            }
        shortPreview = height - detailPanel.paddingTop - detailPanel.paddingBottom - actionHeight - metadataHeight < contentMinimum
        productLayoutEvidence.put("availableWidthPx", width).put("availableHeightPx", height)
            .put("toolbarNaturalWidthPx", directWidth).put("directActions", direct)
            .put("actionNaturalHeightPx", actionHeight).put("metadataNaturalHeightPx", metadataHeight)
            .put("contentMinimumPx", contentMinimum).put("shortPreview", shortPreview)
        listOf(detailIdentity, previewMetrics).forEach {
            it.visibility = if (shortPreview || productStyle.studio) View.GONE else View.VISIBLE
        }
        updateAvailabilityFeedback()
        stageCaption.visibility = View.GONE
        stageHeading.visibility = View.GONE
        detailScroll.visibility = if (hasPressure && !shortPreview) View.VISIBLE else View.GONE
        val fallback = shortPreview || !hasPressure
        previewFallbackScroll.visibility = if (fallback) View.VISIBLE else View.GONE
        availability.accessibilityLiveRegion = if (shortPreview) View.ACCESSIBILITY_LIVE_REGION_NONE else View.ACCESSIBILITY_LIVE_REGION_POLITE
        previewFallback.accessibilityLiveRegion = if (shortPreview) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        val fallbackHeight = if (shortPreview) 0 else -2
        val fallbackWeight = if (shortPreview) 1f else 0f
        val currentParams = previewFallbackScroll.layoutParams as LinearLayout.LayoutParams
        if (currentParams.height != fallbackHeight || currentParams.weight != fallbackWeight)
            previewFallbackScroll.layoutParams = LinearLayout.LayoutParams(-1, fallbackHeight, fallbackWeight)
        previewSpacer.visibility = if (!hasPressure && !shortPreview) View.VISIBLE else View.GONE
        val fallbackText = if (shortPreview) listOf(
            item.name, detailCategory.text.toString(), usageDetails.text.toString(),
            previewMetrics.contentDescription.toString(), availability.text.toString(),
            if (hasPressure) getString(R.string.curve_plan_title) else previewFallbackText(preview),
            when {
                item.advancedProfile != null -> {
                    val adv = requireNotNull(item.advancedProfile)
                    val summary = adv.stages.mapIndexed { index, st ->
                        val isLast = index == adv.stages.lastIndex
                        val actionStr = when (st.action) {
                            AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT ->
                                "${getString(R.string.advanced_action_pressure_const)} ${CurveDraftNumber.format(st.targetTenths, 1)} bar"
                            AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW ->
                                "${getString(R.string.advanced_action_pressure_follow)} ${CurveDraftNumber.format(st.targetTenths, 1)} bar"
                            AdvancedCurveProfile.StageAction.FLOW ->
                                "${getString(R.string.advanced_action_flow)} ${CurveDraftNumber.format(st.targetTenths, 1)} mL/s"
                            AdvancedCurveProfile.StageAction.BLOOM ->
                                getString(R.string.advanced_action_bloom)
                        }
                        val exitStr = when (st.exitType) {
                            AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                                val wText = "${CurveDraftNumber.format(st.exitValue, 2)} g"
                                if (isLast) getString(R.string.advanced_exit_weight_stop, wText)
                                else getString(R.string.advanced_exit_weight_cut, wText)
                            }
                            AdvancedCurveProfile.ExitConditionType.TIME ->
                                getString(R.string.advanced_exit_time_cut, st.exitValue)
                            AdvancedCurveProfile.ExitConditionType.WATER ->
                                getString(R.string.advanced_exit_water_cut, "${CurveDraftNumber.format(st.exitValue, 1)} mL")
                        }
                        val title = if (st.name.isNotBlank()) " (${st.name})" else ""
                        getString(R.string.advanced_details_stage_line, index + 1, title, actionStr, exitStr, "")
                    }.joinToString("; ")
                    getString(R.string.curve_control_short_preview, summary)
                }
                hasPressure -> getString(if (preview.hasFlow) R.string.curve_control_short_preview
                    else R.string.task_curve_library_short_preview,
                    preview.stages.mapIndexed { index, stage ->
                        val water = CurveRecipePlan.from(item).stageWaterTenthsMl.getOrNull(index)
                        stageDescription(index, stage) + " · " + getString(R.string.curve_plan_stage_water) + " " +
                            (water?.let { if (it % 10 == 0) "${it / 10} mL" else String.format(java.util.Locale.ROOT, "%.1f mL", it / 10.0) } ?: "—")
                    }.joinToString("; "))
                else -> ""
            },
        ).filter { it.isNotBlank() }.joinToString("\n\n") else previewFallbackText(preview)
        if (previewFallback.text.toString() != fallbackText) previewFallback.text = fallbackText
    }

    private fun showParameterDetails() {
        val item = selected ?: return
        val assignedSlot = lastAssignedSlot?.takeIf { lastAssignedCurveId == item.id }
        libraryDialogs.show(host, CurveLibraryDialogState.Kind.PARAMETERS, item, library, assignedSlot, ::onSlotAssigned)
    }

    private fun refreshList() {
        if (!::adapter.isInitialized || !::search.isInitialized) return
        sharedSparklineScale = CurveStageParameters.SharedScale.from(library.items)
        val viewport = curveList.onSaveInstanceState()
        val filtered = CurveSearch.filter(library.items, category, search.text.toString(), customOnly)
        val ledger = (application as MobileApplication).curveUsageResult.getOrNull()
        visibleItems = if (ledger == null) filtered else CurveOrdering.sort(filtered, sortMode, ledger)
        usageCounts = ledger?.let { usage -> visibleItems.associate { it.id to usage.stats(it.id).count } } ?: emptyMap()
        adapter.clear()
        adapter.addAll(visibleItems.map { it.id })
        viewport?.let { curveList.onRestoreInstanceState(it) }
        if (selected != null && selected !in visibleItems) {
            clearAssignmentFeedback()
            selected = null
            collection.detailRequested = false
            detailActions.visibility = View.GONE
            directEdit.visibility = View.GONE
            directShare.visibility = View.GONE
            setLeverRecipe.visibility = View.GONE
            detailScroll.visibility = View.GONE
            previewFallbackScroll.visibility = View.GONE
            previewSpacer.visibility = View.GONE
            stageCaption.visibility = View.GONE
            detailTitle.text = getString(R.string.curve_detail_initial)
            detailTitle.visibility = View.VISIBLE
            detailIdentity.visibility = View.VISIBLE
            detailCategory.visibility = View.VISIBLE
            detailCategory.text = getString(R.string.curve_detail_hint)
            usageDetails.text = ""
            usageDetails.visibility = View.GONE
            previewMetrics.visibility = View.GONE
            availability.visibility = View.GONE
            select.isEnabled = false
            select.visibility = View.GONE
            parameterShortcut.visibility = View.GONE
            assignPreset.isEnabled = false
            assignPreset.visibility = View.GONE
            setLeverRecipe.visibility = View.GONE
            editDraft.visibility = View.GONE
            shareParameters.visibility = View.GONE
        }
        if (::detailPanel.isInitialized && ::collection.isInitialized) {
            lastRenderedFingerprint = currentResumeFingerprint()
        }
    }
    private fun stageDescription(index: Int, stage: CurveStageParameters.Stage): String {
        val value = when (stage.unit) {
            CurveStageParameters.Unit.PRESSURE_BAR -> String.format(java.util.Locale.ROOT, "%.1f bar", stage.target / 10.0)
            CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> String.format(java.util.Locale.ROOT, "%.1f mL/s", stage.target / 10.0)
            CurveStageParameters.Unit.RAW_UNKNOWN -> "${stage.target} · ${getString(R.string.curve_control_mode_raw)}"
        }
        return getString(R.string.profiles_stage, index + 1) + "：" + value
    }
    private fun previewFallbackText(preview: CurveStageParameters.Preview): String =
        if (preview.stages.isEmpty()) getString(R.string.task_curve_library_no_pressure)
        else if (!preview.renderable) getString(if (preview.stages.any {
            it.unit == CurveStageParameters.Unit.RAW_UNKNOWN
        }) R.string.curve_control_mode_raw else R.string.task_curve_library_no_pressure) + "\n" +
            preview.stages.mapIndexed(::stageDescription).joinToString("\n")
        else getString(R.string.task_curve_library_no_pressure)
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putParcelable("listState", curveList.onSaveInstanceState())
        outState.putString("selected", selected?.id)
        outState.putString("category", category.name)
        outState.putString("query", search.text.toString())
        outState.putBoolean("detailRequested", collection.detailRequested)
        if (!isHidden) libraryDialogs.save(outState)
        super.onSaveInstanceState(outState)
    }
    private fun dp(value: Int) = HoyiUi.dp(host, value)
}
