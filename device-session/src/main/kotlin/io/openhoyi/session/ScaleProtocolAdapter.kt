package io.openhoyi.session

import io.openhoyi.protocol.*

data class ScaleHeartbeat(val command:EncodedCommand,val intervalMs:Long)

sealed interface ScaleIdentityResult {
    data object Supported:ScaleIdentityResult
    data class TransientFailure(val reason:String):ScaleIdentityResult
    data class Unsupported(val reason:String):ScaleIdentityResult
}

sealed interface ScaleProtocolEvent {
    data object ReadingInvalidated:ScaleProtocolEvent
    data object FrameBoundaryResynchronized:ScaleProtocolEvent
    data object UnitConfirmed:ScaleProtocolEvent
    data class NonGramUnit(val unitLabel:String):ScaleProtocolEvent
    data class TareAcknowledgement(val success:Boolean):ScaleProtocolEvent
    /** Protocol evidence requires immediate release instead of waiting out SYNCHRONIZING. */
    data class SessionRejected(val reason:String):ScaleProtocolEvent
}

/** Expected evidence is derived at the call site, not delegated with another adapter's properties. */
val ScaleProtocolAdapter.observationEvidence:ScaleEvidence get()=when {
    readOnlyTransport->ScaleEvidence.LIVE_READ_ONLY
    documentedTransport->ScaleEvidence.DOCUMENTED_TRANSPORT
    else->ScaleEvidence.VERIFIED_TRANSPORT
}

/** Protocol boundary owned by the existing scale DeviceSession. Offline candidates have no
 * endpoints, initialization or writes, and cannot be supplied to a connectable session. */
interface ScaleProtocolAdapter {
    val id:String
    val capabilities:ScaleCapabilities
    val writeEndpoint:Endpoint?
    val notifyEndpoint:Endpoint?
    val initializationCommands:List<TimedCommand>
    val tareCommand:EncodedCommand?
    val transportVerified:Boolean
    /** Independently documented protocol evidence permits whitelisted transport, not hardware-validation claims.
     * Target control requires a separate explicit capability.
     * This can be public vendor documentation or a recorded legacy protocol, not hardware proof. */
    val documentedTransport:Boolean get()=false
    /** One fixed keepalive; session serializes it with all writes and never retries failures. */
    val heartbeat:ScaleHeartbeat? get()=null
    /** Optional one-shot status query during SYNCHRONIZING if no trusted gram reading arrived yet. */
    val statusQueryCommand:EncodedCommand? get()=null
    /** Optional serialized revival sequence sent on a heartbeat tick if READY weight stream stalls. */
    val streamRevivalCommands:List<EncodedCommand> get()=emptyList()
    val requiresWriteWithoutResponse:Boolean get()=false
    /** Require GATT PROPERTY_WRITE (WRITE_TYPE_DEFAULT with-response) at discovery time. */
    val requiresWriteWithResponse:Boolean get()=false
    /** Prefer WRITE_TYPE_NO_RESPONSE when advertised by the write characteristic, falling back to with-response otherwise. */
    val preferWriteWithoutResponse:Boolean get()=false
    /** Best-effort BLE MTU negotiation before subscription; failure or timeout never blocks subscription. */
    val preferredMtu:Int? get()=null
    /** Subscribe timeout; scales whose CCCD write triggers OS BLE bonding need a longer window. */
    val subscribeTimeoutMs:Long get()=5000L
    /** Stateful protocols return a fresh decoder per generation; null uses this adapter's decode.
     * Do not bind ::decode here: Kotlin interface delegation can bind it to the delegate instead
     * of the overriding adapter (for example the subscription-only Felicita adapter). */
    fun newDecoder(onEvent:(ScaleProtocolEvent)->Unit={}):((ByteArray,Long)->DecodeResult<ScaleObservation>)? = null
    val requiresTareAcknowledgement:Boolean get()=false
    /** Explicit documented subscription-only transport; never permits a characteristic write. */
    val readOnlyTransport:Boolean get()=false
    /** GATT characteristics that must be read and approved by verifyIdentity after discovery and before subscription. */
    val preSubscribeReadEndpoints:List<Endpoint> get()=emptyList()
    /** Optional one-shot battery endpoint read after identity approval; read failure never blocks subscription. */
    val batteryReadEndpoint:Endpoint? get()=null
    /** Verify identity read values before notification subscription; distinguish permanent incompatibility from transient read issues. */
    fun verifyIdentity(values:Map<Endpoint,ByteArray>,characteristics:List<CharacteristicInfo>):ScaleIdentityResult=ScaleIdentityResult.Supported
    fun decode(bytes:ByteArray,receivedAtMs:Long):DecodeResult<ScaleObservation>
    fun permitsWrite(operation:GattOperation.Write):Boolean
}
object BookooScaleProtocolAdapter:ScaleProtocolAdapter {
    override val id="bookoo"
    override val capabilities=ScaleObservationDecoder.bookooCapabilities
    override val writeEndpoint get()=KnownGatt.bookooWrite
    override val notifyEndpoint get()=KnownGatt.bookooNotify
    override val initializationCommands get()=BookooCodec.initializationCommands()
    override val tareCommand get()=BookooCodec.tare()
    override val transportVerified=true
    override fun decode(bytes:ByteArray,receivedAtMs:Long)=ScaleObservationDecoder.bookoo(bytes,receivedAtMs)
    override fun permitsWrite(operation:GattOperation.Write):Boolean = operation.endpoint==writeEndpoint &&
        (initializationCommands.any { it.frame.toByteArray().contentEquals(operation.bytes) } ||
            tareCommand.frame.toByteArray().contentEquals(operation.bytes))
}
class OfflineScaleProtocolAdapter(val family:LegacyScaleFamily):ScaleProtocolAdapter {
    override val id=family.name.lowercase(java.util.Locale.ROOT)
    override val capabilities=ScaleCapabilities()
    override val writeEndpoint:Endpoint?=null
    override val notifyEndpoint:Endpoint?=null
    override val initializationCommands=emptyList<TimedCommand>()
    override val tareCommand:EncodedCommand?=null
    override val transportVerified=false
    override fun decode(bytes:ByteArray,receivedAtMs:Long)=ScaleObservationDecoder.offline(family,bytes,receivedAtMs)
    override fun permitsWrite(operation:GattOperation.Write)=false
}
object ScaleProtocolRegistry {
    val connectable:List<ScaleProtocolAdapter> = listOf(BookooScaleProtocolAdapter,BookooUltraLegacyScaleProtocolAdapter,
        FelicitaScaleProtocolAdapter,TimemoreDotScaleProtocolAdapter,TimemoreBasicLinkScaleProtocolAdapter,
        TimemoreEspScaleProtocolAdapter,AcaiaLegacyScaleProtocolAdapter,AcaiaPearlScaleProtocolAdapter,
        DiFluidScaleProtocolAdapter,DiFluidTiScaleProtocolAdapter,LumicurveScaleProtocolAdapter)
    val offlineCandidates:List<ScaleProtocolAdapter> = LegacyScaleFamily.entries.map(::OfflineScaleProtocolAdapter)
    val readOnlyCandidates:List<ScaleProtocolAdapter> = listOf(FelicitaReadOnlyScaleProtocolAdapter,TimemoreLegacyReadOnlyScaleProtocolAdapter)
}

/** Published FFE0/FFE1 ASCII notification shape, not all Felicita models/firmware.
 * Beanconqueror b975d393 constants.ts + felicita-readme.md. No application-level writes. */
object FelicitaReadOnlyScaleProtocolAdapter:ScaleProtocolAdapter by OfflineScaleProtocolAdapter(LegacyScaleFamily.FELICITA) {
    override val id="felicita-ascii-read-only"
    override val capabilities=ScaleCapabilities(battery=true,softwareTare=true,unitVerified=true)
    override val readOnlyTransport=true
    override val notifyEndpoint=Endpoint("0000ffe0-0000-1000-8000-00805f9b34fb","0000ffe1-0000-1000-8000-00805f9b34fb")
    override fun decode(bytes:ByteArray,receivedAtMs:Long):DecodeResult<ScaleObservation> = newDecoder()(bytes,receivedAtMs)
    override fun newDecoder(onEvent:(ScaleProtocolEvent)->Unit):(ByteArray,Long)->DecodeResult<ScaleObservation> {
        val stream=FelicitaStreamDecoder()
        val batteryStabilizer=FelicitaBatteryStabilizer()
        return {bytes,receivedAtMs->
            var observation:DecodeResult<ScaleObservation> = DecodeResult.Unknown(ByteFrame(bytes))
            for(decoded in stream.feed(bytes))when(decoded) {
                is DecodeResult.Valid -> if(decoded.value.unit==FelicitaNotification.Unit.GRAM) {
                    val battery=batteryStabilizer.update(decoded.value.rawBatteryByte)
                    observation=DecodeResult.Valid(ScaleObservation(decoded.value.signedHundredths,receivedAtMs,
                        capabilities,ScaleEvidence.LIVE_READ_ONLY,batteryPercent=battery,raw=decoded.value.raw))
                } else {
                    batteryStabilizer.reset()
                    observation=DecodeResult.Unknown(decoded.value.raw)
                    onEvent(ScaleProtocolEvent.ReadingInvalidated)
                }
                is DecodeResult.Invalid -> {
                    batteryStabilizer.reset()
                    observation=decoded
                    onEvent(ScaleProtocolEvent.ReadingInvalidated)
                }
                is DecodeResult.Unknown -> {
                    batteryStabilizer.reset()
                    observation=decoded
                    onEvent(ScaleProtocolEvent.ReadingInvalidated)
                }
            }
            observation
        }
    }
}
