package com.sotto.app.call.group

import com.sotto.app.call.FreshKeys
import com.sotto.app.group.RosterRules
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * What the phones in a group call tell each other, encrypted and signed for one recipient at a time
 * (docs/group-calls.md). The relay sees only that it's a ring or another group call signal.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class GroupCallPayload(
    /** Always written: another version must be recognised. */
    @EncodeDefault @SerialName("v") val version: Int = VERSION,
    @SerialName("k") val kind: String,
    @SerialName("g") val groupId: String,
    /** When it was sent, by the sender's clock: with the signature, what tells an old one apart. */
    @SerialName("ts") val sentAt: Long,
    /** [RING], [STATE] and [SEAT]: who is in the call. Empty in a [STATE]: it's over. */
    @SerialName("in") val seated: List<Seat>? = null,
    /** [OFFER], [ANSWER] and [RESTART]: the connection's description. */
    @SerialName("sdp") val sdp: String? = null,
    /** [OFFER] and [ANSWER]: one-time keys for the audio between these two. */
    @SerialName("f") val fresh: FreshKeys? = null,
    /** [OFFER]: a direct connection is proposed; [ANSWER]: agreed to. */
    @SerialName("d") val direct: Int = 0,
    /** [CANDIDATE]: a way to reach the sender. */
    @SerialName("c") val candidate: Candidate? = null,
    /** [ANSWER], [CANDIDATE], [RESTART] and [REQUEST]: which restart of the connection it belongs to. */
    @SerialName("n") val generation: Int = 0,
    /** [MUTED]: whether the sender's microphone is off. */
    @SerialName("m") val muted: Boolean? = null,
    /** [JOIN]: the sender can't ask the one who gives out seats (blocked, say): whoever is asked gives one. */
    @SerialName("p") val passOver: Boolean = false,
) {
    @Serializable
    data class Seat(@SerialName("u") val userId: String, @SerialName("n") val seat: Int)

    @Serializable
    data class Candidate(@SerialName("m") val mid: String, @SerialName("i") val line: Int, @SerialName("c") val sdp: String)

    companion object {
        const val VERSION = 1
        /** Come and join: makes the phone ring. */
        const val RING = "ring"
        /** Is there still a call, and who is in it? */
        const val ASK = "ask"
        const val STATE = "state"
        /** May I come in? Answered with [SEAT], or [FULL] and who is in. */
        const val JOIN = "join"
        const val SEAT = "seat"
        const val FULL = "full"
        const val LEAVE = "leave"
        const val OFFER = "offer"
        const val ANSWER = "answer"
        const val CANDIDATE = "ice"
        const val RESTART = "restart"
        /** From the one who answered, whose network changed: please restart the connection. */
        const val REQUEST = "again"
        const val MUTED = "muted"
        const val MAX_SDP = 40_000
        const val MAX_CANDIDATE = 1_000
    }
}

/** A group call the way one phone tells another about it; null when the list can't be right. */
internal fun GroupCallPayload.room(callId: String): GroupCallRoom? =
    seated?.let { list -> GroupCallRoom.of(callId, list.map { Seated(it.userId, it.seat) }) }

internal fun GroupCallRoom.toWire(): List<GroupCallPayload.Seat> = seated.map { GroupCallPayload.Seat(it.userId, it.seat) }

internal object GroupCallCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(payload: GroupCallPayload): String = json.encodeToString(payload)

    /** The payload, or null for one that isn't well formed for its kind, or that a newer Sotto made. */
    fun decode(text: String): GroupCallPayload? =
        runCatching { json.decodeFromString<GroupCallPayload>(text) }.getOrNull()?.takeIf(::wellFormed)

    private fun wellFormed(p: GroupCallPayload): Boolean {
        if (p.version != GroupCallPayload.VERSION || !RosterRules.isGroupId(p.groupId)) return false
        if (p.sentAt <= 0 || p.generation < 0) return false
        val people = p.seated
        val peopleOk = people != null && people.size <= GroupCallRoom.MAX_PEOPLE && people.all { RosterRules.isUserId(it.userId) }
        val sdpOk = !p.sdp.isNullOrEmpty() && p.sdp.length <= GroupCallPayload.MAX_SDP
        return when (p.kind) {
            GroupCallPayload.RING, GroupCallPayload.SEAT -> peopleOk && p.room("x") != null
            // Empty: the call is over.
            GroupCallPayload.STATE -> peopleOk && (people.isNullOrEmpty() || p.room("x") != null)
            GroupCallPayload.ASK, GroupCallPayload.REQUEST, GroupCallPayload.JOIN, GroupCallPayload.FULL, GroupCallPayload.LEAVE -> true
            // The audio between two phones always has one-time keys.
            GroupCallPayload.OFFER, GroupCallPayload.ANSWER -> sdpOk && p.fresh != null
            GroupCallPayload.RESTART -> sdpOk && p.generation > 0
            GroupCallPayload.CANDIDATE -> p.candidate != null && p.candidate.line >= 0 && p.candidate.sdp.length <= GroupCallPayload.MAX_CANDIDATE
            GroupCallPayload.MUTED -> p.muted != null
            else -> false
        }
    }
}
