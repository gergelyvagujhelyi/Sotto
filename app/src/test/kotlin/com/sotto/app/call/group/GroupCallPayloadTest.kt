package com.sotto.app.call.group

import com.sotto.app.call.FreshKeys
import com.sotto.app.call.group.GroupCallPayload.Companion.ANSWER
import com.sotto.app.call.group.GroupCallPayload.Companion.JOIN
import com.sotto.app.call.group.GroupCallPayload.Companion.OFFER
import com.sotto.app.call.group.GroupCallPayload.Companion.RING
import com.sotto.app.call.group.GroupCallPayload.Companion.STATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupCallPayloadTest {
    private val group = "0123456789abcdef0123456789abcdef"
    private val fresh = FreshKeys(1, "x", "kem")

    private fun of(kind: String) = GroupCallPayload(kind = kind, groupId = group, sentAt = 1_000)
    private fun read(p: GroupCallPayload) = GroupCallCodec.decode(GroupCallCodec.encode(p))

    @Test
    fun `the version is always written`() {
        val wire = GroupCallCodec.encode(GroupCallPayload(kind = GroupCallPayload.LEAVE, groupId = "0123456789abcdef0123456789abcdef", sentAt = 1))
        assertTrue(wire, "\"v\":1" in wire)
    }

    @Test
    fun `a ring carries who is in the call`() {
        val room = GroupCallRoom("c", listOf(Seated("astrid", 1), Seated("bjorn", 2)))
        assertEquals(room, read(of(RING).copy(seated = room.toWire()))?.room("c"))
    }

    @Test
    fun `an empty state means the call is over, an empty ring means nothing`() {
        assertNotNull(read(of(STATE).copy(seated = emptyList())))
        assertNull(read(of(RING).copy(seated = emptyList())))
        assertNull(read(of(STATE)))
    }

    @Test
    fun `an offer or answer without one-time keys is refused`() {
        for (kind in listOf(OFFER, ANSWER)) {
            assertNull(read(of(kind).copy(sdp = "v=0")))
            assertNull(read(of(kind).copy(fresh = fresh)))
            assertNotNull(read(of(kind).copy(sdp = "v=0", fresh = fresh)))
        }
    }

    @Test
    fun `what isn't well formed is refused`() {
        assertNull(GroupCallCodec.decode("not json"))
        assertNull(read(of("dance")))
        assertNull(read(of(JOIN).copy(groupId = "family")))
        assertNull(read(of(JOIN).copy(sentAt = 0)))
        assertNull(read(of(JOIN).copy(version = 2)))
        assertNull(read(of(OFFER).copy(sdp = "x".repeat(GroupCallPayload.MAX_SDP + 1), fresh = fresh)))
        assertNull(read(of(STATE).copy(seated = (1..5).map { GroupCallPayload.Seat("u$it", it) })))
    }

    @Test
    fun `a field a newer Sotto adds doesn't get in the way`() {
        val text = GroupCallCodec.encode(of(JOIN)).dropLast(1) + ",\"new\":1}"
        assertNotNull(GroupCallCodec.decode(text))
    }
}
