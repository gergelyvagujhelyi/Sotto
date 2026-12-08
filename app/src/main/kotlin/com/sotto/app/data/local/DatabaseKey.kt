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
 * Note 9 one derivation takes 1.05 s when the app starts in the background: the database took
 * 2.2 s to open at every start (on the main thread), and each thread that then needed a
 * connection of its own waited another 1.05 s. A call that a push announced rang that much later.
 *
 * Handed the derived key itself, as `x'<key><salt>'`, SQLCipher derives nothing: the database
 * opens in about 0.1 s. It is the same key, so the file isn't touched, and a Sotto from before
 * this still opens it with the passphrase. The passphrase is 32 random bytes, so the derivation
 * never made the database safer: it only cost time.
 *
 * Sotto learns the key once, in the background ([learn]: the same derivation in Kotlin takes
 * seconds, too long for a start), remembers it beside the passphrase, and uses it from the next
 * start on, each time only after the file's first page has confirmed it ([isKeyOf]).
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

    private const val HEX = "0123456789abcdef"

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
     * The salt of the database whose first page is [page], as hex. Not secret (it is the file's
     * first 16 bytes), and a database that is started over gets another: it names the file as
     * it is now.
     */
    fun saltOf(page: ByteArray): String = buildString(2 * SALT_SIZE) {
        for (i in 0 until SALT_SIZE) {
            val b = page[i].toInt() and 0xff
            append(HEX[b ushr 4]).append(HEX[b and 0x0f])
        }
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
        val hmacKey = pbkdf2(key, hmacSalt, HMAC_KEY_ROUNDS)
        val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(hmacKey, HMAC)) }
        hmacKey.fill(0)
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
    fun forOpening(page: ByteArray?, known: ByteArray?): ByteArray? {
        if (page == null || known == null || !isKeyOf(page, known)) return null
        // x'<64 hex digits of the key><32 of the salt>', written straight into the bytes
        // SQLCipher gets, without one more String of the key (the key store's own, made when
        // the key was read, is one already, and a String can't be wiped).
        val out = ByteArray(3 + 2 * (KEY_SIZE + SALT_SIZE))
        out[0] = 'x'.code.toByte()
        out[1] = '\''.code.toByte()
        var at = 2
        for (i in 0 until KEY_SIZE + SALT_SIZE) {
            val b = (if (i < KEY_SIZE) known[i] else page[i - KEY_SIZE]).toInt() and 0xff
            out[at++] = HEX[b ushr 4].code.toByte()
            out[at++] = HEX[b and 0x0f].code.toByte()
        }
        out[at] = '\''.code.toByte()
        return out
    }

    /**
     * The key SQLCipher derives from [passphrase] for the database whose first page is [page];
     * null when the page says it isn't its key (not this database's passphrase, or a file
     * SQLCipher's defaults didn't make). Slow: seconds on a phone.
     *
     * [readAgain]: the first page as it is after the derivation. A page read while SQLCipher
     * was rewriting it (the database is open and in use meanwhile) can be half old, half new,
     * and confirms nothing: the key is then checked against this second look before the
     * seconds it took are thrown away.
     */
    fun learn(page: ByteArray, passphrase: ByteArray, readAgain: () -> ByteArray? = { null }): ByteArray? {
        if (page.size != PAGE_SIZE || passphrase.isEmpty()) return null
        val key = pbkdf2(passphrase, page.copyOfRange(0, SALT_SIZE), KEY_ROUNDS)
        if (isKeyOf(page, key)) return key
        val again = readAgain()
        // Still the same file (its salt), read whole this time.
        if (again != null && again.size == PAGE_SIZE && saltOf(again) == saltOf(page) && isKeyOf(again, key)) return key
        key.fill(0)
        return null
    }

    /**
     * How many tries to learn or use the key of [file] (a database as [saltOf] and the app's
     * version name it) have failed, by the [note] kept of them ([failureNote]); 0 for no note,
     * or one about another file.
     */
    fun failedTries(note: String?, file: String): Int =
        note?.takeIf { it.substringBeforeLast('|') == file }?.substringAfterLast('|')?.toIntOrNull() ?: 0

    /** The note that [tries] tries have failed for [file]. */
    fun failureNote(file: String, tries: Int): String = "$file|$tries"

    /** The first [KEY_SIZE] bytes of PBKDF2-HMAC-SHA512 (one block: it gives 64). */
    private fun pbkdf2(password: ByteArray, salt: ByteArray, rounds: Int): ByteArray {
        val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(password, HMAC)) }
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        var u = mac.doFinal()
        val out = u.copyOf()
        repeat(rounds - 1) {
            val next = mac.doFinal(u)
            u.fill(0)
            u = next
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        // Nothing of the key stays behind but what is returned.
        val key = out.copyOf(KEY_SIZE)
        out.fill(0)
        u.fill(0)
        return key
    }
}

/**
 * How the database opened at a start of the app: how long that took, and whether SQLCipher got
 * the database's key itself ([withKnownKey]) or derived it from the passphrase.
 */
data class DatabaseOpening(val millis: Long, val withKnownKey: Boolean)
