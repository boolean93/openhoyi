package io.openhoyi.mobile

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.*

/** Native extraction outcomes with separate legacy import actions. */
class HistoryFragment : androidx.fragment.app.Fragment() {
    private var toolsDialog: android.app.AlertDialog? = null
    private val host get() = requireActivity() as MainActivity
    private val RESULT_OK=android.app.Activity.RESULT_OK
    private val application get() = host.application
    private val contentResolver get() = host.contentResolver
    private val pageHost by lazy { android.widget.FrameLayout(host) }
    private val visual by lazy { ExtractionHistoryVisualStyle(host) }
    private val style get() = visual.palette
    private lateinit var adapter: HistoryBrowserAdapter
    private lateinit var historyList: ListView
    private val listStates = mutableMapOf<Boolean, android.os.Parcelable>()
    private lateinit var sources: HistoryBrowserSources
    private lateinit var emptyTitle: TextView
    private lateinit var emptyMessage: TextView
    private lateinit var emptyAction: Button
    private var allRows = emptyList<ShotHistory.Entry>()
    private var rows = emptyList<ShotHistory.Entry>()
    private var showJournal = false
    private var requestedSource: Boolean? = null
    private var searchQuery = ""
    private var filterBeanId: String? = null
    private var filterBeanLabel: String? = null
    private var filterCurveId: String? = null
    private var filterCurveLabel: String? = null
    private var filterNotesOnly = false
    private var searchInput: EditText? = null
    private var beanFilterChip: TextView? = null
    private var curveFilterChip: TextView? = null
    private var notesFilterChip: TextView? = null
    private var clearFilterChip: TextView? = null
    private val brewFromHistory = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK) return@registerForActivityResult
        val curveId = result.data?.getStringExtra(BeanPreparationActivity.RESULT_START_CURVE_ID)?.takeIf { it.isNotBlank() }
        if (curveId != null && isAdded) {
            host.scheduleUseCurveFromResult(curveId, slot = 7)
        }
    }
    internal fun showSource(journal: Boolean) {
        if (view == null) {
            requestedSource = journal
            showJournal = journal
        } else if (showJournal != journal) {
            rememberList()
            showJournal = journal
            restoreDetail = false
            lastRenderedFingerprint = null
            buildScreen()
            render()
        }
    }
    private lateinit var collection: TaskCollectionLayout
    private lateinit var detailContent: LinearLayout
    private val selectedIds = mutableMapOf<Boolean, String>()
    private var portraitDetailBack: Button? = null
    private var restoreDetail = false
    private var compact = true
    private var renderedPreview: HistoryPreview? = null
    private val journalActions = mutableListOf<Button>()
    private var lastRenderedFingerprint: TabRenderFingerprint.HistoryTab? = null

    override fun onCreateView(inflater: android.view.LayoutInflater, container: android.view.ViewGroup?, savedInstanceState: Bundle?): View {
        showJournal = requestedSource ?: savedInstanceState?.getBoolean("showJournal")
            ?: false
        requestedSource = null
        savedInstanceState?.getParcelable<android.os.Parcelable>("localList")?.let { listStates[false] = it }
        savedInstanceState?.getParcelable<android.os.Parcelable>("journalList")?.let { listStates[true] = it }
        savedInstanceState?.getString("localSelection")?.let { selectedIds[false] = it }
        savedInstanceState?.getString("journalSelection")?.let { selectedIds[true] = it }
        searchQuery = savedInstanceState?.getString("searchQuery").orEmpty()
        filterBeanId = savedInstanceState?.getString("filterBeanId")
        filterBeanLabel = savedInstanceState?.getString("filterBeanLabel")
        filterCurveId = savedInstanceState?.getString("filterCurveId")
        filterCurveLabel = savedInstanceState?.getString("filterCurveLabel")
        filterNotesOnly = savedInstanceState?.getBoolean("filterNotesOnly") ?: false
        restoreDetail = savedInstanceState?.let {
            it.getBoolean("showJournal") == showJournal && it.getBoolean("detailRequested")
        } ?: false
        buildScreen()
        return pageHost
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        rememberList()
        outState.putParcelable("localList", listStates[false])
        outState.putParcelable("journalList", listStates[true])
        outState.putBoolean("showJournal", showJournal)
        outState.putString("localSelection", selectedIds[false])
        outState.putString("journalSelection", selectedIds[true])
        outState.putString("searchQuery", searchQuery)
        outState.putString("filterBeanId", filterBeanId)
        outState.putString("filterBeanLabel", filterBeanLabel)
        outState.putString("filterCurveId", filterCurveId)
        outState.putString("filterCurveLabel", filterCurveLabel)
        outState.putBoolean("filterNotesOnly", filterNotesOnly)
        outState.putBoolean("detailRequested", collection.detailRequested)
    }
    private fun buildScreen() {
        compact = true
        rows = emptyList()
        renderedPreview = null
        updateBack(false)
        journalActions.clear()
        val (root,body) = style.fragmentPage(host, getString(R.string.home_history))
        pageHost.removeAllViews();pageHost.addView(root)
        TaskPageFrame.refreshInsets(pageHost)
        val portrait = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        if (!portrait && TaskLayoutPolicy.isPhone(resources.configuration.smallestScreenWidthDp)) {
            (body.parent as? LinearLayout)?.setPadding(dp(16), dp(6), dp(16), dp(6))
        }
        val header = (body.tag as BeanPageRegions).header
        header.visibility = View.GONE
        val actions = style.column()
        fun action(title: String, click: () -> Unit) {
            val box = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
            actions.addView(box, LinearLayout.LayoutParams(-1, -2))
            style.button(HoyiUi.button(host, box, title, action = click)).also { if (showJournal) journalActions += it }
        }
        action(getString(if (showJournal) R.string.journal_export else R.string.history_export)) {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType(if (showJournal) "application/json" else "application/zip")
                .putExtra(Intent.EXTRA_TITLE, if (showJournal) "openhoyi-journal-${System.currentTimeMillis()}.json" else "openhoyi-history-${System.currentTimeMillis()}.zip"),
                if (showJournal) EXPORT_JOURNAL else EXPORT_HISTORY)
        }
        action(getString(if (showJournal) R.string.journal_migrate else R.string.history_import)) {
            if (showJournal) migrateRecent()
            else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT_LEGACY)
        }
        style.action(actions, getString(R.string.history_browser_legacy_menu), "product/history/open-legacy") {
            toolsDialog?.dismiss()
            startActivity(Intent(host, LegacyHistoryActivity::class.java))
        }
        val ioMenu = ImageButton(host).apply {
            tag = "product/history/io-menu"; contentDescription = getString(R.string.task_tools)
            setImageDrawable(HomeVisualIcon.drawable(host, "more", style.accent))
            setPadding(dp(12), dp(12), dp(12), dp(12)); minimumWidth = dp(48); minimumHeight = dp(48)
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(style.selected),
                null, style.shape(android.graphics.Color.WHITE))
            setOnClickListener {
                (actions.parent as? android.view.ViewGroup)?.removeView(actions)
                val dialog = android.app.AlertDialog.Builder(host).setTitle(R.string.task_tools)
                    .setView(ScrollView(host).apply { setPadding(dp(16), dp(16), dp(16), dp(16)); addView(actions) })
                    .setPositiveButton(android.R.string.ok, null).create()
                toolsDialog = AppDialog.show(dialog)
            }
        }
        val list = historyBrowserList(host, style)
        historyList = list
        adapter = HistoryBrowserAdapter(host, visual, showJournal) { selectedIds[showJournal] }
        list.adapter = adapter
        collection = historyBrowserCollection(host)
        body.addView(collection, LinearLayout.LayoutParams(-1, 0, 1f))
        sources = HistoryBrowserSources(host, style, showJournal, ioMenu, onSource = ::showSource)
        style.add(collection.browserBody, sources)
        val filterBar = style.column("product/history/filter-bar").apply {
            setPadding(dp(4), dp(4), dp(4), 0)
        }
        val search = EditText(host).apply {
            tag = "product/history/search"
            hint = getString(R.string.history_search_hint)
            style.apply(this, TaskProductVisualStyle.auxiliary)
            setHintTextColor(style.muted)
            setSingleLine(true)
            minHeight = dp(40)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = style.shape(style.surface, outline = true, radius = if (style.studio) 999 else 10)
            keepOwnBackdropTreatment()
            setText(searchQuery)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    val next = s?.toString().orEmpty()
                    if (next != searchQuery) {
                        searchQuery = next
                        applyFiltersAndBind()
                    }
                }
            })
        }
        searchInput = search
        filterBar.addView(search, LinearLayout.LayoutParams(-1, -2))
        val chipsRow = style.row("product/history/filter-chips").apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        fun makeChip(tagName: String, onClick: () -> Unit): TextView = style.text("", TaskProductVisualStyle.auxiliary, tagName).apply {
            minHeight = dp(34)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        beanFilterChip = makeChip("product/history/filter-bean") { openBeanFilterPicker() }.also {
            chipsRow.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        curveFilterChip = makeChip("product/history/filter-curve") { openCurveFilterPicker() }.also {
            chipsRow.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        notesFilterChip = makeChip("product/history/filter-notes") {
            filterNotesOnly = !filterNotesOnly
            applyFiltersAndBind()
        }.also {
            chipsRow.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        clearFilterChip = makeChip("product/history/filter-clear") {
            searchQuery = ""
            filterBeanId = null; filterBeanLabel = null
            filterCurveId = null; filterCurveLabel = null
            filterNotesOnly = false
            searchInput?.setText("")
            applyFiltersAndBind()
        }.also {
            it.text = getString(R.string.history_filter_clear)
            chipsRow.addView(it, LinearLayout.LayoutParams(-2, -2))
        }
        val chipsScroll = HorizontalScrollView(host).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipsRow)
        }
        filterBar.addView(chipsScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        collection.browserBody.addView(filterBar, LinearLayout.LayoutParams(-1, -2))
        updateFilterChipVisuals()
        val back = style.button(HoyiUi.button(host, collection.detailBody, getString(R.string.history_back_to_list)) { showList() }).also { portraitDetailBack = it }
        val screen = collection
        screen.onPresentationChanged = { split, visible ->
            val enteringSplit = compact && split
            compact = !split
            back.visibility = if (compact) View.VISIBLE else View.GONE
            updateBack(compact && visible)
            if (enteringSplit) screen.post {
                if (collection === screen && screen.isAttachedToWindow && !compact) renderSelection()
            }
        }
        collection.detailRequested = restoreDetail
        detailContent = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        collection.detailBody.addView(detailContent, LinearLayout.LayoutParams(-1, 0, 1f))
        val content = FrameLayout(host)
        collection.browserBody.addView(content, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        content.addView(list, FrameLayout.LayoutParams(-1, -1))
        val emptyHolder = style.column().apply { gravity = android.view.Gravity.CENTER }
        val empty = ScrollView(host).apply {
            isFillViewport = true
            addView(emptyHolder, FrameLayout.LayoutParams(-1, -2))
        }
        content.addView(empty, FrameLayout.LayoutParams(-1, -1))
        val emptyCard = HoyiUi.card(host, emptyHolder).apply {
            tag = "product/history/empty-card"
            keepOwnBackdropTreatment()
        }
        if (HoyiUi.wide(host)) (emptyCard.layoutParams as LinearLayout.LayoutParams).apply {
            width = -1
            gravity = android.view.Gravity.CENTER_HORIZONTAL
        }.also { emptyCard.layoutParams = it }
        emptyTitle = HoyiUi.label(host, emptyCard, getString(R.string.history_empty_title), 19, true)
        emptyMessage = HoyiUi.label(host, emptyCard,
            getString(R.string.history_empty_message), 16, muted = true)
        emptyAction = HoyiUi.button(host, emptyCard, getString(R.string.history_select_curve), primary = true) {
            if (showJournal) migrateRecent() else host.select(TaskDestination.CURVES)
        }
        style.addEmptyHistoryCompare(host, emptyCard)
        list.emptyView = empty
        list.setOnItemClickListener { _, _, position, _ ->
            rememberList()
            selectedIds[showJournal] = rows[position].id
            collection.detailRequested = true
            renderSelection(refresh = true)
            adapter.notifyDataSetChanged()
            lastRenderedFingerprint = currentFingerprint()
        }
    }
    private fun currentFingerprint(): TabRenderFingerprint.HistoryTab {
        val app = application as MobileApplication
        val cfg = resources.configuration
        val history = runCatching { app.history }.getOrNull()
        val journal = app.journalResult.getOrNull()
        return TabRenderFingerprint.HistoryTab(
            showJournal = showJournal,
            historyAvailable = history != null,
            historyRevision = history?.revision,
            journalAvailable = journal != null,
            journalRevision = journal?.revision,
            beanMetadataRevision = app.beanMetadataResult.getOrNull()?.revision,
            libraryRevision = app.libraryRevision,
            searchQuery = searchQuery,
            filterBeanId = filterBeanId,
            filterCurveId = filterCurveId,
            filterNotesOnly = filterNotesOnly,
            selectedId = selectedIds[showJournal],
            localeTag = cfg.locales[0].toLanguageTag(),
            fontScale = cfg.fontScale,
            uiMode = cfg.uiMode,
        )
    }
    override fun onResume() {
        super.onResume()
        if (TabRenderFingerprint.shouldSkipResumeRender(pageHost.childCount > 0, lastRenderedFingerprint, currentFingerprint())) {
            return
        }
        render()
    }

    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == EXPORT_HISTORY && resultCode == RESULT_OK)
            data?.data?.let { (application as MobileApplication).exportHistory(it) }
        if (requestCode == IMPORT_LEGACY && resultCode == RESULT_OK)
            data?.data?.let { (application as MobileApplication).importLegacyHistory(it) }
        if (requestCode == EXPORT_JOURNAL && resultCode == RESULT_OK) data?.data?.let { uri ->
            val document = runCatching { (application as MobileApplication).journalResult.getOrThrow().exportJson() }
            Thread({
                val result = document.mapCatching { json ->
                    val output = contentResolver.openOutputStream(uri) ?: error("No document output")
                    output.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                }
                host.runOnUiThread {
                    if (!host.isFinishing && !host.isDestroyed) Toast.makeText(host, getString(if (result.isSuccess) R.string.journal_export_success else R.string.journal_export_failed), Toast.LENGTH_LONG).show()
                }
            }, "journal-export").start()
        }
    }
    private fun migrateRecent() {
        val app = application as MobileApplication
        val result = runCatching {
            val recent = app.history.entries.map { it.journalObservation() }
            app.reconcileJournal().getOrThrow().importRecent(recent)
        }
        Toast.makeText(host, result.fold({ getString(R.string.journal_migrated, it) }, { getString(R.string.journal_save_failed) }), Toast.LENGTH_LONG).show()
        lastRenderedFingerprint = null
        render()
    }
    private fun render() {
        // Adapter refreshes must not send a returning reader back to the first record.
        rememberList()
        if (showJournal) {
            val journal = (application as MobileApplication).journalResult.getOrNull()
            allRows = journal?.entries()?.let(HistoryBrowserFilter::visibleJournalRows)
                ?.map { it.observation.historySummary() }.orEmpty()
            journalActions.forEach { it.isEnabled = journal != null }
            applyFiltersAndBind(sourceUnavailable = journal == null)
            return
        }
        val history = runCatching { (application as MobileApplication).history }.getOrNull()
        allRows = history?.entries?.let(HistoryBrowserFilter::visibleLocalRows).orEmpty()
        applyFiltersAndBind(sourceUnavailable = history == null)
    }

    private fun hasActiveFilter(): Boolean =
        searchQuery.isNotBlank() || filterBeanId != null || filterCurveId != null || filterNotesOnly

    private fun updateFilterChipVisuals() {
        fun styleChip(view: TextView?, active: Boolean) {
            view ?: return
            view.background = style.shape(if (active) style.primary else style.surface, outline = !active, radius = 999)
            view.setTextColor(if (active) style.onPrimary else style.ink)
            view.keepOwnBackdropTreatment()
        }
        beanFilterChip?.text = filterBeanLabel?.let { getString(R.string.history_filter_bean_selected, it) }
            ?: (getString(R.string.history_filter_bean) + " ▾")
        curveFilterChip?.text = filterCurveLabel?.let { getString(R.string.history_filter_curve_selected, it) }
            ?: (getString(R.string.history_filter_curve) + " ▾")
        notesFilterChip?.text = getString(R.string.history_filter_notes_only)
        styleChip(beanFilterChip, filterBeanId != null)
        styleChip(curveFilterChip, filterCurveId != null)
        styleChip(notesFilterChip, filterNotesOnly)
        clearFilterChip?.visibility = if (hasActiveFilter()) View.VISIBLE else View.GONE
        styleChip(clearFilterChip, false)
    }

    private fun openBeanFilterPicker() {
        val app = application as MobileApplication
        val journal = app.journalResult.getOrNull()
        val seen = linkedMapOf<String, String>()
        allRows.forEach { entry ->
            val notes = journal?.find(entry.id)?.notes ?: return@forEach
            val beanId = notes.beanId ?: return@forEach
            val fallback = notes.beanName ?: return@forEach
            seen.putIfAbsent(beanId, app.beanDisplayNameFor(beanId, fallback))
        }
        val labels = mutableListOf(getString(R.string.history_filter_all))
        val ids = mutableListOf<String?>(null)
        seen.forEach { (id, name) ->
            labels += if (id == filterBeanId) "✓ $name" else name
            ids += id
        }
        val dialog = AppDialog.choices(host, getString(R.string.history_filter_bean_picker_title), labels) { index ->
            filterBeanId = ids[index]
            filterBeanLabel = if (index == 0) null else seen[ids[index]]
            applyFiltersAndBind()
        }
        host.trackDialog(dialog)
    }

    private fun openCurveFilterPicker() {
        val app = application as MobileApplication
        val seen = linkedMapOf<String, String>()
        allRows.forEach { entry ->
            seen.putIfAbsent(entry.curveId, historyShotTitle(host, app, entry))
        }
        val labels = mutableListOf(getString(R.string.history_filter_all))
        val ids = mutableListOf<String?>(null)
        seen.forEach { (id, name) ->
            labels += if (id == filterCurveId) "✓ $name" else name
            ids += id
        }
        val dialog = AppDialog.choices(host, getString(R.string.history_filter_curve_picker_title), labels) { index ->
            filterCurveId = ids[index]
            filterCurveLabel = if (index == 0) null else seen[ids[index]]
            applyFiltersAndBind()
        }
        host.trackDialog(dialog)
    }

    private fun applyFiltersAndBind(sourceUnavailable: Boolean = false) {
        updateFilterChipVisuals()
        val app = application as MobileApplication
        val journal = app.journalResult.getOrNull()
        val q = searchQuery.trim().lowercase(java.util.Locale.ROOT)
        rows = if (sourceUnavailable) emptyList() else allRows.filter { entry ->
            val notes = journal?.find(entry.id)?.notes
            if (filterBeanId != null && notes?.beanId != filterBeanId) return@filter false
            if (filterCurveId != null && entry.curveId != filterCurveId) return@filter false
            if (filterNotesOnly) {
                val hasNote = notes != null && (notes.taste.isNotBlank() || notes.nextAdjustment.isNotBlank() ||
                    notes.grind.isNotBlank() || notes.curveExpectation.isNotBlank())
                if (!hasNote) return@filter false
            }
            if (q.isNotEmpty()) {
                val curveName = historyShotTitle(host, app, entry).lowercase(java.util.Locale.ROOT)
                val beanName = notes?.beanName?.let { app.beanDisplayNameFor(notes.beanId, it) }
                    ?.lowercase(java.util.Locale.ROOT).orEmpty()
                val taste = notes?.taste?.lowercase(java.util.Locale.ROOT).orEmpty()
                val nextAdj = notes?.nextAdjustment?.lowercase(java.util.Locale.ROOT).orEmpty()
                if (q !in curveName && q !in beanName && q !in taste && q !in nextAdj) return@filter false
            }
            true
        }
        sources.setCount(rows.size.takeUnless { sourceUnavailable })
        if (sourceUnavailable) {
            emptyTitle.text = getString(if (showJournal) R.string.journal_unavailable else R.string.history_unavailable)
            emptyMessage.text = getString(if (showJournal) R.string.journal_unavailable else R.string.history_unavailable_message)
            emptyAction.visibility = View.GONE
        } else if (hasActiveFilter() && allRows.isNotEmpty() && rows.isEmpty()) {
            emptyTitle.text = getString(R.string.history_filter_empty_title)
            emptyMessage.text = getString(R.string.history_filter_empty_message)
            emptyAction.text = getString(R.string.history_filter_clear)
            emptyAction.visibility = View.VISIBLE
            emptyAction.setOnClickListener {
                searchQuery = ""
                filterBeanId = null; filterBeanLabel = null
                filterCurveId = null; filterCurveLabel = null
                filterNotesOnly = false
                searchInput?.setText("")
                applyFiltersAndBind()
            }
        } else {
            emptyTitle.text = getString(if (showJournal) R.string.journal_empty else R.string.history_empty_title)
            emptyMessage.text = getString(if (showJournal) R.string.journal_empty_hint else R.string.history_empty_message)
            emptyAction.text = getString(if (showJournal) R.string.journal_migrate else R.string.history_select_curve)
            emptyAction.visibility = View.VISIBLE
            emptyAction.setOnClickListener {
                if (showJournal) migrateRecent() else host.select(TaskDestination.CURVES)
            }
        }
        adapter.replaceRows(rows)
        listStates[showJournal]?.let { historyList.onRestoreInstanceState(it) }
        renderSelection()
        adapter.notifyDataSetChanged()
        lastRenderedFingerprint = currentFingerprint()
    }
    private fun renderSelection(refresh: Boolean = false) {
        val previousId = selectedIds[showJournal]
        val previousSelection = rows.firstOrNull { it.id == previousId }
        if (previousSelection == null) collection.detailRequested = false
        val selected = previousSelection ?: if (compact) null else rows.firstOrNull()
        if (selected == null) selectedIds.remove(showJournal) else selectedIds[showJournal] = selected.id
        if (selected?.id != previousId) adapter.notifyDataSetChanged()

        val preview = selected?.let { host.historyPreview(it) }
        val selectionTag = selected?.let { "history-selection-${it.id}" }
        if (!refresh && detailContent.tag == selectionTag && detailContent.childCount > 0) {
            val previous = renderedPreview
            if (previous == preview) return
            if (previous != null && preview != null && previous.hasSamePreviewExceptNotes(preview) &&
                host.refreshHistoryPreviewNotes(detailContent, preview)) {
                renderedPreview = preview
                return
            }
        }
        renderedPreview = preview
        detailContent.removeAllViews()
        detailContent.tag = selectionTag
        if (preview == null) {
            HoyiUi.label(host, detailContent, getString(R.string.history_select_record), 18)
            if (rows.isNotEmpty()) style.addEmptyHistoryCompare(host, detailContent)
            return
        }
        host.renderHistoryPreview(detailContent, preview, recoverTiming = collection.detailRequested, openFullPage = {
            startActivity(Intent(host, HistoryDetailActivity::class.java).putExtra("shotId", preview.entry.id))
        }, visual = visual, onReadFailure = {
            if (renderedPreview === preview) {
                renderedPreview = null
                lastRenderedFingerprint = null
            }
        }, onShotDeleted = {
            renderedPreview = null
            lastRenderedFingerprint = null
            render()
        }, onLaunchBeanPrep = { prepIntent ->
            brewFromHistory.launch(prepIntent)
        })
        val inlineDetailBack = TaskLayoutPolicy.inlineHistoryDetailBack(
            resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT,
            resources.configuration.smallestScreenWidthDp,
        )
        if (inlineDetailBack) {
            val title = detailContent.findViewWithTag<LinearLayout>("product/history/title-row")
            val back = portraitDetailBack
            if (title != null && back != null) {
                (back.parent as? android.view.ViewGroup)?.removeView(back)
                back.text = ""
                back.contentDescription = getString(R.string.history_back_to_list)
                back.tooltipText = getString(R.string.history_back_to_list)
                back.setPadding(dp(12), dp(12), dp(12), dp(12))
                back.compoundDrawablePadding = 0
                back.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    HomeVisualIcon.drawable(host, "back", back.currentTextColor,
                        currentTint = { back.currentTextColor }, strokeDp = 1.7f),
                    null, null, null,
                )
                title.addView(back, 0, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
            }
        }
    }
    private fun rememberList() {
        if (::historyList.isInitialized && historyList.isShown && !historyList.isLayoutRequested && historyList.childCount > 0)
            historyList.onSaveInstanceState()?.let { listStates[showJournal] = it }
    }
    private fun showList() {
        collection.detailRequested = false
        updateBack(false)
        historyList.post { listStates[showJournal]?.let { historyList.onRestoreInstanceState(it) } }
    }
    private fun updateBack(active: Boolean) {
        // MainActivity checks consumeBack only for the visible tab.
    }
    fun consumeBack():Boolean { if (compact && collection.detailRequested) {showList();return true};return false }
    override fun onPause() { toolsDialog?.dismiss(); toolsDialog = null; rememberList(); super.onPause() }
    override fun onDestroyView() { lastRenderedFingerprint = null; super.onDestroyView() }
    override fun onDestroy() { updateBack(false); super.onDestroy() }
    private fun dp(value: Int) = HoyiUi.dp(host, value)
    companion object {
        const val EXTRA_HISTORY_SOURCE = "historySource"
        const val SOURCE_JOURNAL = "journal"
        private const val EXPORT_HISTORY = 41
        private const val IMPORT_LEGACY = 42
        private const val EXPORT_JOURNAL = 43
    }
}
