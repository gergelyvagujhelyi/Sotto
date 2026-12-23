package com.sotto.app.domain.repository

import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.model.Identity
import kotlinx.coroutines.flow.Flow

interface IdentityRepository {
    /**
     * The account, made if there's none yet, always with post-quantum keys (ML-KEM-768 and
     * ML-DSA-65) beside X25519 and Ed25519. [inviteCode]: a member's one-time invite, for a relay
     * that takes new people only by invite.
     */
    suspend fun getOrCreateIdentity(inviteCode: String = ""): Identity
    suspend fun hasIdentity(): Boolean
    suspend fun getIdentity(): Identity?
    suspend fun addContact(shareCode: String): Contact
    fun getContacts(): Flow<List<Contact>>
    suspend fun getContact(userId: String): Contact?
    suspend fun rotateIdentityKeys()
    fun isPqcSession(peerId: String): Boolean
    fun observePqcSession(peerId: String): Flow<Boolean>
    fun observeContact(userId: String): Flow<Contact?>

    /**
     * Give a contact a name on this phone; null or blank clears it, falling back to the
     * name they chose or the start of their id.
     */
    suspend fun renameContact(userId: String, nickname: String?)

    /** Remembers that the user was warned once that [userId] isn't verified in person. */
    suspend fun markInPersonWarned(userId: String)

    /** Store the name a contact chose for themselves (received end-to-end encrypted). A nickname still wins. */
    suspend fun applyProfileName(userId: String, name: String)

    /** The user's own name, sent to new contacts; null when not set. */
    suspend fun getMyName(): String?

    /** Set or (with null or blank) clear the user's own name. */
    suspend fun setMyName(name: String?)

    /** Someone else seems to have used our keys (PrekeyManager): the chat list offers new ones. */
    fun observeKeysMisused(): Flow<Boolean>

    /** The user put that warning away. */
    fun dismissKeysMisused()
}

/** The account [userId] has no post-quantum keys: Sotto no longer talks to such accounts. */
class NoPostQuantumKeysException(val userId: String) :
    SecurityException("${userId.take(8)} has no post-quantum keys")
