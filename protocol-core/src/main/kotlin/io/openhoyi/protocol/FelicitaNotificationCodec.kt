package io.openhoyi.protocol

import kotlin.math.abs

/** Known published 18-byte notification shape only; not a firmware/transport guarantee.
 * Source: Beanconqueror b975d393, felicita/felicita-readme.md & de1app bluetooth.tcl. No device writes. */
data class FelicitaNotification(
    val signedHundredths:Int,
    val unit:Unit,
    val raw:ByteFrame,
    val rawBatteryByte:Int = 0,
    val batteryPercent:Int? = null,
) {
    enum class Unit { GRAM, OUNCE }
}

/** Connection-local anti-flicker stabilizer for Felicita's raw battery byte (129..158).
 * Quantizes to 10% buckets (matching de1app) and requires >= 2 raw LSB delta from the last accepted
 * bucket anchor to change bucket, suppressing 157<->158 and adjacent boundary chatter.
 * Out-of-range bytes immediately clear battery to null without affecting weight decoding. */
class FelicitaBatteryStabilizer {
    private var anchorRaw:Int? = null
    private var displayedPercent:Int? = null

    fun update(rawByte:Int):Int? {
        val quantized=FelicitaNotificationCodec.estimateBatteryPercent(rawByte)
        if(quantized==null) {
            reset()
            return null
        }
        val current=displayedPercent
        val anchor=anchorRaw
        if(current==null || anchor==null) {
            anchorRaw=rawByte
            displayedPercent=quantized
            return quantized
        }
        if(quantized!=current && abs(rawByte-anchor)>=2) {
            anchorRaw=rawByte
            displayedPercent=quantized
        }
        return displayedPercent
    }

    fun reset() {
        anchorRaw=null
        displayedPercent=null
    }
}

object FelicitaNotificationCodec {
    const val MIN_BATTERY_BYTE = 129
    const val MAX_BATTERY_BYTE = 158

    /** Community empirical mapping (Beanconqueror / de1app): raw 129..158 -> 0..100%, quantized in 10% steps.
     * Out-of-range values return null and must never invalidate a weight reading. */
    fun estimateBatteryPercent(rawByte:Int):Int? {
        if(rawByte !in MIN_BATTERY_BYTE..MAX_BATTERY_BYTE)return null
        val span=MAX_BATTERY_BYTE-MIN_BATTERY_BYTE
        val linearPercent=((rawByte-MIN_BATTERY_BYTE)*100+span/2)/span
        return ((linearPercent+5)/10)*10
    }

    fun decode(bytes:ByteArray):DecodeResult<FelicitaNotification> {
        val raw=ByteFrame(bytes)
        fun u(index:Int)=bytes[index].toInt() and 255
        if(bytes.size<2 || u(0)!=1 || u(1)!=2)return DecodeResult.Unknown(raw)
        if(bytes.size!=18)return DecodeResult.Invalid("Felicita notification must contain 18 bytes",raw)
        if(u(16)!=13 || u(17)!=10)return DecodeResult.Invalid("Invalid Felicita notification terminator",raw)
        val sign=when(u(2)) {
            '+'.code->1
            '-'.code->-1
            else->return DecodeResult.Invalid("Invalid Felicita weight sign",raw)
        }
        var magnitude=0
        for(index in 3..8) {
            val digit=u(index)-'0'.code
            if(digit !in 0..9)return DecodeResult.Invalid("Invalid Felicita ASCII weight digit",raw)
            magnitude=magnitude*10+digit
        }
        val unit=when {
            u(9)==' '.code && u(10)=='g'.code->FelicitaNotification.Unit.GRAM
            u(9)=='o'.code && u(10)=='z'.code->FelicitaNotification.Unit.OUNCE
            else->return DecodeResult.Unknown(raw)
        }
        val rawBattery=u(15)
        return DecodeResult.Valid(FelicitaNotification(sign*magnitude,unit,raw,rawBattery,
            estimateBatteryPercent(rawBattery)))
    }
}
