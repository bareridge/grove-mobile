package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Notices in the shape docs/bridge-protocol.md ("Notifications") describes, with made-up values.
class NoticesTest {
    private val batch = """{"t":"notices","notices":[
        {"id":"n1","kind":"waiting","what":"waiting","grove":"desk","groveName":"Desk","title":"Waiting on you: api","body":"Claude · fix the thing","tag":"agent:herdr:w1:p1","pane":"w1:p1","at":1000,"someday":1},
        {"id":"n2","kind":"pr","what":"approved","grove":"desk","groveName":"Desk","title":"PR approved: demo #7","body":"A made-up change","tag":"pr:https://example.test/pr/7","url":"https://example.test/pr/7","at":2000},
        {"id":"n3","kind":"finished","what":"finished","grove":"wsl","groveName":"WSL","title":"Finished: api","body":"","tag":"agent:herdr:w1:p1","pane":"w1:p1","at":3000},
        {"kind":"pr","title":"no id, ignored"}]}"""

    @Test fun `a notices event lists the notices it can read and ignores the rest`() {
        val m = parseMessage(batch) as Msg.Notices
        assertEquals(listOf("n1", "n2", "n3"), m.notices.map { it.id })
        assertEquals("w1:p1", m.notices[0].pane)
        assertNull(m.notices[0].url)
        assertEquals("https://example.test/pr/7", m.notices[1].url)
        assertEquals(3000L, m.notices[2].at)
    }

    @Test fun `the newest notice of a tag replaces the older one`() {
        val got = NoticeText.latestPerTag((parseMessage(batch) as Msg.Notices).notices)
        assertEquals(listOf("n2", "n3"), got.map { it.id }) // n3 finished replaces n1 waiting: same agent
    }

    @Test fun `a title names its grove only when a batch spans several`() {
        val n = (parseMessage(batch) as Msg.Notices).notices
        assertTrue(NoticeText.spansGroves(n))
        assertFalse(NoticeText.spansGroves(n.take(2)))
        assertEquals("Desk · Waiting on you: api", NoticeText.shown(n[0], true).title)
        assertEquals("Waiting on you: api", NoticeText.shown(n[0], false).title)
        assertEquals("", NoticeText.shown(n[2].copy(groveName = ""), true).title.substringBefore("Finished"))
    }

    @Test fun `several notices make one line of up to four titles`() {
        val many = (1..6).map { Notice("n$it", "pr", "merged", "g", "G", "Merged #$it", "", "pr:$it", null, null, it.toLong()) }
        val s = NoticeText.summary(many)
        assertEquals("6 updates", s.title)
        assertEquals("Merged #1\nMerged #2\nMerged #3\nMerged #4\nand 2 more", s.body)
        assertEquals(6, s.count)
    }

    @Test fun `asking starts from the last time seen, or a minute back the first time`() {
        assertEquals(5000L, watchSince(5000, 100_000))
        assertEquals(40_000L, watchSince(0, 100_000))
        val n = (parseMessage(batch) as Msg.Notices).notices
        assertEquals(3000L, newestAt(n, 0))
        assertEquals(9000L, newestAt(n, 9000)) // never moves back
    }

    @Test fun `a push has a count, a kind and maybe a pane, and no words`() {
        val p = PushData.parse(mapOf("count" to "2", "tag" to "agent", "open" to "/?pane=wsl/w1:p1"))
        assertEquals(2, p.count)
        assertEquals("agent", p.tag)
        assertEquals("wsl/w1:p1", p.pane)
        val bare = PushData.parse(mapOf("count" to "oops", "tag" to "pr"))
        assertEquals(1, bare.count)
        assertNull(bare.pane)
        assertNull(PushData.parse(mapOf("open" to "https://elsewhere.test")).open) // only a path in the app is followed
    }

    @Test fun `switches default to on and keep the shape the bridge reads`() {
        val prefs = NoticePrefs.from(org.json.JSONObject("""{"kinds":{"waiting":true,"finished":false},"quiet":true}"""))
        assertEquals(mapOf("waiting" to true, "finished" to false, "pr" to true, "review" to true, "agent" to true), prefs.kinds)
        assertTrue(prefs.quiet)
        val json = prefs.with("pr", false).toJson()
        assertEquals(false, json.getJSONObject("kinds").getBoolean("pr"))
        assertEquals(true, json.getBoolean("quiet"))
        assertEquals(NoticePrefs(), NoticePrefs.from(null))
    }

    @Test fun `notify get is read for fcm, the subscription and its switches`() {
        val ok = parseMessage("""{"t":"ok","id":3,"kinds":["waiting","finished","pr","review"],"deliveries":{"webpush":{"publicKey":"k"},"fcm":{"project":"demo-project"}},
            "subscription":{"id":"s1","delivery":"fcm","label":"Android · Pixel","prefs":{"kinds":{"waiting":true,"finished":true,"pr":false,"review":true},"quiet":false},"created":5}}""") as Msg.Ok
        assertEquals(3, ok.id)
        assertEquals("demo-project", ok.notify!!.fcmProject)
        assertEquals(Subscription("s1", "fcm", "Android · Pixel", NoticePrefs().with("pr", false)), ok.notify!!.subscription)
        val none = parseMessage("""{"t":"ok","id":4,"kinds":[],"deliveries":{"webpush":{"publicKey":"k"}},"subscription":null}""") as Msg.Ok
        assertNull(none.notify!!.fcmProject)
        assertNull(none.notify!!.subscription)
        assertNull((parseMessage("""{"t":"ok","id":5}""") as Msg.Ok).notify) // an ok with no notify fields has no notify info
    }

    @Test fun `a bridge that pushes through a relay lists fcm with no project and still counts as able to push`() {
        val relay = parseMessage("""{"t":"ok","id":6,"kinds":["waiting"],"deliveries":{"fcm":{}},"subscription":null}""") as Msg.Ok
        assertEquals("firebase", relay.notify!!.fcmProject)
    }

    @Test fun `an answer reaches whoever asked, and a closed connection fails what was waiting`() {
        val calls = Calls()
        val (a, first) = calls.begin()
        val (b, second) = calls.begin()
        assertTrue(calls.offer(Msg.Ok(b, false)))
        assertEquals(Msg.Ok(b, false), second.getCompleted())
        assertFalse(calls.offer(Msg.Ok(99, false)))
        assertFalse(calls.offer(Msg.Notices(emptyList())))
        calls.failAll("gone")
        assertEquals(Msg.Error(a, "gone", lost = true), first.getCompleted())
    }
}
