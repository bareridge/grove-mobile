package com.jjrpf.grovemobile.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The Grove and Tickets pages, drawn the way web/app.js draws them (the reference design):
// a large title with + and the cog, a search box, filter chips, worktrees in rounded cards by
// group, and a floating pill of pages. What goes where is Board.kt's; whether a worktree can be
// removed or finished is grove's, answered after the tap.

internal val PAGE_TABS = mapOf(
    "grove" to TabSpec("grove", own("Grove"), IconKind.Leaf),
    "tickets" to TabSpec("tickets", own("Tickets"), IconKind.Ticket),
    "usage" to TabSpec("usage", own("Usage"), IconKind.Usage),
    "new" to TabSpec("new", own("New"), IconKind.Plus),
)

/** What Start work needs to reach every bridge (#48): their connections, each one's hidden groves, and how to open a bridge's page. */
class StartWhere(val clients: List<BridgeClient>, val hiddenOf: (String) -> Set<String>, val openBridge: (String) -> Unit)

@Composable
fun GroveHome(client: BridgeClient, notify: NotifyController, secrets: SecretsController, onOpenPane: (Pane) -> Unit, hiddenGroves: Set<String>, model: AppModel, start: StartWhere, onBack: () -> Unit, updater: AppUpdateController? = null, onHelpers: (Row) -> Unit = {}) {
    var page by rememberSaveable { mutableStateOf(Nav.GROVE) }
    // Settings' Repos entry opens the Repos page over Settings; Back goes back to Settings.
    var reposOpen by rememberSaveable { mutableStateOf(false) }
    // The Notifications row on the Grove page opens Settings on its Notifications page.
    var settingsStart by rememberSaveable { mutableStateOf("") }
    var epicOpen by remember { mutableStateOf<EpicRef?>(null) }
    var starting by remember { mutableStateOf(false) }
    var continuing by remember { mutableStateOf<Row?>(null) }
    var sheet by remember { mutableStateOf<Row?>(null) }
    // The sheet of an agent in no worktree, by its pane.
    var agentSheet by remember { mutableStateOf<String?>(null) }
    val conn by client.conn.collectAsState()
    val grove by client.grove.collectAsState()
    val session by client.session.collectAsState()
    val g = grove?.without(hiddenGroves)
    val panes = session?.panes.orEmpty()
    val inBar = Nav.bridgeBar
    BackHandler(enabled = page == Nav.SETTINGS && reposOpen) { reposOpen = false }
    BackHandler(enabled = page != Nav.GROVE && !(page == Nav.SETTINGS && reposOpen)) { page = Nav.GROVE }
    epicOpen?.let { ref ->
        BackHandler { epicOpen = null }
        val several = (g?.groves?.size ?: 0) > 1
        val info = g?.groves?.firstOrNull { it.id == ref.grove }
        EpicScreen(client, ref, info?.takeIf { several }?.name, info?.epics, onBack = { epicOpen = null })
        return
    }
    val badge = g?.let { needsYouCount(it.rows, panes) } ?: 0
    val tabs = inBar.mapNotNull { PAGE_TABS[it] }.map { if (it.key == "grove") it.copy(badge = badge) else it }
    val note = when (val c = conn) { is Conn.Offline -> "${client.bridge.name} · offline"; Conn.Connecting -> "${client.bridge.name} · connecting"; Conn.Online -> client.bridge.name }
    // The bar has the pages and New; the header keeps only the cog for Settings.
    val tools: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        ToolButton("Settings", { settingsStart = ""; page = Nav.SETTINGS }) { Icon(IconKind.Gear, OnBg) }
    }
    val backdrop = rememberBackdrop()
    Box(Modifier.fillMaxSize().statusBarsPadding()) {
        Column(Modifier.fillMaxSize().backdropSource(backdrop)) {
            val title = PAGE_TABS[page]?.label ?: own("Grove")
            // Usage and Settings are whole pages with their own headers; the lists draw this one with their search and filters.
            val header = HeaderInfo(title, note, conn is Conn.Offline, onBack, tools) { updater?.let { AppUpdateBanner(it) } }
            when (page) {
                Nav.TICKETS -> TicketsPage(client, g, header) { sheet = it }
                Nav.USAGE -> UsageScreen(model, UsageFocus(), onBack = { page = Nav.GROVE }, embedded = true)
                Nav.SETTINGS ->
                    if (reposOpen) {
                        LargeHeader(own("Repos"), note, noteBad = conn is Conn.Offline, onNote = { reposOpen = false }) { ToolButton("Back", { reposOpen = false }) { Icon(IconKind.Back, OnBg) } }
                        ReposPage(client, g?.groves.orEmpty())
                    } else SettingsScreen(model, embedded = true, onRepos = { reposOpen = true }, notify = notify, online = conn is Conn.Online, groves = g?.groves.orEmpty(), startOn = settingsStart, onBack = { page = Nav.GROVE }, backButton = true)
                else -> BoardPage(client, header, notify, secrets, g, panes, onOpenPane, onHelpers = onHelpers, onSheet = { sheet = it }, onAgentSheet = { agentSheet = it.id }, onEpic = { epicOpen = it }, onNotifications = { settingsStart = NOTIFICATIONS; page = Nav.SETTINGS })
            }
        }
        FloatingTabBar(tabs, page, { if (it == Nav.NEW) starting = true else { settingsStart = ""; page = it } }, Modifier.align(Alignment.BottomCenter), backdrop)
    }
    sheet?.let { r ->
        val info = g?.groves?.firstOrNull { it.id == r.grove }
        RowSheet(client, r, panes, groveName = info?.name?.takeIf { (g?.groves?.size ?: 0) > 1 }, epicsOn = info?.epics?.available ?: false, secrets = secrets, onOpenPane = { sheet = null; onOpenPane(it) }, onEpic = { sheet = null; epicOpen = EpicRef(r.grove, r.epic) }, onClose = { sheet = null },
            handoffOn = Handoffs.offered(r, info), onContinue = { sheet = null; continuing = r })
    }
    agentSheet?.let { id -> panes.firstOrNull { it.id == id } }?.let { p ->
        AgentSheet(client.bridge.id, p, null, onOpenPane = { agentSheet = null; onOpenPane(it) }, onClose = { agentSheet = null })
    }
    continuing?.let { r -> ContinueSheet(client, r, start, onClose = { continuing = null }) }
    if (starting) StartSheet(client, start.clients, start.hiddenOf, start.openBridge, onClose = { starting = false })
}

internal fun groveColorOf(i: Int, info: GroveInfo): Color {
    val parsed = info.color.takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) }?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() }
    return parsed ?: Color(GROVE_COLORS[i % GROVE_COLORS.size])
}

@Composable
private fun BoardPage(client: BridgeClient, header: HeaderInfo, notify: NotifyController, secrets: SecretsController, g: GroveState?, panes: List<Pane>, onOpenPane: (Pane) -> Unit, onHelpers: (Row) -> Unit, onSheet: (Row) -> Unit, onAgentSheet: (Pane) -> Unit, onEpic: (EpicRef) -> Unit, onNotifications: () -> Unit) {
    val conn by client.conn.collectAsState()
    val recent by client.notices.collectAsState()
    val saved by client.saved.collectAsState()
    val extensions by client.extensions.collectAsState()
    val inbox by client.inbox.collectAsState()
    val hasInbox = Inbox.supported(extensions)
    val openInbox = LocalOpenInbox.current
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("all") }
    val uri = LocalUriHandler.current
    val buzz = rememberBuzz()
    val several = (g?.groves?.size ?: 0) > 1
    val colors = g?.groves?.withIndex()?.associate { (i, x) -> x.id to groveColorOf(i, x) }.orEmpty()
    val names = g?.groves?.associate { it.id to it.name }.orEmpty()
    val hasEpics = { id: String -> g?.groves?.firstOrNull { it.id == id }?.epics?.available ?: false }
    val rows = g?.rows.orEmpty()
    val all = filter == "all"
    val reviews = g?.reviews.orEmpty().filter { query.isBlank() || "${it.repo} ${it.title} ${it.author}".contains(query.trim(), ignoreCase = true) }
    val showReviews = (all || filter == "needs") && reviews.isNotEmpty()
    val naming = LocalAgents.current
    val bid = client.bridge.id
    val sorting = rememberPageSorting(listOf(client))
    val sharedOrder = usesSharedOrder(bid, rows, panes, naming.book)
    val list = boardList(bid, rows, panes, naming.book, filter, query, sorting.of(sharedOrder, g?.remote ?: true))
    val pinErrors by client.pins.errors.collectAsState()
    val groups = list.groups
    val pruneAt = pruneHeader(groups.map { it.first }, list.pinned)
    val pruneNeeded = remember { mutableStateOf(false) }
    val switchReads by client.switches.collectAsState()
    var switching by remember { mutableStateOf(false) }
    SwitchReads(client, g?.groves.orEmpty().map { it.id }, rows.joinToString { it.id + it.agentText })
    ListHeader(header, query, { query = it }, "Search worktrees…", listOf(FilterSet(BOARD_FILTERS, filter) { filter = it }))
    PullToReorder(sharedOrder || conn != Conn.Online, sorting) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 110.dp)) {
            item { RunBanner(client) }
            // An agent asking for a secret waits on a fingerprint: first on the page.
            item { SecretCards(secrets) }
            // Notifications are on here but the phone blocks them: said at the top, where it is seen.
            item { DeviceProblems(notify, onlyBlocking = true) }
            if (hasInbox && Inbox.needsAttention(inbox)) {
                item(key = "inbox-top") { InboxCard(inbox) { openInbox?.invoke(InboxFocus(listOf(client.bridge.id))) } }
            }
            (conn as? Conn.Offline)?.let { item { Note(it.why, bad = true) } }
            if (conn !is Conn.Online) savedChatsSection(saved, onOpenPane)
            if (conn is Conn.Connecting && g == null) item { Note("Connecting…") }
            g?.error?.takeIf { it.isNotEmpty() }?.let { item { Note(it, bad = true) } }
            g?.groves?.filter { it.error.isNotEmpty() }?.forEach { x -> item { Note("${x.name} is unavailable: ${x.error}", bad = true) } }
            g?.notes?.forEach { n -> item { Note(n) } }
            pinErrors.forEach { e -> item { Note(e) } }
            val pruneLink: @Composable () -> Unit = { LinkButton("Prune") { pruneNeeded.value = true } }
            // One worktree's row, the same in Pinned as in its group.
            val worktree: @Composable (Row, List<Row>) -> Unit = { r, among ->
                WorktreeRow(r, panes, nested = nestedUnder(r, among), mark = if (several) colors[r.grove]?.let { MarkStyle(avatarLetter(names[r.grove] ?: r.grove), it.toArgb().toLong() and 0xFFFFFFFFL) } else null, markName = names[r.grove],
                    epic = if (r.epicBranch && r.epic.isNotEmpty() && hasEpics(r.grove)) ({ onEpic(EpicRef(r.grove, r.epic)) }) else null, onOpenPane = onOpenPane, onSheet = onSheet, bridgeId = bid, onHelpers = onHelpers)
            }
            if (list.hasPinned) {
                item(key = "head-pinned") { GroupHeader("Pinned", action = if (pruneAt == "pinned") pruneLink else null) }
                item(key = "card-pinned") {
                    GroupCard {
                        list.pinned.forEachIndexed { i, r ->
                            if (i > 0) RowDivider()
                            worktree(r, list.pinned)
                        }
                        list.pinnedPanes.forEachIndexed { i, p ->
                            if (i > 0 || list.pinned.isNotEmpty()) RowDivider()
                            PaneRow(p, bid, onOpen = onOpenPane, onSheet = onAgentSheet)
                        }
                    }
                }
            }
            groups.forEach { (key, group) ->
                item(key = "head-$key") { GroupHeader(groupLabel(key), action = if (key == pruneAt) pruneLink else null) }
                item(key = "card-$key") {
                    GroupCard {
                        group.forEachIndexed { i, r ->
                            if (i > 0) RowDivider()
                            worktree(r, group)
                        }
                    }
                }
                if (key == "needs" && showReviews) reviewItems(reviews, uri::openUri)
            }
            if (showReviews && groups.none { it.first == "needs" }) reviewItems(reviews, uri::openUri)
            if (list.agents.isNotEmpty()) { item(key = "head-agents") { GroupHeader("Other agents") }; item(key = "card-agents") { PaneCard(list.agents, bid, onOpen = onOpenPane, onSheet = onAgentSheet) } }
            if (list.terminals.isNotEmpty()) { item(key = "head-terms") { GroupHeader("Other terminals") }; item(key = "card-terms") { PaneCard(list.terminals, bid, onOpen = onOpenPane) } }
            if (list.isEmpty && !showReviews && g != null) {
                item { EmptyNote(if (query.isNotBlank() || !all) "Nothing matches." else "No worktrees open. Tap New to start work.") }
            }
            if (recent.isNotEmpty()) { item { GroupHeader("Just now") }; item { RecentNotices(recent) } }
            item(key = "agent-messages") {
                AgentMessagesCard(
                    notify,
                    conn is Conn.Online,
                    panes,
                    onOpenPane,
                    uri::openUri,
                    onOpenInbox = if (hasInbox) ({ file -> openInbox?.invoke(InboxFocus(listOf(client.bridge.id), file)) }) else null,
                )
            }
            if (hasInbox && !Inbox.needsAttention(inbox)) {
                item(key = "inbox-row") { InboxCard(inbox) { openInbox?.invoke(InboxFocus(listOf(client.bridge.id))) } }
            }
            item(key = "switches-row") { SwitchesRow(switchReads.values) { switching = true } }
            item(key = "notifications-row") { NotificationsRow(notify, conn is Conn.Online, onNotifications) }
        }
    }
    if (switching) SwitchesSheet(listOf(switchesOn(client, "", g?.groves.orEmpty(), switchReads)), onClose = { switching = false })
    if (pruneNeeded.value) {
        ConfirmDialog(
            "Prune finished worktrees?", "Removes each done and reviewed worktree, one at a time, as grove remove does. grove refuses any that aren't merged and clean.", "Remove them", danger = true,
            onYes = {
                pruneNeeded.value = false
                val targets = g?.groves.orEmpty().map { it.id }.ifEmpty { listOf("") }
                var sent = true
                targets.forEach { gid -> val id = client.newId(); sent = client.act(id, "prune", "", GroveDo.prune(id, gid)) && sent }
                if (!sent) client.notOnline()
            },
            onNo = { pruneNeeded.value = false },
        )
    }
}

/** The review requests, in a "To review" group. */
internal fun androidx.compose.foundation.lazy.LazyListScope.reviewItems(reviews: List<Review>, open: (String) -> Unit) {
    item(key = "head-review") { GroupHeader("To review") }
    item(key = "card-review") {
        GroupCard {
            reviews.forEachIndexed { i, r ->
                if (i > 0) RowDivider(16.dp)
                BoardRow(onClick = { if (r.url.isNotEmpty()) open(r.url) }, avatar = null, end = { SmallChip(if (r.draft) "draft" else "Review", accent = !r.draft) }) {
                    val name = "${r.repo} #${r.number}"
                    val sub = r.title + if (r.author.isNotEmpty()) " · ${r.author}" else ""
                    RowWords(name, sub)
                }
            }
        }
    }
}

@Composable
internal fun PaneCard(panes: List<Pane>, bridgeId: String, mark: MarkStyle? = null, markName: String? = null, onOpen: (Pane) -> Unit, onSheet: (Pane) -> Unit = {}) = GroupCard {
    panes.forEachIndexed { i, p ->
        if (i > 0) RowDivider()
        PaneRow(p, bridgeId, mark, markName, onOpen, onSheet)
    }
}

/**
 * A pane in no worktree. An agent is called by its session's title, its workspace or its folder, or the name
 * given it here, and has its sheet behind a long-press and ⋯; a plain terminal has nothing to name or pin.
 */
@Composable
internal fun PaneRow(p: Pane, bridgeId: String, mark: MarkStyle? = null, markName: String? = null, onOpen: (Pane) -> Unit, onSheet: (Pane) -> Unit) {
    val naming = LocalAgents.current
    val agent = p.agent.isNotEmpty()
    val label = if (agent) naming.book.label(bridgeId, p) else p.name
    BoardRow(onClick = { onOpen(p) }, onLong = if (agent) ({ onSheet(p) }) else null, avatar = { if (mark != null) MachineSquare(mark, markName, ROW_SQUARE) else Avatar(p.name.ifEmpty { "?" }, term = !agent) }, end = {
        if (p.status == "blocked" && agent) NeedsDot() else if (p.status == "working") WorkingSpinner()
        if (agent) MoreButton(label) { onSheet(p) }
    }) {
        RowWords(label, if (agent) agentSubline(p, label) else p.workspace)
    }
}

/** A row's sheet in a tap you can see; the long-press opens it too. */
@Composable
private fun MoreButton(what: String, onClick: () -> Unit) {
    val buzz = rememberBuzz()
    Box(
        Modifier.size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Actions for $what") { buzz(); onClick() }.semantics { contentDescription = "Actions for $what" },
        contentAlignment = Alignment.Center,
    ) { Icon(IconKind.More, Quiet, 22.dp) }
}

@Composable
internal fun WorktreeRow(r: Row, panes: List<Pane>, nested: Boolean, mark: MarkStyle?, markName: String?, epic: (() -> Unit)?, onOpenPane: (Pane) -> Unit, onSheet: (Row) -> Unit, bridgeId: String = "", onHelpers: (Row) -> Unit = {}) {
    val mine = panesOf(r, panes)
    val book = LocalAgents.current.book
    val name = worktreeName(bridgeId, mine, book, r)
    val target = openTarget(bridgeId, mine, book)
    val chip = prChip(r.pr)
    val square = if (nested) 30.dp else ROW_SQUARE
    BoardRow(
        onClick = { target?.let(onOpenPane) ?: onSheet(r) }, onLong = { onSheet(r) }, nested = nested,
        // Where more than one machine (or grove) shares the page, the square says which; else the repo's letter.
        avatar = { if (mark != null) MachineSquare(mark, markName, square) else Avatar(r.repo.ifEmpty { "?" }, size = square) },
        end = {
            val blocked = r.agentTop == "blocked" || r.needsYou
            if (chip != null) SmallChip(chip.text, chip.tone)
            if (blocked) NeedsDot() else if (r.agentTop == "working") WorkingSpinner()
            MoreButton(r.folder) { onSheet(r) }
        },
    ) {
        RowWords(r.folder, rowSubline(r, target?.agent.orEmpty(), name), tag = epic?.let { { SmallChip(r.epic, accent = true, onClick = it) } })
        // On a line of its own, so it never cuts the folder's name short.
        if (r.helpers.isNotEmpty()) Box(Modifier.padding(top = 3.dp)) { HelpersChip(r.helpers) { onHelpers(r) } }
    }
}

// ---- Tickets ----

@Composable
private fun TicketsPage(client: BridgeClient, g: GroveState?, header: HeaderInfo, onWorktree: (Row) -> Unit) {
    val list by client.tickets.collectAsState()
    LaunchedEffect(Unit) { client.send(GroveDo.listTickets(null, true)) }
    var query by rememberSaveable { mutableStateOf("") }
    var source by rememberSaveable { mutableStateOf("all") }
    var picked by remember { mutableStateOf<TicketRow?>(null) }
    val several = (g?.groves?.size ?: 0) > 1
    val names = g?.groves?.associate { it.id to it.name }.orEmpty()
    val colors = g?.groves?.withIndex()?.associate { (i, x) -> x.id to groveColorOf(i, x) }.orEmpty()
    val l = list
    val sources = ticketSources(l?.tickets.orEmpty())
    if (sources.isNotEmpty() && sources.none { it.first == source }) source = "all"
    val onBoard = g?.rows.orEmpty().filter { it.ticket.isNotEmpty() }.associateBy { ticketAt(it.grove, it.repo, it.ticket) }
    ListHeader(header, query, { query = it }, "Search tickets…", listOf(FilterSet(sources, source) { source = it }))
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 110.dp)) {
        item { RunBanner(client) }
        if (l == null) item { EmptyNote("Reading the trackers…") }
        else {
            l.errors.forEach { e -> item { Note(e, bad = true) } }
            val groups = groupTickets(l.tickets, source, query)
            groups.forEach { (key, items) ->
                val (groveId, repo) = key
                item(key = "head-$groveId/$repo") { GroupHeader(repo, grove = if (several) names[groveId] else null, groveColor = colors[groveId]) }
                item(key = "card-$groveId/$repo") {
                    GroupCard {
                        items.forEachIndexed { i, t ->
                            if (i > 0) RowDivider(16.dp)
                            val started = onBoard[ticketAt(t.grove, t.repo, t.key)]
                            BoardRow(onClick = { if (started != null) onWorktree(started) else picked = t }, avatar = null, end = {
                                if (started != null) SmallChip("Started", Tone.Ok) else if (t.source == "jira" && t.status.isNotEmpty()) SmallChip(t.status)
                            }) {
                                Text(t.title, fontSize = 16.sp, color = OnBg, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                RowSub(t.key + if (t.labels.isNotEmpty()) " · " + t.labels.joinToString(", ") else "")
                            }
                        }
                    }
                }
            }
            if (groups.isEmpty()) item { EmptyNote(if (query.isNotBlank()) "No ticket matches." else "No open tickets without a worktree. Tap + to start something.") }
            item { Box(Modifier.fillMaxWidth().padding(top = 14.dp), contentAlignment = Alignment.Center) { LinkButton("Refresh") { client.send(GroveDo.listTickets(null, true)) } } }
        }
    }
    picked?.let { t -> TicketSheet(client, t, groveName = names[t.grove]?.takeIf { several }, onClose = { picked = null }) }
}

/** One line on the Grove page: what notifications are doing, and a tap to the Notifications page in Settings. */
@Composable
private fun NotificationsRow(notify: NotifyController, online: Boolean, onClick: () -> Unit) {
    val ui by notify.ui.collectAsState()
    LaunchedEffect(online) { if (online) notify.refresh() }
    Box(Modifier.padding(top = 12.dp)) { GroupCard {
        BoardRow(onClick = onClick, avatar = null) {
            RowName("Notifications")
            RowSub(notifyStatus(ui, true))
        }
    } }
}
