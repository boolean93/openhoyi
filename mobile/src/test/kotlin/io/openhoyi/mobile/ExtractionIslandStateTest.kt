package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionIslandStateTest {
    private fun baseFacts(
        extracting: Boolean = false,
        observeOnly: Boolean = false,
        running: Boolean = true,
        alarmBits: Int? = 0,
        primaryAlarmShortLabel: String? = null,
        alarmDetail: String? = null,
        preheatRecoveryUnknown: Boolean = false,
        genericWriteUnknown: Boolean = false,
        unknownDetail: String? = null,
        unknownKind: ExtractionIslandQueue.UnknownWriteKind? = null,
        unconfirmedDoseBeanName: String? = null,
        unconfirmedDoseAmountMg: Long? = null,
        studio: Boolean = true,
        targetTempC: Int? = 88,
        correctedTempHundredthsC: Int? = 8800,
        controlUnresponsive: Boolean = false,
        startUnresponsive: Boolean = false,
        reconnectedNotice: Boolean = false,
    ) = ExtractionIslandQueue.Facts(
        extracting = extracting,
        observeOnly = observeOnly,
        running = running,
        alarmBits = alarmBits,
        primaryAlarmShortLabel = primaryAlarmShortLabel,
        alarmDetail = alarmDetail,
        preheatRecoveryUnknown = preheatRecoveryUnknown,
        genericWriteUnknown = genericWriteUnknown,
        unknownDetail = unknownDetail,
        unknownKind = unknownKind,
        unconfirmedDoseBeanName = unconfirmedDoseBeanName,
        unconfirmedDoseAmountMg = unconfirmedDoseAmountMg,
        studio = studio,
        targetTempC = targetTempC,
        correctedTempHundredthsC = correctedTempHundredthsC,
        controlUnresponsive = controlUnresponsive,
        startUnresponsive = startUnresponsive,
        reconnectedNotice = reconnectedNotice,
    )

    @Test
    fun normalIdleProducesZeroCapsules() {
        val items = ExtractionIslandQueue.build(baseFacts())
        assertTrue(items.isEmpty())
        val controller = ExtractionIslandController()
        val state = controller.update(items)
        assertFalse(state.visible)
        assertNull(state.top)
        assertEquals(0, state.moreCount)
    }

    @Test
    fun strictPriorityOrderingP1ThroughP4AndAdvisoryC16Ignored() {
        // C16 advisory (bit 14 = 0x4000) must not trigger P1 blocking alarm.
        val advisoryOnly = ExtractionIslandQueue.build(baseFacts(alarmBits = 0x4000))
        assertTrue(advisoryOnly.isEmpty())

        // All 4 concurrent: C11 (bit 10 = 0x0400) + preheat unknown + unconfirmed dose + overheated 94.5 vs 88
        val items = ExtractionIslandQueue.build(
            baseFacts(
                alarmBits = 1 shl 10,
                primaryAlarmShortLabel = "水箱缺水",
                alarmDetail = "C11 水箱缺水",
                preheatRecoveryUnknown = true,
                unknownDetail = "上次预热状态未确认",
                unconfirmedDoseBeanName = "瑰夏花魁",
                unconfirmedDoseAmountMg = 18_000L,
                targetTempC = 88,
                correctedTempHundredthsC = 9450,
            ),
        )
        assertEquals(4, items.size)
        assertEquals(ExtractionIslandQueue.Priority.P1_CRITICAL_ALARM, items[0].priority)
        assertEquals(ExtractionIslandQueue.Priority.P2_UNKNOWN_WRITE, items[1].priority)
        assertEquals(ExtractionIslandQueue.Priority.P3_UNCONFIRMED_DOSE, items[2].priority)
        assertEquals(ExtractionIslandQueue.Priority.P4_COOLING_GUIDE, items[3].priority)

        val alarm = items[0] as ExtractionIslandQueue.Item.CriticalAlarm
        assertEquals("C11", alarm.code)
        assertTrue(alarm.isWaterTankEmpty)
        assertFalse(alarm.dismissible)

        val controller = ExtractionIslandController()
        val state = controller.update(items)
        assertTrue(state.visible)
        assertEquals("alarm", state.top?.id)
        assertEquals(3, state.moreCount)
        assertFalse(state.showInlineConfirm)
        // Cannot collapse when multiple items or P1 top
        assertFalse(controller.collapseTop().collapsed)
    }

    @Test
    fun singleP3ShowsInlineConfirmAndSupportsCollapseRestore() {
        val items = ExtractionIslandQueue.build(
            baseFacts(
                unconfirmedDoseBeanName = "瑰夏花魁",
                unconfirmedDoseAmountMg = 18_000L,
            ),
        )
        assertEquals(1, items.size)
        assertEquals(ExtractionIslandQueue.Priority.P3_UNCONFIRMED_DOSE, items[0].priority)

        val controller = ExtractionIslandController()
        val open = controller.update(items)
        assertTrue(open.showInlineConfirm)
        assertFalse(open.collapsed)

        val collapsed = controller.collapseTop()
        assertTrue(collapsed.collapsed)
        assertFalse(collapsed.showInlineConfirm)

        val expanded = controller.expandFromMini()
        assertFalse(expanded.collapsed)
        assertTrue(expanded.showInlineConfirm)
    }

    @Test
    fun extractingAutoHidesP3AndP4WhileRetainingP1AndP2() {
        val items = ExtractionIslandQueue.build(
            baseFacts(
                extracting = true,
                alarmBits = 1 shl 10,
                preheatRecoveryUnknown = true,
                unconfirmedDoseBeanName = "花魁",
                unconfirmedDoseAmountMg = 18_000L,
                targetTempC = 88,
                correctedTempHundredthsC = 9450,
            ),
        )
        assertEquals(2, items.size)
        assertEquals(listOf("alarm", "unknown"), items.map { it.id })

        val onlyP3P4 = ExtractionIslandQueue.build(
            baseFacts(
                extracting = true,
                unconfirmedDoseBeanName = "花魁",
                unconfirmedDoseAmountMg = 18_000L,
                targetTempC = 88,
                correctedTempHundredthsC = 9450,
            ),
        )
        assertTrue(onlyP3P4.isEmpty())
    }

    @Test
    fun coolingGuideUsesStrictPlusOneDegreeThresholdOnCorrectedTemp() {
        // 89.01°C vs 88°C -> overheated (> +1.00°C)
        assertTrue(ExtractionIslandQueue.isOverheatedForCooling(8901, 88))
        assertEquals(1, ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 8901)).size)

        // 89.00°C vs 88°C -> within ±1.00°C, auto-fades out
        assertFalse(ExtractionIslandQueue.isOverheatedForCooling(8900, 88))
        assertTrue(ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 8900)).isEmpty())

        // 86.00°C vs 88°C -> heating, not cooling guide
        assertFalse(ExtractionIslandQueue.isOverheatedForCooling(8600, 88))
        assertTrue(ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 8600)).isEmpty())

        // Cafe mode does not show Studio cooling guide
        assertTrue(ExtractionIslandQueue.build(baseFacts(studio = false, targetTempC = 88, correctedTempHundredthsC = 9450)).isEmpty())
    }

    @Test
    fun nonDismissibleP1AndP2CannotCollapseAndAutoClearMiniStateOnArrival() {
        val controller = ExtractionIslandController()
        val p4 = ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 9450))
        assertTrue(controller.collapseTop().let {
            controller.update(p4)
            controller.collapseTop().collapsed
        })

        // P2 arrives -> collapses cleared automatically
        val p2AndP4 = ExtractionIslandQueue.build(
            baseFacts(preheatRecoveryUnknown = true, targetTempC = 88, correctedTempHundredthsC = 9450),
        )
        val updated = controller.update(p2AndP4)
        assertFalse(updated.collapsed)
        assertEquals("unknown", updated.top?.id)
        assertEquals(1, updated.moreCount)
        assertFalse(controller.collapseTop().collapsed)
    }

    @Test
    fun compareShortLabelAndTimestampOmitYearAndEllipsis() {
        assertNull(ExtractionComparePresentation.extractShortLabel(null))
        assertNull(ExtractionComparePresentation.extractShortLabel("   "))
        assertEquals("昨夜 93°", ExtractionComparePresentation.extractShortLabel("参考：昨夜 93°"))
        assertEquals("Last night", ExtractionComparePresentation.extractShortLabel("Reference: Last night"))
        assertEquals(
            "12/26 19:03",
            ExtractionComparePresentation.extractShortLabel("参考：2026-12-26 19:03 · 花魁"),
        )
        assertEquals(
            "12/26 19:03",
            ExtractionComparePresentation.extractShortLabel("Reference: 2026-12-26 19:03 · Gesha"),
        )

        val tz = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        val shotSameDay = java.util.Calendar.getInstance(tz).apply {
            set(2026, java.util.Calendar.DECEMBER, 26, 19, 3, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val nowSameDay = java.util.Calendar.getInstance(tz).apply {
            set(2026, java.util.Calendar.DECEMBER, 26, 21, 15, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val nowNextDay = java.util.Calendar.getInstance(tz).apply {
            set(2026, java.util.Calendar.DECEMBER, 27, 9, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis

        val sameDayLabel = ExtractionComparePresentation.formatShortReferenceTime(shotSameDay, nowSameDay, tz)
        assertEquals("19:03", sameDayLabel)
        assertFalse(sameDayLabel.contains("2026"))
        assertFalse(sameDayLabel.contains("…"))

        val diffDayLabel = ExtractionComparePresentation.formatShortReferenceTime(shotSameDay, nowNextDay, tz)
        assertEquals("12/26 19:03", diffDayLabel)
        assertFalse(diffDayLabel.contains("2026"))
        assertFalse(diffDayLabel.contains("…"))

        // Restrained active palette avoids pure white/pure black slabs in Studio themes.
        val studioDark = ExtractionComparePresentation.activePalette(
            studio = true, dark = true, photoWallpaper = false,
            classicAccent = 0xFF176BD1.toInt(), classicSurfaceFill = 0xFF222E30.toInt(),
        )
        assertNotEquals(0xFFFFFFFF.toInt(), studioDark.fill)
        assertNotEquals(0xFF000000.toInt(), studioDark.fill)
        assertNotEquals(0, studioDark.border)

        val studioLight = ExtractionComparePresentation.activePalette(
            studio = true, dark = false, photoWallpaper = false,
            classicAccent = 0xFF176BD1.toInt(), classicSurfaceFill = 0xFFF5F7FA.toInt(),
        )
        assertNotEquals(0xFF111113.toInt(), studioLight.fill)
        assertNotEquals(0xFF000000.toInt(), studioLight.fill)
        assertNotEquals(0, studioLight.border)
    }

    @Test
    fun toolsBadgeDotSuppressesAdviceAndCoolingWhileShowingOnlyForP1OrUncoveredCritical() {
        // Normal idle -> NONE
        assertEquals(
            ExtractionIslandPolicy.ToolBadge.NONE,
            ExtractionIslandPolicy.toolsBadgeDot(emptyList(), emptyList()),
        )

        // P4 cooling / preparation advice / idle scale advice / C16 advisory -> NONE (no yellow badge!)
        val adviceSignals = ExtractionStatusPresentation.signals(
            ExtractionStatusPresentation.Facts(
                preparationNeeded = true,
                preparation = io.openhoyi.session.BrewPreparation.State.IDLE,
                alarmBits = 1 shl 14, // C16 advisory
                scaleExpected = true,
                scaleFresh = false,
                notificationsBlocked = true,
            ),
        )
        val p4Items = ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 9410))
        assertEquals(1, p4Items.size)
        assertEquals("94.1", (p4Items.single() as ExtractionIslandQueue.Item.CoolingGuide).formattedCurrentC)
        assertEquals(
            ExtractionIslandPolicy.ToolBadge.NONE,
            ExtractionIslandPolicy.toolsBadgeDot(adviceSignals, p4Items),
        )

        // Sole P2 unknown write already displayed in Dynamic Island -> NONE
        val p2Signals = ExtractionStatusPresentation.signals(
            ExtractionStatusPresentation.Facts(
                preparationNeeded = true,
                preparation = io.openhoyi.session.BrewPreparation.State.UNKNOWN,
            ),
        )
        val p2Items = ExtractionIslandQueue.build(baseFacts(preheatRecoveryUnknown = true))
        assertEquals(
            ExtractionIslandPolicy.ToolBadge.NONE,
            ExtractionIslandPolicy.toolsBadgeDot(p2Signals, p2Items),
        )

        // P1 blocking hardware alarm (C11) -> CRITICAL minimal red dot
        val p1Items = ExtractionIslandQueue.build(baseFacts(alarmBits = 1 shl 10, primaryAlarmShortLabel = "水箱缺水"))
        assertEquals(
            ExtractionIslandPolicy.ToolBadge.CRITICAL,
            ExtractionIslandPolicy.toolsBadgeDot(emptyList(), p1Items),
        )

        // Uncovered critical outcome unknown -> CRITICAL minimal red dot
        val outcomeSignals = ExtractionStatusPresentation.signals(
            ExtractionStatusPresentation.Facts(state = io.openhoyi.session.ExtractionState.OUTCOME_UNKNOWN),
        )
        assertEquals(
            ExtractionIslandPolicy.ToolBadge.CRITICAL,
            ExtractionIslandPolicy.toolsBadgeDot(outcomeSignals, emptyList()),
        )
    }

    @Test
    fun hardwareAlarmBlocksStartButtonLabelAndIslandSuppressesPreheatToast() {
        // C11 water tank empty -> bottom primary button shows blocked alarm label, not temperature-not-ready.
        assertEquals(
            R.string.extraction_start_blocked_alarm,
            ExtractionIslandPolicy.hardwareAlarmStartLabelRes(running = true, alarmBits = 1 shl 10),
        )
        // C16 advisory or clear -> no hardware alarm override.
        assertNull(ExtractionIslandPolicy.hardwareAlarmStartLabelRes(running = true, alarmBits = 1 shl 14))
        assertNull(ExtractionIslandPolicy.hardwareAlarmStartLabelRes(running = true, alarmBits = 0))
        assertNull(ExtractionIslandPolicy.hardwareAlarmStartLabelRes(running = false, alarmBits = 1 shl 10))

        // PreheatToast suppressed whenever Dynamic Island covers P1, P2, P3, or P4; allowed when idle empty.
        assertFalse(ExtractionIslandPolicy.shouldSuppressPreheatToast(baseFacts()))
        assertTrue(ExtractionIslandPolicy.shouldSuppressPreheatToast(baseFacts(alarmBits = 1 shl 10)))
        assertTrue(ExtractionIslandPolicy.shouldSuppressPreheatToast(baseFacts(preheatRecoveryUnknown = true)))
        assertTrue(ExtractionIslandPolicy.shouldSuppressPreheatToast(baseFacts(unconfirmedDoseAmountMg = 18_000L)))
        assertTrue(ExtractionIslandPolicy.shouldSuppressPreheatToast(baseFacts(targetTempC = 88, correctedTempHundredthsC = 9410)))
    }

    @Test
    fun downlinkControlUnresponsiveStartUnresponsiveAndReconnectedNoticePriorityAndPolicies() {
        // 1. P1 ControlUnresponsive: non-dismissible CRIT, persists even during manual lever extraction,
        // triggers 6dp red Tools dot, overrides primary start button label, and suppresses PreheatToast.
        val p1Control = ExtractionIslandQueue.build(
            baseFacts(
                extracting = true,
                controlUnresponsive = true,
                startUnresponsive = true,
                reconnectedNotice = true,
                targetTempC = 88,
                correctedTempHundredthsC = 9450,
            ),
        )
        assertEquals(listOf(ExtractionIslandQueue.Item.ControlUnresponsive), p1Control)
        assertFalse(p1Control.single().dismissible)
        assertEquals(ExtractionIslandQueue.Tone.CRIT, p1Control.single().tone)
        assertEquals(
            ExtractionIslandPolicy.ToolBadge.CRITICAL,
            ExtractionIslandPolicy.toolsBadgeDot(emptyList(), p1Control),
        )
        assertEquals(
            R.string.extraction_start_button_blocked_downlink,
            ExtractionIslandPolicy.p1BlockedStartLabelRes(running = true, alarmBits = 0, controlUnresponsive = true),
        )
        // Hardware alarm still takes precedence over control unresponsive label if both happen concurrently.
        assertEquals(
            R.string.extraction_start_blocked_alarm,
            ExtractionIslandPolicy.p1BlockedStartLabelRes(running = true, alarmBits = 1 shl 10, controlUnresponsive = true),
        )
        assertTrue(ExtractionIslandPolicy.shouldSuppressPreheatToast(baseFacts(controlUnresponsive = true)))

        // 2. StartUnresponsive: visible during extracting=true (waiting for 0x80), WARN non-dismissible,
        // does not trigger redundant Tools red dot when sole item with GUIDANCE critical.
        val startUnresp = ExtractionIslandQueue.build(
            baseFacts(extracting = true, startUnresponsive = true),
        )
        assertEquals(listOf(ExtractionIslandQueue.Item.StartUnresponsive), startUnresp)
        assertEquals(ExtractionIslandQueue.Tone.WARN, startUnresp.single().tone)
        assertFalse(startUnresp.single().dismissible)
        val guidanceCritical = ExtractionStatusPresentation.signals(
            ExtractionStatusPresentation.Facts(state = io.openhoyi.session.ExtractionState.OUTCOME_UNKNOWN),
        )
        assertEquals(
            ExtractionIslandPolicy.ToolBadge.NONE,
            ExtractionIslandPolicy.toolsBadgeDot(guidanceCritical, startUnresp),
        )

        // 3. ReconnectedNotice: CALM tone, dismissible, auto-hidden when extracting=true, no Tools dot.
        val reconnectedIdle = ExtractionIslandQueue.build(baseFacts(reconnectedNotice = true))
        assertEquals(listOf(ExtractionIslandQueue.Item.ReconnectedNotice), reconnectedIdle)
        assertEquals(ExtractionIslandQueue.Tone.CALM, reconnectedIdle.single().tone)
        assertTrue(reconnectedIdle.single().dismissible)
        assertEquals(
            ExtractionIslandPolicy.ToolBadge.NONE,
            ExtractionIslandPolicy.toolsBadgeDot(emptyList(), reconnectedIdle),
        )
        assertTrue(ExtractionIslandQueue.build(baseFacts(extracting = true, reconnectedNotice = true)).isEmpty())

        // 4. Nav coffee status mapping: downlinkUnresponsive overrides green Standby to "异常" / "Alert",
        // while connecting state still shows Connecting.
        assertEquals(
            R.string.task_shell_machine_downlink_unresponsive,
            TaskShellDeviceStatus.coffee(
                active = false, sleep = null, setting = null, unavailable = false,
                running = true, connection = io.openhoyi.session.DeviceState.READY,
                sleepRaw = 0, downlinkUnresponsive = true,
            ),
        )
        assertEquals(
            R.string.device_state_connecting,
            TaskShellDeviceStatus.coffee(
                active = false, sleep = null, setting = null, unavailable = false,
                running = true, connection = io.openhoyi.session.DeviceState.CONNECTING,
                sleepRaw = null, downlinkUnresponsive = true,
            ),
        )

        // 5. All 4 theme + photo wallpaper palettes resolve cleanly for Tone.CALM.
        for (studio in listOf(true, false)) {
            for (dark in listOf(true, false)) {
                for (photo in listOf(true, false)) {
                    val palette = ExtractionIslandColors.resolve(ExtractionIslandQueue.Tone.CALM, studio, dark, photo)
                    assertNotEquals(0, palette.fill)
                    assertNotEquals(0, palette.border)
                    assertNotEquals(0, palette.ink)
                    assertNotEquals(0, palette.dot)
                }
            }
        }
    }

    @Test
    fun fourThemeIslandPalettesMaintainDistinctSemanticColors() {
        val themes = listOf(
            Triple(true, false, false), // Studio light
            Triple(true, true, false),  // Studio OLED dark
            Triple(true, true, true),   // Studio photo wallpaper
            Triple(false, false, false), // Classic light
        )
        themes.forEach { (studio, dark, photo) ->
            val crit = ExtractionIslandColors.resolve(ExtractionIslandQueue.Tone.CRIT, studio, dark, photo)
            val warn = ExtractionIslandColors.resolve(ExtractionIslandQueue.Tone.WARN, studio, dark, photo)
            val cool = ExtractionIslandColors.resolve(ExtractionIslandQueue.Tone.COOL, studio, dark, photo)
            assertNotEquals(crit.fill, warn.fill)
            assertNotEquals(warn.fill, cool.fill)
            assertNotEquals(crit.ink, cool.ink)
        }
    }

    @Test
    fun fadeOutInterruptedByNewAlertCancelsFadeOutAndIgnoresStaleEndAction() {
        val visibility = ExtractionIslandVisibilityState()
        assertEquals(ExtractionIslandVisibilityState.Phase.HIDDEN, visibility.phase)

        // Show initial alert (e.g. P4 cooling) -> fades in from alpha 0.
        val show1 = visibility.transition(shouldBeVisible = true) as ExtractionIslandVisibilityState.Action.FadeIn
        assertTrue(show1.resetAlphaToZero)
        assertTrue(visibility.onFadeInEnd(show1.token))
        assertEquals(ExtractionIslandVisibilityState.Phase.SHOWN, visibility.phase)

        // Alert clears -> enters 140ms fade-out window.
        val fadeOut = visibility.transition(shouldBeVisible = false) as ExtractionIslandVisibilityState.Action.FadeOut
        assertEquals(ExtractionIslandVisibilityState.Phase.FADING_OUT, visibility.phase)

        // Repeated empty updates during fade-out do not restart the animation.
        assertEquals(
            ExtractionIslandVisibilityState.Action.None,
            visibility.transition(shouldBeVisible = false),
        )

        // Critical P1/P2 alert arrives mid fade-out -> interrupts fade-out and fades back to 1f without resetting to 0.
        val interruptShow = visibility.transition(shouldBeVisible = true) as ExtractionIslandVisibilityState.Action.FadeIn
        assertFalse(interruptShow.resetAlphaToZero)
        assertTrue(interruptShow.token > fadeOut.token)
        assertEquals(ExtractionIslandVisibilityState.Phase.FADING_IN, visibility.phase)

        // Stale end-action from the cancelled fade-out must be rejected and never hide or lock alpha at 0.
        assertFalse(visibility.onFadeOutEnd(fadeOut.token))
        assertEquals(ExtractionIslandVisibilityState.Phase.FADING_IN, visibility.phase)

        // Interrupt fade-in completes -> steady SHOWN state.
        assertTrue(visibility.onFadeInEnd(interruptShow.token))
        assertEquals(ExtractionIslandVisibilityState.Phase.SHOWN, visibility.phase)
    }

    @Test
    fun rapidVisibilityTogglesAndImmediateHideRejectAllStaleCallbacks() {
        val visibility = ExtractionIslandVisibilityState()

        val a1 = visibility.transition(shouldBeVisible = true) as ExtractionIslandVisibilityState.Action.FadeIn
        val a2 = visibility.transition(shouldBeVisible = false) as ExtractionIslandVisibilityState.Action.FadeOut
        val a3 = visibility.transition(shouldBeVisible = true) as ExtractionIslandVisibilityState.Action.FadeIn
        val a4 = visibility.transition(shouldBeVisible = false) as ExtractionIslandVisibilityState.Action.FadeOut
        val a5 = visibility.transition(shouldBeVisible = true) as ExtractionIslandVisibilityState.Action.FadeIn

        assertFalse(visibility.onFadeInEnd(a1.token))
        assertFalse(visibility.onFadeOutEnd(a2.token))
        assertFalse(visibility.onFadeInEnd(a3.token))
        assertFalse(visibility.onFadeOutEnd(a4.token))
        assertEquals(ExtractionIslandVisibilityState.Phase.FADING_IN, visibility.phase)
        assertTrue(visibility.onFadeInEnd(a5.token))
        assertEquals(ExtractionIslandVisibilityState.Phase.SHOWN, visibility.phase)

        // Immediate hide (resetState) snaps directly to HIDDEN and invalidates in-flight callbacks.
        val fadeOut = visibility.transition(shouldBeVisible = false) as ExtractionIslandVisibilityState.Action.FadeOut
        val snap = visibility.transition(shouldBeVisible = false, immediateHide = true) as ExtractionIslandVisibilityState.Action.SnapGone
        assertTrue(snap.token > fadeOut.token)
        assertEquals(ExtractionIslandVisibilityState.Phase.HIDDEN, visibility.phase)
        assertFalse(visibility.onFadeOutEnd(fadeOut.token))

        // Detach during fade-in invalidates pending callback and snaps steady state.
        val fIn = visibility.transition(shouldBeVisible = true) as ExtractionIslandVisibilityState.Action.FadeIn
        visibility.onDetached()
        assertEquals(ExtractionIslandVisibilityState.Phase.SHOWN, visibility.phase)
        assertFalse(visibility.onFadeInEnd(fIn.token))
    }

    @Test
    fun englishPhonePortraitUnconfirmedDoseCopyIsCompactWithoutTouchingChineseOrTablet() {
        fun stringValue(localeFolder: String, key: String): String {
            val file = listOf(
                java.io.File("src/main/res/$localeFolder/studio_preheat_island.xml"),
                java.io.File("mobile/src/main/res/$localeFolder/studio_preheat_island.xml"),
            ).first { it.isFile }
            val nodes = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(file)
                .getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                if (node.attributes?.getNamedItem("name")?.nodeValue == key) {
                    return node.textContent
                }
            }
            error("Missing $key in $localeFolder/studio_preheat_island.xml")
        }

        val enPhone = stringValue("values-en", "island_dose_phone")
        val enTablet = stringValue("values-en", "island_dose_tablet")
        val zhPhone = stringValue("values", "island_dose_phone")

        assertEquals("%1\$sg unconfirmed", enPhone)
        assertEquals("18g unconfirmed", String.format(java.util.Locale.ROOT, enPhone, "18"))
        assertEquals("%1\$s %2\$sg dose unconfirmed", enTablet)
        assertEquals("%1\$sg 粉量待确认", zhPhone)
    }

    @Test
    fun toolsCapsuleRenderKeyDeduplicatesSameLayoutPassAndInvalidatesOnThemeOrGeometryChange() {
        val base = ExtractionToolsCapsuleKey(
            compact = false,
            smallPill = true,
            toolLabel = "工具",
            studio = true,
            dark = false,
            fillColor = 0xFFFFFFFF.toInt(),
            borderColor = 0xFFDCDCDC.toInt(),
            selectedColor = 0x22000000,
            borderWidthPx = 2,
            density = 2.0f,
            fontScale = 1.0f,
        )
        assertEquals(base, base.copy())
        assertTrue(base != base.copy(compact = true))
        assertTrue(base != base.copy(smallPill = false))
        assertTrue(base != base.copy(toolLabel = "Tools"))
        assertTrue(base != base.copy(studio = false))
        assertTrue(base != base.copy(dark = true))
        assertTrue(base != base.copy(fillColor = 0xFF1A1A1E.toInt()))
        assertTrue(base != base.copy(borderColor = 0xFF3A3A3E.toInt()))
        assertTrue(base != base.copy(selectedColor = 0x33FFFFFF))
        assertTrue(base != base.copy(borderWidthPx = 3))
        assertTrue(base != base.copy(density = 3.0f))
        assertTrue(base != base.copy(fontScale = 1.1f))
    }

    @Test
    fun islandRenderKeyDeduplicatesPeriodic250msTicksAndInvalidatesOnVisualChanges() {
        val item = ExtractionIslandQueue.Item.CoolingGuide(
            correctedHundredthsC = 9650,
            targetTempC = 92,
        )
        val state = ExtractionIslandController.State(
            items = listOf(item),
            collapsed = false,
            popoverOpen = false,
        )
        val base = ExtractionIslandRenderKey(
            state = state,
            dark = false,
            studio = true,
            wallpaperPhotoActive = false,
            compactLandscape = false,
            portraitViewport = false,
            parentWidthPx = 1280,
            fontScale = 1.0f,
            localeTag = "zh-CN",
            selectedColor = 0x22000000,
        )
        assertEquals(base, base.copy())
        assertTrue(base != base.copy(state = state.copy(collapsed = true)))
        assertTrue(base != base.copy(state = state.copy(popoverOpen = true)))
        assertTrue(
            base != base.copy(
                state = state.copy(items = listOf(item.copy(correctedHundredthsC = 9580))),
            ),
        )
        assertTrue(base != base.copy(dark = true))
        assertTrue(base != base.copy(studio = false))
        assertTrue(base != base.copy(wallpaperPhotoActive = true))
        assertTrue(base != base.copy(parentWidthPx = 720))
        assertTrue(base != base.copy(fontScale = 1.1f))
        assertTrue(base != base.copy(localeTag = "en-US"))
        assertTrue(base != base.copy(selectedColor = 0x33FFFFFF))
    }

    @Test
    fun unknownWriteCopyUsesPlainLanguageWithoutTechnicalJargonInBothLocales() {
        fun loadStrings(localeFolder: String, filename: String): Map<String, String> {
            val file = listOf(
                java.io.File("src/main/res/$localeFolder/$filename"),
                java.io.File("mobile/src/main/res/$localeFolder/$filename"),
            ).first { it.isFile }
            val nodes = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(file)
                .getElementsByTagName("string")
            val result = LinkedHashMap<String, String>()
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                val name = node.attributes?.getNamedItem("name")?.nodeValue ?: continue
                result[name] = node.textContent
            }
            return result
        }

        val zhIsland = loadStrings("values", "studio_preheat_island.xml")
        val enIsland = loadStrings("values-en", "studio_preheat_island.xml")
        assertEquals(zhIsland.keys, enIsland.keys)

        val unknownKeys = listOf(
            "island_unknown_preheat_tablet",
            "island_unknown_generic_tablet",
            "island_unknown_preheat_phone",
            "island_unknown_phone",
            "island_unknown_preheat_compact",
            "island_unknown_compact",
            "island_unknown_pop_title",
            "island_unknown_pop_title_preheat",
            "island_unknown_pop_title_sleep",
            "island_unknown_pop_title_setting",
            "island_unknown_pop_desc",
            "island_unknown_pop_desc_preheat",
            "island_unknown_pop_desc_sleep",
            "island_unknown_pop_desc_setting",
            "island_unknown_pop_action",
        )
        val bannedZhJargon = listOf("设备写入状态未知", "写入状态未知", "断连保护", "原咖啡机", "核对并清除", "保护标记")
        val bannedEnJargon = listOf("Write state unknown", "Preheat write unknown", "Machine write unknown", "Verify & clear", "original coffee machine")
        for (key in unknownKeys) {
            val zh = requireNotNull(zhIsland[key]) { "Missing ZH key $key" }
            val en = requireNotNull(enIsland[key]) { "Missing EN key $key" }
            assertTrue("Empty ZH copy for $key", zh.isNotBlank())
            assertTrue("Empty EN copy for $key", en.isNotBlank())
            bannedZhJargon.forEach { jargon ->
                assertFalse("ZH $key still contains banned jargon '$jargon': $zh", zh.contains(jargon))
            }
            bannedEnJargon.forEach { jargon ->
                assertFalse("EN $key still contains banned jargon '$jargon': $en", en.contains(jargon, ignoreCase = true))
            }
        }
        assertEquals("关闭提醒", zhIsland["island_unknown_pop_action"])
        assertEquals("Dismiss", enIsland["island_unknown_pop_action"])
        for (descKey in listOf(
            "island_unknown_pop_desc",
            "island_unknown_pop_desc_preheat",
            "island_unknown_pop_desc_sleep",
            "island_unknown_pop_desc_setting",
        )) {
            assertTrue(
                "ZH $descKey must state it won't operate the machine",
                zhIsland.getValue(descKey).contains("不会操作咖啡机"),
            )
            assertTrue(
                "EN $descKey must state it won't send any command",
                enIsland.getValue(descKey).replace("\\'", "'").contains("won't send any command"),
            )
        }

        // Device hub recovery card copy must omit conflicting 'Cancel preheat' / '自动恢复' / '未确认' copy.
        val zhRecovery = loadStrings("values", "machine_recovery_ux.xml")
        val enRecovery = loadStrings("values-en", "machine_recovery_ux.xml")
        assertEquals(zhRecovery.keys, enRecovery.keys)
        for (bodyKey in listOf(
            "recovery_guide_body_preheat",
            "recovery_guide_body_sleep",
            "recovery_guide_body_setting",
            "recovery_guide_body_setting_item",
            "recovery_guide_body_cups",
            "recovery_guide_body_schedule",
        )) {
            val zhBody = zhRecovery.getValue(bodyKey)
            val enBody = enRecovery.getValue(bodyKey)
            assertFalse("ZH $bodyKey should not suggest cancelling preheat: $zhBody", zhBody.contains("取消预热"))
            assertFalse("ZH $bodyKey should not say 自动恢复: $zhBody", zhBody.contains("自动恢复"))
            assertFalse("ZH $bodyKey should not say 未确认: $zhBody", zhBody.contains("未确认"))
            assertTrue("ZH $bodyKey should state no command sent: $zhBody", zhBody.contains("不会发送任何机器指令"))
            assertTrue("EN $bodyKey should state no command sent: $enBody", enBody.contains("no command will be sent"))
        }

        // Popover policy never hard-truncates explanation text at 2 lines and bounds scroll height safely.
        assertEquals(Int.MAX_VALUE, ExtractionIslandPopoverPolicy.DESC_MAX_LINES)
        assertFalse(ExtractionIslandPopoverPolicy.DESC_ELLIPSIZE_ENABLED)
        assertTrue(ExtractionIslandPopoverPolicy.TITLE_MAX_LINES >= 2)
        // Tablet 1280x800 @2x, phone portrait 360x800 @3x, compact landscape 720x360 @2x.
        assertEquals(720, ExtractionIslandPopoverPolicy.popoverWidthPx(parentWidthPx = 2560, density = 2f))
        assertEquals(1008, ExtractionIslandPopoverPolicy.popoverWidthPx(parentWidthPx = 1080, density = 3f))
        val compactMaxH = ExtractionIslandPopoverPolicy.maxScrollListHeightPx(
            parentHeightPx = 720,
            anchorBottomPx = 160,
            density = 2f,
        )
        assertTrue("Compact landscape popover scroll ceiling ($compactMaxH) must stay above bottom dock", compactMaxH in 224..560)

        // Non-safety UnknownWriteKind (SETTING / SLEEP) must NEVER produce Dynamic Island capsules,
        // while PREHEAT (true disconnected BREW_WAIT) and GENERIC (SHOT/SPLIT/UNKNOWN) remain visible.
        assertTrue(
            ExtractionIslandQueue.build(
                baseFacts(
                    genericWriteUnknown = true,
                    unknownKind = ExtractionIslandQueue.UnknownWriteKind.SLEEP,
                    unknownDetail = zhIsland.getValue("island_unknown_pop_desc_sleep"),
                ),
            ).isEmpty(),
        )
        assertTrue(
            ExtractionIslandQueue.build(
                baseFacts(
                    genericWriteUnknown = true,
                    unknownKind = ExtractionIslandQueue.UnknownWriteKind.SETTING,
                    unknownDetail = zhIsland.getValue("island_unknown_pop_desc_setting"),
                ),
            ).isEmpty(),
        )
        val preheatItem = ExtractionIslandQueue.build(
            baseFacts(
                preheatRecoveryUnknown = true,
                unknownKind = ExtractionIslandQueue.UnknownWriteKind.PREHEAT,
                unknownDetail = zhIsland.getValue("island_unknown_pop_desc_preheat"),
            ),
        ).single() as ExtractionIslandQueue.Item.UnknownWrite
        assertEquals(ExtractionIslandQueue.UnknownWriteKind.PREHEAT, preheatItem.kind)
        assertTrue(preheatItem.isPreheatRecovery)

        val genericItem = ExtractionIslandQueue.build(
            baseFacts(
                genericWriteUnknown = true,
                unknownKind = ExtractionIslandQueue.UnknownWriteKind.GENERIC,
                unknownDetail = zhIsland.getValue("island_unknown_pop_desc"),
            ),
        ).single() as ExtractionIslandQueue.Item.UnknownWrite
        assertEquals(ExtractionIslandQueue.UnknownWriteKind.GENERIC, genericItem.kind)
        assertFalse(genericItem.isPreheatRecovery)
    }
}
