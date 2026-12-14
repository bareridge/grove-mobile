package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Share links in the shapes docs/bridge-protocol.md#share-links describes, with made-up values.
class ShareTest {
    private val text = "Rebase on main & run the tests.\nThen say what changed."
    private val q = "v=1&grove=local&repo=demo&folder=quick-Thing&text=Rebase+on+main+%26+run+the+tests.%0AThen+say+what+changed.&sig=abc_-123"
    private val appLink = "grove-mobile://prompt?bridge=https%3A%2F%2Fbox.tail1234.ts.net&$q"
    private val pageLink = "https://box.tail1234.ts.net/share/prompt?$q"

    private val box = Bridge("b1", "Box", "https://box.tail1234.ts.net")
    private val lab = Bridge("b2", "Lab", "https://lab.tail1234.ts.net:8443")

    @Test fun `both forms of a prompt link name the bridge that made them`() {
        assertEquals(PromptRef(appLink, "https://box.tail1234.ts.net"), Share.promptRef(appLink))
        assertEquals(PromptRef(pageLink, "https://box.tail1234.ts.net"), Share.promptRef(pageLink))
        assertEquals("https://lab.tail1234.ts.net:8443", Share.promptRef("https://lab.tail1234.ts.net:8443/share/prompt?$q")?.bridge)
        // A bridge with no address of its own (`bridge=`) names none.
        assertNull(Share.promptRef("grove-mobile://prompt?bridge=&$q")?.bridge)
        assertEquals(PromptRef(appLink,"https://box.tail1234.ts.net"), Share.promptRef("  $appLink \n"))
    }

    @Test fun `anything else is not a prompt link`() {
        assertNull(Share.promptRef(null))
        assertNull(Share.promptRef(""))
        assertNull(Share.promptRef("grove-mobile://settings?$q"))
        assertNull(Share.promptRef("https://box.tail1234.ts.net/share/watch?$q"))
        assertNull(Share.promptRef("https://box.tail1234.ts.net/share/prompt"))
        assertNull(Share.promptRef("http://box.tail1234.ts.net/share/prompt?$q"))
        assertNull(Share.promptRef("javascript:alert(1)"))
        assertNull(Share.promptRef("grove-mobile://prompt?" + "x".repeat(20_000)))
        // The page's host must be an address the app could connect to.
        assertNull(Share.promptRef("https://bad host/share/prompt?$q")?.bridge)
    }

    @Test fun `a link goes to the bridge it names, or to the only bridge there is`() {
        val ref = Share.promptRef(appLink)!!
        assertEquals(box, Share.bridgeFor(listOf(lab, box), ref))
        assertNull(Share.bridgeFor(listOf(lab), ref)) // a bridge this phone doesn't know
        val unnamed = Share.promptRef("grove-mobile://prompt?bridge=&$q")!!
        assertEquals(lab, Share.bridgeFor(listOf(lab), unnamed))
        assertNull(Share.bridgeFor(listOf(lab, box), unnamed))
        // The default https port is the same address.
        val explicit = box.copy(url = "https://box.tail1234.ts.net:443")
        assertEquals(explicit, Share.bridgeFor(listOf(explicit), ref))
    }

    @Test fun `requests carry what the protocol names`() {
        assertEquals(appLink, Share.promptOpen(appLink).getString("link"))
        val c = Share.linkCreate("local", "demo", "quick-Thing", 9999, " me@example.com ")
        assertEquals(1440, c.getInt("minutes")) // the bridge's own limit, so a bad value never goes out
        assertEquals("me@example.com", c.getString("viewer"))
        assertEquals("local", c.getString("grove"))
        val any = Share.linkCreate("", "demo", "quick-Thing", 1, "")
        assertEquals(5, any.getInt("minutes"))
        assertTrue(!any.has("viewer") && !any.has("grove"))
        assertEquals("a1b2", Share.linkRevoke("a1b2").getString("link"))
        val d = Share.decide("m1", approve = false)
        assertEquals("deny", d.getString("decision"))
        assertEquals("approve", Share.decide("m1", true).getString("decision"))
    }

    @Test fun `a draft is read back only for the request it answers`() {
        val draft = """{"t":"share.draft","id":"share-7","grove":"local","repo":"demo","folder":"quick-Thing","text":"Hi","expires":0,"future":1}"""
        assertEquals(ShareReply.Draft(PromptDraft("local", "demo", "quick-Thing", "Hi", 0)), Share.answerOf(draft, "share-7"))
        assertNull(Share.answerOf(draft, "share-8"))
        assertNull(Share.answerOf("""{"t":"chat","id":"share-7"}""", "share-7"))
        assertNull(Share.answerOf("not json share-7", "share-7"))
    }

    @Test fun `the bridge's refusals are shown as it said them, and an old bridge is told to update`() {
        assertEquals(ShareReply.Failed("This prompt link has expired."), Share.answerOf("""{"t":"error","id":"share-1","message":"This prompt link has expired."}""", "share-1"))
        assertEquals(ShareReply.Failed("This bridge has no share links: update it."), Share.answerOf("""{"t":"error","id":"share-2","message":"unknown message share.prompt.open"}""", "share-2"))
        assertEquals(ShareReply.Done, Share.answerOf("""{"t":"ok","id":"share-3"}""", "share-3"))
    }

    @Test fun `a new watch link comes with its address, shown once`() {
        val m = """{"t":"share.link","id":"share-4","link":{"id":"a1b2c3d4e5f6","grove":"local","repo":"demo","folder":"quick-Thing","by":"me@example.com","viewer":"","created":1790000000000,"expires":1790003600000,"watching":0},"url":"https://box.tail1234.ts.net/share/watch#TOKEN"}"""
        val r = Share.answerOf(m, "share-4") as ShareReply.Link
        assertEquals("https://box.tail1234.ts.net/share/watch#TOKEN", r.url)
        assertEquals(WatchLinkInfo("a1b2c3d4e5f6", "local", "demo", "quick-Thing", "me@example.com", "", 1790000000000, 1790003600000, 0), r.link)
    }

    private val links = """{"t":"share.links","watch":true,"links":[
        {"id":"l1","grove":"local","repo":"demo","folder":"quick-Thing","by":"me@example.com","viewer":"","created":1,"expires":2,"watching":2},
        {"id":"l2","grove":"local","repo":"demo","folder":"quick-Other","by":"me@example.com","viewer":"guest@example.com","created":1,"expires":2,"watching":0}],
      "messages":[{"id":"m1","link":"l1","grove":"local","repo":"demo","folder":"quick-Thing","from":"guest@example.com","text":"Looks good?","at":5},
                  {"id":"m2","link":"l2","grove":"local","repo":"demo","folder":"quick-Other","from":"guest@example.com","text":"Hi","at":6}],"future":{}}"""

    @Test fun `links and waiting messages are read and narrowed to one worktree`() {
        val all = Share.linksOf(links)!!
        assertTrue(all.watch)
        assertEquals(listOf("l1", "l2"), all.links.map { it.id })
        assertEquals(2, all.links[0].watching)
        val mine = all.of("local", "demo", "quick-Thing")
        assertEquals(listOf("l1"), mine.links.map { it.id })
        assertEquals(listOf("m1"), mine.messages.map { it.id })
        assertEquals("guest@example.com", mine.messages[0].from)
        assertTrue(all.of("local", "demo", "nothing").links.isEmpty())
        assertTrue(all.of("elsewhere", "demo", "quick-Thing").links.isEmpty())
        assertEquals(listOf("l1"), all.of("", "demo", "quick-Thing").links.map { it.id }) // no grove named: any
        assertNull(Share.linksOf("""{"t":"grove"}"""))
        assertEquals(ShareLinks(false, emptyList(), emptyList()), Share.linksOf("""{"t":"share.links"}"""))
    }

    @Test fun `a bridge says whether it has share links, and one from before extensions has only mobile`() {
        assertEquals(setOf("mobile", "share"), Share.extensionsOf("""{"t":"bridge","bridge":{"protocol":1,"extensions":["mobile","share"]}}"""))
        assertEquals(setOf("mobile"), Share.extensionsOf("""{"t":"bridge","bridge":{"protocol":1}}"""))
        assertNull(Share.extensionsOf("""{"t":"session","view":{}}"""))
    }

    private fun pane(id: String, workspace: String, chat: Boolean = true, status: String = "idle") = Pane(id, workspace, "", "", "claude", status, "", chat = chat)
    private fun row(folder: String, workspace: String?, grove: String = "local") =
        Row("$grove/demo/$folder", grove, "demo", folder, "ticket", "working", "", "", "claude", false, workspace, null)
    private val draft = PromptDraft("local", "demo", "quick-Thing", "Hi", 0)

    @Test fun `a draft opens in the chat of the agent in its worktree`() {
        val state = GroveState(emptyList(), listOf(row("quick-Other", "w2"), row("quick-Thing", "w1")), emptyList(), emptyList(), "")
        val panes = listOf(pane("p1", "w1", status = "idle"), pane("p2", "w1", status = "blocked"), pane("p3", "w2"))
        assertEquals(DraftTarget.Chat(panes[1]), Share.target(state, panes, draft)) // the one that needs you first, as the sheet's Open agent does
    }

    @Test fun `a draft says why it can't open in a chat, and can still be copied`() {
        val state = GroveState(emptyList(), listOf(row("quick-Thing", "w1"), row("quick-Idle", null)), emptyList(), emptyList(), "")
        fun why(s: GroveState?, ps: List<Pane>, d: PromptDraft) = (Share.target(s, ps, d) as DraftTarget.Nowhere).why
        assertTrue(why(state, listOf(pane("p1", "w1", chat = false)), draft).contains("no chat view"))
        assertTrue(why(state, emptyList(), draft.copy(folder = "quick-Idle")).contains("No agent is open in quick-Idle"))
        assertTrue(why(state, emptyList(), draft.copy(folder = "gone")).contains("demo/gone isn't on this bridge's board"))
        assertTrue(why(state, emptyList(), draft.copy(folder = "")).contains("repo demo"))
        assertTrue(why(null, emptyList(), draft).contains("isn't on this bridge's board"))
        assertTrue(why(state, emptyList(), draft.copy(grove = "other")).contains("isn't on this bridge's board"))
    }

    @Test fun `what is left of a link is said in plain words`() {
        val now = 1_000_000L
        assertEquals("expired", Share.left(now, now))
        assertEquals("1 min left", Share.left(now + 1, now))
        assertEquals("42 min left", Share.left(now + 42 * 60_000, now))
        assertEquals("1 h left", Share.left(now + 60 * 60_000, now))
        assertEquals("3 h 5 min left", Share.left(now + (3 * 60 + 5) * 60_000, now))
        assertEquals("1 d left", Share.left(now + 24 * 60 * 60_000, now))
    }
}
