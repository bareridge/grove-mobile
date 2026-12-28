package com.jjrpf.grovemobile.app

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot mode (GH-108) over the main screens, filled with private text. None of it may be in the
 * semantics, and none in the picture: a screen drawn with one set of names must be the same pixels
 * as with another set of the same shape, which it can only be if no name is drawn.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShotUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    @After fun off() { Shots.end() }

    /** The private names on the screens; [shift] gives other letters and digits in the same places. */
    private class Private(private val shift: Int) {
        private fun s(text: String) = text.map {
            when (it) {
                in 'a'..'z' -> 'a' + (it - 'a' + shift) % 26
                in 'A'..'Z' -> 'A' + (it - 'A' + shift) % 26
                in '1'..'9' -> '1' + (it - '1' + shift) % 9
                else -> it
            }
        }.joinToString("")
        val bridge = s("Quillon")
        val repo = s("vantablack-api")
        val folder = s("GH-41-SecretMerger")
        val summary = s("Acquire Brontide quietly")
        val session = s("Draft the layoff memo")
        val path = s("/home/mortimer/brontide")
        val chat = s("The password hint is heliotrope")
        val all = listOf(bridge, repo, folder, summary, session, path, chat)
        /** Words to look for, so a part of a name counts too. */
        val words = all.flatMap { it.split(' ', '-', '/') }.filter { it.length >= 5 }
    }

    private fun client(p: Private): BridgeClient {
        val c = BridgeClient(Bridge("b1", p.bridge, "https://desk.example.ts.net"), OkHttpClient(), scope)
        set(c, "sessionFlow", SessionView(true, "", listOf(pane(p))))
        set(c, "groveFlow", GroveState(listOf(GroveInfo("g1", "Main", "", "", true)), listOf(row(p)), emptyList(), emptyList(), ""))
        return c
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> set(target: Any, field: String, value: T) {
        val f = target.javaClass.getDeclaredField(field).apply { isAccessible = true }
        (f.get(target) as MutableStateFlow<T>).value = value
    }

    private fun row(p: Private) = Row(
        id = "g1\u0000r1", grove = "g1", repo = p.repo, folder = p.folder, kind = "ticket", state = "active", summary = p.summary,
        ticket = "GH-12", agent = "claude", needsYou = false, workspace = "ws1", pr = PrInfo(42, "OPEN", "", 0, p.summary, "https://example.test/pr/42"),
    )

    private fun pane(p: Private) = Pane(
        id = "p1", workspaceId = "ws1", workspace = p.folder, name = "claude", agent = "claude", status = "idle", cwd = p.path,
        grove = "g1", chat = true, title = p.session,
    )

    private class StubLink : Link {
        override suspend fun call(type: String, fields: JSONObject) = Msg.Ok(1, false)
    }

    private class StubSigner : SecretSigner {
        override val supported = true
        override val why = ""
        override fun publicKey() = ByteArray(32) { 1 }
        override suspend fun sign(text: String) = ByteArray(64) { 2 }
        override fun delete() {}
    }

    private class StubStore : SecretStore {
        override fun deviceId(bridge: String): String? = null
        override fun setDeviceId(bridge: String, id: String?) {}
        override fun history(bridge: String): List<SecretEntry> = emptyList()
        override fun setHistory(bridge: String, list: List<SecretEntry>) {}
    }

    private class StubPush : PushStore {
        override fun enabled(): Set<String> = emptySet()
        override fun setEnabled(bridge: String, on: Boolean) {}
        override fun lastSeen(bridge: String): Long = 0L
        override fun setLastSeen(bridge: String, at: Long) {}
        override fun subId(bridge: String): String? = null
        override fun setSubId(bridge: String, id: String?) {}
    }

    private class StubTokens : Tokens {
        override val supported = true
        override suspend fun token() = "tok-1"
    }

    private val screens: Map<String, @Composable (Private, BridgeClient) -> Unit> = mapOf(
        "Grove" to { _, c ->
            val notify = NotifyController("b1", StubLink(), StubTokens(), StubPush(), "Phone")
            val secrets = SecretsController("b1", StubLink(), StubSigner(), StubStore())
            GroveHome(c, notify, secrets, onOpenPane = {}, hiddenGroves = emptySet(), model = AppModel(app), start = StartWhere(listOf(c), { emptySet() }, {}), onBack = {})
        },
        "RowSheet" to { p, c -> RowSheet(c, row(p), listOf(pane(p)), groveName = "Main", epicsOn = true, onOpenPane = {}, onEpic = {}, onClose = {}) },
        "AgentSheet" to { p, _ -> AgentSheet("b1", pane(p), p.bridge, onOpenPane = {}, onClose = {}) },
        "Terminal" to { p, c -> PaneScreen(c, pane(p), scope, InputMode.Composed, onMode = {}, enterAfter = false, onEnterAfter = {}, onChat = {}, onMore = {}, onBack = {}) },
        "Chat" to { p, c ->
            val secrets = SecretsController("b1", StubLink(), StubSigner(), StubStore())
            ChatScreen(c, pane(p), onTerminal = {}, onMore = {}, secrets = secrets, worktree = "${p.repo}/${p.folder}", onBack = {})
        },
        "Text" to { p, _ ->
            Column {
                Markdown("# ${p.summary}\n\n${p.chat} [${p.repo}](https://example.test/${p.repo})\n\n```\n${p.path}\n```\n\n| ${p.repo} |\n|---|\n| ${p.folder} |")
                SheetField(p.repo, p.folder, {}, placeholder = p.path)
                OutlinedTextField(p.session, {}, label = { Text(p.repo) }, modifier = Modifier.semantics { contentDescription = p.folder; stateDescription = p.path })
                Text(p.chat, Modifier.clickable(onClickLabel = "${p.repo}") {})
                Avatar(p.repo)
                MachineSquare(MarkStyle(p.bridge.take(1), 0xFF5FB3F9), p.bridge)
                ToolButton(p.bridge, {}) { Icon(IconKind.Gear, OnBg) }
                FloatingTabBar(listOf(TabSpec("a", p.repo, IconKind.Leaf), TabSpec("b", own("Usage"), IconKind.Usage)), "a", {})
            }
        },
    )

    private var names by mutableStateOf(Private(0))
    private var screen by mutableStateOf("Text")
    private var draw by mutableStateOf(0)

    private fun start() {
        Shots.end() // before anything is composed, as the activity does
        compose.mainClock.autoAdvance = false // spinners never settle
        compose.setContent {
            GroveTheme {
                key(draw) {
                    val c = remember { client(names) }
                    screens.getValue(screen).invoke(names, c)
                }
            }
        }
    }

    private fun show(name: String, p: Private) {
        screen = name
        names = p
        draw++
        settle()
    }

    /** With the test's clock held, a change is only heard once the main looper has passed it on; a sheet then slides in. */
    private fun settle() {
        repeat(40) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(50)
        }
    }

    /** What a screen reader could be told, from every window. */
    private fun heard(): String {
        val out = StringBuilder()
        fun walk(n: SemanticsNode) {
            val c = n.config
            c.getOrNull(SemanticsProperties.Text)?.forEach { out.appendLine(it.text); it.getStringAnnotations(0, it.length).forEach { a -> out.appendLine(a.item) } }
            c.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out.appendLine(it) }
            c.getOrNull(SemanticsProperties.StateDescription)?.let { out.appendLine(it) }
            c.getOrNull(SemanticsProperties.EditableText)?.let { out.appendLine(it.text) }
            c.getOrNull(SemanticsProperties.PaneTitle)?.let { out.appendLine(it) }
            c.getOrNull(SemanticsActions.OnClick)?.label?.let { out.appendLine(it) }
            c.getOrNull(SemanticsActions.OnLongClick)?.label?.let { out.appendLine(it) }
            n.children.forEach(::walk)
        }
        compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach(::walk)
        return out.toString()
    }

    /** The picture the app's own camera takes. */
    private fun picture(): Bitmap {
        var out: Bitmap? = null
        var done = false
        compose.runOnUiThread { scope.launch { out = ShotCamera(compose.activity, { 0 }, {}).picture(); done = true } }
        var turns = 0
        while (!done && turns++ < 100) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeByFrame()
        }
        return checkNotNull(out) { "no picture was taken" }
    }

    private fun drawn(b: Bitmap): Boolean {
        val first = b.getPixel(0, 0)
        return (0 until b.width step 3).any { x -> (0 until b.height step 3).any { y -> b.getPixel(x, y) != first } }
    }

    @Test fun nothingPrivateIsDrawnOrSaidInScreenshotMode() {
        start()
        val a = Private(0)
        val b = Private(3)
        for (name in screens.keys) {
            Shots.start()
            show(name, a)
            val said = heard()
            for (word in a.words) assertFalse("$name says '$word':\n$said", said.contains(word, ignoreCase = true))
            val first = picture()
            assertTrue("$name: nothing was drawn, so nothing was checked", drawn(first))
            show(name, b)
            assertTrue("$name: the picture changes with the private text, so some of it is drawn", first.sameAs(picture()))
        }
    }

    /** The check above means something: with the mode off the same screens do differ, and do say the names. */
    @Test fun withTheModeOffTheSameScreensShowTheirNames() {
        start()
        val a = Private(0)
        show("Text", a)
        assertTrue(heard().contains(a.repo))
        assertTrue(drawn(picture()))
        val first = picture()
        show("Text", Private(3))
        assertFalse(first.sameAs(picture()))
    }

    /** A screen already open changes when the mode starts, names for a screen reader too. */
    @Test fun anOpenScreenIsMaskedAsTheModeStarts() {
        start()
        val a = Private(0)
        show("Text", a)
        compose.runOnUiThread { Shots.start() }
        settle()
        val said = heard()
        for (word in a.words) assertFalse("still says '$word':\n$said", said.contains(word, ignoreCase = true))
        assertTrue(said.contains("Usage"))
    }
}
