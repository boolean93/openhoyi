package io.openhoyi.mobile

import io.openhoyi.session.CoffeeAlarmCatalog
import io.openhoyi.session.CoffeeAlarmPolicy

/** Resource-aware display of legacy bit0..bit14 C1..C14,C16 and the unknown bit15.
 * Bit mapping comes from [CoffeeAlarmCatalog] and control permission from [CoffeeAlarmPolicy],
 * never from translated text.
 */
class MachineAlarms(private val resolve: (Int, Array<out Any>) -> String) {
    constructor(context: android.content.Context) : this({ id, args -> context.getString(id, *args) })
    private fun text(id: Int, vararg args: Any): String = resolve(id, args)

    data class Alarm(val code: String, val description: String)
    data class Banner(val message: String, val blocking: Boolean)

    private val resourcesByBit: IntArray = intArrayOf(
        R.string.alarm_c1,
        R.string.alarm_c2,
        R.string.alarm_c3,
        R.string.alarm_c4,
        R.string.alarm_c5,
        R.string.alarm_c6,
        R.string.alarm_c7,
        R.string.alarm_c8,
        R.string.alarm_c9,
        R.string.alarm_c10,
        R.string.alarm_c11,
        R.string.alarm_c12,
        R.string.alarm_c13,
        R.string.alarm_c14,
        R.string.alarm_c16,
        R.string.alarm_unknown_bit,
    )

    fun active(bits: Int): List<Alarm> = CoffeeAlarmCatalog.decode(bits).map { alarm ->
        val description = if (alarm.bit == CoffeeAlarmCatalog.UNKNOWN_HIGH_BIT) {
            text(R.string.alarm_unknown_bit, CoffeeAlarmCatalog.formatHex(bits))
        } else {
            text(resourcesByBit[alarm.bit])
        }
        Alarm(alarm.code, description)
    }

    /** C16 explicitly permits the last cup; all faults and the unknown bit require inspection. */
    fun startBlock(bits: Int): String? = startBlockMessage(bits)?.render { id, args ->
        resolve(id, args.map { requireNotNull(it) }.toTypedArray())
    }
    /** Captures the original first fault and raw HEX; rendering never re-evaluates permission. */
    fun startBlockMessage(bits: Int): ResourceMessage? {
        val bit = CoffeeAlarmPolicy.firstBlockingBit(bits) ?: return null
        val code = CoffeeAlarmCatalog.codeForBit(bit)
        val description = if (bit == CoffeeAlarmCatalog.UNKNOWN_HIGH_BIT) {
            ResourceMessage(R.string.alarm_unknown_bit, CoffeeAlarmCatalog.formatHex(bits))
        } else {
            ResourceMessage(resourcesByBit[bit])
        }
        return ResourceMessage(R.string.alarm_start_block, code, description)
    }

    fun banner(bits: Int?, receivedAt: Long?, now: Long): Banner? {
        if (bits == null || receivedAt == null || receivedAt > now || now - receivedAt > 1500) return null
        val alarms = active(bits)
        if (alarms.isEmpty()) return null
        val blocking = !CoffeeAlarmPolicy.permitsNewControl(bits)
        val heading = text(if (blocking) R.string.alarm_blocking_heading else R.string.alarm_advisory_heading)
        return Banner(text(R.string.alarm_banner, heading, rows(alarms)), blocking)
    }

    /** Collapse only a fresh, explicit all-clear during a cup; this never grants control. */
    fun showExtractionStatus(active: Boolean, bits: Int?, receivedAt: Long?, now: Long): Boolean =
        !(active && bits == 0 && receivedAt != null && receivedAt <= now && now - receivedAt <= 1500)

    fun describe(bits: Int?, receivedAt: Long?, now: Long): String {
        if (bits == null) return text(R.string.home_alarm_initial)
        val fresh = receivedAt != null && receivedAt <= now && now - receivedAt <= 1500
        val alarms = active(bits)
        if (!fresh) return if (alarms.isEmpty()) text(R.string.alarm_expired)
            else text(R.string.alarm_expired_values, rows(alarms))
        return if (alarms.isEmpty()) text(R.string.alarm_clear)
            else text(R.string.alarm_current_values, alarms.size.toString(), rows(alarms))
    }

    private fun rows(alarms: List<Alarm>): String =
        alarms.joinToString("\n") { text(R.string.alarm_row, it.code, it.description) }
}
