package com.jjrpf.grovemobile.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// grove's shared pins, names and order by use (#107), against a fake bridge that answers in the
// protocol's shape. Made-up data throughout.
class PinsTest {
    private fun row(id: String, state: String = "active", needsYou: Boolean = false, kept: Kept? = Kept(), grove: String = "g", branch: String = "", base: String = "", epicBranch: Boolean = false) =
        Row(id, grove, "demo", "quick-$id", "quick", state, "", "", "", needsYou, id, null, branch = branch, base = base, epicBranch = epicBranch, kept = kept)
    private fun used(use: Double, pinned: Boolean = false, name: String = "") = Kept(name, pinned, use)
    private fun pane(id: String, ws: String, agent: String = "claude", status: String = "idle", session: String = "") =
        Pane(id, ws, ws, id, agent, status, "/work/demo", sessionId = session)

    /** A page's lists as ids, in the order drawn. */
    private fun drawn(rows: List<Row>, order: PageOrder, book: AgentBook = AgentBook(), panes: List<Pane> = emptyList(), moved: Map<String, Int> = emptyMap(), settled: Boolean = true): List<Pair<String, List<String>>> {
        val l = boardList("b1", rows, panes, book, "all", "", Sorting(order, true, moved, settled))
        return listOf("pinned" to l.pinned.map { it.id }).filter { it.second.isNotEmpty() } + l.groups.map { g -> g.first to g.second.map { it.id } }
    }

    @Test fun `pinned, needs you, the rest by use with active and in review as one, then the finished`() {
        val rows = listOf(
            row("done", "done", kept = used(9.0)), row("parked", "parked"), row("quiet"), row("review", "in review", kept = used(5.0)),
            row("busy", kept = used(3.0)), row("asks", needsYou = true), row("pin", kept = used(1.0, pinned = true)), row("older", "done", kept = used(10.0)),
        )
        assertEquals(
            listOf("pinned" to listOf("pin"), "needs" to listOf("asks"), "active" to listOf("review", "busy", "quiet"), "parked" to listOf("parked"), "done" to listOf("older", "done")),
            drawn(rows, PageOrder()),
        )
    }

    @Test fun `ties keep the order the page has without use`() {
        val rows = listOf(row("r1", "in review"), row("a1"), row("r2", "in review"), row("a2"))
        assertEquals(listOf("active" to listOf("a1", "a2", "r1", "r2")), drawn(rows, PageOrder()))
    }

    @Test fun `without grove's pins the page is as before`() {
        val rows = listOf(row("r", "in review", kept = null), row("a", kept = null))
        assertFalse(usesSharedOrder("b1", rows, emptyList(), AgentBook()))
        val l = boardList("b1", rows, emptyList(), AgentBook(), "all", "")
        assertEquals(listOf("active", "in review"), l.groups.map { it.first })
    }

    @Test fun `rows stay where they were put until the page takes its order again`() {
        val order = PageOrder()
        drawn(listOf(row("a", kept = used(5.0)), row("b", kept = used(1.0))), order)
        // Used, parked and pinned elsewhere since: drawn where they were.
        val later = listOf(row("a", "parked", kept = used(5.0)), row("b", kept = used(9.0, pinned = true)))
        assertEquals(listOf("active" to listOf("a", "b")), drawn(later, order))
        assertEquals(listOf("pinned" to listOf("b"), "parked" to listOf("a")), drawn(later, PageOrder()))
    }

    @Test fun `a new row and one that starts to need you show at once`() {
        val order = PageOrder()
        drawn(listOf(row("a", kept = used(5.0)), row("b", kept = used(1.0))), order)
        val later = listOf(row("a", kept = used(5.0)), row("b", needsYou = true, kept = used(1.0)), row("new", kept = used(3.0)))
        assertEquals(listOf("needs" to listOf("b"), "active" to listOf("a", "new")), drawn(later, order))
        // It stays there once it no longer needs you.
        assertEquals(listOf("needs" to listOf("b"), "active" to listOf("a")), drawn(listOf(row("a", kept = used(5.0)), row("b", kept = used(1.0))), order))
    }

    @Test fun `this phone's own pin moves the row at once`() {
        val order = PageOrder()
        drawn(listOf(row("a", kept = used(5.0)), row("b", kept = used(1.0))), order)
        val later = listOf(row("a", kept = used(5.0)), row("b", kept = used(1.0, pinned = true)))
        assertEquals(listOf("pinned" to listOf("b"), "active" to listOf("a")), drawn(later, order, moved = mapOf("b1|w:g/demo/quick-b" to 1)))
    }

    @Test fun `nothing is held before the board is read in full`() {
        val order = PageOrder()
        drawn(listOf(row("a"), row("b")), order, settled = false)
        assertEquals(listOf("active" to listOf("b"), "done" to listOf("a")), drawn(listOf(row("a", "done"), row("b")), order))
    }

    @Test fun `an epic's steps stay under their branch`() {
        val rows = listOf(row("x", kept = used(2.0)), row("e", epicBranch = true, branch = "epic/x", kept = used(1.0)), row("s", base = "epic/x", kept = used(9.0)))
        assertEquals(listOf("active" to listOf("x", "e", "s")), drawn(rows, PageOrder()))
    }

    @Test fun `a worktree grove has pinned is listed with no agent open, under its given name`() {
        val r = row("a", kept = used(0.0, pinned = true, name = "Login page"))
        assertEquals(listOf("pinned" to listOf("a")), drawn(listOf(r), PageOrder()))
        assertEquals("Login page", worktreeName("b1", emptyList(), AgentBook(), r))
        assertEquals(listOf("a"), boardList("b1", listOf(r), emptyList(), AgentBook(), "all", "login").pinned.map { it.id })
        assertEquals(listOf(SheetItemKind.Rename, SheetItemKind.Unpin), sheetItems("b1", r, emptyList(), AgentBook()).map { it.kind }.takeLast(2))
    }

    @Test fun `what grove says wins over the phone's own`() {
        val p = pane("p1", "a")
        val mine = AgentBook().withName("b1", p, "Old name").withPin("b1", p, true)
        val book = mine.copy(shared = sharedKept("b1", listOf(row("a", kept = Kept())), listOf(p), emptyMap()))
        assertNull(book.nameOf("b1", p))
        assertFalse(book.pinned("b1", p))
        // A grove older than grove pins leaves the phone's own.
        val older = mine.copy(shared = sharedKept("b1", listOf(row("a", kept = null)), listOf(p), emptyMap()))
        assertEquals("Old name", older.nameOf("b1", p))
        assertTrue(older.pinned("b1", p))
    }

    @Test fun `two groups of machines are ordered by use together`() {
        val desk = Bridge("b1", "Desk", "https://desk.example.ts.net")
        val box = Bridge("b2", "Box", "https://box.example.ts.net")
        fun board(vararg rows: Row) = GroveState(emptyList(), rows.toList(), emptyList(), emptyList(), "")
        val members = listOf(
            Member(desk, Conn.Online, board(row("a", kept = used(1.0)), row("e", epicBranch = true, branch = "epic/x", kept = used(2.0)), row("s", base = "epic/x")), emptyList()),
            Member(box, Conn.Online, board(row("b", "in review", kept = used(5.0))), emptyList()),
        )
        val l = GroupBoard.list(members, AgentBook(), "all", "", Sorting(PageOrder(), true))
        assertEquals(listOf("active"), l.groups.map { it.first })
        assertEquals(listOf("b", "e", "s", "a"), l.groups.single().second.map { it.item.id })
    }

    @Test fun `a pin counted on one machine leaves the other's row of the same key in place`() {
        val desk = Bridge("b1", "Desk", "https://desk.example.ts.net")
        val box = Bridge("b2", "Box", "https://box.example.ts.net")
        fun members(pinned: Boolean): List<Member> {
            val board = GroveState(emptyList(), listOf(row("a", kept = used(5.0)), row("b", kept = used(1.0, pinned = pinned))), emptyList(), emptyList(), "")
            return listOf(Member(desk, Conn.Online, board, emptyList()), Member(box, Conn.Online, board, emptyList()))
        }
        val order = PageOrder()
        GroupBoard.list(members(false), AgentBook(), "all", "", Sorting(order, true))
        val moved = mapOf(movedKey("b1", "w:g/demo/quick-b") to 1)
        val l = GroupBoard.list(members(true), AgentBook(), "all", "", Sorting(order, true, moved))
        assertEquals(listOf("b1" to "b"), l.pinned.map { it.bridge.id to it.item.id })
        assertEquals(listOf("b1" to "a", "b2" to "a", "b2" to "b"), l.groups.single().second.map { it.bridge.id to it.item.id })
    }

    @Test fun `a linked group holds nothing while its page waits for grove`() {
        val desk = Bridge("b1", "Desk", "https://desk.example.ts.net")
        fun members(a: Double) = listOf(Member(desk, Conn.Online, GroveState(emptyList(), listOf(row("a", kept = used(a)), row("b", kept = used(2.0))), emptyList(), emptyList(), ""), emptyList()))
        val order = PageOrder()
        GroupBoard.list(members(1.0), AgentBook(), "all", "", Sorting(order, true, settled = false))
        val l = GroupBoard.list(members(3.0), AgentBook(), "all", "", Sorting(order, true))
        assertEquals(listOf("a", "b"), l.groups.single().second.map { it.item.id })
    }

    @Test fun `agents in no worktree hold nothing while a page waits for grove`() {
        val p1 = pane("p1", "w1")
        val p2 = pane("p2", "w2")
        fun book(u1: Double) = AgentBook(shared = mapOf("b1|p1" to used(u1), "b1|p2" to used(2.0)))
        val order = PageOrder()
        boardList("b1", emptyList(), listOf(p1, p2), book(1.0), "all", "", Sorting(order, true, settled = false))
        val l = boardList("b1", emptyList(), listOf(p1, p2), book(3.0), "all", "", Sorting(order, true))
        assertEquals(listOf("p1", "p2"), l.agents.map { it.id })
    }

    @Test fun `a wait ends once every answer asked for has come`() = runBlocking {
        val pins = MutableStateFlow(3)
        val boards = MutableStateFlow(7)
        val asked = listOf(Awaited(pins), Awaited(boards))
        var done = false
        val wait = launch { awaitAll(asked, 60_000); done = true }
        yield()
        pins.value++
        yield()
        assertFalse(done)
        boards.value++
        wait.join()
        assertTrue(done)
    }

    @Test fun `a wait ends at its limit when an answer never comes`() = runBlocking {
        awaitAll(listOf(Awaited(MutableStateFlow(0))), 10)
    }

    // ---- The bridge ----

    private val sent = ArrayList<JSONObject>()
    private var rows = listOf(row("a"))
    private val refused = ArrayList<String>()
    private var n = 0
    private var online = true
    private val controller = PinsController("b1", { if (online) sent.add(JSONObject(it)); online }, { "${++n}" }, patch = { f -> rows = rows.map(f) }, fail = { refused.add(it) })

    private fun answer(ok: Boolean, id: String, agent: String = "", error: String = "") =
        controller.onMessage("""{"t":"pins.result","id":"$id","ok":$ok,"error":"$error"$agent}""")
    private fun ofType(t: String) = sent.filter { it.getString("t") == t }

    private fun connect(vararg extensions: String, panes: List<Pane> = listOf(pane("p1", "a", session = "s1"))) {
        controller.connected()
        controller.extensions(extensions.toSet())
        controller.session(panes)
    }

    @Test fun `a bridge without the extension is sent nothing`() {
        controller.opened("p1")
        connect("mobile")
        controller.opened("p1")
        assertTrue(sent.isEmpty())
    }

    @Test fun `what the phone had is sent once, and again only if it wasn't taken`() {
        val p = pane("p1", "a", session = "s1")
        val book = AgentBook().withName("b1", p, "Login page").withPin("b1", p, true)
            .withName("b1", pane("p9", "z", session = "s9"), "Gone").withName("b2", pane("p1", "a"), "Other bridge")
        var done = false
        controller.local = { book }
        controller.imported = { done }
        controller.onImported = { done = true }
        connect(Pins.EXTENSION, panes = listOf(p))
        val first = ofType("pins.import").single()
        val items = first.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals(listOf("p1", "s1", "Login page", "true"), listOf("pane", "session", "name", "pinned").map { items.getJSONObject(0).get(it).toString() })
        assertEquals("s9", items.getJSONObject(1).getString("session"))
        assertFalse(items.getJSONObject(1).has("pane"))
        controller.session(listOf(p))
        assertEquals(1, ofType("pins.import").size)

        answer(false, first.getString("id"), error = "This grove is older than grove pins: update grove.")
        assertFalse(done)
        assertTrue(refused.isEmpty())
        // Not again with the next session message: only with the next connection.
        controller.session(listOf(p))
        assertEquals(1, ofType("pins.import").size)
        connect(Pins.EXTENSION, panes = listOf(p))
        answer(true, ofType("pins.import").last().getString("id"))
        assertTrue(done)
        connect(Pins.EXTENSION, panes = listOf(p))
        assertEquals(2, ofType("pins.import").size)
    }

    @Test fun `an opening is sent once, after the bridge has said what it runs`() {
        controller.connected()
        controller.opened("p1")
        assertTrue(sent.isEmpty())
        controller.extensions(setOf(Pins.EXTENSION))
        controller.session(listOf(pane("p1", "a")))
        connect(Pins.EXTENSION)
        assertEquals(listOf("p1"), ofType("pins.open").map { it.getString("pane") })
    }

    @Test fun `grove's answers reach the rows, and a refusal is shown in its words`() {
        connect(Pins.EXTENSION)
        val get = ofType("pins.get").single().getString("id")
        controller.onMessage("""{"t":"pins","id":"$get","agents":[{"grove":"g","pane":"p1","repo":"demo","folder":"quick-a","name":"Login page","pinned":false,"use":12.5}],"errors":[]}""")
        assertEquals(Kept("Login page", false, 12.5), rows.single().kept)
        assertEquals(Kept("Login page", false, 12.5), controller.agents.value.getValue("p1").kept)

        assertTrue(controller.pin(PinTarget.of(rows.single()), true))
        val pin = ofType("pins.pin").single()
        assertEquals("quick-a", pin.getString("folder"))
        assertFalse(rows.single().kept!!.pinned)
        answer(true, pin.getString("id"), ""","agent":{"grove":"g","repo":"demo","folder":"quick-a","name":"Login page","pinned":true,"use":12.5}""")
        assertTrue(rows.single().kept!!.pinned)
        assertTrue(controller.agents.value.getValue("p1").kept.pinned)
        assertEquals(mapOf("w:g/demo/quick-a" to 1), controller.moved.value)

        controller.name(PinTarget.OfPane("p1"), "X")
        answer(false, ofType("pins.name").single().getString("id"), error = "no such pane")
        assertEquals(listOf("no such pane"), refused)
    }

    @Test fun `a rename goes to grove where it keeps the agent, and nowhere when it can't be sent`() {
        connect(Pins.EXTENSION)
        val p = pane("p1", "a")
        var local = AgentBook()
        val shared = local.copy(shared = mapOf("b1|p1" to Kept()))
        val naming = AgentNaming(shared, { local = it(local) }) { controller }
        naming.rename("b1", null, p, "Login page")
        assertEquals("Login page", ofType("pins.name").single().getString("name"))
        assertEquals("Login page", local.nameOf("b1", p))
        online = false
        naming.rename("b1", null, p, "Other")
        assertEquals("Login page", local.nameOf("b1", p))
    }

    @Test fun `a row's pin, name and use are read where grove sends them`() {
        assertNull(Pins.keptOf(JSONObject("""{"id":"r"}""")))
        assertEquals(Kept("", true, 3.5), Pins.keptOf(JSONObject("""{"pinned":true,"name":"","use":3.5}""")))
        val msg = parseMessage("""{"t":"grove","groves":[],"board":{"remote":false,"rows":[{"id":"r","pinned":false,"name":"N","use":2}]}}""") as Msg.Grove
        assertEquals(Kept("N", false, 2.0), msg.state.rows.single().kept)
        assertFalse(msg.state.remote)
    }
}
