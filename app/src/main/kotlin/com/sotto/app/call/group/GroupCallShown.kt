package com.sotto.app.call.group

import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.domain.model.GroupCallPerson

/** [before] as the group call stands now. */
internal fun groupCallState(before: CallState, view: GroupCallView, nameOf: (String) -> String): CallState {
    val inCall = view.people.filter { it.status != PersonStatus.RINGING }
    return before.copy(
        status = when {
            view.phase == GroupCallPhase.RINGING -> CallStatus.RINGING
            view.phase == GroupCallPhase.JOINING -> CallStatus.CONNECTING
            view.connectedAt != null -> CallStatus.CONNECTED
            inCall.isEmpty() && view.people.isNotEmpty() -> CallStatus.RINGING
            else -> CallStatus.CONNECTING
        },
        connectedAt = view.connectedAt,
        answered = before.answered || view.phase == GroupCallPhase.JOINING || (view.phase == GroupCallPhase.IN && inCall.isNotEmpty()),
        // One person's bad line shows on their tile; the call says it only when everyone is lost.
        reconnecting = inCall.isNotEmpty() && inCall.all { it.status == PersonStatus.LOST },
        group = before.group?.copy(
            people = view.people.map { p ->
                GroupCallPerson(
                    p.userId, nameOf(p.userId),
                    when (p.status) {
                        PersonStatus.RINGING -> GroupCallPerson.Status.RINGING
                        PersonStatus.CONNECTING -> GroupCallPerson.Status.CONNECTING
                        PersonStatus.CONNECTED -> GroupCallPerson.Status.CONNECTED
                        PersonStatus.LOST -> GroupCallPerson.Status.RECONNECTING
                    },
                    p.muted,
                )
            },
        ),
    )
}

internal fun groupEndStatus(ending: GroupCallEnding, direction: CallDirection): CallStatus = when (ending) {
    GroupCallEnding.DECLINED -> CallStatus.REJECTED
    GroupCallEnding.NO_ANSWER -> if (direction == CallDirection.OUTGOING) CallStatus.UNAVAILABLE else CallStatus.ENDED
    GroupCallEnding.FAILED -> CallStatus.FAILED
    GroupCallEnding.LEFT, GroupCallEnding.FULL, GroupCallEnding.OVER, GroupCallEnding.GAVE_WAY -> CallStatus.ENDED
}

/**
 * Whether the chat gets a line about it. Not if another call took its place, nor if the user tapped Join
 * and it was full or just over, or they changed their mind before they were in: nothing failed. A ring that ended is told of by GroupCalls
 * (missedUnlessItGoesOn), once it's clear that no other call takes its place.
 */
internal fun recordsGroupCall(ending: GroupCallEnding, direction: CallDirection, wasIn: Boolean, wasAnswered: Boolean = true): Boolean = when (ending) {
    GroupCallEnding.GAVE_WAY -> false
    GroupCallEnding.OVER -> wasIn || (direction == CallDirection.INCOMING && wasAnswered)
    GroupCallEnding.FULL, GroupCallEnding.LEFT -> wasIn || direction == CallDirection.INCOMING
    else -> true
}
