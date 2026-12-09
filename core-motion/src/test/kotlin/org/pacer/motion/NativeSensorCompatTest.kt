package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NativeSensorCompatTest {

    private val compat = NativeSensorCompat()
    private val sendEvents = "SensorService::SensorEventConnection::sendEvents"
    private val sendAll = "SensorService::sendEventsToAllClients"

    private val template = NativeSensorCompat.CompatTemplate(
        id = "hyperos-v1",
        requiredFunctions = setOf(sendEvents, sendAll),
        requiredStructFields = setOf("aSensorEvent.padding0", "aSensorEvent.mSensor"),
        hookOffsets = mapOf(sendEvents to 0x1234L, sendAll to 0x5678L),
    )

    private fun sig(
        functions: Set<String> = setOf(sendEvents, sendAll),
        fields: Set<String> = setOf("aSensorEvent.padding0", "aSensorEvent.mSensor"),
        hash: String? = null,
        sdk: Int = 0,
    ) = NativeSensorCompat.FirmwareSignature(functions, fields, hash, sdk)

    @Test
    fun `structural match returns the template with offsets`() {
        val r = compat.match(sig(), listOf(template))
        assertEquals(NativeSensorCompat.Verdict.MATCH, r.verdict)
        assertEquals("hyperos-v1", r.template?.id)
        assertEquals(0x1234L, r.template?.hookOffsets?.get(sendEvents))
    }

    @Test
    fun `empty signature is rejected as no signature`() {
        val r = compat.match(sig(functions = emptySet()), listOf(template))
        assertEquals(NativeSensorCompat.Verdict.NO_SIGNATURE, r.verdict)
        assertNull(r.template)
    }

    @Test
    fun `missing function yields no template`() {
        val r = compat.match(sig(functions = setOf(sendEvents)), listOf(template))
        assertEquals(NativeSensorCompat.Verdict.NO_TEMPLATE, r.verdict)
        assertNull(r.template)
    }

    @Test
    fun `missing struct field yields struct mismatch`() {
        val r = compat.match(sig(fields = setOf("aSensorEvent.padding0")), listOf(template))
        assertEquals(NativeSensorCompat.Verdict.STRUCT_MISMATCH, r.verdict)
    }

    @Test
    fun `android sdk version alone does not select a template`() {
        // Same structure, wildly different sdk level: still a match. Version is a hint.
        val r = compat.match(sig(sdk = 99), listOf(template))
        assertEquals(NativeSensorCompat.Verdict.MATCH, r.verdict)
    }

    @Test
    fun `code hash drift is rejected`() {
        val pinned = template.copy(codeHash = "abc")
        val r = compat.match(sig(hash = "def"), listOf(pinned))
        assertEquals(NativeSensorCompat.Verdict.HASH_MISMATCH, r.verdict)
        assertNull(r.template)
    }

    @Test
    fun `matching code hash is accepted`() {
        val pinned = template.copy(codeHash = "abc")
        val r = compat.match(sig(hash = "abc"), listOf(pinned))
        assertEquals(NativeSensorCompat.Verdict.MATCH, r.verdict)
    }

    @Test
    fun `an unpinned template is trusted even when a hash is present`() {
        // template.codeHash is null, so a present signature hash must not block it.
        val r = compat.match(sig(hash = "whatever"), listOf(template))
        assertEquals(NativeSensorCompat.Verdict.MATCH, r.verdict)
    }

    @Test
    fun `most specific template wins`() {
        val general = NativeSensorCompat.CompatTemplate(
            id = "general",
            requiredFunctions = setOf(sendEvents),
        )
        val specific = NativeSensorCompat.CompatTemplate(
            id = "specific",
            requiredFunctions = setOf(sendEvents),
            requiredStructFields = setOf("aSensorEvent.padding0"),
        )
        val r = compat.match(sig(fields = setOf("aSensorEvent.padding0")), listOf(general, specific))
        assertEquals(NativeSensorCompat.Verdict.MATCH, r.verdict)
        assertEquals("specific", r.template?.id)
    }

    @Test
    fun `template with no required functions never matches implicitly`() {
        val empty = NativeSensorCompat.CompatTemplate(id = "empty", requiredFunctions = emptySet())
        val r = compat.match(sig(), listOf(empty))
        assertEquals(NativeSensorCompat.Verdict.NO_TEMPLATE, r.verdict)
        assertNull(r.template)
    }

    @Test
    fun `match carries a human readable reason`() {
        val r = compat.match(sig(), listOf(template))
        assertNotNull(r.reason)
        assertEquals(true, r.reason.contains("hyperos-v1"))
    }
}
