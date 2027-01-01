package com.example

import android.app.TimePickerDialog
import android.app.AlertDialog
import android.app.NotificationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.Alignment
import androidx.core.app.NotificationManagerCompat
import java.util.Calendar
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.text.format.DateFormat
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private fun funnel(context: Context) = ComponentName(context, AlarmFunnelActivity::class.java)

private fun assistantEnabled(context: Context) =
    context.packageManager.getComponentEnabledSetting(funnel(context)) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED

/** Off removes "Watch Alarm" from the apps Android offers for alarm and timer requests. Android remembers this. */
private fun setAssistantEnabled(context: Context, on: Boolean) {
    context.packageManager.setComponentEnabledSetting(
        funnel(context),
        if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.DONT_KILL_APP
    )
}

private fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

private val weekdays = listOf(
    Calendar.SATURDAY to "Sat", Calendar.SUNDAY to "Sun", Calendar.MONDAY to "Mon", Calendar.TUESDAY to "Tue",
    Calendar.WEDNESDAY to "Wed", Calendar.THURSDAY to "Thu", Calendar.FRIDAY to "Fri"
)

private fun describe(days: Set<Int>) = when (days.size) {
    0 -> "Once"
    7 -> "Every day"
    else -> weekdays.filter { it.first in days }.joinToString(" ") { it.second }
}

/** Asks for the time, then which days to repeat on (none = once). */
private fun pickAlarm(context: Context, done: () -> Unit) {
    val now = Calendar.getInstance()
    TimePickerDialog(context, { _, hour, minute ->
        val checked = BooleanArray(weekdays.size)
        AlertDialog.Builder(context)
            .setTitle("Repeat (leave empty for once)")
            .setMultiChoiceItems(weekdays.map { it.second }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Save") { _, _ ->
                Alarms.add(context, hour, minute, weekdays.filterIndexed { i, _ -> checked[i] }.map { it.first }.toSet())
                done()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }, now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), DateFormat.is24HourFormat(context)).show()
}

/** What Android still has to allow before an alarm can be trusted, each with the settings page that fixes it. */
private fun problems(context: Context): List<Pair<String, String>> = buildList {
    val notes = context.getSystemService(NotificationManager::class.java)
    if (!Alarms.canScheduleExact(context)) add("Allow exact alarms" to Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) add("Allow notifications" to Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    if (Build.VERSION.SDK_INT >= 34 && !notes.canUseFullScreenIntent()) add("Allow full-screen alarms" to Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
}

@Composable
fun WatchAlarmScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var assistant by remember { mutableStateOf(assistantEnabled(context)) }
    var alarms by remember { mutableStateOf(Alarms.all(context)) }
    var missing by remember { mutableStateOf(problems(context)) }

    // Alarms can change while this is open (one rings, or Google adds one).
    LaunchedEffect(Unit) {
        AlarmSync.start(context.applicationContext)
        Alarms.restore(context, false)
        while (true) {
            alarms = Alarms.all(context)
            missing = problems(context)
            kotlinx.coroutines.delay(1_000L)
        }
    }

    fun time(a: PhoneAlarm): String {
        val c = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, a.hour); set(Calendar.MINUTE, a.minute) }
        return DateFormat.getTimeFormat(context).format(c.time)
    }

    Column(Modifier.fillMaxSize()) {
        NPageHeader(title = "Watch Alarm", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            missing.forEach { (label, page) ->
                SGroup({ SRow(label, Icons.Filled.Warning, onClick = {
                    val open = Intent(page).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    if (page != Settings.ACTION_APP_NOTIFICATION_SETTINGS) open.data = Uri.parse("package:${context.packageName}")
                    runCatching { context.startActivity(open) }
                }) })
            }
            SSection("Alarms")
            alarms.forEach { a ->
                SGroup({
                    SRow("${time(a)}  ·  ${describe(a.days)}", trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { Alarms.delete(context, a.id); alarms = Alarms.all(context) }) {
                                Icon(Icons.Filled.Delete, "Delete alarm", tint = NColors.Dim)
                            }
                            Switch(
                                checked = a.enabled,
                                onCheckedChange = { Alarms.setEnabled(context, a.id, it); alarms = Alarms.all(context) },
                                colors = nSwitchColors()
                            )
                        }
                    })
                })
            }
            SGroup({ SRow("Add an alarm", Icons.Filled.Add, onClick = { pickAlarm(context) { alarms = Alarms.all(context) } }) })
            SSection("Voice")
            SGroup(
                { SRow("Google Assistant", Icons.Filled.Mic, trailing = {
                    Switch(
                        checked = assistant,
                        onCheckedChange = { setAssistantEnabled(context, it); assistant = it },
                        colors = nSwitchColors()
                    )
                }) }
            )
        }
    }
}
