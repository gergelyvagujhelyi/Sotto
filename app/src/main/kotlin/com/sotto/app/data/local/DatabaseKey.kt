package com.sotto.app.data.local

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The key of Sotto's SQLCipher database, known without making SQLCipher derive it.
 *
 * Sotto hands SQLCipher a passphrase (64 hex characters, KeyManager.getDatabaseKey). From a
 * passphrase SQLCipher derives the real key with 256,000 rounds of PBKDF2-HMAC-SHA512, salted
 * with the file's first 16 bytes, and it does that for every connection it opens. On a Galaxy
 * Note 9 one derivation takes 1.05 s: the database took 2.2 s to open at every start of the app
 * (two connections, on the main thread), and each thread that then needed a connection of its
 * own waited another 1.05 s. A call that a push announced rang that much later.
 *
 * Handed the derived key itself, as `x'<key><salt>'`, SQLCipher derives nothing: the same open
 * takes 12 ms. It is the same key, so the file isn't touched, and a Sotto from before this still
 * opens it with the passphrase. The passphrase is 32 random bytes, so the derivation never made
 * the database safer: it only cost time.
 *
 * Sotto learns the key once, in the background ([learn]: the same derivation in Kotlin takes 6 s
 * on that phone, too long for a start), remembers it beside the passphrase, and uses it from the
 * next start on, each time only after the file's first page has confirmed it ([isKeyOf]).
 */
internal object DatabaseKey {
    /** SQLCipher 4's page size, and the sizes of the salt at the start of the file and of the key. */
    const val PAGE_SIZE = 4096
    const val SALT_SIZE = 16
    const val KEY_SIZE = 32

    /** Each page ends with its HMAC-SHA512, after its IV. */
    private const val HMAC_SIZE = 64
    private const val HMAC = "HmacSHA512"

    /** SQLCipher 4's rounds of PBKDF2 for a passphrase, and for the HMAC key it makes from the key. */
    private const val KEY_ROUNDS = 256_000
    private const val HMAC_KEY_ROUNDS = 2

    /**
     * The first page of the database [file], or null when it has none to read (no file yet, one
     * that was never written to, a file that can't be read).
     */
    fun firstPage(file: File): ByteArray? = try {
        if (file.length() < PAGE_SIZE) {
            null
        } else {
            file.inputStream().use { input ->
                val page = ByteArray(PAGE_SIZE)
                var read = 0
                while (read < PAGE_SIZE) {
                    val n = input.read(page, read, PAGE_SIZE - read)
                    if (n < 0) break
                    read += n
                }
                page.takeIf { read == PAGE_SIZE }
            }
        }
    } catch (_: IOException) {
        null
    }

    /**
     * Whether [key] is the key of the database whose first page is [page]. The page says so
     * itself: it ends with an HMAC that SQLCipher made with a key derived from the database's
     * key and salt, and SQLCipher refuses a file ("file is not a database") when it doesn't match.
     *
     * A page is the salt (16 bytes; on later pages they are encrypted like the rest), the
     * encrypted content, a 16-byte IV, and the HMAC-SHA512 of content and IV followed by the
     * page's number as four bytes, lowest first.
     */
    fun isKeyOf(page: ByteArray, key: ByteArray): Boolean {
        if (page.size != PAGE_SIZE || key.size != KEY_SIZE) return false
        val hmacSalt = ByteArray(SALT_SIZE) { (page[it].toInt() xor 0x3a).toByte() }
        val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(pbkdf2(key, hmacSalt, HMAC_KEY_ROUNDS), HMAC)) }
        mac.update(page, SALT_SIZE, PAGE_SIZE - HMAC_SIZE - SALT_SIZE)
        mac.update(byteArrayOf(1, 0, 0, 0))
        return MessageDigest.isEqual(mac.doFinal(), page.copyOfRange(PAGE_SIZE - HMAC_SIZE, PAGE_SIZE))
    }

    /**
     * What to hand SQLCipher in place of the passphrase for the database whose first page is
     * [page]: its key and salt in the form SQLCipher takes as they are, when [known] is that
     * file's key. Null when it isn't, or there is nothing to tell by: then the passphrase it is.
     *
     * [known] is checked against the page every time: a key of another file (the database was
     * started over since) handed to SQLCipher would get "file is not a database" back, which
     * for the passphrase means the file is lost.
     */
    @Suppress("UNUSED_PARAMETER")
    fun forOpening(page: ByteArray?, known: ByteArray?): ByteArray? {
        // Not yet: as it has been, SQLCipher gets the passphrase for every database, and
        // derives the key from it for every connection (DatabaseKeyTest says what is wanted).
        return null
    }

    /**
     * The key SQLCipher derives from [passphrase] for the database whose first page is [page];
     * null when the page says it isn't its key (not this database's passphrase, or a file
     * SQLCipher's defaults didn't make). Slow: seconds on a phone.
     */
    fun learn(page: ByteArray, passphrase: ByteArray): ByteArray? {
        if (page.size != PAGE_SIZE || passphrase.isEmpty()) return null
        return pbkdf2(passphrase, page.copyOfRange(0, SALT_SIZE), KEY_ROUNDS).takeIf { isKeyOf(page, it) }
    }

    /** The first [KEY_SIZE] bytes of PBKDF2-HMAC-SHA512 (one block: it gives 64). */
    private fun pbkdf2(password: ByteArray, salt: ByteArray, rounds: Int): ByteArray {
        val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(password, HMAC)) }
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        var u = mac.doFinal()
        val out = u.copyOf()
        repeat(rounds - 1) {
            u = mac.doFinal(u)
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        return out.copyOf(KEY_SIZE)
    }
}
