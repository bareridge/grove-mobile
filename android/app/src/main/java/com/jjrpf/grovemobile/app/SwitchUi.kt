package com.jjrpf.grovemobile.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The switch timeline and switching from the phone (docs/bridge-protocol.md: "Switching agents").
// grove decides what a switch may do and says why: a refusal and any warning come back as the run
// banner's text, which is dismissable and never asks twice. Switch.kt has the reading.

/**
 * Keeps [client]'s switch timelines of [groves] current while this is on screen: asked when the bridge
 * comes online, when [signature] (what the board shows of agents) changes, and after a switch is answered.
 * A bridge or grove that doesn't know `switch.get` answers with an error the client ignores, and nothing is drawn.
 */
@Composable
fun SwitchReads(client: BridgeClient, groves: List<String>, signature: String) {
    val conn by client.conn.collectAsState()
    val runs by client.runs.collectAsState()
    val answered = runs.firstOrNull { it.action.startsWith("switch") && it.result != null }?.id
    LaunchedEffect(conn, groves, signature, answered) {
        if (conn is Conn.Online) groves.forEach { client.send(Switches.get(it)) }
    }
}

/** One thread's owner now, a note when both agents are out of usage, and a line per event, oldest first. Nothing when it has none. */
@Composable
fun SwitchTimeline(thread: SwitchThread?, title: String = "Agent switches") {
    if (thread == null || (thread.events.isEmpty() && thread.owner.isEmpty())) return
    Column(Modifier.fillMaxWidth().padding(top = 14.dp).background(Panel2, RoundedCornerShape(16.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, color = OnBg, fontWeight = FontWeight.SemiBold)
        if (thread.owner.isNotEmpty()) Text("Now with ${agentLabel(thread.owner)}", color = Quiet, fontSize = 13.sp)
        Switches.note(thread).takeIf { it.isNotEmpty() }?.let { Text(it, color = Warn, fontSize = 13.sp) }
        thread.events.forEach { Text("${Switches.stamp(it.at)} · ${Switches.line(it)}", color = Quiet, fontSize = 13.sp) }
    }
}

/** Hand a worktree's or the Desk's session to another agent (and account, model) with a note. Sent as grove switch; grove refuses what it must. */
@Composable
internal fun HandOverDialog(what: String, current: String, seen: Collection<String>, onNo: () -> Unit, onYes: (to: String, account: String, model: String) -> Unit) {
    var account by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    // The agent it has now can be picked once an account is given: the same agent on another account.
    val targets = Switches.targets(if (account.isBlank()) current else "", seen)
    var to by remember { mutableStateOf(Switches.targets(current, seen).firstOrNull()?.id.orEmpty()) }
    AlertDialog(
        onDismissRequest = onNo, containerColor = Panel, shape = RoundedCornerShape(22.dp),
        title = { Text("Hand $what over?", color = OnBg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Choices(targets.map { it.id to it.label }, to) { to = it }
                OutlinedTextField(account, { account = it }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Account (optional)" }, singleLine = true, label = { Text("Account (optional)") })
                OutlinedTextField(model, { model = it }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Model (optional)" }, singleLine = true, label = { Text("Model (optional)") })
                Text("grove waits for the agent to settle, then starts ${agentLabel(to)} with a note of the conversation. It refuses an agent still working or waiting on you. Can take up to 3 minutes.", color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = to.isNotEmpty() && (to != current || account.isNotBlank()), onClick = { onYes(to, account.trim(), model.trim()) }) { Text("Hand over", color = Accent, fontWeight = FontWeight.SemiBold) } },
        dismissButton = { TextButton(onClick = onNo) { Text("Cancel", color = Quiet) } },
    )
}

/** Hand over every session on one agent (by default only those at a real usage limit) to another. Sent as grove switch --from --to. */
@Composable
private fun BulkDialog(seen: Collection<String>, onNo: () -> Unit, onYes: (from: String, to: String, limited: Boolean, account: String) -> Unit) {
    val agents = Switches.targets("", seen)
    var from by remember { mutableStateOf(agents.firstOrNull()?.id.orEmpty()) }
    var to by remember { mutableStateOf(agents.getOrNull(1)?.id.orEmpty()) }
    var limited by remember { mutableStateOf(true) }
    var account by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onNo, containerColor = Panel, shape = RoundedCornerShape(22.dp),
        title = { Text("Hand over sessions?", color = OnBg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("From", color = Quiet, fontSize = 13.sp)
                Choices(agents.map { it.id to it.label }, from) { from = it }
                Text("To", color = Quiet, fontSize = 13.sp)
                Choices(agents.map { it.id to it.label }, to) { to = it }
                Choices(listOf("limited" to "Limited only", "all" to "All sessions"), if (limited) "limited" else "all") { limited = it == "limited" }
                OutlinedTextField(account, { account = it }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Account (optional)" }, singleLine = true, label = { Text("Account (optional)") })
                Text("grove hands over each session on ${agentLabel(from)}${if (limited) " that shows a usage limit" else ""} to ${agentLabel(to)}, one result for the lot. Can take up to 5 minutes.", color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = from.isNotEmpty() && to.isNotEmpty() && (from != to || account.isNotBlank()), onClick = { onYes(from, to, limited, account.trim()) }) { Text("Hand over", color = Accent, fontWeight = FontWeight.SemiBold) } },
        dismissButton = { TextButton(onClick = onNo) { Text("Cancel", color = Quiet) } },
    )
}

/** The Grove page's entry: shown only where a grove answered with its timeline, so an older bridge or grove shows nothing. */
@Composable
fun SwitchesRow(reads: Map<String, SwitchRead>, onClick: () -> Unit) {
    if (reads.values.none { it.error.isEmpty() }) return
    val n = Switches.count(reads.values)
    GroupCard {
        BoardRow(onClick = onClick, avatar = null) {
            RowName("Agent switches")
            RowSub(if (n == 0) "None yet. Hand the Desk or every limited session to another agent." else "$n with a switch on record")
        }
    }
}

/** Every grove's timelines in one sheet, with handing the Desk, or every limited session, over to another agent. */
@Composable
fun SwitchesSheet(client: BridgeClient, groves: List<GroveInfo>, onClose: () -> Unit) {
    val reads by client.switches.collectAsState()
    var desk by remember { mutableStateOf<String?>(null) }
    var bulk by remember { mutableStateOf<String?>(null) }
    val seen = Switches.seenIn(reads.values)
    val shown = groves.filter { it.error.isEmpty() }.ifEmpty { listOf(GroveInfo("", "", "", "", true)) }
    desk?.let { gid ->
        HandOverDialog("the Desk", Switches.desk(reads[gid])?.owner.orEmpty(), seen, onNo = { desk = null }) { to, account, model ->
            val id = client.newId()
            if (!client.act(id, "switch", "the Desk", GroveDo.switch(id, gid, "", "", to, account, model, desk = true))) client.notOnline()
            desk = null; onClose()
        }
    }
    bulk?.let { gid ->
        BulkDialog(seen, onNo = { bulk = null }) { from, to, limited, account ->
            val id = client.newId()
            if (!client.act(id, "switch-bulk", "", GroveDo.switchBulk(id, gid, from, to, limited, account))) client.notOnline()
            bulk = null; onClose()
        }
    }
    GroveSheet(onClose) {
        SheetTitle("Agent switches", "One timeline per Desk or worktree, across agents and accounts. grove never blocks a switch; it says why when it refuses.")
        shown.forEach { gv ->
            val read = reads[gv.id]
            if (shown.size > 1) Text(gv.name, color = OnBg, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp))
            read?.error?.takeIf { it.isNotEmpty() }?.let { Note(it) }
            read?.threads?.forEach { SwitchTimeline(it, it.target) }
            if (read != null && read.error.isEmpty()) {
                PillButton("Hand the Desk to another agent…", { desk = gv.id }, Modifier.fillMaxWidth().padding(top = 12.dp))
                PillButton("Hand over every limited session…", { bulk = gv.id }, Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }
        PillButton("Close", onClose, Modifier.fillMaxWidth().padding(top = 12.dp))
    }
}
