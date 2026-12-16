package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.openhoyi.bluetooth.printer.DiscoveredLabelPrinter
import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.PrintPhase
import io.openhoyi.printer.PrintProgress
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind

internal object LabelPrinterPresentation {
    fun densityLabel(context: Context, preset: Int): String = context.getString(
        when (preset.coerceIn(1, 4)) {
            1 -> R.string.label_print_density_1
            2 -> R.string.label_print_density_2
            3 -> R.string.label_print_density_3
            else -> R.string.label_print_density_4
        },
    )

    fun transportLabel(context: Context, kind: TransportKind?): String = when (kind) {
        TransportKind.BLE_GATT -> context.getString(R.string.label_print_device_channel_ble)
        TransportKind.CLASSIC_RFCOMM -> context.getString(R.string.label_print_device_channel_classic)
        TransportKind.MOCK -> context.getString(R.string.label_print_device_channel_mock)
        null -> context.getString(R.string.label_print_device_channel_ble)
    }

    fun errorMessage(context: Context, error: PrinterError): String = when (error) {
        PrinterError.ExtractionInProgress -> context.getString(R.string.label_print_err_extraction_active)
        PrinterError.CoverOpen -> context.getString(R.string.label_print_err_cover_open)
        is PrinterError.PaperOut -> if (error.completedCopies > 0) {
            context.getString(R.string.label_print_err_paper_out_resume, error.completedCopies, error.totalCopies)
        } else {
            context.getString(R.string.label_print_err_paper_out)
        }
        PrinterError.RollNotSeated -> context.getString(R.string.label_print_err_roll_not_seated)
        PrinterError.LabelModeError -> context.getString(R.string.label_print_err_mode)
        PrinterError.HeadOverheat -> context.getString(R.string.label_print_err_overheat)
        PrinterError.LowBatteryBlocked -> context.getString(R.string.label_print_err_low_battery)
        is PrinterError.Disconnected -> context.getString(R.string.label_print_err_disconnected)
        is PrinterError.Timeout -> context.getString(R.string.label_print_err_timeout)
        PrinterError.PermissionRequired -> context.getString(R.string.label_print_err_permission)
        PrinterError.BluetoothDisabled -> context.getString(R.string.label_print_err_bt_disabled)
        PrinterError.Busy -> context.getString(R.string.label_print_err_busy)
        PrinterError.Cancelled -> context.getString(R.string.label_print_progress_cancelled)
        PrinterError.DeviceNotFound -> context.getString(R.string.label_print_scan_empty)
        is PrinterError.ProtocolRejected -> context.getString(R.string.label_print_err_generic, error.detail)
        is PrinterError.CompressionOverflow -> context.getString(R.string.label_print_err_generic, error.message ?: "LZMA")
    }

    fun statusCapsuleText(
        context: Context,
        snapshot: LabelPrinterSnapshot,
        settings: LabelPrinterSettings,
        activeSpec: LabelPaperSpec,
    ): String {
        val modelName = snapshot.deviceInfo?.modelHint
            ?: settings.boundModelHint
            ?: settings.boundName
            ?: "T50 Pro"
        return when (snapshot.connectionState) {
            LabelPrinterConnectionState.DISCONNECTED ->
                context.getString(R.string.label_print_status_disconnected, activeSpec.displaySize)
            LabelPrinterConnectionState.CONNECTING ->
                context.getString(R.string.label_print_status_connecting, modelName)
            LabelPrinterConnectionState.CONNECTED, LabelPrinterConnectionState.PRINTING -> {
                val battery = snapshot.status?.batteryPercent?.let { "$it%" }
                    ?: context.getString(R.string.label_print_battery_unknown)
                when (val media = snapshot.detectedMedia) {
                    is DetectedMedia.RfidDetected -> {
                        val rem = media.remainingCount
                        if (rem != null && rem > 0) {
                            context.getString(
                                R.string.label_print_status_connected_rfid_remaining,
                                modelName,
                                battery,
                                media.spec.displaySize,
                                rem,
                            )
                        } else {
                            context.getString(
                                R.string.label_print_status_connected_rfid,
                                modelName,
                                battery,
                                media.spec.displaySize,
                            )
                        }
                    }
                    else -> context.getString(
                        R.string.label_print_status_connected_no_chip,
                        modelName,
                        battery,
                        activeSpec.displaySize,
                    )
                }
            }
        }
    }

    fun progressText(context: Context, progress: PrintProgress): String = when (progress.phase) {
        PrintPhase.RENDERING -> context.getString(R.string.label_print_progress_rendering)
        PrintPhase.PROVISIONING_MEDIA -> context.getString(R.string.label_print_progress_provisioning)
        PrintPhase.TRANSMITTING -> context.getString(
            R.string.label_print_progress_sending,
            progress.currentCopy.coerceAtLeast(1),
            progress.totalCopies.coerceAtLeast(1),
            (progress.sentBlocks + 1).coerceAtMost(progress.totalBlocks.coerceAtLeast(1)),
            progress.totalBlocks.coerceAtLeast(1),
        )
        PrintPhase.PRINTING, PrintPhase.QUERYING_STATUS -> context.getString(
            R.string.label_print_progress_printing,
            progress.currentCopy.coerceAtLeast(1),
            progress.totalCopies.coerceAtLeast(1),
        )
        PrintPhase.COMPLETED -> context.getString(R.string.label_print_progress_done, progress.completedCopies.coerceAtLeast(1))
        PrintPhase.CANCELLED -> context.getString(R.string.label_print_progress_cancelled)
        else -> ""
    }
}

/**
 * Reusable Supvan T50 Pro discovery & selection dialog (BLE + already-bonded Classic BT,
 * never calling Classic BT `startDiscovery()`).
 */
internal object LabelPrinterPickerDialog {
    fun show(
        activity: ThemedActivity,
        manager: LabelPrintManager,
        style: TaskProductVisualStyle,
        onSelected: (DiscoveredLabelPrinter) -> Unit,
    ): AlertDialog {
        var includeAllBonded = false
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(8))
        }
        val statusText = style.text(
            activity.getString(R.string.label_print_scan_searching),
            TaskProductVisualStyle.auxiliary,
            secondary = true,
        )
        root.addView(statusText, LinearLayout.LayoutParams(-1, -2))

        val listContainer = style.column()
        val listScroll = ScrollView(activity).apply {
            addView(listContainer, LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(
            listScroll,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
        )

        val showAllToggle = style.button(Button(activity), outline = true).apply {
            text = activity.getString(R.string.label_print_scan_show_all_bonded)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
        }
        root.addView(
            showAllToggle,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
        )

        lateinit var dialog: AlertDialog
        var discovered: List<DiscoveredLabelPrinter> = emptyList()

        fun renderList() {
            listContainer.removeAllViews()
            if (discovered.isEmpty()) {
                val empty = style.text(
                    activity.getString(R.string.label_print_scan_empty),
                    TaskProductVisualStyle.body,
                    secondary = true,
                ).apply { setPadding(0, style.dp(8), 0, style.dp(8)) }
                listContainer.addView(empty, LinearLayout.LayoutParams(-1, -2))
                return
            }
            discovered.forEach { device ->
                val channels = buildList {
                    if (device.supportsBle) add(activity.getString(R.string.label_print_device_channel_ble))
                    if (device.supportsClassicBonded) add(activity.getString(R.string.label_print_device_channel_classic))
                }.joinToString(" / ")
                val subtitle = listOfNotNull(
                    device.modelHint,
                    channels.takeIf(String::isNotBlank),
                    device.address,
                    device.rssi?.let { "${it} dBm" },
                ).joinToString(" · ")

                val row = style.column().apply {
                    background = style.shape(style.page, outline = true, radius = 12)
                    setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                    minimumHeight = style.dp(56)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        manager.stopDiscovery()
                        dialog.dismiss()
                        onSelected(device)
                    }
                }
                row.addView(style.text(device.name, TaskProductVisualStyle.action), LinearLayout.LayoutParams(-1, -2))
                row.addView(
                    style.text(subtitle, TaskProductVisualStyle.auxiliary, secondary = true),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) },
                )
                listContainer.addView(
                    row,
                    LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) },
                )
            }
        }

        fun runScan() {
            statusText.text = activity.getString(R.string.label_print_scan_searching)
            statusText.setTextColor(style.muted)
            manager.startDiscovery(
                durationMs = 8_000L,
                includeAllBonded = includeAllBonded,
                onUpdated = { list ->
                    discovered = list
                    renderList()
                },
                onFinished = { err ->
                    if (err != null) {
                        statusText.text = LabelPrinterPresentation.errorMessage(activity, err)
                        statusText.setTextColor(activity.getColor(R.color.mobile_danger))
                    } else if (discovered.isEmpty()) {
                        statusText.text = activity.getString(R.string.label_print_scan_empty)
                    } else {
                        statusText.visibility = View.GONE
                    }
                    renderList()
                },
            )
        }

        showAllToggle.setOnClickListener {
            includeAllBonded = true
            showAllToggle.visibility = View.GONE
            runScan()
        }

        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.label_print_scan_title)
            .setView(root)
            .setNeutralButton(R.string.label_print_scan_rescan, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                statusText.visibility = View.VISIBLE
                runScan()
            }
        }
        dialog.setOnDismissListener {
            manager.stopDiscovery()
        }
        AppDialog.show(dialog)
        runScan()
        return dialog
    }
}
