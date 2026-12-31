package com.jjrpf.grovemobile.app

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Agent messages (`grove notify`) on the phone: reading them, their channels, what a tap opens, the list and the
// per-worktree mute. Made-up values in the shape docs/bridge-protocol.md gives.
class AgentMessagesTest {
    private fun wire(id: String, priority: String? = "high", pane: String? = "w1:p1", url: String? = null, worktree: String = "app/GH-1-Thing", at: Long = 1000) = JSONObject()
        .put("id", id).put("kind", "agent").put("what", "message").put("grove", "").put("groveName", "").put("title", "Tests pass $id").put("body", "42 of 42")
        .put("tag", "msg:desk:$worktree:ci").put("at", at).put("machine", "desk").put("worktree", worktree).put("agent", "claude")
        .also { if (priority != null) it.put("priority", priority); if (pane != null) it.put("pane", pane); if (url != null) it.put("url", url) }

    private fun n(id: String, priority: String = "default", pane: String? = "w1:p1", url: String? = null, tag: String = "msg:desk:app/x:$id", at: Long = 1000) =
        Notice(id, "agent", "message", "", "", "title $id", "body", tag, pane, url, at, priority, "desk", "app/x", "claude")

    @Test fun `an agent message is read with its priority, machine, worktree and agent`() {
        val m = parseNotice(wire("m1"))!!
        assertEquals("high", m.priority)
        assertEquals("desk", m.machine)
        assertEquals("app/GH-1-Thing", m.worktree)
        assertEquals("claude", m.agent)
        assertEquals("w1:p1", m.pane)
    }

    @Test fun `a priority this app does not know, or none, reads as none and shows as default`() {
        assertEquals("", parseNotice(wire("m2", priority = "panic"))!!.priority)
        assertEquals("", parseNotice(wire("m3", priority = null))!!.priority)
        assertEquals(Channels.AGENT_DEFAULT, Channels.of(parseNotice(wire("m3", priority = null))!!))
    }

    @Test fun `a PR notice from an older bridge still reads and keeps its channel`() {
        val o = JSONObject().put("id", "p").put("kind", "pr").put("title", "PR approved").put("tag", "pr:x").put("at", 5)
        val p = parseNotice(o)!!
        assertEquals("", p.priority)
        assertEquals(Channels.UPDATES, Channels.of(p))
    }

    @Test fun `priority picks the channel, and low is the quiet one`() {
        assertEquals(Channels.AGENT_LOW, planNotifications("b", listOf(n("a", "low"))).single().channel)
        assertEquals(Channels.AGENT_DEFAULT, planNotifications("b", listOf(n("a", "default"))).single().channel)
        assertEquals(Channels.AGENT_HIGH, planNotifications("b", listOf(n("a", "high"))).single().channel)
        assertEquals(Channels.AGENT_URGENT, planNotifications("b", listOf(n("a", "urgent"))).single().channel)
        assertFalse(Channels.loud(Channels.AGENT_LOW))
        assertFalse(Channels.loud(Channels.AGENT_DEFAULT))
        assertTrue(Channels.loud(Channels.AGENT_HIGH))
        assertTrue(Channels.loud(Channels.AGENT_URGENT))
    }

    @Test fun `a tap opens the sender's chat, else the link, else the bridge`() {
        assertEquals(Tap.PaneOf("b", "w1:p1"), planNotifications("b", listOf(n("a", url = "https://example.test/run/1"))).single().tap)
        assertEquals(Tap.Web("https://example.test/run/1"), planNotifications("b", listOf(n("a", pane = null, url = "https://example.test/run/1"))).single().tap)
        assertEquals(Tap.BridgeOf("b"), planNotifications("b", listOf(n("a", pane = null, url = "http://example.test/"))).single().tap)
    }

    @Test fun `a newer message with the same tag replaces the older one`() {
        val plan = planNotifications("b", listOf(n("a", tag = "msg:desk:app/x:ci", at = 1), n("b", tag = "msg:desk:app/x:ci", at = 2)))
        assertEquals("title b", plan.single().shown.title)
    }

    @Test fun `a summary of agent messages stays on the loudest agent channel, a mix with updates falls back as before`() {
        assertEquals(Channels.AGENT_HIGH, planNotifications("b", listOf(n("a", "low"), n("b", "high"))).last().channel)
        assertEquals(Channels.AGENT_LOW, planNotifications("b", listOf(n("a", "low"), n("b", "low"))).last().channel)
        val pr = Notice("p", "pr", "approved", "", "", "PR", "", "pr:x", null, null, 5)
        assertEquals(Channels.UPDATES, planNotifications("b", listOf(n("a", "default"), pr)).last().channel)
        assertEquals(Channels.AGENT_URGENT, planNotifications("b", listOf(n("a", "urgent"), pr)).last().channel)
        val waiting = Notice("w", "waiting", "waiting", "", "", "W", "", "agent:herdr:w1:p1", "w1:p1", null, 6)
        assertEquals(Channels.NEEDS_YOU, planNotifications("b", listOf(n("a", "urgent"), waiting)).last().channel)
    }

    @Test fun `a bare push for an agent message uses its priority's channel`() {
        val data = mapOf("count" to "1", "tag" to "msg", "kind" to "agent", "priority" to "urgent", "open" to "/?pane=w1:p1")
        assertEquals(Channels.AGENT_URGENT, PushData.parse(data).channel)
        assertEquals("w1:p1", PushData.parse(data).pane)
        assertEquals(Channels.AGENT_DEFAULT, PushData.parse(mapOf("count" to "2", "tag" to "msg")).channel)
        assertEquals(Channels.NEEDS_YOU, PushData.parse(mapOf("count" to "1", "tag" to "waiting")).channel)
    }

    @Test fun `the worktree mute round trips through the prefs, and only muted ones are kept`() {
        val muted = NoticePrefs().withWorktree("app/x", false).withWorktree("app/y", false).withWorktree("app/y", true)
        assertEquals(mapOf("app/x" to false), muted.worktrees)
        assertFalse(muted.worktreeOn("app/x"))
        assertTrue(muted.worktreeOn("app/y"))
        assertTrue(muted.worktreeOn("anything-unlisted"))
        val json = muted.toJson()
        assertEquals(false, json.getJSONObject("worktrees").getBoolean("app/x"))
        assertTrue(json.getJSONObject("kinds").getBoolean("agent"))
        assertEquals(muted, NoticePrefs.from(json))
    }

    @Test fun `prefs from a bridge without agent messages read as everything on`() {
        val p = NoticePrefs.from(JSONObject("""{"kinds":{"waiting":true,"finished":false,"pr":true,"review":true},"quiet":false}"""))
        assertEquals(true, p.kinds["agent"])
        assertEquals(false, p.kinds["finished"])
        assertTrue(p.worktrees.isEmpty())
    }

    @Test fun `source line, time and mute choices`() {
        val a = n("a", at = 100)
        assertEquals("app/x · claude", agentSource(a, false))
        assertEquals("app/x · claude · desk", agentSource(a, true))
        assertEquals("", agentSource(a.copy(worktree = "", agent = "", machine = "desk"), false))
        assertEquals("just now", agoText(1000, 30_000))
        assertEquals("5 min ago", agoText(0, 5 * 60_000L + 1))
        assertEquals("3 h ago", agoText(0, 3 * 3_600_000L))
        assertEquals("2 d ago", agoText(0, 2 * 86_400_000L))
        val choices = muteChoices(listOf(a, a.copy(id = "b", worktree = "app/z", at = 200), a.copy(id = "c", worktree = "", at = 300)), NoticePrefs().withWorktree("app/old", false).withWorktree("app/x", false))
        assertEquals(listOf("app/z", "app/x", "app/old"), choices)
    }

    private class History(val messages: List<Notice>, var sub: Subscription? = null) : Link {
        val sent = ArrayList<Pair<String, JSONObject>>()
        override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
            sent += type to fields
            return when (type) {
                "notices.history" -> Msg.Ok(1, false, notices = messages)
                "notify.prefs" -> { sub = sub!!.copy(prefs = NoticePrefs.from(fields.getJSONObject("prefs"))); Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, null, sub)) }
                else -> Msg.Ok(1, false)
            }
        }
    }

    private class NoTokens : Tokens { override val supported = true; override suspend fun token(): String? = "token-aaaaaaaaaaaaaaaaaaaa" }
    private class Mem : PushStore {
        override fun enabled(): Set<String> = emptySet(); override fun setEnabled(bridge: String, on: Boolean) {}
        override fun lastSeen(bridge: String) = 0L; override fun setLastSeen(bridge: String, at: Long) {}
        override fun subId(bridge: String): String? = null; override fun setSubId(bridge: String, id: String?) {}
    }

    @Test fun `the list asks for agent messages only and shows the newest first`() = runBlocking {
        val link = History(listOf(n("old", at = 1), n("new", at = 9), n("mid", at = 5)))
        val c = NotifyController("b", link, NoTokens(), Mem(), "phone")
        c.loadMessages()
        assertEquals(listOf("new", "mid", "old"), c.ui.value.messages.map { it.id })
        assertTrue(c.ui.value.messagesLoaded)
        val (type, fields) = link.sent.single()
        assertEquals("notices.history", type)
        assertEquals("agent", fields.getString("kind"))
    }

    @Test fun `a bridge that does not know the history request gives an empty list and nothing else breaks`() = runBlocking {
        val link = object : Link { override suspend fun call(type: String, fields: JSONObject): Msg.Ok = throw BridgeError("Unknown message.") }
        val c = NotifyController("b", link, NoTokens(), Mem(), "phone")
        c.loadMessages()
        assertTrue(c.ui.value.messages.isEmpty())
        assertTrue(c.ui.value.messagesLoaded)
        assertEquals(null, c.ui.value.message)
    }

    @Test fun `muting a worktree sends the whole list and keeps the other switches`() = runBlocking {
        val link = object : Link {
            var sub: Subscription? = Subscription("s1", "fcm", "phone", NoticePrefs().withGrove("g", false))
            val prefsSent = ArrayList<JSONObject>()
            override suspend fun call(type: String, fields: JSONObject): Msg.Ok = when (type) {
                "notify.get" -> Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, "demo", sub))
                "notify.prefs" -> { prefsSent += fields.getJSONObject("prefs"); sub = sub!!.copy(prefs = NoticePrefs.from(fields.getJSONObject("prefs"))); Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, null, sub)) }
                else -> Msg.Ok(1, false)
            }
        }
        val c = NotifyController("b", link, NoTokens(), Mem(), "phone")
        c.refresh()
        c.setWorktree("app/x", false)
        assertEquals(false, link.prefsSent.last().getJSONObject("worktrees").getBoolean("app/x"))
        assertEquals(false, link.prefsSent.last().getJSONObject("groves").getBoolean("g"))
        assertFalse(c.ui.value.subscription!!.prefs.worktreeOn("app/x"))
        c.setWorktree("app/x", true)
        assertTrue(c.ui.value.subscription!!.prefs.worktrees.isEmpty())
    }

    @Test fun `history answers parse into notices`() {
        val m = parseMessage("""{"t":"ok","id":3,"notices":[${wire("a")},${wire("b", at = 2)},{"kind":"agent"}]}""")
        assertEquals(listOf("a", "b"), (m as Msg.Ok).notices.map { it.id })
    }
    // ---- a message must show as a notification whether the app is open or closed ----

    private fun other(id: String, kind: String, at: Long) = Notice(id, kind, "x", "", "", "$kind $id", "", "$kind:$id", "w1:p2", null, at)

    @Test fun `an open app posts agent messages as notifications, and only once the bridge applied this device's switches`() {
        val got = listOf(n("m1", "high", at = 2000), other("f1", "finished", 2100))
        assertEquals(listOf("m1"), postedWhileOpen(got, filtered = true).map { it.id })
        // Not subscribed: the watch carries no switches, so a muted worktree can't be told from the rest. Nothing is posted.
        assertTrue(postedWhileOpen(got, filtered = false).isEmpty())
        val p = planNotifications("b", postedWhileOpen(got, filtered = true)).single()
        assertEquals(Channels.AGENT_HIGH, p.channel)
        assertEquals(Tap.PaneOf("b", "w1:p1"), p.tap)
    }

    @Test fun `an app that was open when the message came has it posted, so the push that follows has nothing left to add`() {
        val m = n("m1", "default", at = 5000)
        // The open app posts it and marks it seen; the push's wake then asks from there and the bridge has nothing newer.
        val seen = newestAt(listOf(m), 1000)
        assertEquals(5000L, seen)
        assertEquals(1, planNotifications("b", postedWhileOpen(listOf(m), true)).size)
        val wake = wakeOutcome(listOf(WakeFetch("b", true, emptyList())), appVisible = true)
        assertTrue(wake.show.isEmpty())
        assertFalse(wake.bare)
    }

    @Test fun `a push that finds the message while the app is closed shows it on its priority's channel`() {
        val wake = wakeOutcome(listOf(WakeFetch("b", true, listOf(n("m1", "high", at = 5000)))), appVisible = false)
        val shown = planNotifications("b", wake.show.getValue("b")).single()
        assertEquals(Channels.AGENT_HIGH, shown.channel)
        assertTrue(wakeReport(6000, listOf(WakeFetch("b", true, wake.show.getValue("b"))), wake, 6500).contains("1 shown"))
        // And what it was asked from: the first time, a minute back, so a message sent just before the wake isn't missed.
        assertEquals(940_000L, watchSince(0, 1_000_000))
    }

    @Test fun `switches saved by an older build, with no agent key, still let agent messages through`() {
        val old = JSONObject("""{"kinds":{"waiting":true,"finished":true,"pr":true,"review":true},"quiet":false,"groves":{}}""")
        val prefs = NoticePrefs.from(old)
        assertEquals(true, prefs.kinds["agent"])
        assertTrue(Settings.decode("""{"kinds":{"waiting":true,"finished":false}}""").notifyKinds.getValue("agent"))
        // What is sent back to the bridge says agent is on, rather than leaving it to a default.
        assertEquals(true, prefs.toJson().getJSONObject("kinds").getBoolean("agent"))
        assertEquals(true, Settings.decode(null).notifyPrefs().getJSONObject("kinds").getBoolean("agent"))
    }

    @Test fun `the open app's watch carries the subscription, and without one is the plain watch`() {
        assertEquals("""{"t":"notices.watch"}""", noticesWatch(null))
        val m = JSONObject(noticesWatch("sub-1"))
        assertEquals("notices.watch", m.getString("t"))
        assertEquals("sub-1", m.getString("sub"))
        assertTrue(m.getBoolean("live"))
        assertFalse(m.has("since"))
        assertEquals(5000L, JSONObject(noticesWatch("sub-1", 5000)).getLong("since"))
    }
}
