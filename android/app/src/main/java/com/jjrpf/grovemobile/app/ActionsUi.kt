package com.jjrpf.grovemobile.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape

// The thin Compose layer over Actions.kt: what to draw and what to send. Every rule is grove's;
// a refusal is shown as grove printed it. Sheets and confirmations are in the app (never the
// system's dialogs), styled as web/style.css's .sheet-card.

/** What the last action sent from this phone is doing or said, until dismissed. */
@Composable
fun RunBanner(client: BridgeClient) {
    val runs by client.runs.collectAsState()
    val r = runs.firstOrNull() ?: return
    val res = r.result
    val buzzLong = rememberBuzzLong()
    LaunchedEffect(r.id, res != null) { if (res != null) buzzLong() }
    val (heading, text) = runBanner(r)
    val color = if (res == null) Warn else if (res.ok) Ok else Bad
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).background(Panel, RoundedCornerShape(16.dp)).padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 6.dp), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            heading?.let { Text(it, color = Quiet, fontSize = 12.sp) }
            Text(text, color = color, fontSize = 13.sp)
        }
        if (!r.running) LinkButton(own("Dismiss")) { client.dismissRun(r.id) }
    }
}

private fun subject(r: Row) = "${r.repo}/${r.folder}"

/** An in-app confirmation (web's askConfirm): a rounded panel, the destructive answer in red. */
@Composable
fun ConfirmDialog(title: String, body: String, yes: String, danger: Boolean = false, onYes: () -> Unit, onNo: () -> Unit) {
    AlertDialog(
        onDismissRequest = onNo, containerColor = Panel, shape = RoundedCornerShape(22.dp),
        title = { Text(title, color = OnBg, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) },
        text = { Text(body, color = Quiet) },
        confirmButton = { TextButton(onClick = onYes) { Text(yes, color = if (danger) Bad else Accent, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold) } },
        dismissButton = { TextButton(onClick = onNo) { Text(own("Cancel"), color = Quiet) } },
    )
}

/** The sheet for one worktree (web's groveSheet): its facts, links, and the menu [rowActions] says. */
@Composable
fun RowSheet(client: BridgeClient, opened: Row, panes: List<Pane>, groveName: String?, epicsOn: Boolean, onOpenPane: (Pane) -> Unit, onEpic: () -> Unit, onClose: () -> Unit,
    handoffOn: Boolean = false, onContinue: () -> Unit = {}, secrets: SecretsController? = null,
    /** The agent whose own page the sheet was opened from: it, not the worktree's pinned or most urgent one, is acted on. */
    focus: Pane? = null) {
    // The row as it was opened, with its pin and name as grove has them now (a rename leaves the sheet open).
    val board by client.grove.collectAsState()
    val r = opened.copy(kept = board?.rows?.firstOrNull { it.id == opened.id }?.kept ?: opened.kept)
    var confirm by remember { mutableStateOf<RowAction?>(null) }
    var picking by remember { mutableStateOf<RowActionKind?>(null) }
    var sharing by remember { mutableStateOf(false) }
    var handing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    val extensions by client.extensions.collectAsState()
    val switchRead = client.switches.collectAsState().value[r.grove]
    SwitchReads(client, listOf(r.grove), r.agentText)
    val uri = LocalUriHandler.current
    val mine = panesOf(r, panes)
    val naming = LocalAgents.current
    val bid = client.bridge.id
    val urgent = focus ?: openTarget(bid, mine, naming.book)
    val named = focus ?: sheetAgent(bid, mine, naming.book)
    val openUsage = LocalOpenUsage.current
    val openPreview = LocalOpenPreview.current

    fun run(a: RowAction, text: String? = null) {
        val id = client.newId()
        val ok = when (a.kind) {
            RowActionKind.Finish -> urgent != null && client.send(GroveDo.finish(id, urgent.id))
            RowActionKind.SwitchAgent, RowActionKind.Mode -> false // sent by the dialogs below, which know what was picked
            RowActionKind.Park -> client.act(id, "close", subject(r), GroveDo.worktree(id, "close", r.grove, r.repo, r.folder))
            RowActionKind.Open -> client.act(id, "open", subject(r), GroveDo.worktree(id, "open", r.grove, r.repo, r.folder))
            RowActionKind.Stop -> client.act(id, "stop", subject(r), GroveDo.worktree(id, "stop", r.grove, r.repo, r.folder))
            RowActionKind.Remove -> client.act(id, "remove", subject(r), GroveDo.worktree(id, "remove", r.grove, r.repo, r.folder))
            RowActionKind.Nudge -> r.nudge != null && text != null && client.act(id, "nudge", "#${r.nudge.number}", GroveDo.nudge(id, r.grove, r.repo, r.nudge.number, text))
        }
        if (!ok) client.notOnline()
        onClose()
    }

    when (picking) {
        RowActionKind.SwitchAgent -> SwitchAgentDialog(r.folder, modeOf(r, urgent?.agent.orEmpty())?.agent ?: urgent?.agent.orEmpty(), onNo = { picking = null }) { agent, model ->
            val id = client.newId()
            if (!client.act(id, "switch-agent", subject(r), GroveDo.switchAgent(id, r.grove, r.repo, r.folder, agent, model))) client.notOnline()
            picking = null; onClose()
        }
        RowActionKind.Mode -> ModeDialog(r.folder, modeOf(r, urgent?.agent.orEmpty())?.mode.orEmpty(), onNo = { picking = null }) { mode ->
            val id = client.newId()
            if (!client.act(id, "mode", subject(r), GroveDo.mode(id, r.grove, r.repo, r.folder, mode))) client.notOnline()
            picking = null; onClose()
        }
        else -> {}
    }
    if (handing) HandOverDialog(r.folder, urgent?.agent.orEmpty(), Switches.seenIn(listOfNotNull(switchRead)) + mine.map { it.agent }, onNo = { handing = false }) { to, account, model ->
        val id = client.newId()
        if (!client.act(id, "switch", subject(r), GroveDo.switch(id, r.grove, r.repo, r.folder, to, account, model))) client.notOnline()
        handing = false; onClose()
    }
    if (renaming) RenameDialog(bid, named, onClose = { renaming = false }, row = r)
    confirm?.let { a ->
        when (a.kind) {
            RowActionKind.Nudge -> TextPrompt("Nudge on #${r.nudge?.number}", r.nudge?.let(::nudgeDraft).orEmpty(), "Post comment", r.nudge?.let(::nudgeNotice).orEmpty(), onDone = { run(a, it) }, onClose = { confirm = null })
            else -> ConfirmDialog(
                if (a.kind == RowActionKind.Finish) "Finish ${r.folder}?" else "Remove ${r.folder}?",
                if (a.kind == RowActionKind.Finish) "Types /finish-ticket into its agent: it rebases, pushes and opens the PR." else "grove refuses unless it is merged and clean, and never forces.",
                if (a.kind == RowActionKind.Finish) "Finish" else "Remove", danger = a.danger, onYes = { run(a) }, onNo = { confirm = null },
            )
        }
    }
    if (sharing) { ShareSheet(client, r, onClose = { sharing = false }); return }
    GroveSheet(onClose) {
        SheetTitle(r.folder, listOfNotNull(groveName?.let { "In $it" }, r.repo, r.branch.takeIf { it.isNotEmpty() && it != r.folder }).joinToString(" · "))
        if (r.summary.isNotEmpty()) Text(r.summary, color = OnBg, modifier = Modifier.padding(bottom = 6.dp))
        (if (focus != null) naming.book.nameOf(bid, focus) else worktreeName(bid, mine, naming.book, r))?.let { SheetKv("Name", it) }
        sheetFacts(r, mine).forEach { (k, v) -> SheetKv(k, v) }
        // A secret this worktree's agent is waiting on can be answered from here too.
        secrets?.let { SecretCards(it, "${r.repo}/${r.folder}") }
        if (r.epic.isNotEmpty() && !epicsOn) Text("${r.epic}'s plan can't be shown in this grove.", color = Quiet, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
        val links = listOfNotNull(r.pr?.url?.takeIf { it.isNotEmpty() }?.let { "PR" to it }, r.ticketUrl.takeIf { it.isNotEmpty() }?.let { "Ticket" to it })
        if (urgent != null || links.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (urgent != null) PillButton(own("Open agent"), { onOpenPane(urgent) }, Modifier.weight(1f), primary = true)
            links.forEach { (label, url) -> PillButton(label, { uri.openUri(url) }, Modifier.weight(1f)) }
        }
        // Where this grove has a timeline: what already moved this worktree between agents.
        SwitchTimeline(Switches.threadOf(switchRead, r.repo, r.folder))
        // What is offered is Listing.kt's; here each entry gets its words and what a tap does.
        val offers = SheetFeatures(
            epics = epicsOn,
            // Only where this grove's timeline was read (an older bridge or grove has no switch); grove checks the rest after the tap.
            handOver = switchRead != null && switchRead.error.isEmpty(),
            // Only where the bridge runs the share extension; whether watch links are on, it says once asked.
            share = Share.EXTENSION in extensions.orEmpty(),
            usage = openUsage != null,
            preview = openPreview != null,
            // Only where the row's grove says it has handoff (#48); grove checks the rest after the tap.
            handoff = handoffOn,
        )
        val items = sheetItems(bid, r, mine, naming.book, offers, focus).map<SheetItem, Triple<CharSequence, Boolean, () -> Unit>> { item ->
            when (item.kind) {
                SheetItemKind.Action -> {
                    val a = item.action!!
                    // Finish, Remove and Nudge ask first (finish and remove change things, a nudge notifies people).
                    val asks = a.kind == RowActionKind.Finish || a.kind == RowActionKind.Remove || a.kind == RowActionKind.Nudge
                    val picks = a.kind == RowActionKind.SwitchAgent || a.kind == RowActionKind.Mode
                    Triple(own(a.label), a.danger) { if (picks) picking = a.kind else if (asks) confirm = a else run(a) }
                }
                SheetItemKind.HandOver -> Triple(own("Hand over to another agent…\nWith a note, across agents or accounts"), false) { handing = true }
                SheetItemKind.Epic -> Triple(words(own("Epic "), r.epic, own(": its plan")), false, onEpic)
                SheetItemKind.Share -> Triple(own("Share links…"), false) { sharing = true }
                // Its tokens, cache hits and estimated cost, on every machine that ran it.
                SheetItemKind.Usage -> Triple(own("Usage: tokens and cost"), false) { onClose(); openUsage?.invoke(UsageFocus(Usage.worktreeOf(r.repo, r.folder), r.folder)); Unit }
                // Its dev servers, and the page of one in the app: the bridge says which ports there are and whether it can show them.
                SheetItemKind.Serve -> Triple(own("Serve\nPreview a dev server in the app"), false) { onClose(); openPreview?.invoke(PreviewFocus(client.bridge.id, r.grove, r.repo, r.folder)); Unit }
                SheetItemKind.Continue -> Triple(own("Continue on another machine…"), false, onContinue)
                SheetItemKind.Rename -> Triple(own("Rename…"), false) { renaming = true }
                SheetItemKind.Pin, SheetItemKind.Unpin -> Triple(own(pinLabel(item.kind)), false) { naming.togglePin(bid, r, mine, focus); onClose() }
            }
        }
        SheetMenu(items + Triple<CharSequence, Boolean, () -> Unit>(own("Send feedback"), false) { onClose(); Shots.openReport() })
        PillButton(own("Close"), onClose, Modifier.fillMaxWidth().padding(top = 12.dp))
    }
}

private fun pinLabel(kind: SheetItemKind) = if (kind == SheetItemKind.Unpin) "Unpin" else "Pin to the top"

/** The same sheet for an agent in no worktree: its facts, Open, Rename and Pin, and nothing that needs a worktree. */
@Composable
fun AgentSheet(bridgeId: String, p: Pane, machine: String?, onOpenPane: (Pane) -> Unit, onClose: () -> Unit) {
    var renaming by remember { mutableStateOf(false) }
    val naming = LocalAgents.current
    if (renaming) RenameDialog(bridgeId, p, onClose = { renaming = false })
    GroveSheet(onClose) {
        SheetTitle(naming.book.label(bridgeId, p), listOfNotNull(machine?.let { "On $it" }, "No worktree").joinToString(" · "))
        agentFacts(p, naming.book.nameOf(bridgeId, p)).forEach { (k, v) -> SheetKv(k, v) }
        PillButton(own("Open agent"), { onOpenPane(p) }, Modifier.fillMaxWidth().padding(top = 14.dp), primary = true)
        SheetMenu(sheetItems(bridgeId, null, listOf(p), naming.book).map { item ->
            if (item.kind == SheetItemKind.Rename) Triple(own("Rename…"), false) { renaming = true }
            else Triple(own(pinLabel(item.kind)), false) { naming.togglePin(bridgeId, null, listOf(p), p); onClose() }
        } + Triple<CharSequence, Boolean, () -> Unit>(own("Send feedback"), false) { onClose(); Shots.openReport() })
        PillButton(own("Close"), onClose, Modifier.fillMaxWidth().padding(top = 12.dp))
    }
}

/** Switch agent: pick the other agent, optionally its model, then confirm. Sent as grove switch-agent, never forced. */
@Composable
internal fun SwitchAgentDialog(folder: String, current: String, onNo: () -> Unit, onYes: (agent: String, model: String) -> Unit) {
    val targets = switchTargets(current)
    var agent by remember { mutableStateOf(targets.firstOrNull()?.id.orEmpty()) }
    var model by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onNo, containerColor = Panel, shape = RoundedCornerShape(22.dp),
        title = { Text("Switch agent of $folder?", color = OnBg, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Choices(targets.map { it.id to it.label }, agent) { agent = it }
                OutlinedTextField(model, { model = it }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = own("Model (optional)") }, singleLine = true, label = { Text(own("Model (optional)")) })
                Text(switchAgentBody(folder, agent, model), color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = agent.isNotEmpty(), onClick = { onYes(agent, model.trim()) }) { Text(own("Switch"), color = Accent, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold) } },
        dismissButton = { TextButton(onClick = onNo) { Text(own("Cancel"), color = Quiet) } },
    )
}

/** Permission mode: the four modes, the current one marked; the safest-to-loosest order is grove's. */
@Composable
private fun ModeDialog(folder: String, current: String, onNo: () -> Unit, onYes: (mode: String) -> Unit) {
    var mode by remember { mutableStateOf(current.takeIf { c -> PERMISSION_MODES.any { it.id == c } } ?: PERMISSION_MODES.first().id) }
    val picked = PERMISSION_MODES.first { it.id == mode }
    AlertDialog(
        onDismissRequest = onNo, containerColor = Panel, shape = RoundedCornerShape(22.dp),
        title = { Text("Permission mode of $folder", color = OnBg, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Choices(PERMISSION_MODES.map { it.id to (it.label + if (it.id == current) " (now)" else "") }, mode) { mode = it }
                Text(modeBody(picked), color = if (picked.danger) Bad else Quiet, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = mode != current, onClick = { onYes(mode) }) { Text("Set ${picked.label.lowercase()}", color = if (picked.danger) Bad else Accent, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold) } },
        dismissButton = { TextButton(onClick = onNo) { Text(own("Cancel"), color = Quiet) } },
    )
}

@Composable
internal fun TextPrompt(title: String, initial: String, ok: String, note: String, onDone: (String) -> Unit, onClose: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onClose, containerColor = Panel, shape = RoundedCornerShape(22.dp),
        title = { Text(title, color = OnBg, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = title }, minLines = 3)
                Text(note, color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { onDone(text.trim()) }) { Text(ok, color = Accent) } },
        dismissButton = { TextButton(onClick = onClose) { Text(own("Cancel"), color = Quiet) } },
    )
}

/** A row of choices in a sheet: one is picked. Scrolls sideways when there are many. */
@Composable
internal fun Choices(options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
    Box(Modifier.padding(top = 4.dp).padding(horizontal = 0.dp)) { FilterRow(options, current, start = 0.dp, onPick = onPick) }
}

/**
 * Start work (web's groveStart): a quick change, a ticket, one picked from the tracker, or a PR to review.
 * The grove comes first, from every bridge the phone knows (#48), then a repo of that grove; the repos,
 * tickets and the action itself go through that grove's own bridge. [clients] are every bridge's
 * connections, [current] the one whose page is open. Started on another bridge, the app opens that
 * bridge's page, where the result shows.
 */
@Composable
fun StartSheet(current: BridgeClient, clients: List<BridgeClient>, hiddenOf: (String) -> Set<String>, onOpenBridge: (String) -> Unit, onClose: () -> Unit) {
    val all = (listOf(current) + clients.filter { it.bridge.id != current.bridge.id })
    val seen = all.map { c ->
        key(c.bridge.id) {
            val conn by c.conn.collectAsState()
            val g by c.grove.collectAsState()
            BridgeGroves(c.bridge, conn == Conn.Online, g?.groves.orEmpty(), hiddenOf(c.bridge.id))
        }
    }
    val targets = StartTargets.of(current.bridge.id, seen)
    var targetKey by remember { mutableStateOf<String?>(null) }
    val target = targets.firstOrNull { it.key == targetKey } ?: StartTargets.initial(targets, current.bridge.id)
    val client = all.firstOrNull { it.bridge.id == target?.bridgeId } ?: current
    val grove = target?.grove?.id.orEmpty()
    val repos by client.repos.collectAsState()
    val tickets by client.tickets.collectAsState()
    LaunchedEffect(client.bridge.id) { client.send(GroveDo.listRepos(null, false)); client.send(GroveDo.listTickets(null, false)) }
    var mode by remember { mutableStateOf("quick") }
    var repo by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val mine = repos?.repos?.filter { it.grove == grove || grove.isEmpty() }.orEmpty()
    val picks = tickets?.tickets?.filter { it.grove == grove && it.repo == repo }.orEmpty()
    GroveSheet(onClose) {
        SheetTitle(listOf("Start work", StartTargets.where(target, targets)).filter { it.isNotEmpty() }.joinToString(" "), "A worktree for one change, with its own agent.")
        if (targets.size > 1) { LabelText("Grove"); Choices(targets.map { it.key to StartTargets.label(it, targets) }, target?.key.orEmpty()) { targetKey = it; repo = ""; text = ""; problem = null } }
        Choices(listOf("quick" to "Quick", "ticket" to "Ticket", "tracker" to "From tracker", "review" to "Review PR"), mode) { mode = it; text = ""; problem = null }
        LabelText(if (mine.isEmpty()) "Repo (reading its repos…)" else "Repo")
        if (mine.isNotEmpty()) Choices(mine.map { it.name to it.name }, repo) { repo = it }
        when (mode) {
            "quick" -> SheetField("Short name", text, { text = it }, "e.g. FixTypo")
            "ticket" -> { SheetField("Ticket (#12, 12 or PROJ-123)", text, { text = it }); SheetField("Short name (optional)", name, { name = it }) }
            "review" -> SheetField("PR number", text, { text = it }, keyboard = androidx.compose.ui.text.input.KeyboardType.Number)
            else -> {
                if (repo.isEmpty()) Text(own("Pick a repo to see its open tickets."), color = Quiet, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
                else if (picks.isEmpty()) Text("No open tickets without a worktree in $repo.", color = Quiet, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
                Column(Modifier.padding(top = 8.dp).fillMaxWidth().background(Panel2, RoundedCornerShape(16.dp)).padding(horizontal = 14.dp)) {
                    picks.take(8).forEachIndexed { i, t ->
                        if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
                        val on = text == t.start
                        Text("${t.key}  ${t.title}", color = if (on) Accent else OnBg, fontWeight = if (on) androidx.compose.ui.text.font.FontWeight.SemiBold else null, modifier = Modifier.fillMaxWidth().clickable { text = t.start }.padding(vertical = 13.dp), maxLines = 2)
                    }
                }
                if (text.isNotEmpty()) SheetField("Short name (optional)", name, { name = it })
            }
        }
        problem?.let { Text(it, color = Bad, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton(own("Cancel"), onClose, Modifier.weight(1f))
            PillButton(own("Start"), {
                val t = text.trim()
                val id = client.newId()
                // The bridge and grove check the values properly; this only stops an empty send.
                problem = when {
                    target != null && !target.online -> "${target.bridgeName} is offline."
                    repo.isEmpty() -> "Pick a repo."
                    t.isEmpty() -> if (mode == "tracker") "Pick a ticket." else "Fill in the field."
                    mode == "review" && !t.matches(Regex("\\d{1,7}")) -> "A PR number is digits."
                    else -> null
                }
                if (problem == null) {
                    val sent = when (mode) {
                        "quick" -> client.act(id, "new-quick", "$repo/quick-$t", GroveDo.newQuick(id, grove, repo, t))
                        "review" -> client.act(id, "new-review", "$repo #$t", GroveDo.newReview(id, grove, repo, t.toInt()))
                        else -> client.act(id, "new-ticket", "$repo $t", GroveDo.newTicket(id, grove, repo, t, name.trim()))
                    }
                    if (!sent) problem = "Not connected to ${client.bridge.name}."
                    else { onClose(); if (client.bridge.id != current.bridge.id) onOpenBridge(client.bridge.id) }
                }
            }, Modifier.weight(1f), primary = true)
        }
    }
}

@Composable
private fun LabelText(text: String) = Text(text, fontSize = 13.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Quiet, modifier = Modifier.padding(top = 12.dp))

/** A ticket from the Tickets page (web's ticketSheet): start it as a ticket, as a quick change, or open it. */
@Composable
fun TicketSheet(client: BridgeClient, t: TicketRow, groveName: String?, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val uri = LocalUriHandler.current
    GroveSheet(onClose) {
        SheetTitle(t.title, listOfNotNull(groveName?.let { "In $it" }, t.repo, t.key, t.status.takeIf { it.isNotEmpty() && t.source == "jira" }).joinToString(" · "))
        SheetField("Short name for the worktree (optional)", name, { name = it })
        problem?.let { Text(it, color = Bad, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton(own("Start as ticket"), {
                val id = client.newId()
                if (!client.act(id, "new-ticket", "${t.repo} ${t.key}", GroveDo.newTicket(id, t.grove, t.repo, t.start, name.trim()))) client.notOnline()
                onClose()
            }, Modifier.weight(1.4f), primary = true)
            PillButton(own("Quick"), {
                if (name.isBlank()) problem = "A quick change needs a name."
                else {
                    val id = client.newId()
                    if (!client.act(id, "new-quick", "${t.repo}/quick-${name.trim()}", GroveDo.newQuick(id, t.grove, t.repo, name.trim()))) client.notOnline()
                    onClose()
                }
            }, Modifier.weight(1f))
            if (t.url.isNotEmpty()) PillButton(own("Open"), { uri.openUri(t.url) }, Modifier.weight(1f))
        }
    }
}

private val policyKeys = listOf(
    "scope" to listOf("work", "personal"),
    "defaultChange" to listOf("ticket", "quick"),
    "directPush" to listOf("true", "false"),
    "autoReview" to listOf("true", "false"),
)

private fun current(r: RepoPolicy, key: String) = when (key) {
    "scope" -> r.scope
    "defaultChange" -> r.defaultChange
    "directPush" -> r.directPush.toString()
    else -> r.autoReview.toString()
}

/** Every repo grove knows with its policy; a tap changes one value through `policy-set`. */
@Composable
fun ReposPage(client: BridgeClient, groves: List<GroveInfo>) {
    val list by client.repos.collectAsState()
    LaunchedEffect(Unit) { client.send(GroveDo.listRepos(null, true)) }
    var editing by remember { mutableStateOf<RepoPolicy?>(null) }
    var adding by remember { mutableStateOf(false) }
    val several = groves.size > 1
    val names = groves.associate { it.id to it.name }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 110.dp)) {
        item { RunBanner(client) }
        item { Box(Modifier.fillMaxWidth().padding(bottom = 4.dp), contentAlignment = Alignment.CenterEnd) { LinkButton(own("Add a repo")) { adding = true } } }
        val l = list
        if (l == null) item { EmptyNote("Reading the repos…") }
        else {
            if (l.error.isNotEmpty()) item { Note(l.error, bad = true) }
            item {
                GroupCard {
                    l.repos.forEachIndexed { i, r ->
                        if (i > 0) RowDivider()
                        BoardRow(onClick = { editing = r }, avatar = { Avatar(r.name.ifEmpty { "?" }) }) {
                            RowName(if (several) "${r.name} · ${names[r.grove] ?: r.grove}" else r.name)
                            RowSub(listOf(r.scope, if (r.tracker.isEmpty() || r.tracker == "none") "no tracker" else r.tracker, r.defaultChange, if (r.directPush) "direct push" else "", if (r.autoReview) "auto review" else "").filter { it.isNotEmpty() }.joinToString(" · "))
                        }
                    }
                }
            }
        }
    }
    editing?.let { r ->
        GroveSheet({ editing = null }) {
            SheetTitle("${r.name}: policy", "Tap a value to change it. grove checks it.")
            policyKeys.forEach { (key, values) ->
                LabelText(key)
                Choices(values.map { it to it }, current(r, key)) { v ->
                    if (current(r, key) != v) {
                        val id = client.newId()
                        if (client.act(id, "policy-set", "${r.name} $key", GroveDo.policySet(id, r.grove, r.name, key, v))) editing = null else client.notOnline()
                    }
                }
            }
            PillButton(own("Close"), { editing = null }, Modifier.fillMaxWidth().padding(top = 18.dp))
        }
    }
    if (adding) AddRepoSheet(client, groves, onClose = { adding = false })
}

@Composable
private fun AddRepoSheet(client: BridgeClient, groves: List<GroveInfo>, onClose: () -> Unit) {
    var grove by remember { mutableStateOf(groves.firstOrNull()?.id.orEmpty()) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    GroveSheet(onClose) {
        SheetTitle(own("Add a repo"), "Clones it into the grove's folder and lists it as your own repo.")
        if (groves.size > 1) Choices(groves.map { it.id to it.name }, grove) { grove = it }
        SheetField("Repo name", name, { name = it })
        SheetField("Clone URL (optional)", url, { url = it })
        problem?.let { Text(it, color = Bad, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton(own("Cancel"), onClose, Modifier.weight(1f))
            PillButton(own("Add"), {
                val id = client.newId()
                if (name.isBlank()) problem = "Give the repo a name."
                else if (client.act(id, "add-repo", name.trim(), GroveDo.addRepo(id, grove, name.trim(), url.trim()))) onClose() else problem = "Not connected to the bridge."
            }, Modifier.weight(1f), primary = true)
        }
    }
}

/**
 * Continue a worktree's change on another machine (#48). First `handoff` in the row's own grove:
 * grove checks the work is committed and pushed, and changes nothing; its refusal is shown as it
 * printed it. Then the person picks a grove that has handoff, on any bridge, and that grove's
 * bridge gets `continue` with grove's command, unchanged. Started on another bridge, the app
 * opens that bridge's page, where the result shows.
 */
@Composable
fun ContinueSheet(current: BridgeClient, r: Row, start: StartWhere, onClose: () -> Unit) {
    val all = (listOf(current) + start.clients.filter { it.bridge.id != current.bridge.id })
    val seen = all.map { c ->
        key(c.bridge.id) {
            val conn by c.conn.collectAsState()
            val g by c.grove.collectAsState()
            BridgeGroves(c.bridge, conn == Conn.Online, g?.groves.orEmpty(), start.hiddenOf(c.bridge.id))
        }
    }
    val targets = Handoffs.targets(StartTargets.of(current.bridge.id, seen), current.bridge.id, r.grove)
    val runs by current.runs.collectAsState()
    var note by remember { mutableStateOf("") }
    var asked by remember { mutableStateOf<String?>(null) }
    var targetKey by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val answer = Handoffs.answer(runs, asked)
    val doc = answer?.handoff?.takeIf { answer.ok }
    val target = targets.firstOrNull { it.key == targetKey } ?: StartTargets.initial(targets, "")
    GroveSheet(onClose) {
        SheetTitle("Continue ${r.folder} on another machine", "Its branch goes through origin. Nothing here is committed, pushed or stopped.")
        when {
            asked == null -> {
                SheetField("What is left (optional): the next agent is told", note, { note = it })
                problem?.let { Text(it, color = Bad, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
                Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(own("Cancel"), onClose, Modifier.weight(1f))
                    PillButton(own("Check it can move"), {
                        val id = current.newId()
                        if (current.act(id, "handoff", r.folder, GroveDo.handoff(id, r.grove, r.repo, r.folder, note))) { asked = id; problem = null }
                        else problem = "Not connected to ${current.bridge.name}."
                    }, Modifier.weight(1.4f), primary = true)
                }
            }
            answer == null -> Text("grove is checking that ${r.folder} is committed and pushed…", color = Quiet, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
            doc == null -> {
                // grove's refusal (uncommitted changes, commits not pushed), as it printed it.
                Text(answer.out.ifEmpty { "grove refused." }, color = Bad, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
                Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(own("Close"), onClose, Modifier.weight(1f))
                    PillButton(own("Check again"), { asked = null }, Modifier.weight(1f), primary = true)
                }
            }
            else -> {
                Text(answer.out, color = OnBg, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
                if (targets.isEmpty()) Text(own("No other grove can take it: the other machine's grove needs grove handoff (update grove there), and its bridge must be in this phone's list."), color = Quiet, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
                else {
                    LabelText("Continue in")
                    Choices(targets.map { it.key to StartTargets.label(it, targets) }, target?.key.orEmpty()) { targetKey = it; problem = null }
                }
                problem?.let { Text(it, color = Bad, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
                Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(own("Cancel"), onClose, Modifier.weight(1f))
                    if (target != null) PillButton(own("Continue there"), {
                        val c = all.firstOrNull { it.bridge.id == target.bridgeId }
                        val id = c?.newId()
                        problem = when {
                            !target.online || c == null || id == null -> "${target.bridgeName} is offline."
                            !c.act(id, "continue", "${doc.repo} ${doc.branch}", GroveDo.continueOn(id, target.grove.id, doc.command)) -> "Not connected to ${target.bridgeName}."
                            else -> null
                        }
                        if (problem == null) { onClose(); if (target.bridgeId != current.bridge.id) start.openBridge(target.bridgeId) }
                    }, Modifier.weight(1.4f), primary = true)
                }
            }
        }
    }
}
