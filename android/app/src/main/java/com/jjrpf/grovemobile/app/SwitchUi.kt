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

/** [client]'s machine for the row and sheet: what it has read, and where its hand-overs go. */
internal fun switchesOn(client: BridgeClient, name: String, groves: List<GroveInfo>, reads: Map<String, SwitchRead>) =
    SwitchesOn(client.bridge.id, name, groves, reads) { action, subject, frame ->
        val id = client.newId()
        if (!client.act(id, action, subject, frame(id))) client.notOnline()
    }

/** The Grove page's entry: shown only where a grove answered with its timeline, so an older bridge or grove shows nothing. */
@Composable
fun SwitchesRow(reads: Collection<SwitchRead>, onClick: () -> Unit) {
    if (reads.none { it.error.isEmpty() }) return
    val n = Switches.count(reads)
    GroupCard {
        BoardRow(onClick = onClick, avatar = null) {
            RowName("Agent switches")
            RowSub(if (n == 0) "None yet. Hand the Desk or every limited session to another agent." else "$n with a switch on record")
        }
    }
}

/** Every grove's timelines in one sheet, a section per machine, with handing that machine's Desk, or every limited session on it, over to another agent. */
@Composable
fun SwitchesSheet(machines: List<SwitchesOn>, onClose: () -> Unit) {
    // The machine is kept with the dialog, so a hand-over goes to the one it was asked on.
    var desk by remember { mutableStateOf<Pair<SwitchesOn, String>?>(null) }
    var bulk by remember { mutableStateOf<Pair<SwitchesOn, String>?>(null) }
    desk?.let { (on, gid) ->
        HandOverDialog("the Desk", Switches.desk(on.reads[gid])?.owner.orEmpty(), Switches.seenIn(on.reads.values), onNo = { desk = null }) { to, account, model ->
            on.send("switch", "the Desk") { id -> GroveDo.switch(id, gid, "", "", to, account, model, desk = true) }
            desk = null; onClose()
        }
    }
    bulk?.let { (on, gid) ->
        BulkDialog(Switches.seenIn(on.reads.values), onNo = { bulk = null }) { from, to, limited, account ->
            on.send("switch-bulk", "") { id -> GroveDo.switchBulk(id, gid, from, to, limited, account) }
            bulk = null; onClose()
        }
    }
    GroveSheet(onClose) {
        SheetTitle("Agent switches", "One timeline per Desk or worktree, across agents and accounts. grove never blocks a switch; it says why when it refuses.")
        machines.forEach { on ->
            if (on.name.isNotEmpty()) Text(on.name, color = OnBg, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 18.dp))
            val shown = on.groves.filter { it.error.isEmpty() }.ifEmpty { listOf(GroveInfo("", "", "", "", true)) }
            shown.forEach { gv ->
                val read = on.reads[gv.id]
                if (shown.size > 1) Text(gv.name, color = OnBg, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp))
                read?.error?.takeIf { it.isNotEmpty() }?.let { Note(it) }
                read?.threads?.forEach { SwitchTimeline(it, it.target) }
                if (read != null && read.error.isEmpty()) {
                    PillButton("Hand the Desk to another agent…", { desk = on to gv.id }, Modifier.fillMaxWidth().padding(top = 12.dp))
                    PillButton("Hand over every limited session…", { bulk = on to gv.id }, Modifier.fillMaxWidth().padding(top = 8.dp))
                }
            }
        }
        PillButton("Close", onClose, Modifier.fillMaxWidth().padding(top = 12.dp))
    }
}
