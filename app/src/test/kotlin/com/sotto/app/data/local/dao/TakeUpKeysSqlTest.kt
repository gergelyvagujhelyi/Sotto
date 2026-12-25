package com.sotto.app.data.local.dao

import org.junit.Assert.assertEquals
import org.junit.Test

/** [TAKE_UP_KEYS] on the app's own schema. */
class TakeUpKeysSqlTest {
    private fun ScratchDb.takeUp(old: String?) = run(
        TAKE_UP_KEYS, "userId" to "bob", "oldFingerprint" to old, "identityKey" to byteArrayOf(1), "signingKey" to byteArrayOf(2),
        "pqcSigningKey" to byteArrayOf(3), "fingerprint" to "new", "endorsedBy" to "old",
    )

    @Test
    fun `new keys replace only the keys, and only the ones that endorsed them`() = ScratchDb().use { db ->
        db.insert("contacts", "userId" to "bob", "keyFingerprint" to "old", "nickname" to "Bosse", "publishesPrekeys" to 1, "prekeysCreated" to 9)
        db.insert("contacts", "userId" to "eva", "keyFingerprint" to "old")
        assertEquals(0, db.takeUp("other"))
        assertEquals(0, db.takeUp(null))
        assertEquals(1, db.takeUp("old"))
        assertEquals(
            listOf(listOf<Any?>("bob", "new", "old", "Bosse", 1L, 0L, "010203"), listOf<Any?>("eva", "old", "", null, 0L, 0L, "")),
            db.query(
                "SELECT userId, keyFingerprint, endorsedBy, nickname, publishesPrekeys, prekeysCreated, " +
                    "hex(publicIdentityKey) || hex(publicSigningKey) || hex(pqcSigningKey) FROM contacts ORDER BY userId",
            ),
        )
    }

    /** Saved before fingerprints were. */
    @Test
    fun `a contact without a fingerprint can take up new keys too`() = ScratchDb().use { db ->
        db.insert("contacts", "userId" to "bob")
        assertEquals(1, db.takeUp(null))
    }
}
