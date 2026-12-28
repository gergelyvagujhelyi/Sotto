package com.sotto.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "contacts")
data class ContactEntity(
    @PrimaryKey val userId: String,
    val displayName: String,
    val publicIdentityKey: ByteArray,
    val publicSigningKey: ByteArray,
    val pqcSigningKey: ByteArray = ByteArray(0),
    val verified: Boolean = false,
    val pqcEstablished: Boolean = false,
    val signatureRequired: Boolean = true,
    /** Hex SHA-256 fingerprint over all public keys (see KeyFingerprint). Null for
     *  contacts saved before fingerprints existed; backfilled on next key check. */
    val keyFingerprint: String? = null,
    /** Name the user gave this contact on this phone; wins over [profileName]. */
    val nickname: String? = null,
    /** Name the contact chose and sent end-to-end encrypted. */
    val profileName: String? = null,
    /** Louder was on in the last call with this contact: calls with them start with it on. */
    val louderVoice: Boolean = false,
    /**
     * The user checked this contact's keys face to face: a QR code or NFC tap from their
     * phone matched [keyFingerprint] (InPersonVerifier). Kept through a rotation their old
     * keys endorsed; cleared when keys are replaced any other way.
     */
    val verifiedInPerson: Boolean = false,
    /** The user was told once, before their first message, that this contact isn't verified in person. */
    val inPersonWarned: Boolean = false,
    /**
     * The user compared a code with this contact in a Sotto call and it matched (CallVerification).
     * Weaker than [verifiedInPerson]: the chat says "Verified by call only". Kept and cleared
     * like [verifiedInPerson].
     */
    val verifiedByCall: Boolean = false,
    /**
     * Not a contact of the user: a group member's keys, vouched for by the group's admin
     * (ADR-32). Pinned like a contact's so their messages can be checked and answered in the
     * group, but never shown as a contact, never offered a chat or a direct call. Cleared
     * when the user adds them, or accepts a message request from them.
     */
    val groupOnly: Boolean = false,
    /**
     * This contact has published prekeys: a new chat with them never starts without (the relay
     * could be hiding them). Kept when their keys change.
     */
    val publishesPrekeys: Boolean = false,
    /** When their newest prekeys we saw were made (their clock, epoch ms), for [keyFingerprint]: older ones are refused. */
    val prekeysCreated: Long = 0,
    /**
     * The fingerprints that led to [keyFingerprint], oldest first, space-separated: each one's
     * keys endorsed the next. A group's list that still has one of them may take the new one
     * ([wasEndorsedBy]). Emptied when keys are replaced any other way.
     */
    val endorsedBy: String = "",
    /**
     * Their ML-KEM key, so a group call needs no lookup for each member; null until a lookup saw it.
     * Used only with the others it makes [keyFingerprint] with (ContactKeyVerifier.storedKeys).
     */
    val pqcEncapsulationKey: ByteArray? = null,
) {
    /** The keys of [fingerprint] endorsed the pinned ones, directly or through others between. */
    fun wasEndorsedBy(fingerprint: String): Boolean = fingerprint in endorsedBy.split(' ')


    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ContactEntity) return false
        return userId == other.userId &&
            displayName == other.displayName &&
            publicIdentityKey.contentEquals(other.publicIdentityKey) &&
            publicSigningKey.contentEquals(other.publicSigningKey) &&
            pqcSigningKey.contentEquals(other.pqcSigningKey) &&
            verified == other.verified &&
            pqcEstablished == other.pqcEstablished &&
            signatureRequired == other.signatureRequired &&
            keyFingerprint == other.keyFingerprint &&
            nickname == other.nickname &&
            profileName == other.profileName &&
            louderVoice == other.louderVoice &&
            verifiedInPerson == other.verifiedInPerson &&
            inPersonWarned == other.inPersonWarned &&
            verifiedByCall == other.verifiedByCall &&
            groupOnly == other.groupOnly &&
            publishesPrekeys == other.publishesPrekeys &&
            prekeysCreated == other.prekeysCreated &&
            endorsedBy == other.endorsedBy
    }

    override fun hashCode(): Int {
        var result = userId.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + publicIdentityKey.contentHashCode()
        result = 31 * result + publicSigningKey.contentHashCode()
        result = 31 * result + pqcSigningKey.contentHashCode()
        result = 31 * result + verified.hashCode()
        result = 31 * result + pqcEstablished.hashCode()
        result = 31 * result + signatureRequired.hashCode()
        result = 31 * result + (keyFingerprint?.hashCode() ?: 0)
        result = 31 * result + (nickname?.hashCode() ?: 0)
        result = 31 * result + (profileName?.hashCode() ?: 0)
        result = 31 * result + louderVoice.hashCode()
        result = 31 * result + verifiedInPerson.hashCode()
        result = 31 * result + inPersonWarned.hashCode()
        result = 31 * result + verifiedByCall.hashCode()
        result = 31 * result + groupOnly.hashCode()
        result = 31 * result + publishesPrekeys.hashCode()
        result = 31 * result + prekeysCreated.hashCode()
        result = 31 * result + endorsedBy.hashCode()
        return result
    }
}
