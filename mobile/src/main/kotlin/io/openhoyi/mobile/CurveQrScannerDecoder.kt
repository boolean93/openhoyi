package io.openhoyi.mobile

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.camera.core.ImageProxy
import zxingcpp.BarcodeReader

internal sealed interface QrCurveDecodeOutcome {
    data class CurveFound(val rawLink: String, val share: DecodedCurveShare) : QrCurveDecodeOutcome
    data class ExternalLinkFound(val rawLink: String) : QrCurveDecodeOutcome
    data class UnsupportedVersion(val rawLink: String, val foundVersion: Int, val maxSupportedVersion: Int) : QrCurveDecodeOutcome
    data class NonCurveQrFound(val rawText: String) : QrCurveDecodeOutcome
    data object NoQrFound : QrCurveDecodeOutcome
}

internal object CurveQrDecoder {
    private const val MAX_IMAGE_DIM = 2048

    fun createReader(): BarcodeReader = BarcodeReader(
        BarcodeReader.Options(
            formats = setOf(BarcodeReader.Format.QR_CODE),
            tryHarder = true,
            tryRotate = true,
            tryInvert = true,
            tryDownscale = true,
        ),
    )

    fun decodeImageProxy(reader: BarcodeReader, imageProxy: ImageProxy): QrCurveDecodeOutcome {
        val results = reader.read(imageProxy)
        return classify(results)
    }

    fun decodeUri(contentResolver: ContentResolver, uri: Uri): QrCurveDecodeOutcome {
        val bitmap = decodeBoundedBitmap(contentResolver, uri) ?: return QrCurveDecodeOutcome.NoQrFound
        return try {
            val reader = createReader()
            classify(reader.read(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    private fun classify(results: List<BarcodeReader.Result>): QrCurveDecodeOutcome {
        var unsupported: QrCurveDecodeOutcome.UnsupportedVersion? = null
        var nonCurveText: String? = null
        for (result in results) {
            val text = result.text?.trim().orEmpty()
            if (text.isEmpty()) continue
            val attempt = runCatching { CurveShareCodec.decodeAnyImportInput(text) }
            val share = attempt.getOrNull()
            if (share != null) return QrCurveDecodeOutcome.CurveFound(text, share)
            if (XBloomLinkParser.parse(text) != null) return QrCurveDecodeOutcome.ExternalLinkFound(text)
            val err = attempt.exceptionOrNull()
            if (err is UnsupportedCurveShareVersionException && unsupported == null) {
                unsupported = QrCurveDecodeOutcome.UnsupportedVersion(text, err.foundVersion, err.maxSupportedVersion)
            } else if (nonCurveText == null) {
                nonCurveText = text
            }
        }
        return unsupported
            ?: nonCurveText?.let { QrCurveDecodeOutcome.NonCurveQrFound(it) }
            ?: QrCurveDecodeOutcome.NoQrFound
    }

    private fun decodeBoundedBitmap(contentResolver: ContentResolver, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_IMAGE_DIM || bounds.outHeight / (sample * 2) >= MAX_IMAGE_DIM) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }
}
