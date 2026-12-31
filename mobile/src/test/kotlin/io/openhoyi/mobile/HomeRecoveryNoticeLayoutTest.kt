package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRecoveryNoticeLayoutTest {
    @Test
    fun topOverlayEndMarginClearsFloatingTodayMenuOnWideAndTabletLandscapeOnly() {
        // Tablet landscape (spaciousHome, pageSide = 22dp):
        // Floating todayMenuButton ("豆单"/"Menu") budgets 96dp + 16dp end margin + 12dp gap = 124dp;
        // 22dp page padding + 102dp extra marginEnd = 124dp.
        assertEquals(102, HomeTopBannerLayout.topOverlayEndMarginDp(phoneHome = false, shortHome = false, pageSideDp = 22))

        // Medium landscape (<800dp, not shortHome, pageSide = 12dp):
        // 12dp page padding + 112dp extra marginEnd = 124dp => same 12dp clearance.
        assertEquals(112, HomeTopBannerLayout.topOverlayEndMarginDp(phoneHome = false, shortHome = false, pageSideDp = 12))

        // Phone portrait: todayMenuButton lives inside MachineHomeView hero top-right -> no extra margin needed.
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
