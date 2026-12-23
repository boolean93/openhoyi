package io.openhoyi.mobile

import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.protocol.Settings
import io.openhoyi.session.SettingsWriteTracker

/** Only high-risk or hardware-plumbing changes require an extra confirmation dialog. */
internal object MachineSettingsConfirmPolicy {
    fun requiresConfirmation(change: MachineSettingChange): Boolean =
        change is MachineSettingChange.WaterSupply
}

/**
 * Single in-flight serial queue for routine machine settings.
 *
 * Invariants:
 * - Only one setting write is ever dispatched to the machine at a time.
 * - Pending intents are coalesced per slot before dispatch; once dispatched, an intent is immutable.
 * - Any FAILED, UNKNOWN, disconnect, or safety-interlock event immediately halts the queue,
 *   marks unsent items as NOT_SENT, and never replays or clears unconfirmed writes.
 */
internal class MachineSettingsWriteQueue {
    enum class Slot {
        BREW_HEATING,
        STEAM_HEATING,
        LIGHT,
        RUN_MODE,
        LEVER_MODE,
        SLEEP_SCHEDULE_ENABLED,
        BREW_COMPENSATION,
        STANDBY_DELAY,
        STANDBY_TEMPERATURE,
    }

    enum class Channel { ORDINARY, TEMPERATURE, SPLIT_BOILER }

    enum class Feedback {
        QUEUED,
        CONFIRMING,
        FAILED,
        UNKNOWN,
        FAILED_WITH_UNSENT,
        UNKNOWN_WITH_UNSENT,
        NOT_SENT,
    }

    sealed interface Intent {
        val slot: Slot
        fun matches(settings: Settings): Boolean
        fun resolve(settings: Settings): MachineSettingChange?

        data class BrewHeating(val enabled: Boolean) : Intent {
            override val slot = Slot.BREW_HEATING
            override fun matches(settings: Settings) = settings.brewHeating == enabled
            override fun resolve(settings: Settings) = MachineSettingChange.BrewHeating(enabled)
        }

        data class SteamHeating(val enabled: Boolean) : Intent {
            override val slot = Slot.STEAM_HEATING
            override fun matches(settings: Settings) = settings.steamHeating == enabled
            override fun resolve(settings: Settings) = MachineSettingChange.SteamHeating(enabled)
        }

        data class Light(val enabled: Boolean) : Intent {
            override val slot = Slot.LIGHT
            override fun matches(settings: Settings) = (settings.flags and 0x08 != 0) == enabled
            override fun resolve(settings: Settings) = MachineSettingChange.Light(enabled)
        }

        data class RunMode(val studio: Boolean) : Intent {
            override val slot = Slot.RUN_MODE
            override fun matches(settings: Settings) = (settings.flags and 0x04 != 0) == studio
            override fun resolve(settings: Settings) = MachineSettingChange.RunMode(studio)
        }

        data class LeverMode(val pressure: Boolean, val flow: Boolean) : Intent {
            override val slot = Slot.LEVER_MODE
            override fun matches(settings: Settings) =
                (settings.flags and 0x80 != 0) == pressure && (settings.flags and 0x40 != 0) == flow
            override fun resolve(settings: Settings) = MachineSettingChange.LeverMode(pressure, flow)
        }

        data class SleepScheduleEnabled(val enabled: Boolean) : Intent {
            override val slot = Slot.SLEEP_SCHEDULE_ENABLED
            override fun matches(settings: Settings) = (settings.flags and 0x01 != 0) == enabled
            override fun resolve(settings: Settings) = MachineSettingChange.SleepScheduleEnabled(enabled)
        }

        data class BrewCompensation(val celsius: Int) : Intent {
            override val slot = Slot.BREW_COMPENSATION
            override fun matches(settings: Settings) = settings.brewCompensationTenthsC == celsius * 10
            override fun resolve(settings: Settings) =
                celsius.takeIf { it in 0..5 }?.let { MachineSettingChange.BrewCompensation(it) }
        }

        data class StandbyDelay(val minutes: Int) : Intent {
            override val slot = Slot.STANDBY_DELAY
            override fun matches(settings: Settings) = settings.standbyMinutes == minutes
            override fun resolve(settings: Settings): MachineSettingChange? {
                if (minutes !in VALID_STANDBY_MINUTES) return null
                val temp = settings.standbyTemperatureC.takeIf { it in 0..100 } ?: return null
                return MachineSettingChange.StandbyDelay(minutes, temp)
            }
        }

        data class StandbyTemperature(val celsius: Int) : Intent {
            override val slot = Slot.STANDBY_TEMPERATURE
            override fun matches(settings: Settings) = settings.standbyTemperatureC == celsius
            override fun resolve(settings: Settings): MachineSettingChange? {
                if (celsius !in 0..100) return null
                val minutes = settings.standbyMinutes.takeIf { it in VALID_STANDBY_MINUTES } ?: return null
                return MachineSettingChange.StandbyTemperature(celsius, minutes)
            }
        }

        companion object {
            private val VALID_STANDBY_MINUTES = setOf(0, 15, 30, 60, 120)

            fun fromChange(change: MachineSettingChange): Intent? = when (change) {
                is MachineSettingChange.BrewHeating -> BrewHeating(change.enabled)
                is MachineSettingChange.SteamHeating -> SteamHeating(change.enabled)
                is MachineSettingChange.Light -> Light(change.enabled)
                is MachineSettingChange.RunMode -> RunMode(change.studio)
                is MachineSettingChange.LeverMode -> LeverMode(change.pressure, change.flow)
                is MachineSettingChange.SleepScheduleEnabled -> SleepScheduleEnabled(change.enabled)
                is MachineSettingChange.BrewCompensation -> BrewCompensation(change.celsius)
                is MachineSettingChange.StandbyDelay -> StandbyDelay(change.minutes)
                is MachineSettingChange.StandbyTemperature -> StandbyTemperature(change.celsius)
                is MachineSettingChange.WaterSupply,
                is MachineSettingChange.BrewTemperature,
                is MachineSettingChange.SteamTemperature -> null
            }
        }
    }

    data class Active(val intent: Intent, val change: MachineSettingChange, val channel: Channel)

    private var session: Any? = null
    private val queued = linkedMapOf<Slot, Intent>()
    private val notices = mutableMapOf<Slot, Feedback>()
    var inFlight: Active? = null
        private set

    val active: Boolean get() = inFlight != null || queued.isNotEmpty()
    val inFlightSlot: Slot? get() = inFlight?.intent?.slot
    val queuedCount: Int get() = queued.size

    fun sessionChanged(key: Any?) {
        if (key == session) return
        if (active) stop(Feedback.UNKNOWN) else if (key != null) notices.clear()
        session = key
    }

    fun queuedIntent(slot: Slot): Intent? = queued[slot]

    fun feedback(slot: Slot): Feedback? = when {
        inFlight?.intent?.slot == slot -> Feedback.CONFIRMING
        queued.containsKey(slot) -> Feedback.QUEUED
        else -> notices[slot]
    }

    fun allFeedbacks(): Map<Slot, Feedback> = buildMap {
        putAll(notices)
        queued.keys.forEach { put(it, Feedback.QUEUED) }
        inFlight?.intent?.slot?.let { put(it, Feedback.CONFIRMING) }
    }

    fun clearNotices(slots: Set<Slot>? = null) {
        if (slots == null) notices.clear() else notices.keys.removeAll(slots)
    }

    fun enqueue(intent: Intent, observed: Settings?): Boolean {
        if (session == null || inFlight?.intent?.slot == intent.slot) return false
        notices.remove(intent.slot)
        if (observed != null && intent.matches(observed)) {
            return queued.remove(intent.slot) != null
        }
        queued[intent.slot] = intent
        return true
    }

    fun cancelQueued(slot: Slot): Boolean = queued.remove(slot) != null

    /** Cancels all unsent queued items as NOT_SENT while keeping any already-dispatched in-flight item observed. */
    fun cancelPending(): Boolean {
        if (queued.isEmpty()) return false
        queued.keys.forEach { notices[it] = Feedback.NOT_SENT }
        queued.clear()
        return true
    }

    /** Drops already-satisfied heads and peeks the next intent to dispatch. */
    fun peekNext(observed: Settings): Intent? {
        if (inFlight != null) return null
        while (queued.isNotEmpty()) {
            val head = queued.entries.first()
            if (head.value.matches(observed)) {
                queued.remove(head.key)
                notices.remove(head.key)
            } else {
                return head.value
            }
        }
        return null
    }

    fun markDispatched(intent: Intent, change: MachineSettingChange, channel: Channel) {
        queued.remove(intent.slot)
        notices.remove(intent.slot)
        inFlight = Active(intent, change, channel)
    }

    fun observe(channel: Channel, currentChange: MachineSettingChange?, state: SettingsWriteTracker.State) {
        val current = inFlight ?: return
        if (current.channel != channel || current.change != currentChange) {
            stop(Feedback.UNKNOWN)
            return
        }
        when (state) {
            SettingsWriteTracker.State.CONFIRMED -> inFlight = null
            SettingsWriteTracker.State.FAILED -> stop(Feedback.FAILED)
            SettingsWriteTracker.State.UNKNOWN,
            SettingsWriteTracker.State.RECONCILED,
            SettingsWriteTracker.State.IDLE -> stop(Feedback.UNKNOWN)
            SettingsWriteTracker.State.WRITING,
            SettingsWriteTracker.State.WAITING_READBACK -> Unit
        }
    }

    fun stop(reason: Feedback) {
        val hadUnsent = queued.isNotEmpty()
        queued.keys.forEach { notices[it] = Feedback.NOT_SENT }
        inFlight?.let { current ->
            val slot = current.intent.slot
            notices[slot] = when {
                hadUnsent && reason == Feedback.UNKNOWN -> Feedback.UNKNOWN_WITH_UNSENT
                hadUnsent && reason == Feedback.FAILED -> Feedback.FAILED_WITH_UNSENT
                else -> reason
            }
        }
        inFlight = null
        queued.clear()
    }
}
