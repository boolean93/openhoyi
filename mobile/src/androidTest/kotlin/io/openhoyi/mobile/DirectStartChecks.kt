package io.openhoyi.mobile

import android.app.AlertDialog
import android.app.Instrumentation
import android.widget.Button
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.MachineWriteRecoveryState

/** Uses the existing navigation fixture's Mock-only cup; its caller owns stop/preferences cleanup. */
internal class DirectStartChecks(private val test: Instrumentation) {
    fun startOnce(host: MainPageTestHost, service: MobileService) {
        check(BuildConfig.MOCK_MODE && host.activity.packageName == "io.openhoyi.mobile.mock")
        val fragment = host.extraction()
        var failure: Throwable? = null
        test.runOnMainSync { try {
            val field = MobileService::class.java.getDeclaredField("hub").apply { isAccessible = true }
            check(field.get(service) == null && service.running && !ShotGate.active(service.shotState))
            check(MobileService::class.java.getDeclaredField("mock").apply { isAccessible = true }
                .get(service) is MockDeviceRuntime)
            val before = service.chartTraceIdentity
            val start = requireNotNull(fragment.requireView().findViewWithTag<Button>("product/extraction/start"))
            verifyProtectedStart(fragment, service, start)
            service.refreshMockSnapshot(MobileMonotonicClock.elapsedRealtime())
            check(start.isShown && start.isEnabled && start.performClick())
            // A generic confirmation must not be dismissed to get a cup: start is synchronous.
            check(service.shotState == ExtractionState.RUNNING) {
                val now = MobileMonotonicClock.elapsedRealtime()
                val coffeeAgeMs = service.snapshot.coffeeAt?.let { now - it }
                val scaleAgeMs = service.snapshot.scaleObservation?.receivedAtMs?.let { now - it }
                "Direct start did not enter RUNNING: shotState=${service.shotState}, " +
                    "coffeeAgeMs=$coffeeAgeMs, scaleAgeMs=$scaleAgeMs, " +
                    "startDesc=${start.contentDescription}"
            }
            val trace = requireNotNull(service.chartTraceIdentity)
            check(trace != before)
            @Suppress("UNCHECKED_CAST")
            val dialogs = ExtractionFragment::class.java.getDeclaredField("transientDialogs")
                .apply { isAccessible = true }.get(fragment) as List<AlertDialog>
            check(dialogs.none { it.isShowing }) { "Start opened an ordinary confirmation" }
            val message = service.snapshot.message
            // Simulate an already queued second click on the same View, even though render has
            // now hidden Start. The real handler/service must reject it, not create another cup.
            check(start.performClick())
            check(service.shotState == ExtractionState.RUNNING && service.chartTraceIdentity == trace &&
                service.snapshot.message === message && dialogs.none { it.isShowing })
        } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }

    private fun verifyProtectedStart(fragment: ExtractionFragment, service: MobileService, start: Button) {
        val recoveryField = service.javaClass.getDeclaredField("machineWriteRecovery\$delegate").apply { isAccessible = true }
        val original = recoveryField.get(service)
        val render = fragment.javaClass.getDeclaredMethod("render").apply { isAccessible = true }
        val noticesField = fragment.javaClass.getDeclaredField("statusNotices").apply { isAccessible = true }
        val protectedFill = ExtractionHistoryVisualStyle(fragment.requireContext()).liveProtectedFill
        val state = service.shotState
        val trace = service.chartTraceIdentity
        val cases = mapOf(
            MachineWriteRecoveryState.Kind.BREW_WAIT to R.string.machine_recovery_brew_wait,
            MachineWriteRecoveryState.Kind.UNKNOWN to R.string.machine_recovery_unknown,
        )
        val quietCases = listOf(
            MachineWriteRecoveryState.Kind.SETTING,
            MachineWriteRecoveryState.Kind.CUP_RESET,
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
            MachineWriteRecoveryState.Kind.SLEEP_NOW,
        )
        try {
            quietCases.forEach { kind ->
                var writes = 0
                val recovery = MachineWriteRecoveryState(object : MachineWriteRecoveryState.Storage {
                    override fun read() = MachineWriteRecoveryState.Record(kind, "12:34:56:78:90:AB")
                    override fun write(record: MachineWriteRecoveryState.Record): Boolean {
                        writes++
                        return false
                    }
                })
                recoveryField.set(service, lazyOf(recovery))
                check(service.machineControlAttentionMessage == null)
                render.invoke(fragment)
                val protectedStart = requireNotNull(
                    fragment.requireView().findViewWithTag<Button>("product/extraction/start-protected"))
                check(start.isShown && start.isEnabled && !protectedStart.isShown && writes == 0)
            }
            cases.forEach { (kind, label) ->
                // Seed only an in-memory readback fence; no application record is replaced or cleared.
                var writes = 0
                val recovery = MachineWriteRecoveryState(object : MachineWriteRecoveryState.Storage {
                    override fun read() = MachineWriteRecoveryState.Record(
                        kind,
                        if (kind == MachineWriteRecoveryState.Kind.UNKNOWN) null else "12:34:56:78:90:AB",
                    )
                    override fun write(record: MachineWriteRecoveryState.Record): Boolean {
                        writes++
                        return false
                    }
                })
                recoveryField.set(service, lazyOf(recovery))
                val notice = fragment.getString(label)
                check(service.machineControlAttentionMessage == notice)
                render.invoke(fragment)
                val protectedStart = requireNotNull(
                    fragment.requireView().findViewWithTag<Button>("product/extraction/start-protected"))
                check(protectedStart.isShown && protectedStart.isEnabled && !start.isShown)
                check(protectedStart.text.toString() == fragment.getString(R.string.extraction_start))
                // The protected tone is a ripple over a solid muted-slate surface (not a tint list).
                val surface = (protectedStart.background as android.graphics.drawable.RippleDrawable)
                    .getDrawable(0) as android.graphics.drawable.GradientDrawable
                check(surface.color?.defaultColor == protectedFill &&
                    protectedStart.contentDescription.contains(notice))
                check(protectedStart.performClick())
                check(service.shotState == state && service.chartTraceIdentity == trace && recovery.kind == kind && writes == 0)
                val notices = (noticesField.get(fragment) as List<*>).filterIsInstance<ExtractionFragment.StatusNotice>()
                check(notices.count { it.detail == notice } == 1) { "The blocker must appear once in live status" }

                // A readback may commit between receiving the touch and dispatching its click.
                recoveryField.set(service, original)
                check(service.machineControlAttentionMessage == null)
                render.invoke(fragment)
                check(start.isShown && !protectedStart.isShown && start !== protectedStart)
                check(protectedStart.performClick())
                check(service.shotState == state && service.chartTraceIdentity == trace && writes == 0) {
                    "A queued tap on the previously grey Start dispatched after the blocker cleared"
                }
            }
        } finally {
            recoveryField.set(service, original)
            service.refreshMockSnapshot(MobileMonotonicClock.elapsedRealtime())
            render.invoke(fragment)
        }
    }
}
