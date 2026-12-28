package com.sotto.app.call.group

import com.sotto.app.call.group.GroupCallPayload.Companion.ANSWER
import com.sotto.app.call.group.GroupCallPayload.Companion.ASK
import com.sotto.app.call.group.GroupCallPayload.Companion.CANDIDATE
import com.sotto.app.call.group.GroupCallPayload.Companion.FULL
import com.sotto.app.call.group.GroupCallPayload.Companion.JOIN
import com.sotto.app.call.group.GroupCallPayload.Companion.LEAVE
import com.sotto.app.call.group.GroupCallPayload.Companion.MUTED
import com.sotto.app.call.group.GroupCallPayload.Companion.OFFER
import com.sotto.app.call.group.GroupCallPayload.Companion.REQUEST
import com.sotto.app.call.group.GroupCallPayload.Companion.RESTART
import com.sotto.app.call.group.GroupCallPayload.Companion.RING
import com.sotto.app.call.group.GroupCallPayload.Companion.SEAT
import com.sotto.app.call.group.GroupCallPayload.Companion.STATE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What a group call needs of the world outside it. All on the main thread. */
internal interface GroupCallWorld {
    /** The members who may take part: active, with keys this phone trusts, not blocked. Without the user. */
    fun members(): Set<String>

    /** Sends in the background; trying again and giving up is the sender's work. */
    fun send(to: String, payload: GroupCallPayload)

    /** A connection to [userId], not yet started. It reports to [GroupCallSession.onLink]. */
    fun link(userId: String): GroupLink

    fun now(): Long
}

/** The connection to one other person in the call. */
internal interface GroupLink {
    /** This phone calls: makes the offer and sends it. */
    fun call()

    /** An [OFFER], [ANSWER], [CANDIDATE] or [RESTART] from the other phone. */
    fun onSignal(payload: GroupCallPayload)

    fun close()
}

/** How it stands with one other person. */
internal enum class PersonStatus { RINGING, CONNECTING, CONNECTED, LOST }

internal data class Person(val userId: String, val status: PersonStatus, val muted: Boolean = false)

internal enum class GroupCallPhase {
    /** Someone rings this phone. */
    RINGING,
    /** Answered: asking for a seat. */
    JOINING,
    IN,
    /** Over for this phone; [GroupCallView.ending] says why. */
    OVER,
}

internal enum class GroupCallEnding {
    LEFT, DECLINED, NO_ANSWER, FULL, OVER, FAILED,
    /** Two members started a call at the same moment: this one gives way to the other. */
    GAVE_WAY,
}

internal data class GroupCallView(
    val phase: GroupCallPhase,
    val people: List<Person>,
    /** When this phone first heard someone; null before. */
    val connectedAt: Long? = null,
    val ending: GroupCallEnding? = null,
)

/**
 * One group call, as this phone takes part in it (docs/group-calls.md): ringing, getting a seat, a
 * connection to each other person, and people coming and going. Knows no Android, network or audio
 * ([GroupCallWorld]). Used on one thread.
 */
internal class GroupCallSession private constructor(
    private val me: String,
    val groupId: String,
    private val world: GroupCallWorld,
    private val scope: CoroutineScope,
    private var room: GroupCallRoom,
    phase: GroupCallPhase,
) {
    val callId: String get() = room.callId

    private val links = HashMap<String, GroupLink>()
    private val status = HashMap<String, PersonStatus>()
    private val muted = HashSet<String>()
    /** Rung by this phone and not in the call: shown as ringing. */
    private val ringing = LinkedHashSet<String>()
    /** Signals of connections from people this phone hasn't heard of yet: the news of their seat may come after. */
    private val early = HashMap<String, MutableList<GroupCallPayload>>()
    private val lossTimers = HashMap<String, Job>()
    private var telling: Job? = null
    private var aloneTimer: Job? = null
    private var ringTimer: Job? = null
    private var seatReply: CompletableDeferred<GroupCallPayload>? = null
    private var asked: String? = null
    /** Everyone asked for a seat: a slow answer still counts. */
    private val everAsked = HashSet<String>()
    /** Connections that were offered, by either side: another offer means the other phone starts anew. */
    private val begun = HashSet<String>()
    private var iAmMuted = false
    /** The members as they were when [onMembersChanged] last looked. */
    private var before = world.members()
    /** This phone gave up on someone: it may be the one cut off, and the others still talk. */
    private var lostSomeone = false
    /** Who was in the call when this phone gave up on the last one it heard: they may still talk. */
    var cutOffFrom: GroupCallRoom? = null
        private set
    /** How often this phone asked for its seat again, after whoever gives them out had given it up. */
    private var comebacks = 0
    /** Who has just left, and when: news sent before its sender heard so may still name them. */
    private val justLeft = HashMap<String, Long>()
    /** That news, by whom it named: who sent it, and the room. It was true after all if they call. */
    private val doubted = HashMap<String, Pair<String, GroupCallRoom>>()
    /** News of someone for whom there was no place here. */
    private var crowded: Crowded? = null
    /** The seats of those this phone gave up on. */
    private val lostSeats = HashMap<String, Int>()

    private val _view = MutableStateFlow(GroupCallView(phase, emptyList()))
    val view: StateFlow<GroupCallView> = _view.asStateFlow()
    private val phase get() = _view.value.phase

    /** Who is in the call now, for the members who aren't. */
    val seated: GroupCallRoom get() = room

    /** In the call by the last news, but not for this phone: blocked, or with keys it doesn't know. */
    var strangers: List<Seated> = emptyList()
        private set

    private fun noteStrangers(told: GroupCallRoom, known: Set<String>) {
        strangers = told.seated.filter { it.userId != me && it.userId !in known }
    }

    /** Not only rung: the user started, answered or joined it. */
    var wasAnswered = phase == GroupCallPhase.IN
        private set

    /** This phone has had a seat: started the call, or got into it. */
    var wasIn = phase == GroupCallPhase.IN
        private set

    // ── What the user does ─────────────────────────────────────────────────

    private fun ringEveryone() {
        world.members().forEach(::ring)
        ringTimer = scope.launch {
            delay(RING_MS)
            ringing.clear()
            if (room.seated.size == 1 && _view.value.connectedAt == null) return@launch end(GroupCallEnding.NO_ANSWER)
            watchAlone()
            show()
        }
        show()
    }

    private fun ring(member: String) {
        ringing += member
        send(member, RING) { copy(seated = room.toWire()) }
    }

    /** Answers a ringing call, or comes into one that goes on. */
    fun join() {
        if (phase != GroupCallPhase.RINGING) return
        wasAnswered = true
        ringTimer?.cancel()
        _view.value = _view.value.copy(phase = GroupCallPhase.JOINING)
        show()
        scope.launch {
            withTimeoutOrNull(JOIN_MS) { askForSeat() }
            if (phase == GroupCallPhase.JOINING) end(GroupCallEnding.FAILED)
        }
    }

    private suspend fun askForSeat() {
        val silent = HashSet<String>()
        var rounds = 1
        /** Whoever gives out seats doesn't answer this phone, and the others still send it there. */
        var passedOver = false
        while (true) {
            // Whoever gives out seats first; someone who doesn't answer is passed over.
            val members = world.members()
            val order = room.toAsk(me).filter { it in members }
            if (order.isEmpty()) return end(GroupCallEnding.OVER)
            val next = order.firstOrNull { it !in silent }
            if (next == null) {
                // Nobody answered: on a slow line their answers may still be on the way.
                if (++rounds > ASK_ROUNDS) return end(GroupCallEnding.FAILED)
                silent.clear()
                continue
            }
            val reply = CompletableDeferred<GroupCallPayload>().also { seatReply = it }
            asked = next
            everAsked += next
            val passOver = passedOver || room.seatGiver !in members
            send(next, JOIN) { copy(passOver = passOver) }
            val answer = withTimeoutOrNull(SEAT_WAIT_MS) { reply.await() }
            if (phase != GroupCallPhase.JOINING) return
            val told = answer?.room(callId)
            when {
                answer?.kind == FULL -> return end(GroupCallEnding.FULL)
                // Not the one who gives out seats, but it knows who does. If that one was silent,
                // this phone knew before the call did: it is asked again once the call has noticed.
                answer?.kind == STATE && told != null -> {
                    room = told
                    if (told.seatGiver in silent) {
                        delay(ASK_AGAIN_MS)
                        if (phase != GroupCallPhase.JOINING) return
                        passedOver = true
                    }
                }
                answer?.kind == STATE -> return end(GroupCallEnding.OVER)
                // They left meanwhile: on to the next.
                answer?.kind == LEAVE -> Unit
                else -> silent += next
            }
        }
    }

    private fun seated(told: GroupCallRoom) {
        room = told
        wasIn = true
        _view.value = _view.value.copy(phase = GroupCallPhase.IN)
        // Not someone this phone wouldn't hear out: blocked, or with keys it doesn't know.
        val members = world.members()
        noteStrangers(told, members)
        for (other in told.toCall(me).filter { it in members }) {
            begun += other
            connect(other).call()
        }
        // Those who came in while the answer was on its way call this phone.
        told.seated.filter { it.userId in members }.forEach { expect(it.userId) }
        if (iAmMuted) tellMuted()
        replayEarly()
        watchAlone()
        show()
    }

    fun setMuted(on: Boolean) {
        iAmMuted = on
        if (phase == GroupCallPhase.IN) tellMuted()
    }

    /** Declines a ringing call, or leaves it. */
    fun leave() {
        when (phase) {
            GroupCallPhase.RINGING -> {
                room.seated.forEach { send(it.userId, LEAVE) }
                end(GroupCallEnding.DECLINED)
            }
            GroupCallPhase.JOINING, GroupCallPhase.IN -> end(GroupCallEnding.LEFT)
            GroupCallPhase.OVER -> Unit
        }
    }

    /** Ends without a trace: the group's other call takes its place. */
    fun giveWay() = end(GroupCallEnding.GAVE_WAY)

    /** Two or more others talk in it: a call that someone else starts by mistake doesn't take its place. */
    val othersTalk: Boolean get() = room.without(me).seated.size >= 2

    /** Nobody has come in yet, and this phone hasn't answered: this call may still [giveWay]. */
    val isUnsettled: Boolean
        get() = phase == GroupCallPhase.RINGING || phase == GroupCallPhase.JOINING || (
            phase == GroupCallPhase.IN && room.seated.size == 1 && _view.value.connectedAt == null)

    // ── What the others do ─────────────────────────────────────────────────

    /** A signal of this call from [from], a member of the group, whose signature was checked. */
    fun onSignal(from: String, p: GroupCallPayload) {
        if (phase == GroupCallPhase.OVER || p.groupId != groupId || from !in world.members()) return
        when (p.kind) {
            JOIN -> if (phase == GroupCallPhase.IN) onJoin(from, p.passOver)
            SEAT -> if (phase == GroupCallPhase.IN) onSeatAgain(from, p) else onSeatReply(from, p)
            FULL -> if (phase == GroupCallPhase.JOINING) onSeatReply(from, p)
            STATE -> onState(from, p)
            LEAVE -> onLeave(from)
            MUTED -> {
                if (p.muted == true) muted += from else muted -= from
                show()
            }
            OFFER, ANSWER, CANDIDATE, RESTART, REQUEST -> onConnectionSignal(from, p)
        }
    }

    private fun onSeatReply(from: String, p: GroupCallPayload) {
        if (phase != GroupCallPhase.JOINING || from !in everAsked) return
        // Taken at once, not once [askForSeat] runs again: news of the next person can come
        // right behind it, and must find this phone in the call.
        p.room(callId)?.takeIf { p.kind == SEAT && it.has(me) }?.let(::seated)
        seatReply?.complete(p)
    }

    private fun onJoin(from: String, passOver: Boolean) {
        // Someone longer in the call gives out seats, unless this phone has lost them all.
        val before = room.seated.filter { it.seat < mySeat() }
        if (!passOver && before.any { status[it.userId] != PersonStatus.LOST && it.userId != from }) {
            send(from, STATE) { copy(seated = room.toWire()) }
            return
        }
        // Back after their app stopped: their old connection is no use, and they get a new seat.
        if (room.has(from) && (from in begun || status[from] != PersonStatus.CONNECTING)) drop(from)
        when (val answer = room.ask(from, world.members() + me)) {
            is GroupCallRoom.Answer.In -> {
                room = answer.room
                justLeft -= from
                ringing -= from
                send(from, SEAT) { copy(seated = room.toWire()) }
                expect(from)
                if (answer.isNew) tellMembers()
                stopRingingIfFull()
                replayEarly()
                watchAlone()
                show()
            }
            GroupCallRoom.Answer.Full -> send(from, FULL) { copy(seated = room.toWire()) }
            GroupCallRoom.Answer.NotAMember -> Unit
        }
    }

    private fun onState(from: String, p: GroupCallPayload) {
        val told = p.room(callId)
        if (phase == GroupCallPhase.JOINING) {
            if (from != asked) return
            // From the one who gives out seats it's only news (someone else got one): this phone's
            // answer is still to come. From another, it says whom to ask.
            if (told?.seatGiver == from) room = told else seatReply?.complete(p)
            return
        }
        if (phase == GroupCallPhase.RINGING) {
            // Only someone in the call says how it stands.
            if (!room.has(from)) return
            if (told == null) end(GroupCallEnding.OVER) else {
                room = told
                if (told.isFull) end(GroupCallEnding.FULL)
            }
            return
        }
        // Who has come in, from anyone in the call: phones may not agree yet on who gives out seats,
        // if one was just lost. Not who left: they say so themselves, or their connection does.
        if (phase != GroupCallPhase.IN || told == null) return
        if (!told.has(me)) return comeBack(from, told)
        if (!room.has(from)) return
        admit(from, told)
    }

    /**
     * Whoever gives out seats has given this phone up, as the two lost each other, but it still hears
     * someone else: it asks for a seat again, so the two try once more.
     */
    private fun comeBack(from: String, told: GroupCallRoom) {
        if (told.seatGiver != from || status[from] != null || PersonStatus.CONNECTED !in status.values) return
        // Only the later of the two asks: with each other gone, both may think they give out seats.
        if (comebacks >= MAX_COMEBACKS || (lostSeats[from] ?: return) >= mySeat()) return
        comebacks++
        everAsked += from
        send(from, JOIN)
    }

    private fun onSeatAgain(from: String, p: GroupCallPayload) {
        val told = p.room(callId)?.takeIf { it.has(me) } ?: return
        if (from !in everAsked || comebacks == 0 || status[from] != null) return
        admit(from, told)
    }

    /** [told] by [from], in the call: who has come in, and seat numbers from the one who gives them. */
    private fun admit(from: String, told: GroupCallRoom) {
        val known = world.members()
        noteStrangers(told, known)
        if (told.seatGiver == from) {
            takeSeatNumbers(told)
            // Someone this phone doesn't hear out, blocked say, can't tell it that they left.
            room = room.copy(seated = room.seated.filter { it.userId == me || it.userId in known || told.has(it.userId) })
        }
        // Seated while this phone didn't know their keys, and gone since: it couldn't read them say so.
        unheard().filterNot(told::has).forEach { room = room.without(it) }
        for (person in told.seated.filter { it.userId in known && !room.has(it.userId) }) {
            if (justLeft[person.userId]?.let { world.now() - it in 0..JUST_LEFT_MS } == true) {
                doubted[person.userId] = from to told
                continue
            }
            if (room.isFull) {
                // The place of someone who has left, whose own word is still on its way.
                val gone = room.seated.filter { it.userId != me && !told.has(it.userId) }
                if (gone.isEmpty() || told.seatGiver != from) break
                // Still heard here: whoever gives out seats may be the only one who lost them. They stay,
                // and the newcomer comes in once they have gone.
                val quiet = gone.firstOrNull { status[it.userId] != PersonStatus.CONNECTED }
                if (quiet == null) {
                    crowded = Crowded(from, told, world.now())
                    break
                }
                drop(quiet.userId)
            }
            room = (room.ask(person.userId, known) as? GroupCallRoom.Answer.In)?.room ?: continue
            ringing -= person.userId
        }
        // Someone back in the room was given the next free number, not their own.
        if (told.seatGiver == from) takeSeatNumbers(told)
        stopRingingIfFull()
        meet(told)
        replayEarly()
        watchAlone()
        show()
    }

    /** The phones that still ring stop by themselves: they were told that the call is full. */
    private fun stopRingingIfFull() {
        if (!room.isFull) return
        ringing.clear()
        ringTimer?.cancel()
    }

    private class Crowded(val from: String, val told: GroupCallRoom, val at: Long)

    /** Someone has gone: whoever had no place here comes in, if they still wait for a connection. */
    private fun placeFree() {
        val waiting = crowded ?: return
        crowded = null
        if (world.now() - waiting.at in 0..CONNECT_MS) admit(waiting.from, waiting.told)
    }

    /** In the call and known, but with no connection begun. */
    private fun unheard(): List<String> {
        val known = world.members()
        return room.seated.map { it.userId }.filter { it != me && it in known && status[it] == null }
    }

    /**
     * Connects to them. Whoever came later calls: this phone, if they were here before it ([told]'s
     * seats) and it has only now got their keys, or had lost them.
     */
    private fun meet(told: GroupCallRoom) {
        val callFirst = told.toCall(me)
        for (person in unheard()) {
            if (person in callFirst) {
                begun += person
                connect(person).call()
            } else {
                expect(person)
            }
        }
    }

    /** Not coming back: no longer someone who may still talk where this phone doesn't hear it. */
    private fun forgetCutOff(userId: String) {
        cutOffFrom = cutOffFrom?.without(userId)?.takeIf { it.without(me).seated.isNotEmpty() }
    }

    private fun onLeave(from: String) {
        ringing -= from
        forgetCutOff(from)
        if (phase == GroupCallPhase.RINGING) {
            room = room.without(from)
            if (room.seated.isEmpty()) end(GroupCallEnding.OVER)
            return
        }
        if (phase == GroupCallPhase.JOINING) {
            room = room.without(from)
            early -= from
            if (room.without(me).seated.isEmpty()) end(GroupCallEnding.OVER) else if (from == asked) seatReply?.complete(GroupCallPayload(kind = LEAVE, groupId = groupId, sentAt = world.now()))
            return
        }
        // They told the whole group themselves.
        drop(from)
        justLeft[from] = world.now()
        doubted -= from
        placeFree()
        if (ringing.isEmpty() && room.seated.size == 1 && _view.value.connectedAt == null && phase == GroupCallPhase.IN) {
            return end(GroupCallEnding.NO_ANSWER)
        }
        watchAlone()
        show()
    }

    private fun onConnectionSignal(from: String, p: GroupCallPayload) {
        if (phase != GroupCallPhase.IN && phase != GroupCallPhase.JOINING) return
        if (phase == GroupCallPhase.JOINING || !room.has(from)) {
            val waiting = early.getOrPut(from) { mutableListOf() }
            if (waiting.size < MAX_EARLY) waiting += p
            if (p.kind == OFFER && phase == GroupCallPhase.IN) {
                // Back in the call: they say so after they left, as each one's signals come in order.
                justLeft -= from
                doubted.remove(from)?.let { (teller, told) -> admit(teller, told) }
            }
            return
        }
        pass(from, p)
    }

    private fun pass(from: String, p: GroupCallPayload) {
        // Their app was restarted and they came in again: the old connection is no use.
        if (p.kind == OFFER && !begun.add(from)) {
            lossTimers.remove(from)?.cancel()
            links.remove(from)?.close()
            status -= from
            // They say so again if their microphone is off.
            muted -= from
        }
        connect(from).onSignal(p)
    }

    /** Someone who came in again has a new seat number: all phones must agree on who is longest in the call. */
    private fun takeSeatNumbers(told: GroupCallRoom) {
        val numbers = told.seated.associate { it.userId to it.seat }
        val now = room.seated.map { it.copy(seat = numbers[it.userId] ?: it.seat) }
        if (now.distinctBy { it.seat }.size == now.size) room = room.copy(seated = now)
    }

    private fun replayEarly() {
        for (from in early.keys.filter { room.has(it) }) early.remove(from)?.forEach { pass(from, it) }
    }

    /**
     * The members changed: someone removed from the group, or blocked, is no longer in its call. Someone
     * whose keys have come only now may be in it: those who are in it are asked how it stands.
     */
    fun onMembersChanged() {
        if (phase == GroupCallPhase.OVER) return
        val members = world.members()
        ringing.retainAll(members)
        val new = members - before
        val removed = before - members
        before = members
        if (phase == GroupCallPhase.IN && new.isNotEmpty()) {
            room.seated.filter { it.userId != me }.forEach { send(it.userId, ASK) }
            scope.launch {
                delay(ASK_WAIT_MS)
                // Nobody answered: as far as this phone knows, they are in it.
                if (phase == GroupCallPhase.IN) meet(room)
            }
            // This phone still rings the group: them too.
            if (ringTimer?.isActive == true && !room.isFull) new.filterNot(room::has).forEach { ring(it) }
        }
        // Not those whose keys this phone never knew: they're in the call all the same.
        val gone = room.seated.map { it.userId }.filter { it in removed }
        gone.forEach(::drop)
        removed.forEach(::forgetCutOff)
        if (gone.isNotEmpty() && phase == GroupCallPhase.IN) placeFree()
        early.keys.retainAll(members)
        if (phase == GroupCallPhase.RINGING && room.seated.isEmpty()) return end(GroupCallEnding.OVER)
        if (gone.isNotEmpty() && phase == GroupCallPhase.IN && room.seatGiver == me) tellMembers()
        watchAlone()
        show()
    }

    /** The connection to [userId] came up, or was lost (and tries to come back by itself). */
    fun onLink(userId: String, up: Boolean) {
        if (phase != GroupCallPhase.IN || !room.has(userId)) return
        if (up) {
            lossTimers.remove(userId)?.cancel()
            status[userId] = PersonStatus.CONNECTED
            cutOffFrom = null
            if (_view.value.connectedAt == null) _view.value = _view.value.copy(connectedAt = world.now())
            if (iAmMuted) send(userId, MUTED) { copy(muted = true) }
        } else {
            if (status[userId] == PersonStatus.CONNECTED) status[userId] = PersonStatus.LOST
            dropLater(userId, LOSS_MS)
        }
        show()
    }

    // ── Inside ─────────────────────────────────────────────────────────────

    private fun mySeat(): Int = room.seated.firstOrNull { it.userId == me }?.seat ?: Int.MAX_VALUE

    /** They have a seat, and call this phone: if no connection comes of it, they're dropped. */
    private fun expect(userId: String) {
        if (status[userId] != null) return
        status[userId] = PersonStatus.CONNECTING
        dropLater(userId, CONNECT_MS)
    }

    private fun connect(userId: String): GroupLink = links.getOrPut(userId) {
        expect(userId)
        world.link(userId)
    }

    private fun dropLater(userId: String, after: Long) {
        if (lossTimers[userId]?.isActive == true) return
        lossTimers[userId] = scope.launch {
            delay(after)
            lossTimers.remove(userId)
            lostSomeone = true
            val before = room
            before.seated.firstOrNull { it.userId == userId }?.let { lostSeats[userId] = it.seat }
            drop(userId)
            if (PersonStatus.CONNECTED !in status.values && cutOffFrom == null) cutOffFrom = before
            // With nobody left on the line, this phone may be the one cut off: its word would hide a call that goes on.
            if (room.seatGiver == me && PersonStatus.CONNECTED in status.values) tellMembers()
            placeFree()
            watchAlone()
            show()
        }
    }

    private fun drop(userId: String) {
        lossTimers.remove(userId)?.cancel()
        links.remove(userId)?.close()
        begun -= userId
        status -= userId
        muted -= userId
        early -= userId
        room = room.without(userId)
    }

    /** Nobody else left, and nobody ringing: the call ends, after a moment for someone to come back. */
    private fun watchAlone() {
        if (phase != GroupCallPhase.IN) return
        if (telling == null) telling = scope.launch { keepTelling() }
        // Without those this phone has no connection to: blocked, or with keys it doesn't know.
        val known = world.members()
        if (room.seated.any { it.userId in known } || ringing.isNotEmpty()) {
            aloneTimer?.cancel()
            aloneTimer = null
        } else if (aloneTimer == null) {
            aloneTimer = scope.launch {
                delay(ALONE_MS)
                end(GroupCallEnding.OVER)
            }
        }
    }

    private fun tellMuted() = room.seated.filter { it.userId != me }.forEach { send(it.userId, MUTED) { copy(muted = iAmMuted) } }

    /** Everyone in the group: those in the call connect to who came, the others see it on their bar. */
    private fun tellMembers() = world.members().forEach { send(it, STATE) { copy(seated = room.toWire()) } }

    /**
     * Again from time to time: a phone that was off, or whose app was restarted, has no other way to
     * hear that there is a call. The relay keeps the news for two minutes.
     */
    private suspend fun keepTelling() {
        while (true) {
            delay(TELL_AGAIN_MS)
            if (phase == GroupCallPhase.IN && room.seatGiver == me && PersonStatus.CONNECTED in status.values) tellMembers()
        }
    }

    private fun send(to: String, kind: String, more: GroupCallPayload.() -> GroupCallPayload = { this }) {
        // Nothing to someone the user blocked, also when another phone says they're in the call.
        if (to in world.members()) world.send(to, GroupCallPayload(kind = kind, groupId = groupId, sentAt = world.now()).more())
    }

    private fun end(why: GroupCallEnding) {
        if (phase == GroupCallPhase.OVER) return
        val others = room.without(me).seated.map { it.userId }
        if (phase == GroupCallPhase.IN) {
            if (others.isEmpty() && !lostSomeone && strangers.isEmpty()) {
                // The last one out: the bar goes, and phones that still ring stop.
                world.members().forEach { send(it, STATE) { copy(seated = emptyList()) } }
            } else {
                // Everyone, for their bars: if all leave at the same moment, nobody is left to tell them.
                world.members().forEach { send(it, LEAVE) }
            }
        } else if (phase == GroupCallPhase.JOINING) {
            // A seat may be on its way, and everyone told of it. Full: nobody has given one.
            if (why != GroupCallEnding.FULL) world.members().forEach { send(it, LEAVE) }
        }
        _view.value = _view.value.copy(phase = GroupCallPhase.OVER, ending = why, people = emptyList())
        links.values.forEach { it.close() }
        links.clear()
        (lossTimers.values + listOfNotNull(aloneTimer, ringTimer)).forEach { it.cancel() }
        lossTimers.clear()
        early.clear()
        telling?.cancel()
    }

    private fun show() {
        if (phase == GroupCallPhase.OVER) return
        val known = world.members()
        val inCall = room.seated.filter { it.userId in known }.map {
            Person(it.userId, status[it.userId] ?: PersonStatus.CONNECTING, it.userId in muted)
        }
        val rung = ringing.filterNot { room.has(it) }.map { Person(it, PersonStatus.RINGING) }
        _view.value = _view.value.copy(people = inCall + rung)
    }

    companion object {
        /** How long the members' phones ring, as in a call between two. */
        const val RING_MS = 60_000L
        const val SEAT_WAIT_MS = 6_000L
        const val CONNECT_MS = 30_000L
        /** A lost connection gets this long to come back. */
        const val LOSS_MS = 30_000L
        /** Alone in the call for this long: it ends. */
        const val ALONE_MS = 15_000L
        /** How long this phone tries to get a seat. */
        const val JOIN_MS = 40_000L
        /** Within the time the relay keeps a signal for a phone that is off. */
        const val TELL_AGAIN_MS = 90_000L
        private const val JUST_LEFT_MS = 10_000L
        private const val MAX_COMEBACKS = 3
        private const val ASK_WAIT_MS = 3_000L
        private const val ASK_AGAIN_MS = 2_000L
        /** How often each person is asked for a seat before the call counts as gone. */
        private const val ASK_ROUNDS = 3
        private const val MAX_EARLY = 60

        /** The user starts a call in the group: every member's phone rings. */
        fun start(me: String, groupId: String, callId: String, world: GroupCallWorld, scope: CoroutineScope): GroupCallSession =
            GroupCallSession(me, groupId, world, scope, GroupCallRoom.started(callId, me), GroupCallPhase.IN).also { it.ringEveryone() }

        /** A call that goes on, which rings this phone or which the user may [join]. */
        fun invited(me: String, groupId: String, room: GroupCallRoom, world: GroupCallWorld, scope: CoroutineScope): GroupCallSession =
            GroupCallSession(me, groupId, world, scope, room, GroupCallPhase.RINGING).also { s ->
                s.ringTimer = scope.launch {
                    delay(RING_MS)
                    s.end(GroupCallEnding.NO_ANSWER)
                }
                s.show()
            }
    }
}
