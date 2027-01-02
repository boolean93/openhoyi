package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import io.openhoyi.bluetooth.printer.DiscoveredLabelPrinter
import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.LabelPrinterRegistry
import io.openhoyi.printer.PrintPhase
import io.openhoyi.printer.PrintProgress
import io.openhoyi.printer.PrinterConnectionPolicy
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind
import java.util.Locale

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

    /**
     * Returns the localized, user-facing model label for a label printer without exposing
     * internal protocol IDs or slash-concatenated brand names.
     */
    fun displayModelName(
        context: Context,
        family: LabelPrinterFamily,
        rawModelHint: String? = null,
        rawDeviceName: String? = null,
    ): String = when (family) {
        LabelPrinterFamily.MARKLIFE_P50S ->
            context.getString(R.string.label_printer_model_marklife_p50s)
        LabelPrinterFamily.SUPVAN_T50 -> {
            val cleaned = rawModelHint?.trim()?.takeIf(String::isNotBlank)
            when {
                cleaned == null ||
                    cleaned.equals("T50 Pro", ignoreCase = true) ||
                    cleaned.equals("Supvan T50 Pro", ignoreCase = true) ||
                    cleaned.equals("Supvan T50", ignoreCase = true) ->
                    context.getString(R.string.label_printer_model_supvan_t50_pro)
                else -> cleaned
            }
        }
    }

    fun formatHorizontalOffsetMm(dots: Int): String {
        val mm = dots / LabelPaperSpec.DOTS_PER_MM.toDouble()
        return when {
            dots > 0 -> "+%.1f mm".format(Locale.ROOT, mm)
            dots < 0 -> "%.1f mm".format(Locale.ROOT, mm)
            else -> "0.0 mm"
        }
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
        is PrinterError.CompressionOverflow -> context.getString(R.string.label_print_err_generic, error.message ?: "Buffer")
    }

    fun statusCapsuleText(
        context: Context,
        snapshot: LabelPrinterSnapshot,
        settings: LabelPrinterSettings,
        activeSpec: LabelPaperSpec,
    ): String {
        val family = settings.resolvedFamily
        val caps = LabelPrinterRegistry.capabilitiesFor(family)
        val modelName = displayModelName(
            context = context,
            family = family,
            rawModelHint = snapshot.deviceInfo?.modelHint ?: settings.boundModelHint,
            rawDeviceName = settings.boundName,
        )

        if (settings.isBound && caps.connectionPolicy == PrinterConnectionPolicy.EPHEMERAL_PER_JOB) {
            return context.getString(R.string.label_print_status_ephemeral_capsule, modelName, activeSpec.displaySize)
        }

        return when (snapshot.connectionState) {
            LabelPrinterConnectionState.DISCONNECTED ->
                context.getString(R.string.label_print_status_disconnected, activeSpec.displaySize)
            LabelPrinterConnectionState.CONNECTING ->
                context.getString(R.string.label_print_status_connecting, modelName)
            LabelPrinterConnectionState.CONNECTED, LabelPrinterConnectionState.PRINTING -> {
                if (!caps.supportsBatteryQuery && !caps.supportsRfid) {
                    return context.getString(
                        R.string.label_print_status_ephemeral_capsule,
                        modelName,
                        activeSpec.displaySize,
                    )
                }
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

    /**
     * In-place status line for ephemeral-per-job printers (Marklife P50S):
     * Idle -> Connecting -> Printing -> Printed · Disconnected.
     */
    fun ephemeralStatusLine(context: Context, snapshot: LabelPrinterSnapshot): String = when {
        snapshot.connectionState == LabelPrinterConnectionState.CONNECTING ->
            context.getString(R.string.label_print_ephemeral_connecting)
        snapshot.isPrinting ->
            context.getString(R.string.label_print_ephemeral_printing)
        snapshot.statusHint == LabelPrinterStatusHint.PRINTED_DISCONNECTED ->
            context.getString(R.string.label_print_ephemeral_done)
        snapshot.progress?.phase == PrintPhase.CANCELLED ->
            context.getString(R.string.label_print_progress_cancelled)
        else ->
            context.getString(R.string.label_print_ephemeral_idle_hint)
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

    /** Formats a scan-picker row into (primaryLabel, secondaryAdvertisedName) without exposing transport jargon. */
    fun pickerRowLabels(context: Context, device: DiscoveredLabelPrinter): Pair<String, String> {
        val family = LabelPrinterFamily.fromProtocolId(device.protocolId)
        val isGenericBonded = device.modelHint.equals("Bluetooth", ignoreCase = true)
        val primary = if (family != null && !isGenericBonded) {
            displayModelName(context, family, device.modelHint, device.name)
        } else {
            device.name
        }
        val secondary = if (device.name.equals(primary, ignoreCase = true)) {
            device.address
        } else {
            device.name
        }
        return primary to secondary
    }
}

/**
 * Reusable label printer discovery & selection dialog (BLE + already-bonded Classic BT,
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
                val (primaryLabel, secondaryName) = LabelPrinterPresentation.pickerRowLabels(activity, device)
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
                row.addView(style.text(primaryLabel, TaskProductVisualStyle.action), LinearLayout.LayoutParams(-1, -2))
                row.addView(
                    style.text(secondaryName, TaskProductVisualStyle.auxiliary, secondary = true),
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
