package io.openhoyi.mobile

/** A new library visit is not a new shot; the service deliberately keeps the last trace. */
internal class ExtractionLibraryPreview(baseline: Trace?) {
    // A bound service with no trace is different from a service that has not bound yet.
    data class Trace(val id: String?)

    var baseline = baseline
        private set

    fun hidesRetainedCup(current: Trace?, liveOrUnresolved: Boolean): Boolean {
        if (liveOrUnresolved) return false
        if (baseline == null) baseline = current
        return current?.id == null || current == baseline
    }
}
