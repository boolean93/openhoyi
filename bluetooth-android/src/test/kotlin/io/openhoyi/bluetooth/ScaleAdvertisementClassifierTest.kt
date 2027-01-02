package io.openhoyi.bluetooth

import io.openhoyi.session.*
import org.junit.Assert.*
import org.junit.Test

class ScaleAdvertisementClassifierTest {
    @org.junit.Test fun discoveryNameFallbackAndPrecedence() {
        for(name in listOf("Microbalance","difluid","Mb Ti")) {
            assertEquals(name,ScaleAdvertisementClassifier.discoveryName(name,null))
            assertEquals(name,ScaleAdvertisementClassifier.discoveryName(null,name))
            assertEquals(ScaleAdvertisementClassifier.protocolId(name),ScaleAdvertisementClassifier.protocolId(ScaleAdvertisementClassifier.discoveryName(name,null)))
        }
        assertEquals("Mb Ti",ScaleAdvertisementClassifier.discoveryName("difluid","Mb Ti"))
        assertEquals("difluid",ScaleAdvertisementClassifier.discoveryName("unknown","difluid"))
        assertEquals("difluid",ScaleAdvertisementClassifier.discoveryName("  ","difluid"))
        assertEquals("difluid",ScaleAdvertisementClassifier.discoveryName("HOYI","difluid"))
        assertEquals("HOYI",ScaleAdvertisementClassifier.discoveryName("difluid","HOYI"))
        assertEquals("difluid",ScaleAdvertisementClassifier.discoveryName("difluid","unknown"))
        for(name in listOf("BOOKOO","ULTRA","FELICITA","LUNAR","PROCHBT","Mb Ti","Microbalance","difluid","TIMEMORE DOT","TIMEMORE BASIC 3 LINK","TIMEMORE ESP","TES015","timemore scale","HOYI")) {
            assertEquals(name,ScaleAdvertisementClassifier.discoveryName("unknown",name))
            assertEquals(name,ScaleAdvertisementClassifier.discoveryName(name,"unknown"))
        }
        assertNull(ScaleAdvertisementClassifier.protocolId(ScaleAdvertisementClassifier.discoveryName(null,null)))
        assertNull(ScaleAdvertisementClassifier.protocolId(ScaleAdvertisementClassifier.discoveryName("unknown",null)))
    }
    @Test fun freshFelicitaSelectionUsesNewManualTareProfileButOldPersistedProfileStaysReadOnly() {
        assertEquals(FelicitaScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("FELICITA"))
        assertEquals(FelicitaScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("felicita arc"))
        assertFalse(FelicitaScaleProtocolAdapter.transportVerified)
        assertTrue(FelicitaReadOnlyScaleProtocolAdapter.readOnlyTransport)
    }
    @Test fun legacyExecutableScanAliasesSelectFixedProfilesWithoutGrantingBookooControlToUltra() {
        for(name in listOf("PROCHBT","ACAIA"))assertEquals(AcaiaLegacyScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId(name))
        for(name in listOf("LUNAR","PEARL","PYXIS","Acaia Lunar"))assertEquals(AcaiaPearlScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId(name))
        for(name in listOf("Microbalance","difluid"))assertEquals(DiFluidScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId(name))
        assertEquals(DiFluidTiScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("Mb Ti"))
        assertEquals(BookooUltraLegacyScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("ULTRA"))
        assertFalse(BookooUltraLegacyScaleProtocolAdapter.capabilities.validatedWeightControl)
    }
    @Test fun timemoreNamesChooseOnlyEvidencedModelsWithoutGuessingFamilyOrNonBleProducts() {
        for(name in listOf("TIMEMORE DOT","DOT","TES017","Timemore-DOT-1234"))
            assertEquals(TimemoreDotScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId(name))
        for(name in listOf("TIMEMORE Basic3 Link","Basic 3 Link","TES016"))
            assertEquals(TimemoreBasicLinkScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId(name))
        for(name in listOf("BM-ESP","TIMEMORE ESP","TIMEMORE_ESP","Timemore-ESP-1234","Black Mirror ESP","TIMEMORE Black Mirror ESP","TES015","TIMEMORE TES015","ESPRO","TIMEMORE ESPRO"))
            assertEquals(TimemoreEspScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId(name))
        assertEquals(TimemoreLegacyReadOnlyScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("timemore scale"))
        for(name in listOf("TIMEMORE","TIMEMORE Basic2","TIMEMORE Nano","TIMEMORE Mini","TIMEMORE Basic4","Black Mirror 2","FFF0","ESP","ESP32","ESP-WROOM"))
            assertNull(ScaleAdvertisementClassifier.protocolId(name))
    }
    @Test fun timemoreManufacturerDataIdentifies2025ModelsOnlyWithFff0Service() {
        val fff0 = listOf(ScaleAdvertisementClassifier.TIMEMORE_SERVICE_UUID)
        assertEquals(TimemoreDotScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("Renamed Scale",fff0,byteArrayOf(2,1,1)))
        assertEquals(TimemoreBasicLinkScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("Renamed Scale",fff0,byteArrayOf(1,2)))
        assertEquals(TimemoreEspScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("BM-ESP",fff0,byteArrayOf(2,3,3)))
        assertEquals(TimemoreEspScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("BM-ESP",fff0,byteArrayOf(1,3,3)))
        assertEquals(TimemoreEspScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("Renamed Scale",fff0,byteArrayOf(2,3,1)))
        // Live renamed scale keeps its new local name over a stale cached name.
        assertEquals("Bar Scale",ScaleAdvertisementClassifier.discoveryName("TIMEMORE ESP","Bar Scale",fff0,byteArrayOf(2,3)))
        assertEquals("Bar Scale",ScaleAdvertisementClassifier.discoveryName("BOOKOO","Bar Scale",fff0,byteArrayOf(2,3)))
        // Blank packets (ADV_IND before SCAN_RSP) and HOYI coffee machine names never classify as Timemore scales.
        assertNull(ScaleAdvertisementClassifier.protocolId("",fff0,byteArrayOf(1,3)))
        assertNull(ScaleAdvertisementClassifier.protocolId("   ",fff0,byteArrayOf(2,3)))
        assertNull(ScaleAdvertisementClassifier.protocolId("HOYI-1234",fff0,byteArrayOf(2,3)))
        // Missing FFF0 service, invalid broadcast type or unknown model code must not match.
        assertNull(ScaleAdvertisementClassifier.protocolId("Renamed Scale",emptyList(),byteArrayOf(2,3)))
        assertNull(ScaleAdvertisementClassifier.protocolId("Renamed Scale",fff0,byteArrayOf(0,3)))
        assertNull(ScaleAdvertisementClassifier.protocolId("Renamed Scale",fff0,byteArrayOf(3,3)))
        assertNull(ScaleAdvertisementClassifier.protocolId("Renamed Scale",fff0,byteArrayOf(2,4)))
        assertNull(ScaleAdvertisementClassifier.protocolId("Renamed Scale",fff0,byteArrayOf(2)))
        // Explicit non-Timemore names remain unaffected even if 0xFFFF metadata collides.
        assertEquals(BookooScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("BOOKOO MINI",fff0,byteArrayOf(2,3)))
    }
    @Test fun timemoreScanDiagnosticLogsOnlyTimemoreCandidatesAndBoundsOutput() {
        val fff0 = listOf(ScaleAdvertisementClassifier.TIMEMORE_SERVICE_UUID)
        assertNull(ScaleAdvertisementClassifier.timemoreScanDiagnostic("ESP32-Dev","ESP32-Dev",emptyList(),byteArrayOf(2,3),null))
        assertNull(ScaleAdvertisementClassifier.timemoreScanDiagnostic("BOOKOO MINI","BOOKOO MINI",emptyList(),null,BookooScaleProtocolAdapter.id))
        val matched = ScaleAdvertisementClassifier.timemoreScanDiagnostic("TIMEMORE ESP","Bar\nScale",fff0,byteArrayOf(2,3,1),TimemoreEspScaleProtocolAdapter.id)
        assertEquals("proto=timemore-esp fff0=true mfg=020301 local=Bar Scale cached=TIMEMORE ESP", matched)
        assertEquals("proto=timemore-esp fff0=false mfg=none local=BM-ESP cached=BM-ESP",
            ScaleAdvertisementClassifier.timemoreScanDiagnostic("BM-ESP","BM-ESP",emptyList(),null,TimemoreEspScaleProtocolAdapter.id))
        val unmatched = ScaleAdvertisementClassifier.timemoreScanDiagnostic(null,"",fff0,byteArrayOf(2,9),null)
        assertEquals("proto=none fff0=true mfg=0209 local=<blank> cached=<null>", unmatched)
    }
    @Test fun scaleScanDiagnosticLogsNonTimemoreCandidatesWithoutMac() {
        assertNull(ScaleAdvertisementClassifier.scaleScanDiagnostic("ESP32-Dev","ESP32-Dev",emptyList(),null))
        assertNull(ScaleAdvertisementClassifier.scaleScanDiagnostic("BM-ESP","BM-ESP",listOf(ScaleAdvertisementClassifier.TIMEMORE_SERVICE_UUID),TimemoreEspScaleProtocolAdapter.id))
        val acaia = ScaleAdvertisementClassifier.scaleScanDiagnostic(
            "PEARL-1234",
            "PEARL\nS",
            listOf(AcaiaPearlScaleProtocolAdapter.writeEndpoint.service),
            AcaiaPearlScaleProtocolAdapter.id,
        )
        assertEquals("proto=acaia-ap-legacy uuids=49535343 local=PEARL S cached=PEARL-1234", acaia)
        val serviceHint = ScaleAdvertisementClassifier.scaleScanDiagnostic(
            null,
            "Renamed",
            listOf(DiFluidScaleProtocolAdapter.writeEndpoint.service),
            null,
        )
        assertEquals("proto=none uuids=000000ee local=Renamed cached=<null>", serviceHint)
    }
    @Test fun existingBookooNamesKeepTheirProtocolAndOtherFamiliesAreNotGuessed() {
        assertEquals(BookooScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("BOOKOO MINI"))
        assertEquals(BookooScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("bookoo"))
        for(name in listOf("HOYI","","unknown"))assertNull(ScaleAdvertisementClassifier.protocolId(name))
    }

    @Test fun lumicurveCandidateNamesClassifyStrictlyWithoutStealingTimemoreOrMavoAppliances() {
        for(name in listOf("LC-3456","lc-ab12"))
            assertEquals(name,LumicurveScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId(name))
        assertEquals(
            LumicurveScaleProtocolAdapter.id,
            ScaleAdvertisementClassifier.protocolId("LC-3456", address = "C0:FF:EE:12:34:56"),
        )
        assertNull(ScaleAdvertisementClassifier.protocolId("LC-3457", address = "C0:FF:EE:12:34:56"))
        for(rejected in listOf("MAVO LUMICURVE","Lumicurve CK850","CK850","MAVO","MAVO Grinder"))
            assertNull(rejected,ScaleAdvertisementClassifier.protocolId(rejected))
        assertEquals(TimemoreDotScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("TIMEMORE DOT"))
        assertEquals(BookooScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("BOOKOO"))
        assertEquals("LC-3456",ScaleAdvertisementClassifier.discoveryName("C0:FF:EE:12:34:56","LC-3456",address="C0:FF:EE:12:34:56"))
        assertNull(ScaleAdvertisementClassifier.timemoreScanDiagnostic("LC-3456","LC-3456",
            listOf(ScaleAdvertisementClassifier.TIMEMORE_SERVICE_UUID),null,LumicurveScaleProtocolAdapter.id))
    }
}
