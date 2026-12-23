package io.openhoyi.protocol

/** Published notification fixtures, not hardware or connection acceptance. */
internal fun runFelicitaNotificationChecks() {
    fun frame(digits:String="000000",sign:Char='+',unit:String=" g",battery:Int=137):ByteArray =
        byteArrayOf(1,2,sign.code.toByte())+digits.toByteArray(Charsets.US_ASCII)+
            unit.toByteArray(Charsets.US_ASCII)+byteArrayOf(83,79,48,34,battery.toByte(),13,10)
    fun read(bytes:ByteArray)=ScaleObservationDecoder.offline(LegacyScaleFamily.FELICITA,bytes,50)
    fun weight(bytes:ByteArray,expected:Int) {
        val result=read(bytes)
        check(result is DecodeResult.Valid) {"Expected offline Felicita weight, got $result"}
        check(result.value.hundredthsGram==expected) {"Felicita ASCII weight expected $expected, got ${result.value.hundredthsGram}"}
        check(result.value.receivedAtMs==50L && result.value.raw==ByteFrame(bytes))
        check(result.value.evidence==ScaleEvidence.OFFLINE_CANDIDATE && !result.value.eligibleForControl)
        check(!result.value.capabilities.tare && !result.value.capabilities.deviceTimer && !result.value.capabilities.validatedWeightControl)
    }
    weight(frame(),0)
    weight(frame("123456"),123456)
    weight(frame("123456",'-'),-123456)
    weight(frame("999999"),999999)
    weight(frame("000000",'-'),0)
    check(read(frame(unit="oz")) is DecodeResult.Unknown) {"Ounces must not become grams"}
    check(read(frame(unit="kg")) is DecodeResult.Unknown)
    check(read(frame(sign='?')) is DecodeResult.Invalid)
    check(read(frame("123a56")) is DecodeResult.Invalid)
    check(read(frame().apply {this[17]=0}) is DecodeResult.Invalid)
    check(read(frame().copyOf(3)) is DecodeResult.Invalid)
    check(read(frame().copyOf(4)) is DecodeResult.Invalid)
    check(read(frame().copyOf(17)) is DecodeResult.Invalid)
    check(read(frame()+byteArrayOf(0)) is DecodeResult.Invalid)
    check(read(frame().apply {this[0]=3}) is DecodeResult.Unknown)
    weight(frame(battery=0),0) // Unknown battery cannot invalidate a valid displayed weight.
    // Community empirical battery mapping (129..158 -> 0..100% quantized in 10% steps) and out-of-range safety.
    for((rawByte,expected) in listOf(0 to null,128 to null,129 to 0,130 to 0,131 to 10,137 to 30,143 to 50,153 to 80,156 to 90,157 to 100,158 to 100,159 to null,255 to null)) {
        val decoded=FelicitaNotificationCodec.decode(frame("001800",'+'," g",rawByte))
        check(decoded is DecodeResult.Valid && decoded.value.signedHundredths==1800 &&
            decoded.value.rawBatteryByte==rawByte && decoded.value.batteryPercent==expected) {
            "Felicita battery raw=$rawByte expected=$expected got=$decoded"
        }
    }
    val stabilizer=FelicitaBatteryStabilizer()
    check(stabilizer.update(158)==100)
    check(stabilizer.update(157)==100) // 157 <-> 158 stays 100%
    check(stabilizer.update(158)==100)
    check(stabilizer.update(156)==90)  // |156 - 158| = 2 -> switches cleanly to 90%
    check(stabilizer.update(157)==90)  // |157 - 156| = 1 -> suppresses 156 <-> 157 boundary flicker
    check(stabilizer.update(156)==90)
    check(stabilizer.update(158)==100) // |158 - 156| = 2 -> switches back to 100%
    check(stabilizer.update(128)==null) // Out-of-range clears stale battery immediately
    check(stabilizer.update(137)==30)
    stabilizer.reset()
    check(stabilizer.update(157)==100)
    check(stabilizer.update(156)==100) // |156 - 157| = 1 -> holds 100%
    check(stabilizer.update(155)==90)  // |155 - 157| = 2 -> drops to 90%
    val legacy=LegacyScaleCandidateCodec.decode(LegacyScaleFamily.FELICITA,byteArrayOf(0x30,0x39,0xab.toByte(),0xcd.toByte()))
    check(legacy is DecodeResult.Valid && legacy.value.weightGrams==123.45)
    check(LegacyScaleCandidateCodec.decode(LegacyScaleFamily.FELICITA,frame()) is DecodeResult.Unknown)
    val ounces=FelicitaNotificationCodec.decode(frame("001234",'-',"oz"))
    check(ounces is DecodeResult.Valid && ounces.value.signedHundredths==-1234 && ounces.value.unit==FelicitaNotification.Unit.OUNCE)
    println("PASS Felicita ASCII units, sign, framing, battery debounce, malformed rejection and offline-only observations")
}
