package com.example

import android.app.AlarmManager
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.TimeZone

/**
 * Sends the phone's next alarm and its running timer to the Watch Alarm app. The watch app may be closed, so this
 * PUSHes a note (the app reads it when it next opens) and its home-screen card (a tap on it opens the app).
 */
object AlarmSync {
    private const val APP = "watch-alarm"
    private val clocks = setOf("com.google.android.deskclock", "com.android.deskclock", "com.sec.android.app.clockpackage")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val timers = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var job: Job? = null
    private var sent: String? = null
    private var receiver: BroadcastReceiver? = null

    fun start(context: Context) {
        val app = context.applicationContext
        if (receiver == null) {
            receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) = schedule(c.applicationContext)
            }.also { app.registerReceiver(it, IntentFilter(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)) }
        }
        schedule(app)
    }

    /** A running countdown in a clock app's notification gives the timer's end. */
    fun onPosted(context: Context, sbn: StatusBarNotification) {
        if (sbn.packageName !in clocks) return
        val n = sbn.notification
        val countdown = n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) &&
            n.extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN) && n.`when` > System.currentTimeMillis()
        val changed = if (countdown) timers.put(sbn.key, n.`when`) != n.`when` else timers.remove(sbn.key) != null
        AppLogger.log("AlarmSync", "clock notification from ${sbn.packageName}: countdown=$countdown")
        if (changed) schedule(context.applicationContext)
    }

    fun onRemoved(context: Context, sbn: StatusBarNotification) {
        if (timers.remove(sbn.key) != null) schedule(context.applicationContext)
    }

    @Synchronized
    private fun schedule(context: Context) {
        job?.cancel()
        job = scope.launch {
            delay(2_000)
            // the watch takes a write once a minute, and may be away: try for a while
            repeat(10) {
                val wait = try { push(context) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { AppLogger.log("AlarmSync", "push failed: ${e.message}"); 60_000L }
                if (wait == 0L) return@launch
                delay(wait)
            }
        }
    }

    /** 0 when done, else how long to wait before another try. */
    private suspend fun push(context: Context): Long {
        val active = FmcSharedConnection.activeSession() ?: return 60_000L
        val now = System.currentTimeMillis()
        val alarm = context.getSystemService(AlarmManager::class.java).nextAlarmClock?.triggerTime ?: 0L
        val timer = timers.values.filter { it > now }.minOrNull() ?: 0L
        val state = "$alarm/$timer"
        if (state == sent) return 0L
        val slot = FmcSharedConnection.installedApps(active, 5_000L).firstOrNull { it.name.trim().equals(APP, true) }?.slot
            ?: return 0L
        val note = byteArrayOf('a'.code.toByte(), '1'.code.toByte()) + le(local(alarm)) + le(local(timer))
        val next = listOf(alarm, timer).filter { it > now }.minOrNull()
        val text = next?.let { "Next %tR".format(it) } ?: "No alarm"
        val record = ByteArray(64)
        "Alarm".toByteArray().copyInto(record, 0)
        text.toByteArray().copyInto(record, 24)
        val (status, wait) = active.push(slot, 1, note)
        if (status != 0) return if (status == 0x0A) wait + 500L else 60_000L
        val (cardStatus, cardWait) = active.push(slot, 0, record)
        if (cardStatus != 0) return if (cardStatus == 0x0A) cardWait + 500L else 60_000L
        sent = state
        AppLogger.log("AlarmSync", "sent to the watch: $text")
        return 0L
    }

    /** The watch compares with its own local clock. */
    private fun local(at: Long): Long = if (at == 0L) 0L else (at + TimeZone.getDefault().getOffset(at)) / 1000

    private fun le(v: Long) = ByteArray(4) { (v shr (8 * it)).toByte() }
}
