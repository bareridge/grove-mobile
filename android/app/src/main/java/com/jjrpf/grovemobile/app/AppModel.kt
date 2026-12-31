package com.jjrpf.grovemobile.app

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jjrpf.grovemobile.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.UUID

/** A prompt link and the bridge it names on this phone (null: none it can ask). */
data class OpenedPrompt(val ref: PromptRef, val bridge: Bridge?)

/** A prompt for [pane] of [bridge], waiting to be put in its chat's box. */
data class DraftFor(val bridge: String, val pane: String, val text: String)

/** The bridges the phone knows and one live connection to each, kept while the app is on screen. */
class AppModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("grove-native", 0)
    private val http = Net.app
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    /** Bridges are not retried without a network, and are at once when one appears. */
    private val network = NetworkState(up = connectivity?.activeNetwork != null)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: android.net.Network) = network.arrived()
        override fun onLost(n: android.net.Network) = network.lost()
        override fun onCapabilitiesChanged(n: android.net.Network, c: NetworkCapabilities) = network.carried(
            listOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_ETHERNET).filter(c::hasTransport).joinToString(),
        )
    }
    private var emptying: Job? = null
    private val grace = Grace(viewModelScope) { stop() }

    init {
        // Without the callback nothing would ever say the network is back, so then it counts as there.
        try { connectivity!!.registerDefaultNetworkCallback(networkCallback) } catch (e: Exception) { network.arrived() }
    }
    private val clients = HashMap<String, BridgeClient>()
    /** Chats saved on the phone and prompts waiting to be sent, for every bridge. */
    private val chatCache = ChatCache(try { SqliteChatStore(app) } catch (e: Exception) { MemoryChatStore() })
    private var started = false

    private val bridgesFlow = MutableStateFlow(BridgeList.decode(prefs.getString("bridges", null)))
    private val selectedFlow = MutableStateFlow<String?>(null)
    private val groupsFlow = MutableStateFlow(LinkedGroups.decode(prefs.getString("groups", null), bridgesFlow.value))
    private val settingsFlow = MutableStateFlow(Settings.decode(prefs.getString("settings", null)))
    private val settingsOpenFlow = MutableStateFlow(false)
    private val inputFlow = MutableStateFlow(InputPrefs.decode(prefs.getString("input", null)))
    private val agentsFlow = MutableStateFlow(AgentBook.decode(prefs.getString("agents", null)))
    /** Names given to agents on this phone, and the pinned ones. */
    val agents: StateFlow<AgentBook> = agentsFlow
    /** How each pane is typed into (direct or composed, Enter after or not), remembered per pane. */
    val input: StateFlow<InputPrefs> = inputFlow
    val bridges: StateFlow<List<Bridge>> = bridgesFlow
    /** The phone's own choices: theme, groves shown, notification defaults. */
    val settings: StateFlow<Settings> = settingsFlow
    /** Whether the Settings page is open (it sits over the list or a bridge's page). */
    val settingsOpen: StateFlow<Boolean> = settingsOpenFlow
    /** The bridge whose Grove page is open, a linked group's [LinkedGroups.selectionOf], or null for the list. */
    val selected: StateFlow<String?> = selectedFlow
    /** The linked groups (#61): names for two or more bridges, each opened like one. */
    val groups: StateFlow<List<LinkedGroup>> = groupsFlow

    private val tokens = FirebaseTokens(app)
    private val pushStore = PrefsPushStore(app)
    private val controllers = HashMap<String, NotifyController>()

    /** In-app APK updater: checks GitHub Releases (or falls back to a connected bridge) for this build's channel. */
    val appUpdater = AppUpdateController(
        currentVersion = appVersion(app),
        channel = BuildConfig.RELEASE_CHANNEL,
        repo = BuildConfig.RELEASE_REPO,
        updatesDir = File(app.cacheDir, "updates"),
        scope = viewModelScope,
        transport = OkHttpUpdateTransport(http),
        bridgeUrlsProvider = {
            val all = bridgesFlow.value
            val online = all.filter { clients[it.id]?.conn?.value == Conn.Online }.map { it.url }
            val rest = all.map { it.url }.filterNot { it in online }
            online + rest
        },
        lastCheckRead = { prefs.getLong("app_update_checked_at", 0L) },
        lastCheckWrite = { ts -> prefs.edit().putLong("app_update_checked_at", ts).apply() },
    )

    /** The report being written (GH-108): one, kept on the phone until it is filed. */
    val feedback = FeedbackController(FeedbackDrafts(File(app.filesDir, "feedback")), viewModelScope)

    fun client(b: Bridge): BridgeClient = clients.getOrPut(b.id) {
        BridgeClient(b, http, viewModelScope, chatCache, UploadHub.get(getApplication<Application>()), network).also {
            it.seen = { pushStore.lastSeen(b.id) }
            // A subscription from before there was grouping gets it once connected.
            it.onOnline = { viewModelScope.launch { notify(b).syncGroup() } }
            // What was shown while the app is open is not shown again when a push wakes it later.
            it.subscription = { pushStore.subId(b.id) }
            // The names and pins the phone has go to a bridge that keeps them with grove, once.
            it.pins.local = { agentsFlow.value }
            it.pins.imported = { b.id in pinsImported() }
            it.pins.onImported = { prefs.edit().putStringSet("pinsImported", pinsImported() + b.id).apply() }
            it.onNotices = { got ->
                // An agent message shown only on a page the person may not be on would be lost: the push that follows finds it seen.
                // So it is posted like the push would have, on its priority's channel.
                val posted = postedWhileOpen(got, it.filtered)
                if (posted.isNotEmpty()) NoticeShower.show(getApplication(), b, posted)
                pushStore.setLastSeen(b.id, newestAt(got, pushStore.lastSeen(b.id)))
            }
            if (started) it.start()
        }
    }

    /** Notifications on one bridge: its switches and its subscription. */
    fun notify(b: Bridge): NotifyController = controllers.getOrPut(b.id) {
        // A device turning notifications on starts with the switches in Settings → Notifications.
        NotifyController(
            b.id, client(b), tokens, pushStore, deviceLabel(),
            defaults = { NoticePrefs.from(settingsFlow.value.notifyPrefs()) },
            unified = UnifiedPushTokens(AndroidUnifiedPush(getApplication<Application>()), pushStore, b.id),
        )
    }

    private val secretControllers = HashMap<String, SecretsController>()
    private val secretStore = PrefsSecretStore(app)

    /** Secret requests on one bridge: this phone's key, what waits, what was answered. */
    fun secrets(b: Bridge): SecretsController = secretControllers.getOrPut(b.id) {
        val signer = KeystoreSigner(getApplication<Application>(), b.id)
        val vault = VaultController(b.id, client(b), signer, KeystoreVaultKey(getApplication<Application>(), b.id), secretStore)
        SecretsController(b.id, client(b), signer, secretStore, label = deviceLabel(), vault = vault).also { c ->
            viewModelScope.launch { client(b).secrets.collect { c.onPending(it) } }
            viewModelScope.launch { client(b).secretFileLimit.collect { c.setFileLimit(it) } }
        }
    }

    private var ongoingJob: Job? = null

    /**
     * While the app is open every bridge's panes are already arriving, so the ongoing notification and the widget are
     * drawn from them (#76). With the app closed they move on each push (GroveMessagingService) and show when they were read.
     */
    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    private fun watchOngoing() {
        ongoingJob?.cancel()
        ongoingJob = viewModelScope.launch {
            bridgesFlow.flatMapLatest { list ->
                if (list.isEmpty()) flowOf(emptyList<BridgePanes>() to list)
                else combine(list.map { b -> client(b).session.map { v -> if (v != null && v.connected) BridgePanes(b, v.panes) else null } }) { it.filterNotNull() }.map { it to list }
            }.combine(settingsFlow) { (read, list), settings -> Triple(read, list, settings) }.debounce(300).collect { (read, list, settings) ->
                OngoingUi.refresh(getApplication(), read, { settings.hidden(it) }, list, settings.ongoing)
            }
        }
    }

    /** Screenshot mode ended: the prompts that waited go now. */
    fun resumeOutboxes() = clients.values.forEach { it.outbox?.resume() }

    /** The app left the screen. */
    fun leave() {
        if (!started) return
        clients.values.forEach { it.hide() }
        grace.leave()
    }

    fun start() {
        grace.back()
        emptying?.cancel()
        started = true
        watchOngoing()
        bridgesFlow.value.forEach { client(it).start() }
        appUpdater.checkIfDue()
    }

    fun stop() {
        grace.back()
        started = false
        ongoingJob?.cancel()
        clients.values.forEach { it.stop() }
        emptyPool()
    }

    /**
     * Idle HTTP/2 connections stay pooled for minutes and are pinged all that while. Once nothing is being sent or
     * downloaded, they are closed.
     */
    private fun emptyPool() {
        emptying?.cancel()
        emptying = viewModelScope.launch {
            UploadHub.get(getApplication<Application>()).views.first { all -> all.values.none { it.phase.active } }
            appUpdater.state.first { it !is UpdateState.Downloading }
            withContext(Dispatchers.IO) { http.connectionPool.evictAll() }
        }
    }

    override fun onCleared() {
        try { connectivity?.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}
        clients.values.forEach { it.stop() }
        Thread { http.connectionPool.evictAll() }.start()
    }

    /** Returns why the bridge wasn't added, or null when it was. */
    fun add(name: String, address: String): String? {
        if (Shots.refuse()) return Shots.WHY
        val (list, problem) = BridgeList.add(bridgesFlow.value, name, address) { UUID.randomUUID().toString() }
        if (problem != null) return problem
        save(list)
        if (started) list.forEach { client(it).start() }
        return null
    }

    fun remove(id: String) {
        if (Shots.refuse()) return
        // Tell the bridge to stop pushing to this phone, if it is reachable; then forget it either way.
        val client = clients.remove(id)
        val controller = controllers.remove(id)
        secretControllers.remove(id)?.let { it.vault?.forgetKey(); it.revoke() }
        pushStore.setEnabled(id, false)
        if (client != null && controller != null) viewModelScope.launch { try { controller.turnOff() } catch (_: Exception) {} finally { client.stop() } } else client?.stop()
        if (selectedFlow.value == id) selectedFlow.value = null
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { chatCache.forget(id) }
        save(bridgesFlow.value.filterNot { it.id == id })
        saveGroups(LinkedGroups.withoutBridge(groupsFlow.value, id))
        updateAgents { it.withoutBridge(id) }
        prefs.edit().putStringSet("pinsImported", pinsImported() - id).apply()
    }

    private fun pinsImported(): Set<String> = prefs.getStringSet("pinsImported", null).orEmpty()

    fun updateAgents(change: (AgentBook) -> AgentBook) {
        if (Shots.refuse()) return
        val next = change(agentsFlow.value)
        agentsFlow.value = next
        prefs.edit().putString("agents", next.encode()).apply()
    }

    /** Sets a bridge's square (its symbol and fill). */
    fun restyle(id: String, icon: String, color: Long?) = save(BridgeList.restyle(bridgesFlow.value, id, icon, color))

    /** Makes a group ([id] null) or changes one; returns why it wasn't saved, or null when it was. */
    fun saveGroup(id: String?, name: String, members: Collection<String>): String? {
        if (Shots.refuse()) return Shots.WHY
        val (list, problem) = LinkedGroups.save(groupsFlow.value, bridgesFlow.value, id, name, members) { UUID.randomUUID().toString() }
        if (problem == null) saveGroups(list)
        return problem
    }

    fun removeGroup(id: String) {
        if (Shots.refuse()) return
        if (LinkedGroups.groupIdOf(selectedFlow.value) == id) selectedFlow.value = null
        saveGroups(LinkedGroups.remove(groupsFlow.value, id))
    }

    private fun saveGroups(list: List<LinkedGroup>) {
        groupsFlow.value = list
        prefs.edit().putString("groups", LinkedGroups.encode(list)).apply()
    }

    fun rename(id: String, name: String) {
        val list = BridgeList.rename(bridgesFlow.value, id, name)
        save(list)
    }

    /** Moves a bridge up (-1) or down (+1) in the list. */
    fun move(id: String, by: Int) = save(BridgeList.move(bridgesFlow.value, id, by))

    fun open(id: String?) {
        selectedFlow.value = id
    }

    private val paneToOpenFlow = MutableStateFlow<String?>(null)
    /** A pane a tapped notification asked for, until its bridge's page opens it. */
    val paneToOpen: StateFlow<String?> = paneToOpenFlow

    /** A notification was tapped: that bridge, and its pane when the notice named one. */
    fun openFromNotification(bridge: String, pane: String?) {
        if (bridgesFlow.value.none { it.id == bridge }) return
        selectedFlow.value = bridge
        settingsOpenFlow.value = false
        usageOpenFlow.value = null
        previewOpenFlow.value = null
        inboxOpenFlow.value = null
        paneToOpenFlow.value = pane
    }

    /** An Inbox notification was tapped: open the bridge's Inbox (or the named file in it). */
    fun openInboxFromNotification(bridge: String, file: String?) {
        if (bridgesFlow.value.none { it.id == bridge }) return
        selectedFlow.value = bridge
        settingsOpenFlow.value = false
        usageOpenFlow.value = null
        previewOpenFlow.value = null
        inboxOpenFlow.value = InboxFocus(listOf(bridge), file)
    }

    fun paneOpened() {
        paneToOpenFlow.value = null
    }

    private val promptFlow = MutableStateFlow<OpenedPrompt?>(null)
    /** The prompt link the phone was opened with, until its sheet is closed. */
    val prompt: StateFlow<OpenedPrompt?> = promptFlow
    private val draftFlow = MutableStateFlow<DraftFor?>(null)
    /** A prompt waiting to be put in a chat's box (never sent), until that chat has taken it. */
    val draft: StateFlow<DraftFor?> = draftFlow

    /** A link was opened (`grove-mobile://prompt?...`, or the bridge's `/share/prompt` page); anything else is ignored. The bridge reads it back before anything shows. */
    fun openPromptLink(link: String?) {
        val ref = Share.promptRef(link) ?: return
        promptFlow.value = OpenedPrompt(ref, Share.bridgeFor(bridgesFlow.value, ref))
    }

    fun closePrompt() {
        promptFlow.value = null
    }

    /** Opens [pane]'s chat on [bridge] with [text] in its box, for the person to read and send. */
    fun openWithDraft(bridge: String, pane: String, text: String) {
        draftFlow.value = DraftFor(bridge, pane, text)
        usageOpenFlow.value = null
        previewOpenFlow.value = null
        inboxOpenFlow.value = null
        promptFlow.value = null
        openFromNotification(bridge, pane)
    }

    fun draftUsed() {
        draftFlow.value = null
    }

    private val usageOpenFlow = MutableStateFlow<UsageFocus?>(null)
    /** The Usage page, when it is open (over Settings or a bridge's page), and what it shows. */
    val usageOpen: StateFlow<UsageFocus?> = usageOpenFlow

    fun openUsage(focus: UsageFocus?) {
        usageOpenFlow.value = focus
    }

    private val previewOpenFlow = MutableStateFlow<PreviewFocus?>(null)
    /** A worktree's Servers page, when it is open, and which worktree on which bridge. */
    val previewOpen: StateFlow<PreviewFocus?> = previewOpenFlow

    fun openPreview(focus: PreviewFocus?) {
        previewOpenFlow.value = focus
    }

    private val inboxOpenFlow = MutableStateFlow<InboxFocus?>(null)
    /** The Taildrop Inbox screen, when it is open, and which computer(s) / file it shows. */
    val inboxOpen: StateFlow<InboxFocus?> = inboxOpenFlow

    fun openInbox(focus: InboxFocus?) {
        inboxOpenFlow.value = focus
    }

    fun openSettings(open: Boolean) {
        settingsOpenFlow.value = open
    }

    fun updateSettings(change: (Settings) -> Settings) {
        if (Shots.refuse()) return
        val next = change(settingsFlow.value)
        settingsFlow.value = next
        prefs.edit().putString("settings", next.encode()).apply()
    }

    fun updateInput(change: (InputPrefs) -> InputPrefs) {
        if (Shots.refuse()) return
        val next = change(inputFlow.value)
        inputFlow.value = next
        prefs.edit().putString("input", next.encode()).apply()
    }

    private fun save(list: List<Bridge>) {
        if (Shots.refuse()) return
        bridgesFlow.value = list
        prefs.edit().putString("bridges", BridgeList.encode(list)).apply()
    }
}
