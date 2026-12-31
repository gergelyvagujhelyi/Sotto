package com.sotto.app.domain.repository

import com.sotto.app.domain.model.Message
import kotlinx.coroutines.flow.Flow

interface MessageRepository {
    /**
     * [peerId]'s keys changed, endorsed by the old ones, and [com.sotto.app.crypto.ContactKeyVerifier]
     * has just taken them up: noted in their chat, now or once there is one, and in groups we run. A
     * failure to note it is only logged. Said twice with the same time [at], it's still one line.
     */
    suspend fun keysChanged(peerId: String, at: Long)

    /** Whoever makes or looks up a chat with [peerId] calls this: it gets the line about new keys that it doesn't have yet. */
    suspend fun showOwedKeyChange(peerId: String)

    /** The contact is removed: added again, they start without a line about earlier keys. */
    suspend fun forgetOwedKeyChange(peerId: String)

    /**
     * [callerId], whom the user hasn't accepted, called: noted in their message request, which is
     * made if there is none. [stranger]: their keys, when they aren't stored yet. Not for someone
     * blocked or removed meanwhile; the same call is noted once. [notify]: not one the user declined.
     * [hadRequest]: their request was there when the call came; if it is gone, the user rejected it.
     */
    suspend fun noteUnacceptedCall(
        callerId: String,
        callId: String,
        at: Long,
        stranger: com.sotto.app.data.local.entity.ContactEntity? = null,
        notify: Boolean = true,
        hadRequest: Boolean = false,
    )

    fun getMessages(conversationId: String): Flow<List<Message>>
    /** Send [plaintext]; with [replyTo], as a reply to that message of this chat. */
    suspend fun sendMessage(conversationId: String, recipientId: String, plaintext: String, replyTo: Message? = null): Message

    /** Sends a voice message or photo inline (ADR-29), with an optional [caption]. */
    suspend fun sendMedia(
        conversationId: String,
        recipientId: String,
        media: com.sotto.app.domain.model.MessageMedia,
        bytes: ByteArray,
        caption: String = "",
        replyTo: Message? = null,
        /** A photo's full-size copy, sent through the relay's store as its HD version. */
        hdBytes: ByteArray? = null,
    ): Message

    /** An HD photo's full-size copy, decrypted into memory; null until it's on this phone. */
    suspend fun loadHd(messageId: String): ByteArray? = null

    /** Returns once media may come by itself, without a tap: on unmetered Wi-Fi (or a cable), not on mobile data. */
    suspend fun awaitMayFetchByItself(): Unit = kotlinx.coroutines.awaitCancellation()

    /**
     * React to [message] with [emoji] (null takes the reaction back), and tell its chat's
     * contact. Shown at once; undone if it can't be sent.
     */
    suspend fun sendReaction(message: Message, recipientId: String, emoji: String?)
    /**
     * Unsend our own message [messageId] (ADR-36): it's emptied here at once, and the contact's
     * phone (or every group member's) is told to empty it too; that goes again until it reaches
     * the relay. Throws if the message can't be unsent (it's being sent right now, say).
     */
    suspend fun unsend(messageId: String)
    /**
     * Send the user's own [name] to [recipientId], end-to-end encrypted like a message.
     * Nothing is stored or shown on this side.
     */
    suspend fun sendProfile(recipientId: String, name: String)
    /**
     * Tell [recipientId] that our call [callId] never rang on their phone (#126), end-to-end
     * encrypted like a message: their phone records it as a missed call. Nothing is stored here.
     */
    suspend fun sendMissedCallNotice(recipientId: String, callId: String)
    suspend fun markDelivered(messageId: String)
    suspend fun markSeen(messageId: String)
    suspend fun retryFailed(messageId: String)

    /** Sends our fresh failed one-to-one messages again (AutoResend); true while some still wait. */
    suspend fun resendFailed(): Boolean = false

    /** Whether the last message to [contactId] couldn't go because their Sotto is too old. Known until the app stops. */
    fun observeOutdated(contactId: String): Flow<Boolean> = kotlinx.coroutines.flow.flowOf(false)

    /** Our messages not out yet (sending or failed). */
    suspend fun countUnsent(): Int = 0
    suspend fun deleteMessage(messageId: String)

    /** Sends any file through the relay's object store (ADR-29), with an optional [caption]. */
    suspend fun sendFile(
        conversationId: String,
        recipientId: String,
        uri: android.net.Uri,
        caption: String = "",
        replyTo: Message? = null,
        /** Called as soon as it's in the chat; this may still ask the relay about the contact then. */
        onInChat: () -> Unit = {},
    ): Message

    /** Downloads a file a contact sent; its state says how it went (READY, or GONE). */
    suspend fun downloadFile(messageId: String, automatic: Boolean = false)

    /** Queues a file's (or HD copy's) download in the background. */
    suspend fun requestDownload(messageId: String, automatic: Boolean = false) = downloadFile(messageId, automatic)

    /** The background part of sending a message with a file: upload it, then send the message. */
    suspend fun finishSend(messageId: String) {}

    /** Sends [video], picked at [uri], compressed by [plan]; the compressing goes on in the background. */
    suspend fun sendVideo(
        conversationId: String,
        recipientId: String,
        uri: android.net.Uri,
        video: com.sotto.app.media.VideoInfo,
        plan: com.sotto.app.media.VideoPlan,
        caption: String,
        replyTo: Message?,
        /** Called as soon as it's in the chat; this may still ask the relay about the contact then. */
        onInChat: () -> Unit = {},
    ): Message = throw UnsupportedOperationException()

    /**
     * Stops our file on its way. A video not compressed yet has gone nowhere: its message is simply
     * gone, in a group too. Any other is unsent, as its message may be on the relay already.
     */
    suspend fun cancelSend(messageId: String) {}

    /** Compresses the video of our message, before [finishSend] sends it; nothing if that's done. False when it mustn't go any more. */
    suspend fun compressVideo(messageId: String): Boolean = true

    /** The messages whose video isn't compressed yet. */
    val uncompressedVideos: kotlinx.coroutines.flow.StateFlow<Set<String>> get() = kotlinx.coroutines.flow.MutableStateFlow(emptySet())

    /** Tries again to get our file through whose message went out but the file didn't ([FileState.UNSENT]). */
    suspend fun retryFile(messageId: String) {}

    /** The receiving side of a direct file transfer, in the background. */
    suspend fun receiveDirect(messageId: String) {}

    /** A background send or download gave up. */
    suspend fun markSendFailed(messageId: String) {}
    suspend fun markDownloadFailed(messageId: String) {}

    /** A file on this phone, for playing or saving it without a decrypted copy; null when it isn't here. */
    suspend fun encryptedFile(messageId: String): com.sotto.app.data.media.EncryptedMedia? = null

    /** A decrypted copy of a file, in the cache, for another app to open; null when it isn't here. */
    suspend fun decryptFileForOpening(messageId: String): java.io.File?

    /** File uploads and downloads under way, by message id (0..1). */
    val fileProgress: kotlinx.coroutines.flow.StateFlow<Map<String, Float>>
        get() = kotlinx.coroutines.flow.MutableStateFlow(emptyMap())

    /** The decrypted media of [messageId] (voice or photo), or null when it has none or it's gone. */
    suspend fun loadMedia(messageId: String): ByteArray?
    suspend fun deleteMessagesOlderThan(conversationId: String, timestampMillis: Long)
    /** Fetch pending messages; when a fetch is running, make it fetch once more and return at once. */
    suspend fun fetchPendingFromServer()
    /**
     * Fetch pending messages, waiting for a running fetch first rather than returning early.
     * For background work that must not end before the messages are in (a push's job).
     * Throws when the fetch fails.
     */
    suspend fun fetchPendingAndWait()
    suspend fun reEstablishSession(contactId: String)
    /** Set the conversation the user is currently viewing. Messages arriving for
     *  this conversation will not increment the unread counter. Pass null on exit. */
    fun setActiveConversation(conversationId: String?)
    suspend fun failInterruptedSends()
    /** Clear the active conversation only if it is still [conversationId]. */
    fun clearActiveConversation(conversationId: String)
    /**
     * The chat [conversationId] was opened ([setActiveConversation]): nothing in it is unread any
     * more. Never between a received message's "is its chat open?" and its count: it takes its
     * turn with them, in the order they ask. Call it right after [setActiveConversation], without
     * suspending before it (CoroutineStart.UNDISPATCHED): a message counted after the chat is
     * closed again then waits for it, and stays counted.
     */
    suspend fun clearOpenedChatUnread(conversationId: String)
    /** Delete messages whose disappearing-message timer ran out. */
    suspend fun deleteExpiredMessages()
}
