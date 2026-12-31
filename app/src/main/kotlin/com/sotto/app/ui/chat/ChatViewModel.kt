package com.sotto.app.ui.chat

import android.util.Log
import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sotto.app.R
import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.model.Conversation
import com.sotto.app.domain.model.Message
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.domain.repository.MessageRepository
import com.sotto.app.domain.usecase.SendMessageUseCase
import com.sotto.app.domain.usecase.SendMyNameUseCase
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.resolve
import com.sotto.app.ui.text.namedText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ChatViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val messageRepository: MessageRepository,
    private val conversationRepository: ConversationRepository,
    private val identityRepository: IdentityRepository,
    private val sendMessage: SendMessageUseCase,
    private val receiptManager: com.sotto.app.data.repository.ReceiptManager,
    private val sendMyName: SendMyNameUseCase,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val webSocketClient: com.sotto.app.data.remote.WebSocketClient,
) : ViewModel() {

    val conversationId: String = savedStateHandle["conversationId"] ?: ""
    val contactId: String = savedStateHandle["contactId"] ?: ""

    /** Null until the database has answered, so an empty list really means no messages. */
    val messages: StateFlow<List<Message>?> =
        messageRepository.getMessages(conversationId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val conversation: StateFlow<Conversation?> =
        conversationRepository.getConversation(conversationId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** What the composer holds. In SavedStateHandle so an unsent draft survives process death. */
    val composer: TextFieldState = savedStateHandle.composerState(KEY_DRAFT)
    private var draft: String
        get() = composer.text.toString()
        set(value) = composer.replaceText(value)

    /** The pictures in the photo preview. */
    val picked = PickedPictures(appContext, savedStateHandle, viewModelScope, composer)

    /** The video in the video preview. */
    val pickedVideo = PickedVideo(appContext, savedStateHandle, viewModelScope, composer, "chat:$conversationId")

    /** The screen runs this while it is resumed: a caption a photo send gave back (#191). */
    suspend fun takeReturnedCaptions() {
        composer.takeReturnedCaptions("chat:$conversationId")
    }

    /**
     * The message the composer replies to, by id (saved like the draft); null when none.
     * It goes away by itself if that message does (deleted, or disappeared).
     */
    private val replyingToId: StateFlow<String?> = savedStateHandle.getStateFlow(KEY_REPLY_TO, null)
    val replyingTo: StateFlow<Message?> =
        combine(messages, replyingToId) { list, id ->
            // An unsent message can't be replied to: the bar closes when it's unsent meanwhile.
            id?.let { wanted -> list?.firstOrNull { it.id == wanted } }?.takeIf { !it.state.isUnsent }
        }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Reply to [message] with the next one sent. */
    fun startReply(message: Message) {
        savedStateHandle[KEY_REPLY_TO] = message.id
    }

    fun cancelReply() {
        savedStateHandle[KEY_REPLY_TO] = null
    }

    val isBlocked: StateFlow<Boolean> =
        conversationRepository.observeBlocked(contactId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Their Sotto is too old for a new chat: what waits goes once they update. */
    val contactOutdated: StateFlow<Boolean> =
        messageRepository.observeOutdated(contactId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Everyone blocked; null until the database has answered. Their GIFs don't come down by themselves. */
    val blockedIds: StateFlow<Set<String>?> = conversationRepository.blockedIds()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** The contact behind this chat, for the names the rename dialog shows. */
    val contact: StateFlow<Contact?> =
        identityRepository.observeContact(contactId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** The user saw the one-time "not verified in person" warning and chose to send anyway. */
    fun markInPersonWarned() {
        viewModelScope.launch { identityRepository.markInPersonWarned(contactId) }
    }

    /** Give the contact a name on this phone; blank clears it. */
    fun rename(nickname: String) {
        viewModelScope.launch { identityRepository.renameContact(contactId, nickname) }
    }

    /** Block this contact; [onRemoved] runs if that removed a message request. */
    fun block(onRemoved: () -> Unit) {
        viewModelScope.launch {
            val wasRequest = conversationRepository.getConversation(conversationId).first()?.isApproved == false
            conversationRepository.blockUser(
                contactId,
                conversation.value?.contactDisplayName ?: contactId.take(8),
            )
            if (wasRequest) onRemoved()
        }
    }

    fun unblock() {
        viewModelScope.launch { conversationRepository.unblockUser(contactId) }
    }

    /** Remove this contact, and the chat with them, from this phone; [onRemoved] runs after. */
    fun removeContact(onRemoved: () -> Unit) {
        viewModelScope.launch {
            conversationRepository.removeContact(contactId)
            onRemoved()
        }
    }

    /**
     * Delete this chat, its messages and call history, from this phone; [onDeleted] runs after.
     * The contact stays, and a new message from them starts a new chat. A message request
     * is rejected instead, which also forgets the stranger.
     */
    fun deleteChat(onDeleted: () -> Unit) {
        viewModelScope.launch {
            val isRequest = conversationRepository.getConversation(conversationId).first()?.isApproved == false
            if (isRequest) {
                conversationRepository.rejectMessageRequest(conversationId)
            } else {
                conversationRepository.deleteConversation(conversationId)
            }
            onDeleted()
        }
    }

    private val _sendError = MutableStateFlow<UiText?>(null)
    val sendError: StateFlow<UiText?> = _sendError.asStateFlow()

    private val _isReEstablishing = MutableStateFlow(false)
    val isReEstablishing: StateFlow<Boolean> = _isReEstablishing.asStateFlow()

    /**
     * Poll for new messages; the screen runs this only while it is resumed
     * (supplements WebSocket/FCM; a loop in viewModelScope kept polling in the
     * background and under other screens). Skipped while the socket is live, as
     * in ConversationsViewModel.pollWhileVisible.
     */
    suspend fun pollWhileVisible() {
        while (true) {
            try {
                if (!webSocketClient.isLive()) messageRepository.fetchPendingFromServer()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatViewModel", "Periodic message fetch failed: ${e.message}")
            }
            kotlinx.coroutines.delay(15_000)
        }
    }

    /**
     * Called when the chat screen is resumed / paused. Only a visible chat counts as
     * active: otherwise its incoming messages would get no notification or unread
     * badge while the app is in the background.
     */
    fun onScreenResumed() {
        resumed = true
        messageRepository.setActiveConversation(conversationId)
        // Undispatched: the clear takes its turn with messages being counted before this returns,
        // so one counted after the chat is closed again waits for it (#119).
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                conversationRepository.clearUnread(conversationId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The chat opens all the same; its count is cleared the next time (#273).
                Log.w("ChatViewModel", "Clearing the unread count failed: ${e.message}")
            }
        }
        markRead()
    }

    fun onScreenPaused() {
        resumed = false
        messageRepository.clearActiveConversation(conversationId)
    }

    /** Messages count as read only while the chat is actually on screen. */
    @Volatile
    private var resumed = false


    /** The user's own id and name (null until read): their row in the who-reacted sheet. */
    val myself: StateFlow<Pair<String, String?>?> = kotlinx.coroutines.flow.flow {
        val id = identityRepository.getIdentity()?.userId ?: return@flow
        emit(id to identityRepository.getMyName())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    init {
        // New messages arriving while the chat is open are read right away.
        // (A count query: cheap, and only re-emits when it changes.)
        viewModelScope.launch {
            receiptManager.observeUnseen(conversationId).collect { if (resumed && it > 0) markRead() }
        }
    }

    private fun markRead() {
        viewModelScope.launch {
            try {
                receiptManager.markConversationRead(conversationId)
            } catch (e: Exception) {
                Log.w("ChatViewModel", "Marking messages read failed: ${e.message}")
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        messageRepository.clearActiveConversation(conversationId)
    }

    /**
     * Why nothing can be sent in this chat right now, or null when it can. Reads the
     * conversation now rather than the screen's cached copy: it may still be loading
     * (null passed every check), or be gone (a rejected request opened from a stale
     * notification) — sending would then re-add the stranger and message them.
     */
    private suspend fun whyNotSendable(): UiText? {
        val conv = conversationRepository.getConversation(conversationId).first()
        return when {
            conv == null -> UiText.res(R.string.chat_error_conversation_gone)
            conversationRepository.observeBlocked(contactId).first() ->
                UiText.res(R.string.chat_error_blocked_send)
            conv.peerDeleted -> namedText(conv.contactDisplayName, R.string.chat_error_peer_deleted_named, R.string.chat_error_peer_deleted)
            conv.needsSessionReset -> namedText(conv.contactDisplayName, R.string.chat_error_keys_rotated_named, R.string.chat_error_keys_rotated)
            !conv.isApproved -> UiText.res(R.string.chat_error_accept_before_reply)
            else -> null
        }
    }

    /**
     * Whether voice messages, photos and files can go to this contact: only once they've
     * accepted, which shows as them having written to us, or sent us their name (which
     * accepting a request does). Until then their phone would only note them (a message
     * request may only bring text).
     */
    val canSendMedia: StateFlow<Boolean> =
        combine(messages, contact) { list, c ->
            c?.profileName != null || list.orEmpty().any { !it.isOutgoing && !it.state.isKeyChangeEvent }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Read when a button is pressed, so it's kept up to date even while nothing shows it.
    private fun mediaRefusal(): UiText? = if (canSendMedia.value) null else
        UiText.res(R.string.chat_error_media_before_accept)

    /** File transfers under way, by message id (0..1), for the file bubbles. */
    val fileProgress: StateFlow<Map<String, Float>> = messageRepository.fileProgress

    /** The messages whose video isn't compressed yet. */
    val uncompressedVideos: StateFlow<Set<String>> = messageRepository.uncompressedVideos

    /** A file decrypted for opening, and its type. */
    class OpenedFile(val file: java.io.File, val mime: String)

    private val _openFile = kotlinx.coroutines.flow.MutableSharedFlow<OpenedFile>(extraBufferCapacity = 1)
    val openFile: kotlinx.coroutines.flow.SharedFlow<OpenedFile> = _openFile

    /** No app opens [file]: the user picked where to save a copy of it. */
    fun saveCopy(file: OpenedFile, target: android.net.Uri) {
        viewModelScope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    appContext.contentResolver.openOutputStream(target)?.use { out -> file.file.inputStream().use { it.copyTo(out) } }
                        ?: error("No output")
                }.isSuccess
            }
            _sendError.value = UiText.res(if (ok) R.string.chat_file_saved else R.string.chat_error_file_not_saved)
        }
    }

    /** Says why media can't be sent yet; true when it can. */
    fun checkMediaAllowed(): Boolean {
        val why = mediaRefusal() ?: return true
        _sendError.value = why
        return false
    }

    fun reportError(message: UiText) {
        _sendError.value = message
    }

    /** Sends any file through the relay's store, with the composer's text as its caption. */
    fun sendFile(uri: android.net.Uri) {
        mediaRefusal()?.let {
            _sendError.value = it
            return
        }
        val replyTo = replyingTo.value
        val caption = draft.trim()
        if (caption.length > SendMessageUseCase.MAX_MESSAGE_LENGTH) {
            _sendError.value = UiText.plural(R.plurals.chat_error_caption_too_long, SendMessageUseCase.MAX_MESSAGE_LENGTH)
            return
        }
        viewModelScope.launch {
            val blocked = whyNotSendable()
            if (blocked != null) {
                _sendError.value = blocked
                return@launch
            }
            if (caption.isNotEmpty() && draft.trim() == caption) draft = ""
            if (replyTo != null && replyingTo.value?.id == replyTo.id) cancelReply()
            _sendError.value = null
            sendFileNow { messageRepository.sendFile(conversationId, contactId, uri, caption, replyTo) }.problem?.let { _sendError.value = it }
        }
    }

    /** Compresses the video in the preview ([pickedVideo]), if the user wants, and sends it as a file. */
    fun sendVideo() {
        val replyTo = replyingTo.value
        pickedVideo.send { uri, video, plan, caption, inChat ->
            (mediaRefusal() ?: whyNotSendable())?.let { return@send PickedVideo.Delivery(inChat = false, it) }
            var replied = false
            fun done() {
                if (replied) return
                replied = true
                if (replyTo != null && replyingTo.value?.id == replyTo.id) cancelReply()
            }
            val onInChat = {
                inChat()
                viewModelScope.launch { done() }
                Unit
            }
            sendFileNow {
                if (plan == null) messageRepository.sendFile(conversationId, contactId, uri, caption, replyTo, onInChat)
                else messageRepository.sendVideo(conversationId, contactId, uri, video, plan, caption, replyTo, onInChat)
            }.also { if (it.inChat) done() }
        }
    }

    /** Puts a file in the chat with [send], or says why it couldn't. */
    private suspend fun sendFileNow(send: suspend () -> Unit): PickedVideo.Delivery {
        var inChat = false
        val problem = try {
            send()
            inChat = true
            null
        } catch (e: com.sotto.app.data.media.FileTooLargeException) {
            UiText.res(R.string.chat_error_file_max_size, (e.maxBytes / (1024 * 1024)).toInt())
        } catch (e: com.sotto.app.data.remote.ApiHttpException) {
            when {
                // An older relay has no such endpoint (404); one without storage says so (503).
                e.status == 404 || e.status == 503 -> UiText.res(R.string.chat_error_relay_no_files)
                else -> when (e.message) {
                    "attachment_monthly_limit" -> UiText.res(R.string.chat_error_monthly_limit)
                    "attachment_store_full", "attachment_relay_monthly_limit" -> UiText.res(R.string.chat_error_relay_storage_full)
                    "attachment_too_large" -> UiText.res(R.string.chat_error_file_too_large)
                    else -> UiText.res(R.string.chat_error_send_file)
                }
            }
        } catch (e: Exception) {
            Log.w("ChatViewModel", "Sending file failed: ${e.message}")
            // Found out with the message in the chat already, which shows as not sent.
            inChat = e is com.sotto.app.domain.repository.PrekeysMissingException
            sendFailure(e, R.string.chat_error_send_file)
        }
        return PickedVideo.Delivery(inChat, problem)
    }

    /** Stops our file on its way ([MessageRepository.cancelSend]); [onFailed] if it couldn't. */
    fun cancelSend(message: Message, onFailed: () -> Unit) {
        viewModelScope.launch {
            try {
                messageRepository.cancelSend(message.id)
            } catch (e: Exception) {
                Log.w("CancelSend", "Cancelling failed: ${e.message}")
                onFailed()
                _sendError.value = UiText.res(R.string.chat_error_unsend)
            }
        }
    }

    /** Decrypts a file on this phone and hands it to an app that opens it. */
    private suspend fun openInAnotherApp(message: Message) {
        val file = messageRepository.decryptFileForOpening(message.id)
        if (file == null) {
            _sendError.value = UiText.res(R.string.chat_error_file_not_here)
            return
        }
        _openFile.tryEmit(OpenedFile(file, message.media?.mime.orEmpty().ifBlank { "application/octet-stream" }))
    }

    /** The video viewer's button: the file is opened, whatever a tap on its bubble would do now. */
    fun onOpenWith(message: Message) {
        viewModelScope.launch {
            try {
                openInAnotherApp(message)
            } catch (e: Exception) {
                Log.w("ChatViewModel", "File failed: ${e.message}")
                _sendError.value = UiText.res(R.string.chat_error_download_failed)
            }
        }
    }

    /** A file's bubble was tapped: download it, or open it once it's on this phone. */
    fun onFileTap(message: Message) {
        val media = message.media ?: return
        viewModelScope.launch {
            try {
                if (media.kind == com.sotto.app.domain.model.MediaKind.PHOTO) {
                    // An HD photo's full-size copy: fetch it; the viewer shows it once it's here.
                    if (media.fileState == com.sotto.app.domain.model.FileState.REMOTE) messageRepository.requestDownload(message.id)
                    return@launch
                }
                if (media.fileState == com.sotto.app.domain.model.FileState.REMOTE) {
                    messageRepository.requestDownload(message.id)
                    return@launch
                }
                if (message.isOutgoing && media.fileState == com.sotto.app.domain.model.FileState.UNSENT) {
                    messageRepository.retryFile(message.id)
                    return@launch
                }
                openInAnotherApp(message)
            } catch (e: Exception) {
                Log.w("ChatViewModel", "File failed: ${e.message}")
                _sendError.value = UiText.res(R.string.chat_error_download_failed)
            }
        }
    }

    /** The decrypted voice message or photo of [messageId], for playing or showing it. */
    suspend fun loadMedia(messageId: String): ByteArray? = messageRepository.loadMedia(messageId)

    /** A file on this phone, for playing or saving it. */
    suspend fun encryptedFile(messageId: String) = messageRepository.encryptedFile(messageId)

    /** An HD photo's full-size copy, once it's on this phone. */
    suspend fun loadHd(messageId: String): ByteArray? = messageRepository.loadHd(messageId)

    /** Returns once a GIF may come by itself (on Wi-Fi). */
    suspend fun awaitMayFetchByItself() = messageRepository.awaitMayFetchByItself()

    /** A GIF the chat shows, not tapped: it comes only while the phone is on Wi-Fi. */
    fun fetchByItself(message: Message) {
        viewModelScope.launch {
            runCatching { messageRepository.requestDownload(message.id, automatic = true) }
        }
    }

    /** Sends a recorded voice message, replying to the message being replied to, if any. */
    fun sendVoice(recording: com.sotto.app.media.VoiceRecording) {
        mediaRefusal()?.let {
            recording.file.delete()
            _sendError.value = it
            return
        }
        val replyTo = replyingTo.value
        viewModelScope.launch {
            val bytes = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { recording.file.readBytes() }
            } finally {
                recording.file.delete()
            }
            sendMediaNow(
                com.sotto.app.domain.model.MessageMedia(
                    com.sotto.app.domain.model.MediaKind.VOICE, recording.mime, durationMs = recording.durationMs,
                ),
                bytes, caption = "", replyTo = replyTo,
            )
        }
    }

    /**
     * Shrinks the photos in the preview ([picked]) and sends them, in order, each as its own photo message;
     * two or more share an album id, so the chat shows them as one album. [caption] (from the
     * photo preview, which starts out with the composer's text) goes with the first; [hd]
     * also sends each one's full-size copy.
     */
    fun sendPhotos(hd: Boolean = false, caption: String = "") {
        if (picked.uris.isEmpty()) return
        // Refused, they stay in the preview, caption and all.
        mediaRefusal()?.let {
            picked.say(it.resolve(appContext))
            return
        }
        if (caption.length > SendMessageUseCase.MAX_MESSAGE_LENGTH) {
            picked.say(UiText.plural(R.plurals.chat_error_caption_too_long, SendMessageUseCase.MAX_MESSAGE_LENGTH).resolve(appContext))
            return
        }
        // Out of the preview at the tap, so neither Back nor leaving the chat takes them away.
        val photos = picked.take()
        val returnedCaptionGeneration = ReturnedCaptions.generation()
        // What the field holds at the tap, which a screen saved now keeps (see [sendTaken]).
        val typed = draft.trim()
        viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
            val blocked = whyNotSendable()
            if (blocked != null) {
                if (!picked.putBack(photos, caption)) {
                    // Android closed the chat meanwhile: the caption waits for it, as after a failed send (#191).
                    ReturnedCaptions.giveBack("chat:$conversationId", caption, returnedCaptionGeneration, tookDraft(typed, caption))
                }
                // A toast, so it's said also when the chat is gone.
                picked.say(blocked.resolve(appContext))
            } else {
                sendTaken(photos, hd, caption, returnedCaptionGeneration)
            }
        }
    }

    private fun sendTaken(photos: List<android.net.Uri>, hd: Boolean, caption: String, returnedCaptionGeneration: Long) {
        val replyTo = replyingTo.value
        val typed = draft.trim()
        val album = if (photos.size > 1) com.sotto.app.domain.model.MediaPayload.newAlbumId() else null
        // The composer's text went into the caption (the preview started with it): taken now, so the
        // next picture's preview doesn't start with it too. The caption comes back if no photo took it.
        // Not at the tap: until the check before this passes, the saved field keeps it if Android ends
        // the app. A screen saved before this keeps it too; a returned caption then replaces it.
        var captionSent = caption.isEmpty()
        val started = System.currentTimeMillis()
        val took = tookDraft(typed, caption)
        if (took.isNotEmpty()) draft = ""
        // Not cancelled when the user leaves the chat: the photos not handed over yet would be lost.
        album?.let(AlbumSends::start)
        viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
            var held = emptyList<android.net.Uri>()
            try {
                // Each photo's place in the album, counting those in the chat: the caption and the
                // reply go with the one at 0. A failed photo that was stored stays as failed (and
                // goes again by itself), caption and all; one that wasn't leaves its place to the next.
                var index = 0
                // Said once all are handed over: each send clears the last error.
                var problem: UiText? = null
                held = com.sotto.app.media.PhotoShrinker.holdPicked(appContext, photos)
                for (uri in held) {
                    // One at a time: a photo is read, shrunk and handed over before the next is read.
                    val photo = com.sotto.app.media.PhotoShrinker.prepare(appContext, uri, hd)
                    if (photo == null) {
                        problem = UiText.res(R.string.chat_error_photo_unreadable)
                        continue
                    }
                    // The user asked for HD, so they hear it didn't happen.
                    // Not over a photo that was dropped or not sent: that matters more.
                    if (photo.hdFailed && problem == null) problem = UiText.res(R.string.chat_error_hd_failed)
                    if (photo.tooBigToMove && problem == null) problem = UiText.res(R.string.chat_error_gif_too_big)
                    val first = index == 0
                    val sent = sendMediaNow(
                        com.sotto.app.domain.model.MessageMedia(
                            com.sotto.app.domain.model.MediaKind.PHOTO, photo.normal.mime, durationMs = photo.durationMs,
                            width = photo.normal.width, height = photo.normal.height, album = album, albumIndex = index,
                        ),
                        photo.normal.bytes,
                        caption = if (first) caption else "",
                        replyTo = if (first) replyTo else null,
                        hdBytes = photo.full?.bytes,
                    )
                    // Stored, it keeps its caption, and goes again by itself if it failed.
                    val stored = sent || if (album == null) isCaptionStored(caption, started) else isStored(album, index)
                    if (first && stored) captionSent = true
                    if (stored || album == null) index++
                    if (!sent) {
                        problem = _sendError.value ?: problem
                        // Blocked, keys changed...: the rest wouldn't go either (sendMediaNow said why).
                        if (whyNotSendable() != null) break
                        continue
                    }
                }
                if (problem != null && _sendError.value == null) _sendError.value = problem
            } finally {
                // Return it to the chat, not this screen's field; Android may have closed the screen.
                if (!captionSent) ReturnedCaptions.giveBack("chat:$conversationId", caption, returnedCaptionGeneration, took)
                com.sotto.app.media.PhotoShrinker.releasePicked(held)
                album?.let(AlbumSends::end)
            }
        }
    }

    /**
     * Unsends an album's [messages], all of them even if the user leaves the chat; meanwhile
     * the album counts as in flight, so it isn't offered for unsending a second time.
     */
    fun unsendAll(messages: List<Message>) {
        val unsendable = messages.filter { it.canUnsend }
        if (unsendable.isEmpty()) return
        val album = unsendable.first().media?.album
        album?.let(AlbumSends::start)
        viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
            try {
                for (message in unsendable) {
                    try {
                        messageRepository.unsend(message.id)
                    } catch (e: Exception) {
                        _sendError.value = UiText.res(R.string.chat_error_unsend)
                    }
                }
            } finally {
                album?.let(AlbumSends::end)
            }
        }
    }

    /** Whether a photo of ours with [caption] sent since [started] is in the chat, even if its send failed. */
    private suspend fun isCaptionStored(caption: String, started: Long): Boolean =
        messageRepository.getMessages(conversationId).first().any {
            it.isOutgoing && it.media?.kind == com.sotto.app.domain.model.MediaKind.PHOTO && it.plaintext == caption && it.timestamp.toEpochMilliseconds() >= started
        }

    /** Whether our photo [index] of [album] is in the chat (stored, even if its send failed). */
    private suspend fun isStored(album: String, index: Int): Boolean =
        messageRepository.getMessages(conversationId).first()
            .any { it.isOutgoing && it.media?.album == album && it.media.albumIndex == index }

    private suspend fun sendMediaNow(
        media: com.sotto.app.domain.model.MessageMedia,
        bytes: ByteArray,
        caption: String,
        replyTo: Message?,
        hdBytes: ByteArray? = null,
    ): Boolean {
        val blocked = whyNotSendable()
        if (blocked != null) {
            _sendError.value = blocked
            return false
        }
        if (replyTo != null && replyingTo.value?.id == replyTo.id) cancelReply()
        _sendError.value = null
        return try {
            messageRepository.sendMedia(conversationId, contactId, media, bytes, caption, replyTo, hdBytes)
            true

        } catch (e: Exception) {
            Log.w("ChatViewModel", "Sending media failed: ${e.message}")
            // The message stays in the chat as "Not delivered · Tap to retry" if it got that far.
            _sendError.value = sendFailure(
                e, if (media.kind == com.sotto.app.domain.model.MediaKind.VOICE) R.string.chat_error_send_voice else R.string.chat_error_send_photo,
            )
            false
        }
    }

    fun send() {
        val text = draft.trim()
        if (text.isBlank()) return
        if (text.length > SendMessageUseCase.MAX_MESSAGE_LENGTH) {
            // Checked before clearing the composer: the use case rejects it before
            // anything is stored, so the text would otherwise just vanish.
            _sendError.value = UiText.plural(R.plurals.chat_error_message_too_long, SendMessageUseCase.MAX_MESSAGE_LENGTH)
            return
        }

        // The reply shown when Send was tapped, not one picked while the checks below run.
        val replyTo = replyingTo.value
        viewModelScope.launch {
            val blocked = whyNotSendable()
            if (blocked != null) {
                _sendError.value = blocked
                return@launch
            }
            if (draft.trim() == text) {
                draft = ""
                if (replyingTo.value?.id == replyTo?.id) cancelReply()
            }
            _sendError.value = null
            sendMessage(conversationId, contactId, text, replyTo)
                .onFailure { e ->
                    _sendError.value = sendFailure(e, R.string.chat_error_send_message)
                }
        }
    }

    /**
     * Unsend our [message] (ADR-36): emptied here at once; it reaches the contact when it can
     * (ResendWorker), so a missing connection is no error here.
     */
    fun unsend(message: Message) {
        if (!message.canUnsend) return
        viewModelScope.launch {
            try {
                messageRepository.unsend(message.id)
            } catch (e: Exception) {
                _sendError.value = UiText.res(R.string.chat_error_unsend)
            }
        }
    }

    /**
     * React to [message] with [emoji]; picking the reaction it already has takes it back.
     * Checked like sending: not to a blocked contact, an unanswered request, and so on.
     */
    fun react(message: Message, emoji: String) {
        if (!message.canReact) return
        val next = emoji.takeUnless { it == message.myReaction }
        viewModelScope.launch {
            val conv = conversationRepository.getConversation(conversationId).first()
            val blocked = when {
                conv == null -> UiText.res(R.string.chat_error_conversation_gone)
                conversationRepository.observeBlocked(contactId).first() ->
                    UiText.res(R.string.chat_error_blocked_react)
                conv.peerDeleted -> namedText(conv.contactDisplayName, R.string.chat_error_peer_deleted_named, R.string.chat_error_peer_deleted)
                conv.needsSessionReset -> namedText(conv.contactDisplayName, R.string.chat_error_keys_rotated_named, R.string.chat_error_keys_rotated)
                !conv.isApproved -> UiText.res(R.string.chat_error_accept_before_react)
                else -> null
            }
            if (blocked != null) {
                _sendError.value = blocked
                return@launch
            }
            try {
                messageRepository.sendReaction(message, contactId, next)
            } catch (e: Exception) {
                _sendError.value = sendFailure(e, R.string.chat_error_send_reaction)
            }
        }
    }

    fun reEstablishSession() {
        _isReEstablishing.value = true
        _sendError.value = null
        viewModelScope.launch {
            try {
                messageRepository.reEstablishSession(contactId)
            } catch (e: Exception) {
                _sendError.value = sendFailure(e, R.string.chat_error_reestablish)
            } finally {
                _isReEstablishing.value = false
            }
        }
    }

    /** What to say when [e] kept a message or a new session from this contact; [other] unless their Sotto is too old. */
    private fun sendFailure(e: Throwable, other: Int): UiText = UiText.res(
        if (e is com.sotto.app.domain.repository.PrekeysMissingException) R.string.chat_error_contact_outdated else other,
    )

    fun retrySend(messageId: String) {
        viewModelScope.launch {
            try {
                messageRepository.retryFailed(messageId)
            } catch (e: Exception) {
                _sendError.value = sendFailure(e, R.string.chat_error_retry)
            }
        }
    }

    fun acceptMessageRequest() {
        viewModelScope.launch {
            conversationRepository.approveConversation(conversationId)
            // Accepting connects them: send the user's name so they see it instead of an id.
            sendMyName(contactId)
        }
    }

    fun rejectMessageRequest(onRejected: () -> Unit) {
        viewModelScope.launch {
            conversationRepository.rejectMessageRequest(conversationId)
            onRejected()
        }
    }

    fun clearError() {
        _sendError.value = null
    }

    private companion object {
        const val KEY_DRAFT = "composer"
        const val KEY_REPLY_TO = "composer_reply_to"
    }
}

