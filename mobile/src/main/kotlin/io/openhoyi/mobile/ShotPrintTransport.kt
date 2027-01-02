package io.openhoyi.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.min

internal data class PairedThermalPrinter(
    val name: String,
    val address: String,
    val likelyPrinter: Boolean,
)

/**
 * Native output channels for shot curve printing:
 * 1. Bluetooth Classic SPP (`00001101-0000-1000-8000-00805F9B34FB`) ESC/POS 1-bit raster stream.
 * 2. Android [PrintManager] vector landscape PDF page (Wi-Fi / Mopria / AirPrint / Save as PDF).
 * 3. High-DPI PNG export to [MediaStore] for instant sharing without widening FileProvider scope.
 */
internal object ShotPrintTransport {
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val PRINTER_KEYWORDS = listOf(
        "printer", "print", "pos", "receipt", "thermal", "mtp", "pt-", "gp-", "xp-",
        "gprinter", "xprinter", "deli", "sprt", "hprt", "bixolon", "epson", "star", "rongta",
    )

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun listPairedPrinters(context: Context): Result<List<PairedThermalPrinter>> = runCatching {
        check(hasBluetoothConnectPermission(context)) {
            context.getString(R.string.shot_print_bt_permission_needed)
        }
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: error(context.getString(R.string.shot_print_bt_unavailable))
        check(adapter.isEnabled) { context.getString(R.string.shot_print_bt_disabled) }
        val bonded = adapter.bondedDevices.orEmpty()
        bonded
            .filter { device ->
                device.type != BluetoothDevice.DEVICE_TYPE_LE
            }
            .map { device ->
                val rawName = runCatching { device.name }.getOrNull()?.trim().takeUnless { it.isNullOrEmpty() }
                    ?: device.address
                val major = runCatching { device.bluetoothClass?.majorDeviceClass }.getOrNull()
                val lower = rawName.lowercase(Locale.ROOT)
                val likely = major == BluetoothClass.Device.Major.IMAGING ||
                    PRINTER_KEYWORDS.any { lower.contains(it) }
                PairedThermalPrinter(rawName, device.address, likely)
            }
            .sortedWith(compareByDescending<PairedThermalPrinter> { it.likelyPrinter }.thenBy { it.name })
    }

    @SuppressLint("MissingPermission")
    fun sendEscPosOverBluetooth(
        context: Context,
        address: String,
        model: ShotPrintModel,
        options: ShotPrintOptions,
    ): Result<Unit> = runCatching {
        check(hasBluetoothConnectPermission(context)) {
            context.getString(R.string.shot_print_bt_permission_needed)
        }
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: error(context.getString(R.string.shot_print_bt_unavailable))
        check(adapter.isEnabled) { context.getString(R.string.shot_print_bt_disabled) }

        val bitmap = ShotReceiptRenderer.renderBitmap(
            context = context,
            model = model,
            paper = options.paper,
            scaleFactor = 1f,
            forThermalThreshold = true,
        )
        val packets = try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val rotated = EscPosThermalEncoder.rotate90ClockwiseForRoll(pixels, w, h)
            val raster = EscPosThermalEncoder.packMonochromeRaster(
                rotated.argbPixels,
                rotated.widthDots,
                rotated.heightDots,
            )
            EscPosThermalEncoder.encodeEscPosJob(
                rasterBytes = raster,
                widthDots = rotated.widthDots,
                heightDots = rotated.heightDots,
                feedLines = 4,
                autoCut = options.autoCut,
            )
        } finally {
            bitmap.recycle()
        }

        val device = adapter.getRemoteDevice(address)
        runCatching { adapter.cancelDiscovery() }
        val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
        try {
            socket.connect()
            val out = socket.outputStream
            packets.forEachIndexed { index, chunk ->
                out.write(chunk)
                out.flush()
                if (index > 0 && index < packets.lastIndex) {
                    Thread.sleep(35L)
                }
            }
            // Allow the printer UART/SPP buffer to drain before closing RFCOMM.
            Thread.sleep(180L)
        } finally {
            runCatching { socket.close() }
        }
    }.also { result ->
        (context.applicationContext as? MobileApplication)?.analytics?.trackPrinterUsed(
            printerType = "thermal",
            paperOrModel = options.paper.key,
            success = result.isSuccess,
        )
    }

    fun startSystemPrint(
        activity: Activity,
        model: ShotPrintModel,
        paper: ThermalPaperSpec,
    ): Boolean = runCatching {
        val printManager = activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return@runCatching false
        val jobName = "OpenHOYI-${model.dateLine}-${model.shotId.take(8)}"
        val attributes = PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.ISO_A6.asLandscape())
            .setColorMode(PrintAttributes.COLOR_MODE_MONOCHROME)
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .build()
        printManager.print(jobName, ReceiptPrintDocumentAdapter(activity, model, paper, jobName), attributes)
        true
    }.getOrDefault(false)

    /** WYSIWYG full-color card print / PDF export matching the Porcelain or Obsidian preview. */
    fun startColorCardSystemPrint(
        activity: Activity,
        model: ShotPrintModel,
        cardOptions: ShotShareCardOptions,
        recipeShareUrl: String?,
    ): Boolean = runCatching {
        val printManager = activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return@runCatching false
        val themeTag = if (cardOptions.theme == ShareCardTheme.OBSIDIAN) "obsidian" else "porcelain"
        val jobName = "OpenHOYI-${model.dateLine}-${model.shotId.take(8)}-$themeTag"
        val attributes = PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .build()
        printManager.print(
            jobName,
            ColorCardPrintDocumentAdapter(activity.applicationContext, model, cardOptions, recipeShareUrl, jobName),
            attributes,
        )
        true
    }.getOrDefault(false)

    fun saveReceiptPngToMediaStore(
        context: Context,
        model: ShotPrintModel,
        paper: ThermalPaperSpec,
    ): Result<Uri> = runCatching {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "Scoped MediaStore requires API 29+" }
        val fileName = "openhoyi-shot-${model.dateLine.replace("-", "")}-${System.currentTimeMillis() % 100000}.png"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/OpenHOYI")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Unable to create MediaStore entry")
        try {
            val bitmap = ShotReceiptRenderer.renderBitmap(context, model, paper, scaleFactor = 2f)
            try {
                val out = resolver.openOutputStream(uri) ?: error("Unable to open image stream")
                out.use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, publish, null, null)
            uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    fun writeReceiptPngToUri(
        context: Context,
        uri: Uri,
        model: ShotPrintModel,
        paper: ThermalPaperSpec,
    ): Result<Unit> = runCatching {
        val bitmap = ShotReceiptRenderer.renderBitmap(context, model, paper, scaleFactor = 2f)
        try {
            val out = context.contentResolver.openOutputStream(uri) ?: error("No document output")
            out.use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private class ReceiptPrintDocumentAdapter(
        private val context: Context,
        private val model: ShotPrintModel,
        private val paper: ThermalPaperSpec,
        private val jobName: String,
    ) : PrintDocumentAdapter() {
        private var attributes: PrintAttributes? = null

        override fun onLayout(
            oldAttributes: PrintAttributes?,
            newAttributes: PrintAttributes,
            cancellationSignal: CancellationSignal?,
            callback: LayoutResultCallback,
            extras: Bundle?,
        ) {
            if (cancellationSignal?.isCanceled == true) {
                callback.onLayoutCancelled()
                return
            }
            attributes = newAttributes
            val info = PrintDocumentInfo.Builder("$jobName.pdf")
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(1)
                .build()
            callback.onLayoutFinished(info, newAttributes != oldAttributes)
        }

        override fun onWrite(
            pages: Array<out PageRange>,
            destination: ParcelFileDescriptor,
            cancellationSignal: CancellationSignal?,
            callback: WriteResultCallback,
        ) {
            if (cancellationSignal?.isCanceled == true) {
                callback.onWriteCancelled()
                return
            }
            val media = attributes?.mediaSize
            // Default to landscape 450 x 216 pt (~159mm x 76mm) if caller gave portrait/unspecified media.
            val rawW = media?.widthMils?.let { (it * 72) / 1000 } ?: 450
            val rawH = media?.heightMils?.let { (it * 72) / 1000 } ?: 216
            val pageW = maxOf(rawW, rawH).coerceAtLeast(240)
            val pageH = minOf(rawW, rawH).coerceAtLeast(140)

            val pdf = PdfDocument()
            try {
                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, 1).create()
                val page = pdf.startPage(pageInfo)
                val canvas = page.canvas
                val cw = paper.canvasWidthPx.toFloat()
                val ch = paper.canvasHeightPx.toFloat()
                val margin = 10f
                val scale = min((pageW - margin * 2) / cw, (pageH - margin * 2) / ch)
                val dx = (pageW - cw * scale) / 2f
                val dy = (pageH - ch * scale) / 2f
                canvas.save()
                canvas.translate(dx, dy)
                canvas.scale(scale, scale)
                ShotReceiptRenderer.draw(context, canvas, model, paper)
                canvas.restore()
                pdf.finishPage(page)

                FileOutputStream(destination.fileDescriptor).use { out ->
                    pdf.writeTo(out)
                }
                callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            } catch (t: Throwable) {
                callback.onWriteFailed(t.localizedMessage ?: "Print write failed")
            } finally {
                pdf.close()
            }
        }
    }

    private class ColorCardPrintDocumentAdapter(
        private val context: Context,
        private val model: ShotPrintModel,
        private val cardOptions: ShotShareCardOptions,
        private val recipeShareUrl: String?,
        private val jobName: String,
    ) : PrintDocumentAdapter() {
        private var attributes: PrintAttributes? = null

        override fun onLayout(
            oldAttributes: PrintAttributes?,
            newAttributes: PrintAttributes,
            cancellationSignal: CancellationSignal?,
            callback: LayoutResultCallback,
            extras: Bundle?,
        ) {
            if (cancellationSignal?.isCanceled == true) {
                callback.onLayoutCancelled()
                return
            }
            attributes = newAttributes
            val info = PrintDocumentInfo.Builder("$jobName.pdf")
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(1)
                .build()
            callback.onLayoutFinished(info, newAttributes != oldAttributes)
        }

        override fun onWrite(
            pages: Array<out PageRange>,
            destination: ParcelFileDescriptor,
            cancellationSignal: CancellationSignal?,
            callback: WriteResultCallback,
        ) {
            if (cancellationSignal?.isCanceled == true) {
                callback.onWriteCancelled()
                return
            }
            val media = attributes?.mediaSize
            val pageW = (media?.widthMils?.let { (it * 72) / 1000 } ?: 595).coerceAtLeast(240)
            val pageH = (media?.heightMils?.let { (it * 72) / 1000 } ?: 842).coerceAtLeast(240)
            val bitmap = ShotShareCardRenderer.render(context, model, cardOptions, recipeShareUrl)
            val pdf = PdfDocument()
            try {
                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, 1).create()
                val page = pdf.startPage(pageInfo)
                val canvas = page.canvas
                val margin = 24f
                val availW = (pageW - margin * 2f).coerceAtLeast(1f)
                val availH = (pageH - margin * 2f).coerceAtLeast(1f)
                val scale = min(availW / bitmap.width.toFloat(), availH / bitmap.height.toFloat())
                val drawW = bitmap.width * scale
                val drawH = bitmap.height * scale
                val left = (pageW - drawW) / 2f
                val top = (pageH - drawH) / 2f
                val dst = android.graphics.RectF(left, top, left + drawW, top + drawH)
                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(bitmap, null, dst, paint)
                pdf.finishPage(page)
                FileOutputStream(destination.fileDescriptor).use { out ->
                    pdf.writeTo(out)
                }
                callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            } catch (t: Throwable) {
                callback.onWriteFailed(t.localizedMessage ?: "Print write failed")
            } finally {
                pdf.close()
                bitmap.recycle()
            }
        }
    }
}
