package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Studio dialogs for playlist-style custom curve groups:
 * - [showAddToGroupsSheet]: single-curve instant multi-group toggle, batch multi-curve add, or import selection
 * - [showCreateOrRenameGroupDialog]: create/rename with 1–20 codepoint counter & typed inline errors
 * - [showDeleteGroupConfirmation]: explicit notice that curves are never deleted
 * - [showManageGroupsDialog]: rename, reorder up/down, delete, create
 * - [showAddCurvesToGroupDialog]: searchable RecyclerView picker (strictly NO sparklines)
 */
internal object CurveGroupDialogs {
    internal fun checkCircleDrawable(context: Context, style: TaskProductVisualStyle, checked: Boolean): Drawable {
        val density = context.resources.displayMetrics.density
        val fill = if (style.studio) style.primary else style.accent
        val checkInk = if (style.studio) style.onPrimary else style.onAccent
        val ring = style.border
        return object : Drawable() {
            private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = checkInk
                this.style = Paint.Style.STROKE
                strokeWidth = 2.0f * density
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            private val path = Path()

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                val r = (minOf(bounds.width(), bounds.height()) / 2f) - 1f * density
                if (checked) {
                    bgPaint.style = Paint.Style.FILL
                    bgPaint.color = fill
                    canvas.drawCircle(cx, cy, r, bgPaint)
                    path.reset()
                    path.moveTo(cx - r * 0.44f, cy + r * 0.02f)
                    path.lineTo(cx - r * 0.12f, cy + r * 0.34f)
                    path.lineTo(cx + r * 0.46f, cy - r * 0.28f)
                    canvas.drawPath(path, strokePaint)
                } else {
                    bgPaint.style = Paint.Style.STROKE
                    bgPaint.strokeWidth = 1.5f * density
                    bgPaint.color = ring
                    canvas.drawCircle(cx, cy, r, bgPaint)
                }
            }

            override fun setAlpha(alpha: Int) {
                bgPaint.alpha = alpha
                strokePaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                bgPaint.colorFilter = colorFilter
                strokePaint.colorFilter = colorFilter
            }

            @Deprecated("Drawable opacity")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    internal fun errorMessage(context: Context, error: Throwable): String {
        val validation = error as? CurveGroupStore.ValidationException
        return when (validation?.reason) {
            CurveGroupStore.ErrorReason.EMPTY_NAME -> context.getString(R.string.curve_group_err_empty)
            CurveGroupStore.ErrorReason.NAME_TOO_LONG ->
                context.getString(R.string.curve_group_err_too_long, CurveGroupStore.MAX_NAME_LENGTH)
            CurveGroupStore.ErrorReason.DUPLICATE_NAME -> context.getString(R.string.curve_group_err_duplicate)
            CurveGroupStore.ErrorReason.MAX_GROUPS_REACHED ->
                context.getString(R.string.curve_group_err_max_groups, CurveGroupStore.MAX_GROUPS)
            else -> context.getString(R.string.curve_group_err_generic)
        }
    }

    internal fun showWriteFailure(context: Context, error: Throwable) {
        android.util.Log.w("CurveGroupDialogs", "Custom curve group write failed", error)
        android.widget.Toast.makeText(context, errorMessage(context, error), android.widget.Toast.LENGTH_SHORT).show()
    }

    /**
     * Playlist multi-select sheet for one curve (instant toggle) or multiple curves / pre-save selection.
     */
    fun showAddToGroupsSheet(
        activity: ThemedActivity,
        subtitle: String,
        groupStore: CurveGroupStore,
        existingCurveIds: Set<String>,
        singleCurveId: String? = null,
        initialSelectedIds: Set<String> = singleCurveId?.let { groupStore.groupIdsForCurve(it) } ?: emptySet(),
        instantCommit: Boolean = singleCurveId != null,
        allowEmptyConfirm: Boolean = false,
        confirmLabel: String = activity.getString(R.string.curve_group_sheet_apply_batch),
        onChanged: (Set<String>) -> Unit,
    ): AlertDialog {
        val style = TaskProductVisualStyle(activity)
        val dark = DefaultBeanUi.isDarkTheme(activity)
        val selectedIds = LinkedHashSet(initialSelectedIds)

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/curve-library/group-sheet"
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
            setPadding(style.dp(18), style.dp(10), style.dp(18), style.dp(14))
        }

        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                setColor(style.border)
                cornerRadius = style.dp(99).toFloat()
            }
        }
        shell.addView(
            handle,
            LinearLayout.LayoutParams(style.dp(36), style.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = style.dp(10)
            },
        )

        shell.addView(
            style.text(activity.getString(R.string.curve_group_sheet_title), TaskProductVisualStyle.section),
            LinearLayout.LayoutParams(-1, -2),
        )
        shell.addView(
            style.text(subtitle, TaskProductVisualStyle.Type(12, 400, 18), secondary = true),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2); bottomMargin = style.dp(12) },
        )

        val rowsContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(rowsContainer, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val footerHint = style.text("", TaskProductVisualStyle.Type(11, 400, 16), secondary = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, style.dp(10), 0, style.dp(2))
        }

        lateinit var dialog: AlertDialog
        var applyBtn: Button? = null

        lateinit var renderRows: () -> Unit
        renderRows = {
            rowsContainer.removeAllViews()
            val groups = groupStore.groups()
            val warmSelected = if (style.studio) {
                if (dark) Color.parseColor("#242428") else Color.parseColor("#F6F6F3")
            } else style.selected

            if (groups.isEmpty()) {
                rowsContainer.addView(
                    style.text(
                        activity.getString(R.string.curve_group_sheet_empty_hint),
                        TaskProductVisualStyle.auxiliary,
                        secondary = true,
                    ).apply {
                        gravity = Gravity.CENTER
                        setPadding(style.dp(8), style.dp(14), style.dp(8), style.dp(14))
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
            } else {
                groups.forEachIndexed { idx, group ->
                    val checked = group.id in selectedIds
                    val count = groupStore.visibleCount(group.id, existingCurveIds)
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        tag = "product/curve-library/group-sheet/row/${group.id}"
                        minimumHeight = style.dp(52)
                        setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                        isClickable = true
                        isFocusable = true
                        val shape = GradientDrawable().apply {
                            cornerRadius = style.dp(14).toFloat()
                            setColor(if (checked) warmSelected else Color.TRANSPARENT)
                            setStroke(style.dp(1).coerceAtLeast(1), if (checked) style.primary else style.border)
                        }
                        background = RippleDrawable(
                            ColorStateList.valueOf(style.selected),
                            shape,
                            style.shape(Color.WHITE, radius = 14),
                        )
                    }
                    val checkView = View(activity).apply {
                        background = checkCircleDrawable(activity, style, checked)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    row.addView(checkView, LinearLayout.LayoutParams(style.dp(22), style.dp(22)).apply { marginEnd = style.dp(12) })

                    val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(
                        style.text(group.name, TaskProductVisualStyle.Type(14, 500, 20)).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(-1, -2),
                    )
                    col.addView(
                        style.text(
                            activity.getString(R.string.curve_group_sheet_curve_count, count),
                            TaskProductVisualStyle.Type(12, 400, 17),
                            secondary = true,
                        ).apply { fontFeatureSettings = "tnum" },
                        LinearLayout.LayoutParams(-1, -2),
                    )
                    row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

                    if (checked) {
                        row.addView(
                            style.text(
                                activity.getString(R.string.curve_group_sheet_joined),
                                TaskProductVisualStyle.Type(12, 500, 18),
                                secondary = true,
                            ),
                            LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) },
                        )
                    }

                    row.setOnClickListener {
                        if (group.id in selectedIds) selectedIds.remove(group.id) else selectedIds.add(group.id)
                        if (instantCommit && singleCurveId != null) {
                            runCatching { groupStore.setGroupsForCurve(singleCurveId, selectedIds.toSet()) }
                                .onSuccess { onChanged(selectedIds.toSet()) }
                                .onFailure { err ->
                                    selectedIds.clear()
                                    selectedIds.addAll(groupStore.groupIdsForCurve(singleCurveId))
                                    showWriteFailure(activity, err)
                                }
                        }
                        renderRows()
                    }
                    rowsContainer.addView(
                        row,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            if (idx > 0) topMargin = style.dp(8)
                        },
                    )
                }
            }

            // "+ Create group and add" dashed button
            if (groupStore.groupCount() < CurveGroupStore.MAX_GROUPS) {
                val addBtn = TextView(activity).apply {
                    text = activity.getString(R.string.curve_group_sheet_create_and_add)
                    tag = "product/curve-library/group-sheet/create"
                    style.apply(this, TaskProductVisualStyle.Type(13, 500, 18), true)
                    gravity = Gravity.CENTER
                    minHeight = style.dp(48)
                    minimumHeight = style.dp(48)
                    setPadding(style.dp(14), style.dp(8), style.dp(14), style.dp(8))
                    OpticalTextCentering.refineExistingPillPadding(this)
                    isClickable = true
                    isFocusable = true
                    val shape = GradientDrawable().apply {
                        cornerRadius = style.dp(999).toFloat()
                        setColor(Color.TRANSPARENT)
                        setStroke(style.dp(1).coerceAtLeast(1), style.border, style.dp(5).toFloat(), style.dp(3).toFloat())
                    }
                    background = RippleDrawable(ColorStateList.valueOf(style.selected), shape, style.shape(Color.WHITE, radius = 999))
                    setOnClickListener {
                        showCreateOrRenameGroupDialog(
                            activity = activity,
                            groupStore = groupStore,
                            existingGroup = null,
                            initialCurveIds = if (instantCommit && singleCurveId != null) listOf(singleCurveId) else emptyList(),
                        ) { created ->
                            selectedIds.add(created.id)
                            if (instantCommit) onChanged(selectedIds.toSet())
                            renderRows()
                        }
                    }
                }
                rowsContainer.addView(addBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
            }

            footerHint.text = activity.getString(R.string.curve_group_sheet_footer_instant, selectedIds.size)
            applyBtn?.apply {
                val canApply = allowEmptyConfirm || selectedIds.isNotEmpty()
                isEnabled = canApply
                alpha = if (canApply) 1f else 0.42f
            }
        }

        if (instantCommit) {
            shell.addView(footerHint, LinearLayout.LayoutParams(-1, -2))
        } else {
            val actions = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(12), 0, 0)
            }
            val cancel = Button(activity).apply {
                text = activity.getString(android.R.string.cancel)
                style.button(this, primary = false, outline = true)
                setOnClickListener { dialog.dismiss() }
            }
            val apply = Button(activity).apply {
                text = confirmLabel
                style.button(this, primary = true, outline = false)
                setOnClickListener {
                    if (!allowEmptyConfirm && selectedIds.isEmpty()) return@setOnClickListener
                    dialog.dismiss()
                    onChanged(selectedIds.toSet())
                }
            }
            applyBtn = apply
            actions.addView(cancel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            actions.addView(apply, LinearLayout.LayoutParams(0, -2, 1f))
            shell.addView(actions, LinearLayout.LayoutParams(-1, -2))
        }

        renderRows()

        dialog = AlertDialog.Builder(activity).setView(shell).create()
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnShowListener {
            AppDialog.size(dialog, activity, style, maxWidthDp = 460)
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                if (activity.resources.configuration.screenWidthDp < 600) {
                    setGravity(Gravity.BOTTOM)
                }
            }
        }
        dialog.show()
        if (activity is MainActivity) activity.trackDialog(dialog)
        return dialog
    }

    fun showCreateOrRenameGroupDialog(
        activity: ThemedActivity,
        groupStore: CurveGroupStore,
        existingGroup: CurveGroupStore.CurveGroup? = null,
        initialCurveIds: Collection<String> = emptyList(),
        onSaved: (CurveGroupStore.CurveGroup) -> Unit,
    ): AlertDialog {
        val style = TaskProductVisualStyle(activity)
        val form = TaskProductFormStyle(activity)
        val isRename = existingGroup != null

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/curve-library/group-name-dialog"
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
            setPadding(style.dp(20), style.dp(18), style.dp(20), style.dp(16))
        }

        shell.addView(
            style.text(
                activity.getString(if (isRename) R.string.curve_group_rename_title else R.string.curve_group_create_title),
                TaskProductVisualStyle.section,
                "app-dialog-title",
            ),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(12) },
        )

        val input = EditText(activity).apply {
            hint = activity.getString(R.string.curve_group_name_hint)
            setSingleLine(true)
            form.input(this, "curve-group", "name")
            setText(existingGroup?.name.orEmpty())
            setSelection(text.length)
        }
        shell.addView(input, LinearLayout.LayoutParams(-1, -2))

        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val errorView = style.text("", TaskProductVisualStyle.Type(12, 400, 18)).apply {
            setTextColor(activity.getColor(R.color.mobile_danger))
            visibility = View.INVISIBLE
        }
        val counterView = style.text("", TaskProductVisualStyle.Type(12, 400, 18), secondary = true).apply {
            fontFeatureSettings = "tnum"
        }
        metaRow.addView(errorView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        metaRow.addView(counterView, LinearLayout.LayoutParams(-2, -2))
        shell.addView(metaRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

        fun updateCounter(raw: CharSequence?) {
            val normalized = raw?.toString()
                ?.replace('\n', ' ')
                ?.replace('\r', ' ')
                ?.replace('\t', ' ')
                ?.filterNot { Character.isISOControl(it) }
                ?.trim()
                .orEmpty()
            val len = normalized.codePointCount(0, normalized.length)
            counterView.text = activity.getString(R.string.curve_group_name_counter, len, CurveGroupStore.MAX_NAME_LENGTH)
            counterView.setTextColor(if (len > CurveGroupStore.MAX_NAME_LENGTH) activity.getColor(R.color.mobile_danger) else style.muted)
        }
        updateCounter(input.text)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                errorView.visibility = View.INVISIBLE
                updateCounter(s)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        lateinit var dialog: AlertDialog
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val cancel = Button(activity).apply {
            text = activity.getString(android.R.string.cancel)
            tag = "app-dialog-negative"
            style.button(this, primary = false, outline = true)
            setOnClickListener { dialog.dismiss() }
        }
        val save = Button(activity).apply {
            text = activity.getString(android.R.string.ok)
            tag = "app-dialog-positive"
            style.button(this, primary = true, outline = false)
            setOnClickListener {
                val result = runCatching {
                    if (existingGroup != null) {
                        groupStore.renameGroup(existingGroup.id, input.text.toString())
                    } else {
                        groupStore.createGroup(input.text.toString(), initialCurveIds)
                    }
                }
                result.onSuccess { saved ->
                    dialog.dismiss()
                    onSaved(saved)
                }.onFailure { err ->
                    errorView.text = errorMessage(activity, err)
                    errorView.visibility = View.VISIBLE
                }
            }
        }
        actions.addView(cancel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        actions.addView(save, LinearLayout.LayoutParams(0, -2, 1f))
        shell.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })

        dialog = AlertDialog.Builder(activity).setView(shell).create()
        dialog.setOnShowListener {
            AppDialog.size(dialog, activity, style, maxWidthDp = 420)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
        if (activity is MainActivity) activity.trackDialog(dialog)
        return dialog
    }

    fun showDeleteGroupConfirmation(
        activity: ThemedActivity,
        group: CurveGroupStore.CurveGroup,
        groupStore: CurveGroupStore,
        onDeleted: () -> Unit,
    ): AlertDialog {
        val dialog = AppDialog.confirm(
            context = activity,
            title = activity.getString(R.string.curve_group_delete_title),
            message = activity.getString(R.string.curve_group_delete_message, group.name),
            action = AppDialog.Action(
                label = activity.getString(R.string.curve_group_delete_confirm),
                danger = true,
            ) {
                runCatching { groupStore.deleteGroup(group.id) }
                    .onSuccess { deleted -> if (deleted) onDeleted() }
                    .onFailure { err -> showWriteFailure(activity, err) }
            },
        )
        if (activity is MainActivity) activity.trackDialog(dialog)
        return dialog
    }

    fun showManageGroupsDialog(
        activity: ThemedActivity,
        groupStore: CurveGroupStore,
        existingCurveIds: Set<String>,
        onChanged: () -> Unit,
    ): AlertDialog {
        val style = TaskProductVisualStyle(activity)
        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/curve-library/manage-groups-dialog"
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
            setPadding(style.dp(18), style.dp(16), style.dp(18), style.dp(14))
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            style.text(activity.getString(R.string.curve_group_manage_title), TaskProductVisualStyle.section),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        lateinit var dialog: AlertDialog
        val closeBtn = TextView(activity).apply {
            contentDescription = activity.getString(android.R.string.ok)
            gravity = Gravity.CENTER
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            minWidth = style.dp(48)
            minimumWidth = style.dp(48)
            setPadding(style.dp(14), style.dp(14), style.dp(14), style.dp(14))
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                HomeVisualIcon.drawable(activity, "close", style.muted, strokeDp = 1.8f, sizeDp = 18),
                null, null, null,
            )
            isClickable = true
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(style.selected), null, style.shape(Color.WHITE, radius = 999))
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        shell.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })

        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(listCol, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun smallAction(label: String, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit): TextView =
            TextView(activity).apply {
                text = label
                style.apply(this, TaskProductVisualStyle.Type(12, 500, 18))
                setTextColor(
                    when {
                        !enabled -> style.muted
                        danger -> activity.getColor(R.color.mobile_danger)
                        else -> style.ink
                    },
                )
                alpha = if (enabled) 1f else 0.38f
                gravity = Gravity.CENTER
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                minWidth = style.dp(40)
                minimumWidth = style.dp(40)
                setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
                OpticalTextCentering.refineExistingPillPadding(this)
                isEnabled = enabled
                isClickable = enabled
                isFocusable = enabled
                background = RippleDrawable(ColorStateList.valueOf(style.selected), null, style.shape(Color.WHITE, radius = 10))
                setOnClickListener { if (enabled) onClick() }
            }

        lateinit var render: () -> Unit
        render = {
            listCol.removeAllViews()
            val groups = groupStore.groups()
            if (groups.isEmpty()) {
                listCol.addView(
                    style.text(
                        activity.getString(R.string.curve_group_manage_empty),
                        TaskProductVisualStyle.auxiliary,
                        secondary = true,
                    ).apply {
                        gravity = Gravity.CENTER
                        setPadding(style.dp(8), style.dp(18), style.dp(8), style.dp(18))
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
            } else {
                groups.forEachIndexed { idx, group ->
                    val count = groupStore.visibleCount(group.id, existingCurveIds)
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(style.dp(12), style.dp(6), style.dp(6), style.dp(6))
                        background = style.shape(style.surface, outline = true, radius = 14)
                    }
                    val textCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    textCol.addView(
                        style.text(group.name, TaskProductVisualStyle.Type(14, 500, 20)).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(-1, -2),
                    )
                    textCol.addView(
                        style.text(
                            activity.getString(R.string.curve_group_sheet_curve_count, count),
                            TaskProductVisualStyle.Type(12, 400, 17),
                            secondary = true,
                        ).apply { fontFeatureSettings = "tnum" },
                        LinearLayout.LayoutParams(-1, -2),
                    )
                    card.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))

                    card.addView(smallAction("↑", enabled = idx > 0) {
                        val ids = groups.map { it.id }.toMutableList()
                        val moved = ids.removeAt(idx)
                        ids.add(idx - 1, moved)
                        runCatching { groupStore.reorderGroups(ids) }
                            .onSuccess { onChanged() }
                            .onFailure { err -> showWriteFailure(activity, err) }
                        render()
                    }.apply { contentDescription = activity.getString(R.string.curve_group_manage_move_up) })

                    card.addView(smallAction("↓", enabled = idx < groups.lastIndex) {
                        val ids = groups.map { it.id }.toMutableList()
                        val moved = ids.removeAt(idx)
                        ids.add(idx + 1, moved)
                        runCatching { groupStore.reorderGroups(ids) }
                            .onSuccess { onChanged() }
                            .onFailure { err -> showWriteFailure(activity, err) }
                        render()
                    }.apply { contentDescription = activity.getString(R.string.curve_group_manage_move_down) })

                    card.addView(smallAction(activity.getString(R.string.curve_group_manage_rename)) {
                        showCreateOrRenameGroupDialog(activity, groupStore, existingGroup = group) {
                            onChanged()
                            render()
                        }
                    })

                    card.addView(smallAction(activity.getString(R.string.curve_group_manage_delete), danger = true) {
                        showDeleteGroupConfirmation(activity, group, groupStore) {
                            onChanged()
                            render()
                        }
                    })

                    listCol.addView(
                        card,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            if (idx > 0) topMargin = style.dp(8)
                        },
                    )
                }
            }
        }
        render()

        val createBtn = Button(activity).apply {
            text = "+ ${activity.getString(R.string.curve_create_group_action)}"
            style.button(this, primary = false, outline = true)
            setOnClickListener {
                showCreateOrRenameGroupDialog(activity, groupStore) {
                    onChanged()
                    render()
                }
            }
        }
        shell.addView(createBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        dialog = AlertDialog.Builder(activity).setView(shell).create()
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnShowListener {
            AppDialog.size(dialog, activity, style, maxWidthDp = 500)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
        if (activity is MainActivity) activity.trackDialog(dialog)
        return dialog
    }

    /**
     * Searchable RecyclerView picker (strictly NO sparklines) to add multiple curves into a group.
     */
    fun showAddCurvesToGroupDialog(
        activity: ThemedActivity,
        group: CurveGroupStore.CurveGroup,
        allItems: List<CurveLibraryItem>,
        groupStore: CurveGroupStore,
        onAdded: () -> Unit,
    ): AlertDialog {
        val style = TaskProductVisualStyle(activity)
        val dark = DefaultBeanUi.isDarkTheme(activity)
        val existingSet = group.curveIds.toHashSet()
        val candidates = allItems.filter { it.id !in existingSet }
        val chosen = linkedSetOf<String>()
        var visible = candidates

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/curve-library/add-curves-dialog"
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
            setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(14))
        }

        shell.addView(
            style.text(
                activity.getString(R.string.curve_add_curves_dialog_title, group.name),
                TaskProductVisualStyle.section,
            ),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) },
        )

        val searchInput = EditText(activity).apply {
            hint = activity.getString(R.string.beans_curve_picker_search_hint)
            setSingleLine(true)
            TaskProductFormStyle(activity).input(this, "curve-group-add", "search")
            if (style.studio) {
                background = style.shape(style.page, outline = true, radius = 999)
                StudioCapsuleGeometry.applyTo(this, heightDp = 44f, verticalPaddingDp = 6, baseTextMarginDp = 14f, leadingIconDp = 20f)
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                HomeVisualIcon.drawable(activity, "search", style.muted, sizeDp = 18),
                null, null, null,
            )
            compoundDrawablePadding = style.dp(8)
        }
        shell.addView(searchInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) })

        val warmSelected = if (style.studio) {
            if (dark) Color.parseColor("#242428") else Color.parseColor("#F6F6F3")
        } else style.selected

        lateinit var confirmBtn: Button
        fun updateConfirm() {
            confirmBtn.text = activity.getString(R.string.curve_add_curves_confirm, chosen.size)
            confirmBtn.isEnabled = chosen.isNotEmpty()
        }

        class RowHolder(
            val row: LinearLayout,
            val badge: MorandiCoverBadgeView,
            val title: TextView,
            val subtitle: TextView,
            val checkView: View,
        ) : RecyclerView.ViewHolder(row)

        val adapter = object : RecyclerView.Adapter<RowHolder>() {
            override fun getItemCount(): Int = visible.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = style.dp(58)
                    setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
                    isClickable = true
                    isFocusable = true
                    layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) }
                }
                val badge = MorandiCoverBadgeView(activity).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(badge, LinearLayout.LayoutParams(style.dp(38), style.dp(38)).apply { marginEnd = style.dp(10) })
                val words = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val title = style.text("", TaskProductVisualStyle.Type(14, 500, 20)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val sub = style.text("", TaskProductVisualStyle.Type(12, 400, 17), secondary = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    fontFeatureSettings = "tnum"
                }
                words.addView(title, LinearLayout.LayoutParams(-1, -2))
                words.addView(sub, LinearLayout.LayoutParams(-1, -2))
                row.addView(words, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(10) })
                val checkView = View(activity).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                row.addView(checkView, LinearLayout.LayoutParams(style.dp(22), style.dp(22)))
                return RowHolder(row, badge, title, sub, checkView)
            }

            override fun onBindViewHolder(holder: RowHolder, position: Int) {
                val item = visible[position]
                val isChecked = item.id in chosen
                holder.badge.bindCurveAdaptive(item, dark = dark, cornerRadiusDp = 10f)
                holder.title.text = item.name
                val label = CurveTaxonomy.displayLabel(activity, item)
                val summary = CurveListRowSummary.format(activity, item, null).subtitle
                holder.subtitle.text = listOf(label, summary).filter { it.isNotBlank() }.joinToString(" · ")
                holder.checkView.background = checkCircleDrawable(activity, style, isChecked)
                val shape = GradientDrawable().apply {
                    cornerRadius = style.dp(12).toFloat()
                    setColor(if (isChecked) warmSelected else Color.TRANSPARENT)
                    setStroke(style.dp(1).coerceAtLeast(1), if (isChecked) style.primary else style.border)
                }
                holder.row.background = RippleDrawable(ColorStateList.valueOf(style.selected), shape, style.shape(Color.WHITE, radius = 12))
                holder.row.setOnClickListener {
                    if (item.id in chosen) chosen.remove(item.id) else chosen.add(item.id)
                    notifyItemChanged(holder.bindingAdapterPosition)
                    updateConfirm()
                }
            }
        }

        val recycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            this.adapter = adapter
            itemAnimator = null
        }
        shell.addView(recycler, LinearLayout.LayoutParams(-1, style.dp(300), 1f))

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString().orEmpty()
                visible = candidates.filter { item ->
                    CurveSearch.matchesQuery(item, q, groupStore) { it.label(activity) }
                }
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        lateinit var dialog: AlertDialog
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(12), 0, 0)
        }
        val cancelBtn = Button(activity).apply {
            text = activity.getString(android.R.string.cancel)
            style.button(this, primary = false, outline = true)
            setOnClickListener { dialog.dismiss() }
        }
        confirmBtn = Button(activity).apply {
            style.button(this, primary = true, outline = false)
            setOnClickListener {
                if (chosen.isEmpty()) return@setOnClickListener
                runCatching { groupStore.addCurvesToGroup(group.id, chosen) }
                    .onSuccess {
                        onAdded()
                        dialog.dismiss()
                    }
                    .onFailure { err -> showWriteFailure(activity, err) }
            }
        }
        updateConfirm()
        footer.addView(cancelBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        footer.addView(confirmBtn, LinearLayout.LayoutParams(0, -2, 1f))
        shell.addView(footer, LinearLayout.LayoutParams(-1, -2))

        dialog = AlertDialog.Builder(activity).setView(shell).create()
        dialog.setOnShowListener {
            AppDialog.size(dialog, activity, style, maxWidthDp = 500)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
        if (activity is MainActivity) activity.trackDialog(dialog)
        return dialog
    }
}
