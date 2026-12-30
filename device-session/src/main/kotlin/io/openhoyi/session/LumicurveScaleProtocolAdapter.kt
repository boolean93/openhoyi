package io.openhoyi.session

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.DecodeResult
import io.openhoyi.protocol.LumicurveCodec
import io.openhoyi.protocol.LumicurveFrame
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.TimedCommand

/**
 * MAVO Lumicurve (CK850 / CK850_EN / CK850_JP) third-party BLE v1.0 adapter, basic weighing mode only.
 *
 * Evidence boundary: documented community protocol with merged physical-hardware driver
 * (decentespresso/de1app PR #384 on CK850 053.24 and esp-arduino-ble-scales PR #33), not OpenHOYI hardware
 * validation. Therefore transportVerified=false, documentedTransport=true, validatedWeightControl=false.
 */
object LumicurveScaleProtocolAdapter:ScaleProtocolAdapter {
    override val id="lumicurve"
    private const val FFF0="0000fff0-0000-1000-8000-00805f9b34fb"
    private const val DIS="0000180a-0000-1000-8000-00805f9b34fb"
    private const val BAS="0000180f-0000-1000-8000-00805f9b34fb"
    private const val BATTERY_UUID="00002a19-0000-1000-8000-00805f9b34fb"

    val modelEndpoint=Endpoint(DIS,"00002a24-0000-1000-8000-00805f9b34fb")
    val firmwareEndpoint=Endpoint(DIS,"00002a26-0000-1000-8000-00805f9b34fb")
    val batteryEndpoint=Endpoint(BAS,BATTERY_UUID)

    override val writeEndpoint=Endpoint(FFF0,"0000fff1-0000-1000-8000-00805f9b34fb")
    override val notifyEndpoint=Endpoint(FFF0,"0000fff3-0000-1000-8000-00805f9b34fb")
    override val capabilities=ScaleCapabilities(
        tare=true,
        deviceFlow=false,
        battery=true,
        deviceTimer=false,
        validatedWeightControl=false,
        automaticTare=true,
        protocolSupportedWeightControl=true,
        softwareTare=false,
        unitVerified=true,
    )
    override val transportVerified=false
    override val documentedTransport=true

    /** Only set grams once after notifications are enabled; no keepalive or timer writes are sent. */
    override val initializationCommands=listOf(TimedCommand(150L,LumicurveCodec.setGramsCommand.frame))
    override val tareCommand=LumicurveCodec.tareCommand
    override val requiresWriteWithoutResponse=false
    override val preferWriteWithoutResponse=false

    override val preSubscribeReadEndpoints=listOf(modelEndpoint,firmwareEndpoint)
    override val batteryReadEndpoint=batteryEndpoint

    override fun verifyIdentity(
        values:Map<Endpoint,ByteArray>,
        characteristics:List<CharacteristicInfo>,
    ):String? {
        if(preSubscribeReadEndpoints.any { endpoint -> characteristics.count { it.endpoint==endpoint }!=1 })
            return "lumicurve identity characteristic missing"
        val model=LumicurveCodec.decodeIdentityText(values[modelEndpoint])
        val revision=LumicurveCodec.decodeIdentityText(values[firmwareEndpoint])
        if(model==null || revision==null)return "lumicurve incomplete identity read"
        if(!LumicurveCodec.isSupportedIdentity(model,revision)) {
            val safeModel=model.filter { it.isLetterOrDigit() || it=='_' }.take(12)
            val safeRevision=revision.filter { it.isDigit() || it=='.' }.take(10)
            return "lumicurve unsupported model/fw: $safeModel $safeRevision"
        }
        return null
    }

    override fun decode(bytes:ByteArray,receivedAtMs:Long):DecodeResult<ScaleObservation> =
        toResult(LumicurveCodec.decodeFrame(bytes),bytes,receivedAtMs) {}

    override fun newDecoder(onEvent:(ScaleProtocolEvent)->Unit):(ByteArray,Long)->DecodeResult<ScaleObservation> =
        {bytes,receivedAtMs->toResult(LumicurveCodec.decodeFrame(bytes),bytes,receivedAtMs,onEvent)}

    private fun toResult(
        frame:LumicurveFrame,
        bytes:ByteArray,
        receivedAtMs:Long,
        onEvent:(ScaleProtocolEvent)->Unit,
    ):DecodeResult<ScaleObservation> {
        val raw=ByteFrame(bytes)
        return when(frame) {
            is LumicurveFrame.Weight -> DecodeResult.Valid(ScaleObservation(
                hundredthsGram=frame.hundredthsGram,
                receivedAtMs=receivedAtMs,
                capabilities=capabilities,
                evidence=observationEvidence,
                deviceFlowHundredths=null,
                batteryPercent=null,
                raw=raw,
            ))
            is LumicurveFrame.NonBasicMode -> {
                onEvent(ScaleProtocolEvent.SessionRejected("lumicurve non-basic mode reported on FFF3 (mode=${frame.mode})"))
                DecodeResult.Invalid("lumicurve non-basic mode",raw)
            }
            LumicurveFrame.OverloadOrUnstable -> {
                onEvent(ScaleProtocolEvent.ReadingInvalidated)
                DecodeResult.Invalid("lumicurve overload or unstable reading",raw)
            }
            LumicurveFrame.NonGramUnit -> {
                onEvent(ScaleProtocolEvent.NonGramUnit("oz"))
                DecodeResult.Unknown(raw)
            }
            is LumicurveFrame.IgnoredCommand -> DecodeResult.Unknown(raw)
            is LumicurveFrame.Malformed -> DecodeResult.Invalid(frame.reason,raw)
        }
    }

    /** Only FFF1 with-response writes of exact set-grams or tare frames cross the session policy. */
    override fun permitsWrite(operation:GattOperation.Write):Boolean =
        operation.endpoint==writeEndpoint && operation.withResponse &&
            (operation.bytes.contentEquals(LumicurveCodec.setGramsBytes()) ||
                operation.bytes.contentEquals(LumicurveCodec.tareBytes()))
}
