package com.example

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
    var picking by remember { mutableStateOf(false) }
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
                        SSwitchRow(g.label, g.packages.none { it in ignored }) { on ->
                            ignored = if (on) ignored - g.packages else ignored + g.packages
                            RepliesIgnoreConfig.setIgnored(context, ignored)
                        }
                    }
                }
                customs.sorted().forEach { pkg ->
                    val label = installed.firstOrNull { it.first == pkg }?.second ?: pkg
                    rows += @Composable {
                        SSwitchRow(label, pkg !in ignored) { on ->
                            ignored = if (on) ignored - pkg else ignored + pkg
                            RepliesIgnoreConfig.setIgnored(context, ignored)
                        }
                    }
                }
                rows += @Composable { SRow("Add app", Icons.Filled.Add, onClick = { picking = true }) }
                SGroup(*rows.toTypedArray())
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
                SGroup(
                    {
                        SRow("Keyboard 1", value = names[kb1], onClick = {
                            kb1 = (kb1 + 1) % 3
                            if (kb2 == kb1) kb2 = 3
                            RepliesIgnoreConfig.setKeyboards(context, kb1, kb2)
                        })
                    },
                    {
                        SRow("Keyboard 2", value = names[kb2], onClick = {
                            val options = RepliesIgnoreConfig.secondChoices(kb1)
                            kb2 = options[(options.indexOf(kb2) + 1) % options.size]
                            RepliesIgnoreConfig.setKeyboards(context, kb1, kb2)
                        })
                    }
                )
                VoiceModelsSection()
            } else {
                val rows = installed.filter { it.first !in builtIn }.map { (pkg, label) ->
                    @Composable {
                        val added = pkg in customs
                        SRow(label, if (added) Icons.Filled.Check else Icons.Filled.Add, onClick = {
                            customs = if (added) customs - pkg else customs + pkg
                            RepliesIgnoreConfig.setCustoms(context, customs)
                        })
                    }
                }
                SGroup(*rows.toTypedArray())
            }
        }
    }
}
