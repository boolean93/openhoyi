package io.openhoyi.mobile

import io.openhoyi.session.PassiveShotDetector

/** Missing, zero (possibly frozen) and interrupted timers do not establish a rinse. */
internal fun isShortManualRinse(curveId: String, ended: Boolean, seconds: Int?, interrupted: Boolean?): Boolean =
    curveId == "manual" && ended && interrupted != true &&
        seconds != null && seconds in 1 until PassiveShotDetector.MIN_MANUAL_CUP_SECONDS

/** An old timer may have reset late in a real cup. Do not erase conflicting or incomplete evidence. */
internal fun hasShortRinseCoverage(coverageMs: Long?): Boolean =
    coverageMs != null && coverageMs in 1L until PassiveShotDetector.MIN_MANUAL_CUP_SECONDS * 1000L
