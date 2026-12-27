package io.openhoyi.session

import io.openhoyi.protocol.*

/** Independently recorded legacy profiles. No hardware-validation claim; automatic tare is enabled only for writable tare-capable profiles.
 * Wire evidence and exact scope: docs/plans/legacy-scale-parity.md. No endpoint probing/retries. */
abstract class LegacyDocumentedScaleAdapter:ScaleProtocolAdapter {
    final override val transportVerified=false
    final override val documentedTransport=true
    override fun permitsWrite(operation:GattOperation.Write):Boolean = operation.endpoint==writeEndpoint &&
        (initializationCommands.map {it.frame} + streamRevivalCommands.map {it.frame} +
            listOfNotNull(tareCommand?.frame,heartbeat?.command?.frame,statusQueryCommand?.frame))
            .any {it.toByteArray().contentEquals(operation.bytes)}
    override fun decode(bytes:ByteArray,receivedAtMs:Long):DecodeResult<ScaleObservation> = newDecoder()!!(bytes,receivedAtMs)
}

/** Existing saved felicita-ascii-read-only selections stay read-only. Re-select to enable tare. */
object FelicitaScaleProtocolAdapter:LegacyDocumentedScaleAdapter() {
    override val id="felicita-ascii-legacy"
    override val capabilities=ScaleCapabilities(tare=true,battery=true,automaticTare=true,protocolSupportedWeightControl=true)
    override val notifyEndpoint=FelicitaReadOnlyScaleProtocolAdapter.notifyEndpoint
    override val writeEndpoint=notifyEndpoint
    override val initializationCommands=emptyList<TimedCommand>()
    override val tareCommand get()=FelicitaLiveCodec.tare()
    override fun newDecoder(onEvent:(ScaleProtocolEvent)->Unit):(ByteArray,Long)->DecodeResult<ScaleObservation> {
        val stream=FelicitaStreamDecoder()
        val batteryStabilizer=FelicitaBatteryStabilizer()
        return {bytes,at->
            var observation:DecodeResult<ScaleObservation> = DecodeResult.Unknown(ByteFrame(bytes))
            for(result in stream.feed(bytes))when(result) {
                is DecodeResult.Valid->if(result.value.unit==FelicitaNotification.Unit.GRAM) {
                    val battery=batteryStabilizer.update(result.value.rawBatteryByte)
                    observation=DecodeResult.Valid(ScaleObservation(result.value.signedHundredths,at,capabilities,
                        ScaleEvidence.DOCUMENTED_TRANSPORT,batteryPercent=battery,raw=result.value.raw))
                } else {
                    batteryStabilizer.reset()
                    observation=DecodeResult.Unknown(result.value.raw)
                    onEvent(ScaleProtocolEvent.ReadingInvalidated)
                }
                is DecodeResult.Invalid->{
                    batteryStabilizer.reset()
                    observation=result
                    onEvent(ScaleProtocolEvent.ReadingInvalidated)
                }
                is DecodeResult.Unknown->{
                    batteryStabilizer.reset()
                    observation=result
                    onEvent(ScaleProtocolEvent.ReadingInvalidated)
                }
            }
            observation
        }
    }
}

/** ULTRA-only legacy discovery is not covered by the hardware evidence of existing BOOKOO. */
object BookooUltraLegacyScaleProtocolAdapter:LegacyDocumentedScaleAdapter() {
    override val id="bookoo-ultra-legacy"
    override val capabilities=ScaleCapabilities(tare=true,deviceFlow=true,battery=true,automaticTare=true,protocolSupportedWeightControl=true)
    override val writeEndpoint=KnownGatt.bookooWrite
    override val notifyEndpoint=KnownGatt.bookooNotify
    override val initializationCommands get()=BookooCodec.initializationCommands()
    override val tareCommand get()=BookooCodec.tare()
    override fun newDecoder(onEvent:(ScaleProtocolEvent)->Unit):(ByteArray,Long)->DecodeResult<ScaleObservation> = {bytes,at->
        when(val result=BookooCodec.decode(bytes)) {
            is DecodeResult.Valid->DecodeResult.Valid(ScaleObservation(result.value.weightHundredthsGram,at,
                capabilities,ScaleEvidence.DOCUMENTED_TRANSPORT,deviceFlowHundredths=result.value.deviceFlowHundredths, batteryPercent=result.value.batteryPercent,raw=result.value.raw))
            is DecodeResult.Invalid->{onEvent(ScaleProtocolEvent.ReadingInvalidated);result}
            is DecodeResult.Unknown->result
        }
    }
}

abstract class AcaiaScaleProtocolAdapter(private val variant:AcaiaVariant,final override val id:String):LegacyDocumentedScaleAdapter() {
    override val capabilities=ScaleCapabilities(tare=true,battery=true,automaticTare=true,protocolSupportedWeightControl=true)
    override val writeEndpoint=if(variant==AcaiaVariant.A)
        Endpoint("00001820-0000-1000-8000-00805f9b34fb","00002a80-0000-1000-8000-00805f9b34fb")
        else Endpoint("49535343-fe7d-4ae5-8fa9-9fafd205e455","49535343-8841-43f4-a8d4-ecbe34729bb3")
    override val notifyEndpoint=if(variant==AcaiaVariant.A)writeEndpoint
        else Endpoint(writeEndpoint.service,"49535343-1e4d-4bd9-ba61-23c647249616")
    override val preferWriteWithoutResponse:Boolean get()=variant==AcaiaVariant.AP
    override val preferredMtu:Int? get()=if(variant==AcaiaVariant.AP) 247 else null
    override val initializationCommands get()=if(variant==AcaiaVariant.A)listOf(
        TimedCommand(500,AcaiaCodec.identify(variant).frame),
        TimedCommand(1000,AcaiaCodec.subscribe(variant).frame),
        TimedCommand(1200,AcaiaCodec.heartbeat().frame)) else listOf(
        TimedCommand(300,AcaiaCodec.identify(AcaiaVariant.AP).frame),
        TimedCommand(600,AcaiaCodec.subscribe(AcaiaVariant.A).frame),
        TimedCommand(1500,AcaiaCodec.identify(AcaiaVariant.A).frame),
        TimedCommand(1800,AcaiaCodec.subscribe(AcaiaVariant.A).frame))
    override val heartbeat get()=ScaleHeartbeat(AcaiaCodec.heartbeat(),4500)
    override val statusQueryCommand get()=if(variant==AcaiaVariant.AP) AcaiaCodec.getSettings() else null
    override val streamRevivalCommands get()=if(variant==AcaiaVariant.AP)
        listOf(AcaiaCodec.identify(AcaiaVariant.AP),AcaiaCodec.subscribe(AcaiaVariant.A)) else emptyList()
    override val tareCommand get()=if(variant==AcaiaVariant.A)AcaiaCodec.tare() else AcaiaCodec.tarePyxis()
    override fun newDecoder(onEvent:(ScaleProtocolEvent)->Unit):(ByteArray,Long)->DecodeResult<ScaleObservation> {
        val stream=AcaiaStreamDecoder()
        var gramsConfirmed=false
        var battery:Int?=null
        return {bytes,at->
            var observation:DecodeResult<ScaleObservation> = DecodeResult.Unknown(ByteFrame(bytes))
            for(result in stream.feed(bytes))when(result) {
                is DecodeResult.Valid->when(val message=result.value) {
                    is AcaiaUnit->{
                        // Legacy PROCHBT / early Lunar report 0=g, 1=oz; newer models report 2=g, 5=oz
                        // (Acaia Open Protocol v1.0 §6.5 & real PROCHBT001 diagnostic capture).
                        gramsConfirmed=message.unit==0 || message.unit==2
                        battery=message.batteryPercent
                        // Unit state applies in stream order; a later status must revoke earlier weight.
                        if(gramsConfirmed) {
                            onEvent(ScaleProtocolEvent.UnitConfirmed)
                        } else {
                            observation=DecodeResult.Unknown(message.raw)
                            onEvent(if(message.unit==1 || message.unit==5) ScaleProtocolEvent.NonGramUnit("oz")
                                else ScaleProtocolEvent.ReadingInvalidated)
                        }
                    }
                    is AcaiaBattery->battery=message.batteryPercent
                    is AcaiaWeight->{
                        if(message.batteryPresent)battery=message.batteryPercent
                        observation=if(gramsConfirmed)
                            DecodeResult.Valid(ScaleObservation(message.hundredths,at,capabilities,
                                ScaleEvidence.DOCUMENTED_TRANSPORT,batteryPercent=battery,raw=message.raw))
                        else DecodeResult.Unknown(message.raw)
                    }
                }
                is DecodeResult.Invalid->{
                    gramsConfirmed=false
                    battery=null
                    observation=result
                    onEvent(ScaleProtocolEvent.ReadingInvalidated)
                }
                is DecodeResult.Unknown->Unit
            }
            observation
        }
    }
}
object AcaiaLegacyScaleProtocolAdapter:AcaiaScaleProtocolAdapter(AcaiaVariant.A,"acaia-a-legacy")
object AcaiaPearlScaleProtocolAdapter:AcaiaScaleProtocolAdapter(AcaiaVariant.AP,"acaia-ap-legacy")

/** Official v1.0 sensor payload has a unit in each full 13-byte payload (g=0).
 * Exact 12-byte payloads require a connection-local protocol gram-unit response.
 * No heuristic offsets or implicit unit from successful writes. */
abstract class DiFluidProtocolAdapter(service:String,final override val id:String):LegacyDocumentedScaleAdapter() {
    override val capabilities=ScaleCapabilities(tare=true,battery=true,automaticTare=true,protocolSupportedWeightControl=true)
    override val writeEndpoint=Endpoint(service,"0000aa02-0000-1000-8000-00805f9b34fb")
    override val notifyEndpoint=Endpoint(service,"0000aa01-0000-1000-8000-00805f9b34fb")
    override val initializationCommands get()=listOf(TimedCommand(500,DiFluidCodec.subscribe().frame),
        TimedCommand(1000,DiFluidCodec.setGrams().frame),TimedCommand(1200,DiFluidCodec.readUnit().frame),
        TimedCommand(1400,DiFluidCodec.readDeviceStatus().frame))
    override val tareCommand get()=DiFluidCodec.tare()
    override fun newDecoder(onEvent:(ScaleProtocolEvent)->Unit):(ByteArray,Long)->DecodeResult<ScaleObservation> {
        val stream=DiFluidStreamDecoder {onEvent(ScaleProtocolEvent.FrameBoundaryResynchronized)}
        var gramsConfirmed=false
        var battery:Int?=null
        return {bytes,at->
            var observation:DecodeResult<ScaleObservation> = DecodeResult.Unknown(ByteFrame(bytes))
            fun invalidate(raw:ByteFrame) {
                observation=DecodeResult.Unknown(raw)
                onEvent(ScaleProtocolEvent.ReadingInvalidated)
            }
            fun weight(value:Int,raw:ByteFrame) {
                observation=DecodeResult.Valid(ScaleObservation(value,at,
                    capabilities,ScaleEvidence.DOCUMENTED_TRANSPORT,batteryPercent=battery,raw=raw))
            }
            for(result in stream.feed(bytes))when(result) {
                is DecodeResult.Valid->when(val message=result.value) {
                    is DiFluidWeight->weight(message.hundredths,message.raw)
                    is DiFluidUnitlessWeight->if(gramsConfirmed)weight(message.hundredths,message.raw)
                        else invalidate(message.raw)
                    is DiFluidUnit->{
                        gramsConfirmed=message.unit==0
                        if(!gramsConfirmed)invalidate(message.raw)
                    }
                    is DiFluidDeviceStatus->battery=message.batteryPercent.takeIf { it in 0..100 }
                }
                is DecodeResult.Invalid->{
                    gramsConfirmed=false
                    val raw=result.raw.toByteArray()
                    val boundaryError=result.reason=="Legacy live scale length exceeds frame bounds" ||
                        result.reason=="Ambiguous scale notification boundary"
                    if(boundaryError || (raw.size>=4 && (raw[0].toInt() and 255)==0xDF &&
                        (raw[1].toInt() and 255)==0xDF && (raw[2].toInt() and 255)==3 &&
                        (raw[3].toInt() and 255)==5)) {
                        battery=null
                    }
                    observation=result
                    onEvent(ScaleProtocolEvent.ReadingInvalidated)
                }
                is DecodeResult.Unknown->Unit
            }
            observation
        }
    }
}
object DiFluidScaleProtocolAdapter:DiFluidProtocolAdapter("000000ee-0000-1000-8000-00805f9b34fb","difluid-ee-legacy")
object DiFluidTiScaleProtocolAdapter:DiFluidProtocolAdapter("000000dd-0000-1000-8000-00805f9b34fb","difluid-dd-legacy")
