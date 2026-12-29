package com.jjrpf.grovemobile.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope

// Colors come from the theme, so the dark and light looks share every screen.
/** The chosen look's [Palette]; GroveTheme provides it. */
internal val LocalPalette = androidx.compose.runtime.staticCompositionLocalOf { Palette.Dark }
internal val Pal @Composable get() = LocalPalette.current
internal fun Long.color() = Color(this)
internal val Bg @Composable get() = MaterialTheme.colorScheme.background
internal val Surface @Composable get() = MaterialTheme.colorScheme.surface
internal val Accent @Composable get() = MaterialTheme.colorScheme.primary
internal val Warn @Composable get() = Pal.warn.color()
internal val Bad @Composable get() = Pal.bad.color()
internal val Quiet @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant

/** The tokens of web/style.css (--bg, --panel, --panel2, --line, --text, --muted, --accent) for the dark look, and a matching light one ([Palette]). */
@Composable
fun GroveTheme(dark: Boolean = true, content: @Composable () -> Unit) {
    val p = Palette.of(dark)
    val bg = p.bg.color(); val panel = p.panel.color(); val panel2 = p.panel2.color(); val text = p.text.color()
    MaterialTheme(
        colorScheme = if (dark) darkColorScheme(
            primary = p.accent.color(), onPrimary = p.onAccent.color(), background = bg, surface = panel, surfaceVariant = panel2,
            outlineVariant = p.line.color(), onBackground = text, onSurface = text, onSurfaceVariant = p.muted.color(),
            surfaceContainer = panel, surfaceContainerHigh = panel, surfaceContainerHighest = panel2, error = p.bad.color(),
        )
        else lightColorScheme(
            primary = p.accent.color(), onPrimary = p.onAccent.color(), background = bg, surface = panel, surfaceVariant = panel2,
            outlineVariant = p.line.color(), onBackground = text, onSurface = text, onSurfaceVariant = p.muted.color(),
            surfaceContainer = panel, surfaceContainerHigh = panel, surfaceContainerHighest = panel2, error = p.bad.color(),
        ),
    ) { androidx.compose.runtime.CompositionLocalProvider(LocalPalette provides p, content = content) }
}

@Composable
fun AppRoot(model: AppModel) {
    val bridges by model.bridges.collectAsState()
    val selected by model.selected.collectAsState()
    val settingsOpen by model.settingsOpen.collectAsState()
    val usageOpen by model.usageOpen.collectAsState()
    val previewOpen by model.previewOpen.collectAsState()
    val settings by model.settings.collectAsState()
    val groups by model.groups.collectAsState()
    val inboxOpen by model.inboxOpen.collectAsState()
    val bridge = bridges.firstOrNull { it.id == selected }
    val group = LinkedGroups.groupIdOf(selected)?.let { id -> groups.firstOrNull { it.id == id && it.usable } }
    BackHandler(enabled = settingsOpen) { model.openSettings(false) }
    BackHandler(enabled = (bridge != null || group != null) && !settingsOpen) { model.open(null) }
    // On a tablet or a phone on its side the page keeps a readable width, centred.
    WithHaptics(settings.haptics) { ProvideAgents(model, bridges) { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onBackground, LocalOpenUsage provides model::openUsage, LocalOpenPreview provides model::openPreview, LocalOpenInbox provides model::openInbox) { Box(Modifier.fillMaxSize().background(Bg), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.readableWidth().fillMaxHeight()) {
            when {
                inboxOpen != null -> InboxScreen(model, inboxOpen!!) { model.openInbox(null) }
                previewOpen != null -> PreviewScreen(model, previewOpen!!) { model.openPreview(null) }
                usageOpen != null -> UsageScreen(model, usageOpen!!) { model.openUsage(null) }
                settingsOpen -> SettingsScreen(model) { model.openSettings(false) }
                group != null -> GroupRoot(model, group, bridges, settings) { model.open(null) }
                bridge == null -> BridgeListScreen(model, bridges, groups)
                else -> BridgeRoot(model, model.client(bridge), model.notify(bridge), model.secrets(bridge), model.viewModelScope, settings.hidden(bridge.id),
                    start = StartWhere(bridges.map { model.client(it) }, { settings.hidden(it) }, { model.open(it) })) { model.open(null) }
            }
        }
        // A prompt link opened on the phone shows over whatever is open.
        val opened by model.prompt.collectAsState()
        opened?.let { PromptLinkSheet(model, it) }
        // The report page is a window of its own over whatever is open, which stays as it was underneath.
        if (Shots.report) FeedbackScreen(model)
    } } } }
}

/** One bridge: its Grove page, or a pane opened from it. */
@Composable
private fun BridgeRoot(model: AppModel, client: BridgeClient, notify: NotifyController, secrets: SecretsController, scope: kotlinx.coroutines.CoroutineScope, hiddenGroves: Set<String>, start: StartWhere, onBack: () -> Unit) {
    val session by client.session.collectAsState()
    val saved by client.saved.collectAsState()
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    // An agent with a chat opens as one; the terminal is a tap away, and back again.
    var terminal by rememberSaveable { mutableStateOf(false) }
    // Every way into a pane goes through here: opening an agent is one use of it (`pins.open`).
    val grove by client.grove.collectAsState()
    val g = grove?.without(hiddenGroves)
    val rows = g?.rows.orEmpty()
    // The helper whose pane was opened last, kept so its screen still knows its task once it has ended.
    var lastHelper by remember { mutableStateOf<HelperAt?>(null) }
    var helpersOf by remember { mutableStateOf<String?>(null) }
    val openPane = { id: String ->
        lastHelper = helperAt(rows, id)
        // A helper is no agent of its own to keep or order.
        if (openId != id && lastHelper == null) client.pins.opened(id)
        openId = id
        terminal = false
    }
    // A tapped notification about an agent opens its pane (its chat, when it has one).
    val paneToOpen by model.paneToOpen.collectAsState()
    androidx.compose.runtime.LaunchedEffect(paneToOpen) { paneToOpen?.let { openPane(it); model.paneOpened() } }
    var last by remember { mutableStateOf<Pane?>(null) }
    // The worktree's sheet, opened from the pane's header: over the chat or terminal, so the agent stays one tap away.
    var more by remember { mutableStateOf<Row?>(null) }
    var moreContinuing by remember { mutableStateOf<Row?>(null) }
    var moreAgent by remember { mutableStateOf(false) }
    // The pane as the session has it now; if it vanished, the last we knew, so its screen can say it is gone.
    // With the bridge away and no session yet (the app opened offline), a saved chat opens from the phone's copy.
    val helperNow = openId?.let { helperAt(rows, it) }
    if (helperNow != null) lastHelper = helperNow
    val helper = helperNow ?: lastHelper?.takeIf { it.helper.pane == openId }
    val pane = helper?.let { helperPane(it, session?.panes.orEmpty()) }
        ?: openId?.let { id -> session?.panes?.firstOrNull { it.id == id } ?: last?.takeIf { it.id == id } ?: saved.firstOrNull { it.pane == id }?.toPane() }
    // Each pane's typed text is its own, so going to a helper and back keeps what was written to the task's agent.
    val drafts = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    if (pane != null) {
        last = pane
        // From a helper, Back is its task's agent; with none open for the task, the list.
        val toTask = {
            val row = helper?.let { h -> rows.firstOrNull { it.id == h.row.id } ?: h.row }
            val target = row?.let { openTarget(client.bridge.id, panesOf(it, session?.panes.orEmpty()), model.agents.value) }
            if (target != null) openPane(target.id) else { openId = null; terminal = false }
        }
        BackHandler { if (helper != null) toTask() else { openId = null; terminal = false } }
        val draft by model.draft.collectAsState()
        val mine = draft?.takeIf { it.bridge == client.bridge.id && it.pane == pane.id }
        // An agent outside any worktree has a sheet of its own; a plain terminal there has none.
        val row = if (helper != null) null else rowOf(g?.rows.orEmpty(), session?.panes.orEmpty(), pane.id)
        val onMore: (() -> Unit)? = row?.let { r -> { more = r } } ?: if (pane.agent.isNotEmpty() && helper == null) ({ moreAgent = true }) else null
        val moreLabel = if (row != null) own("Worktree actions") else own("Actions")
        val bar: (@Composable () -> Unit)? = if (helper != null) ({ HelperBar(helper, ended = helperNow == null, onBack = toTask) })
        else row?.takeIf { it.helpers.isNotEmpty() }?.let { r -> { TaskHelpersBar(r) { helpersOf = r.id } } }
        drafts.SaveableStateProvider(pane.id) { androidx.compose.runtime.CompositionLocalProvider(LocalPaneBar provides bar) {
        if (pane.chat && !terminal) ChatScreen(client, pane, onTerminal = { terminal = true }, draft = mine?.text.orEmpty(), onDraftUsed = model::draftUsed, onMore = onMore, moreLabel = moreLabel, secrets = secrets, worktree = SecretSelect.worktreeOf(pane, g?.rows.orEmpty(), session?.panes.orEmpty())) { openId = null }
        else {
            val input by model.input.collectAsState()
            val key = InputPrefs.paneKey(client.bridge.id, pane.id)
            PaneScreen(
                client, pane, scope,
                mode = input.mode(key, agent = pane.agent.isNotEmpty()), onMode = { m -> model.updateInput { it.withMode(key, m) } },
                enterAfter = input.enterAfter(key), onEnterAfter = { on -> model.updateInput { it.withEnterAfter(key, on) } },
                onChat = if (pane.chat) ({ terminal = false }) else null, onMore = onMore, moreLabel = moreLabel,
            ) { openId = null; terminal = false }
        }
        } }
        more?.let { r ->
            val info = g?.groves?.firstOrNull { it.id == r.grove }
            // Its epic plan is a page of the Grove page, so the entry isn't offered from here.
            RowSheet(client, r, session?.panes.orEmpty(), groveName = info?.name?.takeIf { (g?.groves?.size ?: 0) > 1 }, epicsOn = false, secrets = secrets, onOpenPane = { more = null; openPane(it.id) },
                onEpic = {}, onClose = { more = null }, handoffOn = Handoffs.offered(r, info), onContinue = { more = null; moreContinuing = r }, focus = pane.takeIf { it.agent.isNotEmpty() })
        }
        if (moreAgent) AgentSheet(client.bridge.id, pane, null, onOpenPane = { moreAgent = false }, onClose = { moreAgent = false })
        moreContinuing?.let { r -> ContinueSheet(client, r, start, onClose = { moreContinuing = null }) }
    } else GroveHome(client, notify, secrets, onOpenPane = { openPane(it.id) }, hiddenGroves = hiddenGroves, model = model, start = start, onBack = onBack, updater = model.appUpdater, onHelpers = { helpersOf = it.id })
    rows.firstOrNull { it.id == helpersOf && it.helpers.isNotEmpty() }?.let { r ->
        HelpersSheet(r, onOpen = { helpersOf = null; openPane(it.pane) }, onClose = { helpersOf = null })
    }
}

@Composable
internal fun Dot(color: Color, description: String? = null) =
    Box(Modifier.size(10.dp).background(color, CircleShape).let { if (description != null) it.semantics { contentDescription = description } else it.clearAndSetSemantics {} })

@Composable
internal fun Chip(text: String, color: Color = Quiet) =
    Text(text, color = color, style = MaterialTheme.typography.labelMedium, modifier = Modifier.background(Surface, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BridgeListScreen(model: AppModel, bridges: List<Bridge>, groups: List<LinkedGroup>) {
    // A linked group being made (a new LinkedGroup with an empty id) or edited.
    var editing by remember { mutableStateOf<LinkedGroup?>(null) }
    var deleting by remember { mutableStateOf<LinkedGroup?>(null) }
    var adding by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scanProblem by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<Bridge?>(null) }
    var renaming by remember { mutableStateOf<Bridge?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    if (scanning) {
        ScanScreen(
            onText = { text ->
                // A code that isn't a bridge's address is said so, in the Add dialog where typing also works.
                scanProblem = QrReader.bridgeAddress(text)?.let { model.add("", it) } ?: "That code isn't a bridge address. The bridge shows its own with `bun run pair`."
                scanning = false
                if (scanProblem != null) adding = true
            },
            onClose = { scanning = false; adding = true },
        )
        return
    }
    Scaffold(
        containerColor = Bg,
        topBar = {
            TopAppBar(
                title = { Text(own("Grove")) },
                actions = {
                    TextButton(onClick = { model.openSettings(true) }) { Text(own("Settings")) }
                    Box {
                        TextButton(onClick = { menuOpen = true }, modifier = Modifier.semantics { contentDescription = own("More options") }) { Text(own("⋮"), color = Quiet, style = MaterialTheme.typography.titleLarge, modifier = Modifier.clearAndSetSemantics {}) }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(own("Check for app updates")) },
                                onClick = { menuOpen = false; model.appUpdater.checkNow() },
                            )
                            DropdownMenuItem(
                                text = { Text(own("Download latest APK")) },
                                onClick = { menuOpen = false; uriHandler.openUri(model.appUpdater.directDownloadUrl()) },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { adding = true }, containerColor = Accent, contentColor = Bg, modifier = Modifier.semantics { contentDescription = own("Add a bridge") }) {
                Text(own("+"), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.clearAndSetSemantics {})
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            AppUpdateBanner(model.appUpdater)
            if (bridges.isEmpty()) {
                Column(Modifier.padding(24.dp)) {
                    Text(own("No bridges yet"), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.size(8.dp))
                    Text(own("A bridge runs next to your groves and herdr. Scan the QR code it shows (bun run pair on its machine), or type the https address tailscale serve prints for it. This phone needs the Tailscale app connected."), color = Quiet)
                    Spacer(Modifier.size(12.dp))
                    TextButton(onClick = { scanning = true }) { Text(own("Scan a QR code")) }
                }
            } else {
                LazyColumn(Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Linked groups (#61) first: each opens its bridges' Grove pages as one.
                    if (groups.isNotEmpty()) item(key = "groups-head") { Section(own("Linked groups")) }
                    items(groups, key = { "group:" + it.id }) { g ->
                        LinkedGroupCard(g, bridges.filter { it.id in g.members }.map { model.client(it) }, onOpen = { if (g.usable) model.open(LinkedGroups.selectionOf(g)) else editing = g }, onEdit = { editing = g }, onDelete = { deleting = g })
                    }
                    if (bridges.size >= LinkedGroups.MIN_MEMBERS) item(key = "groups-new") {
                        TextButton(onClick = { editing = LinkedGroup("", "", bridges.map { it.id }) }) { Text(own("New linked group")) }
                    }
                    if (groups.isNotEmpty()) item(key = "bridges-head") { Section(own("Bridges")) }
                    items(bridges, key = { it.id }) { b ->
                        val i = bridges.indexOf(b)
                        BridgeCard(
                            model.client(b), machineMark(b, i), onOpen = { model.open(b.id) },
                            onRename = { renaming = b }, onRemove = { removing = b },
                            onUp = if (i > 0) ({ model.move(b.id, -1) }) else null,
                            onDown = if (i < bridges.size - 1) ({ model.move(b.id, 1) }) else null,
                        )
                    }
                }
            }
        }
    }
    if (adding) AddBridgeDialog(
        onAdd = { name, address -> model.add(name, address) },
        onScan = { adding = false; scanning = true },
        onWebApp = { address -> openLegacyWebApp(context, address) },
        startProblem = scanProblem,
        onClose = { adding = false; scanProblem = null },
    )
    renaming?.let { b ->
        EditBridgeDialog(b, bridges.indexOf(b), onSave = { name, icon, color -> model.rename(b.id, name); model.restyle(b.id, icon, color); renaming = null }, onClose = { renaming = null })
    }
    editing?.let { g ->
        GroupDialog(g, bridges, onSave = { name, members -> model.saveGroup(g.id.ifEmpty { null }, name, members).also { if (it == null) editing = null } }, onClose = { editing = null })
    }
    deleting?.let { g ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete the group ${g.name}?") },
            text = { Text(own("Only the group goes: its bridges stay in the list, connected as before.")) },
            confirmButton = { TextButton(onClick = { model.removeGroup(g.id); deleting = null }) { Text(own("Delete"), color = Bad) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(own("Cancel")) } },
        )
    }
    removing?.let { b ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${b.name}?") },
            text = { Text(own("The bridge keeps running. This only forgets it on this phone.")) },
            confirmButton = { TextButton(onClick = { model.remove(b.id); removing = null }) { Text(own("Remove"), color = Bad) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(own("Cancel")) } },
        )
    }
}

@Composable
private fun BridgeCard(client: BridgeClient, mark: MarkStyle, onOpen: () -> Unit, onRename: () -> Unit, onRemove: () -> Unit, onUp: (() -> Unit)?, onDown: (() -> Unit)?) {
    val conn by client.conn.collectAsState()
    val grove by client.grove.collectAsState()
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen), colors = CardDefaults.cardColors(containerColor = Surface)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Dot(when (conn) { Conn.Online -> Accent; Conn.Connecting -> Warn; is Conn.Offline -> Bad }, when (conn) { Conn.Online -> "Online"; Conn.Connecting -> "Connecting"; is Conn.Offline -> "Offline" })
            Spacer(Modifier.width(12.dp))
            MachineSquare(mark, null, 30.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(client.bridge.name, fontWeight = FontWeight.SemiBold)
                Text(client.bridge.url.removePrefix("https://"), color = Quiet, style = MaterialTheme.typography.bodySmall)
                val c = conn
                val line = when {
                    c is Conn.Offline -> c.why
                    c is Conn.Connecting -> "Connecting…"
                    grove == null -> "Reachable. Reading its groves…"
                    else -> "Reachable. " + grove!!.rows.count { it.needsYou }.let { if (it == 0) "Nothing needs you" else "$it need you" }
                }
                Text(line, color = if (conn is Conn.Offline) Bad else Quiet, style = MaterialTheme.typography.bodySmall)
            }
            BridgeMenu(onRename, onUp, onDown, onRemove, name = client.bridge.name)
        }
    }
}

/** A linked group in the list: its name, its machines, how many are online, and what needs you on them. */
@Composable
private fun LinkedGroupCard(group: LinkedGroup, clients: List<BridgeClient>, onOpen: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    val states = clients.map { c ->
        key(c.bridge.id) {
            val conn by c.conn.collectAsState()
            val grove by c.grove.collectAsState()
            val session by c.session.collectAsState()
            Member(c.bridge, conn, grove, session?.panes.orEmpty())
        }
    }
    val health = GroupBoard.health(states)
    var menu by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen), colors = CardDefaults.cardColors(containerColor = Surface)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            val up = states.count { it.conn == Conn.Online }
            Dot(if (up == states.size && up > 0) Accent else if (up > 0) Warn else Bad, if (health.isEmpty()) "All online" else health)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(group.name, fontWeight = FontWeight.SemiBold)
                Text(clients.joinToString(" + ") { it.bridge.name }, color = Quiet, style = MaterialTheme.typography.bodySmall)
                val line = when {
                    !group.usable -> "Needs at least two bridges. Tap to edit."
                    health.isNotEmpty() -> "$health. " + GroupBoard.downNotes(states).joinToString(" ")
                    else -> GroupBoard.needsYou(states).let { if (it == 0) "Nothing needs you" else "$it need you" }
                }
                Text(line, color = if (health.isNotEmpty() || !group.usable) Warn else Quiet, style = MaterialTheme.typography.bodySmall, maxLines = 2)
            }
            TextButton(onClick = { menu = true }, modifier = Modifier.semantics { contentDescription = "Actions for ${group.name}" }) { Text(own("⋮"), color = Quiet, style = MaterialTheme.typography.titleLarge, modifier = Modifier.clearAndSetSemantics {}) }
            androidx.compose.material3.DropdownMenu(menu, { menu = false }) {
                androidx.compose.material3.DropdownMenuItem({ Text(own("Edit")) }, { menu = false; onEdit() })
                androidx.compose.material3.DropdownMenuItem({ Text(own("Delete"), color = Bad) }, { menu = false; onDelete() })
            }
        }
    }
}

/** Makes or edits a linked group: a name and two or more bridges. [onSave] returns why it wasn't saved. */
@Composable
internal fun GroupDialog(group: LinkedGroup, bridges: List<Bridge>, onSave: (String, Set<String>) -> String?, onClose: () -> Unit) {
    var name by remember { mutableStateOf(group.name) }
    var members by remember { mutableStateOf(group.members.toSet()) }
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (group.id.isEmpty()) "New linked group" else "Edit ${group.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(own("Name")) }, placeholder = { Text(own("Home lab")) }, singleLine = true, modifier = Modifier.semantics { contentDescription = own("Name") })
                Text(own("Bridges in it (two or more)"), color = Quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                bridges.forEach { b ->
                    val on = b.id in members
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox, onValueChange = { members = if (it) members + b.id else members - b.id }).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Checkbox(on, onCheckedChange = null)
                        Text(b.name)
                    }
                }
                problem?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = { problem = onSave(name, members) }) { Text(own("Save")) } },
        dismissButton = { TextButton(onClick = onClose) { Text(own("Cancel")) } },
    )
}

@Composable
internal fun AddBridgeDialog(onAdd: (String, String) -> String?, onScan: () -> Unit, onWebApp: (String) -> String?, startProblem: String?, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf(startProblem) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(own("Add a bridge")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(address, { address = it }, label = { Text(own("Address")) }, placeholder = { Text(own("machine.tailnet.ts.net")) }, singleLine = true, modifier = Modifier.semantics { contentDescription = own("Address") })
                OutlinedTextField(name, { name = it }, label = { Text(own("Name (optional)")) }, singleLine = true, modifier = Modifier.semantics { contentDescription = own("Name (optional)") })
                problem?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
                // The fallback, for a bridge this app can't use yet: its web app (only if it serves one, GM_WEB_ROOT).
                TextButton(onClick = { problem = onWebApp(address); if (problem == null) onClose() }, contentPadding = PaddingValues(0.dp)) {
                    Text(own("Open as web app (legacy)"), color = Quiet, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = { problem = onAdd(name, address); if (problem == null) onClose() }) { Text(own("Add")) } },
        dismissButton = {
            Row {
                TextButton(onClick = onScan) { Text(own("Scan QR")) }
                TextButton(onClick = onClose) { Text(own("Cancel")) }
            }
        },
    )
}

@Composable
internal fun statusColor(status: String) = when (status) { "blocked" -> Warn; "working" -> Accent; "done" -> Accent; else -> Quiet }

@Composable
internal fun Section(text: CharSequence) = Text(text, color = Quiet, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))

internal fun prWords(p: PrInfo) = when {
    p.state == "MERGED" -> "merged"
    p.checksFailed > 0 -> "checks failing"
    p.decision == "CHANGES_REQUESTED" -> "changes requested"
    p.decision == "APPROVED" -> "approved"
    p.state == "CLOSED" -> "closed"
    else -> "open"
}

/**
 * Opens the legacy web shell (MainActivity) on [address]: the fallback for a bridge that serves the
 * web app. The address problem, as Add would say it, or null when it opened.
 */
internal fun openLegacyWebApp(context: android.content.Context, address: String): String? {
    val url = BridgeAddress.parse(address) ?: return "That doesn't look like a bridge address: machine.tailnet.ts.net or https://…"
    // The web app isn't masked.
    if (Shots.refuse()) return Shots.WHY
    val intent = android.content.Intent(context, com.jjrpf.grovemobile.MainActivity::class.java)
        .putExtra(com.jjrpf.grovemobile.MainActivity.EXTRA_URL, url)
    if (context !is android.app.Activity) intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    return null
}
