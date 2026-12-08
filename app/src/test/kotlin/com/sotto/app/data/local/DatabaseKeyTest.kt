package com.sotto.app.data.local

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Properties

/**
 * SQLCipher derives the database's key from Sotto's passphrase again for every connection it
 * opens, a second each on a Galaxy Note 9. Handed the key itself it derives nothing.
 *
 * Against the first pages of two databases SQLCipher itself made (sqlcipher-pages.properties):
 * one by the library Sotto ships, on a phone, and one by a newer SQLCipher on a computer.
 */
class DatabaseKeyTest {
    @get:Rule val folder = TemporaryFolder()

    private val fixture = Properties().apply {
        // Read by path (the build's packaging rules keep .properties off the test classpath).
        val tried = listOf("src/test/resources/sqlcipher-pages.properties", "app/src/test/resources/sqlcipher-pages.properties")
        val file = tried.map(::File).firstOrNull { it.exists() }
            ?: error("sqlcipher-pages.properties not found (tried $tried from ${File(".").absolutePath})")
        file.inputStream().use { load(it) }
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun bytes(name: String) = hex(fixture.getProperty(name))

    /** What Sotto hands SQLCipher today: the 64 hex characters, as text. */
    private val passphrase = fixture.getProperty("passphrase").toByteArray()
    private val androidPage = bytes("android.page")
    private val androidKey = bytes("android.key")
    private val desktopPage = bytes("desktop.page")
    private val desktopKey = bytes("desktop.key")

    @Test
    fun `a database whose key is known is opened with the key itself, so no connection derives it again`() {
        for ((page, key) in listOf(androidPage to androidKey, desktopPage to desktopKey)) {
            val forSqlCipher = DatabaseKey.forOpening(page, key)
            // SQLCipher takes x'…' with the key's 64 hex digits and the salt's 32 as they are;
            // anything else is a passphrase to it, derived 256,000 rounds for every connection.
            val salt = page.copyOfRange(0, 16)
            val expected = "x'" + key.joinToString("") { "%02x".format(it) } + salt.joinToString("") { "%02x".format(it) } + "'"
            assertEquals(expected, forSqlCipher?.toString(Charsets.US_ASCII))
        }
    }

    @Test
    fun `a key that isn't this file's is never handed to SQLCipher`() {
        // The database was started over since (another salt, another key): SQLCipher would
        // answer "file is not a database", which for the passphrase means the file is lost.
        assertNull(DatabaseKey.forOpening(androidPage, desktopKey))
        assertNull(DatabaseKey.forOpening(desktopPage, androidKey))
        assertNull(DatabaseKey.forOpening(androidPage, androidKey.copyOf().also { it[0] = (it[0] + 1).toByte() }))
        // Nothing learnt yet, or no file to tell by (a new install).
        assertNull(DatabaseKey.forOpening(androidPage, null))
        assertNull(DatabaseKey.forOpening(null, androidKey))
    }

    @Test
    fun `the key learnt from the passphrase and the file's salt is the one SQLCipher derived`() {
        assertArrayEquals(androidKey, DatabaseKey.learn(androidPage, passphrase))
        assertArrayEquals(desktopKey, DatabaseKey.learn(desktopPage, passphrase))
    }

    @Test
    fun `nothing is learnt from a passphrase that isn't this file's`() {
        val other = passphrase.copyOf().also { it[5] = 'f'.code.toByte() }
        assertNull(DatabaseKey.learn(androidPage, other))
        assertNull(DatabaseKey.learn(androidPage, ByteArray(0)))
        assertNull(DatabaseKey.learn(androidPage.copyOf(100), passphrase))
    }

    @Test
    fun `a first page read while it was being rewritten is looked at again before the key is given up`() {
        // Half old, half new: what a read can get while SQLCipher writes the page.
        val torn = androidPage.copyOf().also { it[2000] = (it[2000] + 1).toByte() }
        assertNull(DatabaseKey.learn(torn, passphrase))
        assertArrayEquals(androidKey, DatabaseKey.learn(torn, passphrase) { androidPage })
        // The second look must be at the same file, whole.
        assertNull(DatabaseKey.learn(torn, passphrase) { desktopPage })
        assertNull(DatabaseKey.learn(torn, passphrase) { torn })
        assertNull(DatabaseKey.learn(torn, passphrase) { androidPage.copyOf(100) })
    }

    @Test
    fun `failed tries are counted for the file they were made on`() {
        val file = "85:" + DatabaseKey.saltOf(androidPage)
        assertEquals(0, DatabaseKey.failedTries(null, file))
        val once = DatabaseKey.failureNote(file, 1)
        assertEquals(1, DatabaseKey.failedTries(once, file))
        assertEquals(3, DatabaseKey.failedTries(DatabaseKey.failureNote(file, 3), file))
        // Another database (it was started over), or another version of Sotto: counted anew.
        assertEquals(0, DatabaseKey.failedTries(once, "85:" + DatabaseKey.saltOf(desktopPage)))
        assertEquals(0, DatabaseKey.failedTries(once, "86:" + DatabaseKey.saltOf(androidPage)))
        // A note nobody can read counts for nothing.
        assertEquals(0, DatabaseKey.failedTries("$file|many", file))
        assertEquals(0, DatabaseKey.failedTries("", file))
    }

    @Test
    fun `a file is named by its salt`() {
        assertEquals(fixture.getProperty("android.page").take(32), DatabaseKey.saltOf(androidPage))
        assertEquals(fixture.getProperty("desktop.page").take(32), DatabaseKey.saltOf(desktopPage))
    }

    @Test
    fun `a page tells its own database's key from any other`() {
        assertTrue(DatabaseKey.isKeyOf(androidPage, androidKey))
        assertTrue(DatabaseKey.isKeyOf(desktopPage, desktopKey))
        assertFalse(DatabaseKey.isKeyOf(androidPage, desktopKey))
        assertFalse(DatabaseKey.isKeyOf(androidPage, ByteArray(32)))
        assertFalse(DatabaseKey.isKeyOf(androidPage, androidKey.copyOf(31)))
        // A page that changed in any place: its salt, its content, its check.
        for (at in listOf(0, 15, 16, 2000, 4031, 4032, 4095)) {
            val changed = androidPage.copyOf().also { it[at] = (it[at] + 1).toByte() }
            assertFalse("byte $at", DatabaseKey.isKeyOf(changed, androidKey))
        }
        // Not a SQLCipher page at all: zeros, a plain SQLite file's start, a piece of a page.
        assertFalse(DatabaseKey.isKeyOf(ByteArray(4096), androidKey))
        assertFalse(DatabaseKey.isKeyOf("SQLite format 3\u0000".toByteArray().copyOf(4096), androidKey))
        assertFalse(DatabaseKey.isKeyOf(androidPage.copyOf(4095), androidKey))
    }

    @Test
    fun `the first page is read only from a file that has one`() {
        assertNull(DatabaseKey.firstPage(File(folder.root, "missing.db")))
        assertNull(DatabaseKey.firstPage(folder.newFile("empty.db")))
        assertNull(DatabaseKey.firstPage(folder.newFile("short.db").also { it.writeBytes(androidPage.copyOf(4095)) }))
        assertNull(DatabaseKey.firstPage(folder.newFolder("a-folder.db")))
        val twoPages = folder.newFile("sotto.db").also { it.writeBytes(androidPage + desktopPage) }
        assertArrayEquals(androidPage, DatabaseKey.firstPage(twoPages))
    }
}
