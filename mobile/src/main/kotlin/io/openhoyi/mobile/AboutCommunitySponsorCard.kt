package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.InterruptedIOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Displays the WeChat community group QR and voluntary sponsor QR in Settings -> About.
 * Both images are fetched directly from the deployed GitHub Pages files with local disk caching
 * so updating the Pages QR file refreshes existing installs without an app release.
 */
internal class AboutCommunitySponsorCard(
    private val activity: Activity,
    parent: LinearLayout,
    private val visual: SettingsVisualStyle,
    private val store: PagesQrAssetStore = PagesQrAssetStore(PagesQrAssets.cacheDir(activity.cacheDir)),
) {
    private val style = visual.palette
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "openhoyi-pages-qr").apply { isDaemon = true }
    }
    private var closed = false
    private var previewDialog: AlertDialog? = null

    private val groupSlot: QrCardSlot
    private val sponsorSlot: QrCardSlot

    init {
        val grid = SettingsWideGrid(
            context = activity,
            style = style,
            maxColumns = 2,
            minimumCellDp = 240,
            minimumWideDp = 500,
            gapDp = 12,
            equalizeRowHeight = true,
        ).apply {
            tag = "product/settings/app/community/grid"
        }

        groupSlot = QrCardSlot(
            asset = PagesQrAsset.WECHAT_GROUP,
            cardTag = "product/settings/app/community/card",
            imageTag = "product/settings/app/community/qr",
            title = activity.getString(R.string.settings_community_group_title),
            description = activity.getString(R.string.settings_community_group_desc),
            note = activity.getString(R.string.settings_community_group_note),
            imageContentDescription = activity.getString(R.string.settings_qr_group_image_cd),
            showRefreshButton = true,
        )
        sponsorSlot = QrCardSlot(
            asset = PagesQrAsset.WECHAT_SPONSOR,
            cardTag = "product/settings/app/sponsor/card",
            imageTag = "product/settings/app/sponsor/qr",
            title = activity.getString(R.string.settings_sponsor_title),
            description = activity.getString(R.string.settings_sponsor_desc),
            note = activity.getString(R.string.settings_sponsor_note),
            imageContentDescription = activity.getString(R.string.settings_qr_sponsor_image_cd),
            showRefreshButton = false,
        )

        grid.addView(groupSlot.root)
        grid.addView(sponsorSlot.root)
        style.add(parent, grid, 12)

        groupSlot.loadCachedFirst()
        sponsorSlot.loadCachedFirst()
    }

    /** Triggers a background conditional refresh once the About/Maintenance section becomes active. */
    fun refreshIfNeeded() {
        if (closed) return
        groupSlot.refreshIfNeeded()
        sponsorSlot.refreshIfNeeded()
    }

    fun pause() {
        groupSlot.cancelActiveFetch()
        sponsorSlot.cancelActiveFetch()
    }

    fun close() {
        if (closed) return
        closed = true
        pause()
        previewDialog?.dismiss()
        previewDialog = null
        groupSlot.clear()
        sponsorSlot.clear()
        executor.shutdownNow()
    }

    private fun openSupportWebsite() {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PagesQrAssets.SUPPORT_PAGE_URL)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.settings_project_open_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun saveBitmapToGallery(asset: PagesQrAsset, bitmap: Bitmap) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ShareMediaHelper.savePngToGallery(activity, asset.galleryFileName, bitmap)
                .onSuccess {
                    Toast.makeText(activity, R.string.settings_qr_saved_gallery, Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    Toast.makeText(activity, R.string.settings_qr_save_failed, Toast.LENGTH_LONG).show()
                }
        } else {
            runCatching {
                val cached = ShareMediaHelper.writeCachePng(activity, asset.galleryFileName, bitmap)
                val uri = ShareMediaHelper.fileUri(activity, cached)
                activity.startActivity(
                    ShareMediaHelper.shareFileIntent(
                        context = activity,
                        uri = uri,
                        mimeType = "image/png",
                        label = asset.galleryFileName,
                        chooserTitle = activity.getString(R.string.settings_qr_save),
                    ),
                )
            }.onFailure {
                Toast.makeText(activity, R.string.settings_qr_save_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showPreviewDialog(slot: QrCardSlot) {
        val bitmap = slot.currentBitmap ?: return
        if (closed || activity.isFinishing || activity.isDestroyed) return
        previewDialog?.dismiss()

        val visible = Rect().apply { activity.window.decorView.getWindowVisibleDisplayFrame(this) }
        val maxImageHeight = ((visible.height().takeIf { it > 0 }
            ?: activity.resources.displayMetrics.heightPixels) * 0.56f).toInt().coerceAtLeast(style.dp(220))
        val maxImageWidth = ((visible.width().takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels) * 0.72f).toInt()
            .coerceAtMost(style.dp(340))
            .coerceAtLeast(style.dp(200))

        val content = style.column("product/settings/app/qr/preview-dialog").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            setPadding(style.dp(20), style.dp(18), style.dp(20), style.dp(16))
        }
        style.add(
            content,
            style.text(slot.title, TaskProductVisualStyle.section, "product/settings/app/qr/preview-title").apply {
                gravity = Gravity.CENTER_HORIZONTAL
            },
        )

        val imageBox = FrameLayout(activity).apply {
            background = qrFrameDrawable(ready = true)
            setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
        }
        val aspect = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1).toFloat()
        var targetWidth = maxImageWidth
        var targetHeight = (targetWidth / aspect).toInt()
        if (targetHeight > maxImageHeight) {
            targetHeight = maxImageHeight
            targetWidth = (targetHeight * aspect).toInt().coerceAtLeast(style.dp(160))
        }
        val previewImage = ImageView(activity).apply {
            tag = "product/settings/app/qr/preview-image"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bitmap)
            contentDescription = slot.imageContentDescription
            applyRoundedClip(style.dp(8))
        }
        imageBox.addView(previewImage, FrameLayout.LayoutParams(targetWidth, targetHeight, Gravity.CENTER))
        content.addView(
            imageBox,
            LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = style.dp(14)
            },
        )

        style.add(
            content,
            style.text(
                activity.getString(R.string.settings_qr_preview_hint),
                TaskProductVisualStyle.auxiliary,
                secondary = true,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            },
            12,
        )

        val actions = style.row("product/settings/app/qr/preview-actions")
        val saveButton = style.button(Button(activity), primary = true).apply {
            text = activity.getString(R.string.settings_qr_save)
            tag = "product/settings/app/qr/preview-save"
            minHeight = style.dp(48)
            setOnClickListener {
                slot.currentBitmap?.let { saveBitmapToGallery(slot.asset, it) }
            }
        }
        val closeButton = style.button(Button(activity), outline = true).apply {
            text = activity.getString(R.string.settings_qr_close)
            tag = "product/settings/app/qr/preview-close"
            minHeight = style.dp(48)
            setOnClickListener { previewDialog?.dismiss() }
        }
        actions.addView(saveButton, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        actions.addView(closeButton, LinearLayout.LayoutParams(0, -2, 1f))
        style.add(content, actions, 14)

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            addView(content, FrameLayout.LayoutParams(-1, -2))
        }

        val dialog = AlertDialog.Builder(activity)
            .setView(scroll)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnDismissListener {
            if (previewDialog === dialog) previewDialog = null
        }
        previewDialog = dialog
        dialog.show()
    }

    private fun qrFrameDrawable(ready: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(if (ready) Color.WHITE else style.page)
        cornerRadius = style.dp(12).toFloat()
        setStroke(style.dp(1).coerceAtLeast(1), style.border)
    }

    private fun View.applyRoundedClip(radiusPx: Int) {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx.toFloat())
            }
        }
        clipToOutline = true
    }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxSidePx: Int = 1600): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maxSidePx) {
            sample *= 2
        }
        val decode = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decode)
    }

    private inner class QrCardSlot(
        val asset: PagesQrAsset,
        cardTag: String,
        imageTag: String,
        val title: String,
        description: String,
        note: String,
        val imageContentDescription: String,
        private val showRefreshButton: Boolean,
    ) {
        var currentBitmap: Bitmap? = null
            private set

        private var loading = false
        private var failed = false
        private var initialFetchDone = false
        private var generation = 0L
        private var activeCall: PagesQrFetchCall? = null

        val root: LinearLayout = style.column(cardTag).apply {
            setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
            background = style.shape(style.surface, true, 16)
            markSettingsGroupMaterial(style)
        }

        private val frame: FrameLayout
        private val imageView: ImageView
        private val loadingBox: LinearLayout
        private val errorBox: LinearLayout
        private val saveButton: Button
        private val secondaryButton: Button

        init {
            style.add(root, style.text(title, TaskProductVisualStyle.action))
            style.add(root, style.text(description, TaskProductVisualStyle.auxiliary, secondary = true), 4)

            val qrWidth = style.dp(156)
            val qrHeight = style.dp(214)
            frame = FrameLayout(activity).apply {
                background = qrFrameDrawable(ready = false)
                setPadding(style.dp(6), style.dp(6), style.dp(6), style.dp(6))
                setOnClickListener { showPreviewDialog(this@QrCardSlot) }
            }

            imageView = ImageView(activity).apply {
                tag = imageTag
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = imageContentDescription
                visibility = View.GONE
                applyRoundedClip(style.dp(8))
                setOnClickListener { showPreviewDialog(this@QrCardSlot) }
            }
            frame.addView(imageView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

            loadingBox = style.column().apply {
                gravity = Gravity.CENTER
                visibility = View.GONE
                setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
            }
            loadingBox.addView(
                ProgressBar(activity).apply { isIndeterminate = true },
                LinearLayout.LayoutParams(style.dp(28), style.dp(28)).apply { gravity = Gravity.CENTER_HORIZONTAL },
            )
            loadingBox.addView(
                style.text(activity.getString(R.string.settings_qr_loading), TaskProductVisualStyle.auxiliary, secondary = true)
                    .apply { gravity = Gravity.CENTER_HORIZONTAL },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) },
            )
            frame.addView(loadingBox, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

            errorBox = style.column().apply {
                gravity = Gravity.CENTER
                visibility = View.GONE
                setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
            }
            errorBox.addView(
                style.text(activity.getString(R.string.settings_qr_load_failed), TaskProductVisualStyle.auxiliary, secondary = true)
                    .apply { gravity = Gravity.CENTER_HORIZONTAL },
                LinearLayout.LayoutParams(-1, -2),
            )
            val retryButton = style.button(Button(activity), outline = true).apply {
                text = activity.getString(R.string.settings_qr_retry)
                tag = "$cardTag/retry"
                minHeight = style.dp(44)
                setOnClickListener { startFetch(forceRefresh = true, userInitiated = true) }
            }
            errorBox.addView(
                retryButton,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
            )
            val openSiteButton = style.button(Button(activity)).apply {
                text = activity.getString(R.string.settings_qr_open_website)
                tag = "$cardTag/website"
                minHeight = style.dp(44)
                setOnClickListener { openSupportWebsite() }
            }
            errorBox.addView(
                openSiteButton,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) },
            )
            frame.addView(errorBox, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

            root.addView(
                frame,
                LinearLayout.LayoutParams(qrWidth, qrHeight).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = style.dp(10)
                    bottomMargin = style.dp(10)
                },
            )

            // Keep action rows aligned across side-by-side cards when descriptions wrap differently.
            root.addView(View(activity), LinearLayout.LayoutParams(-1, 0, 1f))

            val actionRow = style.row("$cardTag/actions")
            saveButton = style.button(Button(activity), outline = true).apply {
                text = activity.getString(R.string.settings_qr_save)
                tag = "$cardTag/save"
                maxLines = 2
                setOnClickListener {
                    currentBitmap?.let { saveBitmapToGallery(asset, it) }
                }
            }
            secondaryButton = style.button(Button(activity)).apply {
                maxLines = 2
                if (showRefreshButton) {
                    text = activity.getString(R.string.settings_qr_refresh)
                    tag = "$cardTag/refresh"
                    setOnClickListener { startFetch(forceRefresh = true, userInitiated = true) }
                } else {
                    text = activity.getString(R.string.settings_qr_enlarge)
                    tag = "$cardTag/enlarge"
                    setOnClickListener { showPreviewDialog(this@QrCardSlot) }
                }
            }
            actionRow.addView(saveButton, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            actionRow.addView(secondaryButton, LinearLayout.LayoutParams(0, -2, 1f))
            style.add(root, actionRow)

            style.add(root, style.text(note, TaskProductVisualStyle.auxiliary, secondary = true), 8)
            render()
        }

        fun loadCachedFirst() {
            val token = ++generation
            runCatching {
                executor.execute {
                    val cached = store.readCachedBytes(asset)
                    val decoded = cached?.let(::decodeBoundedBitmap)
                    mainHandler.post {
                        if (closed || token != generation || currentBitmap != null) return@post
                        if (decoded != null) {
                            currentBitmap = decoded
                            imageView.setImageBitmap(decoded)
                            failed = false
                            render()
                        }
                    }
                }
            }
        }

        fun refreshIfNeeded() {
            if (initialFetchDone || loading) return
            startFetch(forceRefresh = false, userInitiated = false)
        }

        fun cancelActiveFetch() {
            generation++
            activeCall?.cancel()
            activeCall = null
            if (loading) {
                loading = false
                render()
            }
        }

        fun clear() {
            cancelActiveFetch()
            imageView.setImageDrawable(null)
            currentBitmap = null
        }

        private fun startFetch(forceRefresh: Boolean, userInitiated: Boolean) {
            if (closed) return
            activeCall?.cancel()
            val token = ++generation
            loading = true
            if (currentBitmap == null) failed = false
            val call = store.newFetchCall(asset, forceRefresh = forceRefresh)
            activeCall = call
            render()

            runCatching {
                executor.execute {
                    try {
                        val result = call.execute()
                        val decoded = if (result.status == PagesQrFetchStatus.UPDATED || currentBitmap == null) {
                            decodeBoundedBitmap(result.bytes)
                        } else {
                            null
                        }
                        if (result.status == PagesQrFetchStatus.UPDATED && decoded == null) {
                            throw IllegalStateException("Decoded QR bitmap was null")
                        }
                        mainHandler.post {
                            if (closed || token != generation || activity.isFinishing || activity.isDestroyed) return@post
                            activeCall = null
                            loading = false
                            failed = false
                            initialFetchDone = true
                            if (decoded != null) {
                                currentBitmap = decoded
                                imageView.setImageBitmap(decoded)
                            }
                            render()
                            if (userInitiated) {
                                val messageRes = if (result.status == PagesQrFetchStatus.UPDATED) {
                                    R.string.settings_qr_refreshed
                                } else {
                                    R.string.settings_qr_already_latest
                                }
                                Toast.makeText(activity, messageRes, Toast.LENGTH_SHORT).show()
                            }
                        }
                    } catch (_: InterruptedIOException) {
                        // Cancelled by lifecycle pause or newer request.
                    } catch (_: Exception) {
                        mainHandler.post {
                            if (closed || token != generation || activity.isFinishing || activity.isDestroyed) return@post
                            activeCall = null
                            loading = false
                            if (currentBitmap == null) failed = true
                            render()
                            if (userInitiated) {
                                Toast.makeText(activity, R.string.settings_qr_refresh_failed, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }.onFailure {
                activeCall = null
                loading = false
                if (currentBitmap == null) failed = true
                render()
            }
        }

        private fun render() {
            val hasImage = currentBitmap != null
            frame.background = qrFrameDrawable(ready = hasImage)
            imageView.visibility = if (hasImage) View.VISIBLE else View.GONE
            loadingBox.visibility = if (!hasImage && (loading || !failed)) View.VISIBLE else View.GONE
            errorBox.visibility = if (!hasImage && !loading && failed) View.VISIBLE else View.GONE

            saveButton.isEnabled = hasImage
            if (showRefreshButton) {
                secondaryButton.isEnabled = !loading
                secondaryButton.setText(if (loading) R.string.settings_qr_refreshing else R.string.settings_qr_refresh)
            } else {
                secondaryButton.isEnabled = hasImage
            }
        }
    }
}
