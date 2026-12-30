package com.sotto.app.data.repository

import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.domain.model.Conversation
import com.sotto.app.domain.repository.ConversationRepository
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ConversationRepositoryImpl @Inject constructor(
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val contactDao: com.sotto.app.data.local.dao.ContactDao,
    private val notificationManager: dagger.Lazy<com.sotto.app.notification.ChatNotificationManager>,
    private val blockedUserDao: com.sotto.app.data.local.dao.BlockedUserDao,
    /** Clears an opened chat's count in one step with its messages being counted (#119). */
    private val messages: dagger.Lazy<com.sotto.app.domain.repository.MessageRepository>,
    /** Accepting a request, deleting, rejecting or blocking, and a received message take turns (#112, #154). */
    private val arrivals: ArrivalTurn,
    private val owedNames: OwedNames,
    private val groupDao: com.sotto.app.data.local.dao.GroupDao,
) : ConversationRepository {

    override fun getConversations(): Flow<List<Conversation>> {
        return conversationDao.getAll().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    override fun getMessageRequests(): Flow<List<Conversation>> {
        return conversationDao.getMessageRequests().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    override fun getConversation(conversationId: String): Flow<Conversation?> {
        return conversationDao.getById(conversationId).map { it?.toDomain() }
    }

    override suspend fun getOrCreateConversation(contactId: String): String {
        // The user starts a chat with them: a group member known only through a group becomes a contact.
        contactDao.clearGroupOnly(contactId)
        val existing = conversationDao.getByContactId(contactId)
        if (existing != null) {
            // Auto-approve if user explicitly adds this contact
            if (!existing.isApproved) accept(existing.id)
            messages.get().showOwedKeyChange(contactId)
            return existing.id
        }

        val id = UUID.randomUUID().toString()
        val actualId = insertAccepted(contactId, id)
        messages.get().showOwedKeyChange(contactId)
        // Another path (an incoming message request) created it first: the user
        // added this contact, so approve it as above.
        if (actualId != id) accept(actualId)
        return actualId
    }

    /** Makes an accepted chat with [contactId] under [id]; returns the one that is there if another path was first. */
    private suspend fun insertAccepted(contactId: String, id: String = UUID.randomUUID().toString()): String =
        conversationDao.getOrInsert(
            ConversationEntity(
                id = id,
                contactId = contactId,
                // The contact may already have a name (a nickname, or the one they sent).
                contactDisplayName = contactDao.getByUserId(contactId)?.displayName ?: contactId.take(8),
                lastMessagePreview = null,
                lastMessageTimestamp = null,
                unreadCount = 0,
                isEncrypted = true,
                isApproved = true,
            )
        )

    override suspend fun hasChat(contactId: String): Boolean = conversationDao.getByContactId(contactId) != null

    // Looked at and accepted in one turn: a Reject comes before it and is seen, or after it and holds.
    override suspend fun acceptByCalling(contactId: String, hadChat: Boolean): Boolean {
        val accepted = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            arrivals.take take@{
                if (isChosen(contactId) || blockedUserDao.isBlocked(contactId)) return@take false
                val chat = conversationDao.getByContactId(contactId)
                // Gone with the contact, or a group's member kept for the group only: rejected or
                // removed. A deleted chat leaves the contact: the call makes it anew.
                if (chat == null && hadChat && contactDao.getByUserId(contactId)?.groupOnly != false) return@take false
                contactDao.clearGroupOnly(contactId)
                acceptInTurn(chat?.id ?: insertAccepted(contactId))
                true
            }
        }
        if (accepted) messages.get().showOwedKeyChange(contactId)
        return accepted
    }

    override suspend fun approveConversation(conversationId: String) = accept(conversationId)

    /** The user accepted this request: with Accept, or by adding the person themselves. */
    private suspend fun accept(conversationId: String) {
        // In one turn with messages being received (ArrivalTurn): one decided on as a request's
        // isn't stored after Accept, one stored but not counted yet isn't capped away and then
        // counted on top, and none is counted or notified between asking whether there is anything
        // to read and taking the notification away. Once begun it is done whole, also if its
        // caller goes meanwhile.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { arrivals.take { acceptInTurn(conversationId) } }
        // A caller that was stopped is stopped here, as it would be at its next step.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
    }

    /** [accept], in a turn. */
    private suspend fun acceptInTurn(conversationId: String) {
        val chat = conversationDao.getByIdOnce(conversationId)
        conversationDao.approve(conversationId)
        chat ?: return
        // Accepting their request makes a group member known only through a group a contact.
        contactDao.clearGroupOnly(chat.contactId)
        // It was no request (a chat made as accepted a moment ago): nothing of one to settle.
        if (chat.isApproved) return
        // Unread is what they wrote. A request from before 0.7.49 counted its "Wants to connect"
        // too; every sweep lowers that, and this puts it right for one accepted before a sweep ran.
        conversationDao.capUnreadToUnseen(conversationId)
        // Whatever becomes of the notification, the request is accepted: no failure here is
        // passed on to the caller, which has the user's name still to send. A cancellation
        // too: nothing cancels this turn (NonCancellable), so one can only be a step's own
        // (a timeout within it). Passed on, it stopped a caller that wasn't stopped, and the
        // name wasn't sent. [accept] stops a caller that was stopped.
        try {
            // "Tried to call you" is answered too; left, the next missed call would count on from it.
            notificationManager.get().cancelMissedCalls(chat.contactId)
        } catch (_: Exception) {
        }
        try {
            settleRequestNotification(chat)
        } catch (_: Exception) {
        }
    }

    /**
     * An accepted request's notification. With nothing of theirs to read it only said that they
     * want to connect, and accepting answers that: it goes. With unread messages it stays, as it
     * lists them.
     */
    private suspend fun settleRequestNotification(chat: ConversationEntity) {
        val notifications = notificationManager.get()
        // None in the shade (accepted in the open chat, or swiped away): nothing to take away,
        // and nothing to put back below. One posted a moment ago counts, though Android may not list it yet.
        if (!notifications.showsOrJustPosted(chat.id)) return
        // What a notification lists: their messages that the chat counts as unread. None comes
        // between this and the cancel: a received message waits for Accept's turn ([accept]).
        if (messageDao.unreadToNotify(chat.id) > 0) return
        notifications.cancelNotification(chat.id)
    }

    override suspend fun clearUnread(conversationId: String) {
        // Whole, also when the chat screen goes (Back) while the clear waits for its turn. The
        // same dispatcher: it still asks for that turn before it suspends.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            messages.get().clearOpenedChatUnread(conversationId)
            // The user is looking at the chat: its notifications are seen, the missed-call one too
            // (the chat shows those calls), so the next missed call counts from one.
            val contactId = conversationDao.getByIdOnce(conversationId)?.contactId
            notificationManager.get().cancelNotification(conversationId, contactId)
        }
    }

    /**
     * One turn against messages being received (ArrivalTurn): one is stored before all of [block],
     * and goes with the chat, or comes after it. Done whole, also when the screen that asked goes;
     * that caller is stopped after it, so it doesn't go back from a screen that is gone.
     */
    private suspend fun removing(block: suspend () -> Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { arrivals.take(block) }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
    }

    override suspend fun deleteConversation(conversationId: String) = removing { deleteChat(conversationId) }

    /** In a turn ([removing]). */
    private suspend fun deleteChat(conversationId: String) {
        val contactId = conversationDao.getByIdOnce(conversationId)?.contactId
        messageDao.deleteAllForConversation(conversationId)
        conversationDao.delete(conversationId)
        // A leftover notification would reopen the deleted chat (and let the user
        // write to a rejected stranger).
        notificationManager.get().cancelNotification(conversationId, contactId)
    }

    override suspend fun rejectMessageRequest(conversationId: String) = removing { rejectRequest(conversationId) }

    /** In a turn ([removing]). */
    private suspend fun rejectRequest(conversationId: String) {
        val conversation = conversationDao.getByIdOnce(conversationId)
        deleteChat(conversationId)
        val contactId = conversation?.contactId ?: return
        val contact = contactDao.getByUserId(contactId) ?: return
        if (contact.verified) return
        if (groupDao.sharesActiveGroup(contactId)) {
            // A group's member stays stored, for the group only: without their keys, the user's
            // messages there no longer reach them. They're in no contacts list.
            contactDao.setGroupOnly(contactId)
            owedNames.remove(contactId)
        } else {
            // Otherwise the stranger stays in the contacts list and keeps receiving
            // our key-rotation / account-deleted notices.
            contactDao.delete(contactId)
            messages.get().forgetOwedKeyChange(contactId)
            owedNames.remove(contactId)
            // Keep the ratchet session. Deleting it kept its session tag as "seen"
            // (replay protection) while the sender, who never got a reply, keeps
            // sending on that same session: every later message was then dropped
            // as a replay, so rejecting silently blocked them for good (and
            // unblocking couldn't undo it). A key change is still caught: the
            // session record is bound to their identity key.
        }
    }

    override suspend fun removeContact(userId: String) = removing {
        conversationDao.getByContactId(userId)?.let { deleteChat(it.id) }
        // As in rejectMessageRequest: the contact goes, the ratchet session stays.
        contactDao.delete(userId)
        messages.get().forgetOwedKeyChange(userId)
        owedNames.remove(userId)
    }

    override suspend fun blockUser(userId: String, displayName: String) = removing block@{
        blockedUserDao.block(
            com.sotto.app.data.local.entity.BlockedUserEntity(
                userId = userId,
                displayName = displayName,
                blockedAt = System.currentTimeMillis(),
            )
        )
        val conversation = conversationDao.getByContactId(userId) ?: return@block
        if (!conversation.isApproved) rejectRequest(conversation.id)
    }

    override suspend fun unblockUser(userId: String) {
        blockedUserDao.unblock(userId)
    }

    override fun observeBlocked(userId: String): Flow<Boolean> = blockedUserDao.observeIsBlocked(userId)

    override suspend fun isChosen(userId: String): Boolean {
        val contact = contactDao.getByUserId(userId) ?: return false
        if (contact.groupOnly || blockedUserDao.isBlocked(userId)) return false
        return contact.verified || conversationDao.getByContactId(userId)?.isApproved == true
    }

    override fun getBlockedUsers(): Flow<List<com.sotto.app.domain.model.BlockedUser>> =
        blockedUserDao.getAll().map { list ->
            list.map { com.sotto.app.domain.model.BlockedUser(it.userId, it.displayName) }
        }
}

private fun ConversationEntity.toDomain(): Conversation {
    return Conversation(
        id = id,
        contactId = contactId,
        contactDisplayName = contactDisplayName,
        lastMessagePreview = lastMessagePreview,
        lastMessageTimestamp = lastMessageTimestamp?.let { Instant.fromEpochMilliseconds(it) },
        unreadCount = unreadCount,
        isEncrypted = isEncrypted,
        isApproved = isApproved,
        needsSessionReset = needsSessionReset,
        peerDeleted = peerDeleted,
    )
}
