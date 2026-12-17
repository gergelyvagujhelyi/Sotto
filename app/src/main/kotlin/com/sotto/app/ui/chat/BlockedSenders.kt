package com.sotto.app.ui.chat

import com.sotto.app.domain.repository.ConversationRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The ids of everyone the user blocked. */
internal fun ConversationRepository.blockedIds(): Flow<Set<String>> =
    getBlockedUsers().map { list -> list.mapTo(HashSet()) { it.userId } }

/** Whether a small GIF from [senderId] comes down by itself: not a blocked person's, nor while ([blockedIds] null) that isn't known yet. */
internal fun fetchesGifsOf(senderId: String, blockedIds: Set<String>?): Boolean = blockedIds != null && senderId !in blockedIds
