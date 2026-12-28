package io.openhoyi.protocol

/** How scale zeroing is performed: hardware BLE write or App-side software baseline offset. */
enum class ScaleTareMode { HARDWARE, SOFTWARE }

/** Capabilities distinguish verified and documented support, not a brand-name promise. Device timers and battery
 * stay unavailable until a captured format and transport path actually support them. */
data class ScaleCapabilities(
    val weight:Boolean = true,
    val tare:Boolean = false,
    val deviceFlow:Boolean = false,
    val battery:Boolean = false,
    val deviceTimer:Boolean = false,
    val validatedWeightControl:Boolean = false,
    /** Automatic tare policy for writable tare-capable scales; read-only and non-tare adapters remain false. */
    val automaticTare:Boolean = false,
    /** Explicit protocol-supported target weight; not hardware validation or automatic tare. */
    val protocolSupportedWeightControl:Boolean = false,
    /** App-side software tare offset (zeroing in App without any BLE write) for live read-only scales. */
    val softwareTare:Boolean = false,
    /** Whether the wire protocol confirms gram unit (false when unit is not reported on the wire). */
    val unitVerified:Boolean = true,
) {
    val supportsAnyTare:Boolean get() = tare || softwareTare
    val supportsAutomaticTare:Boolean get() = automaticTare || softwareTare
    val tareMode:ScaleTareMode? get() = when {
        tare -> ScaleTareMode.HARDWARE
        softwareTare -> ScaleTareMode.SOFTWARE
        else -> null
    }
    val supportsTargetWeight:Boolean get() = weight &&
        (validatedWeightControl || protocolSupportedWeightControl || softwareTare)
}
enum class ScaleEvidence { VERIFIED_TRANSPORT, OFFLINE_CANDIDATE, LIVE_READ_ONLY, DOCUMENTED_TRANSPORT }

data class ScaleObservation(
    val hundredthsGram:Int,
    val receivedAtMs:Long,
    val capabilities:ScaleCapabilities,
    val evidence:ScaleEvidence,
    val deviceFlowHundredths:Int? = null,
    val batteryPercent:Int? = null,
    val raw:ByteFrame,
    /** Secondary sensor value, not a derived beverage/input-weight interpretation. */
    val secondaryHundredthsGram:Int? = null,
) {
    val eligibleForControl:Boolean get() = evidence==ScaleEvidence.VERIFIED_TRANSPORT &&
        capabilities.weight && capabilities.validatedWeightControl
    /** Target-weight control may use verified, explicitly supported documented protocols,
     * or live read-only scales with App-side software tare — never offline candidates. */
    val eligibleForTargetWeight:Boolean get() = eligibleForControl ||
        (evidence==ScaleEvidence.DOCUMENTED_TRANSPORT && capabilities.weight &&
            capabilities.tare && capabilities.protocolSupportedWeightControl) ||
        (evidence==ScaleEvidence.LIVE_READ_ONLY && capabilities.weight &&
            !capabilities.tare && capabilities.softwareTare)
}

object ScaleObservationDecoder {
    val bookooCapabilities=ScaleCapabilities(tare=true,deviceFlow=true,battery=true,validatedWeightControl=true,automaticTare=true)
    fun bookoo(bytes:ByteArray,receivedAtMs:Long):DecodeResult<ScaleObservation> =
        when(val decoded=BookooCodec.decode(bytes)) {
            is DecodeResult.Valid -> DecodeResult.Valid(ScaleObservation(decoded.value.weightHundredthsGram,
                receivedAtMs,bookooCapabilities,ScaleEvidence.VERIFIED_TRANSPORT,
                deviceFlowHundredths=decoded.value.deviceFlowHundredths, batteryPercent=decoded.value.batteryPercent,raw=decoded.value.raw))
            is DecodeResult.Invalid -> decoded
            is DecodeResult.Unknown -> decoded
        }
    /** Offline evidence only; deliberately cannot produce extraction-eligible observations. */
    fun offline(family:LegacyScaleFamily,bytes:ByteArray,receivedAtMs:Long):DecodeResult<ScaleObservation> {
        val felicitaNotificationShape=bytes.size>4 || (bytes.size>=3 &&
            (bytes[0].toInt() and 255)==1 && (bytes[1].toInt() and 255)==2)
        if(family==LegacyScaleFamily.FELICITA && felicitaNotificationShape) {
            return when(val decoded=FelicitaNotificationCodec.decode(bytes)) {
                is DecodeResult.Valid -> if(decoded.value.unit==FelicitaNotification.Unit.GRAM)
                    DecodeResult.Valid(ScaleObservation(decoded.value.signedHundredths,receivedAtMs,
                        ScaleCapabilities(),ScaleEvidence.OFFLINE_CANDIDATE,raw=decoded.value.raw))
                    else DecodeResult.Unknown(decoded.value.raw)
                is DecodeResult.Invalid -> decoded
                is DecodeResult.Unknown -> decoded
            }
        }
        return when(val decoded=LegacyScaleCandidateCodec.decode(family,bytes)) {
            is DecodeResult.Valid -> {
                val hundredths=decoded.value.weightGrams*100.0
                if(!hundredths.isFinite() || hundredths<Int.MIN_VALUE || hundredths>Int.MAX_VALUE)
                    DecodeResult.Invalid("Candidate weight out of range",decoded.value.raw)
                else DecodeResult.Valid(ScaleObservation(kotlin.math.round(hundredths).toInt(),receivedAtMs,
                    ScaleCapabilities(),ScaleEvidence.OFFLINE_CANDIDATE,raw=decoded.value.raw))
            }
            is DecodeResult.Invalid -> decoded
            is DecodeResult.Unknown -> decoded
        }
    }
}
