package com.sotto.app.call.group

import com.sotto.app.call.CallAudio
import com.sotto.app.call.CallKeyDerivation
import com.sotto.app.call.EndedCallAnswers
import com.sotto.app.call.FreshCallKeys
import com.sotto.app.call.OWED_END_SIGNAL_TTL_MS
import com.sotto.app.call.OwedEndSignals
import com.sotto.app.call.callOfferSkew
import com.sotto.app.call.isTrustedPeer
import com.sotto.app.call.turnCredentialExpiresSoon
import com.sotto.app.crypto.ClassicalKeyAgreement
import com.sotto.app.crypto.ContactKeyVerifier
import com.sotto.app.crypto.KeyCheck
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.crypto.lengthPrefixed
import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.GroupDao
import com.sotto.app.data.remote.ApiHttpException
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.CallSignalDto
import com.sotto.app.data.remote.dto.CallSignalRequest
import com.sotto.app.data.remote.dto.IceServerDto
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.data.repository.MemberKeys
import com.sotto.app.domain.model.GroupKeyState
import com.sotto.app.domain.model.GroupStatus
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.GroupRepository
import com.sotto.app.domain.repository.SettingsRepository
import com.sotto.app.util.Diag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Base64
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** What a group call needs of [com.sotto.app.call.CallManager], which owns the call state, the sound and the tones. */
internal interface GroupCallHost {
    /** The relay's socket is open: what others send can come. */
    val connected: kotlinx.coroutines.flow.StateFlow<Boolean>
    /** Whether the user is in a call, or one rings; [except] doesn't count. */
    fun busy(except: String? = null): Boolean
    /** The user still waits for [callId] to start (they haven't cancelled it). */
    fun waitsFor(callId: String): Boolean
    /** The user has the microphone off in [callId], maybe since before it began. */
    fun muted(callId: String): Boolean
    /** The user has just tapped Call or Join in [groupId]: [GroupCalls.startOrJoin] comes, or is at work. */
    fun starts(groupId: String): Boolean
    /** The call is there: ringing, or being started or joined. */
    fun began(call: RunningGroupCall)
    fun changed(call: RunningGroupCall, view: GroupCallView)
    /** Opens the microphone and speaker for the call. */
    suspend fun openAudio(callId: String, groupId: String): CallAudio
    fun wentDirect(address: String?)
    /** A ring that came while the user is in another call, or after the call was over. */
    fun missed(groupId: String, title: String, callId: String, ringer: String)
}

/** The group call this phone takes part in, or that rings it. */
internal class RunningGroupCall(
    val session: GroupCallSession,
    val groupId: String,
    val title: String,
    val direction: CallDirection,
    /** Who rang; the user for a call they started or joined. */
    val ringer: String,
    val fromTrusted: Boolean,
    /** The user's microphone is off from the start: it was in the call this one takes the place of. */
    val muted: Boolean,
    val names: () -> Map<String, String>,
    val setMic: (Boolean) -> Unit,
)

/** A call that goes on in a group, for the bar in its chat. */
data class OngoingGroupCall(val callId: String, val people: List<String>, val isFull: Boolean)

/**
 * Group calls (docs/group-calls.md): checks and routes their signals, sends them, runs the one the
 * user is in ([GroupCallSession]) and remembers which groups have a call going on. Used on the main
 * thread; keys and signatures are worked on elsewhere.
 */
@Singleton
class GroupCalls @Inject constructor(
    private val api: ApiService,
    private val keyManager: KeyManager,
    private val cryptoEngine: CryptoEngine,
    private val pqc: PqcProvider,
    agreement: ClassicalKeyAgreement,
    private val keyVerifier: ContactKeyVerifier,
    private val groupDao: GroupDao,
    private val contactDao: ContactDao,
    private val conversationDao: ConversationDao,
    private val blockedUserDao: BlockedUserDao,
    private val settings: SettingsRepository,
    private val owed: OwedEndSignals,
    memberKeys: MemberKeys,
    private val groups: dagger.Lazy<GroupRepository>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val box = GroupSignalBox(CallKeyDerivation(keyManager, agreement, pqc))
    private val freshKeys = FreshCallKeys(agreement, pqc)
    private val pending = PendingMembers(groupDao, memberKeys) { groupId, userId -> groups.get().showKeysMismatch(groupId, userId) }
    private lateinit var host: GroupCallHost
    private var running: Running? = null
    /** Rooms other phones told of, by group: what the bar shows. */
    private val rooms = MutableStateFlow<Map<String, Told>>(emptyMap())
    private val seen = LinkedHashMap<String, Long>()
    /** Calls said to be over: the ring of one may come after that, from another phone. */
    private val over = HashMap<String, Long>()
    /** Calls this phone is out of, that may go on without it. */
    private val left = HashMap<String, Long>()
    private val toldAgain = EndedCallAnswers()
    /** Rings called off by who rang ("sender|callId"), and when. */
    private val calledOff = LinkedHashMap<String, Long>()
    /** Calls whose last known people have left. */
    private val emptied = HashMap<String, Long>()
    private val beginning = Mutex()

    private class Told(val room: GroupCallRoom, val at: Long)

    internal fun attach(host: GroupCallHost) {
        this.host = host
    }

    /** The call going on in [groupId], if any. */
    fun ongoing(groupId: String): Flow<OngoingGroupCall?> = rooms.map { all ->
        all[groupId]?.room?.let { r -> OngoingGroupCall(r.callId, r.seated.sortedBy { it.seat }.map { it.userId }, r.isFull) }
    }.distinctUntilChanged()

    // ── What the user does ─────────────────────────────────────────────────

    /** The id of the call that goes on in [groupId]; null: a new one is started. */
    fun ongoingId(groupId: String): String? = rooms.value[groupId]?.room?.callId

    fun newId(): String = "${UUID.randomUUID()}.${System.currentTimeMillis()}"

    enum class Start {
        BEGUN,
        /** This user can't call here. */
        REFUSED,
        /** The call the user wanted to come into has ended meanwhile. */
        OVER,
    }

    /** Starts [callId] ([newId]) in the group, or with [join] comes into it ([ongoingId]). */
    suspend fun startOrJoin(groupId: String, callId: String, join: Boolean): Start {
        fetchMissing(groupId)
        return beginning.withLock { startOrJoinLocked(groupId, callId, join) }
    }

    /**
     * Someone whose keys are still missing couldn't be rung, or would seem not to be in the call. Before
     * anything is decided: it can take seconds, and calls begin and end meanwhile.
     */
    private suspend fun fetchMissing(groupId: String) = pending.fetchAll(groupId, PENDING_WAIT_MS)

    private suspend fun startOrJoinLocked(groupId: String, callId: String, join: Boolean): Start {
        val me = keyManager.getUserId() ?: return Start.REFUSED
        val group = groupDao.get(groupId)?.takeIf { it.status == GroupStatus.ACTIVE.wire } ?: return Start.REFUSED
        // Tapped twice, with a hangup in between: the first tap's call goes on.
        if (running?.callId == callId) return Start.BEGUN
        val told = rooms.value[groupId]?.room?.takeIf { it.callId == callId }
        // Never rung again under its old id: the others would take it for a ring that came too late.
        if (join && told == null) return Start.OVER
        val world = Running(me, groupId, callId).also { it.loadMembers() }
        if (told == null && world.members().isEmpty()) return world.stop().let { Start.REFUSED }
        if (!host.waitsFor(callId)) return world.stop().let { Start.BEGUN }
        world.begin(
            if (told == null) GroupCallSession.start(me, groupId, callId, world, world.scope)
            else GroupCallSession.invited(me, groupId, told.without(me), world, world.scope),
            group.title, CallDirection.OUTGOING, ringer = me, fromTrusted = true,
        )
        if (told != null) world.session.join()
        return Start.BEGUN
    }

    fun accept() {
        running?.session?.join()
    }

    /** Declines, or leaves. False: [callId] hasn't begun. */
    fun leave(callId: String): Boolean {
        val call = running?.takeIf { it.callId == callId } ?: return false
        call.session.leave()
        return true
    }

    fun setMuted(on: Boolean) {
        running?.setMuted(on)
    }

    fun onNetworkChanged() {
        running?.links?.values?.forEach { it.onNetworkChanged() }
    }

    /** Who is speaking, while somebody looks. */
    fun speaking(): Flow<Set<String>> = kotlinx.coroutines.flow.flow {
        val levels = java.util.concurrent.ConcurrentHashMap<String, Double>()
        while (true) {
            val links = running?.links?.toMap().orEmpty()
            levels.keys.retainAll(links.keys)
            links.forEach { (id, link) -> link.voiceLevel { levels[id] = it } }
            delay(SPEAKING_EVERY_MS)
            emit(levels.filterValues { it > SPEAKING_LEVEL }.keys.toSet())
        }
    }.distinctUntilChanged()

    /**
     * While the group's chat is on screen: asks whether there's a call, and forgets one nobody
     * answers for, so a phone that died in it can't leave the bar standing.
     */
    suspend fun watch(groupId: String): Unit = coroutineScope {
        launch { fillKeys(groupId) }
        launch { pending.fetchSlowly(groupId, FILL_KEYS_EVERY_MS, FILL_KEYS_AGAIN_MS) }
        while (true) {
            val me = keyManager.getUserId() ?: return@coroutineScope
            // Only then can an answer come.
            host.connected.first { it }
            val told = rooms.value[groupId]
            if (told != null && running?.groupId != groupId) {
                val asked = System.currentTimeMillis()
                val out = CompletableDeferred<Unit>()
                val world = Running(me, groupId, told.room.callId).also { it.loadMembers() }
                val people = told.room.toAsk(me).filter { it in world.members() }
                var toGo = people.size
                people.forEach { world.ask(it) { if (--toGo == 0) out.complete(Unit) } }
                if (people.isEmpty()) out.complete(Unit)
                // Silence says nothing if a question never went out, or the answer couldn't come.
                val isOut = withTimeoutOrNull(ASK_EVERY_MS) { out.await() } != null
                delay(ANSWER_WAIT_MS)
                if (isOut && host.connected.value) rooms.update { all -> if ((all[groupId]?.at ?: Long.MAX_VALUE) < asked && running?.groupId != groupId) all - groupId else all }
                world.stop()
            }
            delay(ASK_EVERY_MS)
        }
    }

    /**
     * Looks up the members' keys that aren't stored yet, one after the other, so the first call in a
     * large group doesn't ask for all of them at once: the relay limits lookups per address.
     */
    private suspend fun fillKeys(groupId: String) {
        val me = keyManager.getUserId() ?: return
        for (member in groupDao.observeMembers(groupId).first()) {
            if (member.userId == me || member.status != "active" || keyVerifier.storedKeys(member.userId) != null) continue
            try {
                keyVerifier.check(member.userId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Couldn't be stored: the screen this runs for mustn't fail over it.
                Diag.i(TAG, "A member's keys not fetched: ${e::class.simpleName}: ${e.message}")
            }
            delay(FILL_KEYS_EVERY_MS)
        }
    }

    // ── Signals ────────────────────────────────────────────────────────────

    /** One group call signal from the relay. */
    internal fun onSignal(signal: CallSignalDto) {
        val before = inbox.put(signal.senderId, Job())
        val done = inbox.getValue(signal.senderId)
        val came = System.currentTimeMillis()
        scope.launch {
            try {
                val opened = runCatching { open(signal) }.onFailure {
                    if (it is CancellationException) throw it
                    Diag.i(TAG, "Group call signal dropped: ${it::class.simpleName}: ${it.message}")
                }.getOrNull()
                // Applied in the order they came from this phone; checked side by side.
                before?.join()
                if (opened != null) take(signal, opened, came)
            } finally {
                (done as kotlinx.coroutines.CompletableJob).complete()
            }
        }
    }

    private val inbox = HashMap<String, Job>()

    private suspend fun open(signal: CallSignalDto): GroupSignalBox.Opened? {
        val me = keyManager.getUserId() ?: return null
        if (blockedUserDao.isBlocked(signal.senderId)) return null
        check(fresh(callOfferSkew(signal.callId, System.currentTimeMillis()), MAX_CALL_AGE_MS)) { "too old, or the clocks differ" }
        // Someone whose keys couldn't be fetched when they joined. The relay hears first that this phone
        // is awake: it waits only a few seconds for that, and then takes the connection for dead.
        suspend fun fetchMissingKeys() = pending.fetchSender(signal.senderId, SENDER_RETRY_MS) {
            if (signal.signalType == RING_TYPE && !signal.ended) confirmRing(signal.senderId, signal.callId)
        }
        val wasStored = contactDao.getByUserId(signal.senderId) != null
        if (!wasStored) fetchMissingKeys()
        // Every other member is stored here. For anyone else no keys are looked up: a stranger could use up this phone's lookups.
        checkNotNull(contactDao.getByUserId(signal.senderId)) { "nobody known" }
        val signed = signedBytes(signal.senderId, me, signal.signalType, signal.callId, signal.encryptedPayload, signal.kemCiphertext)
        suspend fun signedBy(keys: VerifiedKeys) = withContext(Dispatchers.Default) {
            val dec = Base64.getDecoder()
            cryptoEngine.verify(signed, dec.decode(signal.signature), keys.publicSigningKey) &&
                pqc.verify(signed, dec.decode(signal.pqcSignature), keys.pqcSigningKey)
        }
        var keys = keysOf(signal.senderId)?.takeIf { signedBy(it) }
        if (keys == null && wasStored) {
            // The keys stored are older ones, and the group's list has new ones that weren't fetched yet.
            fetchMissingKeys()
            keys = keyVerifier.storedKeys(signal.senderId)?.takeIf { signedBy(it) }
        }
        if (keys == null) {
            keys = checkNotNull(keysOf(signal.senderId, again = true)) { "no keys" }
            check(signedBy(keys)) { "signature" }
        }
        // Whatever becomes of the ring here, the relay waits to hear that this phone reads its signals.
        // Said only to someone whose keys are stored, as for a call between two.
        if (signal.signalType == RING_TYPE && !signal.ended) confirmRing(signal.senderId, signal.callId)
        val opened = withContext(Dispatchers.Default) { box.open(keys, signal.callId, signal.encryptedPayload, signal.kemCiphertext) }
        // A member with the very keys the group's admin vouched for, in a group the user is in.
        val p = opened.payload
        pending.fetchMember(p.groupId, signal.senderId, SENDER_RETRY_MS)
        val member = groupDao.getMember(p.groupId, signal.senderId)
        val group = groupDao.get(p.groupId)
        try {
            check(group?.status == GroupStatus.ACTIVE.wire && member?.status == "active") { "not in this group" }
            check(member.keyState == GroupKeyState.OK.wire && member.fingerprint == keys.fingerprintHex) { "not the keys the group knows" }
            check(fresh(System.currentTimeMillis() - p.sentAt, MAX_SKEW_MS)) { "sent too long ago, or the clocks differ" }
        } catch (e: IllegalStateException) {
            opened.link.wipe()
            throw e
        }
        return opened
    }

    /**
     * The plain hangup of whoever rang, already checked. Of all that says a call is over, the relay keeps
     * only this for a phone whose connection had died without it knowing.
     */
    suspend fun onHangup(from: String, callId: String) {
        // A stranger's say nothing about a group's call.
        if (!groupDao.sharesActiveGroup(from)) return
        val now = System.currentTimeMillis()
        // The ring may still be at work, or come after it.
        callOff(from, callId, now)
        val call = running?.takeIf { it.callId == callId && it.session.view.value.phase == GroupCallPhase.RINGING } ?: return
        call.session.onSignal(from, call.payload(GroupCallPayload.LEAVE))
        // Nobody else in it: not to be rung for again, nor joined.
        if (call.session.view.value.phase != GroupCallPhase.OVER) return
        over[callId] = now
        remember(call.groupId, callId, null, now)
    }

    /**
     * A call that rang this phone, or would have, is over. After a moment: of two calls started at once only
     * one goes on, and its ring may come right behind this one's end. Then the group's call wasn't missed.
     * Not waited for by the sender's next signals.
     */
    private fun missedUnlessItGoesOn(groupId: String, callId: String, ringer: String) {
        val came = System.currentTimeMillis()
        scope.launch {
            delay(OVER_WAIT_MS)
            // Heard of just now: an older entry may be of a call whose end this phone missed.
            val other = rooms.value[groupId]?.takeIf { it.room.callId != callId && it.at >= came - OVER_WAIT_MS }
            val goesOn = running?.groupId == groupId || other != null
            if (!goesOn) host.missed(groupId, groupDao.get(groupId)?.title ?: return@launch, callId, ringer)
        }
    }

    /** Someone takes this phone to be in a call it isn't in (any more): they missed the word of it. */
    private fun answerNotIn(from: String, groupId: String, callId: String, me: String) {
        val isOver = callId in over
        if (!isOver && callId !in left) return
        if (!toldAgain.answerDue("$from|$callId", System.currentTimeMillis())) return
        val out = Running(me, groupId, callId)
        out.send(from, if (isOver) out.payload(GroupCallPayload.STATE).copy(seated = emptyList()) else out.payload(GroupCallPayload.LEAVE))
        out.stop()
    }

    private fun callOff(from: String, callId: String, now: Long) {
        calledOff.entries.removeAll { now - it.value > 2 * MAX_SKEW_MS }
        calledOff["$from|$callId"] = now
        while (calledOff.size > MAX_CALLED_OFF) calledOff -= calledOff.keys.first()
    }

    /** The ring is of no use any more: the call is over, or whoever rang has called it off. */
    private fun isOver(ring: CallSignalDto) = ring.ended || ring.callId in over || "${ring.senderId}|${ring.callId}" in calledOff

    private fun fresh(skew: Long?, atMost: Long) = skew != null && skew in -MAX_SKEW_MS..atMost

    private suspend fun take(signal: CallSignalDto, opened: GroupSignalBox.Opened, came: Long) {
        val p = opened.payload
        val now = System.currentTimeMillis()
        seen.entries.removeAll { now - it.value > 2 * MAX_SKEW_MS }
        over.entries.removeAll { now - it.value > 2 * MAX_SKEW_MS }
        left.entries.removeAll { now - it.value > 2 * MAX_SKEW_MS }
        emptied.entries.removeAll { now - it.value > 2 * MAX_SKEW_MS }
        // The ciphertext is in the signature, and never the same twice.
        if (seen.put(signal.kemCiphertext, now) != null) return opened.link.wipe()
        val from = signal.senderId
        val mine = running?.takeIf { it.callId == signal.callId && it.groupId == p.groupId }
        val room = p.room(signal.callId)
        // For the bar: without the user, whose leaving the sender hadn't heard of yet.
        val me = keyManager.getUserId()
        val others = if (mine != null || me == null) room else room?.without(me)?.takeIf { it.seated.isNotEmpty() }
        // News from before the call ended, that took longer than the word of its end.
        val isLate = mine == null && (signal.callId in over || signal.ended)
        when (p.kind) {
            GroupCallPayload.STATE -> {
                if (room != null) {
                    if (!isLate) remember(p.groupId, signal.callId, others, now)
                } else if (mine?.session?.view?.value?.phase != GroupCallPhase.IN) {
                    val known = rooms.value[p.groupId]?.room?.takeIf { it.callId == signal.callId }
                    when {
                        // Nothing known of it yet: at least their own ring is off.
                        known == null -> callOff(from, signal.callId, now)
                        // Only whoever is in it knows.
                        known.has(from) -> {
                            over[signal.callId] = now
                            remember(p.groupId, signal.callId, null, now)
                        }
                    }
                }
            }
            GroupCallPayload.FULL -> if (others != null && !isLate) remember(p.groupId, signal.callId, others, now)
            GroupCallPayload.RING -> {
                // Someone who didn't know of the group's call rings for another: people talk in the one known.
                val known = rooms.value[p.groupId]?.room
                // Unless that one hasn't been heard of for longer than it's told again: it may be over.
                val isOld = now - (rooms.value[p.groupId]?.at ?: now) > OLD_NEWS_MS
                // Of the same call, whatever is known is newer: a ring says how it began, and may come late.
                val isNews = known?.callId != signal.callId && signal.callId !in emptied
                if (!isLate && isNews && (known == null || known.seated.size < 2 || isOld)) {
                    remember(p.groupId, signal.callId, others, now)
                }
            }
            GroupCallPayload.LEAVE -> {
                val told = rooms.value[p.groupId]?.takeIf { it.room.callId == signal.callId }
                val left = told?.room?.without(from)
                when {
                    left == null -> callOff(from, signal.callId, now)
                    left.seated.isEmpty() -> {
                        emptied[signal.callId] = now
                        remember(p.groupId, signal.callId, null, now)
                    }
                    else -> remember(p.groupId, signal.callId, left, told.at)
                }
            }
            GroupCallPayload.ASK -> {
                opened.link.wipe()
                if (mine == null) return answerNotIn(from, p.groupId, signal.callId, me ?: return)
                if (mine.session.view.value.phase != GroupCallPhase.IN) return
                return mine.send(from, mine.payload(GroupCallPayload.STATE).copy(seated = mine.session.seated.toWire()))
            }
        }
        if (p.kind == GroupCallPayload.RING && mine == null) {
            opened.link.wipe()
            // Beside what comes next from the same phone: it may say that the call is over.
            if (room != null) scope.launch { ring(signal, p.groupId, room, waited = now - came > LATE_RING_MS) }
            return
        }
        if (mine == null) {
            opened.link.wipe()
            if (p.kind == GroupCallPayload.STATE && room != null && !isLate) moveOver(p.groupId, signal.callId, room, from)
            if (p.kind in NEEDS_ME_IN) answerNotIn(from, p.groupId, signal.callId, me ?: return)
            return
        }
        if (p.kind == GroupCallPayload.OFFER) mine.offerKeys[p] = opened.link else opened.link.wipe()
        // Their keys have just been fetched: this phone has to know them before it hears them.
        if (from !in mine.members()) {
            mine.loadMembers()
            mine.session.onMembersChanged()
        }
        mine.session.onSignal(from, p)
    }

    private fun remember(groupId: String, callId: String, room: GroupCallRoom?, now: Long) {
        if (room != null) emptied -= callId
        rooms.update { all ->
            when {
                room != null -> all + (groupId to Told(room, now))
                // Over: only the call it is about.
                all[groupId]?.room?.callId == callId -> all - groupId
                else -> all
            }
        }
    }

    /**
     * [waited]: its keys took a while. What came behind it is applied
     * first, such as the call's end.
     */
    private suspend fun ring(signal: CallSignalDto, groupId: String, room: GroupCallRoom, waited: Boolean) {
        if (waited) delay(LATE_RING_MS)
        if (isOver(signal)) {
            missedUnlessItGoesOn(groupId, signal.callId, signal.senderId)
            return
        }
        fetchMissing(groupId)
        // The user's own start comes first: then these are two calls at once, not a missed one.
        withTimeoutOrNull(START_WAIT_MS) { while (host.starts(groupId) && running?.groupId != groupId) delay(50) }
        beginning.withLock { ringLocked(signal, groupId, room, current(groupId, room)) }
    }

    /** People may have come and gone since a call was heard of; null: all have left. */
    private fun current(groupId: String, told: GroupCallRoom): GroupCallRoom? =
        // The bar keeps one call for each group: another may have taken this one's place there, such as the user's own.
        rooms.value[groupId]?.room?.takeIf { it.callId == told.callId } ?: told.takeIf { it.callId !in emptied }

    /** [room]: how the call [told] of stands now. */
    private suspend fun ringLocked(signal: CallSignalDto, groupId: String, told: GroupCallRoom, room: GroupCallRoom?) {
        val from = signal.senderId
        if (!told.has(from)) return
        val me = keyManager.getUserId() ?: return
        // Two members started a call at the same moment: every phone keeps the one with the smaller id.
        val old = running?.takeIf { it.groupId == groupId }
        if (old != null) {
            if (old.callId == signal.callId) return
            // Not a missed call: they're in, or rung by, the group's other one.
            if (!old.session.isUnsettled || old.session.othersTalk || old.callId < signal.callId) {
                // The one who rings may not know of this call: they come over once told.
                if (old.session.view.value.phase == GroupCallPhase.IN) {
                    old.send(from, old.payload(GroupCallPayload.STATE).copy(seated = old.session.seated.toWire()))
                }
                return
            }
            // Over while this phone waited: nothing to give way to.
            if (isOver(signal) || room == null) return
            return giveWay(old, signal.callId, room, from)
        }
        val late = !fresh(callOfferSkew(signal.callId, System.currentTimeMillis()), MAX_SKEW_MS)
        if (late || isOver(signal) || room == null || room.isFull || host.busy()) return host.missed(groupId, groupDao.get(groupId)?.title ?: return, signal.callId, from)
        val group = groupDao.get(groupId) ?: return
        val world = Running(me, groupId, signal.callId).also { it.loadMembers() }
        val trusted = trusted(from)
        // Last, with nothing that waits before the call begins: another call may have come meanwhile.
        if (host.busy()) {
            world.stop()
            return host.missed(groupId, group.title, signal.callId, from)
        }
        world.begin(
            GroupCallSession.invited(me, groupId, room, world, world.scope), group.title, CallDirection.INCOMING, ringer = from, fromTrusted = trusted,
        )
    }

    /** This phone rings the group for a call of its own, and hears that people already talk in another: it joins them. */
    private suspend fun moveOver(groupId: String, callId: String, room: GroupCallRoom, from: String) {
        if (running?.takeIf { it.groupId == groupId && it.callId != callId && it.mine } == null) return
        fetchMissing(groupId)
        beginning.withLock {
            val old = running?.takeIf { it.groupId == groupId && it.callId != callId } ?: return
            if (callId in over) return
            if (old.mine && old.session.isUnsettled && room.has(from)) giveWay(old, callId, current(groupId, room) ?: return, from)
        }
    }

    /** [old] ends without a trace and [callId] takes its place: joined at once if the user had started [old]. */
    private suspend fun giveWay(old: Running, callId: String, room: GroupCallRoom, from: String) {
        val me = keyManager.getUserId() ?: return
        val groupId = old.groupId
        val wasMine = old.mine
        // Started here, or answered: the user is on their way in.
        val goesIn = old.session.view.value.phase != GroupCallPhase.RINGING
        val muted = old.muted
        old.session.giveWay()
        old.finished.join()
        rooms.update { it + (groupId to Told(room, System.currentTimeMillis())) }
        val group = groupDao.get(groupId) ?: return
        val world = Running(me, groupId, callId).also { it.loadMembers() }
        val trusted = trusted(from)
        if (host.busy()) {
            world.stop()
            if (!goesIn) host.missed(groupId, group.title, callId, from)
            return
        }
        world.begin(
            GroupCallSession.invited(me, groupId, room, world, world.scope), group.title,
            if (wasMine) CallDirection.OUTGOING else CallDirection.INCOMING, ringer = if (wasMine) me else from, fromTrusted = trusted,
            startMuted = muted,
        )
        if (goesIn) world.session.join()
    }

    /** Someone the user added or accepted, not only a member of the same group. */
    private suspend fun trusted(userId: String): Boolean {
        val contact = contactDao.getByUserId(userId) ?: return false
        return !contact.groupOnly && isTrustedPeer(
            existedBeforeCall = true,
            verified = contact.verified,
            conversationApproved = conversationDao.getByContactId(userId)?.isApproved == true,
        )
    }

    /**
     * A member's keys: those stored here, which the group's list vouches for. The relay is asked only
     * for what isn't stored, or [again] when a signature doesn't fit them (they may have new ones): it
     * takes few such questions from one address, and a ring in a large group would need dozens.
     */
    private suspend fun keysOf(userId: String, again: Boolean = false, still: () -> Boolean = { true }): VerifiedKeys? = keyLock.computeIfAbsent(userId) { Mutex() }.withLock {
        if (!again) keyVerifier.storedKeys(userId)?.let { return it }
        for (wait in KEY_RETRY_MS) {
            delay(wait)
            if (!still()) return null
            when (val found = keyVerifier.check(userId)) {
                // Only someone stored: a group's members are, and nobody else belongs in its call.
                is KeyCheck.Known -> return found.keys
                KeyCheck.Unavailable -> Unit
                else -> return null
            }
        }
        null
    }

    private val keyLock = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private fun signedBytes(from: String, to: String, type: String, callId: String, payload: String, kem: String): ByteArray =
        listOf(from, to, type, callId, payload, kem).fold(ByteArray(0)) { all, part -> all + lengthPrefixed(part.toByteArray(Charsets.UTF_8)) }

    // ── The call the user is in ────────────────────────────────────────────

    private inner class Running(private val me: String, val groupId: String, override val callId: String) : GroupCallWorld, GroupLinkHost {
        val scope = CoroutineScope(this@GroupCalls.scope.coroutineContext + SupervisorJob(this@GroupCalls.scope.coroutineContext.job))
        lateinit var session: GroupCallSession
        /** The user started this call: their phone rings the others'. */
        var mine = false
        private var ringer = ""
            private set
        /** The view's last word was passed on. */
        lateinit var finished: Job
            private set
        private val closing = mutableListOf<Job>()
        val links = HashMap<String, WebRtcGroupLink>()
        val offerKeys = java.util.IdentityHashMap<GroupCallPayload, GroupSignalBox.LinkKeys>()
        private var members = emptySet<String>()
        private var names = emptyMap<String, String>()
        var muted = false
            private set
        private val audioLock = Mutex()
        private var audio: CallAudio? = null
        private var servers: List<IceServerDto>? = null
        private var serversAt = 0L

        /** Who may take part, with the keys the group knows them by; and everyone's name in the group. */
        private fun membersFlow() = combine(groupDao.observeMembers(groupId), blockedUserDao.getAll(), groupDao.observe(groupId)) { all, blocked, group ->
            val out = blocked.map { it.userId }.toSet()
            val active = if (group?.status != GroupStatus.ACTIVE.wire) emptyList() else all.filter {
                it.userId != me && it.userId !in out && it.status == "active" && it.keyState == GroupKeyState.OK.wire
            }
            active.associate { it.userId to it.fingerprint } to all.associate { it.userId to it.name }
        }.distinctUntilChanged()

        suspend fun loadMembers() = take(membersFlow().first())

        private suspend fun take(now: Pair<Map<String, String>, Map<String, String>>) {
            // Someone with new keys the group's list doesn't have yet could be rung, but never get in.
            members = now.first.filter { (id, vouched) -> contactDao.getByUserId(id)?.keyFingerprint?.let { it == vouched } != false }.keys
            // The name the user knows them by, when they're a contact.
            names = now.second.mapValues { (id, name) -> contactDao.getByUserId(id)?.takeIf { !it.groupOnly }?.displayName ?: name.ifBlank { id.take(8) } }
        }

        fun begin(session: GroupCallSession, title: String, direction: CallDirection, ringer: String, fromTrusted: Boolean, startMuted: Boolean = false) {
            this.session = session
            mine = session.view.value.phase == GroupCallPhase.IN
            this.ringer = ringer
            running = this
            val call = RunningGroupCall(session, groupId, title, direction, ringer, fromTrusted, startMuted, { names }, ::setMuted)
            host.began(call)
            if (startMuted || host.muted(callId)) setMuted(true)
            scope.launch {
                // The first one too: the list may have changed since it was loaded.
                membersFlow().collect {
                    // Left the group, or removed from it: out of its call, while the others can still be told.
                    if (it.first.isEmpty() && groupDao.get(groupId)?.status != GroupStatus.ACTIVE.wire) return@collect session.leave()
                    take(it)
                    session.onMembersChanged()
                }
            }
            finished = this@GroupCalls.scope.launch {
                session.view.first { view ->
                    host.changed(call, view)
                    val now = System.currentTimeMillis()
                    if (view.phase == GroupCallPhase.IN) remember(groupId, callId, session.seated, now)
                    (view.phase == GroupCallPhase.OVER).also { if (it) over(view, now) }
                }
            }
        }

        private fun over(view: GroupCallView, now: Long) {
            // Others may still be in it: then the bar stays, for coming back.
            // This phone may have been the one cut off: then the others are asked (watch), and told nothing.
            val cutOff = session.cutOffFrom?.takeIf { view.ending == GroupCallEnding.OVER }
            val seated = (cutOff ?: session.seated).without(me)
            // Only people this phone doesn't hear: the call is theirs, not over.
            val left = if (seated.seated.isEmpty()) seated.copy(seated = session.strangers) else seated
            val goesOn = cutOff != null || session.strangers.isNotEmpty() ||
                left.seated.isNotEmpty() && view.ending != GroupCallEnding.OVER && view.ending != GroupCallEnding.GAVE_WAY
            // Full: the news that said so is newer than what this phone knew before it.
            // Nobody answered: nothing new is known. After old news the call is probably over.
            val at = if (view.ending == GroupCallEnding.FAILED) rooms.value[groupId]?.at ?: now else now
            if (view.ending != GroupCallEnding.FULL) remember(groupId, callId, left.takeIf { goesOn && now - at <= OLD_NEWS_MS }, at)
            if (view.ending == GroupCallEnding.OVER && !session.wasAnswered) missedUnlessItGoesOn(groupId, callId, ringer)
            // For whoever asks later ([answerNotIn]).
            if (left.seated.isEmpty()) over[callId] = now else this@GroupCalls.left[callId] = now
            // A phone that was off gets the ring only later: the relay then marks it as over.
            if (mine && !goesOn) members.forEach { to -> queueEnd(to) { request(me, to, "call_hangup", callId, "", "") } }
            if (running === this) running = null
            stop()
        }

        fun stop() {
            scope.cancel()
            links.values.forEach { it.close() }
            links.clear()
            offerKeys.values.forEach { it.wipe() }
            offerKeys.clear()
            val open = audio
            audio = null
            // Waits for WebRTC's own threads: not on the main one.
            // And after the connections that use it.
            val before = closing.toList()
            if (open != null) this@GroupCalls.scope.launch(Dispatchers.Default) {
                before.forEach { it.join() }
                open.dispose()
            }
        }

        override fun release(engine: com.sotto.app.call.WebRtcEngine) {
            closing += this@GroupCalls.scope.launch(Dispatchers.Default) { engine.dispose() }
        }

        override fun wentDirect(address: String?) {
            scope.launch { host.wentDirect(address) }
        }

        fun setMuted(on: Boolean) {
            muted = on
            links.values.forEach { it.setMic(!on) }
            session.setMuted(on)
        }

        override fun members(): Set<String> = members
        override fun now(): Long = System.currentTimeMillis()
        override fun payload(kind: String) = GroupCallPayload(kind = kind, groupId = groupId, sentAt = now())
        override fun micOn() = !muted
        override fun keysOf(offer: GroupCallPayload) = offerKeys.remove(offer)
        override fun onLink(userId: String, up: Boolean) = session.onLink(userId, up)

        override fun link(userId: String): GroupLink {
            val made = WebRtcGroupLink(userId, this, freshKeys, scope)
            links[userId] = made
            return object : GroupLink by made {
                override fun close() {
                    if (links[userId] === made) links -= userId
                    made.close()
                }
            }
        }

        override suspend fun audio(): CallAudio = audioLock.withLock { audio ?: host.openAudio(callId, groupId).also { audio = it } }

        override suspend fun iceServers(fresh: Boolean): List<IceServerDto> {
            // Shared only by connections made at about the same time: the phone that is called doesn't
            // restart, so its credentials must last as long as the caller's.
            val recent = now() - serversAt in 0..SHARE_SERVERS_MS
            servers?.takeIf { !fresh && recent }?.let { return it }
            return try {
                api.getIceServers().iceServers.also {
                    servers = it
                    serversAt = now()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.i(TAG, "No ICE servers: ${e.message}")
                val now = now() / 1000
                servers?.takeUnless { fresh || turnCredentialExpiresSoon(it, now, marginSec = 60) }.orEmpty()
            }
        }

        override suspend fun mayGoDirect(userId: String): Boolean =
            settings.getPrivacySettings().first().directCalls && trusted(userId)

        override fun send(to: String, payload: GroupCallPayload) = send(to, payload, sent = null) { it.wipe() }

        /** Asks how the call stands. [out]: the relay has the question, or refuses it for good. */
        fun ask(userId: String, out: () -> Unit) = queue(userId) {
            val keys = keysOf(userId) { true } ?: return@queue out()
            val sealed = withContext(Dispatchers.Default) { box.seal(keys, callId, payload(GroupCallPayload.ASK)) }
            sealed.link.wipe()
            try {
                deliver(request(me, userId, CALL_TYPE, callId, sealed.payload, sealed.kemCiphertext))
            } catch (e: ApiHttpException) {
                if (e.isClientError && e.status != 429) out()
                throw e
            }
            out()
        }

        override fun repeat(userId: String, signals: List<CallSignalRequest>, still: () -> Boolean) =
            signals.forEach { queue(userId) { deliver(it, still = still) } }

        override fun send(
            userId: String,
            payload: GroupCallPayload,
            sent: ((CallSignalRequest) -> Unit)?,
            sealed: (GroupSignalBox.LinkKeys) -> Unit,
        ) {
            val type = if (payload.kind == GroupCallPayload.RING) RING_TYPE else CALL_TYPE
            // That the user left, or the call is over: the others would go on ringing or waiting.
            val isEnd = payload.kind == GroupCallPayload.LEAVE || (payload.kind == GroupCallPayload.STATE && payload.seated.isNullOrEmpty())
            // Once this phone is out of the call nothing else matters, and mustn't hold up the word of it on a bad line.
            val still = { isEnd || running === this }
            if (isEnd) return queueEnd(userId) {
                val keys = checkNotNull(keysOf(userId)) { "No keys for a member" }
                val out = withContext(Dispatchers.Default) { box.seal(keys, callId, payload) }
                out.link.wipe()
                request(me, userId, type, callId, out.payload, out.kemCiphertext)
            }
            // A ring isn't tried on a second line (KtorApiService): one that hangs mustn't hold up the
            // seat of whoever has answered it.
            val out: (suspend () -> Unit) -> Unit = if (payload.kind == GroupCallPayload.RING) ::beside else { work -> queue(userId, work) }
            out {
                val keys = keysOf(userId, still = still)
                if (!still()) return@out
                checkNotNull(keys) { "No keys for a member" }
                val out = withContext(Dispatchers.Default) { box.seal(keys, callId, payload) }
                sealed(out.link)
                val request = request(me, userId, type, callId, out.payload, out.kemCiphertext)
                sent?.invoke(request)
                deliver(request, still = still)
            }
        }
    }

    // ── Sending ────────────────────────────────────────────────────────────

    /**
     * One sender per person, for all calls: what they're told comes in the order it was said, also
     * when the user leaves a call and comes back at once.
     */
    private val outbox = HashMap<String, Channel<suspend () -> Unit>>()

    private fun queue(userId: String, work: suspend () -> Unit) {
        val box = outbox.getOrPut(userId) {
            Channel<suspend () -> Unit>(Channel.UNLIMITED).also { waiting ->
                scope.launch {
                    for (next in waiting) {
                        try {
                            next()
                        } catch (e: Exception) {
                            Diag.i(TAG, "Group call signal not sent: ${e::class.simpleName}: ${e.message}")
                            if (e is CancellationException) currentCoroutineContext().ensureActive()
                        } finally {
                            owed.finished()
                        }
                    }
                }
            }
        }
        // Counted: a call left from the notification keeps the app running until this has gone out.
        owed.started()
        box.trySend(work)
    }

    /** The relay hears that this phone is awake: it doesn't wake it again, or take its connection for dead. */
    private fun confirmRing(from: String, callId: String) = beside {
        post(keyManager.getUserId() ?: return@beside, from, callId, "call_ringing")
    }

    /** Sent at once, not after what else goes to that person: a request that hangs there would hold it up. */
    private fun beside(work: suspend () -> Unit) {
        scope.launch {
            try {
                work()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Diag.i(TAG, "Group call signal not sent: ${e::class.simpleName}: ${e.message}")
            }
        }
    }

    /** A signal that tells nothing but its type. */
    private suspend fun post(me: String, to: String, callId: String, type: String) =
        deliver(request(me, to, type, callId, "", ""))

    /**
     * The end of a call, kept on disk until the relay has it: with the call over, Android may end the app
     * before that. [make] starts at once, not when its turn to go out comes, which a bad line can hold up.
     */
    private fun queueEnd(to: String, make: suspend () -> CallSignalRequest) {
        val since = System.currentTimeMillis()
        val kept = scope.async {
            val request = make()
            val me = checkNotNull(keyManager.getUserId())
            withContext(Dispatchers.IO) { owed.oweSealed(request, me, since) } to request
        }
        queue(to) {
            val (key, request) = kept.await()
            deliverOwed(key, request, OWED_END_SIGNAL_TTL_MS)
        }
    }

    /** Gone out, refused, or too late by now: owed no more, but for an app that ends meanwhile. */
    private suspend fun deliverOwed(key: String, request: CallSignalRequest, forMs: Long) {
        try {
            deliver(request, tryForMs = forMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            owed.paidSealed(key)
            throw e
        }
        owed.paidSealed(key)
    }

    /** As the app starts: what it ended before sending. */
    suspend fun sendOwedEnds() {
        val me = keyManager.getUserId() ?: return
        val now = System.currentTimeMillis()
        val due = withContext(Dispatchers.IO) { owed.dueSealed(me, now) }
        for ((key, since, request) in due) queue(request.recipientId) { deliverOwed(key, request, OWED_END_SIGNAL_TTL_MS - (now - since)) }
    }

    private suspend fun request(me: String, to: String, type: String, callId: String, payload: String, kem: String): CallSignalRequest =
        withContext(Dispatchers.Default) {
            val signed = signedBytes(me, to, type, callId, payload, kem)
            val mlDsa = checkNotNull(keyManager.getMlDsaPrivateKey()) { "No ML-DSA key" }
            val pq = try {
                pqc.sign(signed, mlDsa)
            } finally {
                mlDsa.fill(0)
            }
            val enc = Base64.getEncoder()
            CallSignalRequest(to, type, callId, payload, enc.encodeToString(keyManager.sign(signed)), enc.encodeToString(pq), kem)
        }

    /**
     * [still]: whether it's still worth sending; asked before each try. [tryForMs]: for the end of the call, to
     * someone who may be offline just now: tried for as long as the others could still wait for it.
     */
    private suspend fun deliver(request: CallSignalRequest, tryForMs: Long? = null, still: () -> Boolean = { true }) {
        val giveUpAt = tryForMs?.let { android.os.SystemClock.elapsedRealtime() + it }
        var attempt = 0
        while (true) {
            if (!still()) return
            try {
                api.sendCallSignal(request)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Too many at once is worth another try; other refusals stay refusals.
                val tooMany = e is ApiHttpException && e.status == 429
                if (e is ApiHttpException && e.isClientError && !tooMany) throw e
                val again = if (giveUpAt != null) android.os.SystemClock.elapsedRealtime() < giveUpAt else attempt < SEND_TRIES - 1
                if (!again) throw e
                val shift = attempt.coerceAtMost(SEND_TRIES - 1)
                delay(if (tooMany) TOO_MANY_WAIT_MS shl shift else 500L shl shift)
                attempt++
            }
        }
    }

    internal companion object {
        private const val TAG = "GroupCall"
        const val RING_TYPE = "group_ring"
        const val CALL_TYPE = "group_call"
        val TYPES = setOf(RING_TYPE, CALL_TYPE)
        /** Phones' clocks may be this far apart (CallManager.OFFER_MAX_SKEW_MS). */
        private const val MAX_SKEW_MS = 13 * 60_000L
        /** A call can go on for hours, and be joined late. */
        private const val MAX_CALL_AGE_MS = 24 * 60 * 60_000L
        private const val ANSWER_WAIT_MS = 8_000L
        /** Longer than a call that goes on takes to be told of again (GroupCallSession.TELL_AGAIN_MS). */
        private val NEEDS_ME_IN = setOf(GroupCallPayload.JOIN, GroupCallPayload.RESTART, GroupCallPayload.REQUEST)
        private const val MAX_CALLED_OFF = 200
        private const val OLD_NEWS_MS = 2 * 60_000L
        private const val ASK_EVERY_MS = 30_000L
        private const val SEND_TRIES = 4
        /** Before each try to look up keys: the relay may be out of reach, or refuse for a while. */
        private val KEY_RETRY_MS = longArrayOf(0, 2_000, 5_000, 10_000, 20_000, 25_000)
        /** Before each try to fetch the keys of a member who sends a call signal. */
        private val SENDER_RETRY_MS = longArrayOf(0, 2_000, 5_000, 10_000)
        /** How long a call waits for the keys of members who miss them; nobody notices when none do. */
        private const val PENDING_WAIT_MS = 3_000L
        private const val START_WAIT_MS = 5_000L
        private const val OVER_WAIT_MS = 3_000L
        private const val LATE_RING_MS = 500L
        private const val FILL_KEYS_EVERY_MS = 1_000L
        private const val FILL_KEYS_AGAIN_MS = 20_000L
        private const val TOO_MANY_WAIT_MS = 5_000L
        private const val SHARE_SERVERS_MS = 2 * 60_000L
        private const val SPEAKING_EVERY_MS = 300L
        private const val SPEAKING_LEVEL = 0.02
    }
}
