package com.jjrpf.grovemobile.app

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Accessibility audit (GH-87) across the main Compose screens, dialogs, sheets, and controls:
 * fails on any clickable, editable, toggleable, selectable, or progress element with no semantic name,
 * and verifies that [SecureField] stays marked as a password without exposing its value.
 */
@RunWith(RobolectricTestRunner::class)
class AccessibilityUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val http by lazy { OkHttpClient() }
    private val testScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    private val iconOnlySymbols = setOf("⋮", "✕", "↑", "↓", "+", "−", "⏎", "›", "‹")

    private fun assertScreenAccessible(screen: String) {
        val issues = mutableListOf<String>()
        val roots = compose.onAllNodes(isRoot(), useUnmergedTree = false).fetchSemanticsNodes()
        assertTrue("$screen: expected at least one Compose root", roots.isNotEmpty())
        fun walk(node: SemanticsNode) {
            val c = node.config
            val desc = c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")?.trim().orEmpty()
            val text = c.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }?.trim().orEmpty()
            val stateDesc = c.getOrNull(SemanticsProperties.StateDescription)?.trim().orEmpty()
            val role = c.getOrNull(SemanticsProperties.Role)
            val editable = SemanticsProperties.EditableText in c
            val clickable = SemanticsActions.OnClick in c
            val toggleable = SemanticsProperties.ToggleableState in c
            val selectable = SemanticsProperties.Selected in c
            val progress = SemanticsProperties.ProgressBarRangeInfo in c

            if (editable && desc.isBlank()) {
                issues += "$screen: editable field (id=${node.id}) has no ContentDescription (text='$text')"
            }
            if ((clickable || toggleable || selectable) && desc.isBlank()) {
                if (text.isBlank() || text in iconOnlySymbols) {
                    issues += "$screen: interactive element (id=${node.id}, role=$role) has no readable name (text='$text')"
                }
            }
            if (role == Role.Switch || role == Role.Checkbox || role == Role.RadioButton) {
                if (desc.isBlank() && text.isBlank()) {
                    issues += "$screen: toggle/choice control (id=${node.id}, role=$role) has no name"
                }
                if (!toggleable && !selectable && stateDesc.isBlank()) {
                    issues += "$screen: toggle/choice control (id=${node.id}, role=$role) has no state"
                }
            }
            if (progress) {
                if (desc.isBlank()) {
                    issues += "$screen: progress indicator (id=${node.id}) has no ContentDescription"
                }
                if (stateDesc.isBlank()) {
                    issues += "$screen: progress indicator (id=${node.id}, desc='$desc') has no StateDescription"
                }
            }
            for (child in node.children) walk(child)
        }
        roots.forEach(::walk)

        val editTexts = collectEditTexts(compose.activity.window.decorView)
        for (et in editTexts) {
            val info = et.createAccessibilityNodeInfo()
            val label = info.contentDescription?.toString()?.trim().orEmpty()
            if (label.isBlank()) {
                issues += "$screen: Android EditText has no accessibility contentDescription"
            }
        }
        assertTrue(issues.joinToString("\n"), issues.isEmpty())
    }

    private fun collectEditTexts(view: View): List<EditText> {
        val out = mutableListOf<EditText>()
        if (view is EditText && view.isShown) out += view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) out += collectEditTexts(view.getChildAt(i))
        }
        return out
    }

    private var contentInitialized = false
    private var slotContent by mutableStateOf<(@Composable () -> Unit)?>(null)

    private fun renderAndAudit(screen: String, ticks: Boolean = false, content: @Composable () -> Unit) {
        if (ticks) compose.mainClock.autoAdvance = false
        slotContent = content
        if (!contentInitialized) {
            contentInitialized = true
            compose.setContent { GroveTheme { slotContent?.invoke() } }
        }
        if (ticks) {
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
        } else {
            compose.waitForIdle()
        }
        assertScreenAccessible(screen)
        if (ticks) compose.mainClock.autoAdvance = true
    }

    private fun sampleBridge(id: String = "b1", name: String = "Desk") =
        Bridge(id, name, "https://desk.example.ts.net")

    private fun sampleClient(bridge: Bridge = sampleBridge()) =
        BridgeClient(bridge, http, testScope)

    private fun sampleRow() = Row(
        id = "g1\u0000r1",
        grove = "g1",
        repo = "demo-app",
        folder = "GH-12-FixThing",
        kind = "ticket",
        state = "active",
        summary = "Update layout",
        ticket = "GH-12",
        agent = "claude",
        needsYou = false,
        workspace = "ws1",
        pr = PrInfo(42, "OPEN", "", 0, "Fix thing", "https://example.test/pr/42"),
    )

    private fun samplePane() = Pane(
        id = "p1",
        workspaceId = "ws1",
        workspace = "GH-12-FixThing",
        name = "claude",
        agent = "claude",
        status = "idle",
        cwd = "/work/demo",
        grove = "g1",
        chat = true,
    )

    private class StubLink : Link {
        override suspend fun call(type: String, fields: JSONObject) = Msg.Ok(1, false)
    }

    private class StubSigner(override val supported: Boolean = true) : SecretSigner {
        override val why = ""
        override fun publicKey() = ByteArray(32) { 1 }
        override suspend fun sign(text: String) = ByteArray(64) { 2 }
        override fun delete() {}
    }

    private class StubSecretStore : SecretStore {
        override fun deviceId(bridge: String): String? = null
        override fun setDeviceId(bridge: String, id: String?) {}
        override fun history(bridge: String): List<SecretEntry> = emptyList()
        override fun setHistory(bridge: String, list: List<SecretEntry>) {}
    }

    private class StubTokens : Tokens {
        override val supported = true
        override suspend fun token() = "tok-1"
    }

    private class StubVaultKeyHolder : VaultKeyHolder {
        override val supported = true
        override val why = ""
        override fun has() = true
        override suspend fun save(key: ByteArray) {}
        override suspend fun open() = ByteArray(32) { 3 }
        override fun forget() {}
    }

    private class StubPushStore : PushStore {
        override fun enabled(): Set<String> = emptySet()
        override fun setEnabled(bridge: String, on: Boolean) {}
        override fun lastSeen(bridge: String): Long = 0L
        override fun setLastSeen(bridge: String, at: Long) {}
        override fun subId(bridge: String): String? = null
        override fun setSubId(bridge: String, id: String?) {}
    }

    @Test fun bridgeListDialogsAndMenusAreAccessible() {
        val model = AppModel(app)
        renderAndAudit("AppRoot-empty") { AppRoot(model) }

        val b1 = sampleBridge("b1", "Desk")
        val b2 = sampleBridge("b2", "Laptop")
        renderAndAudit("AddBridgeDialog") {
            AddBridgeDialog(onAdd = { _, _ -> null }, onScan = {}, onWebApp = { null }, startProblem = null, onClose = {})
        }
        renderAndAudit("GroupDialog") {
            GroupDialog(LinkedGroup("", "", listOf("b1")), listOf(b1, b2), onSave = { _, _ -> null }, onClose = {})
        }
        renderAndAudit("BridgeMenu") {
            BridgeMenu(onRename = {}, onUp = {}, onDown = {}, onRemove = {}, name = "Desk")
        }
        renderAndAudit("RenameDialog") {
            RenameDialog("b1", samplePane(), onClose = {})
        }
        renderAndAudit("EditBridgeDialog") {
            EditBridgeDialog(b1, 0, onSave = { _, _, _ -> }, onClose = {})
        }
    }

    @Test fun groveHomeAndActionSheetsAreAccessible() {
        val model = AppModel(app)
        val b = sampleBridge()
        val client = sampleClient(b)
        val notify = NotifyController(b.id, StubLink(), StubTokens(), StubPushStore(), "Phone")
        val secrets = SecretsController(b.id, StubLink(), StubSigner(), StubSecretStore())
        val start = StartWhere(listOf(client), { emptySet() }, {})

        renderAndAudit("GroveHome") {
            GroveHome(client, notify, secrets, onOpenPane = {}, hiddenGroves = emptySet(), model = model, start = start, onBack = {})
        }
        renderAndAudit("StartSheet") {
            StartSheet(client, listOf(client), { emptySet() }, onOpenBridge = {}, onClose = {})
        }
        renderAndAudit("TicketSheet") {
            TicketSheet(client, TicketRow("g1", "github", "demo-app", "GH-12", "GH-12", "Fix layout", "open", emptyList(), ""), "Main", onClose = {})
        }
        // One sheet for every agent: a worktree's, and one for an agent in none.
        renderAndAudit("RowSheet") {
            RowSheet(client, sampleRow(), listOf(samplePane()), groveName = "Main", epicsOn = true, onOpenPane = {}, onEpic = {}, onClose = {})
        }
        renderAndAudit("AgentSheet") {
            AgentSheet("b1", samplePane(), "Desk", onOpenPane = {}, onClose = {})
        }
        renderAndAudit("SwitchAgentDialog") {
            SwitchAgentDialog("GH-12-FixThing", "claude", onNo = {}, onYes = { _, _ -> })
        }
        renderAndAudit("TextPrompt") {
            TextPrompt("Nudge on #42", "Please check", "Post comment", "Mentions @owner", onDone = {}, onClose = {})
        }
        renderAndAudit("WorktreeRow") {
            GroupCard {
                WorktreeRow(sampleRow(), listOf(samplePane()), nested = false, mark = null, markName = null, epic = null, onOpenPane = {}, onSheet = {})
            }
        }
    }

    @Test fun aListsHeaderAndRowsAreAccessible() {
        val info = HeaderInfo("Grove", "Desk", false, {}, tools = { ToolButton("Settings", {}) { Icon(IconKind.Gear, OnBg) } })
        for (query in listOf("", "find")) renderAndAudit("ListHeader '$query'") {
            Column {
                ListHeader(info, query, {}, "Search worktrees…", listOf(FilterSet(listOf("" to "All machines", "b1" to "Desk"), "b1") {}, FilterSet(BOARD_FILTERS, "all") {}))
                GroupCard {
                    WorktreeRow(sampleRow().copy(epic = "GH-10"), listOf(samplePane()), nested = false, mark = null, markName = null, epic = {}, onOpenPane = {}, onSheet = {})
                    RowDivider()
                    PaneCard(listOf(samplePane()), "b1", onOpen = {})
                }
            }
        }
    }

    @Test fun aSheetTooTallForTheScreenStopsBelowItsTop() {
        var tall = 0
        var short = 0
        compose.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.requiredSize(100.dp, 400.dp)) {
                Column(androidx.compose.ui.Modifier.belowTop { 50 }.onSizeChanged { tall = it.height }) { androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(900.dp)) }
                Column(androidx.compose.ui.Modifier.belowTop { 50 }.onSizeChanged { short = it.height }) { androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(30.dp)) }
            }
        }
        compose.waitForIdle()
        with(compose.density) {
            assertEquals(400.dp.roundToPx() - 50, tall)
            assertEquals(30.dp.roundToPx(), short)
        }
    }

    @Test fun chatAndTerminalScreensAreAccessible() {
        val b = sampleBridge()
        val client = sampleClient(b)
        val pane = samplePane()
        val secrets = SecretsController(b.id, StubLink(), StubSigner(), StubSecretStore())

        renderAndAudit("ChatScreen") {
            ChatScreen(client, pane, onTerminal = {}, onMore = {}, secrets = secrets, worktree = "demo-app/GH-12-FixThing", onBack = {})
        }
        renderAndAudit("ChatControls-UploadsAndPrompt", ticks = true) {
            Column {
                AttachmentChip(Attachment(1, "photo.png", state = Attachment.State.Uploading), onRemove = {})
                UploadCard(
                    Attachment(2, "archive.tar.gz", Attachment.State.Uploading),
                    UploadView("k1", "b1", "p1", "archive.tar.gz", "", UploadPhase.Sending, 512, 1024, 128),
                    onPause = {}, onResume = {}, onMobile = {}, onPick = {}, onCancel = {},
                )
                UploadCard(
                    Attachment(3, "build.zip", Attachment.State.Uploading),
                    UploadView("k2", "b1", "p1", "build.zip", "", UploadPhase.Finishing, 1024, 1024),
                    onPause = {}, onResume = {}, onMobile = {}, onPick = {}, onCancel = {},
                )
                PromptCard(ScreenPrompt("Choose option", emptyList(), 0), onChoose = {}, onKeys = {})
                Composer("draft", {}, "Message", canSend = true, onAttach = {}, onSend = {}, working = false)
                Composer("", {}, "Message", canSend = false, onAttach = {}, onSend = {}, working = true, onStop = {})
            }
        }
        renderAndAudit("UsageSheet") {
            UsageSheet(ChatMeta("claude-sonnet-4-5", 250_000, ChatTotals(4, 10_000, 2_000, 5_000, 1_000)), onCompact = {}, onOpenUsage = {}, onClose = {})
        }
        renderAndAudit("PaneScreen-Direct") {
            PaneScreen(client, pane, testScope, InputMode.Direct, onMode = {}, enterAfter = true, onEnterAfter = {}, onChat = {}, onMore = {}, onBack = {})
        }
        renderAndAudit("PaneScreen-Composed") {
            PaneScreen(client, pane, testScope, InputMode.Composed, onMode = {}, enterAfter = false, onEnterAfter = {}, onChat = {}, onMore = {}, onBack = {})
        }
    }

    @Test fun settingsUsageEpicAndUpdatesAreAccessible() {
        val model = AppModel(app)
        val b = sampleBridge()
        val client = sampleClient(b)
        val notify = NotifyController(b.id, StubLink(), StubTokens(), StubPushStore(), "Phone")
        val secrets = SecretsController(b.id, StubLink(), StubSigner(), StubSecretStore())

        renderAndAudit("SettingsScreen") {
            SettingsScreen(model, embedded = false, onRepos = {}, notify = notify, online = false, onBack = {})
        }
        renderAndAudit("SettingsScreen-Notifications") {
            SettingsScreen(model, embedded = false, notify = notify, online = false, startOn = NOTIFICATIONS, onBack = {})
        }
        renderAndAudit("NotifyToggleRow") {
            ToggleRow("With the app closed", checked = true, enabled = true, onChange = {})
        }
        renderAndAudit("SecretsSettings") {
            SecretsSettings("Desk", secrets)
        }
        renderAndAudit("UsageScreen", ticks = true) {
            UsageScreen(model, UsageFocus(), onBack = {})
        }
        renderAndAudit("EpicScreen-AddStep") {
            AddStepDialog("GH-10", "Main", onClose = {}, onAdd = {})
        }
        renderAndAudit("SendProgressRow") {
            Column {
                SendProgressRow(SendProgress("Sealing", 0.45f, true), onCancel = {})
                SendProgressRow(SendProgress("Uploading", null, false), onCancel = {})
            }
        }
        val rel = ReleaseInfo("v0.6.4", "0.6.4", "edge", true, "", "https://example.test/tag", "app.apk", "https://example.test/app.apk", "https://example.test/api/app.apk", 1024L)
        val updaterDeterminate = AppUpdateController(
            "0.6.3", "edge", "example/repo", app.cacheDir, testScope,
            object : UpdateTransport {
                override fun getText(url: String, headers: Map<String, String>) = HttpTextResult(404, "")
                override fun downloadFile(url: String, headers: Map<String, String>, target: java.io.File, onProgress: (Long, Long) -> Unit) = HttpDownloadResult(false, 404)
            },
            bridgeUrlsProvider = { emptyList() },
        ).also {
            @Suppress("UNCHECKED_CAST")
            val field = AppUpdateController::class.java.getDeclaredField("stateFlow").apply { isAccessible = true }
            (field.get(it) as MutableStateFlow<UpdateState>).value = UpdateState.Downloading(rel, 512L, 1024L)
        }
        renderAndAudit("AppUpdateBanner-Downloading") {
            AppUpdateBanner(updaterDeterminate)
        }
    }

    @Test fun secretCardsAndVaultScreensAreAccessible() {
        val b = sampleBridge()
        val secrets = SecretsController(b.id, StubLink(), StubSigner(), StubSecretStore())
        val req = PendingSecret(
            id = "sec-1",
            ref = "op://Vault/Item/token",
            reason = "Deploy preview",
            nonce = "n1",
            expires = System.currentTimeMillis() + 60_000L,
            machine = "desk",
            worktree = "demo-app/GH-12-FixThing",
            agent = "claude",
            command = "deploy",
            kind = "input",
            name = "API_TOKEN",
            label = "API token",
            pubkey = "pk",
            fingerprint = "ab:cd:ef",
        )
        @Suppress("UNCHECKED_CAST")
        val secStateField = SecretsController::class.java.getDeclaredField("state").apply { isAccessible = true }
        (secStateField.get(secrets) as MutableStateFlow<SecretsUi>).value = SecretsUi(
            supported = true,
            registered = true,
            pending = listOf(req),
        )
        renderAndAudit("SecretCards-Input", ticks = true) {
            SecretCards(secrets)
        }

        val vault = VaultController(b.id, StubLink(), StubSigner(), StubVaultKeyHolder(), StubSecretStore())
        renderAndAudit("VaultAdd") {
            VaultAdd(vault, VaultUi(available = true, installed = true, setup = true, hasKey = true), listOf("EXISTING_KEY"), onDone = {})
        }
        renderAndAudit("VaultDetail") {
            VaultDetail("API_TOKEN", vault, VaultUi(available = true, installed = true, setup = true, hasKey = true, reveal = true), vaultOffers(VaultUi(available = true, installed = true, setup = true, hasKey = true, reveal = true)), onGone = {})
        }
    }

    @Test fun feedbackScreensAreAccessible() {
        val png = java.io.ByteArrayOutputStream().also { android.graphics.Bitmap.createBitmap(8, 16, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val draft = FeedbackDraft(text = "The list is cut off", pictures = listOf("a.png"))
        val ready = FeedbackStatus(true, true, login = "octo-dev", footer = "Sent with grove feedback.")
        val facts = FeedbackFacts("9.9.9", "abc1234", "15", "Example Phone")
        @Composable fun page(ui: FeedbackUi, preview: Boolean) = FeedbackContent(
            ui, facts, "", listOf("b1" to "Desk", "b2" to "Laptop"), "b1", {}, { png }, {}, { _, _ -> }, {}, {}, {}, {}, {}, {}, startInPreview = preview,
        )
        renderAndAudit("Feedback-Write") { page(FeedbackUi(draft, status = ready), false) }
        renderAndAudit("Feedback-Preview") { androidx.compose.runtime.key("preview") { page(FeedbackUi(draft, status = ready, offerTextOnly = true), true) } }
        renderAndAudit("Feedback-Sending", ticks = true) { androidx.compose.runtime.key("sending") { page(FeedbackUi(draft, status = ready, sending = true), true) } }
        renderAndAudit("Feedback-Filed") { page(FeedbackUi(filed = FeedbackSent.Filed("https://example.test/issues/1")), false) }
        renderAndAudit("MarkUp") { MarkUp(1, png, onDone = {}) }
    }

    @Test fun secureFieldExposesLabelAndNeverExposesSecretText() {
        val secretValue = "example-secret-token-99"
        var visible by mutableStateOf(false)
        compose.setContent {
            GroveTheme {
                SecureField(
                    value = secretValue,
                    onChange = {},
                    visible = visible,
                    placeholder = "Type or paste the value",
                    label = "API token",
                )
            }
        }
        for (v in listOf(false, true)) {
            visible = v
            compose.waitForIdle()
            val editTexts = collectEditTexts(compose.activity.window.decorView)
            assertEquals("Expected one EditText for visible=$v", 1, editTexts.size)
            val info = editTexts.single().createAccessibilityNodeInfo()
            assertTrue("Expected isPassword=true for visible=$v", info.isPassword)
            assertEquals("API token", info.contentDescription?.toString())
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                assertEquals("API token", info.hintText?.toString())
            }
            val exposed = info.text?.toString().orEmpty()
            assertFalse("Secret value leaked to accessibility for visible=$v", exposed.contains(secretValue))
            assertEquals("\u2022".repeat(secretValue.length), exposed)
        }
    }
}
