package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupReadinessTest {

    private val c = StartupReadiness(graceMs = 1000)

    // ---- ordering B: listener registers before satellites arrive --------------------

    @Test
    fun `listener before satellite waits then delivers once satellite arrives`() {
        assertEquals(
            StartupReadiness.State.WAITING_SATELLITE,
            c.expectFirstFix("app", listenerId = 1, runId = 7, nowMs = 0),
        )
        assertEquals(StartupReadiness.Verdict.WAIT, c.verdict("app", 1, 7, nowMs = 0))
        c.onSatelliteReady(runId = 7)
        assertEquals(StartupReadiness.Verdict.DELIVER, c.verdict("app", 1, 7, nowMs = 1))
    }

    @Test
    fun `satellite arriving flips an already-waiting listener without a verdict call first`() {
        c.expectFirstFix("app", 1, 7, nowMs = 0)
        c.onSatelliteReady(7)
        assertEquals(StartupReadiness.State.READY, c.state("app", 1, 7))
    }

    // ---- ordering A: satellites ready before the listener registers ----------------

    @Test
    fun `satellite before listener makes the first fix deliver immediately`() {
        c.onSatelliteReady(runId = 7)
        assertEquals(
            StartupReadiness.State.READY,
            c.expectFirstFix("app", listenerId = 1, runId = 7, nowMs = 0),
        )
        assertEquals(StartupReadiness.Verdict.DELIVER, c.verdict("app", 1, 7, nowMs = 0))
    }

    // ---- deadline degrades, never starves -----------------------------------------

    @Test
    fun `no satellite within grace degrades instead of waiting forever`() {
        c.expectFirstFix("app", 1, 7, nowMs = 0)
        // Before the deadline it still waits.
        assertEquals(StartupReadiness.Verdict.WAIT, c.verdict("app", 1, 7, nowMs = 999))
        // At/after the deadline it delivers degraded.
        assertEquals(StartupReadiness.Verdict.DELIVER_DEGRADED, c.verdict("app", 1, 7, nowMs = 1000))
        // And it stays degraded afterwards.
        assertEquals(StartupReadiness.Verdict.DELIVER_DEGRADED, c.verdict("app", 1, 7, nowMs = 5000))
        assertEquals(StartupReadiness.State.DEGRADED, c.state("app", 1, 7))
    }

    @Test
    fun `late satellite after degrade promotes to a clean deliver`() {
        c.expectFirstFix("app", 1, 7, nowMs = 0)
        assertEquals(StartupReadiness.Verdict.DELIVER_DEGRADED, c.verdict("app", 1, 7, nowMs = 1000))
        c.onSatelliteReady(7)
        assertEquals(StartupReadiness.Verdict.DELIVER, c.verdict("app", 1, 7, nowMs = 1001))
    }

    // ---- cancellation --------------------------------------------------------------

    @Test
    fun `cancel makes the listener never deliver even after satellites arrive`() {
        c.expectFirstFix("app", 1, 7, nowMs = 0)
        c.cancel("app", 1, 7)
        c.onSatelliteReady(7)
        assertEquals(StartupReadiness.Verdict.CANCELLED, c.verdict("app", 1, 7, nowMs = 1))
    }

    @Test
    fun `unknown key is treated as cancelled`() {
        assertEquals(StartupReadiness.Verdict.CANCELLED, c.verdict("ghost", 99, 7, nowMs = 0))
    }

    @Test
    fun `cancelListener cancels only that listeners registrations`() {
        c.expectFirstFix("app", listenerId = 1, runId = 7, nowMs = 0)
        c.expectFirstFix("app", listenerId = 2, runId = 7, nowMs = 0)
        c.onSatelliteReady(7)
        c.cancelListener(1)
        assertEquals(StartupReadiness.Verdict.CANCELLED, c.verdict("app", 1, 7, nowMs = 1))
        assertEquals(StartupReadiness.Verdict.DELIVER, c.verdict("app", 2, 7, nowMs = 1))
    }

    // ---- run isolation -------------------------------------------------------------

    @Test
    fun `satellite readiness of one run does not leak into another`() {
        c.expectFirstFix("app", 1, runId = 7, nowMs = 0)
        c.expectFirstFix("app", 1, runId = 8, nowMs = 0)
        c.onSatelliteReady(runId = 7)
        assertEquals(StartupReadiness.Verdict.DELIVER, c.verdict("app", 1, 7, nowMs = 1))
        assertEquals(StartupReadiness.Verdict.WAIT, c.verdict("app", 1, 8, nowMs = 1))
    }

    @Test
    fun `cancelRun forgets satellite flag so a fresh run starts waiting`() {
        c.onSatelliteReady(runId = 7)
        c.expectFirstFix("app", 1, runId = 7, nowMs = 0)
        assertTrue(c.isSatelliteReady(7))
        c.cancelRun(runId = 7)
        assertFalse(c.isSatelliteReady(7))
        // Same run id reused later must wait again, not inherit the old readiness.
        assertEquals(StartupReadiness.State.WAITING_SATELLITE, c.expectFirstFix("app", 1, runId = 7, nowMs = 10))
    }

    // ---- re-register + snapshot + prune -------------------------------------------

    @Test
    fun `re-registering the same key resets the deadline`() {
        c.expectFirstFix("app", 1, 7, nowMs = 0) // deadline 1000
        c.expectFirstFix("app", 1, 7, nowMs = 800) // deadline 1800
        assertEquals(StartupReadiness.Verdict.WAIT, c.verdict("app", 1, 7, nowMs = 1200))
        assertEquals(StartupReadiness.Verdict.DELIVER_DEGRADED, c.verdict("app", 1, 7, nowMs = 1800))
    }

    @Test
    fun `snapshot counts each state and prune removes cancelled`() {
        c.expectFirstFix("a", 1, 7, nowMs = 0) // waiting
        c.expectFirstFix("a", 2, 7, nowMs = 0) // waiting
        c.onSatelliteReady(7) // both -> ready
        c.expectFirstFix("a", 3, 8, nowMs = 0) // waiting (run 8)
        c.cancel("a", 1, 7) // ready -> cancelled
        val s = c.snapshot()
        assertEquals(1, s.ready) // listener 2
        assertEquals(1, s.waiting) // listener 3
        assertEquals(1, s.cancelled) // listener 1
        assertEquals(0, s.degraded)
        c.pruneCancelled()
        assertEquals(0, c.snapshot().cancelled)
    }
}
