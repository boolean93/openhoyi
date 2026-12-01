package io.openhoyi.mobile

import android.widget.LinearLayout

/** Historical chart is decoded from bounded local samples off the UI thread. */
class HistoryDetailActivity : ThemedActivity() {
    override fun onStart() {
        super.onStart()
        val visual = ExtractionHistoryVisualStyle(this)
        val body = visual.palette.page(this, if (BuildConfig.MOCK_MODE) getString(R.string.history_detail_mock_title) else getString(R.string.history_detail_title))
        // This page alone tightens shell whitespace; shared/live page chrome remains unchanged.
        (body.parent as? LinearLayout)?.setPadding(dp(16), dp(4), dp(16), dp(4))
        val shotId = intent.getStringExtra("shotId")
        val header = (body.tag as BeanPageRegions).header
        if (!shotId.isNullOrBlank()) {
            val printButton = visual.palette.button(android.widget.Button(this), outline = true).apply {
                setText(R.string.shot_print_entry)
                tag = "product/history/print"
                minHeight = dp(48)
                minimumHeight = dp(48)
                HomeVisualIcon.buttonIcon(this, "print")
                protectRoundedBackdropContent(visual.palette.surface, dp(12))
                setOnClickListener { startActivity(ShotPrintActivity.intent(this@HistoryDetailActivity, shotId)) }
            }
            header.addView(
                printButton,
                (header.childCount - 1).coerceAtLeast(0),
                LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(8)
                    marginEnd = dp(8)
                },
            )
        }
        header.protectPhotoSection(visual.palette)
        (header.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(4)
        renderHistoryDetail(body, shotId, standalone = true, visual = visual)
    }

    private fun dp(value: Int) = HoyiUi.dp(this, value)
}
