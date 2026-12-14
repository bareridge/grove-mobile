package com.jjrpf.grovemobile.app

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** The version this build of the app says it is (`GM_VERSION_NAME` at build time), for Settings and for support. */
internal fun appVersion(context: Context): String = try {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
} catch (e: PackageManager.NameNotFoundException) { "unknown" }

/**
 * Settings: the look, which groves each bridge shows, what notices a new device asks for, each
 * bridge's build with Check for updates, and this app's own version. The phone's choices only:
 * what a grove or a bridge does stays theirs to decide.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(model: AppModel, onBack: () -> Unit) {
    val settings by model.settings.collectAsState()
    val bridges by model.bridges.collectAsState()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        LargeHeader("Settings") { ToolButton("Back", onBack) { Icon(IconKind.Back, OnBg) } }
        val pad = PaddingValues(0.dp)
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(start = 22.dp, end = 22.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item { Heading("Look") }
            ThemeChoice.entries.forEach { t ->
                item(key = "theme-${t.key}") {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(settings.theme == t, role = Role.RadioButton) { model.updateSettings { it.copy(theme = t) } },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(settings.theme == t, onClick = null)
                        Spacer(Modifier.size(12.dp))
                        Text(t.label)
                    }
                }
            }

            item { Heading("Pages") }
            item { Text("Which pages sit in the bar at the bottom. The others are one tap away in the header.", color = quiet, style = MaterialTheme.typography.bodySmall) }
            listOf("one" to "Grove only", "two" to "Grove and Tickets", "three" to "Grove, Tickets and Repos").forEach { (key, label) ->
                item(key = "layout-$key") {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(settings.layout == key, role = Role.RadioButton) { model.updateSettings { it.copy(layout = key) } },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(settings.layout == key, onClick = null)
                        Spacer(Modifier.size(12.dp))
                        Text(label)
                    }
                }
            }

            item { Heading("Feel") }
            item { Text("How firmly the phone buzzes under taps and results.", color = quiet, style = MaterialTheme.typography.bodySmall) }
            listOf("off" to "Off", "light" to "Light", "medium" to "Medium", "strong" to "Strong").forEach { (key, label) ->
                item(key = "haptics-$key") {
                    val view = androidx.compose.ui.platform.LocalView.current
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(settings.haptics == key, role = Role.RadioButton) {
                            model.updateSettings { it.copy(haptics = key) }
                            buzzPreview(view, key)
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(settings.haptics == key, onClick = null)
                        Spacer(Modifier.size(12.dp))
                        Text(label)
                    }
                }
            }

            item { Heading("Notifications") }
            item { Text("What a new device is told about to begin with. Each device can still change its own.", color = quiet, style = MaterialTheme.typography.bodySmall) }
            Settings.NOTICE_KINDS.forEach { kind ->
                item(key = "kind-$kind") { Switch(Settings.kindLabel(kind), settings.notifyKinds[kind] != false) { on -> model.updateSettings { it.withKind(kind, on) } } }
            }
            item(key = "quiet") { Switch("Quiet: nothing for now", settings.quiet) { on -> model.updateSettings { it.copy(quiet = on) } } }

            item(key = "ongoing") { Switch("Ongoing notification while agents work", settings.ongoing) { on -> model.updateSettings { it.copy(ongoing = on) } } }
            item(key = "ongoing-note") { Text("Counts and the agent that changed last, quietly in the shade, from when this phone last heard from your machines. The Agents widget (add it from the home screen) shows the same, per machine. Needs the phone's notification permission.", color = quiet, style = MaterialTheme.typography.bodySmall) }

            item { Heading("Usage") }
            item {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { model.openUsage(UsageFocus()) }, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Usage")
                        Text("Tokens, cache hits, estimated cost and plan limits on every machine", color = quiet, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("›", color = quiet, style = MaterialTheme.typography.titleLarge)
                }
            }

            item { Heading("Secrets") }
            item { Text("Let an agent get a password or key from 1Password, only after you approve it here with your fingerprint. The app never sees the secret.", color = quiet, style = MaterialTheme.typography.bodySmall) }
            if (bridges.isEmpty()) item { Text("Add a bridge first.", color = quiet) }
            bridges.forEach { b -> item(key = "secrets-${b.id}") { SecretsSettings(b.name, model.secrets(b)) } }

            item { Heading("Groves shown") }
            if (bridges.isEmpty()) item { Text("Add a bridge first.", color = quiet) }
            bridges.forEach { b -> bridgeGroves(model, b, settings, quiet) }

            item { Heading("Updates") }
            item { AppUpdateSection(model) }
            if (bridges.isNotEmpty()) {
                item { Text("Bridges update themselves; check one here.", color = quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
            }
            bridges.forEach { b -> item(key = "update-${b.id}") { BridgeUpdate(model.client(b)) } }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.bridgeGroves(model: AppModel, b: Bridge, settings: Settings, quiet: androidx.compose.ui.graphics.Color) {
    item(key = "groves-${b.id}") { GroveToggles(model, b, settings, quiet) }
}

@Composable
private fun GroveToggles(model: AppModel, b: Bridge, settings: Settings, quiet: androidx.compose.ui.graphics.Color) {
    val grove by model.client(b).grove.collectAsState()
    val groves = grove?.groves.orEmpty()
    Column(Modifier.fillMaxWidth()) {
        Text(b.name, style = MaterialTheme.typography.titleSmall)
        when {
            grove == null -> Text("Not read yet. Open the bridge once.", color = quiet, style = MaterialTheme.typography.bodySmall)
            groves.size < 2 -> Text("One grove: nothing to hide.", color = quiet, style = MaterialTheme.typography.bodySmall)
            else -> groves.forEach { g -> Switch(g.name, g.id !in settings.hidden(b.id)) { shown -> model.updateSettings { it.withGroveShown(b.id, g.id, shown) } } }
        }
    }
}

@Composable
private fun BridgeUpdate(client: BridgeClient) {
    val version by client.version.collectAsState()
    val update by client.update.collectAsState()
    val conn by client.conn.collectAsState()
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(client.bridge.name, style = MaterialTheme.typography.titleSmall)
                Text(if (version.isEmpty()) "Build not known yet" else "Build $version", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { client.checkForUpdate() }, enabled = conn == Conn.Online) { Text("Check for updates") }
        }
        update?.let { Text(it.text, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun Heading(text: String) =
    Text(text, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 20.dp, bottom = 4.dp))

/** A labelled switch whose whole row is the touch target (and what a screen reader reads as one control). */
@Composable
private fun Switch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        androidx.compose.material3.Switch(checked, onCheckedChange = null)
    }
}
