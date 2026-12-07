package io.openhoyi.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class CurveQrScannerActivity : ThemedActivity() {
    companion object {
        const val EXTRA_CURVE_TEXT = "scannedCurveText"
        private const val REQUEST_CAMERA = 71
        private const val REQUEST_PICK_IMAGE = 72
    }

    private lateinit var previewContainer: FrameLayout
    private lateinit var previewView: TextureView
    private lateinit var permissionPane: LinearLayout
    private lateinit var permissionMessage: TextView
    private lateinit var statusHint: TextView
    private var cameraProvider: ProcessCameraProvider? = null
    private var analyzerExecutor: ExecutorService? = null
    private var pendingSurfaceRequest: SurfaceRequest? = null
    private var lastBufferSize: Size? = null
    private var lastSensorRotation: Int = 0
    private val barcodeReader by lazy { CurveQrDecoder.createReader() }
    private val delivered = AtomicBoolean(false)
    private var lastNoticeMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val style = TaskProductVisualStyle(this)
        val body = style.page(this, getString(R.string.curve_scanner_title), getString(R.string.curve_scanner_hint))
        (body.tag as BeanPageRegions).header.protectPhotoSection(style)

        previewContainer = FrameLayout(this).apply {
            background = style.shape(Color.BLACK, false, 16)
            clipToOutline = true
            keepOwnBackdropTreatment()
        }
        body.addView(previewContainer, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = style.dp(8)
        })

        previewView = TextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    fulfillPendingSurfaceRequest(surface)
                    applyPreviewTransform(width, height)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    applyPreviewTransform(width, height)
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
        previewContainer.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        previewContainer.addView(ScannerReticleView(this), FrameLayout.LayoutParams(-1, -1))

        permissionPane = style.column("product/curve-scanner/permission").apply {
            gravity = Gravity.CENTER
            setPadding(style.dp(24), style.dp(24), style.dp(24), style.dp(24))
            setBackgroundColor(style.surface)
            visibility = View.GONE
        }
        permissionMessage = style.text(
            getString(R.string.curve_scanner_permission_needed),
            TaskProductVisualStyle.body,
            secondary = true,
        ).apply { gravity = Gravity.CENTER }
        style.add(permissionPane, permissionMessage)
        style.action(permissionPane, getString(R.string.curve_scanner_grant_permission), "product/curve-scanner/grant", primary = true, top = 16) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        }
        previewContainer.addView(permissionPane, FrameLayout.LayoutParams(-1, -1))

        statusHint = style.text(
            getString(R.string.curve_scanner_hint),
            TaskProductVisualStyle.auxiliary,
            "product/curve-scanner/status",
            secondary = true,
        ).apply {
            gravity = Gravity.CENTER
            protectPhotoSection(style)
        }
        style.add(body, statusHint, 12)

        val footer = style.row("product/curve-scanner/footer").apply { keepOwnBackdropTreatment() }
        val pickBtn = style.action(footer, getString(R.string.curve_import_pick_image), "product/curve-scanner/pick-image", outline = true, top = 0) {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"),
                REQUEST_PICK_IMAGE,
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) }
        }
        HomeVisualIcon.buttonIcon(pickBtn, "image")
        style.action(footer, getString(R.string.beans_cancel), "product/curve-scanner/cancel", outline = true, top = 0) {
            finish()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }
        body.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        analyzerExecutor = Executors.newSingleThreadExecutor()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else if (savedInstanceState == null) {
            showPermissionState(getString(R.string.curve_scanner_permission_needed))
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        } else {
            showPermissionState(getString(R.string.curve_scanner_permission_needed))
        }
    }

    private fun showPermissionState(message: String) {
        permissionMessage.text = message
        permissionPane.visibility = View.VISIBLE
        previewView.visibility = View.GONE
    }

    private fun startCamera() {
        permissionPane.visibility = View.GONE
        previewView.visibility = View.VISIBLE
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isFinishing || isDestroyed) return@addListener
            val provider = runCatching { future.get() }.getOrNull()
            if (provider == null) {
                showPermissionState(getString(R.string.curve_scanner_camera_unavailable))
                return@addListener
            }
            cameraProvider = provider
            val selector = when {
                provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                else -> null
            }
            if (selector == null) {
                showPermissionState(getString(R.string.curve_scanner_camera_unavailable))
                return@addListener
            }
            val mainExecutor = ContextCompat.getMainExecutor(this)
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(mainExecutor) { request ->
                    pendingSurfaceRequest = request
                    lastBufferSize = request.resolution
                    request.setTransformationInfoListener(mainExecutor) { info ->
                        lastSensorRotation = info.rotationDegrees
                        applyPreviewTransform(previewView.width, previewView.height)
                    }
                    val texture = previewView.surfaceTexture
                    if (previewView.isAvailable && texture != null) {
                        fulfillPendingSurfaceRequest(texture)
                        applyPreviewTransform(previewView.width, previewView.height)
                    }
                }
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            val executor = analyzerExecutor ?: return@addListener
            analysis.setAnalyzer(executor) { imageProxy ->
                try {
                    if (delivered.get()) return@setAnalyzer
                    when (val outcome = CurveQrDecoder.decodeImageProxy(barcodeReader, imageProxy)) {
                        is QrCurveDecodeOutcome.CurveFound -> {
                            if (delivered.compareAndSet(false, true)) {
                                runOnUiThread { deliverResult(outcome.rawLink) }
                            }
                        }
                        is QrCurveDecodeOutcome.ExternalLinkFound -> {
                            if (delivered.compareAndSet(false, true)) {
                                runOnUiThread { deliverResult(outcome.rawLink) }
                            }
                        }
                        is QrCurveDecodeOutcome.UnsupportedVersion -> {
                            if (delivered.compareAndSet(false, true)) {
                                runOnUiThread { deliverResult(outcome.rawLink) }
                            }
                        }
                        is QrCurveDecodeOutcome.NonCurveQrFound -> {
                            val now = System.currentTimeMillis()
                            if (now - lastNoticeMs > 1800L) {
                                lastNoticeMs = now
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        statusHint.setText(R.string.curve_import_qr_unrecognized)
                                    }
                                }
                            }
                        }
                        QrCurveDecodeOutcome.NoQrFound -> Unit
                    }
                } catch (_: Throwable) {
                    // Ignore transient frame errors and continue scanning next frame.
                } finally {
                    imageProxy.close()
                }
            }
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, preview, analysis)
            }.onFailure {
                showPermissionState(getString(R.string.curve_scanner_camera_unavailable))
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun fulfillPendingSurfaceRequest(texture: SurfaceTexture) {
        val request = pendingSurfaceRequest ?: return
        pendingSurfaceRequest = null
        texture.setDefaultBufferSize(request.resolution.width, request.resolution.height)
        val surface = Surface(texture)
        request.provideSurface(surface, ContextCompat.getMainExecutor(this)) {
            surface.release()
        }
    }

    private fun applyPreviewTransform(viewWidth: Int, viewHeight: Int) {
        val buffer = lastBufferSize ?: return
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rotated = lastSensorRotation == 90 || lastSensorRotation == 270
        val contentW = (if (rotated) buffer.height else buffer.width).toFloat()
        val contentH = (if (rotated) buffer.width else buffer.height).toFloat()
        if (contentW <= 0f || contentH <= 0f) return
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f
        val matrix = Matrix()
        val scale = maxOf(viewWidth / contentW, viewHeight / contentH)
        val sx = (contentW * scale) / viewWidth
        val sy = (contentH * scale) / viewHeight
        matrix.postScale(sx, sy, cx, cy)
        if (lastSensorRotation != 0) {
            matrix.postRotate(lastSensorRotation.toFloat(), cx, cy)
        }
        previewView.setTransform(matrix)
    }

    private fun deliverResult(text: String) {
        if (isFinishing || isDestroyed) return
        setResult(RESULT_OK, Intent().putExtra(EXTRA_CURVE_TEXT, text))
        finish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
        else showPermissionState(getString(R.string.curve_scanner_permission_needed))
    }

    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK_IMAGE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        statusHint.setText(R.string.curve_import_qr_reading)
        Thread({
            val outcome = runCatching { CurveQrDecoder.decodeUri(contentResolver, uri) }
                .getOrDefault(QrCurveDecodeOutcome.NoQrFound)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (outcome) {
                    is QrCurveDecodeOutcome.CurveFound -> deliverResult(outcome.rawLink)
                    is QrCurveDecodeOutcome.ExternalLinkFound -> deliverResult(outcome.rawLink)
                    is QrCurveDecodeOutcome.UnsupportedVersion -> deliverResult(outcome.rawLink)
                    is QrCurveDecodeOutcome.NonCurveQrFound -> statusHint.setText(R.string.curve_import_qr_unrecognized)
                    QrCurveDecodeOutcome.NoQrFound -> statusHint.setText(R.string.curve_import_qr_not_found)
                }
            }
        }, "curve-qr-gallery-from-scanner").start()
    }

    override fun onDestroy() {
        pendingSurfaceRequest?.willNotProvideSurface()
        pendingSurfaceRequest = null
        cameraProvider?.unbindAll()
        analyzerExecutor?.shutdown()
        super.onDestroy()
    }

    private class ScannerReticleView(context: android.content.Context) : View(context) {
        private val scrim = Paint().apply { color = 0x55000000 }
        private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
        }
        private val box = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val side = minOf(width, height) * 0.62f
            val left = (width - side) / 2f
            val top = (height - side) / 2f
            box.set(left, top, left + side, top + side)
            canvas.drawRect(0f, 0f, width.toFloat(), box.top, scrim)
            canvas.drawRect(0f, box.bottom, width.toFloat(), height.toFloat(), scrim)
            canvas.drawRect(0f, box.top, box.left, box.bottom, scrim)
            canvas.drawRect(box.right, box.top, width.toFloat(), box.bottom, scrim)

            val len = side * 0.14f
            canvas.drawLine(box.left, box.top, box.left + len, box.top, corner)
            canvas.drawLine(box.left, box.top, box.left, box.top + len, corner)
            canvas.drawLine(box.right, box.top, box.right - len, box.top, corner)
            canvas.drawLine(box.right, box.top, box.right, box.top + len, corner)
            canvas.drawLine(box.left, box.bottom, box.left + len, box.bottom, corner)
            canvas.drawLine(box.left, box.bottom, box.left, box.bottom - len, corner)
            canvas.drawLine(box.right, box.bottom, box.right - len, box.bottom, corner)
            canvas.drawLine(box.right, box.bottom, box.right, box.bottom - len, corner)
        }
    }
}
