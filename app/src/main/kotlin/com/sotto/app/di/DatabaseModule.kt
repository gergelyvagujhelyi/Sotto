package com.sotto.app.di

import android.content.Context
import android.util.Log
import androidx.room.Room
import com.sotto.app.BuildConfig
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.sotto.app.crypto.KeyManager
import com.sotto.app.data.local.AppDatabase
import com.sotto.app.data.local.DatabaseKey
import com.sotto.app.data.local.DatabaseOpening
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    private const val DB_NAME = "sotto.db"

    @Provides
    @Singleton
    fun provideDatabase(
        @ApplicationContext context: Context,
        keyManager: KeyManager,
    ): AppDatabase {
        val dbKey = keyManager.getDatabaseKey()
        val passphrase = dbKey.joinToString("") { "%02x".format(it) }.toByteArray()
        dbKey.fill(0)

        // NOTE: do NOT zeroize `passphrase` (or the key handed over in its place) —
        // SupportOpenHelperFactory stores a reference (not a copy) and reuses it every time
        // Room opens a new SQLite connection (e.g. for concurrent queries on different threads).
        // Zeroizing it causes "file is not a database" crashes on later queries.
        // The raw key material (`dbKey`) is already zeroized above.
        fun open(key: ByteArray): AppDatabase = buildDatabase(context, SupportOpenHelperFactory(key)).also {
            // Force open to detect SQLCipher errors early
            it.openHelper.writableDatabase
        }

        // The database's key itself, once Sotto has learnt it and the file's first page
        // confirms it: SQLCipher then derives nothing, where from the passphrase it derives the
        // key again for every connection (a second each on a Note 9: see DatabaseKey).
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val page = DatabaseKey.firstPage(context.getDatabasePath(DB_NAME))
        val learnt = keyManager.getDatabaseDerivedKey()
        val known = DatabaseKey.forOpening(page, learnt)
        learnt?.fill(0)
        var withKnownKey = known != null
        val database = openDatabase(
            known = known,
            passphrase = passphrase,
            open = ::open,
            forget = {
                // Whatever this does, the passphrase opens the database: never in its way.
                runCatching {
                    if (withKnownKey && page != null) {
                        // Refused although the file's first page confirmed it: learning it
                        // again would give the same key. Counted, so that it stops.
                        noteFailedTry(keyManager, page)
                    } else {
                        keyManager.forgetDatabaseDerivedKey()
                    }
                }
                withKnownKey = false
            },
            startOver = {
                context.deleteDatabase(DB_NAME)
                databaseWasReset = true
                buildDatabase(context, SupportOpenHelperFactory(passphrase))
            },
        )
        opening = DatabaseOpening(android.os.SystemClock.elapsedRealtime() - startedAt, withKnownKey)
        // Opened with the passphrase: learn the key for the next start.
        if (known == null) learnKeyInBackground(context, keyManager)
        return database
    }

    /** How the database opened at this start, for Settings > Diagnostics; null until it has. */
    @Volatile
    var opening: DatabaseOpening? = null
        private set

    /**
     * Open the database with its [known] key if there is one, otherwise (or if that is refused)
     * with the [passphrase], and only when the passphrase doesn't open the file either,
     * [startOver] with an empty one.
     *
     * - A known key that is refused as "not this file's" is never a reason to start over: the
     *   file's first page had confirmed it, so the passphrase decides, as it always has.
     *   [forget] drops the key Sotto had learnt.
     * - Any other failure keeps every chat on disk and stops here, with the known key as with
     *   the passphrase: a migration that failed or is missing (an update with the fix can still
     *   open the file), a full or locked disk (it will be readable again), or an error we don't
     *   recognise. Deleting the database would lose all chats for good.
     */
    internal fun <T> openDatabase(
        known: ByteArray?,
        passphrase: ByteArray,
        open: (key: ByteArray) -> T,
        forget: () -> Unit,
        startOver: () -> T,
    ): T {
        if (known != null) {
            try {
                return open(known)
            } catch (e: Exception) {
                if (!isUnreadableDatabase(e)) {
                    Log.e(TAG, "Database couldn't be opened; keeping it", e)
                    throw e
                }
                Log.e(TAG, "Database didn't open with its known key; trying the passphrase", e)
                forget()
            }
        }
        return try {
            open(passphrase)
        } catch (e: Exception) {
            if (!isUnreadableDatabase(e)) {
                Log.e(TAG, "Database couldn't be opened; keeping it", e)
                throw e
            }
            Log.e(TAG, "Database unreadable (key mismatch or corruption), deleting and recreating", e)
            forget()
            startOver()
        }
    }

    /**
     * Learn the database's key some seconds after a start that opened it with the passphrase
     * ([learnKeyIfUnknown]). On a thread of its own, and only [LEARN_DELAY_MS] after the start,
     * whose own work comes first (a push's call, the first screen): it takes seconds, and
     * nothing waits for it. A start that ends before it is done leaves it to the next one, or to
     * the hourly job (SyncWorker), which has the time.
     */
    private fun learnKeyInBackground(context: Context, keyManager: KeyManager) {
        Thread({
            try {
                Thread.sleep(LEARN_DELAY_MS)
                learnKeyIfUnknown(context, keyManager)
            } catch (_: InterruptedException) {
                // Nobody interrupts it; if something does, a later start learns the key.
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't learn the database's key; the passphrase stays in use", e)
            }
        }, "database-key").apply { isDaemon = true }.start()
    }

    /**
     * Whether [learnKeyIfUnknown] would have work to do: there is a database, its key isn't
     * known yet, and learning it hasn't failed [LEARN_TRIES] times. One small read.
     */
    fun keyToLearn(context: Context, keyManager: KeyManager): Boolean {
        val page = DatabaseKey.firstPage(context.getDatabasePath(DB_NAME)) ?: return false
        return worthLearning(page, keyManager)
    }

    private fun worthLearning(page: ByteArray, keyManager: KeyManager): Boolean {
        val learnt = keyManager.getDatabaseDerivedKey()
        val known = learnt != null && DatabaseKey.isKeyOf(page, learnt)
        learnt?.fill(0)
        return !known && DatabaseKey.failedTries(keyManager.getDatabaseKeyFailures(), fileName(page)) < LEARN_TRIES
    }

    /**
     * Derive the key of the database from its passphrase, as SQLCipher does, and remember it for
     * the next start (DatabaseKey.learn), unless it is known already or has failed for this file
     * [LEARN_TRIES] times. Takes seconds and returns when done; one at a time.
     *
     * A key the file's first page doesn't confirm (looked at twice: the database is in use
     * meanwhile) counts as a failed try, like a key SQLCipher refused. After [LEARN_TRIES] of
     * them this version of Sotto leaves the file to the passphrase: every try costs those
     * seconds, and the passphrase works as it always has.
     */
    fun learnKeyIfUnknown(context: Context, keyManager: KeyManager) = synchronized(learning) {
        val dbFile = context.getDatabasePath(DB_NAME)
        val page = DatabaseKey.firstPage(dbFile) ?: return@synchronized
        if (!worthLearning(page, keyManager)) return@synchronized
        // Not made here if there is none: the account was wiped a moment ago.
        val dbKey = keyManager.peekDatabaseKey() ?: return@synchronized
        val passphrase = dbKey.joinToString("") { "%02x".format(it) }
        dbKey.fill(0)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        // At background priority whoever asks (the hourly job runs on a shared thread):
        // nothing waits for this.
        val thread = android.os.Process.myTid()
        val priority = android.os.Process.getThreadPriority(thread)
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        val key = try {
            DatabaseKey.learn(page, passphrase.toByteArray()) { DatabaseKey.firstPage(dbFile) }
        } finally {
            android.os.Process.setThreadPriority(thread, priority)
        }
        if (key == null) {
            Log.w(TAG, "The database's first page doesn't confirm the derived key; the passphrase stays in use")
            noteFailedTry(keyManager, page)
            return@synchronized
        }
        val kept = keyManager.rememberDatabaseDerivedKey(passphrase, key)
        key.fill(0)
        if (!kept) {
            Log.w(TAG, "The database's key couldn't be kept; the passphrase stays in use")
        } else if (BuildConfig.DEBUG) {
            Log.i(TAG, "Learnt the database's key in ${android.os.SystemClock.elapsedRealtime() - startedAt} ms")
        }
    }

    private val learning = Any()

    /**
     * Names a database file as this version of Sotto found it (its salt: one that is started
     * over gets another), for the count of failed tries. A later version starts counting anew.
     */
    private fun fileName(page: ByteArray): String = "${BuildConfig.VERSION_CODE}:${DatabaseKey.saltOf(page)}"

    private fun noteFailedTry(keyManager: KeyManager, page: ByteArray) {
        val file = fileName(page)
        val tries = DatabaseKey.failedTries(keyManager.getDatabaseKeyFailures(), file)
        keyManager.setDatabaseKeyFailures(DatabaseKey.failureNote(file, tries + 1))
    }

    private const val TAG = "DatabaseModule"

    /** How long after the app's start the database's key is learnt: the start is over by then. */
    const val LEARN_DELAY_MS = 10_000L

    /** How many failed tries to learn or use a file's key this version of Sotto makes. */
    private const val LEARN_TRIES = 3

    /**
     * Whether [error] means the database file itself can't be read, so starting over is the
     * only way on: its key doesn't match ("file is not a database") or the file is corrupt.
     * Never for a migration that failed or is missing, or a temporary storage problem.
     */
    internal fun isUnreadableDatabase(error: Throwable): Boolean {
        if (error.isTransientStorageError()) return false
        return generateSequence(error) { it.cause }.take(8).any {
            it.javaClass.simpleName == "SQLiteDatabaseCorruptException" ||
                it.message.orEmpty().contains("file is not a database", ignoreCase = true)
        }
    }

    private fun Throwable.isTransientStorageError(): Boolean =
        generateSequence(this) { it.cause }.take(8).any {
            it is android.database.sqlite.SQLiteFullException ||
                it is android.database.sqlite.SQLiteDiskIOException ||
                it is android.database.sqlite.SQLiteDatabaseLockedException ||
                it is android.database.sqlite.SQLiteTableLockedException ||
                it is android.database.sqlite.SQLiteCantOpenDatabaseException ||
                it is android.database.sqlite.SQLiteOutOfMemoryException ||
                it is android.database.sqlite.SQLiteReadOnlyDatabaseException ||
                it is android.database.sqlite.SQLiteAccessPermException ||
                it is OutOfMemoryError
        }

    /** Set to true when the DB had to be deleted due to encryption key mismatch. */
    @Volatile
    var databaseWasReset: Boolean = false
        private set

    /** v1→v2: add pqcEstablished and signatureRequired columns to contacts. */
    private val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN pqcEstablished INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE contacts ADD COLUMN signatureRequired INTEGER NOT NULL DEFAULT 1")
        }
    }

    /** v2→v3: add isApproved column to conversations for message requests. */
    private val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE conversations ADD COLUMN isApproved INTEGER NOT NULL DEFAULT 1")
        }
    }

    /** v3→v4: add needsSessionReset column to conversations for key rotation flow. */
    private val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE conversations ADD COLUMN needsSessionReset INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** v4→v5: add peerDeleted column to conversations for account deletion flow. */
    private val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE conversations ADD COLUMN peerDeleted INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** v6→v7: add pqcSigningKey column to contacts for ML-DSA-65 post-quantum authentication. */
    private val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            val cursor = db.query("PRAGMA table_info(contacts)")
            var hasColumn = false
            while (cursor.moveToNext()) {
                if (cursor.getString(cursor.getColumnIndexOrThrow("name")) == "pqcSigningKey") {
                    hasColumn = true
                    break
                }
            }
            cursor.close()
            if (!hasColumn) {
                db.execSQL("ALTER TABLE contacts ADD COLUMN pqcSigningKey BLOB NOT NULL DEFAULT x''")
            }
        }
    }

    /** v7→v8: key fingerprints for contacts. */
    private val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN keyFingerprint TEXT")
        }
    }

    /** v8→v9: blocked users (messages and calls from them are dropped). */
    private val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `blocked_users` (`userId` TEXT NOT NULL, " +
                    "`displayName` TEXT NOT NULL, `blockedAt` INTEGER NOT NULL, PRIMARY KEY(`userId`))"
            )
        }
    }

    /** v9→v10: contact names (one given on this phone, one the contact chose). */
    private val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN nickname TEXT")
            db.execSQL("ALTER TABLE contacts ADD COLUMN profileName TEXT")
        }
    }

    /** v10→v11: Louder, remembered for each contact's calls. */
    private val MIGRATION_10_11 = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN louderVoice INTEGER NOT NULL DEFAULT 0")
        }
    }

    private val MIGRATION_11_12 = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN replyToId TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN replyQuote TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN replyToOwn INTEGER NOT NULL DEFAULT 0")
        }
    }

    private val MIGRATION_12_13 = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN myReaction TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN theirReaction TEXT")
        }
    }

    private val MIGRATION_13_14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaKind TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaMime TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaKey BLOB")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaDurationMs INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaWidth INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaHeight INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaName TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaSize INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaState TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN attachmentId TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN hdKey BLOB")
            db.execSQL("ALTER TABLE messages ADD COLUMN thumbnail BLOB")
        }
    }

    /** v14→v15: verified in person (QR or NFC face to face), and the one-time warning before it. */
    private val MIGRATION_14_15 = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN verifiedInPerson INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE contacts ADD COLUMN inPersonWarned INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** v15→v16: verified by call (a code compared in a Sotto call; weaker than in person). */
    private val MIGRATION_15_16 = object : Migration(15, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN verifiedByCall INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * v16→v17: group chats (ADR-32). New tables only, and nullable or defaulted columns: every
     * existing conversation, message and contact stays as it was.
     */
    private val MIGRATION_16_17 = object : Migration(16, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN groupOnly INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN groupId TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN groupMessageId TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN relayId TEXT")
            for (sql in GROUP_TABLES_17) db.execSQL(sql)
        }
    }

    /** v17→v18: one-to-one unsends waiting for the relay (ADR-36), a new table only. */
    private val MIGRATION_17_18 = object : Migration(17, 18) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `pending_unsends` (`messageId` TEXT NOT NULL, `recipientId` TEXT NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`messageId`))",
            )
        }
    }

    /**
     * v18→v19: no schema change. Messages no longer keep their encrypted envelope (nothing
     * read it back), so the ones stored so far are emptied: the chat loads its whole history
     * on every change, and a photo or voice message's envelope held the photo or recording a
     * second time. The file keeps its size (SQLite reuses the freed pages); only loading gets lighter.
     */
    internal val MIGRATION_18_19 = object : Migration(18, 19) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("UPDATE messages SET encryptedBody = X'', nonce = X'' WHERE length(encryptedBody) > 0 OR length(nonce) > 0")
        }
    }

    /** v19→v20: an index for the next disappearing message (ExpirySweeper asks after every change). */
    internal val MIGRATION_19_20 = object : Migration(19, 20) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_expiresAt` ON `messages` (`expiresAt`)")
        }
    }

    /** Photos sent together share an album id (MessageMedia.album). */
    internal val MIGRATION_20_21 = object : Migration(20, 21) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `albumId` TEXT")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `albumIndex` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * Up to version 21 a received message stayed DELIVERED until its read receipt had gone out, so
     * one read without a connection wasn't marked seen, and a chat's unread messages were the last
     * to arrive not marked seen, as many as its unread count (#113). From 22 a message is marked
     * seen when it is read, and the receipt it still owes is a column of its own. So the others not
     * marked seen, older than those last ones in their chat or group, were read (or came while
     * the chat was open): they are marked seen, owing no receipt. The update can't see whether read
     * receipts are on, and none may go out for a message read while they were off; so receipts
     * that 21 would have sent at the next read for messages read offline don't go out. The counts
     * stay as they were.
     */
    internal val MIGRATION_21_22 = object : Migration(21, 22) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `receiptOwed` INTEGER NOT NULL DEFAULT 0")
            // Each chat's not-seen messages numbered from the last to arrive, once (a window
            // function: SQLCipher's SQLite has them); those past its unread count were read. They
            // become seen owing no receipt: the update can't see whether read receipts are on, and
            // none may go out for a message read while they were off. (Those read without a
            // connection while receipts were on lose their receipt, once.)
            db.execSQL(
                "UPDATE `messages` SET `state` = 'SEEN' WHERE `rowid` IN (SELECT `seq` FROM (" +
                    "SELECT `rowid` AS `seq`, `conversationId` AS `chat`, " +
                    "ROW_NUMBER() OVER (PARTITION BY `conversationId` ORDER BY `rowid` DESC) AS `place` " +
                    "FROM `messages` WHERE `isOutgoing` = 0 AND `state` = 'DELIVERED') WHERE `place` > " +
                    "MAX(COALESCE((SELECT `unreadCount` FROM `conversations` WHERE `id` = `chat`), " +
                    "(SELECT `unreadCount` FROM `groups` WHERE `id` = `chat`), 0), 0))",
            )
        }
    }

    /** Contacts' ML-KEM keys: filled in as each is looked up. */
    internal val MIGRATION_23_24 = object : Migration(23, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `contacts` ADD COLUMN `pqcEncapsulationKey` BLOB DEFAULT NULL")
        }
    }

    /**
     * Which contacts publish prekeys, and the newest seen (nobody has any yet: learned at each
     * lookup), and which keys endorsed a contact's present ones (for changes from now on).
     */
    internal val MIGRATION_22_23 = object : Migration(22, 23) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `contacts` ADD COLUMN `publishesPrekeys` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `contacts` ADD COLUMN `prekeysCreated` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `contacts` ADD COLUMN `endorsedBy` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `group_outbox` ADD COLUMN `sealedAt` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** The group tables as Room creates them at version 17 (schemas/17.json). */
    internal val GROUP_TABLES_17 = listOf(
        "CREATE TABLE IF NOT EXISTS `groups` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `adminId` TEXT NOT NULL, " +
            "`epoch` INTEGER NOT NULL, `timerMs` INTEGER NOT NULL, `status` TEXT NOT NULL, `roster` TEXT NOT NULL, " +
            "`invitedBy` TEXT, `frozen` INTEGER NOT NULL, `lastMessagePreview` TEXT, `lastMessageTimestamp` INTEGER, " +
            "`unreadCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE TABLE IF NOT EXISTS `group_members` (`groupId` TEXT NOT NULL, `userId` TEXT NOT NULL, `name` TEXT NOT NULL, " +
            "`role` TEXT NOT NULL, `status` TEXT NOT NULL, `fingerprint` TEXT NOT NULL, `vouchedTrust` TEXT NOT NULL, " +
            "`keyState` TEXT NOT NULL, PRIMARY KEY(`groupId`, `userId`))",
        "CREATE INDEX IF NOT EXISTS `index_group_members_userId` ON `group_members` (`userId`)",
        "CREATE TABLE IF NOT EXISTS `group_outbox` (`id` TEXT NOT NULL, `groupId` TEXT NOT NULL, `messageId` TEXT, " +
            "`recipientId` TEXT NOT NULL, `kind` TEXT NOT NULL, `packet` TEXT, `ciphertext` BLOB, `nonce` BLOB, " +
            "`signature` TEXT, `pqcSignature` TEXT, `relayId` TEXT NOT NULL, `state` TEXT NOT NULL, " +
            "`attempts` INTEGER NOT NULL, `lastError` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `index_group_outbox_messageId` ON `group_outbox` (`messageId`)",
        "CREATE INDEX IF NOT EXISTS `index_group_outbox_relayId` ON `group_outbox` (`relayId`)",
        "CREATE INDEX IF NOT EXISTS `index_group_outbox_state` ON `group_outbox` (`state`)",
        "CREATE INDEX IF NOT EXISTS `index_group_outbox_groupId` ON `group_outbox` (`groupId`)",
        "CREATE TABLE IF NOT EXISTS `group_reactions` (`messageId` TEXT NOT NULL, `reactorId` TEXT NOT NULL, " +
            "`emoji` TEXT NOT NULL, PRIMARY KEY(`messageId`, `reactorId`))",
        "CREATE TABLE IF NOT EXISTS `group_held` (`relayId` TEXT NOT NULL, `groupId` TEXT NOT NULL, `senderId` TEXT NOT NULL, " +
            "`senderFingerprint` TEXT NOT NULL, `packet` TEXT NOT NULL, `epoch` INTEGER NOT NULL, `receivedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`relayId`))",
        "CREATE INDEX IF NOT EXISTS `index_group_held_groupId` ON `group_held` (`groupId`)",
    )

    private val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Remove any duplicate contactId rows, keeping the one with the latest message.
            // SQLite guarantees non-aggregated columns come from the MAX() row.
            db.execSQL("""
                DELETE FROM conversations WHERE id NOT IN (
                    SELECT id FROM (
                        SELECT id, MAX(COALESCE(lastMessageTimestamp, 0))
                        FROM conversations
                        GROUP BY contactId
                    )
                )
            """.trimIndent())
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_conversations_contactId ON conversations (contactId)")
        }
    }

    private fun buildDatabase(context: Context, factory: SupportOpenHelperFactory): AppDatabase {
        return Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            DB_NAME,
        )
            .openHelperFactory(factory)
            .addMigrations(*MIGRATIONS)
            // No fallbackToDestructiveMigration(): a migration that is missing or fails
            // throws, and provideDatabase() keeps the file (see isUnreadableDatabase).
            .build()
    }

    /**
     * Every schema step, oldest first; a test checks they lead from version 1 to the newest.
     *
     * The rowid of a row in `messages` is its place in the order of arrival. A notification lists
     * a chat's unread messages in that order, and they are the last to arrive that aren't marked
     * seen, as many as the chat counts (MessageDao.getUnseenIncomingTexts): since version 22 a
     * message read without a connection is marked seen, so that only tells apart the unread ones
     * from one that came while the chat was open and wasn't marked seen. A step that rebuilds that
     * table has to copy its rows `ORDER BY rowid`, and nothing may run VACUUM, which renumbers the
     * rows of a table whose key is a text.
     */
    internal val MIGRATIONS: Array<Migration>
        get() = arrayOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
            MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12,
            MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17,
            MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22,
            MIGRATION_22_23, MIGRATION_23_24,
        )

    @Provides
    fun provideMessageDao(db: AppDatabase): MessageDao = db.messageDao()

    @Provides
    fun provideConversationDao(db: AppDatabase): ConversationDao = db.conversationDao()

    @Provides
    fun provideContactDao(db: AppDatabase): ContactDao = db.contactDao()

    @Provides
    fun provideGroupDao(db: AppDatabase): com.sotto.app.data.local.dao.GroupDao = db.groupDao()

    @Provides
    fun provideBlockedUserDao(db: AppDatabase): com.sotto.app.data.local.dao.BlockedUserDao =
        db.blockedUserDao()
}
