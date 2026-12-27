package io.openhoyi.bluetooth

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.openhoyi.protocol.*
import io.openhoyi.session.*

/** Host owns lifecycle (e.g. service). Closing a screen must not close this object during extraction. */
class AndroidDevice(context:Context,role:DeviceRole,stateChanged:(DeviceState)->Unit={},
    coffeeFrame:(HoyiMessage,Long)->Unit={_,_->},diagnostic:(String)->Unit={},trace:(WireTrace)->Unit={},
    legacyVerifiedStartFrames:Set<String> = emptySet(),
    scaleAdapter:ScaleProtocolAdapter = BookooScaleProtocolAdapter,
    scaleObservation:(ScaleObservation)->Unit = {},
    customPressureStartPermit:(StartParameters)->Boolean = {false},
    customCurveStartPermit:(StartParameters)->Boolean = {false},
    synchronizationRefreshPermit:()->Boolean = {false},
    trackCoffeeDelivery:Boolean = false,
    fixtureDriver:GattDriver?=null, fixtureClock:(()->Long)?=null,
    runFixtureTicker:Boolean = false,
    onMalformedCoffeeFrame:(Long)->Unit = {}) : AutoCloseable {
    init {
        check(Looper.myLooper()==Looper.getMainLooper())
        require((fixtureDriver==null)==(fixtureClock==null))
    }
    private val handler=Handler(Looper.getMainLooper())
    private var closed=false
    private val driver:GattDriver=fixtureDriver ?: AndroidGattDriver(context,object:AndroidGattDriver.Events {
        override fun complete(generation:Long,token:Long,result:OperationResult)=session.onComplete(generation,token,result)
        override fun disconnected(generation:Long,reason:String)=session.onDisconnected(generation,reason)
        override fun notification(generation:Long,endpoint:Endpoint,bytes:ByteArray,capturedAtMs:Long)=session.onNotification(generation,endpoint,bytes,capturedAtMs)
    },trace)
    val session:DeviceSession=DeviceSession(role,driver,fixtureClock ?: {SystemClock.elapsedRealtime()},stateChanged,coffeeFrame,
        diagnostic,legacyVerifiedStartFrames,scaleAdapter,scaleObservation,
        customPressureStartPermit=customPressureStartPermit,customCurveStartPermit=customCurveStartPermit,
        synchronizationRefreshPermit=synchronizationRefreshPermit,trackCoffeeDelivery=trackCoffeeDelivery,
        onMalformedCoffeeFrame=onMalformedCoffeeFrame)
    private val ticker=object:Runnable {override fun run(){if(!closed){session.tick();handler.postDelayed(this,50)}}}
    init {
        if (fixtureDriver is VirtualGattDriver) {
            fixtureDriver.attach(object : VirtualGattEvents {
                override fun onComplete(generation: Long, token: Long, result: OperationResult) =
                    session.onComplete(generation, token, result)
                override fun onDisconnected(generation: Long, reason: String) =
                    session.onDisconnected(generation, reason)
                override fun onNotification(generation: Long, endpoint: Endpoint, bytes: ByteArray, capturedAtMs: Long) =
                    session.onNotification(generation, endpoint, bytes, capturedAtMs)
            }, trace)
        }
        if (fixtureDriver == null || runFixtureTicker) handler.post(ticker)
    }
    override fun close(){
        check(Looper.myLooper()==Looper.getMainLooper())
        closed=true
        handler.removeCallbacks(ticker)
        var failure: Exception? = null
        try { session.disconnect() } catch (error: Exception) { failure = error }
        session.transportCloseFailure?.let { uncertain ->
            val blocked = IllegalStateException("GATT transport close uncertain; device owner cannot be replaced", uncertain)
            failure?.let { if (it !== uncertain) blocked.addSuppressed(it) }
            throw blocked
        }
        failure?.let { throw it }
    }
}
