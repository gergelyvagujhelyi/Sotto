package com.sotto.app.data.repository

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Contacts who should get the user's name but can't yet, as their Sotto is too old for a new chat
 * (PrekeysMissingException). Kept on the phone: they may update days later.
 */
@Singleton
class OwedNames private constructor(private val prefsSource: () -> SharedPreferences) {

    @Inject
    constructor(@ApplicationContext context: Context) :
        this({ context.getSharedPreferences("owed_names", Context.MODE_PRIVATE) })

    private val prefs by lazy { prefsSource() }

    fun all(): Set<String> = prefs.all.keys.toSet()

    fun add(contactId: String) = prefs.edit(commit = true) { putBoolean(contactId, true) }

    fun remove(contactId: String) {
        if (prefs.contains(contactId)) prefs.edit(commit = true) { remove(contactId) }
    }

    /** Wipe local data: they name contacts, outside the encrypted database. */
    fun clearAll() = prefs.edit(commit = true) { clear() }

    companion object {
        internal fun over(prefs: SharedPreferences) = OwedNames { prefs }
    }
}
