package io.openhoyi.mobile

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import io.openhoyi.bean.BeanInventory

/** Local inventory only. Does not own any machine/scale session. */
class BeanInventoryFragment : androidx.fragment.app.Fragment() {
    private val host get() = requireActivity() as MainActivity
    private val pageHost by lazy { android.widget.FrameLayout(host) }
    private val productStyle by lazy { TaskProductVisualStyle(host) }
    private var listScroll: ScrollView? = null
    private var savedScrollY = 0
    private var pendingListRestore = false
    private var selectedBatchId: String? = null
    private var detailRequested = false
    private var showArchived = false
    private var collection: TaskCollectionLayout? = null
    private var compact = true
    private var backCallback: android.window.OnBackInvokedCallback? = null
    private var lastRenderedFingerprint: TabRenderFingerprint.BeanTab? = null
    private val rerender: Runnable = Runnable { render() }
    private val brewFromBean = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK) return@registerForActivityResult
        val curveId = result.data?.getStringExtra(BeanPreparationActivity.RESULT_START_CURVE_ID)?.takeIf { it.isNotBlank() }
        if (isAdded) {
            if (curveId != null) {
                host.scheduleUseCurveFromResult(curveId, slot = 7)
            } else {
                host.scheduleOpenExtractionFromResult(slot = 7)
            }
        }
    }
    override fun onCreateView(inflater: android.view.LayoutInflater, container: android.view.ViewGroup?, savedInstanceState: Bundle?): View {
        savedScrollY = savedInstanceState?.getInt("listScrollY") ?: 0
        selectedBatchId = savedInstanceState?.getString("selectedBatchId")
        detailRequested = savedInstanceState?.getBoolean("detailRequested") ?: false
        showArchived = savedInstanceState?.getBoolean("showArchived") ?: false
        render()
        return pageHost
    }
    private fun rememberList() {
        listScroll?.takeIf { !pendingListRestore && it.isShown && !it.isLayoutRequested }?.let { savedScrollY = it.scrollY }
    }
    override fun onPause() { rememberList(); super.onPause() }
    override fun onSaveInstanceState(outState: Bundle) {
        rememberList()
        outState.putInt("listScrollY", savedScrollY)
        outState.putString("selectedBatchId", selectedBatchId)
        outState.putBoolean("detailRequested", collection?.detailRequested ?: detailRequested)
        outState.putBoolean("showArchived", showArchived)
        super.onSaveInstanceState(outState)
    }
    private fun currentFingerprint(): TabRenderFingerprint.BeanTab {
        val app = host.application as MobileApplication
        val cfg = resources.configuration
        val inventory = app.beanInventoryResult.getOrNull()
        val defaultCfg = app.defaultBeanPreferences.current()
        return TabRenderFingerprint.BeanTab(
            inventoryAvailable = inventory != null,
            inventoryRevision = inventory?.revision ?: -1L,
            metadataRevision = app.beanMetadataResult.getOrNull()?.revision ?: -1L,
            journalRevision = app.journalResult.getOrNull()?.revision ?: -1L,
            libraryRevision = app.libraryRevision,
            showArchived = showArchived,
            selectedBatchId = selectedBatchId,
            todayEpochDay = java.time.LocalDate.now().toEpochDay(),
            studio = productStyle.studio,
            localeTag = cfg.locales[0].toLanguageTag(),
            fontScale = cfg.fontScale,
            uiMode = cfg.uiMode,
            defaultBeanId = defaultCfg?.beanId,
            defaultBeanDoseMg = defaultCfg?.doseMg,
        )
    }
    override fun onResume() {
        super.onResume()
        if (TabRenderFingerprint.shouldSkipResumeRender(pageHost.childCount > 0, lastRenderedFingerprint, currentFingerprint())) {
            return
        }
        render()
    }
    override fun onDestroyView() {
        lastRenderedFingerprint = null
        super.onDestroyView()
    }
    override fun onDestroy() { updateBack(false); super.onDestroy() }
    private fun restoreListWhenReady() {
        val scroll = listScroll ?: return
        if (pendingListRestore && scroll.isShown && scroll.height > 0 && scroll.getChildAt(0).height > 0) {
            scroll.scrollTo(0, savedScrollY)
            pendingListRestore = false
        }
    }
    private fun showList() {
        detailRequested = false; collection?.detailRequested = false; updateBack(false)
        listScroll?.post { restoreListWhenReady() }
    }
    private fun updateBack(active: Boolean) {
        // MainActivity checks consumeBack only for the visible tab.
    }
    fun consumeBack():Boolean {
        if (compact && collection?.detailRequested == true) {showList();return true}
        return false
    }
    private fun render() {
        rememberList()
        detailRequested = collection?.detailRequested ?: detailRequested
        collection = null; listScroll = null
        updateBack(false)
        val (root,body) = productStyle.fragmentPage(host, getString(R.string.beans_title), getString(R.string.beans_subtitle))
        pageHost.removeAllViews();pageHost.addView(root)
        TaskPageFrame.refreshInsets(pageHost)
        val inventory = host.beanInventory(body) ?: run {
            lastRenderedFingerprint = currentFingerprint()
            return
        }
        val app = host.application as MobileApplication
        val allBatches = inventory.batches()
        val numberFormat = java.text.NumberFormat.getIntegerInstance(resources.configuration.locales[0])
        val batchNumberById = HashMap<String, String>(allBatches.size * 2)
        allBatches.forEachIndexed { index, entry ->
            batchNumberById[entry.batch.id] = numberFormat.format(index + 1)
        }
        fun batchNumber(batchId: String): String = batchNumberById[batchId] ?: getString(R.string.beans_not_set)
        val archivedBatches = allBatches.filter { app.isBatchArchived(it.batch.id) }
        val activeBatches = allBatches.filterNot { app.isBatchArchived(it.batch.id) }
        val batches = if (showArchived || activeBatches.isEmpty()) allBatches else activeBatches
        val radius = productStyle.dp(12)
        val photoFill = wallpaperTint(productStyle.surface)
        val regions = body.tag as BeanPageRegions
        val tools = if (allBatches.isEmpty()) null else object : LinearLayout(host) {
            private val rows = mutableListOf<List<View>>()
            private val gap = HoyiUi.dp(host, TaskVisualTokens.RELATED_GAP_DP)
            init {
                orientation = HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
                val limit = if (bounded) MeasureSpec.getSize(widthMeasureSpec) else Int.MAX_VALUE
                rows.clear()
                var current = mutableListOf<View>()
                var rowWidth = 0
                var widest = 0
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    if (child.visibility == View.GONE) continue
                    child.measure(
                        if (bounded) MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST) else MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                    )
                    val needed = child.measuredWidth + if (current.isEmpty()) 0 else gap
                    if (bounded && current.isNotEmpty() && rowWidth + needed > limit) {
                        rows += current; widest = maxOf(widest, rowWidth)
                        current = mutableListOf(); rowWidth = 0
                    }
                    rowWidth += child.measuredWidth + if (current.isEmpty()) 0 else gap
                    current += child
                }
                if (current.isNotEmpty()) { rows += current; widest = maxOf(widest, rowWidth) }
                val height = rows.sumOf { row -> row.maxOf { it.measuredHeight } } + gap * (rows.size - 1).coerceAtLeast(0)
                setMeasuredDimension(resolveSize(widest, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
                var y = 0
                rows.forEach { row ->
                    val rowH = row.maxOf { it.measuredHeight }
                    val rowW = row.sumOf { it.measuredWidth } + gap * (row.size - 1).coerceAtLeast(0)
                    var start = (width - rowW).coerceAtLeast(0)
                    row.forEach { child ->
                        val top = y + (rowH - child.measuredHeight) / 2
                        val left = if (rtl) width - start - child.measuredWidth else start
                        child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
                        start += child.measuredWidth + gap
                    }
                    y += rowH + gap
                }
            }
        }.apply {
            inventoryLink(this, getString(R.string.beans_add)) {
                startActivity(Intent(host, BeanEntryActivity::class.java))
            }.apply {
                tag = "product/inventory/add"
                if (productStyle.studio) {
                    productStyle.button(this, primary = true)
                    minHeight = HoyiUi.dp(host, 48)
                    minimumHeight = minHeight
                }
                maxWidth = HoyiUi.dp(host, 200)
                layoutParams = LinearLayout.LayoutParams(-2, -2)
            }
            inventoryLink(this, getString(R.string.today_menu_title)) {
                startActivity(Intent(host, TodayBeanMenuActivity::class.java))
            }.apply {
                tag = "product/inventory/today-menu"
                contentDescription = getString(R.string.today_menu_open_cd)
                if (productStyle.studio) {
                    productStyle.button(this, outline = true)
                    background = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(productStyle.selected),
                        productStyle.shape(productStyle.surface, outline = true, radius = 999),
                        productStyle.shape(android.graphics.Color.WHITE, radius = 999),
                    )
                    StudioCapsuleGeometry.applyTo(this, heightDp = 48f, verticalPaddingDp = 8, baseTextMarginDp = 12f, leadingIconDp = 16f)
                }
                HomeVisualIcon.buttonIcon(this, "todayMenu", iconSizeDp = 16)
                maxWidth = HoyiUi.dp(host, 200)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = HoyiUi.dp(host, TaskVisualTokens.RELATED_GAP_DP)
                }
            }
            inventoryLink(this, getString(R.string.beans_ledger)) {
                startActivity(Intent(host, BeanLedgerActivity::class.java))
            }.apply {
                if (productStyle.studio) productStyle.button(this, outline = true)
                maxWidth = HoyiUi.dp(host, 200)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = HoyiUi.dp(host, TaskVisualTokens.RELATED_GAP_DP)
                }
            }
            inventoryLink(this, getString(R.string.ai_quick_entry)) {
                startActivity(Intent(host, AiChatActivity::class.java))
            }.apply {
                tag = "product/inventory/ai-entry"
                if (productStyle.studio) productStyle.button(this, outline = true)
                HomeVisualIcon.buttonIcon(this, "spark", iconSizeDp = 16)
                maxWidth = HoyiUi.dp(host, 180)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = HoyiUi.dp(host, TaskVisualTokens.RELATED_GAP_DP)
                }
            }
        }
        val header = regions.header.installInventoryHeader(productStyle, activeBatches.ifEmpty { allBatches }, tools).apply {
            protectRoundedBackdropContent(productStyle.surface, radius, clipContent = true, photoFill = photoFill)
            tag = "product/inventory/header"; gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false
            foreground = if (productStyle.studio) null else inventoryRules(bottom = true)
        }
        body.tag = regions.copy(header = header)
        (header.layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
        if (allBatches.isEmpty()) {
            val dock=TaskActionDock(host,edgeInsetDp=0)
            host.beanActions(body).addView(dock,LinearLayout.LayoutParams(-1,-2))
            HoyiUi.button(host,dock,getString(R.string.beans_add),primary=true) {
                startActivity(Intent(host,BeanEntryActivity::class.java))
            }.apply { tag = "product/inventory/add"; keepOwnBackdropTreatment() }
            HoyiUi.button(host, dock, getString(R.string.ai_quick_entry)) {
                startActivity(Intent(host, AiChatActivity::class.java))
            }.apply {
                tag = "product/inventory/ai-entry"
                productStyle.button(this, outline = true)
                HomeVisualIcon.buttonIcon(this, "spark", iconSizeDp = 16)
                keepOwnBackdropTreatment()
            }
            HoyiUi.button(host, dock, getString(R.string.today_menu_title)) {
                startActivity(Intent(host, TodayBeanMenuActivity::class.java))
            }.apply {
                tag = "product/inventory/today-menu"
                contentDescription = getString(R.string.today_menu_open_cd)
                productStyle.button(this, outline = true)
                if (productStyle.studio) {
                    background = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(productStyle.selected),
                        productStyle.shape(productStyle.surface, outline = true, radius = 999),
                        productStyle.shape(android.graphics.Color.WHITE, radius = 999),
                    )
                }
                HomeVisualIcon.buttonIcon(this, "todayMenu", iconSizeDp = 16)
                keepOwnBackdropTreatment()
            }
            collection = null; selectedBatchId = null; detailRequested = false
            val list = host.beanList(body)
            listScroll = list.parent as ScrollView
            val empty = HoyiUi.card(host, list, getString(R.string.beans_empty)).apply {
                tag = "product/inventory/empty-card"
                keepOwnBackdropTreatment()
            }
            HoyiUi.label(host, empty, getString(R.string.beans_empty_hint), 16, muted = true)
            lastRenderedFingerprint = currentFingerprint()
            return
        }
        if (batches.none { it.batch.id == selectedBatchId }) {
            selectedBatchId = batches.first().batch.id
            detailRequested = false
        }
        val panes = TaskCollectionLayout(host).also { collection = it }
        if (!productStyle.studio) panes.foreground = inventoryRules(vertical = {
            if (panes.orientation == LinearLayout.HORIZONTAL && panes.browserBody.isShown && panes.detailBody.isShown) {
                val browser = panes.browserBody; val detail = panes.detailBody
                listOf(if (browser.left < detail.left) (browser.right + detail.left) / 2f else (detail.right + browser.left) / 2f)
            } else emptyList()
        })
        body.addView(panes, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = productStyle.dp(8) })
        productStyle.add(panes.browserBody, productStyle.text(getString(R.string.inventory_visual_in_stock), TaskProductVisualStyle.section,
            "product/inventory/list-title").apply { protectRoundedBackdropContent(productStyle.surface, radius, photoFill = photoFill) })
        val list = host.beanList(panes.browserBody)
        listScroll = list.parent as ScrollView
        listScroll?.apply {
            tag = "product/inventory/list-scroll"
            protectRoundedBackdropContent(productStyle.surface, radius, clipContent = true, photoFill = photoFill, photoContentEnd = {
                list.getChildAt(list.childCount - 1)
            })
        }
        (listScroll!!.layoutParams as LinearLayout.LayoutParams).topMargin = productStyle.dp(14)
        pendingListRestore = true
        listScroll?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> restoreListWhenReady() }
        listScroll?.post { restoreListWhenReady() }
        val portrait = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        val back = productStyle.button(HoyiUi.button(host, panes.detailBody, getString(R.string.beans_back_to_list)) { showList() })
        val metadata = host.beanList(panes.detailBody).apply {
            tag = "inventory-batch-metadata"
            setPaddingRelative(0, 0, productStyle.dp(12), 0)
            clipToPadding = false
            // The ScrollView fills the viewport; its empty tail should still show the photo.
            protectPhotoSection(productStyle, photoContentEnd = { getChildAt(childCount - 1) })
        }
        val actionRegion = object : LinearLayout(host) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val inline = View.MeasureSpec.getSize(widthMeasureSpec) >= productStyle.dp(480)
                orientation = if (inline) HORIZONTAL else VERTICAL
                for (index in 0 until childCount) (getChildAt(index).layoutParams as LayoutParams).apply {
                    width = if (inline) 0 else -1; weight = if (inline) 1f else 0f
                    marginStart = if (inline && index > 0) productStyle.dp(8) else 0
                    topMargin = if (!inline && index > 0) productStyle.dp(8) else 0
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply { gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false; tag = "product/inventory/actions" }
        val dock = productStyle.column("product/inventory/dock").apply { protectPhotoSection(productStyle) }
        panes.detailBody.addView(dock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = productStyle.dp(8) })
        dock.addView(actionRegion, LinearLayout.LayoutParams(-1, -2))
        val consumptionHint = productStyle.row("product/inventory/consumption-hint").apply { gravity = Gravity.TOP }
        consumptionHint.addView(HomeVisualIcon(host, "info", productStyle.muted), LinearLayout.LayoutParams(productStyle.dp(24), productStyle.dp(24)))
        consumptionHint.addView(productStyle.text(getString(R.string.inventory_visual_consumption_hint), TaskProductVisualStyle.auxiliary,
            "product/inventory/consumption-hint/text", true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = productStyle.dp(8) })
        productStyle.add(dock, consumptionHint, 8)
        val rowButtons = mutableMapOf<String, View>()
        fun showSelected() {
            val item = batches.single { it.batch.id == selectedBatchId }
            val resolvedName = app.beanDisplayNameFor(item.batch.bean.id, item.batch.bean.name)
            val isArchived = app.isBatchArchived(item.batch.id)
            metadata.removeAllViews(); actionRegion.removeAllViews()
            val beanName = productStyle.text(resolvedName, TaskProductVisualStyle.title, "product/inventory/bean-name")
            val badge = productStyle.text(
                getString(R.string.beans_batch_id, batchNumber(item.batch.id)) +
                    if (isArchived) " · ${getString(R.string.beans_archived_badge)}" else "",
                TaskProductVisualStyle.auxiliary, "product/inventory/batch-badge", true,
            ).apply {
                setPadding(productStyle.dp(8), productStyle.dp(4), productStyle.dp(8), productStyle.dp(4))
                background = productStyle.shape(productStyle.disabled)
            }
            val effectiveRoastedOn = beanInventoryV3Support.effectiveRoastedOn(app, item.batch)
            val editProfileBtn = android.widget.ImageButton(host).apply {
                tag = "product/inventory/edit-profile"
                contentDescription = getString(R.string.bean_v3_edit_profile)
                setImageDrawable(HomeVisualIcon.drawable(host, "edit", productStyle.muted))
                setPadding(productStyle.dp(10), productStyle.dp(10), productStyle.dp(10), productStyle.dp(10))
                minimumWidth = productStyle.dp(48)
                minimumHeight = productStyle.dp(48)
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(productStyle.selected),
                    null, productStyle.shape(android.graphics.Color.WHITE, radius = 999),
                )
                setOnClickListener {
                    beanInventoryV3Support.openEditProfile(host, item.batch.id)
                }
            }
            val printLabelBtn = android.widget.ImageButton(host).apply {
                tag = "product/inventory/print-label"
                contentDescription = getString(R.string.label_print_bean_entry)
                setImageDrawable(HomeVisualIcon.drawable(host, "print", productStyle.muted))
                setPadding(productStyle.dp(12), productStyle.dp(12), productStyle.dp(12), productStyle.dp(12))
                minimumWidth = productStyle.dp(48)
                minimumHeight = productStyle.dp(48)
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(productStyle.selected),
                    null, productStyle.shape(android.graphics.Color.WHITE, radius = 999),
                )
                setOnClickListener {
                    startActivity(LabelPrintActivity.intentForBean(host, item.batch.id))
                }
            }
            val name = object : LinearLayout(host) {
                init {
                    orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false
                    tag = "product/inventory/name"
                    addView(beanName, LayoutParams(-2, -2))
                    addView(badge, LayoutParams(-2, -2).apply { marginStart = productStyle.dp(12) })
                    addView(editProfileBtn, LayoutParams(productStyle.dp(48), productStyle.dp(48)).apply { marginStart = productStyle.dp(4) })
                    addView(printLabelBtn, LayoutParams(productStyle.dp(48), productStyle.dp(48)).apply { marginStart = productStyle.dp(2) })
                }
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val natural = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    beanName.measure(natural, natural); badge.measure(natural, natural); editProfileBtn.measure(natural, natural); printLabelBtn.measure(natural, natural)
                    val available = (View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                    val fits = View.MeasureSpec.getMode(widthMeasureSpec) == View.MeasureSpec.UNSPECIFIED ||
                        beanName.measuredWidth + productStyle.dp(18) + badge.measuredWidth + editProfileBtn.measuredWidth + printLabelBtn.measuredWidth <= available
                    (beanName.layoutParams as LayoutParams).apply { width = if (fits) -2 else 0; weight = if (fits) 0f else 1f }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
            productStyle.add(metadata, name)
            val flavorText = app.beanFlavorFor(item.batch.bean.id)
            val flavorRow = productStyle.row("product/inventory/flavor").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = productStyle.dp(48)
                isClickable = true
                isFocusable = true
                productStyle.clickable(this)
                setPadding(productStyle.dp(2), productStyle.dp(4), productStyle.dp(2), productStyle.dp(4))
                contentDescription = getString(R.string.beans_flavor) + "：" + (flavorText ?: getString(R.string.beans_flavor_empty))
                setOnClickListener {
                    host.showBeanFlavorEditorDialog(item.batch.bean.id, resolvedName) { rerender.run() }
                }
            }
            val flavorTextCol = productStyle.column("product/inventory/flavor-text")
            productStyle.add(flavorTextCol, productStyle.text(getString(R.string.beans_flavor),
                TaskProductVisualStyle.auxiliary, "product/inventory/flavor/label", true))
            productStyle.add(flavorTextCol, productStyle.text(
                flavorText ?: getString(R.string.beans_flavor_empty),
                TaskProductVisualStyle.body,
                "product/inventory/flavor/value",
                secondary = flavorText == null,
            ).apply {
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, 2)
            flavorRow.addView(flavorTextCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = productStyle.dp(8) })
            flavorRow.addView(HomeVisualIcon(host, "edit", productStyle.muted).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(productStyle.dp(18), productStyle.dp(18)))
            productStyle.add(metadata, flavorRow, 4)
            val balance = productStyle.row("product/inventory/balance-summary").apply { gravity = Gravity.CENTER_VERTICAL }
            val quantity = productStyle.quantity(BeanQuantity.formatGrams(item.balanceMg), "g", TaskProductVisualStyle.largeValue,
                "product/inventory/balance").apply {
                contentDescription = getString(R.string.beans_balance, BeanQuantity.formatGrams(item.balanceMg))
            }
            if (productStyle.studio) {
                quantity.visibility = View.GONE
                balance.addView(quantity, LinearLayout.LayoutParams(0, 0))
                val dotRow = productStyle.row().apply { gravity = Gravity.BOTTOM }
                dotRow.addView(StudioDotMatrixView(host, dotPitchSp = 5.4f, dotColor = productStyle.ink, alignStart = true).apply {
                    value = BeanQuantity.formatGrams(item.balanceMg)
                    contentDescription = quantity.contentDescription
                }, LinearLayout.LayoutParams(-2, -2))
                dotRow.addView(productStyle.text("g", TaskProductVisualStyle.section, secondary = true),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = productStyle.dp(6) })
                balance.addView(dotRow, LinearLayout.LayoutParams(0, -2, 1f))
            } else {
                balance.addView(quantity, LinearLayout.LayoutParams(0, -2, 1f))
            }
            val initial = productStyle.column("product/inventory/initial")
            productStyle.add(initial, productStyle.text(getString(R.string.beans_balance_label), TaskProductVisualStyle.auxiliary, secondary = true))
            productStyle.add(initial, productStyle.text(getString(R.string.beans_initial, BeanQuantity.formatGrams(item.batch.initialMg)), TaskProductVisualStyle.body))
            balance.addView(initial, LinearLayout.LayoutParams(-2, -2).apply { marginStart = productStyle.dp(16) })
            productStyle.add(metadata, balance, 8)
            val ratio = if (item.batch.initialMg > 0) item.balanceMg.toDouble() / item.batch.initialMg else null
            val progress = productStyle.row("product/inventory/ratio").apply { gravity = Gravity.CENTER_VERTICAL }
            if (ratio != null) progress.addView(android.widget.ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000; this.progress = (ratio.coerceIn(0.0, 1.0) * max).toInt()
                fun track(color: Int) = productStyle.shape(color, radius = 12)
                progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(track(productStyle.disabled),
                    android.graphics.drawable.ScaleDrawable(track(productStyle.primary), Gravity.START, 1f, -1f))).apply {
                    setId(0, android.R.id.background); setId(1, android.R.id.progress)
                }
                setPadding(0, 0, 0, 0); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(0, productStyle.dp(8), 1f).apply { marginEnd = productStyle.dp(16) })
            progress.addView(productStyle.text(ratio?.let { java.text.NumberFormat.getPercentInstance(resources.configuration.locales[0]).format(it) }
                ?: "—", TaskProductVisualStyle.auxiliary, "product/inventory/ratio-value", true).apply {
                contentDescription = getString(R.string.batch_remaining_ratio) + " " + text
            })
            productStyle.add(metadata, progress)
            beanInventoryV3Support.addTimelineIfNeeded(host, app, productStyle, metadata, item.batch)
            productStyle.divider(metadata, 2, 2)
            val dates = productStyle.row("product/inventory/dates").apply {
                if (portrait) orientation = LinearLayout.VERTICAL
                if (productStyle.studio) {
                    setPadding(productStyle.dp(14), productStyle.dp(12), productStyle.dp(14), productStyle.dp(12))
                    background = productStyle.shape(productStyle.surface, radius = 16)
                    keepOwnBackdropTreatment()
                }
            }
            val effectiveOpenedOn = app.beanEffectiveOpenedOn(item.batch)
            listOf(R.string.beans_purchased to item.batch.purchasedOn, R.string.beans_roasted to effectiveRoastedOn,
                R.string.beans_opened to effectiveOpenedOn).forEachIndexed { index, (label, date) ->
                val cell = productStyle.column("product/inventory/dates/$index").apply {
                    setPaddingRelative(if (portrait || index == 0) 0 else productStyle.dp(16), 0, productStyle.dp(16), 0)
                    if (index == 1) {
                        isClickable = true
                        isFocusable = true
                        productStyle.clickable(this)
                        setOnClickListener {
                            beanInventoryV3Support.openRoastedDatePicker(host, item.batch.id, effectiveRoastedOn) { rerender.run() }
                        }
                    } else if (index == 2) {
                        isClickable = true
                        isFocusable = true
                        productStyle.clickable(this)
                        setOnClickListener {
                            host.showBeanOpenedDatePicker(item.batch.id, effectiveOpenedOn) { rerender.run() }
                        }
                    }
                }
                productStyle.add(cell, productStyle.text(getString(label), TaskProductVisualStyle.auxiliary,
                    "product/inventory/dates/$index/label", true))
                val valueText = if (index == 2 && date == null) {
                    "${getString(R.string.beans_not_set)} · ${getString(R.string.beans_opened_today)}"
                } else {
                    date?.toString() ?: getString(R.string.beans_not_set)
                }
                productStyle.add(cell, productStyle.text(valueText, TaskProductVisualStyle.body,
                    "product/inventory/dates/$index/value", secondary = index == 2 && date == null), 8)
                if (index == 1) {
                    beanInventoryV3Support.phaseOrRestingBadge(host, app, item.batch, date)?.let { resting ->
                        productStyle.add(cell, productStyle.text(resting, TaskProductVisualStyle.auxiliary,
                            "product/inventory/dates/resting").apply {
                            setTextColor(productStyle.accent)
                        }, 4)
                    }
                }
                dates.addView(cell, if (portrait) LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (index == 0) 0 else productStyle.dp(12) } else LinearLayout.LayoutParams(0, -2, 1f))
            }
            if (!productStyle.studio) dates.foreground = inventoryRules(vertical = {
                if (portrait) emptyList() else (1 until dates.childCount).map { index -> dates.getChildAt(index).let {
                    if (dates.layoutDirection == View.LAYOUT_DIRECTION_RTL) it.right.toFloat() else it.left.toFloat()
                } }
            })
            productStyle.add(metadata, dates, if (productStyle.studio) 8 else 0)
            beanInventoryV3Support.addBentoCards(host, app, productStyle, metadata, item.batch, resolvedName) { rerender.run() }
            // Default recipe & recent shots brewed with this bean (B5 loop)
            val journalEntries = app.journalResult.getOrNull()?.entries().orEmpty()
            val boundCurveId = app.resolvedDefaultCurveIdForBean(item.batch.bean.id, journalEntries)
            val boundCurveItem = boundCurveId?.let { runCatching { app.curves.find(it) }.getOrNull() }
            val lastDoseMg = app.lastDoseMgForBean(item.batch.bean.id, journalEntries)
            val lastGrind = app.lastGrindForBean(item.batch.bean.id, journalEntries)
            val dialInNote = app.latestDialInNoteForBean(item.batch.bean.id, journalEntries)
            val beanShots = app.beanShotsFor(item.batch.bean.id, journalEntries)
            val brewLoopCard = productStyle.column("product/inventory/brew-loop").apply {
                if (productStyle.studio) {
                    setPadding(productStyle.dp(14), productStyle.dp(12), productStyle.dp(14), productStyle.dp(12))
                    background = productStyle.shape(productStyle.surface, outline = true, radius = 16)
                    keepOwnBackdropTreatment()
                }
            }
            productStyle.add(metadata, brewLoopCard, 12)
            productStyle.add(brewLoopCard, productStyle.text(getString(R.string.beans_brew_loop_title), TaskProductVisualStyle.section,
                "product/inventory/brew-loop/title"))
            if (productStyle.studio) {
                DefaultBeanUi.addStudioBrewLoopSlots(
                    activity = host,
                    app = app,
                    style = productStyle,
                    parent = brewLoopCard,
                    beanId = item.batch.bean.id,
                    batchId = item.batch.id,
                    beanName = resolvedName,
                    boundCurveItem = boundCurveItem,
                    onPickCurve = {
                        host.showBeanCurvePickerDialog(boundCurveId, allowClear = true) { pickedId ->
                            runCatching { app.beanMetadataResult.getOrThrow().setDefaultCurveId(item.batch.bean.id, pickedId) }
                            rerender.run()
                        }
                    },
                    onChanged = { rerender.run() },
                )
            } else {
                DefaultBeanUi.addDefaultBeanRow(
                    activity = host,
                    app = app,
                    style = productStyle,
                    parent = brewLoopCard,
                    beanId = item.batch.bean.id,
                    batchId = item.batch.id,
                    beanName = resolvedName,
                    tagPrefix = "product/inventory",
                    onChanged = { rerender.run() },
                )
                productStyle.divider(brewLoopCard, 4, 2)
                val curveRow = productStyle.row("product/inventory/default-curve").apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = productStyle.dp(48)
                    isClickable = true
                    isFocusable = true
                    productStyle.clickable(this)
                    setPadding(productStyle.dp(4), productStyle.dp(6), productStyle.dp(4), productStyle.dp(6))
                    setOnClickListener {
                        host.showBeanCurvePickerDialog(boundCurveId, allowClear = true) { pickedId ->
                            runCatching { app.beanMetadataResult.getOrThrow().setDefaultCurveId(item.batch.bean.id, pickedId) }
                            rerender.run()
                        }
                    }
                }
                val curveCol = productStyle.column()
                productStyle.add(curveCol, productStyle.text(getString(R.string.beans_default_curve_label), TaskProductVisualStyle.auxiliary, secondary = true))
                productStyle.add(curveCol, productStyle.text(
                    boundCurveItem?.name ?: getString(R.string.beans_default_curve_unset),
                    TaskProductVisualStyle.body,
                    "product/inventory/default-curve/value",
                    secondary = boundCurveItem == null,
                ), 2)
                curveRow.addView(curveCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = productStyle.dp(8) })
                curveRow.addView(HomeVisualIcon(host, "chevron", productStyle.muted), LinearLayout.LayoutParams(productStyle.dp(18), productStyle.dp(18)))
                productStyle.add(brewLoopCard, curveRow, 6)
            }
            val lastParams = listOfNotNull(
                lastDoseMg?.let { getString(R.string.beans_last_dose_value, BeanQuantity.formatGrams(it)) },
                lastGrind?.let { getString(R.string.beans_last_grind_value, it) },
            )
            if (lastParams.isNotEmpty()) {
                productStyle.add(brewLoopCard, productStyle.text(
                    "${getString(R.string.beans_last_params_label)}：${lastParams.joinToString(" · ")}",
                    TaskProductVisualStyle.auxiliary, "product/inventory/last-params", true,
                ), 4)
            }
            dialInNote?.nextAdjustment?.let { nextText ->
                productStyle.add(brewLoopCard, productStyle.text(
                    getString(R.string.beans_last_next_adjustment_value, nextText),
                    TaskProductVisualStyle.auxiliary, "product/inventory/last-next-adjustment",
                ).apply {
                    setTextColor(productStyle.ink)
                    maxLines = 3
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, 4)
            }
            productStyle.divider(brewLoopCard, 8, 6)
            productStyle.add(brewLoopCard, productStyle.text(
                getString(R.string.beans_recent_shots_title) + if (beanShots.isNotEmpty()) " (${beanShots.size})" else "",
                TaskProductVisualStyle.auxiliary, "product/inventory/recent-shots/title", true,
            ))
            if (beanShots.isEmpty()) {
                productStyle.add(brewLoopCard, productStyle.text(getString(R.string.beans_recent_shots_empty),
                    TaskProductVisualStyle.auxiliary, "product/inventory/recent-shots/empty", true), 4)
            } else {
                beanShots.take(4).forEach { shotEntry ->
                    val summaryEntry = shotEntry.observation.historySummary()
                    val shotTitle = historyShotTitle(host, app, summaryEntry)
                    val shotSub = listOfNotNull(
                        host.journalDate(shotEntry.observation.startedAtMs),
                        host.shotTimingSummary(summaryEntry),
                        summaryEntry.weightHundredthsGram?.let { String.format(java.util.Locale.ROOT, "%.1f g", it / 100.0) },
                        shotEntry.notes.taste.takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                    val shotRow = productStyle.row("product/inventory/recent-shots/${summaryEntry.id}").apply {
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = productStyle.dp(48)
                        isClickable = true
                        isFocusable = true
                        productStyle.clickable(this)
                        setPadding(productStyle.dp(4), productStyle.dp(6), productStyle.dp(4), productStyle.dp(6))
                        foreground = inventoryRules(bottom = true)
                        setOnClickListener {
                            startActivity(Intent(host, HistoryDetailActivity::class.java).putExtra("shotId", summaryEntry.id))
                        }
                    }
                    val shotWords = productStyle.column()
                    productStyle.add(shotWords, productStyle.text(shotTitle, TaskProductVisualStyle.body).apply {
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    productStyle.add(shotWords, productStyle.text(shotSub, TaskProductVisualStyle.auxiliary, secondary = true).apply {
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    }, 2)
                    shotRow.addView(shotWords, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = productStyle.dp(8) })
                    shotRow.addView(HomeVisualIcon(host, "chevron", productStyle.muted), LinearLayout.LayoutParams(productStyle.dp(16), productStyle.dp(16)))
                    productStyle.add(brewLoopCard, shotRow, 2)
                }
            }
            if (!productStyle.studio) productStyle.divider(metadata, 12, 8)
            val eventsHost = if (productStyle.studio) productStyle.column().apply {
                setPadding(productStyle.dp(14), productStyle.dp(12), productStyle.dp(14), productStyle.dp(10))
                background = productStyle.shape(productStyle.surface, outline = true, radius = 16)
                keepOwnBackdropTreatment()
            }.also { productStyle.add(metadata, it, 12) } else metadata
            productStyle.add(eventsHost, productStyle.text(getString(R.string.batch_recent_events), TaskProductVisualStyle.section,
                "product/inventory/events/title"))
            val ledgerHeadings = productStyle.row("product/inventory/events/header").apply {
                val verticalPad = productStyle.dp(if (productStyle.studio) 6 else 4)
                setPaddingRelative(productStyle.dp(8), verticalPad, productStyle.dp(8), verticalPad)
                if (!productStyle.studio) {
                    setBackgroundColor(productStyle.disabled)
                    useParentBeanWallpaper(host)
                    foreground = inventoryRules(bottom = true)
                }
            }
            productStyle.add(eventsHost, ledgerHeadings, 4)
            val eventWeights = listOf(0.9f, 1.0f, 1.35f, 1.55f)
            listOf(R.string.ledger_type, R.string.ledger_change, R.string.ledger_time, R.string.beans_reason).forEachIndexed { index, label ->
                ledgerHeadings.addView(productStyle.text(getString(label), TaskProductVisualStyle.auxiliary, secondary = true),
                    LinearLayout.LayoutParams(0, -2, eventWeights[index]).apply {
                        if (index < eventWeights.lastIndex) marginEnd = productStyle.dp(8)
                    })
            }
            val events = inventory.events().asReversed().filter { it.batchId == item.batch.id }.take(3)
            val shotLookup = BeanLedgerReasonFormatter.buildLookup(app)
            val reasonLabels = BeanLedgerReasonFormatter.Labels.from(host)
            if (events.isEmpty()) HoyiUi.label(host, eventsHost, getString(R.string.beans_ledger_empty), TaskVisualTokens.BODY_SP, muted = true)
            events.forEach { event ->
                val kind = getString(when (event.kind) {
                    io.openhoyi.bean.InventoryEventKind.ADD -> R.string.beans_event_add
                    io.openhoyi.bean.InventoryEventKind.CONSUME -> R.string.beans_event_consume
                    io.openhoyi.bean.InventoryEventKind.ADJUST -> R.string.beans_event_adjust
                })
                val delta = (if (event.deltaMg > 0) "+" else "") + BeanQuantity.formatGrams(event.deltaMg) + " g"
                val formattedReason = BeanLedgerReasonFormatter.formatForApp(host, app, event, shotLookup, reasonLabels)
                val reason = formattedReason.fullText
                val timeCell = BeanEventTimeFormat.formatTableCell(event.occurredAtEpochMs)
                val timeDetail = BeanEventTimeFormat.detailLabel(host, event.occurredAtEpochMs)
                val line = LinearLayout(host).apply {
                    tag = "product/inventory/events/row-${event.eventId}"
                    orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false
                    minimumHeight = HoyiUi.dp(host, TaskVisualTokens.TOUCH_TARGET_DP)
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(productStyle.dp(8), 0, productStyle.dp(8), 0)
                    isFocusable = true
                    productStyle.clickable(this)
                    foreground = inventoryRules(bottom = true)
                    contentDescription = listOf(kind, delta, timeCell, reason).joinToString(" · ")
                    setOnClickListener { host.beanDetails(getString(R.string.beans_ledger_title),
                        listOf(kind, delta, timeDetail, reason, getString(R.string.beans_event_balance,
                            BeanQuantity.formatGrams(event.balanceMg))).joinToString("\n")) }
                }
                eventsHost.addView(line, LinearLayout.LayoutParams(-1, -2))
                val cellKeys = listOf("type", "change", "time", "reason")
                listOf(kind, delta, timeCell, reason).forEachIndexed { index, value ->
                    if (index == 3) {
                        val reasonCell = BeanLedgerReasonFormatter.createCellView(
                            context = host,
                            style = productStyle,
                            formatted = formattedReason,
                            textTag = "product/inventory/events/${event.eventId}/${cellKeys[index]}",
                        )
                        line.addView(reasonCell, LinearLayout.LayoutParams(0, -2, eventWeights[index]))
                    } else {
                        productStyle.text(value, TaskProductVisualStyle.body,
                            "product/inventory/events/${event.eventId}/${cellKeys[index]}",
                            secondary = index == 2 && event.occurredAtEpochMs == null).apply {
                            line.addView(this)
                            layoutParams = LinearLayout.LayoutParams(0, -2, eventWeights[index]).apply {
                                if (index < eventWeights.lastIndex) marginEnd = HoyiUi.dp(host, TaskVisualTokens.RELATED_GAP_DP)
                            }
                            if (index == 2) fontFeatureSettings = "tnum"
                            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                        }
                    }
                }
            }
            productStyle.action(actionRegion, getString(R.string.beans_brew_with_bean), "product/inventory/use", primary = true, top = 0) {
                val prepIntent = Intent(host, BeanPreparationActivity::class.java)
                    .putExtra(BeanPreparationActivity.EXTRA_BATCH_ID, item.batch.id)
                    .putExtra(BeanPreparationActivity.EXTRA_LAUNCH_EXTRACTION, true)
                boundCurveId?.let { prepIntent.putExtra(BeanPreparationActivity.EXTRA_CURVE_ID, it) }
                brewFromBean.launch(prepIntent)
            }.also { HomeVisualIcon.buttonIcon(it, "coffee") }
            val alignedActionHeight = productStyle.dp(56)
            productStyle.action(if (portrait) metadata else actionRegion, getString(R.string.beans_batch_title), "product/inventory/batch-details", outline = true, top = 0) {
                startActivity(Intent(host, BeanBatchActivity::class.java).putExtra(BeanBatchActivity.BATCH_ID, item.batch.id))
            }.also {
                HomeVisualIcon.buttonIcon(it, "chevron")
                if (!portrait) { it.minHeight = alignedActionHeight; it.minimumHeight = alignedActionHeight }
            }
            productStyle.action(if (portrait) metadata else actionRegion, getString(R.string.beans_batch_ledger), "product/inventory/batch-ledger", top = 0) {
                startActivity(Intent(host, BeanLedgerActivity::class.java).putExtra(BeanBatchActivity.BATCH_ID, item.batch.id))
            }.also {
                HomeVisualIcon.buttonIcon(it, "history")
                if (!portrait) { it.minHeight = alignedActionHeight; it.minimumHeight = alignedActionHeight }
            }
            if (item.balanceMg == 0L || isArchived) {
                productStyle.action(metadata, getString(if (isArchived) R.string.beans_unarchive_batch else R.string.beans_archive_batch),
                    "product/inventory/archive-toggle", outline = true, top = 8) {
                    val saved = runCatching {
                        app.beanMetadataResult.getOrThrow().setArchived(item.batch.id, !isArchived, updatedAtMs = System.currentTimeMillis())
                    }
                    if (saved.isSuccess) {
                        if (!isArchived) app.analytics.trackBeanAction(action = "archive_empty", source = "manual")
                        rerender.run()
                    }
                    else android.widget.Toast.makeText(host, R.string.beans_archive_save_failed, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            rowButtons.forEach { (id, button) ->
                button.isActivated = id == selectedBatchId
                button.foreground = if (id == selectedBatchId || productStyle.studio) null else inventoryRules(bottom = true)
                button.background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(productStyle.selected),
                    productStyle.shape(if (id == selectedBatchId) productStyle.selected else android.graphics.Color.TRANSPARENT,
                        outline = productStyle.studio && id == selectedBatchId,
                        radius = if (productStyle.studio) 14 else 12), null)
            }
        }
        val defaultCfg = app.defaultBeanPreferences.current()
        val metadataStore = app.beanMetadataResult.getOrNull()
        val defaultBadgeTargetBatchId = DefaultBeanResolver.resolvedDefaultBadgeBatchId(
            defaultConfig = defaultCfg,
            batches = DefaultBeanResolver.snapshotsFrom(inventory, metadataStore),
            lastDoseMgForBean = app::lastDoseMgForBean,
        )
        batches.forEach { item ->
            val resolvedName = app.beanDisplayNameFor(item.batch.bean.id, item.batch.bean.name)
            val beanFlavor = app.beanFlavorFor(item.batch.bean.id)
            val isArchived = app.isBatchArchived(item.batch.id)
            val storageStatus = metadataStore?.effectiveStorageStatus(item.batch.id).orEmpty()
            val isDisabled = isArchived ||
                storageStatus.equals(BeanMetadataStore.STATUS_DONE, ignoreCase = true) ||
                storageStatus.equals(BeanMetadataStore.STATUS_FROZEN, ignoreCase = true)
            val showDefaultBadge = DefaultBeanResolver.shouldShowListDefaultBadge(
                batchId = item.batch.id,
                beanId = item.batch.bean.id,
                isDisabled = isDisabled,
                defaultBeanId = defaultCfg?.beanId,
                resolvedTargetBatchId = defaultBadgeTargetBatchId,
            )
            val batchNo = batchNumber(item.batch.id)
            val description = listOfNotNull(
                resolvedName,
                if (showDefaultBadge) getString(R.string.default_bean_toggle_label) else null,
                beanFlavor,
                getString(R.string.beans_balance, BeanQuantity.formatGrams(item.balanceMg)) +
                    " · " + getString(R.string.beans_batch_id, batchNo),
            ).joinToString("\n")
            val row = productStyle.row("inventory-batch-${item.batch.id}").apply {
                gravity = Gravity.CENTER_VERTICAL
                productStyle.clickable(this)
                setPadding(productStyle.dp(if (productStyle.studio) 12 else 16), productStyle.dp(8),
                    productStyle.dp(if (productStyle.studio) 12 else 16), productStyle.dp(8))
                minimumHeight = productStyle.dp(64)
                alpha = if (isArchived) 0.65f else 1f
                contentDescription = description
                if (Build.VERSION.SDK_INT >= 28) isScreenReaderFocusable = true
                setOnClickListener {
                    rememberList(); selectedBatchId = item.batch.id; showSelected(); detailRequested = true; panes.detailRequested = true
                    lastRenderedFingerprint = currentFingerprint()
                }
            }
            val semantic = "product/inventory/list/${item.batch.id}"
            if (productStyle.studio) {
                row.addView(MorandiCoverBadgeView(host).apply {
                    tag = "$semantic/icon"
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    bindText("BEAN", batchNo, item.batch.id)
                }, LinearLayout.LayoutParams(productStyle.dp(46), productStyle.dp(46)).apply { marginEnd = productStyle.dp(12) })
            } else {
                row.addView(HomeVisualIcon(host, "bean", productStyle.muted).apply { tag = "$semantic/icon" },
                    LinearLayout.LayoutParams(productStyle.dp(24), productStyle.dp(24)).apply { marginEnd = productStyle.dp(12) })
            }
            val identity = productStyle.column("$semantic/identity")
            val metaParts = beanInventoryV3Support.rowMetaParts(host, app, item.batch)
            val nameView = productStyle.text(resolvedName, TaskProductVisualStyle.body, "$semantic/name")
            if (showDefaultBadge) {
                productStyle.add(
                    identity,
                    DefaultBeanUi.createNameWithDefaultBadge(host, productStyle, nameView, "$semantic/default-badge"),
                )
            } else {
                productStyle.add(identity, nameView)
            }
            val batchPrefix = listOfNotNull(
                getString(R.string.beans_batch_id, batchNo),
                metaParts.identityMeta,
                if (isArchived) getString(R.string.beans_archived_badge) else null,
            ).joinToString(" · ")
            val badgeLabel = metaParts.phaseBadge
            if (badgeLabel != null) {
                val metaRow = productStyle.row("$semantic/meta-row").apply {
                    gravity = Gravity.CENTER_VERTICAL
                }
                val prefixView = productStyle.text(batchPrefix, TaskProductVisualStyle.auxiliary, "$semantic/batch", true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val phaseView = productStyle.text(badgeLabel, TaskProductVisualStyle.auxiliary, "$semantic/phase").apply {
                    maxLines = 1
                    setTextColor(productStyle.accent)
                    background = productStyle.shape(productStyle.selected, outline = true, radius = 999)
                    setPadding(productStyle.dp(6), productStyle.dp(1), productStyle.dp(6), productStyle.dp(1))
                }
                metaRow.addView(prefixView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = productStyle.dp(6) })
                metaRow.addView(phaseView, LinearLayout.LayoutParams(-2, -2))
                productStyle.add(identity, metaRow, 2)
            } else {
                productStyle.add(identity, productStyle.text(batchPrefix,
                    TaskProductVisualStyle.auxiliary, "$semantic/batch", true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
            if (beanFlavor != null) {
                productStyle.add(identity, productStyle.text(beanFlavor, TaskProductVisualStyle.auxiliary, "$semantic/flavor", true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, 2)
            }
            row.addView(identity, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(productStyle.text(BeanQuantity.formatGrams(item.balanceMg) + " g", TaskProductVisualStyle.body, "$semantic/balance"),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = productStyle.dp(16) })
            row.addView(HomeVisualIcon(host, "chevron", productStyle.muted).apply { tag = "$semantic/chevron" },
                LinearLayout.LayoutParams(productStyle.dp(16), productStyle.dp(16)).apply { marginStart = productStyle.dp(8) })
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { if (list.childCount > 0) topMargin = productStyle.dp(8) })
            rowButtons[item.batch.id] = row
        }
        if (archivedBatches.isNotEmpty() && activeBatches.isNotEmpty()) {
            productStyle.action(
                list,
                if (showArchived) getString(R.string.beans_archived_toggle_hide)
                else getString(R.string.beans_archived_toggle_show, archivedBatches.size),
                "product/inventory/toggle-archived",
                top = 8,
            ) {
                showArchived = !showArchived
                rerender.run()
            }
        }
        panes.onPresentationChanged = { twoPane, detailVisible ->
            panes.detailBody.setPaddingRelative(if (twoPane) productStyle.dp(12) else 0, 0, 0, 0)
            compact = !twoPane
            back.visibility = if (compact) android.view.View.VISIBLE else android.view.View.GONE
            updateBack(compact && detailVisible)
        }
        showSelected()
        panes.detailRequested = detailRequested
        lastRenderedFingerprint = currentFingerprint()
    }
    /** Foreground-only 1dp rules: no new row/column width, height or touch geometry. */
    private fun inventoryRules(bottom: Boolean = false, vertical: () -> List<Float> = { emptyList() }) =
        object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = productStyle.border }
            override fun draw(canvas: android.graphics.Canvas) {
                val stroke = resources.displayMetrics.density
                if (bottom) canvas.drawRect(bounds.left.toFloat(), bounds.bottom - stroke, bounds.right.toFloat(), bounds.bottom.toFloat(), paint)
                vertical().forEach { x -> canvas.drawRect(x - stroke / 2, bounds.top.toFloat(), x + stroke / 2, bounds.bottom.toFloat(), paint) }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }

    private fun inventoryLink(parent: LinearLayout, value: String, action: () -> Unit) =
        productStyle.button(HoyiUi.button(host, parent, value, action = action)).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }

}
