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
        assertEquals("关闭提醒", DefaultStringResources.resolve(R.string.home_recovery_clear, emptyArray()))

        val preheatBanner = DefaultStringResources.resolve(R.string.machine_recovery_brew_wait, emptyArray())
        assertTrue("Expected concise preheat recovery copy <= 42 chars, got: $preheatBanner", preheatBanner.length <= 42)
        assertFalse(preheatBanner.contains("原咖啡机"))
        assertFalse(preheatBanner.contains("写入状态"))
        assertFalse(preheatBanner.contains("未确认"))
        assertFalse(preheatBanner.contains("自动恢复"))

        val writeMismatch = DefaultStringResources.resolve(R.string.service_connection_write_device_mismatch, emptyArray())
        assertFalse("Cross-machine write mismatch must not use legacy jargon: $writeMismatch", writeMismatch.contains("机器写入"))
        assertFalse("Cross-machine write mismatch must not use legacy jargon: $writeMismatch", writeMismatch.contains("原咖啡机"))
        assertTrue("Cross-machine write mismatch should mention dismissing reminder: $writeMismatch", writeMismatch.contains("关闭这条提醒"))

        val shotMismatch = DefaultStringResources.resolve(R.string.service_connection_shot_device_mismatch, emptyArray())
        assertFalse("Cross-machine shot mismatch must not use legacy jargon: $shotMismatch", shotMismatch.contains("原咖啡机"))
        assertTrue("Cross-machine shot mismatch should ask user to verify water stopped: $shotMismatch", shotMismatch.contains("停没停水"))
    }
}
