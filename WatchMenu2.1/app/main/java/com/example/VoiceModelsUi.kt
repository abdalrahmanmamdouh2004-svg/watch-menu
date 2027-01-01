package com.example

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.background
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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

    // a gap, so the switch does not look merged with the model list above it
    androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 14.dp))
    SGroup(@Composable {
        SSwitchRow(
            "Auto stop recording",
            checked = VoiceOptions.autoStop(context),
            help = "Voice typing ends by itself after a short pause, like the Google keyboard. Turn off to end it with a tap on the watch."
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
                    DropZone(onFile = { uri ->
                        steps = null
                        VoskModels.importFile(context, pack, uri)
                    })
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

/** A package provided in the APK's watch-apps assets. */
private data class BundledWatchApp(
    val key: String,
    val title: String,
    val assetFolder: String,
    val fileName: String,
    val bytes: ByteArray? = null,
    val packageName: String? = null,
    val error: String? = null
)

/** A custom WP2 app selected by the user from the document picker or drag-and-drop. */
private data class CustomWatchApp(
    val bytes: ByteArray,
    val packageName: String,
    val fileName: String
)

/** Discovers every direct child folder in assets/watch-apps and reads its single WP2 package. */
private fun loadBundledWatchApps(context: Context): List<BundledWatchApp> {
    val root = "watch-apps"
    val folders = context.assets.list(root).orEmpty().filter { folder ->
        context.assets.list("$root/$folder") != null
    }.sortedBy { it.lowercase() }

    return folders.map { folder ->
        val assetFolder = "$root/$folder"
        val packageFiles = context.assets.list(assetFolder).orEmpty()
            .filter { it.endsWith(".wp2app", ignoreCase = true) }
        if (packageFiles.size != 1) {
            val detail = if (packageFiles.isEmpty()) "No .wp2app package is bundled in this folder."
                else "Put only one .wp2app file in this folder."
            BundledWatchApp(folder, folder, assetFolder, packageFiles.firstOrNull().orEmpty(), error = detail)
        } else {
            val fileName = packageFiles.single()
            try {
                val bytes = context.assets.open("$assetFolder/$fileName").use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 1_000_000) { "Package exceeds the 1 MB safety limit." }
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                }
                val parsed = Wp2PackageReader.parse(bytes)
                BundledWatchApp(folder, folder, assetFolder, fileName, bytes, parsed.name, null)
            } catch (e: Exception) {
                BundledWatchApp(folder, folder, assetFolder, fileName, error = "Invalid package: ${e.message ?: "could not read package"}")
            }
        }
    }
}

/** Install any bundled watch app or a custom .wp2app supplied by the user. */
@Composable
fun AddWatchAppPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connected by WatchLinkState.connected.collectAsState()
    val watchStatus by WatchLinkState.status.collectAsState()
    var packages by remember { mutableStateOf<List<BundledWatchApp>>(emptyList()) }
    var selectedKey by remember { mutableStateOf("Watch Replies") }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf("") }
    var custom by remember { mutableStateOf<CustomWatchApp?>(null) }
    var readingCustom by remember { mutableStateOf(false) }

    fun readCustomFile(uri: Uri) {
        selectedKey = "custom"
        custom = null
        readingCustom = true
        status = ""
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val displayName = context.contentResolver.query(
                        uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }?.takeIf { it.isNotBlank() } ?: "Custom .wp2app"

                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= 1_000_000) { "Package exceeds the 1 MB safety limit." }
                            out.write(buffer, 0, count)
                        }
                        out.toByteArray()
                    } ?: throw IllegalArgumentException("Android could not open this file.")

                    val parsed = Wp2PackageReader.parse(bytes)
                    CustomWatchApp(bytes, parsed.name, displayName)
                }
                custom = loaded
                status = "${loaded.fileName} is ready to install."
            } catch (e: Exception) {
                custom = null
                status = "Could not load custom app: ${e.message ?: e.javaClass.simpleName}"
                AppLogger.logError("AppInstaller", "read custom WP2 app", e)
            } finally {
                readingCustom = false
            }
        }
    }

    val customPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) readCustomFile(uri)
    }

    LaunchedEffect(Unit) {
        packages = withContext(Dispatchers.IO) { loadBundledWatchApps(context) }
        if (packages.none { it.key == selectedKey }) {
            selectedKey = packages.firstOrNull { it.title.equals("Watch Replies", ignoreCase = true) }?.key
                ?: packages.firstOrNull()?.key
                ?: "custom"
        }
        loading = false
    }

    val selected = packages.firstOrNull { it.key == selectedKey }
    val selectedBytes = if (selectedKey == "custom") custom?.bytes else selected?.bytes
    val selectedTitle = if (selectedKey == "custom") custom?.packageName ?: "Custom app" else selected?.title ?: "Custom app"

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        packages.forEach { item ->
            val active = item.key == selectedKey
            Column(
                Modifier.fillMaxWidth()
                    .background(if (active) NColors.CardHi else NColors.Card, RoundedCornerShape(16.dp))
                    .border(1.dp, if (active) NColors.Red else NColors.CardHi, RoundedCornerShape(16.dp))
                    .clickable(enabled = !busy) { selectedKey = item.key; status = "" }
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.title, color = NColors.Text, fontFamily = NType, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    Text(
                        when {
                            loading -> "Checking…"
                            item.bytes != null -> "Available"
                            else -> "Package missing"
                        },
                        color = if (item.bytes != null) NColors.Text else NColors.Dim,
                        fontFamily = NType,
                        fontSize = 11.sp
                    )
                }
                Text(
                    item.packageName?.let { "$it · ${item.bytes!!.size / 1024} KB" }
                        ?: item.error.orEmpty(),
                    color = NColors.Dim, fontFamily = NType, fontSize = 11.sp, lineHeight = 16.sp
                )
            }
        }

        val customActive = selectedKey == "custom"
        Column(
            Modifier.fillMaxWidth()
                .background(if (customActive) NColors.CardHi else NColors.Card, RoundedCornerShape(16.dp))
                .border(1.dp, if (customActive) NColors.Red else NColors.CardHi, RoundedCornerShape(16.dp))
                .clickable(enabled = !busy) { selectedKey = "custom"; status = "" }
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Custom", color = NColors.Text, fontFamily = NType, fontSize = 16.sp, modifier = Modifier.weight(1f))
                Text(
                    when {
                        readingCustom -> "Checking…"
                        custom != null -> "Ready"
                        else -> "Choose file"
                    },
                    color = if (custom != null) NColors.Text else NColors.Dim,
                    fontFamily = NType,
                    fontSize = 11.sp
                )
            }
            Text(
                custom?.let { "${it.packageName} · ${it.bytes.size / 1024} KB" }
                    ?: "Install your own CMF Watch Pro 2 .wp2app file.",
                color = NColors.Dim, fontFamily = NType, fontSize = 11.sp, lineHeight = 16.sp
            )
        }

        if (customActive) {
            DropZone(
                onFile = { readCustomFile(it) },
                onTap = { customPicker.launch(arrayOf("*/*")) },
                label = "Choose or drag a .wp2app file here"
            )
        }

        Text(if (connected) "Watch connected" else watchStatus, color = if (connected) NColors.Text else NColors.Dim, fontFamily = NType, fontSize = 12.sp)
        if (busy) {
            Text("Installing · $progress%", color = NColors.Text, fontFamily = NDot, fontSize = 13.sp)
        }
        if (readingCustom) {
            Text("Checking custom package…", color = NColors.Dim, fontFamily = NType, fontSize = 12.sp)
        }
        if (status.isNotBlank()) {
            val isError = status.startsWith("Install failed") || status.startsWith("Could not load custom app")
            Text(status, color = if (isError) NColors.Red else NColors.Dim, fontFamily = NType, fontSize = 12.sp, lineHeight = 17.sp)
        }
        Button(
            onClick = {
                val bytes = selectedBytes ?: return@Button
                busy = true
                progress = 0
                status = "Starting installation…"
                scope.launch {
                    try {
                        val result = FmcSharedConnection.installWp2App(bytes) { value ->
                            scope.launch { progress = value }
                        }
                        status = "Installed ${result.name} successfully in watch slot ${result.slot}."
                        AppLogger.log("AppInstaller", "Installed ${result.name} into slot ${result.slot}")
                    } catch (e: Exception) {
                        status = "Install failed: ${e.message ?: e.javaClass.simpleName}"
                        AppLogger.logError("AppInstaller", "install WP2 app", e)
                    } finally {
                        busy = false
                    }
                }
            },
            enabled = selectedBytes != null && !loading && !readingCustom && connected && !busy,
            colors = ButtonDefaults.buttonColors(containerColor = NColors.Red, contentColor = NColors.OnRed)
        ) {
            Text(if (busy) "Installing…" else "Install $selectedTitle", fontFamily = NType)
        }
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
private fun DropZone(
    onFile: (Uri) -> Unit,
    onTap: (() -> Unit)? = null,
    label: String = "Or drag the file here"
) {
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
            .height(76.dp)
            .border(1.dp, if (over) NColors.Red else NColors.Dim, RoundedCornerShape(14.dp))
            .then(if (onTap != null) Modifier.clickable(onClick = onTap) else Modifier)
            .dragAndDropTarget(shouldStartDragAndDrop = { true }, target = target),
        contentAlignment = Alignment.Center
    ) {
        Text(if (over) "Let go to import" else label, color = NColors.Text, fontFamily = NDot, fontSize = 15.sp)
    }
}
