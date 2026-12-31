package com.sotto.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.sotto.app.data.local.entity.PendingUnsendEntity
import com.sotto.app.data.local.entity.MessageEntity
import kotlinx.coroutines.flow.Flow

/** A received message's text and time, for its chat's notification. */
data class UnseenText(
    val text: String, val timestamp: Long, val mediaKind: String? = null, val mediaName: String? = null,
    /** Its album, for a photo sent in one: the notification lists the album as one line. */
    val albumId: String? = null,
    val albumIndex: Int = 0,
)


/** A received group message whose read receipt is owed: whose it is, and the relay's id for our copy (which the receipt names). */
data class OwedGroupReceipt(val id: String, val senderId: String, val relayId: String?)

/** A received group message for a notification: who wrote it, and what. */
data class UnseenGroupText(
    val senderId: String, val text: String, val timestamp: Long, val mediaKind: String? = null, val mediaName: String? = null,
    val albumId: String? = null,
    val albumIndex: Int = 0,
)

// The SQL of the queries that say what is unread, in constants: a unit test runs these very
// strings on SQLite (UnreadSqlTest, SweepSqlTest, ReadReceiptSqlTest), which it can't do with
// Room's own code.
//
// A received message is 'DELIVERED' until it is read, and 'SEEN' from then on, with or without a
// connection: the read receipt it may still owe is a column of its own (receiptOwed,
// ReceiptManager). A chat's unread messages are still the last to arrive that aren't marked
// seen, as many as it counts: a message that came while the chat was open isn't counted, and one
// that came just as it was being closed may not have been marked seen.

internal const val UNSEEN_INCOMING_TEXTS_SQL =
    "SELECT text, timestamp, mediaKind, mediaName, albumId, albumIndex FROM (SELECT rowid AS seq, plaintext AS text, timestamp, mediaKind, mediaName, albumId, albumIndex FROM messages " +
        "WHERE conversationId = :conversationId AND isOutgoing = 0 AND state = 'DELIVERED' " +
        "ORDER BY rowid DESC " +
        "LIMIT MAX(MIN(:limit, COALESCE((SELECT unreadCount FROM conversations WHERE id = :conversationId), 0)), 0)) ORDER BY seq ASC"

internal const val UNSEEN_GROUP_TEXTS_SQL =
    "SELECT senderId, plaintext AS text, timestamp, mediaKind, mediaName, albumId, albumIndex FROM (SELECT *, rowid AS seq FROM messages " +
        "WHERE conversationId = :groupId AND isOutgoing = 0 AND state = 'DELIVERED' ORDER BY rowid DESC " +
        "LIMIT MAX(MIN(:limit, COALESCE((SELECT unreadCount FROM groups WHERE id = :groupId), 0)), 0)) " +
        "ORDER BY seq ASC"

internal const val UNREAD_TO_NOTIFY_SQL =
    "SELECT MIN(COALESCE((SELECT unreadCount FROM conversations WHERE id = :id), " +
        "(SELECT unreadCount FROM groups WHERE id = :id), 0), " +
        "(SELECT COUNT(*) FROM messages WHERE conversationId = :id AND isOutgoing = 0 AND state = 'DELIVERED'))"

internal const val COUNTS_AS_UNREAD_SQL =
    "SELECT EXISTS (SELECT 1 FROM (SELECT id FROM messages WHERE conversationId = :chatId AND isOutgoing = 0 " +
        "AND state = 'DELIVERED' ORDER BY rowid DESC LIMIT MAX(COALESCE(" +
        "(SELECT unreadCount FROM conversations WHERE id = :chatId), (SELECT unreadCount FROM groups WHERE id = :chatId), 0), 0)) " +
        "WHERE id = :messageId)"

internal const val LOWER_UNREAD_SQL = "UPDATE conversations SET unreadCount = MAX(unreadCount - :by, 0) WHERE id = :conversationId"

internal const val LOWER_GROUP_UNREAD_SQL = "UPDATE groups SET unreadCount = MAX(unreadCount - :by, 0) WHERE id = :id"

internal const val WIPE_UNSENT_SQL =
    "UPDATE messages SET state = :state, receiptOwed = 0, plaintext = '', encryptedBody = X'', nonce = X'', " +
        "replyToId = NULL, replyQuote = NULL, replyToOwn = 0, myReaction = NULL, theirReaction = NULL, " +
        "mediaKind = NULL, mediaMime = NULL, mediaKey = NULL, mediaDurationMs = 0, mediaWidth = 0, mediaHeight = 0, " +
        "mediaName = NULL, mediaSize = 0, mediaState = NULL, attachmentId = NULL, hdKey = NULL, thumbnail = NULL " +
        "WHERE id = :messageId"

internal const val DELETE_ALL_OLDER_THAN_SQL = "DELETE FROM messages WHERE timestamp < :beforeTimestamp"

internal const val DELETE_EXPIRED_SQL = "DELETE FROM messages WHERE expiresAt IS NOT NULL AND expiresAt < :now"

internal const val CHATS_WITH_EXPIRED_SQL =
    "SELECT DISTINCT conversationId FROM messages WHERE expiresAt IS NOT NULL AND expiresAt < :now"

internal const val CHATS_WITH_OLDER_THAN_SQL = "SELECT DISTINCT conversationId FROM messages WHERE timestamp < :beforeTimestamp"

// Exactly the line's message: every line is set with its message's own time. ("Any message at
// least as new" kept the line of a deleted message when a newer one existed, e.g. after a
// message delivered late.)
internal const val CLEAR_LINES_WITHOUT_MESSAGE_IN_SQL =
    "UPDATE conversations SET lastMessagePreview = NULL " +
        "WHERE id IN (:ids) AND lastMessagePreview IS NOT NULL AND NOT EXISTS (" +
        "SELECT 1 FROM messages WHERE messages.conversationId = conversations.id " +
        "AND messages.timestamp = conversations.lastMessageTimestamp)"

// A 1:1 chat's reaction is on the message (only the contact's: which emoji isn't asked, as a
// changed one posts a notification of its own); a group's in group_reactions, by member.
// Unsending a message takes its reactions off, and deleting it takes the row (and the group's
// are pruned).
internal const val REACTION_STANDS_SQL =
    "SELECT EXISTS (SELECT 1 FROM messages WHERE id = :messageId AND groupId IS NULL AND theirReaction IS NOT NULL) " +
        "OR EXISTS (SELECT 1 FROM group_reactions r INNER JOIN messages m ON m.id = r.messageId " +
        "WHERE r.messageId = :messageId AND r.reactorId = :reactorId)"

internal const val CHATS_COUNTING_UNREAD_SQL =
    "SELECT id, unreadCount AS unread FROM conversations WHERE unreadCount > 0 " +
        "UNION ALL SELECT id, unreadCount AS unread FROM groups WHERE unreadCount > 0"

internal const val UNREAD_EXPIRED_SQL =
    "SELECT COUNT(*) FROM (SELECT expiresAt FROM messages WHERE conversationId = :chatId AND isOutgoing = 0 " +
        "AND state = 'DELIVERED' ORDER BY rowid DESC LIMIT MAX(:unread, 0)) WHERE expiresAt IS NOT NULL AND expiresAt < :now"

internal const val UNREAD_OLDER_THAN_SQL =
    "SELECT COUNT(*) FROM (SELECT timestamp FROM messages WHERE conversationId = :chatId AND isOutgoing = 0 " +
        "AND state = 'DELIVERED' ORDER BY rowid DESC LIMIT MAX(:unread, 0)) WHERE timestamp < :beforeTimestamp"

/**
 * The received messages of a chat or group older than [before]: marked seen, and no receipt owed
 * any more (one that was owed is dropped). Not a message unsent, or of another state.
 */
internal const val MARK_INCOMING_SEEN_SQL =
    "UPDATE messages SET state = CASE WHEN state = 'DELIVERED' THEN 'SEEN' ELSE state END, receiptOwed = 0 " +
        "WHERE conversationId = :conversationId AND isOutgoing = 0 AND (state = 'DELIVERED' OR receiptOwed = 1) " +
        "AND timestamp < :before"

/** The unread received messages of a chat or group since [since]: marked seen, their read receipt owed. */
internal const val MARK_INCOMING_READ_RECEIPT_OWED_SQL =
    "UPDATE messages SET state = 'SEEN', receiptOwed = 1 " +
        "WHERE conversationId = :conversationId AND isOutgoing = 0 AND state = 'DELIVERED' AND timestamp >= :since"

internal const val RECEIPTS_OWED_SQL =
    "SELECT id FROM messages WHERE conversationId = :conversationId AND isOutgoing = 0 " +
        "AND state = 'SEEN' AND receiptOwed = 1 AND timestamp >= :since ORDER BY timestamp DESC LIMIT :limit"

internal const val GROUP_RECEIPTS_OWED_SQL =
    "SELECT id, senderId, relayId FROM messages WHERE conversationId = :groupId " +
        "AND isOutgoing = 0 AND state = 'SEEN' AND receiptOwed = 1 AND timestamp >= :since ORDER BY timestamp ASC LIMIT :limit"

internal const val RECEIPTS_SENT_SQL = "UPDATE messages SET receiptOwed = 0 WHERE id IN (:ids)"

/** A chat or group that counts unread messages, and how many. */
data class UnreadCount(val id: String, val unread: Int)

/** What a sweep took: how many messages, and the chats and groups that lost unread ones. */
data class Swept(val deleted: Int, val lostUnread: List<String>)

/**
 * One sweep: what [delete] deletes, with the unread messages among it taken off the count of
 * their chat or group. [unreadGoing] says how many of a chat's unread messages [delete] takes,
 * asked before it does. An unread message is one of the last to arrive, as many as the chat
 * counts ([MessageDao.countsAsUnread]): one that came as the chat was being closed may not be
 * marked seen either, and its going changes no count and no notification.
 *
 * The chats that lose messages ([losing], asked before) lose their line in the chat list too
 * when it was one of those messages, so that no deleted message's words stay there. Only
 * theirs: a line that names no message (a request's "Wants to connect", or that of a chat
 * accepted with nothing written in it yet) has no message to find either, and stays. A group's
 * line is the group's to clear (GroupRepositoryImpl.dropLinesOfGoneMessages).
 */
private suspend fun MessageDao.sweep(
    unreadGoing: suspend (UnreadCount) -> Int,
    losing: suspend () -> List<String>,
    delete: suspend () -> Int,
): Swept {
    val losingUnread = chatsCountingUnread().mapNotNull { chat ->
        unreadGoing(chat).takeIf { it > 0 }?.let { chat.id to it }
    }
    val losingAny = losing()
    val deleted = delete()
    // The id is a chat's or a group's: the other statement finds nothing.
    losingUnread.forEach { (id, gone) ->
        lowerChatUnread(id, gone)
        lowerGroupUnread(id, gone)
    }
    // SQLite takes so many values in one statement.
    losingAny.chunked(500).forEach { clearLinesWithoutMessageIn(it) }
    return Swept(deleted, losingUnread.map { it.first })
}

@Dao
interface MessageDao {

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp ASC")
    fun getMessagesForConversation(conversationId: String): Flow<List<MessageEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(messages: List<MessageEntity>)

    // A receipt can arrive before the send result (or for a send whose response was
    // lost): SEEN is final, and a sent message that was delivered never goes back to
    // SENDING / SENT / FAILED.
    // An unsent message stays unsent (ADR-36): a late receipt or send result never brings it back.
    @Query(
        "UPDATE messages SET state = :state WHERE id = :messageId AND state NOT IN ('SEEN', 'UNSENDING', 'UNSENT') " +
            "AND NOT (isOutgoing = 1 AND state = 'DELIVERED' AND :state IN ('SENDING', 'SENT', 'FAILED'))"
    )
    suspend fun updateState(messageId: String, state: String)

    /** Received messages of a chat or group older than [before]: seen, without a read receipt (one owed is dropped). */
    @Query(MARK_INCOMING_SEEN_SQL)
    suspend fun markIncomingSeen(conversationId: String, before: Long)

    /** Unread received messages of a chat or group since [since]: seen now, their read receipt owed until it goes out. */
    @Query(MARK_INCOMING_READ_RECEIPT_OWED_SQL)
    suspend fun markIncomingReadReceiptOwed(conversationId: String, since: Long)

    /** Received messages of a chat read since [since] whose read receipt hasn't gone out, newest first. */
    @Query(RECEIPTS_OWED_SQL)
    suspend fun getReceiptsOwed(conversationId: String, since: Long, limit: Int): List<String>

    /** The read receipts of these received messages went out (or none is to go): nothing owed. At most 500 ids. */
    @Query(RECEIPTS_SENT_SQL)
    suspend fun receiptsSent(ids: List<String>)

    /**
     * The received messages of a conversation that the user hasn't read, in the order they
     * arrived: what its notification lists, the last to arrive last, as the line it shows folded
     * (by the relay's time, one that was held back and came late was listed above the one before
     * it, and the line was that one). They are the last to have arrived, as many as the chat list counts as
     * unread, and no more than [limit]. Not every 'DELIVERED' one: one that came as the chat was
     * being closed wasn't counted, and may not have been marked seen.
     *
     * Last to arrive is by rowid, not by the relay's time: a message that was held back reaches
     * the table late with an early time. A received message is stored once and never stored
     * again, so its rowid is its place in the order of arrival.
     */
    @Query(UNSEEN_INCOMING_TEXTS_SQL)
    suspend fun getUnseenIncomingTexts(conversationId: String, limit: Int): List<UnseenText>

    /**
     * How many unread messages the notification of a conversation or a group speaks of: what the
     * chat list counts as unread, and no more than there are messages for it (a count left by a
     * version before 0.7.49 can hold a "Wants to connect" line, which is no message, until a
     * sweep lowers it).
     */
    @Query(UNREAD_TO_NOTIFY_SQL)
    suspend fun unreadToNotify(id: String): Int

    /**
     * Whether the received message [messageId] is one of the messages that its chat or group
     * [chatId] counts as unread: one of the last to arrive that aren't marked seen, as many as
     * its unread count ([getUnseenIncomingTexts]). Not every message that isn't marked seen is:
     * one that came while the chat was open isn't counted.
     */
    @Query(COUNTS_AS_UNREAD_SQL)
    suspend fun countsAsUnread(chatId: String, messageId: String): Boolean

    /** [by] fewer unread messages in a chat, and never fewer than none. */
    @Query(LOWER_UNREAD_SQL)
    suspend fun lowerChatUnread(conversationId: String, by: Int)

    /** [by] fewer unread messages in a group, and never fewer than none. */
    @Query(LOWER_GROUP_UNREAD_SQL)
    suspend fun lowerGroupUnread(id: String, by: Int)

    /**
     * A received message was unsent by its sender: it is emptied ([wipeUnsent]), and its chat or
     * group [chatId] counts one unread message fewer if it was one of those it counts
     * ([countsAsUnread]). One step of the database: with the asking and the counting apart, a
     * message that disappeared in between (its time ran out) came off the count twice.
     * Returns whether it was counted.
     */
    @Transaction
    suspend fun wipeReceivedUnsent(chatId: String, messageId: String): Boolean {
        // Asked while it still has its state: emptied, it never counts.
        val counted = countsAsUnread(chatId, messageId)
        val emptied = wipeUnsent(messageId, "UNSENT") > 0
        if (!counted || !emptied) return false
        // The id is a chat's or a group's: the other statement finds nothing.
        lowerChatUnread(chatId, 1)
        lowerGroupUnread(chatId, 1)
        return true
    }

    /** A group's received messages read since [since] whose read receipt hasn't gone out, oldest first. */
    @Query(GROUP_RECEIPTS_OWED_SQL)
    suspend fun getGroupReceiptsOwed(groupId: String, since: Long, limit: Int): List<OwedGroupReceipt>

    /**
     * The received group messages that the user hasn't read, in the order they arrived, with their senders:
     * the last to have arrived, as many as the group counts as unread, and no more than [limit]
     * ([getUnseenIncomingTexts]).
     */
    @Query(UNSEEN_GROUP_TEXTS_SQL)
    suspend fun getUnseenGroupTexts(groupId: String, limit: Int): List<UnseenGroupText>

    /**
     * The photos of [senderId]'s album [albumId] in a chat, unsent ones too (they keep their
     * album), in the album's order. A bound against a faulty or hostile sender: an album is at
     * most MAX_ALBUM photos, shown and unsent ones apart (AlbumNow).
     */
    @Query(
        "SELECT * FROM messages WHERE conversationId = :conversationId AND albumId = :albumId " +
            "AND senderId = :senderId ORDER BY albumIndex ASC, timestamp ASC LIMIT 100"
    )
    suspend fun getAlbumRows(conversationId: String, albumId: String, senderId: String): List<MessageEntity>

    /** Cheap trigger for marking a visible chat read. */
    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId AND isOutgoing = 0 AND state = 'DELIVERED'")
    fun observeUnseenIncomingCount(conversationId: String): Flow<Int>

    /** Our recent sent messages to [recipientId] not yet shown as read. */
    @Query(
        "SELECT id FROM messages WHERE recipientId = :recipientId AND isOutgoing = 1 " +
            "AND state IN ('SENDING', 'SENT', 'DELIVERED', 'FAILED') AND timestamp >= :since"
    )
    suspend fun getUnreadOutgoingIds(recipientId: String, since: Long): List<String>

    @Query("UPDATE messages SET state = 'SEEN' WHERE id IN (:ids) AND state NOT IN ('UNSENDING', 'UNSENT')")
    suspend fun markSeen(ids: List<String>)

    /** Our recent sent messages to [recipientId] that no delivery (or read) receipt has covered. */
    @Query(
        "SELECT id FROM messages WHERE recipientId = :recipientId AND isOutgoing = 1 " +
            "AND state IN ('SENDING', 'SENT', 'FAILED') AND timestamp >= :since"
    )
    suspend fun getUndeliveredOutgoingIds(recipientId: String, since: Long): List<String>

    /** The relay says these sent messages reached the recipient's phone (never undoes SEEN). */
    @Query("UPDATE messages SET state = 'DELIVERED' WHERE id IN (:ids) AND isOutgoing = 1 AND state IN ('SENDING', 'SENT', 'FAILED')")
    suspend fun markDelivered(ids: List<String>)

    @Query(
        "UPDATE messages SET state = CASE WHEN state = 'SEEN' OR (isOutgoing = 1 AND state = 'DELIVERED') " +
            "THEN state ELSE :state END, " +
            "timestamp = :timestamp WHERE id = :messageId AND state NOT IN ('UNSENDING', 'UNSENT')"
    )
    suspend fun updateStateAndTimestamp(messageId: String, state: String, timestamp: Long)

    /** The user's own messages in a chat, newest first: to find the one a reply names by its relay id. */
    @Query("SELECT id FROM messages WHERE conversationId = :conversationId AND isOutgoing = 1 ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getOutgoingIds(conversationId: String, limit: Int): List<String>

    @Query("UPDATE messages SET myReaction = :emoji WHERE id = :messageId")
    suspend fun setMyReaction(messageId: String, emoji: String?)

    @Query("UPDATE messages SET theirReaction = :emoji WHERE id = :messageId")
    suspend fun setTheirReaction(messageId: String, emoji: String?)

    @Query("SELECT * FROM messages WHERE id = :messageId")
    suspend fun getById(messageId: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE state = 'FAILED'")
    suspend fun getFailedMessages(): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE state = 'SENDING'")
    suspend fun getSendingMessages(): List<MessageEntity>

    /** Our messages written since [since] still being sent: Settings > Diagnostics. */
    @Query("SELECT COUNT(*) FROM messages WHERE isOutgoing = 1 AND state = 'SENDING' AND timestamp >= :since")
    suspend fun countSendingSince(since: Long): Int

    /**
     * Our group messages (not still sending) with a copy the outbox will try again by itself
     * (AutoResend.copyDue): Settings > Diagnostics.
     */
    @Query(
        "SELECT COUNT(DISTINCT o.messageId) FROM group_outbox o JOIN messages m ON m.id = o.messageId " +
            "WHERE o.state = 'failed' AND o.attempts < :maxAttempts AND (o.lastError IS NULL OR o.lastError != 'keys') " +
            "AND o.createdAt >= :since AND m.state != 'SENDING'"
    )
    suspend fun countGroupMessagesRetrying(maxAttempts: Int, since: Long): Int

    /** Our failed one-to-one messages written since [since], oldest first, so they go in order (AutoResend; files and HD photos aren't resent by themselves). */
    @Query("SELECT * FROM messages WHERE isOutgoing = 1 AND state = 'FAILED' AND groupId IS NULL AND timestamp >= :since ORDER BY timestamp")
    suspend fun getFailedOutgoingSince(since: Long): List<MessageEntity>

    /** Moves [messageId] from [from] to [to] only if it's still in [from]; 1 when it did. */
    @Query("UPDATE messages SET state = :to WHERE id = :messageId AND state = :from")
    suspend fun claimState(messageId: String, from: String, to: String): Int

    /** Our group messages still sending (a process death may have stopped them). */
    @Query("SELECT * FROM messages WHERE state = 'SENDING' AND groupId IS NOT NULL AND isOutgoing = 1")
    suspend fun getSendingGroupMessages(): List<MessageEntity>

    @Query("DELETE FROM messages WHERE id = :messageId")
    suspend fun delete(messageId: String)

    /**
     * Unsends a message (ADR-36): [state] is UNSENDING or UNSENT, and everything it said goes:
     * its text, media, file, reply, reactions and ciphertext. Its place in the chat (time,
     * sender, disappearing timer) stays, for the note that it was unsent.
     */
    @Query(WIPE_UNSENT_SQL)
    suspend fun wipeUnsent(messageId: String, state: String): Int

    /** Replies in [conversationId] quoting the unsent [messageId] no longer show its words. */
    @Query("UPDATE messages SET replyQuote = :quote WHERE conversationId = :conversationId AND replyToId = :messageId")
    suspend fun setQuotesOf(conversationId: String, messageId: String, quote: String)

    /**
     * Claims our one-to-one message [messageId] for unsending (from [from] to UNSENDING) and keeps
     * the unsend to send, in one step: false when something else changed its state first.
     */
    @Transaction
    suspend fun claimUnsend(messageId: String, from: String, recipientId: String, now: Long): Boolean {
        if (claimState(messageId, from, "UNSENDING") == 0) return false
        insertPendingUnsend(PendingUnsendEntity(messageId, recipientId, now))
        return true
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPendingUnsend(pending: PendingUnsendEntity)

    /** Our one-to-one unsends that haven't reached the relay yet, oldest first. */
    @Query("SELECT * FROM pending_unsends ORDER BY createdAt")
    suspend fun getPendingUnsends(): List<PendingUnsendEntity>

    @Query("SELECT COUNT(*) FROM pending_unsends")
    suspend fun countPendingUnsends(): Int

    @Query("DELETE FROM pending_unsends WHERE messageId = :messageId")
    suspend fun deletePendingUnsend(messageId: String)

    @Query("DELETE FROM pending_unsends")
    suspend fun deleteAllPendingUnsends()

    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND timestamp < :beforeTimestamp")
    suspend fun deleteOlderThan(conversationId: String, beforeTimestamp: Long)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteAllForConversation(conversationId: String)

    /** Message-history retention: delete every message older than [beforeTimestamp]. Unread ones still count: [sweepOlderThan]. */
    @Query(DELETE_ALL_OLDER_THAN_SQL)
    suspend fun deleteAllOlderThan(beforeTimestamp: Long): Int

    /** Every chat's and group's id: to know their notifications by their ids (ChatNotificationManager.shownUnreadCounts). */
    @Query("SELECT id FROM conversations UNION ALL SELECT id FROM groups")
    suspend fun chatIds(): List<String>

    /** When the next disappearing message is due (the earliest expiresAt), or null if none is waiting. */
    @Query("SELECT MIN(expiresAt) FROM messages WHERE expiresAt IS NOT NULL")
    fun observeNextExpiry(): Flow<Long?>

    @Query("SELECT MIN(expiresAt) FROM messages WHERE expiresAt IS NOT NULL")
    suspend fun nextExpiry(): Long?

    /** The disappearing messages whose time ran out before [now]. Unread ones still count: [sweepExpired]. */
    @Query(DELETE_EXPIRED_SQL)
    suspend fun deleteExpired(now: Long): Int

    /** The chats and groups that have a disappearing message whose time ran out before [now]. */
    @Query(CHATS_WITH_EXPIRED_SQL)
    suspend fun chatsWithExpired(now: Long): List<String>

    /** The chats and groups that have a message older than [beforeTimestamp]. */
    @Query(CHATS_WITH_OLDER_THAN_SQL)
    suspend fun chatsWithOlderThan(beforeTimestamp: Long): List<String>

    /** The chat-list lines of the chats [ids] whose message is gone (a group's id matches no chat). */
    @Query(CLEAR_LINES_WITHOUT_MESSAGE_IN_SQL)
    suspend fun clearLinesWithoutMessageIn(ids: List<String>)

    /**
     * Whether [reactorId]'s reaction to the user's message [messageId] still stands: not taken
     * back, and the message neither unsent nor deleted. A notification that shows it keeps it.
     */
    @Query(REACTION_STANDS_SQL)
    suspend fun reactionStands(messageId: String, reactorId: String): Boolean

    /** Every chat and group that counts unread messages. */
    @Query(CHATS_COUNTING_UNREAD_SQL)
    suspend fun chatsCountingUnread(): List<UnreadCount>

    /** How many of the [unread] messages that [chatId] counts as unread ([countsAsUnread]) ran out of time before [now]. */
    @Query(UNREAD_EXPIRED_SQL)
    suspend fun unreadExpiredIn(chatId: String, unread: Int, now: Long): Int

    /** How many of the [unread] messages that [chatId] counts as unread are older than [beforeTimestamp]. */
    @Query(UNREAD_OLDER_THAN_SQL)
    suspend fun unreadOlderThanIn(chatId: String, unread: Int, beforeTimestamp: Long): Int

    /**
     * Deletes the disappearing messages whose time ran out before [now]. The unread ones among
     * them come off the unread count of their chat or group in the same step, so a count never
     * names a message that is gone, whatever stops the app in between; so does the chat-list
     * line of a chat whose line was one of them. The chats and groups that lost unread messages
     * are returned: their notifications still list them.
     */
    @Transaction
    suspend fun sweepExpired(now: Long): Swept =
        sweep({ unreadExpiredIn(it.id, it.unread, now) }, { chatsWithExpired(now) }) { deleteExpired(now) }

    /** As [sweepExpired], for the history limit: every message older than [beforeTimestamp]. */
    @Transaction
    suspend fun sweepOlderThan(beforeTimestamp: Long): Swept =
        sweep({ unreadOlderThanIn(it.id, it.unread, beforeTimestamp) }, { chatsWithOlderThan(beforeTimestamp) }) { deleteAllOlderThan(beforeTimestamp) }

    /** Every message that has media on disk, for sweeping the files of deleted ones. */
    @Query("SELECT id FROM messages WHERE mediaKind IS NOT NULL")
    suspend fun getMediaMessageIds(): List<String>

    /** Every message whose file or HD copy can't be had any more. */
    @Query("SELECT id FROM messages WHERE mediaState = 'gone'")
    suspend fun getGoneFileIds(): List<String>

    @Query("UPDATE messages SET mediaKind = :kind, mediaMime = :mime, mediaKey = :key, mediaDurationMs = :durationMs, mediaWidth = :width, mediaHeight = :height WHERE id = :messageId")
    suspend fun setMedia(messageId: String, kind: String, mime: String, key: ByteArray, durationMs: Long, width: Int, height: Int)

    @Query("UPDATE messages SET hdKey = NULL, attachmentId = NULL, mediaState = NULL, mediaSize = 0, mediaDurationMs = 0 WHERE id = :messageId")
    suspend fun clearHd(messageId: String)

    /** Our files to [recipientId] that they don't have yet, as far as we know. */
    @Query(
        "SELECT id FROM messages WHERE isOutgoing = 1 AND recipientId = :recipientId AND mediaKind = 'file' " +
            "AND (mediaState IS NULL OR mediaState != 'received')"
    )
    suspend fun getOutgoingFilesNotReceived(recipientId: String): List<String>

    /** An unsent message's file is gone for good: a transfer that ends after the unsend changes nothing. */
    @Query("UPDATE messages SET mediaState = :state WHERE id = :messageId AND state NOT IN ('UNSENDING', 'UNSENT')")
    suspend fun setMediaState(messageId: String, state: String)

    /**
     * As [setMediaState], but a file the contact has already confirmed stays confirmed: an
     * upload that finishes after their late word doesn't bring it back to "sent".
     */
    @Query(
        "UPDATE messages SET mediaState = :state WHERE id = :messageId AND state NOT IN ('UNSENDING', 'UNSENT') " +
            "AND (mediaState IS NULL OR mediaState != 'received')"
    )
    suspend fun setMediaStateUnlessReceived(messageId: String, state: String)

    /**
     * Our one-to-one files whose message is out but whose file is still on its way (offered
     * directly, or going up to the store as the fallback). A background job owns each one;
     * any without one was left behind.
     */
    @Query(
        "SELECT * FROM messages WHERE isOutgoing = 1 AND groupId IS NULL AND mediaKind = 'file' " +
            "AND mediaState IN ('direct', 'uploading') AND state NOT IN ('SENDING', 'FAILED', 'UNSENDING', 'UNSENT')"
    )
    suspend fun getOutgoingFilesUnderway(): List<MessageEntity>

    /** The newest message of a chat or group, not a line about the group. */
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId AND state != 'GROUP_EVENT' ORDER BY timestamp DESC, rowid DESC LIMIT 1")
    suspend fun getLatest(conversationId: String): MessageEntity?

    @Query("UPDATE messages SET expiresAt = :expiresAt WHERE id = :messageId")
    suspend fun setExpiresAt(messageId: String, expiresAt: Long?)

    /** A video is compressed: its real size, where a guess stood, and when it disappears, which counts from now. */
    @Query("UPDATE messages SET mediaSize = :size, expiresAt = :expiresAt WHERE id = :messageId AND state NOT IN ('UNSENDING', 'UNSENT')")
    suspend fun setCompressed(messageId: String, size: Long, expiresAt: Long?)

    @Query("UPDATE messages SET attachmentId = :attachmentId WHERE id = :messageId")
    suspend fun setAttachmentId(messageId: String, attachmentId: String?)

    /** Our own sends whose file transfer a background job owns. */
    @Query("SELECT * FROM messages WHERE state = 'SENDING' AND isOutgoing = 1 AND mediaState = 'uploading'")
    suspend fun getUploadingMessages(): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE mediaState = 'downloading'")
    suspend fun getDownloadingMessages(): List<MessageEntity>

    @Query("DELETE FROM messages")
    suspend fun deleteAll()
}
