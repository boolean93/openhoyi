package io.openhoyi.mobile

import android.content.Context

/** User-triggered review uses ordinary Chat consent, never the background review switch/ledger. */
internal class CompletionShotReviewAccess(
    private val context: Context,
    private val route: CompletionShotReview,
) {
    private val providerKeys = AiProviderKeyStore(context)
    private val registry get() = AiProviderRegistry.get(context)

    private fun savedRevision(): Long? {
        val provider = registry.activeProvider(providerKeys)
        val before = providerKeys.revision(provider.id)
        return before.takeIf { registry.isConfigured(provider, providerKeys) && providerKeys.revision(provider.id) == before }
    }

    fun hasConfiguredKey(): Boolean = savedRevision() != null
    val changes get() = route.changes
    fun availability(feedback: BrewFeedbackResult) = route.availability(feedback)
    fun isReady(feedback: BrewFeedbackResult): Boolean = route.ready(feedback)
    fun issue(feedback: BrewFeedbackResult): String? = route.issue(feedback, savedRevision())
    fun issueHistory(historyId: String): String? = route.issueHistory(historyId, savedRevision())
    fun abandon(token: String) = route.abandon(token)

    fun consume(token: String, consent: Boolean): CompletionShotReview.Request? =
        route.consume(token, savedRevision(), consent)
}
