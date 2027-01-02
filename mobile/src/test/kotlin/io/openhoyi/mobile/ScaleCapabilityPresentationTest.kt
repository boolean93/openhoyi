package io.openhoyi.mobile

import io.openhoyi.session.AcaiaLegacyScaleProtocolAdapter
import io.openhoyi.session.AcaiaPearlScaleProtocolAdapter
import io.openhoyi.session.BookooScaleProtocolAdapter
import io.openhoyi.session.BookooUltraLegacyScaleProtocolAdapter
import io.openhoyi.session.DiFluidScaleProtocolAdapter
import io.openhoyi.session.DiFluidTiScaleProtocolAdapter
import io.openhoyi.session.FelicitaReadOnlyScaleProtocolAdapter
import io.openhoyi.session.FelicitaScaleProtocolAdapter
import io.openhoyi.session.LumicurveScaleProtocolAdapter
import io.openhoyi.session.TimemoreDotScaleProtocolAdapter
import io.openhoyi.session.TimemoreEspScaleProtocolAdapter
import io.openhoyi.session.TimemoreLegacyReadOnlyScaleProtocolAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScaleCapabilityPresentationTest {
    @Test fun bookooTagsReflectVerifiedTargetWeightAndBatteryWithoutCommunityBadge() {
        val tags = ScaleCapabilityPresentation.tagsForProtocol(BookooScaleProtocolAdapter.id)
        assertEquals(
            listOf(
                R.string.scale_tag_live_weight,
                R.string.scale_tag_remote_tare,
                R.string.scale_tag_target_stop,
                R.string.scale_tag_battery,
            ),
            tags.map { it.labelRes },
        )
        assertTrue(tags.all { it.supported && !it.caution })
    }

    @Test fun acaiaApAndATagsShowRemoteTareTargetStopBatteryAndCommunityBadge() {
        for (id in listOf(AcaiaPearlScaleProtocolAdapter.id, AcaiaLegacyScaleProtocolAdapter.id)) {
            val tags = ScaleCapabilityPresentation.tagsForProtocol(id)
            assertEquals(
                listOf(
                    R.string.scale_tag_live_weight,
                    R.string.scale_tag_remote_tare,
                    R.string.scale_tag_target_stop,
                    R.string.scale_tag_battery,
                    R.string.scale_tag_community_protocol,
                ),
                tags.map { it.labelRes },
            )
            assertTrue(tags[1].supported)
            assertTrue(tags[2].supported)
            assertTrue(tags[3].supported)
        }
    }

    @Test fun felicitaDiFluidTimemoreAndBookooUltraExposeTargetStopAndBatteryWithCommunityBadge() {
        for (id in listOf(
            FelicitaScaleProtocolAdapter.id,
            DiFluidScaleProtocolAdapter.id,
            DiFluidTiScaleProtocolAdapter.id,
            TimemoreDotScaleProtocolAdapter.id,
            TimemoreEspScaleProtocolAdapter.id,
            BookooUltraLegacyScaleProtocolAdapter.id,
        )) {
            assertEquals(
                listOf(
                    R.string.scale_tag_live_weight,
                    R.string.scale_tag_remote_tare,
                    R.string.scale_tag_target_stop,
                    R.string.scale_tag_battery,
                    R.string.scale_tag_community_protocol,
                ),
                ScaleCapabilityPresentation.tagsForProtocol(id).map { it.labelRes },
            )
        }
    }

    @Test fun readOnlyProfilesExposeSoftwareTareAndTargetStopWithUnitCautionWhenUnverified() {
        val felicitaTags = ScaleCapabilityPresentation.tagsForProtocol(FelicitaReadOnlyScaleProtocolAdapter.id)
        assertEquals(
            listOf(
                R.string.scale_tag_live_weight,
                R.string.scale_tag_software_tare,
                R.string.scale_tag_target_stop,
                R.string.scale_tag_battery,
            ),
            felicitaTags.map { it.labelRes },
        )
        assertTrue(felicitaTags.all { it.supported && !it.caution })

        val timemoreTags = ScaleCapabilityPresentation.tagsForProtocol(TimemoreLegacyReadOnlyScaleProtocolAdapter.id)
        assertEquals(
            listOf(
                R.string.scale_tag_live_weight,
                R.string.scale_tag_software_tare,
                R.string.scale_tag_target_stop,
                R.string.scale_tag_confirm_grams,
            ),
            timemoreTags.map { it.labelRes },
        )
        assertTrue(timemoreTags[1].supported)
        assertTrue(timemoreTags[2].supported)
        assertTrue(timemoreTags[3].caution)
        assertTrue(!timemoreTags[3].supported)
    }

    @Test fun unknownOrNullProtocolReturnsEmptyTags() {
        assertTrue(ScaleCapabilityPresentation.tagsForProtocol(null).isEmpty())
        assertTrue(ScaleCapabilityPresentation.tagsForProtocol("unknown-scale").isEmpty())
    }

    @Test fun lumicurveShowsStopByWeightCommunityAndBasicModeCautionTagsWithoutBattery() {
        val tags = ScaleCapabilityPresentation.tagsForProtocol(LumicurveScaleProtocolAdapter.id)
        assertEquals(
            listOf(
                R.string.scale_tag_live_weight,
                R.string.scale_tag_remote_tare,
                R.string.scale_tag_target_stop,
                R.string.scale_tag_community_protocol,
                R.string.scale_tag_basic_mode,
            ),
            tags.map { it.labelRes },
        )
        val target = tags.single { it.labelRes == R.string.scale_tag_target_stop }
        assertTrue(target.supported && !target.caution)
        val community = tags.single { it.labelRes == R.string.scale_tag_community_protocol }
        assertTrue(!community.supported && !community.caution)
        val basic = tags.single { it.labelRes == R.string.scale_tag_basic_mode }
        assertTrue(!basic.supported && basic.caution)
        assertTrue(tags.none { it.labelRes == R.string.scale_tag_battery })
        assertTrue(tags.none { it.labelRes == R.string.scale_tag_no_target_stop })
    }

    @Test fun chipStylePreservesClassicInactiveSurfaceAndUsesStudioWarmGrayAndBorderedInactive() {
        val ink = 0xFF111111.toInt()
        val muted = 0xFF666666.toInt()
        val selected = 0xFFE0E0E0.toInt()
        val live = 0xFF2F8057.toInt()
        val caution = 0xFFB86B14.toInt()

        val studioLightLive = ScaleCapabilityPresentation.chipStyle(true, false, ScaleStatusTone.LIVE, ink, muted, selected, live, caution)
        assertEquals(ink, studioLightLive.textColor)
        assertEquals(0xFFEAEAE6.toInt(), studioLightLive.fillColor)
        assertEquals(false, studioLightLive.strokeBorder)

        val studioDarkLive = ScaleCapabilityPresentation.chipStyle(true, true, ScaleStatusTone.LIVE, ink, muted, selected, live, caution)
        assertEquals(ink, studioDarkLive.textColor)
        assertEquals(0xFF26262A.toInt(), studioDarkLive.fillColor)
        assertEquals(false, studioDarkLive.strokeBorder)

        val studioInactive = ScaleCapabilityPresentation.chipStyle(true, false, ScaleStatusTone.INACTIVE, ink, muted, selected, live, caution)
        assertEquals(muted, studioInactive.textColor)
        assertEquals(android.graphics.Color.TRANSPARENT, studioInactive.fillColor)
        assertEquals(true, studioInactive.strokeBorder)

        val classicInactive = ScaleCapabilityPresentation.chipStyle(false, false, ScaleStatusTone.INACTIVE, ink, muted, selected, live, caution)
        assertEquals(muted, classicInactive.textColor)
        assertEquals(selected, classicInactive.fillColor)
        assertEquals(false, classicInactive.strokeBorder)
    }

    @Test fun quickReconnectOpensScanForUnreadyOrColdStartLumicurveInsteadOfFalseBasicModeError() {
        // Cold start or expired (>15s) cache for Lumicurve opens scan instead of blind connectScale.
        assertEquals(
            ScaleQuickReconnectAction.OPEN_SCAN,
            ScaleQuickReconnectPolicy.actionFor(
                protocolId = LumicurveScaleProtocolAdapter.id,
                serviceRunning = false,
                mockMode = false,
                scaleModeReady = false,
            ),
        )
        assertEquals(
            ScaleQuickReconnectAction.OPEN_SCAN,
            ScaleQuickReconnectPolicy.actionFor(
                protocolId = LumicurveScaleProtocolAdapter.id,
                serviceRunning = true,
                mockMode = false,
                scaleModeReady = false,
            ),
        )
        // Fresh Basic-mode advertisement allows direct quick reconnect.
        assertEquals(
            ScaleQuickReconnectAction.DIRECT_CONNECT,
            ScaleQuickReconnectPolicy.actionFor(
                protocolId = LumicurveScaleProtocolAdapter.id,
                serviceRunning = true,
                mockMode = false,
                scaleModeReady = true,
            ),
        )
        // Other protocols and mock mode keep direct reconnect.
        assertEquals(
            ScaleQuickReconnectAction.DIRECT_CONNECT,
            ScaleQuickReconnectPolicy.actionFor(
                protocolId = BookooScaleProtocolAdapter.id,
                serviceRunning = false,
                mockMode = false,
                scaleModeReady = false,
            ),
        )
        assertEquals(
            ScaleQuickReconnectAction.DIRECT_CONNECT,
            ScaleQuickReconnectPolicy.actionFor(
                protocolId = LumicurveScaleProtocolAdapter.id,
                serviceRunning = false,
                mockMode = true,
                scaleModeReady = false,
            ),
        )

        // Home inline candidate tap: stale basic candidate rescans, non-basic prompts basic mode, fresh connects.
        assertEquals(
            ScaleCandidateTapAction.RESCAN,
            ScaleQuickReconnectPolicy.candidateActionFor(
                protocolId = LumicurveScaleProtocolAdapter.id,
                mockMode = false,
                advertisedModeReady = true,
                liveModeReady = false,
            ),
        )
        assertEquals(
            ScaleCandidateTapAction.PROMPT_BASIC_MODE,
            ScaleQuickReconnectPolicy.candidateActionFor(
                protocolId = LumicurveScaleProtocolAdapter.id,
                mockMode = false,
                advertisedModeReady = false,
                liveModeReady = false,
            ),
        )
        assertEquals(
            ScaleCandidateTapAction.CONNECT,
            ScaleQuickReconnectPolicy.candidateActionFor(
                protocolId = LumicurveScaleProtocolAdapter.id,
                mockMode = false,
                advertisedModeReady = true,
                liveModeReady = true,
            ),
        )
        assertEquals(
            ScaleCandidateTapAction.CONNECT,
            ScaleQuickReconnectPolicy.candidateActionFor(
                protocolId = BookooScaleProtocolAdapter.id,
                mockMode = false,
                advertisedModeReady = false,
                liveModeReady = false,
            ),
        )
    }
}
