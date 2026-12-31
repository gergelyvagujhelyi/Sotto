package com.sotto.app.data.repository

import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.GroupDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.local.entity.GroupEntity
import com.sotto.app.data.local.entity.GroupHeldEntity
import com.sotto.app.data.local.entity.GroupMemberEntity
import com.sotto.app.data.local.entity.GroupOutboxEntity
import com.sotto.app.data.local.entity.GroupReactionEntity
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.data.media.FileDrop
import com.sotto.app.data.media.MediaStore
import com.sotto.app.domain.model.ContactTrust
import com.sotto.app.domain.model.FilePayload
import com.sotto.app.domain.model.FileState
import com.sotto.app.domain.model.Group
import com.sotto.app.domain.model.GroupCopy
import com.sotto.app.domain.model.GroupCopyState
import com.sotto.app.domain.model.GroupEvent
import com.sotto.app.domain.model.GroupKeyState
import com.sotto.app.domain.model.GroupMember
import com.sotto.app.domain.model.GroupMemberStatus
import com.sotto.app.domain.model.GroupReaction
import com.sotto.app.domain.model.GroupStatus
import com.sotto.app.domain.model.GroupVouch
import com.sotto.app.domain.model.MediaKind
import com.sotto.app.domain.model.MediaPayload
import com.sotto.app.domain.model.Message
import com.sotto.app.domain.model.MessageMedia
import com.sotto.app.domain.model.MessageState
import com.sotto.app.domain.model.ReplyPayload
import com.sotto.app.domain.model.ReplyRef
import com.sotto.app.domain.model.UnknownPayload
import com.sotto.app.domain.model.UnsendPayload
import com.sotto.app.domain.model.quoteText
import com.sotto.app.domain.repository.GroupRepository
import com.sotto.app.group.GroupIds
import com.sotto.app.group.GroupPacket
import com.sotto.app.group.GroupPacketCodec
import com.sotto.app.group.GroupRef
import com.sotto.app.group.GroupRoster
import com.sotto.app.group.GroupSignatures
import com.sotto.app.group.RosterMember
import com.sotto.app.group.RosterRules
import com.sotto.app.worker.FileTransfers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Group chats (ADR-32).
 *
 * Sending: a group message is stored once (under [GroupIds.rowId], the same on every member's
 * phone), then a copy of its packet goes to each active member, each copy sealed on that
 * member's own pairwise session ([GroupTransport]) and kept sealed in `group_outbox` until the
 * relay has it. A retry sends the same sealed bytes under the same client id (one sealed for
 * prekeys days ago is sealed again, see deliverClaimed); only copies that failed go again.
 *
 * Receiving: [receive] gets every group packet after its envelope's signature checked out and
 * it decrypted, before anything one-to-one happens with it. Content is taken only from active
 * members of the newest roster held, sent to the user while they're active themselves; rosters
 * only when signed by the admin this phone holds (or one reached from it by signed handovers).
 */
@Singleton
class GroupRepositoryImpl @Inject constructor(
    private val groupDao: GroupDao,
    private val messageDao: MessageDao,
    private val contactDao: ContactDao,
    private val conversationDao: ConversationDao,
    private val blockedUserDao: BlockedUserDao,
    private val transport: dagger.Lazy<GroupTransport>,
    private val memberKeys: MemberKeys,
    private val signatures: GroupSignatures,
    private val env: GroupEnvironment,
    private val mediaStore: MediaStore,
    private val fileDrop: FileDrop,
    private val transfers: FileTransfers,
    private val receipts: dagger.Lazy<ReceiptManager>,
) : GroupRepository {

    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }
    private val groupLocks = ConcurrentHashMap<String, Mutex>()
    private fun lockFor(groupId: String) = groupLocks.computeIfAbsent(groupId) { Mutex() }

    @Volatile
    private var activeGroupId: String? = null

    override fun setActiveGroup(groupId: String?) {
        activeGroupId = groupId
    }

    /**
     * Held while a received message's group is asked "is it open?" and the message counted, and
     * while an open group's count is cleared ([markRead]): neither falls between the other's two
     * steps (#119, as MessageRepositoryImpl's for chats). Only these steps, which are quick.
     * Fair: whoever asks for it first has it first.
     */
    private val openGroupCount = Mutex()

    /** Sends the outbox in the background (WorkManager, once there's a network). */
    fun scheduleOutbox() = env.scheduleOutbox()

    // ── Reading ───────────────────────────────────────────────────────────

    // Member counts come from the members table, which changes apart from the group rows.
    override fun observeGroups(): Flow<List<Group>> =
        combine(groupDao.observeChats(), groupDao.observeMemberChanges()) { list, _ -> list.map { toDomain(it) } }

    override fun observeInvitations(): Flow<List<Group>> =
        combine(groupDao.observeInvitations(), groupDao.observeMemberChanges()) { list, _ -> list.map { toDomain(it) } }

    override fun observeGroup(groupId: String): Flow<Group?> =
        combine(groupDao.observe(groupId), groupDao.observeMemberChanges()) { g, _ -> g?.let { toDomain(it) } }

    override fun observeMembers(groupId: String): Flow<List<GroupMember>> =
        groupDao.observeMembers(groupId).map { list ->
            val me = env.me()
            list.map { m ->
                val contact = contactDao.getByUserId(m.userId)?.takeIf { !it.groupOnly }
                GroupMember(
                    userId = m.userId,
                    name = memberName(m, contact),
                    isAdmin = m.role == ROLE_ADMIN,
                    isMe = m.userId == me,
                    status = when (m.status) {
                        MEMBER_ACTIVE -> GroupMemberStatus.ACTIVE
                        MEMBER_INVITED -> GroupMemberStatus.INVITED
                        else -> GroupMemberStatus.GONE
                    },
                    vouchedTrust = vouchOf(m.vouchedTrust),
                    contactTrust = contact?.let { trustOf(it) },
                    keyState = if (m.userId == me) GroupKeyState.OK else GroupKeyState.fromWire(m.keyState),
                )
            }
        }

    override fun observeMessages(groupId: String): Flow<List<Message>> =
        messageDao.getMessagesForConversation(groupId).map { rows -> rows.map { it.toGroupDomain() } }

    override fun observeReactions(groupId: String): Flow<Map<String, List<GroupReaction>>> =
        combine(groupDao.observeReactions(groupId), groupDao.observeMembers(groupId)) { reactions, members ->
            val me = env.me()
            val names = members.associate { it.userId to it.name }
            reactions.groupBy { it.messageId }.mapValues { (_, list) ->
                list.map {
                    val contact = contactDao.getByUserId(it.reactorId)?.takeIf { c -> !c.groupOnly }
                    GroupReaction(
                        it.reactorId,
                        contact?.displayName ?: names[it.reactorId]?.ifBlank { null } ?: it.reactorId.take(8),
                        it.emoji,
                        it.reactorId == me,
                    )
                }
            }
        }

    override fun observeProgress(groupId: String): Flow<Map<String, com.sotto.app.domain.model.GroupProgress>> =
        groupDao.observeProgress(groupId, AutoResend.MAX_COPY_ATTEMPTS, env.now() - AutoResend.WINDOW_MS).map { rows ->
            rows.associate { it.messageId to com.sotto.app.domain.model.GroupProgress(it.total, it.delivered, it.seen, it.sent, it.retrying, it.outdated) }
        }

    override fun observeReadUpTo(groupId: String): Flow<Map<String, List<String>>> =
        groupDao.observeReads(groupId).map { rows -> readUpTo(rows) }

    override fun observeCopies(messageId: String): Flow<List<GroupCopy>> =
        groupDao.observeCopiesForMessage(messageId).map { copies -> copies.map { toCopy(it) } }

    override fun observeRosterDelivery(groupId: String): Flow<List<GroupCopy>> =
        groupDao.observeControlCopies(groupId).map { copies ->
            // The newest roster or invitation each member was sent.
            copies.filter { it.kind == GroupPacket.KIND_ROSTER || it.kind == GroupPacket.KIND_INVITE }
                .distinctBy { it.recipientId }
                .map { toCopy(it) }
        }

    private suspend fun toCopy(copy: GroupOutboxEntity): GroupCopy {
        val member = groupDao.getMember(copy.groupId, copy.recipientId)
        val contact = contactDao.getByUserId(copy.recipientId)?.takeIf { !it.groupOnly }
        return GroupCopy(
            recipientId = copy.recipientId,
            recipientName = member?.let { memberName(it, contact) } ?: contact?.displayName ?: copy.recipientId.take(8),
            state = when (copy.state) {
                COPY_QUEUED, COPY_SEALED -> GroupCopyState.SENDING
                COPY_SENT -> GroupCopyState.SENT
                COPY_DELIVERED -> GroupCopyState.DELIVERED
                COPY_READ -> GroupCopyState.READ
                COPY_SKIPPED -> GroupCopyState.SKIPPED
                else -> GroupCopyState.FAILED
            },
            error = copy.lastError,
        )
    }

    private suspend fun toDomain(g: GroupEntity): Group {
        val me = env.me()
        val members = groupDao.getMembers(g.id)
        val inviter = g.invitedBy?.let { id -> contactDao.getByUserId(id)?.displayName ?: id.take(8) }
        return Group(
            id = g.id,
            title = g.title,
            adminId = g.adminId,
            isAdmin = g.adminId == me,
            epoch = g.epoch,
            timerMs = g.timerMs,
            status = GroupStatus.fromWire(g.status),
            frozen = g.frozen,
            invitedBy = g.invitedBy,
            invitedByName = inviter,
            lastMessagePreview = g.lastMessagePreview,
            lastMessageTimestamp = g.lastMessageTimestamp?.let { Instant.fromEpochMilliseconds(it) },
            unreadCount = g.unreadCount,
            memberCount = members.count { it.status == MEMBER_ACTIVE },
            createdAt = Instant.fromEpochMilliseconds(g.createdAt),
        )
    }

    private fun memberName(m: GroupMemberEntity, contact: ContactEntity?): String =
        contact?.displayName ?: m.name.ifBlank { m.userId.take(8) }

    /** What each member of [groupId] is called on this phone. */
    private suspend fun memberNames(groupId: String): Map<String, String> =
        groupDao.getMembers(groupId).associate { it.userId to nameOf(groupId, it.userId) }

    private suspend fun nameOf(groupId: String, userId: String): String {
        val contact = contactDao.getByUserId(userId)?.takeIf { !it.groupOnly }
        val member = groupDao.getMember(groupId, userId)
        return contact?.displayName ?: member?.name?.ifBlank { null } ?: userId.take(8)
    }

    // ── Creating ──────────────────────────────────────────────────────────

    override suspend fun createGroup(title: String, memberIds: List<String>): String = withContext(NonCancellable) {
        val me = env.me() ?: throw IllegalStateException("No identity")
        val cleanTitle = RosterRules.cleanTitle(title)
        require(cleanTitle.isNotEmpty()) { "A group needs a name" }
        val others = memberIds.distinct().filter { it != me }
        require(others.isNotEmpty()) { "A group needs someone else" }
        require(others.size < GroupRoster.MAX_MEMBERS) { "At most ${GroupRoster.MAX_MEMBERS} members" }
        val myFp = env.myFingerprint() ?: throw IllegalStateException("No keys")
        val invited = others.map { id -> rosterEntryForContact(id, RosterMember.INVITED, previous = null) }
        val groupId = GroupIds.newId()
        val roster = RosterRules.sign(
            GroupRoster(
                groupId = groupId, epoch = 1, issuer = me, admin = me, title = cleanTitle, timerMs = 0,
                members = (invited + RosterMember(me, myFp, RosterRules.cleanName(env.myName()), RosterMember.ACTIVE, RosterMember.TRUST_NONE))
                    .sortedBy { it.userId },
            ),
            signatures,
        )
        lockFor(groupId).withLock {
            applyRoster(null, roster, GroupStatus.ACTIVE, invitedBy = null)
            addEvent(groupId, GroupEvent(GroupEvent.CREATED, listOf(me), listOf(env.myName())))
            val names = invited.map { nameOf(groupId, it.userId) }
            addEvent(groupId, GroupEvent(GroupEvent.INVITED, invited.map { it.userId }, names))
            sendRoster(roster, previous = null)
        }
        groupId
    }

    /** A roster entry for the user's contact [userId]: their pinned fingerprint and how the user verified them. */
    private suspend fun rosterEntryForContact(userId: String, status: String, previous: RosterMember?): RosterMember {
        if (blockedUserDao.isBlocked(userId)) throw IllegalArgumentException("Blocked")
        val contact = contactDao.getByUserId(userId)
        if (contact == null || contact.groupOnly || conversationDao.getByContactId(userId)?.isApproved != true) {
            throw IllegalArgumentException("Only contacts can be added")
        }
        val fp = memberKeys.pinnedFingerprint(userId) ?: throw IllegalStateException("No keys for ${userId.take(8)}")
        return RosterMember(
            userId = userId,
            fingerprint = fp,
            // The name they chose (they send it when accepting); never the user's nickname for them.
            name = previous?.name ?: RosterRules.cleanName(contact.profileName.orEmpty()),
            status = status,
            trust = trustLetter(contact),
        )
    }

    // ── Sending messages ──────────────────────────────────────────────────

    /**
     * Where the sends run: off the main thread, as sealing a copy for every member would hold up
     * the chat. Tests keep them on their own thread, where the fakes are.
     */
    internal var sendContext: kotlin.coroutines.CoroutineContext = Dispatchers.IO

    override suspend fun sendText(groupId: String, text: String, replyTo: Message?) = withContext(NonCancellable + sendContext) {
        val body = text.trim()
        require(body.isNotEmpty()) { "Empty message" }
        val row = newOwnRow(groupId, body, replyTo)
        messageDao.insert(row)
        touchPreview(row)
        fanOut(row)
    }

    override suspend fun sendMedia(
        groupId: String,
        media: MessageMedia,
        bytes: ByteArray,
        caption: String,
        replyTo: Message?,
        hdBytes: ByteArray?,
    ) = withContext(NonCancellable + sendContext) {
        require(bytes.isNotEmpty() && bytes.size <= MediaPayload.MAX_BYTES) { "Media too large" }
        require(hdBytes == null || (media.kind == MediaKind.PHOTO && hdBytes.size <= MediaPayload.HD_MAX_BYTES)) { "Bad HD copy" }
        val base = newOwnRow(groupId, caption, replyTo)
        val key = mediaStore.save(base.id, bytes)
        val hdKey = hdBytes?.let { fileDrop.encryptBytes(it, base.id + MediaStore.HD_SUFFIX) }
        val row = base.copy(
            mediaKind = media.kind.wire, mediaMime = media.mime, mediaKey = key,
            mediaDurationMs = media.durationMs, mediaWidth = media.width, mediaHeight = media.height,
            mediaSize = hdBytes?.size?.toLong() ?: 0,
            mediaState = if (hdKey != null) FileState.UPLOADING.wire else null,
            hdKey = hdKey,
            albumId = media.album?.takeIf { media.kind == MediaKind.PHOTO },
            albumIndex = media.albumIndex.takeIf { media.kind == MediaKind.PHOTO && media.album != null } ?: 0,
        )
        try {
            messageDao.insert(row)
        } catch (e: Exception) {
            mediaStore.delete(base.id)
            if (hdKey != null) mediaStore.delete(base.id + MediaStore.HD_SUFFIX)
            throw e
        }
        touchPreview(row)
        if (hdKey != null) transfers.upload(row.id) else fanOut(row)
    }

    override suspend fun sendFile(groupId: String, uri: android.net.Uri, caption: String, replyTo: Message?) =
        sendStored(groupId, caption, replyTo) { fileDrop.encrypt(uri, it, MessageRepositoryImpl.MAX_FILE_BYTES) }

    override suspend fun sendVideo(
        groupId: String,
        uri: android.net.Uri,
        video: com.sotto.app.media.VideoInfo,
        plan: com.sotto.app.media.VideoPlan,
        caption: String,
        replyTo: Message?,
    ) = sendStored(groupId, caption, replyTo) { fileDrop.queueVideo(uri, video, plan, it) }

    private suspend fun sendStored(
        groupId: String,
        caption: String,
        replyTo: Message?,
        makeFile: suspend (messageId: String) -> com.sotto.app.data.media.EncryptedFile,
    ) = withContext(NonCancellable + sendContext) {
        val base = newOwnRow(groupId, caption, replyTo)
        val file = makeFile(base.id)
        val row = base.copy(
            mediaKind = MediaKind.FILE.wire, mediaMime = file.mime, mediaKey = file.key, mediaName = file.name,
            mediaSize = file.size, mediaState = FileState.UPLOADING.wire, thumbnail = file.thumbnail,
            mediaDurationMs = file.durationMs,
            // A video's time starts once it's compressed.
            expiresAt = if (fileDrop.isUncompressed(base.id)) null else base.expiresAt,
        )
        try {
            messageDao.insert(row)
        } catch (e: Exception) {
            mediaStore.delete(base.id)
            if (fileDrop.isUncompressed(base.id)) fileDrop.forgetVideo(base.id)
            throw e
        }
        touchPreview(row)
        // Up once to the store for every member, in the background; the message follows (finishSend).
        transfers.upload(row.id)
    }

    /** A new row for our message in [groupId], not stored yet. */
    private suspend fun newOwnRow(groupId: String, text: String, replyTo: Message?): MessageEntity {
        val me = env.me() ?: throw IllegalStateException("No identity")
        val group = groupDao.get(groupId) ?: throw IllegalStateException("No such group")
        if (GroupStatus.fromWire(group.status) != GroupStatus.ACTIVE) throw IllegalStateException("Not a member")
        val logicalId = GroupIds.newId()
        val now = env.now()
        val reply = replyTo?.takeIf { it.conversationId == groupId }?.let { messageDao.getById(it.id) }
        return MessageEntity(
            id = GroupIds.rowId(groupId, me, logicalId),
            conversationId = groupId,
            senderId = me,
            recipientId = "",
            encryptedBody = ByteArray(0),
            nonce = ByteArray(0),
            plaintext = text,
            state = MessageState.SENDING.name,
            timestamp = now,
            expiresAt = group.timerMs.takeIf { it > 0 }?.let { now + it },
            isOutgoing = true,
            replyToId = reply?.id,
            replyQuote = reply?.let { ReplyPayload.quoteOf(quoteText(MediaKind.fromWire(it.mediaKind), it.plaintext, it.mediaName.orEmpty())) },
            replyToOwn = reply?.senderId == me,
            groupId = groupId,
            groupMessageId = logicalId,
        )
    }

    /** What goes in [row]'s packet body: its text, or the media or file payload a 1:1 message would carry. */
    private suspend fun bodyOf(row: MessageEntity): String {
        if (row.mediaKind == MediaKind.FILE.wire) {
            val id = row.attachmentId ?: throw IllegalStateException("File not uploaded")
            val key = row.mediaKey ?: throw IllegalStateException("File without a key")
            return FilePayload.encode(
                id, key, row.mediaName ?: "file", row.mediaMime ?: "application/octet-stream",
                row.mediaSize, row.plaintext, null, row.thumbnail, row.mediaDurationMs, direct = false,
            )
        }
        val kind = MediaKind.fromWire(row.mediaKind)
        if (kind != null) {
            val key = row.mediaKey ?: throw IllegalStateException("Media without a key")
            val bytes = mediaStore.load(row.id, key) ?: throw IllegalStateException("Media file missing")
            val hd = row.hdKey?.let { hdKey ->
                MediaPayload.Hd(row.attachmentId ?: throw IllegalStateException("HD copy not uploaded"), hdKey, row.mediaSize)
            }
            val media = MessageMedia(kind, row.mediaMime.orEmpty(), row.mediaDurationMs, row.mediaWidth, row.mediaHeight, album = row.albumId, albumIndex = row.albumIndex)
            return MediaPayload.encode(media, bytes, row.plaintext, null, hd)
        }
        return row.plaintext
    }

    /** The reference a packet carries for the message [row] replies to. */
    private suspend fun replyRef(row: MessageEntity): GroupRef? {
        val target = row.replyToId?.let { messageDao.getById(it) } ?: return null
        val id = target.groupMessageId ?: return null
        return GroupRef(target.senderId, id)
    }

    suspend fun isMember(groupId: String): Boolean =
        groupDao.get(groupId)?.let { GroupStatus.fromWire(it.status) } == GroupStatus.ACTIVE

    /** When a message of [groupId] sent now disappears. */
    suspend fun expiryFrom(groupId: String): Long? =
        groupDao.get(groupId)?.timerMs?.takeIf { it > 0 }?.let { env.now() + it }

    /** Our message [row], which nobody was sent anything of, is gone; the group list shows the one before it. */
    suspend fun takeBack(row: MessageEntity) = withContext(NonCancellable) {
        val groupId = row.groupId ?: return@withContext
        lockFor(groupId).withLock {
            messageDao.delete(row.id)
            if (groupDao.get(groupId)?.lastMessageTimestamp != row.timestamp) return@withLock
            val last = messageDao.getLatest(groupId) ?: return@withLock groupDao.clearPreviewsWithoutMessage()
            val name = if (last.isOutgoing) "" else nameOf(groupId, last.senderId)
            val line = if (MessageState.valueOf(last.state).isUnsent) withSender(env.unsentNote(last.isOutgoing), name) else previewWithSender(last, name)
            groupDao.updatePreview(groupId, line, last.timestamp, 0)
        }
    }

    /** Called by [MessageRepositoryImpl.finishSend] for a group message whose file goes through the store. */
    suspend fun finishSend(entity: MessageEntity) {
        if (!entity.isOutgoing || entity.groupId == null) return
        if (entity.state != MessageState.SENDING.name) return
        // Left, or removed, since Send was tapped: it goes to nobody.
        if (!isMember(entity.groupId)) return markSendFailed(entity)
        val recipients = recipientsFor(entity.groupId).map { it.userId }
        val ready = if (recipients.isEmpty()) {
            entity
        } else {
            // It may be stopped (it goes on from there later); the copies, once begun, not.
            transport.get().upload(entity, recipients)
        }
        withContext(NonCancellable) { fanOut(ready) }
    }

    /** A file upload that won't go: the message fails (a retry uploads again, then sends). */
    suspend fun markSendFailed(entity: MessageEntity) {
        if (entity.state == MessageState.SENDING.name) messageDao.updateState(entity.id, MessageState.FAILED.name)
    }

    /** Active members to send [groupId]'s content to (not the user). */
    private suspend fun recipientsFor(groupId: String): List<GroupMemberEntity> {
        val me = env.me()
        return groupDao.getMembers(groupId).filter { it.status == MEMBER_ACTIVE && it.userId != me }
    }

    /** Queues and sends a copy of our message [row] for every active member. */
    private suspend fun fanOut(row: MessageEntity) {
        val groupId = row.groupId ?: return
        val me = env.me() ?: return
        val group = groupDao.get(groupId) ?: return
        if (recipientsFor(groupId).isEmpty()) {
            // Nobody else to send to (everyone left, or is still invited): it's sent.
            if (row.mediaKind == MediaKind.FILE.wire) messageDao.setMediaState(row.id, FileState.READY.wire)
            else if (row.mediaState == FileState.UPLOADING.wire) messageDao.setMediaState(row.id, FileState.SENT.wire)
            messageDao.updateState(row.id, MessageState.SENT.name)
            return
        }
        val epoch = group.epoch
        val body = bodyOf(row)
        val ref = replyRef(row)
        val logicalId = row.groupMessageId ?: return
        val now = env.now()
        val copies = recipientsFor(groupId).map { member ->
            val packet = GroupPacket(
                kind = GroupPacket.KIND_MSG, groupId = groupId, id = logicalId, sender = me, to = member.userId,
                epoch = epoch, timestamp = row.timestamp, body = body,
                replyTo = ref, replyQuote = ref?.let { UnsendPayload.wireQuote(row.replyQuote).take(GroupPacketCodec.MAX_QUOTE) },
            )
            copyFor(groupId, row.id, member.userId, packet, now)
        }
        groupDao.insertCopies(copies)
        // Our file is up for every member: here it's simply ours to open (no "not downloaded
        // yet": several members fetch it, each in their own time; the copies say who has it).
        if (row.mediaKind == MediaKind.FILE.wire) messageDao.setMediaState(row.id, FileState.READY.wire)
        deliver(groupDao.getCopiesForMessage(row.id))
        refreshState(row.id)
        scheduleIfFailed(row.id)
    }

    /** Some copy of message [messageId] failed: the outbox sends it again by itself (AutoResend). */
    private suspend fun scheduleIfFailed(messageId: String) {
        if (groupDao.getCopiesForMessage(messageId).any { it.state == COPY_FAILED }) env.scheduleOutbox()
    }

    /** A queued copy of [packet] for [recipient]; skipped for someone blocked, failed for someone without matching keys. */
    private suspend fun copyFor(groupId: String, messageId: String?, recipient: String, packet: GroupPacket, now: Long): GroupOutboxEntity {
        val me = env.me() ?: ""
        val clientId = GroupIds.copyClientId(packet.id, recipient)
        val member = groupDao.getMember(groupId, recipient)
        val blocked = blockedUserDao.isBlocked(recipient)
        val state = when {
            blocked || member?.status == MEMBER_GONE -> COPY_SKIPPED
            else -> COPY_QUEUED
        }
        return GroupOutboxEntity(
            id = clientId,
            groupId = groupId,
            messageId = messageId,
            recipientId = recipient,
            kind = packet.kind,
            packet = if (state == COPY_QUEUED) GroupPacketCodec.encode(packet) else null,
            relayId = ReceiptManager.relayMessageId(me, clientId),
            state = state,
            createdAt = now,
            updatedAt = now,
        )
    }

    private val sendPermits = Semaphore(SEND_PARALLELISM)

    /** Seals (once) and posts each queued or sealed copy in [copies]. */
    private suspend fun deliver(copies: List<GroupOutboxEntity>) = coroutineScope {
        copies.filter { it.state == COPY_QUEUED || it.state == COPY_SEALED }
            .map { copy -> async { sendPermits.withPermit { deliverOne(copy) } } }
            .awaitAll()
    }

    /** Copies being delivered right now: a flush beside a running one, or a tap during one, skips them. */
    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private suspend fun deliverOne(start: GroupOutboxEntity) {
        // Sealing twice would advance the ratchet twice and post two ciphertexts under one id.
        if (!inFlight.add(start.id)) return
        try {
            deliverClaimed(start)
        } finally {
            inFlight.remove(start.id)
        }
    }

    /** Members whose Sotto was found too old for a new session, and when. */
    private val outdatedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** [userId] has updated: their copies needn't wait out [OUTDATED_KEEP_MS]. */
    fun forgetOutdated(userId: String) {
        outdatedAt.remove(userId)
    }

    private suspend fun waitForUpdate(copy: GroupOutboxEntity) {
        groupDao.setWaiting(copy.id, COPY_FAILED, ERROR_OUTDATED, env.now())
        // Only the first time: later tries are that job's own, which backs off.
        if (copy.lastError != ERROR_OUTDATED) env.scheduleOutdated()
    }

    private suspend fun deliverClaimed(start: GroupOutboxEntity) {
        var copy = groupDao.getCopy(start.id) ?: return
        if (copy.state != COPY_QUEUED && copy.state != COPY_SEALED) return
        if (blockedUserDao.isBlocked(copy.recipientId)) {
            groupDao.setState(copy.id, COPY_SKIPPED, env.now())
            return
        }
        try {
            // Sealed for prekeys that go after a while: sealed again, for the current ones.
            val outdated = copy.state == COPY_SEALED && copy.packet != null && kotlin.math.abs(env.now() - copy.sealedAt) > SEAL_KEEP_MS
            if (outdated) {
                // Unless it got there and only the relay's answer was lost: sealed anew it would be
                // opened again, and a reaction notified twice. One still waiting at the relay is
                // no problem, as it keeps one copy per id.
                if (!receipts.get().fetchDeliveries()) throw java.io.IOException("Couldn't ask what was delivered")
                copy = groupDao.getCopy(copy.id) ?: return
                if (copy.state != COPY_SEALED) return
            }
            if (copy.state == COPY_QUEUED || outdated) {
                val member = groupDao.getMember(copy.groupId, copy.recipientId)
                if (member != null && member.keyState != GroupKeyState.OK.wire) {
                    // Keys not pinned (yet) or not the vouched ones: try once more, else this copy waits.
                    val state = memberKeys.ensure(member.userId, member.fingerprint, member.name)
                    groupDao.setKeyState(member.groupId, member.userId, state.wire)
                    if (state != GroupKeyState.OK) {
                        groupDao.setFailed(copy.id, COPY_FAILED, if (state == GroupKeyState.MISMATCH) ERROR_KEYS else ERROR_NO_KEYS, env.now())
                        return
                    }
                }
                val packet = copy.packet ?: throw IllegalStateException("Copy without a packet")
                // Found too old a moment ago: not asked for again with each of their copies.
                if (outdatedAt[copy.recipientId]?.let { kotlin.math.abs(env.now() - it) < OUTDATED_KEEP_MS } == true) {
                    waitForUpdate(copy)
                    return
                }
                val sealed = transport.get().seal(copy.recipientId, packet)
                outdatedAt.remove(copy.recipientId)
                // Kept before it leaves: from here a retry sends exactly these bytes.
                groupDao.setSealed(copy.id, sealed.ciphertext, sealed.nonce, sealed.signature, sealed.pqcSignature, keepPacket = sealed.usesPrekeys, env.now())
                copy = groupDao.getCopy(copy.id) ?: return
                if (copy.state != COPY_SEALED) return
            }
            val sealed = GroupTransport.Sealed(
                copy.ciphertext ?: throw IllegalStateException("Sealed copy without bytes"),
                copy.nonce ?: ByteArray(0),
                copy.signature.orEmpty(),
                copy.pqcSignature.orEmpty(),
            )
            val postedAt = env.now()
            transport.get().post(copy.recipientId, sealed, copy.id)
            groupDao.setSent(copy.id, env.now())
            noteIfSlow(copy, postedAt)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: com.sotto.app.domain.repository.PrekeysMissingException) {
            outdatedAt[copy.recipientId] = env.now()
            waitForUpdate(copy)
        } catch (e: Exception) {
            if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w(TAG, "Copy to ${copy.recipientId.take(8)} failed: ${e.message}")
            groupDao.setFailed(copy.id, COPY_FAILED, e.message?.take(120) ?: e.javaClass.simpleName, env.now())
        }
    }

    /**
     * Diagnostics' slow sends: a copy of the user's text whose post took long. Timed from its own
     * post, not from when the message was queued: in a big group copies wait their turn (a few
     * go at once), and one may have waited for the member's keys; neither is the line.
     */
    private suspend fun noteIfSlow(copy: GroupOutboxEntity, postedAt: Long) {
        val messageId = copy.messageId ?: return // an invitation or roster change, not a send of theirs
        if (env.now() - postedAt < com.sotto.app.connection.DeliveryLog.SLOW_SEND_MS) return
        // A photo or voice message goes up inside every copy: that takes its own time.
        if (messageDao.getById(messageId)?.mediaKind != null) return
        env.noteSent(postedAt)
    }

    /** Sets our message's state from its copies: sending, failed (some), sent, delivered (all), read (all). */
    private suspend fun refreshState(messageId: String) {
        val row = messageDao.getById(messageId) ?: return
        if (!row.isOutgoing || row.groupId == null) return
        // A file still on its way up: the message hasn't gone yet.
        if (row.mediaState == FileState.UPLOADING.wire && row.state == MessageState.SENDING.name) return
        val copies = groupDao.getCopiesForMessage(messageId).filter { it.state != COPY_SKIPPED }
        val state = when {
            copies.any { it.state == COPY_QUEUED || it.state == COPY_SEALED } -> MessageState.SENDING
            copies.any { it.state == COPY_FAILED } -> MessageState.FAILED
            copies.isNotEmpty() && copies.all { it.state == COPY_READ } -> MessageState.SEEN
            copies.isNotEmpty() && copies.all { it.state == COPY_READ || it.state == COPY_DELIVERED } -> MessageState.DELIVERED
            else -> MessageState.SENT
        }
        if (row.state != state.name) messageDao.updateState(messageId, state.name)
    }

    /** Our new message is the group's latest. */
    private suspend fun touchPreview(row: MessageEntity) {
        val groupId = row.groupId ?: return
        groupDao.updatePreview(groupId, previewWithSender(row, ""), row.timestamp, 0)
    }

    override suspend fun retry(messageId: String) = withContext(NonCancellable) {
        val row = messageDao.getById(messageId) ?: return@withContext
        if (!row.isOutgoing || row.groupId == null) return@withContext
        // Claimed in one step: an unsend (or another tap) at the same moment can't have it too.
        if (messageDao.claimState(messageId, MessageState.FAILED.name, MessageState.SENDING.name) == 0) return@withContext
        val copies = groupDao.getCopiesForMessage(messageId)
        if (copies.isEmpty()) {
            // It failed before any copy was made (its file didn't go up): start over.
            messageDao.updateState(messageId, MessageState.SENDING.name)
            if (row.mediaKind == MediaKind.FILE.wire || row.hdKey != null) {
                messageDao.setMediaState(messageId, FileState.UPLOADING.wire)
                transfers.upload(messageId)
            } else {
                fanOut(row)
            }
            return@withContext
        }
        for (copy in copies.filter { it.state == COPY_FAILED }) {
            // Sealed before it failed: the same bytes go again (see deliverClaimed). Never sealed: it's sealed now.
            groupDao.requeueFailed(copy.id, env.now())
        }
        messageDao.updateState(messageId, MessageState.SENDING.name)
        deliver(groupDao.getCopiesForMessage(messageId))
        refreshState(messageId)
        scheduleIfFailed(messageId)
    }

    override suspend fun flushOutbox(): Boolean = withContext(NonCancellable) {
        val waiting = groupDao.getByStates(listOf(COPY_QUEUED, COPY_SEALED), OUTBOX_BATCH)
        // Failed copies go again by themselves: control packets and reactions, and a message's
        // copies while it's fresh (AutoResend; older ones wait for a tap).
        val retrying = retryableFailed()
        for (copy in retrying) {
            groupDao.requeueFailed(copy.id, env.now())
        }
        val all = waiting + retrying
        deliver(all.mapNotNull { groupDao.getCopy(it.id) })
        // One got through to a member others wait for: they have updated, and the rest needn't wait out a backoff.
        val outdated = outdatedMembers().toSet()
        if (all.any { it.recipientId in outdated && groupDao.getCopy(it.id)?.state in GOT_THROUGH }) env.scheduleOutdated()
        all.mapNotNull { it.messageId }.distinct().forEach { refreshState(it) }
        groupDao.pruneControlCopies(env.now() - CONTROL_COPY_KEEP_MS)
        groupDao.getByStates(listOf(COPY_QUEUED, COPY_SEALED), 1).isNotEmpty() ||
            retryableFailed().isNotEmpty()
    }

    private suspend fun outdatedMembers() = groupDao.getOutdatedMembers(MAX_CONTROL_ATTEMPTS, env.now() - AutoResend.WINDOW_MS)

    override suspend fun flushOutdated(): Boolean = withContext(NonCancellable) {
        val tried = deliverToUpdated()
        tried.mapNotNull { it.messageId }.distinct().forEach { refreshState(it) }
        // They have updated, but it failed for another reason: the outbox's from now on.
        if (tried.any { groupDao.getCopy(it.id)?.let { c -> c.state == COPY_FAILED && c.lastError != ERROR_OUTDATED } == true }) env.scheduleOutbox()
        outdatedMembers().isNotEmpty()
    }

    /**
     * One copy at a time, until one gets through: that member has updated, and the rest, which may be many,
     * go too. A failure stops it, as it may be the relay's; a group whose roster doesn't
     * have the member's keys is passed over. Returns those tried.
     */
    private suspend fun deliverToUpdated(): List<GroupOutboxEntity> = outdatedMembers().flatMap { member ->
        val copies = groupDao.getOutdatedCopies(member, MAX_CONTROL_ATTEMPTS, env.now() - AutoResend.WINDOW_MS, OUTBOX_BATCH)
        suspend fun send(some: List<GroupOutboxEntity>) {
            for (copy in some) groupDao.requeueFailed(copy.id, env.now())
            deliver(some.mapNotNull { groupDao.getCopy(it.id) })
        }
        val tried = mutableListOf<GroupOutboxEntity>()
        val passedOver = mutableSetOf<String>()
        while (true) {
            val copy = copies.firstOrNull { it !in tried && it.groupId !in passedOver } ?: break
            tried += copy
            send(listOf(copy))
            val now = groupDao.getCopy(copy.id)
            if (now?.state in GOT_THROUGH) {
                val rest = copies.filter { it !in tried && it.groupId !in passedOver }
                send(rest)
                tried += rest
                break
            }
            if (now?.state == COPY_FAILED && now.lastError == ERROR_KEYS) {
                passedOver += copy.groupId
            } else if (now != null && now.state != COPY_SKIPPED) {
                break // also if another run has it in hand: that one goes on from there (flushOutbox)
            }
        }
        tried
    }

    /** Failed copies sent again without a tap, picked in SQL (see GroupDao.getRetryableFailed). */
    private suspend fun retryableFailed(): List<GroupOutboxEntity> =
        groupDao.getRetryableFailed(MAX_CONTROL_ATTEMPTS, env.now() - AutoResend.WINDOW_MS, OUTBOX_BATCH).filter { retriesItself(it) }

    /** A failed copy the outbox sends again without a tap. */
    private fun retriesItself(copy: GroupOutboxEntity): Boolean =
        // An unsend never stops trying (as one-to-one): a member it misses keeps the message.
        // One waiting for a member's keys goes once the admin vouches for them.
        if (copy.kind == GroupPacket.KIND_UNSEND) true
        else if (copy.messageId == null) copy.attempts < MAX_CONTROL_ATTEMPTS && copy.lastError != ERROR_KEYS
        else AutoResend.copyDue(copy.messageId, copy.attempts, copy.lastError, copy.createdAt, env.now())

    /** Our messages left SENDING by a process death: their copies are sent again (the same bytes). */
    suspend fun resumeInterrupted() {
        flushOutbox()
        for (row in messageDao.getSendingMessages().filter { it.groupId != null }) {
            val copies = groupDao.getCopiesForMessage(row.id)
            if (copies.isEmpty() && row.mediaState != FileState.UPLOADING.wire) {
                // It never got as far as its copies.
                fanOut(row)
            } else {
                refreshState(row.id)
            }
        }
    }

    // ── Reactions ─────────────────────────────────────────────────────────

    override suspend fun react(groupId: String, message: Message, emoji: String?) = withContext(NonCancellable) {
        val me = env.me() ?: throw IllegalStateException("No identity")
        val target = messageDao.getById(message.id) ?: return@withContext
        if (target.groupId != groupId) throw IllegalArgumentException("Not a message of this group")
        val logicalId = target.groupMessageId ?: return@withContext
        val group = groupDao.get(groupId) ?: return@withContext
        if (GroupStatus.fromWire(group.status) != GroupStatus.ACTIVE) throw IllegalStateException("Not a member")
        val current = groupDao.getReactions(target.id).firstOrNull { it.reactorId == me }?.emoji
        if (current == emoji) return@withContext
        if (emoji == null) groupDao.deleteReaction(target.id, me) else groupDao.upsertReaction(GroupReactionEntity(target.id, me, emoji))
        val packetId = GroupIds.newId()
        val now = env.now()
        val copies = recipientsFor(groupId).map { member ->
            copyFor(
                groupId, null, member.userId,
                GroupPacket(
                    kind = GroupPacket.KIND_REACT, groupId = groupId, id = packetId, sender = me, to = member.userId,
                    epoch = group.epoch, timestamp = now, target = GroupRef(target.senderId, logicalId), emoji = emoji.orEmpty(),
                ),
                now,
            )
        }
        groupDao.insertCopies(copies)
        deliver(copies)
        if (copies.any { groupDao.getCopy(it.id)?.state == COPY_FAILED }) env.scheduleOutbox()
    }

    // ── Unsending (ADR-36) ────────────────────────────────────────────────

    /**
     * Empties our group message at once and tells every member, as a control packet the outbox
     * sends again until it's through. Copies of the message itself that haven't gone yet never
     * will. Only while the user is a member: a group they left can't be told anything.
     */
    override suspend fun unsend(messageId: String) = withContext(NonCancellable) {
        val me = env.me() ?: throw IllegalStateException("No identity")
        val row = messageDao.getById(messageId) ?: return@withContext
        val groupId = row.groupId ?: throw IllegalArgumentException("Not a group message")
        require(row.isOutgoing && row.senderId == me) { "Only our own messages can be unsent" }
        if (MessageState.valueOf(row.state).isUnsent) return@withContext
        require(ownUnsendable(row.state)) { "This message can't be unsent now" }
        val logicalId = row.groupMessageId ?: return@withContext
        lockFor(groupId).withLock {
            val group = groupDao.get(groupId) ?: return@withLock
            if (GroupStatus.fromWire(group.status) != GroupStatus.ACTIVE) throw IllegalStateException("Not a member")
            check(messageDao.claimState(messageId, row.state, MessageState.UNSENT.name) == 1) { "The message is being sent" }
            // Its copies go: one not sent yet never will be, and a receipt for one that went changes nothing now.
            val copyIds = groupDao.getCopiesForMessage(messageId).map { it.id }
            groupDao.deleteCopiesForMessage(messageId)
            // One already on its way (the outbox took it before the delete) reaches the relay
            // first, so the unsend can't overtake it and be dropped as naming nothing.
            withTimeoutOrNull(IN_FLIGHT_WAIT_MS) { while (copyIds.any { it in inFlight }) delay(IN_FLIGHT_POLL_MS) }
            wipeUnsent(messageDao, mediaStore, row, MessageState.UNSENT)
            groupDao.deleteReactionsFor(messageId)
            row.attachmentId?.let { id -> runCatching { transport.get().deleteAttachment(id) } }
            notePreviewUnsent(groupId, row, "")
            val packetId = GroupIds.newId()
            val now = env.now()
            val copies = recipientsFor(groupId).map { member ->
                copyFor(
                    groupId, null, member.userId,
                    GroupPacket(
                        kind = GroupPacket.KIND_UNSEND, groupId = groupId, id = packetId, sender = me, to = member.userId,
                        epoch = group.epoch, timestamp = now, target = GroupRef(me, logicalId),
                    ),
                    now,
                )
            }
            groupDao.insertCopies(copies)
            deliver(copies)
            if (copies.any { groupDao.getCopy(it.id)?.state == COPY_FAILED }) env.scheduleOutbox()
        }
    }

    // ── Invitations, leaving ──────────────────────────────────────────────

    override suspend fun acceptInvitation(groupId: String) = withContext(NonCancellable) {
        lockFor(groupId).withLock {
            val group = groupDao.get(groupId) ?: return@withLock
            if (GroupStatus.fromWire(group.status) != GroupStatus.INVITED) return@withLock
            groupDao.setStatus(groupId, GroupStatus.JOINING.wire)
            sendControl(group, group.adminId, GroupPacket.KIND_ACCEPT, name = RosterRules.cleanName(env.myName()))
            env.cancelNotification(groupId)
        }
        Unit
    }

    override suspend fun rejectInvitation(groupId: String) = withContext(NonCancellable) {
        lockFor(groupId).withLock {
            val group = groupDao.get(groupId) ?: return@withLock
            if (GroupStatus.fromWire(group.status) != GroupStatus.INVITED) return@withLock
            groupDao.setStatus(groupId, GroupStatus.REJECTED.wire)
            sendControl(group, group.adminId, GroupPacket.KIND_REJECT)
            env.cancelNotification(groupId)
        }
    }

    override suspend fun leave(groupId: String) = withContext(NonCancellable) {
        val me = env.me() ?: throw IllegalStateException("No identity")
        lockFor(groupId).withLock {
            val group = groupDao.get(groupId) ?: return@withLock
            val status = GroupStatus.fromWire(group.status)
            if (status != GroupStatus.ACTIVE && status != GroupStatus.JOINING) return@withLock
            if (group.adminId == me && !group.frozen && recipientsFor(groupId).isNotEmpty()) {
                // The admin hands over and leaves in one roster, so the group is never without an
                // admin and the new one needn't see the leave first to take them out.
                handOverLocked(group, leaving = true)
            }
            val current = groupDao.get(groupId) ?: return@withLock
            val tellAll = groupDao.getMembers(groupId).filter { it.userId != me && it.status != MEMBER_GONE }.map { it.userId }
            for (to in (tellAll + current.adminId).distinct().filter { it != me }) {
                sendControl(current, to, GroupPacket.KIND_LEAVE)
            }
            groupDao.setStatus(groupId, GroupStatus.LEFT.wire)
            addEvent(groupId, GroupEvent(GroupEvent.YOU_LEFT))
        }
    }

    override suspend fun deleteLocally(groupId: String) = withContext(NonCancellable) {
        lockFor(groupId).withLock {
            val group = groupDao.get(groupId) ?: return@withLock
            val status = GroupStatus.fromWire(group.status)
            if (status == GroupStatus.ACTIVE || status == GroupStatus.JOINING) throw IllegalStateException("Leave the group first")
            messageDao.deleteAllForConversation(groupId)
            groupDao.deleteCopiesForGroup(groupId)
            groupDao.deleteHeldForGroup(groupId)
            groupDao.pruneOrphanReactions()
            if (status == GroupStatus.INVITED) {
                groupDao.setStatus(groupId, GroupStatus.REJECTED.wire)
            } else {
                // Kept as declined, so later packets for it are dropped without asking anyone.
                groupDao.upsert(group.copy(status = GroupStatus.REJECTED.wire, lastMessagePreview = null, unreadCount = 0))
                groupDao.deleteMembers(groupId)
            }
            env.cancelNotification(groupId)
        }
    }

    /** A control packet of [kind] for [to] about [group], queued and sent (retried by the outbox). */
    private suspend fun sendControl(
        group: GroupEntity,
        to: String,
        kind: String,
        name: String? = null,
        roster: GroupRoster? = null,
        sendNow: Boolean = true,
    ) {
        val me = env.me() ?: return
        val now = env.now()
        val packet = GroupPacket(
            kind = kind, groupId = group.id, id = GroupIds.newId(), sender = me, to = to,
            epoch = roster?.epoch ?: group.epoch, timestamp = now, name = name, roster = roster,
        )
        val copy = copyFor(group.id, null, to, packet, now)
        groupDao.insertCopies(listOf(copy))
        if (!sendNow) {
            env.scheduleOutbox()
            return
        }
        deliver(listOf(copy))
        if (groupDao.getCopy(copy.id)?.state == COPY_FAILED) env.scheduleOutbox()
    }

    // ── Admin ─────────────────────────────────────────────────────────────

    override suspend fun rename(groupId: String, title: String) = asAdmin(groupId) { group, roster ->
        val clean = RosterRules.cleanTitle(title)
        require(clean.isNotEmpty()) { "A group needs a name" }
        if (clean == roster.title) return@asAdmin
        issue(group, roster.copy(title = clean))
    }

    override suspend fun setTimer(groupId: String, timerMs: Long) = asAdmin(groupId) { group, roster ->
        require(timerMs in 0..GroupRoster.MAX_TIMER_MS) { "Timer" }
        if (timerMs == roster.timerMs) return@asAdmin
        issue(group, roster.copy(timerMs = timerMs))
    }

    override suspend fun invite(groupId: String, memberIds: List<String>) = asAdmin(groupId) { group, roster ->
        val me = env.me() ?: return@asAdmin
        val added = memberIds.distinct().filter { it != me && roster.member(it) == null }
        if (added.isEmpty()) return@asAdmin
        require(roster.members.size + added.size <= GroupRoster.MAX_MEMBERS) { "At most ${GroupRoster.MAX_MEMBERS} members" }
        val entries = added.map { rosterEntryForContact(it, RosterMember.INVITED, previous = null) }
        issue(group, roster.copy(members = (roster.members + entries).sortedBy { it.userId }))
    }

    override suspend fun remove(groupId: String, memberId: String) = asAdmin(groupId) { group, roster ->
        val me = env.me() ?: return@asAdmin
        require(memberId != me) { "Leave instead" }
        if (roster.member(memberId) == null) return@asAdmin
        issue(group, roster.copy(members = roster.members.filter { it.userId != memberId }))
    }

    override suspend fun makeAdmin(groupId: String, memberId: String) = asAdmin(groupId) { group, roster ->
        require(roster.isActive(memberId)) { "Only an active member can be admin" }
        val me = env.me() ?: return@asAdmin
        if (memberId == me) return@asAdmin
        issue(group, roster.copy(admin = memberId))
    }

    override suspend fun deleteGroup(groupId: String) = asAdmin(groupId) { group, roster ->
        issue(group, roster.copy(deleted = true))
    }

    override suspend fun groupsToHandOver(): List<Group> {
        val me = env.me() ?: return emptyList()
        return groupDao.getAll().filter {
            it.adminId == me && !it.frozen && GroupStatus.fromWire(it.status) == GroupStatus.ACTIVE && recipientsFor(it.id).isNotEmpty()
        }.map { toDomain(it) }
    }

    override suspend fun handOverAll(): Int = withContext(NonCancellable) {
        var count = 0
        for (g in groupsToHandOver()) {
            lockFor(g.id).withLock {
                groupDao.get(g.id)?.let { handOverLocked(it); count++ }
            }
        }
        count
    }

    /** Hands [group] (ours) to another active member whose keys we have; [leaving]: and drops us from it. */
    private suspend fun handOverLocked(group: GroupEntity, leaving: Boolean = false) {
        val roster = parseRoster(group.roster)
        val me = env.me() ?: return
        // Only someone whose keys check out: the handover vouches for exactly those.
        val heir = roster.activeMembers.firstOrNull { it.userId != me && memberUsable(group.id, it.userId) } ?: return
        val members = if (leaving) roster.members.filter { it.userId != me } else roster.members
        issue(group, roster.copy(admin = heir.userId, members = members), myStatus = if (leaving) GroupStatus.LEFT else null)
    }

    private suspend fun memberUsable(groupId: String, userId: String): Boolean =
        groupDao.getMember(groupId, userId)?.let { it.status == MEMBER_ACTIVE && it.keyState == GroupKeyState.OK.wire } == true

    /** Runs [change] for a group the user is the admin of, under its lock. */
    private suspend fun asAdmin(groupId: String, change: suspend (GroupEntity, GroupRoster) -> Unit) = withContext(NonCancellable) {
        val me = env.me() ?: throw IllegalStateException("No identity")
        lockFor(groupId).withLock {
            val group = groupDao.get(groupId) ?: throw IllegalStateException("No such group")
            if (group.adminId != me) throw IllegalStateException("Only the admin can change the group")
            if (group.frozen || GroupStatus.fromWire(group.status) != GroupStatus.ACTIVE) throw IllegalStateException("The group can't change")
            change(group, parseRoster(group.roster))
        }
    }

    /**
     * Issues [draft] (the stored roster, changed) as the next epoch: signed, taken here, and sent
     * to everyone in the old or new roster. A new admin gets a signed handover in it.
     * Call with the group's lock held.
     */
    private suspend fun issue(group: GroupEntity, draft: GroupRoster, sendNow: Boolean = true, myStatus: GroupStatus? = null) {
        val me = env.me() ?: return
        val previous = parseRoster(group.roster)
        val epoch = previous.epoch + 1
        var transfers = previous.transfers
        val refreshed = draft.members.map { m ->
            // Our own keys as they are now: we may have got new ones since the last list.
            if (m.userId == me) return@map m.copy(name = RosterRules.cleanName(env.myName()), fingerprint = env.myFingerprint() ?: m.fingerprint)
            // Our own contacts: our pin and how we verified them. Members we only know through
            // the group keep the vouch they came with.
            val contact = contactDao.getByUserId(m.userId) ?: return@map m
            val fp = fingerprintToList(m, contact)
            // Read again: asking the relay may have moved the pin.
            val pinned = contactDao.getByUserId(m.userId)
            if (pinned == null || pinned.groupOnly || fp != pinned.keyFingerprint) m.copy(fingerprint = fp)
            else m.copy(fingerprint = fp, trust = trustLetter(pinned))
        }
        if (draft.admin != me) {
            // The keys the handover vouches for are the ones this roster names (after the refresh above).
            val heirFp = refreshed.firstOrNull { it.userId == draft.admin }?.fingerprint ?: throw IllegalStateException("No keys for the new admin")
            transfers = transfers + RosterRules.transfer(group.id, epoch, me, draft.admin, heirFp, signatures)
        }
        val roster = RosterRules.sign(
            draft.copy(
                epoch = epoch, issuer = me, members = refreshed,
                transfers = transfers.takeLast(GroupRoster.MAX_TRANSFERS),
            ),
            signatures,
        )
        RosterRules.validate(roster)?.let { throw IllegalStateException("Roster: $it") }
        // Anything the relay is asked for comes first: were the app stopped between storing the
        // roster and queueing it for the members, they'd never get it.
        val keyStates = if (roster.deleted || (myStatus ?: GroupStatus.ACTIVE) != GroupStatus.ACTIVE) emptyMap()
        else roster.members.filter { it.userId != me && it.status == RosterMember.ACTIVE }
            .associate { it.userId to memberKeys.ensure(it.userId, it.fingerprint, it.name) }
        applyRoster(group, roster, myStatus, invitedBy = null, keyStates)
        sendRoster(roster, previous, sendNow)
    }

    /** Sends [roster] (ours) to everyone in it or in [previous]: an invitation to those newly invited. */
    private suspend fun sendRoster(roster: GroupRoster, previous: GroupRoster?, sendNow: Boolean = true) {
        val me = env.me() ?: return
        val group = groupDao.get(roster.groupId) ?: return
        val recipients = (roster.members.map { it.userId } + previous?.members?.map { it.userId }.orEmpty())
            .distinct().filter { it != me }
        val packetId = GroupIds.newId()
        val now = env.now()
        val copies = recipients.map { to ->
            val newlyInvited = roster.member(to)?.status == RosterMember.INVITED && previous?.member(to) == null
            val kind = if (newlyInvited) GroupPacket.KIND_INVITE else GroupPacket.KIND_ROSTER
            copyFor(
                group.id, null, to,
                GroupPacket(kind = kind, groupId = group.id, id = packetId, sender = me, to = to, epoch = roster.epoch, timestamp = now, roster = roster),
                now,
            )
        }
        groupDao.insertCopies(copies)
        if (!sendNow) {
            // While messages are being fetched: sent in the background, not in the fetch's way.
            env.scheduleOutbox()
            return
        }
        deliver(copies)
        if (copies.any { groupDao.getCopy(it.id)?.state == COPY_FAILED }) env.scheduleOutbox()
    }

    // ── Taking rosters ────────────────────────────────────────────────────

    /**
     * Stores [roster] (already verified) for its group, with its members and their keys, records
     * what changed as events, and sets the user's own status. [previousGroup] is the stored row
     * (null for an invitation or a new group). [keyStates]: members whose keys were just seen to.
     * Call with the group's lock held.
     */
    private suspend fun applyRoster(
        previousGroup: GroupEntity?,
        roster: GroupRoster,
        status: GroupStatus?,
        invitedBy: String?,
        keyStates: Map<String, GroupKeyState> = emptyMap(),
    ) {
        val me = env.me() ?: return
        val previous = previousGroup?.let { runCatching { parseRoster(it.roster) }.getOrNull() }
        val oldStatus = previousGroup?.let { GroupStatus.fromWire(it.status) }
        val newStatus = status ?: when {
            roster.deleted -> GroupStatus.ENDED
            roster.isActive(me) -> GroupStatus.ACTIVE
            roster.member(me)?.status == RosterMember.INVITED -> if (oldStatus == GroupStatus.JOINING) GroupStatus.JOINING else GroupStatus.INVITED
            oldStatus == GroupStatus.INVITED -> GroupStatus.REJECTED // invitation withdrawn
            else -> GroupStatus.REMOVED
        }
        val now = env.now()
        val entity = GroupEntity(
            id = roster.groupId,
            title = roster.title,
            adminId = roster.admin,
            epoch = roster.epoch,
            timerMs = roster.timerMs,
            status = newStatus.wire,
            roster = json.encodeToString(GroupRoster.serializer(), roster),
            invitedBy = if (newStatus == GroupStatus.INVITED || newStatus == GroupStatus.JOINING) invitedBy ?: previousGroup?.invitedBy else null,
            frozen = previousGroup?.frozen ?: false,
            lastMessagePreview = previousGroup?.lastMessagePreview,
            lastMessageTimestamp = previousGroup?.lastMessageTimestamp,
            unreadCount = previousGroup?.unreadCount ?: 0,
            createdAt = previousGroup?.createdAt ?: now,
        )
        // An invitation or a new group starts with no line and nothing unread. A stored group
        // keeps its line and its unread count as they are now, not as [previousGroup] had them:
        // it was read a while ago (keys may have been fetched since), and both change outside
        // the group's lock.
        if (previousGroup == null) groupDao.upsert(entity) else groupDao.upsertKeepingListState(entity)
        val oldMembers = groupDao.getMembers(roster.groupId).associateBy { it.userId }
        val members = roster.members.map { m ->
            val old = oldMembers[m.userId]
            val keyState = when {
                m.userId == me -> GroupKeyState.OK
                // Keys are needed once there's something to say to them: as a member, or for the admin.
                newStatus == GroupStatus.ACTIVE && m.status == RosterMember.ACTIVE -> keyStates[m.userId] ?: memberKeys.ensure(m.userId, m.fingerprint, m.name)
                old != null && old.fingerprint == m.fingerprint -> GroupKeyState.fromWire(old.keyState)
                else -> GroupKeyState.PENDING
            }
            GroupMemberEntity(
                groupId = roster.groupId,
                userId = m.userId,
                name = m.name,
                role = if (m.userId == roster.admin) ROLE_ADMIN else ROLE_MEMBER,
                // A member who left or deleted their account stays gone until the admin's roster drops them.
                status = if (old?.status == MEMBER_GONE && old.fingerprint == m.fingerprint) MEMBER_GONE
                else if (m.status == RosterMember.ACTIVE) MEMBER_ACTIVE else MEMBER_INVITED,
                fingerprint = m.fingerprint,
                vouchedTrust = m.trust,
                keyState = keyState.wire,
            )
        }
        groupDao.replaceMembers(roster.groupId, members)
        if (previous != null) recordChanges(roster.groupId, previous, roster, oldStatus, newStatus, members, oldMembers)
        members.filter { it.keyState == GroupKeyState.MISMATCH.wire && oldMembers[it.userId]?.keyState != GroupKeyState.MISMATCH.wire }
            .forEach { showKeysMismatch(roster.groupId, it.userId) }
        if (newStatus == GroupStatus.ENDED || newStatus == GroupStatus.REMOVED || newStatus == GroupStatus.REJECTED) {
            groupDao.deleteHeldForGroup(roster.groupId)
        }
    }

    override suspend fun showKeysMismatch(groupId: String, userId: String) =
        addEvent(groupId, GroupEvent(GroupEvent.KEYS_MISMATCH, listOf(userId), listOf(nameOf(groupId, userId))))

    /** Events for what changed from [old] to [new]. */
    private suspend fun recordChanges(
        groupId: String,
        old: GroupRoster,
        new: GroupRoster,
        oldStatus: GroupStatus?,
        newStatus: GroupStatus,
        members: List<GroupMemberEntity>,
        previousMembers: Map<String, GroupMemberEntity>,
    ) {
        val me = env.me() ?: return
        fun name(id: String) = members.firstOrNull { it.userId == id }?.name?.ifBlank { null } ?: old.member(id)?.name?.ifBlank { null } ?: id.take(8)
        suspend fun shown(id: String) = contactDao.getByUserId(id)?.takeIf { !it.groupOnly }?.displayName ?: name(id)
        if (newStatus == GroupStatus.ACTIVE && oldStatus != GroupStatus.ACTIVE) addEvent(groupId, GroupEvent(GroupEvent.YOU_JOINED))
        val joined = new.activeMembers.filter { it.userId != me && !old.isActive(it.userId) }
        if (joined.isNotEmpty() && oldStatus == GroupStatus.ACTIVE) {
            addEvent(groupId, GroupEvent(GroupEvent.JOINED, joined.map { it.userId }, joined.map { shown(it.userId) }))
        }
        val invited = new.members.filter { it.status == RosterMember.INVITED && old.member(it.userId) == null && it.userId != me }
        if (invited.isNotEmpty() && oldStatus == GroupStatus.ACTIVE) {
            addEvent(groupId, GroupEvent(GroupEvent.INVITED, invited.map { it.userId }, invited.map { shown(it.userId) }))
        }
        val goneIds = old.members.filter { new.member(it.userId) == null && it.userId != me }
        for (m in goneIds) {
            // Someone who told us they left (or whose account went) is already noted as gone;
            // anyone else the admin removed.
            if (previousMembers[m.userId]?.status == MEMBER_GONE) continue
            val type = if (m.status == RosterMember.INVITED) GroupEvent.DECLINED else GroupEvent.REMOVED
            addEvent(groupId, GroupEvent(type, listOf(m.userId), listOf(shown(m.userId))))
        }
        // The user's own change: no name (it reads "You ...").
        val by = if (new.issuer == me) "" else shown(new.issuer)
        if (new.title != old.title) addEvent(groupId, GroupEvent(GroupEvent.TITLE, listOf(new.issuer), listOf(by), new.title))
        if (new.timerMs != old.timerMs) addEvent(groupId, GroupEvent(GroupEvent.TIMER, listOf(new.issuer), listOf(by), new.timerMs.toString()))
        if (new.admin != old.admin) addEvent(groupId, GroupEvent(GroupEvent.ADMIN, listOf(new.admin), listOf(if (new.admin == me) "" else shown(new.admin))))
        if (newStatus == GroupStatus.ENDED && oldStatus != GroupStatus.ENDED) addEvent(groupId, GroupEvent(GroupEvent.ENDED))
        if (newStatus == GroupStatus.REMOVED && oldStatus == GroupStatus.ACTIVE) addEvent(groupId, GroupEvent(GroupEvent.YOU_REMOVED))
    }

    private suspend fun addEvent(groupId: String, event: GroupEvent) {
        val me = env.me() ?: ""
        val now = env.now()
        messageDao.insert(
            MessageEntity(
                id = "gevent-" + GroupIds.newId(),
                conversationId = groupId,
                senderId = me,
                recipientId = "",
                encryptedBody = ByteArray(0),
                nonce = ByteArray(0),
                plaintext = GroupEvent.encode(event),
                state = MessageState.GROUP_EVENT.name,
                timestamp = now,
                expiresAt = null,
                isOutgoing = false,
                groupId = groupId,
            ),
        )
    }

    // ── Receiving ─────────────────────────────────────────────────────────

    /** A group packet whose envelope checked out, from [sender]. */
    class Inbound(
        /** The relay's id for this envelope. */
        val relayId: String,
        val sender: String,
        val plaintext: String,
        val timestamp: Long,
        /** The fingerprint of the keys the envelope was verified with. */
        val senderFingerprint: String,
        /** Keys from the relay that verified it, for a sender this phone has none pinned for (else null). */
        val newSenderKeys: VerifiedKeys?,
    )

    /**
     * Handles one group packet. Never throws for a bad packet: what can't be taken is dropped
     * (the caller acknowledges it), what arrived early is held.
     */
    suspend fun receive(inbound: Inbound) {
        val me = env.me() ?: return
        val packet = when (val decoded = GroupPacketCodec.decode(inbound.plaintext, env.now())) {
            is GroupPacketCodec.Decoded.Ok -> decoded.packet
            is GroupPacketCodec.Decoded.Invalid -> return drop(inbound, "invalid: ${decoded.reason}")
            GroupPacketCodec.Decoded.Unsupported -> return drop(inbound, "newer group protocol")
        }
        // The packet's sender and recipient must be the envelope's.
        if (packet.sender != inbound.sender) return drop(inbound, "sender doesn't match the envelope")
        if (packet.to != me) return drop(inbound, "not addressed to us")
        lockFor(packet.groupId).withLock {
            try {
                when (packet.kind) {
                    GroupPacket.KIND_INVITE -> onInvite(packet, inbound)
                    GroupPacket.KIND_ROSTER -> onRoster(packet, inbound)
                    GroupPacket.KIND_ACCEPT, GroupPacket.KIND_REJECT -> onAnswer(packet, inbound)
                    GroupPacket.KIND_LEAVE -> onLeave(packet, inbound)
                    GroupPacket.KIND_MSG, GroupPacket.KIND_REACT, GroupPacket.KIND_UNSEND -> onContent(packet, inbound, fromHeld = false)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Its ratchet key is used up: a redelivery couldn't be read again. Kept, decrypted,
                // and tried again later (retryHeld), rather than lost.
                if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w(TAG, "Group packet kept for a retry: ${e.message}")
                runCatching { hold(packet, inbound) }
            }
        }
    }

    private fun drop(inbound: Inbound, why: String) {
        if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w(TAG, "Dropped group packet from ${inbound.sender.take(8)}: $why")
    }

    /** Someone the user knows and talks to: a contact (not group-only), accepted, not blocked. */
    private suspend fun isTrustedContact(userId: String): Boolean {
        val contact = contactDao.getByUserId(userId) ?: return false
        if (contact.groupOnly || blockedUserDao.isBlocked(userId)) return false
        return conversationDao.getByContactId(userId)?.isApproved == true
    }

    private suspend fun onInvite(packet: GroupPacket, inbound: Inbound) {
        val me = env.me() ?: return
        val roster = packet.roster ?: return
        val existing = groupDao.get(packet.groupId)
        val status = existing?.let { GroupStatus.fromWire(it.status) }
        if (status == GroupStatus.INVITED || status == GroupStatus.JOINING || status == GroupStatus.ACTIVE) {
            // We know this group: it's an update like any other.
            return onRoster(packet, inbound)
        }
        // Invitations only from people the user knows and accepted: never from a stranger.
        if (!isTrustedContact(inbound.sender)) return drop(inbound, "invitation from someone not a contact")
        if (existing != null && roster.epoch <= existing.epoch) return drop(inbound, "old invitation")
        val verdict = verify(roster, null, inbound.sender)
        if (verdict != RosterRules.Verdict.Accept) return drop(inbound, "invitation: $verdict")
        if (roster.member(me)?.status != RosterMember.INVITED) return drop(inbound, "invitation doesn't invite us")
        if (roster.deleted) return drop(inbound, "invitation to a deleted group")
        applyRoster(null, roster, GroupStatus.INVITED, invitedBy = inbound.sender)
        groupDao.get(packet.groupId)?.let { env.notifyInvitation(it, nameOf(it.id, inbound.sender)) }
    }

    /** The signing keys this phone has pinned for everyone [roster] (or [stored]) may need checked. */
    private suspend fun pinnedKeys(roster: GroupRoster, stored: GroupRoster?): Map<String, com.sotto.app.group.SigningKeys?> {
        val ids = (roster.transfers.flatMap { listOf(it.from, it.to) } + listOf(roster.issuer, roster.admin) +
            listOfNotNull(stored?.admin)).distinct()
        return ids.associateWith { memberKeys.signingKeys(it) }
    }

    private suspend fun onRoster(packet: GroupPacket, inbound: Inbound) {
        val roster = packet.roster ?: return
        val group = groupDao.get(packet.groupId) ?: return drop(inbound, "roster for an unknown group")
        val status = GroupStatus.fromWire(group.status)
        if (status != GroupStatus.INVITED && status != GroupStatus.JOINING && status != GroupStatus.ACTIVE) {
            return drop(inbound, "roster for a group we're not in")
        }
        val stored = parseRoster(group.roster)
        var verdict = verify(roster, stored, inbound.sender)
        // An admin (or one in the handover chain) whose keys we haven't pinned: the roster we
        // hold, or a handover already checked, says which keys to take. Never the new roster.
        var tries = 0
        while (tries++ <= GroupRoster.MAX_TRANSFERS) {
            val need = verdict as? RosterRules.Verdict.NeedKeys ?: break
            val fp = need.fingerprint ?: break
            val state = memberKeys.ensure(need.userId, fp, stored.member(need.userId)?.name.orEmpty())
            if (groupDao.getMember(group.id, need.userId) != null) groupDao.setKeyState(group.id, need.userId, state.wire)
            if (state != GroupKeyState.OK) break
            verdict = verify(roster, stored, inbound.sender)
        }
        when (verdict) {
            RosterRules.Verdict.Accept -> Unit
            RosterRules.Verdict.Stale -> return
            is RosterRules.Verdict.NeedKeys -> return hold(packet, inbound)
            is RosterRules.Verdict.Reject -> return drop(inbound, "roster: ${verdict.reason}")
        }
        applyRoster(group, roster, null, invitedBy = null)
        // Just made admin: members who already told us they left go from the roster now.
        val me = env.me()
        val current = groupDao.get(group.id)
        if (current != null && current.adminId == me && roster.issuer != me && !current.frozen &&
            GroupStatus.fromWire(current.status) == GroupStatus.ACTIVE
        ) {
            val gone = groupDao.getMembers(group.id).filter { it.status == MEMBER_GONE }.map { it.userId }.toSet()
            if (gone.isNotEmpty()) issue(current, roster.copy(members = roster.members.filter { it.userId !in gone }), sendNow = false)
        }
        releaseHeld(group.id)
    }

    private suspend fun verify(roster: GroupRoster, stored: GroupRoster?, sender: String): RosterRules.Verdict {
        val keys = pinnedKeys(roster, stored)
        return RosterRules.verifyUpdate(roster, stored, sender, { id -> keys[id] }, signatures)
    }

    /** An invitee's answer, to us as the admin. */
    private suspend fun onAnswer(packet: GroupPacket, inbound: Inbound) {
        val me = env.me() ?: return
        val group = groupDao.get(packet.groupId) ?: return drop(inbound, "answer for an unknown group")
        if (group.adminId != me || group.frozen || GroupStatus.fromWire(group.status) != GroupStatus.ACTIVE) {
            return drop(inbound, "answer, but we're not the admin")
        }
        val roster = parseRoster(group.roster)
        val entry = roster.member(inbound.sender) ?: return drop(inbound, "answer from someone not invited")
        if (inbound.senderFingerprint != entry.fingerprint) return drop(inbound, "answer not signed with the invited keys")
        if (packet.kind == GroupPacket.KIND_REJECT) {
            if (entry.status != RosterMember.INVITED) return drop(inbound, "decline from a member")
            issue(group, roster.copy(members = roster.members.filter { it.userId != inbound.sender }), sendNow = false)
            return
        }
        if (entry.status == RosterMember.ACTIVE) {
            // A repeat (our roster may not have reached them): send them the current one again.
            sendControl(group, inbound.sender, GroupPacket.KIND_ROSTER, roster = roster, sendNow = false)
            return
        }
        if (blockedUserDao.isBlocked(inbound.sender)) return drop(inbound, "acceptance from someone blocked")
        val name = RosterRules.cleanName(packet.name.orEmpty())
        issue(
            group,
            roster.copy(members = roster.members.map { if (it.userId == inbound.sender) it.copy(status = RosterMember.ACTIVE, name = name) else it }),
            sendNow = false,
        )
    }

    private suspend fun onLeave(packet: GroupPacket, inbound: Inbound) {
        val me = env.me() ?: return
        val group = groupDao.get(packet.groupId) ?: return drop(inbound, "leave for an unknown group")
        val member = groupDao.getMember(group.id, inbound.sender) ?: return drop(inbound, "leave from someone not in it")
        if (member.status == MEMBER_GONE) return
        // Only from the member themselves, with the keys the admin vouched for.
        if (inbound.senderFingerprint != member.fingerprint) return drop(inbound, "leave not signed with the vouched keys")
        // Anyone may take themselves out: we stop sending to them at once, whatever the roster says.
        groupDao.markGone(group.id, inbound.sender)
        if (GroupStatus.fromWire(group.status) == GroupStatus.ACTIVE) {
            addEvent(group.id, GroupEvent(GroupEvent.LEFT, listOf(inbound.sender), listOf(nameOf(group.id, inbound.sender))))
        }
        if (group.adminId == me && !group.frozen && GroupStatus.fromWire(group.status) == GroupStatus.ACTIVE) {
            val roster = parseRoster(group.roster)
            if (roster.member(inbound.sender) != null) {
                issue(groupDao.get(group.id) ?: group, roster.copy(members = roster.members.filter { it.userId != inbound.sender }), sendNow = false)
            }
        }
    }

    /** A message or reaction. [fromHeld]: it waited in `group_held` (it can't be held again). */
    private suspend fun onContent(packet: GroupPacket, inbound: Inbound, fromHeld: Boolean) {
        val me = env.me() ?: return
        val group = groupDao.get(packet.groupId) ?: return drop(inbound, "content for an unknown group")
        when (GroupStatus.fromWire(group.status)) {
            GroupStatus.ACTIVE -> Unit
            // Accepted, and the roster that makes us a member is on its way.
            GroupStatus.JOINING -> return if (fromHeld) drop(inbound, "still joining") else hold(packet, inbound)
            else -> return drop(inbound, "content for a group we're not in")
        }
        val roster = parseRoster(group.roster)
        if (packet.epoch > roster.epoch) {
            // The sender has a newer roster than we do: wait for ours.
            return if (fromHeld) drop(inbound, "epoch still ahead") else hold(packet, inbound)
        }
        if (!roster.isActive(me)) return drop(inbound, "we're not an active member")
        val entry = roster.member(inbound.sender)
        if (entry == null || entry.status != RosterMember.ACTIVE) return drop(inbound, "sender not an active member")
        val member = groupDao.getMember(group.id, inbound.sender)
        if (member == null || member.status == MEMBER_GONE) return drop(inbound, "sender left")
        // The envelope must have been verified with the keys the admin vouched for. After a key
        // change, until the admin's roster vouches for the new keys, they show as not matching, and
        // what they send waits: this phone pinned those keys because the old ones endorsed them.
        if (inbound.senderFingerprint != entry.fingerprint) {
            if (inbound.newSenderKeys == null && member.keyState != GroupKeyState.MISMATCH.wire) {
                groupDao.setKeyState(group.id, inbound.sender, GroupKeyState.MISMATCH.wire)
            }
            if (!fromHeld && inbound.newSenderKeys == null && waitsForVouch(entry, inbound.senderFingerprint)) return hold(packet, inbound)
            return drop(inbound, "sender's keys aren't the vouched ones")
        }
        if (inbound.newSenderKeys != null) {
            memberKeys.adopt(inbound.newSenderKeys, entry.name)
        } else if (memberKeys.pinnedFingerprint(inbound.sender) != entry.fingerprint) {
            // Held from before their keys were pinned: pin the vouched ones now (it may wait for the relay).
            groupDao.setKeyState(group.id, inbound.sender, memberKeys.ensure(inbound.sender, entry.fingerprint, entry.name).wire)
        }
        if (member.keyState != GroupKeyState.OK.wire && memberKeys.pinnedFingerprint(inbound.sender) == entry.fingerprint) {
            groupDao.setKeyState(group.id, inbound.sender, GroupKeyState.OK.wire)
        }
        when (packet.kind) {
            GroupPacket.KIND_MSG -> storeMessage(group, packet, inbound, fromHeld)
            GroupPacket.KIND_REACT -> applyReaction(group, packet, inbound)
            GroupPacket.KIND_UNSEND -> applyUnsend(group, packet)
        }
    }

    private suspend fun storeMessage(group: GroupEntity, packet: GroupPacket, inbound: Inbound, fromHeld: Boolean) {
        val me = env.me() ?: return
        val rowId = GroupIds.rowId(group.id, packet.sender, packet.id)
        // A copy we have (a retry, or the relay delivering twice): once is enough.
        if (messageDao.getById(rowId) != null) return
        val body = packet.body ?: return
        val media = MediaPayload.decode(body)
        val file = if (media == null) FilePayload.decode(body) else null
        val text = when {
            media != null -> media.caption
            file != null -> file.caption
            UnknownPayload.isUnknown(body) -> env.unknownPayloadNote()
            else -> body
        }
        val mediaKey = media?.let { mediaStore.save(rowId, it.bytes) }
        val now = env.now()
        val reply = packet.replyTo
        val entity = MessageEntity(
            id = rowId,
            conversationId = group.id,
            senderId = packet.sender,
            recipientId = me,
            encryptedBody = ByteArray(0),
            nonce = ByteArray(0),
            plaintext = text,
            state = MessageState.DELIVERED.name,
            timestamp = inbound.timestamp,
            expiresAt = group.timerMs.takeIf { it > 0 }?.let { now + it },
            isOutgoing = false,
            replyToId = reply?.let { GroupIds.rowId(group.id, it.sender, it.id) },
            // The quoted message was unsent here already: its words don't come back with the reply.
            replyQuote = reply?.let { r ->
                val quoted = messageDao.getById(GroupIds.rowId(group.id, r.sender, r.id))
                if (quoted != null && MessageState.valueOf(quoted.state).isUnsent) UnsendPayload.UNSENT_QUOTE else packet.replyQuote.orEmpty()
            },
            replyToOwn = reply?.sender == me,
            mediaKind = media?.media?.kind?.wire ?: file?.let { MediaKind.FILE.wire },
            mediaMime = media?.media?.mime ?: file?.mime,
            mediaKey = mediaKey ?: file?.key,
            mediaDurationMs = media?.media?.durationMs ?: file?.durationMs ?: 0,
            mediaWidth = media?.media?.width ?: 0,
            mediaHeight = media?.media?.height ?: 0,
            mediaName = file?.name,
            mediaSize = file?.size ?: media?.hd?.size ?: 0,
            mediaState = if (file != null || media?.hd != null) FileState.REMOTE.wire else null,
            attachmentId = file?.id?.ifEmpty { null } ?: media?.hd?.id,
            hdKey = media?.hd?.key,
            thumbnail = file?.thumbnail,
            albumId = media?.media?.album,
            albumIndex = media?.media?.albumIndex ?: 0,
            groupId = group.id,
            groupMessageId = packet.id,
            relayId = inbound.relayId,
        )
        messageDao.insert(entity)
        val senderName = nameOf(group.id, packet.sender)
        val shown = shownText(entity)
        // Asked and counted in one step against the group being opened ([markRead]).
        val active = openGroupCount.withLock {
            val open = activeGroupId == group.id
            val count = if (open) 0 else 1
            // One that waited may be older than what came meanwhile: that stays the group's line,
            // unless it has disappeared since.
            val overtaken = fromHeld && groupDao.get(group.id)?.let { it.lastMessagePreview != null && (it.lastMessageTimestamp ?: 0) > inbound.timestamp } == true
            if (overtaken) groupDao.countUnread(group.id, count)
            else groupDao.updatePreview(group.id, withSender(shown, senderName), inbound.timestamp, count)
            open
        }
        if (!active) env.notifyMessage(group, packet.sender, senderName, shown, isReaction = false, names = memberNames(group.id))
    }

    private suspend fun applyReaction(group: GroupEntity, packet: GroupPacket, inbound: Inbound) {
        val me = env.me() ?: return
        val target = packet.target ?: return
        val targetRow = messageDao.getById(GroupIds.rowId(group.id, target.sender, target.id)) ?: return
        if (targetRow.groupId != group.id) return
        // A reaction that crossed the unsend on its way: nothing left to react to.
        if (MessageState.valueOf(targetRow.state).isUnsent) return
        val emoji = packet.emoji.orEmpty()
        if (emoji.isEmpty()) {
            groupDao.deleteReaction(targetRow.id, packet.sender)
            return
        }
        groupDao.upsertReaction(GroupReactionEntity(targetRow.id, packet.sender, emoji))
        // A reaction to the user's own message is notified, as in a 1:1 chat.
        if (targetRow.senderId == me && activeGroupId != group.id) {
            val name = nameOf(group.id, packet.sender)
            env.notifyMessage(
                group, packet.sender, name, env.reactionText(emoji, quotedInReaction(targetRow, env::preview)), isReaction = true, names = memberNames(group.id),
                reactionTo = targetRow.id,
            )
        }
    }

    /**
     * A member unsent a message of theirs (ADR-36): it's emptied, its reactions go, and the group's
     * notification no longer lists it. The codec checked that it names the sender's own message.
     */
    private suspend fun applyUnsend(group: GroupEntity, packet: GroupPacket) {
        val target = packet.target ?: return
        if (target.sender != packet.sender) return
        val row = messageDao.getById(GroupIds.rowId(group.id, target.sender, target.id)) ?: return
        if (row.groupId != group.id || row.isOutgoing || row.senderId != packet.sender) return
        if (!receivedUnsendable(row.state)) return
        // Emptied, and one fewer unread if the group counted it.
        wipeReceivedUnsent(messageDao, mediaStore, row)
        groupDao.deleteReactionsFor(row.id)
        // Nor more unread than there are messages for it: a count left too high is put right here.
        if (row.state == MessageState.DELIVERED.name) groupDao.capUnreadToUnseen(group.id)
        row.attachmentId?.let { id -> runCatching { transport.get().deleteAttachment(id) } }
        notePreviewUnsent(group.id, row, nameOf(group.id, row.senderId))
        // Whether it was counted or not: an unsent message's words mustn't stay in the shade.
        if (activeGroupId != group.id) refreshGroupNotification(group)
    }

    /** The group list shows the note when [row] (or for an album's photo, the album) was the group's latest message. */
    private suspend fun notePreviewUnsent(groupId: String, row: MessageEntity, senderName: String) {
        val group = groupDao.get(groupId) ?: return
        // An album's line is that of whichever of its photos came last, whichever was unsent.
        val album = messageDao.albumNow(row)
        val shownAt = group.lastMessageTimestamp ?: return
        if (shownAt !in (album?.timestamps ?: setOf(row.timestamp))) return
        val text = album?.let { env.albumAfterUnsend(it, row.isOutgoing) } ?: env.unsentNote(row.isOutgoing)
        groupDao.updatePreview(groupId, (if (senderName.isEmpty()) text else "$senderName: $text").take(100), shownAt, 0)
    }

    // ── Held packets ──────────────────────────────────────────────────────

    private suspend fun hold(packet: GroupPacket, inbound: Inbound) {
        groupDao.hold(
            GroupHeldEntity(
                relayId = inbound.relayId,
                groupId = packet.groupId,
                senderId = inbound.sender,
                senderFingerprint = inbound.senderFingerprint,
                packet = inbound.plaintext,
                epoch = packet.epoch,
                // The relay's time for it: a message let in later still sorts where it was sent.
                receivedAt = inbound.timestamp,
            ),
        )
        // Tried again in the background too (a roster waiting for keys needs no new roster to go on).
        env.scheduleOutbox()
    }

    /**
     * Whether content signed with [fingerprint]'s keys waits for a roster that lists them: they're
     * the member's pinned ones, and those [entry] still lists endorsed them. Not once they changed
     * keys again: the ones it was signed with may be the reason.
     */
    private suspend fun waitsForVouch(entry: RosterMember, fingerprint: String): Boolean {
        val pin = contactDao.getByUserId(entry.userId) ?: return false
        return fingerprint != entry.fingerprint && pin.keyFingerprint == fingerprint && pin.wasEndorsedBy(entry.fingerprint)
    }

    /**
     * Lets in what waited. Content waits until the user is an active member holding its epoch;
     * a roster is tried again each time (it may only have waited for keys). Anything else that
     * was kept after an error is tried again too. Call with the group's lock held.
     */
    private suspend fun releaseHeld(groupId: String) {
        for (held in groupDao.getHeld(groupId)) {
            val group = groupDao.get(groupId) ?: return
            val decoded = GroupPacketCodec.decode(held.packet, env.now()) as? GroupPacketCodec.Decoded.Ok
            if (decoded == null) {
                groupDao.deleteHeld(held.relayId)
                continue
            }
            val packet = decoded.packet
            val isContent = packet.kind in GroupPacket.CONTENT
            if (isContent && (GroupStatus.fromWire(group.status) != GroupStatus.ACTIVE || held.epoch > group.epoch)) continue
            if (isContent && blockedUserDao.isBlocked(held.senderId)) {
                // Blocked since: as if it came now.
                groupDao.deleteHeld(held.relayId)
                continue
            }
            // Left where it is, not taken out and put back: stopped in between, it would be gone.
            // (A roster that can't be read is onContent's to find, which keeps the packet.)
            val entry = runCatching { parseRoster(group.roster) }.getOrNull()?.member(held.senderId)
            if (isContent && entry != null && entry.fingerprint != held.senderFingerprint &&
                // No keys pinned: removed as a contact since. The list may still come to have these.
                (contactDao.getByUserId(held.senderId) == null || waitsForVouch(entry, held.senderFingerprint))
            ) continue
            // Not cut short: a new run of the outbox replaces this one, and a packet taken out has to get in.
            withContext(NonCancellable) { letIn(held, packet) }
        }
    }

    private suspend fun letIn(held: GroupHeldEntity, packet: GroupPacket) {
        groupDao.deleteHeld(held.relayId)
        val inbound = Inbound(held.relayId, held.senderId, held.packet, held.receivedAt, held.senderFingerprint, null)
        try {
            when (packet.kind) {
                GroupPacket.KIND_MSG, GroupPacket.KIND_REACT, GroupPacket.KIND_UNSEND -> onContent(packet, inbound, fromHeld = true)
                GroupPacket.KIND_ROSTER -> onRoster(packet, inbound)
                GroupPacket.KIND_INVITE -> onInvite(packet, inbound)
                GroupPacket.KIND_ACCEPT, GroupPacket.KIND_REJECT -> onAnswer(packet, inbound)
                GroupPacket.KIND_LEAVE -> onLeave(packet, inbound)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { groupDao.hold(held) }
        }
    }

    /** Tries again what waits in `group_held`, in every group (the outbox worker runs this). */
    suspend fun retryHeld() {
        for (group in groupDao.getAll()) {
            if (groupDao.getHeld(group.id).isEmpty()) continue
            lockFor(group.id).withLock { releaseHeld(group.id) }
        }
    }

    // ── Hooks from the rest of the app ────────────────────────────────────

    /** [userId] deleted their account (a verified account_deleted): they're gone; a group they ran is frozen. */
    suspend fun onAccountDeleted(userId: String) {
        for (membership in groupDao.getMemberships(userId)) {
            lockFor(membership.groupId).withLock {
                groupDao.markGone(membership.groupId, userId)
                val group = groupDao.get(membership.groupId) ?: return@withLock
                if (GroupStatus.fromWire(group.status) != GroupStatus.ACTIVE) return@withLock
                addEvent(group.id, GroupEvent(GroupEvent.LEFT, listOf(userId), listOf(nameOf(group.id, userId))))
                if (group.adminId == userId && !group.frozen) {
                    groupDao.freeze(group.id)
                    addEvent(group.id, GroupEvent(GroupEvent.FROZEN))
                }
                // Ours: they leave the roster.
                if (group.adminId == env.me() && !group.frozen) {
                    val roster = parseRoster(group.roster)
                    if (roster.member(userId) != null) issue(group, roster.copy(members = roster.members.filter { it.userId != userId }), sendNow = false)
                }
            }
        }
    }

    /** For work that must not run under the lock of whoever noticed it (see [keysRotated]). */
    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /**
     * [userId]'s keys changed by an endorsed rotation. Noticed while sealing a copy, which may be
     * under a group's lock, so the re-issue runs afterwards, on its own.
     */
    fun keysRotated(userId: String) {
        background.launch { runCatching { onKeysRotated(userId) } }
    }

    /** Our own keys changed: groups we run list the new ones. Nobody waits for it. */
    fun ownKeysChanged() {
        background.launch { runCatching { updateListedKeys() } }
    }

    /**
     * The keys a group we run lists for member [m], who is [contact] on this phone. Keys pinned
     * here replace the listed ones only if those endorsed them, or if they are a contact's the
     * user checked (a share code, in person, in a call), or an accepted contact's when the listed
     * ones weren't checked either; the relay then has to have the same. Never keys the relay alone answers for in place of checked
     * ones, nor those of a stranger's first message.
     */
    private suspend fun fingerprintToList(m: RosterMember, contact: ContactEntity): String {
        val pinned = contact.keyFingerprint ?: return m.fingerprint
        if (pinned == m.fingerprint || contact.wasEndorsedBy(m.fingerprint)) return pinned
        if (contact.groupOnly) return m.fingerprint
        val accepted = conversationDao.getByContactId(m.userId)?.isApproved == true
        if (trustLetter(contact) == RosterMember.TRUST_NONE && !(accepted && m.trust == RosterMember.TRUST_NONE)) return m.fingerprint
        // Nothing here says which are newer: the listed ones may be, when the admin before us knew
        // of a change this phone doesn't.
        return memberKeys.confirmedFingerprint(m.userId) ?: m.fingerprint
    }

    /** [userId]'s keys changed by an endorsed rotation: groups we run list the new ones. */
    suspend fun onKeysRotated(userId: String) = updateListedKeys { it == userId }

    /**
     * In every group we run, the roster lists the keys that are current ([fingerprintToList]):
     * our own, and the members'. When a change is noticed, and before each run of the outbox: it
     * may have been noticed where no group hears of it (a call), or while someone else was admin,
     * and up to 0.8.1 one told by a session reset never got to the groups.
     *
     * Not cut short: a new roster stored here but not queued for the members would never reach them.
     */
    suspend fun updateListedKeys(of: (String) -> Boolean = { true }) = withContext(NonCancellable) {
        val me = env.me() ?: return@withContext
        for (id in groupDao.getAll().filter { it.adminId == me }.map { it.id }) {
            try {
                lockFor(id).withLock { updateListedKeysIn(id, me, of) }
            } catch (e: Exception) {
                // The other groups, and what waits to be sent, aren't kept back by this one.
                if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.w(TAG, "Listing current keys failed: ${e.message}")
            }
        }
    }

    private suspend fun updateListedKeysIn(groupId: String, me: String, of: (String) -> Boolean) {
        val group = groupDao.get(groupId) ?: return
        if (group.adminId != me || group.frozen || GroupStatus.fromWire(group.status) != GroupStatus.ACTIVE) return
        val roster = parseRoster(group.roster)
        val outdated = roster.members.filter { of(it.userId) }.any { m ->
            val now = if (m.userId == me) env.myFingerprint() ?: m.fingerprint
            else contactDao.getByUserId(m.userId)?.let { fingerprintToList(m, it) } ?: m.fingerprint
            now != m.fingerprint
        }
        // issue() puts the current ones in.
        if (outdated) issue(group, roster, sendNow = false)
    }

    /** The relay says these copies of ours reached [recipientId]'s phone. */
    suspend fun onDelivered(recipientId: String, relayIds: List<String>) = mark(recipientId, relayIds, COPY_DELIVERED)

    /** [recipientId] read these copies of ours (a signed read receipt). */
    suspend fun onRead(recipientId: String, relayIds: List<String>) = mark(recipientId, relayIds, COPY_READ)

    private suspend fun mark(recipientId: String, relayIds: List<String>, state: String) {
        if (relayIds.isEmpty()) return
        val now = env.now()
        val touched = mutableSetOf<String>()
        relayIds.chunked(500).forEach { chunk ->
            for (copy in groupDao.findByRelayIds(recipientId, chunk)) {
                val rank = COPY_RANK[copy.state] ?: 0
                if (rank >= (COPY_RANK[state] ?: 0)) continue
                groupDao.setArrived(copy.id, state, now)
                copy.messageId?.let { touched += it }
            }
        }
        touched.forEach { refreshState(it) }
    }

    /**
     * Unread messages of [groupId] were deleted (their time ran out, or the history limit took
     * them), and its unread count lowered with them, or its count was found too high and lowered
     * ([prune]): its notification no longer lists them, nor gives the old number.
     */
    suspend fun unreadMessagesGone(groupId: String) {
        val group = groupDao.get(groupId) ?: return
        if (activeGroupId != groupId) refreshGroupNotification(group)
    }

    /** [group]'s notification is brought up to date; failing at that changes nothing else. A stopped caller is stopped here. */
    private suspend fun refreshGroupNotification(group: GroupEntity) {
        try {
            env.refreshAfterUnsend(group, memberNames(group.id))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** No group's line in the chat list keeps the words of a message that is gone (deleted by the sweep). */
    suspend fun dropLinesOfGoneMessages() = groupDao.clearPreviewsWithoutMessage()

    /** Drops what belongs to messages that are gone, and held packets nobody came for. */
    suspend fun prune() {
        groupDao.clearPreviewsWithoutMessage()
        // No group counts more unread than there are messages for it, and the notification of one
        // whose count went down no longer gives the old number. Not stopped between the two (the
        // counts are right afterwards, and wouldn't be found again); a failure here doesn't keep
        // the rest of the pruning from being done.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val lowered = try {
                groupDao.lowerCountsLeftTooHigh()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            // One group failing doesn't stop the next (a job's own cancellation can't reach in here).
            lowered.forEach { id ->
                runCatching {
                    val status = GroupStatus.fromWire(groupDao.get(id)?.status ?: return@runCatching)
                    // Not an invitation's: it says who invited the user, which is no stored message,
                    // and rebuilt it would go before they answer.
                    if (status == GroupStatus.INVITED || status == GroupStatus.JOINING) return@runCatching
                    // Only posted again with the right number, never taken down: with nothing unread
                    // left, what shows is no counted message (a reaction), and it stays.
                    if (messageDao.getUnseenGroupTexts(id, 1).isEmpty()) return@runCatching
                    unreadMessagesGone(id)
                }
            }
        }
        groupDao.pruneOrphanCopies()
        groupDao.pruneOrphanReactions()
        groupDao.pruneHeld(env.now() - HELD_KEEP_MS)
    }

    override suspend fun markRead(groupId: String) {
        // Whole, also when the group's screen goes (Back) while the clear waits for its turn. The
        // same dispatcher: it still asks for that turn before it suspends.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            openGroupCount.withLock {
                // Whatever was counted before this asked for its turn is cleared, even when the group
                // was closed again meanwhile. A message counted after that waits for this, and counts
                // if the group is closed by then.
                groupDao.clearUnread(groupId)
            }
            env.cancelNotification(groupId)
        }
        receipts.get().markGroupRead(groupId)
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun parseRoster(text: String): GroupRoster = json.decodeFromString(GroupRoster.serializer(), text)

    private suspend fun previewWithSender(row: MessageEntity, senderName: String): String =
        withSender(shownText(row), senderName)

    private fun withSender(text: String, senderName: String): String =
        (if (senderName.isEmpty()) text else "$senderName: $text").take(100)

    /** The message as the chat list and a notification say it: a photo of an album as the whole album. */
    private suspend fun shownText(row: MessageEntity): String =
        messageDao.albumLine(row)?.let { (count, caption) -> env.albumPreview(count, caption) } ?: env.preview(row)

    private fun MessageEntity.toGroupDomain(): Message = Message(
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
        media = media(),
        album = albumId,
    )

    companion object {
        private const val TAG = "GroupRepo"
        const val ROLE_ADMIN = "admin"
        const val ROLE_MEMBER = "member"
        const val MEMBER_ACTIVE = "active"
        const val MEMBER_INVITED = "invited"
        const val MEMBER_GONE = "gone"
        const val COPY_QUEUED = "queued"
        const val COPY_SEALED = "sealed"

        /**
         * How long a copy sealed for prekeys is sent as it is. A recipient keeps replaced
         * prekeys 40 days: 7 until the sender looks them up again, 30 on the relay, and this from
         * the margin of 3.
         */
        const val SEAL_KEEP_MS = 2L * 24 * 60 * 60 * 1000
        const val COPY_SENT = "sent"
        const val COPY_DELIVERED = "delivered"
        const val COPY_READ = "read"
        const val COPY_FAILED = "failed"
        const val COPY_SKIPPED = "skipped"
        /** A copy that can't go: the member's keys differ from the vouched ones. */
        const val ERROR_KEYS = "keys"
        /** A copy waiting for the member's keys (the relay couldn't be asked). */
        const val ERROR_NO_KEYS = "no_keys"
        /** The member's Sotto is older than 0.9.0. Tried again without counting, as they may update. */
        const val ERROR_OUTDATED = "outdated"
        private val GOT_THROUGH = setOf(COPY_SENT, COPY_DELIVERED, COPY_READ)
        private val COPY_RANK = mapOf(COPY_QUEUED to 0, COPY_SEALED to 1, COPY_FAILED to 1, COPY_SENT to 2, COPY_DELIVERED to 3, COPY_READ to 4, COPY_SKIPPED to 5)
        private const val SEND_PARALLELISM = 4
        private const val OUTBOX_BATCH = 200
        private const val MAX_CONTROL_ATTEMPTS = 12
        private const val OUTDATED_KEEP_MS = 60_000L

        /** How long an unsend waits for a copy of its message that is being posted. */
        private const val IN_FLIGHT_WAIT_MS = 30_000L
        private const val IN_FLIGHT_POLL_MS = 50L
        private const val CONTROL_COPY_KEEP_MS = 14L * 24 * 60 * 60 * 1000
        private const val HELD_KEEP_MS = 7L * 24 * 60 * 60 * 1000

        internal fun trustLetter(contact: ContactEntity): String = when {
            contact.verifiedInPerson -> RosterMember.TRUST_IN_PERSON
            contact.verifiedByCall -> RosterMember.TRUST_BY_PHONE
            contact.verified -> RosterMember.TRUST_SHARE_CODE
            else -> RosterMember.TRUST_NONE
        }

        internal fun vouchOf(letter: String): GroupVouch = when (letter) {
            RosterMember.TRUST_IN_PERSON -> GroupVouch.IN_PERSON
            RosterMember.TRUST_BY_PHONE -> GroupVouch.BY_PHONE
            RosterMember.TRUST_SHARE_CODE -> GroupVouch.SHARE_CODE
            else -> GroupVouch.NONE
        }

        internal fun trustOf(contact: ContactEntity): ContactTrust = when {
            contact.verifiedInPerson -> ContactTrust.IN_PERSON
            contact.verifiedByCall -> ContactTrust.BY_PHONE
            else -> ContactTrust.NONE
        }
    }
}

/** For each member, the latest of [reads] they read; by message id, the members whose latest it is. */
internal fun readUpTo(reads: List<com.sotto.app.data.local.dao.GroupReadRow>): Map<String, List<String>> =
    reads.groupBy { it.userId }
        .mapValues { (_, theirs) -> theirs.maxBy { it.timestamp }.messageId }
        .entries.groupBy({ it.value }, { it.key })
