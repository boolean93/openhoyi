package io.openhoyi.protocol

import java.time.LocalDateTime
import kotlin.random.Random

private var checks = 0
private fun verify(value: Boolean) { checks++; check(value) { "Protocol check $checks failed" } }
private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun rejected(block: () -> Unit) { verify(runCatching(block).exceptionOrNull() is IllegalArgumentException) }
fun main() {
    val stored = StartParameters(true, false, 2, 7, 92, 70, false, 3,
        30, 90, 0, 0, 150, 8, 400, 0, 0)
    val candidate = StoredLeverRecipeFormat.candidate(stored).toByteArray()
    verify(candidate.contentEquals(hex("08825c0046031e5a0000009608019000000000d8")))
    verify(candidate.size == 20 && (candidate[0].toInt() and 255) == 8)
    verify((candidate[1].toInt() and 255) == 0x82)
    verify(candidate.fold(0) { a, b -> a xor (b.toInt() and 255) } == 0)
    verify(candidate.copyOfRange(2, 19).contentEquals(CoffeeCommands.start(stored).frame.toByteArray().copyOfRange(2, 19)))
    verify(StoredLeverRecipeFormat.candidate(stored.copy(slot = 1)) == StoredLeverRecipeFormat.candidate(stored))
    val flowCandidate = StoredLeverRecipeFormat.candidate(stored.copy(variableFlowLogic = true,
        firstSegmentFlowMode = true, segmentCount = 4)).toByteArray()
    verify((flowCandidate[1].toInt() and 255) == 0xC4)
    verify((flowCandidate[5].toInt() and 255) == 0x83)
    verify(flowCandidate.fold(0) { a, b -> a xor (b.toInt() and 255) } == 0)
    rejected { StoredLeverRecipeFormat.candidate(stored.copy(segmentCount = 5)) }
    rejected { StoredLeverRecipeFormat.candidate(stored.copy(maximumWaterMl = 65536)) }
    verify((StoredLeverRecipeFormat.candidate(stored.copy(pressureLogic = false)).toByteArray()[1].toInt() and 255) == 2)

    // 1.1.5 retains the 13-byte main Settings layout, including >=1.1.4 filter flags.
    val firmware115=(HoyiCodec.decode(hex("830115FD5C007D0F350019026A")) as DecodeResult.Valid).value as Settings
    verify(firmware115.firmwareInteger==0x115 && firmware115.firmwarePatch==5)
    verify(firmware115.brewTemperatureC==92 && firmware115.steamTemperatureC==125)
    verify(firmware115.cupCount==25 && firmware115.filterInstalled==true)
    verify(firmware115.brewHeating && firmware115.steamHeating)
    timemoreChecks()
    runFelicitaNotificationChecks()
    legacyLiveScaleChecks()
    targetWeightCapabilityChecks()
    // Legacy scale formats are offline candidates only. They must never feed the live stop policy.
    val acaiaPositive = LegacyScaleCandidateCodec.decode(LegacyScaleFamily.ACAIA,
        hex("EFDD0C08053930000002000000"))
    verify(acaiaPositive is DecodeResult.Valid && acaiaPositive.value.weightGrams == 123.45)
    val acaiaNegative = LegacyScaleCandidateCodec.decode(LegacyScaleFamily.ACAIA,
        hex("EFDD0C08053930000002020000"))
    verify(acaiaNegative is DecodeResult.Valid && acaiaNegative.value.weightGrams == -123.45)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.ACAIA, hex("EFDD0C08050039")) is DecodeResult.Invalid)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.ACAIA, hex("EFDD0000")) is DecodeResult.Unknown)
    val felicita = LegacyScaleCandidateCodec.decode(LegacyScaleFamily.FELICITA, hex("3039ABCD"))
    verify(felicita is DecodeResult.Valid && felicita.value.weightGrams == 123.45)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.FELICITA, hex("30")) is DecodeResult.Invalid)
    val difluid = LegacyScaleCandidateCodec.decode(LegacyScaleFamily.DIFLUID,
        hex("DFDF030000000003E8"))
    verify(difluid is DecodeResult.Valid && difluid.value.weightGrams == 100.0)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.DIFLUID,
        hex("DFDF01000101C1")) is DecodeResult.Unknown)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.DIFLUID, hex("DFDF03")) is DecodeResult.Invalid)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.DIFLUID,
        hex("DFDF030000800003E8")) is DecodeResult.Unknown)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.DIFLUID,
        hex("DFDF0300000000FFFF")) is DecodeResult.Unknown)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.ACAIA,
        hex("EFDD0C08053930000005000000")) is DecodeResult.Unknown)
    verify(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.ACAIA,
        hex("EFDD0C08063930000002000000")) is DecodeResult.Unknown)
    repeat(1_000) {
        val randomFrame = Random(it).nextBytes(it % 24)
        LegacyScaleFamily.entries.forEach { family ->
            LegacyScaleCandidateCodec.decode(family, randomFrame)
            checks++
        }
    }
    val original = hex("830113FD5C007D0F350019006E")
    val immutable = ByteFrame(original); original[0] = 0
    verify(immutable.hex() == "830113FD5C007D0F350019006E")
    immutable.toByteArray()[0] = 0; verify(immutable.toByteArray()[0].toInt() and 255 == 131)
    val settings = (HoyiCodec.decode(immutable.toByteArray()) as DecodeResult.Valid).value as Settings
    verify(settings.firmwareMajor == 1 && settings.firmwareMinor == 1 && settings.firmwarePatch == 3)
    verify(settings.flags == 253 && settings.brewTemperatureC == 92 && settings.cupCount == 25)
    val idle = (HoyiCodec.decode(hex("400024BF2F1C770B00000000000000190321AF")) as DecodeResult.Valid).value as IdleTelemetry
    verify(idle.brewTemperatureHundredthsC == 9407 && idle.steamTemperatureHundredthsC == 12060)
    verify(idle.brewPressureTenthsBar == 119 && idle.extraSensorRaw == 801)
    val alarmFrame = hex("400024BF2F1C770B00000000000000190321AF")
    alarmFrame[12] = 0x42
    alarmFrame[13] = 0x01
    verify(((HoyiCodec.decode(alarmFrame) as DecodeResult.Valid).value as IdleTelemetry).alarmBits == 0x4201)
    val extraction = (HoyiCodec.decode(hex("80080700000000052421325103")) as DecodeResult.Valid).value as ExtractionTelemetry
    verify(extraction.slotOrPhase == 7 && extraction.totalWaterTenthsMl == 5 && extraction.statusBits == 81 && extraction.valveOpen)
    val sleep = (HoyiCodec.decode(hex("8340FE0A00071E0A00071E0A00071E0A00071E3D")) as DecodeResult.Valid).value as SleepPart
    val sleepTail = (HoyiCodec.decode(hex("83800A00071E0A00071E0A00071E10")) as DecodeResult.Valid).value as SleepPart
    val weekly = WeeklySleepSchedule.fromReadback(sleep, sleepTail) ?: error("Known weekly schedule not decoded")
    verify(weekly.days.size == 7 && weekly.days.all { it.enabled && it.time == SleepDay(10, 0, 7, 30) })
    val scheduleOracle = object {}.javaClass.getResourceAsStream("/sleep_schedule_wire.tsv")
        ?: error("Missing legacy sleep schedule oracle")
    val scheduleLines = scheduleOracle.bufferedReader().use { it.readLines() }
    verify(scheduleLines.first() ==
        "# sleep-schedule-wire-v2\tsource-sha256=38ec384065ae2b3752c8d0ff6ed84aa62bed5f2330805ea56cc75d99baae594c")
    verify(scheduleLines.size == 4)
    scheduleLines.drop(1).forEach { line ->
        val parts = line.split('\t')
        verify(parts.size == 4)
        val days = when (parts[0]) {
            "all_enabled" -> List(7) { WeeklySleepDay(true, SleepDay(22, 15, 7, 30)) }
            "all_disabled" -> List(7) { WeeklySleepDay(false, SleepDay(0, 0, 0, 0)) }
            "distinct_days" -> List(7) { i ->
                WeeklySleepDay(i % 2 == 1, SleepDay(i + 1, i + 10, 12 + i, 40 + i))
            }
            else -> error("Unexpected schedule oracle case")
        }
        val frames = CoffeeCommands.sleepSchedule(WeeklySleepSchedule(days))
        verify(frames.size == 2 && frames[0].frame.hex() == parts[2] && frames[1].frame.hex() == parts[3])
    }
    // Firmware 1.1.4 0x09 (0x08010946) stores packet 1 into RAM[1..4] (Mon-Thu) and packet 2 into RAM[5,6,0] (Fri,Sat,Sun),
    // then 0x83 0x40/0x80 (0x0800FAAC) reads RAM[0..3] and RAM[4..6] back Sunday-first.
    run {
        val distinct = WeeklySleepSchedule(List(7) { i ->
            WeeklySleepDay(i % 2 == 0, SleepDay(i + 1, i + 10, 12 + i, 30 + i))
        })
        val frames = CoffeeCommands.sleepSchedule(distinct).map { it.frame.toByteArray() }
        val ramEnable = BooleanArray(7)
        val ramTime = Array(7) { ByteArray(4) }
        for (i in 0 until 4) {
            val base = 2 + i * 4
            ramEnable[i + 1] = (frames[0][base].toInt() and 0x80) != 0
            ramTime[i + 1] = byteArrayOf((frames[0][base].toInt() and 0x7F).toByte(), frames[0][base + 1], frames[0][base + 2], frames[0][base + 3])
        }
        for (i in 0 until 2) {
            val base = 2 + i * 4
            ramEnable[i + 5] = (frames[1][base].toInt() and 0x80) != 0
            ramTime[i + 5] = byteArrayOf((frames[1][base].toInt() and 0x7F).toByte(), frames[1][base + 1], frames[1][base + 2], frames[1][base + 3])
        }
        ramEnable[0] = (frames[1][10].toInt() and 0x80) != 0
        ramTime[0] = byteArrayOf((frames[1][10].toInt() and 0x7F).toByte(), frames[1][11], frames[1][12], frames[1][13])
        var bits = 0
        for (i in 0 until 7) bits = (bits or (if (ramEnable[i]) 1 else 0)) shl 1
        val firstRaw = ByteArray(20).apply {
            this[0] = 0x83.toByte(); this[1] = 0x40; this[2] = (bits and 0xFF).toByte()
            for (i in 0 until 4) System.arraycopy(ramTime[i], 0, this, 3 + i * 4, 4)
            this[19] = (0 until 19).fold(0) { acc, idx -> acc xor (this[idx].toInt() and 0xFF) }.toByte()
        }
        val secondRaw = ByteArray(15).apply {
            this[0] = 0x83.toByte(); this[1] = 0x80.toByte()
            for (i in 0 until 3) System.arraycopy(ramTime[i + 4], 0, this, 2 + i * 4, 4)
            this[14] = (0 until 14).fold(0) { acc, idx -> acc xor (this[idx].toInt() and 0xFF) }.toByte()
        }
        val decodedFirst = (HoyiCodec.decodeLive(firstRaw) as DecodeResult.Valid).value as SleepPart
        val decodedSecond = (HoyiCodec.decodeLive(secondRaw) as DecodeResult.Valid).value as SleepPart
        verify(WeeklySleepSchedule.fromReadback(decodedFirst, decodedSecond)?.days == distinct.days)
    }
    rejected { WeeklySleepSchedule(List(6) { WeeklySleepDay(true, SleepDay(10, 0, 7, 30)) }) }
    rejected { WeeklySleepSchedule(List(7) { WeeklySleepDay(true, SleepDay(24, 0, 7, 30)) }) }
    verify(sleep.enabledBits == 254 && sleep.firstDaySundayIndex == 0 && sleep.days[0] == SleepDay(10,0,7,30))
    verify((HoyiCodec.decode(hex("83800A00071E0A00071E0A00071E10")) as DecodeResult.Valid).value is SleepPart)
    val negative = hex("030B000000012D007A3A2D03424600C803010084")
    val sample = (BookooCodec.decode(negative) as DecodeResult.Valid).value
    verify(sample.weightHundredthsGram == -31290 && sample.deviceFlowHundredths == -834)
    verify(sample.weightSignRaw == 45 && sample.flowSignRaw == 45)
    negative[7] = 1; verify(BookooCodec.decode(negative) is DecodeResult.Invalid)
    verify(BookooCodec.decode(hex("FFFF")) is DecodeResult.Unknown)
    verify(HoyiCodec.decode(hex("AABBCC")) is DecodeResult.Unknown)
    // Tail resynchronization recovers concatenated truncated prefix + complete valid trailing frame.
    val resyncExtraction = HoyiCodec.decodeLiveResynchronized(hex("005c800808001f3d0382242915415c"))
    verify(resyncExtraction.resynchronized && (resyncExtraction.result as? DecodeResult.Valid)?.value is ExtractionTelemetry)
    val resyncExtVal = (resyncExtraction.result as DecodeResult.Valid).value as ExtractionTelemetry
    verify(resyncExtVal.elapsedSeconds == 31 && resyncExtVal.pressureTenthsBar == 61)
    verify(HoyiCodec.decodeLive(hex("005c800808001f3d0382242915415c")) is DecodeResult.Unknown)
    val resyncSettings = HoyiCodec.decodeLiveResynchronized(hex("005c8301133d5d0a7d000001db005c"))
    verify(resyncSettings.resynchronized && (resyncSettings.result as? DecodeResult.Valid)?.value is Settings)
    listOf("415c", "0b4004", "0000000024F20399BF", "005c8301133d5d0a7d000001db005d").forEach { bad ->
        val outcome = HoyiCodec.decodeLiveResynchronized(hex(bad))
        verify(!outcome.resynchronized && outcome.result is DecodeResult.Unknown)
    }
    val validFrames = listOf("830113FD5C007D0F350019006E", "400024BF2F1C770B00000000000000190321AF", "80080700000000052421325103", "8340FE0A00071E0A00071E0A00071E0A00071E3D", "83800A00071E0A00071E0A00071E10")
    validFrames.forEach { h -> val b=hex(h); for(n in 0 until b.size) verify(HoyiCodec.decode(b.copyOf(n)) is DecodeResult.Invalid) }
    for(n in 0 until 20) verify(BookooCodec.decode(hex("030B000000012D007A3A2D03424600C803010084").copyOf(n)) is DecodeResult.Invalid)
    val random=Random(817)
    repeat(2000) { val b=random.nextBytes(random.nextInt(0,65)); HoyiCodec.decode(b); BookooCodec.decode(b); checks++ }
    val starts = listOf(
        StartParameters(false,false,2,7,91,108,false,0,90,65,0,0,350,22,170,0,0) to "02175B006C005A410000015E1600AA00000000DA",
        StartParameters(true,true,3,7,92,70,false,0,20,38,20,0,160,5,400,140,0) to "02DF5C0046001426140000A0050190008C000059",
        StartParameters(true,true,3,7,92,136,false,0,20,35,18,0,150,5,400,130,0) to "02DF5C00880014231200009605019000820000AC")
    starts.forEach { (p,h) -> verify(CoffeeCommands.start(p).frame.hex()==h) }
    verify(CoffeeCommands.stop(7).frame.hex()=="0200070000")
    verify(CoffeeCommands.stop(1).frame.hex()=="0200010000")
    verify(CoffeeCommands.stop(5).frame.hex()=="0200050000")
    for(slot in listOf(-1,0,6,8)) verify(runCatching { CoffeeCommands.stop(slot) }.isFailure)
    verify(CoffeeCommands.brewTemperature(92).frame.hex()=="0402005C00")
    verify(CoffeeCommands.brewHeating(false).frame.hex()=="0C02000000")
    verify(CoffeeCommands.brewHeating(true).frame.hex()=="0C02000100")
    verify(CoffeeCommands.setting(MachineSettingChange.BrewTemperature(92)).frame.hex()=="0402005C00")
    verify(CoffeeCommands.setting(MachineSettingChange.BrewCompensation(5)).frame.hex()=="0502003200")
    verify(CoffeeCommands.setting(MachineSettingChange.SteamTemperature(125)).frame.hex()=="0602007D00")
    verify(CoffeeCommands.setting(MachineSettingChange.BrewHeating(true)).frame.hex()=="0C02000100")
    verify(CoffeeCommands.setting(MachineSettingChange.SteamHeating(false)).frame.hex()=="0D02000000")
    verify(CoffeeCommands.setting(MachineSettingChange.Light(true)).frame.hex()=="0E02000100")
    verify(CoffeeCommands.setting(MachineSettingChange.LeverMode(false,false)).frame.hex()=="0302000000")
    verify(CoffeeCommands.setting(MachineSettingChange.LeverMode(true,false)).frame.hex()=="0302010000")
    verify(CoffeeCommands.setting(MachineSettingChange.LeverMode(true,true)).frame.hex()=="0302010100")
    verify(CoffeeCommands.setting(MachineSettingChange.StandbyDelay(15, 92)).frame.hex()=="1402015C00")
    verify(CoffeeCommands.setting(MachineSettingChange.StandbyDelay(120, 92)).frame.hex()=="1402045C00")
    verify(CoffeeCommands.setting(MachineSettingChange.StandbyTemperature(70, 15)).frame.hex()=="1402014600")
    verify(CoffeeCommands.setting(MachineSettingChange.SleepScheduleEnabled(true)).frame.hex()=="1502000100")
    verify(CoffeeCommands.setting(MachineSettingChange.SleepScheduleEnabled(false)).frame.hex()=="1502000000")
    verify(CoffeeCommands.setting(MachineSettingChange.WaterSupply(piped = false)).frame.hex()=="1002000000")
    verify(CoffeeCommands.setting(MachineSettingChange.WaterSupply(piped = true)).frame.hex()=="1002000100")
    verify(CoffeeCommands.setting(MachineSettingChange.RunMode(studio = false)).frame.hex()=="0F02000000")
    verify(CoffeeCommands.setting(MachineSettingChange.RunMode(studio = true)).frame.hex()=="0F02000100")
    verify(CoffeeCommands.brewWait(92).frame.hex()=="1102005C00")
    verify(CoffeeCommands.brewWait(0).frame.hex()=="1102000000")
    rejected { CoffeeCommands.brewWait(74) }
    val brewWaitOracle = object {}.javaClass.getResourceAsStream("/brew_wait_wire.tsv")
        ?: error("Missing brew wait oracle")
    val brewWaitLines = brewWaitOracle.bufferedReader().use { it.readLines() }
    verify(brewWaitLines.first() ==
        "# brew-wait-wire-v1\tsource-sha256=b55c8b125d272fcb04e81a9b968dfa193202d94bbd1f1f245bacb33896164037")
    verify(brewWaitLines.size == 33)
    brewWaitLines.drop(1).forEach { line ->
        val parts = line.split('\t')
        verify(parts.size == 2)
        verify(CoffeeCommands.brewWait(parts[0].toInt()).frame.hex() == parts[1])
    }
    rejected { MachineSettingChange.StandbyDelay(45, 92) }
    rejected { MachineSettingChange.StandbyDelay(15, 101) }
    rejected { MachineSettingChange.StandbyDelay(15, 256) }
    rejected { MachineSettingChange.StandbyTemperature(-1, 15) }
    rejected { MachineSettingChange.StandbyTemperature(101, 15) }
    rejected { MachineSettingChange.StandbyTemperature(70, 45) }
    verify(CoffeeCommands.setting(MachineSettingChange.LeverMode(false,true)).frame.hex()=="0302000100")
    rejected { MachineSettingChange.BrewTemperature(74) }
    rejected { MachineSettingChange.BrewCompensation(-1) }
    rejected { MachineSettingChange.BrewCompensation(6) }
    rejected { MachineSettingChange.SteamTemperature(146) }
    val settingOracle = object {}.javaClass.getResourceAsStream("/machine_settings_wire.tsv")
        ?: error("Missing legacy setting oracle")
    val settingLines = settingOracle.bufferedReader().use { it.readLines() }
    verify(settingLines.first() ==
        "# machine-setting-wire-v1\tsource-sha256=b55c8b125d272fcb04e81a9b968dfa193202d94bbd1f1f245bacb33896164037")
    verify(settingLines.size == 594)
    settingLines.drop(1).forEach { line ->
        val parts = line.split('\t')
        verify(parts.size == 3)
        val value = parts[1].toInt()
        val change = when (parts[0]) {
            "brew" -> MachineSettingChange.BrewTemperature(value)
            "brew_comp" -> MachineSettingChange.BrewCompensation(value / 10)
            "steam" -> MachineSettingChange.SteamTemperature(value)
            "brew_heat" -> MachineSettingChange.BrewHeating(value == 1)
            "steam_heat" -> MachineSettingChange.SteamHeating(value == 1)
            "light" -> MachineSettingChange.Light(value == 1)
            "lever" -> MachineSettingChange.LeverMode(value >= 10, value % 10 == 1)
            "standby" -> MachineSettingChange.StandbyDelay(listOf(0, 15, 30, 60, 120)[value / 256], value % 256)
            "sleep_enabled" -> MachineSettingChange.SleepScheduleEnabled(value == 1)
            "water_supply" -> MachineSettingChange.WaterSupply(value == 1)
            "run_mode" -> MachineSettingChange.RunMode(value == 1)
            else -> error("Unknown setting oracle kind")
        }
        verify(CoffeeCommands.setting(change).frame.hex() == parts[2])
        if (parts[0] == "standby") verify(CoffeeCommands.setting(
            MachineSettingChange.StandbyTemperature(value % 256,
                listOf(0, 15, 30, 60, 120)[value / 256])).frame.hex() == parts[2])
    }
    verify(CoffeeCommands.sleepNow().frame.hex()=="2001A5A521")
    verify(CoffeeCommands.resetCupCount().frame.hex()=="0A01A5A500")
    val cupResetOracle = object {}.javaClass.getResourceAsStream("/cup_reset_wire.tsv")
        ?: error("Missing legacy cup reset oracle")
    val cupResetLines = cupResetOracle.bufferedReader().use { it.readLines() }
    verify(cupResetLines.first() ==
        "# cup-reset-wire-v1\tsource-sha256=b55c8b125d272fcb04e81a9b968dfa193202d94bbd1f1f245bacb33896164037")
    verify(cupResetLines.size == 2 && cupResetLines[1] == CoffeeCommands.resetCupCount().frame.hex())
    val auth=CoffeeCommands.authenticate(LocalDateTime.of(2026,9,20,12,30,5),"123456")
    verify(auth.frame.toByteArray().size == 15 && !auth.toString().contains("123456") && !auth.frame.toString().contains("313233343536"))
    verify(auth.frame.hex() == "010C1A09140C1E050102030405061A")
    verify(auth.frame.toByteArray().fold(0){a,b->a xor (b.toInt() and 255)}==0)
    rejected { CoffeeCommands.authenticate(LocalDateTime.now(),"12abc6") }; rejected { CoffeeCommands.authenticate(LocalDateTime.now(),"12345") }
    rejected { CoffeeCommands.brewTemperature(-1) }; rejected { CoffeeCommands.brewTemperature(256) }
    listOf(0,1,74,106,255).forEach { value -> rejected { CoffeeCommands.brewTemperature(value) } }
    verify(CoffeeCommands.brewTemperature(75).frame.hex()=="0402004B00")
    verify(CoffeeCommands.brewTemperature(105).frame.hex()=="0402006900")
    rejected { CoffeeCommands.start(starts[0].first.copy(maximumWaterMl=65536)) }
    rejected { CoffeeCommands.start(starts[0].first.copy(segmentCount=5)) }
    verify(BookooCodec.initializationCommands().map { it.frame.hex() } == listOf("030A02000308","030A0300141E","030A08010000"))
    verify(BookooCodec.initializationCommands().map { it.delayMs } == listOf(500L,1000L,2000L))
    verify(BookooCodec.tare().frame.hex()=="030A01000008")
    val replay = object {}.javaClass.getResourceAsStream("/notifications.tsv") ?: error("Missing fixtures")
    var frames=0
    replay.bufferedReader().useLines { lines -> lines.filter { !it.startsWith("#") }.forEach { line ->
        val p=line.split('\t'); val result=if(p[3]=="coffee") HoyiCodec.decode(hex(p[4])) else BookooCodec.decode(hex(p[4])); verify(result is DecodeResult.Valid); frames++
    } }
    verify(frames==32856)
    verifyHotSwitchFramePolicy()
    println("protocol-core: $checks checks passed; $frames captured notifications replayed")
}
