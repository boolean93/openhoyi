package io.openhoyi.mobile

import android.util.Log

internal interface FirmwareVmTxCallback {
    fun onTxFrame(frame: ByteArray)
}

internal object FirmwareVmNative {
    private const val TAG = "HoyiFirmwareVm"

    val available: Boolean
    val loadError: String?

    init {
        var ok = false
        var err: String? = null
        try {
            System.loadLibrary("unicorn")
            System.loadLibrary("hoyi_vm")
            ok = true
        } catch (t: Throwable) {
            err = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "Firmware VM native library unavailable: $err")
        }
        available = ok
        loadError = err
    }

    @JvmStatic
    external fun nativeCreate(
        firmware: ByteArray,
        eeprom: ByteArray?,
        brewTempC: Float,
        steamTempC: Float,
        unixTime: Long,
        callback: FirmwareVmTxCallback,
    ): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeFeedRx(handle: Long, data: ByteArray): Int

    @JvmStatic
    external fun nativeStepMs(handle: Long, deltaMs: Int): Int

    @JvmStatic
    external fun nativeReadEeprom(handle: Long): ByteArray?

    @JvmStatic
    external fun nativeSetWaterTankOk(handle: Long, ok: Boolean)

    @JvmStatic
    external fun nativeGetPlant(handle: Long): FloatArray?

    @JvmStatic
    external fun nativeLastError(): String
}
