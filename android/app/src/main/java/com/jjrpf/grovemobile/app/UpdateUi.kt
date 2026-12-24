package com.jjrpf.grovemobile.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.jjrpf.grovemobile.R

/**
 * Unobtrusive in-app banner shown when a newer APK is available for this build's channel,
 * while downloading, or when ready to hand off to Android's package installer.
 */
@Composable
fun AppUpdateBanner(updater: AppUpdateController, modifier: Modifier = Modifier) {
    val state by updater.state.collectAsState()
    val context = LocalContext.current
    var canInstall by remember { mutableStateOf(AppInstaller.canInstallPackages(context)) }
    var pendingInstallPath by remember { mutableStateOf<String?>(null) }

    LifecycleResumeEffect(Unit) {
        val nowAllowed = AppInstaller.canInstallPackages(context)
        canInstall = nowAllowed
        val waiting = pendingInstallPath
        if (nowAllowed && waiting != null) {
            pendingInstallPath = null
            AppInstaller.launchInstall(context, waiting)
        }
        onPauseOrDispose {}
    }

    when (val s = state) {
        is UpdateState.Available -> if (!s.dismissed) {
            Card(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Update available: ${s.release.version}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                        val detail = listOfNotNull(
                            s.release.size.takeIf { it > 0 }?.let { formatBytes(it) },
                            if (s.release.source == "bridge") "via bridge" else "from GitHub",
                        ).joinToString(" · ")
                        if (detail.isNotEmpty()) Text(detail, color = Quiet, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { updater.dismissBanner() }) { Text("Later") }
                    TextButton(onClick = { updater.download(s.release) }) { Text("Update") }
                }
            }
        }
        is UpdateState.Downloading -> {
            Card(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val pct = if (s.totalBytes > 0L) ((s.bytesRead * 100L) / s.totalBytes).coerceIn(0L, 100L) else -1L
                    val label = if (pct >= 0) "Downloading ${s.release.version} ($pct%)" else "Downloading ${s.release.version} (${formatBytes(s.bytesRead)})"
                    val progressState = if (pct >= 0) "$pct%" else formatBytes(s.bytesRead)
                    Text(label, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    if (s.totalBytes > 0L) {
                        LinearProgressIndicator(progress = { (s.bytesRead.toFloat() / s.totalBytes.toFloat()).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Downloading ${s.release.version}"; stateDescription = progressState })
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Downloading ${s.release.version}"; stateDescription = progressState })
                    }
                }
            }
        }
        is UpdateState.ReadyToInstall -> {
            Card(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Ready to install ${s.release.version}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                        if (!canInstall) Text("Allow installs from this app, then return to install.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = {
                        if (!AppInstaller.launchInstall(context, s.filePath)) {
                            pendingInstallPath = s.filePath
                        }
                    }) { Text(if (canInstall) "Install" else "Allow & install") }
                }
            }
        }
        is UpdateState.Error -> if (s.release != null) {
            Card(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(s.message, color = Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { updater.download(s.release) }) { Text("Retry") }
                }
            }
        }
        else -> {}
    }
}

/**
 * The app's own update controls inside Settings → Updates: version check, download/install,
 * direct APK download link.
 */
@Composable
fun AppUpdateSection(model: AppModel) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val state by model.appUpdater.state.collectAsState()
    val (line, how) = describeApp(appVersion(context), context.getString(R.string.release_channel))
    var canInstall by remember { mutableStateOf(AppInstaller.canInstallPackages(context)) }
    var pendingInstallPath by remember { mutableStateOf<String?>(null) }

    LifecycleResumeEffect(Unit) {
        val nowAllowed = AppInstaller.canInstallPackages(context)
        canInstall = nowAllowed
        val waiting = pendingInstallPath
        if (nowAllowed && waiting != null) {
            pendingInstallPath = null
            AppInstaller.launchInstall(context, waiting)
        }
        onPauseOrDispose {}
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(line, style = MaterialTheme.typography.titleSmall)
                Text(how, color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(
                onClick = { model.appUpdater.checkNow() },
                enabled = state !is UpdateState.Checking && state !is UpdateState.Downloading,
            ) { Text("Check") }
        }

        when (val s = state) {
            UpdateState.Idle -> {}
            UpdateState.Checking -> Text("Checking for app updates…", color = Quiet, style = MaterialTheme.typography.bodySmall)
            is UpdateState.UpToDate -> Text("App is up to date (${s.currentVersion}).", color = Quiet, style = MaterialTheme.typography.bodySmall)
            is UpdateState.Available -> {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val sizeText = s.release.size.takeIf { it > 0 }?.let { " (${formatBytes(it)})" } ?: ""
                    Text("Version ${s.release.version}$sizeText is available.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { model.appUpdater.download(s.release) }) { Text("Update") }
                }
            }
            is UpdateState.Downloading -> {
                val pct = if (s.totalBytes > 0L) ((s.bytesRead * 100L) / s.totalBytes).coerceIn(0L, 100L) else -1L
                val label = if (pct >= 0) "Downloading ${s.release.version} ($pct% · ${formatBytes(s.bytesRead)} / ${formatBytes(s.totalBytes)})"
                else "Downloading ${s.release.version} (${formatBytes(s.bytesRead)})"
                val progressState = if (pct >= 0) "$pct%" else formatBytes(s.bytesRead)
                Text(label, color = Quiet, style = MaterialTheme.typography.bodySmall)
                if (s.totalBytes > 0L) {
                    LinearProgressIndicator(progress = { (s.bytesRead.toFloat() / s.totalBytes.toFloat()).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Downloading ${s.release.version}"; stateDescription = progressState })
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Downloading ${s.release.version}"; stateDescription = progressState })
                }
            }
            is UpdateState.ReadyToInstall -> {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Downloaded ${s.release.version}.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        if (!AppInstaller.launchInstall(context, s.filePath)) {
                            pendingInstallPath = s.filePath
                        }
                    }) { Text(if (canInstall) "Install" else "Allow & install") }
                }
            }
            is UpdateState.Error -> {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(s.message, color = Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    if (s.release != null) {
                        TextButton(onClick = { model.appUpdater.download(s.release) }) { Text("Retry") }
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { uriHandler.openUri(model.appUpdater.directDownloadUrl()) }) {
                Text("Download latest APK")
            }
        }
    }
}
