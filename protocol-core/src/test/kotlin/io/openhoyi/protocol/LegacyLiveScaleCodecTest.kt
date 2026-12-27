package io.openhoyi.protocol

/** Minimal documented wire cases, not BLE/device/control acceptance. Lead hooks this into checks. */
fun legacyLiveScaleChecks() {
    fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    fun acaia(type: Int, payload: ByteArray): ByteArray {
        val sums = IntArray(2)
        payload.forEachIndexed { i, b -> sums[i % 2] = (sums[i % 2] + (b.toInt() and 255)) % 256 }
        return byteArrayOf(0xEF.toByte(), 0xDD.toByte(), type.toByte()) + payload + byteArrayOf(sums[0].toByte(), sums[1].toByte())
    }
    fun aWeight(value: Int, decimals: Int = 2, negative: Boolean = false): ByteArray =
        acaia(12, byteArrayOf(8, 5, value.toByte(), (value shr 8).toByte(), 0, 0,
            decimals.toByte(), if (negative) 2 else 0))
    fun dFrame(function: Int, cmd: Int, payload: ByteArray): ByteArray {
        val body = byteArrayOf(0xDF.toByte(), 0xDF.toByte(), function.toByte(), cmd.toByte(), payload.size.toByte()) + payload
        return body + byteArrayOf(body.fold(0) { sum, b -> (sum + (b.toInt() and 255)) % 256 }.toByte())
    }
    fun dWeight(value: Int) = dFrame(3, 0, ByteArray(4) { (value ushr (24 - it * 8)).toByte() } + ByteArray(9))
    fun aRead(b: ByteArray): AcaiaMessage {
        val result = AcaiaCodec.decode(b)
        check(result is DecodeResult.Valid) { "Expected Acaia message: $result" }
        return result.value
    }
    fun dRead(b: ByteArray): DiFluidWeight {
        val result = DiFluidCodec.decode(b)
        check(result is DecodeResult.Valid) { "Expected DiFluid message: $result" }
        return result.value as DiFluidWeight
    }
    check(AcaiaCodec.identify(AcaiaVariant.A).frame.hex() == "EFDD0B" + "2D".repeat(15) + "683B")
    check(AcaiaCodec.identify(AcaiaVariant.AP).frame.hex() == "EFDD0B3031323334353637383930313233349A6D")
    check(AcaiaCodec.subscribe(AcaiaVariant.A).frame.hex() == "EFDD0C0900010102020503041506")
    check(AcaiaCodec.subscribe(AcaiaVariant.AP).frame.hex() == "EFDD0C0900010102020103041106")
    check(AcaiaCodec.heartbeat().frame.hex() == "EFDD0002000200")
    check(AcaiaCodec.getSettings().frame.hex() == "EFDD06" + "00".repeat(16) + "0000")
    check(AcaiaCodec.tare().frame.hex() == "EFDD04" + "00".repeat(15) + "0400")
    check(AcaiaCodec.tarePyxis().frame.hex() == "EFDD04000000")
    check(DiFluidCodec.subscribe().frame.hex() == "DFDF01000101C1")
    check(DiFluidCodec.setGrams().frame.hex() == "DFDF01040100C4")
    check(DiFluidCodec.readUnit().frame.hex() == "DFDF010400C3")
    check(DiFluidCodec.readDeviceStatus().frame.hex() == "DFDF030500C6")
    check(DiFluidCodec.tare().frame.hex() == "DFDF03020101C5")
    check(FelicitaLiveCodec.tare().frame.hex() == "54")

    val zeroFrame = hex("EFDD0C08050000000002000A05")
    for (split in 1 until zeroFrame.size) {
        val decoder = AcaiaStreamDecoder()
        check(decoder.feed(zeroFrame.copyOf(split)).isEmpty())
        check(decoder.feed(zeroFrame.copyOfRange(split, zeroFrame.size)).single() is DecodeResult.Valid)
    }
    for (restartSplit in listOf(1, 6, zeroFrame.size)) {
        val decoder = AcaiaStreamDecoder()
        check(decoder.feed(zeroFrame.copyOf(6)).isEmpty())
        val results = decoder.feed(zeroFrame.copyOf(restartSplit)) +
            decoder.feed(zeroFrame.copyOfRange(restartSplit, zeroFrame.size))
        check(results.size == 1 && results.single() is DecodeResult.Valid)
    }
    val embeddedHeader = hex("EFDD0C0805EFDD00000200F9E2")
    val embeddedDecoder = AcaiaStreamDecoder()
    check(embeddedDecoder.feed(embeddedHeader.copyOf(5)).isEmpty())
    check(embeddedDecoder.feed(embeddedHeader.copyOfRange(5,embeddedHeader.size)).single() is DecodeResult.Valid)
    // User diagnostic notification boundaries, 2026-11-12. The first notification
    // ends with an abandoned six-byte sensor prefix; the next starts a full new frame.
    val responseAndPartial=hex("dfdf03020103c7dfdf03020101c5dfdf03000dff")
    val restartedZero=hex("dfdf03000d00000000000000000015c2e6008b")
    var resyncs=0
    val restartStream=DiFluidStreamDecoder { resyncs++ }
    check(restartStream.feed(responseAndPartial).all { it is DecodeResult.Unknown })
    val restartResult=restartStream.feed(restartedZero)
    check(resyncs==1)
    check(restartResult.size==1 && (restartResult.single() as DecodeResult.Valid).value is DiFluidWeight)
    check(((restartResult.single() as DecodeResult.Valid).value as DiFluidWeight).hundredths==0)
    for(split in 1 until restartedZero.size) {
        val stream=DiFluidStreamDecoder()
        check(stream.feed(restartedZero.copyOfRange(0,split)).isEmpty())
        val output=stream.feed(restartedZero.copyOfRange(split,restartedZero.size))
        check(output.size==1 && (output.single() as DecodeResult.Valid).value is DiFluidWeight)
    }
    // A new boundary is not sufficient without a valid checksum.
    val badZero=restartedZero.copyOf().apply {this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte()}
    val badStream=DiFluidStreamDecoder();badStream.feed(responseAndPartial)
    check(badStream.feed(badZero).any {it is DecodeResult.Invalid})
    check(DiFluidStreamDecoder().feed(badZero+restartedZero).any {it is DecodeResult.Invalid})
    // Valid original continuation wins, even if a payload begins with a complete frame.
    val nested=dFrame(9,9,restartedZero)
    val nestedStream=DiFluidStreamDecoder();check(nestedStream.feed(nested.copyOfRange(0,5)).isEmpty())
    val nestedResult=nestedStream.feed(nested.copyOfRange(5,nested.size))
    check(nestedResult.size==1 && nestedResult.single() is DecodeResult.Unknown)
    val invalidSemantic=dFrame(3,0,restartedZero)
    val semanticStream=DiFluidStreamDecoder();semanticStream.feed(invalidSemantic.copyOfRange(0,5))
    check(semanticStream.feed(invalidSemantic.copyOfRange(5,invalidSemantic.size)).any {it is DecodeResult.Invalid})
    val positive = hex("EFDD0C08053930000002004335")
    val negative = hex("EFDD0C08053930000002024337")
    // Constructed fixture, not a scale capture: length=12, weight=23.2 in the current unit,
    // then timer type=7 with three data bytes. The session separately confirms grams.
    val withTimer = hex("EFDD0C0C05E80000000100070005030108")
    val timerPayload = byteArrayOf(12, 5, 0xE8.toByte(), 0, 0, 0, 1, 0, 7, 0, 5, 3)
    check(acaia(12, timerPayload).contentEquals(withTimer)) // Independent golden checksum.
    check((aRead(withTimer) as AcaiaWeight).hundredths == 2320)
    check(AcaiaCodec.decode(acaia(12, timerPayload.copyOf().apply { this[8] = 6 })) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(acaia(12, timerPayload.copyOf(11).apply { this[0] = 11 })) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(withTimer.copyOf(16)) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(withTimer.copyOf().apply { this[lastIndex] = 0 }) is DecodeResult.Invalid)
    check((aRead(positive) as AcaiaWeight).let {
        it.rawMagnitude == 12345 && it.decimalPlaces == 2 && !it.negative && it.hundredths == 12345
    })
    check((aRead(negative) as AcaiaWeight).hundredths == -12345)
    check((aRead(aWeight(65535, 1)) as AcaiaWeight).hundredths == 655350)
    check((aRead(aWeight(12345, 3)) as AcaiaWeight).hundredths == 1235)
    check((aRead(aWeight(12350, 4, true)) as AcaiaWeight).hundredths == -124)
    check((aRead(aWeight(4, 3, true)) as AcaiaWeight).hundredths == 0)
    val grams = hex("EFDD08035A02055A")
    check((aRead(grams) as AcaiaUnit).let { it.unit == 2 && it.batteryPercent == 90 })
    check((aRead(acaia(8, byteArrayOf(3, 90, 5))) as AcaiaUnit).let { it.unit == 5 && it.batteryPercent == 90 })
    check((aRead(acaia(8, byteArrayOf(3, 90, 9))) as AcaiaUnit).let { it.unit == 9 && it.batteryPercent == 90 }) // Revoke old unit trust.
    // Status 0x08 battery: mask bit7 (timer running), reject 0xFF and values > 100.
    check((aRead(acaia(8, byteArrayOf(3, 0x80.toByte(), 2))) as AcaiaUnit).let { it.unit == 2 && it.batteryPercent == 0 })
    check((aRead(acaia(8, byteArrayOf(3, (0x80 or 96).toByte(), 2))) as AcaiaUnit).let { it.unit == 2 && it.batteryPercent == 96 })
    check((aRead(acaia(8, byteArrayOf(3, (0x80 or 100).toByte(), 2))) as AcaiaUnit).let { it.unit == 2 && it.batteryPercent == 100 })
    check((aRead(acaia(8, byteArrayOf(3, 0xFF.toByte(), 2))) as AcaiaUnit).let { it.unit == 2 && it.batteryPercent == null })
    check((aRead(acaia(8, byteArrayOf(3, 101, 2))) as AcaiaUnit).let { it.unit == 2 && it.batteryPercent == null })
    check((aRead(acaia(8, byteArrayOf(3, (0x80 or 101).toByte(), 2))) as AcaiaUnit).let { it.unit == 2 && it.batteryPercent == null })
    check(AcaiaCodec.decode(aWeight(100, 0)) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(aWeight(100, 5)) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(positive.copyOf().apply { this[lastIndex] = 0 }) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(positive.copyOf(12)) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(positive + byteArrayOf(0)) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(acaia(12, byteArrayOf(2, 6))) is DecodeResult.Invalid) // Known battery record is truncated.
    check(AcaiaCodec.decode(acaia(8, byteArrayOf(1))) is DecodeResult.Invalid)

    // Independently constructed public-record-chain cases, not physical scale captures.
    fun records(vararg bodies: ByteArray): ByteArray {
        val bytes = bodies.fold(byteArrayOf()) { a, b -> a + b }
        return acaia(12, byteArrayOf((bytes.size + 1).toByte()) + bytes)
    }
    val recordWeight = byteArrayOf(5, 0x39, 0x30, 0, 0, 2, 0)
    val recordTimer = byteArrayOf(7, 0, 5, 3)
    val recordBattery = byteArrayOf(6, 90)
    val recordButton = byteArrayOf(8, 5)
    val recordAck = byteArrayOf(11, 0, 0)
    for (frame in listOf(records(recordTimer, recordWeight), records(recordWeight, recordBattery),
        records(recordAck, recordButton, recordTimer, recordWeight, recordBattery))) {
        val decodedWeight = aRead(frame) as AcaiaWeight
        check(decodedWeight.hundredths == 12345)
    }
    check((aRead(records(recordTimer, recordWeight)) as AcaiaWeight).let { !it.batteryPresent && it.batteryPercent == null })
    check((aRead(records(recordWeight, recordBattery)) as AcaiaWeight).let { it.batteryPresent && it.batteryPercent == 90 })
    check((aRead(records(recordWeight, byteArrayOf(6, 0xFF.toByte()))) as AcaiaWeight).let { it.batteryPresent && it.batteryPercent == null })
    check((aRead(records(recordWeight, byteArrayOf(6, 101))) as AcaiaWeight).let { it.batteryPresent && it.batteryPercent == null })
    check((aRead(records(recordWeight, recordWeight.copyOf().apply { this[1] = 1; this[2] = 0 })) as AcaiaWeight).hundredths == 1)
    check((aRead(records(recordAck, recordTimer, recordBattery)) as AcaiaBattery).batteryPercent == 90)
    check((aRead(records(byteArrayOf(6, 0))) as AcaiaBattery).batteryPercent == 0)
    check((aRead(records(byteArrayOf(6, 100))) as AcaiaBattery).batteryPercent == 100)
    check((aRead(records(byteArrayOf(6, 0xFF.toByte()))) as AcaiaBattery).batteryPercent == null)
    check((aRead(records(byteArrayOf(6, 101))) as AcaiaBattery).batteryPercent == null)
    check(AcaiaCodec.decode(records(recordAck, recordTimer)) is DecodeResult.Unknown)
    check(AcaiaCodec.decode(records(recordWeight, byteArrayOf(99), recordWeight)) is DecodeResult.Unknown)
    for ((tag, width) in listOf(5 to 6, 6 to 1, 7 to 3, 8 to 1, 11 to 2)) {
        for (size in 0 until width) {
            check(AcaiaCodec.decode(records(recordWeight, byteArrayOf(tag.toByte()) + ByteArray(size))) is DecodeResult.Invalid)
        }
    }
    // 32-bit little-endian magnitude (Artisan acaia.py): 2000.00g @ 0.01g (0x00030D40 = 200,000) decodes cleanly.
    val twoKgHundredths = byteArrayOf(5, 0x40, 0x0D, 0x03, 0x00, 2, 0)
    check((aRead(records(twoKgHundredths)) as AcaiaWeight).hundredths == 200_000)
    // Out-of-range u32 magnitudes (> 10,000,000, e.g. nonzero byte 3 = 16,777,216) remain strictly rejected.
    val overflowWeight = recordWeight.copyOf().apply { this[4] = 1 }
    check(AcaiaCodec.decode(records(overflowWeight)) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(records(overflowWeight, recordWeight)) is DecodeResult.Invalid)
    check(AcaiaCodec.decode(records(recordWeight.copyOf().apply { this[5] = 0 }, recordWeight)) is DecodeResult.Invalid)
    check((aRead(acaia(8, byteArrayOf(3, 90, 0x82.toByte()))) as AcaiaUnit).unit == 0x82) // No unproven mask.
    check((aRead(acaia(8, byteArrayOf(3, 90, 0x80.toByte()))) as AcaiaUnit).unit == 0x80) // No unproven mask on 0.
    // Anonymized real legacy PROCHBT001 (1820/2A80) capture: 0x07 info, 9-byte 0x08 status (b[5]=0x00 grams,
    // b[4]=0x48/0x49 battery), 0x0C weight (0.1g), and 0x0C ack+weight; plus derived legacy oz (b[5]=0x01).
    val prochbtInfo = hex("efdd0707020a02000900110d")
    val prochbtStatus72 = hex("efdd080948000201000101010c4b")
    val prochbtStatus73 = hex("efdd080949000201000101010c4c")
    val prochbtOunces = hex("efdd080948010201000101010d4b")
    val prochbtWeightZero = hex("efdd0c08050000000001000905")
    val prochbtAckWeightZero = hex("efdd0c0b0b00e00500000000010010ec")
    check(AcaiaCodec.decode(prochbtInfo) is DecodeResult.Unknown)
    check((aRead(prochbtStatus72) as AcaiaUnit).let { it.unit == 0 && it.batteryPercent == 72 })
    check((aRead(prochbtStatus73) as AcaiaUnit).let { it.unit == 0 && it.batteryPercent == 73 })
    check((aRead(prochbtOunces) as AcaiaUnit).let { it.unit == 1 && it.batteryPercent == 72 })
    check(AcaiaCodec.decode(prochbtStatus72.copyOf().apply { this[lastIndex] = 0 }) is DecodeResult.Invalid)
    check((aRead(prochbtWeightZero) as AcaiaWeight).let { it.rawMagnitude == 0 && it.decimalPlaces == 1 && !it.negative && it.hundredths == 0 })
    check((aRead(prochbtAckWeightZero) as AcaiaWeight).let { it.rawMagnitude == 0 && it.decimalPlaces == 1 && !it.negative && it.hundredths == 0 })
    // Anonymized real Pearl S (FW 1.0.008) 31-byte status frames in grams vs ounces: only b[6] flips 0x02 <-> 0x05; b[4]=0x60=96% battery.
    val pearlSGrams = hex("efdd081f600002010200000101010001000001000000020200033c002c01840301012d55")
    val pearlSOunces = hex("efdd081f600005010200000101010001000001000000020200033c002c01840301012d58")
    check((aRead(pearlSGrams) as AcaiaUnit).let { it.unit == 2 && it.batteryPercent == 96 })
    check((aRead(pearlSOunces) as AcaiaUnit).let { it.unit == 5 && it.batteryPercent == 96 })
    check(AcaiaCodec.decode(pearlSGrams.copyOf().apply { this[lastIndex] = 0 }) is DecodeResult.Invalid)
    val chained = records(recordAck, recordButton, recordTimer, recordWeight, recordBattery)
    for (split in 1 until chained.size) {
        val stream = AcaiaStreamDecoder()
        check(stream.feed(chained.copyOf(split)).isEmpty())
        val values = stream.feed(chained.copyOfRange(split, chained.size))
        check(values.size == 1 && ((values.single() as DecodeResult.Valid).value as AcaiaWeight).hundredths == 12345)
    }

    val aStream = AcaiaStreamDecoder()
    check(aStream.feed(positive.copyOf(7)).isEmpty())
    check(aStream.feed(positive.copyOfRange(7, positive.size) + grams + negative).let {
        it.size == 3 && (it[0] as DecodeResult.Valid).value is AcaiaWeight &&
            (it[1] as DecodeResult.Valid).value is AcaiaUnit &&
            ((it[2] as DecodeResult.Valid).value as AcaiaWeight).hundredths == -12345
    })
    check(aStream.feed(byteArrayOf()).isEmpty())
    check(aStream.feed(withTimer.copyOf(10)).isEmpty())
    check(aStream.feed(withTimer.copyOfRange(10, withTimer.size) + grams + positive).let {
        it.size == 3 && ((it[0] as DecodeResult.Valid).value as AcaiaWeight).hundredths == 2320 &&
            (it[1] as DecodeResult.Valid).value is AcaiaUnit &&
            ((it[2] as DecodeResult.Valid).value as AcaiaWeight).hundredths == 12345
    })
    check(AcaiaStreamDecoder().feed(positive.copyOfRange(7, positive.size)).isEmpty()) // New connection has no fragment.
    val aRecovered = aStream.feed(ByteArray(4096) { 0x33 } + hex("EFEFDD0CFF") + positive)
    check(aRecovered.first() is DecodeResult.Invalid)
    check(aRecovered.filterIsInstance<DecodeResult.Valid<AcaiaMessage>>().size == 1)
    val badA = positive.copyOf().apply { this[lastIndex] = 0 }
    check(aStream.feed(badA + positive).let { it.first() is DecodeResult.Invalid && it.count { r -> r is DecodeResult.Valid } == 1 })
    val maxA = acaia(7, byteArrayOf(251.toByte()) + ByteArray(250))
    check(maxA.size == 256 && aStream.feed(maxA.copyOf(255)).isEmpty())
    check(aStream.feed(maxA.copyOfRange(255, 256)).single() is DecodeResult.Unknown)

    val dPositive = hex("DFDF03000D000004D2000000000000000000A4")
    val dNegative = hex("DFDF03000DFFFFFB2E000000000000000000F5")
    check(dRead(dPositive).let { it.rawTenths == 1234 && it.hundredths == 12340 })
    check(dRead(dNegative).hundredths == -12340)
    check(dRead(dWeight(214748364)).hundredths == 2147483640)
    check(DiFluidCodec.decode(dWeight(214748365)) is DecodeResult.Invalid)
    check(DiFluidCodec.decode(dWeight(Int.MIN_VALUE)) is DecodeResult.Invalid)
    val unitless = DiFluidCodec.decode(dFrame(3, 0, ByteArray(12)))
    check(unitless is DecodeResult.Valid && unitless.value is DiFluidUnitlessWeight)
    check(DiFluidCodec.decode(dFrame(3, 0, ByteArray(11))) is DecodeResult.Invalid)
    check(DiFluidCodec.decode(dPositive.copyOf(18)) is DecodeResult.Invalid)
    check(DiFluidCodec.decode(dPositive + byteArrayOf(0)) is DecodeResult.Invalid)
    check(DiFluidCodec.decode(dPositive.copyOf().apply { this[lastIndex] = 0 }) is DecodeResult.Invalid)
    check(dRead(hex("DFDF03000D000002F800000000000A27B000A9")).hundredths == 7600) // Official 76g example.
    val unitResponse = DiFluidCodec.decode(hex("DFDF01040100C4"))
    check(unitResponse is DecodeResult.Valid && (unitResponse.value as DiFluidUnit).unit == 0)
    for (unit in listOf(1, 2, 9)) {
        val payload = ByteArray(13).apply { this[12] = unit.toByte() }
        val nonGram = DiFluidCodec.decode(dFrame(3, 0, payload))
        check(nonGram is DecodeResult.Valid && (nonGram.value as DiFluidUnit).unit == unit)
        val status = DiFluidCodec.decode(dFrame(1, 4, byteArrayOf(unit.toByte())))
        check(status is DecodeResult.Valid && (status.value as DiFluidUnit).unit == unit)
    }
    check(DiFluidCodec.decode(dFrame(3, 0, ByteArray(14))) is DecodeResult.Invalid)
    check(DiFluidCodec.decode(dFrame(1, 4, byteArrayOf())) is DecodeResult.Invalid)
    val officialStatus = hex("DFDF030508056401000000000038")
    val decodedOfficialStatus = DiFluidCodec.decode(officialStatus)
    check(decodedOfficialStatus is DecodeResult.Valid && decodedOfficialStatus.value == DiFluidDeviceStatus(5, 100, true, ByteFrame(officialStatus)))
    val zeroStatus = dFrame(3, 5, byteArrayOf(5, 0, 0, 0, 0, 0, 0, 0))
    val decodedZeroStatus = DiFluidCodec.decode(zeroStatus)
    check(decodedZeroStatus is DecodeResult.Valid && (decodedZeroStatus.value as DiFluidDeviceStatus).let {
        it.status == 5 && it.batteryPercent == 0 && !it.charging
    })
    for (outOfRange in listOf(101, 255)) {
        val frame = dFrame(3, 5, byteArrayOf(5, outOfRange.toByte(), 0, 0, 0, 0, 0, 0))
        val decoded = DiFluidCodec.decode(frame)
        check(decoded is DecodeResult.Valid && (decoded.value as DiFluidDeviceStatus).batteryPercent == outOfRange)
    }
    for (badLength in listOf(0, 7, 9)) {
        check(DiFluidCodec.decode(dFrame(3, 5, ByteArray(badLength))) is DecodeResult.Invalid)
    }
    check(DiFluidCodec.decode(officialStatus.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }) is DecodeResult.Invalid)
    val dStream = DiFluidStreamDecoder()
    check(dStream.feed(officialStatus.copyOf(6)).isEmpty())
    check(dStream.feed(officialStatus.copyOfRange(6, officialStatus.size)).single().let {
        it is DecodeResult.Valid && (it.value as DiFluidDeviceStatus).batteryPercent == 100
    })
    check(dStream.feed(dPositive.copyOf(5)).isEmpty())
    check(dStream.feed(dPositive.copyOfRange(5, dPositive.size) + dNegative).let {
        it.size == 2 && ((it.last() as DecodeResult.Valid).value as DiFluidWeight).hundredths == -12340
    })
    check(dStream.feed(byteArrayOf()).isEmpty())
    val dRecovered = dStream.feed(ByteArray(4096) { 0x22 } + hex("DFDF0300FF") + dPositive)
    check(dRecovered.first() is DecodeResult.Invalid)
    check(dRecovered.count { it is DecodeResult.Valid } == 1)
    val badD = dPositive.copyOf().apply { this[lastIndex] = 0 }
    check(dStream.feed(badD + dNegative).let { it.first() is DecodeResult.Invalid && it.count { r -> r is DecodeResult.Valid } == 1 })
    val maxD = dFrame(2, 0, ByteArray(250))
    check(maxD.size == 256 && dStream.feed(maxD.copyOf(255)).isEmpty())
    check(dStream.feed(maxD.copyOfRange(255, 256)).single() is DecodeResult.Unknown)

    // Real user diagnostic framing (2026-12-09): two 18-byte Felicita frames split across 20B + 16B BLE notifications.
    val fZero = hex("01022b303030303030206743e34f55990d0a")
    val fShot = hex("01022b303033343235206743e34f55990d0a")
    val fThree = hex("01022d303030313235206743e34f55990d0a")
    val fStream = FelicitaStreamDecoder()
    val first20 = fStream.feed(fZero + fShot.copyOf(2))
    check(first20.size == 1 && (first20.single() as DecodeResult.Valid).value.signedHundredths == 0)
    val second16 = fStream.feed(fShot.copyOfRange(2, fShot.size))
    check(second16.size == 1 && (second16.single() as DecodeResult.Valid).value.signedHundredths == 3425)
    for (split in 1 until fShot.size) {
        val splitStream = FelicitaStreamDecoder()
        check(splitStream.feed(fShot.copyOf(split)).isEmpty())
        val done = splitStream.feed(fShot.copyOfRange(split, fShot.size))
        check(done.size == 1 && (done.single() as DecodeResult.Valid).value.signedHundredths == 3425)
    }
    val threeCombined = fZero + fShot + fThree
    val threeOut = fStream.feed(threeCombined.copyOfRange(0, 20)) +
        fStream.feed(threeCombined.copyOfRange(20, 40)) +
        fStream.feed(threeCombined.copyOfRange(40, threeCombined.size))
    check(threeOut.map { (it as DecodeResult.Valid).value.signedHundredths } == listOf(0, 3425, -125))
    check(FelicitaStreamDecoder().feed(fShot.copyOfRange(2, fShot.size)).isEmpty()) // New connection has no fragment.
    val badF = fShot.copyOf().apply { this[17] = 0 }
    check(fStream.feed(badF + fZero).let { it.first() is DecodeResult.Invalid && (it.last() as DecodeResult.Valid).value.signedHundredths == 0 })
    val fUnknownUnit = hex("01022b3030313230306b6743e34f55990d0a")
    check(fStream.feed(fUnknownUnit + fZero).let {
        it.size == 2 && it[0] is DecodeResult.Unknown && (it[1] as DecodeResult.Valid).value.signedHundredths == 0
    })
    val fEmbeddedHeader = hex("01022b303031323334206701024f55990d0a")
    check(fStream.feed(fEmbeddedHeader).let { it.size == 1 && (it.single() as DecodeResult.Valid).value.signedHundredths == 1234 })
    val fEmbeddedBad = fEmbeddedHeader.copyOf().apply { this[17] = 0 }
    check(fStream.feed(fEmbeddedBad + fZero).let { it.first() is DecodeResult.Invalid && (it.last() as DecodeResult.Valid).value.signedHundredths == 0 })
    check(fStream.feed(fShot.copyOf(10) + fZero).let { it.first() is DecodeResult.Invalid && (it.last() as DecodeResult.Valid).value.signedHundredths == 0 })
    println("PASS legacy live command goldens, checked Acaia units/precision, bounded signed DiFluid and Felicita stream framing")
}
