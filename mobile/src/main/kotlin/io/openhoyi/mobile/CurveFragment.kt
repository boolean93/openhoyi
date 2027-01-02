package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Collections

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
    private fun trackTransient(dialog: AlertDialog): AlertDialog {
        transientDialogs += dialog
        return dialog
    }
    private val host get() = requireActivity() as MainActivity
    private val application get() = host.application
    private val mobileApp get() = application as MobileApplication
    private fun getColor(id: Int) = requireContext().getColor(id)
    private fun getSharedPreferences(name: String, mode: Int) = host.getSharedPreferences(name, mode)
    private val MODE_PRIVATE = android.content.Context.MODE_PRIVATE
    private val library get() = mobileApp.curves
    private val groupStore get() = mobileApp.curveGroupsResult.getOrNull()

    private lateinit var productStyle: TaskProductVisualStyle
    private var darkTheme = false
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
    private lateinit var detailGroupButton: Button
    private lateinit var editDraft: Button
    private lateinit var shareParameters: Button
    private lateinit var curveList: RecyclerView
    private lateinit var curveAdapter: UiController.CurveListAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper
    private lateinit var search: EditText
    private lateinit var searchClear: TextView
    private lateinit var searchTools: LinearLayout
    private lateinit var filterBar: LinearLayout
    private lateinit var filterScroll: HorizontalScrollView
    private lateinit var filterRow: LinearLayout
    private lateinit var filterTrigger: Button
    private lateinit var activeFilterScroll: HorizontalScrollView
    private lateinit var activeFilterRow: LinearLayout
    private lateinit var batchHeader: LinearLayout
    private lateinit var batchHeaderTitle: TextView
    private lateinit var batchHeaderHint: TextView
    private lateinit var batchDock: LinearLayout
    private lateinit var batchSelectedText: TextView
    private lateinit var batchAddBtn: Button
    private lateinit var batchRemoveBtn: Button
    private lateinit var emptyContainer: LinearLayout
    private lateinit var emptyTitle: TextView
    private lateinit var emptySubtitle: TextView
    private lateinit var emptyAction: Button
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
    private val rawReasonMeasure by lazy {
        TextView(host).apply {
            productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
            text = getString(R.string.task_curve_library_no_pressure)
        }
    }
    private var compact = false

    // Orthogonal filter/group/sort state + mirrored legacy fields for test/reflection compatibility.
    private var filterState = CurveLibraryFilterState()
    private var category = CurveCategoryFilter.ALL
    private var sortMode = CurveSortMode.RECENT
    private var customOnly = false

    private var batchMode = false
    private val batchSelectedIds = linkedSetOf<String>()

    private var visibleItems = mutableListOf<CurveLibraryItem>()
    private var usageCounts: Map<String, Long> = emptyMap()
    private var slotLabelsByCurveId: Map<String, String> = emptyMap()
    private var selected: CurveLibraryItem? = null
    private var lastAssignedCurveId: String? = null
    private var lastAssignedSlot: Int? = null
    private var baseAvailabilityText = ""
    private lateinit var selectionDock: TaskActionDock
    private var lastRenderedFingerprint: TabRenderFingerprint.CurveTab? = null
    private val ui = UiController()

    // Thin Fragment lifecycle & reflection entrypoints delegating to non-Fragment UiController
    // so androidx.fragment.lint.UnsafeFragmentLifecycleObserverDetector avoids O(2^n) call-graph walks.
    override fun onCreateView(
        inflater: android.view.LayoutInflater,
        container: android.view.ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = ui.createView(savedInstanceState)

    override fun onResume() {
        super.onResume()
        ui.onResume()
    }

    override fun onPause() {
        ui.onPause()
        super.onPause()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        ui.onHiddenChanged(hidden)
    }

    override fun onDestroyView() {
        ui.onDestroyView()
        super.onDestroyView()
    }

    override fun onDestroy() {
        ui.unregisterDetailBack()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        ui.onSaveInstanceState(outState)
        super.onSaveInstanceState(outState)
    }

    fun consumeBack(): Boolean = ui.consumeBack()

    internal fun openAiCurveReference(reference: AiCurveCard) = ui.openAiCurveReference(reference)

    // Retained on CurveFragment for existing androidTest reflection hooks.
    private fun updateFilterState(next: CurveLibraryFilterState, persist: Boolean = true) =
        ui.updateFilterState(next, persist)

    private fun show(item: CurveLibraryItem) = ui.show(item)

    private class CurveRowHolder(
        val row: LinearLayout,
        val batchCheck: View,
        val cover: MorandiCoverBadgeView,
        val title: TextView,
        val slotBadge: TextView,
        val usage: TextView,
        val subtitle: TextView,
        val chevron: HomeVisualIcon,
        val dragHandle: TextView,
    ) : RecyclerView.ViewHolder(row)

    private inner class UiController {
    private fun leverToolbarLabel(): String {
        val locale = resources.configuration.locales[0]
        val traditional = locale.language == "zh" &&
            (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO"))
        return getString(if (traditional) R.string.lever_toolbar_label_traditional else R.string.lever_toolbar_label)
    }

    private fun iconOnly(button: Button, kind: String, label: CharSequence, sizeDp: Int = 20) {
        productStyle.button(button)
        button.text = ""
        button.contentDescription = label
        button.tooltipText = label
        val pad = dp((48 - sizeDp) / 2)
        button.setPadding(pad, pad, pad, pad)
        button.compoundDrawablePadding = 0
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(
            HomeVisualIcon.drawable(
                button.context,
                kind,
                button.currentTextColor,
                currentTint = { button.currentTextColor },
                strokeDp = 1.7f,
                sizeDp = sizeDp,
            ),
            null,
            null,
            null,
        )
        button.minimumWidth = dp(48)
        button.minWidth = dp(48)
        button.minimumHeight = dp(48)
        button.minHeight = dp(48)
    }

    private fun syncLegacyStateFields() {
        category = filterState.legacyCategory()
        sortMode = filterState.effectiveSort
        customOnly = filterState.source == CurveSourceFilter.CUSTOM
    }

    fun updateFilterState(next: CurveLibraryFilterState, persist: Boolean = true) {
        val validIds = groupStore?.groups()?.mapTo(hashSetOf()) { it.id } ?: emptySet()
        val sanitized = next.validateGroupExists(validIds)
        filterState = sanitized
        syncLegacyStateFields()
        if (persist) {
            filterState.saveTo(getSharedPreferences("curves", MODE_PRIVATE))
        }
        rebuildRailChips()
        updateFilterTrigger()
        rebuildActiveFilterStrip()
        refreshList()
    }

    fun createView(savedInstanceState: Bundle?): View {
        libraryDialogs.read(savedInstanceState)
        productStyle = TaskProductVisualStyle(host)
        darkTheme = DefaultBeanUi.isDarkTheme(host)

        val validGroupIds = groupStore?.groups()?.mapTo(hashSetOf()) { it.id } ?: emptySet()
        filterState = CurveLibraryFilterState.restoreFrom(getSharedPreferences("curves", MODE_PRIVATE), validGroupIds)
        syncLegacyStateFields()

        // Initializes migration of existing positively observed shots, not selection events.
        runCatching { mobileApp.history }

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
        browserPane.tag = "product/curve-library/browser"
        detailPanel.tag = "product/curve-library/detail"
        val browserTools = Any()
        val shieldRadius = dp(12)
        fun View.protectBrowserTools() = protectRoundedBackdropContent(
            productStyle.surface,
            shieldRadius,
            group = browserTools,
            photoFill = wallpaperTint(productStyle.surface),
        )
        if (!productStyle.studio) collection.foreground = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply {
                color = productStyle.border
                strokeWidth = resources.displayMetrics.density
            }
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
        detailPane.protectRoundedBackdropContent(
            productStyle.surface,
            shieldRadius,
            photoFill = wallpaperTint(productStyle.surface),
            photoOnly = true,
        )

        // Detail toolbar: wraps whole 48dp targets, never hides direct actions.
        detailToolbar = object : LinearLayout(host) {
            private val positions = mutableMapOf<View, android.graphics.Rect>()
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = MeasureSpec.getSize(widthMeasureSpec)
                val children = (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }
                val title = children.firstOrNull { it.tag == "full-text-details" }
                val actionWidths = children.filter { it !== title }.associateWith { child ->
                    if (child.tag == "curve-set-lever-recipe" ||
                        child.tag == "curve-assign-slot" ||
                        child.tag == "curve-add-to-group"
                    ) {
                        child.measure(
                            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                            MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.EXACTLY),
                        )
                        maxOf(dp(48), child.measuredWidth)
                    } else dp(48)
                }
                val iconsWidth = actionWidths.values.sum()
                val titleWidth = (available - iconsWidth).takeIf { it >= dp(120) } ?: available
                var x = 0
                var y = 0
                var rowHeight = 0
                positions.clear()
                children.forEach { child ->
                    val w = if (child === title) titleWidth else actionWidths.getValue(child)
                    child.measure(
                        MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(
                            if (child === title) 0 else dp(48),
                            if (child === title) MeasureSpec.UNSPECIFIED else MeasureSpec.EXACTLY,
                        ),
                    )
                    if (x > 0 && x + w > available) {
                        y += rowHeight
                        x = 0
                        rowHeight = 0
                    }
                    positions[child] = android.graphics.Rect(x, y, x + w, y + child.measuredHeight)
                    x += w
                    rowHeight = maxOf(rowHeight, child.measuredHeight)
                }
                setMeasuredDimension(available, y + rowHeight)
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                positions.forEach { (child, rect) ->
                    if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                        child.layout(width - rect.right, rect.top, width - rect.left, rect.bottom)
                    } else {
                        child.layout(rect.left, rect.top, rect.right, rect.bottom)
                    }
                }
            }
        }.apply {
            isBaselineAligned = false
            protectRoundedBackdropContent(productStyle.surface, shieldRadius)
        }
        detailPanel.addView(detailToolbar, LinearLayout.LayoutParams(-1, -2))
        detailBack = HoyiUi.button(host, detailToolbar, getString(R.string.curve_back)) {
            if (!host.returnToAiCurveChat()) showBrowser()
        }.apply {
            iconOnly(this, "back", getString(R.string.curve_back))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        collection.onPresentationChanged = { twoPane, detailVisible ->
            compact = !twoPane
            detailBack.visibility = if (compact) View.VISIBLE else View.GONE
            if (compact && detailVisible) registerDetailBack() else unregisterDetailBack()
        }

        // ---- Browser Batch Header (shown only in batch organize mode) ----
        batchHeader = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            visibility = View.GONE
            setPadding(dp(4), dp(2), dp(4), dp(4))
            protectBrowserTools()
        }
        val batchTitleCol = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        batchHeaderTitle = productStyle.text("", TaskProductVisualStyle.action)
        batchHeaderHint = productStyle.text("", TaskProductVisualStyle.Type(12, 400, 18), secondary = true)
        batchTitleCol.addView(batchHeaderTitle, LinearLayout.LayoutParams(-1, -2))
        batchTitleCol.addView(batchHeaderHint, LinearLayout.LayoutParams(-1, -2))
        batchHeader.addView(batchTitleCol, LinearLayout.LayoutParams(0, -2, 1f))
        val batchDoneBtn = Button(host).apply {
            text = getString(R.string.curve_batch_done)
            tag = "product/curve-library/batch-done"
            productStyle.button(this, primary = true)
            minHeight = dp(48)
            minimumHeight = dp(48)
            OpticalTextCentering.refineExistingPillPadding(this)
            setOnClickListener { exitBatchMode() }
        }
        batchHeader.addView(batchDoneBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        browser.addView(batchHeader, LinearLayout.LayoutParams(-1, -2))

        // ---- Row 1: Search pill + 3 compact zero-duplicate action icons (zero wrap at 320dp) ----
        searchTools = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            protectBrowserTools()
        }
        browser.addView(searchTools, LinearLayout.LayoutParams(-1, -2))

        val searchBox = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            minimumHeight = dp(48)
            background = if (productStyle.studio) {
                productStyle.shape(productStyle.surface, outline = false, radius = 999)
            } else {
                productStyle.shape(productStyle.surface, outline = true, radius = 10)
            }
            setPaddingRelative(dp(12), 0, dp(4), 0)
        }
        search = EditText(host).apply {
            hint = getString(R.string.curve_search_hint_extended)
            contentDescription = getString(R.string.curve_search_hint_extended) + " · " + getString(R.string.profiles_name)
            setSingleLine(true)
            TaskProductFormStyle(host).input(this, "curve-library", "search")
            background = null
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPaddingRelative(0, dp(6), dp(4), dp(6))
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                HomeVisualIcon.drawable(host, "search", productStyle.muted, sizeDp = 18),
                null,
                null,
                null,
            )
            compoundDrawablePadding = dp(6)
        }
        searchClear = TextView(host).apply {
            text = "×"
            tag = "product/curve-library/search-clear"
            contentDescription = getString(R.string.curve_search_clear_desc)
            productStyle.apply(this, TaskProductVisualStyle.Type(16, 500, 20), true)
            gravity = Gravity.CENTER
            minWidth = dp(40)
            minimumWidth = dp(40)
            minHeight = dp(48)
            minimumHeight = dp(48)
            OpticalTextCentering.refineExistingPillPadding(this)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            background = RippleDrawable(
                ColorStateList.valueOf(productStyle.selected),
                null,
                productStyle.shape(Color.WHITE, radius = 999),
            )
            setOnClickListener { search.setText("") }
        }
        searchBox.addView(search, LinearLayout.LayoutParams(0, -2, 1f))
        searchBox.addView(searchClear, LinearLayout.LayoutParams(-2, dp(48)))
        searchTools.addView(searchBox, LinearLayout.LayoutParams(0, -2, 1f))

        val customAvailable = mobileApp.customCurvesResult.isSuccess
        val sequencesAvailable = mobileApp.curveSequencesResult.isSuccess

        // + Unified Create menu (New Curve / New Sequence / Import Curve / New Group)
        HoyiUi.button(host, searchTools, getString(R.string.curve_new_short)) {
            showUnifiedCreateMenu(customAvailable, sequencesAvailable)
        }.apply {
            iconOnly(this, "new", getString(R.string.curve_create_menu_title))
            tag = "product/curve-library/new"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(2) }
        }

        // AI quick entry
        HoyiUi.button(host, searchTools, getString(R.string.ai_quick_entry)) {
            startActivity(Intent(host, AiChatActivity::class.java))
        }.apply {
            iconOnly(this, "spark", getString(R.string.ai_quick_entry))
            tag = "product/curve-library/ai-entry"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(2) }
        }

        // ··· Library Manage menu (Manage Groups / Batch Organize / Legacy Curves)
        HoyiUi.button(host, searchTools, getString(R.string.task_curve_library_manage)) {
            showLibraryManageMenu()
        }.apply {
            iconOnly(this, "more", getString(R.string.curve_manage_menu_title))
            tag = "curve-library-management"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(2) }
        }

        if (!customAvailable) {
            HoyiUi.label(host, browser, getString(R.string.profiles_unavailable), 14, muted = true).apply {
                productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
                protectBrowserTools()
            }
        }
        if (mobileApp.curveUsageResult.isFailure) {
            HoyiUi.label(host, browser, getString(R.string.curve_usage_unavailable), 14, muted = true).apply {
                productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
                protectBrowserTools()
            }
        }

        // ---- Row 2: Two-tier monochrome horizontal rail + single Filter trigger ----
        filterScroll = HorizontalScrollView(host).apply {
            isHorizontalScrollBarEnabled = false
            tag = "product/curve-library/filter"
        }
        filterRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        filterScroll.addView(filterRow)

        filterTrigger = Button(host).apply {
            tag = "product/curve-library/sort"
            isAllCaps = false
            setSingleLine(true)
            gravity = Gravity.CENTER
            minHeight = dp(if (productStyle.studio) 38 else 44)
            minimumHeight = dp(if (productStyle.studio) 38 else 44)
            minWidth = dp(48)
            minimumWidth = dp(48)
            elevation = 0f
            stateListAnimator = null
            backgroundTintList = null
            fontFeatureSettings = "tnum"
            setOnClickListener { openLiveFilterSheet() }
        }

        filterBar = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            protectBrowserTools()
            addView(filterScroll, LinearLayout.LayoutParams(0, -2, 1f))
            addView(filterTrigger, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        browser.addView(filterBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // ---- Row 2.5: Active combo filter tag strip (0 height when no combo filter) ----
        activeFilterRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        activeFilterScroll = HorizontalScrollView(host).apply {
            isHorizontalScrollBarEnabled = false
            tag = "product/curve-library/active-filters"
            visibility = View.GONE
            protectBrowserTools()
            addView(activeFilterRow)
        }
        browser.addView(activeFilterScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        rebuildRailChips()
        updateFilterTrigger()
        rebuildActiveFilterStrip()

        // ---- Main List: RecyclerView (STRICTLY NO mini sparklines!) ----
        curveAdapter = CurveListAdapter()
        val layoutManager = LinearLayoutManager(host)
        curveList = RecyclerView(host).apply {
            tag = "product/curve-library/results"
            this.layoutManager = layoutManager
            adapter = curveAdapter
            itemAnimator = null
            clipToPadding = false
            setPadding(dp(2), dp(2), dp(2), dp(4))
            // Unified translucent glass backdrop under photo wallpaper (no harsh opaque seam).
            protectRoundedBackdropContent(
                productStyle.surface,
                shieldRadius,
                clipContent = true,
                photoFill = wallpaperTint(productStyle.surface),
                photoContentEnd = {
                    val lastPos = layoutManager.findLastVisibleItemPosition()
                    val count = curveAdapter.itemCount
                    if (childCount > 0 && count > 0 && lastPos == count - 1) {
                        getChildAt(childCount - 1)
                    } else null
                },
            )
        }

        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0,
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                if (!batchMode || !filterState.inGroup) return false
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) return false
                Collections.swap(visibleItems, from, to)
                curveAdapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                val gid = filterState.activeGroupId ?: return
                val store = groupStore ?: return
                if (!batchMode) return
                runCatching {
                    store.reorderCurvesInGroup(gid, visibleItems.map { it.id })
                    if (filterState.effectiveSort != CurveSortMode.MANUAL) {
                        filterState = filterState.withSort(CurveSortMode.MANUAL)
                        syncLegacyStateFields()
                        filterState.saveTo(getSharedPreferences("curves", MODE_PRIVATE))
                    }
                }.onFailure { err ->
                    CurveGroupDialogs.showWriteFailure(host, err)
                    refreshList()
                }
            }
        })
        itemTouchHelper.attachToRecyclerView(curveList)

        val listHolder = FrameLayout(host)
        browser.addView(listHolder, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        listHolder.addView(curveList, FrameLayout.LayoutParams(-1, -1))

        // Smart empty state container
        emptyContainer = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            tag = "product/curve-library/empty"
            setPadding(dp(20), dp(24), dp(20), dp(24))
            protectRoundedBackdropContent(
                productStyle.surface,
                shieldRadius,
                photoFill = wallpaperTint(productStyle.surface),
            )
        }
        emptyTitle = productStyle.text(getString(R.string.curve_empty), TaskProductVisualStyle.body, secondary = false).apply {
            gravity = Gravity.CENTER
        }
        emptySubtitle = productStyle.text("", TaskProductVisualStyle.auxiliary, secondary = true).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        emptyAction = Button(host).apply {
            tag = "product/curve-library/empty-action"
            productStyle.button(this, primary = true)
            visibility = View.GONE
            OpticalTextCentering.refineExistingPillPadding(this)
        }
        emptyContainer.addView(emptyTitle, LinearLayout.LayoutParams(-1, -2))
        emptyContainer.addView(emptySubtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        emptyContainer.addView(emptyAction, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })
        listHolder.addView(emptyContainer, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        // Batch bottom action dock
        batchDock = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            visibility = View.GONE
            tag = "product/curve-library/batch-dock"
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = productStyle.shape(productStyle.surface, outline = true, radius = 14)
        }
        batchSelectedText = productStyle.text("", TaskProductVisualStyle.Type(13, 500, 18)).apply {
            fontFeatureSettings = "tnum"
        }
        batchAddBtn = Button(host).apply {
            text = getString(R.string.curve_add_to_group_action)
            productStyle.button(this, primary = true)
            minHeight = dp(48)
            minimumHeight = dp(48)
            OpticalTextCentering.refineExistingPillPadding(this)
            setOnClickListener { openBatchAddToGroups() }
        }
        batchRemoveBtn = Button(host).apply {
            text = getString(R.string.curve_batch_remove_from_group)
            productStyle.button(this, primary = false, outline = true)
            minHeight = dp(48)
            minimumHeight = dp(48)
            OpticalTextCentering.refineExistingPillPadding(this)
            setOnClickListener { performBatchRemoveFromCurrentGroup() }
        }
        batchDock.addView(batchSelectedText, LinearLayout.LayoutParams(0, -2, 1f))
        batchDock.addView(batchRemoveBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        batchDock.addView(batchAddBtn, LinearLayout.LayoutParams(-2, -2))
        browser.addView(batchDock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // ---- Detail Pane ----
        val portraitDetail = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        detailTitle = HoyiUi.label(
            host,
            if (portraitDetail) detailPane else detailToolbar,
            getString(R.string.curve_detail_initial),
            TaskVisualTokens.TITLE_SP,
            true,
        ).apply {
            productStyle.apply(this, TaskProductVisualStyle.title)
            if (productStyle.studio) visibility = if (portraitDetail) View.GONE else View.INVISIBLE
            layoutParams = if (portraitDetail) LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            else LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(16) }
            maxLines = if (portraitDetail) Int.MAX_VALUE else 2
            ellipsize = if (portraitDetail) null else TextUtils.TruncateAt.END
            tag = "full-text-details"
            if (portraitDetail) protectRoundedBackdropContent(productStyle.surface, shieldRadius, horizontalOutset = dp(4))
        }
        val identityFacts = LinearLayout(host).apply { isBaselineAligned = false }
        detailIdentity = object : LinearLayout(host) {
            init {
                isBaselineAligned = false
                tag = "product/curve-library/identity"
            }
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
                    width = if (inline) -2 else -1
                    marginStart = if (inline) dp(16) else 0
                    marginEnd = 0
                    topMargin = if (inline) 0 else dp(8)
                    resolveLayoutDirection(direction)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        detailIdentity.protectRoundedBackdropContent(productStyle.surface, shieldRadius)
        detailPane.addView(detailIdentity, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        detailIdentity.addView(identityFacts, LinearLayout.LayoutParams(-2, -2))
        detailCategory = HoyiUi.label(host, identityFacts, getString(R.string.curve_detail_hint), 14, muted = true)
            .apply { productStyle.apply(this, TaskProductVisualStyle.auxiliary, true) }
        usageDetails = productStyle.text(
            "",
            TaskProductVisualStyle.auxiliary,
            "product/curve-library/usage-count",
            true,
        ).apply { visibility = View.GONE }
        identityFacts.addView(usageDetails, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(16) })
        availability = HoyiUi.label(host, detailIdentity, "", 14, true).apply {
            productStyle.apply(this, TaskProductVisualStyle.auxiliary)
            tag = "product/curve-library/availability"
            visibility = View.GONE
        }
        previewMetrics = CurvePreviewMetrics(host, productStyle, waterSummary = true).apply {
            visibility = View.GONE
            tag = "curve-preview-metrics"
            protectRoundedBackdropContent(productStyle.surface, shieldRadius)
        }
        detailPane.addView(previewMetrics, LinearLayout.LayoutParams(-1, -2))
        stageHeading = HoyiUi.label(
            host,
            detailPane,
            getString(R.string.curve_library_stage_heading),
            TaskVisualTokens.SECTION_SP,
            true,
        ).apply {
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
        stageCaption = HoyiUi.label(host, detailPane, getString(R.string.curve_stage_caption), 14, muted = true).apply {
            productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        val secondary = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        shareParameters = HoyiUi.button(host, secondary, getString(R.string.profiles_share)) {
            selected?.let { startActivity(Intent(host, CurveShareActivity::class.java).putExtra(CurveShareActivity.CURVE_ID, it.id)) }
        }.apply { visibility = View.GONE }
        editDraft = HoyiUi.button(host, secondary, getString(R.string.profiles_edit_copy)) {
            selected?.let { item ->
                if (item.sequenceDocument != null) {
                    editor.launch(Intent(host, CurveSequenceEditorActivity::class.java).putExtra(CurveSequenceEditorActivity.SEQUENCE_ID, item.id))
                } else {
                    editor.launch(Intent(host, CurveEditorActivity::class.java).putExtra(CurveEditorActivity.CURVE_ID, item.id))
                }
            }
        }.apply { visibility = View.GONE }

        val parameterDetails = HoyiUi.button(host, secondary, getString(R.string.curve_plan_all_parameters)) { showParameterDetails() }

        directEdit = HoyiUi.button(host, detailToolbar, getString(R.string.profiles_edit)) { editDraft.performClick() }.apply {
            iconOnly(this, "edit", getString(R.string.profiles_edit))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) }
        }
        detailGroupButton = HoyiUi.button(host, detailToolbar, getString(R.string.curve_add_to_group_action)) {
            selected?.let(::openAddSingleCurveToGroups)
        }.apply {
            visibility = View.GONE
            tag = "curve-add-to-group"
            productStyle.button(this)
            productStyle.apply(this, TaskProductVisualStyle.Type(13, 500, 18))
            setSingleLine(true)
            includeFontPadding = false
            setPadding(dp(10), dp(8), dp(10), dp(8))
            OpticalTextCentering.refineExistingPillPadding(this)
            minimumWidth = dp(48)
            minWidth = dp(48)
            layoutParams = LinearLayout.LayoutParams(-2, dp(48))
        }
        directShare = HoyiUi.button(host, detailToolbar, getString(R.string.profiles_share)) { shareParameters.performClick() }.apply {
            iconOnly(this, "share", getString(R.string.profiles_share))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) }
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
            visibility = View.GONE
            tag = "curve-set-lever-recipe"
            productStyle.button(this)
            text = leverToolbarLabel()
            contentDescription = getString(R.string.lever_set_title)
            tooltipText = contentDescription
            productStyle.apply(this, TaskProductVisualStyle.Type(13, 500, 18))
            setSingleLine(true)
            includeFontPadding = false
            setPadding(dp(8), dp(8), dp(8), dp(8))
            OpticalTextCentering.refineExistingPillPadding(this)
            minimumWidth = dp(48)
            minWidth = dp(48)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        assignPreset = HoyiUi.button(host, detailToolbar, getString(R.string.curve_assign_slot)) {
            val item = selected?.takeIf { PresetSlots.canAssign(it, library) } ?: return@button
            libraryDialogs.show(host, CurveLibraryDialogState.Kind.SLOT_CHOOSER, item, library, onAssigned = ::onSlotAssigned)
        }.apply {
            isEnabled = false
            visibility = View.GONE
            productStyle.button(this)
            text = getString(R.string.slot_toolbar_label)
            contentDescription = getString(R.string.curve_assign_slot)
            tooltipText = contentDescription
            productStyle.apply(this, TaskProductVisualStyle.Type(13, 500, 18))
            setSingleLine(true)
            includeFontPadding = false
            setPadding(dp(8), dp(8), dp(8), dp(8))
            OpticalTextCentering.refineExistingPillPadding(this)
            minimumWidth = dp(48)
            minWidth = dp(48)
            tag = "curve-assign-slot"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        val deleteCurve = Button(host).apply {
            text = getString(R.string.curve_delete)
            tag = "curve-delete"
            setOnClickListener { selected?.let(deletionUi::confirm) }
        }
        // Deduplicated detail overflow menu: ONLY shown when curve has unique secondary action (Delete for user custom curves).
        detailActions = HoyiUi.button(host, detailToolbar, getString(R.string.task_curve_library_actions)) {
            val item = selected ?: return@button
            if (CurveTaxonomy.isUserCustom(item)) {
                deleteCurve.visibility = View.VISIBLE
                showActions(detailActions, listOf(deleteCurve))
            }
        }.apply {
            iconOnly(this, "more", getString(R.string.task_curve_library_actions))
            tag = "curve-detail-actions"
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) }
        }

        selectionDock = TaskActionDock(host, edgeInsetDp = 0, fullWidthContent = true).apply {
            tag = "product/curve-library/dock"
            setPadding(0, 0, 0, 0)
        }
        detailPane.addView(selectionDock, LinearLayout.LayoutParams(-1, -2))
        val footer = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        selectionDock.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        secondary.removeView(parameterDetails)
        parameterShortcut = parameterDetails.apply {
            productStyle.button(this, outline = productStyle.studio)
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true)
            tag = "product/curve-library/full-parameters"
            visibility = View.GONE
        }
        footer.addView(parameterShortcut, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        select = HoyiUi.button(host, footer, getString(R.string.curve_use), primary = true) {
            selected?.let { item -> host.useCurve(item.id, slot = 7) }
        }.apply {
            productStyle.button(this, primary = true)
            HomeVisualIcon.buttonIcon(this, "back", atEnd = true)
            keepOwnBackdropTreatment()
            tag = "product/curve-library/use"
            isEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }

        val phoneLandscapeDetail = !portraitDetail &&
            TaskLayoutPolicy.isPhone(resources.configuration.smallestScreenWidthDp)
        if (portraitDetail) {
            val continuous = detailScroll.getChildAt(0) as LinearLayout
            continuous.setPadding(dp(8), dp(16), dp(8), dp(16))
            listOf(detailTitle, detailIdentity, previewMetrics).forEachIndexed { index, view ->
                (view.parent as ViewGroup).removeView(view)
                continuous.addView(view, index, LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = dp(8) })
            }
            previewFallbackScroll.removeView(previewFallback)
            continuous.addView(previewFallback, 3, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            (parameterShortcut.parent as ViewGroup).removeView(parameterShortcut)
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
            listOf(detailIdentity, previewMetrics).forEachIndexed { index, view ->
                (view.parent as ViewGroup).removeView(view)
                continuous.addView(view, index, LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = dp(4) })
            }
            previewFallbackScroll.removeView(previewFallback)
            continuous.addView(previewFallback, 2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            (recipePlan.layoutParams as LinearLayout.LayoutParams).topMargin = dp(4)
        }

        collection.onDetailSpaceAvailable = { width, height -> updatePreviewSpace(width, height) }
        // IMPORTANT: Do NOT hide filterBar/activeFilterScroll when IME opens — users must always see active scope/filters while searching!
        collection.onImeVisibilityChanged = null

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchClear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                refreshList()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        search.setText(savedInstanceState?.getString("query").orEmpty())
        refreshList()

        savedInstanceState?.getParcelable<android.os.Parcelable>("listState")?.let {
            curveList.layoutManager?.onRestoreInstanceState(it)
        }
        val initialId = savedInstanceState?.getString("selected")
            ?: getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
        initialId?.let(library::find)?.takeIf { it in visibleItems }?.let { item ->
            val detailRequested = savedInstanceState?.getBoolean(
                "detailRequested",
                savedInstanceState.getBoolean("detailVisible"),
            ) == true
            renderPreview(item, detailRequested || libraryDialogs.hasRestoreFor(item), resetDetailScroll = true)
        }
        revealSavedCurve = reveal@{ id, useAfterSave ->
            val item = library.find(id)?.takeIf { it.customDocument != null || it.sequenceDocument != null } ?: return@reveal
            revealItemAndShow(item)
            if (useAfterSave && library.canStart(item)) {
                host.scheduleUseCurveFromResult(item.id, slot = 7)
            }
        }

        lastRenderedFingerprint = currentResumeFingerprint()
        return root
    }

    // ---- Row 1 Menus ----

    private fun showUnifiedCreateMenu(customAvailable: Boolean, sequencesAvailable: Boolean) {
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (customAvailable) {
            entries += getString(R.string.profiles_new) to {
                editor.launch(Intent(host, CurveEditorActivity::class.java))
            }
        }
        if (sequencesAvailable) {
            entries += getString(R.string.sequence_new_action) to {
                editor.launch(Intent(host, CurveSequenceEditorActivity::class.java))
            }
        }
        if (customAvailable) {
            entries += getString(R.string.profiles_import) to {
                editor.launch(Intent(host, CurveImportActivity::class.java))
            }
        }
        val store = groupStore
        if (store != null && store.groupCount() < CurveGroupStore.MAX_GROUPS) {
            entries += getString(R.string.curve_create_group_action) to {
                openCreateGroupDialog(selectAfterCreate = true)
            }
        }
        if (entries.isEmpty()) return
        trackTransient(
            AppDialog.choices(host, getString(R.string.curve_create_menu_title), entries.map { it.first }) { idx ->
                entries.getOrNull(idx)?.second?.invoke()
            },
        )
    }

    private fun showLibraryManageMenu() {
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        val store = groupStore
        if (store != null) {
            entries += getString(R.string.curve_manage_groups_action) to {
                openManageGroupsDialog()
            }
            entries += getString(R.string.curve_batch_organize_action) to {
                enterBatchMode()
            }
        }
        entries += getString(R.string.curve_legacy) to {
            startActivity(Intent(host, LegacyCurveActivity::class.java))
        }
        trackTransient(
            AppDialog.choices(host, getString(R.string.curve_manage_menu_title), entries.map { it.first }) { idx ->
                entries.getOrNull(idx)?.second?.invoke()
            },
        )
    }

    // ---- Row 2: Two-Tier Monochrome Horizontal Rail ----

    private fun rebuildRailChips() {
        if (!::filterRow.isInitialized) return
        filterRow.removeAllViews()
        val store = groupStore
        val groups = store?.groups().orEmpty()
        val activeShortcut = filterState.activeRailShortcut

        fun styleTier1Pill(pill: TextView, active: Boolean) {
            pill.isSelected = active
            if (productStyle.studio) {
                pill.setTextColor(if (active) productStyle.onPrimary else productStyle.ink)
                val shape = GradientDrawable().apply {
                    cornerRadius = dp(999).toFloat()
                    setColor(if (active) productStyle.primary else productStyle.surface)
                    if (!active) setStroke(dp(1).coerceAtLeast(1), productStyle.border)
                }
                pill.background = RippleDrawable(
                    ColorStateList.valueOf(productStyle.selected),
                    shape,
                    productStyle.shape(Color.WHITE, radius = 999),
                )
            } else {
                pill.setTextColor(if (active) productStyle.accent else productStyle.ink)
                pill.background = productStyle.shape(if (active) productStyle.selected else productStyle.surface, true, 10)
            }
        }

        fun makeTier1Pill(label: String, active: Boolean, tagName: String, onClick: () -> Unit): TextView =
            TextView(host).apply {
                text = label
                tag = tagName
                productStyle.apply(this, if (productStyle.studio) TaskProductVisualStyle.Type(12, 500, 18) else TaskProductVisualStyle.auxiliary)
                gravity = Gravity.CENTER
                setSingleLine(true)
                minHeight = dp(if (productStyle.studio) 38 else 44)
                minimumHeight = dp(if (productStyle.studio) 38 else 44)
                minimumWidth = dp(48)
                if (productStyle.studio) {
                    StudioCapsuleGeometry.applyTo(this, heightDp = 38f, verticalPaddingDp = 4, baseTextMarginDp = 12f)
                } else {
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                }
                OpticalTextCentering.refineExistingPillPadding(this)
                isClickable = true
                isFocusable = true
                styleTier1Pill(this, active)
                contentDescription = getString(
                    R.string.curve_filter_description,
                    label,
                    if (active) getString(R.string.curve_filter_selected_suffix) else "",
                )
                setOnClickListener { onClick() }
            }

        // 1. "All" pill
        filterRow.addView(
            makeTier1Pill(
                label = getString(R.string.curve_category_all),
                active = filterState.isAllPure,
                tagName = "product/curve-library/rail/all",
            ) {
                updateFilterState(filterState.selectAll())
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) },
        )

        // 2. User custom groups (solid ceramic pills; long-press for rename/manage/delete)
        groups.forEach { group ->
            val pill = makeTier1Pill(
                label = group.name,
                active = filterState.activeGroupId == group.id,
                tagName = "product/curve-library/rail/group/${group.id}",
            ) {
                updateFilterState(filterState.selectGroup(group.id))
            }
            pill.setOnLongClickListener {
                showGroupChipLongPressMenu(group)
                true
            }
            filterRow.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }

        // 3. Compact "+" create group pill right after custom groups
        if (store != null && store.groupCount() < CurveGroupStore.MAX_GROUPS) {
            val addPill = TextView(host).apply {
                text = "+"
                tag = "product/curve-library/rail/add-group"
                contentDescription = getString(R.string.curve_rail_add_group_desc)
                productStyle.apply(this, TaskProductVisualStyle.Type(15, 500, 18), true)
                gravity = Gravity.CENTER
                setSingleLine(true)
                minHeight = dp(if (productStyle.studio) 38 else 44)
                minimumHeight = dp(if (productStyle.studio) 38 else 44)
                minWidth = dp(38)
                minimumWidth = dp(38)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                OpticalTextCentering.refineExistingPillPadding(this)
                isClickable = true
                isFocusable = true
                val shape = GradientDrawable().apply {
                    cornerRadius = dp(999).toFloat()
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1).coerceAtLeast(1), productStyle.border)
                }
                background = RippleDrawable(ColorStateList.valueOf(productStyle.selected), shape, productStyle.shape(Color.WHITE, radius = 999))
                setOnClickListener { openCreateGroupDialog(selectAfterCreate = true) }
            }
            filterRow.addView(addPill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
        }

        // 4. 1dp vertical hairline separator
        val sep = View(host).apply {
            setBackgroundColor(productStyle.border)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        filterRow.addView(
            sep,
            LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(18)).apply {
                marginStart = dp(4)
                marginEnd = dp(6)
            },
        )

        // 5. Tier 2: 6 two-character borderless system quick filters
        CurveRailShortcut.entries.forEach { shortcut ->
            val active = activeShortcut == shortcut
            val label = shortcut.label(host)
            val sysPill = TextView(host).apply {
                text = label
                tag = "product/curve-library/rail/sys/${shortcut.name}"
                productStyle.apply(
                    this,
                    if (productStyle.studio) TaskProductVisualStyle.Type(12, if (active) 500 else 400, 18)
                    else TaskProductVisualStyle.auxiliary,
                )
                gravity = Gravity.CENTER
                setSingleLine(true)
                minHeight = dp(if (productStyle.studio) 38 else 44)
                minimumHeight = dp(if (productStyle.studio) 38 else 44)
                minimumWidth = dp(44)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                OpticalTextCentering.refineExistingPillPadding(this)
                isClickable = true
                isFocusable = true
                isSelected = active
                if (active) {
                    setTextColor(if (productStyle.studio) productStyle.onPrimary else productStyle.accent)
                    background = productStyle.shape(
                        if (productStyle.studio) productStyle.primary else productStyle.selected,
                        outline = !productStyle.studio,
                        radius = if (productStyle.studio) 999 else 10,
                    )
                } else {
                    setTextColor(productStyle.muted)
                    background = RippleDrawable(
                        ColorStateList.valueOf(productStyle.selected),
                        null,
                        productStyle.shape(Color.WHITE, radius = 999),
                    )
                }
                contentDescription = getString(
                    R.string.curve_filter_description,
                    label,
                    if (active) getString(R.string.curve_filter_selected_suffix) else "",
                )
                setOnClickListener {
                    updateFilterState(filterState.toggleRailShortcut(shortcut))
                }
            }
            filterRow.addView(sysPill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(2) })
        }
    }

    private fun updateFilterTrigger() {
        if (!::filterTrigger.isInitialized) return
        val extraCount = filterState.extraFilterCount
        val active = extraCount > 0
        val label = if (active) {
            getString(R.string.curve_filter_trigger_count, extraCount)
        } else {
            getString(R.string.curve_filter_trigger)
        }
        filterTrigger.text = label
        filterTrigger.contentDescription = label
        productStyle.apply(filterTrigger, TaskProductVisualStyle.Type(12, 500, 18))
        val inkColor = when {
            active && productStyle.studio -> productStyle.onPrimary
            active -> productStyle.accent
            else -> productStyle.ink
        }
        filterTrigger.setTextColor(inkColor)
        filterTrigger.background = if (productStyle.studio) {
            RippleDrawable(
                ColorStateList.valueOf(productStyle.selected),
                productStyle.shape(
                    if (active) productStyle.primary else productStyle.surface,
                    outline = !active,
                    radius = 999,
                ),
                productStyle.shape(Color.WHITE, radius = 999),
            )
        } else {
            productStyle.shape(if (active) productStyle.selected else productStyle.surface, outline = true, radius = 10)
        }
        filterTrigger.compoundDrawablePadding = dp(5)
        filterTrigger.setCompoundDrawablesRelativeWithIntrinsicBounds(
            HomeVisualIcon.drawable(host, "filter", inkColor, strokeDp = 1.7f, sizeDp = 14),
            null,
            null,
            null,
        )
        filterTrigger.setPaddingRelative(dp(11), dp(4), dp(12), dp(4))
        OpticalTextCentering.refineExistingPillPadding(filterTrigger)
    }

    private fun rebuildActiveFilterStrip() {
        if (!::activeFilterScroll.isInitialized) return
        activeFilterRow.removeAllViews()
        if (filterState.extraFilterCount <= 0) {
            activeFilterScroll.visibility = View.GONE
            return
        }
        activeFilterScroll.visibility = View.VISIBLE

        fun addTag(label: String, onRemove: () -> Unit) {
            val tagView = TextView(host).apply {
                text = "$label ×"
                productStyle.apply(this, TaskProductVisualStyle.Type(11, 500, 16))
                setTextColor(productStyle.ink)
                gravity = Gravity.CENTER
                setSingleLine(true)
                minHeight = dp(30)
                minimumHeight = dp(30)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                OpticalTextCentering.refineExistingPillPadding(this)
                isClickable = true
                isFocusable = true
                background = productStyle.shape(productStyle.selected, outline = false, radius = 999)
                setOnClickListener { onRemove() }
            }
            activeFilterRow.addView(tagView, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }

        if (filterState.source != CurveSourceFilter.ALL) {
            val label = getString(
                if (filterState.source == CurveSourceFilter.CUSTOM) R.string.curve_filter_source_custom
                else R.string.curve_filter_source_builtin,
            )
            addTag(label) { updateFilterState(filterState.withSource(CurveSourceFilter.ALL)) }
        }
        if (filterState.type != CurveTypeFilter.ALL) {
            val label = getString(
                when (filterState.type) {
                    CurveTypeFilter.CLASSIC -> R.string.curve_filter_type_classic
                    CurveTypeFilter.ADVANCED -> R.string.curve_filter_type_advanced
                    CurveTypeFilter.SEQUENCE -> R.string.curve_filter_type_sequence
                    CurveTypeFilter.ALL -> R.string.curve_filter_type_all
                },
            )
            addTag(label) { updateFilterState(filterState.withType(CurveTypeFilter.ALL)) }
        }
        CurveRoastFilter.displayOrder.filter { it in filterState.roasts }.forEach { roast ->
            addTag(roast.label(host)) { updateFilterState(filterState.toggleRoast(roast)) }
        }
        val resetLink = TextView(host).apply {
            text = getString(R.string.curve_filter_reset)
            productStyle.apply(this, TaskProductVisualStyle.Type(11, 500, 16), true)
            gravity = Gravity.CENTER
            minHeight = dp(30)
            minimumHeight = dp(30)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            OpticalTextCentering.refineExistingPillPadding(this)
            isClickable = true
            isFocusable = true
            setOnClickListener { updateFilterState(filterState.resetFiltersKeepingGroup()) }
        }
        activeFilterRow.addView(resetLink, LinearLayout.LayoutParams(-2, -2))
    }

    private fun openLiveFilterSheet() {
        val currentQuery = search.text.toString()
        val store = groupStore
        trackTransient(
            CurveLibraryFilterSheet.show(
                activity = host,
                initialState = filterState,
                hitCountProvider = { candidate ->
                    CurveSearch.filter(library.items, candidate, currentQuery, store) { it.label(host) }.size
                },
                onStateChanged = { next ->
                    updateFilterState(next)
                },
            ),
        )
    }

    // ---- Group Dialog Workflows ----

    private fun openCreateGroupDialog(selectAfterCreate: Boolean) {
        val store = groupStore ?: return
        trackTransient(
            CurveGroupDialogs.showCreateOrRenameGroupDialog(host, store) { created ->
                if (selectAfterCreate) {
                    updateFilterState(filterState.selectGroup(created.id))
                } else {
                    rebuildRailChips()
                    refreshList()
                }
            },
        )
    }

    private fun openManageGroupsDialog() {
        val store = groupStore ?: return
        val existingIds = library.items.mapTo(hashSetOf()) { it.id }
        trackTransient(
            CurveGroupDialogs.showManageGroupsDialog(host, store, existingIds) {
                updateFilterState(filterState)
                refreshSelectedDetailGroups()
            },
        )
    }

    private fun showGroupChipLongPressMenu(group: CurveGroupStore.CurveGroup) {
        val store = groupStore ?: return
        val actions = listOf(
            getString(R.string.curve_group_manage_rename) to {
                trackTransient(
                    CurveGroupDialogs.showCreateOrRenameGroupDialog(host, store, existingGroup = group) {
                        rebuildRailChips()
                        refreshList()
                        refreshSelectedDetailGroups()
                    },
                )
            },
            getString(R.string.curve_manage_groups_action) to { openManageGroupsDialog() },
            getString(R.string.curve_group_manage_delete) to {
                trackTransient(
                    CurveGroupDialogs.showDeleteGroupConfirmation(host, group, store) {
                        val next = if (filterState.activeGroupId == group.id) filterState.selectAll() else filterState
                        updateFilterState(next)
                        refreshSelectedDetailGroups()
                    },
                )
            },
        )
        trackTransient(
            AppDialog.choices(
                host,
                getString(R.string.curve_group_chip_menu_title, group.name),
                actions.map { it.first },
            ) { idx -> actions.getOrNull(idx)?.second?.invoke() },
        )
    }

    private fun openAddSingleCurveToGroups(item: CurveLibraryItem) {
        val store = groupStore ?: return
        val existingIds = library.items.mapTo(hashSetOf()) { it.id }
        trackTransient(
            CurveGroupDialogs.showAddToGroupsSheet(
                activity = host,
                subtitle = getString(R.string.curve_group_sheet_subtitle, item.name),
                groupStore = store,
                existingCurveIds = existingIds,
                singleCurveId = item.id,
                instantCommit = true,
            ) {
                rebuildRailChips()
                refreshList()
                refreshSelectedDetailGroups()
            },
        )
    }

    private fun showRowLongPressMenu(item: CurveLibraryItem) {
        val store = groupStore
        val activeGroup = filterState.activeGroupId?.let { store?.findGroup(it) }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (store != null) {
            actions += getString(R.string.curve_manage_curve_groups_action) to {
                openAddSingleCurveToGroups(item)
            }
            if (activeGroup != null && store.containsCurve(activeGroup.id, item.id)) {
                actions += getString(R.string.curve_remove_from_group_action) to {
                    store.removeCurvesFromGroup(activeGroup.id, listOf(item.id))
                    refreshList()
                    refreshSelectedDetailGroups()
                }
            }
        }
        if (PresetSlots.canAssign(item, library)) {
            actions += getString(R.string.curve_assign_slot) to {
                libraryDialogs.show(host, CurveLibraryDialogState.Kind.SLOT_CHOOSER, item, library, onAssigned = ::onSlotAssigned)
            }
        }
        val shareable = item.sequenceDocument != null || runCatching { CustomCurveDocument.fromLibraryItem(item) }.getOrNull() != null
        if (shareable) {
            actions += getString(R.string.profiles_share) to {
                startActivity(Intent(host, CurveShareActivity::class.java).putExtra(CurveShareActivity.CURVE_ID, item.id))
            }
        }
        if (CurveTaxonomy.isUserCustom(item)) {
            actions += getString(R.string.curve_delete) to {
                deletionUi.confirm(item)
            }
        }
        if (actions.isEmpty()) return
        trackTransient(
            AppDialog.choices(host, item.name, actions.map { it.first }) { idx ->
                actions.getOrNull(idx)?.second?.invoke()
            },
        )
    }

    // ---- Batch Organize Mode ----

    private fun enterBatchMode() {
        batchMode = true
        batchSelectedIds.clear()
        val activeGroup = filterState.activeGroupId?.let { groupStore?.findGroup(it) }
        batchHeaderTitle.text = if (activeGroup != null) {
            getString(R.string.curve_batch_header_group, activeGroup.name)
        } else {
            getString(R.string.curve_batch_header_all)
        }
        batchHeaderHint.text = getString(
            if (activeGroup != null) R.string.curve_batch_hint_group else R.string.curve_batch_hint_all,
        )
        batchHeader.visibility = View.VISIBLE
        searchTools.visibility = View.GONE
        filterBar.visibility = View.GONE
        activeFilterScroll.visibility = View.GONE
        batchDock.visibility = View.VISIBLE
        batchRemoveBtn.visibility = if (activeGroup != null) View.VISIBLE else View.GONE
        updateBatchDockCounts()
        curveAdapter.notifyDataSetChanged()
    }

    private fun exitBatchMode() {
        if (!batchMode) return
        batchMode = false
        batchSelectedIds.clear()
        batchHeader.visibility = View.GONE
        batchDock.visibility = View.GONE
        searchTools.visibility = View.VISIBLE
        filterBar.visibility = View.VISIBLE
        rebuildActiveFilterStrip()
        refreshList()
    }

    private fun updateBatchDockCounts() {
        batchSelectedText.text = getString(R.string.curve_batch_selected_count, batchSelectedIds.size)
        val hasSelection = batchSelectedIds.isNotEmpty()
        batchAddBtn.isEnabled = hasSelection
        batchRemoveBtn.isEnabled = hasSelection
    }

    private fun openBatchAddToGroups() {
        val store = groupStore ?: return
        if (batchSelectedIds.isEmpty()) return
        val existingIds = library.items.mapTo(hashSetOf()) { it.id }
        val chosenCurves = batchSelectedIds.toList()
        trackTransient(
            CurveGroupDialogs.showAddToGroupsSheet(
                activity = host,
                subtitle = getString(R.string.curve_group_sheet_batch_subtitle, chosenCurves.size),
                groupStore = store,
                existingCurveIds = existingIds,
                singleCurveId = null,
                initialSelectedIds = emptySet(),
                instantCommit = false,
                allowEmptyConfirm = false,
            ) { targetGroupIds ->
                var firstError: Throwable? = null
                targetGroupIds.forEach { gid ->
                    runCatching { store.addCurvesToGroup(gid, chosenCurves) }
                        .onFailure { err -> if (firstError == null) firstError = err }
                }
                firstError?.let { CurveGroupDialogs.showWriteFailure(host, it) }
                exitBatchMode()
                rebuildRailChips()
                refreshSelectedDetailGroups()
            },
        )
    }

    private fun performBatchRemoveFromCurrentGroup() {
        val store = groupStore ?: return
        val gid = filterState.activeGroupId ?: return
        if (batchSelectedIds.isEmpty()) return
        runCatching { store.removeCurvesFromGroup(gid, batchSelectedIds.toList()) }
            .onSuccess {
                batchSelectedIds.clear()
                updateBatchDockCounts()
                refreshList()
                refreshSelectedDetailGroups()
            }
            .onFailure { err ->
                CurveGroupDialogs.showWriteFailure(host, err)
                refreshList()
            }
    }

    // ---- Lifecycle & Fingerprint ----

    private fun computeSlotBindings(): Map<String, String> {
        val prefs = getSharedPreferences("presets", MODE_PRIVATE)
        val out = linkedMapOf<String, String>()
        for (slot in PresetSlots.userFacing) {
            val cid = PresetSlots.curveId(slot, prefs.getString(PresetSlots.key(slot), null), library)
            if (cid != PresetSlots.EMPTY && cid !in out) {
                out[cid] = PresetSlots.label(slot)
            }
        }
        return out
    }

    private fun currentResumeFingerprint(): TabRenderFingerprint.CurveTab {
        val cfg = resources.configuration
        val slotsFp = computeSlotBindings().entries.joinToString(",") { "${it.key}=${it.value}" }
        return TabRenderFingerprint.CurveTab(
            libraryRevision = mobileApp.libraryRevision,
            customCurvesAvailable = mobileApp.customCurvesResult.isSuccess,
            sequencesAvailable = mobileApp.curveSequencesResult.isSuccess,
            curveUsageRevision = mobileApp.curveUsageResult.getOrNull()?.revision,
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
            activeGroupId = filterState.activeGroupId,
            sourceFilter = filterState.source,
            typeFilter = filterState.type,
            roastFilters = filterState.roasts,
            presetsFingerprint = slotsFp,
        )
    }

    fun onResume() {
        if (!::curveAdapter.isInitialized) return
        deletionUi.refresh()
        val validIds = groupStore?.groups()?.mapTo(hashSetOf()) { it.id } ?: emptySet()
        filterState = filterState.validateGroupExists(validIds)
        syncLegacyStateFields()
        val current = currentResumeFingerprint()
        if (!TabRenderFingerprint.shouldSkipResumeRender(true, lastRenderedFingerprint, current)) {
            val previousId = selected?.id
            val wasVisible = !compact || detailPanel.visibility == View.VISIBLE
            val requested = collection.detailRequested
            rebuildRailChips()
            updateFilterTrigger()
            rebuildActiveFilterStrip()
            refreshList()
            previousId?.let(library::find)?.takeIf { it in visibleItems }?.let {
                if (wasVisible) renderPreview(it, requested, resetDetailScroll = false)
                else {
                    selected = it
                    curveAdapter.notifyDataSetChanged()
                }
            }
            lastRenderedFingerprint = currentResumeFingerprint()
        }
        libraryDialogs.resume(host, selected, library, ::onSlotAssigned)
    }

    fun onPause() {
        if (::deletionUi.isInitialized) deletionUi.pause()
        libraryDialogs.pause()
        transientDialogs.forEach { runCatching { it.dismiss() } }
        transientDialogs.clear()
        clearAssignmentFeedback()
    }

    fun onHiddenChanged(hidden: Boolean) {
        if (hidden) {
            if (::deletionUi.isInitialized) deletionUi.pause()
            libraryDialogs.clear()
        } else {
            if (::deletionUi.isInitialized) deletionUi.refresh()
        }
    }

    fun onDestroyView() {
        lastRenderedFingerprint = null
        if (::deletionUi.isInitialized) deletionUi.pause()
        revealSavedCurve = { _, _ -> }
        libraryDialogs.clear()
    }

    private fun onSlotAssigned(item: CurveLibraryItem, slot: Int) {
        lastAssignedCurveId = item.id
        lastAssignedSlot = slot
        slotLabelsByCurveId = computeSlotBindings()
        curveAdapter.notifyDataSetChanged()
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
    }

    private fun showBrowser() {
        collection.detailRequested = false
        unregisterDetailBack()
    }

    private fun registerDetailBack() = Unit
    fun unregisterDetailBack() = Unit

    fun consumeBack(): Boolean {
        if (batchMode) {
            exitBatchMode()
            return true
        }
        if (compact && detailPanel.visibility == View.VISIBLE) {
            showBrowser()
            return true
        }
        return false
    }

    fun openAiCurveReference(reference: AiCurveCard) {
        val item = library.find(reference.id)?.takeIf { reference.matches(it) }
        if (item == null) {
            AlertDialog.Builder(requireContext()).setMessage(
                if (resources.configuration.locales[0].language == "zh")
                    "来源曲线不存在或已变化，请返回聊天重新获取。"
                else "The source curve is missing or changed. Return to chat and request it again.",
            ).setPositiveButton(android.R.string.ok, null).let(::showTransient)
            return
        }
        // Clear any conflicting group/filter/query so tablet two-pane onResume never wipes detail.
        if (::search.isInitialized && ::curveList.isInitialized) {
            revealItemAndShow(item)
        } else {
            show(item)
        }
    }

    private fun revealItemAndShow(item: CurveLibraryItem) {
        val (nextState, nextQuery) = filterState.revealItem(item, search.text.toString(), groupStore)
        if (nextState != filterState) {
            filterState = nextState
            syncLegacyStateFields()
            filterState.saveTo(getSharedPreferences("curves", MODE_PRIVATE))
            rebuildRailChips()
            updateFilterTrigger()
            rebuildActiveFilterStrip()
        }
        if (search.text.toString() != nextQuery) {
            search.setText(nextQuery)
        } else {
            refreshList()
        }
        show(item)
        val position = visibleItems.indexOf(item)
        if (position >= 0) {
            val lm = curveList.layoutManager as? LinearLayoutManager
            val first = lm?.findFirstVisibleItemPosition() ?: -1
            val last = lm?.findLastVisibleItemPosition() ?: -1
            if (position !in first..last) {
                curveList.scrollToPosition(position)
            }
        }
    }

    fun show(item: CurveLibraryItem) {
        renderPreview(item, requested = true, resetDetailScroll = true)
    }

    private fun refreshSelectedDetailGroups() {
        val item = selected ?: return
        val groupNames = groupStore?.groupNamesForCurve(item.id).orEmpty()
        updateDetailGroupButton(groupNames.size)
        recipePlan.present(item, groupNames)
    }

    private fun updateDetailGroupButton(groupCount: Int) {
        if (!::detailGroupButton.isInitialized) return
        val hasStore = groupStore != null
        detailGroupButton.visibility = if (hasStore && selected != null) View.VISIBLE else View.GONE
        detailGroupButton.text = if (groupCount > 0) {
            getString(R.string.curve_add_to_group_count, groupCount)
        } else {
            getString(R.string.curve_add_to_group_action)
        }
        detailGroupButton.contentDescription = getString(R.string.curve_manage_curve_groups_action)
        detailGroupButton.tooltipText = detailGroupButton.contentDescription
        detailGroupButton.fontFeatureSettings = "tnum"
        if (productStyle.studio && groupCount > 0) {
            detailGroupButton.background = productStyle.shape(productStyle.selected, outline = true, radius = 14)
        } else {
            productStyle.button(detailGroupButton)
        }
        detailGroupButton.setPadding(dp(10), dp(8), dp(10), dp(8))
        OpticalTextCentering.refineExistingPillPadding(detailGroupButton)
    }

    private fun renderPreview(item: CurveLibraryItem, requested: Boolean, resetDetailScroll: Boolean) {
        val viewport = curveList.layoutManager?.onSaveInstanceState()
        if (lastAssignedCurveId != null && lastAssignedCurveId != item.id) {
            lastAssignedCurveId = null
            lastAssignedSlot = null
        }
        selected = item
        val groupNames = groupStore?.groupNamesForCurve(item.id).orEmpty()
        recipePlan.present(item, groupNames)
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
            resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT,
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
        stageCaption.text = getString(
            when {
                preview.mixed -> R.string.curve_control_caption_mixed
                preview.hasFlow -> R.string.curve_control_caption_flow
                else -> R.string.profiles_stage_caption
            },
        )
        stageHeading.text = getString(
            if (preview.hasFlow) R.string.curve_stage_caption else R.string.curve_library_stage_heading,
        )
        collection.detailRequested = requested
        if (resetDetailScroll) detailScroll.scrollTo(0, 0)
        val canStart = library.canStart(item)
        detailTitle.text = item.name
        detailCategory.text = when {
            sequence != null -> "${CurveTaxonomy.displayLabel(host, item)} · ${CurveSequencePresentation.modeLabel(host, sequence)}"
            draft?.isAdvancedMode == true -> "${CurveTaxonomy.displayLabel(host, item)} · ${getString(R.string.advanced_mode_label)}"
            else -> CurveTaxonomy.displayLabel(host, item)
        }
        baseAvailabilityText = when {
            sequence != null -> getString(
                if (sequence.hasHighPressureChannelingRisk) R.string.sequence_availability_risky
                else R.string.sequence_availability_ready,
            )
            draft != null -> host.profileExecutionSummary(draft)
            canStart -> getString(R.string.curve_verified)
            else -> getString(R.string.curve_unavailable)
        }
        updateAvailabilityFeedback()
        val copyable = if (sequence == null) runCatching { CustomCurveDocument.fromLibraryItem(item) }.getOrNull() else null
        val isUserCustom = CurveTaxonomy.isUserCustom(item)
        editDraft.text = getString(if (isUserCustom) R.string.profiles_edit else R.string.profiles_edit_copy)
        editDraft.visibility = View.VISIBLE
        editDraft.isEnabled = if (sequence != null) {
            mobileApp.curveSequencesResult.isSuccess
        } else {
            mobileApp.customCurvesResult.isSuccess && copyable?.isEditable == true
        }
        shareParameters.visibility = View.VISIBLE
        shareParameters.isEnabled = copyable != null || sequence != null
        directEdit.contentDescription = editDraft.text
        directEdit.tooltipText = editDraft.text
        directEdit.isEnabled = editDraft.isEnabled
        directShare.isEnabled = shareParameters.isEnabled
        updateDetailGroupButton(groupNames.size)
        availability.setTextColor(
            if (sequence?.hasHighPressureChannelingRisk == true) getColor(R.color.mobile_danger)
            else if (canStart) productStyle.accent else productStyle.muted,
        )
        availability.visibility = View.VISIBLE
        // Deduplicated overflow button: ONLY visible for user custom curves/sequences (which have Delete).
        detailActions.visibility = if (isUserCustom) View.VISIBLE else View.GONE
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
        curveAdapter.notifyDataSetChanged()
        viewport?.let { curveList.layoutManager?.onRestoreInstanceState(it) }
        lastRenderedFingerprint = currentResumeFingerprint()
    }

    private fun showActions(anchor: View, actions: List<Button>) {
        val visible = actions.filter { it.visibility != View.GONE }
        if (visible.isEmpty()) return
        transientDialogs += AppDialog.choices(host, getString(R.string.task_tools), visible.map { it.text }) { index ->
            visible.getOrNull(index)?.takeIf { it.isEnabled }?.performClick()
        }
    }

    private fun updatePreviewSpace(width: Int, height: Int) {
        val item = selected ?: return
        if (!::recipePlan.isInitialized) return
        val preview = CurveStageParameters.preview(item)
        val hasPressure = preview.stages.isNotEmpty() || item.sequenceDocument != null
        val portraitDetail = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val continuousDetail = TaskLayoutPolicy.continuousCurveDetail(
            portraitDetail,
            resources.configuration.smallestScreenWidthDp,
        )
        val directWidth = dp(48) * (5 + if (compact) 1 else 0)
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
            stageCaption.visibility = View.GONE
            stageHeading.visibility = View.GONE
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
            .put("toolbarNaturalWidthPx", directWidth).put("directActions", true)
            .put("actionNaturalHeightPx", actionHeight).put("metadataNaturalHeightPx", metadataHeight)
            .put("contentMinimumPx", contentMinimum).put("shortPreview", shortPreview)
        listOf(detailIdentity, previewMetrics).forEach {
            it.visibility = if (shortPreview || productStyle.studio) View.GONE else View.VISIBLE
        }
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
        if (currentParams.height != fallbackHeight || currentParams.weight != fallbackWeight) {
            previewFallbackScroll.layoutParams = LinearLayout.LayoutParams(-1, fallbackHeight, fallbackWeight)
        }
        previewSpacer.visibility = if (!hasPressure && !shortPreview) View.VISIBLE else View.GONE
        val fallbackText = if (shortPreview) listOf(
            item.name,
            detailCategory.text.toString(),
            usageDetails.text.toString(),
            previewMetrics.contentDescription.toString(),
            availability.text.toString(),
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
                hasPressure -> getString(
                    if (preview.hasFlow) R.string.curve_control_short_preview else R.string.task_curve_library_short_preview,
                    preview.stages.mapIndexed { index, stage ->
                        val water = CurveRecipePlan.from(item).stageWaterTenthsMl.getOrNull(index)
                        stageDescription(index, stage) + " · " + getString(R.string.curve_plan_stage_water) + " " +
                            (water?.let {
                                if (it % 10 == 0) "${it / 10} mL"
                                else String.format(java.util.Locale.ROOT, "%.1f mL", it / 10.0)
                            } ?: "—")
                    }.joinToString("; "),
                )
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

    private fun buildCustomInsertionOrder(): Map<String, Int> =
        CurveOrdering.customRecencyScores(
            customCurveIds = mobileApp.customCurvesResult.getOrNull()?.list()?.map { it.id }.orEmpty(),
            sequenceIds = mobileApp.curveSequencesResult.getOrNull()?.list()?.map { it.id }.orEmpty(),
        )

    private fun refreshList() {
        if (!::curveAdapter.isInitialized || !::search.isInitialized) return
        val viewport = curveList.layoutManager?.onSaveInstanceState()
        val allItems = library.items
        val store = groupStore
        val query = search.text.toString()
        val filtered = CurveSearch.filter(allItems, filterState, query, store) { it.label(host) }
        val ledger = mobileApp.curveUsageResult.getOrNull()
        val manualOrder = filterState.activeGroupId?.let { store?.findGroup(it)?.curveIds }
        val sorted = CurveOrdering.sortLibrary(
            items = filtered,
            mode = filterState.effectiveSort,
            ledger = ledger,
            manualOrder = manualOrder,
            customInsertionOrder = buildCustomInsertionOrder(),
            locale = resources.configuration.locales[0],
        )
        visibleItems.clear()
        visibleItems.addAll(sorted)
        usageCounts = ledger?.let { usage -> visibleItems.associate { it.id to usage.stats(it.id).count } } ?: emptyMap()
        slotLabelsByCurveId = computeSlotBindings()
        curveAdapter.notifyDataSetChanged()
        viewport?.let { curveList.layoutManager?.onRestoreInstanceState(it) }

        updateEmptyState(allItems, query)

        if (selected != null && selected !in visibleItems) {
            clearAssignmentFeedback()
            selected = null
            collection.detailRequested = false
            detailActions.visibility = View.GONE
            detailGroupButton.visibility = View.GONE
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
            editDraft.visibility = View.GONE
            shareParameters.visibility = View.GONE
        }
        if (::detailPanel.isInitialized && ::collection.isInitialized) {
            lastRenderedFingerprint = currentResumeFingerprint()
        }
    }

    private fun updateEmptyState(allItems: List<CurveLibraryItem>, query: String) {
        if (visibleItems.isNotEmpty()) {
            curveList.visibility = View.VISIBLE
            emptyContainer.visibility = View.GONE
            return
        }
        curveList.visibility = View.GONE
        emptyContainer.visibility = View.VISIBLE

        val store = groupStore
        val activeGroup = filterState.activeGroupId?.let { store?.findGroup(it) }
        val isPureEmptyGroup = store != null &&
            activeGroup != null &&
            !filterState.hasAnyFilter &&
            query.isBlank() &&
            store.visibleCount(activeGroup.id, allItems.mapTo(hashSetOf()) { it.id }) == 0

        if (isPureEmptyGroup && store != null && activeGroup != null) {
            emptyTitle.text = getString(R.string.curve_empty_group_title)
            emptySubtitle.text = getString(R.string.curve_empty_group_hint)
            emptySubtitle.visibility = View.VISIBLE
            emptyAction.text = getString(R.string.curve_empty_group_add_cta)
            emptyAction.visibility = View.VISIBLE
            emptyAction.setOnClickListener {
                trackTransient(
                    CurveGroupDialogs.showAddCurvesToGroupDialog(host, activeGroup, allItems, store) {
                        refreshList()
                        refreshSelectedDetailGroups()
                    },
                )
            }
            return
        }

        val scoped = filterState.inGroup || filterState.hasAnyFilter
        val globalMatches = if (scoped) {
            CurveSearch.filter(allItems, CurveLibraryFilterState(), query, store) { it.label(host) }.size
        } else 0

        if (scoped && globalMatches > 0) {
            emptyTitle.text = getString(R.string.curve_empty_scope_title)
            emptySubtitle.text = getString(R.string.curve_empty_scope_global_hint, globalMatches)
            emptySubtitle.visibility = View.VISIBLE
            emptyAction.text = getString(R.string.curve_empty_scope_view_all, globalMatches)
            emptyAction.visibility = View.VISIBLE
            emptyAction.setOnClickListener { updateFilterState(filterState.selectAll()) }
        } else if (scoped || query.isNotBlank()) {
            emptyTitle.text = getString(R.string.curve_empty)
            emptySubtitle.visibility = View.GONE
            emptyAction.text = getString(R.string.curve_empty_reset_filters)
            emptyAction.visibility = View.VISIBLE
            emptyAction.setOnClickListener {
                if (search.text.isNotEmpty()) search.setText("")
                updateFilterState(filterState.selectAll())
            }
        } else {
            emptyTitle.text = getString(R.string.curve_empty)
            emptySubtitle.visibility = View.GONE
            emptyAction.visibility = View.GONE
        }
    }

    // ---- RecyclerView Adapter (ZERO mini sparklines, OLED-adaptive Morandi cover) ----

    inner class CurveListAdapter : RecyclerView.Adapter<CurveRowHolder>() {
        override fun getItemCount(): Int = visibleItems.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CurveRowHolder {
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(if (productStyle.studio) 66 else 64)
                setPadding(
                    dp(if (productStyle.studio) 10 else 14),
                    dp(8),
                    dp(if (productStyle.studio) 10 else 14),
                    dp(8),
                )
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(if (productStyle.studio) 4 else 1)
                }
            }

            val batchCheck = View(host).apply {
                visibility = View.GONE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(batchCheck, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) })

            val coverSize = dp(if (productStyle.studio) 46 else 44)
            val cover = MorandiCoverBadgeView(host).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(cover, LinearLayout.LayoutParams(coverSize, coverSize).apply { marginEnd = dp(12) })

            val words = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
            row.addView(words, LinearLayout.LayoutParams(0, -2, 1f))

            val topRow = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            words.addView(topRow, LinearLayout.LayoutParams(-1, -2))

            val title = HoyiUi.label(host, topRow, "", 16, true).apply {
                productStyle.apply(this, TaskProductVisualStyle.action)
                maxLines = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) Int.MAX_VALUE else 2
                ellipsize = if (maxLines == 2) TextUtils.TruncateAt.END else null
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            val slotBadge = TextView(host).apply {
                productStyle.apply(this, TaskProductVisualStyle.Type(10, 700, 14))
                gravity = Gravity.CENTER
                minWidth = dp(18)
                minHeight = dp(18)
                setPadding(dp(5), dp(1), dp(5), dp(1))
                OpticalTextCentering.refineExistingPillPadding(this)
                visibility = View.GONE
            }
            topRow.addView(slotBadge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })

            val usage = HoyiUi.label(host, topRow, "", 12, muted = true).apply {
                productStyle.apply(this, TaskProductVisualStyle.Type(12, 400, 18), true)
                fontFeatureSettings = "tnum"
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) }
            }

            val subtitle = HoyiUi.label(host, words, "", 14, muted = true).apply {
                productStyle.apply(this, TaskProductVisualStyle.auxiliary, true)
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }

            val chevron = HomeVisualIcon(host, "chevron", productStyle.muted)
            row.addView(chevron, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(8) })

            val dragHandle = TextView(host).apply {
                contentDescription = getString(R.string.curve_batch_drag_handle_desc)
                gravity = Gravity.CENTER
                minWidth = dp(48)
                minimumWidth = dp(48)
                minHeight = dp(48)
                minimumHeight = dp(48)
                setPadding(dp(14), dp(14), dp(14), dp(14))
                setCompoundDrawablesRelativeWithIntrinsicBounds(
                    HomeVisualIcon.drawable(host, "dragHandle", productStyle.muted, strokeDp = 1.7f, sizeDp = 18),
                    null,
                    null,
                    null,
                )
                visibility = View.GONE
            }
            row.addView(dragHandle, LinearLayout.LayoutParams(dp(48), dp(48)))

            return CurveRowHolder(row, batchCheck, cover, title, slotBadge, usage, subtitle, chevron, dragHandle)
        }

        override fun onBindViewHolder(holder: CurveRowHolder, position: Int) {
            val item = visibleItems[position]
            holder.title.text = item.name
            holder.title.tag = "product/curve-library/list/${item.id}/name"
            holder.usage.tag = "product/curve-library/list/${item.id}/usage"
            holder.subtitle.tag = "product/curve-library/list/${item.id}/summary"

            val preview = CurveStageParameters.preview(item)
            val rowText = CurveListRowSummary.format(host, item, usageCounts[item.id], preview)
            holder.usage.text = rowText.usageBadge?.let { CurveListRowSummary.styleUsageBadge(host, it) } ?: ""
            holder.usage.visibility = if (rowText.usageBadge == null) View.GONE else View.VISIBLE

            // Real roast/source prefix + compact parameter summary (NEVER "本地草稿")
            val realLabel = CurveTaxonomy.displayLabel(host, item)
            val combinedSubtitle = listOf(realLabel, rowText.subtitle)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            holder.subtitle.text = combinedSubtitle
            holder.subtitle.visibility = if (combinedSubtitle.isEmpty()) View.GONE else View.VISIBLE

            // Restraint slot badge (A/B/C/D)
            val slot = slotLabelsByCurveId[item.id]
            if (slot != null && !batchMode) {
                holder.slotBadge.text = slot
                holder.slotBadge.contentDescription = getString(R.string.curve_slot_badge_desc, slot)
                holder.slotBadge.setTextColor(productStyle.ink)
                holder.slotBadge.background = productStyle.shape(productStyle.selected, outline = true, radius = 6)
                holder.slotBadge.visibility = View.VISIBLE
            } else {
                holder.slotBadge.visibility = View.GONE
            }

            // Adaptive OLED dark Morandi cover badge
            holder.cover.bindCurveAdaptive(item, dark = darkTheme, cornerRadiusDp = 12f)

            val isSelectedRow = if (batchMode) item.id in batchSelectedIds else item.id == selected?.id
            holder.row.isSelected = isSelectedRow
            if (productStyle.studio) {
                val shape = if (isSelectedRow) productStyle.shape(productStyle.selected, outline = true, radius = 14)
                else ColorDrawable(Color.TRANSPARENT)
                holder.row.background = RippleDrawable(
                    ColorStateList.valueOf(productStyle.selected),
                    shape,
                    productStyle.shape(Color.WHITE, radius = 14),
                )
                holder.row.foreground = null
            } else {
                holder.row.background = ColorDrawable(if (isSelectedRow) productStyle.selected else Color.TRANSPARENT)
                holder.row.foreground = if (!isSelectedRow) null else object : android.graphics.drawable.Drawable() {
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

            if (batchMode) {
                holder.batchCheck.visibility = View.VISIBLE
                holder.batchCheck.background = CurveGroupDialogs.checkCircleDrawable(host, productStyle, item.id in batchSelectedIds)
                holder.chevron.visibility = View.GONE
                val canDrag = filterState.inGroup
                holder.dragHandle.visibility = if (canDrag) View.VISIBLE else View.GONE
                if (canDrag) {
                    holder.dragHandle.setOnTouchListener { _, event ->
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                            itemTouchHelper.startDrag(holder)
                        }
                        false
                    }
                } else {
                    holder.dragHandle.setOnTouchListener(null)
                }
                holder.row.setOnClickListener {
                    if (item.id in batchSelectedIds) batchSelectedIds.remove(item.id) else batchSelectedIds.add(item.id)
                    notifyItemChanged(holder.bindingAdapterPosition)
                    updateBatchDockCounts()
                }
                holder.row.setOnLongClickListener(null)
            } else {
                holder.batchCheck.visibility = View.GONE
                holder.dragHandle.visibility = View.GONE
                holder.dragHandle.setOnTouchListener(null)
                holder.chevron.visibility = View.VISIBLE
                holder.row.setOnClickListener { show(item) }
                holder.row.setOnLongClickListener {
                    showRowLongPressMenu(item)
                    true
                }
            }

            holder.row.contentDescription = listOfNotNull(
                item.name,
                combinedSubtitle.takeIf { it.isNotEmpty() },
                rowText.usageBadge,
                getString(
                    R.string.curve_row_summary,
                    realLabel,
                    if (library.canStart(item)) getString(R.string.home_curve_startable) else getString(R.string.curve_browse_only),
                ),
            ).joinToString(" · ")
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
        else if (!preview.renderable) getString(
            if (preview.stages.any { it.unit == CurveStageParameters.Unit.RAW_UNKNOWN }) R.string.curve_control_mode_raw
            else R.string.task_curve_library_no_pressure,
        ) + "\n" + preview.stages.mapIndexed(::stageDescription).joinToString("\n")
        else getString(R.string.task_curve_library_no_pressure)

    fun onSaveInstanceState(outState: Bundle) {
        if (::curveList.isInitialized) {
            outState.putParcelable("listState", curveList.layoutManager?.onSaveInstanceState())
        }
        outState.putString("selected", selected?.id)
        outState.putString("category", category.name)
        if (::search.isInitialized) outState.putString("query", search.text.toString())
        if (::collection.isInitialized) outState.putBoolean("detailRequested", collection.detailRequested)
        if (!isHidden) libraryDialogs.save(outState)
    }

    private fun dp(value: Int) = HoyiUi.dp(host, value)
    }
}
