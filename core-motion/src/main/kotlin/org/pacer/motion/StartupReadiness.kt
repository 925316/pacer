package org.pacer.motion

/**
 * Coordinates the two orderings that a GNSS simulation start can arrive in, so a target
 * app never sees "a fix with no satellites" or waits forever for a satellite status that
 * was already delivered before it registered.
 *
 * The real failure this closes (seen in the competitor as "定位失败 62 / 未知错误"): a
 * simulation can
 *
 *   (A) deliver the synthetic GnssStatus (satellite init) *before* the app's first
 *       continuous location is pushed, or
 *   (B) the app registers its listener *first* and the satellite status has not been
 *       produced yet.
 *
 * In (A) the first fix must go out immediately. In (B) the fix must not be pushed until
 * satellites are ready, or it is rejected by the app as a "no satellites but a fix"
 * inconsistency. If satellites never arrive within [graceMs] the fix is still delivered
 * (DEGRADED) rather than starved forever.
 *
 * Isolation is per (caller, listenerId, runId): cancelling one listener, or stopping one
 * run, never affects another run's or listener's state. Everything for a run is cleared
 * on [cancelRun] (stop simulation), so a later run starts clean.
 *
 * Pure Kotlin / no Android: unit-testable, and the xposed layer only calls [expectFirstFix],
 * [onSatelliteReady], [verdict] and the cancel helpers with wall-clock milliseconds.
 */
class StartupReadiness(
    /** How long a listener waits for satellite init before the fix is delivered degraded. */
    private val graceMs: Long = DEFAULT_GRACE_MS,
) {

    /** Per-listener lifecycle of the first-fix delivery decision. */
    enum class State {
        /** Registered, first fix expected, satellite init not seen yet, deadline not reached. */
        WAITING_SATELLITE,

        /** Satellite init observed for this run: the first fix may be delivered now. */
        READY,

        /** Deadline passed without satellite init: deliver anyway, flagged degraded. */
        DEGRADED,

        /** Listener removed / run stopped / failed: must never be delivered to. */
        CANCELLED,
    }

    /** What the caller (the hook) should do with the pending first fix. */
    enum class Verdict { WAIT, DELIVER, DELIVER_DEGRADED, CANCELLED }

    /** Identity of one listener registration within one simulation run. */
    data class Key(val caller: String, val listenerId: Long, val runId: Long)

    /** Diagnostics snapshot; cheap enough to log per install/heartbeat. */
    data class Snapshot(
        val waiting: Int,
        val ready: Int,
        val degraded: Int,
        val cancelled: Int,
    ) {
        val tracked: Int get() = waiting + ready + degraded + cancelled
    }

    private class Entry(var state: State, val deadlineMs: Long)

    private val lock = Any()

    /** runIds for which satellite init has already been observed. */
    private val satelliteReadyRuns = HashSet<Long>()
    private val entries = LinkedHashMap<Key, Entry>()

    /**
     * Records that a listener is about to receive its first fix for [runId].
     *
     * If satellites for this run are already ready the entry starts READY (ordering A);
     * otherwise it starts WAITING_SATELLITE with a deadline of now + [graceMs] (ordering B).
     * Re-registering the same key resets its deadline and re-derives its state.
     */
    fun expectFirstFix(caller: String, listenerId: Long, runId: Long, nowMs: Long): State =
        synchronized(lock) {
            val key = Key(caller, listenerId, runId)
            val state =
                if (satelliteReadyRuns.contains(runId)) State.READY else State.WAITING_SATELLITE
            entries[key] = Entry(state, nowMs + graceMs)
            state
        }

    /**
     * Records that satellite init for [runId] has been observed. Any listener of this run
     * still WAITING_SATELLITE flips to READY immediately.
     */
    fun onSatelliteReady(runId: Long) {
        synchronized(lock) {
            satelliteReadyRuns.add(runId)
            for ((key, entry) in entries) {
                // A listener still waiting flips to READY; one that already went DEGRADED is
                // promoted back to a clean READY so later fixes are not flagged degraded.
                if (key.runId == runId &&
                    (entry.state == State.WAITING_SATELLITE || entry.state == State.DEGRADED)
                ) {
                    entry.state = State.READY
                }
            }
        }
    }

    fun isSatelliteReady(runId: Long): Boolean = synchronized(lock) { satelliteReadyRuns.contains(runId) }

    /**
     * The decision for one pending first fix at [nowMs]. This is the single call the hook
     * makes on every delivery attempt; it also advances WAITING_SATELLITE -> DEGRADED when
     * the deadline has passed, so a stalled satellite init can never starve the app.
     */
    fun verdict(caller: String, listenerId: Long, runId: Long, nowMs: Long): Verdict =
        synchronized(lock) {
            val key = Key(caller, listenerId, runId)
            val entry = entries[key] ?: return Verdict.CANCELLED
            when (entry.state) {
                State.CANCELLED -> Verdict.CANCELLED
                State.READY -> Verdict.DELIVER
                State.DEGRADED -> Verdict.DELIVER_DEGRADED
                State.WAITING_SATELLITE ->
                    when {
                        satelliteReadyRuns.contains(runId) -> {
                            entry.state = State.READY
                            Verdict.DELIVER
                        }
                        nowMs >= entry.deadlineMs -> {
                            entry.state = State.DEGRADED
                            Verdict.DELIVER_DEGRADED
                        }
                        else -> Verdict.WAIT
                    }
            }
        }

    /** Current state without advancing the clock (read-only; may lag a deadline). */
    fun state(caller: String, listenerId: Long, runId: Long): State =
        synchronized(lock) { entries[Key(caller, listenerId, runId)]?.state ?: State.CANCELLED }

    /** Cancels a single registration (removeUpdates / registration failure). */
    fun cancel(caller: String, listenerId: Long, runId: Long) {
        synchronized(lock) {
            val key = Key(caller, listenerId, runId)
            entries[key]?.state = State.CANCELLED
        }
    }

    /** Cancels every registration belonging to one listener (listener identity is unique). */
    fun cancelListener(listenerId: Long) {
        synchronized(lock) {
            for ((key, entry) in entries) {
                if (key.listenerId == listenerId) entry.state = State.CANCELLED
            }
        }
    }

    /**
     * Stops a whole run: every listener of [runId] is cancelled and the run's satellite
     * readiness is forgotten, so the next run with the same id starts from scratch.
     */
    fun cancelRun(runId: Long) {
        synchronized(lock) {
            satelliteReadyRuns.remove(runId)
            for ((key, entry) in entries) {
                if (key.runId == runId) entry.state = State.CANCELLED
            }
        }
    }

    /** Drops every entry and all satellite flags (module teardown). */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            satelliteReadyRuns.clear()
        }
    }

    /** Count of live entries by state; cancelled entries are counted (not yet pruned). */
    fun snapshot(): Snapshot = synchronized(lock) {
        var waiting = 0
        var ready = 0
        var degraded = 0
        var cancelled = 0
        for (e in entries.values) when (e.state) {
            State.WAITING_SATELLITE -> waiting++
            State.READY -> ready++
            State.DEGRADED -> degraded++
            State.CANCELLED -> cancelled++
        }
        Snapshot(waiting, ready, degraded, cancelled)
    }

    /** Removes CANCELLED entries so a long session does not accumulate dead registrations. */
    fun pruneCancelled() {
        synchronized(lock) {
            entries.entries.removeIf { it.value.state == State.CANCELLED }
        }
    }

    companion object {
        /** Default grace window; mirrors the competitor's gnssFirstFrameDelayMillis default. */
        const val DEFAULT_GRACE_MS: Long = 1500L
    }
}
