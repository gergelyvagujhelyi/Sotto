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

    override suspend fun wipeReceivedUnsent(chatId: String, messageId: String) = super.wipeReceivedUnsent(chatId, messageId)
}
