package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Messages in the shape docs/bridge-protocol.md describes (Epics, Grove actions), with made-up values.
class EpicTest {
    private val epicMsg = """{"t":"epic","epic":"EX-1","grove":"desk","plan":{"epic":"EX-1","summary":"A big task","status":"In Progress","jira":true,"jiraWhy":"","repo":"demo","branch":"EX-2-Branch","branchKey":"EX-2","branchFolder":"EX-2-Branch",
      "ahead":3,"behind":null,"pr":{"number":9,"state":"draft, review required","ghState":"OPEN","draft":true,"review":"required","mergeable":"mergeable","checks":"passing","base":"main","url":"https://example.test/pr/9","title":"T","elsewhere":false},"prWhy":"",
      "rows":[
        {"key":"EX-2","isBranchTicket":true,"status":"In Progress","summary":"The branch","worktrees":[{"repo":"demo","path":"/p","folder":"EX-2-Branch","branch":"EX-2-Branch","elsewhere":false,"agent":"working","pending":false}],"pr":null,"waitsOn":[],"stray":false},
        {"key":"EX-3","isBranchTicket":false,"status":"Done","summary":"First","worktrees":[],"pr":{"number":10,"state":"merged","ghState":"MERGED","draft":false,"review":"approved","mergeable":"","checks":"passing","base":"EX-2-Branch","url":"","title":"","elsewhere":false},"waitsOn":[],"stray":false},
        {"key":"EX-4","isBranchTicket":false,"status":"Backlog","summary":"Second","worktrees":[],"pr":null,"waitsOn":[{"key":"EX-5","status":"Backlog"}],"stray":false},
        {"key":"EX-5","isBranchTicket":false,"status":"Backlog","summary":"Third","worktrees":[],"pr":null,"waitsOn":[{"key":"EX-3","status":"Done"}],"stray":false},
        {"key":null,"isBranchTicket":false,"status":"","summary":"","worktrees":[{"repo":"demo","path":"/q","folder":"EX-9-Loose","branch":"EX-9-Loose","elsewhere":true,"agent":"-","pending":false}],"pr":null,"waitsOn":[],"stray":true}],
      "steps":4,"done":1,"open":["EX-2","EX-4","EX-5"],"branchOpen":true,"warnings":["a warning"],"herdrWhy":"","future":1}}"""

    private val plan get() = (parseMessage(epicMsg) as Msg.Epic).plan!!

    @Test fun `a plan reads its steps, the branch's counts and the integration PR`() {
        val m = parseMessage(epicMsg) as Msg.Epic
        assertEquals("EX-1", m.epic)
        assertEquals("desk", m.grove)
        val p = m.plan!!
        assertEquals("A big task", p.summary)
        assertEquals(3, p.ahead)
        assertNull(p.behind) // grove couldn't count: unknown, not zero
        assertEquals(4, p.steps)
        assertEquals(listOf("EX-2", "EX-4", "EX-5"), p.open)
        assertEquals(listOf("a warning"), p.warnings)
        assertEquals(9, p.pr?.number)
        assertEquals(5, p.rows.size)
        assertNull(p.rows[4].key)
        assertTrue(p.rows[4].stray)
        assertTrue(p.rows[4].worktrees[0].elsewhere)
        assertEquals(EpicWait("EX-5", "Backlog"), p.rows[2].waitsOn[0])
    }

    @Test fun `an epic that can't be read says why`() {
        val m = parseMessage("""{"t":"epic","epic":"EX-1","grove":"","error":"That epic isn't on the board."}""") as Msg.Epic
        assertNull(m.plan)
        assertEquals("That epic isn't on the board.", m.error)
    }

    @Test fun `the next step is the first open one with no worktree and nothing left to wait on`() {
        // EX-2 is the branch's ticket, EX-4 waits on EX-5 (not done): EX-5 is next.
        assertEquals("EX-5", Epics.nextStep(plan)?.key)
        assertNull(Epics.nextStep(plan.copy(open = emptyList())))
    }

    @Test fun `done and declined steps are finished, others are waited on`() {
        assertTrue(Epics.finished("Done"))
        assertTrue(Epics.finished("declined"))
        assertFalse(Epics.finished("Backlog"))
        assertEquals(listOf(EpicWait("EX-5", "Backlog")), Epics.openWaits(plan.rows[2]))
        assertTrue(Epics.openWaits(plan.rows[3]).isEmpty())
    }

    @Test fun `a PR chip says what stops a merge first`() {
        val base = plan.pr!!.copy(draft = false, ghState = "OPEN", mergeable = "mergeable", checks = "passing", review = "required")
        assertNull(Epics.prChip(null))
        assertEquals(Epics.Chip("#9 merged", Epics.Tone.Good), Epics.prChip(base.copy(ghState = "MERGED")))
        assertEquals(Epics.Chip("#9 draft", Epics.Tone.Plain), Epics.prChip(base.copy(draft = true)))
        assertEquals(Epics.Chip("#9 conflicts", Epics.Tone.Bad), Epics.prChip(base.copy(mergeable = "conflicting", checks = "failing")))
        assertEquals(Epics.Chip("#9 ✗ checks", Epics.Tone.Bad), Epics.prChip(base.copy(checks = "failing")))
        assertEquals(Epics.Chip("#9 changes", Epics.Tone.Bad), Epics.prChip(base.copy(review = "changes requested")))
        assertEquals(Epics.Chip("#9 ⋯", Epics.Tone.Warn), Epics.prChip(base.copy(checks = "pending")))
        assertEquals(Epics.Chip("#9 approved", Epics.Tone.Good), Epics.prChip(base.copy(review = "approved")))
        assertEquals(Epics.Chip("#9 required", Epics.Tone.Plain), Epics.prChip(base))
    }

    @Test fun `requests are the protocol's, with the grove only when there is one`() {
        val g = Epics.get("desk", "EX-1", true)
        assertEquals(listOf("epic.get", "EX-1", "desk", true), listOf(g.getString("t"), g.getString("epic"), g.getString("grove"), g.getBoolean("force")))
        assertFalse(Epics.get("", "EX-1").has("grove"))
        assertFalse(Epics.get("", "EX-1").has("force"))
        val a = Epics.action("7", "epic-merge", "desk", "EX-1", key = "EX-4", anyway = true)
        assertEquals("grove.do", a.getString("t"))
        assertEquals("7", a.getString("id"))
        assertEquals("epic-merge", a.getString("action"))
        assertEquals("desk", a.getString("grove"))
        assertEquals("EX-4", a.getString("key"))
        assertTrue(a.getBoolean("anyway"))
        val add = Epics.action("8", "epic-add", "", "EX-1", summary = "Do it")
        assertFalse(add.has("grove"))
        assertFalse(add.has("key"))
        assertFalse(add.has("anyway"))
        assertEquals("Do it", add.getString("summary"))
    }

    @Test fun `grove's refusal offers anyway only when it says so, and never for a new step`() {
        val out = "EX-4 waits on EX-5. Use --anyway to start it anyway."
        assertTrue(Epics.offersAnyway("epic-start", false, out, false))
        assertFalse(Epics.offersAnyway("epic-start", false, out, true)) // asked once already
        assertFalse(Epics.offersAnyway("epic-start", true, out, false))
        assertFalse(Epics.offersAnyway("epic-add", false, out, false))
        assertFalse(Epics.offersAnyway("epic-merge", false, "checks failing", false))
    }

    @Test fun `epics are there for a grove that says nothing, and by its word otherwise`() {
        val g = (parseMessage("""{"t":"grove","groves":[
            {"id":"a","name":"A"},
            {"id":"b","name":"B","features":{"trackers":["github"],"epics":{"available":false,"why":"no tracker with epics"}}},
            {"id":"c","name":"C","features":{"epics":{"available":true,"why":""}}},
            {"id":"d","name":"D","features":{"trackers":null}}],"board":null}""") as Msg.Grove).state.groves
        assertEquals(listOf(true, false, true, false), g.map { it.epics.available })
        assertEquals("no tracker with epics", g[1].epics.why)
        assertEquals("epics aren't available in B (no tracker with epics)", Epics.why("B", g[1].epics.why))
        assertEquals("epics aren't available here", Epics.why(null, ""))
    }

    @Test fun `a board row says which epic it belongs to and whether it is the branch`() {
        val g = (parseMessage("""{"t":"grove","groves":[],"board":{"rows":[{"id":"x","grove":"desk","repo":"demo","folder":"EX-2-Branch","epic":"EX-1","epicBranch":true},{"id":"y","grove":"desk","repo":"demo","folder":"q"}]}}""") as Msg.Grove).state
        assertEquals("EX-1", g.rows[0].epic)
        assertTrue(g.rows[0].epicBranch)
        assertEquals("", g.rows[1].epic)
        assertFalse(g.rows[1].epicBranch)
    }
}
