package com.jjrpf.grovemobile.app

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.Role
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

private val KIND_LABELS = listOf("waiting" to "An agent waits on you", "finished" to "An agent finished", "pr" to "My PRs change", "review" to "Review requests", "agent" to "Agent messages")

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

/**
 * What agents and scripts told the user (`grove notify`): the bridge's own history, newest first. A tap opens the
 * sender's chat, else the link; Mute silences that worktree's messages on this device (the bridge applies it).
 */
@Composable
fun AgentMessagesCard(controller: NotifyController, online: Boolean, panes: List<Pane>, onOpenPane: (Pane) -> Unit, openUrl: (String) -> Unit, onOpenInbox: ((String?) -> Unit)? = null) {
    val ui by controller.ui.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(online) { if (online) controller.loadMessages() }
    // Nothing to draw until the bridge has said there is something: a bridge without agent messages shows no card.
    if (ui.messages.isEmpty()) return
    val prefs = ui.subscription?.prefs
    val several = ui.messages.map { it.machine }.filter { it.isNotEmpty() }.toSet().size > 1
    val now = System.currentTimeMillis()
    GroupHeader("Agent messages")
    GroupCard {
        ui.messages.take(20).forEachIndexed { i, n ->
            if (i > 0) RowDivider(16.dp)
            val pane = n.pane?.let { id -> panes.firstOrNull { it.id == id } }
            val link = n.url?.takeIf { it.startsWith("https://") }
            val inboxClick: (() -> Unit)? = if (Inbox.isInboxNotice(n) && onOpenInbox != null) ({ onOpenInbox(Inbox.noticeFile(n)) }) else null
            val rowClick: (() -> Unit)? = inboxClick ?: if (pane != null) ({ onOpenPane(pane) }) else if (link != null) ({ openUrl(link) }) else null
            Column(Modifier.fillMaxWidth().then(if (rowClick != null) Modifier.clickable(onClick = rowClick) else Modifier).padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text((if (n.priority == "urgent" || n.priority == "high") "${n.priority.uppercase()} · " else "") + n.title, fontWeight = FontWeight.SemiBold)
                if (n.body.isNotEmpty()) Text(n.body, color = Quiet, style = MaterialTheme.typography.bodySmall, maxLines = 4)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text((agentSource(n, several).takeIf { it.isNotEmpty() }?.plus(" · ") ?: "") + agoText(n.at, now), Modifier.weight(1f), color = Quiet, style = MaterialTheme.typography.bodySmall)
                    if (prefs != null && n.worktree.isNotEmpty()) {
                        val on = prefs.worktreeOn(n.worktree)
                        TextButton(onClick = { scope.launch { controller.setWorktree(n.worktree, !on) } }, enabled = !ui.busy) { Text(if (on) "Mute" else "Unmute") }
                    }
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
            Text(own("Notifications"), fontWeight = FontWeight.SemiBold)
            // Firebase or UnifiedPush, where the build has both and the bridge offers UnifiedPush (or it is already the way). Without Firebase compiled in, UnifiedPush is the only way and there is no choice to draw.
            if (showMethodChoice(ui)) MethodRow(ui.method, !ui.busy && !ui.loading) { scope.launch { controller.chooseMethod(it) } }
            if (ui.method == PushMethod.UNIFIED) DistributorRows(ui, controller)
            when {
                !ui.supported -> {
                    Text(NO_PUSH_TITLE, color = Bad, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    Text(NO_PUSH_BODY, color = Quiet, style = MaterialTheme.typography.bodySmall)
                }
                ui.loading -> Text(if (online) "Checking…" else "Connect to the bridge to set notifications.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                !ui.bridgeCanPush && sub == null -> Text(bridgeCannotPush(ui.method), color = Quiet, style = MaterialTheme.typography.bodySmall)
                else -> {
                    ToggleRow("With the app closed", sub != null, !ui.busy) { on ->
                        if (!on) scope.launch { controller.turnOff() }
                        else if (Build.VERSION.SDK_INT >= 33 && !NoticeShower.allowed(context)) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else scope.launch { controller.turnOn() }
                    }
                    if (sub != null) {
                        DeviceProblems(controller)
                        KIND_LABELS.forEach { (kind, label) -> ToggleRow(label, sub.prefs.kinds[kind] != false, !ui.busy) { scope.launch { controller.setKind(kind, it) } } }
                        if (ui.canGroup) {
                            ToggleRow("Group routine updates", ui.group, !ui.busy) { scope.launch { controller.setGroup(it) } }
                            Text("At most one every 5 minutes, to save battery. Questions, approvals and urgent messages still come at once.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                        }
                        // Per grove only where there is a choice to make.
                        if (groves.size > 1) {
                            Text(own("From"), color = Quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                            groves.forEach { g -> ToggleRow(g.name, sub.prefs.groveOn(g.id), !ui.busy) { scope.launch { controller.setGrove(g.id, it) } } }
                        }
                        // Agent messages, per worktree: only worktrees that have sent one (or are muted already) are offered.
                        val worktrees = muteChoices(ui.messages, sub.prefs)
                        if (worktrees.isNotEmpty()) {
                            Text(own("Agent messages from"), color = Quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                            worktrees.forEach { w -> ToggleRow(w, sub.prefs.worktreeOn(w), !ui.busy) { scope.launch { controller.setWorktree(w, it) } } }
                        }
                        QuietHoursRows(sub.prefs.quietHours, !ui.busy) { scope.launch { controller.setQuietHours(it) } }
                        ToggleRow("Quiet (nothing for now)", sub.prefs.quiet, !ui.busy) { scope.launch { controller.setQuiet(it) } }
                        TextButton(onClick = { scope.launch { controller.test() } }, enabled = !ui.busy) { Text(own("Send a test")) }
                        val lastWake = remember(ui) { PrefsPushStore(context).lastWake }
                        if (lastWake.isNotEmpty()) Text(lastWake, color = Quiet, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            ui.message?.let { Text(it, color = if (it.startsWith("Sent")) Quiet else Bad, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Why a bridge can't push the way chosen, and what fixes it. */
fun bridgeCannotPush(method: String): String =
    if (method == PushMethod.UNIFIED) "This bridge doesn't offer UnifiedPush. It needs a grove with UnifiedPush turned on (GM_UNIFIEDPUSH=on on a stable one; see the README)."
    else "This bridge can't push to the app yet. It needs the push relay or GM_FCM_KEY_FILE (see the README)."

@Composable
private fun MethodRow(method: String, enabled: Boolean, onChoose: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(own("Delivered by"), Modifier.weight(1f), color = Quiet, style = MaterialTheme.typography.bodySmall)
        for ((id, label) in listOf(PushMethod.FCM to "Firebase", PushMethod.UNIFIED to "UnifiedPush")) {
            val on = method == id
            val pick = { if (!on) onChoose(id) }
            if (on) Button(onClick = pick, enabled = enabled) { Text(label) } else OutlinedButton(onClick = pick, enabled = enabled) { Text(label) }
        }
    }
}

/** UnifiedPush needs a distributor app on the phone: say so when there is none, and let the person choose when there are several. */
@Composable
private fun DistributorRows(ui: NotifyUi, controller: NotifyController) {
    when {
        ui.distributors.isEmpty() -> Text(NO_DISTRIBUTOR, color = Bad, style = MaterialTheme.typography.bodySmall)
        ui.distributors.size == 1 -> Text("Delivered through ${ui.distributors[0].label}.", color = Quiet, style = MaterialTheme.typography.bodySmall)
        else -> {
            Text(if (ui.distributor == null) PICK_DISTRIBUTOR else "Delivered through:", color = Quiet, style = MaterialTheme.typography.bodySmall)
            ui.distributors.forEach { d ->
                val on = d.pkg == ui.distributor
                val pick = { controller.chooseDistributor(d.pkg) }
                if (on) Button(onClick = pick, enabled = !ui.busy) { Text(d.label) } else OutlinedButton(onClick = pick, enabled = !ui.busy) { Text(d.label) }
            }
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
        TextButton(onClick = { onChange(QuietHours.step(minutes, -1)) }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "$label half an hour earlier" }) { Text(own("−"), modifier = Modifier.clearAndSetSemantics {}) }
        Text(QuietHours.clock(minutes), fontWeight = FontWeight.SemiBold)
        TextButton(onClick = { onChange(QuietHours.step(minutes, 1)) }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "$label half an hour later" }) { Text(own("+"), modifier = Modifier.clearAndSetSemantics {}) }
    }
}

@Composable
internal fun ToggleRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}
