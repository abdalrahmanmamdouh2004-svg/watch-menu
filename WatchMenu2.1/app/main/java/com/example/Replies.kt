package com.example

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Locale

/**
 * Serves the separate watch app "Watch Replies": the chats of WhatsApp, Messenger and Telegram that can be answered
 * from their notification, shown on the watch and answered with the watch's keyboard.
 *
 * Messages all start with "r1" (see the watch app's proto.rs), so they never mix with Watch Music's messages. Nothing
 * here does anything until the Replies app says hello, so the phone works the same with only one of the two watch apps
 * installed, or both (only one runs on the watch at a time).
 */
object Replies {
    private const val MSG = 0x90A5
    private const val MAX_CHATS = 8
    private const val NAME_MAX = 24
    private const val TEXT_MAX = 96
    /** The longest message kept whole on the watch; what follows the first TEXT_MAX bytes goes in `r1M` pieces (CHUNK each). */
    private const val FULL_MAX = 150
    private const val CHUNK = 100
    private const val PIECE = 123 // picture bytes in one r1V message
    private const val FOCUS_TIMEOUT_MS = 9_000L
    private val QUICK = listOf("Ok", "On my way", "Thanks!")

    private class Chat(
        val id: Int, val key: String, val app: Int, val packageName: String, var name: String, var text: String, var at: Long, // WATCHMENU_REPLIES_CHAT_PACKAGE_V1
        var intent: PendingIntent?, var inputs: Array<RemoteInput>,
        var msgs: List<Pair<String, Long>> = emptyList(), var fresh: List<Pair<String, Long>> = emptyList(),
        var pinned: Boolean = false, // kept in the list: new chats never push it out, and its reply action is kept
        var aliases: Set<String> = emptySet(), // the other keys this same conversation has come with (see conversationKeys)
        var notification: Notification? = null, // retained for lazy icon/avatar extraction when this card is selected
    )

    private const val PINS_PREF = "replies_pins"
    private const val WATCH_DISMISSED_PREF = "replies_watch_dismissed"

    private fun pinnedKeys(c: Context): Set<String> =
        c.getSharedPreferences(PINS_PREF, Context.MODE_PRIVATE).getStringSet("keys", emptySet()) ?: emptySet()

    /** Pins (or unpins) a conversation under all the keys it is known by, so a changed key does not lose the pin. */
    private fun savePin(c: Context, newKeys: Collection<String>, on: Boolean) {
        val prefs = c.getSharedPreferences(PINS_PREF, Context.MODE_PRIVATE)
        val keys = HashSet(prefs.getStringSet("keys", emptySet()) ?: emptySet())
        if (if (on) keys.addAll(newKeys) else keys.removeAll(newKeys.toSet())) prefs.edit().putStringSet("keys", keys).apply()
    }

    private fun dismissedKeys(context: Context): MutableSet<String> {
        val prefs = context.getSharedPreferences(WATCH_DISMISSED_PREF, Context.MODE_PRIVATE)
        return HashSet(prefs.getStringSet("keys", emptySet()) ?: emptySet())
    }

    private fun saveDismissedKeys(context: Context, keys: Set<String>) {
        context.getSharedPreferences(WATCH_DISMISSED_PREF, Context.MODE_PRIVATE).edit()
            .putStringSet("keys", keys.toSet()).apply()
    }

    private fun isDismissed(context: Context, keys: Set<String>): Boolean =
        dismissedKeys(context).any { it in keys }

    private fun clearDismissed(context: Context, keys: Set<String>) {
        val dismissed = dismissedKeys(context)
        if (dismissed.removeAll(keys)) saveDismissedKeys(context, dismissed)
    }

    private val handler = Handler(Looper.getMainLooper())
    // Serialize saved-history writes and paging on one IO worker. Notification callbacks never
    // wait for SQLite, while a history page still runs after the writes already queued before it.
    private val historyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Run companion-to-watch queue operations on the same handler, preserving packet order. */
    fun dispatch(action: () -> Unit) {
        if (Looper.myLooper() == handler.looper) action() else handler.post { action() }
    }
    private val chats = LinkedHashMap<String, Chat>() // oldest first
    private var open = false
    /** True while the Watch Replies app runs on the watch. */
    fun isOpen(): Boolean = open
    /** True for apps Watch Replies shows itself (chat apps and the ones the user added). */
    fun handles(pkg: String): Boolean = appOf(pkg) != 0
    private var slot = -1
    private var focusedChatId = 0
    private var focusedChatKey: String? = null
    private var focusedAtElapsed = 0L
    private var app: Context? = null

    // ---- notifications (called from MediaListenerService) ----

    /** A stable key for one DM or one group, shared across all three supported chat apps. */
    internal fun conversationKey(
        packageName: String,
        shortcutId: String?,
        notificationKey: String,
        conversationTitle: String? = null,
        notificationTitle: String? = null,
        senderIdentity: String? = null
    ): String {
        val shortcut = shortcutId?.trim()?.takeIf { it.isNotEmpty() }
        val group = conversationTitle?.trim()?.takeIf { it.isNotEmpty() }
        val title = notificationTitle?.trim()?.takeIf { it.isNotEmpty() }
        val sender = senderIdentity?.trim()?.takeIf { it.isNotEmpty() }
        val appLabel = when (packageName) {
            "com.whatsapp", "com.whatsapp.w4b" -> "WhatsApp"
            "com.facebook.orca", "com.facebook.mlite" -> "Messenger"
            "org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.plus" -> "Telegram"
            "com.instagram.android", "com.instagram.barcelona" -> "Instagram"
            "com.twitter.android", "com.twitter.android.lite" -> "X"
            "com.discord" -> "Discord"
            else -> ""
        }
        val usefulTitle = title?.takeUnless { appLabel.isNotEmpty() && it.equals(appLabel, ignoreCase = true) }
        val identity = shortcut?.let { "shortcut:$it" } ?: when {
            group != null -> "group:${group.lowercase(Locale.ROOT)}"
            usefulTitle != null -> "person:${usefulTitle.lowercase(Locale.ROOT)}"
            sender != null -> "sender:${sender.lowercase(Locale.ROOT)}"
            title != null -> "title:${title.lowercase(Locale.ROOT)}"
            else -> "notification:$notificationKey"
        }
        return "$packageName:$identity"
    }

    /**
     * Every stable key one conversation can arrive under. The app does not always post the same fields (a notification
     * with the shortcut id, then one without; a sender that appears only sometimes), so the key can change from one
     * message to the next. A pinned chat is recognised by any of these, so it does not lose its pin when that happens.
     */
    private fun conversationKeys(sbn: StatusBarNotification, n: Notification): Set<String> {
        val extras = n.extras
        val isGroup = extras?.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) == true
        val explicitConversation = extras?.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val groupTitle = explicitConversation ?: if (isGroup) title else null
        val last = extras?.getParcelableArray(Notification.EXTRA_MESSAGES)?.lastOrNull() as? Bundle
        val sender = last?.let { senderIdentity(it) }
        val shortcut = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) n.shortcutId else null
        return listOf(
            conversationKey(sbn.packageName, shortcut, sbn.key, groupTitle, title, sender),
            conversationKey(sbn.packageName, null, sbn.key, groupTitle, title, sender),
            conversationKey(sbn.packageName, null, sbn.key, groupTitle, title, null)
        ).filter { !it.contains(":notification:") }.toSet()
    }

    private fun conversationKey(sbn: StatusBarNotification, n: Notification): String {
        val extras = n.extras
        val isGroup = extras?.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) == true
        val explicitConversation = extras?.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val groupTitle = explicitConversation ?: if (isGroup) title else null
        val messages = extras?.getParcelableArray(Notification.EXTRA_MESSAGES)
        val last = messages?.lastOrNull() as? Bundle
        val sender = last?.let { senderIdentity(it) }
        val shortcut = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) n.shortcutId else null
        return conversationKey(sbn.packageName, shortcut, sbn.key, groupTitle, title, sender)
    }

    private fun isBuiltInPackage(pkg: String): Boolean = RepliesIgnoreConfig.groups.any { pkg in it.packages }

    private fun isEnabledPackage(context: Context, pkg: String): Boolean =
        isBuiltInPackage(pkg) || pkg in RepliesIgnoreConfig.customs(context)

    private fun appOf(pkg: String) = when (pkg) {
        "com.whatsapp", "com.whatsapp.w4b" -> 1
        "com.facebook.orca", "com.facebook.mlite" -> 2
        "org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.plus" -> 3
        "com.instagram.android", "com.instagram.barcelona" -> 4
        "com.twitter.android", "com.twitter.android.lite" -> 5
        "com.discord" -> 6
        // Apps explicitly added in Watch Replies settings use the generic app type. Their
        // notifications remain readable even when Android does not provide a reply action.
        else -> 7
    }

    fun onPosted(c: Context, sbn: StatusBarNotification) {
        handler.post {
            loadOne(c, sbn)?.let { ch ->
                if (open) {
                    val focused = isFocusedChat(ch)
                    // the watch was paging back through saved messages: start over from the newest
                    val away = windows.remove(ch.id)?.back ?: 0
                    if (away > 0) {
                        enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'O'.code.toByte(), ch.id.toByte(), 2))
                        shown(ch).forEach { enqueue(listMessage(ch, it.first, it.second)); restOfMessage(ch, it.first).forEach { p -> enqueue(p) } }
                    }
                    // Keep all fresh message rows in the watch model. Image work is lazy and separately
                    // throttled, so notification text/history is never dropped to make the inbox lighter.
                    (if (away > 0) emptyList() else ch.fresh).forEach { (body, at) ->
                        val packet = listMessage(ch, body, at)
                        // The open conversation still receives the bubble, but it is an in-place update:
                        // it does not create/reorder a second inbox notification for that same chat.
                        if (focused) packet[2] = 'U'.code.toByte()
                        enqueue(packet)
                        restOfMessage(ch, body).forEach { enqueue(it) }
                    }
                }
            }
        }
    }


    /** Rebuilds the open Replies inbox after its independent ignore list changes. */
    fun refreshIgnored(context: Context) {
        handler.post {
            app = context.applicationContext
            val removed = chats.values.filter { !isEnabledPackage(context, it.packageName) || RepliesIgnoreConfig.isIgnored(context, it.packageName) }
            removed.forEach {
                chats.remove(it.key)
                requestedPictureIds.remove(it.id)
                picturePreparationTokens.remove(it.id)
                resolvedPictures.remove(it.key)
            }
            // Re-read active notifications so unignoring an app restores its current conversations
            // immediately, without waiting for that app to post a new notification.
            try {
                MediaListenerService.instance?.activeNotifications?.sortedBy { it.postTime }?.forEach { active ->
                    loadOne(context, active, fromActiveScan = true)
                }
            } catch (e: Exception) { AppLogger.logError("Replies", "refresh ignore list", e) }
            if (open) {
                clearQueue()
                enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'C'.code.toByte()))
                sendLook()
                sendKeyboards()
                for (chat in chats.values) {
                    shown(chat).forEach { enqueue(listMessage(chat, it.first, it.second)); restOfMessage(chat, it.first).forEach { p -> enqueue(p) } }
                }
            }
        }
    }

    /** Takes any enabled app notification as a readable inbox item; reply actions are optional. */
    private fun loadOne(c: Context, sbn: StatusBarNotification, fromActiveScan: Boolean = false): Chat? {
        val pkg = sbn.packageName
        val kind = appOf(pkg)
        if (kind == 0 || pkg == c.packageName || !isEnabledPackage(c, pkg) || RepliesIgnoreConfig.isIgnored(c, pkg)) return null
        val n = sbn.notification ?: return null
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val action = n.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() && it.actionIntent != null }
        val inputs = action?.remoteInputs ?: emptyArray()
        val ex = n.extras ?: return null
        var title = (ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: ex.getCharSequence(Notification.EXTRA_TITLE)
            ?: ex.getCharSequence(Notification.EXTRA_SUB_TEXT))?.toString().orEmpty()
        var body = normalizeMessageLines(
            (ex.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: ex.getCharSequence(Notification.EXTRA_TEXT)
                ?: ex.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)
                ?: ex.getCharSequence(Notification.EXTRA_INFO_TEXT))?.toString().orEmpty()
        )
        if (body.isBlank()) {
            val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            if (!lines.isNullOrEmpty()) body = normalizeMessageLines(lines.joinToString("\n") { it?.toString().orEmpty() })
        }
        val msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        val all = ArrayList<Pair<String, Long>>()
        val isGroup = ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) || ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) != null
        msgs?.forEach { p ->
            val m = p as? Bundle ?: return@forEach
            // Notification text can contain layout line breaks even though it is one message.
            // The watch's conversation log uses its own separator, so normalize these first.
            val t = m.getCharSequence("text")?.toString()?.let(::normalizeMessageLines)?.takeIf { it.isNotBlank() } ?: return@forEach
            val who = senderName(m)
            // \u0001 = sent by me (shown on my side); \u0002 separates a group sender from the text
            val line = when {
                isMine(m, ex) -> "\u0001" + fitUtf8(t, FULL_MAX - 1)
                isGroup && who.isNotBlank() && who != title -> fitUtf8("$who\u0002$t", FULL_MAX)
                else -> fitUtf8(t, FULL_MAX)
            }
            all.add(line to m.getLong("time", sbn.postTime))
        }
        (msgs?.lastOrNull() as? Bundle)?.let { m ->
            m.getCharSequence("text")?.toString()?.let(::normalizeMessageLines)?.takeIf { it.isNotBlank() }?.let { body = it }
            if (title.isBlank()) title = senderName(m)
            if (isMine(m, ex)) body = "\u0001$body"
        }
        if (body.isBlank() && title.isNotBlank()) {
            // Title-only notifications should still be visible. Keep the app label as the card name
            // and move the useful notification title into the message preview.
            body = title
            title = try { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString() }
                catch (_: Exception) { pkg.substringAfterLast('.') }
        }
        if (title.isBlank()) {
            title = try { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString() }
                catch (_: Exception) { pkg.substringAfterLast('.') }
        }
        if (title.isBlank() && body.isBlank()) return null
        val name = fitUtf8(title, NAME_MAX)
        val text = fitUtf8(body, TEXT_MAX)
        return run {
            app = c.applicationContext
            val identity0 = conversationKey(sbn, n)
            val stable = conversationKeys(sbn, n)
            val keysNow = stable + identity0
            if (fromActiveScan && isDismissed(c, keysNow)) return@run null
            if (!fromActiveScan) clearDismissed(c, keysNow)
            // the same conversation under another key (see conversationKeys) is still the same chat, with its pin
            val sameKey = if (chats.containsKey(identity0)) identity0
                else chats.values.firstOrNull { ch -> ch.key in keysNow || ch.aliases.any { it in keysNow } }?.key
            val identity = sameKey ?: identity0
            val old = chats.remove(identity)
            // every slot is pinned: a chat that is not in the list yet does not come in
            if (old == null && chats.size >= MAX_CHATS && chats.values.all { it.pinned }) return@run null
            val id = old?.id ?: freeId()
            val now = if (all.isEmpty()) listOf(text to sbn.postTime) else all.takeLast(6)
            // "Save messages" is on for this app: persist on the serialized IO worker so an
            // SQLite transaction cannot block notification delivery or the watch's first screen.
            MessageHistory.groupOf(sbn.packageName)?.let { g ->
                if (MessageHistory.enabled(c, g)) {
                    val historyContext = c.applicationContext
                    val historyKey = identity
                    val historyLines = now.toList()
                    historyScope.launch { MessageHistory.add(historyContext, g, historyKey, historyLines) }
                }
            }
            if (isGroup) AppLogger.log("Replies", "group ${sbn.packageName}: key=$identity messages=${all.size} title=$title")
            // only what the watch has not been given yet: drop the part of the new list it already knows
            // Match both text and the sender-provided message timestamp. Two genuinely separate
            // messages can have identical text; comparing text alone silently merged them.
            val known = old?.msgs.orEmpty()
            var k = minOf(known.size, now.size)
            while (k > 0 && known.takeLast(k) != now.take(k)) k--
            val fresh = if (old == null) now else now.drop(k).ifEmpty {
                if (known.lastOrNull() == now.last()) emptyList() else listOf(now.last())
            }
            val chat = Chat(id, identity, kind, pkg, name, text, sbn.postTime, action?.actionIntent, inputs, now, fresh) // WATCHMENU_REPLIES_CHAT_PACKAGE_CALL_V1
            chat.aliases = old?.aliases.orEmpty() + stable
            chat.pinned = old?.pinned ?: pinnedKeys(c).let { saved -> identity in saved || chat.aliases.any { it in saved } }
            if (chat.pinned) savePin(c, chat.aliases + identity, true) // also remember any new key it came with
            chats[identity] = chat
            // Keep the lightweight Notification reference. Extracting sender/app icons for every
            // notification caused needless PackageManager lookups and bitmap work for off-screen chats.
            // Only the currently selected inbox card is prepared by preparePicture().
            chat.notification = n
            resolvedPictures.remove(identity)
            picturePreparationTokens.remove(id)
            if (id in requestedPictureIds) preparePicture(chat)
            while (chats.size > MAX_CHATS) {
                val oldest = chats.values.firstOrNull { !it.pinned } ?: break
                chats.remove(oldest.key)
                requestedPictureIds.remove(oldest.id)
                picturePreparationTokens.remove(oldest.id)
                resolvedPictures.remove(oldest.key)
                if (open) enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'D'.code.toByte(), oldest.id.toByte()))
            }
            chat
        }
    }

    /**
     * Android removes a status-bar notification when the user swipes it away, but that must not
     * delete the matching conversation from Watch Replies. Keep its messages and RemoteInput
     * PendingIntent in the inbox so the user can still open the thread and answer it afterwards.
     * A later notification for the same conversation refreshes the action; the existing inbox
     * capacity and the user's Ignore list remain the only automatic removal paths.
     */
    fun onRemoved(sbn: StatusBarNotification) {
        if (appOf(sbn.packageName) == 0) return
        // Deliberately retain the Chat. Dismissing a notification is not deleting a conversation.
    }

    private fun freeId(): Int {
        val used = chats.values.map { it.id }.toSet()
        return (1..255).first { it !in used }
    }

    private fun senderPerson(message: Bundle): android.app.Person? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return message.getParcelable<android.app.Person>("sender_person")
            ?: message.getParcelable<android.app.Person>("person")
    }

    private fun senderName(message: Bundle): String {
        val legacy = message.getCharSequence("sender")?.toString()?.takeIf { it.isNotBlank() }
        if (legacy != null) return legacy
        return senderPerson(message)?.name?.toString().orEmpty()
    }

    private val SELF_WORDS = setOf("you", "me", "أنت", "انت", "أنا", "du", "tu", "tú", "vous", "ты", "あなた", "你", "你")

    /** True when this message in a notification was written by the phone's owner (not the other side). */
    internal fun isMine(m: Bundle, ex: Bundle): Boolean {
        val legacy = m.getCharSequence("sender")?.toString()?.trim()
        val person = senderPerson(m)
        val self: android.app.Person? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            ex.getParcelable<android.app.Person>("android.messagingUser") else null
        if (person != null && self != null) {
            val pk = person.key; val sk = self.key
            if (pk != null && sk != null && pk == sk) return true
            val pn = person.name?.toString(); val sn = self.name?.toString()
            if (!pn.isNullOrBlank() && pn == sn && pk == null) return true
        }
        val selfName = ex.getCharSequence("android.selfDisplayName")?.toString()?.trim()
        if (person == null && legacy.isNullOrEmpty()) return true // MessagingStyle: no sender = me
        val n = (legacy ?: person?.name?.toString())?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (n.isEmpty()) return person == null
        if (!selfName.isNullOrBlank() && n == selfName.lowercase(Locale.ROOT)) return true
        return n in SELF_WORDS
    }

    private fun senderIdentity(message: Bundle): String {
        val person = senderPerson(message)
        return person?.uri?.toString()?.takeIf { it.isNotBlank() }
            ?: person?.key?.takeIf { it.isNotBlank() }
            ?: person?.name?.toString()?.takeIf { it.isNotBlank() }
            ?: message.getCharSequence("sender")?.toString().orEmpty()
    }

    /**
     * Preserve line breaks that belong to one Android notification message. The watch protocol
     * uses a separate private record separator, so LF/CR must remain layout breaks inside a bubble.
     */
    internal fun normalizeMessageLines(s: String): String =
        s.replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace('\u2028', '\n')
            .replace('\u2029', '\n')
            .replace('\u001E', ' ')
            .replace('\t', ' ')
            .trim()

    /** Truncates UTF-8 text to [max] bytes without splitting a Unicode character. */
    internal fun fitUtf8(s: String, max: Int): String {
        if (max <= 0) return ""
        val bytes = s.toByteArray(Charsets.UTF_8)
        if (bytes.size <= max) return s
        var end = max.coerceAtMost(bytes.size)
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8).trimEnd()
    }

    // ---- frames from WatchApp ----

    /** A ping said which app slot runs. True if it is the Replies app (Watch Music then ignores it). */
    fun onPing(p: ByteArray): Boolean {
        if (p.size < 3) return false
        val s = p[1].toInt() and 0xFF
        if (s != slot) {
            // another app runs now: the Replies app is closed, and its acks are no longer ours
            if (open && s != 0xFF && (p[2].toInt() and 1) != 0) closeRepliesApp()
            return false
        }
        if ((p[2].toInt() and 1) == 0) closeRepliesApp()
        return true
    }

    /** Watch Music said hello from [s]: that slot is not the Replies app (an app can be moved). */
    fun musicHello(s: Int) {
        if (open) AppLogger.log("Replies", "Watch Music said hello: Replies closed")
        closeRepliesApp()
    }

    private fun setFocusedChat(watchSlot: Int, id: Int) {
        // A fresh heartbeat proves the watch app is alive, even after a brief BLE reconnect.
        if (!open) hello(watchSlot)
        slot = watchSlot
        focusedChatId = id
        if (id != 0) {
            requestedPictureIds.clear() // detail/keyboard does not need inbox avatar transfers
            pruneUnrequestedPictureQueue()
        }
        focusedChatKey = if (id == 0) null else chats.values.firstOrNull { it.id == id }?.key
        focusedAtElapsed = SystemClock.elapsedRealtime().coerceAtLeast(1L)
        handler.postDelayed({ expireFocusIfStale() }, FOCUS_TIMEOUT_MS + 250L)
    }

    private fun expireFocusIfStale() {
        if (!open || focusedAtElapsed == 0L) return
        val age = SystemClock.elapsedRealtime() - focusedAtElapsed
        if (age < 0L || age > FOCUS_TIMEOUT_MS) closeRepliesApp()
    }

    private fun clearFocusedChat() {
        focusedChatId = 0
        focusedChatKey = null
        focusedAtElapsed = 0L
    }

    private fun closeRepliesApp() {
        val wasOpen = open
        open = false
        slot = -1
        clearQueue()
        requestedPictureIds.clear()
        picturePreparationTokens.clear()
        clearFocusedChat()
        windows.clear()
        if (wasOpen) {
            LangPacks.onWatchClosed()
            WidgetPush.appClosed() // the watch tile may say "none" while chats wait
        }
    }

    private fun isFocusedChat(chat: Chat): Boolean {
        if (!open || focusedChatId == 0 || focusedChatKey == null || focusedAtElapsed == 0L) return false
        val age = SystemClock.elapsedRealtime() - focusedAtElapsed
        if (age < 0L || age > FOCUS_TIMEOUT_MS) { closeRepliesApp(); return false }
        return chat.id == focusedChatId && chat.key == focusedChatKey
    }

    fun onEvent(s: Int, d: ByteArray) {
        // the watch microphone: about 33 of these a second, so no log line each
        if (d.size >= 7 && d[2].toInt() == 'a'.code) {
            PhoneDictationService.audio(d[3].toInt() and 0xFF, d.copyOfRange(4, d.size))
            return
        }
        AppLogger.log("Replies", "from watch: ${d.size} bytes, kind ${d[2].toInt().toChar()}")
        when (d[2].toInt().toChar()) {
            'h' -> handler.post { hello(s) }
            'v' -> { val copy = d.copyOf(); handler.post { onPictureReply(copy) } }
            'x' -> if (d.size >= 5) { val copy = d.copyOf(); handler.post { reply(copy) } }
            'm' -> {
                val language = when (if (d.size >= 4) d[3].toInt().toChar() else 'e') { 'a' -> "ar-EG"; 'h' -> "hi-IN"; 'i' -> "it-IT"; 'd' -> "de-DE"; 'r' -> "ru-RU"; 't' -> "test"; else -> "en-US" }
                if (app != null || MediaListenerService.instance != null) PhoneDictationService.toggle(language, app ?: MediaListenerService.instance?.applicationContext) else voiceStatus(2)
            }
            'f' -> if (d.size >= 4) handler.post { setFocusedChat(s, d[3].toInt() and 0xFF) }
            'z' -> handler.post { closeRepliesApp() }
            'q' -> { val copy = d.copyOf(); (app ?: MediaListenerService.instance?.applicationContext)?.let { c -> handler.post { LangPacks.onList(c, copy) } } }
            'H' -> if (d.size >= 6) { val copy = d.copyOf(); handler.post { page(copy) } }
            'p' -> if (d.size >= 5) { val id = d[3].toInt() and 0xFF; val on = d[4].toInt() != 0; handler.post { setPinned(id, on) } }
            'd' -> if (d.size >= 4) { val id = d[3].toInt() and 0xFF; handler.post { dismissFromWatch(id) } }
        }
    }

    /** State: 0 ready, 1 listening, 2 error. */
    private fun setPinned(id: Int, on: Boolean) {
        val chat = chats.values.firstOrNull { it.id == id } ?: return
        chat.pinned = on
        app?.let { savePin(it, chat.aliases + chat.key, on) }
        AppLogger.log("Replies", "${if (on) "pinned" else "unpinned"} ${chat.name}")
    }

    /** Remove a card from Watch Replies only. The Android notification itself remains untouched. */
    private fun dismissFromWatch(id: Int) {
        val chat = chats.values.firstOrNull { it.id == id } ?: return
        val context = app ?: MediaListenerService.instance?.applicationContext
        if (context != null) {
            val dismissed = dismissedKeys(context)
            dismissed.add(chat.key)
            dismissed.addAll(chat.aliases)
            saveDismissedKeys(context, dismissed)
        }
        chats.remove(chat.key)
        requestedPictureIds.remove(id)
        picturePreparationTokens.remove(id)
        resolvedPictures.remove(chat.key)
        windows.remove(id)
        if (open) {
            enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'D'.code.toByte(), id.toByte()))
            removePicture(id)
        }
        AppLogger.log("Replies", "dismissed inbox card ${chat.name} from the watch")
    }

    /** Re-download the selected app's own icon and every known sender portrait for that package. */
    fun restartIcons(context: Context, packages: Set<String>) {
        dispatch {
            val appContext = context.applicationContext
            packages.forEach { packageName ->
                val matches = chats.values.filter { it.packageName == packageName }
                matches.forEach { chat ->
                    resolvedPictures.remove(chat.key)
                    picturePreparationTokens.remove(chat.id)
                    if (open) removePicture(chat.id)
                }
                Avatars.restartPackageIcons(
                    appContext, packageName, matches.map { it.key to it.notification }
                ) {
                    handler.post {
                        matches.forEach { chat ->
                            if (chats[chat.key]?.id == chat.id) {
                                resolvedPictures.remove(chat.key)
                                picturePreparationTokens.remove(chat.id)
                                preparePicture(chat, requireVisible = false)
                            }
                        }
                    }
                }
            }
        }
    }

    fun voiceStatus(state: Int) {
        handler.post {
            if (open) enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'S'.code.toByte(), state.coerceIn(0, 2).toByte()))
        }
    }

    /** Sends a UTF-8-safe transcript in at most two 100-byte pieces for the watch's editable draft. */
    fun voiceText(text: String, partial: Boolean = false) {
        // a partial (live words while the person still talks) shows the latest words only; bit 6 of the flags marks it
        val bytes = fitUtf8(if (partial) text.trim().takeLast(90) else text.trim(), 200).toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) { if (!partial) voiceStatus(2); return }
        handler.post {
            if (!open) return@post
            var offset = 0
            var index = 0
            while (offset < bytes.size && index < 2) {
                var end = if (index == 1) bytes.size else minOf(offset + 100, bytes.size)
                while (end < bytes.size && end > offset && (bytes[end].toInt() and 0xC0) == 0x80) end--
                if (end == offset) end = minOf(offset + 100, bytes.size)
                val last = end == bytes.size
                val flags = (index and 15) or (if (last) 0x80 else 0) or (if (partial) 0x40 else 0)
                enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'T'.code.toByte(), flags.toByte()) + bytes.copyOfRange(offset, end))
                offset = end
                index++
            }
        }
    }

    // ---- sending: one message at a time, each acknowledged ----

    private val queue = ArrayDeque<ByteArray>()
    // Resource packs are background traffic. Keep them out of the live message FIFO so
    // a font/language download can never put acknowledged packets in front of a new chat.
    private val resourceQueue = ArrayDeque<ByteArray>()
    private var pictureBurstId = -1
    private var activePictureId = -1
    private var activePictureHash = 0
    private var activePictureOwner: String? = null
    private data class AwaitingPicture(val hash: Int, val owner: String?)
    private val awaitingPictureStore = Array(16) { ArrayDeque<AwaitingPicture>() }
    private var inFlight: ByteArray? = null
    private var tries = 0
    private val timeout = Runnable { onTimeout() }

    /** Tells the watch which two keyboards Space switches between (see RepliesIgnoreConfig.kb1). */
    fun sendKeyboards() {
        MediaListenerService.instance?.applicationContext?.let { RepliesIgnoreConfig.loadKeyboards(it) }
        val packet = byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'K'.code.toByte(),
            RepliesIgnoreConfig.kb1.toByte(), RepliesIgnoreConfig.kb2.toByte())
        dispatch { enqueue(packet) }
    }

    /** Tells the watch how big to draw text and bubbles (percent). */
    fun sendLook() {
        MediaListenerService.instance?.applicationContext?.let { if (RepliesIgnoreConfig.lookText == 100 && RepliesIgnoreConfig.lookBubble == 100) RepliesIgnoreConfig.loadLook(it) }
        enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'W'.code.toByte(),
            RepliesIgnoreConfig.lookText.toByte(), RepliesIgnoreConfig.lookBubble.toByte()))
    }

    private fun enqueue(m: ByteArray) {
        queue.addLast(m)
        pump()
    }

    /** A language pack message for the watch; kept below live text and above optional avatar bulk transfer. */
    fun sendPack(m: ByteArray) {
        dispatch {
            if (!open) return@dispatch
            // Resource-list queries go to the front of the resource lane, never behind a whole pack.
            if (m.size >= 4 && m[3].toInt() == 4) resourceQueue.addFirst(m) else resourceQueue.addLast(m)
            pump()
        }
    }

    /** Drop a resource-list retry that was queued but not yet transmitted after a list arrived late. */
    fun cancelQueuedPackQueries() {
        dispatch {
            resourceQueue.removeAll { it.size >= 4 && it[0] == 'r'.code.toByte() && it[1] == '1'.code.toByte() &&
                it[2] == 'P'.code.toByte() && (it[3].toInt() and 0xFF) == 4 }
            pump()
        }
    }

    private fun pump() {
        if (!open || inFlight != null) return
        // If the user has moved to another card, discard every unsent chunk for the old image.
        // At most the single packet already in flight can finish; image traffic never builds a backlog.
        pruneUnrequestedPictureQueue()
        // Live messages always win. Resource verification/download follows next because the watch
        // cannot leave its preparation screen until required packs are ready. Avatar chunks are
        // last: they can pause between ACKs and must never hold up message text.
        val m = when {
            queue.isNotEmpty() -> queue.removeFirstOrNull()
            resourceQueue.isNotEmpty() -> resourceQueue.removeFirstOrNull()
            pictureQueue.isNotEmpty() -> pictureQueue.removeFirstOrNull()
            else -> null
        } ?: return
        val kind = m.getOrNull(2)?.toInt()?.toChar()
        val isPicture = kind == 'G' || kind == 'V'
        if (isPicture) {
            val id = m[3].toInt() and 0xFF
            val pictureSlot = id and 15
            if (kind == 'G' && m.size >= 12) {
                pictureBurstId = id
                activePictureId = id
                activePictureHash = (m[4].toInt() and 0xFF) or
                    ((m[5].toInt() and 0xFF) shl 8) or
                    ((m[6].toInt() and 0xFF) shl 16) or
                    ((m[7].toInt() and 0xFF) shl 24)
                activePictureOwner = queuedPictureOwner[pictureSlot]
            }
            if (kind == 'V' && m.size >= 5 && (m[4].toInt() and 0x80) != 0) {
                if (activePictureId == id && activePictureHash != 0) {
                    // The store reply can arrive after the next packet has already been acknowledged; keep
                    // per-slot FIFO snapshots so a late reply cannot confirm a newer picture by mistake.
                    awaitingPictureStore[pictureSlot].addLast(AwaitingPicture(activePictureHash, activePictureOwner))
                }
                activePictureId = -1
                activePictureHash = 0
                activePictureOwner = null
                pictureBurstId = -1
            }
        }
        inFlight = m
        tries = 0
        transmit()
    }

    private fun transmit() {
        val m = inFlight ?: return
        AppLogger.log("Replies", "to watch: kind ${m[2].toInt().toChar()}, ${m.size} bytes, try $tries")
        WatchLink.appFrame(MSG, byteArrayOf(0xFF.toByte()) + m)
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 1500)
    }

    private fun failInFlight(packet: ByteArray, reason: String) {
        handler.removeCallbacks(timeout)
        if (LangPacks.isResourcePacket(packet)) {
            LangPacks.onTransportFailure(packet, reason)
            // A failed background resource must not discard already-queued messages or portraits.
            resourceQueue.clear()
            inFlight = null
            tries = 0
            pump()
        } else {
            clearQueue()
        }
    }

    private fun onTimeout() {
        val packet = inFlight ?: return
        if (++tries > 3) {
            failInFlight(packet, "The watch stopped acknowledging resource data. Reopen Watch Replies to retry.")
        } else transmit()
    }

    private fun clearQueue() {
        handler.removeCallbacks(timeout)
        queue.clear()
        resourceQueue.clear()
        pictureQueue.clear()
        pictureBurstId = -1
        activePictureId = -1
        activePictureHash = 0
        activePictureOwner = null
        awaitingPictureStore.forEach { it.clear() }
        queuedPicture.fill(0)
        queuedPictureOwner.fill(null)
        inFlight = null
    }

    /** An ack arrived; true if the Replies app is the one running (Watch Music then ignores it). */
    fun onAck(p: ByteArray): Boolean {
        if (!open || inFlight == null) return false // not ours: Watch Music's acks must pass
        handler.post {
            when (if (p.isNotEmpty()) p[0].toInt() and 0xFF else 0) {
                0 -> {
                    handler.removeCallbacks(timeout)
                    inFlight?.let(LangPacks::onPacketAck)
                    inFlight = null
                    pump()
                }
                8, 9 -> { handler.removeCallbacks(timeout); handler.postDelayed({ transmit() }, 80) } // inbox full / popup
                else -> {
                    val failed = inFlight ?: return@post
                    failInFlight(failed, "The watch rejected a resource packet. Reopen Watch Replies to retry.")
                }
            }
        }
        return true
    }

    // ---- sender pictures ----
    // A slot is (chat id and 15), as on the watch. Fingerprint 0 means no picture.

    private val pictureQueue = ArrayDeque<ByteArray>()
    // App/contact images are optional inbox decoration. Only prepare a watch transfer after the watch
    // asks for the card the user has stopped on; this prevents eight icon downloads competing with scrolling.
    private val requestedPictureIds = linkedSetOf<Int>()
    private var watchPictures: IntArray? = null // what the watch says it holds; null until it has said
    private val queuedPicture = IntArray(16)
    private val pictureRetries = IntArray(16)
    private val queuedPictureOwner = arrayOfNulls<String>(16)
    // Presence in this map means extraction/cache lookup has finished. A null value is a completed miss.
    private val resolvedPictures = HashMap<String, Avatars.Picture?>()
    private val picturePreparationTokens = HashMap<Int, Long>()
    private var nextPicturePreparationToken = 1L

    private fun slotPrefs() = app?.getSharedPreferences("replies_pictures", Context.MODE_PRIVATE)

    /** Extract only the selected card's avatar/app icon; off-screen notifications stay text-only. */
    private fun preparePicture(c: Chat, requireVisible: Boolean = true) {
        if (requireVisible && (!open || c.id !in requestedPictureIds)) return
        if (resolvedPictures.containsKey(c.key)) {
            if (c.id in requestedPictureIds) syncPicture(c)
            return
        }
        // Avatars.prepare may callback twice (cached image first, fresh notification image second).
        // Keep its token until a newer notification replaces it or the session closes.
        if (picturePreparationTokens.containsKey(c.id)) return
        val context = app ?: MediaListenerService.instance?.applicationContext ?: return
        val notification = c.notification ?: run {
            // A notification may have been dismissed after we retained the chat. Its last image cache
            // can still be read by Avatars.prepare, but we need the source Notification for extraction.
            AppLogger.log("Replies", "no retained notification for lazy picture ${c.id}")
            return
        }
        val token = nextPicturePreparationToken++
        picturePreparationTokens[c.id] = token
        Avatars.prepare(context, c.key, c.packageName, notification) { picture, request ->
            handler.post {
                if (picturePreparationTokens[c.id] == token && Avatars.isCurrent(c.key, request)) {
                    resolvedPictures[c.key] = picture
                    chats[c.key]?.let { current ->
                        if (open && current.id in requestedPictureIds) syncPicture(current)
                    }
                }
            }
        }
    }

    /** Drop queued image chunks for cards which are no longer selected. */
    private fun pruneUnrequestedPictureQueue() {
        val keep = requestedPictureIds.toSet()
        val discarded = pictureQueue.filter { packet ->
            packet.size < 4 || (packet[3].toInt() and 0xFF) !in keep
        }.mapNotNull { it.getOrNull(3)?.toInt()?.and(0xFF) }.toSet()
        pictureQueue.removeAll { packet -> packet.size < 4 || (packet[3].toInt() and 0xFF) !in keep }
        discarded.forEach { id ->
            val pictureSlot = id and 15
            val slotStillRequested = requestedPictureIds.any { (it and 15) == pictureSlot }
            if (!slotStillRequested && queuedPicture[pictureSlot] != 0) {
                queuedPicture[pictureSlot] = 0
                queuedPictureOwner[pictureSlot] = null
            }
        }
        if (pictureBurstId >= 0 && pictureBurstId !in keep && inFlight == null) pictureBurstId = -1
        if (activePictureId >= 0 && activePictureId !in keep && inFlight == null) {
            activePictureId = -1
            activePictureHash = 0
            activePictureOwner = null
            pictureBurstId = -1
        }
    }

    private fun pictureMessage(kind: Char, id: Int, rest: ByteArray) =
        byteArrayOf('r'.code.toByte(), '1'.code.toByte(), kind.code.toByte(), id.toByte()) + rest

    private fun forgetQueued(id: Int) {
        pictureQueue.removeAll { (it[3].toInt() and 0xFF) == id }
        if (pictureBurstId == id) pictureBurstId = -1
        queuedPicture[id and 15] = 0
        queuedPictureOwner[id and 15] = null
    }

    private fun removePicture(id: Int) {
        val pictureSlot = id and 15
        forgetQueued(id)
        awaitingPictureStore[pictureSlot].clear()
        if (activePictureId == id) {
            activePictureId = -1
            activePictureHash = 0
            activePictureOwner = null
            pictureBurstId = -1
        }
        watchPictures?.set(pictureSlot, 0)
        slotPrefs()?.edit()?.remove("slot${id and 15}")?.remove("owner${id and 15}")?.apply()
        enqueue(pictureMessage('V', id, byteArrayOf(0xFF.toByte())))
    }

    /**
     * Synchronize only after both sides' state is known. This is deliberately not called while Android is still
     * decoding a notification: treating a pending/null image as stale used to erase good pictures at every startup.
     */
    private fun syncPicture(c: Chat) {
        val heldPictures = watchPictures ?: return // wait for the watch's authoritative r1vI index
        if (!open || c.id !in requestedPictureIds) return
        if (!resolvedPictures.containsKey(c.key)) return // extraction/cache lookup is still running
        val slot = c.id and 15
        val picture = resolvedPictures[c.key]
        val held = heldPictures[slot]
        val owner = slotPrefs()?.getString("owner$slot", null)

        if (picture != null) {
            // A cached portrait can be delivered first and then refreshed from the notification. If that
            // refresh says the watch already has the latest hash, cancel any older queued copy or queue a
            // restore after an older transfer that has already started.
            if (queuedPicture[slot] != 0 && queuedPicture[slot] != picture.hash) forgetQueued(c.id)
            val activeMismatch = activePictureId == c.id && activePictureHash != 0 && activePictureHash != picture.hash
            val awaitingMismatch = awaitingPictureStore[slot].any { it.hash != picture.hash }
            if (held == picture.hash && !activeMismatch && !awaitingMismatch) {
                slotPrefs()?.edit()?.putString("owner$slot", c.key)?.apply()
                return
            }
            sendPicture(c, picture)
        } else if (held != 0 && owner != c.key) {
            // Chat IDs can be reassigned after the phone process restarts. An ownerless legacy slot is therefore
            // not safe to show for a different chat; clear it only after this chat's lookup has fully completed.
            removePicture(c.id)
        }
    }

    private fun sendPicture(c: Chat, picture: Avatars.Picture) {
        val held = watchPictures ?: return
        if (!open) return
        val slot = c.id and 15
        val sameQueued = queuedPicture[slot] == picture.hash
        val sameActive = activePictureId == c.id && activePictureHash == picture.hash
        val sameAwaiting = awaitingPictureStore[slot].any { it.hash == picture.hash }
        val olderTransferCanOverwrite = (activePictureId == c.id && activePictureHash != 0 && activePictureHash != picture.hash) ||
            awaitingPictureStore[slot].any { it.hash != picture.hash }
        if (sameQueued || sameActive || sameAwaiting || (held[slot] == picture.hash && !olderTransferCanOverwrite)) {
            if (held[slot] == picture.hash || sameQueued) {
                slotPrefs()?.edit()?.putString("owner$slot", c.key)?.apply()
                if (sameQueued) queuedPictureOwner[slot] = c.key
            }
            return
        }
        forgetQueued(c.id)
        queuedPicture[slot] = picture.hash
        queuedPictureOwner[slot] = c.key
        pictureRetries[slot] = 0
        val h = picture.hash
        val n = picture.data.size
        pictureQueue.addLast(pictureMessage('G', c.id, byteArrayOf(
            h.toByte(), (h shr 8).toByte(), (h shr 16).toByte(), (h shr 24).toByte(),
            picture.q.toByte(), (picture.q shr 8).toByte(), n.toByte(), (n shr 8).toByte())))
        val count = (n + PIECE - 1) / PIECE
        for (i in 0 until count) {
            val part = picture.data.copyOfRange(i * PIECE, minOf((i + 1) * PIECE, n))
            val index = i or (if (i == count - 1) 0x80 else 0)
            pictureQueue.addLast(pictureMessage('V', c.id, byteArrayOf(index.toByte()) + part))
        }
        pump()
    }

    /** "r1vI" lists stored hashes. "r1vK" / "r1vN" include the exact transfer hash they refer to. */
    private fun pictureReplyHash(d: ByteArray): Int? {
        if (d.size < 10) return null // compatibility with the older six-byte reply
        return (d[6].toInt() and 0xFF) or
            ((d[7].toInt() and 0xFF) shl 8) or
            ((d[8].toInt() and 0xFF) shl 16) or
            ((d[9].toInt() and 0xFF) shl 24)
    }

    private fun onPictureReply(d: ByteArray) {
        if (d.size < 4) return
        when (d[3].toInt().toChar()) {
            'I' -> if (d.size >= 4 + 16 * 4) {
                watchPictures = IntArray(16) { i -> (0..3).fold(0) { v, b -> v or ((d[4 + 4 * i + b].toInt() and 0xFF) shl (8 * b)) } }
                pictureRetries.fill(0)
                requestedPictureIds.toList().forEach { id ->
                    chats.values.firstOrNull { it.id == id }?.let { chat ->
                        if (resolvedPictures.containsKey(chat.key)) syncPicture(chat)
                    }
                }
            }
            // The watch asks for the currently visible inbox card after scrolling has stopped.
            'R' -> if (d.size >= 5) {
                val id = d[4].toInt() and 0xFF
                val chat = chats.values.firstOrNull { it.id == id }
                if (chat != null) {
                    requestedPictureIds.clear()
                    requestedPictureIds += id
                    pruneUnrequestedPictureQueue()
                    preparePicture(chat)
                }
            }
            // The user began moving again. Stop queuing optional image chunks immediately; at most
            // the one packet already in flight can finish before message traffic resumes.
            'C' -> {
                requestedPictureIds.clear()
                pruneUnrequestedPictureQueue()
                pump()
            }
            'K' -> if (d.size >= 5) {
                val id = d[4].toInt() and 0xFF
                val pictureSlot = id and 15
                val hash = pictureReplyHash(d)?.takeIf { it != 0 }
                val pending = awaitingPictureStore[pictureSlot]
                val stored = if (hash != null) {
                    pending.firstOrNull { it.hash == hash }?.also { pending.remove(it) }
                } else pending.removeFirstOrNull()
                if (stored != null) {
                    watchPictures?.set(pictureSlot, stored.hash)
                    slotPrefs()?.edit()?.let { editor ->
                        editor.putInt("slot$pictureSlot", stored.hash)
                        if (stored.owner != null) editor.putString("owner$pictureSlot", stored.owner)
                        editor.apply()
                    }
                    // Clear the queued marker only if it still describes this exact transfer. A newer
                    // picture may already be waiting for the same slot.
                    if (queuedPicture[pictureSlot] == stored.hash && queuedPictureOwner[pictureSlot] == stored.owner) {
                        queuedPicture[pictureSlot] = 0
                        queuedPictureOwner[pictureSlot] = null
                    }
                    pictureRetries[pictureSlot] = 0
                    AppLogger.log("Replies", "picture stored for chat $id (${stored.hash})")
                } else {
                    AppLogger.log("Replies", "ignored unmatched picture acknowledgement for chat $id")
                }
            }
            'N' -> if (d.size >= 5) {
                val id = d[4].toInt() and 0xFF
                val pictureSlot = id and 15
                val failedHash = pictureReplyHash(d)?.takeIf { it != 0 }
                val pending = awaitingPictureStore[pictureSlot]
                // The watch now echoes the fingerprint in every K/NAK. Match that exact transfer even if
                // another picture for this chat has already started or is waiting in the queue.
                if (failedHash != null) {
                    pending.firstOrNull { it.hash == failedHash }?.let { pending.remove(it) }
                    if (activePictureId == id && activePictureHash == failedHash) {
                        activePictureId = -1
                        activePictureHash = 0
                        activePictureOwner = null
                    }
                    if (queuedPicture[pictureSlot] == failedHash) forgetQueued(id)
                } else {
                    // Compatibility fallback for a six-byte reply from an older watch build.
                    if (activePictureId == id) {
                        activePictureId = -1
                        activePictureHash = 0
                        activePictureOwner = null
                    } else if (pending.isNotEmpty()) pending.removeLast()
                    forgetQueued(id)
                }
                if (++pictureRetries[pictureSlot] <= 2) chats.values.firstOrNull { it.id == id }?.let { syncPicture(it) }
                else AppLogger.log("Replies", "picture for chat $id given up")
            }
        }
    }

    // ---- the watch app ----

    private fun hello(s: Int) {
        slot = s
        open = true
        clearFocusedChat()
        AppLogger.log("Replies", "hello from the Replies app (slot $s), ${chats.size} chats")
        clearQueue()
        requestedPictureIds.clear()
        picturePreparationTokens.clear()
        windows.clear()
        watchPictures = null // the watch reports what it holds right after this
        resolvedPictures.clear() // re-resolve active notifications before changing any persistent watch slot
        // chats whose notifications came before this process listened are still on the phone: take them in
        try { MediaListenerService.instance?.let { l -> l.activeNotifications?.sortedBy { it.postTime }?.forEach { loadOne(l.applicationContext, it, fromActiveScan = true) } } } catch (e: Exception) { AppLogger.logError("Replies", "active", e) }
        enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'C'.code.toByte()))
                sendLook()
                sendKeyboards()
                LangPacks.sync(app) // core font, six built-in app icons and selected language packs
        val bytes = ArrayList<Byte>()
        bytes.addAll(listOf('r'.code.toByte(), '1'.code.toByte(), 'Q'.code.toByte(), QUICK.size.toByte()))
        val mine = app?.let { c -> NotificationForwarder.quickReplies(c).map { fitUtf8(it, 24) }.filter { it.isNotBlank() }.take(3) }.orEmpty().ifEmpty { QUICK }
        bytes[3] = mine.size.toByte()
        for (t in mine) { val b = t.toByteArray(); bytes.add(b.size.toByte()); bytes.addAll(b.toList()) }
        enqueue(bytes.toByteArray())
        for (c in chats.values) shown(c).forEach { enqueue(listMessage(c, it.first, it.second)); restOfMessage(c, it.first).forEach { p -> enqueue(p) } }
    }

    /**
     * Send the current notification messages immediately. Saved history is fetched only when the
     * user scrolls back; querying SQLite for every chat here delayed the first visible messages.
     */
    // Keep the same four recent messages in the watch model for chats where persistent history is disabled.
    // Saved older history is still fetched in bounded pages only after the user scrolls back.
    private fun shown(c: Chat): List<Pair<String, Long>> = c.msgs.takeLast(4)

    private fun listMessage(c: Chat, msg: String = c.text, at: Long = c.at): ByteArray {
        val cal = Calendar.getInstance().apply { timeInMillis = at }
        val name = c.name.toByteArray(Charsets.UTF_8)
        val text = fitUtf8(normalizeMessageLines(msg), TEXT_MAX).toByteArray(Charsets.UTF_8) // first part; rest follows in r1M pieces
        // Bit 0x40 announces a 4-byte event timestamp fingerprint after the name. Bit 0x80 remains pinned.
        // The low 32 bits of Android's millisecond timestamp distinguish even same-second messages.
        // 0x40 = timestamp follows name, 0x80 = pinned, 0x20 = a real RemoteInput reply action exists.
        val canReply = c.intent != null && c.inputs.isNotEmpty()
        val appFlags = c.app or 0x40 or (if (canReply) 0x20 else 0) or (if (c.pinned) 0x80 else 0)
        val timestamp = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(at.toInt()).array()
        return byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'L'.code.toByte(), c.id.toByte(), appFlags.toByte(),
            cal.get(Calendar.HOUR_OF_DAY).toByte(), cal.get(Calendar.MINUTE).toByte(), name.size.toByte()) + name + timestamp + text
    }

    /** What follows [listMessage] for a message longer than its first TEXT_MAX bytes: the whole message in `r1M` pieces. */
    private fun restOfMessage(c: Chat, msg: String): List<ByteArray> {
        val all = msg.toByteArray(Charsets.UTF_8)
        if (all.size <= fitUtf8(msg, TEXT_MAX).toByteArray(Charsets.UTF_8).size) return emptyList()
        val n = (all.size + CHUNK - 1) / CHUNK
        return (0 until n).map { i ->
            val part = all.copyOfRange(i * CHUNK, minOf((i + 1) * CHUNK, all.size))
            byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'M'.code.toByte(), c.id.toByte(), ((i and 15) or (if (i == n - 1) 0x80 else 0)).toByte()) + part
        }
    }

    private val pieces = HashMap<Int, ByteArray>() // chat id -> text so far
    private var nextPiece = HashMap<Int, Int>()

    // What the watch holds of a chat's saved messages: it counts the newest `back` away, and holds `exp` messages (as last sent).
    private class Win(var back: Int = 0, var exp: Int = 0, var dir: Int = 0, var loading: Boolean = false)
    private val windows = HashMap<Int, Win>()

    /** d = "r1H" id dir n: load a four-message history batch off the UI/transport thread. */
    private fun page(d: ByteArray) {
        val id = d[3].toInt() and 0xFF
        val dir = d[4].toInt()
        val n = d[5].toInt() and 0xFF
        fun finish(more: Boolean = false) {
            enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'e'.code.toByte(), id.toByte(), dir.toByte(), if (more) 1 else 0))
            pump()
        }
        val ctx = app ?: run { finish(); return }
        val chat = chats.values.firstOrNull { it.id == id } ?: run { finish(); return }
        val g = MessageHistory.groupOf(chat.packageName) ?: run { finish(); return }
        if (!MessageHistory.enabled(ctx, g)) { finish(); return }
        val w = windows.getOrPut(id) { Win() }
        if (w.loading) return // the in-flight request will send its own completion marker

        val key = chat.key
        val limit: Int
        val offset: Int
        val nextBack: Int
        if (dir == 0) {
            nextBack = w.back + maxOf(0, w.exp - n) // account for newer entries that fell out of the watch's bounded window
            offset = nextBack + n
            limit = 4
        } else {
            limit = minOf(4, w.back)
            if (limit <= 0) { finish(); return }
            offset = w.back - limit
            nextBack = w.back
        }
        w.loading = true
        historyScope.launch {
            // Ask for one extra older row so the watch knows whether another batch exists without an empty follow-up read.
            val fetched = runCatching { MessageHistory.page(ctx, key, offset, if (dir == 0) limit + 1 else limit) }.getOrElse { emptyList() }
            val moreOlder = dir == 0 && fetched.size > limit
            val rows = fetched.take(limit)
            handler.post {
                val currentWindow = windows[id]
                val sameChat = open && currentWindow === w && chats.values.any { it.id == id && it.key == key }
                if (!sameChat) {
                    w.loading = false
                    enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'e'.code.toByte(), id.toByte(), dir.toByte(), 0))
                    pump()
                    return@post
                }
                w.loading = false
                fun packet(flag: Int, line: String) = byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'O'.code.toByte(), id.toByte(), flag.toByte()) + fitUtf8(line, TEXT_MAX).toByteArray(Charsets.UTF_8)
                val more: Boolean
                if (dir == 0) {
                    w.back = nextBack
                    rows.forEach { enqueue(packet(0, it)) } // newest first; each is prepended, leaving chronological order
                    w.exp = n + rows.size
                    w.dir = 0
                    more = moreOlder
                } else {
                    rows.reversed().forEach { enqueue(packet(1, it)) }
                    w.back = (w.back - rows.size).coerceAtLeast(0)
                    w.dir = 1
                    more = w.back > 0
                }
                // This marker is deliberately last: the watch can lay out and redraw one time per batch.
                enqueue(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'e'.code.toByte(), id.toByte(), dir.toByte(), if (more) 1 else 0))
                pump()
            }
        }
    }

    /** d = "r1x" id flags text...: a reply from the watch, in pieces. */
    private fun reply(d: ByteArray) {
        val id = d[3].toInt() and 0xFF
        val flags = d[4].toInt() and 0xFF
        val n = flags and 15
        val last = flags and 0x80 != 0
        val part = d.copyOfRange(5, d.size)
        if (n == 0) { pieces[id] = part; nextPiece[id] = 1 }
        else if (nextPiece[id] == n) { pieces[id] = (pieces[id] ?: ByteArray(0)) + part; nextPiece[id] = n + 1 }
        else { pieces.remove(id); nextPiece.remove(id); result(id, false); return } // a piece went missing
        if (!last) return
        val text = String(pieces.remove(id) ?: return, Charsets.UTF_8).trim()
        nextPiece.remove(id)
        result(id, text.isNotEmpty() && fire(id, text))
    }

    private fun result(id: Int, ok: Boolean) {
        AppLogger.log("Replies", "reply to chat $id: ${if (ok) "sent" else "failed"}")
        queue.addFirst(byteArrayOf('r'.code.toByte(), '1'.code.toByte(), 'R'.code.toByte(), id.toByte(), if (ok) 0 else 1))
        pump()
    }

    private fun fire(id: Int, text: String): Boolean {
        val c = chats.values.firstOrNull { it.id == id } ?: return false
        val ctx = app ?: return false
        val replyIntent = c.intent ?: return false
        val inputs = c.inputs
        if (inputs.isEmpty()) return false
        return try {
            val intent = Intent()
            val results = Bundle()
            inputs.forEach { results.putCharSequence(it.resultKey, text) }
            RemoteInput.addResultsToIntent(inputs, intent, results)
            // The chat record and its optional reply action are retained independently of the status-bar row.
            replyIntent.send(ctx, 0, intent)
            MessageHistory.groupOf(c.packageName)?.let { g ->
                if (MessageHistory.enabled(ctx, g)) {
                    val historyKey = c.key
                    val sentLine = "\u0001" + text to System.currentTimeMillis()
                    historyScope.launch { MessageHistory.add(ctx, g, historyKey, listOf(sentLine)) }
                }
            } // my reply, kept as mine
            AppLogger.log("Replies", "Replied to ${c.name} (${c.key})")
            true
        } catch (e: Exception) {
            AppLogger.logError("Replies", "reply", e)
            false
        }
    }
}
