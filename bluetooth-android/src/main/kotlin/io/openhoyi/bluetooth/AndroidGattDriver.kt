package io.openhoyi.bluetooth

import android.Manifest
import android.bluetooth.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.openhoyi.session.*
import java.util.UUID

internal const val GATT_MTU_TIMEOUT_MS = 1_500L
/** Strictly below GattQueue's 2500ms optional-read timeout so stalled reads fail locally instead of killing the link. */
internal const val GATT_READ_TIMEOUT_MS = 1_500L

/** Single-slot driver timeout guard shared by bounded GATT operations (RequestMtu, Read). */
internal class GattOperationWatchdog(
    private val schedule: (Long, Runnable) -> Unit,
    private val cancel: (Runnable) -> Unit,
) {
    private var active: Runnable? = null

    fun arm(timeoutMs: Long, onTimeout: () -> Unit) {
        disarm()
        var task: Runnable? = null
        val runnable = Runnable {
            if (active === task) {
                active = null
                onTimeout()
            }
        }
        task = runnable
        active = runnable
        schedule(timeoutMs, runnable)
    }

    fun disarm() {
        active?.let(cancel)
        active = null
    }
}

/** One instance per device. Uses the main looper as the session owner, never an Activity reference. */
class AndroidGattDriver(context:Context, private val events:Events, private val trace:(WireTrace)->Unit={}):GattDriver {
    interface Events {
        fun complete(generation:Long,token:Long,result:OperationResult)
        fun disconnected(generation:Long,reason:String)
        fun notification(generation:Long,endpoint:Endpoint,bytes:ByteArray,capturedAtMs:Long)
    }
    private val context=context.applicationContext
    private val handler=Handler(Looper.getMainLooper())
    private val watchdog=GattOperationWatchdog(
        schedule={ delayMs, task -> handler.postDelayed(task, delayMs) },
        cancel={ task -> handler.removeCallbacks(task) },
    )
    private var gatt:BluetoothGatt?=null
    private var generation=0L
    private data class Pending(val token:Long,val op:GattOperation,val startedAtMs:Long)
    private var pending:Pending?=null
    private var negotiatedMtu=23
    private fun owner()=check(Looper.myLooper()==Looper.getMainLooper()){"BLE access must use main looper"}
    private fun allowed()=Build.VERSION.SDK_INT<31||context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED
    // Android's getService/getCharacteristic return the first UUID match. Never pair
    // metadata from one duplicate with a different instance selected for a write.
    private fun characteristic(ep:Endpoint): BluetoothGattCharacteristic? =
        gatt?.services?.singleOrNull { it.uuid == UUID.fromString(ep.service) }
            ?.characteristics?.singleOrNull { it.uuid == UUID.fromString(ep.characteristic) }
    private fun record(kind:String,gen:Long,token:Long?=null,op:GattOperation?=null,detail:String?=null) {
        val ep=when(op){is GattOperation.Write->op.endpoint;is GattOperation.Subscribe->op.endpoint;is GattOperation.Read->op.endpoint;else->null}
        val operation=when(op){is GattOperation.Connect->"connect";GattOperation.Discover->"discover";is GattOperation.RequestMtu->"mtu";is GattOperation.Subscribe->"subscribe";is GattOperation.Read->"read";is GattOperation.Write->"write";null->null}
        val description=listOfNotNull(operation,detail).joinToString(" ").ifEmpty { null }
        emitWireTrace(trace,wireTrace(kind,gen,token,ep,(op as? GattOperation.Write)?.bytes,description))
    }
    private fun notification(gen:Long,ep:Endpoint,bytes:ByteArray,capturedAtMs:Long) {
        emitWireTrace(trace,wireTrace("notification",gen,endpoint=ep,bytes=bytes))
        events.notification(gen,ep,bytes,capturedAtMs)
    }
    private fun armBoundedTimeout(generation:Long,token:Long,operation:GattOperation,timeoutMs:Long,reason:String) {
        watchdog.arm(timeoutMs) {
            val p=pending
            if(gatt!=null && this.generation==generation && p?.token==token && p.op===operation) {
                pending=null
                record("completed",generation,p.token,p.op,"status=-1 timeout elapsedMs=${(SystemClock.elapsedRealtime()-p.startedAtMs).coerceAtLeast(0)}")
                events.complete(generation,p.token,OperationResult.Failed(reason))
            }
        }
    }
    override fun execute(generation:Long,token:Long,operation:GattOperation):Boolean {
        owner();record("request",generation,token,operation)
        if(!allowed()||pending!=null){record("rejected",generation,token,operation,"permission_or_busy");return false}
        if(operation !is GattOperation.Connect && (this.generation!=generation||gatt==null)){
            record("rejected",generation,token,operation,"inactive_generation");return false
        }
        this.generation=generation;pending=Pending(token,operation,SystemClock.elapsedRealtime())
        val accepted=try {
            when(operation) {
                is GattOperation.Connect -> {
                    negotiatedMtu=23
                    val adapter=(context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                    if(adapter==null||!adapter.isEnabled)false else {
                        val device=adapter.getRemoteDevice(operation.address)
                        runCatching { device.bondState }.getOrNull()?.let {
                            record("connect_config",generation,token,operation,"bondState=$it sdk=${Build.VERSION.SDK_INT}")
                        }
                        gatt=device.connectGatt(context,false,callback(generation),BluetoothDevice.TRANSPORT_LE)
                        gatt!=null
                    }
                }
                GattOperation.Discover -> gatt!!.discoverServices()
                is GattOperation.Read -> {
                    val ch=characteristic(operation.endpoint)
                    val ok=ch!=null && gatt!!.readCharacteristic(ch)
                    if(ok) {
                        armBoundedTimeout(generation,token,operation,GATT_READ_TIMEOUT_MS,"GATT read timeout")
                    }
                    ok
                }
                is GattOperation.RequestMtu -> {
                    val ok=gatt!!.requestMtu(operation.mtu)
                    if(ok) {
                        armBoundedTimeout(generation,token,operation,GATT_MTU_TIMEOUT_MS,"MTU request timeout")
                    }
                    ok
                }
                is GattOperation.Subscribe -> {
                    val ch=characteristic(operation.endpoint)
                    val descriptor=ch?.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
                    if(ch==null||descriptor==null||!gatt!!.setCharacteristicNotification(ch,true))false else {
                        val bytes=if(operation.indication)BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        if(Build.VERSION.SDK_INT>=33)gatt!!.writeDescriptor(descriptor,bytes)==BluetoothStatusCodes.SUCCESS
                        else { @Suppress("DEPRECATION") descriptor.value=bytes; @Suppress("DEPRECATION") gatt!!.writeDescriptor(descriptor) }
                    }
                }
                is GattOperation.Write -> {
                    val ch=characteristic(operation.endpoint)
                    val maxPayload=(negotiatedMtu-3).coerceAtLeast(20)
                    // Default ATT payload is 20 bytes; larger frames require negotiated MTU headroom.
                    if(ch==null||operation.bytes.size>maxPayload)false else {
                        val type=if(operation.withResponse)BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        record("write_config",generation,token,operation,
                            "properties=${ch.properties} withResponse=${operation.withResponse} writeType=$type")
                        if(Build.VERSION.SDK_INT>=33)gatt!!.writeCharacteristic(ch,operation.bytes,type)==BluetoothStatusCodes.SUCCESS
                        else {ch.writeType=type; @Suppress("DEPRECATION") ch.value=operation.bytes; @Suppress("DEPRECATION") gatt!!.writeCharacteristic(ch)}
                    }
                }
            }
        }catch(_:SecurityException){false}catch(_:IllegalArgumentException){false}
        if(!accepted){watchdog.disarm();pending=null}
        record(if(accepted)"accepted" else "rejected",generation,token,operation)
        return accepted
    }
    override fun close(generation:Long) {
        owner();if(this.generation!=generation)return
        record("close",generation,pending?.token,pending?.op)
        watchdog.disarm()
        val old=gatt;gatt=null;pending=null;negotiatedMtu=23
        try {if(allowed())old?.disconnect()} catch(_:SecurityException) {} finally {old?.close()}
    }
    private fun endpoint(ch:BluetoothGattCharacteristic)=Endpoint(ch.service.uuid.toString(),ch.uuid.toString())
    private fun compactUuid(uuid:UUID):String {
        val text=uuid.toString().lowercase(java.util.Locale.ROOT)
        return if(text.startsWith("0000") && text.endsWith("-0000-1000-8000-00805f9b34fb"))text.substring(4,8) else text
    }
    private fun callback(gen:Long)=object:BluetoothGattCallback() {
        private fun dispatch(g:BluetoothGatt,block:()->Unit){handler.post {if(g===gatt&&gen==generation)block()}}
        private fun finish(status:Int,extra:List<CharacteristicInfo> = emptyList()) {
            val p=pending?:return;pending=null;watchdog.disarm()
            record("completed",gen,p.token,p.op,"status=$status elapsedMs=${(SystemClock.elapsedRealtime()-p.startedAtMs).coerceAtLeast(0)}")
            events.complete(gen,p.token,GattCallbackResult.fromStatus(p.op,status,extra))
        }
        override fun onConnectionStateChange(g:BluetoothGatt,status:Int,newState:Int)=dispatch(g){
            if(status!=BluetoothGatt.GATT_SUCCESS||newState==BluetoothProfile.STATE_DISCONNECTED){
                watchdog.disarm()
                record("disconnected",gen,pending?.token,pending?.op,"status=$status newState=$newState")
                events.disconnected(gen,"GATT disconnected: $status")
            }
            else if(newState==BluetoothProfile.STATE_CONNECTED&&pending?.op is GattOperation.Connect)finish(status)
        }
        override fun onServicesDiscovered(g:BluetoothGatt,status:Int)=dispatch(g){
            if(pending?.op!=GattOperation.Discover)return@dispatch
            val info=if(status==0)g.services.flatMap { s->s.characteristics.map { c->
                val p=c.properties
                CharacteristicInfo(endpoint(c),p and BluetoothGattCharacteristic.PROPERTY_WRITE!=0,p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE!=0,p and BluetoothGattCharacteristic.PROPERTY_NOTIFY!=0,p and BluetoothGattCharacteristic.PROPERTY_INDICATE!=0,p and BluetoothGattCharacteristic.PROPERTY_READ!=0)
            }}else emptyList()
            if(status==0) {
                val summary=g.services.flatMap { s ->
                    val su=compactUuid(s.uuid)
                    s.characteristics.map { c -> "$su/${compactUuid(c.uuid)}:0x${c.properties.toString(16)}" }
                }.take(32).joinToString(",")
                record("discovered_gatt",gen,pending?.token,pending?.op,"count=${info.size} chars=$summary")
            }
            finish(status,info)
        }
        override fun onMtuChanged(g:BluetoothGatt,mtu:Int,status:Int)=dispatch(g){
            if(status==BluetoothGatt.GATT_SUCCESS && mtu>=23) negotiatedMtu=mtu
            val op=pending?.op as? GattOperation.RequestMtu?:return@dispatch
            record("mtu",gen,pending?.token,op,"mtu=$mtu status=$status")
            finish(status)
        }
        override fun onDescriptorWrite(g:BluetoothGatt,d:BluetoothGattDescriptor,status:Int)=dispatch(g){
            val op=pending?.op as? GattOperation.Subscribe?:return@dispatch
            if(endpoint(d.characteristic)==op.endpoint && d.uuid==UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))finish(status)
        }
        override fun onCharacteristicWrite(g:BluetoothGatt,ch:BluetoothGattCharacteristic,status:Int)=dispatch(g){
            val op=pending?.op as? GattOperation.Write?:return@dispatch
            if(endpoint(ch)==op.endpoint)finish(status)
        }
        private fun completeRead(ch:BluetoothGattCharacteristic,status:Int,bytes:ByteArray?) {
            val p=pending?:return
            val op=p.op as? GattOperation.Read?:return
            if(endpoint(ch)!=op.endpoint)return
            pending=null;watchdog.disarm()
            record("completed",gen,p.token,p.op,"status=$status elapsedMs=${(SystemClock.elapsedRealtime()-p.startedAtMs).coerceAtLeast(0)}")
            val result=if(status==BluetoothGatt.GATT_SUCCESS&&bytes!=null)OperationResult.Success(readBytes=bytes)
                else OperationResult.Failed("GATT read status $status")
            events.complete(gen,p.token,result)
        }
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g:BluetoothGatt,ch:BluetoothGattCharacteristic,status:Int) {
            if(Build.VERSION.SDK_INT>=33)return
            val bytes=ch.value?.copyOf()
            dispatch(g){completeRead(ch,status,bytes)}
        }
        override fun onCharacteristicRead(g:BluetoothGatt,ch:BluetoothGattCharacteristic,value:ByteArray,status:Int) {
            val bytes=value.copyOf()
            dispatch(g){completeRead(ch,status,bytes)}
        }
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g:BluetoothGatt,ch:BluetoothGattCharacteristic){
            if(Build.VERSION.SDK_INT<33){val capturedAtMs=SystemClock.elapsedRealtime();val bytes=ch.value?.copyOf()?:return;val ep=endpoint(ch);dispatch(g){notification(gen,ep,bytes,capturedAtMs)}}
        }
        override fun onCharacteristicChanged(g:BluetoothGatt,ch:BluetoothGattCharacteristic,value:ByteArray){
            val capturedAtMs=SystemClock.elapsedRealtime();val bytes=value.copyOf();val ep=endpoint(ch);dispatch(g){notification(gen,ep,bytes,capturedAtMs)}
        }
    }
}
