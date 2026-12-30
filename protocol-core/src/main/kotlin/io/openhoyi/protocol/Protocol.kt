package io.openhoyi.protocol

/** Value semantics and defensive copies, including at the transport boundary. */
class ByteFrame(bytes: ByteArray, private val sensitive: Boolean = false) {
    private val bytes = bytes.copyOf()
    val size: Int get() = bytes.size
    fun toByteArray(): ByteArray = bytes.copyOf()
    /** Explicit wire export; callers must never log authentication frames. */
    fun hex(): String = bytes.joinToString("") { "%02X".format(it.toInt() and 255) }
    override fun toString(): String = if (sensitive) "ByteFrame([REDACTED], size=$size)" else "ByteFrame(${hex()})"
    override fun equals(other: Any?): Boolean = other is ByteFrame && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
}
sealed interface DecodeResult<out T> {
    data class Valid<T>(val value: T) : DecodeResult<T>
    data class Unknown(val raw: ByteFrame) : DecodeResult<Nothing>
    data class Invalid(val reason: String, val raw: ByteFrame) : DecodeResult<Nothing>
}
sealed interface HoyiMessage { val raw: ByteFrame }
data class Settings(
    val firmwareMajor: Int, val firmwareMinor: Int, val firmwarePatch: Int, val flags: Int,
    val brewTemperatureC: Int, val brewCompensationTenthsC: Int, val steamTemperatureC: Int,
    val standbyMinutes: Int, val standbyTemperatureC: Int, val cupCount: Int, val filterFlags: Int,
    override val raw: ByteFrame,
) : HoyiMessage {
    val firmwareInteger: Int get() = (firmwareMajor shl 8) or (firmwareMinor shl 4) or firmwarePatch
    val brewHeating: Boolean get() = flags and 32 != 0
    val steamHeating: Boolean get() = flags and 16 != 0
    val filterInstalled: Boolean? get() = if (firmwareInteger >= 276) filterFlags and 2 != 0 else null
}
data class IdleTelemetry(
    val brewTemperatureHundredthsC: Int, val steamTemperatureHundredthsC: Int,
    val brewPressureTenthsBar: Int, val steamPressureTenthsBar: Int, val sleepStateRaw: Int,
    val alarmBits: Int, val cupCount: Int, val extraSensorRaw: Int, override val raw: ByteFrame,
) : HoyiMessage
/** Ambiguous fields retain wire names/bits; session inference belongs above this layer. */
data class ExtractionTelemetry(
    val slotOrPhase: Int, val elapsedSeconds: Int, val pressureTenthsBar: Int,
    val totalWaterTenthsMl: Int, val brewTemperatureHundredthsC: Int, val flowTenthsMlPerSecond: Int,
    val statusBits: Int, val manualStageRaw: Int, override val raw: ByteFrame,
) : HoyiMessage {
    val valveOpen: Boolean get() = statusBits and 64 != 0
    val brewWait: Boolean get() = statusBits and 32 != 0
}
data class SleepDay(val sleepHour: Int, val sleepMinute: Int, val wakeHour: Int, val wakeMinute: Int)
class SleepPart(val firstDaySundayIndex: Int, val enabledBits: Int?, days: List<SleepDay>, override val raw: ByteFrame) : HoyiMessage {
    val days: List<SleepDay> = java.util.Collections.unmodifiableList(days.toList())
}
data class WeeklySleepDay(val enabled: Boolean, val time: SleepDay)

/** Sunday-first schedule. A complete readback needs both 0x83 sleep fragments. */
class WeeklySleepSchedule(days: List<WeeklySleepDay>) {
    val days: List<WeeklySleepDay> = java.util.Collections.unmodifiableList(days.toList())

    init {
        require(this.days.size == 7) { "Weekly sleep schedule requires seven days" }
        require(this.days.all { day ->
            day.time.sleepHour in 0..23 && day.time.sleepMinute in 0..59 &&
                day.time.wakeHour in 0..23 && day.time.wakeMinute in 0..59
        }) { "Weekly sleep schedule contains an invalid time" }
    }

    companion object {
        fun fromReadback(first: SleepPart?, second: SleepPart?): WeeklySleepSchedule? {
            if (first == null || second == null || first.firstDaySundayIndex != 0 ||
                first.enabledBits == null || first.days.size != 4 ||
                second.firstDaySundayIndex != 4 || second.days.size != 3) return null
            val days = (first.days + second.days).mapIndexed { index, time ->
                WeeklySleepDay(first.enabledBits and (0x80 shr index) != 0, time)
            }
            return runCatching { WeeklySleepSchedule(days) }.getOrNull()
        }
    }
}
data class LiveDecodeOutcome<out T>(val result: DecodeResult<T>, val resynchronized: Boolean = false)

object HoyiCodec {
    private const val EXTRACTION_FRAME_SIZE = 13
    private const val EXTRACTION_PROTOCOL_HEADER = 0x08

    fun decode(bytes: ByteArray): DecodeResult<HoyiMessage> = decode(bytes, verifyChecksum = false)

    /** The checksum applies to Settings, both weekly parts, and Idle, but not Extraction. */
    fun decodeLive(bytes: ByteArray): DecodeResult<HoyiMessage> = decode(bytes, verifyChecksum = true)

    /**
     * Decodes a live coffee notification, with bounded tail resynchronization when a truncated
     * previous frame is concatenated before a complete valid trailing frame.
     */
    fun decodeLiveResynchronized(bytes: ByteArray): LiveDecodeOutcome<HoyiMessage> {
        val first = decodeLive(bytes)
        if (first !is DecodeResult.Unknown || bytes.size <= EXTRACTION_FRAME_SIZE) {
            return LiveDecodeOutcome(first)
        }
        val maxOffset = bytes.size - EXTRACTION_FRAME_SIZE
        for (offset in 1..maxOffset) {
            val lead = bytes[offset].toInt() and 0xFF
            if (lead != 0x83 && lead != 0x40 && lead != 0x80) continue
            val slice = bytes.copyOfRange(offset, bytes.size)
            if (lead == 0x80) {
                if (slice.size != EXTRACTION_FRAME_SIZE || (slice[1].toInt() and 0xFF) != EXTRACTION_PROTOCOL_HEADER) {
                    continue
                }
            }
            val candidate = decodeLive(slice)
            if (candidate is DecodeResult.Valid) {
                return LiveDecodeOutcome(candidate, resynchronized = true)
            }
        }
        return LiveDecodeOutcome(first)
    }

    private fun decode(bytes: ByteArray, verifyChecksum: Boolean): DecodeResult<HoyiMessage> {
        val raw=ByteFrame(bytes); val b=raw.toByteArray()
        fun invalid()=DecodeResult.Invalid("Unexpected HOYI notification length",raw)
        fun invalidChecksum()=DecodeResult.Invalid("HOYI notification XOR mismatch",raw)
        fun checksumMatches()=!verifyChecksum || b.fold(0){acc,value -> acc xor (value.toInt() and 255)}==0
        if (b.isEmpty()) return invalid()
        fun u(i:Int)=b[i].toInt() and 255
        fun word(i:Int)=(u(i) shl 8) or u(i+1)
        return when(u(0)) {
            0x83 -> {
                if(b.size<2) return invalid()
                when {
                    u(1)<0x40 -> {
                        if(b.size!=13) return invalid()
                        if(!checksumMatches())return invalidChecksum()
                        DecodeResult.Valid(Settings(u(1),u(2) shr 4,u(2) and 15,u(3),u(4),u(5),u(6),u(7),u(8),word(9),u(11),raw))
                    }
                    u(1)==0x40 || u(1)==0x80 -> {
                        val first=u(1)==0x40
                        if(b.size != if(first) 20 else 15) return invalid()
                        if(!checksumMatches())return invalidChecksum()
                        val offset=if(first)3 else 2
                        val days=(0 until if(first)4 else 3).map { val i=offset+it*4; SleepDay(u(i),u(i+1),u(i+2),u(i+3)) }
                        DecodeResult.Valid(SleepPart(if(first)0 else 4,if(first)u(2) else null,days,raw))
                    }
                    else -> DecodeResult.Unknown(raw)
                }
            }
            0x40 -> {
                if(b.size!=19) return invalid()
                if(!checksumMatches())return invalidChecksum()
                DecodeResult.Valid(IdleTelemetry(word(2),word(4),u(6),u(7),u(8),word(12),word(14),word(16),raw))
            }
            0x80 -> {
                if(b.size!=13) return invalid()
                DecodeResult.Valid(ExtractionTelemetry(u(2),word(3),u(5),word(6),word(8),u(10),u(11),u(12),raw))
            }
            else -> DecodeResult.Unknown(raw)
        }
    }
}
data class BookooSample(val weightHundredthsGram: Int, val deviceFlowHundredths: Int,
    val weightSignRaw: Int, val flowSignRaw: Int, val raw: ByteFrame, val batteryPercent: Int? = null)
data class TimedCommand(val delayMs: Long, val frame: ByteFrame)
class EncodedCommand(val frame: ByteFrame) { override fun toString(): String = "EncodedCommand($frame)" }
object BookooCodec {
    fun decode(bytes: ByteArray): DecodeResult<BookooSample> {
        val raw=ByteFrame(bytes); val b=raw.toByteArray()
        fun invalid(reason:String)=DecodeResult.Invalid(reason,raw)
        if(b.isEmpty() || (b.size==1 && b[0].toInt()==3)) return invalid("Truncated BOOKOO frame")
        if(b.size<2 || b[0].toInt()!=3 || b[1].toInt()!=11) return DecodeResult.Unknown(raw)
        if(b.size!=20) return invalid("BOOKOO notification must be 20 bytes")
        fun u(i:Int)=b[i].toInt() and 255
        if(b.fold(0){a,v -> a xor (v.toInt() and 255)}!=0) return invalid("BOOKOO XOR mismatch")
        // Observed sign bytes are ASCII +/-. Legacy binary sign semantics are not assumed.
        if(u(6) !in listOf(43,45) || u(10) !in listOf(43,45)) return invalid("Unverified BOOKOO sign encoding")
        val weight=((u(7) shl 16) or (u(8) shl 8) or u(9)) * if(u(6)==45)-1 else 1
        val flow=((u(11) shl 8) or u(12)) * if(u(10)==45)-1 else 1
        // MINI and ULTRA document byte 14 as unsigned percent; reserved/invalid values
        // do not invalidate an otherwise valid weight/flow notification.
        val battery = u(13).takeIf { it in 0..100 }
        return DecodeResult.Valid(BookooSample(weight,flow,u(6),u(10),raw,battery))
    }
    fun initializationCommands(): List<TimedCommand> = listOf(
        TimedCommand(500L,frameHex("030A02000308")),
        TimedCommand(1000L,frameHex("030A0300141E")),
        TimedCommand(2000L,frameHex("030A08010000")))
    fun tare(): EncodedCommand = EncodedCommand(frameHex("030A01000008"))
}
internal fun frameHex(hex:String)=ByteFrame(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
