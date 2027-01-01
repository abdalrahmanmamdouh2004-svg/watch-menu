package com.example

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Watch Replies: a switch per app (the main apps first), and a + to add any other app (grey generic icon). */
@Composable
fun WatchRepliesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val resourceSync by LangPacks.state.collectAsState()
    var picking by remember { mutableStateOf(false) }
    var gear by remember { mutableStateOf<String?>(null) } // built-in saved-message settings
    var iconGear by remember { mutableStateOf<String?>(null) } // package whose icon settings are open
    var ignored by remember { mutableStateOf(RepliesIgnoreConfig.ignored(context)) }
    var customs by remember { mutableStateOf(RepliesIgnoreConfig.customs(context)) }
    val installed = remember {
        val pm = context.packageManager
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != context.packageName }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
    }
    val builtIn = RepliesIgnoreConfig.groups.flatMap { it.packages }.toSet()

    // Prepare custom package icons immediately after an app is added (and when returning to this page).
    LaunchedEffect(customs) { customs.forEach { Avatars.preloadAppIcon(context, it) } }

    BackHandler(enabled = picking) { picking = false }

    Column(Modifier.fillMaxSize()) {
        NTopBar(
            title = if (picking) "Add an app" else "Watch Replies",
            onBack = { if (picking) picking = false else onBack() }
        )
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            if (!picking) {
                val rows = mutableListOf<@Composable () -> Unit>()
                RepliesIgnoreConfig.groups.forEach { g ->
                    rows += @Composable {
                        SSwitchGearRow(g.label, g.packages.none { it in ignored }, onGear = { gear = g.label }) { on ->
                            ignored = if (on) ignored - g.packages else ignored + g.packages
                            RepliesIgnoreConfig.setIgnored(context, ignored)
                        }
                    }
                }
                customs.sorted().forEach { pkg ->
                    val label = installed.firstOrNull { it.first == pkg }?.second ?: pkg
                    rows += @Composable {
                        SSwitchGearRow(label, pkg !in ignored, onGear = { iconGear = pkg }) { on ->
                            ignored = if (on) ignored - pkg else ignored + pkg
                            RepliesIgnoreConfig.setIgnored(context, ignored)
                        }
                    }
                }
                rows += @Composable { SRow("Add app", Icons.Filled.Add, onClick = { picking = true }) }
                SGroup(*rows.toTypedArray())
                gear?.let { selected ->
                    val packages = RepliesIgnoreConfig.groups.firstOrNull { it.label == selected }?.packages.orEmpty()
                    HistoryDialog(selected, { gear = null }) {
                        Replies.restartIcons(context, packages)
                    }
                }
                iconGear?.let { pkg ->
                    val label = installed.firstOrNull { it.first == pkg }?.second ?: pkg
                    AppIconDialog(label, onClose = { iconGear = null }) {
                        Replies.restartIcons(context, setOf(pkg))
                        iconGear = null
                    }
                }
                RepliesIgnoreConfig.loadLook(context)
                var textPct by remember { mutableStateOf(RepliesIgnoreConfig.lookText.toFloat()) }
                // The bubble follows the text size, so there is only one slider.
                Text("Message text size: ${textPct.toInt()}%", color = NColors.Text, fontFamily = NType, modifier = Modifier.padding(top = 16.dp))
                Slider(value = textPct, onValueChange = { textPct = it }, valueRange = 60f..150f,
                    onValueChangeFinished = { RepliesIgnoreConfig.setLook(context, textPct.toInt(), textPct.toInt()) })
                RepliesIgnoreConfig.loadKeyboards(context)
                var kb1 by remember { mutableStateOf(RepliesIgnoreConfig.kb1) }
                var kb2 by remember { mutableStateOf(RepliesIgnoreConfig.kb2) }
                val names = RepliesIgnoreConfig.keyboardNames
                Text("Keyboards on the watch", color = NColors.Text, fontFamily = NType, modifier = Modifier.padding(top = 16.dp, bottom = 6.dp))
                var pick by remember { mutableStateOf(0) } // 1 = choosing keyboard 1, 2 = keyboard 2
                SGroup(
                    { SRow("Keyboard 1", value = names[kb1], onClick = { if (!resourceSync.syncing) pick = 1 }, chevron = false) },
                    { SRow("Keyboard 2", value = names[kb2], onClick = { if (!resourceSync.syncing) pick = 2 }, chevron = false) }
                )
                if (pick != 0) {
                    // a pop-up list of the languages; the chosen one has a check mark, a tap chooses and closes
                    val options = if (pick == 1) RepliesIgnoreConfig.languages else RepliesIgnoreConfig.secondChoices(kb1)
                    val current = if (pick == 1) kb1 else kb2
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { pick = 0 },
                        containerColor = NColors.Card,
                        title = { Text(if (pick == 1) "Keyboard 1" else "Keyboard 2", color = NColors.Text, fontFamily = NType) },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                options.forEach { id ->
                                    androidx.compose.foundation.layout.Row(
                                        Modifier.fillMaxWidth()
                                            .clickable(enabled = !resourceSync.syncing) {
                                                if (pick == 1) { kb1 = id; if (kb2 == kb1) kb2 = 3 } else kb2 = id
                                                RepliesIgnoreConfig.setKeyboards(context, kb1, kb2)
                                                pick = 0
                                            }
                                            .padding(vertical = 12.dp),
                                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                    ) {
                                        Text(names[id], color = NColors.Text, fontFamily = NType, modifier = Modifier.weight(1f))
                                        if (id == current) androidx.compose.material3.Icon(Icons.Filled.Check, contentDescription = "Selected", tint = NColors.Text)
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            androidx.compose.material3.TextButton(onClick = { pick = 0 }) { Text("Close", color = NColors.Text, fontFamily = NType) }
                        }
                    )
                }
                if (resourceSync.syncing || resourceSync.error != null) {
                    Column(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 8.dp)) {
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(resourceSync.label, color = NColors.Text, fontFamily = NType, modifier = Modifier.weight(1f))
                            Text("${resourceSync.percent.coerceIn(0, 100)}%", color = NColors.Dim, fontFamily = NType)
                        }
                        androidx.compose.foundation.layout.Box(
                            Modifier.fillMaxWidth().padding(top = 8.dp).height(6.dp)
                                .then(Modifier.background(NColors.CardHi, androidx.compose.foundation.shape.RoundedCornerShape(4.dp)))
                        ) {
                            val fraction = resourceSync.percent.coerceIn(0, 100) / 100f
                            if (fraction > 0f) androidx.compose.foundation.layout.Box(
                                Modifier.fillMaxWidth(fraction).height(6.dp)
                                    .then(Modifier.background(NColors.Text, androidx.compose.foundation.shape.RoundedCornerShape(4.dp)))
                            )
                        }
                        resourceSync.error?.let {
                            Text(it, color = NColors.Dim, fontFamily = NType, modifier = Modifier.padding(top = 6.dp))
                            androidx.compose.material3.TextButton(onClick = { LangPacks.sync(context) }) {
                                Text("Retry resource sync", color = NColors.Text, fontFamily = NType)
                            }
                        }
                        if (resourceSync.waitingForWatch) Text("Open Watch Replies on the watch to finish preparing resources.", color = NColors.Dim, fontFamily = NType, modifier = Modifier.padding(top = 4.dp))
                    }
                }
                VoiceModelsSection()
            } else {
                val rows = installed.filter { it.first !in builtIn }.map { (pkg, label) ->
                    @Composable {
                        val added = pkg in customs
                        SRow(label, if (added) Icons.Filled.Check else Icons.Filled.Add, onClick = {
                            customs = if (added) customs - pkg else customs + pkg
                            RepliesIgnoreConfig.setCustoms(context, customs)
                            if (!added) Avatars.preloadAppIcon(context, pkg)
                        })
                    }
                }
                SGroup(*rows.toTypedArray())
            }
        }
    }
}
