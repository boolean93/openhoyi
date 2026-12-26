package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class HomeLeverShortcutTest {
    private class MemoryLeverStorage : MachineLeverRecipeStore.Storage {
        var raw: String? = null
        override fun read(): String? = raw
        override fun write(value: String): Boolean { raw = value; return true }
    }

    private class MemoryCustomStorage : CustomCurveStore.Storage {
        var raw: String? = null
        override fun read(): String? = raw
        override fun write(value: String) { raw = value }
    }

    private val address = "AA:BB:CC:DD:EE:01"
    private val otherAddress = "AA:BB:CC:DD:EE:02"
    private val frameHex = "08825c0046031e5a0000009608019000000000d8"

    private fun draft(
        id: String = "draft-00000000-0000-4000-8000-000000000001",
        name: String = "Lever Draft",
        temperatureC: Int = 92,
        mode: CustomCurveDocument.ControlMode = CustomCurveDocument.ControlMode.PRESSURE,
        stages: List<CustomCurveDocument.Stage> = listOf(
            CustomCurveDocument.Stage(30, 150),
            CustomCurveDocument.Stage(90, 400),
        ),
    ) = CustomCurveDocument(id, name, temperatureC, 3600, mode, stages, totalWaterLimitMl = 70)

    private fun snapshot(
        curveId: String,
        name: String = "Lever Draft",
        device: String = address,
    ) = MachineLeverRecipeStore.Snapshot(device, curveId, name, frameHex, 1234L, "1.1.5")

    private fun library(customStore: CustomCurveStore) = CurveLibrary(
        emptyList(),
        draftsProvider = customStore::items,
        enableCustomPressureExecution = true,
    )

    @Test fun firstUnacknowledgedUnknownIsVisibleAndOpensDetailsThenHidesAfterAck() {
        val leverStore = MachineLeverRecipeStore(MemoryLeverStorage())
        val customStore = CustomCurveStore(MemoryCustomStorage())
        val doc = draft()
        customStore.save(doc)
        val curves = library(customStore)

        val token = requireNotNull(leverStore.begin(snapshot(doc.id, doc.name)))
        assertFalse(HomeLeverShortcut.isVisible(leverStore.recordFor(address), leverStore.attemptFor(address)))
        assertEquals(
            HomeLeverShortcut.TapAction.Blocked(R.string.lever_sending),
            HomeLeverShortcut.decideTap(address, leverStore, curves),
        )

        assertTrue(leverStore.complete(token, MachineLeverRecipeStore.State.UNKNOWN))
        assertTrue(HomeLeverShortcut.isVisible(leverStore.recordFor(address), leverStore.attemptFor(address)))
        assertFalse(HomeLeverShortcut.isVisible(leverStore.recordFor(otherAddress), leverStore.attemptFor(otherAddress)))
        assertEquals(
            HomeLeverShortcut.TapAction.OpenDetails(),
            HomeLeverShortcut.decideTap(address, leverStore, curves),
        )

        assertTrue(leverStore.acknowledge(token))
        assertFalse(HomeLeverShortcut.isVisible(leverStore.recordFor(address), leverStore.attemptFor(address)))
        assertEquals(HomeLeverShortcut.TapAction.Ignore, HomeLeverShortcut.decideTap(address, leverStore, curves))
    }

    @Test fun sentFactoryCurveLaunchesViaSlotSeven() {
        val leverStore = MachineLeverRecipeStore(MemoryLeverStorage())
        val factoryCurves = File("src/main/assets/factory_curves_v3.tsv").inputStream().use(FactoryCurveCatalog::load)
        val proof = File("src/main/assets/factory_wire_v1.tsv").inputStream().use { FactoryWireProof.load(it, factoryCurves) }
        val curves = CurveLibrary(factoryCurves, proof)
        val factoryId = "factory-v3-001"
        val factoryItem = requireNotNull(curves.find(factoryId))

        val token = requireNotNull(leverStore.begin(snapshot(factoryId, factoryItem.name)))
        assertTrue(leverStore.complete(token, MachineLeverRecipeStore.State.SENT))

        val action = HomeLeverShortcut.decideTap(address, leverStore, curves) as HomeLeverShortcut.TapAction.Launch
        assertEquals(address, action.address)
        assertEquals(factoryId, action.item.id)
        assertEquals(leverStore.recordFor(address), action.record)
        assertNotNull(curves.resolve(action.item.id, false, 7))
    }

    @Test fun editedCustomDraftLaunchesLatestVersionWithoutFingerprintBlock() {
        val leverStore = MachineLeverRecipeStore(MemoryLeverStorage())
        val customStore = CustomCurveStore(MemoryCustomStorage())
        val original = draft(name = "Original Lever", temperatureC = 92)
        customStore.save(original)
        val curves = library(customStore)

        val token = requireNotNull(leverStore.begin(snapshot(original.id, original.name)))
        assertTrue(leverStore.complete(token, MachineLeverRecipeStore.State.SENT))

        val edited = original.copy(
            name = "Edited Lever",
            temperatureC = 94,
            stages = listOf(CustomCurveDocument.Stage(40, 200), CustomCurveDocument.Stage(85, 350)),
        )
        customStore.save(edited)

        val action = HomeLeverShortcut.decideTap(address, leverStore, curves) as HomeLeverShortcut.TapAction.Launch
        assertEquals(original.id, action.item.id)
        assertEquals("Edited Lever", action.item.name)
        val resolved = requireNotNull(curves.resolve(action.item.id, false, 7))
        assertEquals(94, resolved.temperatureC)
        assertEquals(40, resolved.parameters.target1)
        assertEquals(85, resolved.parameters.target2)
        assertEquals(7, resolved.parameters.slot)
    }

    @Test fun deletedOrUnstartableCurveFallsBackToDetailsWithUnavailableMessage() {
        val leverStore = MachineLeverRecipeStore(MemoryLeverStorage())
        val customStore = CustomCurveStore(MemoryCustomStorage())
        val doc = draft()
        customStore.save(doc)
        val curves = library(customStore)

        val token = requireNotNull(leverStore.begin(snapshot(doc.id, doc.name)))
        assertTrue(leverStore.complete(token, MachineLeverRecipeStore.State.SENT))

        // Deleted custom draft falls back to details dialog with unavailable hint.
        customStore.delete(doc.id, emptyMap())
        assertNull(curves.find(doc.id))
        assertEquals(
            HomeLeverShortcut.TapAction.OpenDetails(unavailableMessageRes = R.string.curve_slot_unavailable),
            HomeLeverShortcut.decideTap(address, leverStore, curves),
        )

        // Unstartable draft (FLOW_RAW) also falls back to details dialog with unavailable hint.
        val unstartable = draft(
            id = "draft-00000000-0000-4000-8000-000000000002",
            mode = CustomCurveDocument.ControlMode.FLOW_RAW,
        )
        customStore.save(unstartable)
        val unstartableToken = requireNotNull(leverStore.begin(snapshot(unstartable.id, unstartable.name)))
        assertTrue(leverStore.complete(unstartableToken, MachineLeverRecipeStore.State.SENT))
        assertEquals(
            HomeLeverShortcut.TapAction.OpenDetails(unavailableMessageRes = R.string.curve_slot_unavailable),
            HomeLeverShortcut.decideTap(address, leverStore, curves),
        )
    }

    @Test fun subsequentUnknownOpensDetailsBeforeAndAfterAckWhileFailedKeepsLastSentLaunchable() {
        val leverStore = MachineLeverRecipeStore(MemoryLeverStorage())
        val customStore = CustomCurveStore(MemoryCustomStorage())
        val doc = draft()
        customStore.save(doc)
        val curves = library(customStore)

        val sentToken = requireNotNull(leverStore.begin(snapshot(doc.id, doc.name)))
        assertTrue(leverStore.complete(sentToken, MachineLeverRecipeStore.State.SENT))

        val unknownToken = requireNotNull(leverStore.begin(snapshot(doc.id, "Uncertain")))
        assertTrue(leverStore.complete(unknownToken, MachineLeverRecipeStore.State.UNKNOWN))
        assertEquals(
            HomeLeverShortcut.TapAction.OpenDetails(),
            HomeLeverShortcut.decideTap(address, leverStore, curves),
        )

        assertTrue(leverStore.acknowledge(unknownToken))
        // Tile still renders "待核对" for acknowledged UNKNOWN, so tapping opens details rather than stale curve.
        assertEquals(
            HomeLeverShortcut.TapAction.OpenDetails(),
            HomeLeverShortcut.decideTap(address, leverStore, curves),
        )

        // A later FAILED attempt keeps the last SENT record active on the tile and launchable.
        val failedToken = requireNotNull(leverStore.begin(snapshot(doc.id, "Failed")))
        assertTrue(leverStore.complete(failedToken, MachineLeverRecipeStore.State.FAILED))
        val launch = HomeLeverShortcut.decideTap(address, leverStore, curves) as HomeLeverShortcut.TapAction.Launch
        assertEquals(doc.id, launch.item.id)
    }

    @Test fun disconnectedOrOtherDeviceUnresolvedBlocksOrIgnoresSafely() {
        val leverStore = MachineLeverRecipeStore(MemoryLeverStorage())
        val customStore = CustomCurveStore(MemoryCustomStorage())
        val doc = draft()
        customStore.save(doc)
        val curves = library(customStore)

        assertEquals(HomeLeverShortcut.TapAction.Ignore, HomeLeverShortcut.decideTap(null, leverStore, curves))

        val sentToken = requireNotNull(leverStore.begin(snapshot(doc.id, doc.name, address)))
        assertTrue(leverStore.complete(sentToken, MachineLeverRecipeStore.State.SENT))

        val otherUnknown = requireNotNull(leverStore.begin(snapshot(doc.id, "Other", otherAddress)))
        assertTrue(leverStore.complete(otherUnknown, MachineLeverRecipeStore.State.UNKNOWN))
        assertEquals(
            HomeLeverShortcut.TapAction.Blocked(R.string.lever_unresolved),
            HomeLeverShortcut.decideTap(address, leverStore, curves),
        )
    }

    @Test fun oneTapPreferenceAndLeverStateChangeControlDirectStartPermit() {
        val leverStore = MachineLeverRecipeStore(MemoryLeverStorage())
        val customStore = CustomCurveStore(MemoryCustomStorage())
        val doc = draft()
        customStore.save(doc)
        val curves = library(customStore)

        val sentToken = requireNotNull(leverStore.begin(snapshot(doc.id, doc.name)))
        assertTrue(leverStore.complete(sentToken, MachineLeverRecipeStore.State.SENT))
        val launch = HomeLeverShortcut.decideTap(address, leverStore, curves) as HomeLeverShortcut.TapAction.Launch

        var pref = ShortcutStartPolicy.Preference(false)
        val prefs = ShortcutStartPreferences({ pref }, { pref = it; true }, ShortcutPreferenceSafety())
        assertFalse(prefs.read().startsOnTap)

        assertTrue(prefs.choose(true))
        assertTrue(prefs.read().startsOnTap)

        val permit = ShortcutStartPermit(0L, { 0L }) {
            prefs.read().startsOnTap &&
                !leverStore.blocked &&
                leverStore.attemptFor(address)?.state != MachineLeverRecipeStore.State.UNKNOWN &&
                leverStore.recordFor(address) == launch.record &&
                curves.find(launch.item.id)?.let(curves::canStart) == true
        }
        assertTrue(permit.claim())
        assertTrue(permit.allows())

        // A new lever write starting mid-flight revokes the pending direct-start permit.
        val pendingToken = requireNotNull(leverStore.begin(snapshot(doc.id, "In flight")))
        assertFalse(permit.allows())
        assertTrue(leverStore.complete(pendingToken, MachineLeverRecipeStore.State.FAILED))
        // Revocation never reverses.
        assertFalse(permit.allows())
    }
}
