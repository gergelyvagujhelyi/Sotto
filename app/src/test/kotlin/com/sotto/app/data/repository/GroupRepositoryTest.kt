package com.sotto.app.data.repository

import com.sotto.app.crypto.ContactKeyVerifier
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.data.local.entity.GroupEntity
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.data.media.EncryptedFile
import com.sotto.app.data.media.FileDrop
import com.sotto.app.data.media.MediaStore
import com.sotto.app.domain.model.FilePayload
import com.sotto.app.domain.model.GroupEvent
import com.sotto.app.domain.model.GroupKeyState
import com.sotto.app.domain.model.GroupStatus
import com.sotto.app.domain.model.MessageState
import com.sotto.app.group.GroupIds
import com.sotto.app.group.GroupPacket
import com.sotto.app.group.GroupPacketCodec
import com.sotto.app.group.GroupRoster
import com.sotto.app.group.RosterMember
import com.sotto.app.group.RosterRules
import com.sotto.app.group.TestAccount
import com.sotto.app.worker.FileTransfers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Group chats end to end (ADR-32): several phones, each with its own database and keys, passing
 * real signed rosters and packets through a fake relay. The pairwise encryption under them is
 * the 1:1 channel's ([GroupTransport]); here a copy's "ciphertext" is its packet, so what the
 * relay holds can be checked.
 */
class GroupRepositoryTest {

    private val relay = FakeRelay()
    private val accounts = listOf("astrid", "bjorn", "cecilia", "dagny").associateWith { TestAccount(it) }
    private val phones = LinkedHashMap<String, Phone>()

    inner class Phone(var account: TestAccount) {
        val me = account.userId
        val groupDao = FakeGroupDao()
        val messageDao = FakeMessageDao().also { groupDao.messages = it; it.groups = groupDao }
        val contactDao = FakeContactDao()
        val conversationDao = FakeConversationDao()
        val blocked = FakeBlockedUserDao()
        val notified = mutableListOf<Pair<String, String>>()
        val invitations = mutableListOf<String>()
        var outboxScheduled = 0
        var outdatedScheduled = 0
        /** When each copy the relay took was queued (for Diagnostics' slow sends). */
        val notedSent = mutableListOf<Long>()
        /** How long each post takes on the relay's clock (a slow line). */
        var postTakesMs = 0L
        /** Seals per recipient: a retry must not seal a copy again. */
        val seals = mutableMapOf<String, Int>()
        /** Sessions still unanswered: their copies are sealed for the recipient's prekeys. */
        var unanswered = false
        /** Sealing for these finds an endorsed key change (as MessageRepositoryImpl.recordRemoteRotation reports it). */
        val rotatedOnSeal = mutableSetOf<String>()
        /** Their Sotto is too old for a new session; how often we found out. */
        val outdated = mutableSetOf<String>()
        var outdatedFound = 0
        val uploads = mutableListOf<List<String>>()
        val deletedAttachments = mutableListOf<String>()
        /** Notifications brought up to date after an unsend, by group title. */
        val refreshed = mutableListOf<String>()

        val transport = object : GroupTransport {
            override suspend fun seal(peerId: String, plaintext: String): GroupTransport.Sealed {
                // As the real channel: only to someone whose keys are pinned on this phone.
                contactDao.getByUserId(peerId) ?: throw SecurityException("No keys pinned for $peerId")
                if (peerId in outdated) {
                    outdatedFound++
                    throw com.sotto.app.domain.repository.PrekeysMissingException(peerId)
                }
                seals[peerId] = (seals[peerId] ?: 0) + 1
                if (peerId in rotatedOnSeal) repo.keysRotated(peerId)
                return GroupTransport.Sealed(plaintext.toByteArray(), byteArrayOf(seals[peerId]!!.toByte()), "sig", "pq", usesPrekeys = unanswered)
            }

            override suspend fun post(peerId: String, sealed: GroupTransport.Sealed, clientMessageId: String): com.sotto.app.data.remote.dto.SendMessageResponse {
                // Only the next post to them is held: the one under way.
                if (relay.holdFor.remove(peerId)) relay.gate.await()
                relay.clock += postTakesMs
                return relay.post(me, peerId, clientMessageId, String(sealed.ciphertext))
            }

            override suspend fun deleteAttachment(attachmentId: String) { deletedAttachments += attachmentId }

            override suspend fun upload(entity: MessageEntity, recipients: List<String>): MessageEntity {
                uploads += recipients
                val done = entity.copy(attachmentId = "a".repeat(32), mediaState = "sent")
                messageDao.insert(done)
                return done
            }
        }

        val env = object : GroupEnvironment {
            override fun me() = this@Phone.me
            override fun myFingerprint() = account.fingerprint
            override suspend fun myName() = me.replaceFirstChar { it.uppercase() }
            override fun now() = relay.clock
            override fun preview(entity: MessageEntity) = if (entity.mediaKind != null) "[${entity.mediaKind}] ${entity.plaintext}".trim() else entity.plaintext
            override fun albumPreview(count: Int, caption: String) = "[album $count] $caption".trim()
            override fun reactionText(emoji: String, original: String) = "Reacted $emoji to \"$original\""
            override fun unknownPayloadNote() = "Needs a newer Sotto"
            override suspend fun notifyMessage(group: GroupEntity, senderId: String, senderName: String, text: String, isReaction: Boolean, names: Map<String, String>, reactionTo: String?) {
                notified += group.title to "$senderName: $text"
            }
            override suspend fun notifyInvitation(group: GroupEntity, inviterName: String) { invitations += group.title }
            override fun cancelNotification(groupId: String) = Unit
            override suspend fun refreshAfterUnsend(group: GroupEntity, names: Map<String, String>) { refreshed += group.title }
            override fun unsentNote(ours: Boolean) = if (ours) "You unsent a message" else "Unsent a message"
            override fun albumAfterUnsend(album: AlbumNow, ours: Boolean) = when {
                album.shown.size > 1 -> albumPreview(album.shown.size, album.caption)
                album.shown.size == 1 -> preview(album.shown.single())
                else -> if (ours) "You unsent ${album.unsent} photos" else "Unsent ${album.unsent} photos"
            }
            override fun scheduleOutbox() { outboxScheduled++ }
            override fun scheduleOutdated() { outdatedScheduled++ }
            override fun noteSent(createdAt: Long) { notedSent += createdAt }
        }

        /** What the relay can say about deliveries; null: it can't be asked. */
        var delivered: List<Pair<String, String>>? = emptyList()
        val receiptManager = mockk<ReceiptManager>(relaxed = true) {
            io.mockk.coEvery { fetchDeliveries() } coAnswers {
                delivered?.forEach { (who, relayId) -> repo.onDelivered(who, listOf(relayId)) }
                delivered != null
            }
        }
        val fileDrop = mockk<FileDrop>(relaxed = true)
        val transfers = mockk<FileTransfers>(relaxed = true)

        /** The relay's keys against this phone's pins; an endorsed change is [newKeys]' to pin. */
        val keyVerifier = mockk<ContactKeyVerifier>(relaxed = true) {
            io.mockk.coEvery { check(any()) } coAnswers {
                val now = relay.directory.getValue(firstArg())
                val pin = contactDao.getByUserId(firstArg())
                when {
                    now.userId in relay.failBundles -> com.sotto.app.crypto.KeyCheck.Unavailable
                    pin?.keyFingerprint == now.fingerprint -> com.sotto.app.crypto.KeyCheck.Known(mockk(relaxed = true), pin, rotated = false)
                    else -> com.sotto.app.crypto.KeyCheck.Mismatch("other keys")
                }
            }
        }

        val repo: GroupRepositoryImpl = GroupRepositoryImpl(
            groupDao = groupDao,
            messageDao = messageDao,
            contactDao = contactDao,
            conversationDao = conversationDao,
            blockedUserDao = blocked,
            transport = { transport },
            memberKeys = GroupKeys(contactDao, relay.api(), keyVerifier, relaxedCrypto()),
            // Asked each time: the account may have got new keys (see newKeys).
            signatures = object : com.sotto.app.group.GroupSignatures {
                override fun sign(data: ByteArray) = account.signatures.sign(data)
                override fun verify(data: ByteArray, signature: String, pqcSignature: String, keys: com.sotto.app.group.SigningKeys) =
                    account.signatures.verify(data, signature, pqcSignature, keys)
            },
            env = env,
            mediaStore = mockk<MediaStore>(relaxed = true) {
                io.mockk.coEvery { save(any(), any()) } returns ByteArray(32)
                io.mockk.coEvery { load(any(), any()) } returns ByteArray(2_000) { 1 }
            },
            fileDrop = fileDrop,
            transfers = transfers,
            receipts = { receiptManager },
        ).apply { sendContext = kotlin.coroutines.EmptyCoroutineContext }

        /** Makes [other] a contact of this phone (added and accepted). */
        fun knows(other: String, inPerson: Boolean = true) {
            contactDao.rows[other] = contactOf(accounts.getValue(other), inPerson)
            conversationDao.rows[other] = ConversationEntity("c-$other", other, other, null, null, 0, true, isApproved = true)
        }

        /** Takes everything the relay holds for this phone, as the fetch would. */
        suspend fun fetch(): Int {
            val queue = relay.queues.remove(me).orEmpty()
            for (e in queue) receive(e)
            return queue.size
        }

        suspend fun receive(e: FakeRelay.Envelope) {
            val sender = accounts.getValue(e.sender)
            val pinned = contactDao.getByUserId(e.sender)
            // As MessageRepositoryImpl: the envelope was verified with the pinned keys, or (for
            // someone not pinned) with the relay's, which are then handed along.
            val relayKeys = relay.directory[e.sender] ?: sender
            val newKeys = if (pinned == null) {
                VerifiedKeys(e.sender, relayKeys.identityKey, relayKeys.edPublic, relayKeys.kemKey, relayKeys.mlDsaPublic)
            } else {
                null
            }
            repo.receive(
                GroupRepositoryImpl.Inbound(e.relayId, e.sender, e.plaintext, e.timestamp, pinned?.keyFingerprint ?: newKeys!!.fingerprintHex, newKeys),
            )
        }

        suspend fun group(id: String) = groupDao.get(id)
        suspend fun status(id: String) = groupDao.get(id)?.let { GroupStatus.fromWire(it.status) }
        fun texts(groupId: String) = messageDao.messagesIn(groupId).map { it.senderId to it.plaintext }
        fun events(groupId: String) = messageDao.inGroup(groupId).filter { it.state == "GROUP_EVENT" }.map { GroupEvent.decode(it.plaintext)!!.type }
    }

    private fun phone(name: String) = phones.getOrPut(name) { Phone(accounts.getValue(name)) }
    private val astrid get() = phone("astrid")
    private val bjorn get() = phone("bjorn")
    private val cecilia get() = phone("cecilia")
    private val dagny get() = phone("dagny")

    /**
     * [name] gets new keys, endorsed by the old ones: the relay has them, and so does each phone in
     * [noticedBy] (as ContactKeyVerifier pins them when it meets an envelope signed with them).
     */
    private fun newKeys(name: String, noticedBy: List<String>) {
        val new = TestAccount(name)
        relay.directory[name] = new
        phone(name).account = new
        for (other in noticedBy) {
            val pin = phone(other).contactDao.rows.getValue(name)
            phone(other).contactDao.rows[name] = contactOf(new, pin.verifiedInPerson, pin.groupOnly)
                .copy(endorsedBy = "${pin.endorsedBy} ${pin.keyFingerprint}".trim())
        }
    }

    private suspend fun fetchAll() {
        repeat(6) { if (phones.values.sumOf { it.fetch() } == 0) return }
    }

    @Before
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any(), any<String>()) } returns 0
        every { android.util.Log.i(any(), any()) } returns 0
        accounts.values.forEach { relay.directory[it.userId] = it }
        // Astrid knows everyone; Bjorn and Cecilia know Astrid only (not each other).
        listOf("bjorn", "cecilia", "dagny").forEach { astrid.knows(it); phone(it).knows("astrid") }
    }

    @After
    fun tearDown() = unmockkAll()

    /** Astrid's group with Bjorn and Cecilia, both joined. */
    private suspend fun fika(): String {
        val id = astrid.repo.createGroup("Fika", listOf("bjorn", "cecilia"))
        fetchAll()
        bjorn.repo.acceptInvitation(id)
        cecilia.repo.acceptInvitation(id)
        fetchAll()
        astrid.repo.flushOutbox() // the rosters the acceptances led to go in the background
        fetchAll()
        return id
    }

    // ── Invitations ───────────────────────────────────────────────────────

    @Test
    fun `an invitation shows as pending until accepted, and only then does content arrive`() = runTest {
        val id = astrid.repo.createGroup("Fika", listOf("bjorn", "cecilia"))
        assertEquals(GroupStatus.ACTIVE, astrid.status(id))
        fetchAll()
        assertEquals(GroupStatus.INVITED, bjorn.status(id))
        assertEquals(listOf("Fika"), bjorn.invitations)
        // Nothing goes to an invitee: Astrid's message has no copy for them.
        astrid.repo.sendText(id, "Kaffe kl 15?")
        fetchAll()
        assertTrue(bjorn.texts(id).isEmpty())
        // No 1:1 chat was opened by any of it.
        assertNull(bjorn.conversationDao.getByContactId("cecilia"))

        bjorn.repo.acceptInvitation(id)
        assertEquals(GroupStatus.JOINING, bjorn.status(id))
        fetchAll()
        astrid.repo.flushOutbox()
        fetchAll()
        assertEquals(GroupStatus.ACTIVE, bjorn.status(id))
        // On a quick line Diagnostics notes nothing; on a slow one, the user's text, timed from
        // its own post, and not the invitations or rosters that went before.
        astrid.repo.sendText(id, "Hej")
        assertTrue(astrid.notedSent.isEmpty())
        astrid.postTakesMs = 15_000
        val postedAt = relay.clock
        astrid.repo.sendText(id, "Välkommen!")
        assertEquals(listOf(postedAt), astrid.notedSent)
        // A voice message goes up inside each copy: its slow post is its size, not the line.
        astrid.repo.sendMedia(id, com.sotto.app.domain.model.MessageMedia(com.sotto.app.domain.model.MediaKind.VOICE, "audio/ogg", durationMs = 3_000), ByteArray(2_000) { 1 }, "", null, null)
        assertEquals(listOf(postedAt), astrid.notedSent)
        astrid.postTakesMs = 0
        fetchAll()
        assertEquals(listOf("astrid" to "Hej", "astrid" to "Välkommen!"), bjorn.texts(id).take(2))
    }

    @Test
    fun `declining takes the invitee out of the roster, and nothing more reaches them`() = runTest {
        val id = astrid.repo.createGroup("Fika", listOf("bjorn", "cecilia"))
        fetchAll()
        cecilia.repo.rejectInvitation(id)
        fetchAll()
        astrid.repo.flushOutbox()
        fetchAll()
        assertEquals(GroupStatus.REJECTED, cecilia.status(id))
        assertNull(astrid.groupDao.getMember(id, "cecilia"))
        assertTrue(GroupEvent.DECLINED in astrid.events(id))
        assertEquals(0, relay.queues["cecilia"].orEmpty().size)
    }

    @Test
    fun `an invitation from someone who isn't an accepted contact is dropped`() = runTest {
        // Dagny doesn't know Bjorn; she invites him anyway.
        dagny.knows("bjorn")
        val id = dagny.repo.createGroup("Spam", listOf("bjorn"))
        bjorn.fetch()
        assertNull(bjorn.group(id))
        assertTrue(bjorn.invitations.isEmpty())
        // Nor from a contact Bjorn has blocked.
        bjorn.knows("dagny")
        bjorn.blocked.blocked += "dagny"
        val again = dagny.repo.createGroup("Spam 2", listOf("bjorn"))
        bjorn.fetch()
        assertNull(bjorn.group(again))
    }

    @Test
    fun `only contacts can be invited, and a blocked one can't`() = runTest {
        astrid.blocked.blocked += "dagny"
        assertThrows { astrid.repo.createGroup("Fika", listOf("dagny")) }
        assertThrows { astrid.repo.createGroup("Fika", listOf("eskil")) }
        assertThrows { astrid.repo.createGroup(" ", listOf("bjorn")) }
    }

    // ── Vouched members ───────────────────────────────────────────────────

    @Test
    fun `members who aren't contacts get the keys the admin vouched for, never a contact or chat`() = runTest {
        val id = fika()
        val pin = bjorn.contactDao.getByUserId("cecilia")
        assertNotNull(pin)
        assertTrue(pin!!.groupOnly)
        assertEquals(accounts.getValue("cecilia").fingerprint, pin.keyFingerprint)
        assertEquals(GroupKeyState.OK.wire, bjorn.groupDao.getMember(id, "cecilia")!!.keyState)
        assertNull(bjorn.conversationDao.getByContactId("cecilia"))

        cecilia.repo.sendText(id, "Hej Björn")
        fetchAll()
        assertEquals(listOf("cecilia" to "Hej Björn"), bjorn.texts(id))
        // How the admin verified her is on the roster.
        assertEquals(RosterMember.TRUST_IN_PERSON, bjorn.groupDao.getMember(id, "cecilia")!!.vouchedTrust)
    }

    @Test
    fun `photos sent together reach every member as one album`() = runTest {
        val id = fika()
        val album = com.sotto.app.domain.model.MediaPayload.newAlbumId()
        val photo = com.sotto.app.domain.model.MessageMedia(com.sotto.app.domain.model.MediaKind.PHOTO, "image/jpeg", width = 4, height = 3, album = album)
        astrid.repo.sendMedia(id, photo, ByteArray(2_000) { 1 }, "Midsommar", null, null)
        astrid.repo.sendMedia(id, photo.copy(albumIndex = 1), ByteArray(2_000) { 1 }, "", null, null)
        // A photo on its own is in no album.
        astrid.repo.sendMedia(id, photo.copy(album = null), ByteArray(2_000) { 1 }, "", null, null)
        fetchAll()
        assertEquals(listOf(album, album, null), astrid.messageDao.messagesIn(id).map { it.albumId })
        val got = bjorn.messageDao.messagesIn(id)
        assertEquals(listOf("photo", "photo", "photo"), got.map { it.mediaKind })
        assertEquals(listOf(album, album, null), got.map { it.albumId })
        assertEquals(listOf("Midsommar", "", ""), got.map { it.plaintext })
        assertEquals(listOf(0, 1, 0), got.map { it.albumIndex })
    }

    @Test
    fun `an album is one line in the chat list, with its caption, for the sender and the members`() = runTest {
        val id = fika()
        val album = com.sotto.app.domain.model.MediaPayload.newAlbumId()
        val photo = com.sotto.app.domain.model.MessageMedia(com.sotto.app.domain.model.MediaKind.PHOTO, "image/jpeg", width = 4, height = 3, album = album)
        astrid.repo.sendMedia(id, photo, ByteArray(2_000) { 1 }, "Midsommar", null, null)
        astrid.repo.sendMedia(id, photo.copy(albumIndex = 1), ByteArray(2_000) { 1 }, "", null, null)
        astrid.repo.sendMedia(id, photo.copy(albumIndex = 2), ByteArray(2_000) { 1 }, "", null, null)
        fetchAll()
        assertEquals("[album 3] Midsommar", astrid.group(id)!!.lastMessagePreview)
        assertTrue(bjorn.group(id)!!.lastMessagePreview!!.endsWith(": [album 3] Midsommar"))

        // A photo unsent leaves the rest as the album: the line counts them, whichever photo it was.
        val photos = astrid.messageDao.messagesIn(id)
        astrid.repo.unsend(photos[1].id)
        fetchAll()
        assertEquals("[album 2] Midsommar", astrid.group(id)!!.lastMessagePreview)
        assertTrue(bjorn.group(id)!!.lastMessagePreview!!.endsWith(": [album 2] Midsommar"))
        // Unsent, it's one line too: as the chat shows it.
        for (row in photos) if (row.id != photos[1].id) astrid.repo.unsend(row.id)
        fetchAll()
        assertTrue(astrid.group(id)!!.lastMessagePreview!!.endsWith("You unsent 3 photos"))
        assertTrue(bjorn.group(id)!!.lastMessagePreview!!.endsWith(": Unsent 3 photos"))
    }

    @Test
    fun `an unsent album's line is replaced whichever of its photos wrote it last`() = runTest {
        val id = fika()
        val album = com.sotto.app.domain.model.MediaPayload.newAlbumId()
        val photo = com.sotto.app.domain.model.MessageMedia(com.sotto.app.domain.model.MediaKind.PHOTO, "image/jpeg", width = 4, height = 3, album = album)
        astrid.repo.sendMedia(id, photo, ByteArray(2_000) { 1 }, "Midsommar", null, null)
        astrid.repo.sendMedia(id, photo.copy(albumIndex = 1), ByteArray(2_000) { 1 }, "", null, null)
        val photos = astrid.messageDao.messagesIn(id)
        // The line came from the first photo (the second kept a later time: its clock, say).
        astrid.groupDao.updatePreview(id, "[album 2] Midsommar", photos[0].timestamp, 0)
        for (row in photos) astrid.repo.unsend(row.id)
        assertEquals("You unsent 2 photos", astrid.group(id)!!.lastMessagePreview)
    }

    @Test
    fun `keys from the relay that aren't the vouched ones are refused both ways`() = runTest {
        // The relay hands out other keys for Cecilia, to anyone who asks.
        relay.directory["cecilia"] = TestAccount("cecilia")
        val id = fika()
        assertEquals(GroupKeyState.MISMATCH.wire, bjorn.groupDao.getMember(id, "cecilia")!!.keyState)
        assertNull(bjorn.contactDao.getByUserId("cecilia"))
        assertTrue(GroupEvent.KEYS_MISMATCH in bjorn.events(id))
        // Bjorn's message: Astrid gets it, Cecilia's copy fails ("keys"), shown as partial.
        bjorn.repo.sendText(id, "Hej")
        val row = bjorn.messageDao.messagesIn(id).single()
        assertEquals(MessageState.FAILED.name, row.state)
        val copies = bjorn.groupDao.getCopiesForMessage(row.id).associateBy { it.recipientId }
        assertEquals("sent", copies["astrid"]!!.state)
        assertEquals(GroupRepositoryImpl.ERROR_KEYS, copies["cecilia"]!!.lastError)
    }

    @Test
    fun `an envelope from a member must have been signed with the vouched keys`() = runTest {
        val id = fika()
        // Someone with other keys under Cecilia's id (a relay lying to a phone that had none).
        val forger = TestAccount("cecilia")
        val packet = GroupPacket(
            kind = GroupPacket.KIND_MSG, groupId = id, id = GroupIds.newId(), sender = "cecilia", to = "dagny",
            epoch = astrid.group(id)!!.epoch, timestamp = relay.clock, body = "fake",
        )
        // Dagny isn't a member; try on Bjorn with a pin removed.
        bjorn.contactDao.delete("cecilia")
        bjorn.repo.receive(
            GroupRepositoryImpl.Inbound(
                "r1", "cecilia", GroupPacketCodec.encode(packet.copy(to = "bjorn")), relay.clock, forger.fingerprint,
                VerifiedKeys("cecilia", forger.identityKey, forger.edPublic, forger.kemKey, forger.mlDsaPublic),
            ),
        )
        assertTrue(bjorn.texts(id).isEmpty())
        assertNull(bjorn.contactDao.getByUserId("cecilia"))
    }

    // ── Sending, partial failure, retry ───────────────────────────────────

    @Test
    fun `each member's copy has its own client id, and the relay sees no group data`() = runTest {
        val id = fika()
        relay.posted.clear()
        astrid.repo.sendText(id, "Fika?")
        val copies = relay.posted.filter { it.sender == "astrid" }
        assertEquals(setOf("bjorn", "cecilia"), copies.map { it.to }.toSet())
        assertEquals(2, copies.map { it.relayId }.toSet().size)
        // What travels is an ordinary envelope per recipient; inside it, the packet names them.
        for (c in copies) {
            val p = (GroupPacketCodec.decode(c.plaintext, relay.clock) as GroupPacketCodec.Decoded.Ok).packet
            assertEquals(c.to, p.to)
            assertEquals("Fika?", p.body)
        }
        // Both copies carry the same message id: one message on every phone.
        val ids = copies.map { (GroupPacketCodec.decode(it.plaintext, relay.clock) as GroupPacketCodec.Decoded.Ok).packet.id }.toSet()
        assertEquals(1, ids.size)
        fetchAll()
        val row = GroupIds.rowId(id, "astrid", ids.single())
        assertNotNull(bjorn.messageDao.getById(row))
        assertNotNull(cecilia.messageDao.getById(row))
        assertNotNull(astrid.messageDao.getById(row))
    }

    @Test
    fun `a partial send says who didn't get it, and a retry sends only theirs, sealed once`() = runTest {
        val id = fika()
        relay.failFor += "cecilia"
        astrid.repo.sendText(id, "Fika?")
        val row = astrid.messageDao.messagesIn(id).single()
        assertEquals(MessageState.FAILED.name, row.state)
        val copies = astrid.groupDao.getCopiesForMessage(row.id).associateBy { it.recipientId }
        assertEquals("sent", copies["bjorn"]!!.state)
        assertEquals("failed", copies["cecilia"]!!.state)
        val copyStates = astrid.repo.observeCopies(row.id).first().associate { it.recipientId to it.state.name }
        assertEquals(mapOf("bjorn" to "SENT", "cecilia" to "FAILED"), copyStates)
        // Sealed before it failed: those bytes are kept for the retry.
        val sealedBefore = copies["cecilia"]!!.ciphertext!!.copyOf()

        relay.failFor.clear()
        val sealsBefore = astrid.seals.toMap()
        relay.posted.clear()
        astrid.repo.retry(row.id)
        assertEquals(MessageState.SENT.name, astrid.messageDao.getById(row.id)!!.state)
        assertEquals(listOf("cecilia"), relay.posted.map { it.to })
        assertEquals(String(sealedBefore), relay.posted.single().plaintext)
        assertEquals(sealsBefore, astrid.seals.toMap()) // nothing sealed again
        fetchAll()
        // Once for each, however often it was tried.
        assertEquals(1, bjorn.texts(id).size)
        assertEquals(1, cecilia.texts(id).size)
    }

    @Test
    fun `a copy sealed for prekeys is sealed again once it has waited for days, and only such a copy`() = runTest {
        val id = fika()
        for (unanswered in listOf(true, false)) {
            astrid.unanswered = unanswered
            relay.failFor += "cecilia"
            astrid.repo.sendText(id, "Fika?")
            val row = astrid.messageDao.messagesIn(id).last { it.state == MessageState.FAILED.name }
            val seals = astrid.seals.getValue("cecilia")

            relay.clock += 24L * 60 * 60 * 1000
            astrid.repo.retry(row.id)
            assertEquals("a day is fine", seals, astrid.seals["cecilia"])

            relay.clock += 49L * 24 * 60 * 60 * 1000
            relay.failFor.clear()
            relay.posted.clear()
            astrid.repo.retry(row.id)
            assertEquals(if (unanswered) seals + 1 else seals, astrid.seals["cecilia"])
            assertEquals(listOf("cecilia"), relay.posted.map { it.to })
            assertEquals(MessageState.SENT.name, astrid.messageDao.getById(row.id)!!.state)
            val copy = astrid.groupDao.getCopiesForMessage(row.id).single { it.recipientId == "cecilia" }
            assertEquals("nothing of it stays once it's sent", listOf(null, null), listOf(copy.packet, copy.ciphertext))
        }
    }

    @Test
    fun `a copy that did arrive isn't sealed and sent again, nor one the relay can't be asked about`() = runTest {
        val id = fika()
        astrid.unanswered = true
        relay.failFor += "cecilia"
        astrid.repo.sendText(id, "Fika?")
        val row = astrid.messageDao.messagesIn(id).single()
        suspend fun copy() = astrid.groupDao.getCopiesForMessage(row.id).single { it.recipientId == "cecilia" }
        val seals = astrid.seals.getValue("cecilia")
        relay.failFor.clear()
        relay.posted.clear()
        relay.clock -= 365L * 24 * 60 * 60 * 1000 // the date was wrong when it was sealed

        astrid.delivered = null
        astrid.repo.retry(row.id)
        assertEquals("failed", copy().state)

        astrid.delivered = listOf("cecilia" to copy().relayId)
        astrid.repo.retry(row.id)
        assertEquals("delivered", copy().state)
        assertEquals("nothing of it stays", listOf(null, null), listOf(copy().packet, copy().ciphertext))
        assertEquals(seals, astrid.seals["cecilia"])
        assertTrue(relay.posted.isEmpty())
    }

    @Test
    fun `a receipt that overtakes the relay's answer isn't undone when the answer never comes`() = runTest {
        val id = fika()
        relay.failFor += "cecilia"
        astrid.repo.sendText(id, "Fika?")
        val row = astrid.messageDao.messagesIn(id).single()
        val copy = astrid.groupDao.getCopiesForMessage(row.id).single { it.recipientId == "cecilia" }
        relay.holdFor += "cecilia"
        val retry = launch { astrid.repo.retry(row.id) }
        testScheduler.runCurrent()
        astrid.repo.onDelivered("cecilia", listOf(copy.relayId))
        relay.gate.complete(Unit) // the post fails now
        retry.join()
        assertEquals("delivered", astrid.groupDao.getCopy(copy.id)!!.state)
        assertTrue(astrid.messageDao.getById(row.id)!!.state != MessageState.FAILED.name)
    }

    @Test
    fun `a failed copy goes again by itself once the relay takes it, the same bytes, once`() = runTest {
        val id = fika()
        relay.failFor += "cecilia"
        val scheduledBefore = astrid.outboxScheduled
        astrid.repo.sendText(id, "Fika?")
        val row = astrid.messageDao.messagesIn(id).single()
        assertEquals(MessageState.FAILED.name, row.state)
        // The outbox is asked to try again, without a tap.
        assertTrue(astrid.outboxScheduled > scheduledBefore)
        val sealedBefore = astrid.groupDao.getCopiesForMessage(row.id).single { it.recipientId == "cecilia" }.ciphertext!!.copyOf()

        // Still down: it stays failed, and the outbox keeps waiting.
        assertTrue(astrid.repo.flushOutbox())
        assertEquals(MessageState.FAILED.name, astrid.messageDao.getById(row.id)!!.state)

        relay.failFor.clear()
        relay.posted.clear()
        assertFalse(astrid.repo.flushOutbox())
        assertEquals(MessageState.SENT.name, astrid.messageDao.getById(row.id)!!.state)
        assertEquals(listOf("cecilia"), relay.posted.map { it.to })
        assertEquals(String(sealedBefore), relay.posted.single().plaintext)
        fetchAll()
        assertEquals(1, cecilia.texts(id).size)
    }

    @Test
    fun `a member with an old Sotto gets what waits for them however often it was tried, once they update`() = runTest {
        val id = fika()
        astrid.outdated += "cecilia"
        repeat(3) { astrid.repo.sendText(id, "Fika $it?") }
        assertEquals("asked once, not with each message", 1, astrid.outdatedFound)
        val copy = astrid.groupDao.getCopiesForMessage(astrid.messageDao.messagesIn(id).first().id).single { it.recipientId == "cecilia" }
        assertEquals(GroupRepositoryImpl.ERROR_OUTDATED, copy.lastError)
        repeat(20) {
            relay.clock += 61_000
            assertTrue(astrid.repo.flushOutdated())
        }
        assertEquals("a new job for each new copy, none from the job itself", 3, astrid.outdatedScheduled)
        assertEquals("once a run", 21, astrid.outdatedFound)
        astrid.outdated.clear()
        relay.clock += 61_000
        assertFalse(astrid.repo.flushOutdated())
        fetchAll()
        assertEquals(3, cecilia.texts(id).size)
    }

    @Test
    fun `copies that never retry can't crowd out a fresh one`() = runTest {
        val id = fika()
        // 250 old copies whose member's keys don't match: failed for good, oldest in the outbox.
        repeat(250) { i ->
            astrid.groupDao.outbox["stuck$i"] = com.sotto.app.data.local.entity.GroupOutboxEntity(
                id = "stuck$i", groupId = id, messageId = "old$i", recipientId = "cecilia", kind = "msg", packet = null,
                relayId = "r-stuck$i", state = "failed", attempts = 1, lastError = GroupRepositoryImpl.ERROR_KEYS,
                createdAt = relay.clock - 1_000, updatedAt = relay.clock - 1_000,
            )
        }
        relay.failFor += "cecilia"
        astrid.repo.sendText(id, "Fika?")
        val row = astrid.messageDao.messagesIn(id).single()
        relay.failFor.clear()
        relay.posted.clear()
        assertFalse(astrid.repo.flushOutbox())
        assertEquals(MessageState.SENT.name, astrid.messageDao.getById(row.id)!!.state)
        assertEquals(listOf("cecilia"), relay.posted.map { it.to })
    }

    @Test
    fun `what waits for a member with an old Sotto can't crowd out a copy for another`() = runTest {
        val id = fika()
        repeat(250) { i ->
            astrid.groupDao.outbox["waits$i"] = com.sotto.app.data.local.entity.GroupOutboxEntity(
                id = "waits$i", groupId = id, messageId = null, recipientId = "cecilia", kind = "react", packet = "{}",
                relayId = "r-waits$i", state = "failed", attempts = 0, lastError = GroupRepositoryImpl.ERROR_OUTDATED,
                createdAt = relay.clock - 1_000, updatedAt = relay.clock - 1_000,
            )
        }
        astrid.outdated += "cecilia"
        relay.failFor += "bjorn"
        astrid.repo.sendText(id, "Fika?")
        relay.failFor.clear()
        relay.posted.clear()
        assertFalse("nor does it keep the outbox waiting", astrid.repo.flushOutbox())
        assertEquals(listOf("bjorn"), relay.posted.map { it.to })
        assertTrue("some still wait", astrid.repo.flushOutdated())
    }

    @Test
    fun `one failure doesn't send all that waits for a member's update`() = runTest {
        val id = fika()
        astrid.outdated += "cecilia"
        repeat(5) { astrid.repo.sendText(id, "Fika $it?") }
        astrid.outdated.clear()
        relay.clock += 61_000
        relay.failFor += "cecilia"
        val before = astrid.seals["cecilia"] ?: 0
        assertTrue("the rest still wait", astrid.repo.flushOutdated())
        assertEquals(before + 1, astrid.seals["cecilia"])
        val scheduled = astrid.outdatedScheduled
        astrid.repo.flushOutbox()
        assertEquals("not while it fails", scheduled, astrid.outdatedScheduled)
        relay.failFor.clear()
        assertFalse(astrid.repo.flushOutbox())
        assertEquals("one got through: the rest go now", scheduled + 1, astrid.outdatedScheduled)
        assertFalse(astrid.repo.flushOutdated())
        fetchAll()
        assertEquals(5, cecilia.texts(id).size)
    }

    @Test
    fun `a group that lists other keys for a member doesn't hold up what waits for them in another`() = runTest {
        val first = fika()
        val second = fika()
        astrid.outdated += "cecilia"
        repeat(3) { astrid.repo.sendText(first, "Fika $it?") }
        astrid.repo.sendText(second, "Lunch?")
        astrid.outdated.clear()
        relay.clock += 61_000
        val member = astrid.groupDao.getMember(first, "cecilia")!!
        astrid.groupDao.upsertMembers(listOf(member.copy(fingerprint = "0".repeat(64), keyState = GroupKeyState.MISMATCH.wire)))
        astrid.repo.flushOutdated()
        val errors = astrid.groupDao.outbox.values.filter { it.groupId == first && it.recipientId == "cecilia" && it.state == "failed" }.map { it.lastError }
        assertEquals("tried once there", 1, errors.count { it == GroupRepositoryImpl.ERROR_KEYS })
        fetchAll()
        assertEquals(1, cecilia.texts(second).size)
    }

    @Test
    fun `what another run sent meanwhile isn't sent again`() = runTest {
        val id = fika()
        astrid.outdated += "cecilia"
        repeat(3) { astrid.repo.sendText(id, "Fika $it?") }
        astrid.outdated.clear()
        relay.clock += 61_000
        val before = astrid.seals["cecilia"] ?: 0
        relay.holdFor += "cecilia"
        val slow = launch { astrid.repo.flushOutdated() }
        testScheduler.runCurrent()
        astrid.repo.flushOutdated() // the other two, while the slow run still has the first
        relay.gate.complete(Unit)
        slow.join()
        assertEquals("each sealed once", before + 3, astrid.seals["cecilia"])
        val copies = astrid.groupDao.outbox.values.filter { it.recipientId == "cecilia" && it.messageId != null }
        assertEquals(listOf("sent", "sent", "sent"), copies.map { it.state })
        fetchAll()
        assertEquals(3, cecilia.texts(id).size)
    }

    @Test
    fun `what waited for a member's update goes to the outbox if it then fails for another reason`() = runTest {
        val id = fika()
        astrid.outdated += "cecilia"
        astrid.repo.sendText(id, "Fika?")
        astrid.outdated.clear()
        relay.clock += 61_000
        relay.failFor += "cecilia"
        val before = astrid.outboxScheduled
        assertFalse(astrid.repo.flushOutdated())
        assertEquals(before + 1, astrid.outboxScheduled)
        relay.failFor.clear()
        assertFalse(astrid.repo.flushOutbox())
        fetchAll()
        assertEquals(1, cecilia.texts(id).size)
    }

    @Test
    fun `a failed copy older than a day waits for a tap`() = runTest {
        val id = fika()
        relay.failFor += "cecilia"
        astrid.repo.sendText(id, "Fika?")
        val row = astrid.messageDao.messagesIn(id).single()
        relay.failFor.clear()
        relay.clock += AutoResend.WINDOW_MS + 60_000

        relay.posted.clear()
        assertFalse(astrid.repo.flushOutbox())
        assertEquals(MessageState.FAILED.name, astrid.messageDao.getById(row.id)!!.state)
        assertTrue(relay.posted.isEmpty())

        astrid.repo.retry(row.id)
        assertEquals(MessageState.SENT.name, astrid.messageDao.getById(row.id)!!.state)
    }

    @Test
    fun `a member known to have updated gets what waited at once`() = runTest {
        val id = fika()
        astrid.outdated += "cecilia"
        astrid.repo.sendText(id, "Fika?")
        astrid.outdated.clear()
        assertTrue("found too old a moment ago", astrid.repo.flushOutdated())
        astrid.repo.forgetOutdated("cecilia")
        assertFalse(astrid.repo.flushOutdated())
        fetchAll()
        assertEquals(1, cecilia.texts(id).size)
    }

    @Test
    fun `a group message says it waits for an update only if that's all it waits for`() = runTest {
        val id = fika()
        astrid.outdated += "cecilia"
        relay.failFor += "bjorn"
        astrid.repo.sendText(id, "Fika?")
        val row = astrid.messageDao.messagesIn(id).single()
        suspend fun progress() = astrid.repo.observeProgress(id).first()[row.id]!!
        assertEquals(com.sotto.app.domain.model.GroupProgress(total = 2, delivered = 0, seen = 0, sent = 0, retrying = 2, outdated = 1), progress())
        assertFalse("one waits for a connection", progress().waitsForUpdate)
        relay.failFor.clear()
        astrid.repo.flushOutbox()
        assertTrue(progress().waitsForUpdate)
        astrid.outdated.clear()
        relay.clock += 61_000
        astrid.repo.flushOutdated()
        assertFalse(progress().waitsForUpdate)
    }

    @Test
    fun `how far our group message got, how many have it and how many read it`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Fika?")
        val row = astrid.messageDao.messagesIn(id).single()
        assertEquals(com.sotto.app.domain.model.GroupProgress(total = 2, delivered = 0, seen = 0, sent = 2), astrid.repo.observeProgress(id).first()[row.id])

        bjorn.fetch() // Bjorn's phone has it: the relay tells Astrid
        astrid.repo.onDelivered("bjorn", listOf(astrid.groupDao.getCopiesForMessage(row.id).single { it.recipientId == "bjorn" }.relayId))
        assertEquals(1, astrid.repo.observeProgress(id).first()[row.id]!!.delivered)
    }

    @Test
    fun `a copy the relay already took is kept once when it comes again`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Hej")
        val envelope = relay.queues["bjorn"]!!.single()
        bjorn.fetch()
        // The relay delivers the same envelope again, and a resend under the same id too.
        bjorn.receive(envelope)
        bjorn.receive(FakeRelay.Envelope("other-relay-id", envelope.sender, envelope.to, envelope.plaintext, envelope.timestamp))
        assertEquals(1, bjorn.texts(id).size)
        assertEquals(1, bjorn.group(id)!!.unreadCount)
    }

    @Test
    fun `copies sealed before a process death go out as they were`() = runTest {
        val id = fika()
        relay.failFor += "bjorn"
        relay.failFor += "cecilia"
        astrid.repo.sendText(id, "Hej")
        val row = astrid.messageDao.messagesIn(id).single()
        // As if the app died after sealing: the copies wait sealed, the message shows sending.
        astrid.groupDao.outbox.replaceAll { _, c -> if (c.messageId == row.id) c.copy(state = "sealed") else c }
        astrid.messageDao.updateState(row.id, MessageState.SENDING.name)
        relay.failFor.clear()
        val seals = astrid.seals.toMap()
        astrid.repo.resumeInterrupted()
        assertEquals(seals, astrid.seals.toMap())
        assertEquals(MessageState.SENT.name, astrid.messageDao.getById(row.id)!!.state)
        fetchAll()
        assertEquals(1, bjorn.texts(id).size)
    }

    // ── Membership and epochs ─────────────────────────────────────────────

    @Test
    fun `a removed member gets no later messages, keeps what they had, and their own are refused`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Före")
        fetchAll()
        // Cecilia writes with the roster she has, while Astrid removes her.
        cecilia.repo.sendText(id, "Hej")
        val ceciliasCopyToBjorn = relay.queues["bjorn"]!!.single()
        relay.queues.remove("bjorn")
        astrid.repo.remove(id, "cecilia")
        bjorn.fetch() // the roster without Cecilia
        bjorn.receive(ceciliasCopyToBjorn)
        assertEquals(listOf("astrid" to "Före"), bjorn.texts(id))

        assertTrue(GroupEvent.REMOVED in bjorn.events(id))
        assertFalse(GroupEvent.LEFT in bjorn.events(id))
        cecilia.fetch()
        assertEquals(GroupStatus.REMOVED, cecilia.status(id))
        assertTrue(GroupEvent.YOU_REMOVED in cecilia.events(id))
        relay.posted.clear()
        astrid.repo.sendText(id, "Efter")
        assertEquals(listOf("bjorn"), relay.posted.map { it.to })
        fetchAll()
        // She keeps what she had (and her own last message), and gets nothing later.
        assertEquals(listOf("astrid" to "Före", "cecilia" to "Hej"), cecilia.texts(id))
        // And can't write any more.
        assertThrows { cecilia.repo.sendText(id, "Hallå?") }
    }

    @Test
    fun `content from an older epoch is taken only from members still in`() = runTest {
        val id = fika()
        bjorn.repo.sendText(id, "Gammal")
        val old = relay.queues["cecilia"]!!.single()
        relay.queues.remove("cecilia")
        astrid.repo.rename(id, "Fika 2")
        cecilia.fetch()
        cecilia.receive(old)
        assertEquals(listOf("bjorn" to "Gammal"), cecilia.texts(id))
    }

    @Test
    fun `content from a newer epoch waits for its roster`() = runTest {
        val id = astrid.repo.createGroup("Fika", listOf("bjorn", "cecilia"))
        fetchAll()
        bjorn.repo.acceptInvitation(id)
        fetchAll()
        astrid.repo.flushOutbox()
        fetchAll()
        cecilia.repo.acceptInvitation(id)
        astrid.fetch()
        astrid.repo.flushOutbox()
        // Cecilia (now in) writes before Bjorn has the roster that has her.
        cecilia.fetch()
        cecilia.repo.sendText(id, "Hej allihop")
        val rosterForBjorn = relay.queues["bjorn"]!!.filter { it.sender == "astrid" }
        val fromCecilia = relay.queues["bjorn"]!!.single { it.sender == "cecilia" }
        relay.queues.remove("bjorn")
        bjorn.receive(fromCecilia)
        assertTrue(bjorn.texts(id).isEmpty())
        assertEquals(1, bjorn.groupDao.held.size)
        rosterForBjorn.forEach { bjorn.receive(it) }
        assertEquals(listOf("cecilia" to "Hej allihop"), bjorn.texts(id))
        assertTrue(bjorn.groupDao.held.isEmpty())
    }

    @Test
    fun `only the admin changes the group, and a forged roster is refused`() = runTest {
        val id = fika()
        assertThrows { bjorn.repo.rename(id, "Bjorns grupp") }
        // Bjorn signs a roster himself and sends it to Cecilia.
        val stored = Json.decodeFromString(GroupRoster.serializer(), cecilia.group(id)!!.roster)
        val forged = RosterRules.sign(
            stored.copy(epoch = stored.epoch + 1, issuer = "bjorn", admin = "bjorn", title = "Kuppen"),
            accounts.getValue("bjorn").signatures,
        )
        val packet = GroupPacket(kind = GroupPacket.KIND_ROSTER, groupId = id, id = GroupIds.newId(), sender = "bjorn", to = "cecilia", epoch = forged.epoch, timestamp = relay.clock, roster = forged)
        cecilia.receive(FakeRelay.Envelope("x1", "bjorn", "cecilia", GroupPacketCodec.encode(packet), relay.clock))
        assertEquals("Fika", cecilia.group(id)!!.title)
        assertEquals("astrid", cecilia.group(id)!!.adminId)
    }

    @Test
    fun `a packet whose sender or recipient isn't its envelope's is dropped`() = runTest {
        val id = fika()
        val packet = GroupPacket(
            kind = GroupPacket.KIND_MSG, groupId = id, id = GroupIds.newId(), sender = "astrid", to = "cecilia",
            epoch = bjorn.group(id)!!.epoch, timestamp = relay.clock, body = "Från Astrid?",
        )
        // Bjorn forwards a packet naming Astrid as its sender.
        cecilia.receive(FakeRelay.Envelope("x2", "bjorn", "cecilia", GroupPacketCodec.encode(packet.copy(sender = "astrid")), relay.clock))
        // Astrid's packet for Cecilia, delivered to Bjorn.
        bjorn.receive(FakeRelay.Envelope("x3", "astrid", "bjorn", GroupPacketCodec.encode(packet), relay.clock))
        assertTrue(cecilia.texts(id).isEmpty())
        assertTrue(bjorn.texts(id).isEmpty())
    }

    @Test
    fun `malformed and oversized packets are dropped without harm`() = runTest {
        val id = fika()
        for (bad in listOf(GroupPacketCodec.PREFIX + "{", GroupPacketCodec.PREFIX + "x".repeat(GroupPacketCodec.MAX_CHARS + 1), GroupPacketCodec.PREFIX + "{\"v\":9}")) {
            bjorn.receive(FakeRelay.Envelope(GroupIds.newId(), "astrid", "bjorn", bad, relay.clock))
        }
        assertTrue(bjorn.texts(id).isEmpty())
        assertEquals(GroupStatus.ACTIVE, bjorn.status(id))
    }

    @Test
    fun `the admin hands over, and the new admin's changes are taken`() = runTest {
        val id = fika()
        astrid.repo.makeAdmin(id, "bjorn")
        fetchAll()
        assertEquals("bjorn", cecilia.group(id)!!.adminId)
        assertThrows { astrid.repo.rename(id, "Astrids") }
        bjorn.repo.rename(id, "Björns fika")
        fetchAll()
        assertEquals("Björns fika", cecilia.group(id)!!.title)
        assertEquals("Björns fika", astrid.group(id)!!.title)
        assertTrue(GroupEvent.ADMIN in cecilia.events(id))
    }

    @Test
    fun `a phone that missed a handover to someone it never knew follows it with the vouched keys`() = runTest {
        val id = fika()
        // Cecilia is away: nothing reaches her for a while.
        fun holdCecilia() = relay.queues.remove("cecilia")
        astrid.repo.invite(id, listOf("dagny"))
        holdCecilia(); fetchAll()
        dagny.repo.acceptInvitation(id)
        holdCecilia(); fetchAll()
        astrid.repo.flushOutbox()
        holdCecilia(); fetchAll()
        astrid.repo.makeAdmin(id, "dagny")
        holdCecilia(); fetchAll()
        dagny.repo.rename(id, "Dagnys fika")
        // Only Dagny's latest roster reaches Cecilia; the ones before it were lost.
        val latest = relay.queues.remove("cecilia")!!.last { it.sender == "dagny" }
        assertNull(cecilia.contactDao.getByUserId("dagny"))
        cecilia.receive(latest)
        assertEquals("Dagnys fika", cecilia.group(id)!!.title)
        assertEquals("dagny", cecilia.group(id)!!.adminId)
        // Dagny's keys were taken from the relay only because Astrid's handover vouched for them.
        val pin = cecilia.contactDao.getByUserId("dagny")!!
        assertTrue(pin.groupOnly)
        assertEquals(accounts.getValue("dagny").fingerprint, pin.keyFingerprint)
    }

    @Test
    fun `a relay serving other keys for an unknown new admin can't take the group over`() = runTest {
        val id = fika()
        fun holdCecilia() = relay.queues.remove("cecilia")
        astrid.repo.invite(id, listOf("dagny"))
        holdCecilia(); fetchAll()
        dagny.repo.acceptInvitation(id)
        holdCecilia(); fetchAll()
        astrid.repo.flushOutbox()
        holdCecilia(); fetchAll()
        astrid.repo.makeAdmin(id, "dagny")
        holdCecilia(); fetchAll()
        dagny.repo.rename(id, "Dagnys fika")
        val latest = relay.queues.remove("cecilia")!!.last { it.sender == "dagny" }
        // The relay now hands out someone else's keys for Dagny.
        relay.directory["dagny"] = TestAccount("dagny")
        cecilia.receive(latest)
        assertEquals("Fika", cecilia.group(id)!!.title)
        assertEquals("astrid", cecilia.group(id)!!.adminId)
        assertNull(cecilia.contactDao.getByUserId("dagny"))
    }

    @Test
    fun `a member who leaves is taken out by the admin, and the admin who leaves hands over first`() = runTest {
        val id = fika()
        cecilia.repo.leave(id)
        assertEquals(GroupStatus.LEFT, cecilia.status(id))
        fetchAll()
        astrid.repo.flushOutbox()
        fetchAll()
        assertNull(bjorn.groupDao.getMember(id, "cecilia"))
        // Noted once, on the admin's phone and on a member's.
        assertEquals(1, astrid.events(id).count { it == GroupEvent.LEFT })
        assertEquals(1, bjorn.events(id).count { it == GroupEvent.LEFT })
        assertFalse(GroupEvent.REMOVED in astrid.events(id))
        relay.posted.clear()
        astrid.repo.sendText(id, "Nu är vi två")
        assertEquals(listOf("bjorn"), relay.posted.map { it.to })

        fetchAll()
        astrid.repo.leave(id)
        fetchAll()
        bjorn.repo.flushOutbox()
        fetchAll()
        assertEquals("bjorn", bjorn.group(id)!!.adminId)
        assertNull(bjorn.groupDao.getMember(id, "astrid"))
    }

    @Test
    fun `when the admin's account is gone the group is frozen`() = runTest {
        val id = fika()
        bjorn.repo.onAccountDeleted("astrid")
        assertTrue(bjorn.group(id)!!.frozen)
        assertEquals(1, bjorn.events(id).count { it == GroupEvent.LEFT })
        assertTrue(GroupEvent.FROZEN in bjorn.events(id))
        // Messages still go between those left.
        relay.posted.clear()
        bjorn.repo.sendText(id, "Hon är borta")
        assertEquals(listOf("cecilia"), relay.posted.map { it.to })
    }

    @Test
    fun `the admin deleting the group ends it everywhere`() = runTest {
        val id = fika()
        astrid.repo.deleteGroup(id)
        fetchAll()
        assertEquals(GroupStatus.ENDED, bjorn.status(id))
        assertThrows { bjorn.repo.sendText(id, "?") }
        bjorn.repo.deleteLocally(id)
        assertTrue(bjorn.messageDao.inGroup(id).isEmpty())
    }

    // ── Found in review ───────────────────────────────────────────────────

    @Test
    fun `a key change noticed while sending a roster doesn't lock the group`() = runTest {
        val id = fika()
        astrid.rotatedOnSeal += "bjorn"
        kotlinx.coroutines.withTimeout(5_000) { astrid.repo.rename(id, "Fika 2") }
        kotlinx.coroutines.withTimeout(5_000) { astrid.repo.sendText(id, "Still works") }
        assertEquals("Fika 2", astrid.group(id)!!.title)
    }

    @Test
    fun `a member's message signed with new keys waits for the admin's list to have them`() = runTest {
        val id = fika()
        newKeys("bjorn", noticedBy = listOf("astrid", "cecilia"))
        bjorn.repo.sendText(id, "Nya nycklar")
        cecilia.fetch()
        // Not shown before the admin vouches for the keys, and not lost, however often it's tried.
        repeat(2) { cecilia.repo.retryHeld() }
        assertTrue(cecilia.texts(id).isEmpty())

        astrid.fetch()
        astrid.repo.onKeysRotated("bjorn")
        astrid.repo.retryHeld()
        assertEquals(listOf("bjorn" to "Nya nycklar"), astrid.texts(id))
        astrid.repo.flushOutbox()
        cecilia.fetch()
        assertEquals(listOf("bjorn" to "Nya nycklar"), cecilia.texts(id))
        assertEquals(GroupKeyState.OK.wire, cecilia.groupDao.getMember(id, "bjorn")!!.keyState)
        // And the other way.
        astrid.repo.sendText(id, "Välkommen tillbaka")
        cecilia.repo.sendText(id, "Hej igen")
        bjorn.fetch()
        assertEquals(listOf("astrid" to "Välkommen tillbaka", "cecilia" to "Hej igen"), bjorn.texts(id).drop(1))
    }

    @Test
    fun `keys of a member that nobody endorsed get no message kept`() = runTest {
        val id = fika()
        val packet = GroupPacketCodec.encode(GroupPacket(kind = GroupPacket.KIND_MSG, groupId = id, id = com.sotto.app.group.GroupIds.newId(), sender = "bjorn", to = "cecilia", epoch = cecilia.group(id)!!.epoch, timestamp = relay.clock, body = "Falsk"))
        cecilia.repo.receive(GroupRepositoryImpl.Inbound("r9", "bjorn", packet, relay.clock, TestAccount("bjorn").fingerprint, null))
        assertTrue(cecilia.groupDao.held.isEmpty())
        assertTrue(cecilia.texts(id).isEmpty())
    }

    @Test
    fun `an admin's groups that still list a member's old keys are put right by the outbox's run`() = runTest {
        val id = fika()
        // As in 0.8.1 and older: the phone took the new keys, no group heard of it, and there's no
        // record that the old ones endorsed them. He was added by share code.
        newKeys("bjorn", noticedBy = listOf("astrid", "cecilia"))
        astrid.contactDao.rows["bjorn"] = astrid.contactDao.rows.getValue("bjorn").copy(endorsedBy = "", verified = true)
        val epoch = astrid.group(id)!!.epoch
        astrid.repo.updateListedKeys()
        astrid.repo.flushOutbox()
        fetchAll()
        for (p in listOf(astrid, bjorn, cecilia)) {
            assertEquals(epoch + 1, p.group(id)!!.epoch)
            assertEquals(bjorn.account.fingerprint, p.groupDao.getMember(id, "bjorn")!!.fingerprint)
        }
        // Nothing to put right: no new list. And nobody but the admin makes one.
        astrid.repo.updateListedKeys()
        bjorn.repo.updateListedKeys()
        assertEquals(epoch + 1, astrid.group(id)!!.epoch)
        assertEquals(epoch + 1, bjorn.group(id)!!.epoch)
    }

    @Test
    fun `a waiting message isn't taken out while it waits, and goes if its keys were replaced again`() = runTest {
        val id = fika()
        newKeys("bjorn", noticedBy = listOf("cecilia"))
        bjorn.repo.sendText(id, "Väntar")
        cecilia.fetch()
        val row = cecilia.groupDao.held.values.single()
        cecilia.repo.retryHeld()
        assertTrue("the same row, untouched", cecilia.groupDao.held.values.single() === row)
        newKeys("bjorn", noticedBy = listOf("astrid", "cecilia"))
        cecilia.repo.retryHeld()
        assertTrue(cecilia.groupDao.held.isEmpty())
        assertTrue(cecilia.texts(id).isEmpty())
    }

    @Test
    fun `a group whose list can't be renewed keeps no other group back`() = runTest {
        val broken = fika()
        val id = astrid.repo.createGroup("Semla", listOf("bjorn"))
        fetchAll()
        bjorn.repo.acceptInvitation(id)
        fetchAll()
        astrid.repo.flushOutbox()
        fetchAll()
        astrid.groupDao.groups[broken] = astrid.group(broken)!!.copy(roster = "not a roster")
        newKeys("bjorn", noticedBy = listOf("astrid"))
        astrid.repo.updateListedKeys()
        assertEquals(bjorn.account.fingerprint, astrid.groupDao.getMember(id, "bjorn")!!.fingerprint)
    }

    @Test
    fun `keys the relay alone answers for never get on the list`() = runTest {
        val id = fika()
        val listed = astrid.groupDao.getMember(id, "bjorn")!!.fingerprint
        // Astrid removed him as a contact; a message "from him" then came with keys of the relay's
        // making, taken on first use, as a stranger's request.
        val strangers = TestAccount("bjorn")
        astrid.contactDao.rows["bjorn"] = contactOf(strangers, inPerson = false).copy(verified = false)
        astrid.conversationDao.rows["bjorn"] = astrid.conversationDao.rows.getValue("bjorn").copy(isApproved = false)
        astrid.repo.updateListedKeys()
        // Nor when something else changes the list, nor once she accepts the request: he had been
        // checked in person, and these keys weren't checked at all.
        astrid.repo.rename(id, "Fika 2")
        astrid.conversationDao.rows["bjorn"] = astrid.conversationDao.rows.getValue("bjorn").copy(isApproved = true)
        astrid.repo.updateListedKeys()
        assertEquals("Fika 2", astrid.group(id)!!.title)
        val now = astrid.groupDao.getMember(id, "bjorn")!!
        assertEquals(listed, now.fingerprint)
        assertEquals(RosterMember.TRUST_IN_PERSON, now.vouchedTrust)
        // Verified face to face, they're his, once the relay has them for him too.
        astrid.contactDao.rows["bjorn"] = astrid.contactDao.rows.getValue("bjorn").copy(verifiedInPerson = true)
        astrid.repo.updateListedKeys()
        assertEquals(listed, astrid.groupDao.getMember(id, "bjorn")!!.fingerprint)
        relay.directory["bjorn"] = strangers
        astrid.repo.updateListedKeys()
        assertEquals(astrid.contactDao.rows.getValue("bjorn").keyFingerprint, astrid.groupDao.getMember(id, "bjorn")!!.fingerprint)
    }

    @Test
    fun `a message let in late isn't the group's line, and removing its sender meanwhile doesn't lose it`() = runTest {
        cecilia.knows("bjorn")
        val id = fika()
        newKeys("bjorn", noticedBy = listOf("astrid", "cecilia"))
        bjorn.repo.sendText(id, "På måndag")
        cecilia.fetch()
        astrid.repo.sendText(id, "På onsdag")
        cecilia.fetch()
        val line = cecilia.group(id)!!
        cecilia.contactDao.rows.remove("bjorn")
        cecilia.repo.retryHeld()
        assertEquals(1, cecilia.groupDao.held.size)

        astrid.repo.updateListedKeys()
        astrid.repo.flushOutbox()
        cecilia.fetch()
        assertTrue("bjorn" to "På måndag" in cecilia.texts(id))
        val now = cecilia.group(id)!!
        assertEquals(line.lastMessagePreview, now.lastMessagePreview)
        assertEquals(line.lastMessageTimestamp, now.lastMessageTimestamp)
        assertEquals(line.unreadCount + 1, now.unreadCount)
    }

    @Test
    fun `a message let in late is the group's line when the newer one has disappeared`() = runTest {
        val id = fika()
        newKeys("bjorn", noticedBy = listOf("astrid", "cecilia"))
        bjorn.repo.sendText(id, "På måndag")
        cecilia.fetch()
        astrid.repo.sendText(id, "På onsdag")
        cecilia.fetch()
        cecilia.groupDao.groups[id] = cecilia.group(id)!!.copy(lastMessagePreview = null)
        astrid.repo.updateListedKeys()
        astrid.repo.flushOutbox()
        cecilia.fetch()
        assertTrue(cecilia.group(id)!!.lastMessagePreview!!.contains("På måndag"))
    }

    @Test
    fun `a new admin whose phone has a member's old keys leaves the newer ones listed`() = runTest {
        cecilia.knows("bjorn")
        val id = fika()
        newKeys("bjorn", noticedBy = listOf("astrid"))
        astrid.repo.updateListedKeys()
        astrid.repo.makeAdmin(id, "cecilia")
        // Changed twice, or the relay out of reach: her phone can't follow the change.
        for (unreachable in listOf(false, true)) {
            if (unreachable) relay.failBundles += "bjorn"
            fetchAll()
            cecilia.repo.updateListedKeys()
            cecilia.repo.rename(id, "Fika $unreachable")
            assertEquals("cecilia", cecilia.group(id)!!.adminId)
            assertEquals(bjorn.account.fingerprint, cecilia.groupDao.getMember(id, "bjorn")!!.fingerprint)
        }
    }

    @Test
    fun `a new admin lists the endorsed new keys of a member who's no contact`() = runTest {
        val id = fika()
        newKeys("bjorn", noticedBy = listOf("cecilia"))
        assertTrue(cecilia.contactDao.rows.getValue("bjorn").groupOnly)
        astrid.repo.makeAdmin(id, "cecilia")
        fetchAll()
        cecilia.repo.updateListedKeys()
        assertEquals(bjorn.account.fingerprint, cecilia.groupDao.getMember(id, "bjorn")!!.fingerprint)
        assertEquals(GroupKeyState.OK.wire, cecilia.groupDao.getMember(id, "bjorn")!!.keyState)
    }

    @Test
    fun `a message that waits is gone once its sender is blocked, and one unreadable list stops nothing`() = runTest {
        val id = fika()
        newKeys("bjorn", noticedBy = listOf("cecilia"))
        bjorn.repo.sendText(id, "Väntar")
        cecilia.fetch()
        val good = cecilia.group(id)!!
        cecilia.groupDao.groups[id] = good.copy(roster = "not a roster")
        cecilia.repo.retryHeld()
        assertEquals("kept", 1, cecilia.groupDao.held.size)
        cecilia.groupDao.groups[id] = good
        cecilia.blocked.blocked += "bjorn"
        cecilia.repo.retryHeld()
        assertTrue(cecilia.groupDao.held.isEmpty())
        assertTrue(cecilia.texts(id).isEmpty())
    }

    @Test
    fun `an admin with new keys lists them, and the group goes on`() = runTest {
        val id = fika()
        newKeys("astrid", noticedBy = listOf("bjorn", "cecilia"))
        // Written before the list went out: it waits for it.
        astrid.repo.sendText(id, "Direkt efter")
        fetchAll()
        assertTrue(bjorn.texts(id).isEmpty())
        astrid.repo.updateListedKeys()
        astrid.repo.flushOutbox()
        fetchAll()
        assertEquals(listOf("astrid" to "Direkt efter"), bjorn.texts(id))
        assertEquals(astrid.account.fingerprint, bjorn.groupDao.getMember(id, "astrid")!!.fingerprint)
        bjorn.repo.sendText(id, "Fint")
        astrid.repo.rename(id, "Fika 2")
        fetchAll()
        assertEquals(listOf("astrid" to "Direkt efter", "bjorn" to "Fint"), astrid.texts(id))
        assertEquals("Fika 2", cecilia.group(id)!!.title)
    }

    @Test
    fun `messages held while joining survive an older roster and come in with the one that adds us`() = runTest {
        val id = astrid.repo.createGroup("Fika", listOf("bjorn", "cecilia"))
        fetchAll()
        cecilia.repo.acceptInvitation(id)
        astrid.fetch(); astrid.repo.flushOutbox() // roster 2: Cecilia in, Bjorn invited
        bjorn.repo.acceptInvitation(id)
        astrid.fetch(); astrid.repo.flushOutbox() // roster 3: Bjorn in
        cecilia.fetch()
        cecilia.repo.sendText(id, "Hej Björn")
        val queue = relay.queues.remove("bjorn")!!
        val message = queue.single { it.sender == "cecilia" }
        val rosters = queue.filter { it.sender == "astrid" }
        bjorn.receive(message)
        assertEquals(1, bjorn.groupDao.held.size)
        // An older roster (he's still only invited in it): the message keeps waiting.
        rosters.filter { "\"e\":2" in it.plaintext }.forEach { bjorn.receive(it) }
        assertEquals(1, bjorn.groupDao.held.size)
        rosters.forEach { bjorn.receive(it) }
        assertEquals(listOf("cecilia" to "Hej Björn"), bjorn.texts(id))
        // At the relay's time for it, and with Cecilia's vouched keys pinned.
        assertEquals(message.timestamp, bjorn.messageDao.messagesIn(id).single().timestamp)
        assertEquals(accounts.getValue("cecilia").fingerprint, bjorn.contactDao.getByUserId("cecilia")!!.keyFingerprint)
        assertEquals(GroupKeyState.OK.wire, bjorn.groupDao.getMember(id, "cecilia")!!.keyState)
    }

    @Test
    fun `a roster held for keys the relay couldn't give is taken once it can`() = runTest {
        val id = fika()
        fun holdCecilia() = relay.queues.remove("cecilia")
        astrid.repo.invite(id, listOf("dagny"))
        holdCecilia(); fetchAll()
        dagny.repo.acceptInvitation(id)
        holdCecilia(); fetchAll()
        astrid.repo.flushOutbox()
        holdCecilia(); fetchAll()
        astrid.repo.makeAdmin(id, "dagny")
        holdCecilia(); fetchAll()
        dagny.repo.rename(id, "Dagnys fika")
        val latest = relay.queues.remove("cecilia")!!.last { it.sender == "dagny" }
        relay.failBundles += "dagny"
        cecilia.receive(latest)
        assertEquals("Fika", cecilia.group(id)!!.title)
        assertEquals(1, cecilia.groupDao.held.size)
        relay.failBundles.clear()
        cecilia.repo.retryHeld()
        assertEquals("Dagnys fika", cecilia.group(id)!!.title)
        assertTrue(cecilia.groupDao.held.isEmpty())
    }

    @Test
    fun `an admin who leaves is out of the group even if the new admin hears the leave first`() = runTest {
        val id = fika()
        astrid.repo.leave(id)
        val queue = relay.queues.remove("bjorn")!!
        // The leave first, the handover after.
        queue.sortedByDescending { "\"leave\"" in it.plaintext }.forEach { bjorn.receive(it) }
        assertEquals("bjorn", bjorn.group(id)!!.adminId)
        assertNull(bjorn.groupDao.getMember(id, "astrid"))
        cecilia.fetch()
        assertNull(cecilia.groupDao.getMember(id, "astrid"))
        assertEquals(GroupStatus.LEFT, astrid.status(id))
    }

    @Test
    fun `a file sent while nobody else has joined yet is done, not stuck`() = runTest {
        val id = astrid.repo.createGroup("Fika", listOf("bjorn"))
        coEvery { astrid.fileDrop.encrypt(any(), any(), any()) } returns EncryptedFile(ByteArray(32), "a.pdf", "application/pdf", 10, 20)
        astrid.repo.sendFile(id, mockk(relaxed = true), "", null)
        val row = astrid.messageDao.messagesIn(id).single()
        astrid.repo.finishSend(row)
        assertEquals(MessageState.SENT.name, astrid.messageDao.getById(row.id)!!.state)
        assertTrue(astrid.uploads.isEmpty())
    }

    // ── Replies, reactions, receipts, timer, notifications ────────────────

    @Test
    fun `a reply names the original by its group id, the same on every phone`() = runTest {
        val id = fika()
        cecilia.repo.sendText(id, "Kanelbullar?")
        fetchAll()
        val original = bjorn.messageDao.messagesIn(id).single()
        bjorn.repo.sendText(id, "Ja tack!", replyTo = original.toMessage())
        fetchAll()
        val atCecilia = cecilia.messageDao.messagesIn(id).single { it.senderId == "bjorn" }
        assertEquals(original.id, atCecilia.replyToId)
        assertTrue(atCecilia.replyToOwn) // her own message
        val atAstrid = astrid.messageDao.messagesIn(id).single { it.senderId == "bjorn" }
        assertEquals(original.id, atAstrid.replyToId)
        assertFalse(atAstrid.replyToOwn)
        assertEquals("Kanelbullar?", atAstrid.replyQuote)
    }

    @Test
    fun `reactions are per member, and one taken back leaves the others`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Fika kl 15")
        fetchAll()
        val atBjorn = bjorn.messageDao.messagesIn(id).single()
        bjorn.repo.react(id, atBjorn.toMessage(), "❤️")
        val atCecilia = cecilia.messageDao.messagesIn(id).single()
        cecilia.repo.react(id, atCecilia.toMessage(), "👍")
        fetchAll()
        val row = atBjorn.id
        assertEquals(mapOf("bjorn" to "❤️", "cecilia" to "👍"), astrid.groupDao.getReactions(row).associate { it.reactorId to it.emoji })
        assertEquals(mapOf("bjorn" to "❤️", "cecilia" to "👍"), cecilia.groupDao.getReactions(row).associate { it.reactorId to it.emoji })
        // Astrid is told (her message), as in a 1:1 chat.
        assertTrue(astrid.notified.any { it.second.contains("Reacted ❤️") })
        bjorn.repo.react(id, atBjorn.toMessage(), null)
        fetchAll()
        assertEquals(mapOf("cecilia" to "👍"), astrid.groupDao.getReactions(row).associate { it.reactorId to it.emoji })
    }

    @Test
    fun `a reaction to a disappearing message is notified without its words`() = runTest {
        // Nothing brings the reaction's notification up to date when the message disappears.
        val id = fika()
        astrid.repo.setTimer(id, 3_600_000)
        fetchAll()
        astrid.repo.sendText(id, "Hemligt")
        fetchAll()
        val atBjorn = bjorn.messageDao.messagesIn(id).single()
        bjorn.repo.react(id, atBjorn.toMessage(), "❤️")
        fetchAll()
        val reaction = astrid.notified.single { it.second.contains("Reacted ❤️") }
        assertFalse(reaction.second, reaction.second.contains("Hemligt"))
    }

    // ── Unsending (ADR-36) ─────────────────────────────────────────────────

    @Test
    fun `an unsent group message is emptied for every member, with its reactions and the words of replies quoting it`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Fel grupp, förlåt")
        fetchAll()
        val atBjorn = bjorn.messageDao.messagesIn(id).single()
        bjorn.repo.react(id, atBjorn.toMessage(), "😂")
        bjorn.repo.sendText(id, "Haha", replyTo = atBjorn.toMessage())
        fetchAll()
        val row = atBjorn.id

        astrid.repo.unsend(row)
        fetchAll()

        for (p in listOf(astrid, bjorn, cecilia)) {
            val m = p.messageDao.getById(row)!!
            assertEquals(p.me, MessageState.UNSENT.name, m.state)
            assertEquals("", m.plaintext)
            assertTrue(p.me, p.groupDao.getReactions(row).isEmpty())
            val reply = p.messageDao.messagesIn(id).single { it.plaintext == "Haha" }
            assertEquals(p.me, row, reply.replyToId)
            assertEquals(p.me, com.sotto.app.domain.model.UnsendPayload.UNSENT_QUOTE, reply.replyQuote)
        }
        // Cecilia wasn't in the chat: her notification is shown again without it.
        assertTrue("Fika" in cecilia.refreshed)
        // A late receipt doesn't bring it back.
        astrid.repo.onRead("bjorn", relay.posted.filter { it.to == "bjorn" }.map { it.relayId })
        assertEquals(MessageState.UNSENT.name, astrid.messageDao.getById(row)!!.state)
    }

    @Test
    fun `a reply or reaction that crosses the unsend doesn't bring the message back, and it stops counting as unread`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Hemligt")
        fetchAll()
        val row = bjorn.messageDao.messagesIn(id).single().id
        assertEquals(1, cecilia.group(id)!!.unreadCount)
        // Astrid unsends; Bjorn, who hasn't heard yet, reacts and replies quoting it.
        astrid.repo.unsend(row)
        bjorn.repo.react(id, bjorn.messageDao.getById(row)!!.toMessage(), "❤️")
        bjorn.repo.sendText(id, "Vad hemligt?", replyTo = bjorn.messageDao.getById(row)!!.toMessage())
        cecilia.fetch() // the unsend first, then Bjorn's reaction and reply
        assertEquals(MessageState.UNSENT.name, cecilia.messageDao.getById(row)!!.state)
        assertTrue(cecilia.groupDao.getReactions(row).isEmpty())
        val reply = cecilia.messageDao.messagesIn(id).single { it.senderId == "bjorn" }
        assertEquals(com.sotto.app.domain.model.UnsendPayload.UNSENT_QUOTE, reply.replyQuote)
        // Only the reply is unread now.
        assertEquals(1, cecilia.group(id)!!.unreadCount)
    }

    @Test
    fun `only the sender can unsend a group message`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Hej")
        fetchAll()
        val row = bjorn.messageDao.messagesIn(id).single().id
        assertTrue(runCatching { bjorn.repo.unsend(row) }.isFailure)
        // A packet from Bjorn naming Astrid's message is refused before it's looked at.
        val forged = GroupPacket(
            kind = GroupPacket.KIND_UNSEND, groupId = id, id = GroupIds.newId(), sender = "bjorn", to = "cecilia",
            epoch = cecilia.group(id)!!.epoch, timestamp = relay.clock,
            target = com.sotto.app.group.GroupRef("astrid", cecilia.messageDao.getById(row)!!.groupMessageId!!),
        )
        relay.post("bjorn", "cecilia", "forged", GroupPacketCodec.encode(forged))
        fetchAll()
        assertEquals("Hej", cecilia.messageDao.getById(row)!!.plaintext)
    }

    @Test
    fun `copies that hadn't gone never go after an unsend`() = runTest {
        val id = fika()
        relay.failFor += "cecilia"
        astrid.repo.sendText(id, "Oj")
        val row = astrid.messageDao.messagesIn(id).single().id
        assertEquals(MessageState.FAILED.name, astrid.messageDao.getById(row)!!.state)
        astrid.repo.unsend(row)
        relay.failFor.clear()
        astrid.repo.flushOutbox()
        fetchAll()
        assertNull(cecilia.messageDao.getById(row))
        assertEquals(MessageState.UNSENT.name, bjorn.messageDao.getById(row)!!.state)
        assertTrue(astrid.groupDao.getCopiesForMessage(row).isEmpty())
    }

    @Test
    fun `an unsend waits for a copy of its message already on its way, so it can't overtake it`() = runTest {
        val id = fika()
        relay.failFor += "cecilia"
        astrid.repo.sendText(id, "Oj")
        val row = astrid.messageDao.messagesIn(id).single().id
        relay.failFor.clear()
        // The outbox re-posts Cecilia's copy; the network is slow, so it's still under way...
        relay.holdFor += "cecilia"
        val flush = launch { astrid.repo.flushOutbox() }
        runCurrent()
        // ...when Astrid unsends. Her unsend doesn't go to Cecilia ahead of the message.
        val unsend = launch { astrid.repo.unsend(row) }
        advanceTimeBy(1_000)
        runCurrent()
        val overtaken = relay.queues["cecilia"].orEmpty().isNotEmpty()
        // Let the held post go either way: a flush can't be cancelled, and the test would hang.
        relay.gate.complete(Unit)
        assertFalse(overtaken)
        flush.join()
        unsend.join()
        astrid.repo.flushOutbox()
        fetchAll()
        val atCecilia = cecilia.messageDao.getById(row)!!
        assertEquals(MessageState.UNSENT.name, atCecilia.state)
        assertEquals("", atCecilia.plaintext)
    }

    @Test
    fun `a group unsend keeps trying past the usual limit until a member has it`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Fel")
        fetchAll()
        val row = cecilia.messageDao.messagesIn(id).single().id
        relay.failFor += "cecilia"
        astrid.repo.unsend(row)
        repeat(20) { astrid.repo.flushOutbox() }
        relay.failFor.clear()
        assertTrue(astrid.repo.flushOutbox().not())
        fetchAll()
        assertEquals(MessageState.UNSENT.name, cecilia.messageDao.getById(row)!!.state)
    }

    @Test
    fun `an unsent message that was never counted as unread leaves the count alone`() = runTest {
        val id = fika()
        // Cecilia has the chat open: the first message isn't counted, and stays unread (no receipt yet).
        cecilia.repo.setActiveGroup(id)
        astrid.repo.sendText(id, "Ett")
        cecilia.fetch()
        cecilia.repo.setActiveGroup(null)
        astrid.repo.sendText(id, "Två")
        cecilia.fetch()
        val unread = cecilia.group(id)!!.unreadCount
        val first = cecilia.messageDao.messagesIn(id).single { it.plaintext == "Ett" }
        assertEquals(MessageState.DELIVERED.name, first.state)
        assertEquals(1, unread)
        astrid.repo.unsend(first.id)
        cecilia.fetch()
        assertEquals(unread, cecilia.group(id)!!.unreadCount)
    }

    @Test
    fun `an unsent unread message is no longer counted, while an older one still waits for its read receipt`() = runTest {
        val id = fika()
        // Cecilia has the chat open: the first message isn't counted, and is read while its receipt
        // can't go out (ReceiptManager, a mock here, marks it so).
        cecilia.repo.setActiveGroup(id)
        astrid.repo.sendText(id, "Ett")
        cecilia.fetch()
        readWithoutConnection(cecilia, id, "Ett")
        cecilia.repo.setActiveGroup(null)
        astrid.repo.sendText(id, "Två")
        cecilia.fetch()
        assertEquals(1, cecilia.group(id)!!.unreadCount)
        // The one she hasn't seen is unsent: nothing is unread, though "Ett" still owes its receipt.
        astrid.repo.unsend(cecilia.messageDao.messagesIn(id).single { it.plaintext == "Två" }.id)
        cecilia.fetch()
        assertTrue(cecilia.messageDao.messagesIn(id).single { it.plaintext == "Ett" }.receiptOwed)
        assertEquals(0, cecilia.group(id)!!.unreadCount)
    }

    @Test
    fun `a count left too high is put right when an unread message is unsent`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Ett")
        cecilia.fetch()
        // As versions before this one left it: the message disappeared unread, and stayed in the count.
        cecilia.messageDao.rows.remove(cecilia.messageDao.messagesIn(id).single().id)
        astrid.repo.sendText(id, "Två")
        cecilia.fetch()
        assertEquals(2, cecilia.group(id)!!.unreadCount)

        astrid.repo.unsend(cecilia.messageDao.messagesIn(id).single { it.plaintext == "Två" }.id)
        cecilia.fetch()

        // One fewer for the unsent one, and no more than there are messages: none.
        assertEquals(0, cecilia.group(id)!!.unreadCount)
    }

    @Test
    fun `an unsent message that wasn't counted as unread still has the group's notification brought up to date`() = runTest {
        val id = fika()
        // Cecilia has the chat open: the message isn't counted.
        cecilia.repo.setActiveGroup(id)
        astrid.repo.sendText(id, "Ett")
        cecilia.fetch()
        cecilia.repo.setActiveGroup(null)
        cecilia.refreshed.clear()

        astrid.repo.unsend(cecilia.messageDao.messagesIn(id).single().id)
        cecilia.fetch()

        // A notification can show a message the count doesn't cover: its words mustn't stay in the shade.
        assertEquals(MessageState.UNSENT.name, cecilia.messageDao.messagesIn(id).single().state)
        assertEquals(listOf("Fika"), cecilia.refreshed)
        assertEquals(0, cecilia.group(id)!!.unreadCount)
    }

    @Test
    fun `receipts count per member, and one member's never marks the message for everyone`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Hej")
        val row = astrid.messageDao.messagesIn(id).single()
        val copies = astrid.groupDao.getCopiesForMessage(row.id).associateBy { it.recipientId }
        astrid.repo.onDelivered("bjorn", listOf(copies["bjorn"]!!.relayId))
        assertEquals(MessageState.SENT.name, astrid.messageDao.getById(row.id)!!.state)
        // A receipt from Bjorn naming Cecilia's copy does nothing.
        astrid.repo.onRead("bjorn", listOf(copies["cecilia"]!!.relayId))
        assertEquals("sent", astrid.groupDao.getCopy(copies["cecilia"]!!.id)!!.state)
        astrid.repo.onDelivered("cecilia", listOf(copies["cecilia"]!!.relayId))
        assertEquals(MessageState.DELIVERED.name, astrid.messageDao.getById(row.id)!!.state)
        astrid.repo.onRead("bjorn", listOf(copies["bjorn"]!!.relayId))
        assertEquals(MessageState.DELIVERED.name, astrid.messageDao.getById(row.id)!!.state)
        astrid.repo.onRead("cecilia", listOf(copies["cecilia"]!!.relayId))
        assertEquals(MessageState.SEEN.name, astrid.messageDao.getById(row.id)!!.state)
        // A late delivery receipt doesn't undo a read.
        astrid.repo.onDelivered("cecilia", listOf(copies["cecilia"]!!.relayId))
        assertEquals("read", astrid.groupDao.getCopy(copies["cecilia"]!!.id)!!.state)
    }

    @Test
    fun `received group messages keep their copy's relay id for read receipts`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Hej")
        val envelope = relay.queues["bjorn"]!!.single()
        fetchAll()
        assertEquals(envelope.relayId, bjorn.messageDao.messagesIn(id).single().relayId)
        assertEquals(astrid.groupDao.outbox.values.single { it.recipientId == "bjorn" && it.messageId != null }.relayId, envelope.relayId)
    }

    @Test
    fun `the admin's timer makes every phone's messages disappear`() = runTest {
        val id = fika()
        astrid.repo.setTimer(id, 3_600_000)
        fetchAll()
        assertEquals(3_600_000, bjorn.group(id)!!.timerMs)
        // The admin's own change reads "You ..." (no name); others see who.
        val ownEvent = astrid.messageDao.inGroup(id).map { GroupEvent.decode(it.plaintext) }.last { it?.type == GroupEvent.TIMER }!!
        assertEquals(listOf(""), ownEvent.names)
        val theirs = bjorn.messageDao.inGroup(id).map { GroupEvent.decode(it.plaintext) }.last { it?.type == GroupEvent.TIMER }!!
        assertEquals(listOf("Astrid"), theirs.names)
        assertThrows { bjorn.repo.setTimer(id, 0) }
        cecilia.repo.sendText(id, "Snart borta")
        fetchAll()
        val atBjorn = bjorn.messageDao.messagesIn(id).single()
        val atCecilia = cecilia.messageDao.messagesIn(id).single()
        assertNotNull(atBjorn.expiresAt)
        assertNotNull(atCecilia.expiresAt)
        assertTrue(atBjorn.expiresAt!! - relay.clock <= 3_600_000)
        relay.clock += 3_600_001
        bjorn.messageDao.deleteExpired(relay.clock)
        assertTrue(bjorn.texts(id).isEmpty())
        // Its text doesn't stay behind in the chat list.
        bjorn.repo.prune()
        assertNull(bjorn.group(id)!!.lastMessagePreview)
    }

    @Test
    fun `an unread message that disappears no longer counts as unread, and the notification is brought up to date`() = runTest {
        val id = fika()
        astrid.repo.setTimer(id, 3_600_000)
        fetchAll()
        bjorn.repo.markRead(id)
        cecilia.repo.sendText(id, "Snart borta")
        fetchAll()
        assertEquals(1, bjorn.group(id)!!.unreadCount)
        assertEquals(listOf("Fika" to "Cecilia: Snart borta"), bjorn.notified)

        // The sweep (MessageRepositoryImpl.deleteExpiredMessages): the delete, which takes the unread
        // ones off the count, then the notification of each chat that lost some.
        relay.clock += 3_600_001
        val swept = bjorn.messageDao.sweepExpired(relay.clock)
        assertEquals(listOf(id), swept.lostUnread)
        assertEquals(0, bjorn.group(id)!!.unreadCount)
        swept.lostUnread.forEach { bjorn.repo.unreadMessagesGone(it) }
        assertTrue("Fika" in bjorn.refreshed)
    }

    @Test
    fun `a change to the group that is taken in while its unread count goes down doesn't bring the old count back`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Ett")
        fetchAll()
        assertEquals(1, bjorn.group(id)!!.unreadCount)
        // Astrid sets a timer. While Bjorn's phone takes the change in, the count goes to nothing:
        // he opens the group, or its unread message disappears. Neither waits for the group's lock.
        astrid.repo.setTimer(id, 3_600_000)
        bjorn.groupDao.beforeWrite = { bjorn.groupDao.groups[id] = bjorn.groupDao.groups[id]!!.copy(unreadCount = 0, lastMessagePreview = null) }
        bjorn.fetch()

        assertEquals(3_600_000, bjorn.group(id)!!.timerMs)
        assertEquals(0, bjorn.group(id)!!.unreadCount)
        assertNull(bjorn.group(id)!!.lastMessagePreview)
    }

    @Test
    fun `the sweep puts right a group's count that is higher than the messages there are for it`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Ett")
        astrid.repo.sendText(id, "Två")
        fetchAll()
        // As versions before this one left it: a message disappeared unread, and stayed in the count.
        bjorn.messageDao.rows.remove(bjorn.messageDao.messagesIn(id).first { it.plaintext == "Ett" }.id)
        assertEquals(2, bjorn.group(id)!!.unreadCount)

        bjorn.refreshed.clear()
        bjorn.repo.prune()

        assertEquals(1, bjorn.group(id)!!.unreadCount)
        // Its notification gave the old number: brought up to date.
        assertTrue("Fika" in bjorn.refreshed)
    }

    @Test
    fun `a group whose count is put right to nothing has no notification taken down`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Ett")
        fetchAll()
        bjorn.messageDao.rows.remove(bjorn.messageDao.messagesIn(id).single().id)
        bjorn.refreshed.clear()

        bjorn.repo.prune()

        // What shows then is no counted message (a reaction), and stays.
        assertEquals(0, bjorn.group(id)!!.unreadCount)
        assertEquals(emptyList<String>(), bjorn.refreshed)
    }

    @Test
    fun `a group that has ended has its notification brought up to date too`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Ett")
        astrid.repo.sendText(id, "Två")
        fetchAll()
        bjorn.messageDao.rows.remove(bjorn.messageDao.messagesIn(id).first { it.plaintext == "Ett" }.id)
        bjorn.groupDao.setStatus(id, GroupStatus.ENDED.wire)
        bjorn.refreshed.clear()

        bjorn.repo.prune()

        assertEquals(1, bjorn.group(id)!!.unreadCount)
        assertTrue("Fika" in bjorn.refreshed)
    }

    @Test
    fun `an invitation whose group's count is put right keeps its notification`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Ett")
        fetchAll()
        // A count left too high on a group Bjorn is invited to again: its notification is the
        // invitation's, which is no stored message, and rebuilt it would go before he answers.
        bjorn.messageDao.rows.remove(bjorn.messageDao.messagesIn(id).single().id)
        bjorn.groupDao.setStatus(id, GroupStatus.INVITED.wire)
        bjorn.refreshed.clear()

        bjorn.repo.prune()

        assertEquals(0, bjorn.group(id)!!.unreadCount)
        assertEquals(emptyList<String>(), bjorn.refreshed)
    }

    @Test
    fun `a message that was read while no receipt could go out disappears without the group's notification being touched`() = runTest {
        val id = fika()
        astrid.repo.setTimer(id, 3_600_000)
        fetchAll()
        // Bjorn has the chat open: the message isn't counted, and is read while no receipt can go out.
        bjorn.repo.setActiveGroup(id)
        cecilia.repo.sendText(id, "Läst")
        fetchAll()
        readWithoutConnection(bjorn, id, "Läst")
        bjorn.repo.setActiveGroup(null)
        assertEquals(0, bjorn.group(id)!!.unreadCount)

        relay.clock += 3_600_001
        val swept = bjorn.messageDao.sweepExpired(relay.clock)

        assertEquals(1, swept.deleted)
        assertEquals(emptyList<String>(), swept.lostUnread)
        assertEquals(0, bjorn.group(id)!!.unreadCount)
    }

    @Test
    fun `a message notifies with the group and its sender, and counts as unread unless the chat is open`() = runTest {
        val id = fika()
        astrid.repo.sendText(id, "Ett")
        fetchAll()
        assertEquals(listOf("Fika" to "Astrid: Ett"), bjorn.notified)
        assertEquals(1, bjorn.group(id)!!.unreadCount)
        assertEquals("Astrid: Ett", bjorn.group(id)!!.lastMessagePreview)
        bjorn.repo.setActiveGroup(id)
        astrid.repo.sendText(id, "Två")
        fetchAll()
        assertEquals(1, bjorn.notified.size)
        assertEquals(1, bjorn.group(id)!!.unreadCount)
    }

    @Test
    fun `a blocked member gets no copies, and the user can't add someone blocked`() = runTest {
        val id = fika()
        bjorn.blocked.blocked += "cecilia"
        relay.posted.clear()
        bjorn.repo.sendText(id, "Hej")
        assertEquals(listOf("astrid"), relay.posted.map { it.to })
        val row = bjorn.messageDao.messagesIn(id).single()
        assertEquals(MessageState.SENT.name, row.state)
        astrid.blocked.blocked += "dagny"
        assertThrows { astrid.repo.invite(id, listOf("dagny")) }
    }

    /** What ReceiptManager (a mock here) does when [phone] reads [text] while no receipt can go out: seen, its receipt owed. */
    private fun readWithoutConnection(phone: Phone, id: String, text: String) {
        val row = phone.messageDao.messagesIn(id).single { it.plaintext == text }
        phone.messageDao.rows[row.id] = row.copy(state = MessageState.SEEN.name, receiptOwed = true)
    }

    // ── Opening a group as a message comes (#119) ─────────────────────────

    /**
     * What the group's screen does as it comes on screen (GroupChatViewModel.onScreenResumed): the
     * group is marked open, and its clear asks for its turn before this returns. In [scope], the
     * screen's: the clear may have to wait.
     */
    private fun kotlinx.coroutines.CoroutineScope.open(phone: Phone, id: String): kotlinx.coroutines.Job {
        phone.repo.setActiveGroup(id)
        return launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { phone.repo.markRead(id) }
    }

    /** Bjorn's next count waits until [release] completes; [counting] completes when it starts. */
    private fun bjornsCountWaits(counting: kotlinx.coroutines.CompletableDeferred<Unit>, release: kotlinx.coroutines.CompletableDeferred<Unit>) {
        bjorn.groupDao.duringCount = { counting.complete(Unit); release.await() }
    }

    @Test
    fun `a message taken for one of a closed group and counted as the group opens goes with the open's clear`() = runTest {
        val id = fika()
        bjorn.repo.markRead(id)
        astrid.repo.sendText(id, "Hej")
        // It is asked "is its group open?" before the group is opened, and is being counted.
        val counting = kotlinx.coroutines.CompletableDeferred<Unit>()
        val mayCount = kotlinx.coroutines.CompletableDeferred<Unit>()
        bjornsCountWaits(counting, mayCount)
        val receiving = launch { bjorn.fetch() }
        counting.await()

        // The group comes on screen: its clear waits for the count.
        val opening = open(bjorn, id)
        mayCount.complete(Unit)
        receiving.join()
        opening.join()

        // Before, the clear went first and the count after it: the group counted one message, on screen.
        assertEquals(0, bjorn.group(id)!!.unreadCount)
    }

    @Test
    fun `a message that comes after a group was opened and closed quickly counts, however late the open's clear is`() = runTest {
        val id = fika()
        bjorn.repo.markRead(id)
        val clearing = kotlinx.coroutines.CompletableDeferred<Unit>()
        val mayClear = kotlinx.coroutines.CompletableDeferred<Unit>()
        bjorn.groupDao.duringClear = { clearing.complete(Unit); mayClear.await() }
        val opening = open(bjorn, id)
        clearing.await()

        // Closed again while its count is being cleared; then a message comes.
        bjorn.repo.setActiveGroup(null)
        astrid.repo.sendText(id, "Hej")
        val receiving = launch { bjorn.fetch() }
        runCurrent()
        mayClear.complete(Unit)
        opening.join()
        receiving.join()

        // Before, the message was counted first and the clear came after it: nothing counted.
        assertEquals(1, bjorn.group(id)!!.unreadCount)
        assertEquals(listOf("Fika" to "Astrid: Hej"), bjorn.notified.takeLast(1))
    }

    @Test
    fun `a group left with Back while its clear waits is cleared all the same, and what comes after counts`() = runTest {
        val id = fika()
        bjorn.repo.markRead(id)
        astrid.repo.sendText(id, "Först")
        val counting = kotlinx.coroutines.CompletableDeferred<Unit>()
        val mayCount = kotlinx.coroutines.CompletableDeferred<Unit>()
        bjornsCountWaits(counting, mayCount)
        val first = launch { bjorn.fetch() }
        counting.await()

        // Opened and closed with Back before that count is done: the screen's scope goes with it.
        val screen = kotlinx.coroutines.Job()
        kotlinx.coroutines.CoroutineScope(coroutineContext + screen).open(bjorn, id)
        bjorn.repo.setActiveGroup(null)
        screen.cancel()
        mayCount.complete(Unit)
        first.join()
        runCurrent()
        astrid.repo.sendText(id, "Hej")
        bjorn.fetch()

        // What came before the group was opened was on screen; what came after it was closed counts.
        // Stopped with the screen, the clear never came: the group counted both.
        assertEquals(1, bjorn.group(id)!!.unreadCount)
    }

    // ── Files ─────────────────────────────────────────────────────────────

    @Test
    fun `a file goes up once for every member, and each copy carries the same key`() = runTest {
        val id = fika()
        val key = ByteArray(32) { it.toByte() }
        coEvery { astrid.fileDrop.encrypt(any(), any(), any()) } returns EncryptedFile(key, "fika.pdf", "application/pdf", 1234, 1300)
        astrid.repo.sendFile(id, mockk(relaxed = true), "Menyn", null)
        val row = astrid.messageDao.messagesIn(id).single()
        assertEquals(MessageState.SENDING.name, row.state)
        // The background upload (TransferWorker → finishSend).
        astrid.repo.finishSend(row)
        assertEquals(listOf(listOf("bjorn", "cecilia")), astrid.uploads.map { it.sorted() })
        val bodies = relay.posted.filter { it.sender == "astrid" && it.plaintext.contains("\"msg\"") }
            .map { (GroupPacketCodec.decode(it.plaintext, relay.clock) as GroupPacketCodec.Decoded.Ok).packet.body!! }
        assertEquals(2, bodies.size)
        val files = bodies.map { FilePayload.decode(it)!! }
        assertEquals(setOf("a".repeat(32)), files.map { it.id }.toSet())
        // Here it's simply ours to open; who has it is per member.
        assertEquals("ready", astrid.messageDao.getById(row.id)!!.mediaState)
        assertTrue(files.all { it.key.contentEquals(key) && it.name == "fika.pdf" })
        fetchAll()
        val atBjorn = bjorn.messageDao.messagesIn(id).single()
        assertEquals("a".repeat(32), atBjorn.attachmentId)
        assertEquals("remote", atBjorn.mediaState)
    }

    @Test
    fun `a video cancelled before it's compressed leaves the group as it was, and tells nobody`() = runTest {
        val id = fika()
        bjorn.repo.sendText(id, "Kanelbullar?")
        fetchAll()
        val before = astrid.group(id)!!.lastMessagePreview
        coEvery { astrid.fileDrop.queueVideo(any(), any(), any(), any()) } returns EncryptedFile(ByteArray(32), "v.mp4", "video/mp4", 10, 0)
        every { astrid.fileDrop.isUncompressed(any()) } returns true
        astrid.repo.sendVideo(id, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), "", null)
        val row = astrid.messageDao.messagesIn(id).single { it.mediaKind == "file" }
        assertEquals(null, row.expiresAt)
        assertFalse(before == astrid.group(id)!!.lastMessagePreview)
        val posted = relay.posted.size

        astrid.repo.takeBack(row)

        assertEquals(null, astrid.messageDao.getById(row.id))
        assertEquals(before, astrid.group(id)!!.lastMessagePreview)
        assertEquals(posted, relay.posted.size)
    }

    @Test
    fun `a file still on its way when the user leaves the group goes to nobody`() = runTest {
        val id = fika()
        coEvery { bjorn.fileDrop.encrypt(any(), any(), any()) } returns EncryptedFile(ByteArray(32), "a.pdf", "application/pdf", 10, 20)
        bjorn.repo.sendFile(id, mockk(relaxed = true), "", null)
        val row = bjorn.messageDao.messagesIn(id).single { it.mediaKind == "file" }
        bjorn.repo.leave(id)
        val posted = relay.posted.size

        bjorn.repo.finishSend(row)

        assertEquals(MessageState.FAILED.name, bjorn.messageDao.getById(row.id)!!.state)
        assertTrue(bjorn.uploads.isEmpty())
        assertEquals(posted, relay.posted.size)
    }

    private suspend fun assertThrows(block: suspend () -> Unit) {
        val failed = try {
            block()
            false
        } catch (_: Exception) {
            true
        }
        assertTrue("expected an exception", failed)
    }

    private fun MessageEntity.toMessage() = com.sotto.app.domain.model.Message(
        id = id, conversationId = conversationId, senderId = senderId, recipientId = recipientId, plaintext = plaintext,
        state = MessageState.valueOf(state), timestamp = kotlin.time.Instant.fromEpochMilliseconds(timestamp), isOutgoing = isOutgoing,
    )
}
