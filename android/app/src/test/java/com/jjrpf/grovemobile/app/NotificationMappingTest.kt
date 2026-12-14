package com.jjrpf.grovemobile.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

// From a bridge's notices to the phone's notifications, and what a push wake-up ends in. Made-up values.
class NotificationMappingTest {
    private fun n(id: String, kind: String, tag: String, at: Long, pane: String? = null, url: String? = null, grove: String = "desk", groveName: String = "Desk") =
        Notice(id, kind, kind, grove, groveName, "$kind $id", "body $id", tag, pane, url, at)

    private val waiting = n("a", "waiting", "agent:herdr:w1:p1", 1000, pane = "w1:p1")
    private val approved = n("b", "pr", "pr:https://example.test/pr/7", 2000, url = "https://example.test/pr/7")
    private val review = n("c", "review", "pr:https://example.test/pr/9", 3000, url = "https://example.test/pr/9")

    @Test fun `an agent waiting on you is urgent and opens its pane`() {
        val p = planNotifications("b1", listOf(waiting)).single()
        assertEquals(Channels.NEEDS_YOU, p.channel)
        assertEquals(Tap.PaneOf("b1", "w1:p1"), p.tap)
        assertEquals("b1/agent:herdr:w1:p1", p.key)
        assertEquals("waiting a", p.shown.title)
        assertFalse(p.summary)
    }

    @Test fun `PR changes and review requests are updates and open the PR`() {
        val p = planNotifications("b1", listOf(review)).single()
        assertEquals(Channels.UPDATES, p.channel)
        assertEquals(Tap.Web("https://example.test/pr/9"), p.tap)
        assertEquals(Channels.UPDATES, Channels.of("finished"))
        assertEquals(Channels.UPDATES, Channels.of("pr"))
    }

    @Test fun `a notice with neither pane nor web page opens the bridge, and a non-https url is not opened`() {
        assertEquals(Tap.BridgeOf("b1"), planNotifications("b1", listOf(n("d", "pr", "x", 1, url = "http://example.test/"))).single().tap)
    }

    @Test fun `several make one each plus a summary, on the most urgent channel among them`() {
        val plan = planNotifications("b1", listOf(approved, waiting, review))
        assertEquals(4, plan.size)
        val sum = plan.last()
        assertTrue(sum.summary)
        assertEquals("b1/summary", sum.key)
        assertEquals(Channels.NEEDS_YOU, sum.channel)
        assertEquals("3 updates", sum.shown.title)
        assertEquals(listOf("waiting a", "pr b", "review c"), sum.lines) // oldest first
        assertEquals(Channels.UPDATES, planNotifications("b1", listOf(approved, review)).last().channel)
    }

    @Test fun `the same thing twice is one notification, the newer, and keys differ per bridge`() {
        val finished = n("e", "finished", "agent:herdr:w1:p1", 5000, pane = "w1:p1")
        val plan = planNotifications("b1", listOf(waiting, finished))
        assertEquals(1, plan.size)
        assertEquals(Channels.UPDATES, plan.single().channel)
        assertTrue(planNotifications("b2", listOf(waiting)).single().key != planNotifications("b1", listOf(waiting)).single().key)
    }

    @Test fun `with notices from two groves every title says which`() {
        val wsl = n("f", "waiting", "agent:herdr:wsl/w2:p1", 6000, pane = "wsl/w2:p1", grove = "wsl", groveName = "WSL")
        val plan = planNotifications("b1", listOf(waiting, wsl))
        assertEquals(listOf("Desk · waiting a", "WSL · waiting f"), plan.filter { !it.summary }.map { it.shown.title })
        assertEquals(Tap.PaneOf("b1", "wsl/w2:p1"), plan[1].tap)
    }

    @Test fun `nothing to show is no notification`() {
        assertTrue(planNotifications("b1", emptyList()).isEmpty())
    }

    // ---- a push wake-up ---------------------------------------------------------------------

    @Test fun `a wake-up shows what each reachable bridge gave`() {
        val o = wakeOutcome(listOf(WakeFetch("b1", true, listOf(waiting)), WakeFetch("b2", false, emptyList())), appVisible = false)
        assertEquals(mapOf("b1" to listOf(waiting)), o.show)
        assertFalse(o.bare)
    }

    @Test fun `nothing reached and nothing shown says only that something happened`() {
        assertTrue(wakeOutcome(listOf(WakeFetch("b1", false, emptyList())), appVisible = false).bare)
    }

    @Test fun `a bridge that answered with nothing new means it was seen already, so no wordless notification`() {
        // The bug this fixes: the app had shown it while open, and the push still said "something needs a look".
        assertFalse(wakeOutcome(listOf(WakeFetch("b1", true, emptyList())), appVisible = false).bare)
        assertFalse(wakeOutcome(listOf(WakeFetch("b1", false, emptyList())), appVisible = true).bare) // the person is in the app
        assertFalse(wakeOutcome(emptyList(), appVisible = false).bare)
    }

    @Test fun `the last push is described for checking delivery on a real phone`() {
        val utc = TimeZone.getTimeZone("UTC")
        val shown = WakeOutcome(mapOf("b1" to listOf(waiting.copy(at = 10_000))), false)
        assertEquals("Last push 00:00:12: 1 shown, 2.0 s after the change. Took 0.8 s.", wakeReport(12_000, listOf(WakeFetch("b1", true, listOf(waiting))), shown, 12_800, utc))
        val partly = wakeReport(12_000, listOf(WakeFetch("b1", true, listOf(waiting)), WakeFetch("b2", false, emptyList())), shown, 12_800, utc)
        assertTrue(partly, partly.contains("1 bridge not reached"))
        assertTrue(wakeReport(0, listOf(WakeFetch("b1", false, emptyList())), WakeOutcome(emptyMap(), true), 9_000, utc).contains("no bridge could be reached"))
        assertTrue(wakeReport(0, listOf(WakeFetch("b1", true, emptyList())), WakeOutcome(emptyMap(), false), 100, utc).contains("nothing new"))
    }

    // ---- switches -------------------------------------------------------------------------

    @Test fun `switches go to the bridge and back whole, older bridges' answers read as everything on`() {
        val p = NoticePrefs().with("pr", false).withGrove("wsl", false).copy(quietHours = QuietHours(1320, 420, "Europe/Amsterdam"))
        assertEquals(p, NoticePrefs.from(JSONObject(p.toJson().toString())))
        val old = NoticePrefs.from(JSONObject("""{"kinds":{"waiting":true,"finished":true,"pr":true,"review":true},"quiet":false}"""))
        assertEquals(NoticePrefs(), old)
        assertNull(NoticePrefs.from(JSONObject("""{"quietHours":{"from":60,"to":60,"tz":"UTC"}}""")).quietHours)
        assertNull(NoticePrefs.from(JSONObject("""{"quietHours":{"from":-1,"to":60,"tz":"UTC"}}""")).quietHours)
    }

    @Test fun `quiet hours step by half an hour round the clock`() {
        assertEquals("22:00", QuietHours.clock(1320))
        assertEquals("07:30", QuietHours.clock(450))
        assertEquals(0, QuietHours.step(1410, 1))
        assertEquals(1410, QuietHours.step(0, -1))
    }

    // ---- the phone's own blocks ------------------------------------------------------------

    private val fine = DeviceState(permission = true, appNotifications = true, urgentChannel = true, batteryOptimised = false, backgroundRestricted = false)

    @Test fun `nothing is said before notifications are turned on, or when all is well`() {
        assertTrue(deviceProblems(false, fine.copy(permission = false), true).isEmpty())
        assertTrue(deviceProblems(true, fine, true).isEmpty())
    }

    @Test fun `a missing permission is asked for, or sent to the phone's settings once Android won't ask`() {
        val p = deviceProblems(true, fine.copy(permission = false), canAskPermission = true).single()
        assertTrue(p.blocking)
        assertEquals(Fix.AskPermission, p.fix)
        assertEquals(Fix.NotificationSettings, deviceProblems(true, fine.copy(permission = false), canAskPermission = false).single().fix)
    }

    @Test fun `notifications off for the app or its urgent channel block, and battery rules only delay`() {
        assertEquals(Fix.NotificationSettings, deviceProblems(true, fine.copy(appNotifications = false), true).single().fix)
        assertTrue(deviceProblems(true, fine.copy(urgentChannel = false), true).single().blocking)
        val battery = deviceProblems(true, fine.copy(batteryOptimised = true), true).single()
        assertFalse(battery.blocking)
        assertEquals(Fix.BatterySettings, battery.fix)
        assertEquals(Fix.AppDetails, deviceProblems(true, fine.copy(batteryOptimised = true, backgroundRestricted = true), true).single().fix) // the worse one
        val both = deviceProblems(true, fine.copy(permission = false, batteryOptimised = true), true)
        assertEquals(listOf(true, false), both.map { it.blocking }) // blocking first
    }
}
