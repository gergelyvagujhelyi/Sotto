package com.sotto.app.data.media

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class MediaStoreSweepTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun file(name: String, ageHours: Long) {
        File(File(folder.root, "media").apply { mkdirs() }, name).apply {
            writeText("x")
            setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(ageHours))
        }
    }

    private fun leftAfterSweep(vararg keep: String, gone: Set<String> = emptySet()): Set<String> = runBlocking {
        val context = mockk<Context> { every { filesDir } returns folder.root }
        MediaStore(context).sweep(keep.toSet(), gone)
        File(folder.root, "media").list().orEmpty().toSet()
    }

    @Test
    fun `the part of a file that stopped coming is kept for its download, as long as the store may have it`() {
        file("a.tmp", ageHours = 10)
        file("b-hd.tmp", ageHours = 24 * 29)
        file("c.tmp", ageHours = 24 * 31)
        assertEquals(setOf("a.tmp", "b-hd.tmp"), leftAfterSweep("a", "b", "c"))
    }

    @Test
    fun `the part of a file that can't be had any more goes, the photo it belongs to stays`() {
        file("a.tmp", ageHours = 7)
        file("b-hd.tmp", ageHours = 7)
        file("b", ageHours = 7)
        assertEquals(setOf("b"), leftAfterSweep("a", "b", gone = setOf("a", "b")))
    }

    @Test
    fun `an old part nobody waits for goes`() {
        file("gone.tmp", ageHours = 7) // its message was deleted
        file("whole.tmp", ageHours = 7) // the file is here in full
        file("whole", ageHours = 7)
        file("new.tmp", ageHours = 1) // being written, perhaps before its message is stored
        assertEquals(setOf("whole", "new.tmp"), leftAfterSweep("whole"))
    }
}
