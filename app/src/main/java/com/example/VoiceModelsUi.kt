package com.example

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "Offline voice typing": one row per language, just the language name and its state (Empty / Installed / 37%).
 * - Tap an installed language: delete pop-up.
 * - Tap an empty language: install pop-up (model name, size, red Install button) with a "+" at the top.
 * - "+" opens three short steps to import your own model (Vosk .zip or Whisper .bin) for that language, ending in an Import model button
 *   that opens the file picker.
 */
@Composable
fun VoiceModelsSection() {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf<VoskModels.Pack?>(null) }   // delete pop-up
    var install by remember { mutableStateOf<VoskModels.Pack?>(null) }   // install pop-up
    var steps by remember { mutableStateOf<VoskModels.Pack?>(null) }     // import steps pop-up
    var importing by remember { mutableStateOf<VoskModels.Pack?>(null) } // language the picked file is for
    var page by remember { mutableStateOf(0) }                           // install pop-up: 0 = standard model, 1 = Whisper model
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { VoskModels.refresh(context) } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pack = importing
        importing = null
        if (uri != null && pack != null) VoskModels.importFile(context, pack, uri)
    }

    SSection("Offline voice typing")
    val rows = VoskModels.packs.map { pack ->
        @Composable {
            val s = VoskModels.states[pack.tag]
            val value: String
            val click: () -> Unit
            when (s) {
                is VoskModels.State.Installed -> {
                    value = "Installed"
                    click = { confirm = pack }
                }
                is VoskModels.State.Downloading -> {
                    value = "${s.percent}% · cancel"
                    click = { VoskModels.cancel(pack.tag) }
                }
                is VoskModels.State.Failed -> {
                    value = "Failed"
                    click = { page = 0; install = pack }
                }
                is VoskModels.State.Absent -> {
                    value = "Empty"
                    click = { page = 0; install = pack }
                }
                null -> {
                    value = "…"
                    click = { }
                }
            }
            SRow(pack.label, value = value, onClick = click, chevron = false)
        }
    }
    SGroup(*rows.toTypedArray())

    SGroup(@Composable {
        SSwitchRow(
            "auto stop recording",
            checked = VoiceOptions.autoStop(context),
            help = "Offline voice typing ends by itself after a short pause, like the Google keyboard. Turn off to end it with the watch tap."
        ) { VoiceOptions.setAutoStop(context, it) }
    })

    // Delete pop-up (installed language)
    confirm?.let { pack ->
        val bytes = (VoskModels.states[pack.tag] as? VoskModels.State.Installed)?.diskBytes
        AlertDialog(
            onDismissRequest = { confirm = null },
            containerColor = NColors.Card,
            text = {
                Text(
                    "Delete the ${pack.label} voice model?" + (bytes?.let { " This frees ${VoskModels.mb(it)}." } ?: ""),
                    color = NColors.Text, fontFamily = NType
                )
            },
            confirmButton = {
                TextButton(onClick = { VoskModels.delete(context, pack); confirm = null }) {
                    Text("Delete", color = NColors.Text, fontFamily = NType)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text("Cancel", color = NColors.Text, fontFamily = NType) }
            }
        )
    }

    // Install pop-up (empty language): model name, size, red Install button, "+" for your own model
    install?.let { pack ->
        val s = VoskModels.states[pack.tag]
        // swipe left/right (or tap the dots) between the models of the language; Whisper ones only on phones that can run them
        val avail = pack.variants.indices.filter { !pack.variants[it].whisper || WhisperEngine.supported }
        val shown = page.coerceIn(0, avail.lastIndex)
        val idx = avail[shown]
        val v = pack.variants[idx]
        val bytes = VoskModels.sizeOf(pack, idx)
        AlertDialog(
            onDismissRequest = { install = null },
            containerColor = NColors.Card,
            title = {
                Row(Modifier, verticalAlignment = Alignment.CenterVertically) {
                    Text(pack.label, color = NColors.Text, fontFamily = NType, fontSize = 20.sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = { steps = pack; install = null }) {
                        Icon(Icons.Filled.Add, contentDescription = "Add your own model", tint = NColors.Text)
                    }
                }
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.pointerInput(avail.size) {
                        var drag = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { drag = 0f },
                            onDragEnd = {
                                if (drag < -60f) page = minOf(shown + 1, avail.lastIndex)
                                else if (drag > 60f) page = maxOf(shown - 1, 0)
                            },
                            onHorizontalDrag = { _, d -> drag += d }
                        )
                    }
                ) {
                    if (avail.size > 1) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (i in avail.indices) {
                                Text(
                                    "●", fontSize = 12.sp, fontFamily = NType,
                                    color = if (i == shown) NColors.Text else NColors.Dim,
                                    modifier = Modifier.clickable { page = i }
                                )
                            }
                        }
                    }
                    Text(v.title, color = NColors.Text, fontFamily = NType, fontSize = 20.sp)
                    Text(v.model, color = NColors.Dim, fontFamily = NType, fontSize = 11.sp)
                    Text(bytes?.let { VoskModels.mb(it) } ?: "Size unknown", color = NColors.Dim, fontFamily = NDot, fontSize = 18.sp)
                    if (s is VoskModels.State.Failed) {
                        Text("Last try failed: ${s.message}", color = NColors.Dim, fontFamily = NType, fontSize = 12.sp)
                    }
                    Text(v.note, color = NColors.Dim, fontFamily = NType, fontSize = 12.sp, lineHeight = 17.sp)
                }
            },
            confirmButton = {
                Button(
                    onClick = { VoskModels.install(context, pack, idx); install = null },
                    colors = ButtonDefaults.buttonColors(containerColor = NColors.Red, contentColor = NColors.OnRed)
                ) { Text("Install", fontFamily = NType) }
            },
            dismissButton = {
                TextButton(onClick = { install = null }) { Text("Cancel", color = NColors.Text, fontFamily = NType) }
            }
        )
    }

    // Steps pop-up ("+"): import your own model
    steps?.let { pack ->
        AlertDialog(
            onDismissRequest = { steps = null },
            containerColor = NColors.Card,
            title = { Text("Your own ${pack.label} model", color = NColors.Text, fontFamily = NType, fontSize = 18.sp) },
            text = {
                Column {
                    StepLine(1, "Get a model file. Two kinds work:\n• Vosk, a .zip. Small and fast. alphacephei.com/vosk/models\n• Whisper, a .bin (ggml). Slower, better with dialects.")
                    StepLine(2, "Keep the file as it is. Do not unzip a .zip.")
                    StepLine(3, "Tap Import model and choose the file. It replaces the current ${pack.label} model.")
                    Text("Big models need a strong phone.", color = NColors.Dim, fontFamily = NType, fontSize = 12.sp)
                    DropZone { uri ->
                        steps = null
                        VoskModels.importFile(context, pack, uri)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        importing = pack
                        steps = null
                        picker.launch(arrayOf("*/*"))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = NColors.Red, contentColor = NColors.OnRed)
                ) { Text("Import model", fontFamily = NType) }
            },
            dismissButton = {
                TextButton(onClick = { steps = null }) { Text("Cancel", color = NColors.Text, fontFamily = NType) }
            }
        )
    }
}

/** "Step 1" in the dotted font, the instruction under it in the regular app font. */
@Composable
private fun StepLine(n: Int, text: String) {
    Column(Modifier.padding(bottom = 14.dp)) {
        Text("Step $n", color = NColors.Text, fontFamily = NDot, fontSize = 20.sp)
        Text(text, color = NColors.Dim, fontFamily = NType, fontSize = 13.sp, lineHeight = 19.sp)
    }
}

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}

/**
 * "Drag the file here": some phones (Samsung's file picker, for one) refuse to hand a file to an app through the picker but
 * allow dragging it from the file manager (split screen or pop-up window) onto the app. A dropped file is imported like a picked one.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DropZone(onFile: (Uri) -> Unit) {
    val context = LocalContext.current
    var over by remember { mutableStateOf(false) }
    val target = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { over = true }
            override fun onExited(event: DragAndDropEvent) { over = false }
            override fun onEnded(event: DragAndDropEvent) { over = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                over = false
                val drag = event.toAndroidDragEvent()
                val clip = drag.clipData ?: return false
                val uri = (0 until clip.itemCount).firstNotNullOfOrNull { clip.getItemAt(it).uri } ?: return false
                // lets the app read a file that another app handed over by dragging
                try { context.findActivity()?.requestDragAndDropPermissions(drag) } catch (_: Exception) { }
                onFile(uri)
                return true
            }
        }
    }
    Box(
        Modifier
            .padding(top = 12.dp)
            .fillMaxWidth()
            .height(64.dp)
            .border(1.dp, if (over) NColors.Red else NColors.Dim, RoundedCornerShape(14.dp))
            .dragAndDropTarget(shouldStartDragAndDrop = { true }, target = target),
        contentAlignment = Alignment.Center
    ) {
        Text(if (over) "Let go to import" else "Or drag the file here", color = NColors.Text, fontFamily = NDot, fontSize = 16.sp)
    }
}
