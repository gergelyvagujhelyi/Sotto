package com.sotto.app.di

import android.util.Log
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class DatabaseModuleTest {
    // Named like Android's and SQLCipher's corruption error, which the stubbed android.jar
    // can't create in a JVM test.
    private class SQLiteDatabaseCorruptException(message: String) : RuntimeException(message)

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.e(any(), any(), any()) } returns 0
    }

    @After
    fun tearDown() = unmockkStatic(Log::class)

    private val knownKey = "x'key'".toByteArray()
    private val passphrase = "passphrase".toByteArray()
    private fun notThisFile() = RuntimeException("file is not a database (code 26 SQLITE_NOTADB)")

    /** What [DatabaseModule.openDatabase] did: the keys it tried, in order, and what else it called. */
    private class Opening(private val answers: Map<String, () -> String>) {
        val tried = mutableListOf<String>()
        var forgot = 0
        var startedOver = 0

        fun run(known: ByteArray?, passphrase: ByteArray): String = DatabaseModule.openDatabase(
            known = known,
            passphrase = passphrase,
            open = { key ->
                val name = key.toString(Charsets.US_ASCII)
                tried += name
                answers.getValue(name)()
            },
            forget = { forgot++ },
            startOver = {
                startedOver++
                "an empty database"
            },
        )
    }

    @Test
    fun `a database whose key is known opens with it, and the passphrase is never tried`() {
        val opening = Opening(mapOf("x'key'" to { "the database" }, "passphrase" to { "the database, slowly" }))
        assertEquals("the database", opening.run(knownKey, passphrase))
        assertEquals(listOf("x'key'"), opening.tried)
        assertEquals(0, opening.forgot)
        assertEquals(0, opening.startedOver)
    }

    @Test
    fun `a known key that is refused costs no chats, the passphrase opens the database`() {
        val opening = Opening(mapOf("x'key'" to { throw notThisFile() }, "passphrase" to { "the database" }))
        assertEquals("the database", opening.run(knownKey, passphrase))
        assertEquals(listOf("x'key'", "passphrase"), opening.tried)
        assertEquals(1, opening.forgot)
        assertEquals(0, opening.startedOver)
    }

    @Test
    fun `a migration that fails under the known key keeps every chat and isn't run again`() {
        val failed = IllegalStateException("A migration from 20 to 21 was required but not found.")
        val opening = Opening(mapOf("x'key'" to { throw failed }, "passphrase" to { "the database" }))
        assertSame(failed, assertThrows(IllegalStateException::class.java) { opening.run(knownKey, passphrase) })
        assertEquals(listOf("x'key'"), opening.tried)
        assertEquals(0, opening.forgot)
        assertEquals(0, opening.startedOver)
    }

    @Test
    fun `only a file that the passphrase doesn't open either is started over`() {
        val opening = Opening(mapOf("x'key'" to { throw notThisFile() }, "passphrase" to { throw notThisFile() }))
        assertEquals("an empty database", opening.run(knownKey, passphrase))
        assertEquals(listOf("x'key'", "passphrase"), opening.tried)
        assertEquals(1, opening.startedOver)
    }

    @Test
    fun `without a known key the passphrase opens the database, as before`() {
        val fine = Opening(mapOf("passphrase" to { "the database" }))
        assertEquals("the database", fine.run(null, passphrase))
        assertEquals(listOf("passphrase"), fine.tried)
        assertEquals(0, fine.forgot)

        val unreadable = Opening(mapOf("passphrase" to { throw notThisFile() }))
        assertEquals("an empty database", unreadable.run(null, passphrase))
        assertEquals(1, unreadable.startedOver)

        val full = RuntimeException("database or disk is full (code 13 SQLITE_FULL)")
        val kept = Opening(mapOf("passphrase" to { throw full }))
        assertSame(full, assertThrows(RuntimeException::class.java) { kept.run(null, passphrase) })
        assertEquals(0, kept.startedOver)
    }

    @Test
    fun `a key that doesn't match, or a corrupt file, starts over`() {
        assertTrue(DatabaseModule.isUnreadableDatabase(RuntimeException("file is not a database (code 26 SQLITE_NOTADB)")))
        assertTrue(
            DatabaseModule.isUnreadableDatabase(
                IllegalStateException("open failed", SQLiteDatabaseCorruptException("database disk image is malformed")),
            ),
        )
    }

    @Test
    fun `a migration that failed or is missing keeps every chat`() {
        assertFalse(DatabaseModule.isUnreadableDatabase(IllegalStateException("A migration from 10 to 11 was required but not found.")))
        assertFalse(DatabaseModule.isUnreadableDatabase(IllegalStateException("Migration didn't properly handle: messages")))
        assertFalse(DatabaseModule.isUnreadableDatabase(RuntimeException("duplicate column name: nickname (code 1 SQLITE_ERROR)")))
    }

    @Test
    fun `an error nobody recognises keeps every chat`() {
        assertFalse(DatabaseModule.isUnreadableDatabase(RuntimeException("something unexpected")))
        assertFalse(DatabaseModule.isUnreadableDatabase(IllegalStateException()))
    }

    @Test
    fun `migrations lead from every schema version to the newest, one step at a time`() {
        val schemas = File("schemas/com.sotto.app.data.local.AppDatabase")
        val newest = schemas.listFiles().orEmpty().mapNotNull { it.nameWithoutExtension.toIntOrNull() }.max()
        val steps = DatabaseModule.MIGRATIONS.map { it.startVersion to it.endVersion }.sortedBy { it.first }
        assertEquals((1 until newest).map { it to it + 1 }, steps)
    }
}
