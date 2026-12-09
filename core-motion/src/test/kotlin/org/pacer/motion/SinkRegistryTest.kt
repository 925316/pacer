package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SinkRegistryTest {

    @Test
    fun `added sink starts pending and is delivered to once`() {
        val reg = SinkRegistry<String>()
        assertTrue(reg.add("a"))
        assertFalse("duplicate add rejected", reg.add("a"))
        var delivered = 0
        reg.deliver { delivered++ }
        assertEquals(1, delivered)
    }

    @Test
    fun `register then immediate cancel never delivers`() {
        val reg = SinkRegistry<String>()
        reg.add("ghost")
        reg.cancel("ghost")
        var delivered = 0
        reg.deliver { delivered++ }
        assertEquals("a cancelled registration must not receive a callback", 0, delivered)
    }

    @Test
    fun `remove cancels in flight and prunes`() {
        val reg = SinkRegistry<String>()
        reg.add("x")
        reg.remove("x")
        var delivered = 0
        reg.deliver { delivered++ }
        assertEquals(0, delivered)
        assertTrue(reg.isEmpty())
    }

    @Test
    fun `multiple sinks deliver independently`() {
        val reg = SinkRegistry<String>()
        reg.add("a")
        reg.add("b")
        reg.cancel("b")
        val got = ArrayList<String>()
        reg.deliver { got.add(it) }
        assertEquals(listOf("a"), got)
    }

    @Test
    fun `gate transitions pending active cancelled`() {
        val g = RegistrationGate()
        assertTrue(g.accepts())
        assertFalse(g.isActive())
        g.commit()
        assertTrue(g.isActive())
        g.cancel()
        assertTrue(g.isCancelled())
        assertFalse(g.accepts())
    }
}
