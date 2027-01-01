package com.example

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
fun WatchMenuUpdatePage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val update by WatchMenuUpdater.state.collectAsState()
    var installMessage by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        WatchMenuUpdater.checkIfDue(context, force = true)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Current version · ${context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"}",
            color = NColors.Dim, fontFamily = NType, fontSize = 12.sp
        )

        if (update.latestRelease != null) {
            val release = update.latestRelease!!
            Column(
                Modifier.fillMaxWidth()
                    .background(NColors.Card, RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(release.title, color = NColors.Text, fontFamily = NType, fontSize = 16.sp)
                    Text(
                        when {
                            update.updateAvailable && update.canDownload -> "New"
                            update.updateAvailable -> "Blocked"
                            else -> "Latest"
                        },
                        color = if (update.updateAvailable) NColors.Red else NColors.Dim,
                        fontFamily = NDot, fontSize = 12.sp
                    )
                }
                Text(
                    "Version ${release.versionName} · build ${release.versionCode}",
                    color = NColors.Dim, fontFamily = NType, fontSize = 11.sp
                )
                if (release.notes.isNotBlank()) {
                    Text(release.notes, color = NColors.Text, fontFamily = NBody, fontSize = 13.sp, lineHeight = 19.sp)
                }
                TextButton(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.releaseUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                ) { Text("View release on GitHub", color = NColors.Dim, fontFamily = NType) }
            }
        }

        if (update.downloading) {
            Text("Downloading update · ${update.downloadProgress}%", color = NColors.Text, fontFamily = NDot, fontSize = 13.sp)
            Box(Modifier.fillMaxWidth().height(5.dp).background(NColors.CardHi, RoundedCornerShape(4.dp))) {
                Box(Modifier.fillMaxWidth(update.downloadProgress.coerceIn(0, 100) / 100f).height(5.dp).background(NColors.Red, RoundedCornerShape(4.dp)))
            }
        }

        Text(
            installMessage.ifBlank { update.message },
            color = if (update.isError) NColors.Red else NColors.Dim,
            fontFamily = NType, fontSize = 12.sp, lineHeight = 18.sp
        )

        if (update.downloadedApk != null) {
            Button(
                onClick = {
                    installMessage = runCatching {
                        WatchMenuUpdater.openInstaller(context, update.downloadedApk!!)
                    }.getOrElse { "Could not open Android's installer: ${it.message ?: it.javaClass.simpleName}" }
                },
                colors = ButtonDefaults.buttonColors(containerColor = NColors.Red, contentColor = NColors.OnRed)
            ) { Text("Install update", fontFamily = NType) }
        } else if (update.updateAvailable && update.canDownload) {
            Button(
                onClick = {
                    installMessage = ""
                    scope.launch {
                        WatchMenuUpdater.downloadUpdate(context)
                        val verifiedApk = WatchMenuUpdater.state.value.downloadedApk
                        if (verifiedApk != null) {
                            installMessage = runCatching {
                                WatchMenuUpdater.openInstaller(context, verifiedApk)
                            }.getOrElse { "Could not open Android's installer: ${it.message ?: it.javaClass.simpleName}" }
                        }
                    }
                },
                enabled = !update.downloading,
                colors = ButtonDefaults.buttonColors(containerColor = NColors.Red, contentColor = NColors.OnRed)
            ) { Text(if (update.downloading) "Downloading…" else "Download and install", fontFamily = NType) }
        }

        Button(
            onClick = { installMessage = ""; scope.launch { WatchMenuUpdater.checkIfDue(context, force = true) } },
            enabled = !update.checking && !update.downloading,
            colors = ButtonDefaults.buttonColors(containerColor = NColors.CardHi, contentColor = NColors.Text)
        ) { Text(if (update.checking) "Checking…" else "Check for updates", fontFamily = NType) }
    }
}
