package io.openhoyi.mobile

import io.openhoyi.session.AcaiaLegacyScaleProtocolAdapter
import io.openhoyi.session.AcaiaPearlScaleProtocolAdapter
import io.openhoyi.session.BookooScaleProtocolAdapter
import io.openhoyi.session.BookooUltraLegacyScaleProtocolAdapter
import io.openhoyi.session.DiFluidScaleProtocolAdapter
import io.openhoyi.session.DiFluidTiScaleProtocolAdapter
import io.openhoyi.session.FelicitaReadOnlyScaleProtocolAdapter
import io.openhoyi.session.FelicitaScaleProtocolAdapter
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
}
