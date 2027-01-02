package io.openhoyi.mobile

import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.TransportKind

/**
 * Settings card mounted under `SettingsCategory.DEVICE` ("printer" section) for managing the
 * on-demand Supvan T50 Pro label printer, default density, and 203 DPI alignment self-test.
 */
internal object LabelPrinterSettingsCard {
    fun attach(
        activity: MainActivity,
        parent: LinearLayout,
        style: TaskProductVisualStyle,
        requestPermissions: (Array<String>) -> Unit,
    ): () -> Unit {
        val app = activity.application as MobileApplication
        val manager = app.labelPrinters

        val card = style.column("settings/printer/card").apply {
            markSettingsGroupMaterial(style)
            setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
        }
        style.add(parent, card)

        val topRow = style.row("settings/printer/header-row").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val boundSummary = style.text("", TaskProductVisualStyle.body, "settings/printer/bound-summary")
        val unbindBtn = style.button(Button(activity), primary = false, outline = false).apply {
            text = activity.getString(R.string.label_print_action_unbind)
            tag = "settings/printer/unbind"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setTextColor(style.muted)
            setOnClickListener {
                manager.unbindPrinter()
            }
        }
        topRow.addView(boundSummary, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        topRow.addView(unbindBtn, LinearLayout.LayoutParams(-2, -2))
        card.addView(topRow, LinearLayout.LayoutParams(-1, -2))

        style.add(
            card,
            style.text(
                activity.getString(R.string.label_printer_settings_subtitle),
                TaskProductVisualStyle.auxiliary,
                "settings/printer/subtitle",
                secondary = true,
            ),
            4,
        )

        val liveStatus = style.text("", TaskProductVisualStyle.auxiliary, "settings/printer/live-status", secondary = true)
        style.add(card, liveStatus, 6)

        val specSummary = style.text("", TaskProductVisualStyle.auxiliary, "settings/printer/spec-summary", secondary = true)
        style.add(card, specSummary, 2)

        val densityRow = style.row("settings/printer/density-row").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        card.addView(densityRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        val errorLine = style.text("", TaskProductVisualStyle.auxiliary, "settings/printer/error").apply {
            setTextColor(activity.getColor(R.color.mobile_danger))
            visibility = View.GONE
        }
        style.add(card, errorLine, 8)

        val actionsRow = style.row("settings/printer/actions").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val connectBtn = style.button(Button(activity), primary = true).apply {
            text = activity.getString(R.string.label_print_action_connect)
            tag = "settings/printer/connect"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            HomeVisualIcon.buttonIcon(this, "bluetooth")
        }
        val selfTestBtn = style.button(Button(activity), outline = true).apply {
            text = activity.getString(R.string.label_print_action_self_test)
            tag = "settings/printer/self-test"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener {
                activity.startActivity(LabelPrintActivity.intentForSelfTest(activity))
            }
        }
        actionsRow.addView(connectBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        actionsRow.addView(selfTestBtn, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(actionsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        lateinit var renderState: (LabelPrinterSnapshot) -> Unit

        fun renderDensitySelector(current: LabelPrinterSettings) {
            densityRow.removeAllViews()
            densityRow.addView(
                style.text(activity.getString(R.string.label_print_density_label), TaskProductVisualStyle.auxiliary, secondary = true),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) },
            )
            for (level in 1..4) {
                val selected = current.densityPreset == level
                val chip = style.button(Button(activity), primary = selected, outline = !selected).apply {
                    text = LabelPrinterPresentation.densityLabel(activity, level)
                    minHeight = style.dp(48)
                    minimumHeight = style.dp(48)
                    setOnClickListener {
                        manager.preferences.save(current.copy(densityPreset = level))
                        renderState(manager.snapshot)
                    }
                }
                densityRow.addView(
                    chip,
                    LinearLayout.LayoutParams(0, -2, 1f).apply { if (level > 1) marginStart = style.dp(6) },
                )
            }
        }

        renderState = { snap ->
            val current = manager.preferences.current()
            if (current.isBound) {
                boundSummary.text = activity.getString(
                    R.string.label_printer_settings_bound_summary,
                    current.boundName ?: current.boundAddress.orEmpty(),
                    LabelPrinterPresentation.displayModelName(
                        context = activity,
                        family = current.resolvedFamily,
                        rawModelHint = current.boundModelHint,
                        rawDeviceName = current.boundName,
                    ),
                    LabelPrinterPresentation.transportLabel(activity, current.preferredTransport),
                )
                unbindBtn.visibility = View.VISIBLE
            } else {
                boundSummary.text = activity.getString(R.string.label_printer_settings_unbound)
                unbindBtn.visibility = View.GONE
            }
            val activeSpec = (snap.detectedMedia as? DetectedMedia.RfidDetected)?.spec ?: current.lastManualSpec
            liveStatus.text = LabelPrinterPresentation.statusCapsuleText(activity, snap, current, activeSpec)
            specSummary.text = activity.getString(
                R.string.label_printer_settings_last_spec,
                activeSpec.displaySize,
            )
            renderDensitySelector(current)
            val err = snap.lastError
            if (err != null) {
                errorLine.text = LabelPrinterPresentation.errorMessage(activity, err)
                errorLine.visibility = View.VISIBLE
            } else {
                errorLine.visibility = View.GONE
            }
        }

        connectBtn.setOnClickListener {
            if (manager.isExtractionActive()) {
                errorLine.text = activity.getString(R.string.label_print_err_extraction_active)
                errorLine.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val missing = manager.missingPermissions()
            if (missing.isNotEmpty() && MockLabelPrinterSupport.mockDiscoveredPrinters().isEmpty()) {
                requestPermissions(missing.toTypedArray())
                return@setOnClickListener
            }
            val dialog = LabelPrinterPickerDialog.show(activity, manager, style) { picked ->
                val preferred = when {
                    MockLabelPrinterSupport.isMockAddress(picked.address) -> TransportKind.MOCK
                    picked.supportsBle -> TransportKind.BLE_GATT
                    picked.supportsClassicBonded -> TransportKind.CLASSIC_RFCOMM
                    else -> TransportKind.BLE_GATT
                }
                manager.connectDevice(
                    address = picked.address,
                    displayName = picked.name,
                    modelHint = picked.modelHint,
                    preferredKind = preferred,
                    protocolId = picked.protocolId,
                )
            }
            activity.trackDialog(dialog)
        }

        return manager.observe(renderState)
    }
}
