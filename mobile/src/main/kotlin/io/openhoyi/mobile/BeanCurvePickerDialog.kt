package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Studio curve picker dialog used across Bean Inventory, Bean Preparation, and Bean Entry.
 *
 * Upgraded to [RecyclerView] with keyword search + custom group rail while strictly maintaining
 * minimalist rows with NO mini sparklines (Morandi adaptive badge + title + real roast/summary + check circle).
 */
internal object BeanCurvePickerDialog {
    fun show(
        activity: ThemedActivity,
        currentCurveId: String?,
        allowClear: Boolean = true,
        onSelected: (String?) -> Unit,
    ): AlertDialog {
        val app = activity.application as MobileApplication
        val style = TaskProductVisualStyle(activity)
        val dark = DefaultBeanUi.isDarkTheme(activity)
        val groupStore = app.curveGroupsResult.getOrNull()
        val ledger = app.curveUsageResult.getOrNull()
        val startable = app.curves.items.filter { app.curves.canStart(it) }

        val customInsertion = CurveOrdering.customRecencyScores(
            customCurveIds = app.customCurvesResult.getOrNull()?.list()?.map { it.id }.orEmpty(),
            sequenceIds = app.curveSequencesResult.getOrNull()?.list()?.map { it.id }.orEmpty(),
        )

        var activeGroupId: String? = null
        var searchQuery = ""
        var selectedId: String? = currentCurveId?.takeIf { id -> startable.any { it.id == id } }
        var visibleItems: List<CurveLibraryItem> = emptyList()

        val warmRowSelected = if (style.studio) {
            if (dark) Color.parseColor("#242428") else Color.parseColor("#F6F6F3")
        } else {
            style.selected
        }
        val rowStrokeSelected = if (style.studio) style.primary else style.accent

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/bean/curve-picker-dialog"
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
        }

        val titleView = style.text(
            activity.getString(R.string.beans_default_curve_picker_title),
            TaskProductVisualStyle.section,
            "app-dialog-title",
        ).apply {
            setSingleLine(false)
            maxLines = Int.MAX_VALUE
            setPadding(style.dp(20), style.dp(18), style.dp(20), style.dp(10))
        }
        shell.addView(titleView, LinearLayout.LayoutParams(-1, -2))

        // Compact search bar with one-tap clear
        val searchBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            minimumHeight = style.dp(44)
            background = if (style.studio) {
                style.shape(style.page, outline = true, radius = 999)
            } else {
                style.shape(style.surface, outline = true, radius = 10)
            }
            setPaddingRelative(style.dp(12), 0, style.dp(4), 0)
        }
        val searchInput = EditText(activity).apply {
            hint = activity.getString(R.string.beans_curve_picker_search_hint)
            setSingleLine(true)
            TaskProductFormStyle(activity).input(this, "bean-curve-picker", "search")
            background = null
            minHeight = style.dp(44)
            minimumHeight = style.dp(44)
            setPaddingRelative(0, style.dp(4), style.dp(4), style.dp(4))
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                HomeVisualIcon.drawable(activity, "search", style.muted, sizeDp = 16),
                null,
                null,
                null,
            )
            compoundDrawablePadding = style.dp(6)
        }
        val searchClear = TextView(activity).apply {
            text = "×"
            contentDescription = activity.getString(R.string.curve_search_clear_desc)
            style.apply(this, TaskProductVisualStyle.Type(15, 500, 18), true)
            gravity = Gravity.CENTER
            minWidth = style.dp(40)
            minimumWidth = style.dp(40)
            minHeight = style.dp(44)
            minimumHeight = style.dp(44)
            OpticalTextCentering.refineExistingPillPadding(this)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { searchInput.setText("") }
        }
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, -2, 1f))
        searchBox.addView(searchClear, LinearLayout.LayoutParams(-2, style.dp(44)))
        shell.addView(
            searchBox,
            LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = style.dp(16)
                marginEnd = style.dp(16)
                bottomMargin = style.dp(8)
            },
        )

        // Horizontal custom group rail (shown whenever user has >= 1 custom group)
        val groupRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val groupScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            tag = "product/bean/curve-picker-groups"
            addView(groupRow)
        }
        val groups = groupStore?.groups().orEmpty()
        if (groups.isNotEmpty()) {
            shell.addView(
                groupScroll,
                LinearLayout.LayoutParams(-1, -2).apply {
                    marginStart = style.dp(16)
                    marginEnd = style.dp(16)
                    bottomMargin = style.dp(8)
                },
            )
        }

        val emptyText = style.text(
            activity.getString(R.string.beans_curve_picker_empty),
            TaskProductVisualStyle.auxiliary,
            secondary = true,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(style.dp(16), style.dp(24), style.dp(16), style.dp(24))
            visibility = View.GONE
        }

        var confirmBtn: Button? = null

        class PickerHolder(
            val row: LinearLayout,
            val badge: MorandiCoverBadgeView,
            val title: TextView,
            val subtitle: TextView,
            val checkView: View,
        ) : RecyclerView.ViewHolder(row)

        val adapter = object : RecyclerView.Adapter<PickerHolder>() {
            override fun getItemCount(): Int = visibleItems.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PickerHolder {
                val row = style.row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = style.dp(60)
                    setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                    isClickable = true
                    isFocusable = true
                    layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                        bottomMargin = style.dp(6)
                    }
                }
                val badge = MorandiCoverBadgeView(activity).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(
                    badge,
                    LinearLayout.LayoutParams(style.dp(40), style.dp(40)).apply {
                        marginEnd = style.dp(12)
                    },
                )

                val words = style.column()
                val title = style.text("", TaskProductVisualStyle.Type(14, 500, 20)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val subtitle = style.text("", TaskProductVisualStyle.Type(12, 400, 17), secondary = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    fontFeatureSettings = "tnum"
                }
                words.addView(title, LinearLayout.LayoutParams(-1, -2))
                words.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
                row.addView(words, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(10) })

                val checkView = View(activity).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(checkView, LinearLayout.LayoutParams(style.dp(22), style.dp(22)))

                return PickerHolder(row, badge, title, subtitle, checkView)
            }

            override fun onBindViewHolder(holder: PickerHolder, position: Int) {
                val item = visibleItems[position]
                val isSelected = item.id == selectedId
                holder.row.tag = "product/bean/curve-picker/row/${item.id}"
                holder.row.isSelected = isSelected
                holder.badge.bindCurveAdaptive(item, dark = dark, cornerRadiusDp = 10f)
                holder.title.text = item.name

                val realLabel = CurveTaxonomy.displayLabel(activity, item)
                val summary = CurveListRowSummary.format(activity, item, null).subtitle
                val subText = listOf(realLabel, summary).filter { it.isNotBlank() }.joinToString(" · ")
                holder.subtitle.text = subText
                holder.subtitle.visibility = if (subText.isEmpty()) View.GONE else View.VISIBLE
                holder.row.contentDescription = listOfNotNull(item.name, subText.takeIf { it.isNotBlank() }).joinToString(" · ")

                val shape = GradientDrawable().apply {
                    cornerRadius = style.dp(14).toFloat()
                    setColor(if (isSelected) warmRowSelected else Color.TRANSPARENT)
                    setStroke(style.dp(1).coerceAtLeast(1), if (isSelected) rowStrokeSelected else style.border)
                }
                holder.row.background = RippleDrawable(
                    ColorStateList.valueOf(style.selected),
                    shape,
                    style.shape(Color.WHITE, radius = 14),
                )
                holder.checkView.background = CurveGroupDialogs.checkCircleDrawable(activity, style, isSelected)
                holder.row.setOnClickListener {
                    selectedId = item.id
                    notifyDataSetChanged()
                    confirmBtn?.isEnabled = selectedId != null || allowClear
                }
            }
        }

        val recycler = RecyclerView(activity).apply {
            tag = "product/bean/curve-picker-list"
            layoutManager = LinearLayoutManager(activity)
            this.adapter = adapter
            itemAnimator = null
            clipToPadding = false
            setPadding(style.dp(16), style.dp(2), style.dp(16), style.dp(8))
        }

        fun refreshList() {
            val state = CurveLibraryFilterState(
                activeGroupId = activeGroupId,
                globalSort = CurveSortMode.RECENT,
                groupSort = CurveSortMode.MANUAL,
            )
            val filtered = CurveSearch.filter(startable, state, searchQuery, groupStore) { it.label(activity) }
            val manualOrder = activeGroupId?.let { groupStore?.findGroup(it)?.curveIds }
            visibleItems = CurveOrdering.sortLibrary(
                items = filtered,
                mode = state.effectiveSort,
                ledger = ledger,
                manualOrder = manualOrder,
                customInsertionOrder = customInsertion,
                locale = activity.resources.configuration.locales[0],
            )
            adapter.notifyDataSetChanged()
            recycler.visibility = if (visibleItems.isEmpty()) View.GONE else View.VISIBLE
            emptyText.visibility = if (visibleItems.isEmpty()) View.VISIBLE else View.GONE
            confirmBtn?.isEnabled = selectedId != null || allowClear
        }

        fun rebuildGroupPills() {
            if (groups.isEmpty()) return
            groupRow.removeAllViews()
            fun addPill(label: String, groupId: String?) {
                val active = activeGroupId == groupId
                val pill = TextView(activity).apply {
                    text = label
                    style.apply(this, TaskProductVisualStyle.Type(12, 500, 18))
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    minHeight = style.dp(34)
                    minimumHeight = style.dp(34)
                    minWidth = style.dp(44)
                    setPadding(style.dp(12), style.dp(4), style.dp(12), style.dp(4))
                    OpticalTextCentering.refineExistingPillPadding(this)
                    isClickable = true
                    isFocusable = true
                    isSelected = active
                    setTextColor(
                        if (active) (if (style.studio) style.onPrimary else style.accent) else style.ink,
                    )
                    val shape = GradientDrawable().apply {
                        cornerRadius = style.dp(999).toFloat()
                        setColor(if (active) (if (style.studio) style.primary else style.selected) else style.surface)
                        if (!active) setStroke(style.dp(1).coerceAtLeast(1), style.border)
                    }
                    background = RippleDrawable(ColorStateList.valueOf(style.selected), shape, style.shape(Color.WHITE, radius = 999))
                    setOnClickListener {
                        activeGroupId = groupId
                        rebuildGroupPills()
                        refreshList()
                    }
                }
                groupRow.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(6) })
            }
            addPill(activity.getString(R.string.curve_category_all), null)
            groups.forEach { g -> addPill(g.name, g.id) }
        }

        rebuildGroupPills()
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                searchClear.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                refreshList()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        val bodyHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "app-dialog-body"
        }
        bodyHost.addView(recycler, LinearLayout.LayoutParams(-1, style.dp(340), 1f))
        bodyHost.addView(emptyText, LinearLayout.LayoutParams(-1, -2))
        shell.addView(bodyHost, LinearLayout.LayoutParams(-1, 0, 1f))

        shell.addView(
            View(activity).apply { setBackgroundColor(style.border) },
            LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)),
        )

        val dialog = AlertDialog.Builder(activity).setView(shell).create()

        val footer = style.row("product/bean/curve-picker/footer").apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(16), style.dp(10), style.dp(16), style.dp(12))
        }
        if (allowClear) {
            val unbindLink = style.text(
                activity.getString(R.string.beans_default_curve_unbind),
                TaskProductVisualStyle.Type(13, 500, 18),
                "product/bean/curve-picker/unbind",
                secondary = true,
            ).apply {
                gravity = Gravity.CENTER
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setPadding(style.dp(8), style.dp(8), style.dp(10), style.dp(8))
                OpticalTextCentering.refineExistingPillPadding(this)
                isClickable = true
                isFocusable = true
                background = RippleDrawable(
                    ColorStateList.valueOf(style.selected),
                    null,
                    style.shape(Color.WHITE, radius = 10),
                )
                setOnClickListener {
                    dialog.dismiss()
                    onSelected(null)
                }
            }
            footer.addView(unbindLink, LinearLayout.LayoutParams(-2, -2))
        }
        footer.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f))

        val btnHeight = style.dp(48)
        val cancelBtn = Button(activity).apply {
            text = activity.getString(android.R.string.cancel)
            tag = "app-dialog-negative"
            style.button(this, primary = false, outline = true)
            minHeight = btnHeight
            minimumHeight = btnHeight
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
            OpticalTextCentering.refineExistingPillPadding(this)
            setOnClickListener { dialog.dismiss() }
        }
        val confirm = Button(activity).apply {
            text = activity.getString(R.string.beans_default_curve_confirm)
            tag = "app-dialog-positive"
            style.button(this, primary = true, outline = false)
            minHeight = btnHeight
            minimumHeight = btnHeight
            setPadding(style.dp(18), style.dp(8), style.dp(18), style.dp(8))
            OpticalTextCentering.refineExistingPillPadding(this)
            setOnClickListener {
                dialog.dismiss()
                onSelected(selectedId)
            }
        }
        confirmBtn = confirm

        footer.addView(cancelBtn, LinearLayout.LayoutParams(-2, btnHeight).apply { marginEnd = style.dp(8) })
        footer.addView(confirm, LinearLayout.LayoutParams(-2, btnHeight))
        shell.addView(footer, LinearLayout.LayoutParams(-1, -2))

        refreshList()
        dialog.setOnShowListener {
            AppDialog.size(dialog, activity, style, maxWidthDp = 500)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
        if (activity is MainActivity) activity.trackDialog(dialog)
        return dialog
    }
}
