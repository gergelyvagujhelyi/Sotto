package com.sotto.app.call.group

import com.sotto.app.call.group.GroupCallRoom.Answer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupCallRoomTest {
    private val family = setOf("astrid", "bjorn", "cecilia", "david", "elsa")

    private fun GroupCallRoom.plus(user: String) = (ask(user, family) as Answer.In).room
    private fun full() = GroupCallRoom.started("c", "astrid").plus("bjorn").plus("cecilia").plus("david")

    @Test
    fun `the first three to answer get in, the next is told it is full`() {
        assertTrue(full().isFull)
        assertEquals(Answer.Full, full().ask("elsa", family))
    }

    @Test
    fun `asking again changes nothing, also in a full call`() {
        assertEquals(Answer.In(full(), isNew = false), full().ask("david", family))
    }

    @Test
    fun `a place that comes free can be taken`() {
        assertTrue(full().without("bjorn").plus("elsa").has("elsa"))
    }

    @Test
    fun `only members get in, and a removed member leaves the call`() {
        assertEquals(Answer.NotAMember, GroupCallRoom.started("c", "astrid").ask("stranger", family))
        assertFalse(full().keeping(family - "cecilia").has("cecilia"))
    }

    @Test
    fun `the next longest in the call gives out seats once the first has left`() {
        assertEquals("astrid", full().seatGiver)
        assertEquals("bjorn", full().without("astrid").seatGiver)
        assertNull(GroupCallRoom.started("c", "astrid").without("astrid").seatGiver)
    }

    @Test
    fun `someone who left and came back is the newest`() {
        val back = full().without("astrid").plus("astrid")
        assertEquals("bjorn", back.seatGiver)
        assertEquals(listOf("bjorn", "cecilia", "david"), back.toCall("astrid"))
    }

    @Test
    fun `each pair is called by exactly one of the two`() {
        val room = full()
        val calls = room.seated.flatMap { s -> room.toCall(s.userId).map { setOf(s.userId, it) } }
        assertEquals(6, calls.size)
        assertEquals(6, calls.toSet().size)
    }

    @Test
    fun `a room told of by another phone is refused when it can't be one`() {
        assertNull(GroupCallRoom.of("c", emptyList()))
        assertNull(GroupCallRoom.of("c", (1..5).map { Seated("u$it", it) }))
        assertNull(GroupCallRoom.of("c", listOf(Seated("a", 1), Seated("a", 2))))
        assertNull(GroupCallRoom.of("c", listOf(Seated("a", 1), Seated("b", 1))))
        assertEquals("a", GroupCallRoom.of("c", listOf(Seated("b", 2), Seated("a", 1)))?.seatGiver)
    }
}
