package com.sotto.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.sotto.app.data.local.entity.ContactEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ContactDao {

    /** The user's contacts: not the group members only vouched for by a group's admin. */
    @Query("SELECT * FROM contacts WHERE groupOnly = 0 ORDER BY displayName ASC")
    fun getAll(): Flow<List<ContactEntity>>

    /** Everyone whose keys are pinned, group members included: those told of a key change or account deletion. */
    @Query("SELECT * FROM contacts ORDER BY displayName ASC")
    suspend fun getAllWithKeys(): List<ContactEntity>

    /** A legacy contact's fingerprint and ML-DSA key, from a bundle matching the keys we trust (ContactKeyVerifier). */
    @Query("UPDATE contacts SET keyFingerprint = :fingerprint, pqcSigningKey = :pqcSigningKey WHERE userId = :userId")
    suspend fun backfillKeys(userId: String, fingerprint: String, pqcSigningKey: ByteArray)

    /** The ML-KEM key that goes with the keys pinned as [fingerprint] (ContactKeyVerifier). */
    @Query("UPDATE contacts SET pqcEncapsulationKey = :key WHERE userId = :userId AND keyFingerprint = :fingerprint")
    suspend fun rememberEncapsulationKey(userId: String, fingerprint: String, key: ByteArray)

    /** This contact's prekeys made at [created] were seen, while they're pinned to [fingerprint] (ContactKeyVerifier). */
    @Query(
        "UPDATE contacts SET publishesPrekeys = 1, prekeysCreated = MAX(prekeysCreated, :created) " +
            "WHERE userId = :userId AND keyFingerprint = :fingerprint"
    )
    suspend fun prekeysSeen(userId: String, fingerprint: String, created: Long)

    /**
     * New keys the ones of [oldFingerprint] endorsed (ContactKeyVerifier). Only the keys' own columns, and only
     * while those are still pinned: a new name stays, and a contact removed meanwhile stays removed. Returns
     * the rows changed.
     */
    @Query(TAKE_UP_KEYS)
    suspend fun takeUpKeys(
        userId: String, oldFingerprint: String?, identityKey: ByteArray, signingKey: ByteArray,
        pqcSigningKey: ByteArray, fingerprint: String, endorsedBy: String,
    ): Int

    /** The user rejected them, but shares a group with them: only their keys are kept, for the group. */
    @Query("UPDATE contacts SET groupOnly = 1 WHERE userId = :userId")
    suspend fun setGroupOnly(userId: String)

    /** The user now knows them as a contact (added them, or accepted their request). */
    @Query("UPDATE contacts SET groupOnly = 0 WHERE userId = :userId")
    suspend fun clearGroupOnly(userId: String)

    @Query("SELECT * FROM contacts WHERE userId = :userId")
    suspend fun getByUserId(userId: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE userId = :userId")
    fun observeByUserId(userId: String): Flow<ContactEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(contact: ContactEntity)

    /**
     * Set the name the user gave this contact (null clears it) and recompute displayName:
     * nickname, else the contact's own name, else the start of their id. A targeted UPDATE,
     * because rewriting the whole row could undo a change made in between.
     */
    @Query(
        "UPDATE contacts SET nickname = :nickname, " +
            "displayName = COALESCE(:nickname, profileName, substr(userId, 1, 8)) WHERE userId = :userId"
    )
    suspend fun setNickname(userId: String, nickname: String?): Int

    /** Set the name the contact chose for themselves and recompute displayName (see [setNickname]). */
    @Query(
        "UPDATE contacts SET profileName = :profileName, " +
            "displayName = COALESCE(nickname, :profileName, substr(userId, 1, 8)) WHERE userId = :userId"
    )
    suspend fun setProfileName(userId: String, profileName: String?): Int

    /** Remember Louder for this contact's calls; a targeted UPDATE, like [setNickname]. */
    @Query("UPDATE contacts SET louderVoice = :louder WHERE userId = :userId")
    suspend fun setLouderVoice(userId: String, louder: Boolean): Int

    /**
     * Marks the contact verified in person, only while [fingerprint] is still the one it's
     * pinned to; returns the rows changed (0 when the keys moved on meanwhile).
     */
    @Query("UPDATE contacts SET verifiedInPerson = 1 WHERE userId = :userId AND keyFingerprint = :fingerprint")
    suspend fun markVerifiedInPerson(userId: String, fingerprint: String): Int

    /** Like [markVerifiedInPerson], for a code compared in a call. */
    @Query("UPDATE contacts SET verifiedByCall = 1 WHERE userId = :userId AND keyFingerprint = :fingerprint")
    suspend fun markVerifiedByCall(userId: String, fingerprint: String): Int

    /** Their session is post-quantum. A targeted UPDATE: rewriting the row brought back a contact removed meanwhile. */
    @Query("UPDATE contacts SET pqcEstablished = 1 WHERE userId = :userId AND pqcEstablished = 0")
    suspend fun setPqcEstablished(userId: String)

    @Query("UPDATE contacts SET inPersonWarned = 1 WHERE userId = :userId")
    suspend fun setInPersonWarned(userId: String): Int

    @Query("DELETE FROM contacts WHERE userId = :userId")
    suspend fun delete(userId: String)

    @Query("DELETE FROM contacts")
    suspend fun deleteAll()
}

/** [ContactDao.takeUpKeys]. The prekeys' date belongs to the old keys: whoever stole those may have dated a set ahead. */
internal const val TAKE_UP_KEYS =
    "UPDATE contacts SET publicIdentityKey = :identityKey, publicSigningKey = :signingKey, pqcSigningKey = :pqcSigningKey, " +
        "keyFingerprint = :fingerprint, endorsedBy = :endorsedBy, prekeysCreated = 0 " +
        "WHERE userId = :userId AND keyFingerprint IS :oldFingerprint"
