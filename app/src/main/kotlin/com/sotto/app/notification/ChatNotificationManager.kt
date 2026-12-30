package com.sotto.app.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import com.sotto.app.MainActivity
import com.sotto.app.R
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.domain.model.LockScreenPreviewMode
import com.sotto.app.domain.model.PrivacySettings
import com.sotto.app.domain.repository.SettingsRepository
import com.sotto.app.ui.text.resolve
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.firstOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ChatNotificationManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val messageDao: MessageDao,
) {
    /**
     * The channels in use for 1:1 and group messages; see [SoundChannelIds]. Declared before
     * init, which sets them.
     */
    @Volatile private var messagesChannel = SoundChannelIds.MESSAGES.current(emptyList())
    @Volatile private var groupsChannel = SoundChannelIds.GROUPS.current(emptyList())

    /** One chat notification is read up and posted at a time; see [NotificationTurn]. */
    private val turn = NotificationTurn()

    /**
     * When each notification was last posted (elapsedRealtime), by its id; see [justPosted].
     * Forgotten when it is cancelled or swiped away: what is gone doesn't count as just posted.
     */
    private val postedAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /**
     * The channel each 1:1 or group message notification was last posted on, with when (as in
     * [postedAt]), by its id ([deleteChannels]). Forgotten with that post.
     */
    private val postedOn = java.util.concurrent.ConcurrentHashMap<Int, Pair<String, Long>>()

    /** Posting a notification and the summary's cancel, one at a time ([cancelEmptyGroupSummary]). */
    private val summaryLock = Any()

    /** What was cancelled while the summary's cancel is put off, for its later look ([cancelEmptyGroupSummary]). Under [summaryLock]. */
    private val deferredGone = mutableListOf<ShownNotification>()

    /**
     * Looks at the summary again a moment later ([checkSummaryLater]), off the main thread: the
     * check waits for a post going on, and asks Android what it lists. Declared before init.
     */
    private val summaryCheck by lazy {
        android.os.Handler(android.os.HandlerThread("summary-check").apply { start() }.looper)
    }

    /** When Sotto last cancelled each notification (elapsedRealtime), by its id; see [showsNow]. */
    private val cancelledAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /** How many times each notification was cancelled, by its id: whether it was, during a refresh. */
    private val cancels = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    /**
     * The reaction each chat notification was last posted with (none: [Posted.reaction] null),
     * by its id, while this process runs: Android lists a notification a little after it is
     * posted, and its extras with it ([keptReaction]).
     */
    private val postedReactions = java.util.concurrent.ConcurrentHashMap<Int, Posted>()

    init {
        createNotificationChannels()
        // A summary whose put-off look was lost with the process before (it died within that
        // moment) stayed with nothing under it until the next post or cancel.
        checkSummaryLater()
    }

    /** Makes the channels, or renames them into the current language (MainActivity, after a language switch). */
    @Synchronized
    fun createNotificationChannels() {
        val manager = context.getSystemService(NotificationManager::class.java)

        // Delete legacy channel whose VISIBILITY_SECRET default caps per-notification visibility
        manager.deleteNotificationChannel(CHANNEL_MESSAGES_LEGACY)

        val existing = manager.notificationChannels.map { it.id }
        messagesChannel = SoundChannelIds.MESSAGES.current(existing)
        groupsChannel = SoundChannelIds.GROUPS.current(existing)
        // Older generations left by a sound change that stopped halfway.
        val stale = SoundChannelIds.MESSAGES.stale(existing, messagesChannel) + SoundChannelIds.GROUPS.stale(existing, groupsChannel)
        if (stale.isNotEmpty()) deleteChannels(manager, stale)

        val missedCallChannel = NotificationChannel(
            CHANNEL_MISSED_CALLS,
            context.getString(R.string.notification_channel_missed_calls),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notification_channel_missed_calls_description)
        }

        // Never used for anything; replaced by the background connection's channel.
        manager.deleteNotificationChannel(CHANNEL_SERVICE_LEGACY)
        // The background connection's permanent notification: lowest importance, so it stays
        // silent and out of the status bar.
        val backgroundConnectionChannel = NotificationChannel(
            CHANNEL_BACKGROUND_CONNECTION,
            context.getString(R.string.notification_channel_background),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = context.getString(R.string.notification_channel_background_description)
            setSound(null, null)
            setShowBadge(false)
        }

        // For a channel that already exists, Android takes only the new name and description.
        manager.createNotificationChannel(messageChannel(SoundKind.MESSAGES, messagesChannel))
        // Up to 0.7.26 group messages came on the messages channel: their own starts as the user
        // had set that one (silenced or off, say), not with Sotto's defaults.
        val groupsFrom = if (groupsChannel in existing) null else manager.getNotificationChannel(messagesChannel)
        manager.createNotificationChannel(
            messageChannel(SoundKind.GROUPS, groupsChannel).apply { groupsFrom?.let { carryOver(it, it.sound) } },
        )
        manager.createNotificationChannel(missedCallChannel)
        manager.createNotificationChannel(backgroundConnectionChannel)
    }

    /** A new channel for 1:1 or group messages, as Sotto makes it (the phone's notification sound). */
    private fun messageChannel(kind: SoundKind, id: String) = NotificationChannel(
        id,
        context.getString(if (kind == SoundKind.GROUPS) R.string.notification_channel_groups else R.string.notification_channel_messages),
        NotificationManager.IMPORTANCE_HIGH,
    ).apply {
        description = context.getString(
            if (kind == SoundKind.GROUPS) R.string.notification_channel_groups_description
            else R.string.notification_channel_messages_description,
        )
        // Leave lockscreenVisibility at default (VISIBILITY_PRIVATE) so
        // per-notification visibility set dynamically from privacy settings
        // is not capped by the channel.
    }

    private fun channelIds(kind: SoundKind) = when (kind) {
        SoundKind.GROUPS -> SoundChannelIds.GROUPS
        else -> SoundChannelIds.MESSAGES
    }

    private fun channelId(kind: SoundKind) = if (kind == SoundKind.GROUPS) groupsChannel else messagesChannel

    /**
     * The sound 1:1 or group messages make now, null for none. Read from the channel, so a
     * sound the user chose in Android's settings shows too.
     */
    fun messageSound(kind: SoundKind): android.net.Uri? =
        context.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(channelId(kind))
            ?.sound

    /**
     * Give 1:1 or group messages the sound [uri] (null: none). Android doesn't let an app change
     * a channel's sound, so this makes the channel anew (see [SoundChannelIds]) with whatever
     * else the user set on the old one, and deletes the old one. Its notifications go with it.
     */
    @Synchronized
    fun setMessageSound(kind: SoundKind, uri: android.net.Uri?) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val ids = channelIds(kind)
        val oldId = channelId(kind)
        val old = manager.getNotificationChannel(oldId)
        // The sound it has already: a new channel would only drop the notifications showing.
        if (old != null && old.sound == uri) return
        val newId = ids.next(oldId)
        val replacement = messageChannel(kind, newId).apply {
            if (old != null) carryOver(old, uri) else setSound(uri, android.app.Notification.AUDIO_ATTRIBUTES_DEFAULT)
        }
        manager.createNotificationChannel(replacement)
        if (kind == SoundKind.GROUPS) groupsChannel = newId else messagesChannel = newId
        deleteChannels(manager, ids.stale(manager.notificationChannels.map { it.id }, keep = newId))
    }

    /**
     * Deletes the channels [ids]. Their notifications go with them, and the summary over them may
     * be all that's left: it goes then. Android still lists them for a moment after the call,
     * so they are left out by how they were listed before ([summaryStandsAlone]). One posted on
     * them a moment ago, which Android may not list yet, goes too ([postedOn]): it no longer
     * counts as just posted.
     */
    private fun deleteChannels(manager: NotificationManager, ids: List<String>) {
        val gone = shown().orEmpty().filter { it.channel in ids }
        val now = android.os.SystemClock.elapsedRealtime()
        val unlisted = postedOn.filter { (id, posted) ->
            posted.first in ids && gone.none { it.id == id } && postedAt[id] == posted.second && justPosted(posted.second, now)
        }.keys
        val goneIds = gone.map { it.id } + unlisted
        val before = goneIds.associateWith { Pair(postedAt[it], postedReactions[it]) }
        ids.forEach { manager.deleteNotificationChannel(it) }
        goneIds.forEach {
            cancelledAt[it] = android.os.SystemClock.elapsedRealtime()
            forget(it, before[it]?.first, before[it]?.second)
            // A refresh going on doesn't put it back on the new channel.
            cancels.merge(it, 1, Int::plus)
        }
        cancelEmptyGroupSummary(gone)
        // Android may list those a moment more, and they keep the summary: look again after.
        if (unlisted.isNotEmpty()) checkSummaryLater()
    }

    /**
     * What the user set on [from], on this channel not yet made, with the sound [sound].
     * "Override Do Not Disturb" stays the user's to turn on, never Sotto's; Android may also
     * drop a lock screen choice made in its settings.
     */
    private fun NotificationChannel.carryOver(from: NotificationChannel, sound: android.net.Uri?) {
        setSound(sound, from.audioAttributes ?: android.app.Notification.AUDIO_ATTRIBUTES_DEFAULT)
        importance = from.importance
        lockscreenVisibility = from.lockscreenVisibility
        setShowBadge(from.canShowBadge())
        enableVibration(from.shouldVibrate())
        vibrationPattern = from.vibrationPattern
        enableLights(from.shouldShowLights())
        lightColor = from.lightColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setAllowBubbles(from.canBubble())
    }

    suspend fun showMessageNotification(
        senderId: String,
        senderName: String,
        messageBody: String,
        conversationId: String? = null,
        /** [messageBody] is a reaction: it isn't stored, so it's listed after the unread messages. */
        isReaction: Boolean = false,
        /** Only brings the shown notification up to date (a message in it was unsent): no sound. */
        silent: Boolean = false,
        /** For a reaction: the id of the user's message it was made to ([keptReaction]). */
        reactionTo: String? = null,
    ) = turn.take { postMessageNotification(senderId, senderName, messageBody, conversationId, isReaction, silent, reactionTo = reactionTo) }

    /** [showMessageNotification], inside a turn. [latestAt]: when [messageBody] came. */
    private suspend fun postMessageNotification(
        senderId: String,
        senderName: String,
        messageBody: String,
        conversationId: String?,
        isReaction: Boolean,
        silent: Boolean,
        latestAt: Long = System.currentTimeMillis(),
        reactionTo: String? = null,
    ) {
        if (!hasNotificationPermission()) return

        val settings = settingsRepository.getPrivacySettings().firstOrNull() ?: PrivacySettings()

        // Read before the lines: a message deleted in between leaves the number too high, and the
        // notification is then found out of date ([unreadExtras]), not too low to tell.
        val unreadCount = conversationId?.let { messageDao.unreadToNotify(it) } ?: 0
        // Every message since the user last opened the chat, not only this one.
        val unread = conversationId?.let { id ->
            // An album's photos are one line, where the last of them came.
            com.sotto.app.domain.model.mergeAlbums(
                messageDao.getUnseenIncomingTexts(id, NotificationCompat.MessagingStyle.MAXIMUM_RETAINED_MESSAGES),
                indexOf = { it.albumIndex },
            ) { it.albumId }.map { parts ->
                NotifiedMessage(notifiedText(parts, { it.mediaKind }, { it.text }, { it.mediaName }), parts.maxOf { it.timestamp })
            }
        }.orEmpty()
        val content = messageNotificationContent(
            mode = settings.lockScreenPreview,
            senderName = senderName,
            unread = unread,
            unreadCount = unreadCount,
            latest = NotifiedMessage(messageBody, latestAt),
            latestIsReaction = isReaction,
        )

        val visibility = when (settings.lockScreenPreview) {
            LockScreenPreviewMode.SHOW_ALL -> NotificationCompat.VISIBILITY_PUBLIC
            LockScreenPreviewMode.SENDER_ONLY -> NotificationCompat.VISIBILITY_PUBLIC
            LockScreenPreviewMode.HIDE_BODY -> NotificationCompat.VISIBILITY_PRIVATE
            LockScreenPreviewMode.HIDE_ALL -> NotificationCompat.VISIBILITY_SECRET
        }

        val deepLinkIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (conversationId != null) {
                putExtra(EXTRA_CONVERSATION_ID, conversationId)
                putExtra(EXTRA_CONTACT_ID, senderId)
            }
        }

        val notificationId = conversationId?.let(::notificationIdOf) ?: (senderId.hashCode() and Int.MAX_VALUE)

        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            deepLinkIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(context, messagesChannel) // the channel: postOn
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(content.title)
            .setContentText(content.text.resolve(context))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(visibility)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setGroup(GROUP_CHATS)
            .setSilent(silent)
        // Only a chat's: the shade check knows notifications by their chat ([shownUnreadCounts]).
        if (conversationId != null) builder.addExtras(unreadExtras(unreadCount))
        val reaction = reactionTo?.takeIf { isReaction }?.let { keptReactionOf(messageBody, latestAt, it, senderId, senderName, settings.lockScreenPreview) }
        reaction?.let { keptReactionExtras(it)?.let(builder::addExtras) }
        if (content.messages.isNotEmpty()) {
            val sender = Person.Builder().setName(senderName).setKey(senderId).build()
            val style = NotificationCompat.MessagingStyle(Person.Builder().setName(context.getString(R.string.notification_you)).build())
            content.messages.forEach { style.addMessage(it.text, it.timestamp, sender) }
            builder.setStyle(style)
        }
        if (content.count > 1) builder.setNumber(content.count)

        // Before it is posted: a cancel from now on (the chat opened) forgets it again.
        postedReactions[notificationId] = Posted(reaction)
        postOn(SoundKind.MESSAGES, notificationId, builder)
        postGroupSummary(visibility)
    }

    /** A notification's line for one message, or for an album's photos (two or more) together. */
    private fun <T> notifiedText(parts: List<T>, kind: (T) -> String?, text: (T) -> String, name: (T) -> String?): String {
        if (parts.size > 1) {
            val caption = parts.map(text).firstOrNull { it.isNotBlank() }.orEmpty()
            return com.sotto.app.domain.model.albumPreviewUiText(parts.size, caption).resolve(context)
        }
        val one = parts.single()
        val media = com.sotto.app.domain.model.MediaKind.fromWire(kind(one))
        return com.sotto.app.domain.model.previewUiText(media, text(one), name(one).orEmpty()).resolve(context)
    }

    /**
     * A group message (or a reaction to the user's message in a group, or an invitation): the
     * group's notification, titled with the group, each line with its sender. Lock screen
     * previews follow the same setting as for 1:1 chats; there the group stands where a
     * sender would.
     */
    suspend fun showGroupNotification(
        groupId: String,
        groupTitle: String,
        senderId: String,
        senderName: String,
        messageBody: String,
        isReaction: Boolean,
        names: Map<String, String> = emptyMap(),
        /** Only brings the shown notification up to date (a message in it was unsent): no sound. */
        silent: Boolean = false,
        /** For a reaction: the id of the user's message it was made to ([keptReaction]). */
        reactionTo: String? = null,
    ) = turn.take { postGroupNotification(groupId, groupTitle, senderId, senderName, messageBody, isReaction, names, silent, reactionTo = reactionTo) }

    /** [showGroupNotification], inside a turn. [latestAt]: when [messageBody] came. */
    private suspend fun postGroupNotification(
        groupId: String,
        groupTitle: String,
        senderId: String,
        senderName: String,
        messageBody: String,
        isReaction: Boolean,
        names: Map<String, String>,
        silent: Boolean,
        latestAt: Long = System.currentTimeMillis(),
        reactionTo: String? = null,
    ) {
        if (!hasNotificationPermission()) return
        val settings = settingsRepository.getPrivacySettings().firstOrNull() ?: PrivacySettings()
        // Before the lines, as for a chat's.
        val unreadCount = messageDao.unreadToNotify(groupId)
        val unread = messageDao.getUnseenGroupTexts(groupId, NotificationCompat.MessagingStyle.MAXIMUM_RETAINED_MESSAGES)
        // An album's photos are one line, where the last of them came; one album per sender.
        val lines = com.sotto.app.domain.model.mergeAlbums(unread, indexOf = { it.albumIndex }) { row -> row.albumId?.let { "$it|${row.senderId}" } }.map { parts ->
            parts.first().senderId to
                NotifiedMessage(notifiedText(parts, { it.mediaKind }, { it.text }, { it.mediaName }), parts.maxOf { it.timestamp })
        }
        val content = messageNotificationContent(
            mode = settings.lockScreenPreview,
            senderName = groupTitle,
            unread = lines.map { it.second },
            unreadCount = unreadCount,
            latest = NotifiedMessage(messageBody, latestAt),
            latestIsReaction = isReaction,
        )
        val visibility = when (settings.lockScreenPreview) {
            LockScreenPreviewMode.SHOW_ALL, LockScreenPreviewMode.SENDER_ONLY -> NotificationCompat.VISIBILITY_PUBLIC
            LockScreenPreviewMode.HIDE_BODY -> NotificationCompat.VISIBILITY_PRIVATE
            LockScreenPreviewMode.HIDE_ALL -> NotificationCompat.VISIBILITY_SECRET
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_GROUP_ID, groupId)
        }
        val notificationId = notificationIdOf(groupId)
        val pendingIntent = PendingIntent.getActivity(
            context, notificationId, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, groupsChannel) // the channel: postOn
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(content.title)
            .setContentText(content.text.resolve(context))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(visibility)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setGroup(GROUP_CHATS)
            .setSilent(silent)
            .addExtras(unreadExtras(unreadCount))
        val reaction = reactionTo?.takeIf { isReaction }?.let { keptReactionOf(messageBody, latestAt, it, senderId, senderName, settings.lockScreenPreview) }
        reaction?.let { keptReactionExtras(it)?.let(builder::addExtras) }
        if (content.messages.isNotEmpty()) {
            val style = NotificationCompat.MessagingStyle(Person.Builder().setName(context.getString(R.string.notification_you)).build())
                .setConversationTitle(groupTitle)
                .setGroupConversation(true)
            val people = HashMap<String, Person>()
            fun person(id: String, name: String) = people.getOrPut(id) { Person.Builder().setName(name).setKey(id).build() }
            // The listed lines are the unread ones (and, for a reaction, the reaction last).
            val senders = lines.map { it.first } + if (content.messages.size > lines.size) listOf(senderId) else emptyList()
            content.messages.forEachIndexed { i, m ->
                val id = senders.getOrNull(i) ?: senderId
                val name = if (id == senderId) senderName else names[id] ?: id.take(8)
                style.addMessage(m.text, m.timestamp, person(id, name))
            }
            builder.setStyle(style)
        }
        if (content.count > 1) builder.setNumber(content.count)
        // Before it is posted: a cancel from now on (the group opened) forgets it again.
        postedReactions[notificationId] = Posted(reaction)
        postOn(SoundKind.GROUPS, notificationId, builder)
        postGroupSummary(visibility)
    }

    /**
     * A message of [conversationId] was unsent (ADR-36), or deleted unread when its time ran out:
     * its notification, if it shows, lists only what's still unread, without a sound, and goes
     * when nothing is left. A reaction in it isn't stored: it is kept from the notification
     * itself ([keptReaction]), and the notification stays for it. So does a request's, not
     * answered yet: with nothing of theirs left to read, it says that they want to connect.
     * [isRequest] is asked inside the turn, so a request accepted until then counts as accepted.
     */
    suspend fun refreshAfterUnsend(
        conversationId: String,
        senderId: String,
        senderName: String,
        isRequest: suspend () -> Boolean = { false },
    ) = turn.take {
        val id = notificationIdOf(conversationId)
        val cancelled = cancels[id]
        // Only for a notification that shows: none is made for one that doesn't.
        val reaction = if (showsOrJustPosted(id)) keptReaction(id) else null
        val request = reaction == null && isRequest()
        refreshNotification(
            isShowing = { showsOrJustPosted(id) },
            anythingUnread = { messageDao.getUnseenIncomingTexts(conversationId, 1).isNotEmpty() },
            post = {
                when {
                    reaction != null -> postMessageNotification(
                        senderId, senderName, reaction.text.orEmpty(), conversationId, isReaction = true, silent = true,
                        latestAt = reaction.at, reactionTo = reaction.target,
                    )
                    request -> postMessageNotification(
                        senderId, senderName, context.getString(R.string.chat_preview_wants_to_connect), conversationId,
                        isReaction = false, silent = true,
                    )
                    else -> postMessageNotification(senderId, senderName, "", conversationId, isReaction = false, silent = true)
                }
            },
            cancel = { cancelNotification(conversationId) },
            keepsLine = reaction != null || request,
            cancelledSince = { cancels[id] != cancelled },
        )
    }

    /** As [refreshAfterUnsend], for a group's notification. [names]: the members' names, by id. */
    suspend fun refreshGroupAfterUnsend(groupId: String, groupTitle: String, names: Map<String, String>) = turn.take {
        val id = notificationIdOf(groupId)
        val cancelled = cancels[id]
        val reaction = if (showsOrJustPosted(id)) keptReaction(id) else null
        refreshNotification(
            isShowing = { showsOrJustPosted(id) },
            anythingUnread = { messageDao.getUnseenGroupTexts(groupId, 1).isNotEmpty() },
            post = {
                if (reaction != null) {
                    // Its line is the member's who reacted.
                    val reactor = reaction.reactor
                    postGroupNotification(
                        groupId, groupTitle, reactor, names[reactor] ?: reaction.name ?: reactor.take(8), reaction.text.orEmpty(),
                        isReaction = true, names = names, silent = true, latestAt = reaction.at, reactionTo = reaction.target,
                    )
                } else {
                    // The sender of the line posted with it: the newest of what is unread.
                    messageDao.getUnseenGroupTexts(groupId, 1).lastOrNull()?.let { latest ->
                        postGroupNotification(
                            groupId, groupTitle, latest.senderId, names[latest.senderId] ?: latest.senderId.take(8), "",
                            isReaction = false, names = names, silent = true,
                        )
                    }
                }
            },
            cancel = { cancelNotification(groupId) },
            keepsLine = reaction != null,
            cancelledSince = { cancels[id] != cancelled },
        )
    }

    /**
     * The reaction a notification keeps, to list it again when it is rebuilt ([keptReaction]):
     * when it came, the user's message it was made to and who made it (ids, to tell whether it
     * still stands), and, only while previews show everything, its words and the reactor's name.
     * With previews hidden the notification holds no words, and what it keeps holds none either.
     */
    private fun keptReactionOf(text: String, at: Long, target: String, reactor: String, name: String, mode: LockScreenPreviewMode) =
        if (mode == LockScreenPreviewMode.SHOW_ALL) KeptReaction(at, target, reactor, text, name) else KeptReaction(at, target, reactor, null, null)

    /**
     * [reaction] in a notification's extras, where it stays as long as the notification, whatever
     * becomes of this process. Only one with its words, kept while previews show everything:
     * other apps allowed to read notifications read extras too, and a notification with previews
     * hidden says nothing of who reacted to what. Such a one is kept only in this process.
     */
    private fun keptReactionExtras(reaction: KeptReaction): Bundle? {
        val text = reaction.text ?: return null
        return Bundle().apply {
            putLong(EXTRA_REACTION_AT, reaction.at)
            putString(EXTRA_REACTION_TARGET, reaction.target)
            putString(EXTRA_REACTION_SENDER, reaction.reactor)
            putString(EXTRA_REACTION_TEXT, text)
            reaction.name?.let { putString(EXTRA_REACTION_NAME, it) }
        }
    }

    /**
     * The reaction the notification [id] shows; null when it shows none. As this process last
     * posted it, or else (posted before the process last started) from its extras. Not one that
     * no longer stands: taken back, or its message unsent or deleted since (its words would be
     * shown again). Nor one kept while previews were hidden, when they show everything now: its
     * words weren't kept, and it goes as it did before.
     */
    private suspend fun keptReaction(id: Int): KeptReaction? {
        val posted = postedReactions[id]
        val kept = (if (posted != null) posted.reaction else reactionInExtras(id)) ?: return null
        val mode = (settingsRepository.getPrivacySettings().firstOrNull() ?: PrivacySettings()).lockScreenPreview
        if (!kept.listable(mode)) return null
        return kept.takeIf { messageDao.reactionStands(it.target, it.reactor) }
    }

    /** The reaction in the extras of the notification [id] as Android lists it ([keptReactionExtras]). */
    private fun reactionInExtras(id: Int): KeptReaction? {
        val extras = context.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.firstOrNull { it.id == id }?.notification?.extras ?: return null
        if (!extras.containsKey(EXTRA_REACTION_AT)) return null
        return KeptReaction(
            at = extras.getLong(EXTRA_REACTION_AT),
            target = extras.getString(EXTRA_REACTION_TARGET) ?: return null,
            reactor = extras.getString(EXTRA_REACTION_SENDER) ?: return null,
            text = extras.getString(EXTRA_REACTION_TEXT),
            name = extras.getString(EXTRA_REACTION_NAME),
        )
    }

    /**
     * How many unread messages a chat notification was posted for, in its extras: the number it
     * gives. Not the messages' words, nor which chat it is (other apps allowed to read
     * notifications read extras too).
     */
    private fun unreadExtras(count: Int) = Bundle().apply { putInt(EXTRA_UNREAD, count) }

    /**
     * The chat notifications Android lists now, by id, each with how many unread messages it was
     * posted for ([unreadExtras]). Not one posted before Sotto kept that number. Nor one this
     * process posted a moment ago ([justPosted]): it was made from what is unread now, and Android
     * may still list it as it was before. Empty when Android can't be asked.
     */
    fun shownUnreadCounts(): Map<Int, Int> {
        val now = android.os.SystemClock.elapsedRealtime()
        return context.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.filter { it.notification.extras?.containsKey(EXTRA_UNREAD) == true && !justPosted(postedAt[it.id], now) }
            ?.associate { it.id to it.notification.extras.getInt(EXTRA_UNREAD) }
            .orEmpty()
    }

    /**
     * Whether [conversationId]'s message notification is in the shade now, or was posted a moment
     * ago ([justPosted]): Android lists one a little after the call that posts it returns.
     */
    fun showsOrJustPosted(conversationId: String): Boolean = showsOrJustPosted(notificationIdOf(conversationId))

    private fun isShowing(id: Int): Boolean =
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true

    suspend fun showMissedCallNotification(
        callerId: String,
        callerName: String,
        conversationId: String? = null,
        /** A group's call: [callerId] is the group's id and [callerName] its title. */
        isGroup: Boolean = false,
        /** From someone the user hasn't accepted: it didn't ring, so it isn't said to be missed. */
        unaccepted: Boolean = false,
    ) {
        if (!hasNotificationPermission()) return

        val settings = settingsRepository.getPrivacySettings().firstOrNull() ?: PrivacySettings()

        val notificationId = missedCallIdOf(callerId)
        // One notification per caller: a call missed while it still shows counts on from it, so a
        // second missed call no longer replaces the first. Seeing it (opening it or the chat, or
        // swiping it away) starts the count again.
        val missed = (shownMissedCalls(notificationId) ?: 0) + 1
        val body = if (unaccepted) context.getString(R.string.chat_preview_tried_to_call) else missedCallsText(missed).resolve(context)
        val title = when (settings.lockScreenPreview) {
            LockScreenPreviewMode.SHOW_ALL,
            LockScreenPreviewMode.SENDER_ONLY,
            LockScreenPreviewMode.HIDE_BODY -> callerName
            LockScreenPreviewMode.HIDE_ALL -> "Sotto"
        }

        val visibility = when (settings.lockScreenPreview) {
            LockScreenPreviewMode.SHOW_ALL -> NotificationCompat.VISIBILITY_PUBLIC
            LockScreenPreviewMode.SENDER_ONLY -> NotificationCompat.VISIBILITY_PUBLIC
            LockScreenPreviewMode.HIDE_BODY -> NotificationCompat.VISIBILITY_PRIVATE
            LockScreenPreviewMode.HIDE_ALL -> NotificationCompat.VISIBILITY_SECRET
        }

        val deepLinkIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (isGroup) {
                putExtra(EXTRA_GROUP_ID, callerId)
            } else if (conversationId != null) {
                putExtra(EXTRA_CONVERSATION_ID, conversationId)
                putExtra(EXTRA_CONTACT_ID, callerId)
            }
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            deepLinkIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_MISSED_CALLS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(visibility)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setGroup(GROUP_CHATS)
            .setNumber(missed)
            // Its time is the last call's, and the count rides along for the next one.
            .addExtras(Bundle().apply { putInt(EXTRA_MISSED_CALLS, missed) })
            .build()

        post(notificationId, notification)
        postGroupSummary(visibility)
    }

    /**
     * Our own summary for the chat notifications. Without one, Android bundles several
     * notifications from the app under a summary it makes itself, and tapping that only
     * launches the app: it opened on whatever screen was last shown (Settings, say)
     * instead of the chats. Ours opens the chat list; each notification in the bundle
     * still opens its own chat.
     */
    private fun postGroupSummary(visibility: Int) {
        val openChats = PendingIntent.getActivity(
            context,
            GROUP_SUMMARY_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_CHATS, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // On the missed-calls channel: it's never replaced. On a messages channel, a sound change
        // would delete the summary, and Android takes the group's other notifications (group
        // chats, missed calls) with a summary. It never sounds (GROUP_ALERT_CHILDREN).
        val summary = NotificationCompat.Builder(context, CHANNEL_MISSED_CALLS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Sotto")
            .setContentText(context.getString(R.string.notification_new_messages_summary))
            .setVisibility(visibility)
            .setContentIntent(openChats)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setGroup(GROUP_CHATS)
            .setGroupSummary(true)
            // The notifications in the group already alerted; the summary stays quiet.
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .build()
        post(GROUP_SUMMARY_ID, summary)
    }

    /**
     * Post a 1:1 or group message notification on the channel in use at this moment: a sound
     * change (on another thread) replaces the channel and deletes the old one, and a
     * notification for a deleted channel is dropped.
     */
    @Synchronized
    private fun postOn(kind: SoundKind, id: Int, builder: NotificationCompat.Builder) {
        val channel = channelId(kind)
        post(id, builder.setChannelId(channel).build(), chat = true, channel = channel)
    }

    /**
     * Post [notification] if notifications are allowed. The callers check first too, but the
     * user can take the permission back at any moment, and then Android throws instead.
     * One at a time with [cancelEmptyGroupSummary] ([summaryLock]), which mustn't take the summary
     * away from under a notification being posted.
     */
    private fun post(id: Int, notification: android.app.Notification, chat: Boolean = false, channel: String? = null): Unit = synchronized(summaryLock) {
        if (!hasNotificationPermission()) return
        val at = android.os.SystemClock.elapsedRealtime()
        // A chat's notification swiped away no longer counts as just posted ([dismissed]).
        if (chat) notification.deleteIntent = dismissIntent(id, at)
        // Before it is posted: a cancel from now on (the chat opened) forgets it again.
        if (channel != null) postedOn[id] = channel to at
        postedAt[id] = at
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {
            // The permission went away just now: nothing to show.
            forget(id, at, null)
        } catch (e: RuntimeException) {
            forget(id, at, null)
            throw e
        }
    }

    /** Tells [NotificationDismissedReceiver] that the notification [id] posted at [at] was swiped away. */
    private fun dismissIntent(id: Int, at: Long): PendingIntent = PendingIntent.getBroadcast(
        context,
        id,
        Intent(context, NotificationDismissedReceiver::class.java)
            // One intent per post: a later post's time doesn't replace the one a shown notification reports.
            .setData(android.net.Uri.fromParts("sotto-dismissed", "$id/$at", null))
            .putExtra(NotificationDismissedReceiver.EXTRA_ID, id)
            .putExtra(NotificationDismissedReceiver.EXTRA_POSTED_AT, at),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * The user swiped away the notification [id] that was posted at [at]: it no longer counts as
     * just posted, so a refresh in the next moment doesn't put it back. Not one posted since
     * under the same id.
     */
    fun dismissed(id: Int, at: Long) {
        if (!postedAt.remove(id, at)) return
        forgetChannel(id, at)
        postedReactions.remove(id)
        // A refresh going on doesn't put it back either.
        cancels.merge(id, 1, Int::plus)
    }

    /** Whether the notification [id] shows, or was posted a moment ago ([showsNow]). */
    private fun showsOrJustPosted(id: Int): Boolean =
        showsNow({ isShowing(id) }, postedAt[id], cancelledAt[id], android.os.SystemClock.elapsedRealtime())

    /**
     * How many missed calls the notification [id] counts while it shows; null when it doesn't.
     * One posted before the count existed stands for a single call.
     */
    private fun shownMissedCalls(id: Int): Int? =
        context.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.firstOrNull { it.id == id }
            ?.notification?.extras?.getInt(EXTRA_MISSED_CALLS, 1)

    /** What Android lists as shown for Sotto now; null when it can't be asked. */
    private fun shown(): List<ShownNotification>? =
        context.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.map { ShownNotification(it.id, it.notification.group, it.postTime, it.notification.channelId) }

    /**
     * Drop the summary once no chat notification is left under it. [gone]: cancelled a moment ago
     * ([summaryStandsAlone]). Android takes a group's notifications with its summary: while one
     * was posted a moment ago, which it may not list yet ([postedJustNow]), the summary is looked
     * at again once that moment is over instead, so it neither takes that one with it nor stays
     * behind alone.
     */
    private fun cancelEmptyGroupSummary(gone: List<ShownNotification> = emptyList()): Unit = synchronized(summaryLock) {
        // With what was cancelled while it was put off: Android may still list that too.
        val allGone = deferredGone + gone
        deferredGone.clear()
        val shown = shown()
        if (postedJustNow(postedAt, GROUP_SUMMARY_ID, android.os.SystemClock.elapsedRealtime(), shown.orEmpty(), System.currentTimeMillis())) {
            deferredGone += allGone
            checkSummaryLater()
            return
        }
        shown ?: return
        if (summaryStandsAlone(shown, allGone, GROUP_SUMMARY_ID, GROUP_CHATS)) {
            NotificationManagerCompat.from(context).cancel(GROUP_SUMMARY_ID)
        }
    }

    /** Looks at the summary again once the notifications posted a moment ago are listed ([cancelEmptyGroupSummary]). */
    private fun checkSummaryLater() {
        summaryCheck.removeCallbacksAndMessages(null)
        // On its own thread: nothing above it would catch a failure (the notification service restarting).
        summaryCheck.postDelayed({ runCatching { cancelEmptyGroupSummary() } }, JUST_POSTED_MS + SUMMARY_RECHECK_MARGIN_MS)
    }


    fun cancelNotification(conversationId: String, contactId: String? = null) =
        cancel(setOfNotNull(notificationIdOf(conversationId), contactId?.let(::missedCallIdOf)))

    /** The missed-call notification of [callerId] alone, or their "Tried to call you". */
    fun cancelMissedCalls(callerId: String) = cancel(setOf(missedCallIdOf(callerId)))

    private fun missedCallIdOf(callerId: String): Int = (MISSED_CALL_PREFIX + callerId).hashCode() and Int.MAX_VALUE

    private fun cancel(ids: Set<Int>) {
        val compat = NotificationManagerCompat.from(context)
        // As they show now, to know them again in what Android lists after they are cancelled.
        val gone = shown().orEmpty().filter { it.id in ids }
        ids.forEach {
            // As they were before the cancel: a notification posted while it is cancelled keeps its own.
            val posted = postedAt[it]
            val reaction = postedReactions[it]
            cancelledAt[it] = android.os.SystemClock.elapsedRealtime()
            compat.cancel(it)
            // Gone: not just posted any more, and a refresh going on doesn't put it back.
            forget(it, posted, reaction)
            cancels.merge(it, 1, Int::plus)
        }
        cancelEmptyGroupSummary(gone)
    }

    /** Forgets that the notification [id] was posted at [at] with [reaction]; not what a later post under it noted. */
    private fun forget(id: Int, at: Long?, reaction: Posted?) {
        at?.let {
            postedAt.remove(id, it)
            forgetChannel(id, it)
        }
        reaction?.let { postedReactions.remove(id, it) }
    }

    /** Forgets the channel the notification [id] was posted on at [at]; not a later post's. */
    private fun forgetChannel(id: Int, at: Long) {
        postedOn.computeIfPresent(id) { _, posted -> posted.takeIf { it.second != at } }
    }

    private fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    companion object {
        /** Legacy channel ID — had VISIBILITY_SECRET that capped per-notification visibility. */
        private const val CHANNEL_MESSAGES_LEGACY = "messages"
        const val CHANNEL_MISSED_CALLS = "missed_calls"
        private const val CHANNEL_SERVICE_LEGACY = "background_service"
        const val CHANNEL_BACKGROUND_CONNECTION = "background_connection"
        const val EXTRA_CONVERSATION_ID = "conversation_id"
        const val EXTRA_CONTACT_ID = "contact_id"
        /** Set on a group notification's intent: open that group's chat. */
        const val EXTRA_GROUP_ID = "group_id"
        /** Set on the summary's intent: open the chat list. */
        const val EXTRA_OPEN_CHATS = "open_chats"
        private const val GROUP_CHATS = "com.sotto.app.CHATS"
        private const val GROUP_SUMMARY_ID = 0x5C11
        /** How much after [JUST_POSTED_MS] the summary is looked at again ([cancelEmptyGroupSummary]). */
        private const val SUMMARY_RECHECK_MARGIN_MS = 250L
        private const val MISSED_CALL_PREFIX = "missed-call-"
        /** In a missed-call notification's extras: how many calls it counts. */
        private const val EXTRA_MISSED_CALLS = "com.sotto.app.MISSED_CALLS"
        /** In a chat notification's extras, when it shows a reaction: see [keptReactionExtras]. */
        private const val EXTRA_REACTION_AT = "com.sotto.app.REACTION_AT"
        private const val EXTRA_REACTION_TARGET = "com.sotto.app.REACTION_TARGET"
        private const val EXTRA_REACTION_TEXT = "com.sotto.app.REACTION_TEXT"
        private const val EXTRA_REACTION_SENDER = "com.sotto.app.REACTION_SENDER"
        private const val EXTRA_REACTION_NAME = "com.sotto.app.REACTION_NAME"
        /** In a chat notification's extras: how many unread messages it was posted for ([unreadExtras]). */
        private const val EXTRA_UNREAD = "com.sotto.app.UNREAD"
    }
}

/** A notification as Android lists it: its id, its group, when it was posted, and its channel. */
internal data class ShownNotification(val id: Int, val group: String?, val postedAt: Long, val channel: String? = null)

/** What a chat notification was last posted with: [reaction], or none. */
internal class Posted(val reaction: KeptReaction?)

/**
 * A reaction a chat's notification shows, as the notification keeps it: it is no stored
 * message, and a notification rebuilt from what is stored would leave it out. [target]: the
 * user's message it was made to; [reactor]: who made it. [text] and [name] are kept only while
 * previews show everything.
 */
internal data class KeptReaction(val at: Long, val target: String, val reactor: String, val text: String?, val name: String?) {
    /** Whether it can be listed under the preview setting [mode]: there its words are shown, and must have been kept. */
    fun listable(mode: LockScreenPreviewMode): Boolean = mode != LockScreenPreviewMode.SHOW_ALL || text != null
}

/**
 * Whether a notification other than the summary [summaryId] was posted a moment ago and Android
 * doesn't list it yet, going by [postedAt] (when each was posted, by id; see [justPosted]), at
 * [now], and by what Android lists as [shown] at [wallNow] (System.currentTimeMillis, as their
 * [ShownNotification.postedAt]). Android lists one a little after the call that posts it, and
 * takes the notifications under a summary it is told to cancel with it: a summary cancelled then
 * took a message's notification just posted. One Android lists already is seen in [shown], and
 * puts nothing off: any post of the last moment did, and the summary then stood alone that long.
 */
internal fun postedJustNow(postedAt: Map<Int, Long>, summaryId: Int, now: Long, shown: List<ShownNotification>, wallNow: Long): Boolean =
    postedAt.any { (id, at) -> id != summaryId && justPosted(at, now) && !listedSince(shown, id, wallNow - (now - at)) }

/**
 * Whether [shown] lists the notification [id] as posted at [postedWall] (System.currentTimeMillis)
 * or later: that post, not one before it under the same id. Android notes the time as it takes the
 * post, just after Sotto's call; [LISTED_SLACK_MS] allows for reading the two clocks a moment apart.
 */
private fun listedSince(shown: List<ShownNotification>, id: Int, postedWall: Long): Boolean =
    shown.any { it.id == id && it.postedAt >= postedWall - LISTED_SLACK_MS }

/** See [listedSince]. */
private const val LISTED_SLACK_MS = 5L

/**
 * Whether the summary [summaryId] of [group] has nothing left under it, going by what Android
 * lists as [shown]. [gone] are notifications cancelled a moment ago, as they were listed before:
 * Android takes one off its list a little after the call returns, and while it was still listed
 * it kept the summary in the shade with nothing under it.
 */
internal fun summaryStandsAlone(shown: List<ShownNotification>, gone: List<ShownNotification>, summaryId: Int, group: String): Boolean =
    // "In gone" is the very one that was cancelled: one posted since under its id has another time.
    shown.none { it.id != summaryId && it.group == group && it !in gone }
