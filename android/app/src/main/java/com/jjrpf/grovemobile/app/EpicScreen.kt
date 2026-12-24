package com.jjrpf.grovemobile.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** An epic and the grove whose board shows it. */
data class EpicRef(val grove: String, val epic: String)

private data class Ask(val action: String, val key: String?, val summary: String?, val anyway: Boolean)

private sealed class Dlg {
    data class Step(val row: EpicRow) : Dlg()
    data object Add : Dlg()
    data class Confirm(val title: String, val text: String, val verb: String, val ask: Ask) : Dlg()
    data class Waiting(val ask: Ask) : Dlg()
    data class Result(val ask: Ask, val ok: Boolean, val out: String) : Dlg()
}

/** The epic screen: its plan, the next step to start, and merge / done / add through grove. grove decides; this draws. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpicScreen(client: BridgeClient, ref: EpicRef, groveName: String?, feature: FeatureState?, onBack: () -> Unit) {
    val conn by client.conn.collectAsState()
    val docs by client.epics.collectAsState()
    val doc = docs[Epics.keyOf(ref.grove, ref.epic)]
    val available = feature?.available == true
    var dialog by remember { mutableStateOf<Dlg?>(null) }
    val runs by client.runs.collectAsState()
    var pending by remember { mutableStateOf<Pair<String, Ask>?>(null) }
    val uri = LocalUriHandler.current

    // Read the plan when this opens and whenever the connection comes back.
    LaunchedEffect(ref, conn, available) { if (conn is Conn.Online && available) client.send(Epics.get(ref.grove, ref.epic).toString()) }
    // grove's answer to an action asked here (it also lands in the actions log): show it here, and read the plan again.
    LaunchedEffect(runs, pending) {
        val (id, ask) = pending ?: return@LaunchedEffect
        val result = runs.firstOrNull { it.id == id }?.result ?: return@LaunchedEffect
        pending = null
        client.dismissRun(id)
        client.send(Epics.get(ref.grove, ref.epic, force = true).toString())
        dialog = Dlg.Result(ask, result.ok, result.out)
    }
    fun run(ask: Ask) {
        val id = client.newId()
        if (client.act(id, ask.action, ask.key ?: ref.epic, Epics.action(id, ask.action, ref.grove, ref.epic, ask.key, ask.summary, ask.anyway).toString())) { pending = id to ask; dialog = Dlg.Waiting(ask) }
        else dialog = Dlg.Result(ask, false, "Not connected to the bridge. Try again when it is back.")
    }

    val p = doc?.plan
    Scaffold(
        containerColor = Bg,
        topBar = {
            TopAppBar(
                title = { Text(ref.epic) },
                navigationIcon = { TextButton(onClick = onBack) { Text("‹ Grove") } },
                actions = { if (p != null) TextButton(onClick = { dialog = Dlg.Add }) { Text("Add a step") } },
            )
        },
    ) { pad ->
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!available) {
                item { Text("${ref.epic}'s plan can't be shown: ${Epics.why(groveName, feature?.why.orEmpty())}.", color = Quiet) }
                return@LazyColumn
            }
            if (doc == null) item { Text("Reading ${ref.epic}…", color = Quiet) }
            doc?.error?.takeIf { it.isNotEmpty() }?.let { err -> item { Text(err, color = Bad) }; item { TextButton(onClick = { client.send(Epics.get(ref.grove, ref.epic, true).toString()) }) { Text("Refresh") } } }
            if (p == null) return@LazyColumn
            val next = Epics.nextStep(p)
            item { Head(p, groveName, next, onStart = { r -> dialog = confirmStart(p, r) }, onOpenPr = { uri.openUri(it) }) }
            val notes = listOf(
                p.jiraWhy.takeIf { it.isNotEmpty() }?.let { "Jira not read: $it" }, p.prWhy.takeIf { it.isNotEmpty() }?.let { "GitHub not read: $it" },
                p.herdrWhy.takeIf { it.isNotEmpty() }?.let { "herdr not read: $it" },
            ).filterNotNull() + p.warnings
            items(notes.size) { Text(notes[it], color = Warn, style = MaterialTheme.typography.bodySmall) }
            val steps = p.rows.filterNot { it.stray }
            val strays = p.rows.filter { it.stray }
            for ((label, rows) in listOf("Plan" to steps, "Also cut from the branch" to strays)) {
                if (rows.isEmpty()) continue
                item { Section(label) }
                itemsIndexed(rows) { i, r -> StepCard(r, i, next === r, onClick = { dialog = Dlg.Step(r) }) }
            }
            if (p.rows.isEmpty()) item { Text("No steps yet. Add one.", color = Quiet) }
            item { TextButton(onClick = { client.send(Epics.get(ref.grove, ref.epic, true).toString()) }) { Text("Refresh") } }
        }
    }

    when (val d = dialog) {
        null -> {}
        is Dlg.Step -> if (p != null) StepDialog(p, d.row, onClose = { dialog = null }, onPr = { uri.openUri(it) }, onAction = { dialog = it })
        Dlg.Add -> AddStepDialog(ref.epic, groveName, onClose = { dialog = null }, onAdd = { run(Ask("epic-add", null, it, false)) })
        is Dlg.Confirm -> AlertDialog(
            onDismissRequest = { dialog = null }, title = { Text(d.title) }, text = { Text(d.text) },
            confirmButton = { TextButton(onClick = { run(d.ask) }) { Text(d.verb) } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
        is Dlg.Waiting -> AlertDialog(
            onDismissRequest = {}, title = { Text("${Epics.verbs[d.ask.action]} ${d.ask.key ?: "a step"}") },
            text = { Text("grove epic ${ref.epic} is on it… This can take a few minutes.", color = Quiet) },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text("Close") } },
        )
        is Dlg.Result -> {
            val anyway = Epics.offersAnyway(d.ask.action, d.ok, d.out, d.ask.anyway)
            val verb = Epics.verbs[d.ask.action]
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(if (d.ok) "$verb ${d.ask.key ?: "a step"}: done" else if (anyway) "grove asks first" else "grove refused") },
                text = { Text(d.out.ifEmpty { if (d.ok) "Done." else "No output." }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, modifier = Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { if (anyway) TextButton(onClick = { run(d.ask.copy(anyway = true)) }) { Text("$verb anyway", color = Warn) } else TextButton(onClick = { dialog = null }) { Text("OK") } },
                dismissButton = if (anyway) ({ TextButton(onClick = { dialog = null }) { Text("Cancel") } }) else null,
            )
        }
    }
}

private fun confirmStart(p: EpicPlan, r: EpicRow) = Dlg.Confirm("Start ${r.key}?", Epics.startText(p, r), "Start", Ask("epic-start", r.key, null, false))

@Composable
private fun Head(p: EpicPlan, groveName: String?, next: EpicRow?, onStart: (EpicRow) -> Unit, onOpenPr: (String) -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(p.summary.ifEmpty { p.epic }, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (p.status.isNotEmpty()) Chip(p.status)
            }
            if (groveName != null) Kv("Grove", groveName)
            Kv("Branch", p.branch.ifEmpty { "none recorded yet" })
            if (p.ahead != null && p.behind != null) Kv("Against main", "${p.ahead} ahead, ${p.behind} behind")
            p.pr?.let { pr ->
                val text = listOf("#${pr.number} ${pr.state}", pr.checks.takeIf { it.isNotEmpty() }?.let { "checks $it" }).filterNotNull().joinToString(", ")
                Row { Text("Integration PR  ", color = Quiet, style = MaterialTheme.typography.bodySmall); Text(text, color = Accent, style = MaterialTheme.typography.bodySmall, modifier = Modifier.clickable(enabled = pr.url.isNotEmpty()) { onOpenPr(pr.url) }) }
            }
            Kv("Steps", "${p.done} of ${p.steps} done")
            LinearProgressIndicator(progress = { if (p.steps > 0) p.done.toFloat() / p.steps else 0f }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Epic progress"; stateDescription = "${p.done} of ${p.steps} steps done" }, color = Accent, trackColor = Bg)
            if (next != null) TextButton(onClick = { onStart(next) }) { Text("Start ${next.key}", color = Accent) }
        }
    }
}

@Composable
private fun Kv(k: String, v: String) = Row {
    Text("$k  ", color = Quiet, style = MaterialTheme.typography.bodySmall)
    Text(v, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun tone(t: Epics.Tone) = when (t) { Epics.Tone.Good -> Accent; Epics.Tone.Warn -> Warn; Epics.Tone.Bad -> Bad; Epics.Tone.Plain -> Quiet }

@Composable
private fun StepCard(r: EpicRow, i: Int, isNext: Boolean, onClick: () -> Unit) {
    val done = Epics.finished(r.status)
    val w = r.worktrees.firstOrNull()
    val agent = w?.agent?.takeIf { it.isNotEmpty() && it != "-" }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick), colors = CardDefaults.cardColors(containerColor = Surface)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(if (r.stray) "·" else if (done) "✓" else "${i + 1}", color = if (done) Accent else if (isNext) Warn else Quiet, fontWeight = FontWeight.SemiBold)
                Text(r.key ?: w?.folder ?: "?", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (r.isBranchTicket) Chip("branch")
                if (isNext) Chip("Next", Accent)
                Epics.prChip(r.pr)?.let { Chip(it.text, tone(it.tone)) }
            }
            Text(listOf(r.status, if (w != null) agent ?: "no agent open" else "").filter { it.isNotEmpty() }.joinToString(" · "), color = Quiet, style = MaterialTheme.typography.bodySmall)
            if (r.summary.isNotEmpty()) Text(r.summary, style = MaterialTheme.typography.bodySmall)
            if (r.waitsOn.isNotEmpty()) Text("waits on ${Epics.waitsText(r)}", color = if (Epics.openWaits(r).isNotEmpty()) Warn else Quiet, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun StepDialog(p: EpicPlan, r: EpicRow, onClose: () -> Unit, onPr: (String) -> Unit, onAction: (Dlg) -> Unit) {
    val step = r.key != null && !r.isBranchTicket && !r.stray
    val open = r.key in p.open
    val w = r.worktrees.firstOrNull()
    val pr = r.pr
    // Offered where they make sense; grove checks each one again and refuses what it won't do.
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(r.key ?: w?.folder ?: "Worktree") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Epics.stepNote(r).takeIf { it.isNotEmpty() }?.let { Text(it, color = Quiet, style = MaterialTheme.typography.bodySmall) }
                if (r.summary.isNotEmpty()) Text(r.summary)
                if (r.waitsOn.isNotEmpty()) Kv("Waits on", Epics.waitsText(r))
                Kv("Worktree", w?.let { it.folder + if (it.elsewhere) " (in ${it.repo})" else "" } ?: "not started")
                if (pr != null) Kv("PR", listOfNotNull("#${pr.number} ${pr.state}", "conflicts".takeIf { pr.mergeable == "conflicting" }, pr.checks.takeIf { it.isNotEmpty() }?.let { "checks $it" }, "goes to ${pr.base}".takeIf { pr.elsewhere }).joinToString(", "))
                if (pr != null && pr.url.isNotEmpty()) TextButton(onClick = { onPr(pr.url) }) { Text("Open the PR", color = Accent) }
                if (step && open && r.worktrees.isEmpty()) TextButton(onClick = { onAction(confirmStart(p, r)) }) { Text("Start this step…") }
                if (step && pr != null && pr.ghState == "OPEN") TextButton(onClick = { onAction(Dlg.Confirm("Merge ${r.key} into the branch?", Epics.mergeText(p, r), "Merge", Ask("epic-merge", r.key, null, false))) }) { Text("Merge its PR into the branch…") }
                if (step && open) TextButton(onClick = { onAction(Dlg.Confirm("Mark ${r.key} done?", Epics.doneText(r), "Mark done", Ask("epic-done", r.key, null, false))) }) { Text("Mark done: worked on the branch itself…") }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

@Composable
internal fun AddStepDialog(epic: String, groveName: String?, onClose: () -> Unit, onAdd: (String) -> Unit) {
    var summary by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Add a step to $epic${groveName?.let { " in $it" } ?: ""}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("grove creates it in the tracker as a child of the epic: Backlog, assigned to you, labelled like the epic, with the template description. Write its detail in the epic's own tab.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(summary, { summary = it.take(200) }, label = { Text("Summary") }, modifier = Modifier.semantics { contentDescription = "Summary" })
            }
        },
        confirmButton = { TextButton(enabled = summary.isNotBlank(), onClick = { onAdd(summary.trim()) }) { Text("Add step") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}
