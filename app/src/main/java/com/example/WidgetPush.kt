package com.example

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the Watch Replies widget tile up to date while the app is closed on the watch.
 *
 * The watch app can only write its tile while it runs. The watch's stub has a PUSH command (0x90A8, stub 8+) that lets
 * the phone write the same tile record without the app running, so every time the phone's chat notifications change
 * this counts them ("2 WhatsApp") and pushes just that small text. The full messages still only go over when the app
 * is opened. The watch accepts one write per minute, so changes are batched and the same text is never sent twice.
 */
object WidgetPush {
    private const val TITLE = "Watch Replies"
    private const val DEBOUNCE_MS = 4_000L
    private val NAMES = arrayOf("WhatsApp", "Messenger", "Telegram", "Instagram", "X", "Discord")
    // the same apps, in the same order, as the watch app's tile
    private val PACKAGES = mapOf(
        "com.whatsapp" to 0, "com.whatsapp.w4b" to 0,
        "com.facebook.orca" to 1, "com.facebook.mlite" to 1,
        "org.telegram.messenger" to 2, "org.telegram.messenger.web" to 2, "org.telegram.plus" to 2,
        "com.instagram.android" to 3, "com.instagram.barcelona" to 3,
        "com.twitter.android" to 4, "com.twitter.android.lite" to 4,
        "com.discord" to 5
    )

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val job = Runnable { scope.launch { pushNow() } }

    // per watch connection
    private var session: FmcKSession? = null
    private var slot = -1
    private var stubOk = false
    private var lastRecord: ByteArray? = null
    private var failures = 0

    /** The chat notifications changed (or the phone just connected): look again soon. */
    fun schedule(delayMs: Long = DEBOUNCE_MS) {
        handler.removeCallbacks(job)
        handler.postDelayed(job, delayMs)
    }

    /**
     * The watch app was closed. While it ran, changes were not pushed (it keeps its own tile), and when it closes it
     * writes its own tile, which may say "No new messages" while chats are waiting. So forget what was sent and push again.
     */
    fun appClosed() {
        lastRecord = null
        failures = 0
        schedule(2_500L)
    }

    /** A new watch connection: forget what was learnt about the old one. */
    fun sessionChanged() {
        session = null; slot = -1; stubOk = false; lastRecord = null; failures = 0
        schedule(1_500L)
    }

    private suspend fun pushNow() = lock.withLock<Unit> {
        val context = MediaListenerService.instance?.applicationContext ?: return@withLock
        // while the app runs it keeps its own tile (and reading a chat there clears it)
        if (Replies.isOpen()) return@withLock
        val active = FmcSharedConnection.activeSession() ?: return@withLock
        val un = counts(context) ?: return@withLock
        val record = record(valueOf(un))
        if (active !== session) { session = active; slot = -1; stubOk = false; lastRecord = null }
        if (lastRecord?.contentEquals(record) == true) return@withLock
        try {
            if (!stubOk) {
                val version = active.stubVersion()
                if (version < 8) {
                    AppLogger.log("WidgetPush", "watch stub $version is too old to push a widget (needs 8)")
                    return@withLock
                }
                stubOk = true
            }
            if (slot < 0) {
                // the slot is read from the watch, never guessed: another app could sit where Replies was
                slot = FmcSharedConnection.installedApps(active, 5_000L).firstOrNull { it.name.trim().equals(WatchInstalledApps.WATCH_REPLIES, true) }?.slot ?: -1
                if (slot < 0) { AppLogger.log("WidgetPush", "Watch Replies is not installed on the watch"); return@withLock }
            }
            val (status, wait) = active.pushWidget(slot, record)
            when (status) {
                0 -> { lastRecord = record; failures = 0; AppLogger.log("WidgetPush", "widget updated: ${valueOf(un).replace('\n', '/')}") }
                0x0A -> schedule(wait.coerceIn(1_000L, 120_000L) + 500L) // written less than a minute ago: try again after the wait
                7 -> { slot = -1; AppLogger.log("WidgetPush", "no app in that slot any more"); retryLater() }
                else -> { AppLogger.log("WidgetPush", "watch refused the widget (status $status)"); retryLater() }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.log("WidgetPush", "push failed: ${e.message ?: e.javaClass.simpleName}")
            retryLater()
        }
    }

    /** A failed push is tried again a few times (30 s, 60 s, 90 s), not forever. */
    private fun retryLater() {
        failures++
        if (failures <= 3) schedule(30_000L * failures)
    }

    /** Unread messages per app (index as in NAMES), from the chat notifications that are on the phone right now. */
    @Suppress("DEPRECATION")
    private fun counts(context: Context): IntArray? {
        val listener = MediaListenerService.instance ?: return null
        val notifications = try { listener.activeNotifications } catch (e: Exception) { null } ?: return null
        val un = IntArray(NAMES.size)
        for (sbn in notifications) {
            val app = PACKAGES[sbn.packageName] ?: continue
            if (RepliesIgnoreConfig.isIgnored(context, sbn.packageName)) continue
            val n = sbn.notification ?: continue
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) continue
            // only chats that can be answered, like the watch app
            if (n.actions?.any { !it.remoteInputs.isNullOrEmpty() } != true) continue
            val ex = n.extras ?: continue
            var seen = 0
            var theirs = 0
            ex.getParcelableArray(Notification.EXTRA_MESSAGES)?.forEach { p ->
                val m = p as? Bundle ?: return@forEach
                if (m.getCharSequence("text").isNullOrBlank()) return@forEach
                seen++
                if (!Replies.isMine(m, ex)) theirs++
            }
            if (seen > 0 && theirs == 0) continue // only my own reply is left in it
            un[app] += maxOf(1, theirs)
        }
        return un
    }

    /** At most two apps, like the watch app: "2 WhatsApp" and "1 Telegram" on two lines. */
    private fun valueOf(un: IntArray): String {
        val sb = StringBuilder()
        var k = 0
        for (i in un.indices) {
            if (un[i] == 0 || k == 2) continue
            if (k == 1) sb.append('\n')
            sb.append(if (un[i] > 9) "9+" else un[i].toString()).append(' ').append(NAMES[i])
            k++
        }
        return if (k == 0) "No new messages" else sb.toString()
    }

    /** The 64-byte tile record: title (23 bytes + NUL) then value (39 bytes + NUL); a newline starts the second line. */
    private fun record(value: String): ByteArray {
        val r = ByteArray(64)
        Replies.fitUtf8(TITLE, 23).toByteArray(Charsets.UTF_8).copyInto(r, 0)
        Replies.fitUtf8(value, 39).toByteArray(Charsets.UTF_8).copyInto(r, 24)
        return r
    }
}
