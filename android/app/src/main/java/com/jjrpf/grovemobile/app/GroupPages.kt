package com.jjrpf.grovemobile.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope

// A linked group's page (#61): its bridges' worktrees, agents and notices on one Grove page,
// each row badged with its grove and machine. What is drawn comes from LinkedGroups.kt; every
// tap on a row, pane or epic goes through that row's own BridgeClient, so an action runs on the
// bridge and grove it came from, exactly as on that bridge's own page. Tickets and Repos stay on
// each bridge's page for now.

/** A pane opened from a group's page: which bridge it is on, and its id there. */
private data class OpenPane(val bridge: String, val pane: String)

@Composable
fun GroupRoot(model: AppModel, group: LinkedGroup, bridges: List<Bridge>, settings: Settings, onBack: () -> Unit) {
    val memberBridges = group.members.mapNotNull { id -> bridges.firstOrNull { it.id == id } }
    val clients = memberBridges.map { model.client(it) }
    // The bridge as saved now (a client keeps the one it was made with, before a rename or a new square).
    val members = memberBridges.zip(clients).map { (b, c) ->
        key(b.id) {
            val conn by c.conn.collectAsState()
            val grove by c.grove.collectAsState()
            val session by c.session.collectAsState()
            val notices by c.notices.collectAsState()
            Member(b, conn, grove?.without(settings.hidden(b.id)), session?.panes.orEmpty(), notices)
        }
    }
    var openBridge by rememberSaveable { mutableStateOf<String?>(null) }
    var openPane by rememberSaveable { mutableStateOf<String?>(null) }
    var terminal by rememberSaveable { mutableStateOf(false) }
    var last by remember { mutableStateOf<Pair<String, Pane>?>(null) }
    var more by remember { mutableStateOf<Row?>(null) }
    var moreContinuing by remember { mutableStateOf<Row?>(null) }
    var moreAgent by remember { mutableStateOf(false) }
    // As on a bridge's own page: the helper whose pane was opened last, and the task whose helpers are listed.
    var lastHelper by remember { mutableStateOf<OnBridge<HelperAt>?>(null) }
    var helpersOf by remember { mutableStateOf<OnBridge<String>?>(null) }
    val rowsOf = { bridge: String -> members.firstOrNull { it.bridge.id == bridge }?.grove?.rows.orEmpty() }
    val open = { b: Bridge, id: String ->
        val h = helperAt(rowsOf(b.id), id)
        lastHelper = h?.let { OnBridge(b, it) }
        if (h == null && (openBridge != b.id || openPane != id)) model.client(b).pins.opened(id)
        openBridge = b.id; openPane = id; terminal = false
    }
    val o = openBridge?.let { b -> openPane?.let { OpenPane(b, it) } }
    val close = { openBridge = null; openPane = null; terminal = false }
    val client = o?.let { p -> clients.firstOrNull { it.bridge.id == p.bridge } }
    // The pane as its bridge's session has it now; if it vanished, the last we knew, so its screen can say it is gone.
    val helperNow = o?.let { helperAt(rowsOf(it.bridge), it.pane) }
    if (helperNow != null && client != null) lastHelper = OnBridge(client.bridge, helperNow)
    val helper = helperNow ?: lastHelper?.takeIf { it.bridge.id == o?.bridge && it.item.helper.pane == o?.pane }?.item
    val pane = if (o == null || client == null) null else members.firstOrNull { it.bridge.id == o.bridge }?.panes.orEmpty().let { live ->
        helper?.let { helperPane(it, live) } ?: live.firstOrNull { it.id == o.pane } ?: last?.takeIf { it.first == o.bridge && it.second.id == o.pane }?.second
    }
    val drafts = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    if (pane != null && client != null) {
        last = client.bridge.id to pane
        val member = members.firstOrNull { it.bridge.id == client.bridge.id }
        // From a helper, Back is its task's agent; with none open for the task, the list.
        val toTask = {
            val row = helper?.let { h -> rowsOf(client.bridge.id).firstOrNull { it.id == h.row.id } ?: h.row }
            val target = row?.let { openTarget(client.bridge.id, panesOf(it, member?.panes.orEmpty()), model.agents.value) }
            if (target != null) open(client.bridge, target.id) else close()
        }
        BackHandler { if (helper != null) toTask() else close() }
        // The worktree's sheet from the pane's header; an agent outside any worktree has its own.
        val row = if (helper != null) null else rowOf(member?.grove?.rows.orEmpty(), member?.panes.orEmpty(), pane.id)
        val onMore: (() -> Unit)? = row?.let { r -> { more = r } } ?: if (pane.agent.isNotEmpty() && helper == null) ({ moreAgent = true }) else null
        val moreLabel = if (row != null) own("Worktree actions") else own("Actions")
        val bar: (@Composable () -> Unit)? = if (helper != null) ({ HelperBar(helper, ended = helperNow == null, onBack = toTask) })
        else row?.takeIf { it.helpers.isNotEmpty() }?.let { r -> { TaskHelpersBar(r) { helpersOf = OnBridge(client.bridge, r.id) } } }
        drafts.SaveableStateProvider("${client.bridge.id}|${pane.id}") { androidx.compose.runtime.CompositionLocalProvider(LocalPaneBar provides bar) {
        if (pane.chat && !terminal) ChatScreen(client, pane, onTerminal = { terminal = true }, onMore = onMore, moreLabel = moreLabel, secrets = model.secrets(client.bridge), worktree = member?.let { SecretSelect.worktreeOf(pane, it.grove?.rows.orEmpty(), it.panes) }) { close() }
        else {
            val input by model.input.collectAsState()
            val k = InputPrefs.paneKey(client.bridge.id, pane.id)
            PaneScreen(
                client, pane, model.viewModelScope,
                mode = input.mode(k, agent = pane.agent.isNotEmpty()), onMode = { m -> model.updateInput { it.withMode(k, m) } },
                enterAfter = input.enterAfter(k), onEnterAfter = { on -> model.updateInput { it.withEnterAfter(k, on) } },
                onChat = if (pane.chat) ({ terminal = false }) else null, onMore = onMore, moreLabel = moreLabel,
            ) { close() }
        }
        } }
        helpersOf?.let { s -> rowsOf(s.bridge.id).firstOrNull { it.id == s.item && it.helpers.isNotEmpty() }?.let { r ->
            HelpersSheet(r, onOpen = { helpersOf = null; open(s.bridge, it.pane) }, onClose = { helpersOf = null })
        } }
        more?.let { r ->
            val info = member?.grove?.groves?.firstOrNull { it.id == r.grove }
            RowSheet(client, r, member?.panes.orEmpty(), groveName = GroupBoard.badge(r.grove, member?.grove?.groves.orEmpty(), client.bridge), epicsOn = false,
                onOpenPane = { more = null; open(client.bridge, it.id) }, onEpic = {}, onClose = { more = null }, focus = pane.takeIf { it.agent.isNotEmpty() },
                handoffOn = Handoffs.offered(r, info), onContinue = { more = null; moreContinuing = r })
        }
        if (moreAgent) AgentSheet(client.bridge.id, pane, client.bridge.name, onOpenPane = { moreAgent = false }, onClose = { moreAgent = false })
        moreContinuing?.let { r -> ContinueSheet(client, r, StartWhere(bridges.map { model.client(it) }, { settings.hidden(it) }) { id -> if (id !in group.members) model.open(id) }, onClose = { moreContinuing = null }) }
        return
    }
    val start = StartWhere(bridges.map { model.client(it) }, { settings.hidden(it) }) { id -> if (id !in group.members) model.open(id) }
    GroupHome(group, clients, members, bridges, start, onOpenPane = { b, p -> open(b, p.id) }, model = model, onBack = onBack, onHelpers = { b, r -> helpersOf = OnBridge(b, r.id) })
    helpersOf?.let { s -> rowsOf(s.bridge.id).firstOrNull { it.id == s.item && it.helpers.isNotEmpty() }?.let { r ->
        HelpersSheet(r, onOpen = { helpersOf = null; open(s.bridge, it.pane) }, onClose = { helpersOf = null })
    } }
}

@Composable
private fun GroupHome(group: LinkedGroup, clients: List<BridgeClient>, members: List<Member>, bridges: List<Bridge>, start: StartWhere, onOpenPane: (Bridge, Pane) -> Unit, model: AppModel, onBack: () -> Unit, onHelpers: (Bridge, Row) -> Unit) {
    var page by rememberSaveable { mutableStateOf(Nav.GROVE) }
    BackHandler(enabled = page != Nav.GROVE) { page = Nav.GROVE }
    var machine by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("all") }
    var sheet by remember { mutableStateOf<OnBridge<Row>?>(null) }
    var continuing by remember { mutableStateOf<OnBridge<Row>?>(null) }
    var agentSheet by remember { mutableStateOf<OnBridge<String>?>(null) }
    var epicOpen by remember { mutableStateOf<OnBridge<EpicRef>?>(null) }
    var starting by remember { mutableStateOf(false) }
    var pruning by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    val uri = LocalUriHandler.current
    val clientOf = { b: Bridge -> clients.first { it.bridge.id == b.id } }
    val groveOf = { b: Bridge, id: String -> members.firstOrNull { it.bridge.id == b.id }?.grove?.groves?.firstOrNull { it.id == id } }
    epicOpen?.let { e ->
        BackHandler { epicOpen = null }
        val info = groveOf(e.bridge, e.item.grove)
        EpicScreen(clientOf(e.bridge), e.item, info?.let { GroupBoard.badge(it.id, listOf(it), e.bridge) }, info?.epics, onBack = { epicOpen = null })
        return
    }
    if (machine.isNotEmpty() && members.none { it.bridge.id == machine }) machine = ""
    val shown = GroupBoard.inView(members, machine)
    // One square per machine, on its rows and its chip: the symbol and colour picked for it in the bridge list.
    val machineMarks = members.associate { m -> m.bridge.id to machineMark(m.bridge, bridges.indexOfFirst { it.id == m.bridge.id }) }
    val naming = LocalAgents.current
    val panesOf = { b: Bridge -> members.firstOrNull { it.bridge.id == b.id }?.panes.orEmpty() }
    val all = filter == "all"
    val reviews = GroupBoard.reviews(shown, query)
    val showReviews = (all || filter == "needs") && reviews.isNotEmpty()
    val sorting = rememberPageSorting(clients)
    val sharedOrder = GroupBoard.sharedOrder(members, naming.book)
    val list = GroupBoard.list(shown, naming.book, filter, query, sorting.of(sharedOrder))
    val pinErrors = members.flatMap { m -> key(m.bridge.id) { clientOf(m.bridge).pins.errors.collectAsState().value }.map { "${m.bridge.name}: $it" } }
    val groups = list.groups
    val pruneAt = pruneHeader(groups.map { it.first }, list.pinned.map { it.item })
    val recent = GroupBoard.notices(shown)
    // Each machine's waiting secret requests, collected so the page follows them.
    val pendingSecrets = members.associate { m -> m.bridge.id to key(m.bridge.id) { model.secrets(m.bridge).ui.collectAsState().value.pending } }
    val inboxSupported = members.associate { m -> m.bridge.id to key(m.bridge.id) { Inbox.supported(clientOf(m.bridge).extensions.collectAsState().value) } }
    val inboxSnapshots = members.associate { m -> m.bridge.id to key(m.bridge.id) { clientOf(m.bridge).inbox.collectAsState().value } }
    val shownInbox = shown.filter { inboxSupported[it.bridge.id] == true }.map { it.bridge to inboxSnapshots[it.bridge.id] }
    val openInbox = LocalOpenInbox.current
    val switchReads = members.associate { m -> m.bridge.id to key(m.bridge.id) { clientOf(m.bridge).switches.collectAsState().value } }
    val switches = GroupBoard.switches(shown, switchReads)
    val health = GroupBoard.health(members)
    // The bar has the pages and New; the header keeps only the cog for Settings.
    val tools: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        ToolButton(own("Settings"), { page = Nav.SETTINGS }) { Icon(IconKind.Gear, OnBg) }
    }
    val needs = members.sumOf { m -> m.grove?.let { needsYouCount(it.rows, m.panes) } ?: 0 }
    val tabs = Nav.groupBar.mapNotNull { PAGE_TABS[it] }.map { if (it.key == Nav.GROVE) it.copy(badge = needs) else it }
    val backdrop = rememberBackdrop()
    Box(Modifier.fillMaxSize().statusBarsPadding()) {
        Column(Modifier.fillMaxSize().backdropSource(backdrop)) {
          when (page) {
            Nav.USAGE -> UsageScreen(model, UsageFocus(), onBack = { page = Nav.GROVE }, embedded = true)
            Nav.SETTINGS -> SettingsScreen(model, onBack = { page = Nav.GROVE }, embedded = true, backButton = true)
            else -> {
            members.forEach { m -> key(m.bridge.id) { SwitchReads(clientOf(m.bridge), m.grove?.groves.orEmpty().map { it.id }, m.grove?.rows.orEmpty().joinToString { it.id + it.agentText }) } }
            ListHeader(
                HeaderInfo(group.name, health.ifEmpty { "${members.size} machines" }, health.isNotEmpty(), onBack, tools), query, { query = it }, "Search worktrees…",
                listOf(
                    FilterSet(listOf("" to "All machines") + members.map { it.bridge.id to GroupBoard.machineLabel(it) }, machine, machineMarks) { machine = it },
                    FilterSet(BOARD_FILTERS, filter) { filter = it },
                ),
            )
            PullToReorder(sharedOrder || members.any { it.conn != Conn.Online }, sorting) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 110.dp)) {
                    // What each machine's last action is doing, from this phone.
                    shown.forEach { m -> item(key = "run-${m.bridge.id}") { RunBanner(clientOf(m.bridge)) } }
                    // An agent asking for a secret waits on a fingerprint: first on the page, as on a bridge's own page.
                    SecretSelect.forGroup(members, shown) { b -> pendingSecrets[b.id].orEmpty() }.forEach { (b, _) ->
                        item(key = "secrets-${b.id}") { SecretCards(model.secrets(b), mark = if (members.size > 1) machineMarks[b.id] else null) }
                    }
                    if (shownInbox.isNotEmpty() && shownInbox.any { Inbox.needsAttention(it.second) }) {
                        item(key = "group-inbox-top") { GroupInboxCard(shownInbox) { openInbox?.invoke(InboxFocus(shownInbox.map { it.first.id })) } }
                    }
                    GroupBoard.downNotes(shown).forEach { n -> item { Note(n, bad = true) } }
                    shown.forEach { m ->
                        val g = m.grove
                        g?.error?.takeIf { it.isNotEmpty() }?.let { item { Note("${m.bridge.name}: $it", bad = true) } }
                        g?.groves?.filter { it.error.isNotEmpty() }?.forEach { x -> item { Note("${GroupBoard.badge(x.id, listOf(x), m.bridge)} is unavailable: ${x.error}", bad = true) } }
                        g?.notes?.forEach { n -> item { Note("${m.bridge.name}: $n") } }
                    }
                    pinErrors.forEach { e -> item { Note(e) } }
                    val pruneLink: @Composable () -> Unit = { LinkButton(own("Prune")) { pruning = true } }
                    val agentRow = { p: OnBridge<Pane> -> agentSheet = OnBridge(p.bridge, p.item.id) }
                    // One worktree's row, the same in Pinned as in its group.
                    val worktree: @Composable (OnBridge<Row>, List<OnBridge<Row>>) -> Unit = { x, among ->
                        val r = x.item
                        val b = x.bridge
                        val g = members.firstOrNull { it.bridge.id == b.id }?.grove
                        val epicsOn = groveOf(b, r.grove)?.epics?.available ?: false
                        WorktreeRow(r, panesOf(b), nestedUnder(r, among.filter { it.bridge.id == b.id }.map { it.item }), mark = machineMarks[b.id], markName = GroupBoard.badge(r.grove, g?.groves.orEmpty(), b),
                            epic = if (r.epicBranch && r.epic.isNotEmpty() && epicsOn) ({ epicOpen = OnBridge(b, EpicRef(r.grove, r.epic)) }) else null,
                            onOpenPane = { onOpenPane(b, it) }, onSheet = { sheet = OnBridge(b, it) }, bridgeId = b.id, onHelpers = { onHelpers(b, it) })
                    }
                    if (list.hasPinned) {
                        item(key = "head-pinned") { GroupHeader("Pinned", action = if (pruneAt == "pinned") pruneLink else null) }
                        item(key = "card-pinned") {
                            GroupCard {
                                list.pinned.forEachIndexed { i, x ->
                                    if (i > 0) RowDivider()
                                    worktree(x, list.pinned)
                                }
                                list.pinnedPanes.forEachIndexed { i, p ->
                                    if (i > 0 || list.pinned.isNotEmpty()) RowDivider()
                                    PaneRow(p.item, p.bridge.id, machineMarks[p.bridge.id], p.bridge.name, onOpen = { onOpenPane(p.bridge, it) }, onSheet = { agentRow(p) })
                                }
                            }
                        }
                    }
                    groups.forEach { (k, inGroup) ->
                        item(key = "head-$k") { GroupHeader(groupLabel(k), action = if (k == pruneAt) pruneLink else null) }
                        item(key = "card-$k") {
                            GroupCard {
                                inGroup.forEachIndexed { i, x ->
                                    if (i > 0) RowDivider()
                                    worktree(x, inGroup)
                                }
                            }
                        }
                        if (k == "needs" && showReviews) reviewItems(reviews.map { it.item }, uri::openUri)
                    }
                    if (showReviews && groups.none { it.first == "needs" }) reviewItems(reviews.map { it.item }, uri::openUri)
                    if (list.agents.isNotEmpty()) {
                        item(key = "head-agents") { GroupHeader("Other agents") }
                        list.agents.groupBy { it.bridge }.forEach { (b, ps) -> item(key = "agents-${b.id}") { Column(Modifier.padding(bottom = 8.dp)) { PaneCard(ps.map { it.item }, b.id, machineMarks[b.id], b.name, onOpen = { onOpenPane(b, it) }, onSheet = { agentRow(OnBridge(b, it)) }) } } }
                    }
                    if (list.terminals.isNotEmpty()) {
                        item(key = "head-terms") { GroupHeader("Other terminals") }
                        list.terminals.groupBy { it.bridge }.forEach { (b, ps) -> item(key = "terms-${b.id}") { Column(Modifier.padding(bottom = 8.dp)) { PaneCard(ps.map { it.item }, b.id, machineMarks[b.id], b.name, onOpen = { onOpenPane(b, it) }) } } }
                    }
                    if (list.isEmpty && !showReviews && shown.any { it.grove != null }) {
                        item { EmptyNote(if (query.isNotBlank() || !all) "Nothing matches." else "No worktrees open. Tap + to start work.") }
                    }
                    if (recent.isNotEmpty()) { item { GroupHeader("Just now") }; item { RecentNotices(recent.map { it.item }) } }
                    if (shownInbox.isNotEmpty() && shownInbox.none { Inbox.needsAttention(it.second) }) {
                        item(key = "group-inbox-row") { GroupInboxCard(shownInbox) { openInbox?.invoke(InboxFocus(shownInbox.map { it.first.id })) } }
                    }
                    item(key = "switches-row") { SwitchesRow(switches.flatMap { it.second.values }) { switching = true } }
                }
            }
            }
          }
        }
        FloatingTabBar(tabs, page, { if (it == Nav.NEW) starting = true else page = it }, Modifier.align(Alignment.BottomCenter), backdrop)
    }
    sheet?.let { s ->
        val info = groveOf(s.bridge, s.item.grove)
        val g = members.firstOrNull { it.bridge.id == s.bridge.id }?.grove
        RowSheet(clientOf(s.bridge), s.item, panesOf(s.bridge), groveName = GroupBoard.badge(s.item.grove, g?.groves.orEmpty(), s.bridge), epicsOn = info?.epics?.available ?: false,
            onOpenPane = { sheet = null; onOpenPane(s.bridge, it) }, onEpic = { sheet = null; epicOpen = OnBridge(s.bridge, EpicRef(s.item.grove, s.item.epic)) }, onClose = { sheet = null },
            handoffOn = Handoffs.offered(s.item, info), onContinue = { sheet = null; continuing = s })
    }
    agentSheet?.let { s -> panesOf(s.bridge).firstOrNull { it.id == s.item }?.let { p ->
        AgentSheet(s.bridge.id, p, s.bridge.name, onOpenPane = { agentSheet = null; onOpenPane(s.bridge, it) }, onClose = { agentSheet = null })
    } }
    continuing?.let { s -> ContinueSheet(clientOf(s.bridge), s.item, start, onClose = { continuing = null }) }
    if (switching) SwitchesSheet(switches.map { (m, reads) -> switchesOn(clientOf(m.bridge), m.bridge.name, m.grove?.groves.orEmpty(), reads) }, onClose = { switching = false })
    if (starting) {
        // The machine picked first, then the group's others, then every other bridge.
        val order = GroupBoard.startOrder(bridges, members, machine)
        val ordered = order.mapNotNull { b -> start.clients.firstOrNull { it.bridge.id == b.id } }
        ordered.firstOrNull()?.let { first -> StartSheet(first, ordered, start.hiddenOf, start.openBridge, onClose = { starting = false }) } ?: run { starting = false }
    }
    if (pruning) {
        ConfirmDialog(
            "Prune finished worktrees on ${shown.joinToString(" and ") { it.bridge.name }}?", "Removes each done and reviewed worktree, one at a time, as grove remove does. grove refuses any that aren't merged and clean.", "Remove them", danger = true,
            onYes = {
                pruning = false
                shown.forEach { m ->
                    val c = clientOf(m.bridge)
                    val targets = m.grove?.groves.orEmpty().map { it.id }.ifEmpty { listOf("") }
                    var sent = true
                    targets.forEach { gid -> val id = c.newId(); sent = c.act(id, "prune", "", GroveDo.prune(id, gid)) && sent }
                    if (!sent) c.notOnline()
                }
            },
            onNo = { pruning = false },
        )
    }
}
