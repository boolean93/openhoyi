package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Intent
import android.widget.Button
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Bind the visible record and hand it to the existing chat disclosure flow. */
internal fun ThemedActivity.historyAiReviewButton(
    style: TaskProductVisualStyle,
    shotId: String,
): Button = style.button(Button(this), primary = true).apply {
    tag = "product/history/ai-review"
    setText(R.string.completion_card_review)
    HomeVisualIcon.buttonIcon(this, "spark")
    val activity = this@historyAiReviewButton
    val app = application as MobileApplication
    val access = app.completionShotReviewAccess
    var reading = false
    setOnClickListener {
        if (reading) return@setOnClickListener
        if (!access.hasConfiguredKey()) {
            val registry = AiProviderRegistry.get(activity)
            val providerKeys = AiProviderKeyStore(activity)
            val active = registry.activeProvider(providerKeys)
            val message = if (providerKeys.status(active.id) == AiKeyStatus.UNAVAILABLE)
                R.string.ai_key_unavailable else R.string.ai_key_missing
            beanShowDialog(AlertDialog.Builder(activity)
                .setTitle(R.string.completion_card_review)
                .setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.ai_providers_title) { _, _ ->
                    startActivity(Intent(activity, AiKeyActivity::class.java))
                }.create())
            return@setOnClickListener
        }
        reading = true
        lifecycleScope.launch {
            try {
                val hasSamples = withContext(Dispatchers.IO) {
                    AiExtractionSamples.validId(shotId) && runCatching {
                        app.samples.loadPersisted(shotId).isNotEmpty()
                    }.getOrDefault(false)
                }
                if (isFinishing || isDestroyed || !isAttachedToWindow || !isShown || !hasWindowFocus()) return@launch
                if (!hasSamples) {
                    beanShowDialog(AlertDialog.Builder(activity)
                        .setTitle(R.string.completion_card_review)
                        .setMessage(R.string.completion_card_no_samples)
                        .setPositiveButton(android.R.string.ok, null).create())
                    return@launch
                }
                val ticket = access.issueHistory(shotId) ?: return@launch
                try { startActivity(AiChatActivity.completionReviewIntent(activity, ticket)) }
                catch (_: RuntimeException) { access.abandon(ticket) }
            } finally {
                reading = false
            }
        }
    }
}
