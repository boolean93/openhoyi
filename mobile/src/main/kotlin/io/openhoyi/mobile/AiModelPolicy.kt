package io.openhoyi.mobile

/** Trusted local official catalog, not the current account's GET /models response. */
internal data class AiModelSpec(val id: String, val label: String, val images: Boolean,
    val contextTokens: Long = 1_048_576, val maxOutputTokens: Long = 393216)
internal object AiModelPolicy {
    const val FLASH = "deepseek-flash"
    const val PRO = "deepseek-v4-pro"
    val models = listOf(AiModelSpec(FLASH, "DeepSeek Flash", true), AiModelSpec(PRO, "DeepSeek V4 Pro", false))
    fun isBuiltInDeepSeek(id: String): Boolean = id == FLASH || id == PRO
    fun validModelId(id: String?): Boolean = AiProviderCatalog.validModelId(id)
    fun known(id: String) = models.firstOrNull { it.id == id } ?: error("Unsupported model")
    fun resolve(id: String, provider: AiProviderConfig? = null): AiModelSpec {
        if (provider != null) return provider.resolveModel(id).toModelSpec()
        return models.firstOrNull { it.id == id } ?: run {
            require(validModelId(id)) { "Unsupported model" }
            AiModelSpec(id, id.substringAfterLast('/').ifBlank { id }, images = true, contextTokens = 131_072L, maxOutputTokens = 8192L)
        }
    }
    fun accepts(id: String, attachments: List<AiAttachment>) = known(id).images || attachments.none { it.kind == AiAttachmentKind.IMAGE }
    fun accepts(spec: AiModelSpec, attachments: List<AiAttachment>) = spec.images || attachments.none { it.kind == AiAttachmentKind.IMAGE }
}

/** A pure, non-network switch. The owner must atomically save the returned container before showing it. */
internal object AiModelSessions {
    const val MAX_INACTIVE_SLOTS = 8

    fun switch(current: AiSession, target: String): AiSession =
        switch(current, target, allowCustomModel = false, maxInactive = 1)

    fun switch(current: AiSession, target: String, allowCustomModel: Boolean, maxInactive: Int = MAX_INACTIVE_SLOTS): AiSession {
        if (allowCustomModel) require(AiModelPolicy.validModelId(target)) { "Unsupported model" }
        else AiModelPolicy.known(target)
        if (target == current.modelId) return current
        val restored = current.inactive.firstOrNull { it.modelId == target }
            ?: AiSession(current.epoch, emptyList(), AiProtocolHistory.empty(target, allowCustomModel = allowCustomModel), "", AiUsageSnapshot(), providerId = current.providerId)
        val prior = AiSession(current.epoch, current.lines, current.protocol, current.draft, current.usage,
            current.draftAttachments, ocr = current.ocr, unfinished = current.unfinished, otherDraft = current.otherDraft, providerId = current.providerId)
        val remaining = (listOf(prior) + current.inactive.filterNot { it.modelId == target || it.modelId == current.modelId })
            .take(maxInactive.coerceAtLeast(1))
        return AiSession(current.epoch, restored.lines, restored.protocol, restored.draft, restored.usage,
            restored.draftAttachments, remaining, restored.ocr, restored.unfinished, restored.otherDraft, providerId = current.providerId)
    }
}

/** Fence a late IO usage callback in the same critical section as successful slot replacement. */
internal object AiSessionTransactions {
    fun commit(lock: Any, candidate: AiSession, save: (AiSession) -> Boolean, committed: (AiSession) -> Unit): Boolean = synchronized(lock) {
        if (!save(candidate)) false else { committed(candidate); true }
    }
}
/** Activity-local operation identity; no identity or resumable request is persisted. */
internal class AiOperationFence {
    private var generation = 0L
    @Synchronized fun begin(): Long = ++generation
    @Synchronized fun invalidate() { generation++ }
    @Synchronized fun current(token: Long) = token == generation
}
