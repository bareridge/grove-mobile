package com.jjrpf.grovemobile.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Which computer(s) to show in Inbox, and an optional file name to open right away. */
data class InboxFocus(val bridgeIds: List<String>, val file: String? = null)

/** Opens the Inbox screen from anywhere under AppRoot. */
internal val LocalOpenInbox = compositionLocalOf<((InboxFocus) -> Unit)?> { null }

/** One computer's Taildrop inbox state and assignable targets. */
data class ComputerInbox(
    val bridge: Bridge,
    val supported: Boolean,
    val connected: Boolean,
    val offlineWhy: String,
    val snapshot: InboxSnapshot?,
    val runningAgents: List<InboxTarget>,
    val otherWorktrees: List<InboxTarget>,
    val panes: List<Pane>,
)

@Composable
fun InboxScreen(model: AppModel, focus: InboxFocus, onBack: () -> Unit) {
    val bridges by model.bridges.collectAsState()
    val settings by model.settings.collectAsState()
    val agents by model.agents.collectAsState()
    val targets = focus.bridgeIds.mapNotNull { id -> bridges.firstOrNull { it.id == id } }
        .ifEmpty { bridges }
    val computers = targets.map { b ->
        key(b.id) {
            val client = model.client(b)
            val conn by client.conn.collectAsState()
            val extensions by client.extensions.collectAsState()
            val snapshot by client.inbox.collectAsState()
            val grove by client.grove.collectAsState()
            val session by client.session.collectAsState()
            val g = grove?.without(settings.hidden(b.id))
            val panes = withoutHelpers(grove?.rows.orEmpty(), session?.panes.orEmpty())
            val (running, other) = InboxTargets.build(g, panes, agents, b.id)
            ComputerInbox(
                bridge = b,
                supported = Inbox.supported(extensions),
                connected = conn == Conn.Online,
                offlineWhy = (conn as? Conn.Offline)?.why.orEmpty(),
                snapshot = snapshot,
                runningAgents = running,
                otherWorktrees = other,
                panes = panes,
            )
        }
    }
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf<Pair<String, InboxFile>?>(null) }
    var handledInitialFile by rememberSaveable(focus.file) { mutableStateOf(false) }

    LaunchedEffect(focus.file, computers) {
        val want = focus.file
        if (want != null && !handledInitialFile) {
            for (c in computers) {
                val match = c.snapshot?.files?.firstOrNull { it.file == want }
                if (match != null) {
                    handledInitialFile = true
                    picked = c.bridge.id to match
                    break
                }
            }
        }
    }

    InboxContent(
        computers = computers,
        tipSeen = settings.inboxTipSeen,
        onDismissTip = { model.updateSettings { it.copy(inboxTipSeen = true) } },
        picked = picked,
        onPick = { bId, f -> picked = if (bId != null && f != null) bId to f else null },
        onAssign = { comp, file, target, confirmed ->
            val outcome = InboxActions(comp.bridge.id, model.client(comp.bridge))
                .assign(file, target, comp.panes, confirmedIncomplete = confirmed)
            if (outcome is InboxAssignOutcome.OpenChat) {
                picked = null
                model.openWithDraft(outcome.bridgeId, outcome.pane.id, outcome.draft)
            }
            outcome
        },
        onOpenTerminal = { bridgeId, paneId ->
            picked = null
            model.openFromNotification(bridgeId, paneId)
        },
        onRemove = { comp, file ->
            val err = InboxActions(comp.bridge.id, model.client(comp.bridge)).remove(file)
            if (err == null) picked = null
            err
        },
        onBack = onBack,
        launch = { block -> scope.launch { block() } },
    )
}

@Composable
internal fun InboxContent(
    computers: List<ComputerInbox>,
    tipSeen: Boolean,
    onDismissTip: () -> Unit,
    picked: Pair<String, InboxFile>? = null,
    onPick: (String?, InboxFile?) -> Unit = { _, _ -> },
    onAssign: suspend (ComputerInbox, InboxFile, InboxTarget, Boolean) -> InboxAssignOutcome,
    onOpenTerminal: (String, String) -> Unit = { _, _ -> },
    onRemove: suspend (ComputerInbox, InboxFile) -> String?,
    onBack: () -> Unit,
    launch: (suspend () -> Unit) -> Unit,
    now: Long = System.currentTimeMillis(),
) {
    BackHandler(onBack = onBack)
    var confirmIncompleteFor by remember { mutableStateOf<Pair<ComputerInbox, InboxFile>?>(null) }
    var assigning by remember { mutableStateOf<Triple<ComputerInbox, InboxFile, Boolean>?>(null) }
    var confirmRemove by remember { mutableStateOf<Pair<ComputerInbox, InboxFile>?>(null) }
    var sheetError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val note = if (computers.size == 1) computers[0].bridge.name else "${computers.size} computers"
    val firstComputerName = computers.firstOrNull()?.bridge?.name.orEmpty()

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        LargeHeader(own("Inbox"), note = note) {
            ToolButton(own("Back"), onBack) { Icon(IconKind.Back, OnBg) }
        }
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!tipSeen) {
                item(key = "how-to-send") {
                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(22.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(own("How to send a file here"), fontWeight = FontWeight.Bold, color = OnBg)
                            Text(Inbox.howToSend(firstComputerName), color = Quiet, style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = onDismissTip) { Text(own("Got it")) }
                            }
                        }
                    }
                }
            }

            if (computers.isEmpty()) {
                item { EmptyNote("Add a bridge first to see its Taildrop inbox.") }
            }

            computers.forEach { comp ->
                val status = Inbox.describeStatus(comp.supported, comp.connected, comp.offlineWhy, comp.snapshot)
                if (computers.size > 1) {
                    item(key = "head-${comp.bridge.id}") { GroupHeader(comp.bridge.name) }
                }
                item(key = "status-${comp.bridge.id}") {
                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(22.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(status.headline, fontWeight = FontWeight.SemiBold, color = toneColor(status.tone).let { if (status.tone == Tone.Quiet) OnBg else it })
                            if (status.detail.isNotEmpty()) {
                                Text(status.detail, color = Quiet, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                val files = comp.snapshot?.files.orEmpty()
                if (files.isNotEmpty()) {
                    item(key = "files-${comp.bridge.id}") {
                        GroupCard {
                            files.forEachIndexed { i, f ->
                                if (i > 0) RowDivider(16.dp)
                                BoardRow(
                                    onClick = { sheetError = null; onPick(comp.bridge.id, f) },
                                    avatar = null,
                                    end = {
                                        if (f.incomplete) SmallChip("Possibly incomplete", Tone.Warn)
                                        Text(own("›"), color = Quiet, fontSize = 20.sp)
                                    },
                                ) {
                                    RowName(f.name)
                                    RowSub(Inbox.fileSubline(f, now))
                                    if (f.incomplete) {
                                        Text(
                                            "Receiving stopped before it was known to be whole.",
                                            color = Warn,
                                            fontSize = 12.5.sp,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val selectedPair = picked?.let { (bId, f) ->
        computers.firstOrNull { it.bridge.id == bId }?.let { c -> c to f }
    }
    if (selectedPair != null && assigning == null) {
        val (comp, file) = selectedPair
        InboxFileSheet(
            file = file,
            now = now,
            error = sheetError,
            busy = busy,
            onGive = {
                sheetError = null
                if (Inbox.needsIncompleteConfirm(file)) {
                    confirmIncompleteFor = comp to file
                } else {
                    assigning = Triple(comp, file, false)
                }
            },
            onRemove = {
                sheetError = null
                confirmRemove = comp to file
            },
            onClose = { onPick(null, null) },
        )
    }

    confirmIncompleteFor?.let { (comp, file) ->
        ConfirmDialog(
            title = "Use possibly incomplete file?",
            body = "Receiving stopped before ${file.name} was known to be whole. Check it or give it to an agent anyway?",
            yes = "Give to an agent",
            onYes = {
                confirmIncompleteFor = null
                assigning = Triple(comp, file, true)
            },
            onNo = { confirmIncompleteFor = null },
        )
    }

    confirmRemove?.let { (comp, file) ->
        ConfirmDialog(
            title = "Remove ${file.name}?",
            body = "This deletes the copy in the inbox. Any copy already given to a worktree stays there.",
            yes = "Remove",
            danger = true,
            onYes = {
                confirmRemove = null
                busy = true
                launch {
                    val err = onRemove(comp, file)
                    busy = false
                    if (err != null) sheetError = err
                }
            },
            onNo = { confirmRemove = null },
        )
    }

    assigning?.let { (comp, file, confirmedIncomplete) ->
        InboxAssignSheet(
            comp = comp,
            file = file,
            onAssign = { target -> onAssign(comp, file, target, confirmedIncomplete) },
            onOpenTerminal = { paneId ->
                assigning = null
                onOpenTerminal(comp.bridge.id, paneId)
            },
            onClose = { assigning = null },
            launch = launch,
        )
    }
}

@Composable
private fun InboxFileSheet(
    file: InboxFile,
    now: Long,
    error: String?,
    busy: Boolean,
    onGive: () -> Unit,
    onRemove: () -> Unit,
    onClose: () -> Unit,
) {
    GroveSheet(onClose) {
        SheetTitle(file.name, if (file.incomplete) "Possibly incomplete — receiving stopped before it finished." else "Received via Taildrop. No content is shown here.")
        SheetKv("Size", Inbox.formatBytes(file.bytes))
        if (file.at > 0) SheetKv("Received", agoText(file.at, now))
        if (file.from.isNotEmpty()) SheetKv("From", file.from)
        SheetKv("Type", file.type)
        if (file.incomplete) {
            Note("This file may be cut short. You will be asked before giving it to an agent.", bad = false)
        }
        error?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
        Spacer(Modifier.height(12.dp))
        PillButton(own("Give to an agent"), onGive, Modifier.fillMaxWidth(), primary = true, enabled = !busy)
        Spacer(Modifier.height(8.dp))
        PillButton(own("Remove"), onRemove, Modifier.fillMaxWidth(), danger = true, enabled = !busy)
    }
}

@Composable
private fun InboxAssignSheet(
    comp: ComputerInbox,
    file: InboxFile,
    onAssign: suspend (InboxTarget) -> InboxAssignOutcome,
    onOpenTerminal: (String) -> Unit,
    onClose: () -> Unit,
    launch: (suspend () -> Unit) -> Unit,
) {
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf<InboxAssignOutcome.SavedOnly?>(null) }
    val clipboard = LocalClipboardManager.current

    GroveSheet(onClose) {
        val done = saved
        if (done != null) {
            SheetTitle("Saved to ${done.assigned.repo}/${done.assigned.folder}", done.note)
            SheetKv("Attachment", done.assigned.relative)
            Spacer(Modifier.height(10.dp))
            PillButton(own("Copy @path"), { clipboard.setText(AnnotatedString(Inbox.mention(done.assigned))) }, Modifier.fillMaxWidth(), primary = true)
            done.terminalPane?.let { pane ->
                Spacer(Modifier.height(8.dp))
                PillButton(own("Open terminal"), { onOpenTerminal(pane.id) }, Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(8.dp))
            PillButton(own("Done"), onClose, Modifier.fillMaxWidth())
            return@GroveSheet
        }

        SheetTitle("Give ${file.name} to an agent", "Copies it into that worktree's attachments and opens its chat ready to mention. Nothing is sent by itself.")
        error?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 8.dp)) }

        if (comp.runningAgents.isEmpty() && comp.otherWorktrees.isEmpty()) {
            Text("No worktrees are open on ${comp.bridge.name}. Start work there first, then pick it here.", color = Quiet, modifier = Modifier.padding(vertical = 8.dp))
        } else {
            if (comp.runningAgents.isNotEmpty()) {
                GroupHeader("Running agents")
                GroupCard {
                    comp.runningAgents.forEachIndexed { i, t ->
                        if (i > 0) RowDivider(16.dp)
                        TargetRow(t, enabled = !busy) {
                            busy = true; error = null
                            launch {
                                val res = onAssign(t)
                                busy = false
                                when (res) {
                                    is InboxAssignOutcome.OpenChat -> onClose()
                                    is InboxAssignOutcome.SavedOnly -> saved = res
                                    is InboxAssignOutcome.Failed -> error = res.message
                                }
                            }
                        }
                    }
                }
            }
            if (comp.otherWorktrees.isNotEmpty()) {
                GroupHeader("Other worktrees")
                GroupCard {
                    comp.otherWorktrees.forEachIndexed { i, t ->
                        if (i > 0) RowDivider(16.dp)
                        TargetRow(t, enabled = !busy) {
                            busy = true; error = null
                            launch {
                                val res = onAssign(t)
                                busy = false
                                when (res) {
                                    is InboxAssignOutcome.OpenChat -> onClose()
                                    is InboxAssignOutcome.SavedOnly -> saved = res
                                    is InboxAssignOutcome.Failed -> error = res.message
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        PillButton(own("Cancel"), onClose, Modifier.fillMaxWidth(), enabled = !busy)
    }
}

@Composable
private fun TargetRow(t: InboxTarget, enabled: Boolean, onClick: () -> Unit) {
    val buzz = rememberBuzz()
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { buzz(); onClick() }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t.label, fontWeight = FontWeight.SemiBold, color = OnBg)
            if (t.subline.isNotEmpty()) Text(t.subline, color = Quiet, style = MaterialTheme.typography.bodySmall)
        }
        Text(own("›"), color = Quiet, fontSize = 20.sp)
    }
}

/** One-line Inbox entry on the Grove page (only shown when the bridge lists the `inbox` extension). */
@Composable
internal fun InboxCard(snapshot: InboxSnapshot?, onClick: () -> Unit) {
    val attention = Inbox.needsAttention(snapshot)
    GroupCard {
        BoardRow(
            onClick = onClick,
            avatar = null,
            end = {
                if (attention && snapshot != null && snapshot.files.isNotEmpty()) {
                    SmallChip("${snapshot.files.size}", if (snapshot.files.any { it.incomplete }) Tone.Warn else Tone.Ok, accent = snapshot.files.none { it.incomplete })
                } else if (attention) {
                    SmallChip(Inbox.describeStatus(true, true, "", snapshot).headline, Tone.Warn)
                }
                Text(own("›"), color = Quiet, fontSize = 20.sp)
            },
        ) {
            RowName("Inbox")
            RowSub(Inbox.summaryLine(snapshot))
        }
    }
}

/** Group-page Inbox entry across the group's computers that have `inbox` enabled. */
@Composable
internal fun GroupInboxCard(snapshots: List<Pair<Bridge, InboxSnapshot?>>, onClick: () -> Unit) {
    val totalFiles = snapshots.sumOf { it.second?.files?.size ?: 0 }
    val anyProblem = snapshots.any { Inbox.needsAttention(it.second) && (it.second?.files?.isEmpty() != false) }
    val sub = when {
        totalFiles > 0 -> "$totalFiles ${if (totalFiles == 1) "file" else "files"} across ${snapshots.size} ${if (snapshots.size == 1) "computer" else "computers"}"
        anyProblem -> "Needs attention"
        else -> "Waiting for files"
    }
    GroupCard {
        BoardRow(
            onClick = onClick,
            avatar = null,
            end = {
                if (totalFiles > 0) SmallChip("$totalFiles", Tone.Ok, accent = true)
                else if (anyProblem) SmallChip("Check", Tone.Warn)
                Text(own("›"), color = Quiet, fontSize = 20.sp)
            },
        ) {
            RowName("Inbox")
            RowSub(sub)
        }
    }
}
