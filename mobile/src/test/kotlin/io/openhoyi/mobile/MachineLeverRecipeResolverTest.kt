package io.openhoyi.mobile

import io.openhoyi.protocol.DecodeResult
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HoyiCodec
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleObservationDecoder
import io.openhoyi.protocol.StoredLeverRecipeFormat
import io.openhoyi.session.DeviceState
import io.openhoyi.session.RightLeverAutoController
import io.openhoyi.session.WeightReading
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MachineLeverRecipeResolverTest {
    private class MemoryStorage : MachineLeverRecipeStore.Storage {
        var data: String? = null
        override fun read(): String? = data
        override fun write(value: String): Boolean { data = value; return true }
    }

    private fun factoryLibrary(): CurveLibrary {
        val curves = File("src/main/assets/factory_curves_v3.tsv").inputStream().use(FactoryCurveCatalog::load)
        val proof = File("src/main/assets/factory_wire_v1.tsv").inputStream().use { temp ->
            File("src/main/assets/factory_slot_wire_v1.tsv").inputStream().use { slots ->
                FactoryWireProof.load(temp, curves, slots)
            }
        }
        return CurveLibrary(curves, proof, enableCustomPressureExecution = true)
    }

    private fun decodeExtraction(hex: String): ExtractionTelemetry {
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return (HoyiCodec.decodeLive(bytes) as DecodeResult.Valid).value as ExtractionTelemetry
    }

    @Test fun scaleModeFollowsOfficialScaleStatusAndExcludesReadOnlyScales() {
        assertTrue(MachineLeverRecipeResolver.scaleMode(
            DeviceState.READY, ScaleObservationDecoder.bookooCapabilities, mockMode = false))
        assertFalse(MachineLeverRecipeResolver.scaleMode(
            DeviceState.DISCONNECTED, ScaleObservationDecoder.bookooCapabilities, mockMode = false))
        assertFalse(MachineLeverRecipeResolver.scaleMode(
            DeviceState.READY, ScaleCapabilities(weight = true, tare = false), mockMode = false))
        assertFalse(MachineLeverRecipeResolver.scaleMode(
            DeviceState.READY, null, mockMode = false))
        assertTrue(MachineLeverRecipeResolver.scaleMode(
            DeviceState.READY, ScaleCapabilities(weight = true, deviceFlow = true), mockMode = true))
        assertFalse(MachineLeverRecipeResolver.scaleMode(
            DeviceState.DISCONNECTED, ScaleCapabilities(weight = true, deviceFlow = true), mockMode = true))
    }

    @Test fun factoryRecipePreservesTargetWeightAndMatchesOfficialScaleAwareWaterLimit() {
        val library = factoryLibrary()

        val withScale = requireNotNull(MachineLeverRecipeResolver.resolve(library, "factory-v3-001", scaleMode = true))
        assertEquals(144, withScale.wireProfile.maximumWaterMl)
        assertEquals(3600, withScale.targetHundredthsGram)
        assertEquals(0, withScale.compensationHundredthsGram)
        assertEquals(
            "08025C0090005A3C000001F41900C80000000084",
            StoredLeverRecipeFormat.candidate(withScale.wireProfile.parameters).hex(),
        )

        val withoutScale = requireNotNull(MachineLeverRecipeResolver.resolve(library, "factory-v3-001", scaleMode = false))
        assertEquals(70, withoutScale.wireProfile.maximumWaterMl)
        assertEquals(3600, withoutScale.targetHundredthsGram)
        assertEquals(0, withoutScale.compensationHundredthsGram)
        assertEquals(
            "08025C0046005A3C000001F41900C80000000052",
            StoredLeverRecipeFormat.candidate(withoutScale.wireProfile.parameters).hex(),
        )
    }

    @Test fun customCurvesPreserveTargetWeightAndCompensationRegardlessOfSendTimeScale() {
        val pressureDoc = CustomCurveDocument(
            id = "draft-00000000-0000-4000-8000-000000000010",
            name = "Custom Pressure",
            temperatureC = 92,
            targetHundredthsGram = 3000,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(90, 500), CustomCurveDocument.Stage(60, 200)),
        )
        val schema3Doc = CustomCurveDocument(
            id = "draft-00000000-0000-4000-8000-000000000011",
            name = "Custom Flow Comp",
            temperatureC = 93,
            targetHundredthsGram = 3200,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(85, 550)),
            totalWaterLimitMl = 70,
            configuration = CustomCurveDocument.Configuration(
                pressureLogic = true,
                variableFlowLogic = false,
                firstSegmentFlowMode = false,
                preinfusionSeconds = 4,
                firstDurationSeconds = 8,
                compensationHundredthsGram = 150,
                inactiveStages = listOf(CustomCurveDocument.Stage(0, 0), CustomCurveDocument.Stage(0, 0)),
            ),
        )
        val noWeightDoc = pressureDoc.copy(
            id = "draft-00000000-0000-4000-8000-000000000012",
            name = "Water Only",
            targetHundredthsGram = 0,
        )
        val drafts = listOf(pressureDoc, schema3Doc, noWeightDoc).map { doc ->
            CurveLibraryItem(doc.id, doc.name, "local-draft", "", null, customDocument = doc)
        }
        val library = CurveLibrary(emptyList(), draftsProvider = { drafts }, enableCustomPressureExecution = true)

        val pScale = requireNotNull(MachineLeverRecipeResolver.resolve(library, pressureDoc.id, scaleMode = true))
        val pNoScale = requireNotNull(MachineLeverRecipeResolver.resolve(library, pressureDoc.id, scaleMode = false))
        assertEquals(120, pScale.wireProfile.maximumWaterMl)
        assertEquals(70, pNoScale.wireProfile.maximumWaterMl)
        assertEquals(3000, pScale.targetHundredthsGram)
        assertEquals(3000, pNoScale.targetHundredthsGram)

        val s3Scale = requireNotNull(MachineLeverRecipeResolver.resolve(library, schema3Doc.id, scaleMode = true))
        val s3NoScale = requireNotNull(MachineLeverRecipeResolver.resolve(library, schema3Doc.id, scaleMode = false))
        assertEquals(128, s3Scale.wireProfile.maximumWaterMl)
        assertEquals(70, s3NoScale.wireProfile.maximumWaterMl)
        assertEquals(3200, s3Scale.targetHundredthsGram)
        assertEquals(3200, s3NoScale.targetHundredthsGram)
        assertEquals(150, s3Scale.compensationHundredthsGram)
        assertEquals(150, s3NoScale.compensationHundredthsGram)

        val zeroScale = requireNotNull(MachineLeverRecipeResolver.resolve(library, noWeightDoc.id, scaleMode = true))
        assertEquals(70, zeroScale.wireProfile.maximumWaterMl)
        assertEquals(0, zeroScale.targetHundredthsGram)
    }

    @Test fun persistedLeverSnapshotArmsRightLeverAutoTareAndTargetWeightStop() {
        val library = factoryLibrary()
        val resolved = requireNotNull(MachineLeverRecipeResolver.resolve(library, "factory-v3-001", scaleMode = true))
        val frameHex = StoredLeverRecipeFormat.candidate(resolved.wireProfile.parameters).hex()

        val disk = MemoryStorage()
        val store = MachineLeverRecipeStore(disk)
        val address = "AA:BB:CC:DD:EE:FF"
        val token = requireNotNull(store.begin(MachineLeverRecipeStore.Snapshot(
            address = address,
            curveId = resolved.wireProfile.id,
            name = resolved.wireProfile.name,
            frameHex = frameHex,
            createdAtMs = 1_796_650_000_000L,
            firmware = "1.1.6",
            targetHundredthsGram = resolved.targetHundredthsGram,
            compensationHundredthsGram = resolved.compensationHundredthsGram,
        )))
        assertTrue(store.complete(token, MachineLeverRecipeStore.State.SENT))

        val reloaded = MachineLeverRecipeStore(disk)
        val sent = requireNotNull(reloaded.authoritativeSentFor(address)).snapshot
        assertEquals(3600, sent.targetHundredthsGram)

        val expectation = requireNotNull(RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(
            sent.frameHex, sent.targetHundredthsGram, sent.compensationHundredthsGram,
        ))
        val controller = RightLeverAutoController()
        controller.begin(
            id = "shot-1",
            startedAtMs = 1_000L,
            expectation = expectation,
            initialElapsedSeconds = 0,
            scaleReadyAtStart = true,
            initialScaleEpoch = 1L,
        )
        // Real 0x80 right-lever frame from firmware 1.1.6 (slot 9, mode 0x40, 92 C).
        assertNull(controller.observeMachineFrame(decodeExtraction("800809000000000023a227405c"), 1_000L))
        assertTrue(controller.weightStopArmed)
        assertEquals(3600, controller.targetHundredthsGram)

        // 1.5s automatic tare.
        assertEquals(
            RightLeverAutoController.Action.TARE,
            controller.evaluate(2_500L, true, true, true, WeightReading(12_000, 2_450L), scaleEpoch = 1L),
        )
        controller.onTareResult(succeeded = true, atMs = 2_550L)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(2_700L, true, true, true, WeightReading(0, 2_650L), scaleEpoch = 1L),
        )
        assertTrue(controller.tareConfirmed)

        // Reaching 36.0g after minimum brew time triggers target-weight stop.
        assertNull(controller.observeMachineFrame(decodeExtraction("800809001e4f02a323480e405c"), 31_000L))
        assertEquals(
            RightLeverAutoController.Action.STOP_TARGET_WEIGHT,
            controller.evaluate(31_000L, true, true, true, WeightReading(3_600, 30_950L), scaleEpoch = 1L),
        )
    }
}
