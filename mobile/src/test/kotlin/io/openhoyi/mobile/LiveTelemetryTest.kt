package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.session.DeviceState
import org.junit.Assert.*
import org.junit.Test

class LiveTelemetryTest {
    private val machine = IdleTelemetry(9200, 12000, 10, 8, 0, 0, 1, 0, ByteFrame(byteArrayOf()))
    private val scale = ScaleObservation(2510,1000,ScaleCapabilities(weight=true),
        ScaleEvidence.LIVE_READ_ONLY,raw=ByteFrame(byteArrayOf()))

    @Test fun readOnlyWeightCanDisplayButDoesNotAuthorizeControl() {
        val observation = ScaleObservation(2510,1000,ScaleCapabilities(),
            ScaleEvidence.OFFLINE_CANDIDATE,raw=ByteFrame(byteArrayOf()))
        assertFalse(observation.eligibleForControl)
        assertSame(observation,LiveTelemetry.scale(observation,DeviceState.READY,2500))
        assertNull(LiveTelemetry.scale(observation,DeviceState.READY,2501))
        assertNull(LiveTelemetry.scale(observation,DeviceState.DISCONNECTED,1000))
        assertNull(LiveTelemetry.scale(observation.copy(receivedAtMs=1001),DeviceState.READY,1000))
        assertNull(LiveTelemetry.scale(observation.copy(capabilities=ScaleCapabilities(weight=false)),DeviceState.READY,1000))
        assertNull(LiveTelemetry.scale(observation.copy(hundredthsGram=Int.MAX_VALUE),DeviceState.READY,1000))
    }

    @Test fun oldFutureAndDisconnectedMachineReadingsAreNotCurrent() {
        assertSame(machine, LiveTelemetry.machine(machine, DeviceState.READY, 1000, 2500))
        assertNull(LiveTelemetry.machine(machine, DeviceState.READY, 1000, 2501))
        assertNull(LiveTelemetry.machine(machine, DeviceState.READY, 2501, 2500))
        assertNull(LiveTelemetry.machine(machine, DeviceState.FAILED, 2490, 2500))
    }

    @Test fun homeDisplayToleratesBriefGapsUpTo10SecondsWithoutRelaxingControlFreshness() {
        assertSame(machine, LiveTelemetry.machineDisplay(machine, DeviceState.READY, 1000, 4000))
        assertSame(machine, LiveTelemetry.machineDisplay(machine, DeviceState.READY, 1000, 11_000))
        assertNull(LiveTelemetry.machineDisplay(machine, DeviceState.READY, 1000, 11_001))
        assertNull(LiveTelemetry.machineDisplay(machine, DeviceState.READY, 11_001, 11_000))
        assertNull(LiveTelemetry.machineDisplay(machine, DeviceState.READY, -1, 0))
        assertNull(LiveTelemetry.machineDisplay(machine, DeviceState.DISCONNECTED, 1000, 2000))
        assertNull(LiveTelemetry.machine(machine, DeviceState.READY, 1000, 4000))
    }

    @Test fun unsupportedWeightAndNegativeTimestampAreNotLiveReadings() {
        for(weight in listOf(-50_001,600_001,Int.MIN_VALUE,Int.MAX_VALUE))
            assertNull(LiveTelemetry.scale(scale.copy(hundredthsGram=weight),DeviceState.READY,1000))
        assertNull(LiveTelemetry.scale(scale.copy(receivedAtMs=-1),DeviceState.READY,0))
        assertNull(LiveTelemetry.machine(machine,DeviceState.READY,-1,0))
        for(weight in listOf(-50_000,-34_400,0,600_000)) {
            val sample=scale.copy(hundredthsGram=weight)
            assertSame(sample,LiveTelemetry.scale(sample,DeviceState.READY,2500))
        }
    }
    @Test fun oldFutureAndDisconnectedScaleReadingsAreNotCurrent() {
        assertSame(scale, LiveTelemetry.scale(scale, DeviceState.READY, 2500))
        assertNull(LiveTelemetry.scale(scale, DeviceState.READY, 2501))
        assertNull(LiveTelemetry.scale(scale.copy(receivedAtMs=2501), DeviceState.READY, 2500))
        assertNull(LiveTelemetry.scale(scale.copy(receivedAtMs=2490), DeviceState.DISCONNECTED, 2500))
    }
}
