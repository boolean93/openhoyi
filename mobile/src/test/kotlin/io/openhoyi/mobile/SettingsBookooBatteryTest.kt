package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.ScaleObservationDecoder
import io.openhoyi.session.AcaiaLegacyScaleProtocolAdapter
import io.openhoyi.session.AcaiaPearlScaleProtocolAdapter
import io.openhoyi.session.BookooScaleProtocolAdapter
import io.openhoyi.session.BookooUltraLegacyScaleProtocolAdapter
import io.openhoyi.session.DeviceState
import io.openhoyi.session.DiFluidScaleProtocolAdapter
import io.openhoyi.session.DiFluidTiScaleProtocolAdapter
import io.openhoyi.session.FelicitaReadOnlyScaleProtocolAdapter
import io.openhoyi.session.FelicitaScaleProtocolAdapter
import io.openhoyi.session.TimemoreBasicLinkScaleProtocolAdapter
import io.openhoyi.session.TimemoreDotScaleProtocolAdapter
import io.openhoyi.session.TimemoreEspScaleProtocolAdapter
import io.openhoyi.session.TimemoreLegacyReadOnlyScaleProtocolAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBookooBatteryTest {
    private val mini = BookooScaleProtocolAdapter.id
    private val ultra = BookooUltraLegacyScaleProtocolAdapter.id
    private val sample = ScaleObservation(25, 1000L, ScaleObservationDecoder.bookooCapabilities,
        ScaleEvidence.VERIFIED_TRANSPORT, batteryPercent = 62, raw = ByteFrame(byteArrayOf()))
    private val ready = DeviceState.READY

    @Test fun onlyReadyCurrentFreshSupportedObservationHasBattery() {
        assertEquals(62, LiveTelemetry.scaleBattery(mini, sample, ready, 2500))
        assertEquals(0, LiveTelemetry.scaleBattery(mini, sample.copy(batteryPercent = 0), ready, 1000))
        assertEquals(100, LiveTelemetry.scaleBattery(ultra,
            sample.copy(evidence = ScaleEvidence.DOCUMENTED_TRANSPORT, batteryPercent = 100), ready, 1000))

        assertNull(LiveTelemetry.scaleBattery(mini, null, ready, 1001)) // New connection awaits data.
        assertEquals(62, LiveTelemetry.scaleBattery(TimemoreDotScaleProtocolAdapter.id,
            sample.copy(evidence = ScaleEvidence.DOCUMENTED_TRANSPORT), ready, 1001))
        assertEquals(62, LiveTelemetry.scaleBattery(TimemoreBasicLinkScaleProtocolAdapter.id,
            sample.copy(evidence = ScaleEvidence.DOCUMENTED_TRANSPORT), ready, 1001))
        assertEquals(62, LiveTelemetry.scaleBattery(TimemoreEspScaleProtocolAdapter.id,
            sample.copy(evidence = ScaleEvidence.DOCUMENTED_TRANSPORT), ready, 1001))
        for (adapter in listOf(
            DiFluidScaleProtocolAdapter,
            DiFluidTiScaleProtocolAdapter,
            AcaiaLegacyScaleProtocolAdapter,
            AcaiaPearlScaleProtocolAdapter,
            FelicitaScaleProtocolAdapter,
        )) {
            val adapterSample = ScaleObservation(7600, 1000L, adapter.capabilities,
                ScaleEvidence.DOCUMENTED_TRANSPORT, batteryPercent = 62, raw = ByteFrame(byteArrayOf()))
            assertEquals(adapter.id, 62, LiveTelemetry.scaleBattery(adapter.id, adapterSample, ready, 1001))
            assertEquals(adapter.id, 0, LiveTelemetry.scaleBattery(adapter.id, adapterSample.copy(batteryPercent = 0), ready, 1001))
            assertEquals(adapter.id, 20, LiveTelemetry.scaleBattery(adapter.id, adapterSample.copy(batteryPercent = 20), ready, 1001))
            assertEquals(adapter.id, 100, LiveTelemetry.scaleBattery(adapter.id, adapterSample.copy(batteryPercent = 100), ready, 1001))
            assertNull(adapter.id, LiveTelemetry.scaleBattery(adapter.id, adapterSample.copy(batteryPercent = null), ready, 1001))
            assertNull(adapter.id, LiveTelemetry.scaleBattery(adapter.id, adapterSample.copy(batteryPercent = 101), ready, 1001))
            assertNull(adapter.id, LiveTelemetry.scaleBattery(adapter.id, adapterSample, ready, 2501))
            assertNull(adapter.id, LiveTelemetry.scaleBattery(adapter.id, adapterSample.copy(evidence = ScaleEvidence.LIVE_READ_ONLY), ready, 1001))
        }
        val felicitaReadOnlySample = ScaleObservation(1800, 1000L, FelicitaReadOnlyScaleProtocolAdapter.capabilities,
            ScaleEvidence.LIVE_READ_ONLY, batteryPercent = 80, raw = ByteFrame(byteArrayOf()))
        assertEquals(80, LiveTelemetry.scaleBattery(FelicitaReadOnlyScaleProtocolAdapter.id, felicitaReadOnlySample, ready, 1001))
        assertNull(LiveTelemetry.scaleBattery(FelicitaReadOnlyScaleProtocolAdapter.id,
            felicitaReadOnlySample.copy(evidence = ScaleEvidence.DOCUMENTED_TRANSPORT), ready, 1001))
        assertNull(LiveTelemetry.scaleBattery(ultra, sample, ready, 1001)) // Replaced with different profile.
        for (state in DeviceState.entries.filter { it != ready })
            assertNull(LiveTelemetry.scaleBattery(mini, sample, state, 1001))
        for (time in listOf(999L, 2501L)) assertNull(LiveTelemetry.scaleBattery(mini, sample, ready, time))
        for (id in listOf(
            null,
            "unrecognized",
            TimemoreLegacyReadOnlyScaleProtocolAdapter.id,
        )) {
            assertNull(id, LiveTelemetry.scaleBattery(id, sample.copy(evidence = ScaleEvidence.DOCUMENTED_TRANSPORT), ready, 1001))
            assertNull(id, LiveTelemetry.scaleBattery(id, sample.copy(evidence = ScaleEvidence.LIVE_READ_ONLY), ready, 1001))
        }
        for (percent in listOf(null, Int.MIN_VALUE, -1, 101, 255, Int.MAX_VALUE))
            assertNull(LiveTelemetry.scaleBattery(mini, sample.copy(batteryPercent = percent), ready, 1001))
        assertNull(LiveTelemetry.scaleBattery(mini,
            sample.copy(capabilities = sample.capabilities.copy(battery = false)), ready, 1001))
    }

    @Test fun mockRuntimeBatteryDefaultsNullSanitizesBoundsAndClearsOnDisconnect() {
        val runtime = MockDeviceRuntime { "" }
        val initial = runtime.sample(1000L)
        assertNull(initial.scaleObservation?.batteryPercent)
        assertFalse(initial.scaleCapabilities!!.battery)
        assertNull(LiveTelemetry.observedBattery(initial.scaleObservation, initial.scaleState, 1000L, ScaleEvidence.OFFLINE_CANDIDATE))

        for (pct in listOf(0, 1, 15, 20, 21, 82, 100)) {
            runtime.scaleBatteryPercent = pct
            val snap = runtime.sample(1200L)
            assertTrue(snap.scaleCapabilities!!.battery)
            assertEquals(pct, snap.scaleObservation?.batteryPercent)
            assertEquals(pct, LiveTelemetry.observedBattery(snap.scaleObservation, snap.scaleState, 1200L, ScaleEvidence.OFFLINE_CANDIDATE))
        }

        for (invalid in listOf(-1, 101, 255, null)) {
            runtime.scaleBatteryPercent = invalid
            val snap = runtime.sample(1300L)
            assertFalse(snap.scaleCapabilities!!.battery)
            assertNull(snap.scaleObservation?.batteryPercent)
            assertNull(LiveTelemetry.observedBattery(snap.scaleObservation, snap.scaleState, 1300L, ScaleEvidence.OFFLINE_CANDIDATE))
        }

        runtime.scaleBatteryPercent = 82
        runtime.scaleConnected = false
        val disconnected = runtime.sample(1400L)
        assertEquals(DeviceState.DISCONNECTED, disconnected.scaleState)
        assertNull(disconnected.scaleObservation)
        assertNull(LiveTelemetry.observedBattery(disconnected.scaleObservation, disconnected.scaleState, 1400L, ScaleEvidence.OFFLINE_CANDIDATE))
    }
}
