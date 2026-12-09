package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootSessionTest {

    @Test
    fun `start opens a run and charges once`() {
        val s = RootSession()
        assertTrue(s.start(runId = 7, routeId = 3, nowMs = 1000))
        assertEquals(RootSession.State.RUNNING, s.state())
        assertEquals(7L, s.runId())
        assertEquals(7L, s.chargeId())
        assertEquals(1, s.chargeCount())
    }

    @Test
    fun `elapsed advances only while running`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        assertEquals(0L, s.elapsedMs(1000))
        assertEquals(500L, s.elapsedMs(1500))
    }

    @Test
    fun `pause banks time and freezes the clock`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        assertTrue(s.pause(nowMs = 1600)) // banked 600
        assertEquals(RootSession.State.PAUSED, s.state())
        assertEquals(600L, s.elapsedMs(1600))
        assertEquals(600L, s.elapsedMs(9999)) // frozen while paused
    }

    @Test
    fun `resume continues from where it paused`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        s.pause(nowMs = 1600) // 600 banked
        assertTrue(s.resume(nowMs = 5000))
        assertEquals(600L, s.elapsedMs(5000))
        assertEquals(1100L, s.elapsedMs(5500)) // +500 running
    }

    @Test
    fun `stop banks and marks stopped`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        assertTrue(s.stop(nowMs = 1800)) // 800 banked
        assertEquals(RootSession.State.STOPPED, s.state())
        assertEquals(800L, s.elapsedMs(9999))
        assertFalse("second stop is a no-op", s.stop(nowMs = 9000))
    }

    @Test
    fun `start while running does not double charge`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        assertFalse(s.start(7, 3, nowMs = 1200)) // idempotent
        assertFalse(s.start(8, 4, nowMs = 1300)) // different run rejected until stop
        assertEquals(1, s.chargeCount())
        assertEquals(7L, s.chargeId())
    }

    @Test
    fun `resume never changes the charge id`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        val before = s.chargeId()
        s.pause(nowMs = 1500)
        s.resume(nowMs = 2000)
        assertEquals(before, s.chargeId())
        assertEquals(1, s.chargeCount())
    }

    @Test
    fun `progress and clock survive a UI detach and reattach`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        s.attachClient("ui")
        s.updateProgress(42.0)
        s.detachClient("ui")
        assertTrue(s.needsClientReconnect())
        // The run keeps accruing while the UI is gone.
        assertEquals(42.0, s.distanceMeters(), 1e-9)
        assertEquals(2000L, s.elapsedMs(3000))
        assertTrue(s.attachClient("ui2"))
        assertFalse(s.needsClientReconnect())
    }

    @Test
    fun `needsClientReconnect is false before start and when clients attached`() {
        val s = RootSession()
        assertFalse(s.needsClientReconnect())
        s.start(7, 3, nowMs = 0)
        s.attachClient("ui")
        assertFalse(s.needsClientReconnect())
    }

    @Test
    fun `snapshot and restore preserve run identity and do not recharge`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        s.updateProgress(120.0)
        val snap = s.snapshot()
        val restored = RootSession.restore(snap, nowMs = 60_000)
        assertEquals(RootSession.State.RUNNING, restored.state())
        assertEquals(7L, restored.runId())
        assertEquals(7L, restored.chargeId())
        assertEquals(1, restored.chargeCount())
        assertEquals(120.0, restored.distanceMeters(), 1e-9)
        // Downtime between snapshot and restore is not charged: clock restarts at nowMs.
        assertEquals(0L, restored.elapsedMs(60_000))
        assertEquals(1000L, restored.elapsedMs(61_000))
    }

    @Test
    fun `restore of a paused run stays paused and can resume`() {
        val s = RootSession()
        s.start(7, 3, nowMs = 1000)
        s.pause(nowMs = 1600) // 600 banked
        val restored = RootSession.restore(s.snapshot(), nowMs = 60_000)
        assertEquals(RootSession.State.PAUSED, restored.state())
        assertEquals(600L, restored.elapsedMs(60_000))
        assertTrue(restored.resume(nowMs = 60_000))
        assertEquals(1100L, restored.elapsedMs(60_500))
    }

    @Test
    fun `stop from idle is a no-op`() {
        val s = RootSession()
        assertFalse(s.stop(nowMs = 1000))
        assertEquals(RootSession.State.IDLE, s.state())
        assertEquals(0, s.chargeCount())
    }
}
