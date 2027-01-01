package com.example

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** An app row of Watch Replies: the name, then a gear (that app's saved-messages options) and the on/off switch on the right. */
@Composable
fun SSwitchGearRow(label: String, checked: Boolean, onGear: () -> Unit, onChange: (Boolean) -> Unit) {
    SRow(label, onClick = { onChange(!checked) }, chevron = false) {
        Icon(Icons.Filled.Settings, contentDescription = "$label options", tint = NColors.Dim,
            modifier = Modifier.clickable(onClick = onGear).padding(horizontal = 12.dp, vertical = 10.dp).size(24.dp))
        Switch(checked = checked, onCheckedChange = onChange, colors = nSwitchColors())
    }
}

private val UNITS = listOf("Hours" to 3_600_000L, "Days" to 86_400_000L, "Weeks" to 604_800_000L)

/** The gear pop-up of one app: "Save messages", and when it is on, deleting what is saved (all, or the last hours, days or weeks). */
@Composable
fun HistoryDialog(app: String, onClose: () -> Unit, onRestartIcons: () -> Unit = {}) {
    val context = LocalContext.current
    var save by remember { mutableStateOf(MessageHistory.enabled(context, app)) }
    var deleting by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(MessageHistory.count(context, app)) }

    if (!deleting) {
        AlertDialog(
            onDismissRequest = onClose,
            containerColor = NColors.Card,
            title = { Text(app, color = NColors.Text, fontFamily = NType) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onRestartIcons) { Text("Restart icons", color = NColors.Text, fontFamily = NType) }
                    Row(Modifier.fillMaxWidth().clickable { save = !save; MessageHistory.setEnabled(context, app, save) }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("Save messages", color = NColors.Text, fontFamily = NType, modifier = Modifier.weight(1f))
                        Switch(checked = save, onCheckedChange = { save = it; MessageHistory.setEnabled(context, app, it) }, colors = nSwitchColors())
                    }
                    if (save) {
                        Text("Messages you get from $app are kept on this phone, so the watch can show more of a chat. $saved saved.",
                            color = NColors.Dim, fontFamily = NType)
                        TextButton(onClick = { deleting = true }) { Text("Delete saved messages…", color = NColors.Text, fontFamily = NType) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onClose) { Text("Close", color = NColors.Text, fontFamily = NType) } }
        )
    } else {
        var all by remember { mutableStateOf(false) }
        var amount by remember { mutableStateOf("1") }
        var unit by remember { mutableStateOf(1) }
        var confirm by remember { mutableStateOf(false) }
        val n = amount.toLongOrNull()?.coerceIn(1, 999) ?: 1L
        val millis = if (all) 0L else n * UNITS[unit].second
        if (!confirm) {
            AlertDialog(
                onDismissRequest = { deleting = false },
                containerColor = NColors.Card,
                title = { Text("Delete $app messages", color = NColors.Text, fontFamily = NType) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth().clickable { all = true }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("All messages", color = NColors.Text, fontFamily = NType, modifier = Modifier.weight(1f))
                            if (all) Icon(Icons.Filled.Check, contentDescription = "Selected", tint = NColors.Text)
                        }
                        Row(Modifier.fillMaxWidth().clickable { all = false }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Only the last…", color = NColors.Text, fontFamily = NType, modifier = Modifier.weight(1f))
                            if (!all) Icon(Icons.Filled.Check, contentDescription = "Selected", tint = NColors.Text)
                        }
                        if (!all) {
                            OutlinedTextField(
                                value = amount, onValueChange = { amount = it.filter(Char::isDigit).take(3); },
                                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                UNITS.forEachIndexed { i, (name, _) ->
                                    TextButton(onClick = { unit = i }) {
                                        Text(if (unit == i) "✓ $name" else name, color = if (unit == i) NColors.Text else NColors.Dim, fontFamily = NType)
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { confirm = true }) { Text("Next", color = NColors.Text, fontFamily = NType) } },
                dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel", color = NColors.Text, fontFamily = NType) } }
            )
        } else {
            val count = MessageHistory.count(context, app, millis)
            AlertDialog(
                onDismissRequest = { confirm = false },
                containerColor = NColors.Card,
                text = {
                    Text(
                        if (all) "Delete all $saved saved $app messages?"
                        else "Delete the $app messages saved in the last $n ${UNITS[unit].first.lowercase()} ($count messages)?",
                        color = NColors.Text, fontFamily = NType
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        MessageHistory.delete(context, app, millis)
                        saved = MessageHistory.count(context, app)
                        confirm = false; deleting = false
                    }) { Text("Delete", color = NColors.Text, fontFamily = NType) }
                },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("Back", color = NColors.Text, fontFamily = NType) } }
            )
        }
    }
}


@Composable
fun AppIconDialog(app: String, onClose: () -> Unit, onRestartIcons: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = NColors.Card,
        title = { Text(app, color = NColors.Text, fontFamily = NType) },
        confirmButton = { TextButton(onClick = onRestartIcons) { Text("Restart icons", color = NColors.Text, fontFamily = NType) } },
        dismissButton = { TextButton(onClick = onClose) { Text("Close", color = NColors.Text, fontFamily = NType) } }
    )
}
