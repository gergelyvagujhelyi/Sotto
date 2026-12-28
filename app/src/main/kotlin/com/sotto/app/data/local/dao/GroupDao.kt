package com.sotto.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.sotto.app.data.local.entity.GroupEntity
import com.sotto.app.data.local.entity.GroupHeldEntity
import com.sotto.app.data.local.entity.GroupMemberEntity
import com.sotto.app.data.local.entity.GroupOutboxEntity
import com.sotto.app.data.local.entity.GroupReactionEntity
import kotlinx.coroutines.flow.Flow

/** In a constant for UnreadSqlTest, which runs it on SQLite. */
internal const val CAP_GROUP_UNREAD_TO_UNSEEN_SQL =
    "UPDATE groups SET unreadCount = MIN(unreadCount, (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = :id AND isOutgoing = 0 AND state = 'DELIVERED')) WHERE id = :id"

/** As [CHATS_COUNTING_TOO_MANY_SQL], for groups. */
internal const val GROUPS_COUNTING_TOO_MANY_SQL =
    "SELECT id FROM groups WHERE CASE WHEN unreadCount > 0 THEN unreadCount > (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = groups.id AND isOutgoing = 0 AND state = 'DELIVERED') ELSE 0 END"

internal const val CAP_GROUP_UNREAD_TO_UNSEEN_IN_SQL =
    "UPDATE groups SET unreadCount = MIN(unreadCount, (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = groups.id AND isOutgoing = 0 AND state = 'DELIVERED')) WHERE id IN (:ids)"

/** As [UPDATE_PREVIEW_SQL], for a group. */
internal const val UPDATE_GROUP_PREVIEW_SQL =
    "UPDATE groups SET lastMessagePreview = :preview, lastMessageTimestamp = :timestamp, " +
        "unreadCount = CASE WHEN :unreadDelta > 0 THEN MAX(unreadCount, MIN(unreadCount + :unreadDelta, (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = :id AND isOutgoing = 0 AND state = 'DELIVERED'))) " +
        "ELSE unreadCount + :unreadDelta END WHERE id = :id"

/** [UPDATE_GROUP_PREVIEW_SQL]'s count alone. */
internal const val COUNT_GROUP_UNREAD_SQL =
    "UPDATE groups SET unreadCount = CASE WHEN :unreadDelta > 0 THEN MAX(unreadCount, MIN(unreadCount + :unreadDelta, (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = :id AND isOutgoing = 0 AND state = 'DELIVERED'))) " +
        "ELSE unreadCount + :unreadDelta END WHERE id = :id"

@Dao
interface GroupDao {

    // ── Groups ────────────────────────────────────────────────────────────

    /** Groups for the chat list: every one but open invitations and declined ones. */
    @Query("SELECT * FROM groups WHERE status NOT IN ('invited', 'rejected') ORDER BY COALESCE(lastMessageTimestamp, createdAt) DESC")
    fun observeChats(): Flow<List<GroupEntity>>

    @Query("SELECT * FROM groups WHERE status = 'invited' ORDER BY createdAt DESC")
    fun observeInvitations(): Flow<List<GroupEntity>>

    @Query("SELECT * FROM groups WHERE id = :id")
    fun observe(id: String): Flow<GroupEntity?>

    @Query("SELECT * FROM groups WHERE id = :id")
    suspend fun get(id: String): GroupEntity?

    @Query("SELECT * FROM groups")
    suspend fun getAll(): List<GroupEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(group: GroupEntity)

    /**
     * [upsert] over a stored row, keeping that row's unread count and its line for the chat
     * list as they are now. Those two change without the group's lock: opening the group
     * clears the count, the sweep lowers it and drops the line of a message that is gone. A row
     * read under the lock and written back later brought the old count and line back.
     */
    @Transaction
    suspend fun upsertKeepingListState(group: GroupEntity) {
        val stored = get(group.id)
        upsert(
            if (stored == null) group else group.copy(
                lastMessagePreview = stored.lastMessagePreview,
                lastMessageTimestamp = stored.lastMessageTimestamp,
                unreadCount = stored.unreadCount,
            ),
        )
    }

    @Query("UPDATE groups SET status = :status WHERE id = :id")
    suspend fun setStatus(id: String, status: String)

    @Query("UPDATE groups SET frozen = 1 WHERE id = :id")
    suspend fun freeze(id: String)

    @Query(UPDATE_GROUP_PREVIEW_SQL)
    suspend fun updatePreview(id: String, preview: String, timestamp: Long, unreadDelta: Int)

    /** [updatePreview]'s count alone: for a message let in late, when newer ones are the group's line. */
    @Query(COUNT_GROUP_UNREAD_SQL)
    suspend fun countUnread(id: String, unreadDelta: Int)

    @Query("UPDATE groups SET unreadCount = 0 WHERE id = :id")
    suspend fun clearUnread(id: String)

    /** As [ConversationDao.capUnreadToUnseen], for a group. */
    @Query(CAP_GROUP_UNREAD_TO_UNSEEN_SQL)
    suspend fun capUnreadToUnseen(id: String)

    @Query(GROUPS_COUNTING_TOO_MANY_SQL)
    suspend fun groupsCountingTooMany(): List<String>

    /** [capUnreadToUnseen] for the groups [ids]. */
    @Query(CAP_GROUP_UNREAD_TO_UNSEEN_IN_SQL)
    suspend fun capUnreadToUnseenIn(ids: List<String>)

    /** As [ConversationDao.lowerCountsLeftTooHigh], for groups. */
    @Transaction
    suspend fun lowerCountsLeftTooHigh(): List<String> {
        val ids = groupsCountingTooMany()
        ids.chunked(500).forEach { capUnreadToUnseenIn(it) }
        return ids
    }

    /** Drop previews whose message is gone (it disappeared): as for 1:1 chats, no plaintext stays in the list. */
    @Query(
        "UPDATE groups SET lastMessagePreview = NULL " +
            "WHERE lastMessagePreview IS NOT NULL AND NOT EXISTS (" +
            "SELECT 1 FROM messages WHERE messages.conversationId = groups.id " +
            "AND messages.timestamp = groups.lastMessageTimestamp)",
    )
    suspend fun clearPreviewsWithoutMessage()

    @Query("DELETE FROM groups WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM groups")
    suspend fun deleteAll()

    // ── Members ───────────────────────────────────────────────────────────

    @Query("SELECT * FROM group_members WHERE groupId = :groupId ORDER BY role ASC, name COLLATE NOCASE ASC, userId ASC")
    fun observeMembers(groupId: String): Flow<List<GroupMemberEntity>>

    @Query("SELECT * FROM group_members WHERE groupId = :groupId")
    suspend fun getMembers(groupId: String): List<GroupMemberEntity>

    @Query("SELECT * FROM group_members WHERE groupId = :groupId AND userId = :userId")
    suspend fun getMember(groupId: String, userId: String): GroupMemberEntity?

    @Query("SELECT * FROM group_members WHERE userId = :userId")
    suspend fun getMemberships(userId: String): List<GroupMemberEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMembers(members: List<GroupMemberEntity>)

    @Query("DELETE FROM group_members WHERE groupId = :groupId")
    suspend fun deleteMembers(groupId: String)

    @Transaction
    suspend fun replaceMembers(groupId: String, members: List<GroupMemberEntity>) {
        deleteMembers(groupId)
        upsertMembers(members)
    }

    @Query("UPDATE group_members SET keyState = :keyState WHERE groupId = :groupId AND userId = :userId")
    suspend fun setKeyState(groupId: String, userId: String, keyState: String)

    /** Only while they still wait for the keys of [fingerprint]: the list may have changed meanwhile. Returns how many changed. */
    @Query(
        "UPDATE group_members SET keyState = :keyState WHERE groupId = :groupId AND userId = :userId " +
            "AND fingerprint = :fingerprint AND keyState = 'pending'",
    )
    suspend fun setPendingKeyState(groupId: String, userId: String, fingerprint: String, keyState: String): Int

    @Query("UPDATE group_members SET status = 'gone' WHERE userId = :userId")
    suspend fun markGoneEverywhere(userId: String)

    @Query("UPDATE group_members SET status = 'gone' WHERE groupId = :groupId AND userId = :userId")
    suspend fun markGone(groupId: String, userId: String)

    @Query("SELECT COUNT(*) FROM group_members WHERE groupId = :groupId AND status = 'active'")
    fun observeActiveCount(groupId: String): Flow<Int>

    /** Emits whenever any member row changes (for lists that show member counts). */
    @Query("SELECT COUNT(*) FROM group_members WHERE status = 'active'")
    fun observeMemberChanges(): Flow<Int>

    /** Whether [userId] is in a group with the user that is still going. */
    @Query(
        "SELECT EXISTS (SELECT 1 FROM group_members m JOIN groups g ON g.id = m.groupId " +
            "WHERE m.userId = :userId AND m.status = 'active' AND g.status = 'active')",
    )
    suspend fun sharesActiveGroup(userId: String): Boolean

    // ── Outbox ────────────────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCopies(copies: List<GroupOutboxEntity>)

    @Query("SELECT * FROM group_outbox WHERE id = :id")
    suspend fun getCopy(id: String): GroupOutboxEntity?

    @Query("SELECT * FROM group_outbox WHERE messageId = :messageId")
    suspend fun getCopiesForMessage(messageId: String): List<GroupOutboxEntity>

    @Query("SELECT * FROM group_outbox WHERE messageId = :messageId")
    fun observeCopiesForMessage(messageId: String): Flow<List<GroupOutboxEntity>>

    /**
     * Failed copies the outbox sends again by itself, oldest first (GroupRepositoryImpl.retriesItself,
     * AutoResend; an unsend always): picked in SQL, so copies that never retry can't fill the batch and starve these.
     * Not those for members with an old Sotto, which may wait for months: [getOutdatedMembers].
     */
    @Query(
        "SELECT * FROM group_outbox WHERE state = 'failed' AND (lastError IS NULL OR lastError != 'outdated') AND (kind = 'unsend' OR (attempts < :maxAttempts " +
            "AND (lastError IS NULL OR lastError != 'keys') " +
            "AND (messageId IS NULL OR createdAt >= :messagesSince))) ORDER BY createdAt LIMIT :limit"
    )
    suspend fun getRetryableFailed(maxAttempts: Int, messagesSince: Long, limit: Int): List<GroupOutboxEntity>

    /** Members with copies that wait for them to update Sotto, and still go by themselves then. */
    @Query(
        "SELECT DISTINCT recipientId FROM group_outbox WHERE state = 'failed' AND lastError = 'outdated' AND (kind = 'unsend' OR " +
            "(attempts < :maxAttempts AND (messageId IS NULL OR createdAt >= :messagesSince)))"
    )
    suspend fun getOutdatedMembers(maxAttempts: Int, messagesSince: Long): List<String>

    /** The copies [getOutdatedMembers] is about for [recipientId], oldest first. */
    @Query(
        "SELECT * FROM group_outbox WHERE state = 'failed' AND lastError = 'outdated' AND recipientId = :recipientId AND (kind = 'unsend' OR " +
            "(attempts < :maxAttempts AND (messageId IS NULL OR createdAt >= :messagesSince))) ORDER BY createdAt LIMIT :limit"
    )
    suspend fun getOutdatedCopies(recipientId: String, maxAttempts: Int, messagesSince: Long, limit: Int): List<GroupOutboxEntity>

    /** For each of our messages in [groupId]: how many members it goes to, how many have it, how many read it. */
    @Query(
        "SELECT messageId, COUNT(*) AS total, " +
            "SUM(CASE WHEN state IN ('sent', 'delivered', 'read') THEN 1 ELSE 0 END) AS sent, " +
            "SUM(CASE WHEN state IN ('delivered', 'read') THEN 1 ELSE 0 END) AS delivered, " +
            "SUM(CASE WHEN state = 'read' THEN 1 ELSE 0 END) AS seen, " +
            "SUM(CASE WHEN state = 'failed' AND attempts < :maxAttempts AND (lastError IS NULL OR lastError != 'keys') " +
            "AND createdAt >= :since THEN 1 ELSE 0 END) AS retrying, " +
            "SUM(CASE WHEN state = 'failed' AND attempts < :maxAttempts AND lastError = 'outdated' " +
            "AND createdAt >= :since THEN 1 ELSE 0 END) AS outdated " +
            "FROM group_outbox WHERE groupId = :groupId AND messageId IS NOT NULL AND state != 'skipped' GROUP BY messageId"
    )
    fun observeProgress(groupId: String, maxAttempts: Int, since: Long): Flow<List<GroupCopyProgressRow>>

    /** Each of our messages in [groupId] a member read, with its time: who read how far. */
    @Query(
        "SELECT o.recipientId AS userId, o.messageId AS messageId, m.timestamp AS timestamp " +
            "FROM group_outbox o JOIN messages m ON m.id = o.messageId " +
            "WHERE o.groupId = :groupId AND o.messageId IS NOT NULL AND o.state = 'read'"
    )
    fun observeReads(groupId: String): Flow<List<GroupReadRow>>

    /** Copies of control packets (rosters, invitations, answers) for [groupId], newest first. */
    @Query("SELECT * FROM group_outbox WHERE groupId = :groupId AND messageId IS NULL ORDER BY createdAt DESC")
    fun observeControlCopies(groupId: String): Flow<List<GroupOutboxEntity>>

    @Query("SELECT * FROM group_outbox WHERE state IN (:states) ORDER BY createdAt ASC LIMIT :limit")
    suspend fun getByStates(states: List<String>, limit: Int): List<GroupOutboxEntity>

    @Query("SELECT * FROM group_outbox WHERE recipientId = :recipientId AND relayId IN (:relayIds)")
    suspend fun findByRelayIds(recipientId: String, relayIds: List<String>): List<GroupOutboxEntity>

    /** The packet stays only if the copy may have to be sealed again ([keepPacket]). */
    @Query(
        "UPDATE group_outbox SET ciphertext = :ciphertext, nonce = :nonce, signature = :signature, " +
            "pqcSignature = :pqcSignature, packet = CASE WHEN :keepPacket THEN packet ELSE NULL END, " +
            "state = 'sealed', sealedAt = :now, updatedAt = :now WHERE id = :id AND state NOT IN ('delivered', 'read')",
    )
    suspend fun setSealed(id: String, ciphertext: ByteArray, nonce: ByteArray, signature: String, pqcSignature: String, keepPacket: Boolean, now: Long)

    /** The relay has it: the sealed bytes aren't needed any more. */
    @Query(
        "UPDATE group_outbox SET state = 'sent', ciphertext = NULL, nonce = NULL, signature = NULL, " +
            "pqcSignature = NULL, packet = NULL, lastError = NULL, updatedAt = :now WHERE id = :id AND state NOT IN ('delivered', 'read')",
    )
    suspend fun setSent(id: String, now: Long)

    @Query("UPDATE group_outbox SET state = :state, attempts = attempts + 1, lastError = :error, updatedAt = :now WHERE id = :id AND state NOT IN ('delivered', 'read')")
    suspend fun setFailed(id: String, state: String, error: String?, now: Long)

    /** As [setFailed], for a reason that takes the member a while (an old Sotto): not counted as a try. */
    @Query("UPDATE group_outbox SET state = :state, lastError = :error, updatedAt = :now WHERE id = :id AND state NOT IN ('delivered', 'read')")
    suspend fun setWaiting(id: String, state: String, error: String, now: Long)

    /**
     * The recipient has it ([state] delivered or read): as [setSent], also if the relay's answer
     * was lost. The others here leave such a copy alone: its receipt can overtake that answer.
     */
    @Query(
        "UPDATE group_outbox SET state = :state, ciphertext = NULL, nonce = NULL, signature = NULL, " +
            "pqcSignature = NULL, packet = NULL, lastError = NULL, updatedAt = :now WHERE id = :id",
    )
    suspend fun setArrived(id: String, state: String, now: Long)

    /**
     * A failed copy goes again: the same bytes if it was sealed. Only if it still is failed: another
     * run may have sent it meanwhile, and nothing of a sent one is kept ([setSent]).
     */
    @Query(
        "UPDATE group_outbox SET state = CASE WHEN ciphertext IS NULL THEN 'queued' ELSE 'sealed' END, updatedAt = :now " +
            "WHERE id = :id AND state = 'failed'",
    )
    suspend fun requeueFailed(id: String, now: Long)

    @Query("UPDATE group_outbox SET state = :state, updatedAt = :now WHERE id = :id AND state NOT IN ('delivered', 'read')")
    suspend fun setState(id: String, state: String, now: Long)

    @Query("DELETE FROM group_outbox WHERE groupId = :groupId")
    suspend fun deleteCopiesForGroup(groupId: String)

    @Query("DELETE FROM group_outbox WHERE messageId = :messageId")
    suspend fun deleteCopiesForMessage(messageId: String)

    /** Finished control copies older than [before] (sent ones; failed ones stay to be seen). */
    @Query("DELETE FROM group_outbox WHERE messageId IS NULL AND state IN ('sent', 'delivered', 'read', 'skipped') AND updatedAt < :before")
    suspend fun pruneControlCopies(before: Long)

    /** Copies of messages that are gone (deleted, disappeared). */
    @Query("DELETE FROM group_outbox WHERE messageId IS NOT NULL AND messageId NOT IN (SELECT id FROM messages)")
    suspend fun pruneOrphanCopies()

    // ── Reactions ─────────────────────────────────────────────────────────

    @Query(
        "SELECT r.* FROM group_reactions r INNER JOIN messages m ON m.id = r.messageId " +
            "WHERE m.conversationId = :groupId",
    )
    fun observeReactions(groupId: String): Flow<List<GroupReactionEntity>>

    @Query("SELECT * FROM group_reactions WHERE messageId = :messageId")
    suspend fun getReactions(messageId: String): List<GroupReactionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReaction(reaction: GroupReactionEntity)

    @Query("DELETE FROM group_reactions WHERE messageId = :messageId AND reactorId = :reactorId")
    suspend fun deleteReaction(messageId: String, reactorId: String)

    /** Every reaction to [messageId] (it was unsent). */
    @Query("DELETE FROM group_reactions WHERE messageId = :messageId")
    suspend fun deleteReactionsFor(messageId: String)

    @Query("DELETE FROM group_reactions WHERE messageId NOT IN (SELECT id FROM messages)")
    suspend fun pruneOrphanReactions()

    // ── Held packets ──────────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun hold(held: GroupHeldEntity)

    @Query("SELECT * FROM group_held WHERE groupId = :groupId ORDER BY receivedAt ASC")
    suspend fun getHeld(groupId: String): List<GroupHeldEntity>

    @Query("DELETE FROM group_held WHERE relayId = :relayId")
    suspend fun deleteHeld(relayId: String)

    @Query("DELETE FROM group_held WHERE groupId = :groupId")
    suspend fun deleteHeldForGroup(groupId: String)

    @Query("DELETE FROM group_held WHERE receivedAt < :before")
    suspend fun pruneHeld(before: Long)
}

/** One of our group messages: [total] members it goes to, [sent] whose copy the relay took, [delivered] whose phones have it, [seen] who read it. */
data class GroupCopyProgressRow(
    val messageId: String,
    val total: Int,
    val sent: Int,
    val delivered: Int,
    val seen: Int,
    /** Failed copies the outbox will still send by itself. */
    val retrying: Int = 0,
    /** Those of [retrying] that wait for a member to update Sotto. */
    val outdated: Int = 0,
)

/** Member [userId] read our message [messageId], written at [timestamp]. */
data class GroupReadRow(val userId: String, val messageId: String, val timestamp: Long)
