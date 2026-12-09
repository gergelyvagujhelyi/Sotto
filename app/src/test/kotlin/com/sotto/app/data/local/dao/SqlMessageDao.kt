package com.sotto.app.data.local.dao

import com.sotto.app.data.local.entity.MessageEntity
import io.mockk.mockk

/**
 * [MessageDao] on a [ScratchDb]: every query here runs the DAO's own SQL, and what the DAO does
 * in several steps (its transactions) is the DAO's own code, not the delegate's.
 */
internal class SqlMessageDao(private val db: ScratchDb, rest: MessageDao = mockk()) : MessageDao by rest {
    private fun count(sql: String, vararg args: Pair<String, Any?>) = (db.query(sql, *args).single().single() as Long).toInt()

    override suspend fun countsAsUnread(chatId: String, messageId: String) =
        count(COUNTS_AS_UNREAD_SQL, "chatId" to chatId, "messageId" to messageId) == 1
    override suspend fun wipeUnsent(messageId: String, state: String) = db.run(WIPE_UNSENT_SQL, "messageId" to messageId, "state" to state)
    override suspend fun lowerChatUnread(conversationId: String, by: Int) { db.run(LOWER_UNREAD_SQL, "conversationId" to conversationId, "by" to by) }
    override suspend fun lowerGroupUnread(id: String, by: Int) { db.run(LOWER_GROUP_UNREAD_SQL, "id" to id, "by" to by) }

    override suspend fun chatsCountingUnread() =
        db.query(CHATS_COUNTING_UNREAD_SQL).map { UnreadCount(it[0] as String, (it[1] as Long).toInt()) }
    override suspend fun unreadExpiredIn(chatId: String, unread: Int, now: Long) =
        count(UNREAD_EXPIRED_SQL, "chatId" to chatId, "unread" to unread, "now" to now)
    override suspend fun unreadOlderThanIn(chatId: String, unread: Int, beforeTimestamp: Long) =
        count(UNREAD_OLDER_THAN_SQL, "chatId" to chatId, "unread" to unread, "beforeTimestamp" to beforeTimestamp)
    override suspend fun deleteExpired(now: Long) = db.run(DELETE_EXPIRED_SQL, "now" to now)
    override suspend fun deleteAllOlderThan(beforeTimestamp: Long) = db.run(DELETE_ALL_OLDER_THAN_SQL, "beforeTimestamp" to beforeTimestamp)

    override suspend fun insert(message: MessageEntity) = db.insert(
        "messages", "id" to message.id, "conversationId" to message.conversationId, "senderId" to message.senderId,
        "recipientId" to message.recipientId, "plaintext" to message.plaintext, "state" to message.state,
        "timestamp" to message.timestamp, "expiresAt" to message.expiresAt, "isOutgoing" to if (message.isOutgoing) 1 else 0,
    )
    override suspend fun raiseChatUnread(conversationId: String) { db.run(RAISE_UNREAD_SQL, "conversationId" to conversationId) }
    override suspend fun raiseGroupUnread(id: String) { db.run(RAISE_GROUP_UNREAD_SQL, "id" to id) }

    override suspend fun insertReceived(message: MessageEntity, countUnread: Boolean) = super.insertReceived(message, countUnread)
    override suspend fun wipeReceivedUnsent(chatId: String, messageId: String) = super.wipeReceivedUnsent(chatId, messageId)
    override suspend fun sweepExpired(now: Long) = super.sweepExpired(now)
    override suspend fun sweepOlderThan(beforeTimestamp: Long) = super.sweepOlderThan(beforeTimestamp)
}
