package io.openhoyi.mobile

import io.openhoyi.session.AcaiaLegacyScaleProtocolAdapter
import io.openhoyi.session.AcaiaPearlScaleProtocolAdapter
import io.openhoyi.session.BookooScaleProtocolAdapter
import io.openhoyi.session.BookooUltraLegacyScaleProtocolAdapter
import io.openhoyi.session.DiFluidScaleProtocolAdapter
import io.openhoyi.session.DiFluidTiScaleProtocolAdapter
import io.openhoyi.session.FelicitaScaleProtocolAdapter
import io.openhoyi.session.FelicitaReadOnlyScaleProtocolAdapter
import io.openhoyi.session.TimemoreDotScaleProtocolAdapter
import io.openhoyi.session.TimemoreEspScaleProtocolAdapter
import io.openhoyi.session.TimemoreLegacyReadOnlyScaleProtocolAdapter
import org.junit.Assert.*
import org.junit.Test

class ScaleCandidateStatusTest {
    @Test fun labelsDocumentedTargetAndReadOnlyWithoutGrantingCapabilities() {
        assertEquals(R.string.scale_documented_target_live, ScaleCandidateStatus.resource(FelicitaScaleProtocolAdapter.id))
        assertEquals(R.string.scale_documented_target_live, ScaleCandidateStatus.resource(DiFluidScaleProtocolAdapter.id))
        assertEquals(R.string.scale_documented_target_live, ScaleCandidateStatus.resource(DiFluidTiScaleProtocolAdapter.id))
        assertEquals(R.string.scale_documented_target_live, ScaleCandidateStatus.resource(TimemoreEspScaleProtocolAdapter.id))
        assertEquals(R.string.scale_documented_target_live, ScaleCandidateStatus.resource(BookooUltraLegacyScaleProtocolAdapter.id))
        assertEquals(R.string.scale_documented_target_live, ScaleCandidateStatus.resource(TimemoreDotScaleProtocolAdapter.id))
        assertEquals(R.string.scale_documented_target_live, ScaleCandidateStatus.resource(AcaiaLegacyScaleProtocolAdapter.id))
        assertEquals(R.string.scale_documented_target_live, ScaleCandidateStatus.resource(AcaiaPearlScaleProtocolAdapter.id))
        assertEquals(R.string.scale_read_only_software_live, ScaleCandidateStatus.resource(FelicitaReadOnlyScaleProtocolAdapter.id))
        assertEquals(R.string.scale_read_only_software_live, ScaleCandidateStatus.resource(TimemoreLegacyReadOnlyScaleProtocolAdapter.id))
        assertNull(ScaleCandidateStatus.resource(BookooScaleProtocolAdapter.id))
        assertNull(ScaleCandidateStatus.resource(null))
    }
}
