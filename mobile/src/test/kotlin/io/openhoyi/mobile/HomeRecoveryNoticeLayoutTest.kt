package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRecoveryNoticeLayoutTest {
    @Test
    fun topOverlayEndMarginClearsFloatingTodayMenuOnWideAndTabletLandscapeOnly() {
        // Tablet landscape (spaciousHome, pageSide = 22dp):
        // Floating todayMenuButton occupies 48dp + 16dp = 64dp on the right;
        // 22dp page padding + 54dp extra marginEnd = 76dp => 12dp gap from 48dp touch target.
        assertEquals(54, HomeTopBannerLayout.topOverlayEndMarginDp(phoneHome = false, shortHome = false, pageSideDp = 22))

        // Medium landscape (<800dp, not shortHome, pageSide = 12dp):
        // 12dp page padding + 64dp extra marginEnd = 76dp => same 12dp clearance.
        assertEquals(64, HomeTopBannerLayout.topOverlayEndMarginDp(phoneHome = false, shortHome = false, pageSideDp = 12))

        // Phone portrait: todayMenuButton lives inline in MachineModeHeader -> no extra margin needed.
        assertEquals(0, HomeTopBannerLayout.topOverlayEndMarginDp(phoneHome = true, shortHome = false, pageSideDp = 22))

        // Compact short landscape (720x360): todayMenuButton lives inside MachineHomeView.compactTopAction.
        assertEquals(0, HomeTopBannerLayout.topOverlayEndMarginDp(phoneHome = false, shortHome = true, pageSideDp = 12))
    }

    @Test
    fun recoveryAndMismatchStringsUseConcisePlainLanguageWithoutLegacyJargon() {
        val zhXml = DefaultStringResources.resolve(R.string.machine_recovery_brew_wait, emptyArray())
        assertTrue("Expected concise preheat recovery copy <= 40 chars, got: $zhXml", zhXml.length <= 40)
        assertFalse(zhXml.contains("原咖啡机"))
        assertFalse(zhXml.contains("写入状态"))

        val writeMismatch = DefaultStringResources.resolve(R.string.service_connection_write_device_mismatch, emptyArray())
        assertFalse("Cross-machine write mismatch must not use legacy jargon: $writeMismatch", writeMismatch.contains("机器写入"))
        assertFalse("Cross-machine write mismatch must not use legacy jargon: $writeMismatch", writeMismatch.contains("原咖啡机"))
        assertTrue("Cross-machine write mismatch should guide user clearly: $writeMismatch", writeMismatch.contains("清除提醒"))

        val shotMismatch = DefaultStringResources.resolve(R.string.service_connection_shot_device_mismatch, emptyArray())
        assertFalse("Cross-machine shot mismatch must not use legacy jargon: $shotMismatch", shotMismatch.contains("原咖啡机"))
    }
}
