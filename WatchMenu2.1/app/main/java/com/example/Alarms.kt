package com.example

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** [days] holds Calendar.DAY_OF_WEEK values; empty means ring once. [at] is the next ring time while [enabled]. */
data class PhoneAlarm(
    val id: Int,
    val hour: Int,
    val minute: Int,
    val days: Set<Int>,
    val label: String,
    val enabled: Boolean,
    val at: Long
)

/** The first time after [now] that matches the clock time and, if any are given, one of the weekdays. */
internal fun nextRing(hour: Int, minute: Int, days: Set<Int>, now: Long): Long {
    for (ahead in 0..7) {
        val c = Calendar.getInstance().apply {
            timeInMillis = now
            add(Calendar.DAY_OF_YEAR, ahead)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (c.timeInMillis > now && (days.isEmpty() || c.get(Calendar.DAY_OF_WEEK) in days)) return c.timeInMillis
    }
    return now + 24 * 60 * 60 * 1000L
}

/**
 * Watch Menu's own alarms. Stored in device-protected storage so they can be restored after a restart, before the
 * phone is unlocked. Each one is set with setAlarmClock, so it is also the "next alarm" AlarmSync sends to the watch.
 */
object Alarms {
    const val EXTRA_ID = "alarm_id"
    private const val LATE_LIMIT = 10 * 60 * 1000L

    private fun prefs(context: Context) =
        context.createDeviceProtectedStorageContext().getSharedPreferences("phone_alarms", Context.MODE_PRIVATE)

    @Synchronized
    fun all(context: Context): List<PhoneAlarm> {
        val json = JSONArray(prefs(context).getString("list", "[]") ?: "[]")
        return (0 until json.length()).map { i ->
            val o = json.getJSONObject(i)
            val days = o.getJSONArray("days")
            PhoneAlarm(
                o.getInt("id"), o.getInt("hour"), o.getInt("minute"),
                (0 until days.length()).map { days.getInt(it) }.toSet(),
                o.optString("label"), o.getBoolean("enabled"), o.getLong("at")
            )
        }.sortedBy { it.hour * 60 + it.minute }
    }

    private fun save(context: Context, list: List<PhoneAlarm>) {
        val json = JSONArray()
        list.forEach {
            json.put(
                JSONObject().put("id", it.id).put("hour", it.hour).put("minute", it.minute)
                    .put("days", JSONArray(it.days.toList())).put("label", it.label)
                    .put("enabled", it.enabled).put("at", it.at)
            )
        }
        // commit, not apply: the process may be killed right after a broadcast.
        prefs(context).edit().putString("list", json.toString()).commit()
    }

    private fun put(context: Context, alarm: PhoneAlarm) {
        save(context, all(context).filter { it.id != alarm.id } + alarm)
        if (alarm.enabled) schedule(context, alarm) else cancel(context, alarm.id)
    }

    @Synchronized
    fun add(context: Context, hour: Int, minute: Int, days: Set<Int>, label: String = "") {
        val list = all(context)
        // Asking for an alarm that already exists switches it back on instead of adding a copy.
        val same = list.firstOrNull { it.hour == hour && it.minute == minute && it.days == days }
        val id = same?.id ?: ((list.maxOfOrNull { it.id } ?: 0) + 1)
        put(context, PhoneAlarm(id, hour, minute, days, label, true, nextRing(hour, minute, days, System.currentTimeMillis())))
    }

    @Synchronized
    fun setEnabled(context: Context, id: Int, on: Boolean) {
        val a = all(context).firstOrNull { it.id == id } ?: return
        put(context, a.copy(enabled = on, at = nextRing(a.hour, a.minute, a.days, System.currentTimeMillis())))
    }

    @Synchronized
    fun delete(context: Context, id: Int) {
        save(context, all(context).filter { it.id != id })
        cancel(context, id)
    }

    @Synchronized
    fun snooze(context: Context, id: Int) {
        val a = all(context).firstOrNull { it.id == id } ?: return
        put(context, a.copy(enabled = true, at = System.currentTimeMillis() + 5 * 60 * 1000L))
    }

    /** Called when an alarm goes off. Returns it if it should ring, after moving it on to its next time. */
    @Synchronized
    fun fired(context: Context, id: Int): PhoneAlarm? {
        val a = all(context).firstOrNull { it.id == id && it.enabled } ?: return null
        val next = if (a.days.isEmpty()) a.copy(enabled = false)
            else a.copy(at = nextRing(a.hour, a.minute, a.days, System.currentTimeMillis()))
        put(context, next)
        return a
    }

    /** After a restart, app update or clock change: Android forgets alarms, so set them all again. */
    @Synchronized
    fun restore(context: Context, clockChanged: Boolean) {
        val now = System.currentTimeMillis()
        all(context).filter { it.enabled }.forEach { a ->
            when {
                // Just missed (the phone was restarting): ring straight away.
                a.at <= now && now - a.at < LATE_LIMIT -> schedule(context, a.copy(at = now + 2_000L))
                a.at <= now -> {
                    missed(context, a)
                    put(context, a.copy(enabled = a.days.isNotEmpty(), at = nextRing(a.hour, a.minute, a.days, now)))
                }
                clockChanged -> put(context, a.copy(at = nextRing(a.hour, a.minute, a.days, now)))
                else -> schedule(context, a)
            }
        }
    }

    private fun operation(context: Context, id: Int) = PendingIntent.getBroadcast(
        context, id, Intent(context, AlarmReceiver::class.java).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun canScheduleExact(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun schedule(context: Context, a: PhoneAlarm) {
        val manager = context.getSystemService(AlarmManager::class.java)
        if (!canScheduleExact(context)) return // the screen shows a warning row for this
        val show = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        manager.setAlarmClock(AlarmManager.AlarmClockInfo(a.at, show), operation(context, a.id))
    }

    private fun cancel(context: Context, id: Int) {
        context.getSystemService(AlarmManager::class.java).cancel(operation(context, id))
    }

    fun missed(context: Context, a: PhoneAlarm) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel("alarm_missed", "Missed alarms", NotificationManager.IMPORTANCE_HIGH))
            Notification.Builder(context, "alarm_missed")
        } else {
            @Suppress("DEPRECATION") Notification.Builder(context)
        }
        manager.notify(
            7000 + a.id,
            builder.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Missed alarm")
                .setContentText("%02d:%02d %s".format(a.hour, a.minute, a.label).trim())
                .build()
        )
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(Alarms.EXTRA_ID, -1)
        val alarm = Alarms.fired(context, id) ?: return
        val ring = Intent(context, AlarmRingService::class.java)
            .putExtra(Alarms.EXTRA_ID, alarm.id)
            .putExtra(AlarmRingService.EXTRA_TEXT, "%02d:%02d %s".format(alarm.hour, alarm.minute, alarm.label).trim())
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(ring) else context.startService(ring)
    }
}

class AlarmRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Alarms.restore(context, intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED)
    }
}
