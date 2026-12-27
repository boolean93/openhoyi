package io.openhoyi.mobile

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts

/** Mock-only control console for the on-device Unicorn STM32F103 firmware VM. */
class FirmwareVmActivity : ThemedActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private var serviceBound = false
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = render()
        override fun onServiceDisconnected(name: ComponentName?) = render()
    }
    private lateinit var statusView: TextView
    private lateinit var plantView: TextView
    private lateinit var presetView: TextView
    private lateinit var wireView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var tankBtn: Button
    private lateinit var drop40Btn: Button
    private lateinit var dropDownlinkBtn: Button
    private lateinit var failWriteBtn: Button
    private lateinit var unknownWriteBtn: Button

    private val importFirmware = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("无法读取文件")
            require(bytes.size >= 0x1000) { "文件过小（${bytes.size} 字节）" }
            FirmwareVmStore.saveFirmware(this, bytes)
            Toast.makeText(this, "已导入固件 (${bytes.size} 字节)", Toast.LENGTH_SHORT).show()
            render()
        }.onFailure { err ->
            Toast.makeText(this, "导入失败: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private val refreshTick = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val visual = SettingsVisualStyle(this)
        val style = visual.palette

        val root = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(style.page)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "firmware-vm/root"
            setPadding(style.dp(20), style.dp(20), style.dp(20), style.dp(28))
        }
        fun addBlock(parent: LinearLayout, view: View, topDp: Int = 0) {
            parent.addView(view, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = style.dp(topDp) })
        }
        fun addInline(parent: LinearLayout, view: View, startDp: Int = 0) {
            parent.addView(view, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = style.dp(startDp) })
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = "firmware-vm/header"
        }
        val backBtn = visual.action(Button(this).apply {
            text = "返回"
            setOnClickListener { finish() }
        }, outline = true)
        addInline(header, backBtn)
        addInline(header, style.text("咖啡机固件虚拟机（Unicorn STM32F103）", TaskProductVisualStyle.section), 14)
        addBlock(body, header)

        val statusCard = card(style)
        statusView = style.text("", TaskProductVisualStyle.body)
        plantView = style.text("", TaskProductVisualStyle.auxiliary, secondary = true)
        presetView = style.text("", TaskProductVisualStyle.auxiliary, secondary = true)
        addBlock(statusCard, statusView)
        addBlock(statusCard, plantView, 6)
        addBlock(statusCard, presetView, 4)
        addBlock(body, statusCard, 12)

        val actionsCard = card(style)
        val importBtn = visual.action(Button(this).apply {
            text = "导入固件 .bin"
            setOnClickListener { importFirmware.launch(arrayOf("application/octet-stream", "*/*")) }
        }, outline = true)
        toggleBtn = visual.action(Button(this).apply {
            text = "开启固件虚拟机"
            setOnClickListener { toggleVm() }
        })
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = "firmware-vm/actions"
        }
        addInline(row1, importBtn)
        addInline(row1, toggleBtn, 12)
        addBlock(actionsCard, row1)
        addBlock(body, actionsCard, 12)

        val presetCard = card(style)
        addBlock(presetCard, style.text("EEPROM 预设（切换后自动重启虚拟机）", TaskProductVisualStyle.action))
        for (preset in FirmwareVmPreset.entries) {
            val btn = visual.action(Button(this).apply {
                text = preset.label
                setOnClickListener {
                    FirmwareVmStore.setPreset(this@FirmwareVmActivity, preset)
                    if (MockFirmwareVm.isActive(this@FirmwareVmActivity)) {
                        restartMobileService()
                    }
                    Toast.makeText(this@FirmwareVmActivity, "已切换预设并重置 EEPROM", Toast.LENGTH_SHORT).show()
                    render()
                }
            }, outline = true)
            addBlock(presetCard, btn, 8)
        }
        addBlock(body, presetCard, 12)

        val faultCard = card(style)
        addBlock(faultCard, style.text("实时硬件 / 协议故障注入", TaskProductVisualStyle.action))
        tankBtn = visual.action(Button(this).apply {
            setOnClickListener {
                val d = FirmwareVmSessionHolder.coffeeDriver ?: return@setOnClickListener
                d.waterTankOk = !d.waterTankOk
                render()
            }
        }, outline = true)
        drop40Btn = visual.action(Button(this).apply {
            setOnClickListener {
                val d = FirmwareVmSessionHolder.coffeeDriver ?: return@setOnClickListener
                d.dropIdle0x40 = !d.dropIdle0x40
                render()
            }
        }, outline = true)
        dropDownlinkBtn = visual.action(Button(this).apply {
            setOnClickListener {
                val d = FirmwareVmSessionHolder.coffeeDriver ?: return@setOnClickListener
                d.dropAllDownlinkWrites = !d.dropAllDownlinkWrites
                render()
            }
        }, outline = true)
        val truncatedBtn = visual.action(Button(this).apply {
            text = "注入 9B 残缺包（触发哨兵探测）"
            setOnClickListener {
                FirmwareVmSessionHolder.coffeeDriver?.injectTruncatedIdleFrame()
                Toast.makeText(this@FirmwareVmActivity, "已注入 9B 残缺帧", Toast.LENGTH_SHORT).show()
            }
        }, outline = true)
        failWriteBtn = visual.action(Button(this).apply {
            setOnClickListener {
                val d = FirmwareVmSessionHolder.coffeeDriver ?: return@setOnClickListener
                d.failNextWrites = !d.failNextWrites
                if (d.failNextWrites) d.unknownNextWrites = false
                render()
            }
        }, outline = true)
        unknownWriteBtn = visual.action(Button(this).apply {
            setOnClickListener {
                val d = FirmwareVmSessionHolder.coffeeDriver ?: return@setOnClickListener
                d.unknownNextWrites = !d.unknownNextWrites
                if (d.unknownNextWrites) d.failNextWrites = false
                render()
            }
        }, outline = true)
        val disconnectBtn = visual.action(Button(this).apply {
            text = "立即模拟 BLE 断连"
            setOnClickListener {
                FirmwareVmSessionHolder.coffeeDriver?.forceDisconnect()
                Toast.makeText(this@FirmwareVmActivity, "已触发虚拟断连", Toast.LENGTH_SHORT).show()
            }
        }, outline = true)
        addBlock(faultCard, tankBtn, 8)
        addBlock(faultCard, drop40Btn, 8)
        addBlock(faultCard, dropDownlinkBtn, 8)
        addBlock(faultCard, truncatedBtn, 8)
        addBlock(faultCard, failWriteBtn, 8)
        addBlock(faultCard, unknownWriteBtn, 8)
        addBlock(faultCard, disconnectBtn, 8)
        addBlock(body, faultCard, 12)

        val wireCard = card(style)
        addBlock(wireCard, style.text("实时 UART/BLE 字节帧（最新 25 条）", TaskProductVisualStyle.action))
        wireView = style.text("", TaskProductVisualStyle.auxiliary, secondary = true).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        addBlock(wireCard, wireView, 8)
        addBlock(body, wireCard, 12)

        root.addView(body, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
        ))
        setContentView(root)
        render()
    }

    private fun card(style: TaskProductVisualStyle): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        tag = "firmware-vm/card"
        background = style.shape(style.surface, radius = 12)
        setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, MobileService::class.java)
        startService(intent)
        if (!serviceBound) {
            serviceBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
        handler.post(refreshTick)
    }

    override fun onStop() {
        handler.removeCallbacks(refreshTick)
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        super.onStop()
    }

    private fun toggleVm() {
        if (!FirmwareVmNative.available) {
            Toast.makeText(this, "当前设备不支持 libunicorn.so: ${FirmwareVmNative.loadError}", Toast.LENGTH_LONG).show()
            return
        }
        if (!FirmwareVmStore.hasFirmware(this)) {
            Toast.makeText(this, "请先导入固件 .bin 文件", Toast.LENGTH_SHORT).show()
            return
        }
        val next = !FirmwareVmStore.isEnabled(this)
        FirmwareVmStore.setEnabled(this, next)
        restartMobileService()
        Toast.makeText(
            this,
            if (next) "已切换为真实协议栈 + 固件虚拟机模式" else "已切回普通 UI Mock 模式",
            Toast.LENGTH_SHORT,
        ).show()
        render()
    }

    private fun restartMobileService() {
        stopService(Intent(this, MobileService::class.java))
        FirmwareVmSessionHolder.release()
        handler.postDelayed({
            startService(Intent(this, MobileService::class.java))
            render()
        }, 250L)
    }

    private fun render() {
        val nativeStatus = if (FirmwareVmNative.available) "Unicorn 2.1.4 ARM64 就绪" else "原生库不可用 (${FirmwareVmNative.loadError})"
        val fwSize = FirmwareVmStore.firmwareSize(this)
        val fwStatus = if (fwSize > 0L) "已加载 firmware.bin (${fwSize} B)" else "未导入固件 .bin"
        val enabled = FirmwareVmStore.isEnabled(this)
        val active = MockFirmwareVm.isActive(this)
        statusView.text = "引擎：$nativeStatus\n镜像：$fwStatus\n模式：${if (active) "固件虚拟机（真协议栈）" else if (enabled) "待导入固件" else "普通 UI Mock"}"

        val driver = FirmwareVmSessionHolder.coffeeDriver
        val plant = driver?.plantSnapshot()
        plantView.text = if (plant != null && plant.running) {
            "物理仿真：冲泡 %.1f°C · 蒸汽 %.1f°C · 压力 %.1f bar · 流速 %.1f ml/s · 虚拟时长 %.1fs%s".format(
                plant.brewTempC,
                plant.steamTempC,
                plant.brewPressureBar,
                plant.flowMlS,
                plant.virtualMs / 1000.0,
                plant.lastError?.let { "\n错误：$it" } ?: "",
            )
        } else {
            "物理仿真：未启动${plant?.lastError?.let { "（$it）" } ?: ""}"
        }
        presetView.text = "当前 EEPROM 预设：${FirmwareVmStore.preset(this).label}"

        toggleBtn.text = if (enabled) "关闭虚拟机（回 UI Mock）" else "开启固件虚拟机"
        toggleBtn.isEnabled = FirmwareVmNative.available && fwSize > 0L

        val hasDriver = driver != null
        tankBtn.isEnabled = hasDriver
        drop40Btn.isEnabled = hasDriver
        dropDownlinkBtn.isEnabled = hasDriver
        failWriteBtn.isEnabled = hasDriver
        unknownWriteBtn.isEnabled = hasDriver
        tankBtn.text = if (driver?.waterTankOk != false) "水箱引脚 PC11：有水（点击注入缺水 C11）" else "水箱引脚 PC11：缺水 C11（点击恢复）"
        drop40Btn.text = if (driver?.dropIdle0x40 == true) "丢弃 0x40 待机帧：已开启（点击恢复）" else "丢弃 0x40 待机帧：关闭"
        dropDownlinkBtn.text = if (driver?.dropAllDownlinkWrites == true) "蓝牙下行黑洞（回 status=0 不送 MCU）：已开启" else "蓝牙下行黑洞（回 status=0 不送 MCU）：关闭"
        failWriteBtn.text = if (driver?.failNextWrites == true) "写入返回 Failed：已开启（点击关闭）" else "写入返回 Failed：关闭"
        unknownWriteBtn.text = if (driver?.unknownNextWrites == true) "写入返回 Unknown：已开启（点击关闭）" else "写入返回 Unknown：关闭"

        val entries = driver?.recentWireEntries().orEmpty().takeLast(25).reversed()
        wireView.text = if (entries.isEmpty()) {
            "暂无字节帧（开启虚拟机后返回首页或等待 1 秒）"
        } else {
            entries.joinToString("\n") { e ->
                val sec = (e.timestampMs / 1000L) % 1000L
                val ms = e.timestampMs % 1000L
                "[%03d.%03d] %s (%2dB) %s".format(sec, ms, e.direction, e.size, e.hex)
            }
        }
        wireView.visibility = View.VISIBLE
    }
}
