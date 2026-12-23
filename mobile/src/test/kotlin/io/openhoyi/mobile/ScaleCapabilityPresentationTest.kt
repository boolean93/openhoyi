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

    @Test fun acaiaApTagsShowManualOnlyTareBatteryAndNoTargetStop() {
        val tags = ScaleCapabilityPresentation.tagsForProtocol(AcaiaPearlScaleProtocolAdapter.id)
        assertEquals(
            listOf(
                R.string.scale_tag_live_weight,
                R.string.scale_tag_manual_tare,
                R.string.scale_tag_no_target_stop,
                R.string.scale_tag_battery,
                R.string.scale_tag_community_protocol,
            ),
            tags.map { it.labelRes },
        )
        assertTrue(tags[1].supported)
        assertTrue(!tags[2].supported)
        assertTrue(tags[3].supported)
    }

    @Test fun acaiaATagsShowRemoteTareAndBatteryWithoutTargetStop() {
        val tags = ScaleCapabilityPresentation.tagsForProtocol(AcaiaLegacyScaleProtocolAdapter.id)
        assertEquals(
            listOf(
                R.string.scale_tag_live_weight,
                R.string.scale_tag_remote_tare,
                R.string.scale_tag_no_target_stop,
                R.string.scale_tag_battery,
                R.string.scale_tag_community_protocol,
            ),
            tags.map { it.labelRes },
        )
    }

    @Test fun felicitaDiFluidAndTimemoreEspExposeTargetStopAndBatteryWithCommunityBadge() {
        for (id in listOf(
            FelicitaScaleProtocolAdapter.id,
            DiFluidScaleProtocolAdapter.id,
            DiFluidTiScaleProtocolAdapter.id,
            TimemoreEspScaleProtocolAdapter.id,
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

    @Test fun timemoreDotAndBookooUltraMarkNoTargetStopClearly() {
        for (id in listOf(TimemoreDotScaleProtocolAdapter.id, BookooUltraLegacyScaleProtocolAdapter.id)) {
            val labels = ScaleCapabilityPresentation.tagsForProtocol(id).map { it.labelRes }
            assertEquals(
                listOf(
                    R.string.scale_tag_live_weight,
                    R.string.scale_tag_remote_tare,
                    R.string.scale_tag_no_target_stop,
                    R.string.scale_tag_battery,
                    R.string.scale_tag_community_protocol,
                ),
                labels,
            )
        }
    }

    @Test fun readOnlyProfilesHighlightManualTareOnScaleAsCaution() {
        val felicitaTags = ScaleCapabilityPresentation.tagsForProtocol(FelicitaReadOnlyScaleProtocolAdapter.id)
        assertEquals(
            listOf(
                R.string.scale_tag_read_only_weight,
                R.string.scale_tag_tare_on_scale,
                R.string.scale_tag_no_target_stop,
                R.string.scale_tag_battery,
            ),
            felicitaTags.map { it.labelRes },
        )
        assertTrue(felicitaTags[1].caution)
        assertTrue(!felicitaTags[1].supported)
        assertTrue(felicitaTags[3].supported)

        val timemoreTags = ScaleCapabilityPresentation.tagsForProtocol(TimemoreLegacyReadOnlyScaleProtocolAdapter.id)
        assertEquals(
            listOf(
                R.string.scale_tag_read_only_weight,
                R.string.scale_tag_tare_on_scale,
                R.string.scale_tag_no_target_stop,
            ),
            timemoreTags.map { it.labelRes },
        )
        assertTrue(timemoreTags[1].caution)
        assertTrue(!timemoreTags[1].supported)
    }

    @Test fun unknownOrNullProtocolReturnsEmptyTags() {
        assertTrue(ScaleCapabilityPresentation.tagsForProtocol(null).isEmpty())
        assertTrue(ScaleCapabilityPresentation.tagsForProtocol("unknown-scale").isEmpty())
    }
}
