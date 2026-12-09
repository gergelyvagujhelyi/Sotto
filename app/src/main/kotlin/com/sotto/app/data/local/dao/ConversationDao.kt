package com.sotto.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.sotto.app.data.local.entity.ConversationEntity
import kotlinx.coroutines.flow.Flow

/** In a constant for UnreadSqlTest, which runs it on SQLite. */
internal const val CAP_UNREAD_TO_UNSEEN_SQL =
    "UPDATE conversations SET unreadCount = MIN(unreadCount, (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = :conversationId AND isOutgoing = 0 AND state = 'DELIVERED')) WHERE id = :conversationId"

/** Chats whose count is higher than their received messages not marked seen. Only chats that count something are looked into. */
internal const val CHATS_COUNTING_TOO_MANY_SQL =
    "SELECT id FROM conversations WHERE CASE WHEN unreadCount > 0 THEN unreadCount > (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = conversations.id AND isOutgoing = 0 AND state = 'DELIVERED') ELSE 0 END"

internal const val CAP_UNREAD_TO_UNSEEN_IN_SQL =
    "UPDATE conversations SET unreadCount = MIN(unreadCount, (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = conversations.id AND isOutgoing = 0 AND state = 'DELIVERED')) WHERE id IN (:ids)"

/**
 * [ConversationDao.updatePreview]; in a constant for SweepSqlTest. A message counted is one more
 * unread, but never more than the received messages not marked seen: a message is stored a few
 * steps before it is counted, and a sweep in between can take it for one the chat counts already
 * and delete that one without lowering the count (#115). A count that is higher already isn't
 * lowered here: that is the sweep's to do ([ConversationDao.lowerCountsLeftTooHigh]), with the
 * chat's notification. unreadDelta is 0 (a line that counts nothing) or 1.
 */
internal const val UPDATE_PREVIEW_SQL =
    "UPDATE conversations SET lastMessagePreview = :preview, lastMessageTimestamp = :timestamp, " +
        "unreadCount = CASE WHEN :unreadDelta > 0 THEN MAX(unreadCount, MIN(unreadCount + :unreadDelta, (SELECT COUNT(*) FROM messages " +
        "WHERE messages.conversationId = :conversationId AND isOutgoing = 0 AND state = 'DELIVERED'))) " +
        "ELSE unreadCount + :unreadDelta END WHERE id = :conversationId"

/**
 * [ConversationDao.updatePreviewIfLatest]'s update: only over a line that isn't later, or over an
 * empty one (the sweep empties the line of a message it deleted and leaves its time).
 */
internal const val UPDATE_PREVIEW_IF_LATEST_SQL =
    "UPDATE conversations SET lastMessagePreview = :preview, lastMessageTimestamp = :timestamp " +
        "WHERE id = :conversationId AND (lastMessageTimestamp IS NULL OR lastMessagePreview IS NULL " +
        "OR lastMessageTimestamp <= :timestamp)"

@Dao
interface ConversationDao {

    @Query("SELECT * FROM conversations WHERE isApproved = 1 ORDER BY lastMessageTimestamp DESC")
    fun getAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE isApproved = 0 ORDER BY lastMessageTimestamp DESC")
    fun getMessageRequests(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun getById(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun getByIdOnce(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE contactId = :contactId LIMIT 1")
    suspend fun getByContactId(contactId: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(conversation: ConversationEntity)

    /**
     * Create [conversation] unless one for its contact exists, and return the id of
     * the contact's conversation either way. REPLACE would delete a conversation
     * another path created a moment earlier (contactId is unique), orphaning the
     * messages already stored under it.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(conversation: ConversationEntity): Long

    @androidx.room.Transaction
    suspend fun getOrInsert(conversation: ConversationEntity): String {
        insertIfAbsent(conversation)
        return getByContactId(conversation.contactId)?.id ?: conversation.id
    }

    /**
     * Update only the preview columns. Rewriting the whole row (read, copy, REPLACE)
     * dropped flags it didn't copy and undid changes made in between (approve, reset).
     */
    @Query(UPDATE_PREVIEW_SQL)
    suspend fun updatePreview(conversationId: String, preview: String, timestamp: Long, unreadDelta: Int)

    /** The preview line, for something that happened at [timestamp]: only if nothing later is the chat's line. Counts nothing. */
    @Query(UPDATE_PREVIEW_IF_LATEST_SQL)
    suspend fun updatePreviewIfLatest(conversationId: String, preview: String, timestamp: Long)

    @Query("UPDATE conversations SET isApproved = 1 WHERE id = :conversationId")
    suspend fun approve(conversationId: String)

    @Query("UPDATE conversations SET unreadCount = 0 WHERE id = :conversationId")
    suspend fun clearUnread(conversationId: String)

    /**
     * The count is no more than the received messages that aren't marked seen. After an unread
     * message was unsent ([MessageDao.wipeReceivedUnsent] took it off the count): a count that
     * was left too high is put right here. It isn't a way to count one fewer: messages read
     * while no receipt could go out aren't marked seen either, and with those the count stays.
     */
    @Query(CAP_UNREAD_TO_UNSEEN_SQL)
    suspend fun capUnreadToUnseen(conversationId: String)

    @Query(CHATS_COUNTING_TOO_MANY_SQL)
    suspend fun chatsCountingTooMany(): List<String>

    /** [capUnreadToUnseen] for the chats [ids]. */
    @Query(CAP_UNREAD_TO_UNSEEN_IN_SQL)
    suspend fun capUnreadToUnseenIn(ids: List<String>)

    /**
     * [capUnreadToUnseen] for every chat whose count is higher than that, and those chats: their
     * notifications still give the old number. Only a received message that isn't marked seen is
     * ever counted (a request's "Wants to connect" isn't, since 0.7.49), so a higher count is one
     * left behind: by a version before 0.7.49, which kept an unread message that disappeared in
     * the count until the chat was opened, or, before [UPDATE_PREVIEW_SQL] stopped it, by a message
     * stored as another one's time ran out.
     * It never raises a count, and touches no row that is right.
     */
    @androidx.room.Transaction
    suspend fun lowerCountsLeftTooHigh(): List<String> {
        val ids = chatsCountingTooMany()
        // SQLite takes so many values in one statement; there are rarely more than a few.
        ids.chunked(500).forEach { capUnreadToUnseenIn(it) }
        return ids
    }

    @Query("UPDATE conversations SET needsSessionReset = :needsReset WHERE contactId = :contactId")
    suspend fun setNeedsSessionReset(contactId: String, needsReset: Boolean)

    @Query("UPDATE conversations SET peerDeleted = :deleted WHERE contactId = :contactId")
    suspend fun setPeerDeleted(contactId: String, deleted: Boolean)

    /** Keep the conversation's copy of the contact's name in step with the contact. */
    @Query("UPDATE conversations SET contactDisplayName = :name WHERE contactId = :contactId")
    suspend fun setContactDisplayName(contactId: String, name: String)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM conversations")
    suspend fun deleteAll()
}
