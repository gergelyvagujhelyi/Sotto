package com.sotto.app.domain.repository

import com.sotto.app.domain.model.Conversation
import kotlinx.coroutines.flow.Flow

interface ConversationRepository {
    fun getConversations(): Flow<List<Conversation>>
    fun getMessageRequests(): Flow<List<Conversation>>
    fun getConversation(conversationId: String): Flow<Conversation?>
    suspend fun getOrCreateConversation(contactId: String): String

    /** Whether there is a chat with [contactId], or a request of theirs. */
    suspend fun hasChat(contactId: String): Boolean

    /**
     * The user's call to [contactId] has gone out: that accepts them. True if it did; not for a
     * contact, someone blocked, or someone whose chat or request, there when the user called
     * ([hadChat]), is gone: the user rejected or removed them meanwhile.
     */
    suspend fun acceptByCalling(contactId: String, hadChat: Boolean): Boolean
    suspend fun approveConversation(conversationId: String)
    /**
     * The chat [conversationId] was opened: nothing in it is unread, and its notifications go.
     * Called as [MessageRepository.clearOpenedChatUnread] says.
     */
    suspend fun clearUnread(conversationId: String)
    suspend fun deleteConversation(conversationId: String)
    /**
     * Reject a message request: delete the conversation, and forget the sender if
     * they only became a contact by messaging us (unverified, trust-on-first-use).
     */
    suspend fun rejectMessageRequest(conversationId: String)

    /**
     * Remove [userId] from the contacts, with the chat with them (see [deleteConversation]).
     * Their ratchet session stays, as for a rejected request: if they write again, it
     * arrives as a message request instead of being dropped as a replay.
     */
    suspend fun removeContact(userId: String)

    /**
     * Block [userId]: their messages and calls are dropped from now on. A pending
     * message request from them is rejected; an existing chat keeps its history.
     */
    suspend fun blockUser(userId: String, displayName: String)
    suspend fun unblockUser(userId: String)
    fun observeBlocked(userId: String): Flow<Boolean>

    /** The user added [userId] or accepted their request, and hasn't removed or blocked them since. */
    suspend fun isChosen(userId: String): Boolean
    fun getBlockedUsers(): Flow<List<com.sotto.app.domain.model.BlockedUser>>
}
