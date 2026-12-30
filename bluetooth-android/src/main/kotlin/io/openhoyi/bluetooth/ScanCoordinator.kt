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
import io.openhoyi.protocol.LumicurveCodec
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.LumicurveScaleProtocolAdapter
import java.util.Locale

data class DiscoveredDevice(val address:String,val advertisedName:String,val rssi:Int,val candidateRole:DeviceRole,
    val scaleProtocolId:String?=null,val scaleModeReady:Boolean=true)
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
                    val name=ScaleAdvertisementClassifier.discoveryName(deviceName,localName,serviceUuids,timemoreManufacturerData)
                    val known=remembered?.takeIf { it.address.equals(address,ignoreCase=true) }
                    val protocolId=known?.protocolId ?: ScaleAdvertisementClassifier.protocolId(name,serviceUuids,timemoreManufacturerData)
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
                    if(role==DeviceRole.BOOKOO &&
                        (protocolId==LumicurveScaleProtocolAdapter.id || LumicurveCodec.isCandidateName(name))) {
                        val adv=LumicurveCodec.parseAdvertisement(name,address,result.scanRecord?.bytes,manufacturerEntries(result.scanRecord))
                        val basic=adv?.isBasicMode==true
                        lumicurveBasicByAddress[address.uppercase(Locale.ROOT)]=SystemClock.elapsedRealtime() to basic
                        if(protocolId==LumicurveScaleProtocolAdapter.id) {
                            modeReady=basic
                            // Never auto-connect into pour-over/other modes where FFF3 does not carry plain weight.
                            if(requestedOwner==Owner.AUTOMATIC && !basic)return@post
                        }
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
    private val lumicurveBasicByAddress=HashMap<String,Pair<Long,Boolean>>()
    /** Fresh cached Lumicurve advertisement Basic-mode verdict; unknown/stale returns true so GATT gates decide. */
    fun scaleModeReady(address:String,protocolId:String):Boolean {
        if(protocolId!=LumicurveScaleProtocolAdapter.id)return true
        val entry=lumicurveBasicByAddress[address.uppercase(Locale.ROOT)] ?: return true
        val age=SystemClock.elapsedRealtime()-entry.first
        if(age<0 || age>15_000L)return true
        return entry.second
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
