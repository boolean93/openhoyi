package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import org.junit.Assert.*
import org.junit.Test

class ShotGateTest {
    private val gate = ShotGate(DefaultStringResources::resolve, mockMode = true)
    private val weighted = CurveCatalog.profiles[2]
    private val flow = CurveCatalog.profiles[1]
    private val idleFrame = IdleTelemetry(0, 0, 0, 0, 0, 0, 0, 0, ByteFrame(byteArrayOf()))
    private fun block(profile: CurveProfile?, coffee: DeviceState = DeviceState.READY,
        scale: DeviceState = DeviceState.READY, observationAt: Long? = 1000, now: Long = 2000,
        shot: ExtractionState = ExtractionState.IDLE, coffeeFrame: IdleTelemetry? = idleFrame,
        coffeeAt: Long? = 1000): String? = gate.startBlock(profile, coffee, coffeeFrame, coffeeAt, scale,
        observationAt?.let { ScaleObservation(1000,it,ScaleCapabilities(weight=true,validatedWeightControl=true),
            ScaleEvidence.VERIFIED_TRANSPORT,raw=ByteFrame(byteArrayOf())) },now,shot)
    @Test fun structuredStartRejectionStaysBlockedWithEmptyOrChangedCopy() {
        val noDisplay = ShotGate({ _, _ -> error("Eligibility must not resolve display") })
        for (coffee in DeviceState.entries) for (state in ExtractionState.entries) {
            val message = noDisplay.startBlockMessage(flow, coffee, idleFrame, 1000,
                DeviceState.READY, null, 2000, state, validated = true)
            val expected = io.openhoyi.session.ExtractionStartGate.block(flow.targetHundredthsGram, true,
                coffee, idleFrame, 1000, DeviceState.READY, 1000, 2000, state)
            assertEquals(expected == null, message == null)
            if (message != null) assertEquals("", message.render { _, _ -> "" })
        }
        assertEquals(R.string.start_block_curve_missing,
            noDisplay.startBlockMessage(null, DeviceState.DISCONNECTED, null, null,
                DeviceState.DISCONNECTED, null, 2000, ExtractionState.RUNNING, validated = false)?.resourceId)
        assertEquals(R.string.start_block_curve_unverified,
            noDisplay.startBlockMessage(flow, DeviceState.DISCONNECTED, null, null,
                DeviceState.DISCONNECTED, null, 2000, ExtractionState.RUNNING, validated = false)?.resourceId)
        val failure = requireNotNull(noDisplay.startBlockMessage(flow, DeviceState.READY,
            idleFrame.copy(alarmBits = 1), 1000, DeviceState.READY, null, 2000,
            ExtractionState.IDLE, validated = true))
        val message = SnapshotMessage.resource(ResourceMessage(R.string.service_shot_start_blocked, failure),
            DefaultStringResources::resolve)
        val initial = message.initialText
        assertEquals("start:alarm:C1:fault", message.render { id, args -> when(id) {
            R.string.alarm_c1 -> "fault"
            R.string.alarm_start_block -> "alarm:${args[0]}:${args[1]}"
            R.string.service_shot_start_blocked -> "start:${args.single()}"
            else -> error("Unexpected resource")
        } })
        assertEquals(initial, message.initialText)
    }

    @Test fun invalidCurveAndUnsettledShotKeepOriginalRejectionPriority() {
        assertEquals("曲线未通过报文校验", gate.startBlock(flow, DeviceState.DISCONNECTED,
            null, null, DeviceState.DISCONNECTED, null, 2000, ExtractionState.OUTCOME_UNKNOWN,
            validated = false))
        assertEquals("请先选择曲线", gate.startBlock(null, DeviceState.DISCONNECTED,
            null, null, DeviceState.DISCONNECTED, null, 2000, ExtractionState.OUTCOME_UNKNOWN,
            validated = false))
        for (state in ExtractionState.entries) {
            val unsettled = state in setOf(ExtractionState.STARTING, ExtractionState.RUNNING,
                ExtractionState.STOP_REQUESTED, ExtractionState.OUTCOME_UNKNOWN)
            assertEquals(unsettled, ShotGate.active(state))
            assertEquals(if (unsettled) "上一杯尚未确认结束" else null, block(flow, shot = state))
        }
    }

    @Test fun allConnectionStatesAndExactFreshnessBoundaryPreserveEligibility() {
        for (state in DeviceState.entries) {
            assertEquals(if (state == DeviceState.READY) null else "咖啡机尚未就绪",
                block(flow, coffee = state))
            assertEquals(if (state == DeviceState.READY) null else "电子秤未就绪，请重连",
                block(weighted, scale = state))
        }
        assertNull(block(weighted, coffeeAt = 1000, observationAt = 1000, now = 2500))
        assertEquals("等待咖啡机新鲜待机数据", block(weighted, coffeeAt = 2001, now = 2000))
        assertEquals("等待咖啡机新鲜待机数据", block(weighted, coffeeAt = null))
        assertEquals("读数已过期，请重连电子秤", block(weighted, observationAt = null))
    }

    @Test fun weightedStartRequiresFreshScaleAndVerifiedCoffee() {
        assertEquals("请先选择曲线", block(null))
        assertEquals("咖啡机尚未就绪", block(weighted, coffee = DeviceState.UNSUPPORTED))
        assertEquals("等待咖啡机新鲜待机数据", block(weighted, coffeeFrame = null))
        assertEquals("等待咖啡机新鲜待机数据", block(weighted, coffeeAt = 0, now = 1501))
        assertEquals("电子秤未就绪，请重连", block(weighted, scale = DeviceState.FAILED))
        assertEquals("读数已过期，请重连电子秤", block(weighted, observationAt = 1000, now = 2501, coffeeAt = 2500))
        assertEquals("读数已过期，请重连电子秤", block(weighted, observationAt = 3000, now = 2500, coffeeAt = 2500))
        assertNull(block(weighted, now = 2500, coffeeAt = 2500))
    }
    @Test fun flowProfileNeedsOnlyCoffeeAndActiveOutcomeBlocksRestart() {
        assertNull(block(flow, scale = DeviceState.DISCONNECTED, observationAt = null))
        val activeFrame = ExtractionTelemetry(7, 5, 90, 20, 9200, 10, 64, 0, ByteFrame(byteArrayOf()))
        assertEquals("等待咖啡机新鲜待机数据", gate.startBlock(flow, DeviceState.READY,
            activeFrame, 1000, DeviceState.READY, null, 2000, ExtractionState.IDLE))
        for (state in listOf(ExtractionState.STARTING, ExtractionState.RUNNING, ExtractionState.STOP_REQUESTED, ExtractionState.OUTCOME_UNKNOWN)) {
            assertEquals("上一杯尚未确认结束", block(flow, shot = state))
            assertTrue(ShotGate.active(state))
        }
        assertFalse(ShotGate.mayReconnectCoffee(ExtractionState.RUNNING))
        assertTrue(ShotGate.mayReconnectCoffee(ExtractionState.OUTCOME_UNKNOWN))
        assertNull(block(flow, shot = ExtractionState.ENDED_OBSERVED))
    }
    @Test fun sleepingOrUnknownMachineStateCannotStart() {
        assertEquals("咖啡机处于睡眠状态", block(flow, coffeeFrame = idleFrame.copy(sleepStateRaw = 1)))
        assertEquals("咖啡机睡眠状态未知", block(flow, coffeeFrame = idleFrame.copy(sleepStateRaw = 2)))
    }
    @Test fun freshFaultAlarmsBlockStartButTailWaterWarningRemainsAdvisory() {
        assertTrue(block(flow, coffeeFrame = idleFrame.copy(alarmBits = 1))!!.contains("C1"))
        assertTrue(block(flow, coffeeFrame = idleFrame.copy(alarmBits = 1 shl 8))!!.contains("C9"))
        assertTrue(block(flow, coffeeFrame = idleFrame.copy(alarmBits = 0x8000))!!.contains("未知告警"))
        assertNull(block(flow, coffeeFrame = idleFrame.copy(alarmBits = 1 shl 14)))
        assertEquals("等待咖啡机新鲜待机数据", block(flow,
            coffeeFrame = idleFrame.copy(alarmBits = 0), coffeeAt = 1000, now = 2501))
        val staleIdle = gate.startBlockMessage(flow, DeviceState.READY, idleFrame.copy(alarmBits = 0),
            1000, DeviceState.READY, null, 2501, ExtractionState.IDLE, validated = true)
        assertEquals(R.string.start_block_idle_not_fresh, staleIdle?.resourceId)
    }
    @Test fun mockBypassIsCentralAndRealModeRequiresEligibleObservation() {
        val eligible = ScaleObservation(1000, 1000, ScaleCapabilities(weight=true,validatedWeightControl = true),
            ScaleEvidence.VERIFIED_TRANSPORT, raw = ByteFrame(byteArrayOf()))
        fun resource(mock: Boolean, observation: ScaleObservation?): Int? =
            ShotGate(DefaultStringResources::resolve, mockMode = mock).startBlockMessage(
                weighted, DeviceState.READY, idleFrame, 1000, DeviceState.READY, observation, 2000,
                ExtractionState.IDLE, validated = true)?.resourceId
        assertEquals(R.string.scale_control_unverified, resource(false, null))
        assertNull(resource(false, eligible))
        assertEquals(R.string.start_block_weight_not_fresh, resource(true, null))
        val documented = eligible.copy(capabilities = ScaleCapabilities(tare=true,protocolSupportedWeightControl=true),
            evidence = ScaleEvidence.DOCUMENTED_TRANSPORT)
        assertNull(resource(false, documented))
        for (evidence in listOf(ScaleEvidence.LIVE_READ_ONLY, ScaleEvidence.OFFLINE_CANDIDATE))
            assertEquals(R.string.scale_control_unverified, resource(false, documented.copy(evidence=evidence)))
        assertEquals(R.string.scale_control_unverified,
            resource(false, documented.copy(capabilities=ScaleCapabilities(tare=true))))
    }
}
