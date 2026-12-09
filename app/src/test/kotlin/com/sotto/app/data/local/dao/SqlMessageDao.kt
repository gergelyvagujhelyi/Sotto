package com.sotto.app.data.local.dao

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
    override suspend fun chatsWithExpired(now: Long) = db.query(CHATS_WITH_EXPIRED_SQL, "now" to now).map { it[0] as String }
    override suspend fun chatsWithOlderThan(beforeTimestamp: Long) =
        db.query(CHATS_WITH_OLDER_THAN_SQL, "beforeTimestamp" to beforeTimestamp).map { it[0] as String }
    override suspend fun clearLinesWithoutMessageIn(ids: List<String>) { db.run(CLEAR_LINES_WITHOUT_MESSAGE_IN_SQL, "ids" to ids) }
    override suspend fun reactionStands(messageId: String, reactorId: String) =
        db.query(REACTION_STANDS_SQL, "messageId" to messageId, "reactorId" to reactorId).single().single() == 1L
    override suspend fun deleteExpired(now: Long) = db.run(DELETE_EXPIRED_SQL, "now" to now)
    override suspend fun deleteAllOlderThan(beforeTimestamp: Long) = db.run(DELETE_ALL_OLDER_THAN_SQL, "beforeTimestamp" to beforeTimestamp)

    // What ReceiptManager marks and asks, and what a notification lists.
    override suspend fun markIncomingSeen(conversationId: String, before: Long) {
        db.run(MARK_INCOMING_SEEN_SQL, "conversationId" to conversationId, "before" to before)
    }
    override suspend fun markIncomingReadReceiptOwed(conversationId: String, since: Long) {
        db.run(MARK_INCOMING_READ_RECEIPT_OWED_SQL, "conversationId" to conversationId, "since" to since)
    }
    override suspend fun getReceiptsOwed(conversationId: String, since: Long, limit: Int) =
        db.query(RECEIPTS_OWED_SQL, "conversationId" to conversationId, "since" to since, "limit" to limit).map { it[0] as String }
    override suspend fun getGroupReceiptsOwed(groupId: String, since: Long, limit: Int) =
        db.query(GROUP_RECEIPTS_OWED_SQL, "groupId" to groupId, "since" to since, "limit" to limit)
            .map { OwedGroupReceipt(it[0] as String, it[1] as String, it[2] as String?) }
    override suspend fun receiptsSent(ids: List<String>) { db.run(RECEIPTS_SENT_SQL, "ids" to ids) }
    override suspend fun dropOwedReceipts() { db.run(DROP_OWED_RECEIPTS_SQL) }
    override suspend fun getUnseenIncomingTexts(conversationId: String, limit: Int) =
        db.query(UNSEEN_INCOMING_TEXTS_SQL, "conversationId" to conversationId, "limit" to limit)
            .map { UnseenText(it[0] as String, it[1] as Long, it[2] as String?, it[3] as String?, it[4] as String?, (it[5] as Long).toInt()) }
    override suspend fun unreadToNotify(id: String) = count(UNREAD_TO_NOTIFY_SQL, "id" to id)

    override suspend fun wipeReceivedUnsent(chatId: String, messageId: String) = super.wipeReceivedUnsent(chatId, messageId)
    override suspend fun sweepExpired(now: Long) = super.sweepExpired(now)
    override suspend fun sweepOlderThan(beforeTimestamp: Long) = super.sweepOlderThan(beforeTimestamp)
}
