package com.sotto.app.call.group

/** Someone in a group call. [seat] counts up as people come in: the lowest is the longest in the call. */
data class Seated(val userId: String, val seat: Int)

/**
 * Who is in a group call, as one phone knows it (docs/group-calls.md). Every phone in the call has
 * one; the one longest in the call gives out seats, so two people who answer at the same moment
 * can't both take the last one.
 */
data class GroupCallRoom(val callId: String, val seated: List<Seated>) {

    /** The one who gives out seats: the longest in the call. Null once nobody is in it. */
    val seatGiver: String? get() = seated.minByOrNull { it.seat }?.userId

    val isFull: Boolean get() = seated.size >= MAX_PEOPLE

    fun has(userId: String): Boolean = seated.any { it.userId == userId }

    sealed interface Answer {
        /** [room] has them in it; [isNew] when they weren't before (a repeated request isn't). */
        data class In(val room: GroupCallRoom, val isNew: Boolean) : Answer
        data object Full : Answer
        /** Not an active member of the group, by the roster this phone holds. */
        data object NotAMember : Answer
    }

    /** What the seat giver answers [userId], who asks to join. */
    fun ask(userId: String, members: Set<String>): Answer = when {
        userId !in members -> Answer.NotAMember
        has(userId) -> Answer.In(this, isNew = false)
        isFull -> Answer.Full
        else -> Answer.In(copy(seated = seated + Seated(userId, (seated.maxOfOrNull { it.seat } ?: 0) + 1)), isNew = true)
    }

    fun without(userId: String): GroupCallRoom = copy(seated = seated.filterNot { it.userId == userId })

    /** Only those still active in the group: someone removed from it leaves its call. */
    fun keeping(members: Set<String>): GroupCallRoom = copy(seated = seated.filter { it.userId in members })

    /** Whom someone who wants in asks, in this order: the seat giver, then the next longest in the call. */
    fun toAsk(me: String): List<String> = seated.sortedBy { it.seat }.map { it.userId }.filterNot { it == me }

    /** Whom [me], just seated, calls: everyone already in. Later comers call [me], so no two phones call each other. */
    fun toCall(me: String): List<String> {
        val mine = seated.firstOrNull { it.userId == me }?.seat ?: return emptyList()
        return seated.filter { it.seat < mine }.sortedBy { it.seat }.map { it.userId }
    }

    companion object {
        const val MAX_PEOPLE = 4

        /** [userId] starts a call: alone in it, and the one who gives out seats. */
        fun started(callId: String, userId: String) = GroupCallRoom(callId, listOf(Seated(userId, 1)))

        /** A room another phone told of, or null when it can't be one. */
        fun of(callId: String, seated: List<Seated>): GroupCallRoom? = GroupCallRoom(callId, seated).takeIf {
            callId.isNotBlank() && seated.size in 1..MAX_PEOPLE && seated.all { s -> s.seat > 0 && s.userId.isNotBlank() } &&
                seated.distinctBy { s -> s.userId }.size == seated.size && seated.distinctBy { s -> s.seat }.size == seated.size
        }
    }
}
