package io.openhoyi.session

/** Shared tare outcome; a GATT write is not evidence that the scale has zeroed. */
class StandaloneTare(private val storage:Storage=VolatileStorage(),private val clock: () -> Long) {
    interface Storage { fun read():Boolean; fun write(pending:Boolean):Boolean }
    private class VolatileStorage:Storage {
        private var pending=false
        override fun read()=pending
        override fun write(pending:Boolean):Boolean { this.pending=pending;return true }
    }
    enum class State { IDLE, WRITING, WAITING_ZERO, CONFIRMED, FAILED, UNKNOWN }
    private var unknownSinceMs: Long? = null
    var state = if(runCatching(storage::read).getOrDefault(true))State.UNKNOWN else State.IDLE
        private set(value) {
            unknownSinceMs = if (value == State.UNKNOWN) clock() else null
            field = value
        }
    val unresolved: Boolean get() = state in setOf(State.WRITING, State.WAITING_ZERO, State.UNKNOWN)
    // After restoring an unknown marker there is no old live observation to exclude.
    internal fun canRetryUnknownTare(readingAtMs: Long): Boolean {
        val unknownAt = unknownSinceMs
        return state == State.UNKNOWN && (unknownAt == null || readingAtMs > unknownAt)
    }
    private var priorUnknown = false
    private var bestEffort = false
    private var serial = 0L
    val generation: Long get() = serial
    private var writtenAt = 0L
    private var writtenAfterSample = 0L
    private var deadline: Long? = null

    fun begin(bestEffort: Boolean = false): Long? {
        if (state == State.WRITING || state == State.WAITING_ZERO) return null
        deadline = null
        priorUnknown = state == State.UNKNOWN
        this.bestEffort = bestEffort
        // Persist before obtaining a token for durable tares: no durable request may enter the queue without this record.
        // Best-effort (passive/flush) tares keep single-flight exclusion without arming durable UNKNOWN recovery.
        if (!bestEffort && !persist(true)) { state = State.UNKNOWN; return null }
        state = State.WRITING
        return ++serial
    }

    private fun settleUnconfirmed(): State = if (bestEffort && !priorUnknown) State.IDLE else State.UNKNOWN

    fun written(token: Long, result: OperationResult, sampleSerial: Long): Boolean {
        if (token != serial || state != State.WRITING) return false
        state = when (result) {
            is OperationResult.Success -> {
                writtenAfterSample = sampleSerial
                writtenAt = clock()
                deadline = writtenAt + 5000L
                State.WAITING_ZERO
            }
            is OperationResult.Failed, is OperationResult.Cancelled -> when {
                priorUnknown -> State.UNKNOWN
                bestEffort -> State.IDLE
                !persist(false) -> State.UNKNOWN
                else -> State.FAILED
            }
            is OperationResult.Unknown -> settleUnconfirmed()
        }
        return true
    }

    fun sample(sampleSerial: Long, hundredthsGram: Int, capturedAtMs: Long? = null) {
        tick()
        if (state != State.WAITING_ZERO || sampleSerial <= writtenAfterSample) return
        writtenAfterSample = sampleSerial
        if (capturedAtMs != null && (capturedAtMs <= writtenAt || !TelemetryFreshness.isFresh(capturedAtMs, clock()))) return
        if (ScaleReadingPolicy.isNearZero(hundredthsGram)) {
            val clearRequired = !bestEffort || priorUnknown
            state = if (!clearRequired || persist(false)) State.CONFIRMED else State.UNKNOWN
        }
    }

    private fun persist(pending:Boolean)=runCatching { storage.write(pending) }.getOrDefault(false)

    fun tick() {
        if (state == State.WAITING_ZERO && deadline?.let { clock() >= it } == true) state = settleUnconfirmed()
    }

    fun timeout(token: Long) {
        if (token == serial && state == State.WAITING_ZERO) state = settleUnconfirmed()
    }

    fun disconnected() {
        if (state == State.WRITING || state == State.WAITING_ZERO) state = settleUnconfirmed()
    }
}
