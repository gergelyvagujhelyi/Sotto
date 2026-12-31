package com.sotto.app.data.repository

import android.content.Context
import android.util.Base64
import com.sotto.app.R
import com.sotto.app.crypto.ContactKeyVerifier
import com.sotto.app.crypto.KeyCheck
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.SessionResetSender
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.crypto.buildMessageSigPayload
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.data.media.MediaStore
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.AckRequest
import com.sotto.app.data.remote.dto.SendMessageRequest
import com.sotto.app.domain.model.MediaKind
import com.sotto.app.domain.model.MediaPayload
import com.sotto.app.domain.model.Message
import com.sotto.app.domain.model.MessageMedia
import com.sotto.app.domain.model.MessageState
import com.sotto.app.domain.model.MissedCallPayload
import com.sotto.app.domain.model.ProfilePayload
import com.sotto.app.domain.model.ReactionPayload
import com.sotto.app.domain.model.ReplyPayload
import com.sotto.app.domain.model.ReplyRef
import com.sotto.app.domain.model.UnknownPayload
import com.sotto.app.domain.model.UnsendPayload
import com.sotto.app.domain.model.previewUiText
import com.sotto.app.domain.model.quoteText
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.DuplicateMessageException
import com.sotto.app.domain.repository.EncryptedEnvelope
import com.sotto.app.domain.repository.LostMessageException
import com.sotto.app.domain.repository.MessageRepository
import com.sotto.app.domain.repository.PeerKeys
import com.sotto.app.group.GroupPacketCodec
import com.sotto.app.notification.ChatNotificationManager
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.resolve
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MessageRepositoryImpl @Inject constructor(
    private val messageDao: MessageDao,
    private val conversationDao: ConversationDao,
    private val contactDao: ContactDao,
    private val apiService: ApiService,
    private val cryptoEngine: CryptoEngine,
    private val keyManager: KeyManager,
    private val pqcProvider: PqcProvider,
    private val sessionResetSender: SessionResetSender,
    private val notificationManager: ChatNotificationManager,
    private val keyVerifier: ContactKeyVerifier,
    private val settingsRepository: javax.inject.Provider<com.sotto.app.domain.repository.SettingsRepository>,
    private val blockedUserDao: com.sotto.app.data.local.dao.BlockedUserDao,
    private val contactNames: ContactNameStore,
    private val mediaStore: MediaStore,
    private val fileDrop: com.sotto.app.data.media.FileDrop,
    private val transfers: com.sotto.app.worker.FileTransfers,
    /** For the words this repository stores or notifies with (previews, notes), in the user's language. */
    @ApplicationContext private val context: Context,
    /** Group packets go there, before anything one-to-one happens with them (ADR-32). */
    private val groups: javax.inject.Provider<GroupRepositoryImpl>,
    /** Failed messages go again by themselves (AutoResend). */
    private val resend: com.sotto.app.worker.ResendScheduler,
    /** Tries per held message, kept across processes (see ReceiveRetries). */
    private val receiveRetries: ReceiveRetries,
    /** Messages that waited long on the relay bring back the offer to run in the background. */
    private val backgroundOffers: com.sotto.app.connection.BackgroundOfferStore,
    /** Settings > Diagnostics notes a message that took long to reach the relay. */
    private val deliveryLog: com.sotto.app.connection.DeliveryLog,
    /** A call that never rang here, told of by its caller (MissedCallPayload), goes in the call history. */
    private val calls: javax.inject.Provider<com.sotto.app.call.CallManager>,
    /** A received message and a request being accepted take turns (#112). */
    private val arrivals: ArrivalTurn,
) : MessageRepository, GroupTransport {

    override val fileProgress: kotlinx.coroutines.flow.StateFlow<Map<String, Float>> get() = fileDrop.progress

    private val peerLocks = ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    /** One reaction send at a time, so quick changes reach the contact in the order made. */
    private val reactionLock = kotlinx.coroutines.sync.Mutex()
    private val headerJson = Json { ignoreUnknownKeys = true }

    // Tries per message kept on the phone (ReceiveRetries), so a process stopped between
    // syncs still gets to the limit: decrypt failures, and syncs a message (or control
    // message) came without the post-quantum signature its sender should have.
    private fun decryptKey(id: String) = "d:$id"
    private fun pqcKey(id: String) = "p:$id"
    private fun ctrlPqcKey(id: String) = "c:$id"

    /**
     * Peers we sent a session_reset (and when), so one broken session gets one reset,
     * not one per undecryptable message. A peer leaves it as soon as one of their
     * messages decrypts again: if their session breaks later, they get a new reset.
     */
    private val sessionResetSentTo = ConcurrentHashMap<String, Long>()

    /** The conversation currently open on screen — skip unread increment for it. */
    @Volatile
    private var activeConversationId: String? = null

    override fun setActiveConversation(conversationId: String?) {
        activeConversationId = conversationId
    }

    override fun clearActiveConversation(conversationId: String) {
        // Only clear if it's still ours: another chat screen may have taken over.
        if (activeConversationId == conversationId) activeConversationId = null
    }

    /**
     * Held while a received message's chat is asked "is it open?" and the message counted, and
     * while an opened chat's count is cleared ([clearOpenedChatUnread]): neither falls between the
     * other's two steps (#119). Only these steps, which are quick: never a wait on the network.
     * Fair: whoever asks for it first has it first.
     */
    private val openChatCount = kotlinx.coroutines.sync.Mutex()

    override suspend fun clearOpenedChatUnread(conversationId: String) {
        // Not stopped while it waits (the chat screen goes at once after Back): what the chat
        // counted before it was opened would stay counted. The same dispatcher, so it still asks
        // for its turn before it suspends.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            openChatCount.withLock {
                // Whatever was counted before this asked for its turn came before the chat was
                // opened, and is cleared even when the chat was closed again meanwhile. A message
                // counted after that waits for this, and then counts if the chat is closed by then.
                conversationDao.clearUnread(conversationId)
            }
        }
    }

    /** Expiry for a new user message under the disappearing-messages setting, or null if off. */
    private suspend fun disappearingExpiry(): Long? {
        val duration = try {
            settingsRepository.get().getPrivacySettings().first().disappearingMessagesDefault
        } catch (_: Exception) {
            return null
        }
        return duration.millis?.let { System.currentTimeMillis() + it }
    }

    override suspend fun deleteExpiredMessages() {
        val now = System.currentTimeMillis()
        // Message-history retention (Settings → Message history).
        val retentionDays = try {
            settingsRepository.get().getPrivacySettings().first().localDataRetentionDays
        } catch (e: Exception) {
            0 // settings unreadable: skip retention, but still do the rest
        }
        val failed = listOfNotNull(
            sweepWhole { messageDao.sweepExpired(now) },
            if (retentionDays > 0) sweepWhole { messageDao.sweepOlderThan(now - retentionDays * DAY_MS) } else null,
        ).firstOrNull()
        correctCounts()
        tryOrNull { groups.get().prune() }
        tryOrNull { cryptoEngine.deleteExpiredKeys() }
        refreshOutdatedNotifications()
        sweepMedia()
        // Passed on once the rest is done: a background job that asked tries again.
        failed?.let { throw it }
    }

    /**
     * No chat counts more unread than there are messages for it (a group's: in prune), and the
     * notification of one whose count went down no longer gives the old number. Not to be
     * stopped between the two: the counts are right afterwards, and the next sweep wouldn't name
     * these chats again. A job told to stop before it goes no further.
     */
    private suspend fun correctCounts() {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val lowered = tryOrNull { conversationDao.lowerCountsLeftTooHigh() } ?: return@withContext
            // One chat failing doesn't stop the next (a job's own cancellation can't reach in here).
            lowered.forEach { id -> runCatching { countLowered(id) } }
        }
    }

    /**
     * The count of the chat [id] was found too high and lowered: its notification gives the right
     * number. Not a request's: it says "Wants to connect", which is no stored message, and rebuilt
     * it would go before the request is answered (a request from before 0.7.49 counted that line).
     */
    private suspend fun countLowered(id: String) {
        val chat = conversationDao.getByIdOnce(id) ?: return
        if (!chat.isApproved) return
        // Only posted again with the right number, never taken down: with nothing unread left,
        // what shows is no counted message (a reaction, which isn't stored), and it stays.
        if (messageDao.getUnseenIncomingTexts(id, 1).isEmpty()) return
        unreadMessagesGone(id)
    }

    /**
     * The notifications in the shade, checked against what is unread now: one that gives more
     * unread messages than its chat or group has now is brought up to date (it lists what is
     * still unread, or goes when nothing is and it keeps no line). The sweep's own list of the
     * chats that lost unread messages ([sweepWhole]) is lost when Sotto stops between the delete
     * and the notifications, and such a notification kept the deleted message's text until the
     * chat was opened. At every sweep, so at each start too (ExpirySweeper).
     */
    private suspend fun refreshOutdatedNotifications() {
        val shown = tryOrNull { notificationManager.shownUnreadCounts() } ?: return
        if (shown.isEmpty()) return
        val chatIds = tryOrNull { messageDao.chatIds() } ?: return
        // A chat whose count can't be read just now is left for the next sweep (none is lower), not the rest.
        val outdated = com.sotto.app.notification.outdatedNotifications(shown, chatIds) { id ->
            tryOrNull { messageDao.unreadToNotify(id) } ?: Int.MAX_VALUE
        }
        // One chat failing doesn't stop the next.
        outdated.forEach { id -> tryOrNull { unreadMessagesGone(id) } }
    }

    /** [block]'s result, or null when it fails. A stopped job stops here: its cancellation is passed on. */
    private suspend fun <T> tryOrNull(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /**
     * One delete of the sweep, whole: the delete, which takes the unread messages among what it
     * deletes off their chats' counts in the same step, and the lines of the chats that lost
     * their line's message off the chat list ([MessageDao.sweepExpired]); then the groups' lines,
     * which mustn't keep the words of a deleted message either; then the notifications
     * of the chats that lost unread messages, which still list them. Not to be stopped between
     * them (a background job is, when the connection goes): which chats lost what is only known
     * here, and the next sweep deletes nothing and wouldn't look again. A delete that fails
     * names no chat and is returned, for the rest of the sweep to be done first; a step after
     * it that fails doesn't stop the next.
     */
    private suspend fun sweepWhole(delete: suspend () -> com.sotto.app.data.local.dao.Swept): Throwable? {
        // A job that was told to stop goes no further than the delete it was in: coming out of
        // the block below doesn't notice by itself.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val swept = runCatching { delete() }.getOrElse { return@withContext it }
            if (swept.deleted > 0) runCatching { groups.get().dropLinesOfGoneMessages() }
            swept.lostUnread.forEach { chat -> runCatching { unreadMessagesGone(chat) } }
            null
        }
    }

    /**
     * Unread messages of the chat or group [id] were deleted: a disappearing message whose time
     * ran out, or one the history limit took. Its notification, if it shows, no longer lists
     * them, and goes when nothing unread is left. Until this, the text of a message that had
     * disappeared stayed in the notification shade for as long as the chat wasn't opened. Also
     * for a chat whose count was found too high and lowered (ConversationDao.lowerCountsLeftTooHigh).
     */
    private suspend fun unreadMessagesGone(id: String) {
        val chat = conversationDao.getByIdOnce(id) ?: return groups.get().unreadMessagesGone(id)
        // The open chat shows no notification.
        if (id == activeConversationId) return
        notificationManager.refreshAfterUnsend(
            id, chat.contactId, contactDao.getByUserId(chat.contactId)?.displayName ?: chat.contactId.take(8),
        ) { isUnansweredRequest(id) }
    }

    /** Whether the chat [id] is a request not answered yet, as it is now (Accept may have come since it was read). */
    private suspend fun isUnansweredRequest(id: String): Boolean = conversationDao.getByIdOnce(id)?.isApproved == false

    /**
     * Removes media files whose message is gone. Messages go in bulk (disappearing,
     * history limit, a cleared chat, a removed contact), so their files are found here
     * rather than at each deletion; their keys went with the rows, so they were already
     * unreadable.
     */
    private suspend fun sweepMedia() {
        runCatching { fileDrop.sweepOpened() }
        try {
            val withMedia = messageDao.getMediaMessageIds().toHashSet()
            fileDrop.sweepVideos(withMedia)
            mediaStore.sweep(withMedia, gone = messageDao.getGoneFileIds().toHashSet())
        } catch (e: Exception) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Media sweep failed: ${e.message}")
        }
    }

    /**
     * Evict stale tracking entries when maps grow beyond [PRUNE_THRESHOLD]
     * to prevent unbounded memory growth on long-lived installs.
     *
     * peerLocks is intentionally not pruned: its size is bounded by the
     * number of contacts, and removing an "unlocked" mutex races with
     * threads about to acquire it.
     */
    private fun pruneInMemoryMaps() {
        receiveRetries.prune()
        if (sessionResetSentTo.size > PRUNE_THRESHOLD) {
            // Forget the oldest resets only: clearing all would re-send to every peer
            // whose session is still broken.
            // At least 0: entries can go between the size check and here (other threads).
            val evictCount = (sessionResetSentTo.size - PRUNE_THRESHOLD).coerceAtLeast(0)
            sessionResetSentTo.entries.toList()
                .sortedBy { it.value }
                .take(evictCount)
                .forEach { sessionResetSentTo.remove(it.key) }
        }
    }

    /** Mapped off the main thread: every change (a send makes two) maps the whole chat again. */
    override fun getMessages(conversationId: String): Flow<List<Message>> {
        return messageDao.getMessagesForConversation(conversationId).map { entities ->
            entities.map { it.toDomain() }
        }.flowOn(Dispatchers.Default)
    }

    /**
     * Not cancellable once started: leaving the chat cancels the caller's scope,
     * which would otherwise strand the message in SENDING (the FAILED update in the
     * catch is itself a suspend call) after the ratchet already advanced. Off the main
     * thread: encrypting, signing and saving the session would otherwise hold up the chat
     * (the sent text's flight into its bubble waited on it).
     */
    override suspend fun sendMessage(
        conversationId: String,
        recipientId: String,
        plaintext: String,
        replyTo: Message?,
    ): Message = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
        sendMessageInternal(conversationId, recipientId, plaintext, replyTo)
    }

    /** Like [sendMessage], with a voice message or photo inline ([MediaPayload]); [caption] may be empty. */
    override suspend fun sendMedia(
        conversationId: String,
        recipientId: String,
        media: MessageMedia,
        bytes: ByteArray,
        caption: String,
        replyTo: Message?,
        hdBytes: ByteArray?,
    ): Message = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
        require(bytes.isNotEmpty() && bytes.size <= MediaPayload.MAX_BYTES) { "Media too large" }
        require(hdBytes == null || (media.kind == MediaKind.PHOTO && hdBytes.size <= MediaPayload.HD_MAX_BYTES)) { "Bad HD copy" }
        sendMessageInternal(conversationId, recipientId, caption, replyTo, media, bytes, hdBytes = hdBytes)
    }

    /** The name of this row's file in the store: a file's own, or an HD photo's full-size copy. */
    private fun storeName(entity: MessageEntity): String =
        if (entity.mediaKind == MediaKind.FILE.wire) entity.id else entity.id + com.sotto.app.data.media.MediaStore.HD_SUFFIX

    /** Whether this row has a file that goes through the relay's store. */
    private fun usesStore(entity: MessageEntity): Boolean =
        entity.mediaKind == MediaKind.FILE.wire || (entity.mediaKind == MediaKind.PHOTO.wire && entity.hdKey != null)

    override val uncompressedVideos get() = fileDrop.uncompressed

    override suspend fun awaitMayFetchByItself() = fileDrop.awaitMayFetchByItself()

    override suspend fun loadHd(messageId: String): ByteArray? {
        val entity = messageDao.getById(messageId) ?: return null
        val key = entity.hdKey ?: return null
        return fileDrop.decryptToMemory(storeName(entity), key, entity.mediaSize)
    }

    /**
     * Encrypts the file at [uri] on the phone, uploads it to the relay's object store and
     * sends its key and name in an ordinary message (ADR-29). Not cancellable once started.
     */
    override suspend fun sendFile(
        conversationId: String,
        recipientId: String,
        uri: android.net.Uri,
        caption: String,
        replyTo: Message?,
        onInChat: () -> Unit,
    ): Message = sendStored(conversationId, recipientId, caption, replyTo, onInChat) { fileDrop.encrypt(uri, it, MAX_FILE_BYTES) }

    /** As [sendFile], but the video is compressed first, in the background ([finishSend]): its message is in the chat at once. */
    override suspend fun sendVideo(
        conversationId: String,
        recipientId: String,
        uri: android.net.Uri,
        video: com.sotto.app.media.VideoInfo,
        plan: com.sotto.app.media.VideoPlan,
        caption: String,
        replyTo: Message?,
        onInChat: () -> Unit,
    ): Message = sendStored(conversationId, recipientId, caption, replyTo, onInChat) { fileDrop.queueVideo(uri, video, plan, it) }

    private suspend fun sendStored(
        conversationId: String,
        recipientId: String,
        caption: String,
        replyTo: Message?,
        onInChat: () -> Unit = {},
        makeFile: suspend (messageId: String) -> com.sotto.app.data.media.EncryptedFile,
    ): Message = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
        val messageId = UUID.randomUUID().toString()
        val file = makeFile(messageId)
        try {
            sendMessageInternal(conversationId, recipientId, caption, replyTo, file = file, fixedId = messageId, onQueued = onInChat)
        } catch (e: Exception) {
            // Without a row the file would only wait for the sweep.
            if (messageDao.getById(messageId) == null) {
                mediaStore.delete(messageId)
                if (fileDrop.isUncompressed(messageId)) fileDrop.forgetVideo(messageId)
            }
            throw e
        }
    }

    /**
     * Compresses our video, if that's still to be done. Returns its row as it is then; null when it
     * mustn't go any more. It disappears after its time from here on, not from when Send was tapped:
     * it could be gone before it went.
     */
    private suspend fun compressed(entity: MessageEntity): MessageEntity? {
        if (entity.state != MessageState.SENDING.name || !fileDrop.isUncompressed(entity.id)) return entity
        val key = entity.mediaKey ?: return entity
        // One that failed before has a time; it doesn't count while this goes on.
        if (entity.expiresAt != null) messageDao.setExpiresAt(entity.id, null)
        val size = whileItGoes(entity.id) { fileDrop.compressQueued(entity.id, key, MAX_FILE_BYTES) }
        if (size != null) {
            messageDao.setCompressed(entity.id, size, expiryFromNow(entity))
            fileDrop.forgetVideo(entity.id)
        }
        val now = messageDao.getById(entity.id)
        if (now == null || MessageState.valueOf(now.state).isUnsent) {
            fileDrop.forgetVideo(entity.id)
            mediaStore.delete(entity.id)
            return null
        }
        if (size != null) return now
        // Blocked, or out of the group, meanwhile: it waits for a tap, still to be compressed.
        markSendFailed(entity.id)
        return null
    }

    private suspend fun expiryFromNow(entity: MessageEntity): Long? =
        if (entity.groupId != null) groups.get().expiryFrom(entity.groupId) else disappearingExpiry()

    /**
     * Our message [entity] fails, perhaps with its video not compressed: it disappears after its time
     * like any other that failed, and a tap on retry gets all the tries again.
     */
    private suspend fun uncompressedFails(entity: MessageEntity) {
        if (!fileDrop.isUncompressed(entity.id)) return
        fileDrop.forgetTries(entity.id)
        if (entity.expiresAt == null) messageDao.setExpiresAt(entity.id, expiryFromNow(entity))
    }

    /** Takes our message out of the chat if its video isn't compressed yet: nobody was sent anything of it. True when it did. */
    private suspend fun takeBackUncompressed(entity: MessageEntity): Boolean {
        val waiting = entity.state == MessageState.SENDING.name || entity.state == MessageState.FAILED.name
        if (!waiting || !fileDrop.isUncompressed(entity.id)) return false
        messageDao.delete(entity.id)
        fileDrop.forgetVideo(entity.id)
        mediaStore.delete(entity.id)
        return true
    }

    /** Runs [block], but stops it (null) once our message [messageId] mustn't go any more: deleted, unsent, its contact blocked, or we're out of the group. */
    private suspend fun <T : Any> whileItGoes(messageId: String, block: suspend () -> T): T? = kotlinx.coroutines.coroutineScope {
        suspend fun goes(): Boolean {
            val row = messageDao.getById(messageId) ?: return false
            return row.state == MessageState.SENDING.name && !isToBlocked(row) && (row.groupId == null || groups.get().isMember(row.groupId))
        }
        if (!goes()) return@coroutineScope null
        val work = async { block() }
        val watch = launch {
            do kotlinx.coroutines.delay(STILL_GOES_MS) while (goes())
            work.cancel()
        }
        try {
            work.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive() // this job itself was stopped
            null
        } finally {
            watch.cancel()
        }
    }

    private suspend fun isToBlocked(entity: MessageEntity) = entity.groupId == null && blockedUserDao.isBlocked(entity.recipientId)

    /**
     * Puts our file on the relay's store, once: reserve, upload, confirm. Returns the row as it
     * is then. [recipients]: a group message's members, who all may fetch the one upload.
     */
    private suspend fun ensureUploaded(entity: MessageEntity, recipients: List<String>? = null): MessageEntity {
        val sent = com.sotto.app.domain.model.FileState.SENT.wire
        if (entity.attachmentId != null && (entity.mediaState == sent || entity.mediaState == com.sotto.app.domain.model.FileState.RECEIVED.wire)) return entity
        // A contact's late word that they have it (see applyDirect) isn't undone by this upload.
        messageDao.setMediaStateUnlessReceived(entity.id, com.sotto.app.domain.model.FileState.UPLOADING.wire)
        val name = storeName(entity)
        val size = fileDrop.fileFor(name).length()
        suspend fun done(id: String): MessageEntity {
            fileDrop.forgetParts(name)
            messageDao.setMediaStateUnlessReceived(entity.id, sent)
            return entity.copy(attachmentId = id, mediaState = sent)
        }
        // An earlier attempt reserved it: resume that upload when the relay still has it.
        entity.attachmentId?.let { id ->
            val parts = apiService.attachmentParts(id)
            if (parts != null) {
                apiService.completeAttachment(id, fileDrop.uploadParts(name, id, parts.partSize, parts.partUrls))
                return done(id)
            }
            // A single upload that went through (only its confirmation was lost), or one
            // that's finished already; otherwise it's gone and is reserved again.
            if (runCatching { apiService.completeAttachment(id) }.isSuccess) return done(id)
            messageDao.setAttachmentId(entity.id, null)
        }
        val reserved = apiService.reserveAttachment(
            if (recipients != null) {
                com.sotto.app.data.remote.dto.AttachmentReserveRequest(recipientId = "", size = size, recipientIds = recipients)
            } else {
                com.sotto.app.data.remote.dto.AttachmentReserveRequest(entity.recipientId, size)
            },
        )
        messageDao.setAttachmentId(entity.id, reserved.id)
        if (reserved.partUrls.isNotEmpty()) {
            apiService.completeAttachment(reserved.id, fileDrop.uploadParts(name, reserved.id, reserved.partSize, reserved.partUrls))
        } else {
            fileDrop.upload(name, reserved.uploadUrl)
            apiService.completeAttachment(reserved.id)
        }
        return done(reserved.id)
    }

    /**
     * Finishes sending a message whose file goes through the store, in the background
     * ([com.sotto.app.worker.TransferWorker]): the upload (resumable, so it may be
     * stopped), then the message itself, which can't be once the ratchet has moved.
     */
    override suspend fun finishSend(messageId: String) = cancellable(messageId) { finishSendNow(messageId) }

    override suspend fun compressVideo(messageId: String): Boolean {
        var goesOn = false
        cancellable(messageId) {
            goesOn = messageDao.getById(messageId)?.takeIf { it.isOutgoing }?.let { compressed(it) } != null
        }
        return goesOn
    }

    /** Runs [block], a step of sending our message [messageId], where [cancelSend] can stop it: that ends it quietly. */
    private suspend fun cancellable(messageId: String, block: suspend () -> Unit) {
        var step: kotlinx.coroutines.Job? = null
        try {
            kotlinx.coroutines.coroutineScope {
                val job = coroutineContext[kotlinx.coroutines.Job]!!
                step = job
                finishing[messageId] = job
                try {
                    // Looked at only once it's in [finishing]: a cancel sees this one there, or this one sees the cancel.
                    if (messageId !in cancelling) block()
                } finally {
                    finishing.remove(messageId, job)
                }
            }
        } catch (e: Exception) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // Not told by [e]: a stopped upload may end with an I/O error, and a lost connection with a cancellation.
            if (step !in stopped) throw e
        } finally {
            step?.let(stopped::remove)
        }
    }

    /** The steps in [cancellable] that [cancelSend] stopped. */
    private val stopped: MutableSet<kotlinx.coroutines.Job> = ConcurrentHashMap.newKeySet()

    /** The sends under way in [cancellable], by message id. */
    private val finishing = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** The messages [cancelSend] is busy with. */
    private val cancelling: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override suspend fun cancelSend(messageId: String) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
        if (!cancelling.add(messageId)) return@withContext
        try {
            cancelSendNow(messageId)
        } catch (e: Exception) {
            // Not cancelled, then: it goes on. Queued only now, as a job does nothing for one in [cancelling].
            cancelling.remove(messageId)
            transfers.upload(messageId)
            throw e
        } finally {
            cancelling.remove(messageId)
        }
    }

    private suspend fun cancelSendNow(messageId: String) {
        val before = messageDao.getById(messageId) ?: return
        if (!before.isOutgoing || before.mediaKind != MediaKind.FILE.wire) return
        // Stopped first, and waited for: a message just going out does, and is unsent after it.
        transfers.cancelUpload(messageId)
        finishing[messageId]?.let {
            stopped += it
            it.cancel()
            it.join()
        }
        val entity = messageDao.getById(messageId) ?: return
        if (takeBackUncompressed(entity)) return
        // A message still being sent can't be unsent (Unsend.kt): this one no longer is.
        val claimed = messageDao.claimState(messageId, MessageState.SENDING.name, MessageState.FAILED.name) == 1
        // Out of the group: nobody there can be told anything. It's stopped, and shows as not sent.
        if (entity.groupId != null && !groups.get().isMember(entity.groupId)) return
        try {
            try {
                unsend(messageId)
            } catch (_: IllegalStateException) {
                // A receipt changed its state at that moment: once more, from the new one.
                unsend(messageId)
            }
        } catch (e: Exception) {
            // It goes on ([cancelSend]), so it's being sent again.
            if (claimed) messageDao.claimState(messageId, MessageState.FAILED.name, MessageState.SENDING.name)
            throw e
        }
    }

    private suspend fun finishSendNow(messageId: String) {
        val stored = messageDao.getById(messageId) ?: return
        if (!stored.isOutgoing) return
        val entity = compressed(stored) ?: return
        if (entity.groupId != null) return groups.get().finishSend(entity)
        val me = keyManager.getUserId() ?: throw IllegalStateException("No identity")
        val token = ReceiptManager.relayMessageId(me, entity.id)
        // Its message is out (sent, delivered or even seen) but the file isn't through yet.
        val messageOut = entity.state != MessageState.SENDING.name && entity.state != MessageState.FAILED.name
        val sentDirect = messageOut && entity.mediaKind == MediaKind.FILE.wire && !fileIsOut(entity)
        if (sentDirect) {
            // Its message went out offering the file directly; that didn't happen (or this
            // job was interrupted): the store it is, and the contact hears where.
            storeAfterDirect(entity, token)
            return
        }
        if (entity.state != MessageState.SENDING.name) return
        if (failedAsBlocked(entity)) return
        if (entity.mediaKind == MediaKind.FILE.wire && entity.attachmentId == null && mayOfferDirect(entity.recipientId)) {
            sendFileDirectFirst(entity, me, token)
            return
        }
        // Before the upload: it takes data and allowance, for nothing if no message can follow it.
        requireSession(entity.recipientId)
        val ready = try {
            ensureUploaded(entity)
        } catch (e: com.sotto.app.data.remote.ApiHttpException) {
            // An HD copy the store won't take (no storage, too large, allowance used up):
            // the photo still goes, without it.
            if (entity.mediaKind != MediaKind.PHOTO.wire || !isFinalRefusal(e)) throw e
            dropHd(entity)
        }
        if (failedAsBlocked(ready)) return
        sendEnvelope(ready, me, wirePayload(ready, me))
    }

    /** True when [entity]'s contact was blocked since Send was tapped: it doesn't go, and waits for a tap. */
    private suspend fun failedAsBlocked(entity: MessageEntity): Boolean {
        if (!isToBlocked(entity)) return false
        messageDao.updateState(entity.id, MessageState.FAILED.name)
        return true
    }

    /** Forgets a photo's HD copy: its file, its key and its place in the store. A GIF's was the moving one: it's a still now. */
    private suspend fun dropHd(entity: MessageEntity): MessageEntity {
        mediaStore.delete(entity.id + com.sotto.app.data.media.MediaStore.HD_SUFFIX)
        messageDao.clearHd(entity.id)
        return entity.copy(hdKey = null, attachmentId = null, mediaState = null, mediaSize = 0, mediaDurationMs = 0)
    }

    /** Encrypts, signs and sends our stored message [entity] with [payload]; marks it SENT. */
    private suspend fun sendEnvelope(entity: MessageEntity, me: String, payload: String) {
        val messageId = entity.id
        val ready = entity
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val envelope = encryptFor(ready.recipientId, payload.toByteArray(Charsets.UTF_8))
            val sigPayload = buildMessageSigPayload(me, ready.recipientId, envelope.nonce, envelope.ciphertext)
            val response = apiService.sendMessage(
                SendMessageRequest(
                    recipientId = ready.recipientId,
                    encryptedBody = Base64.encodeToString(envelope.ciphertext, Base64.NO_WRAP),
                    nonce = Base64.encodeToString(envelope.nonce, Base64.NO_WRAP),
                    signature = Base64.encodeToString(keyManager.sign(sigPayload), Base64.NO_WRAP),
                    pqcSignature = signWithMlDsa(sigPayload),
                    clientMessageId = messageId,
                )
            )
            messageDao.updateStateAndTimestamp(messageId, MessageState.SENT.name, response.timestamp)
            updateConversationPreview(ready.conversationId, ready.recipientId, messageDao.previewOf(ready, context), response.timestamp)
        }
    }

    // ── Direct transfers (ADR-29) ────────────────────────────────────────────

    /** Handshake messages waiting to be picked up, by peer, file and who waits. */
    private val directWaits = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<com.sotto.app.domain.model.DirectPayload.Decoded>>()

    private fun directKey(peer: String, file: String, role: String) = "$peer|$file|$role"

    private fun expectDirect(peer: String, file: String, role: String) =
        kotlinx.coroutines.CompletableDeferred<com.sotto.app.domain.model.DirectPayload.Decoded>().also {
            directWaits[directKey(peer, file, role)] = it
        }

    /** As for direct calls (ADR-17): our own setting on, and a contact we added or accepted. */
    private suspend fun mayOfferDirect(peer: String): Boolean {
        val on = runCatching { settingsRepository.get().getPrivacySettings().first().directCalls }.getOrDefault(false)
        if (!on) return false
        val contact = contactDao.getByUserId(peer) ?: return false
        // Known only from a group: a chat that a missed call made up to 0.10.3 isn't the user's yes (#246).
        if (contact.groupOnly) return false
        return com.sotto.app.call.isTrustedPeer(true, contact.verified, conversationDao.getByContactId(peer)?.isApproved == true)
    }

    /** A refusal from the relay that won't change on retry. */
    private fun isFinalRefusal(e: com.sotto.app.data.remote.ApiHttpException): Boolean =
        com.sotto.app.worker.TransferWorker.isFinal(e)

    /** Our consent to a direct transfer, which comes without a tap: as [mayOfferDirect], on unmetered Wi-Fi. */
    private suspend fun mayAcceptDirect(peer: String): Boolean =
        mayOfferDirect(peer) && fileDrop.mayFetchByItself()

    private suspend fun stunServers(): List<String> =
        runCatching { apiService.getIceServers().iceServers.map { it.urls }.filter { it.startsWith("stun:") } }.getOrDefault(emptyList())

    /**
     * Sends the file message offering the file phone to phone, waits for the contact's phone
     * to connect and sends it straight over; if that doesn't happen, the store as usual.
     */
    private suspend fun sendFileDirectFirst(entity: MessageEntity, me: String, token: String) {
        val peer = entity.recipientId
        val offerWait = expectDirect(peer, token, ROLE_SENDER)
        sendEnvelope(entity, me, wirePayload(entity, me, direct = true))
        messageDao.setMediaState(entity.id, com.sotto.app.domain.model.FileState.DIRECT.wire)
        val reply = kotlinx.coroutines.withTimeoutOrNull(DIRECT_OFFER_WAIT_MS) { offerWait.await() }
        directWaits.remove(directKey(peer, token, ROLE_SENDER))
        // Unsent while waiting: the file goes nowhere.
        if (isUnsentNow(entity.id)) return
        val stun = if (reply?.kind == com.sotto.app.domain.model.DirectPayload.Kind.OFFER) stunServers() else emptyList()
        // Taking their offer already connects to the addresses in it: not for someone blocked or
        // removed meanwhile, and asked again before the answer goes out.
        if (reply?.kind == com.sotto.app.domain.model.DirectPayload.Kind.OFFER && stun.isNotEmpty() && !sentAway(peer)) {
            val link = fileDrop.newDirectLink(stun)
            val doneWait = expectDirect(peer, token, ROLE_DONE)
            try {
                val answer = link.answer(reply.sdp)
                if (sentAway(peer)) throw java.io.IOException("Blocked or removed")
                sendAboutFile(peer, com.sotto.app.domain.model.DirectPayload.encode(token, com.sotto.app.domain.model.DirectPayload.Kind.ANSWER, answer))
                link.awaitOpen(DIRECT_OPEN_MS)
                fileDrop.sendDirect(entity.id, link)
                val done = kotlinx.coroutines.withTimeout(DIRECT_DONE_MS) { doneWait.await() }
                if (done.kind == com.sotto.app.domain.model.DirectPayload.Kind.DONE) {
                    // They confirmed every segment: it's on their phone.
                    messageDao.setMediaState(entity.id, com.sotto.app.domain.model.FileState.RECEIVED.wire)
                    if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.i("MessageRepo", "File ${entity.id.take(8)} went directly")
                    return
                }
            } catch (e: Exception) {
                // Stopped for real (this job was cancelled: no network, say): it runs again and
                // goes to the store. A wait that ran out is only the direct way failing.
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Direct transfer failed: ${e.message}")
            } finally {
                directWaits.remove(directKey(peer, token, ROLE_DONE))
                link.close()
            }
        }
        storeAfterDirect(messageDao.getById(entity.id) ?: return, token)
    }

    /** The direct transfer didn't happen: upload the file, and tell the contact where it is. */
    private suspend fun storeAfterDirect(entity: MessageEntity, token: String) {
        if (isUnsentNow(entity.id)) return
        // Their word that it came directly arrived after all (applyDirect): nothing to upload.
        if (hasReceived(entity.id)) return
        val ready = ensureUploaded(entity)
        val id = ready.attachmentId ?: return
        // Unsent while it went up, or confirmed directly meanwhile: it isn't kept for anyone.
        if (isUnsentNow(entity.id) || hasReceived(entity.id)) {
            runCatching { apiService.deleteAttachment(id) }
            messageDao.setAttachmentId(entity.id, null)
            return
        }
        sendAboutFile(entity.recipientId, com.sotto.app.domain.model.FileUpdatePayload.encode(token, id))
    }

    /**
     * The receiving side of a direct transfer, run in the background: offer a connection,
     * take the file over it, check every segment, and confirm. On any failure the sender
     * hears NO and the file comes through the store instead, once the user taps it. So it goes
     * too when the phone leaves Wi-Fi, before this starts or while the file comes; what came is
     * kept, and the download goes on from there.
     */
    override suspend fun receiveDirect(messageId: String) {
        val entity = messageDao.getById(messageId) ?: return
        if (entity.isOutgoing || entity.mediaState != com.sotto.app.domain.model.FileState.DIRECT.wire) return
        val peer = entity.senderId
        val key = entity.mediaKey ?: return
        val expected = com.sotto.app.data.media.SegmentedCrypto.encryptedSize(com.sotto.app.data.media.Padme.padded(entity.mediaSize))
        // All of it came, and only then this job was stopped: nothing more to fetch.
        if (fileDrop.finishArrived(messageId, key, expected)) {
            keepDirect(messageId, peer)
            return
        }
        if (directFromSentAway(messageId, peer)) return
        val stun = stunServers()
        // A direct transfer that broke off (this job was stopped) isn't tried again: the
        // sender goes to the store, and the download there continues from what came.
        if (stun.isEmpty() || fileDrop.hasPartial(messageId) || !fileDrop.mayFetchByItself()) {
            runCatching { sendAboutFile(peer, com.sotto.app.domain.model.DirectPayload.encode(messageId, com.sotto.app.domain.model.DirectPayload.Kind.NO)) }
            return
        }
        val link = fileDrop.newAutomaticLink(stun)
        val answerWait = expectDirect(peer, messageId, ROLE_RECEIVER)
        try {
            val came = whileOnWifi { arrived ->
                val offer = link.offer()
                // The offer has this phone's addresses: not for someone blocked or removed meanwhile.
                if (directFromSentAway(messageId, peer)) return@whileOnWifi false
                sendAboutFile(peer, com.sotto.app.domain.model.DirectPayload.encode(messageId, com.sotto.app.domain.model.DirectPayload.Kind.OFFER, offer))
                val reply = kotlinx.coroutines.withTimeout(DIRECT_ANSWER_WAIT_MS) { answerWait.await() }
                if (reply.kind != com.sotto.app.domain.model.DirectPayload.Kind.ANSWER) return@whileOnWifi false
                // This connects to them.
                if (directFromSentAway(messageId, peer)) return@whileOnWifi false
                link.acceptAnswer(reply.sdp)
                link.awaitOpen(DIRECT_OPEN_MS)
                fileDrop.receiveDirect(messageId, key, expected, link, onArrived = arrived)
                true
            }
            if (!came) return
            keepDirect(messageId, peer)
        } catch (e: Exception) {
            // Nothing more may come while the NO is on its way (it may have to go over mobile data).
            link.close()
            // As on the sending side: only a stopped job is a stop; a wait that ran out is a NO.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Direct receive failed: ${e.message}")
            if (directFromSentAway(messageId, peer)) return
            runCatching { sendAboutFile(peer, com.sotto.app.domain.model.DirectPayload.encode(messageId, com.sotto.app.domain.model.DirectPayload.Kind.NO)) }
        } finally {
            directWaits.remove(directKey(peer, messageId, ROLE_RECEIVER))
            link.close()
        }
    }

    /**
     * Whether [peer], who offers the file [messageId] directly, was blocked or removed since: they
     * get no answer, and it won't come. One that came in full already stays (only the DONE failed).
     */
    private suspend fun directFromSentAway(messageId: String, peer: String): Boolean {
        if (!sentAway(peer)) return false
        if (messageDao.getById(messageId)?.mediaState == com.sotto.app.domain.model.FileState.DIRECT.wire) {
            messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.GONE.wire)
        }
        return true
    }

    /** A file that came directly in full: it's ready, and the sender hears DONE. */
    private suspend fun keepDirect(messageId: String, peer: String) {
        // Unsent while it came: it isn't kept, and the sender hears no DONE for it.
        if (isUnsentNow(messageId)) {
            runCatching { mediaStore.delete(messageId) }
            runCatching { sendAboutFile(peer, com.sotto.app.domain.model.DirectPayload.encode(messageId, com.sotto.app.domain.model.DirectPayload.Kind.NO)) }
            return
        }
        messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.READY.wire)
        sendAboutFile(peer, com.sotto.app.domain.model.DirectPayload.encode(messageId, com.sotto.app.domain.model.DirectPayload.Kind.DONE))
    }

    /**
     * Runs [block], or fails it once the phone leaves Wi-Fi: a failure as any other, not a stopped
     * job. The block calls what it is given once it needs the network no more; leaving is fine then.
     */
    private suspend fun <T> whileOnWifi(block: suspend (arrived: () -> Unit) -> T): T = kotlinx.coroutines.coroutineScope {
        val watch = launch {
            fileDrop.awaitLeftWifi()
            throw java.io.IOException("The phone left Wi-Fi")
        }
        block { watch.cancel() }.also { watch.cancel() }
    }

    /** A handshake message from [sender]: handed to whoever waits for it, if it names a file of theirs. */
    private suspend fun applyDirect(sender: String, me: String, plaintext: String) {
        val msg = com.sotto.app.domain.model.DirectPayload.decode(plaintext) ?: return
        // Only whoever waits on this peer and file gets it: a stray or forged handshake
        // finds nobody waiting and is dropped.
        val fileKey = msg.file
        var handed = false
        for (role in listOf(ROLE_SENDER, ROLE_RECEIVER, ROLE_DONE)) {
            val wait = directWaits[directKey(sender, fileKey, role)] ?: continue
            val fits = when (msg.kind) {
                com.sotto.app.domain.model.DirectPayload.Kind.OFFER -> role == ROLE_SENDER
                com.sotto.app.domain.model.DirectPayload.Kind.ANSWER -> role == ROLE_RECEIVER
                com.sotto.app.domain.model.DirectPayload.Kind.DONE -> role == ROLE_DONE
                com.sotto.app.domain.model.DirectPayload.Kind.NO -> true
            }
            if (fits) handed = handed or wait.complete(msg)
        }
        if (handed) return
        // Nobody waits any more (the wait ran out while this phone was offline, or the app
        // was restarted), but a late word about a file of ours still counts.
        when (msg.kind) {
            com.sotto.app.domain.model.DirectPayload.Kind.DONE -> {
                // They checked every segment: it's on their phone, whatever our side did meanwhile.
                val ours = ourFileNotReceived(sender, me, fileKey) ?: return
                messageDao.setMediaState(ours, com.sotto.app.domain.model.FileState.RECEIVED.wire)
                // An upload to the store started meanwhile isn't needed: stop it (the relay
                // drops a reservation left unfinished).
                transfers.cancelUpload(ours)
            }
            com.sotto.app.domain.model.DirectPayload.Kind.NO -> {
                // Still offered directly with no job left to take it to the store: start one.
                val ours = ourFileNotReceived(sender, me, fileKey) ?: return
                if (messageDao.getById(ours)?.mediaState != com.sotto.app.domain.model.FileState.DIRECT.wire) return
                val queued = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { transfers.isQueued(ours, up = true) }
                if (!queued) transfers.upload(ours)
            }
            else -> Unit
        }
    }

    /** Our file to [peer] they don't have yet, by the id it has on their side ([theirId]). */
    private suspend fun ourFileNotReceived(peer: String, me: String, theirId: String): String? =
        messageDao.getOutgoingFilesNotReceived(peer).firstOrNull { ReceiptManager.relayMessageId(me, it) == theirId }

    private suspend fun hasReceived(messageId: String): Boolean =
        messageDao.getById(messageId)?.mediaState == com.sotto.app.domain.model.FileState.RECEIVED.wire

    /**
     * [messageId] was unsent (by us or its sender) since a transfer of its file started. A row
     * deleted meanwhile isn't: its file goes on as before unsending existed.
     */
    private suspend fun isUnsentNow(messageId: String): Boolean =
        messageDao.getById(messageId)?.let { MessageState.valueOf(it.state).isUnsent } ?: false

    /** Our file is in the store or already on the contact's phone. */
    private fun fileIsOut(entity: MessageEntity): Boolean =
        entity.mediaState == com.sotto.app.domain.model.FileState.SENT.wire ||
            entity.mediaState == com.sotto.app.domain.model.FileState.RECEIVED.wire

    /** A file from [entity]'s sender is on this phone now: they hear it, so theirs shows it as delivered. */
    private suspend fun tellGot(entity: MessageEntity) {
        // In a group the sender follows its copies by delivery receipts instead.
        if (entity.isOutgoing || entity.mediaKind != MediaKind.FILE.wire || entity.groupId != null) return
        runCatching { sendAboutFile(entity.senderId, com.sotto.app.domain.model.FileUpdatePayload.encodeGot(entity.id)) }
    }

    /**
     * The sender put the file in the store after all: it can be downloaded from there. Or,
     * the other way round, the contact we sent a file to has it now.
     */
    private suspend fun applyFileUpdate(sender: String, me: String, plaintext: String) {
        val update = com.sotto.app.domain.model.FileUpdatePayload.decode(plaintext) ?: return
        if (update.got) {
            // It names the file by its id on their side, which is derived from ours.
            val ours = ourFileNotReceived(sender, me, update.file) ?: return
            messageDao.setMediaState(ours, com.sotto.app.domain.model.FileState.RECEIVED.wire)
            return
        }
        val entity = messageDao.getById(update.file) ?: return
        if (entity.isOutgoing || entity.senderId != sender || entity.mediaKind != MediaKind.FILE.wire) return
        if (update.gone) {
            // The sender couldn't get it to us; a retry from them sends it again.
            if (entity.mediaState != com.sotto.app.domain.model.FileState.READY.wire) {
                messageDao.setMediaState(entity.id, com.sotto.app.domain.model.FileState.GONE.wire)
            }
            return
        }
        if (entity.mediaState == com.sotto.app.domain.model.FileState.READY.wire) {
            // We have it already (directly): it needn't wait in the store. The sender put it
            // there because our DONE didn't reach them in time: this tells them again.
            runCatching { apiService.deleteAttachment(update.id) }
            tellGot(entity)
            return
        }
        messageDao.setAttachmentId(entity.id, update.id)
        messageDao.setMediaState(entity.id, com.sotto.app.domain.model.FileState.REMOTE.wire)
    }

    override suspend fun markSendFailed(messageId: String) {
        val entity = messageDao.getById(messageId) ?: return
        if (entity.state == MessageState.SENDING.name) uncompressedFails(entity)
        if (entity.groupId != null) return groups.get().markSendFailed(entity)
        if (entity.state == MessageState.SENDING.name) {
            messageDao.updateState(messageId, MessageState.FAILED.name)
            return
        }
        // A file offered directly whose fallback to the store failed for good: the contact
        // stops waiting for it. The message itself is out (and stays delivered: resending it
        // would be dropped as a copy), so only the file shows as not sent; a tap tries the
        // store again (retryFile) and the contact then hears where it is.
        // (A message that never went out failed as a whole and retries as a whole.)
        if (entity.isOutgoing && entity.state != MessageState.FAILED.name &&
            entity.mediaKind == MediaKind.FILE.wire && !fileIsOut(entity)
        ) {
            val me = keyManager.getUserId() ?: return
            runCatching {
                sendAboutFile(entity.recipientId, com.sotto.app.domain.model.FileUpdatePayload.encodeGone(ReceiptManager.relayMessageId(me, entity.id)))
            }
            messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.UNSENT.wire)
        }
    }

    override suspend fun retryFile(messageId: String) {
        val entity = messageDao.getById(messageId) ?: return
        if (!entity.isOutgoing || entity.mediaState != com.sotto.app.domain.model.FileState.UNSENT.wire) return
        messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.UPLOADING.wire)
        transfers.upload(messageId)
    }

    override suspend fun requestDownload(messageId: String, automatic: Boolean) {
        val entity = messageDao.getById(messageId) ?: return
        if (!usesStore(entity) || entity.isOutgoing) return
        // Nothing comes down from someone whose message request isn't accepted. In a group, its
        // members' files were taken in by joining it.
        if (entity.groupId == null && conversationDao.getByContactId(entity.senderId)?.isApproved != true) return
        if (entity.mediaState != com.sotto.app.domain.model.FileState.REMOTE.wire) return
        // A download that gave up says so just before its job ends, and a new one queued before then
        // would be dropped: it would show as downloading with nothing behind it.
        val ended = kotlinx.coroutines.withTimeoutOrNull(DOWNLOAD_ENDS_MS) {
            while (kotlinx.coroutines.withContext(Dispatchers.IO) { transfers.isQueued(messageId, up = false) }) kotlinx.coroutines.delay(50)
        }
        // Said, not swallowed: the chat shows that the download didn't start.
        if (ended == null) throw java.io.IOException("The download before hasn't ended")
        if (messageDao.getById(messageId)?.mediaState != com.sotto.app.domain.model.FileState.REMOTE.wire) return
        messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.DOWNLOADING.wire)
        transfers.download(messageId, automatic)
    }

    override suspend fun markDownloadFailed(messageId: String) {
        val entity = messageDao.getById(messageId) ?: return
        if (entity.mediaState == com.sotto.app.domain.model.FileState.DOWNLOADING.wire) {
            messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.REMOTE.wire)
        }
    }

    override suspend fun downloadFile(messageId: String, automatic: Boolean) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        val entity = messageDao.getById(messageId) ?: return@withContext
        if (!usesStore(entity) || entity.isOutgoing) return@withContext
        val id = entity.attachmentId ?: return@withContext
        val key = (if (entity.mediaKind == MediaKind.FILE.wire) entity.mediaKey else entity.hdKey) ?: return@withContext
        val name = storeName(entity)
        if (fileDrop.hasFile(name)) {
            messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.READY.wire)
            tellGot(entity)
            return@withContext
        }
        // Nobody tapped it, and the phone left Wi-Fi before this attempt: it waits for a tap.
        if (automatic && !fileDrop.mayFetchByItself()) {
            markDownloadFailed(messageId)
            return@withContext
        }
        val download = apiService.attachmentDownload(id)
        // The size the sender declared, padded the way it pads (Padmé), then encrypted.
        val expected = com.sotto.app.data.media.SegmentedCrypto.encryptedSize(com.sotto.app.data.media.Padme.padded(entity.mediaSize))
        if (download == null) {
            messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.GONE.wire)
            return@withContext
        }
        // The size the sender declared (inside the encryption) must be the one stored.
        if (download.size != expected) throw java.io.IOException("The file on the relay isn't the one sent")
        try {
            fileDrop.download(name, download.downloadUrl, key, expected)
        } catch (e: com.sotto.app.data.media.FileGoneException) {
            messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.GONE.wire)
            return@withContext
        }
        // Unsent while it came down: it isn't kept.
        if (isUnsentNow(messageId)) {
            runCatching { mediaStore.delete(name) }
            runCatching { apiService.deleteAttachment(id) }
            return@withContext
        }
        messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.READY.wire)
        tellGot(entity)
        // We have it: it needn't wait on the relay's store any longer.
        try {
            apiService.deleteAttachment(id)
        } catch (e: Exception) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Attachment not deleted: ${e.message}")
        }
    }

    override suspend fun encryptedFile(messageId: String): com.sotto.app.data.media.EncryptedMedia? {
        val entity = messageDao.getById(messageId) ?: return null
        if (entity.mediaKind != MediaKind.FILE.wire || !fileDrop.hasFile(messageId)) return null
        val key = entity.mediaKey ?: return null
        return com.sotto.app.data.media.EncryptedMedia(fileDrop.fileFor(messageId), key, entity.mediaSize)
    }

    override suspend fun decryptFileForOpening(messageId: String): java.io.File? {
        val entity = messageDao.getById(messageId) ?: return null
        if (entity.mediaKind != MediaKind.FILE.wire || !fileDrop.hasFile(messageId)) return null
        val key = entity.mediaKey ?: return null
        return fileDrop.decryptForOpening(messageId, key, entity.mediaName ?: "file", entity.mediaSize)
    }

    private suspend fun sendMessageInternal(
        conversationId: String,
        recipientId: String,
        plaintext: String,
        replyTo: Message? = null,
        media: MessageMedia? = null,
        mediaBytes: ByteArray? = null,
        file: com.sotto.app.data.media.EncryptedFile? = null,
        fixedId: String? = null,
        hdBytes: ByteArray? = null,
        onQueued: () -> Unit = {},
    ): Message {
        val messageId = fixedId ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val senderId = keyManager.getUserId() ?: throw IllegalStateException("No identity")
        // The media is on disk before its row exists, so the row never points at nothing.
        val mediaKey = if (media != null && mediaBytes != null) mediaStore.save(messageId, mediaBytes) else null
        val hdKey = hdBytes?.let { fileDrop.encryptBytes(it, messageId + com.sotto.app.data.media.MediaStore.HD_SUFFIX) }

        // Store locally as SENDING before encryption so the message is never
        // lost even if session establishment or encryption fails.
        val entity = MessageEntity(
            id = messageId,
            conversationId = conversationId,
            senderId = senderId,
            recipientId = recipientId,
            encryptedBody = ByteArray(0),
            nonce = ByteArray(0),
            plaintext = plaintext,
            state = MessageState.SENDING.name,
            timestamp = now,
            // A video's time starts once it's compressed ([compressed]).
            expiresAt = if (file != null && fileDrop.isUncompressed(messageId)) null else disappearingExpiry(),
            isOutgoing = true,
            // Only a message of this chat; never a reply to a reply's quote of something else.
            replyToId = replyTo?.takeIf { it.conversationId == conversationId }?.id,
            replyQuote = replyTo?.takeIf { it.conversationId == conversationId }?.let { ReplyPayload.quoteOf(quoteText(it.media?.kind, it.plaintext, it.media?.name.orEmpty())) },
            replyToOwn = replyTo?.takeIf { it.conversationId == conversationId }?.isOutgoing == true,
            mediaKind = media?.kind?.wire ?: file?.let { MediaKind.FILE.wire },
            mediaMime = media?.mime ?: file?.mime,
            mediaKey = mediaKey ?: file?.key,
            mediaWidth = media?.width ?: 0,
            mediaHeight = media?.height ?: 0,
            mediaName = file?.name,
            mediaSize = file?.size ?: hdBytes?.size?.toLong() ?: 0,
            mediaState = if (file != null || hdKey != null) com.sotto.app.domain.model.FileState.UPLOADING.wire else null,
            hdKey = hdKey,
            thumbnail = file?.thumbnail,
            mediaDurationMs = media?.durationMs ?: file?.durationMs ?: 0,
            albumId = media?.album?.takeIf { media.kind == MediaKind.PHOTO },
            albumIndex = media?.albumIndex?.takeIf { media.kind == MediaKind.PHOTO && media.album != null } ?: 0,
        )
        try {
            messageDao.insert(entity)
        } catch (e: Exception) {
            if (mediaKey != null) mediaStore.delete(messageId)
            if (hdKey != null) mediaStore.delete(messageId + com.sotto.app.data.media.MediaStore.HD_SUFFIX)
            throw e
        }

        // A file (or HD copy) goes up in the background; the message follows when it's there.
        if (usesStore(entity)) {
            uploadOrRefuse(messageId, recipientId, onQueued)
            return entity.toDomain()
        }

        val envelope = try {
            encryptFor(recipientId, wirePayload(entity, senderId).toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            messageDao.updateState(messageId, MessageState.FAILED.name)
            resend.schedule()
            throw e
        }

        // The envelope isn't kept: nothing reads it back (a resend encrypts anew), and the
        // chat loads every row of its history again on each change.

        try {
            // Sign the envelope for recipient verification. A signing failure fails
            // the message (retryable) like a network failure does.
            val sigPayload = buildMessageSigPayload(senderId, recipientId, envelope.nonce, envelope.ciphertext)
            val signature = keyManager.sign(sigPayload)
            val signatureB64 = Base64.encodeToString(signature, Base64.NO_WRAP)
            val pqcSignatureB64 = signWithMlDsa(sigPayload)

            val response = apiService.sendMessage(
                SendMessageRequest(
                    recipientId = recipientId,
                    encryptedBody = Base64.encodeToString(envelope.ciphertext, Base64.NO_WRAP),
                    nonce = Base64.encodeToString(envelope.nonce, Base64.NO_WRAP),
                    signature = signatureB64,
                    pqcSignature = pqcSignatureB64,
                    clientMessageId = messageId,
                )
            )
            messageDao.updateStateAndTimestamp(messageId, MessageState.SENT.name, response.timestamp)
            // A voice message or photo takes its upload's time: only the rest says the line was slow.
            if (entity.mediaKind == null) deliveryLog.sent(entity.timestamp)

            updateConversationPreview(conversationId, recipientId, messageDao.previewOf(entity, context), response.timestamp)

            return entity.toDomain().copy(
                state = MessageState.SENT,
                plaintext = plaintext,
            )
        } catch (e: Exception) {
            messageDao.updateState(messageId, MessageState.FAILED.name)
            resend.schedule()
            throw e
        }
    }

    /**
     * Sent like a chat message (ratchet-encrypted and signed), so the relay sees only an
     * ordinary envelope; the receiver recognises [ProfilePayload] after decrypting. Not
     * cancellable once started: the ratchet has advanced by then.
     */
    override suspend fun sendProfile(recipientId: String, name: String) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            // To a contact: one removed meanwhile mustn't come back by it.
            sendUnstored(recipientId, ProfilePayload.encode(name), allowFirstUse = false)
        }

    /**
     * Sent like a profile: a [MissedCallPayload] in an ordinary envelope, stored as no message.
     * One try, as the call ends; its fixed id keeps a repeat to one copy on the relay. Not
     * cancellable once started: the ratchet has advanced by then.
     */
    override suspend fun sendMissedCallNotice(recipientId: String, callId: String) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            sendUnstored(recipientId, MissedCallPayload.encode(callId), "missed:$callId")
        }

    /**
     * Shown at once, then sent like a profile: a [ReactionPayload] in an ordinary envelope,
     * stored as no message on either side. If it can't be sent, the reaction goes back to
     * what it was (unless the user changed it again meanwhile). Not cancellable once
     * started: the ratchet has advanced by then.
     */
    override suspend fun sendReaction(message: Message, recipientId: String, emoji: String?) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            reactionLock.withLock {
                val me = keyManager.getUserId() ?: throw IllegalStateException("No identity")
                val entity = messageDao.getById(message.id) ?: return@withLock
                // Only a message between the user and this contact.
                val peer = if (entity.isOutgoing) entity.recipientId else entity.senderId
                require(peer == recipientId) { "Not a message of this chat" }
                val previous = entity.myReaction
                if (previous == emoji) return@withLock
                messageDao.setMyReaction(entity.id, emoji)
                val to = if (entity.isOutgoing) ReceiptManager.relayMessageId(me, entity.id) else entity.id
                try {
                    sendUnstored(recipientId, ReactionPayload.encode(to, emoji, mine = entity.isOutgoing))
                } catch (e: Exception) {
                    if (messageDao.getById(entity.id)?.myReaction == emoji) messageDao.setMyReaction(entity.id, previous)
                    throw e
                }
            }
        }

    /**
     * Our message is emptied at once and shows as being unsent; then the contact is told, by an
     * [UnsendPayload] sent like a reaction (stored as no message). Until that reaches the relay it
     * goes again (ResendWorker: backing off for about a day, and again after every reconnect and
     * every start of the app), however old the message: an unsend that never arrives would leave
     * the words on the contact's phone. Not cancellable once started.
     */
    override suspend fun unsend(messageId: String) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        val entity = messageDao.getById(messageId) ?: return@withContext
        if (entity.isOutgoing && entity.state == MessageState.FAILED.name && takeBackUncompressed(entity)) return@withContext
        if (entity.groupId != null) return@withContext groups.get().unsend(messageId)
        require(entity.isOutgoing) { "Only our own messages can be unsent" }
        if (MessageState.valueOf(entity.state).isUnsent) return@withContext
        require(ownUnsendable(entity.state)) { "This message can't be unsent now" }
        // Claimed in one step: a resend that takes a failed message at this moment wins, and this
        // one stops (the user can unsend it once it's out), so nothing goes after its unsend.
        // The unsend to send is kept with the claim, apart from the row: deleting the message
        // (or its timer) before the relay has the unsend can't lose it.
        check(messageDao.claimUnsend(messageId, entity.state, entity.recipientId, System.currentTimeMillis())) { "The message is being sent" }
        wipeUnsent(messageDao, mediaStore, entity, MessageState.UNSENDING)
        // Our file needn't wait in the relay's store for anyone now.
        entity.attachmentId?.let { id -> runCatching { apiService.deleteAttachment(id) } }
        notePreviewUnsent(entity)
        if (!sendUnsend(messageId, entity.recipientId)) resend.schedule()
    }

    /**
     * Tells [recipientId] our message [messageId] is unsent; true once the relay has it (or there's
     * nobody to tell). Its row may be gone by now (deleted): the contact still has it.
     */
    private suspend fun sendUnsend(messageId: String, recipientId: String, outdated: MutableSet<String> = mutableSetOf()): Boolean {
        val me = keyManager.getUserId() ?: return false
        suspend fun done() {
            messageDao.deletePendingUnsend(messageId)
            messageDao.claimState(messageId, MessageState.UNSENDING.name, MessageState.UNSENT.name)
        }
        return try {
            sendUnstored(recipientId, UnsendPayload.encode(ReceiptManager.relayMessageId(me, messageId)), "unsend:$messageId")
            done()
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Unsend not sent yet: ${e.message}")
            if (e is com.sotto.app.domain.repository.PrekeysMissingException) outdated += recipientId
            // Someone whose account is gone has nothing left to take it from.
            if (conversationDao.getByContactId(recipientId)?.peerDeleted == true) {
                done()
                return true
            }
            false
        }
    }

    /**
     * Our unsends that didn't reach the relay yet, sent again; true while some still wait. Those to
     * someone found in this run to have an old Sotto ([outdated]) wait without another lookup.
     */
    private suspend fun sendPendingUnsends(outdated: MutableSet<String>): Boolean {
        var waiting = false
        for (pending in messageDao.getPendingUnsends()) {
            if (pending.recipientId in outdated || !sendUnsend(pending.messageId, pending.recipientId, outdated)) waiting = true
        }
        return waiting
    }

    /**
     * The chat list shows "You unsent a message" when [row] was its latest message. For a photo
     * of an album, when the album was: the photos left, or the album unsent ("You unsent 3 photos").
     */
    private suspend fun notePreviewUnsent(row: MessageEntity) {
        val conversation = conversationDao.getByIdOnce(row.conversationId) ?: return
        // An album's line is that of whichever of its photos came last, whichever was unsent.
        val album = messageDao.albumNow(row)
        val shownAt = conversation.lastMessageTimestamp ?: return
        if (shownAt !in (album?.timestamps ?: setOf(row.timestamp))) return
        val text = album?.lineAfterUnsend(context, row.isOutgoing)
            ?: context.getString(if (row.isOutgoing) R.string.chat_unsent_by_you else R.string.chat_unsent_preview)
        conversationDao.updatePreview(row.conversationId, text, shownAt, 0)
    }

    /**
     * Encrypt, sign and send [payload] to [recipientId] like a message, storing nothing. A fixed
     * [clientMessageId] makes a repeat (its answer was lost) one copy on the relay.
     */
    private suspend fun sendUnstored(
        recipientId: String,
        payload: String,
        clientMessageId: String = UUID.randomUUID().toString(),
        allowFirstUse: Boolean = true,
    ) {
        val senderId = keyManager.getUserId() ?: throw IllegalStateException("No identity")
        val envelope = encryptFor(recipientId, payload.toByteArray(Charsets.UTF_8), allowFirstUse)
        val sigPayload = buildMessageSigPayload(senderId, recipientId, envelope.nonce, envelope.ciphertext)
        apiService.sendMessage(
            SendMessageRequest(
                recipientId = recipientId,
                encryptedBody = Base64.encodeToString(envelope.ciphertext, Base64.NO_WRAP),
                nonce = Base64.encodeToString(envelope.nonce, Base64.NO_WRAP),
                signature = Base64.encodeToString(keyManager.sign(sigPayload), Base64.NO_WRAP),
                pqcSignature = signWithMlDsa(sigPayload),
                clientMessageId = clientMessageId,
            )
        )
    }

    /**
     * [sendUnstored] for what the app says by itself about a file sent or received. Whoever it is
     * to is a contact; one who isn't any more was removed meanwhile, and it doesn't add them again.
     */
    private suspend fun sendAboutFile(recipientId: String, payload: String) =
        sendUnstored(recipientId, payload, allowFirstUse = false)

    // ── Group copies (GroupTransport, ADR-32) ────────────────────────────────

    override suspend fun seal(peerId: String, plaintext: String): GroupTransport.Sealed {
        val me = keyManager.getUserId() ?: throw IllegalStateException("No identity")
        val envelope = encryptFor(peerId, plaintext.toByteArray(Charsets.UTF_8), allowFirstUse = false)
        val sigPayload = buildMessageSigPayload(me, peerId, envelope.nonce, envelope.ciphertext)
        return GroupTransport.Sealed(
            ciphertext = envelope.ciphertext,
            nonce = envelope.nonce,
            signature = Base64.encodeToString(keyManager.sign(sigPayload), Base64.NO_WRAP),
            pqcSignature = signWithMlDsa(sigPayload),
            usesPrekeys = com.sotto.app.crypto.ratchet.usesPrekeys(envelope.nonce),
        )
    }

    override suspend fun keysChanged(peerId: String, at: Long) {
        // In groups the user runs, the roster now vouches for the new keys. Later, on its own:
        // this can run while a group's lock is held (sealing a copy for that group).
        runCatching { groups.get().keysRotated(peerId) }
        keyLineLock.withLock {
            keyManager.setOwedKeyChange(peerId, at)
            writeOwedKeyChange(peerId)
        }
    }

    /** From reading what is owed to clearing it: a newer change can't be cleared with an older one's line. */
    private val keyLineLock = kotlinx.coroutines.sync.Mutex()

    override suspend fun showOwedKeyChange(peerId: String) {
        if (keyManager.getOwedKeyChange(peerId) != 0L) keyLineLock.withLock { writeOwedKeyChange(peerId) }
    }

    override suspend fun forgetOwedKeyChange(peerId: String) = keyLineLock.withLock {
        keyManager.clearOwedKeyChange(peerId)
        keyManager.endKeyChange(peerId)
    }

    private suspend fun writeOwedKeyChange(peerId: String) {
        try {
            val at = keyManager.getOwedKeyChange(peerId)
            if (at == 0L) return
            // Not for a member known only through a group: they have no chat with the user.
            if (contactDao.getByUserId(peerId)?.groupOnly == false) {
                // A chat the user deleted isn't brought back for this line: it waits for the next one.
                val conversationId = conversationDao.getByContactId(peerId)?.id ?: return
                messageDao.insert(MessageEntity(
                    id = "keychange-$peerId-$at", // the same if it's written again: one line
                    conversationId = conversationId,
                    senderId = peerId,
                    recipientId = keyManager.getUserId() ?: "",
                    encryptedBody = ByteArray(0),
                    nonce = ByteArray(0),
                    plaintext = "",
                    state = MessageState.KEY_ROTATED_REMOTE.name,
                    // Not [at]: with a history limit, a late line would be deleted before it's seen.
                    timestamp = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                    expiresAt = null,
                    isOutgoing = false,
                ))
            }
            keyManager.clearOwedKeyChange(peerId)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            com.sotto.app.util.Diag.i("MessageRepo", "Couldn't note new keys in the chat: ${e::class.simpleName}")
        }
    }

    override suspend fun post(peerId: String, sealed: GroupTransport.Sealed, clientMessageId: String) =
        apiService.sendMessage(
            SendMessageRequest(
                recipientId = peerId,
                encryptedBody = Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP),
                nonce = Base64.encodeToString(sealed.nonce, Base64.NO_WRAP),
                signature = sealed.signature,
                pqcSignature = sealed.pqcSignature,
                clientMessageId = clientMessageId,
            ),
        )

    override suspend fun deleteAttachment(attachmentId: String) {
        apiService.deleteAttachment(attachmentId)
    }

    override suspend fun upload(entity: MessageEntity, recipients: List<String>): MessageEntity =
        try {
            ensureUploaded(entity, recipients)
        } catch (e: com.sotto.app.data.remote.ApiHttpException) {
            // An HD copy the store won't take: the photo still goes, without it (as in a 1:1 chat).
            if (entity.mediaKind != MediaKind.PHOTO.wire || !isFinalRefusal(e)) throw e
            dropHd(entity)
        }

    override suspend fun markDelivered(messageId: String) {
        messageDao.updateState(messageId, MessageState.DELIVERED.name)
    }

    override suspend fun markSeen(messageId: String) {
        messageDao.updateState(messageId, MessageState.SEEN.name)
    }

    // Off the main thread, like sendMessage: a tap in the chat calls this.
    override suspend fun retryFailed(messageId: String) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { retryFailedInternal(messageId) }

    /** Messages left in SENDING by a process death can never complete: mark them FAILED (retryable). */
    override suspend fun failInterruptedSends() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        messageDao.getSendingMessages().forEach {
            // A send whose file a background job still owns isn't interrupted: it goes on.
            if (usesStore(it) && transfers.isQueued(it.id, up = true)) return@forEach
            // A group message's copies are sealed and kept: the outbox sends them on (the same bytes).
            // One whose file never got up (its job is gone) fails, and a retry uploads it again.
            if (it.groupId != null && !(usesStore(it) && it.mediaState == com.sotto.app.domain.model.FileState.UPLOADING.wire)) return@forEach
            uncompressedFails(it)
            messageDao.updateState(it.id, MessageState.FAILED.name)
        }
        // Files whose message is out but that no job is taking any further (one stopped by a
        // bug before 0.7.32, or lost with its process): the store, as for any direct failure.
        messageDao.getOutgoingFilesUnderway().forEach {
            if (transfers.isQueued(it.id, up = true)) return@forEach
            if (fileDrop.hasFile(storeName(it))) transfers.upload(it.id) else markSendFailed(it.id)
        }
        messageDao.getDownloadingMessages().forEach {
            if (!transfers.isQueued(it.id, up = false)) {
                messageDao.setMediaState(it.id, com.sotto.app.domain.model.FileState.REMOTE.wire)
            }
        }
        if (messageDao.getSendingGroupMessages().isNotEmpty()) groups.get().scheduleOutbox()
        // Unsends that didn't reach the relay before the app stopped.
        if (messageDao.countPendingUnsends() > 0) resend.schedule()
    }

    private suspend fun retryFailedInternal(messageId: String) {
        val entity = messageDao.getById(messageId) ?: return
        if (entity.groupId != null) return groups.get().retry(messageId)
        // A file whose message is out but that couldn't follow it: only the file goes again.
        if (entity.isOutgoing && entity.mediaState == com.sotto.app.domain.model.FileState.UNSENT.wire) {
            retryFile(messageId)
            return
        }
        // Only our own failed messages, claimed in one step: a double tap, or a tap while the
        // automatic resend has it, must not send a message twice at once.
        if (!entity.isOutgoing || entity.plaintext == null) return // Cannot retry without plaintext
        if (messageDao.claimState(messageId, MessageState.FAILED.name, MessageState.SENDING.name) == 0) return
        if (usesStore(entity)) {
            // Its upload resumes in the background, then the message goes.
            messageDao.setMediaState(messageId, com.sotto.app.domain.model.FileState.UPLOADING.wire)
            uploadOrRefuse(messageId, entity.recipientId)
            return
        }

        try {
            val retrySenderId = keyManager.getUserId() ?: throw IllegalStateException("No identity")
            val envelope = encryptFor(entity.recipientId, wirePayload(entity, retrySenderId).toByteArray(Charsets.UTF_8))

            val retrySigPayload = buildMessageSigPayload(retrySenderId, entity.recipientId, envelope.nonce, envelope.ciphertext)
            val retrySignature = keyManager.sign(retrySigPayload)
            val retryPqcSig = signWithMlDsa(retrySigPayload)

            val response = apiService.sendMessage(
                SendMessageRequest(
                    recipientId = entity.recipientId,
                    encryptedBody = Base64.encodeToString(envelope.ciphertext, Base64.NO_WRAP),
                    nonce = Base64.encodeToString(envelope.nonce, Base64.NO_WRAP),
                    signature = Base64.encodeToString(retrySignature, Base64.NO_WRAP),
                    pqcSignature = retryPqcSig,
                    // Same id as the first attempt: if that one reached the relay
                    // (only its response was lost) the relay keeps a single copy.
                    clientMessageId = messageId,
                )
            )
            messageDao.updateStateAndTimestamp(messageId, MessageState.SENT.name, response.timestamp)
            // From when the user first sent it: a message that failed and went again was that late.
            if (entity.mediaKind == null) deliveryLog.sent(entity.timestamp)
            // The message now sorts as the newest one (relay timestamp): show it in the list.
            updateConversationPreview(entity.conversationId, entity.recipientId, messageDao.previewOf(entity, context), response.timestamp)
        } catch (e: Exception) {
            messageDao.updateState(messageId, MessageState.FAILED.name)
            // Not for a contact with an old Sotto: a new run in 30 s, again and again, would look
            // their keys up all day. The one that's waiting backs off.
            if (e !is com.sotto.app.domain.repository.PrekeysMissingException) resend.schedule()
            throw e
        }
    }

    // What goes by itself, by the rules the chat shows "Sends when connected" by (AutoResend):
    // being sent now, failed one-to-one messages that go again, group messages with a copy that
    // goes again, unsends the relay doesn't have yet. Not what waits for a tap (older than a day,
    // files, blocked contacts).
    override suspend fun countUnsent(): Int {
        val now = System.currentTimeMillis()
        val since = now - AutoResend.WINDOW_MS
        return messageDao.countSendingSince(since) +
            resendDue(now).size +
            messageDao.countGroupMessagesRetrying(AutoResend.MAX_COPY_ATTEMPTS, since) +
            messageDao.countPendingUnsends()
    }

    /** Our failed one-to-one messages that go again by themselves (AutoResend). */
    private suspend fun resendDue(now: Long) = messageDao.getFailedOutgoingSince(now - AutoResend.WINDOW_MS).filter {
        it.plaintext != null &&
            AutoResend.oneToOneDue(it.timestamp, now, blockedUserDao.isBlocked(it.recipientId), usesStore(it))
    }

    override suspend fun resendFailed(): Boolean {
        val now = System.currentTimeMillis()
        // The same rule the chat shows "Not sent yet · Sends when connected" by (AutoResend).
        suspend fun due() = resendDue(now)
        // Contacts whose Sotto is too old: one lookup each is enough for a run.
        val outdated = mutableSetOf<String>()
        for (message in due()) {
            if (message.recipientId in outdated) continue
            try {
                retryFailed(message.id)
            } catch (_: com.sotto.app.domain.repository.PrekeysMissingException) {
                outdated += message.recipientId
            } catch (_: Exception) {
                // Still failed; the worker tries again later.
            }
        }
        val unsendsWaiting = sendPendingUnsends(outdated)
        return due().isNotEmpty() || unsendsWaiting
    }

    /**
     * What goes inside the encryption for our own message [entity]: its text, or for a
     * reply the [ReplyPayload] naming the original by the relay's id for it. That id is
     * the original's own id when [me] received it, or derived from our local id when we
     * sent it.
     */
    private suspend fun wirePayload(entity: MessageEntity, me: String, direct: Boolean = false): String {
        val replyTo = entity.replyToId
        val to = replyTo?.let { if (entity.replyToOwn) ReceiptManager.relayMessageId(me, it) else it }
        if (entity.mediaKind == MediaKind.FILE.wire) {
            // Offered phone to phone first: no id in the store yet.
            val id = if (direct) "" else entity.attachmentId ?: throw IllegalStateException("File not uploaded")
            val key = entity.mediaKey ?: throw IllegalStateException("File without a key")
            val reply = to?.let { MediaPayload.Reply(it, UnsendPayload.wireQuote(entity.replyQuote), entity.replyToOwn) }
            return com.sotto.app.domain.model.FilePayload.encode(
                id, key, entity.mediaName ?: "file", entity.mediaMime ?: "application/octet-stream",
                entity.mediaSize, entity.plaintext, reply, entity.thumbnail, entity.mediaDurationMs, direct,
            )
        }
        val media = entity.media()
        if (media != null) {
            val key = entity.mediaKey ?: throw IllegalStateException("Media without a key")
            val bytes = mediaStore.load(entity.id, key) ?: throw IllegalStateException("Media file missing")
            val reply = to?.let { MediaPayload.Reply(it, UnsendPayload.wireQuote(entity.replyQuote), entity.replyToOwn) }
            val hd = entity.hdKey?.let { key ->
                val id = entity.attachmentId ?: throw IllegalStateException("HD copy not uploaded")
                MediaPayload.Hd(id, key, entity.mediaSize)
            }
            return MediaPayload.encode(media.copy(size = 0, hd = false), bytes, entity.plaintext, reply, hd)
        }
        to ?: return entity.plaintext
        return ReplyPayload.encode(entity.plaintext, to, UnsendPayload.wireQuote(entity.replyQuote), mine = entity.replyToOwn)
    }

    /**
     * Our own message in [conversationId] whose relay id is [relayId], for a reply that
     * quotes it; null when it's gone. Only the newest few thousand are searched.
     */
    private suspend fun findOwnByRelayId(conversationId: String, me: String, relayId: String): String? =
        messageDao.getOutgoingIds(conversationId, OWN_REPLY_SEARCH_LIMIT)
            .firstOrNull { ReceiptManager.relayMessageId(me, it) == relayId }

    /**
     * Encrypt for a peer under the per-peer lock. Uses the existing session if
     * there is one; otherwise starts a new session with server keys that passed
     * [ContactKeyVerifier] (never raw server output).
     */
    private suspend fun encryptFor(peerId: String, plaintext: ByteArray, allowFirstUse: Boolean = true): EncryptedEnvelope =
        notingOutdated(peerId) { encryptWithSession(peerId, plaintext, allowFirstUse) }

    /** Contacts whose Sotto was too old for a new session the last time one was needed: the chat says what a message waits for. */
    private val outdatedContacts = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())

    override fun observeOutdated(contactId: String): Flow<Boolean> =
        outdatedContacts.map { contactId in it }.distinctUntilChanged()

    private inline fun <T> notingOutdated(peerId: String, block: () -> T): T = try {
        block().also { outdatedContacts.update { it - peerId } }
    } catch (e: com.sotto.app.domain.repository.PrekeysMissingException) {
        outdatedContacts.update { it + peerId }
        throw e
    }

    /** [peerId] turns out to have updated: what waited for that, in groups too, goes now. */
    private fun sendWhatWaited(peerId: String) {
        outdatedContacts.update { it - peerId }
        groups.get().forgetOutdated(peerId)
        resend.retryNow()
    }

    private suspend fun encryptWithSession(peerId: String, plaintext: ByteArray, allowFirstUse: Boolean): EncryptedEnvelope {
        val peerMutex = peerLocks.computeIfAbsent(peerId) { kotlinx.coroutines.sync.Mutex() }
        return peerMutex.withLock {
            val contact = contactDao.getByUserId(peerId)
            val existing = contact?.let { PeerKeys(peerId, it.publicIdentityKey) }
            val peer = if (existing != null && cryptoEngine.hasSendableSession(existing)) {
                // A session bound to the stored identity key can send: no new keys
                // needed. Anything else (no session, identity key differs, no
                // sending chain) starts a new session and must go through the
                // verified-keys path below so the ML-KEM key and downgrade latch apply.
                if (cryptoEngine.moveNeedsKeys(existing)) offerMoveLater(peerId)
                existing
            } else {
                val keys = verifiedKeysForNewSession(peerId, allowFirstUse)
                // Verified keys always have ML-KEM (VerifiedKeys.parse); a session needs it.
                if (keys.pqcEncapsulationKey.isEmpty()) throw SecurityException("No ML-KEM key for ${peerId.take(8)}")
                keys.toPeerKeys()
            }
            val envelope = try {
                cryptoEngine.encrypt(peer, plaintext)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException || peer !== existing || cryptoEngine.hasSendableSession(existing)) throw e
                // A check elsewhere (a call, a receipt) just found new keys of theirs. It
                // moves the sessions first and the contact after, so the contact may still have the old ones.
                cryptoEngine.encrypt(verifiedKeysForNewSession(peerId, allowFirstUse).toPeerKeys(), plaintext)
            }
            recordSessionPqcStatus(peerId)
            envelope
        }
    }

    /** Throws if a message to [peerId] would need a new session and none can start now. */
    private suspend fun requireSession(peerId: String) = notingOutdated(peerId) { checkSession(peerId) }

    private suspend fun checkSession(peerId: String) {
        val contact = contactDao.getByUserId(peerId)
        if (contact != null && cryptoEngine.hasSendableSession(PeerKeys(peerId, contact.publicIdentityKey))) return
        if (verifiedKeysForNewSession(peerId).toPeerKeys().prekeys == null) {
            throw com.sotto.app.domain.repository.PrekeysMissingException(peerId)
        }
    }

    /**
     * Starts [messageId]'s upload in the background, and throws if the contact's Sotto is too old, so the
     * chat can say so. The job is there first, for an app closed meanwhile: it finds out too, and fails the
     * message before uploading anything ([finishSend]). Any other problem is the job's, which tries again.
     */
    private suspend fun uploadOrRefuse(messageId: String, recipientId: String, onQueued: () -> Unit = {}) {
        transfers.upload(messageId)
        onQueued() // what follows asks the relay, which may take a while
        try {
            requireSession(recipientId)
        } catch (e: Exception) {
            if (e is com.sotto.app.domain.repository.PrekeysMissingException || e is kotlinx.coroutines.CancellationException) throw e
        }
    }

    private val moveLookups =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    private val moveLookupTurn = kotlinx.coroutines.sync.Mutex()

    @androidx.annotation.VisibleForTesting
    internal var moveLookupGapMs = 6_000L

    /**
     * Offer to move a running chat to a new session. No message waits for the keys, or fails without them.
     * One at a time and at most ten a minute: a group's members can all be due at once, and the relay
     * takes a limited number of lookups a minute from one address.
     */
    private fun offerMoveLater(peerId: String) = moveLookups.launch {
        moveLookupTurn.withLock {
            offerMove(peerId)
            kotlinx.coroutines.delay(moveLookupGapMs)
        }
    }

    private suspend fun offerMove(peerId: String) {
        try {
            keyVerifier.unchangedKeys(peerId)?.let { cryptoEngine.offerMove(it.toPeerKeys()) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "No new session offered now: ${e.message}")
        }
    }

    /** Keys for starting a new outbound session. Throws if they cannot be trusted. */
    private suspend fun verifiedKeysForNewSession(peerId: String, allowFirstUse: Boolean = true): VerifiedKeys {
        return when (val check = keyVerifier.check(peerId)) {
            is KeyCheck.Known -> {
                check.keys
            }
            is KeyCheck.Unknown -> {
                // A group copy never trusts the relay's keys: the member must be pinned. Nor does a word about
                // a file ([sendAboutFile]).
                if (!allowFirstUse) throw SecurityException("No keys pinned for ${peerId.take(8)}")
                // Sending to someone never added or seen: trust on first use.
                contactDao.upsert(check.keys.toNewContact(verified = false))
                check.keys
            }
            // An update wouldn't help here: not what the chat should say a message waits for.
            is KeyCheck.Mismatch -> {
                outdatedContacts.update { it - peerId }
                throw SecurityException("Keys for ${peerId.take(8)} changed and could not be verified (${check.reason})")
            }
            KeyCheck.Unavailable -> throw IllegalStateException("Could not fetch keys for ${peerId.take(8)}")
            KeyCheck.NotFound -> {
                outdatedContacts.update { it - peerId }
                throw IllegalStateException("${peerId.take(8)} no longer exists on the server")
            }
        }
    }

    /** Mirror the current session's PQC status into the UI flag and the downgrade latch. */
    private suspend fun recordSessionPqcStatus(peerId: String) {
        val pqc = cryptoEngine.sessionInfo(peerId)?.pqcEstablished ?: return
        keyManager.setPeerPqcEstablished(peerId, pqc)
        if (pqc) contactDao.setPqcEstablished(peerId)
    }

    override suspend fun loadMedia(messageId: String): ByteArray? {
        val entity = messageDao.getById(messageId) ?: return null
        val key = entity.mediaKey ?: return null
        return mediaStore.load(messageId, key)
    }

    override suspend fun deleteMessage(messageId: String) {
        messageDao.delete(messageId)
        runCatching { mediaStore.delete(messageId) }
    }

    override suspend fun deleteMessagesOlderThan(conversationId: String, timestampMillis: Long) {
        messageDao.deleteOlderThan(conversationId, timestampMillis)
    }

    /** One fetch at a time; see [PendingFetchGate]. */
    private val fetchGate = PendingFetchGate(
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    )

    override suspend fun fetchPendingFromServer() = fetchGate.fetchOrRequest(::fetchPendingInternal)

    override suspend fun fetchPendingAndWait() = fetchGate.fetchAndWait(::fetchPendingInternal)

    private suspend fun fetchPendingInternal() {
        pruneInMemoryMaps()
        val localUserId = keyManager.getUserId() ?: return

        // The server returns at most one page (oldest first); keep going while
        // full pages make progress so a backlog can't starve newer messages.
        var pages = 0
        var pageSize = PENDING_PAGE_SIZE
        // Each message is processed once per fetch: a held one (not ACKed) comes back on the next
        // page too, and processing it again would count its hold twice.
        val processed = HashSet<String>()
        while (true) {
            val pending = if (pageSize == PENDING_PAGE_SIZE) apiService.fetchPendingMessages() else apiService.fetchPendingMessages(pageSize)
            if (pending.isEmpty()) return
            val relayNow = apiService.relayTimeOfLastFetch()

            val receivedIds = mutableListOf<String>()
            for (dto in pending) {
                if (!processed.add(dto.messageId)) continue
                // Each message is processed without cancellation: once decrypt has
                // consumed (and persisted) the message key, the plaintext must reach
                // the database, or it is lost for good (re-delivery only yields a
                // duplicate). Cancellation takes effect between messages.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    processPendingMessage(dto, localUserId, receivedIds)
                }
            }

            if (receivedIds.isNotEmpty()) {
                apiService.acknowledgeMessages(AckRequest(receivedIds))
                // Late only for what arrived now: a held message, back on every sync, isn't news.
                noticeLateDelivery(pending.filter { it.messageId in receivedIds }, relayNow)
            }
            pages++
            // A full small page with nothing to ACK: held messages at the front of the queue (keys
            // not fetched yet, a missing post-quantum signature) would block everything behind
            // them. Look past them once, with a page as large as before small pages.
            if (receivedIds.isEmpty() && pending.size >= pageSize && pageSize < WIDE_PAGE_SIZE) {
                pageSize = WIDE_PAGE_SIZE
                continue
            }
            if (pending.size < pageSize || receivedIds.isEmpty() || pages >= MAX_PAGES_PER_FETCH) return
        }
    }

    /** The oldest of [pending] waited on the relay past the threshold before [relayNow] (LateDelivery). */
    private fun noticeLateDelivery(pending: List<com.sotto.app.data.remote.dto.PendingMessageDto>, relayNow: Long?) {
        relayNow ?: return
        val oldest = pending.minOfOrNull { it.timestamp }?.takeIf { it > 0 } ?: return
        val waited = relayNow - oldest
        if (waited >= com.sotto.app.connection.LateDelivery.THRESHOLD_MS) backgroundOffers.noticedLate(waited)
    }

    /** Verify, decrypt and store one pending message; adds its id to [receivedIds] when it may be ACKed. */
    private suspend fun processPendingMessage(
        dto: com.sotto.app.data.remote.dto.PendingMessageDto,
        localUserId: String,
        receivedIds: MutableList<String>,
    ) {
        // Blocked sender: drop (and ACK) before anything else — no decryption, no
        // notification, no message request, no new contact.
        if (blockedUserDao.isBlocked(dto.senderId)) {
            receivedIds.add(dto.messageId)
            return
        }

        // Check for control messages (session_reset / account_deleted)
        if (handleControlMessage(dto, receivedIds)) return

        // Already stored under this id: a resend after the sender lost the relay's
        // answer (the relay derives the id from the sender's local id). Keep the
        // copy we have rather than replacing it (and its seen state).
        if (messageDao.getById(dto.messageId) != null) {
            receivedIds.add(dto.messageId)
            return
        }

        var contact = contactDao.getByUserId(dto.senderId)
        // What is gone once this message is stored was removed meanwhile ([sentAway]).
        val before = KnownBefore(contact = contact != null, request = conversationDao.getByContactId(dto.senderId)?.isApproved == false)

        val envelope = try {
            EncryptedEnvelope(
                ciphertext = Base64.decode(dto.encryptedBody, Base64.NO_WRAP),
                nonce = Base64.decode(dto.nonce, Base64.NO_WRAP),
            )
        } catch (_: IllegalArgumentException) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo",
                "Rejecting message with invalid Base64 from ${dto.senderId.take(8)}")
            storeRejected(dto.messageId, dto.senderId, localUserId, dto.timestamp, before)
            receivedIds.add(dto.messageId)
            return
        }

        // Signatures are mandatory.
        if (dto.signature.isEmpty()) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Rejecting unsigned message from ${dto.senderId.take(8)}")
            storeRejected(dto.messageId, dto.senderId, localUserId, dto.timestamp, before)
            receivedIds.add(dto.messageId)
            return
        }

        // ── Resolve the sender's keys and verify signatures ──────────
        // Known contacts are verified against the STORED keys. The server is
        // only consulted if that fails (possible endorsed rotation) or if the
        // sender is unknown (trust on first use, contact stays unverified).
        val sigPayload = buildMessageSigPayload(dto.senderId, localUserId, envelope.nonce, envelope.ciphertext)
        var newSenderKeys: VerifiedKeys? = null
        var sigCheck = contact?.let { checkSignatures(sigPayload, dto.signature, dto.pqcSignature, it.publicSigningKey, it.pqcSigningKey) }

        if (contact == null || sigCheck == SigCheck.INVALID) {
            when (val check = keyVerifier.check(dto.senderId)) {
                is KeyCheck.Known -> {
                    // Rotated, or the ML-DSA key backfilled for a legacy contact: check again. Always,
                    // as another check at the same time may have taken up the new keys already.
                    contact = check.contact
                    sigCheck = checkSignatures(sigPayload, dto.signature, dto.pqcSignature,
                        check.contact.publicSigningKey, check.contact.pqcSigningKey)
                }
                is KeyCheck.Unknown -> {
                    newSenderKeys = check.keys
                    sigCheck = checkSignatures(sigPayload, dto.signature, dto.pqcSignature,
                        check.keys.publicSigningKey, check.keys.pqcSigningKey)
                }
                is KeyCheck.Mismatch -> {
                    if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo",
                        "Rejecting message: unverifiable key change for ${dto.senderId.take(8)} (${check.reason})")
                    storeRejected(dto.messageId, dto.senderId, localUserId, dto.timestamp, before)
                    receivedIds.add(dto.messageId)
                    return
                }
                KeyCheck.NotFound -> {
                    // The sender's account no longer exists, so its keys can never be
                    // fetched and the message can never be verified. Drop (ACK) it, or
                    // it is re-fetched (and blocks the queue) until the server TTL.
                    if (contact != null) storeRejected(dto.messageId, dto.senderId, localUserId, dto.timestamp, before)
                    receivedIds.add(dto.messageId)
                    return
                }
                KeyCheck.Unavailable -> {
                    // Can't fetch the sender's keys right now (unknown sender, or a
                    // known one whose signature only verifies against rotated keys).
                    // Retry on the next sync without ACKing instead of rejecting a
                    // possibly genuine message because of a network blip.
                    return
                }
            }
        }

        when (sigCheck) {
            SigCheck.VALID -> Unit
            SigCheck.PQC_MISSING -> {
                // Missing ML-DSA signature from a PQC-capable sender. Possibly a
                // timing issue (sent before the sender's PQC upgrade completed):
                // skip without ACKing; permanently reject after a few syncs.
                val misses = receiveRetries.bump(pqcKey(dto.messageId))
                if (misses >= MAX_PQC_SIG_MISS_RETRIES) {
                    receiveRetries.clear(pqcKey(dto.messageId))
                    storeRejected(dto.messageId, dto.senderId, localUserId, dto.timestamp, before)
                    receivedIds.add(dto.messageId)
                }
                return
            }
            SigCheck.INVALID, null -> {
                // Forged or corrupted. This is an authentication failure, not a
                // session problem: never count it toward a session reset.
                if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Signature verification failed for ${dto.messageId}")
                storeRejected(dto.messageId, dto.senderId, localUserId, dto.timestamp, before)
                receivedIds.add(dto.messageId)
                return
            }
        }

        val senderIdentityKey = contact?.publicIdentityKey ?: newSenderKeys!!.publicIdentityKey

        val peerMutex = peerLocks.computeIfAbsent(dto.senderId) { kotlinx.coroutines.sync.Mutex() }
        val plaintext = try {
            peerMutex.withLock {
                cryptoEngine.decrypt(PeerKeys(dto.senderId, senderIdentityKey), envelope)
            }
        } catch (e: DuplicateMessageException) {
            // Replay or duplicate delivery: drop silently. Must NOT trigger a
            // session reset, or the relay could break sessions at will.
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Dropping duplicate message ${dto.messageId}")
            receivedIds.add(dto.messageId)
            return
        } catch (e: LostMessageException) {
            // It came after its keys were deleted. Trying again won't help, and the session is
            // fine: no reset.
            storeUndecryptable(dto.messageId, dto.senderId, localUserId, dto.timestamp, before)
            receiveRetries.clear(decryptKey(dto.messageId))
            receivedIds.add(dto.messageId)
            return
        } catch (e: Exception) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.e("MessageRepo", "Decrypt failed from ${dto.senderId}: ${e.message}", e)
            countDecryptFailure(dto.messageId, dto.senderId, localUserId, dto.timestamp, before, receivedIds)
            return
        }
        // A message that went through: its earlier tries, if any, are forgotten.
        if (receiveRetries.count(decryptKey(dto.messageId)) > 0) receiveRetries.clear(decryptKey(dto.messageId))
        if (receiveRetries.count(pqcKey(dto.messageId)) > 0) receiveRetries.clear(pqcKey(dto.messageId))
        // Their session works again: should it break later, it needs a new reset.
        sessionResetSentTo.remove(dto.senderId)
        // They have updated and wrote first: what waited for that can go in the session they began.
        // One begun by an old Sotto is only read, and doesn't count.
        if (dto.senderId in outdatedContacts.value && cryptoEngine.hasSendableSession(PeerKeys(dto.senderId, senderIdentityKey))) {
            sendWhatWaited(dto.senderId)
        }

        val plaintextStr = String(plaintext, Charsets.UTF_8)
        // A group packet (ADR-32): the group decides, before anything one-to-one happens. A
        // sender we have no keys pinned for gets no contact or chat from it; the group pins
        // their keys only if they're the ones its admin vouched for.
        if (GroupPacketCodec.isGroup(plaintextStr)) {
            // A contact saved before fingerprints: fill it in from the keys we trust first.
            val pinnedFp = contact?.let { c ->
                c.keyFingerprint ?: run {
                    runCatching { keyVerifier.check(c.userId) }
                    contactDao.getByUserId(c.userId)?.keyFingerprint
                }
            }
            try {
                groups.get().receive(
                    GroupRepositoryImpl.Inbound(
                        relayId = dto.messageId,
                        sender = dto.senderId,
                        plaintext = plaintextStr,
                        timestamp = dto.timestamp,
                        senderFingerprint = pinnedFp ?: newSenderKeys?.fingerprintHex.orEmpty(),
                        newSenderKeys = newSenderKeys,
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // receive keeps what it can't take now; anything left is logged, never retried
                // into a duplicate (its ratchet key is used up).
                if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.e("MessageRepo", "Group packet failed: ${e.message}", e)
            }
            if (contactDao.getByUserId(dto.senderId) != null) recordSessionPqcStatus(dto.senderId)
            receivedIds.add(dto.messageId)
            return
        }

        // A call of theirs that never rang here: it goes in the call history as missed. Not from
        // someone who isn't a contact yet: only a call that reaches this phone makes a stranger's
        // message request ([noteUnacceptedCall]).
        if (MissedCallPayload.isMissedCall(plaintextStr)) {
            if (newSenderKeys == null) {
                recordSessionPqcStatus(dto.senderId)
                MissedCallPayload.decode(plaintextStr)?.let { callId ->
                    try {
                        calls.get().recordMissedCallNotice(dto.senderId, callId, dto.timestamp)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Taken all the same: its ratchet key is used up, it can't be read again.
                        if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.e("MessageRepo", "Missed-call notice failed: ${e.message}", e)
                    }
                }
            }
            receivedIds.add(dto.messageId)
            return
        }

        if (newSenderKeys != null) {
            // First contact from this sender, signature and decryption both OK.
            val newcomer = newSenderKeys.toNewContact(verified = false)
            contact = newcomer
            // Rejected, removed or blocked since the look at the start (their keys may have been
            // looked up on the relay meanwhile): they don't become a contact.
            val gone = arrivals.take {
                sentAway(dto.senderId, before).also { if (!it) contactDao.upsert(newcomer) }
            }
            if (gone) {
                receivedIds.add(dto.messageId)
                return
            }
        }
        recordSessionPqcStatus(dto.senderId)

        // The name the sender chose, not chat text: apply it and store no message.
        if (ProfilePayload.isProfile(plaintextStr)) {
            applyReceivedProfile(dto.senderId, plaintextStr, dto.timestamp, KnownBefore(contact = true, request = before.request))
            receivedIds.add(dto.messageId)
            return
        }
        // A direct transfer's handshake, or a file that went to the store after all.
        if (com.sotto.app.domain.model.DirectPayload.isDirect(plaintextStr)) {
            applyDirect(dto.senderId, localUserId, plaintextStr)
            receivedIds.add(dto.messageId)
            return
        }
        if (com.sotto.app.domain.model.FileUpdatePayload.isUpdate(plaintextStr)) {
            applyFileUpdate(dto.senderId, localUserId, plaintextStr)
            receivedIds.add(dto.messageId)
            return
        }
        // An unsend: the message it names is emptied, and it's no message of its own.
        if (UnsendPayload.isUnsend(plaintextStr)) {
            applyReceivedUnsend(dto.senderId, plaintextStr)
            receivedIds.add(dto.messageId)
            return
        }
        // A reaction: it goes on the message it names, and is no message of its own.
        if (ReactionPayload.isReaction(plaintextStr)) {
            applyReceivedReaction(dto.senderId, localUserId, plaintextStr)
            receivedIds.add(dto.messageId)
            return
        }

        // Decided, stored, counted and notified in one turn against a request being accepted
        // (ArrivalTurn): a photo isn't refused for a request accepted meanwhile, and Accept
        // doesn't count the message twice, nor take its notification away and post it again.
        var stored: MessageEntity? = null
        try {
            arrivals.take take@{
                // Rejected, removed or blocked while this message was on its way here: it goes too,
                // rather than bring them back.
                if (sentAway(dto.senderId, KnownBefore(contact = true, request = before.request))) {
                    receivedIds.add(dto.messageId)
                    return@take
                }
                val conversationId = getOrCreateConversationId(dto.senderId)

                // A reply: keep its text, and point at the original when this phone has it.
                // "mine" is the sender's: the original is theirs, so it has the relay's id here.
                // A voice message or photo carries the same reply fields, and its caption as text.
                val sentMedia = MediaPayload.decode(plaintextStr)
                val sentFile = if (sentMedia == null) com.sotto.app.domain.model.FilePayload.decode(plaintextStr) else null
                val reply = when {
                    sentMedia != null -> sentMedia.reply?.let { ReplyPayload.Decoded(sentMedia.caption, it.to, it.quote, it.mine) }
                    sentFile != null -> sentFile.reply?.let { ReplyPayload.Decoded(sentFile.caption, it.to, it.quote, it.mine) }
                    else -> ReplyPayload.decode(plaintextStr)
                }
                // Someone whose message request isn't accepted yet may only send text: a voice
                // message, photo or file from them is neither stored nor downloadable, only noted.
                val fromRequest = conversationDao.getByContactId(dto.senderId)?.isApproved != true
                val refused = if (fromRequest) sentMedia?.media?.kind ?: sentFile?.let { MediaKind.FILE } else null
                val media = sentMedia.takeIf { refused == null }
                val file = sentFile.takeIf { refused == null }
                val messageText = when {
                    refused != null -> requestMediaNote(refused, sentMedia?.caption ?: sentFile?.caption.orEmpty()).resolve(context)
                    media != null -> media.caption
                    file != null -> file.caption
                    reply != null -> reply.text
                    // A newer Sotto's payload, or a malformed one: a note, never the raw payload.
                    UnknownPayload.isUnknown(plaintextStr) -> context.getString(UnknownPayload.NOTE)
                    else -> plaintextStr
                }
                val replyToId = reply?.let {
                    if (it.mine) it.to else findOwnByRelayId(conversationId, localUserId, it.to) ?: it.to
                }
                // Stored before its row; if storing fails the message isn't ACKed and comes again.
                val mediaKey = media?.let { mediaStore.save(dto.messageId, it.bytes) }

                val entity = MessageEntity(
                    id = dto.messageId,
                    conversationId = conversationId,
                    senderId = dto.senderId,
                    recipientId = localUserId,
                    // Not the envelope: the text is kept, and a photo or voice message would be in it twice.
                    encryptedBody = ByteArray(0),
                    nonce = ByteArray(0),
                    plaintext = messageText,
                    state = MessageState.DELIVERED.name,
                    timestamp = dto.timestamp,
                    expiresAt = disappearingExpiry(),
                    isOutgoing = false,
                    replyToId = replyToId,
                    // The quoted message was unsent here already: its words don't come back with the reply.
                    replyQuote = reply?.let { r ->
                        if (replyToId?.let { messageDao.getById(it) }?.let { MessageState.valueOf(it.state).isUnsent } == true) UnsendPayload.UNSENT_QUOTE else r.quote
                    },
                    replyToOwn = reply != null && !reply.mine,
                    mediaKind = media?.media?.kind?.wire ?: file?.let { MediaKind.FILE.wire },
                    mediaMime = media?.media?.mime ?: file?.mime,
                    mediaKey = mediaKey ?: file?.key,
                    mediaDurationMs = media?.media?.durationMs ?: file?.durationMs ?: 0,
                    mediaWidth = media?.media?.width ?: 0,
                    mediaHeight = media?.media?.height ?: 0,
                    mediaName = file?.name,
                    mediaSize = file?.size ?: media?.hd?.size ?: 0,
                    mediaState = when {
                        file?.direct == true && file.id.isEmpty() -> com.sotto.app.domain.model.FileState.DIRECT.wire
                        file != null || media?.hd != null -> com.sotto.app.domain.model.FileState.REMOTE.wire
                        else -> null
                    },
                    attachmentId = file?.id?.ifEmpty { null } ?: media?.hd?.id,
                    hdKey = media?.hd?.key,
                    thumbnail = file?.thumbnail,
                    albumId = media?.media?.album,
                    albumIndex = media?.media?.albumIndex ?: 0,
                )
                messageDao.insert(entity)
                receivedIds.add(dto.messageId)
                stored = entity
                val shownText = messageDao.previewOf(entity, context)

                // Asked and counted in one step against the chat being opened ([clearOpenedChatUnread]).
                val isActive = openChatCount.withLock {
                    val open = conversationId == activeConversationId
                    updateConversationPreview(
                        conversationId,
                        dto.senderId,
                        shownText,
                        dto.timestamp,
                        incrementUnread = !open,
                    )
                    open
                }

                // Show notification for messages outside the active conversation
                if (!isActive) {
                    val senderName = contactDao.getByUserId(dto.senderId)?.displayName
                        ?: dto.senderId.take(8)
                    notificationManager.showMessageNotification(
                        senderId = dto.senderId,
                        senderName = senderName,
                        messageBody = shownText,
                        conversationId = conversationId,
                    )
                }
            }
        } catch (e: Throwable) {
            // Even when counting or notifying it failed, or it was stopped: it is stored, and won't come again.
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { answerDirectOffer(stored, dto.senderId, dto.messageId) }
            } catch (other: Throwable) {
                e.addSuppressed(other)
            }
            throw e
        }
        // After the turn: saying no to a direct file goes over the network.
        answerDirectOffer(stored, dto.senderId, dto.messageId)
    }

    /** A file offered phone to phone, [entity] as stored: take it, or say no. */
    private suspend fun answerDirectOffer(entity: MessageEntity?, senderId: String, messageId: String) {
        if (entity?.mediaState != com.sotto.app.domain.model.FileState.DIRECT.wire) return
        // Removed or blocked right after it was stored: no answer to them.
        if (directFromSentAway(messageId, senderId)) return
        // Take it when we may (our own consent, Wi-Fi); else say no at once, so the sender
        // puts it in the store without waiting.
        if (mayAcceptDirect(senderId)) {
            transfers.receiveDirect(messageId)
        } else {
            runCatching {
                sendAboutFile(senderId, com.sotto.app.domain.model.DirectPayload.encode(messageId, com.sotto.app.domain.model.DirectPayload.Kind.NO))
            }
        }
    }

    /**
     * A contact sent the name they chose (a nickname the user gave them still wins). If this
     * is the first we hear from them, they just added the user: their message request is
     * created now, under that name, with a notification.
     */
    private suspend fun applyReceivedProfile(senderId: String, plaintext: String, timestamp: Long, before: KnownBefore) {
        val name = ProfilePayload.decodeName(plaintext) ?: return
        val firstContact = conversationDao.getByContactId(senderId) == null
        contactNames.setProfileName(senderId, name)
        if (!firstContact) return

        val wantsToConnect = context.getString(R.string.chat_preview_wants_to_connect)
        // In one turn with Accept (ArrivalTurn), so no request is accepted between this look and
        // its notification.
        arrivals.take take@{
            // Rejected, removed or blocked since: no new request.
            if (sentAway(senderId, before)) return@take
            val (conversationId, madeHere) = obtainConversation(senderId)
            // Notified when this made their chat (a request, or a verified contact's chat back),
            // or it is a request still. Not a chat made accepted meanwhile (the user added them
            // here): there is no request to answer.
            val notify = madeHere || conversationDao.getByIdOnce(conversationId)?.isApproved == false
            val isActive = conversationId == activeConversationId
            // A line for the chat list, not a message: it isn't counted as unread. What they write
            // counts itself, so their first message is one unread message, not two. Not on a chat
            // made accepted meanwhile: no request there.
            if (notify) updateConversationPreview(conversationId, senderId, wantsToConnect, timestamp)
            if (!isActive && notify) {
                notificationManager.showMessageNotification(
                    senderId = senderId,
                    senderName = contactDao.getByUserId(senderId)?.displayName ?: senderId.take(8),
                    messageBody = wantsToConnect,
                    conversationId = conversationId,
                )
            }
        }
    }

    override suspend fun noteUnacceptedCall(
        callerId: String,
        callId: String,
        at: Long,
        stranger: com.sotto.app.data.local.entity.ContactEntity?,
        notify: Boolean,
        hadRequest: Boolean,
    ) {
        // [stranger] had no contact to remove; they may have written meanwhile, and have one now.
        val before = KnownBefore(contact = stranger == null, request = hadRequest || conversationDao.getByContactId(callerId)?.isApproved == false)
        // In one turn with Accept, Reject and Block (ArrivalTurn), as a message of theirs.
        arrivals.take take@{
            if (sentAway(callerId, before)) return@take
            if (stranger != null && contactDao.getByUserId(callerId) == null) contactDao.upsert(stranger)
            val id = "call-$callId"
            if (messageDao.getById(id) != null) return@take
            // A call isn't a scan of the user's live QR code.
            val conversationId = obtainConversation(callerId, mayBeScan = false).first
            messageDao.insert(MessageEntity(
                id = id,
                conversationId = conversationId,
                senderId = callerId,
                recipientId = keyManager.getUserId() ?: "",
                encryptedBody = ByteArray(0),
                nonce = ByteArray(0),
                plaintext = "0",
                state = MessageState.CALL_MISSED.name,
                timestamp = at,
                expiresAt = null,
                isOutgoing = false,
            ))
            // Accepted while the call was being checked: a missed call like any other.
            val accepted = conversationDao.getByIdOnce(conversationId)?.isApproved == true
            val preview = if (accepted) R.string.call_history_missed else R.string.chat_preview_tried_to_call
            conversationDao.updatePreviewIfLatest(conversationId, context.getString(preview), at)
            if (notify) notificationManager.showMissedCallNotification(
                callerId = callerId,
                callerName = contactDao.getByUserId(callerId)?.displayName ?: callerId.take(8),
                conversationId = conversationId,
                unaccepted = !accepted,
            )
        }
    }

    /**
     * A contact reacted to a message of their chat (or took their reaction back). Dropped
     * when that message isn't on this phone any more, or isn't one of that chat. A reaction
     * to one of the user's own messages is notified, as on WhatsApp, but isn't counted
     * as unread and doesn't change the chat's preview.
     */
    private suspend fun applyReceivedReaction(senderId: String, me: String, plaintext: String) {
        val reaction = ReactionPayload.decode(plaintext) ?: return
        // In one turn with the chat being deleted (ArrivalTurn): a notification posted after that
        // would open the deleted chat.
        arrivals.take { storeReaction(senderId, me, reaction) }
    }

    private suspend fun storeReaction(senderId: String, me: String, reaction: ReactionPayload.Decoded) {
        if (sentAway(senderId)) return
        val conversation = conversationDao.getByContactId(senderId) ?: return
        // "mine" is the sender's: their own message, stored here under the relay's id.
        val targetId = if (reaction.mine) reaction.to else findOwnByRelayId(conversation.id, me, reaction.to) ?: return
        val target = messageDao.getById(targetId) ?: return
        // Only the contact's reactions arrive here (the user's own are stored when sent).
        // "mine" is theirs, so the target is the user's message exactly when it's false.
        if (target.conversationId != conversation.id || target.isOutgoing == reaction.mine) return
        // A reaction that crossed the unsend on its way: nothing left to react to.
        if (MessageState.valueOf(target.state).isUnsent) return
        if (!reaction.mine && target.recipientId != senderId) return
        if (reaction.mine && target.senderId != senderId) return
        messageDao.setTheirReaction(target.id, reaction.emoji)

        val emoji = reaction.emoji ?: return
        if (!target.isOutgoing || !conversation.isApproved || conversation.id == activeConversationId) return
        notificationManager.showMessageNotification(
            senderId = senderId,
            senderName = contactDao.getByUserId(senderId)?.displayName ?: senderId.take(8),
            messageBody = reactionNotificationText(emoji, quotedInReaction(target) { it.preview(context) }).resolve(context),
            conversationId = conversation.id,
            isReaction = true,
            reactionTo = target.id,
        )
    }

    /**
     * A contact unsent a message they sent us (ADR-36): it's emptied, only a note stays, and its
     * notification (if it shows) no longer lists it. Dropped when that message isn't on this phone
     * (any more), isn't theirs, or isn't one of their chat.
     */
    private suspend fun applyReceivedUnsend(senderId: String, plaintext: String) {
        val target = messageDao.getById(UnsendPayload.decode(plaintext) ?: return) ?: return
        val conversation = conversationDao.getByContactId(senderId) ?: return
        if (target.isOutgoing || target.senderId != senderId || target.groupId != null || target.conversationId != conversation.id) return
        if (!receivedUnsendable(target.state)) return
        // Emptied, and one fewer unread if the chat counted it.
        wipeReceivedUnsent(messageDao, mediaStore, target)
        // Nor more unread than there are messages for it: a count left too high is put right here.
        if (target.state == MessageState.DELIVERED.name) conversationDao.capUnreadToUnseen(conversation.id)
        // Its file is no longer anyone's to fetch (the sender drops it from the store too).
        target.attachmentId?.let { id -> runCatching { apiService.deleteAttachment(id) } }
        notePreviewUnsent(target)
        // Whether it was counted or not: a notification can show a message the count doesn't
        // cover (one that came as the chat was being closed), and an unsent message's words
        // mustn't stay in the shade.
        if (conversation.id != activeConversationId) {
            try {
                notificationManager.refreshAfterUnsend(
                    conversation.id, senderId, contactDao.getByUserId(senderId)?.displayName ?: senderId.take(8),
                ) { isUnansweredRequest(conversation.id) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // The message is unsent all the same.
            }
        }
    }

    private enum class SigCheck { VALID, INVALID, PQC_MISSING }

    /**
     * Verify the Ed25519 and the ML-DSA-65 signature: both are required. A sender we hold no
     * ML-DSA key for can't be verified ([SigCheck.INVALID]: the callers look the keys up again,
     * which backfills a legacy contact's key from a matching bundle).
     */
    private suspend fun checkSignatures(
        payload: ByteArray,
        signatureB64: String,
        pqcSignatureB64: String,
        signingKey: ByteArray,
        pqcSigningKey: ByteArray,
    ): SigCheck {
        val sig = try {
            Base64.decode(signatureB64, Base64.NO_WRAP)
        } catch (_: Exception) {
            return SigCheck.INVALID
        }
        val valid = try {
            cryptoEngine.verify(payload, sig, signingKey)
        } catch (_: Exception) { false }
        if (!valid) return SigCheck.INVALID
        // The ML-DSA signature is REQUIRED: there are no classical-only accounts.
        if (pqcSigningKey.isEmpty()) return SigCheck.INVALID
        if (pqcSignatureB64.isEmpty()) return SigCheck.PQC_MISSING
        val pqcSig = try {
            Base64.decode(pqcSignatureB64, Base64.NO_WRAP)
        } catch (_: Exception) {
            return SigCheck.INVALID
        }
        val pqcValid = try {
            pqcProvider.verify(payload, pqcSig, pqcSigningKey)
        } catch (_: Exception) { false }
        return if (pqcValid) SigCheck.VALID else SigCheck.INVALID
    }

    /** What there was of a sender when their message was first looked at. A message request can be there without a contact. */
    private class KnownBefore(val contact: Boolean, val request: Boolean)

    /**
     * About a sender who wasn't blocked [before]: whether the user blocked, rejected or removed them
     * meanwhile. Asked in a turn (ArrivalTurn) by whoever stores something of theirs, and before
     * something the app sends them by itself. Not when only
     * their chat was deleted: what they write then starts a new one. A group's member stays a
     * contact when their request is rejected, so for them it's the request that is gone.
     */
    private suspend fun sentAway(senderId: String, before: KnownBefore = KnownBefore(contact = true, request = false)): Boolean =
        blockedUserDao.isBlocked(senderId) || contactDao.getByUserId(senderId).let { contact ->
            val requestGone = before.request && conversationDao.getByContactId(senderId) == null
            if (contact == null) before.contact || requestGone else contact.groupOnly && requestGone
        }

    private suspend fun getOrCreateConversationId(contactId: String): String = obtainConversation(contactId).first

    /** [getOrCreateConversationId], and whether this call made the chat. */
    private suspend fun obtainConversation(contactId: String, mayBeScan: Boolean = true): Pair<String, Boolean> {
        val existing = conversationDao.getByContactId(contactId)
        if (existing != null) {
            showOwedKeyChange(contactId)
            return existing.id to false
        }

        // New inbound conversation. Someone we added via share code (verified) goes
        // straight in; anyone else is a message request.
        val contact = contactDao.getByUserId(contactId)
        val displayName = contact?.displayName ?: contactId.take(8)

        val id = UUID.randomUUID().toString()
        val stored = conversationDao.getOrInsert(
            com.sotto.app.data.local.entity.ConversationEntity(
                id = id,
                contactId = contactId,
                contactDisplayName = displayName,
                lastMessagePreview = null,
                lastMessageTimestamp = null,
                unreadCount = 0,
                isEncrypted = true,
                isApproved = contact?.verified == true,
            )
        )
        showOwedKeyChange(contactId)
        // A new request just after our live QR code was on screen: likely whoever scanned it.
        // Open it (only that; it's still a request to accept or not).
        if (mayBeScan && stored == id && contact?.verified != true) {
            com.sotto.app.ui.contacts.LiveQrWatch.newRequest(stored, contactId)
        }
        return stored to (stored == id)
    }

    private suspend fun countDecryptFailure(
        messageId: String,
        senderId: String,
        localUserId: String,
        timestamp: Long,
        before: KnownBefore,
        receivedIds: MutableList<String>,
    ) {
        val failures = receiveRetries.bump(decryptKey(messageId))
        if (failures >= MAX_DECRYPT_RETRIES) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo", "Giving up on message $messageId after $failures attempts")
            storeUndecryptable(messageId, senderId, localUserId, timestamp, before)
            receivedIds.add(messageId)
            receiveRetries.clear(decryptKey(messageId))

            // The message was correctly signed by the peer but no session can
            // decrypt it: the peer's session is out of sync. Ask them to start a
            // new one.
            if (!sessionResetSentTo.containsKey(senderId)) {
                try {
                    sessionResetSender.send(senderId)
                    sessionResetSentTo[senderId] = System.currentTimeMillis()
                } catch (e: Exception) {
                    if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo",
                        "Failed to send session_reset to ${senderId.take(8)}: ${e.message}")
                }
            }
        }
    }

    /** Store as DECRYPT_FAILED, so the user sees a tombstone instead of silently losing the message. */
    private suspend fun storeUndecryptable(
        messageId: String,
        senderId: String,
        localUserId: String,
        timestamp: Long,
        before: KnownBefore,
    ) = storeNote(messageId, senderId, localUserId, timestamp, before, MessageState.DECRYPT_FAILED)

    /** Store a tombstone for a message that was rejected outright (not retriable). */
    private suspend fun storeRejected(
        messageId: String,
        senderId: String,
        localUserId: String,
        timestamp: Long,
        before: KnownBefore,
    ) = storeNote(messageId, senderId, localUserId, timestamp, before, MessageState.REJECTED)

    /**
     * A line in the sender's chat for something that can't be shown. In one turn with the chat
     * being deleted (ArrivalTurn), and not for someone blocked, rejected
     * or removed meanwhile: it would bring them back.
     */
    private suspend fun storeNote(
        id: String,
        senderId: String,
        localUserId: String,
        timestamp: Long,
        before: KnownBefore,
        state: MessageState,
    ) = arrivals.take take@{
        if (sentAway(senderId, before)) return@take
        // A member known only through a group: no 1:1 chat is opened for it.
        if (contactDao.getByUserId(senderId)?.groupOnly == true) return@take
        messageDao.insert(MessageEntity(
            id = id,
            conversationId = getOrCreateConversationId(senderId),
            senderId = senderId,
            recipientId = localUserId,
            encryptedBody = ByteArray(0),
            nonce = ByteArray(0),
            plaintext = "",
            state = state.name,
            timestamp = timestamp,
            expiresAt = null,
            isOutgoing = false,
        ))
    }

    /**
     * Check if a pending message is a control message (session_reset / account_deleted).
     * Returns true if the message was handled and should be skipped.
     *
     * Control messages are verified against the sender's STORED keys (never keys
     * fetched from the server, unless those are an endorsed rotation), and must
     * carry a timestamp newer than the last one accepted from that sender.
     */
    private suspend fun handleControlMessage(
        dto: com.sotto.app.data.remote.dto.PendingMessageDto,
        receivedIds: MutableList<String>,
    ): Boolean {
        val nonceBytes = try {
            Base64.decode(dto.nonce, Base64.NO_WRAP)
        } catch (_: Exception) { return false }

        val nonceStr = String(nonceBytes, Charsets.UTF_8)
        if (!nonceStr.startsWith("{\"ctrl\":")) return false

        val obj = try {
            headerJson.parseToJsonElement(nonceStr) as? kotlinx.serialization.json.JsonObject
        } catch (_: Exception) { null } ?: return false
        val ctrl = (obj["ctrl"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        val isAccountDeleted = ctrl == SessionResetSender.CTRL_ACCOUNT_DELETED
        if (ctrl != SessionResetSender.CTRL_SESSION_RESET && !isAccountDeleted) return false
        val ts = (obj["ts"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()

        val localUserId = keyManager.getUserId() ?: ""

        // Unsigned control messages are never valid — ACK to drop them.
        if (dto.signature.isEmpty()) {
            receivedIds.add(dto.messageId)
            return true
        }

        // Control messages from someone we have no keys for mean nothing to us.
        var contact = contactDao.getByUserId(dto.senderId)
        if (contact == null) {
            receivedIds.add(dto.messageId)
            return true
        }

        val sigPayload = buildMessageSigPayload(dto.senderId, localUserId, nonceBytes, ByteArray(0))
        var sigCheck = checkSignatures(sigPayload, dto.signature, dto.pqcSignature,
            contact.publicSigningKey, contact.pqcSigningKey)

        if (sigCheck == SigCheck.INVALID && !isAccountDeleted) {
            // The peer may have rotated keys and signed with the new ones. Accept
            // only if the new keys are endorsed by the keys we trust.
            when (val check = keyVerifier.check(dto.senderId)) {
                // Rotated, or the ML-DSA key backfilled for a legacy contact: check again. Always, as above.
                is KeyCheck.Known -> {
                    contact = check.contact
                    sigCheck = checkSignatures(sigPayload, dto.signature, dto.pqcSignature,
                        check.contact.publicSigningKey, check.contact.pqcSigningKey)
                }
                KeyCheck.Unavailable -> return true // transient: retry on next sync without ACK
                else -> Unit
            }
        }

        when (sigCheck) {
            SigCheck.VALID -> Unit
            SigCheck.INVALID -> {
                if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo",
                    "$ctrl signature invalid from ${dto.senderId.take(8)}")
                receivedIds.add(dto.messageId)
                return true
            }
            SigCheck.PQC_MISSING -> {
                val misses = receiveRetries.bump(ctrlPqcKey(dto.messageId))
                if (misses >= MAX_PQC_SIG_MISS_RETRIES) {
                    receiveRetries.clear(ctrlPqcKey(dto.messageId))
                    receivedIds.add(dto.messageId)
                }
                return true
            }
        }

        // Freshness: reject replays and unversioned (legacy) control messages.
        val now = System.currentTimeMillis()
        val lastTs = keyManager.getLastControlTimestamp(dto.senderId)
        if (ts == null || ts <= lastTs || now - ts > CTRL_MAX_AGE_MS || ts - now > CTRL_MAX_FUTURE_SKEW_MS) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w("MessageRepo",
                "Rejecting stale or replayed $ctrl from ${dto.senderId.take(8)}")
            receivedIds.add(dto.messageId)
            return true
        }
        keyManager.setLastControlTimestamp(dto.senderId, ts)

        val peerMutex = peerLocks.computeIfAbsent(dto.senderId) { kotlinx.coroutines.sync.Mutex() }
        peerMutex.withLock {
            if (isAccountDeleted) {
                cryptoEngine.deleteSession(dto.senderId)
            } else {
                // Stop sending on the current session; the next message starts a
                // new one. The old session is kept to read in-flight messages.
                cryptoEngine.resetSession(dto.senderId)
            }
        }
        keyManager.clearPeerSessionFlags(dto.senderId)

        // Mark conversation as needing session re-establishment
        conversationDao.setNeedsSessionReset(dto.senderId, true)
        if (isAccountDeleted) {
            conversationDao.setPeerDeleted(dto.senderId, true)
            // Gone from every group too; a group they ran can't change any more.
            runCatching { groups.get().onAccountDeleted(dto.senderId) }
        }

        if (isAccountDeleted) {
            storeNote("keychange-${dto.messageId}", dto.senderId, localUserId, now, KnownBefore(contact = true, request = false), MessageState.ACCOUNT_DELETED)
        }

        if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.i("MessageRepo",
            "$ctrl received from ${dto.senderId.take(8)}, session reset")

        receivedIds.add(dto.messageId)
        return true
    }

    override suspend fun reEstablishSession(contactId: String) {
        val peerMutex = peerLocks.computeIfAbsent(contactId) { kotlinx.coroutines.sync.Mutex() }
        peerMutex.withLock {
            val keys = verifiedKeysForNewSession(contactId)
            if (keys.pqcEncapsulationKey.isEmpty()) throw SecurityException("No ML-KEM key for ${contactId.take(8)}")
            val peer = keys.toPeerKeys()
            // Before the running session goes: without prekeys no other can take its place.
            if (peer.prekeys == null) throw com.sotto.app.domain.repository.PrekeysMissingException(contactId)
            cryptoEngine.resetSession(contactId)
            cryptoEngine.ensureSession(peer)
            recordSessionPqcStatus(contactId)
        }

        // Clear the flag — sending is now allowed again
        conversationDao.setNeedsSessionReset(contactId, false)
        if (contactId in outdatedContacts.value) sendWhatWaited(contactId)

        // Clear dedup tracking so future decrypt failures from this peer are handled
        sessionResetSentTo.remove(contactId)
    }

    /**
     * The ML-DSA-65 signature over [data] (base64). Throws without the key or if signing fails:
     * the receiver rejects a message without it, so sending it anyway would only lose the
     * message while it showed as sent.
     */
    private fun signWithMlDsa(data: ByteArray): String {
        // Required on everything sent: there are no classical-only accounts, and receivers refuse
        // a message without it. Throws rather than sending a message nobody will accept.
        val mlDsaPrivKey = keyManager.getMlDsaPrivateKey()
            ?: throw IllegalStateException("No ML-DSA key: can't sign the message")
        try {
            return Base64.encodeToString(pqcProvider.sign(data, mlDsaPrivKey), Base64.NO_WRAP)
        } finally {
            mlDsaPrivKey.fill(0)
        }
    }

    companion object {
        /** Page size we ask the relay for (its `limit`; the relay's own default is 100). */
        private const val PENDING_PAGE_SIZE = com.sotto.app.data.remote.ApiService.PENDING_PAGE_SIZE
        /** One page this large when a small one held nothing to ACK (see fetchPendingInternal). */
        private const val WIDE_PAGE_SIZE = 100
        private const val ROLE_SENDER = "s"
        private const val ROLE_RECEIVER = "r"
        private const val ROLE_DONE = "d"
        /** How long the sender waits for the contact's phone to offer a direct connection. */
        private const val DIRECT_OFFER_WAIT_MS = 45_000L
        private const val DIRECT_ANSWER_WAIT_MS = 30_000L
        /** How long a new download waits for the job of the one before to end. */
        private const val DOWNLOAD_ENDS_MS = 10_000L
        private const val DIRECT_OPEN_MS = 20_000L
        private const val DIRECT_DONE_MS = 60_000L
        /**
         * Largest file sent: padded (Padmé rounds to 2 MiB steps here) and encrypted it stays
         * within the relay's 100 MiB (ATTACHMENT_MAX_BYTES); a test checks the sum.
         */
        /** How often a video being compressed asks whether its message still goes. */
        private const val STILL_GOES_MS = 2_000L
        const val MAX_FILE_BYTES = 98L * 1024 * 1024
        /** How many of our own newest messages a received reply's original is looked for in. */
        private const val OWN_REPLY_SEARCH_LIMIT = 5_000
        private const val DAY_MS = 24L * 60 * 60 * 1000
        /** With [PENDING_PAGE_SIZE] 20: up to 500 messages per fetch, as before the pages got small. */
        internal const val MAX_PAGES_PER_FETCH = 25
        /** After this many failed decrypt attempts, acknowledge the message to
         *  prevent it from poisoning the pending queue forever. */
        private const val MAX_DECRYPT_RETRIES = 3
        /** Sync cycles to skip a message with a missing PQC signature before
         *  permanently rejecting it (gives time for key bundle propagation). */
        private const val MAX_PQC_SIG_MISS_RETRIES = 3

        /** Evict stale entries from in-memory maps when they exceed this size. */
        private const val PRUNE_THRESHOLD = 200

        /** Control messages older than this are rejected (server pending TTL is 30 days). */
        private const val CTRL_MAX_AGE_MS = 31L * 24 * 60 * 60 * 1000
        /** Tolerated clock skew for control-message timestamps from the future. */
        private const val CTRL_MAX_FUTURE_SKEW_MS = 24L * 60 * 60 * 1000
    }

    private suspend fun updateConversationPreview(
        conversationId: String,
        contactId: String,
        preview: String,
        timestamp: Long,
        incrementUnread: Boolean = false,
    ) {
        conversationDao.updatePreview(conversationId, preview.take(100), timestamp, if (incrementUnread) 1 else 0)
    }
}

/** What a message request shows instead of the voice message, photo or file it tried to send. */
internal fun requestMediaNote(kind: MediaKind, caption: String): UiText {
    val note = UiText.res(
        when (kind) {
            MediaKind.VOICE -> R.string.chat_request_media_voice
            MediaKind.PHOTO -> R.string.chat_request_media_photo
            MediaKind.FILE -> R.string.chat_request_media_file
        },
    )
    return if (caption.isBlank()) note else UiText.res(R.string.chat_request_media_with_caption, note, caption.trim())
}

/**
 * The words of [target] that a reaction's notification quotes: none for a disappearing message.
 * Nothing brings a reaction's notification up to date when the user's message it quotes
 * disappears, and its words stayed in the shade after it was gone.
 */
internal fun quotedInReaction(target: MessageEntity, preview: (MessageEntity) -> String): String =
    if (target.expiresAt != null) "" else preview(target)

/** What a reaction's notification says, e.g. `Reacted ❤️ to "See you at 6"`. */
internal fun reactionNotificationText(emoji: String, original: String): UiText {
    val quote = original.trim().replace(Regex("\\s+"), " ").let { if (it.length > 60) it.take(59).trimEnd() + "…" else it }
    return if (quote.isEmpty()) {
        UiText.res(R.string.chat_reaction_notification, emoji)
    } else {
        UiText.res(R.string.chat_reaction_notification_quote, emoji, quote)
    }
}

private fun MessageEntity.toDomain(): Message {
    return Message(
        id = id,
        conversationId = conversationId,
        senderId = senderId,
        recipientId = recipientId,
        plaintext = plaintext,
        state = MessageState.valueOf(state),
        timestamp = Instant.fromEpochMilliseconds(timestamp),
        expiresAt = expiresAt?.let { Instant.fromEpochMilliseconds(it) },
        isOutgoing = isOutgoing,
        replyTo = replyToId?.let { ReplyRef(it, replyQuote.orEmpty(), replyToOwn) },
        myReaction = myReaction,
        theirReaction = theirReaction,
        media = media(),
        album = albumId,
    )
}

/** The media this row carries, or null for a text message (or an unknown kind). */
internal fun MessageEntity.media(): MessageMedia? {
    val kind = MediaKind.fromWire(mediaKind) ?: return null
    return MessageMedia(
        kind, mediaMime.orEmpty(), mediaDurationMs, mediaWidth, mediaHeight,
        name = mediaName.orEmpty(), size = mediaSize, fileState = com.sotto.app.domain.model.FileState.fromWire(mediaState),
        hd = hdKey != null,
        thumbnail = thumbnail,
        album = albumId,
        albumIndex = albumIndex,
    )
}

/** What the chat list or a notification says for this row. */
internal fun MessageEntity.preview(context: Context): String =
    previewUiText(MediaKind.fromWire(mediaKind), plaintext, mediaName.orEmpty()).resolve(context)

/**
 * For a photo sent in an album: how many of the album's photos are here (not unsent) and its
 * caption, which travels on its first photo. Null for anything else, and for an album only one
 * of whose photos is here so far (it reads as that photo).
 */
internal suspend fun com.sotto.app.data.local.dao.MessageDao.albumLine(entity: MessageEntity): Pair<Int, String>? {
    if (entity.mediaKind != MediaKind.PHOTO.wire) return null
    val album = albumNow(entity) ?: return null
    if (album.shown.size < 2) return null
    return album.shown.size to album.caption
}

/**
 * The album of a message as it is now, as the chat shows it: its photos still shown and those
 * unsent (at most MAX_ALBUM of each, in the album's order: each is one row), and when each of
 * its photos came ([timestamps]: the chat list's line is that of whichever came last there).
 */
class AlbumNow(val timestamps: Set<Long>, val shown: List<MessageEntity>, val unsent: Int) {
    /** The album's caption: on its first photo, unless that one was unsent. */
    val caption get() = shown.firstOrNull { it.plaintext.isNotBlank() }?.plaintext.orEmpty()
}

/**
 * The album of [row] (AlbumNow); null for a message in no album, an album only one photo of
 * which is here, or when the album can't be read: these lines are only text, and a failed read
 * must never stop a send, a receive or an unsend.
 */
internal suspend fun com.sotto.app.data.local.dao.MessageDao.albumNow(row: MessageEntity): AlbumNow? {
    val album = row.albumId ?: return null
    val rows = try {
        getAlbumRows(row.conversationId, album, row.senderId)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        return null
    }
    if (rows.size < 2) return null
    val (gone, kept) = rows.partition { it.state == "UNSENDING" || it.state == "UNSENT" }
    return AlbumNow(
        timestamps = rows.mapTo(HashSet()) { it.timestamp },
        shown = kept.filter { it.mediaKind == MediaKind.PHOTO.wire }.take(MediaPayload.MAX_ALBUM),
        unsent = gone.size.coerceAtMost(MediaPayload.MAX_ALBUM),
    )
}

/**
 * The chat list's line after one of an album's photos was unsent: the photos still shown
 * ("📷 4 photos"), the one left as that photo, or, once all are gone, the album unsent
 * ("You unsent 5 photos"; one message reads as the chat_unsent_* note).
 */
internal fun AlbumNow.lineAfterUnsend(context: Context, ours: Boolean): String = when {
    shown.size > 1 -> com.sotto.app.domain.model.albumPreviewUiText(shown.size, caption).resolve(context)
    shown.size == 1 -> shown.single().preview(context)
    else -> UiText.plural(if (ours) R.plurals.chat_unsent_photos_by_you else R.plurals.chat_unsent_photos_preview, unsent).resolve(context)
}

/**
 * What the chat list and a notification say for [entity]: its [preview], or for a photo of an
 * album the whole album ("📷 5 photos: caption"). Each of an album's photos writes the chat
 * list's line as it goes out or comes in; the last of them, without the caption, used to leave
 * it at "📷 Photo".
 */
internal suspend fun com.sotto.app.data.local.dao.MessageDao.previewOf(entity: MessageEntity, context: Context): String =
    albumLine(entity)?.let { (count, caption) -> com.sotto.app.domain.model.albumPreviewUiText(count, caption).resolve(context) }
        ?: entity.preview(context)
