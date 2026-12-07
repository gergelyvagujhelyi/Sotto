package com.sotto.app.data.remote

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WebSocketCallSignalsTest {

    /**
     * The app must take every call signal the relay forwards. 0.7.10 added call_verify to the
     * relay and the call code but not to the socket's list, so it was dropped unread.
     */
    @Test
    fun `the socket takes exactly the call signals the relay forwards`() {
        val source = listOf("../server/app/services/call_signals.py", "server/app/services/call_signals.py")
            .map(::File).first { it.exists() }.readText()
        val block = source.substringAfter("ALLOWED_SIGNAL_TYPES = frozenset({").substringBefore("})")
        val relay = Regex("\"(call_[a-z_]+)\"").findAll(block.lines().filterNot { it.trim().startsWith("#") }.joinToString("\n"))
            .map { it.groupValues[1] }.toSet()
        assertEquals(relay, CALL_SIGNAL_TYPES)
    }

    private fun frame(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `a call signal is read from the relay's message`() {
        val signal = callSignalOf(
            frame(
                """{"type": "call_offer", "sender_id": "a1", "call_id": "c1", "encrypted_payload": "e",
                   "signature": "s", "pqc_signature": "p", "kem_ciphertext": "k"}""",
            ),
        )!!
        assertEquals("a1", signal.senderId)
        assertEquals("call_offer", signal.signalType)
        assertEquals("c1", signal.callId)
        assertEquals("e", signal.encryptedPayload)
        assertEquals("s", signal.signature)
        assertEquals("p", signal.pqcSignature)
        assertEquals("k", signal.kemCiphertext)
        assertFalse(signal.ended)
    }

    /** The relay marks an offer whose caller's hangup came in the same delivery (a phone woken late). */
    @Test
    fun `an offer the relay marks as ended is read as ended`() {
        assertTrue(callSignalOf(frame("""{"type": "call_offer", "sender_id": "a1", "call_id": "c1", "ended": true}"""))!!.ended)
        assertFalse(callSignalOf(frame("""{"type": "call_offer", "sender_id": "a1", "call_id": "c1", "ended": false}"""))!!.ended)
        // Anything but a boolean true isn't the mark.
        assertFalse(callSignalOf(frame("""{"type": "call_offer", "sender_id": "a1", "call_id": "c1", "ended": "yes"}"""))!!.ended)
        assertFalse(callSignalOf(frame("""{"type": "call_offer", "sender_id": "a1", "call_id": "c1", "ended": "true"}"""))!!.ended)
        assertFalse(callSignalOf(frame("""{"type": "call_offer", "sender_id": "a1", "call_id": "c1", "ended": {}}"""))!!.ended)
    }

    @Test
    fun `a message without a sender is no call signal`() {
        assertNull(callSignalOf(frame("""{"type": "call_offer", "call_id": "c1"}""")))
    }
}
