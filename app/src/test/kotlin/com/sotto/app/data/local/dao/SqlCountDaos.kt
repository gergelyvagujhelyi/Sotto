package com.sotto.app.data.local.dao

import io.mockk.mockk

/**
 * [ConversationDao]'s count corrections on a [ScratchDb]: the DAO's own SQL, and the DAO's own steps.
 * The transaction around them is Room's, which doesn't run here.
 */
internal class SqlConversationDao(private val db: ScratchDb, rest: ConversationDao = mockk()) : ConversationDao by rest {
    override suspend fun chatsCountingTooMany() = db.query(CHATS_COUNTING_TOO_MANY_SQL).map { it[0] as String }
    override suspend fun capUnreadToUnseenIn(ids: List<String>) { db.run(CAP_UNREAD_TO_UNSEEN_IN_SQL, "ids" to ids) }
    override suspend fun lowerCountsLeftTooHigh() = super.lowerCountsLeftTooHigh()
}

/** [GroupDao]'s count corrections on a [ScratchDb]. */
internal class SqlGroupDao(private val db: ScratchDb, rest: GroupDao = mockk()) : GroupDao by rest {
    override suspend fun groupsCountingTooMany() = db.query(GROUPS_COUNTING_TOO_MANY_SQL).map { it[0] as String }
    override suspend fun capUnreadToUnseenIn(ids: List<String>) { db.run(CAP_GROUP_UNREAD_TO_UNSEEN_IN_SQL, "ids" to ids) }
    override suspend fun lowerCountsLeftTooHigh() = super.lowerCountsLeftTooHigh()
}
