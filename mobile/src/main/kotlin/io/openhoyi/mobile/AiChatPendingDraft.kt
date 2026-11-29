package io.openhoyi.mobile

/** UI-only submission state. A pending question is not part of protocol history. */
internal class AiChatPendingDraft {
    var draft: String = ""
    var pending: String? = null
        private set

    fun begin(text: String): Boolean {
        if (pending != null || text.isBlank()) return false
        pending = text
        draft = ""
        return true
    }

    fun release(): String? = pending.also { pending = null }

    /** Bound the combined checkpoint even though the two questions are stored separately. */
    fun remainingDraftCapacity(limit: Int): Int = (limit - (pending?.length ?: 0)).coerceAtLeast(0)

    fun clear() { draft = ""; pending = null }
}
