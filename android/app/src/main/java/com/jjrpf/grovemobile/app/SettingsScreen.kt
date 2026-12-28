package com.jjrpf.grovemobile.app

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.layout.Box
import androidx.activity.compose.BackHandler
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
fun SettingsScreen(
    model: AppModel, embedded: Boolean = false, onRepos: (() -> Unit)? = null, backButton: Boolean = !embedded,
    /** The bridge whose page this is in, for its own notification controls; null where Settings isn't inside one. */
    notify: NotifyController? = null, online: Boolean = false, groves: List<GroveInfo> = emptyList(),
    /** Which sub-page to open on: "" for the list, [NOTIFICATIONS] for Notifications. */
    startOn: String = "", onBack: () -> Unit,
) {
    val settings by model.settings.collectAsState()
    val bridges by model.bridges.collectAsState()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    var sub by rememberSaveable(startOn) { mutableStateOf(startOn) }
    BackHandler(enabled = sub.isNotEmpty()) { sub = "" }
    // Only where a bridge serves two or more groves is there anything to hide.
    val choiceBridges = bridges.filter { b -> hasGroveChoice(model.client(b).grove.collectAsState().value?.groves?.size) }
    if (sub == VAULT) {
        VaultPage(model, embedded, back = { sub = "" })
        return
    }
    if (sub == NOTIFICATIONS) {
        NotificationsSettings(model, notify, online, groves, embedded, back = { sub = "" })
        return
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        // Settings opens from the cog in a page's header: Back (and the system Back) goes to Grove.
        LargeHeader(own("Settings")) { if (backButton) ToolButton(own("Back"), onBack) { Icon(IconKind.Back, OnBg) } }
        val pad = PaddingValues(0.dp)
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(start = 22.dp, end = 22.dp, bottom = if (embedded) 110.dp else 32.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Repos sits here now that the bar is Grove, Tickets, Usage and Settings. Only where a bridge's page opened Settings.
            onRepos?.let { open ->
                item(key = "repos") {
                    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = own("Repos"), onClick = open).padding(top = 12.dp)) {
                        Text(own("Repos"), style = MaterialTheme.typography.titleMedium)
                        Text(own("Every repo grove knows, its rules, and adding one."), color = quiet, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            // Notifications: one page, with this bridge's controls and the defaults a new device starts with.
            item(key = "notifications") {
                val ui = notify?.ui?.collectAsState()?.value
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = own("Notifications")) { sub = NOTIFICATIONS }.padding(top = 12.dp)) {
                    Text(own("Notifications"), style = MaterialTheme.typography.titleMedium)
                    Text(notifyStatus(ui, notify != null), color = quiet, style = MaterialTheme.typography.bodySmall)
                }
            }
            // The Grove vault: one page per bridge to see, change, add and forget what it remembers.
            if (bridges.isNotEmpty()) item(key = "vault") {
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = own("Vault")) { sub = VAULT }.padding(top = 12.dp)) {
                    Text(own("Vault"), style = MaterialTheme.typography.titleMedium)
                    Text(own("See, change, add and forget the secrets a bridge remembers."), color = quiet, style = MaterialTheme.typography.bodySmall)
                }
            }
            item(key = "feedback") {
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = own("Send feedback")) { Shots.openReport() }.padding(top = 12.dp)) {
                    Text(own("Send feedback"), style = MaterialTheme.typography.titleMedium)
                    Text(own("A problem or an idea, with pictures that don't show your work."), color = quiet, style = MaterialTheme.typography.bodySmall)
                }
            }
            item { Heading(own("Look and feel")) }
            item(key = "theme") { PickerRow(own("Look"), ThemeChoice.entries.map { it.key to it.label }, settings.theme.key) { k -> model.updateSettings { it.copy(theme = ThemeChoice.of(k)) } } }
            item(key = "haptics") {
                val view = androidx.compose.ui.platform.LocalView.current
                PickerRow(own("Feel: how firmly the phone buzzes"), HAPTIC_CHOICES, settings.haptics) { k ->
                    model.updateSettings { it.copy(haptics = k) }
                    buzzPreview(view, k)
                }
            }

            item { Heading(own("Secrets")) }
            item { Text(own("Let an agent get a password or key from 1Password, only after you approve it here with your fingerprint. The app never sees the secret."), color = quiet, style = MaterialTheme.typography.bodySmall) }
            if (bridges.isEmpty()) item { Text(own("Add a bridge first."), color = quiet) }
            bridges.forEach { b -> item(key = "secrets-${b.id}") { SecretsSettings(b.name, model.secrets(b)) } }

            if (choiceBridges.isNotEmpty()) {
                item { Heading(own("Groves shown")) }
                choiceBridges.forEach { b -> bridgeGroves(model, b, settings, quiet) }
            }

            item { Heading(own("Updates")) }
            item { AppUpdateSection(model) }
            if (bridges.isNotEmpty()) {
                item { Text(own("Bridges update themselves."), color = quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
                item(key = "check-bridges") {
                    TextButton(onClick = { bridges.forEach { b -> model.client(b).let { c -> if (c.conn.value == Conn.Online) c.checkForUpdate() } } }) { Text(own("Check bridges for updates")) }
                }
                // A bridge's own line appears once it has an answer to show.
                bridges.forEach { b -> item(key = "update-${b.id}") { BridgeUpdate(model.client(b)) } }
            }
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
        groves.forEach { g -> Switch(g.name, g.id !in settings.hidden(b.id)) { shown -> model.updateSettings { it.withGroveShown(b.id, g.id, shown) } } }
    }
}

@Composable
private fun BridgeUpdate(client: BridgeClient) {
    val version by client.version.collectAsState()
    val update by client.update.collectAsState()
    if (!updateRowShown(update)) return
    Column(Modifier.fillMaxWidth()) {
        Text(client.bridge.name, style = MaterialTheme.typography.titleSmall)
        Text(if (version.isEmpty()) "Build not known yet" else "Build $version", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        update?.let { Text(it.text, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun Heading(text: CharSequence) =
    Text(text, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 20.dp, bottom = 4.dp))

/** A labelled switch whose whole row is the touch target (and what a screen reader reads as one control). */
@Composable
private fun Switch(label: CharSequence, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        androidx.compose.material3.Switch(checked, onCheckedChange = null)
    }
}

/** The Notifications sub-page's name: what [SettingsScreen] is told to start on, and its state key. */
internal const val NOTIFICATIONS = "notifications"

/** The Vault sub-page's state key. */
internal const val VAULT = "vault"

private val HAPTIC_CHOICES = listOf("off" to "Off", "light" to "Light", "medium" to "Medium", "strong" to "Strong")

/** A label with the current choice on one row; a tap lists the others. */
@Composable
private fun PickerRow(label: CharSequence, options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = words(own("Change: "), label)) { open = true }, verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Text(options.firstOrNull { it.first == selected }?.second ?: selected, color = MaterialTheme.colorScheme.primary)
        }
        DropdownMenu(open, { open = false }) {
            options.forEach { (key, text) -> DropdownMenuItem({ Text(text) }, { open = false; onPick(key) }) }
        }
    }
}

/**
 * Notifications, in one place: this bridge's own controls (when Settings is opened from a bridge's
 * page) and the defaults a new device starts with, with the ongoing notification.
 */
@Composable
private fun NotificationsSettings(model: AppModel, notify: NotifyController?, online: Boolean, groves: List<GroveInfo>, embedded: Boolean, back: () -> Unit) {
    val settings by model.settings.collectAsState()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        LargeHeader(own("Notifications")) { ToolButton(own("Back"), back) { Icon(IconKind.Back, OnBg) } }
        LazyColumn(contentPadding = PaddingValues(start = 22.dp, end = 22.dp, bottom = if (embedded) 110.dp else 32.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (notify != null) item(key = "bridge") { NotifyCard(notify, online, groves) }
            else item(key = "no-bridge") { Text(own("Open a bridge to set what it sends this phone."), color = quiet, style = MaterialTheme.typography.bodySmall) }
            item { Heading(own("New devices")) }
            item { Text(own("What a new device is told about to begin with. Each device can still change its own."), color = quiet, style = MaterialTheme.typography.bodySmall) }
            Settings.NOTICE_KINDS.forEach { kind ->
                item(key = "kind-$kind") { Switch(Settings.kindLabel(kind), settings.notifyKinds[kind] != false) { on -> model.updateSettings { it.withKind(kind, on) } } }
            }
            item(key = "quiet") { Switch(own("Quiet: nothing for now"), settings.quiet) { on -> model.updateSettings { it.copy(quiet = on) } } }
            item { Heading(own("On this phone")) }
            item(key = "ongoing") { Switch(own("Ongoing notification while agents work"), settings.ongoing) { on -> model.updateSettings { it.copy(ongoing = on) } } }
            item(key = "ongoing-note") { Text(own("Counts and the agent that changed last, quietly in the shade, from when this phone last heard from your machines. The Agents widget (add it from the home screen) shows the same, per machine. Needs the phone's notification permission."), color = quiet, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Only where a bridge serves two or more groves is there anything to hide. */
fun hasGroveChoice(groveCount: Int?): Boolean = (groveCount ?: 0) > 1

/** A bridge's update line shows once it has an answer from a check, not before. */
fun updateRowShown(result: UpdateResult?): Boolean = result != null

/** One line for the Settings entry and the Grove page's row: what notifications are doing for this phone. */
fun notifyStatus(ui: NotifyUi?, haveBridge: Boolean): String = when {
    ui == null && !haveBridge -> "Defaults for new devices, and the ongoing notification"
    ui == null || ui.loading -> "Checking…"
    !ui.supported -> "Not available in this build"
    ui.subscription != null -> "On with the app closed"
    !ui.bridgeCanPush -> if (ui.method == PushMethod.UNIFIED) "This bridge doesn't offer UnifiedPush yet" else "This bridge can't push to the app yet"
    else -> "Off with the app closed"
}
