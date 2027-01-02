package io.openhoyi.bluetooth

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.openhoyi.protocol.LumicurveAdvertisement
import io.openhoyi.protocol.LumicurveCodec
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.LumicurveScaleProtocolAdapter
import java.util.Locale

data class DiscoveredDevice(val address:String,val advertisedName:String,val rssi:Int,val candidateRole:DeviceRole,
    val scaleProtocolId:String?=null,val scaleModeReady:Boolean=true)

/**
 * Tracks fresh Lumicurve Basic-mode advertisement verdicts.
 * - Never defaults to ready on cache miss or expiration (blocks blind connections).
 * - Automatic reconnect follows de1app#384 `may_connect`: requires >=2 consecutive mode==0 frames,
 *   spanning >=500ms, with the latest frame <=1500ms old.
 */
internal class LumicurveAdvertisementGate {
    companion object {
        const val MANUAL_FRESHNESS_MS = 15_000L
        const val AUTO_CONNECT_FRESHNESS_MS = 1_500L
        const val AUTO_CONNECT_MIN_SPAN_MS = 500L
        const val AUTO_CONNECT_MIN_FRAMES = 2
    }

    private data class Entry(
        val lastSeenAtMs: Long,
        val isBasicMode: Boolean,
        val firstConsecutiveBasicAtMs: Long?,
        val consecutiveBasicFrames: Int,
    )

    private val entries = HashMap<String, Entry>()

    fun record(address: String, adv: LumicurveAdvertisement?, nowMs: Long): Boolean {
        val key = address.uppercase(Locale.ROOT)
        if (adv != null && adv.isBasicMode) {
            val prev = entries[key]
            val continuous = prev != null && prev.isBasicMode &&
                (nowMs - prev.lastSeenAtMs) in 0..AUTO_CONNECT_FRESHNESS_MS
            val firstBasic = if (continuous) prev.firstConsecutiveBasicAtMs ?: nowMs else nowMs
            val count = if (continuous) prev.consecutiveBasicFrames + 1 else 1
            entries[key] = Entry(
                lastSeenAtMs = nowMs,
                isBasicMode = true,
                firstConsecutiveBasicAtMs = firstBasic,
                consecutiveBasicFrames = count,
            )
            return true
        }
        entries[key] = Entry(
            lastSeenAtMs = nowMs,
            isBasicMode = false,
            firstConsecutiveBasicAtMs = null,
            consecutiveBasicFrames = 0,
        )
        return false
    }

    fun isModeReady(address: String, nowMs: Long): Boolean {
        val entry = entries[address.uppercase(Locale.ROOT)] ?: return false
        val age = nowMs - entry.lastSeenAtMs
        if (age < 0 || age > MANUAL_FRESHNESS_MS) return false
        return entry.isBasicMode
    }

    fun mayAutoConnect(address: String, nowMs: Long): Boolean {
        val entry = entries[address.uppercase(Locale.ROOT)] ?: return false
        val age = nowMs - entry.lastSeenAtMs
        if (age < 0 || age > AUTO_CONNECT_FRESHNESS_MS) return false
        if (!entry.isBasicMode) return false
        val first = entry.firstConsecutiveBasicAtMs ?: return false
        val span = entry.lastSeenAtMs - first
        return entry.consecutiveBasicFrames >= AUTO_CONNECT_MIN_FRAMES && span >= AUTO_CONNECT_MIN_SPAN_MS
    }
}

/** A single application/service-owned coordinator scans both device roles. Names are candidates, never protocol proof. */
class ScanCoordinator(context:Context,private val disabled:Boolean=false,private val diagnostic:(String)->Unit={}):AutoCloseable {
    private val context=context.applicationContext
    private val handler=Handler(Looper.getMainLooper())
    private var generation=0L
    private var running:ScanCallback?=null
    enum class Owner { MANUAL, AUTOMATIC, PRINTER }
    private var scanOwner:Owner?=null
    private var externalLeaseActive=false
    private var completed:((String?)->Unit)?=null
    val automaticScanning:Boolean get()=scanOwner==Owner.AUTOMATIC
    val manualScanning:Boolean get()=scanOwner==Owner.MANUAL
    val printerScanning:Boolean get()=scanOwner==Owner.PRINTER && externalLeaseActive
    private var stopTask:Runnable?=null
    fun cancel(owner:Owner){if(scanOwner==owner){if(externalLeaseActive){externalLeaseActive=false;scanOwner=null;return};val done=completed;close();done?.invoke("scan cancelled")}}
    /**
     * Reserves exclusive BLE scanner ownership for an on-demand peripheral (e.g. label printer).
     * Cancels background AUTOMATIC scale scanning if running, refuses if a MANUAL scan is active,
     * and blocks AUTOMATIC scans until [releaseExternalScanLease] is called.
     */
    fun acquireExternalScanLease(requestedOwner:Owner=Owner.PRINTER):Boolean {
        owner()
        if(disabled)return true
        if(running!=null && scanOwner==Owner.AUTOMATIC)cancel(Owner.AUTOMATIC)
        if(running!=null || externalLeaseActive)return false
        scanOwner=requestedOwner
        externalLeaseActive=true
        return true
    }
    fun releaseExternalScanLease(requestedOwner:Owner=Owner.PRINTER) {
        owner()
        if(externalLeaseActive && scanOwner==requestedOwner) {
            externalLeaseActive=false
            scanOwner=null
        }
    }
    private fun owner()=check(Looper.myLooper()==Looper.getMainLooper())
    fun missingPermissions():List<String> {
        if(disabled)return emptyList()
        val needed=if(Build.VERSION.SDK_INT>=31)listOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return needed.filter{context.checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED}
    }
    fun start(durationMs:Long=5000, requestedOwner:Owner=Owner.MANUAL, remembered:io.openhoyi.session.ScaleSelection?=null,
        onDevice:(DiscoveredDevice)->Unit,onFinished:(String?)->Unit) {
        owner();require(durationMs in 1000..30_000)
        if(disabled){onFinished("scan unavailable in detached fixture");return}
        if(running!=null && requestedOwner==Owner.MANUAL && scanOwner==Owner.AUTOMATIC)cancel(Owner.AUTOMATIC)
        if(running!=null || externalLeaseActive){onFinished("scan already running");return}
        if(missingPermissions().isNotEmpty()){onFinished("scan permissions required");return}
        if(Build.VERSION.SDK_INT<31){
            val location=context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val enabled=if(Build.VERSION.SDK_INT>=28)location.isLocationEnabled else location.isProviderEnabled(LocationManager.GPS_PROVIDER)||location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            if(!enabled){onFinished("location services required on this Android version");return}
        }
        val adapter=(context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val scanner=try {if(adapter?.isEnabled==true)adapter.bluetoothLeScanner else null}catch(_:SecurityException){null}
        if(scanner==null){onFinished("Bluetooth unavailable");return}
        val gen=++generation
        val loggedTimemoreScans=mutableSetOf<String>()
        val loggedScaleScans=mutableSetOf<String>()
        fun finish(error:String?){if(gen!=generation)return;close();onFinished(error)}
        val callback=object:ScanCallback(){
            override fun onScanResult(callbackType:Int,result:ScanResult){handler.post {
                if(gen!=generation||running==null)return@post
                try {
                    val address=result.device.address
                    val serviceUuids=result.scanRecord?.serviceUuids?.map { it.uuid.toString() }.orEmpty()
                    val timemoreManufacturerData=result.scanRecord?.getManufacturerSpecificData(ScaleAdvertisementClassifier.TIMEMORE_MANUFACTURER_ID)
                    val deviceName=result.device.name
                    val localName=result.scanRecord?.deviceName
                    val name=ScaleAdvertisementClassifier.discoveryName(deviceName,localName,serviceUuids,timemoreManufacturerData,address)
                    val known=remembered?.takeIf { it.address.equals(address,ignoreCase=true) }
                    val protocolId=known?.protocolId ?: ScaleAdvertisementClassifier.protocolId(name,serviceUuids,timemoreManufacturerData,address)
                    ScaleAdvertisementClassifier.timemoreScanDiagnostic(deviceName,localName,serviceUuids,timemoreManufacturerData,protocolId)?.let { summary ->
                        if(loggedTimemoreScans.size<16 && loggedTimemoreScans.add(summary)) {
                            runCatching { diagnostic("scale.scan.timemore=$summary") }
                        }
                    }
                    ScaleAdvertisementClassifier.scaleScanDiagnostic(deviceName,localName,serviceUuids,protocolId)?.let { summary ->
                        if(loggedScaleScans.size<16 && loggedScaleScans.add(summary)) {
                            runCatching { diagnostic("scale.scan.candidate=$summary") }
                        }
                    }
                    val role=when{known!=null->DeviceRole.BOOKOO;name.contains("HOYI",true)->DeviceRole.COFFEE;protocolId!=null->DeviceRole.BOOKOO;else->return@post }
                    var modeReady=true
                    if(role==DeviceRole.BOOKOO && protocolId==LumicurveScaleProtocolAdapter.id) {
                        val now=SystemClock.elapsedRealtime()
                        val adv=LumicurveCodec.parseAdvertisement(name,address,result.scanRecord?.bytes,manufacturerEntries(result.scanRecord))
                        val basic=lumicurveGate.record(address,adv,now)
                        modeReady=basic
                        // Never auto-connect until de1app#384 may_connect debounce passes (>=2 mode==0 frames, >=500ms span, <=1500ms fresh).
                        if(requestedOwner==Owner.AUTOMATIC && !lumicurveGate.mayAutoConnect(address,now))return@post
                    }
                    onDevice(DiscoveredDevice(address,name,result.rssi,role,if(role==DeviceRole.BOOKOO)protocolId else null,modeReady))
                }catch(_:SecurityException){finish("scan permission revoked")}
            }}
            override fun onBatchScanResults(results:MutableList<ScanResult>){
                results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES,it) }
            }
            override fun onScanFailed(errorCode:Int){handler.post {finish("scan failed: $errorCode")}}
        }
        running=callback;scanOwner=requestedOwner;completed=onFinished
        val timeout=Runnable{finish(null)};stopTask=timeout
        try {scanner.startScan(null,ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),callback);handler.postDelayed(timeout,durationMs)}
        catch(_:SecurityException){finish("scan permission revoked")}
        catch(_:IllegalStateException){finish("Bluetooth became unavailable")}
    }
    private val lumicurveGate=LumicurveAdvertisementGate()
    /** Fresh cached Lumicurve Basic-mode verdict; unknown or stale returns false (never blind-connect). */
    fun scaleModeReady(address:String,protocolId:String):Boolean {
        if(protocolId!=LumicurveScaleProtocolAdapter.id)return true
        return lumicurveGate.isModeReady(address,SystemClock.elapsedRealtime())
    }
    /** Debounced automatic-reconnect gate aligned with de1app#384 may_connect. */
    fun scaleAutoConnectReady(address:String,protocolId:String):Boolean {
        if(protocolId!=LumicurveScaleProtocolAdapter.id)return true
        return lumicurveGate.mayAutoConnect(address,SystemClock.elapsedRealtime())
    }
    private fun manufacturerEntries(record:ScanRecord?):List<Pair<Int,ByteArray>> {
        val sparse=record?.manufacturerSpecificData ?: return emptyList()
        val result=ArrayList<Pair<Int,ByteArray>>(sparse.size())
        for(i in 0 until sparse.size()) {
            val value=sparse.valueAt(i) ?: continue
            result.add(sparse.keyAt(i) to value)
        }
        return result
    }
    fun environmentReady():Boolean=!disabled && runCatching {
        missingPermissions().isEmpty() &&
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled==true &&
            (Build.VERSION.SDK_INT>=31 || (context.getSystemService(Context.LOCATION_SERVICE) as LocationManager).let { location ->
                if(Build.VERSION.SDK_INT>=28)location.isLocationEnabled else location.isProviderEnabled(LocationManager.GPS_PROVIDER)||location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            })
    }.getOrDefault(false)
    override fun close(){
        owner();generation++;stopTask?.let{handler.removeCallbacks(it)};stopTask=null
        val callback=running;running=null;if(!externalLeaseActive)scanOwner=null;completed=null
        if(callback!=null)try{(context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner?.stopScan(callback)}catch(_:SecurityException){}catch(_:IllegalStateException){}
    }
}
