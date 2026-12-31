package com.sotto.app.ui.chat

import android.util.Log
import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sotto.app.R
import com.sotto.app.domain.model.Group
import com.sotto.app.domain.model.GroupCopy
import com.sotto.app.domain.model.GroupMember
import com.sotto.app.domain.model.GroupReaction
import com.sotto.app.domain.model.GroupStatus
import com.sotto.app.domain.model.MediaKind
import com.sotto.app.domain.model.MediaPayload
import com.sotto.app.domain.model.Message
import com.sotto.app.domain.model.MessageMedia
import com.sotto.app.domain.repository.GroupRepository
import com.sotto.app.domain.repository.MessageRepository
import com.sotto.app.domain.usecase.SendMessageUseCase
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.resolve
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** A group chat (ADR-32): its messages, members and reactions, and sending in it. */
@HiltViewModel
class GroupChatViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val groups: GroupRepository,
    private val messageRepository: MessageRepository,
    conversationRepository: com.sotto.app.domain.repository.ConversationRepository,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val webSocketClient: com.sotto.app.data.remote.WebSocketClient,
    private val groupCalls: com.sotto.app.call.group.GroupCalls,
    callManager: com.sotto.app.call.CallManager,
) : ViewModel() {

    val groupId: String = savedStateHandle["groupId"] ?: ""

    val group: StateFlow<Group?> = groups.observeGroup(groupId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** See ChatViewModel.blockedIds: a blocked member's messages from before stay in the group. */
    val blockedIds: StateFlow<Set<String>?> = conversationRepository.blockedIds()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Null until the database has answered. */
    val messages: StateFlow<List<Message>?> = groups.observeMessages(groupId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** The call that goes on here without the user. */
    val ongoingCall: StateFlow<com.sotto.app.call.group.OngoingGroupCall?> =
        combine(groupCalls.ongoing(groupId), callManager.callState) { call, mine ->
            call.takeUnless { mine?.peerId == groupId && !mine.status.isOver }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** The screen runs this while it is resumed. */
    suspend fun watchCall() = groupCalls.watch(groupId)

    val members: StateFlow<List<GroupMember>> = groups.observeMembers(groupId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val reactions: StateFlow<Map<String, List<GroupReaction>>> = groups.observeReactions(groupId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** How far each of our messages got (the ticks' "1/2"), by message id. */
    val progress: StateFlow<Map<String, com.sotto.app.domain.model.GroupProgress>> = groups.observeProgress(groupId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** By message id, the members whose latest read message of ours it is (their read circles). */
    val readUpTo: StateFlow<Map<String, List<String>>> = groups.observeReadUpTo(groupId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val composer: TextFieldState = savedStateHandle.composerState(KEY_DRAFT)
    private var draft: String
        get() = composer.text.toString()
        set(value) = composer.replaceText(value)

    /** The pictures in the photo preview. */
    val picked = PickedPictures(appContext, savedStateHandle, viewModelScope, composer)

    /** The video in the video preview. */
    val pickedVideo = PickedVideo(appContext, savedStateHandle, viewModelScope, composer, "group:$groupId")

    /** The screen runs this while it is resumed: a caption a photo send gave back (#191). */
    suspend fun takeReturnedCaptions() {
        composer.takeReturnedCaptions("group:$groupId")
    }

    private val replyingToId: StateFlow<String?> = savedStateHandle.getStateFlow(KEY_REPLY_TO, null)
    val replyingTo: StateFlow<Message?> =
        combine(messages, replyingToId) { list, id ->
            // An unsent message can't be replied to: the bar closes when it's unsent meanwhile.
            id?.let { wanted -> list?.firstOrNull { it.id == wanted } }?.takeIf { !it.state.isUnsent }
        }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _error = MutableStateFlow<UiText?>(null)
    val error: StateFlow<UiText?> = _error.asStateFlow()

    /** The message whose delivery sheet is open, and its copies. */
    private val _infoFor = MutableStateFlow<String?>(null)
    val infoFor: StateFlow<String?> = _infoFor.asStateFlow()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val infoCopies: StateFlow<List<GroupCopy>> = _infoFor
        .flatMapLatest { id -> if (id == null) emptyFlow() else groups.observeCopies(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val fileProgress: StateFlow<Map<String, Float>> = messageRepository.fileProgress
    val uncompressedVideos: StateFlow<Set<String>> = messageRepository.uncompressedVideos

    private val _openFile = MutableSharedFlow<ChatViewModel.OpenedFile>(extraBufferCapacity = 1)
    val openFile: SharedFlow<ChatViewModel.OpenedFile> = _openFile

    fun startReply(message: Message) {
        savedStateHandle[KEY_REPLY_TO] = message.id
    }

    fun cancelReply() {
        savedStateHandle[KEY_REPLY_TO] = null
    }

    fun clearError() {
        _error.value = null
    }

    fun reportError(message: UiText) {
        _error.value = message
    }

    fun showInfo(message: Message) {
        _infoFor.value = message.id
    }

    fun hideInfo() {
        _infoFor.value = null
    }

    private fun canSend(): Boolean {
        if (group.value?.status?.canSend == true) return true
        _error.value = UiText.res(R.string.group_composer_cant_send)
        return false
    }

    fun send() {
        val text = draft.trim()
        if (text.isBlank() || !canSend()) return
        if (text.length > SendMessageUseCase.MAX_MESSAGE_LENGTH) {
            _error.value = UiText.plural(R.plurals.chat_error_message_too_long, SendMessageUseCase.MAX_MESSAGE_LENGTH)
            return
        }
        val replyTo = replyingTo.value
        draft = ""
        if (replyTo != null) cancelReply()
        viewModelScope.launch {
            try {
                groups.sendText(groupId, text, replyTo)
            } catch (e: Exception) {
                Log.w(TAG, "Sending failed: ${e.message}")
                _error.value = UiText.res(R.string.chat_error_send_message)
            }
        }
    }

    fun react(message: Message, emoji: String) {
        if (!message.canReact || !canSend()) return
        val mine = reactions.value[message.id]?.firstOrNull { it.isMine }?.emoji
        val next = emoji.takeUnless { it == mine }
        viewModelScope.launch {
            try {
                groups.react(groupId, message, next)
            } catch (e: Exception) {
                _error.value = UiText.res(R.string.chat_error_send_reaction)
            }
        }
    }

    /** Unsend our [message] for every member (ADR-36); only while the user is one of them. */
    fun unsend(message: Message) {
        if (!message.canUnsend || !canSend()) return
        viewModelScope.launch {
            try {
                messageRepository.unsend(message.id)
            } catch (e: Exception) {
                _error.value = UiText.res(R.string.chat_error_unsend)
            }
        }
    }

    fun retry(messageId: String) {
        viewModelScope.launch {
            try {
                groups.retry(messageId)
            } catch (e: Exception) {
                _error.value = UiText.res(R.string.chat_error_retry)
            }
        }
    }

    fun sendVoice(recording: com.sotto.app.media.VoiceRecording) {
        if (!canSend()) {
            recording.file.delete()
            return
        }
        val replyTo = replyingTo.value
        viewModelScope.launch {
            val bytes = try {
                withContext(Dispatchers.IO) { recording.file.readBytes() }
            } finally {
                recording.file.delete()
            }
            sendMediaNow(MessageMedia(MediaKind.VOICE, recording.mime, durationMs = recording.durationMs), bytes, "", replyTo)
        }
    }

    /** Sends the photos in the preview ([picked]) as one album; see ChatViewModel.sendPhotos. */
    fun sendPhotos(hd: Boolean = false, caption: String = "") {
        if (picked.uris.isEmpty()) return
        // Refused, they stay in the preview, caption and all.
        if (group.value?.status?.canSend != true) {
            picked.say(appContext.getString(R.string.group_composer_cant_send))
            return
        }
        val replyTo = replyingTo.value
        val typed = draft.trim()
        if (caption.length > SendMessageUseCase.MAX_MESSAGE_LENGTH) {
            picked.say(UiText.plural(R.plurals.chat_error_caption_too_long, SendMessageUseCase.MAX_MESSAGE_LENGTH).resolve(appContext))
            return
        }
        val photos = picked.take()
        val returnedCaptionGeneration = ReturnedCaptions.generation()
        val album = if (photos.size > 1) MediaPayload.newAlbumId() else null
        // The composer's text went into the caption (the preview started with it): taken now, so the
        // next picture's preview doesn't start with it too. The caption comes back if no photo took it.
        var captionSent = caption.isEmpty()
        val started = System.currentTimeMillis()
        val took = tookDraft(typed, caption)
        if (took.isNotEmpty()) draft = ""
        // Not cancelled when the user leaves the chat: the photos not handed over yet would be lost.
        album?.let(AlbumSends::start)
        viewModelScope.launch(NonCancellable) {
            var held = emptyList<android.net.Uri>()
            try {
                var index = 0
                var dropped = false
                held = com.sotto.app.media.PhotoShrinker.holdPicked(appContext, photos)
                for (uri in held) {
                    val photo = com.sotto.app.media.PhotoShrinker.prepare(appContext, uri, hd)
                    if (photo == null) {
                        _error.value = UiText.res(R.string.chat_error_photo_unreadable)
                        dropped = true
                        continue
                    }
                    // Not over a photo that was dropped or not sent: that matters more.
                    if (photo.hdFailed && !dropped) _error.value = UiText.res(R.string.chat_error_hd_failed)
                    if (photo.tooBigToMove && !dropped) _error.value = UiText.res(R.string.chat_error_gif_too_big)
                    val first = index == 0
                    val sent = sendMediaNow(
                        MessageMedia(
                            MediaKind.PHOTO, photo.normal.mime, durationMs = photo.durationMs,
                            width = photo.normal.width, height = photo.normal.height, album = album, albumIndex = index,
                        ),
                        photo.normal.bytes,
                        if (first) caption else "",
                        if (first) replyTo else null,
                        photo.full?.bytes,
                    )
                    if (!sent) dropped = true
                    // A failed photo that was stored stays as failed (and goes again), caption and
                    // all; one that wasn't leaves its place, and the caption, to the next.
                    val stored = sent || if (album == null) isCaptionStored(caption, started) else isStored(album, index)
                    if (first && stored) captionSent = true
                    if (stored || album == null) index++
                    // Left the group meanwhile, say: the rest wouldn't go either. Read from the
                    // repository: the screen's flow stops a few seconds after the user leaves it.
                    if (groups.observeGroup(groupId).first()?.status?.canSend != true) break
                }
            } finally {
                // Return it to the group, not this screen's field; Android may have closed the screen.
                if (!captionSent) ReturnedCaptions.giveBack("group:$groupId", caption, returnedCaptionGeneration, took)
                com.sotto.app.media.PhotoShrinker.releasePicked(held)
                album?.let(AlbumSends::end)
            }
        }
    }

    /** Whether a photo of ours with [caption] sent since [started] is in the chat, even if its send failed. */
    private suspend fun isCaptionStored(caption: String, started: Long): Boolean =
        groups.observeMessages(groupId).first().any {
            it.isOutgoing && it.media?.kind == MediaKind.PHOTO && it.plaintext == caption && it.timestamp.toEpochMilliseconds() >= started
        }

    /** Whether our photo [index] of [album] is in the chat (stored, even if its send failed). */
    private suspend fun isStored(album: String, index: Int): Boolean =
        groups.observeMessages(groupId).first().any { it.isOutgoing && it.media?.album == album && it.media.albumIndex == index }

    /**
     * Unsends an album's [messages], all of them even if the user leaves the chat; meanwhile
     * the album counts as in flight, so it isn't offered for unsending a second time.
     */
    fun unsendAll(messages: List<Message>) {
        val unsendable = messages.filter { it.canUnsend }
        if (unsendable.isEmpty() || !canSend()) return
        val album = unsendable.first().media?.album
        album?.let(AlbumSends::start)
        viewModelScope.launch(NonCancellable) {
            try {
                for (message in unsendable) {
                    try {
                        messageRepository.unsend(message.id)
                    } catch (e: Exception) {
                        _error.value = UiText.res(R.string.chat_error_unsend)
                    }
                }
            } finally {
                album?.let(AlbumSends::end)
            }
        }
    }

    private suspend fun sendMediaNow(media: MessageMedia, bytes: ByteArray, caption: String, replyTo: Message?, hdBytes: ByteArray? = null): Boolean {
        if (replyTo != null && replyingTo.value?.id == replyTo.id) cancelReply()
        return try {
            groups.sendMedia(groupId, media, bytes, caption, replyTo, hdBytes)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Sending media failed: ${e.message}")
            _error.value = UiText.res(if (media.kind == MediaKind.VOICE) R.string.chat_error_send_voice else R.string.chat_error_send_photo)
            false
        }
    }

    fun sendFile(uri: android.net.Uri) {
        if (!canSend()) return
        val replyTo = replyingTo.value
        val caption = draft.trim()
        if (caption.length > SendMessageUseCase.MAX_MESSAGE_LENGTH) {
            _error.value = UiText.plural(R.plurals.chat_error_caption_too_long, SendMessageUseCase.MAX_MESSAGE_LENGTH)
            return
        }
        if (caption.isNotEmpty()) draft = ""
        if (replyTo != null) cancelReply()
        viewModelScope.launch { sendFileNow { groups.sendFile(groupId, uri, caption, replyTo) }.problem?.let { _error.value = it } }
    }

    /** Compresses the video in the preview ([pickedVideo]), if the user wants, and sends it as a file. */
    fun sendVideo() {
        val replyTo = replyingTo.value
        pickedVideo.send { uri, video, plan, caption, _ ->
            if (group.value?.status?.canSend != true) {
                return@send PickedVideo.Delivery(inChat = false, UiText.res(R.string.group_composer_cant_send))
            }
            sendFileNow {
                if (plan == null) groups.sendFile(groupId, uri, caption, replyTo)
                else groups.sendVideo(groupId, uri, video, plan, caption, replyTo)
            }.also {
                if (it.inChat && replyTo != null && replyingTo.value?.id == replyTo.id) cancelReply()
            }
        }
    }

    /** Puts a file in the chat with [send], or says why it couldn't. */
    private suspend fun sendFileNow(send: suspend () -> Unit): PickedVideo.Delivery = try {
        send()
        PickedVideo.Delivery(inChat = true, null)
    } catch (e: com.sotto.app.data.media.FileTooLargeException) {
        PickedVideo.Delivery(inChat = false, UiText.res(R.string.chat_error_file_max_size, (e.maxBytes / (1024 * 1024)).toInt()))
    } catch (e: Exception) {
        Log.w(TAG, "Sending file failed: ${e.message}")
        PickedVideo.Delivery(inChat = false, UiText.res(R.string.chat_error_send_file))
    }

    /** Stops our file on its way ([MessageRepository.cancelSend]); [onFailed] if it couldn't. */
    fun cancelSend(message: Message, onFailed: () -> Unit) {
        viewModelScope.launch {
            try {
                messageRepository.cancelSend(message.id)
            } catch (e: Exception) {
                Log.w("CancelSend", "Cancelling failed: ${e.message}")
                onFailed()
                _error.value = UiText.res(R.string.chat_error_unsend)
            }
        }
    }

    /** Decrypts a file on this phone and hands it to an app that opens it. */
    private suspend fun openInAnotherApp(message: Message) {
        val file = messageRepository.decryptFileForOpening(message.id)
        if (file == null) {
            _error.value = UiText.res(R.string.chat_error_file_not_here)
            return
        }
        _openFile.tryEmit(ChatViewModel.OpenedFile(file, message.media?.mime.orEmpty().ifBlank { "application/octet-stream" }))
    }

    /** The video viewer's button: the file is opened, whatever a tap on its bubble would do now. */
    fun onOpenWith(message: Message) {
        viewModelScope.launch {
            try {
                openInAnotherApp(message)
            } catch (e: Exception) {
                Log.w(TAG, "File failed: ${e.message}")
                _error.value = UiText.res(R.string.chat_error_download_failed)
            }
        }
    }

    /** A file's bubble was tapped: download it, or open it once it's on this phone. */
    fun onFileTap(message: Message) {
        val media = message.media ?: return
        viewModelScope.launch {
            try {
                if (media.fileState == com.sotto.app.domain.model.FileState.REMOTE) {
                    messageRepository.requestDownload(message.id)
                    return@launch
                }
                if (media.kind == MediaKind.PHOTO) return@launch
                openInAnotherApp(message)
            } catch (e: Exception) {
                Log.w(TAG, "File failed: ${e.message}")
                _error.value = UiText.res(R.string.chat_error_download_failed)
            }
        }
    }

    fun saveCopy(file: ChatViewModel.OpenedFile, target: android.net.Uri) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    appContext.contentResolver.openOutputStream(target)?.use { out -> file.file.inputStream().use { it.copyTo(out) } }
                        ?: error("No output")
                }.isSuccess
            }
            _error.value = UiText.res(if (ok) R.string.chat_file_saved else R.string.chat_error_file_not_saved)
        }
    }

    suspend fun loadMedia(messageId: String): ByteArray? = messageRepository.loadMedia(messageId)

    /** A file on this phone, for playing or saving it. */
    suspend fun encryptedFile(messageId: String) = messageRepository.encryptedFile(messageId)

    suspend fun loadHd(messageId: String): ByteArray? = messageRepository.loadHd(messageId)

    /** Returns once a GIF may come by itself (on Wi-Fi). */
    suspend fun awaitMayFetchByItself() = messageRepository.awaitMayFetchByItself()

    /** A GIF the chat shows, not tapped: it comes only while the phone is on Wi-Fi. */
    fun fetchByItself(message: Message) {
        viewModelScope.launch {
            runCatching { messageRepository.requestDownload(message.id, automatic = true) }
        }
    }

    fun accept() {
        viewModelScope.launch { runCatching { groups.acceptInvitation(groupId) } }
    }

    fun decline(onDone: () -> Unit) {
        viewModelScope.launch {
            runCatching { groups.rejectInvitation(groupId) }
            onDone()
        }
    }

    @Volatile
    private var resumed = false

    fun onScreenResumed() {
        resumed = true
        groups.setActiveGroup(groupId)
        markRead()
    }

    fun onScreenPaused() {
        resumed = false
        groups.setActiveGroup(null)
    }

    init {
        // Messages arriving while the chat is open are read at once.
        viewModelScope.launch {
            messages.map { list -> list.orEmpty().count { !it.isOutgoing && it.state == com.sotto.app.domain.model.MessageState.DELIVERED } }
                .collect { if (resumed && it > 0) markRead() }
        }
    }

    private fun markRead() {
        // Undispatched: the clear takes its turn with messages being counted before this returns,
        // so one counted after the group is closed again waits for it (#119).
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            runCatching { groups.markRead(groupId) }.onFailure { Log.w(TAG, "Marking read failed: ${it.message}") }
        }
    }

    suspend fun pollWhileVisible() {
        while (true) {
            try {
                if (!webSocketClient.isLive()) messageRepository.fetchPendingFromServer()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Periodic message fetch failed: ${e.message}")
            }
            kotlinx.coroutines.delay(15_000)
        }
    }

    override fun onCleared() {
        super.onCleared()
        if (resumed) groups.setActiveGroup(null)
    }

    /** Whether the user can write here, and if not, why (for the composer). */
    val status: StateFlow<GroupStatus?> = group.map { it?.status }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private companion object {
        const val TAG = "GroupChatVM"
        const val KEY_DRAFT = "group_composer"
        const val KEY_REPLY_TO = "group_composer_reply_to"
    }
}
