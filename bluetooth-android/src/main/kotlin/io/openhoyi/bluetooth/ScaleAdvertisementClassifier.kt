package io.openhoyi.bluetooth

import io.openhoyi.session.*
import java.util.Locale

/** Advertisement names and metadata are discovery hints, never proof of protocol or firmware compatibility. */
object ScaleAdvertisementClassifier {
    internal const val TIMEMORE_SERVICE_UUID = "0000fff0-0000-1000-8000-00805f9b34fb"
    internal const val TIMEMORE_MANUFACTURER_ID = 0xFFFF

    /** Preserve supported live advertisements; cached Android names are discovery fallbacks. */
    fun discoveryName(
        deviceName:String?,
        localName:String?,
        serviceUuids:Collection<String> = emptyList(),
        timemoreManufacturerData:ByteArray? = null,
    ):String {
        fun supported(name:String?)=name!=null && (name.contains("HOYI",true) || protocolId(name)!=null)
        val liveLocal=localName?.takeIf { it.isNotBlank() }
        if(liveLocal!=null && !liveLocal.contains("HOYI",true) &&
            timemoreManufacturerProtocolId(serviceUuids,timemoreManufacturerData)!=null)return liveLocal
        return when {
            supported(localName)->localName!!
            supported(deviceName)->deviceName!!
            liveLocal!=null->liveLocal
            else->deviceName.orEmpty()
        }
    }

    fun protocolId(
        name:String,
        serviceUuids:Collection<String> = emptyList(),
        timemoreManufacturerData:ByteArray? = null,
    ):String? {
        val normalized=name.lowercase(Locale.ROOT).replace(Regex("[-_\\s]+")," ").trim()
        if(normalized.isEmpty() || name.contains("HOYI",ignoreCase=true))return null
        return when {
            name.contains("BOOKOO",ignoreCase=true)->BookooScaleProtocolAdapter.id
            name.contains("ULTRA",ignoreCase=true)->BookooUltraLegacyScaleProtocolAdapter.id
            name.contains("FELICITA",ignoreCase=true)->FelicitaScaleProtocolAdapter.id
            listOf("PEARL","LUNAR","PYXIS","CINCO","ACAIAS-P").any {name.contains(it,ignoreCase=true)}->AcaiaPearlScaleProtocolAdapter.id
            listOf("PROCHBT","ACAIA").any {name.contains(it,ignoreCase=true)}->AcaiaLegacyScaleProtocolAdapter.id
            name.contains("Mb Ti",ignoreCase=true)->DiFluidTiScaleProtocolAdapter.id
            name.contains("Microbalance",ignoreCase=true) || name.contains("difluid",ignoreCase=true)->DiFluidScaleProtocolAdapter.id
            else -> timemoreManufacturerProtocolId(serviceUuids,timemoreManufacturerData) ?: when {
                // Names are hints only; exact endpoints and gram readback remain mandatory.
                Regex("(?:timemore )?(?:dot|tes017)(?: [a-z0-9]+)?").matches(normalized)->TimemoreDotScaleProtocolAdapter.id
                Regex("(?:timemore )?(?:basic ?3 link|tes016)(?: [a-z0-9]+)?").matches(normalized)->TimemoreBasicLinkScaleProtocolAdapter.id
                Regex("(?:timemore )?(?:black ?mirror )?(?:espro|tes015)(?: [a-z0-9]+)?").matches(normalized)->TimemoreEspScaleProtocolAdapter.id
                Regex("(?:timemore (?:black ?mirror |bm )?|black ?mirror |bm )esp(?: [a-z0-9]+)?").matches(normalized)->TimemoreEspScaleProtocolAdapter.id
                normalized=="timemore scale"->TimemoreLegacyReadOnlyScaleProtocolAdapter.id
                else->null
            }
        }
    }

    /** Bounded, MAC-free diagnostic summary for Timemore-like scan packets; null for unrelated devices. */
    fun timemoreScanDiagnostic(
        deviceName:String?,
        localName:String?,
        serviceUuids:Collection<String>,
        timemoreManufacturerData:ByteArray?,
        matchedProtocolId:String?,
    ):String? {
        val hasFff0=serviceUuids.any { it.equals(TIMEMORE_SERVICE_UUID,ignoreCase=true) }
        val timemoreHint=hasFff0 || matchedProtocolId?.startsWith("timemore-")==true ||
            listOfNotNull(deviceName,localName).any { n ->
                n.contains("timemore",true) || n.contains("tes015",true) || n.contains("tes016",true) ||
                    n.contains("tes017",true) || n.contains("espro",true) || n.contains("black mirror",true) ||
                    n.contains("bm-esp",true) || n.contains("bm esp",true)
            }
        if(!timemoreHint)return null
        val mfgHex=timemoreManufacturerData?.take(16)?.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
            ?.ifEmpty { "empty" } ?: "none"
        fun clean(raw:String?):String = raw?.replace(Regex("[\\r\\n\\t]+")," ")?.trim()?.take(32)?.ifEmpty { "<blank>" } ?: "<null>"
        return "proto=${matchedProtocolId ?: "none"} fff0=$hasFff0 mfg=$mfgHex local=${clean(localName)} cached=${clean(deviceName)}"
    }

    /** TIMEMORE 2025 single scales advertise FFF0 plus 0xFFFF manufacturer data [broadcastType(1|2), modelCode(1=DOT,2=BASIC3,3=ESPRO)]. */
    private fun timemoreManufacturerProtocolId(serviceUuids:Collection<String>,data:ByteArray?):String? {
        if(data==null || data.size<2)return null
        if(serviceUuids.none { it.equals(TIMEMORE_SERVICE_UUID,ignoreCase=true) })return null
        val broadcastType=data[0].toInt() and 0xFF
        if(broadcastType!=1 && broadcastType!=2)return null
        return when(data[1].toInt() and 0xFF) {
            1 -> TimemoreDotScaleProtocolAdapter.id
            2 -> TimemoreBasicLinkScaleProtocolAdapter.id
            3 -> TimemoreEspScaleProtocolAdapter.id
            else -> null
        }
    }
}
