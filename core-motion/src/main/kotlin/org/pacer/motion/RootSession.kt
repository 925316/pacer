package org.pacer.motion

/**
 * Authoritative simulation session owned by the (future) standalone Root runtime process.
 *
 * The competitor keeps a root `app_process` daemon alive independently of the UI so that a
 * run survives the UI process being reclaimed: when the app is reopened it re-attaches to
 * the still-running session, continues the same route from where it was, and is **not
 * charged twice** for the same run. Pacer has no such daemon yet; this is the pure state
 * machine it will run, so all the tricky lifecycle rules are unit-tested before any root
 * process exists.
 *
 * Time model: a run's [elapsedMs] only advances while RUNNING; PAUSED and the gap before a
 * re-attach do not count. The [chargeId] is the run id and never changes on pause/resume or
 * on restore, which is exactly what prevents a double charge: a resumed run reuses the same
 * charge id. [chargeCount] only advances when a genuinely new run starts.
 *
 * Pure Kotlin, no Android. The runtime/root layer calls these methods with wall-clock ms and
 * serialises [Snapshot] to survive a process restart.
 */
class RootSession {

    enum class State { IDLE, RUNNING, PAUSED, STOPPED }

    /** Serialisable view used for crash recovery / hand-off between processes. */
    data class Snapshot(
        val state: State,
        val runId: Long,
        val routeId: Long,
        val accumulatedMs: Long,
        val distanceMeters: Double,
        val chargeId: Long,
        val chargeCount: Int,
        val clients: Set<String>,
    )

    private var state: State = State.IDLE
    private var runId: Long = 0L
    private var routeId: Long = 0L

    /** Active time banked from completed RUNNING segments, ms. */
    private var accumulatedMs: Long = 0L

    /** When the current RUNNING segment began, or 0 when not running. */
    private var activeSinceMs: Long = 0L

    private var distanceMeters: Double = 0.0
    private var chargeId: Long = 0L
    private var chargeCount: Int = 0
    private val clients = LinkedHashSet<String>()

    fun state(): State = state

    fun runId(): Long = runId

    fun routeId(): Long = routeId

    fun distanceMeters(): Double = distanceMeters

    /** Stable identity of the current run's entitlement; unchanged across pause/resume/restore. */
    fun chargeId(): Long = chargeId

    fun chargeCount(): Int = chargeCount

    fun hasClients(): Boolean = clients.isNotEmpty()

    /**
     * Starts a new run. Idempotent while the same run is already RUNNING/PAUSED (returns
     * false, no extra charge). A different run is only accepted from IDLE/STOPPED (call
     * [stop] first); this keeps one authoritative run per session.
     */
    fun start(runId: Long, routeId: Long, nowMs: Long): Boolean {
        if (state == State.RUNNING || state == State.PAUSED) {
            return false // already have an active run; must stop before starting another
        }
        this.runId = runId
        this.routeId = routeId
        this.accumulatedMs = 0L
        this.activeSinceMs = nowMs
        this.distanceMeters = 0.0
        this.chargeId = runId
        this.chargeCount += 1
        this.state = State.RUNNING
        return true
    }

    /** RUNNING -> PAUSED, banking the active segment. No-op otherwise (returns false). */
    fun pause(nowMs: Long): Boolean {
        if (state != State.RUNNING) return false
        accumulatedMs += (nowMs - activeSinceMs).coerceAtLeast(0L)
        activeSinceMs = 0L
        state = State.PAUSED
        return true
    }

    /** PAUSED -> RUNNING, opening a fresh active segment. No-op otherwise (returns false). */
    fun resume(nowMs: Long): Boolean {
        if (state != State.PAUSED) return false
        activeSinceMs = nowMs
        state = State.RUNNING
        return true
    }

    /** Ends the run; banks any active segment. From IDLE this is a no-op returning false. */
    fun stop(nowMs: Long): Boolean {
        if (state == State.IDLE || state == State.STOPPED) return false
        if (state == State.RUNNING) accumulatedMs += (nowMs - activeSinceMs).coerceAtLeast(0L)
        activeSinceMs = 0L
        state = State.STOPPED
        return true
    }

    /** Monotonic route progress; ignored unless a run is active. */
    fun updateProgress(distanceMeters: Double) {
        if (state == State.RUNNING || state == State.PAUSED) {
            this.distanceMeters = distanceMeters.coerceAtLeast(0.0)
        }
    }

    /** Active (non-paused) elapsed time as of [nowMs]. */
    fun elapsedMs(nowMs: Long): Long {
        var total = accumulatedMs
        if (state == State.RUNNING && activeSinceMs > 0L) {
            total += (nowMs - activeSinceMs).coerceAtLeast(0L)
        }
        return total
    }

    fun attachClient(id: String): Boolean = clients.add(id)

    fun detachClient(id: String): Boolean = clients.remove(id)

    /** True when a run is live but nobody is attached to it (UI was reclaimed). */
    fun needsClientReconnect(): Boolean =
        (state == State.RUNNING || state == State.PAUSED) && clients.isEmpty()

    fun snapshot(): Snapshot = Snapshot(
        state = state,
        runId = runId,
        routeId = routeId,
        accumulatedMs = accumulatedMs,
        distanceMeters = distanceMeters,
        chargeId = chargeId,
        chargeCount = chargeCount,
        clients = LinkedHashSet(clients),
    )

    companion object {
        /**
         * Rebuilds a session from [snapshot] after a process restart. A run that was RUNNING
         * when the snapshot was taken resumes as RUNNING from [nowMs] (downtime is not
         * charged); a PAUSED run stays paused. [chargeId] is preserved so the resumed run is
         * never charged again.
         */
        fun restore(snapshot: Snapshot, nowMs: Long): RootSession {
            val s = RootSession()
            s.state = snapshot.state
            s.runId = snapshot.runId
            s.routeId = snapshot.routeId
            s.accumulatedMs = snapshot.accumulatedMs
            s.distanceMeters = snapshot.distanceMeters
            s.chargeId = snapshot.chargeId
            s.chargeCount = snapshot.chargeCount
            s.clients.addAll(snapshot.clients)
            s.activeSinceMs = if (snapshot.state == State.RUNNING) nowMs else 0L
            return s
        }
    }
}
