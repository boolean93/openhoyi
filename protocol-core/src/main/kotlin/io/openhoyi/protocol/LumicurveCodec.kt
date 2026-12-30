package io.openhoyi.protocol

import java.util.Locale

/** Parsed MAVO Lumicurve (CK850 family) manufacturer advertisement. Mode 0 is basic weighing mode. */
data class LumicurveAdvertisement(
    val batteryPercent:Int,
    val macAddress:String,
    val mode:Int,
) {
    val isBasicMode:Boolean get()=mode==LumicurveCodec.BASIC_MODE
}

/** Pure decoding result of an FFF3 notification before session evidence and unit policy are attached. */
sealed interface LumicurveFrame {
    data class Weight(val hundredthsGram:Int,val seconds:Int):LumicurveFrame
    data class NonBasicMode(val mode:Int):LumicurveFrame
    data object OverloadOrUnstable:LumicurveFrame
    data object NonGramUnit:LumicurveFrame
    data class IgnoredCommand(val command:Int):LumicurveFrame
    data class Malformed(val reason:String):LumicurveFrame
}

/**
 * MAVO Lumicurve CK850 third-party BLE v1.0 primitives (basic weighing mode only).
 *
 * Sources:
 * - decentespresso/de1app PR #384 (merged after 150 hardware tests on CK850 053.24):
 *   20-byte manufacturer AD payload (AD type 0xFF, AD length byte 21) laid out as
 *   [battery, MAC0..MAC5, mode, reserved(12)] with no fixed company ID;
 *   180A/2A24 model + 180A/2A26 firmware identity before FFF0/FFF3 subscription;
 *   FFF1 write-with-response tare 6C020300; 16-byte FFF3 frames `01 0E status(2, LE) sec(2, LE) weightInt32LE(4) reserved(6)`;
 *   non-basic mode `status & 7 != 0` releases the link, `status & 0x40` invalidates the reading,
 *   weight is signed tenths of a gram and 10.6 g encodes as 106.
 * - Zer0-bit/esp-arduino-ble-scales PR #33 (physical CK850 bridge logs):
 *   set-grams 64020100, accepted packet lengths 14/16/18 with byte 1 equal to length-2,
 *   and byte 2 bit 0x80 ounce-unit indication.
 */
object LumicurveCodec {
    const val BASIC_MODE=0
    const val AD_TYPE_MANUFACTURER=0xFF
    const val AD_LENGTH_MANUFACTURER=21
    const val MANUFACTURER_PAYLOAD_SIZE=20

    val minimumFirmware:Map<String,String> = mapOf(
        "CK850" to "053.24",
        "CK850_EN" to "011.09",
        "CK850_JP" to "012.10",
    )
    private val firmwarePattern=Regex("^0[0-9]{2}\\.[0-9]{2}$")
    private val lcNamePattern=Regex("^LC-[0-9A-F]{4}$",RegexOption.IGNORE_CASE)
    private val macPattern=Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$",RegexOption.IGNORE_CASE)

    val tareCommand:EncodedCommand get()=EncodedCommand(ByteFrame(tareBytes()))
    val setGramsCommand:EncodedCommand get()=EncodedCommand(ByteFrame(setGramsBytes()))

    fun tareBytes():ByteArray=byteArrayOf(0x6C,0x02,0x03,0x00)
    fun setGramsBytes():ByteArray=byteArrayOf(0x64,0x02,0x01,0x00)

    /** Discovery hint only; connection still requires matching MAC in manufacturer data and Basic mode. */
    fun isCandidateName(name:String?):Boolean {
        val clean=name?.trim().orEmpty()
        if(clean.isEmpty())return false
        return lcNamePattern.matches(clean) || clean.contains("LUMICURVE",ignoreCase=true) ||
            clean.equals("CK850",ignoreCase=true)
    }

    /**
     * LC-XXXX must carry the last 4 hex digits of the Bluetooth MAC. Non-LC names must explicitly
     * identify Lumicurve or CK850 so generic MAVO appliances are never claimed.
     */
    fun nameMatchesPeripheral(name:String?,address:String):Boolean {
        val mac=normalizeMac(address) ?: return false
        val clean=name?.trim().orEmpty()
        if(clean.startsWith("LC-",ignoreCase=true)) {
            if(!lcNamePattern.matches(clean))return false
            return clean.takeLast(4).equals(mac.replace(":","").takeLast(4),ignoreCase=true)
        }
        return clean.contains("LUMICURVE",ignoreCase=true) || clean.equals("CK850",ignoreCase=true)
    }

    private fun normalizeMac(address:String):String? {
        val clean=address.trim()
        return if(macPattern.matches(clean))clean.uppercase(Locale.ROOT) else null
    }

    /** Extract the unique 20-byte 0xFF manufacturer payload from raw BLE advertising data. */
    fun extractManufacturerPayload(scanRecordBytes:ByteArray?):ByteArray? {
        val bytes=scanRecordBytes ?: return null
        var pos=0
        var found:ByteArray?=null
        while(pos<bytes.size) {
            val length=bytes[pos].toInt() and 0xFF
            if(length==0)break
            if(pos+length>=bytes.size)return null
            val type=bytes[pos+1].toInt() and 0xFF
            if(type==AD_TYPE_MANUFACTURER) {
                if(length!=AD_LENGTH_MANUFACTURER || found!=null)return null
                found=bytes.copyOfRange(pos+2,pos+length+1)
            }
            pos+=length+1
        }
        return found
    }

    /** Validate one 20-byte manufacturer payload against this Android Bluetooth MAC. */
    fun parseManufacturerPayload(payload:ByteArray,address:String):LumicurveAdvertisement? {
        val mac=normalizeMac(address) ?: return null
        if(payload.size!=MANUFACTURER_PAYLOAD_SIZE)return null
        val battery=payload[0].toInt() and 0xFF
        if(battery !in 0..100)return null
        val advertisedMac=(1..6).joinToString(":") { "%02X".format(Locale.ROOT,payload[it].toInt() and 0xFF) }
        if(!advertisedMac.equals(mac,ignoreCase=true))return null
        val mode=(payload[7].toInt() and 0xFF) and 0x07
        return LumicurveAdvertisement(battery,mac,mode)
    }

    /**
     * Android ScanRecord.getManufacturerSpecificData() keys the SparseArray by the first two payload
     * bytes (battery | MAC0<<8) rather than a fixed company ID. Rebuild [battery, MAC0] from key + 18-byte
     * value when raw scan bytes are unavailable (e.g. cached manufacturer map from a bridge).
     */
    fun parseAdvertisement(
        name:String?,
        address:String,
        scanRecordBytes:ByteArray?,
        manufacturerEntries:List<Pair<Int,ByteArray>> = emptyList(),
    ):LumicurveAdvertisement? {
        if(!nameMatchesPeripheral(name,address))return null
        extractManufacturerPayload(scanRecordBytes)?.let { payload ->
            parseManufacturerPayload(payload,address)?.let { return it }
        }
        for((companyId,value) in manufacturerEntries) {
            val rebuilt=when(value.size) {
                MANUFACTURER_PAYLOAD_SIZE-2 -> byteArrayOf(
                    (companyId and 0xFF).toByte(),
                    ((companyId ushr 8) and 0xFF).toByte(),
                )+value
                MANUFACTURER_PAYLOAD_SIZE -> value
                else -> null
            }
            if(rebuilt!=null) parseManufacturerPayload(rebuilt,address)?.let { return it }
        }
        return null
    }

    fun decodeIdentityText(bytes:ByteArray?):String? {
        if(bytes==null)return null
        return String(bytes,Charsets.US_ASCII).trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }
    }

    /** Fixed-width decimal revision compare (never octal); CK850 306.23 is the documented engineering sample. */
    fun isSupportedIdentity(model:String?,revision:String?):Boolean {
        val m=model?.trim().orEmpty()
        val r=revision?.trim().orEmpty()
        if(m=="CK850" && r=="306.23")return true
        val minimum=minimumFirmware[m] ?: return false
        if(!firmwarePattern.matches(r))return false
        return r.compareTo(minimum)>=0
    }

    fun decodeFrame(bytes:ByteArray):LumicurveFrame {
        if(bytes.size !in setOf(14,16,18))return LumicurveFrame.Malformed("unsupported length ${bytes.size}")
        if((bytes[1].toInt() and 0xFF)!=bytes.size-2)return LumicurveFrame.Malformed("length field mismatch")
        val command=bytes[0].toInt() and 0xFF
        if(command!=0x01)return LumicurveFrame.IgnoredCommand(command)
        fun u(i:Int)=bytes[i].toInt() and 0xFF
        val statusLow=u(2)
        val mode=statusLow and 0x07
        if(mode!=BASIC_MODE)return LumicurveFrame.NonBasicMode(mode)
        if(statusLow and 0x40!=0)return LumicurveFrame.OverloadOrUnstable
        if(statusLow and 0x80!=0)return LumicurveFrame.NonGramUnit
        val tenths=(u(6) or (u(7) shl 8) or (u(8) shl 16) or (u(9) shl 24))
        val hundredthsLong=tenths.toLong()*10L
        if(hundredthsLong !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
            return LumicurveFrame.Malformed("weight overflow")
        val hundredths=hundredthsLong.toInt()
        if(hundredths !in -50_000..600_000)return LumicurveFrame.Malformed("weight outside supported range")
        val seconds=u(4) or (u(5) shl 8)
        return LumicurveFrame.Weight(hundredths,seconds)
    }
}
