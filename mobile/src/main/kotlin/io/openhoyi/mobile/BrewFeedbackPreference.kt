package io.openhoyi.mobile

/** Local display/audio preference only. Failed disk writes never change process authority. */
internal class BrewFeedbackPreference(private val storage: Storage) {
    interface Storage {
        fun read(): Boolean?
        fun write(enabled: Boolean): Boolean
        fun readAudio(): Boolean? = false
        fun writeAudio(enabled: Boolean): Boolean = true
    }
    @Volatile private var current = try { storage.read() ?: false } catch (_: RuntimeException) { false }
    @Volatile private var currentAudio = try { storage.readAudio() ?: false } catch (_: RuntimeException) { false }
    private val observers = mutableMapOf<Any, (Boolean) -> Unit>()
    private val audioObservers = mutableMapOf<Any, (Boolean) -> Unit>()
    private var revision = 0L
    private var audioRevision = 0L
    val enabled: Boolean get() = current
    val audioEnabled: Boolean get() = currentAudio
    @Synchronized fun observe(owner: Any, callback: (Boolean) -> Unit) {
        observers[owner] = callback
        try { callback(current) } catch (_: RuntimeException) { /* Local display failure only. */ }
    }
    @Synchronized fun unobserve(owner: Any) {
        observers.remove(owner)
        audioObservers.remove(owner)
    }
    @Synchronized fun observeAudio(owner: Any, callback: (Boolean) -> Unit) {
        audioObservers[owner] = callback
        try { callback(currentAudio) } catch (_: RuntimeException) { /* Local display failure only. */ }
    }
    @Synchronized fun setEnabled(enabled: Boolean): Boolean {
        if (current == enabled) return true
        if (!(try { storage.write(enabled) } catch (_: RuntimeException) { false })) return false
        current = enabled
        val version = ++revision
        for ((owner, callback) in observers.toMap()) {
            if (revision != version) break
            if (observers[owner] !== callback) continue
            try { callback(enabled) } catch (_: RuntimeException) { /* Do not block other display owners. */ }
        }
        return true
    }
    @Synchronized fun setAudioEnabled(enabled: Boolean): Boolean {
        if (currentAudio == enabled) return true
        if (!(try { storage.writeAudio(enabled) } catch (_: RuntimeException) { false })) return false
        currentAudio = enabled
        val version = ++audioRevision
        for ((owner, callback) in audioObservers.toMap()) {
            if (audioRevision != version) break
            if (audioObservers[owner] !== callback) continue
            try { callback(enabled) } catch (_: RuntimeException) { /* Do not block other display owners. */ }
        }
        return true
    }
}
