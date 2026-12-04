package io.openhoyi.session

import io.openhoyi.protocol.Settings

/**
 * Resolves authenticated Settings evidence for explicit human recovery acknowledgement.
 *
 * A same-connection recovery still requires a post-write ordinary 0x83 report (never the
 * pre-write SYNCHRONIZING bootstrap frame). After app restart or on a genuinely new
 * authenticated connection, the fresh bootstrap Settings frame on that new connection is
 * live device state and may satisfy explicit human acknowledgement without deadlocking
 * firmwares (such as 1.1.4) that do not emit a second unsolicited 0x83 while idle.
 */
object ManualRecoverySettingsEvidence {
    data class SettingSample(
        val value: Settings,
        val source: CoffeeReadbackSource,
        val receivedAtMs: Long,
    )

    fun cupResetSettingsAtMs(
        currentSource: CoffeeReadbackSource?,
        requestSource: CoffeeReadbackSource?,
        snapshotSettings: Settings?,
        ordinary: CoffeeReadbackFrame.OrdinarySettings?,
        baseline: NativeCoffeeSample<Settings>?,
        nowMs: Long,
    ): Long? {
        if (currentSource == null || snapshotSettings == null) return null
        val sameConnection = requestSource != null && requestSource === currentSource
        if (sameConnection) {
            return ordinary?.takeIf {
                it.cursor.source === currentSource &&
                    it.value === snapshotSettings &&
                    SettingsFreshness.isFresh(it.receivedAtMs, nowMs)
            }?.receivedAtMs
        }
        return baseline?.takeIf {
            it.cursor.source === currentSource &&
                it.value === snapshotSettings &&
                SettingsFreshness.isFresh(it.capturedAtMs, nowMs)
        }?.capturedAtMs
    }

    fun settingSample(
        currentSource: CoffeeReadbackSource?,
        originalSource: CoffeeReadbackSource?,
        ordinary: CoffeeReadbackFrame.OrdinarySettings?,
        reassessed: NativeCoffeeSample<Settings>?,
        allowReconnectedBaseline: Boolean,
        baseline: NativeCoffeeSample<Settings>?,
    ): SettingSample? {
        ordinary?.let { return SettingSample(it.value, it.cursor.source, it.receivedAtMs) }
        reassessed?.let { return SettingSample(it.value, it.cursor.source, it.capturedAtMs) }
        if (!allowReconnectedBaseline || currentSource == null || originalSource === currentSource) return null
        return baseline?.takeIf { it.cursor.source === currentSource }
            ?.let { SettingSample(it.value, it.cursor.source, it.capturedAtMs) }
    }
}
