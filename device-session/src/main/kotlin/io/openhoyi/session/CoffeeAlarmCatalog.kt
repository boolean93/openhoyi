package io.openhoyi.session

/**
 * Single source of truth for HOYI 16-bit machine alarm metadata (0x40 idle frame b[12:13]).
 *
 * Wire policy:
 * - Bits 0..13 map to C1..C14 (all blocking).
 * - Bit 14 (0x4000 / 16384) maps to C16 (skips C15 by legacy convention) and is the ONLY
 *   non-blocking advisory/warning bit.
 * - Bit 15 (0x8000 / 32768) is an unknown high bit and is conservatively treated as blocking.
 */
enum class CoffeeAlarmSeverity(val wire: String) {
    BLOCKING("blocking"),
    WARNING("warning"),
}

data class CoffeeAlarmDescriptor(
    val bit: Int,
    val code: String,
    val key: String,
    val blocking: Boolean,
    val severity: CoffeeAlarmSeverity,
    val messageEn: String,
    val messageZh: String,
) {
    val mask: Int get() = 1 shl bit
}

data class CoffeeAlarm(
    val bit: Int,
    val mask: Int,
    val code: String,
    val key: String,
    val blocking: Boolean,
    val severity: CoffeeAlarmSeverity,
    val message: String,
    val localizedMessage: String,
)

object CoffeeAlarmCatalog {
    const val ADVISORY_BIT: Int = 14
    const val ADVISORY_MASK: Int = 1 shl ADVISORY_BIT
    const val UNKNOWN_HIGH_BIT: Int = 15
    const val UNKNOWN_HIGH_MASK: Int = 1 shl UNKNOWN_HIGH_BIT
    const val WIRE_MASK: Int = 0xFFFF
    const val BLOCKING_MASK: Int = WIRE_MASK and ADVISORY_MASK.inv() // 0xBFFF

    val entries: List<CoffeeAlarmDescriptor> = listOf(
        CoffeeAlarmDescriptor(
            bit = 0,
            code = "C1",
            key = "steam_boiler_low_water",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Steam boiler low on water",
            messageZh = "蒸汽锅炉缺水",
        ),
        CoffeeAlarmDescriptor(
            bit = 1,
            code = "C2",
            key = "steam_boiler_fill_timeout",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Steam boiler low on water (fill valve timeout)",
            messageZh = "蒸汽锅炉缺水（补水阀超时）",
        ),
        CoffeeAlarmDescriptor(
            bit = 2,
            code = "C3",
            key = "steam_temperature_abnormal",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Abnormal steam temperature",
            messageZh = "蒸汽温度异常",
        ),
        CoffeeAlarmDescriptor(
            bit = 3,
            code = "C4",
            key = "steam_hot_water_selector_abnormal",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Abnormal steam/hot water selector position",
            messageZh = "蒸汽/热水档位异常",
        ),
        CoffeeAlarmDescriptor(
            bit = 4,
            code = "C5",
            key = "brew_temperature_abnormal",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Abnormal brew temperature",
            messageZh = "冲泡温度异常",
        ),
        CoffeeAlarmDescriptor(
            bit = 5,
            code = "C6",
            key = "brew_selector_abnormal",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Abnormal brew selector position; reset the lever and restart the machine",
            messageZh = "冲泡档位异常；复原拨杆并重启机器",
        ),
        CoffeeAlarmDescriptor(
            bit = 6,
            code = "C7",
            key = "brew_pressure_abnormal",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Abnormal brew boiler pressure",
            messageZh = "冲泡锅炉压力异常",
        ),
        CoffeeAlarmDescriptor(
            bit = 7,
            code = "C8",
            key = "flow_meter_fault",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Flow meter fault",
            messageZh = "流量计异常",
        ),
        CoffeeAlarmDescriptor(
            bit = 8,
            code = "C9",
            key = "water_pump_timeout",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Water pump runtime exceeded",
            messageZh = "水泵工作超时",
        ),
        CoffeeAlarmDescriptor(
            bit = 9,
            code = "C10",
            key = "inlet_pressure_low",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Inlet pressure too low or no water",
            messageZh = "进水压力过低或缺水",
        ),
        CoffeeAlarmDescriptor(
            bit = 10,
            code = "C11",
            key = "water_tank_empty",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Water tank empty",
            messageZh = "水箱缺水",
        ),
        CoffeeAlarmDescriptor(
            bit = 11,
            code = "C12",
            key = "coffee_puck_pressure_abnormal",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Abnormal coffee puck pressure",
            messageZh = "粉饼压力异常",
        ),
        CoffeeAlarmDescriptor(
            bit = 12,
            code = "C13",
            key = "steam_pressure_abnormal",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Abnormal steam pressure",
            messageZh = "蒸汽压力异常",
        ),
        CoffeeAlarmDescriptor(
            bit = 13,
            code = "C14",
            key = "steam_hot_water_lever_triggered",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Steam/hot water lever accidentally triggered; return to OFF",
            messageZh = "蒸汽/热水拨杆误触发；推回 OFF 档",
        ),
        CoffeeAlarmDescriptor(
            bit = 14,
            code = "C16",
            key = "water_tank_level_warning",
            blocking = false,
            severity = CoffeeAlarmSeverity.WARNING,
            messageEn = "Water tank level warning (remaining water use allowed)",
            messageZh = "水箱液位预警（尾水允许中）",
        ),
        CoffeeAlarmDescriptor(
            bit = 15,
            code = "bit15",
            key = "unknown_alarm_bit_15",
            blocking = true,
            severity = CoffeeAlarmSeverity.BLOCKING,
            messageEn = "Unknown alarm bit 15",
            messageZh = "未知告警位 15",
        ),
    )

    fun descriptorForBit(bit: Int): CoffeeAlarmDescriptor? =
        entries.getOrNull(bit)

    fun codeForBit(bit: Int): String =
        descriptorForBit(bit)?.code ?: "bit$bit"

    fun formatHex(bits: Int): String = "0x%04X".format(bits and WIRE_MASK)

    /**
     * Decodes set bits in [bits] (masked to 16-bit wire range) in ascending bit order (0..15).
     * [rawBitsForUnknownBit] supplies the full 16-bit wire word formatted into the bit15 description.
     */
    fun decode(bits: Int, rawBitsForUnknownBit: Int = bits): List<CoffeeAlarm> {
        val masked = bits and WIRE_MASK
        if (masked == 0) return emptyList()
        val rawHex = formatHex(rawBitsForUnknownBit)
        return buildList {
            for (desc in entries) {
                if (masked and desc.mask != 0) {
                    val en = if (desc.bit == UNKNOWN_HIGH_BIT) {
                        "Unknown alarm bit 15 (raw $rawHex)"
                    } else {
                        desc.messageEn
                    }
                    val zh = if (desc.bit == UNKNOWN_HIGH_BIT) {
                        "未知告警位 15（原始 $rawHex）"
                    } else {
                        desc.messageZh
                    }
                    add(
                        CoffeeAlarm(
                            bit = desc.bit,
                            mask = desc.mask,
                            code = desc.code,
                            key = desc.key,
                            blocking = desc.blocking,
                            severity = desc.severity,
                            message = en,
                            localizedMessage = zh,
                        ),
                    )
                }
            }
        }
    }
}
