package io.openhoyi.mobile

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.openhoyi.bluetooth.VirtualGattDriver
import io.openhoyi.bluetooth.VirtualGattEvents
import io.openhoyi.protocol.BookooCodec
import io.openhoyi.protocol.CoffeeCommands
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.protocol.SleepDay
import io.openhoyi.protocol.WeeklySleepDay
import io.openhoyi.protocol.WeeklySleepSchedule
import io.openhoyi.session.CharacteristicInfo
import io.openhoyi.session.GattOperation
import io.openhoyi.session.KnownGatt
import io.openhoyi.session.OperationResult
import io.openhoyi.session.WireTrace
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class FirmwareVmPreset(val id: String, val label: String) {
    FACTORY_UNCONFIGURED_SCHEDULE("factory_unconfigured", "出厂机（未配周计划 · 可复现 241）"),
    CONFIGURED_NORMAL("configured_normal", "正常已配置机（93°C / 水箱 / 完整周计划）"),
    BLANK_ALL_FF("blank_ff", "全空白 EEPROM（0xFF 边界）"),
}

internal data class FirmwareVmWireEntry(
    val timestampMs: Long,
    val direction: String,
    val hex: String,
    val size: Int,
)

internal data class FirmwareVmPlantSnapshot(
    val running: Boolean,
    val brewTempC: Float,
    val steamTempC: Float,
    val brewPressureBar: Float,
    val flowMlS: Float,
    val virtualMs: Long,
    val lastError: String?,
)

internal object FirmwareVmStore {
    private const val PREFS = "mock_firmware_vm"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PRESET = "preset"

    fun rootDir(context: Context): File = File(context.applicationContext.filesDir, "firmware_vm").apply { mkdirs() }
    fun firmwareFile(context: Context): File = File(rootDir(context), "firmware.bin")
    fun eepromFile(context: Context): File = File(rootDir(context), "eeprom.bin")

    fun hasFirmware(context: Context): Boolean {
        val f = firmwareFile(context)
        return f.isFile && f.length() >= 0x1000L
    }

    fun firmwareSize(context: Context): Long = firmwareFile(context).takeIf { it.isFile }?.length() ?: 0L

    fun saveFirmware(context: Context, bytes: ByteArray) {
        firmwareFile(context).writeBytes(bytes)
    }

    fun isEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    fun preset(context: Context): FirmwareVmPreset {
        val id = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PRESET, FirmwareVmPreset.FACTORY_UNCONFIGURED_SCHEDULE.id)
        return FirmwareVmPreset.entries.firstOrNull { it.id == id }
            ?: FirmwareVmPreset.FACTORY_UNCONFIGURED_SCHEDULE
    }

    fun setPreset(context: Context, preset: FirmwareVmPreset) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PRESET, preset.id).commit()
        // Clear saved EEPROM so next boot applies the new preset cleanly.
        eepromFile(context).delete()
    }

    fun loadOrBuildInitialEeprom(context: Context): Pair<ByteArray, Boolean> {
        val saved = eepromFile(context)
        if (saved.isFile && saved.length() >= 512L) {
            return saved.readBytes() to false
        }
        val preset = preset(context)
        val buf = ByteArray(2048) { 0xFF.toByte() }
        if (preset != FirmwareVmPreset.BLANK_ALL_FF) {
            // Calibrate brew lever home sensor (2048 = 0x0800 LE at 0xC6..0xC9)
            // so stock firmware boots cleanly without C6 lever alarm.
            buf[0xC6] = 0x00
            buf[0xC7] = 0x08
            buf[0xC8] = 0x00
            buf[0xC9] = 0x08
        }
        return buf to true
    }

    fun saveEeprom(context: Context, bytes: ByteArray) {
        runCatching { eepromFile(context).writeBytes(bytes) }
    }
}

internal class FirmwareVmCoffeeDriver(private val context: Context) : VirtualGattDriver {
    private companion object {
        private const val TAG = "HoyiFirmwareVm"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var events: VirtualGattEvents? = null
    private var traceSink: ((WireTrace) -> Unit)? = null

    private val lock = Any()
    @Volatile private var handle: Long = 0L
    @Volatile private var worker: Thread? = null
    @Volatile private var closed: Boolean = false
    @Volatile private var activeGeneration: Long = 0L
    @Volatile private var subscribed: Boolean = false
    @Volatile private var lastError: String? = null

    // Fault injection switches
    @Volatile var waterTankOk: Boolean = true
        set(value) {
            field = value
            synchronized(lock) {
                if (handle != 0L) FirmwareVmNative.nativeSetWaterTankOk(handle, value)
            }
        }
    @Volatile var dropIdle0x40: Boolean = false
    @Volatile var dropAllDownlinkWrites: Boolean = false
    @Volatile var failNextWrites: Boolean = false
    @Volatile var unknownNextWrites: Boolean = false

    /** Inject the exact 9-byte truncated 0x40 tail captured at 12:27:01.227 (seq 46534). */
    fun injectTruncatedIdleFrame() {
        val gen = activeGeneration
        if (!subscribed || gen <= 0L) return
        val bytes = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x24, 0xF2.toByte(), 0x03, 0x99.toByte(), 0xBF.toByte())
        recordWire("TX", bytes)
        val now = SystemClock.elapsedRealtime()
        mainHandler.post {
            traceSink?.invoke(WireTrace("rx", gen, null, KnownGatt.coffeeNotify.characteristic,
                bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }, bytes.size, "vm-fault"))
            events?.onNotification(gen, KnownGatt.coffeeNotify, bytes, now)
        }
    }

    private val wireLock = Any()
    private val wireHistory = ArrayDeque<FirmwareVmWireEntry>(80)

    fun recentWireEntries(): List<FirmwareVmWireEntry> = synchronized(wireLock) { wireHistory.toList() }

    private fun recordWire(direction: String, bytes: ByteArray) {
        val hex = bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        synchronized(wireLock) {
            if (wireHistory.size >= 80) wireHistory.removeFirst()
            wireHistory.addLast(FirmwareVmWireEntry(System.currentTimeMillis(), direction, hex, bytes.size))
        }
    }

    fun plantSnapshot(): FirmwareVmPlantSnapshot = synchronized(lock) {
        val h = handle
        if (h == 0L) {
            FirmwareVmPlantSnapshot(false, 0f, 0f, 0f, 0f, 0L, lastError)
        } else {
            val arr = FirmwareVmNative.nativeGetPlant(h)
            if (arr != null && arr.size >= 5) {
                FirmwareVmPlantSnapshot(true, arr[0], arr[1], arr[2], arr[3], arr[4].toLong(), lastError)
            } else {
                FirmwareVmPlantSnapshot(true, 0f, 0f, 0f, 0f, 0L, lastError)
            }
        }
    }

    fun forceDisconnect() {
        val gen = activeGeneration
        if (gen <= 0L) return
        subscribed = false
        mainHandler.post {
            events?.onDisconnected(gen, "Virtual firmware fault: forced disconnect")
        }
    }

    override fun attach(events: VirtualGattEvents, trace: (WireTrace) -> Unit) {
        this.events = events
        this.traceSink = trace
    }

    private fun ensureBoardBooted(): Boolean {
        synchronized(lock) {
            if (handle != 0L) return true
            if (!FirmwareVmNative.available) {
                lastError = FirmwareVmNative.loadError ?: "Unicorn native library unavailable"
                return false
            }
            val fwFile = FirmwareVmStore.firmwareFile(context)
            if (!fwFile.isFile) {
                lastError = "No firmware .bin imported"
                return false
            }
            val fwBytes = fwFile.readBytes()
            val (eeprom, needsPresetBootstrap) = FirmwareVmStore.loadOrBuildInitialEeprom(context)
            val preset = FirmwareVmStore.preset(context)
            val callback = object : FirmwareVmTxCallback {
                override fun onTxFrame(frame: ByteArray) {
                    val copy = frame.copyOf()
                    recordWire("TX", copy)
                    if (dropIdle0x40 && copy.isNotEmpty() && (copy[0].toInt() and 0xFF) == 0x40) {
                        return
                    }
                    val gen = activeGeneration
                    if (!subscribed || gen <= 0L) return
                    val now = SystemClock.elapsedRealtime()
                    mainHandler.post {
                        traceSink?.invoke(WireTrace("rx", gen, null, KnownGatt.coffeeNotify.characteristic, copy.joinToString("") { "%02X".format(it.toInt() and 0xFF) }, copy.size, "vm"))
                        events?.onNotification(gen, KnownGatt.coffeeNotify, copy, now)
                    }
                }
            }
            val h = FirmwareVmNative.nativeCreate(
                fwBytes,
                eeprom,
                93.0f,
                125.0f,
                System.currentTimeMillis() / 1000L,
                callback,
            )
            if (h == 0L) {
                lastError = FirmwareVmNative.nativeLastError().ifBlank { "nativeCreate failed" }
                Log.e(TAG, "Failed to boot firmware VM: $lastError")
                return false
            }
            handle = h
            lastError = null
            FirmwareVmNative.nativeSetWaterTankOk(h, waterTankOk)

            // Let firmware settle 1s after boot and optionally apply clean factory defaults via real commands!
            FirmwareVmNative.nativeStepMs(h, 600)
            if (needsPresetBootstrap && preset != FirmwareVmPreset.BLANK_ALL_FF) {
                bootstrapPresetViaProtocol(h, preset)
                FirmwareVmNative.nativeReadEeprom(h)?.let { FirmwareVmStore.saveEeprom(context, it) }
            }

            closed = false
            val t = Thread({ runLoop() }, "HoyiFirmwareVmThread").apply { isDaemon = true }
            worker = t
            t.start()
            return true
        }
    }

    private fun bootstrapPresetViaProtocol(h: Long, preset: FirmwareVmPreset) {
        val hello = "BLE_CONNECTED\r\n".toByteArray(Charsets.US_ASCII)
        FirmwareVmNative.nativeFeedRx(h, hello)
        FirmwareVmNative.nativeStepMs(h, 80)
        val cmds = mutableListOf<ByteArray>(
            CoffeeCommands.setting(MachineSettingChange.RunMode(studio = true)).frame.toByteArray(),
            CoffeeCommands.setting(MachineSettingChange.WaterSupply(piped = false)).frame.toByteArray(),
            CoffeeCommands.setting(MachineSettingChange.BrewTemperature(93)).frame.toByteArray(),
            CoffeeCommands.setting(MachineSettingChange.SteamTemperature(125)).frame.toByteArray(),
            CoffeeCommands.setting(MachineSettingChange.StandbyDelay(30, 80)).frame.toByteArray(),
            CoffeeCommands.setting(MachineSettingChange.BrewHeating(true)).frame.toByteArray(),
            CoffeeCommands.setting(MachineSettingChange.SteamHeating(true)).frame.toByteArray(),
            CoffeeCommands.setting(MachineSettingChange.SleepScheduleEnabled(preset == FirmwareVmPreset.CONFIGURED_NORMAL)).frame.toByteArray(),
        )
        if (preset == FirmwareVmPreset.CONFIGURED_NORMAL) {
            val schedule = WeeklySleepSchedule(List(7) { idx ->
                WeeklySleepDay(idx in 1..5, SleepDay(23, 0, 7, 0))
            })
            CoffeeCommands.sleepSchedule(schedule).forEach { cmds += it.frame.toByteArray() }
        }
        for (cmd in cmds) {
            FirmwareVmNative.nativeFeedRx(h, cmd)
            FirmwareVmNative.nativeStepMs(h, 100)
        }
    }

    private fun runLoop() {
        var eepromSaveTicks = 0
        while (!closed) {
            val start = SystemClock.elapsedRealtime()
            val rc = synchronized(lock) {
                val h = handle
                if (h == 0L || closed) -2 else {
                    val r = FirmwareVmNative.nativeStepMs(h, 20)
                    eepromSaveTicks++
                    if (eepromSaveTicks >= 150) { // persist EEPROM every ~3s
                        eepromSaveTicks = 0
                        FirmwareVmNative.nativeReadEeprom(h)?.let { FirmwareVmStore.saveEeprom(context, it) }
                    }
                    r
                }
            }
            if (rc == -2) break
            if (rc != 0) {
                lastError = "Firmware VM step fault (rc=$rc)"
                Log.e(TAG, lastError!!)
                break
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            val sleepMs = (20L - elapsed).coerceAtLeast(2L)
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
        when (operation) {
            is GattOperation.Connect -> {
                activeGeneration = generation
                subscribed = false
                if (!ensureBoardBooted()) {
                    val reason = lastError ?: "Firmware VM boot failed"
                    mainHandler.post { events?.onComplete(generation, token, OperationResult.Failed(reason)) }
                    return true
                }
                synchronized(lock) {
                    if (handle != 0L) {
                        // Real BLE UART module emits BLE_CONNECTED on GATT link-up, well before 0x01 arrives.
                        val hello = "BLE_CONNECTED\r\n".toByteArray(Charsets.US_ASCII)
                        FirmwareVmNative.nativeFeedRx(handle, hello)
                        FirmwareVmNative.nativeStepMs(handle, 80)
                    }
                }
                mainHandler.postDelayed({
                    if (!closed && activeGeneration == generation) {
                        events?.onComplete(generation, token, OperationResult.Success())
                    }
                }, 40L)
                return true
            }
            is GattOperation.Discover -> {
                val chars = listOf(
                    CharacteristicInfo(KnownGatt.coffeeWrite, write = true, writeWithoutResponse = true, notify = false, indicate = false),
                    CharacteristicInfo(KnownGatt.coffeeNotify, write = false, writeWithoutResponse = false, notify = true, indicate = false),
                )
                mainHandler.postDelayed({
                    if (!closed && activeGeneration == generation) {
                        events?.onComplete(generation, token, OperationResult.Success(chars))
                    }
                }, 30L)
                return true
            }
            is GattOperation.RequestMtu -> {
                mainHandler.postDelayed({
                    if (!closed && activeGeneration == generation) {
                        events?.onComplete(generation, token, OperationResult.Success())
                    }
                }, 20L)
                return true
            }
            is GattOperation.Read -> {
                mainHandler.postDelayed({
                    if (!closed && activeGeneration == generation) {
                        events?.onComplete(generation, token, OperationResult.Success())
                    }
                }, 20L)
                return true
            }
            is GattOperation.Subscribe -> {
                subscribed = true
                mainHandler.postDelayed({
                    if (!closed && activeGeneration == generation) {
                        events?.onComplete(generation, token, OperationResult.Success())
                    }
                }, 30L)
                return true
            }
            is GattOperation.Write -> {
                val payload = operation.bytes
                recordWire("RX", payload)
                traceSink?.invoke(WireTrace("tx", generation, token, operation.endpoint.characteristic, payload.joinToString("") { "%02X".format(it.toInt() and 0xFF) }, payload.size, "vm"))
                if (failNextWrites) {
                    mainHandler.postDelayed({
                        events?.onComplete(generation, token, OperationResult.Failed("Virtual fault: injected write failure"))
                    }, 25L)
                    return true
                }
                if (!dropAllDownlinkWrites) {
                    synchronized(lock) {
                        if (handle != 0L) {
                            FirmwareVmNative.nativeFeedRx(handle, payload)
                        }
                    }
                }
                if (unknownNextWrites) {
                    mainHandler.postDelayed({
                        events?.onComplete(generation, token, OperationResult.Unknown("Virtual fault: injected unknown write outcome"))
                    }, 35L)
                    return true
                }
                mainHandler.postDelayed({
                    if (!closed && activeGeneration == generation) {
                        events?.onComplete(generation, token, OperationResult.Success())
                    }
                }, 20L)
                return true
            }
        }
    }

    override fun close(generation: Long) {
        if (activeGeneration == generation) {
            subscribed = false
        }
    }

    fun shutdown() {
        closed = true
        subscribed = false
        worker?.interrupt()
        worker?.let { runCatching { it.join(300) } }
        worker = null
        synchronized(lock) {
            if (handle != 0L) {
                FirmwareVmNative.nativeReadEeprom(handle)?.let { FirmwareVmStore.saveEeprom(context, it) }
                FirmwareVmNative.nativeDestroy(handle)
                handle = 0L
            }
        }
    }
}

internal class FirmwareVmScaleDriver(
    private val coffeeDriverProvider: () -> FirmwareVmCoffeeDriver?,
) : VirtualGattDriver {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var events: VirtualGattEvents? = null
    private var activeGeneration: Long = 0L
    private var subscribed: Boolean = false
    private var weightHundredths: Int = 0
    private var lastTickMs: Long = 0L

    private val ticker = object : Runnable {
        override fun run() {
            val gen = activeGeneration
            if (!subscribed || gen <= 0L) return
            val now = SystemClock.elapsedRealtime()
            val dtS = ((now - lastTickMs).coerceIn(10L, 500L)) / 1000f
            lastTickMs = now
            val flowMlS = coffeeDriverProvider()?.plantSnapshot()?.flowMlS ?: 0f
            val flowHundredths = (flowMlS * 100f).toInt().coerceAtLeast(0)
            weightHundredths += (flowMlS * dtS * 100f).toInt().coerceAtLeast(0)
            val frame = encodeBookooFrame(weightHundredths, flowHundredths, battery = 92)
            events?.onNotification(gen, KnownGatt.bookooNotify, frame, now)
            mainHandler.postDelayed(this, 100L)
        }
    }

    override fun attach(events: VirtualGattEvents, trace: (WireTrace) -> Unit) {
        this.events = events
    }

    override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
        when (operation) {
            is GattOperation.Connect -> {
                activeGeneration = generation
                subscribed = false
                mainHandler.postDelayed({ events?.onComplete(generation, token, OperationResult.Success()) }, 30L)
                return true
            }
            is GattOperation.Discover -> {
                val chars = listOf(
                    CharacteristicInfo(KnownGatt.bookooWrite, write = true, writeWithoutResponse = true, notify = false, indicate = false),
                    CharacteristicInfo(KnownGatt.bookooNotify, write = false, writeWithoutResponse = false, notify = true, indicate = false),
                )
                mainHandler.postDelayed({ events?.onComplete(generation, token, OperationResult.Success(chars)) }, 25L)
                return true
            }
            is GattOperation.RequestMtu -> {
                mainHandler.postDelayed({ events?.onComplete(generation, token, OperationResult.Success()) }, 20L)
                return true
            }
            is GattOperation.Read -> {
                mainHandler.postDelayed({ events?.onComplete(generation, token, OperationResult.Success()) }, 20L)
                return true
            }
            is GattOperation.Subscribe -> {
                subscribed = true
                lastTickMs = SystemClock.elapsedRealtime()
                mainHandler.removeCallbacks(ticker)
                mainHandler.postDelayed(ticker, 100L)
                mainHandler.postDelayed({ events?.onComplete(generation, token, OperationResult.Success()) }, 25L)
                return true
            }
            is GattOperation.Write -> {
                val tareBytes = BookooCodec.tare().frame.toByteArray()
                if (operation.bytes.contentEquals(tareBytes)) {
                    weightHundredths = 0
                }
                mainHandler.postDelayed({ events?.onComplete(generation, token, OperationResult.Success()) }, 20L)
                return true
            }
        }
    }

    override fun close(generation: Long) {
        if (activeGeneration == generation) {
            subscribed = false
            mainHandler.removeCallbacks(ticker)
        }
    }

    fun shutdown() {
        subscribed = false
        mainHandler.removeCallbacks(ticker)
    }

    private fun encodeBookooFrame(weightHundredths: Int, flowHundredths: Int, battery: Int): ByteArray {
        val b = ByteArray(20)
        b[0] = 0x03
        b[1] = 0x0B
        val wSign = if (weightHundredths < 0) 45 else 43 // '-' / '+'
        val wAbs = kotlin.math.abs(weightHundredths)
        b[6] = wSign.toByte()
        b[7] = ((wAbs shr 16) and 0xFF).toByte()
        b[8] = ((wAbs shr 8) and 0xFF).toByte()
        b[9] = (wAbs and 0xFF).toByte()
        val fSign = if (flowHundredths < 0) 45 else 43
        val fAbs = kotlin.math.abs(flowHundredths)
        b[10] = fSign.toByte()
        b[11] = ((fAbs shr 8) and 0xFF).toByte()
        b[12] = (fAbs and 0xFF).toByte()
        b[13] = battery.coerceIn(0, 100).toByte()
        var x = 0
        for (i in 0 until 19) x = x xor (b[i].toInt() and 0xFF)
        b[19] = x.toByte()
        return b
    }
}

internal object FirmwareVmSessionHolder {
    private val coffeeRef = AtomicReference<FirmwareVmCoffeeDriver?>(null)
    private val scaleRef = AtomicReference<FirmwareVmScaleDriver?>(null)
    private val activeFlag = AtomicBoolean(false)

    val coffeeDriver: FirmwareVmCoffeeDriver? get() = coffeeRef.get()
    val scaleDriver: FirmwareVmScaleDriver? get() = scaleRef.get()
    val running: Boolean get() = activeFlag.get()

    fun create(context: Context): Pair<FirmwareVmCoffeeDriver, FirmwareVmScaleDriver> {
        release()
        val coffee = FirmwareVmCoffeeDriver(context.applicationContext)
        val scale = FirmwareVmScaleDriver { coffeeRef.get() }
        coffeeRef.set(coffee)
        scaleRef.set(scale)
        activeFlag.set(true)
        return coffee to scale
    }

    fun release() {
        activeFlag.set(false)
        scaleRef.getAndSet(null)?.shutdown()
        coffeeRef.getAndSet(null)?.shutdown()
    }
}
