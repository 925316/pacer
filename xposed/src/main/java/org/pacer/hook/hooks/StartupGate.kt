// Bridges the pure-core StartupReadiness coordinator into the runtime hooks.
//
// The problem it solves: a target app may register for location before the synthetic
// GnssStatus has been delivered, or after. Pushing a fix before the sky is ready makes the
// app reject it ("has a fix but no satellites"), and waiting forever starves it. This gate
// holds the FIRST delivery of a stream listener until satellites are ready (or the grace
// window passes, then delivers degraded), then gets out of the way for every later fix.
//
// It only holds when the app actually listens for satellite status: an app that never
// registers a GnssStatus callback has nothing to wait for, so its first fix goes out at
// once (the common case - no added latency).
package org.pacer.hook.hooks

import android.os.SystemClock
import org.pacer.hook.config.PacerRuntimeConfig
import org.pacer.motion.StartupReadiness

object StartupGate {

    @Volatile private var readiness = StartupReadiness()

    /** Keys ("listenerId@runId") already registered this run, so a deadline is set once. */
    private val registered = HashSet<String>()

    @Volatile private var seenRun = 0L

    private fun runId(): Long = PacerRuntimeConfig.snapshot().startTimestamp

    private fun key(listenerId: Long, run: Long): String = listenerId.toString() + "@" + run

    private fun ensureRun(run: Long) {
        if (run != seenRun) {
            seenRun = run
            registered.clear()
            // Rebuild the coordinator with the configured first-frame grace window so the
            // built-in remote config actually governs how long a first fix may be held.
            readiness = StartupReadiness(PacerRuntimeConfig.remoteConfig.gnssFirstFrameDelayMillis)
        }
    }

    /** Called when a synthetic GnssStatus has actually been delivered this run. */
    fun markSatelliteReady() {
        val run = runId()
        if (run > 0L) readiness.onSatelliteReady(run)
    }

    /**
     * True when a stream listener may receive its first fix now. Returns true immediately for
     * an idle run or an app with no satellite-status listener; otherwise defers to the
     * coordinator (WAIT -> false, DELIVER/DEGRADED -> true).
     */
    fun allowFirstDelivery(listenerId: Long): Boolean {
        val run = runId()
        if (run <= 0L) return true
        if (!GnssStatusHooker.hasStatusSinks()) return true
        ensureRun(run)
        val now = SystemClock.elapsedRealtime()
        if (registered.add(key(listenerId, run))) {
            readiness.expectFirstFix("app", listenerId, run, now)
        }
        return when (readiness.verdict("app", listenerId, run, now)) {
            StartupReadiness.Verdict.DELIVER,
            StartupReadiness.Verdict.DELIVER_DEGRADED,
            -> true
            else -> false
        }
    }

    /** Called when a listener is unregistered, so it is never delivered to again. */
    fun cancel(listenerId: Long) {
        readiness.cancelListener(listenerId)
        val prefix = listenerId.toString() + "@"
        registered.removeAll { it.startsWith(prefix) }
    }

    /** Called when the simulation stops, clearing all readiness state for a clean next run. */
    fun onRunStopped() {
        val run = runId()
        if (run > 0L) readiness.cancelRun(run)
        registered.clear()
    }

    fun snapshot(): StartupReadiness.Snapshot = readiness.snapshot()
}
