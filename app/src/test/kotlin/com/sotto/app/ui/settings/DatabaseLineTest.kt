package com.sotto.app.ui.settings

import com.sotto.app.R
import com.sotto.app.data.local.DatabaseOpening
import com.sotto.app.ui.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Test

/** The database line of Settings > Diagnostics. */
class DatabaseLineTest {
    @Test
    fun `a start with the known key says how quick it was`() {
        assertEquals(UiText.res(R.string.diag_test_ms, 12L), databaseLine(DatabaseOpening(12, withKnownKey = true)).value)
    }

    @Test
    fun `a start that derived the key says so, and that the next one is quicker`() {
        assertEquals(
            UiText.res(R.string.diag_database_derived, 2184L),
            databaseLine(DatabaseOpening(2184, withKnownKey = false)).value,
        )
    }

    @Test
    fun `before the database has opened there is nothing to say`() {
        assertEquals(UiText.res(R.string.diag_none), databaseLine(null).value)
        assertEquals(UiText.res(R.string.diag_database), databaseLine(null).label)
    }
}
