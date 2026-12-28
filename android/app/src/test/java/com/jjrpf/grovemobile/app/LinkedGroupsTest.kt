package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Linked groups (#61): the saved list, and a group's page drawn from its members' boards.
// The same rules and words as web/bridges.js. Made-up machines and rows throughout.
class LinkedGroupsTest {
    private val desk = Bridge("b1", "Desk", "https://desk.example.ts.net")
    private val box = Bridge("b2", "Box", "https://box.example.ts.net")
    private val lab = Bridge("b3", "Lab", "https://lab.example.ts.net")
    private val bridges = listOf(desk, box, lab)
    private var n = 0
    private val newId = { "g${n++}" }

    private fun row(id: String, state: String = "", needsYou: Boolean = false, workspace: String? = null, grove: String = "local") =
        Row(id, grove, "demo", "quick-$id", "quick", state, "", "", "", needsYou, workspace, null)
    private fun pane(id: String, ws: String, agent: String = "claude", status: String = "idle") = Pane(id, ws, ws, id, agent, status, "/tmp")
    private fun board(vararg rows: Row, reviews: List<Review> = emptyList()) =
        GroveState(listOf(GroveInfo("local", "local", "", "", true)), rows.toList(), reviews, emptyList(), "")

    @Test fun `a group is a name and two or more bridges, saved in the list's order`() {
        val (list, problem) = LinkedGroups.save(emptyList(), bridges, null, "  Home lab ", listOf("b3", "b2"), newId)
        assertNull(problem)
        assertEquals(listOf(LinkedGroup("g0", "Home lab", listOf("b2", "b3"))), list)
        assertEquals(list, LinkedGroups.decode(LinkedGroups.encode(list), bridges))
    }

    @Test fun `what isn't a group is refused, with why`() {
        assertEquals("Give the group a name.", LinkedGroups.save(emptyList(), bridges, null, " ", listOf("b1", "b2"), newId).second)
        assertEquals("A group needs at least two bridges.", LinkedGroups.save(emptyList(), bridges, null, "One", listOf("b2", "b2"), newId).second)
        assertEquals("A group needs at least two bridges.", LinkedGroups.save(emptyList(), bridges, null, "Ghost", listOf("b2", "nowhere"), newId).second)
        val (list, _) = LinkedGroups.save(emptyList(), bridges, null, "All", listOf("b1", "b2"), newId)
        assertEquals("There is already a group called all.", LinkedGroups.save(list, bridges, null, "all", listOf("b1", "b3"), newId).second)
        assertEquals("That group isn't in the list any more.", LinkedGroups.save(list, bridges, "gone", "X", listOf("b1", "b3"), newId).second)
    }

    @Test fun `a group is renamed, given another bridge, and deleted`() {
        val (one, _) = LinkedGroups.save(emptyList(), bridges, null, "Work", listOf("b1", "b2"), newId)
        val id = one.single().id
        val (two, problem) = LinkedGroups.save(one, bridges, id, "Work + personal", listOf("b1", "b2", "b3"), newId)
        assertNull(problem)
        assertEquals(LinkedGroup(id, "Work + personal", listOf("b1", "b2", "b3")), two.single())
        assertEquals(emptyList<LinkedGroup>(), LinkedGroups.remove(two, id))
    }

    @Test fun `a forgotten bridge leaves its groups, and one left with a single bridge isn't usable`() {
        val groups = listOf(LinkedGroup("p", "Pair", listOf("b2", "b3")), LinkedGroup("t", "Trio", listOf("b1", "b2", "b3")))
        val after = LinkedGroups.withoutBridge(groups, "b3")
        assertEquals(listOf(listOf("b2"), listOf("b1", "b2")), after.map { it.members })
        assertEquals(listOf(false, true), after.map { it.usable })
    }

    @Test fun `odd saved groups are left out, and members not in the list dropped`() {
        val json = """[null, {"id":"a"}, {"id":"b","name":"Ok","members":["b3", 7, "gone", "b2"]}, {"id":"b","name":"Twice","members":[]}]"""
        assertEquals(listOf(LinkedGroup("b", "Ok", listOf("b2", "b3"))), LinkedGroups.decode(json, bridges))
        assertEquals(emptyList<LinkedGroup>(), LinkedGroups.decode("{not json", bridges))
        assertEquals(emptyList<LinkedGroup>(), LinkedGroups.decode(null, bridges))
    }

    @Test fun `a group is selected by a key no bridge id can be`() {
        val g = LinkedGroup("x1", "G", listOf("b1", "b2"))
        assertEquals("x1", LinkedGroups.groupIdOf(LinkedGroups.selectionOf(g)))
        assertNull(LinkedGroups.groupIdOf("b1"))
        assertNull(LinkedGroups.groupIdOf(null))
    }

    @Test fun `a group's page has every member's rows in the page's groups, each with its own bridge`() {
        // Both machines use the same ids, as two bridges do: the bridge keeps them apart.
        val members = listOf(
            Member(desk, Conn.Online, board(row("a"), row("n", needsYou = true)), emptyList()),
            Member(box, Conn.Online, board(row("a"), row("d", state = "done")), emptyList()),
        )
        fun groups(of: List<Member>) = GroupBoard.list(of, AgentBook(), "all", "").groups
        assertEquals(listOf("needs", "active", "done"), groups(members).map { it.first })
        assertEquals(listOf("b1" to "a", "b2" to "a"), groups(members).first { it.first == "active" }.second.map { it.bridge.id to it.item.id })
        assertEquals(listOf("b1"), groups(members).first { it.first == "needs" }.second.map { it.bridge.id })
        assertEquals(listOf("b2" to "a"), groups(GroupBoard.inView(members, "b2")).flatMap { it.second }.filter { it.item.state == "" }.map { it.bridge.id to it.item.id })
    }

    @Test fun `on a group's page a pinned agent's worktree is listed once, on its own machine`() {
        val members = listOf(
            Member(desk, Conn.Online, board(row("a", workspace = "w1")), listOf(pane("w1:p1", "w1"))),
            Member(box, Conn.Online, board(row("a", workspace = "w1")), listOf(pane("w1:p1", "w1"))),
        )
        val book = AgentBook().withPin("b2", members[1].panes[0], true)
        val list = GroupBoard.list(members, book, "all", "")
        assertEquals(listOf("b2" to "a"), list.pinned.map { it.bridge.id to it.item.id })
        assertEquals(listOf("b1" to "a"), list.groups.flatMap { it.second }.map { it.bridge.id to it.item.id })
        assertTrue(list.pinnedPanes.isEmpty() && list.agents.isEmpty())
        assertEquals(listOf("b2"), GroupBoard.list(members, book, "done", "").pinned.map { it.bridge.id })
        assertTrue(GroupBoard.list(members, book, "all", "nothing like it").isEmpty)
    }

    @Test fun `a machine chip narrows the page, and one no longer in the group shows them all`() {
        val members = listOf(Member(desk, Conn.Online, null, emptyList()), Member(box, Conn.Online, null, emptyList()))
        assertEquals(listOf("b2"), GroupBoard.inView(members, "b2").map { it.bridge.id })
        assertEquals(listOf("b1", "b2"), GroupBoard.inView(members, "").map { it.bridge.id })
        assertEquals(listOf("b1", "b2"), GroupBoard.inView(members, "b3").map { it.bridge.id })
    }

    @Test fun `loose panes, reviews and what needs you come from every member`() {
        val members = listOf(
            Member(desk, Conn.Online, board(row("a", needsYou = true, workspace = "w1"), reviews = listOf(Review("local", "demo", 3, "Fix", "sam", "https://example.test/pr/3"))),
                listOf(pane("w1:p1", "w1", status = "blocked"), pane("w2:p1", "w2", status = "blocked"))),
            Member(box, Conn.Online, board(reviews = listOf(Review("local", "demo", 3, "Fix", "sam", "https://example.test/pr/3"))), listOf(pane("w1:p1", "w1"))),
        )
        // Box's w1:p1 is its own pane, not Desk's: no row on Box claims it.
        fun list(book: AgentBook) = GroupBoard.list(members, book, "all", "")
        assertEquals(listOf("b1" to "w2:p1", "b2" to "w1:p1"), list(AgentBook()).agents.map { it.bridge.id to it.item.id })
        // A pinned agent moves out of the loose ones into Pinned.
        val book = AgentBook().withPin("b2", members[1].panes[0], true)
        assertEquals(listOf("b1" to "w2:p1"), list(book).agents.map { it.bridge.id to it.item.id })
        assertEquals(listOf("b2" to "w1:p1"), list(book).pinnedPanes.map { it.bridge.id to it.item.id })
        assertEquals(listOf("b1"), GroupBoard.reviews(members, "").map { it.bridge.id })
        assertEquals(2, GroupBoard.needsYou(members))
    }

    @Test fun `a member that is down is said, and the others keep counting`() {
        val members = listOf(Member(desk, Conn.Online, null, emptyList()), Member(box, Conn.Offline("can't reach it"), null, emptyList()), Member(lab, Conn.Connecting, null, emptyList()))
        assertEquals("1 of 3 online", GroupBoard.health(members))
        assertEquals("", GroupBoard.health(members.take(1)))
        assertEquals(listOf("Box is offline: can't reach it", "Lab is connecting…"), GroupBoard.downNotes(members))
        assertEquals(listOf("Desk", "Box · offline", "Lab · connecting"), members.map { GroupBoard.machineLabel(it) })
    }

    @Test fun `a row's badge names its grove and its machine`() {
        val groves = listOf(GroveInfo("local", "local", "", "", true))
        assertEquals("local · Box", GroupBoard.badge("local", groves, box))
        assertEquals("Box", GroupBoard.badge("", groves, box))
    }

    @Test fun `Start work from a group offers the picked machine first, then the group, then the rest`() {
        val members = listOf(Member(desk, Conn.Offline("off"), null, emptyList()), Member(box, Conn.Online, null, emptyList()))
        assertEquals(listOf("b2", "b1", "b3"), GroupBoard.startOrder(bridges, members, "").map { it.id })
        assertEquals(listOf("b1", "b2", "b3"), GroupBoard.startOrder(bridges, members, "b1").map { it.id })
        assertTrue(GroupBoard.startOrder(bridges, emptyList(), "").map { it.id } == listOf("b1", "b2", "b3"))
        assertFalse(LinkedGroup("x", "x", listOf("b1")).usable)
    }

    @Test fun `agent switches show each machine in view that answers, with only its own groves' reads`() {
        val read = SwitchRead("local", emptyList(), "")
        fun member(b: Bridge) = Member(b, Conn.Online, board(), emptyList())
        val members = listOf(member(desk), member(box), member(lab))
        // the Desk answers, the box runs an older grove, the lab's bridge doesn't know switch.get
        val reads = mapOf("b1" to mapOf("local" to read, "hidden" to SwitchRead("hidden", emptyList(), "")), "b2" to mapOf("local" to SwitchRead("local", emptyList(), "unknown command")))
        val all = GroupBoard.switches(GroupBoard.inView(members, ""), reads)
        assertEquals(listOf("b1" to setOf("local")), all.map { (m, r) -> m.bridge.id to r.keys })
        assertTrue(GroupBoard.switches(GroupBoard.inView(members, "b2"), reads).isEmpty())
        val both = GroupBoard.switches(members, reads + ("b3" to mapOf("local" to read)))
        assertEquals(listOf("b1", "b3"), both.map { it.first.bridge.id })
    }
}
