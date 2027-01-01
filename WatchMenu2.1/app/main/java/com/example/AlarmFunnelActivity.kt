package com.example

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.AlarmClock
import android.widget.Toast

/**
 * Appears as "Watch Alarm" when Android asks which app should set an alarm or timer. Alarms are kept and rung by
 * Watch Menu itself; timers are passed to the phone's clock. AlarmSync copies both to the watch.
 */
class AlarmFunnelActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlarmSync.start(applicationContext)
        if (intent.action == AlarmClock.ACTION_SET_TIMER) forwardTimer() else setAlarm()
        finish()
    }

    private fun setAlarm() {
        val hour = intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1)
        val minute = intent.getIntExtra(AlarmClock.EXTRA_MINUTES, 0)
        if (hour !in 0..23 || minute !in 0..59 || !Alarms.canScheduleExact(this)) {
            say("Open Watch Menu, then Watch Alarm, to set this alarm.")
            packageManager.getLaunchIntentForPackage(packageName)?.let { startActivity(it) }
            return
        }
        val days = intent.getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS)?.filter { it in 1..7 }?.toSet().orEmpty()
        Alarms.add(this, hour, minute, days, intent.getStringExtra(AlarmClock.EXTRA_MESSAGE).orEmpty())
        say("Watch Alarm set for %02d:%02d".format(hour, minute))
    }

    private fun forwardTimer() {
        val request = Intent(intent).apply {
            component = null
            removeCategory(Intent.CATEGORY_VOICE)
        }
        val clock = findClock(this, request.action)
        val opened = clock != null && runCatching { startActivity(request.setPackage(clock)) }.isSuccess
        if (!opened) say("No clock app could set this timer.")
    }

    private fun say(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        /** The phone's own clock app for this request, never this app. */
        fun findClock(context: android.content.Context, action: String?): String? {
            val clocks = context.packageManager.queryIntentActivities(Intent(action), 0)
                .map { it.activityInfo.packageName }
                .filter { it != context.packageName }
            val preferred = listOf("com.google.android.deskclock", "com.sec.android.app.clockpackage", "com.android.deskclock")
            return preferred.firstOrNull { it in clocks } ?: clocks.firstOrNull()
        }
    }
}
