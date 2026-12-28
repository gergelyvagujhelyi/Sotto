package com.sotto.app.call.group

import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.domain.model.GroupCallInfo
import com.sotto.app.domain.model.GroupCallPerson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the call screen shows of a group call. */
class GroupCallShownTest {
    private fun call(direction: CallDirection) =
        CallState("c", "g", "Family", direction, CallStatus.CONNECTING, group = GroupCallInfo("astrid", "Astrid"))

    private fun shown(phase: GroupCallPhase, vararg people: Person, connectedAt: Long? = null, direction: CallDirection = CallDirection.OUTGOING) =
        groupCallState(call(direction), GroupCallView(phase, people.toList(), connectedAt)) { it.replaceFirstChar(Char::uppercase) }

    @Test
    fun `it rings until somebody comes in, then connects`() {
        assertEquals(CallStatus.RINGING, shown(GroupCallPhase.IN, Person("bjorn", PersonStatus.RINGING)).status)
        val coming = shown(GroupCallPhase.IN, Person("bjorn", PersonStatus.CONNECTING), Person("cecilia", PersonStatus.RINGING))
        assertEquals(CallStatus.CONNECTING, coming.status)
        assertTrue(coming.answered)
        assertEquals(listOf("Bjorn", "Cecilia"), coming.group!!.people.map { it.name })
    }

    @Test
    fun `one lost connection shows on that person only`() {
        val one = shown(GroupCallPhase.IN, Person("bjorn", PersonStatus.LOST), Person("cecilia", PersonStatus.CONNECTED), connectedAt = 5)
        assertFalse(one.reconnecting)
        assertEquals(GroupCallPerson.Status.RECONNECTING, one.group!!.people.first().status)
        assertTrue(shown(GroupCallPhase.IN, Person("bjorn", PersonStatus.LOST), connectedAt = 5).reconnecting)
        assertFalse("Alone is not lost", shown(GroupCallPhase.IN, connectedAt = 5).reconnecting)
    }

    @Test
    fun `nobody answering is said to the one who called`() {
        assertEquals(CallStatus.UNAVAILABLE, groupEndStatus(GroupCallEnding.NO_ANSWER, CallDirection.OUTGOING))
        assertEquals(CallStatus.ENDED, groupEndStatus(GroupCallEnding.NO_ANSWER, CallDirection.INCOMING))
    }

    @Test
    fun `joining a full call, or not after all, leaves no line in the chat`() {
        assertFalse(recordsGroupCall(GroupCallEnding.FULL, CallDirection.OUTGOING, wasIn = false))
        assertFalse(recordsGroupCall(GroupCallEnding.LEFT, CallDirection.OUTGOING, wasIn = false))
        assertFalse(recordsGroupCall(GroupCallEnding.OVER, CallDirection.OUTGOING, wasIn = false))
        assertTrue(recordsGroupCall(GroupCallEnding.OVER, CallDirection.OUTGOING, wasIn = true))
        assertTrue(recordsGroupCall(GroupCallEnding.LEFT, CallDirection.OUTGOING, wasIn = true))
        assertFalse(recordsGroupCall(GroupCallEnding.OVER, CallDirection.INCOMING, wasIn = false, wasAnswered = false))
        assertTrue(recordsGroupCall(GroupCallEnding.FULL, CallDirection.INCOMING, wasIn = false))
        assertTrue(recordsGroupCall(GroupCallEnding.FAILED, CallDirection.OUTGOING, wasIn = false))
    }
}
