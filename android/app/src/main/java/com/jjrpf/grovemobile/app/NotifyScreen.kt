package com.jjrpf.grovemobile.app

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

// The notifications part of a bridge's page. Thin on purpose: NotifyController decides, this draws.



/** What the bridge's page says in a build without Firebase compiled in (no google-services.json when it was built). */
internal const val NO_PUSH_TITLE = "This build of the app has no push compiled in."
internal const val NO_PUSH_BODY = "Notifications with the app closed can't work in it, whatever the bridge does. You still see updates here while the app is open. " +
    "A build needs the Firebase file google-services.json (in CI, the GOOGLE_SERVICES_JSON_BASE64 secret): see the README's Android push."

private val KIND_LABELS = listOf("waiting" to "An agent waits on you", "finished" to "An agent finished", "pr" to "My PRs change", "review" to "Review requests")

/** Notices that came while the app is open (`notices.watch`), so they show without Firebase. */
@Composable
fun RecentNotices(notices: List<Notice>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        notices.forEach { n ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Panel)) {
                Column(Modifier.padding(12.dp)) {
                    Text(n.title, fontWeight = FontWeight.SemiBold)
                    if (n.body.isNotEmpty()) Text(n.body, color = Quiet, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** How the phone stands for notifications, read again each time the app comes back (from the phone's settings, say). */
@Composable
private fun rememberDeviceState(): DeviceState {
    val context = LocalContext.current
    var state by remember { mutableStateOf(DeviceChecks.read(context)) }
    LifecycleResumeEffect(Unit) {
        state = DeviceChecks.read(context)
        onPauseOrDispose {}
    }
    return state
}

/**
 * What stands between a push and a notification on this phone, each with the button that fixes it.
 * [onlyBlocking]: only what stops notifications altogether (the banner at the top of the Grove page).
 */
@Composable
fun DeviceProblems(controller: NotifyController, onlyBlocking: Boolean = false) {
    val ui by controller.ui.collectAsState()
    val context = LocalContext.current
    val device = rememberDeviceState()
    var asked by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { asked = true }
    // Android asks only twice; after a refusal the switch is in the phone's settings.
    val problems = deviceProblems(ui.subscription != null, device, canAskPermission = Build.VERSION.SDK_INT >= 33 && !asked).filter { !onlyBlocking || it.blocking }
    problems.forEach { p ->
        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
            Column(Modifier.padding(12.dp)) {
                Text(p.text, color = if (p.blocking) Bad else Quiet, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    if (p.fix == Fix.AskPermission) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else context.startActivity(DeviceChecks.settingsIntent(context, p.fix))
                }) { Text(p.action) }
            }
        }
    }
}

@Composable
fun NotifyCard(controller: NotifyController, online: Boolean, groves: List<GroveInfo> = emptyList()) {
    val ui by controller.ui.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(online) { if (online) controller.refresh() }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Subscribed either way: a refusal then shows as a problem with its fix, rather than the switch silently staying off.
        scope.launch { controller.turnOn() }
    }
    val sub = ui.subscription
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Notifications", fontWeight = FontWeight.SemiBold)
            when {
                !ui.supported -> {
                    Text(NO_PUSH_TITLE, color = Bad, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    Text(NO_PUSH_BODY, color = Quiet, style = MaterialTheme.typography.bodySmall)
                }
                ui.loading -> Text(if (online) "Checking…" else "Connect to the bridge to set notifications.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                !ui.bridgeCanPush && sub == null -> Text("This bridge can't push to the app yet. It needs GM_FCM_KEY_FILE (see the README).", color = Quiet, style = MaterialTheme.typography.bodySmall)
                else -> {
                    ToggleRow("With the app closed", sub != null, !ui.busy) { on ->
                        if (!on) scope.launch { controller.turnOff() }
                        else if (Build.VERSION.SDK_INT >= 33 && !NoticeShower.allowed(context)) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else scope.launch { controller.turnOn() }
                    }
                    if (sub != null) {
                        DeviceProblems(controller)
                        KIND_LABELS.forEach { (kind, label) -> ToggleRow(label, sub.prefs.kinds[kind] != false, !ui.busy) { scope.launch { controller.setKind(kind, it) } } }
                        // Per grove only where there is a choice to make.
                        if (groves.size > 1) {
                            Text("From", color = Quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                            groves.forEach { g -> ToggleRow(g.name, sub.prefs.groveOn(g.id), !ui.busy) { scope.launch { controller.setGrove(g.id, it) } } }
                        }
                        QuietHoursRows(sub.prefs.quietHours, !ui.busy) { scope.launch { controller.setQuietHours(it) } }
                        ToggleRow("Quiet (nothing for now)", sub.prefs.quiet, !ui.busy) { scope.launch { controller.setQuiet(it) } }
                        TextButton(onClick = { scope.launch { controller.test() } }, enabled = !ui.busy) { Text("Send a test") }
                        val lastWake = remember(ui) { PrefsPushStore(context).lastWake }
                        if (lastWake.isNotEmpty()) Text(lastWake, color = Quiet, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            ui.message?.let { Text(it, color = if (it.startsWith("Sent")) Quiet else Bad, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Quiet hours: a switch, then from and to in half-hour steps, on the phone's clock. The bridge holds back what comes in them. */
@Composable
private fun QuietHoursRows(hours: QuietHours?, enabled: Boolean, onChange: (QuietHours?) -> Unit) {
    ToggleRow("Quiet hours", hours != null, enabled) { on -> onChange(if (on) QuietHours(22 * 60, 7 * 60, java.util.TimeZone.getDefault().id) else null) }
    if (hours == null) return
    // Moving abroad moves the hours with the phone: each change sends the phone's zone as it is now.
    val zone = java.util.TimeZone.getDefault().id
    TimeRow("From", hours.from, enabled) { onChange(hours.copy(from = it, tz = zone).takeIf { q -> q.from != q.to } ?: hours) }
    TimeRow("To", hours.to, enabled) { onChange(hours.copy(to = it, tz = zone).takeIf { q -> q.from != q.to } ?: hours) }
}

@Composable
private fun TimeRow(label: String, minutes: Int, enabled: Boolean, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Quiet)
        TextButton(onClick = { onChange(QuietHours.step(minutes, -1)) }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "$label half an hour earlier" }) { Text("−") }
        Text(QuietHours.clock(minutes), fontWeight = FontWeight.SemiBold)
        TextButton(onClick = { onChange(QuietHours.step(minutes, 1)) }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "$label half an hour later" }) { Text("+") }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onChange, enabled = enabled)
    }
}
