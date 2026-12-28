package com.jjrpf.grovemobile.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// `usage` answers in the shape docs/bridge-protocol.md#usage describes, with made-up values.
class UsageTest {
    private val desk = """{"t":"usage","id":"usage-1","machine":"Desk","at":"2026-12-13T12:00:00.000Z","days":7,"since":"2026-12-07",
      "today":{"input":1200,"output":340,"cacheRead":98000,"cacheCreate":4100,"responses":12,"costUsd":0.31},
      "total":{"input":9000,"output":2500,"cacheRead":640000,"cacheCreate":30000,"responses":80,"costUsd":2.1},
      "byDay":[{"day":"2026-12-12","input":7800,"output":2160,"cacheRead":542000,"cacheCreate":25900,"responses":68,"costUsd":1.79},
               {"day":"2026-12-13","input":1200,"output":340,"cacheRead":98000,"cacheCreate":4100,"responses":12,"costUsd":0.31}],
      "byAgent":[{"agent":"claude","input":9000,"output":2500,"cacheRead":640000,"cacheCreate":30000,"responses":80,"costUsd":2.1}],
      "byModel":[{"agent":"claude","model":"claude-sonnet-5-5","input":9000,"output":2500,"cacheRead":640000,"cacheCreate":30000,"responses":80,"costUsd":2.1}],
      "byRepo":[{"repo":"app","input":9000,"output":2500,"cacheRead":640000,"cacheCreate":30000,"responses":80,"costUsd":2.1}],
      "byWorktree":[{"repo":"app","worktree":"app/GH-12-Widget","input":9000,"output":2500,"cacheRead":640000,"cacheCreate":30000,"responses":80,"costUsd":2.1}],
      "unpriced":[],"limits":{"fiveHour":{"pct":42,"resetsAt":1796000000},"sevenDay":{"pct":18},"at":1795990000000},"future":{"x":1}}"""

    private val lab = """{"t":"usage","id":"usage-2","machine":"Lab","at":"2026-12-13T12:00:01.000Z","days":7,"since":"2026-12-07",
      "today":{"input":100,"output":50,"cacheRead":900,"cacheCreate":0,"responses":2,"costUsd":0.05},
      "total":{"input":1000,"output":500,"cacheRead":9000,"cacheCreate":0,"responses":10,"costUsd":0.9},
      "byDay":[{"day":"2026-12-11","input":900,"output":450,"cacheRead":8100,"cacheCreate":0,"responses":8,"costUsd":0.85},
               {"day":"2026-12-13","input":100,"output":50,"cacheRead":900,"cacheCreate":0,"responses":2,"costUsd":0.05}],
      "byAgent":[{"agent":"claude","input":600,"output":300,"cacheRead":9000,"cacheCreate":0,"responses":6,"costUsd":0.6},
                 {"agent":"opencode","input":400,"output":200,"cacheRead":0,"cacheCreate":0,"responses":4,"costUsd":0.3}],
      "byModel":[{"agent":"claude","model":"claude-sonnet-5-5","input":600,"output":300,"cacheRead":9000,"cacheCreate":0,"responses":6,"costUsd":0.6},
                 {"agent":"opencode","model":"some-local-model","input":400,"output":200,"cacheRead":0,"cacheCreate":0,"responses":4,"costUsd":0}],
      "byRepo":[{"repo":"app","input":1000,"output":500,"cacheRead":9000,"cacheCreate":0,"responses":10,"costUsd":0.9}],
      "byWorktree":[{"repo":"app","worktree":"app/GH-12-Widget","input":1000,"output":500,"cacheRead":9000,"cacheCreate":0,"responses":10,"costUsd":0.9}],
      "unpriced":["some-local-model"],"limits":{"fiveHour":{"pct":42,"resetsAt":1796000000},"sevenDay":{"pct":18},"at":1795999000000}}"""

    private fun answered(name: String, text: String, id: String) = MachineState(name, Usage.answerOf(text, id)!!)

    @Test fun `an answer is read with every count, and only for the request it answers`() {
        val s = Usage.answerOf(desk, "usage-1") as UsageState.Answered
        val u = s.usage
        assertEquals("Desk", u.machine)
        assertEquals(7, u.days)
        assertEquals(UsageBucket(9000, 2500, 640000, 30000, 80, 2.1), u.total)
        assertEquals(listOf("2026-12-12", "2026-12-13"), u.byDay.map { it.name })
        assertEquals(UsageRow("claude-sonnet-5-5", "claude", u.total), u.byModel[0])
        assertEquals("app", u.byWorktree[0].sub)
        assertEquals(LimitWindow(42.0, 1796000000), u.limits?.fiveHour)
        assertEquals(1795990000000, u.limits?.at)
        // Another request's answer, or a message about something else, isn't this one's.
        assertNull(Usage.answerOf(desk, "usage-9"))
        assertNull(Usage.answerOf("""{"t":"ok","id":"usage-1"}""", "usage-1"))
        assertNull(Usage.answerOf(desk, ""))
    }

    @Test fun `a bridge without usage says to update it, and a failed read says why`() {
        val old = Usage.answerOf("""{"t":"error","id":"usage-3","message":"unknown message usage.summary"}""", "usage-3")
        assertEquals(UsageState.Missing("Its bridge is too old to report usage: update it."), old)
        val failed = Usage.answerOf("""{"t":"usage","id":"usage-4","machine":"Desk","error":"EACCES"}""", "usage-4")
        assertEquals(UsageState.Missing("Its usage couldn't be read: EACCES"), failed)
    }

    @Test fun `machines merge by summing counts and keying rows by name`() {
        val t = Usage.merge(listOf(answered("Desk", desk, "usage-1"), answered("Lab", lab, "usage-2"), MachineState("Away", UsageState.Missing("Offline: no route"))))
        assertEquals(UsageBucket(10000, 3000, 649000, 30000, 90, 3.0), t.total.copy(costUsd = Math.round(t.total.costUsd * 100) / 100.0))
        assertEquals(14L, t.today.responses)
        assertEquals(2, t.counted)
        // Days oldest first, the same day from two machines added up.
        assertEquals(listOf("2026-12-11", "2026-12-12", "2026-12-13"), t.byDay.map { it.name })
        assertEquals(103640L + 1050, t.byDay.last().usage.tokens)
        // claude on both machines is one row; opencode only on Lab.
        assertEquals(listOf("claude", "opencode"), t.byAgent.map { it.name })
        assertEquals(listOf("Desk", "Lab"), t.byAgent[0].machines)
        assertEquals(listOf("Lab"), t.byAgent[1].machines)
        assertEquals(86L, t.byAgent[0].usage.responses)
        // A model is keyed by its agent and its id.
        assertEquals(2, t.byModel.size)
        assertEquals("claude-sonnet-5-5" to "claude", t.byModel[0].name to t.byModel[0].sub)
        assertEquals(listOf("app/GH-12-Widget"), t.byWorktree.map { it.name })
        assertEquals(listOf("some-local-model"), t.unpriced)
        // Every machine has a line; one that couldn't answer says why.
        assertEquals(listOf("Desk", "Lab", "Away"), t.machines.map { it.name })
        assertEquals("Offline: no route", t.machines[2].why)
        assertNull(t.machines[2].total)
    }

    @Test fun `the cache hit rate is worked out from the sums`() {
        val t = Usage.merge(listOf(answered("Desk", desk, "usage-1"), answered("Lab", lab, "usage-2")))
        // cacheRead / (input + cacheRead + cacheCreate), over both machines
        assertEquals(649000.0 / (10000 + 649000 + 30000), t.total.hitRate!!, 1e-12)
        assertEquals("94%", Usage.rate(t.total.hitRate))
        assertNull(UsageBucket(output = 5).hitRate)
        assertEquals("–", Usage.rate(null))
    }

    @Test fun `two machines on one account show its plan limits once, with the newer reading`() {
        val t = Usage.merge(listOf(answered("Desk", desk, "usage-1"), answered("Lab", lab, "usage-2")))
        assertEquals(1, t.accounts.size)
        assertEquals(listOf("Desk", "Lab"), t.accounts[0].machines)
        assertEquals(1795999000000, t.accounts[0].limits.at)
        // Different windows are different accounts.
        val other = PlanLimits(fiveHour = LimitWindow(7.0, 1796001000))
        val accounts = Usage.accounts(listOf("Desk" to t.accounts[0].limits, "Box" to other, "Bare" to PlanLimits()))
        assertEquals(listOf(listOf("Desk"), listOf("Box")), accounts.map { it.machines })
    }

    @Test fun `a worktree's usage is found on each machine that ran it`() {
        val ms = listOf(answered("Desk", desk, "usage-1"), answered("Lab", lab, "usage-2"), MachineState("Away", UsageState.Asking))
        val (per, sum) = Usage.worktree(ms, Usage.worktreeOf("app", "GH-12-Widget"))
        assertEquals(listOf("Desk", "Lab"), per.map { it.name })
        assertEquals(90L, sum.responses)
        assertTrue(Usage.worktree(ms, "app/nothing").first.isEmpty())
    }

    @Test fun `the request asks for a window of 1 to 90 days`() {
        val m = JSONObject(Usage.summary("usage-5", 365, force = true))
        assertEquals("usage.summary", m.getString("t"))
        assertEquals("usage-5", m.getString("id"))
        assertEquals(90, m.getInt("days"))
        assertTrue(m.getBoolean("force"))
        assertEquals(1, JSONObject(Usage.summary("u", 0)).getInt("days"))
    }

    @Test fun `numbers read as a person would say them`() {
        assertEquals("980", Usage.tokens(980))
        assertEquals("1.2k", Usage.tokens(1234))
        assertEquals("12k", Usage.tokens(12_300))
        assertEquals("3.4M", Usage.tokens(3_400_000))
        assertEquals("$0", Usage.cost(0.0))
        assertEquals("<$0.01", Usage.cost(0.004))
        assertEquals("$2.10", Usage.cost(2.1))
        assertEquals("$1,235", Usage.cost(1234.6))
        val now = 1_796_000_000_000L
        assertEquals("resets in 42 min", Usage.resets(1_796_000_000L + 41 * 60 + 30, now))
        assertEquals("resets in 3 h 5 min", Usage.resets(1_796_000_000L + 3 * 3600 + 5 * 60, now))
        assertEquals("resets in 4 days", Usage.resets(1_796_000_000L + 4 * 86_400, now))
        assertEquals("resets now", Usage.resets(1_795_999_000L, now))
        assertEquals("", Usage.resets(null, now))
        assertEquals("as of 5 min ago", Usage.asOf(now - 5 * 60_000, now))
        assertEquals("1.2k tokens · 50% cached · 3 responses", Usage.detail(UsageBucket(input = 300, output = 200, cacheRead = 500, cacheCreate = 200, responses = 3)))
    }

    @Test fun `usage is split by provider, with models and plan limits under their own plan`() {
        val t = Usage.merge(listOf(answered("Desk", desk, "usage-1"), answered("Lab", lab, "usage-2")))
        val plans = Usage.plans(t)
        assertEquals(listOf("claude", "opencode"), plans.map { it.agent })
        assertEquals(listOf("Claude", "OpenCode"), plans.map { it.label })
        // An older bridge sends no plans: the cards are as they were.
        assertTrue(plans.all { it.split.isEmpty() && it.unsplit == null })
        assertEquals(listOf("claude-sonnet-5-5"), plans[0].models.map { it.name })
        assertEquals(listOf("some-local-model"), plans[1].models.map { it.name })
        // Limits are Claude Code's: they sit under Claude, never under another provider.
        assertEquals(1, plans[0].accounts.size)
        assertTrue(plans[1].accounts.isEmpty())
    }

    // A machine that used two plans (`work` and `default`) of Claude and of Antigravity (`byAccount`).
    // [workPct] is what `work`'s five hours read, in its plan and in the status line's `limits`.
    private fun split(machine: String, at: Long, workPct: Int) = """{"t":"usage","id":"$machine","machine":"$machine","days":7,
      "total":{"input":800,"output":200,"responses":8,"costUsd":0.8},
      "byAgent":[{"agent":"claude","input":500,"output":100,"responses":5,"costUsd":0.5},{"agent":"agy","input":300,"output":100,"responses":3,"costUsd":0.3}],
      "limits":{"fiveHour":{"pct":$workPct,"resetsAt":1796000000},"at":$at},
      "byAccount":[
        {"agent":"claude","account":"work","name":"work","input":400,"output":80,"responses":4,"costUsd":0.4,"today":{"input":40,"responses":1,"costUsd":0.04},
         "limits":{"at":$at,"windows":[{"id":"fiveHour","pct":$workPct,"resetsAt":1796000000},{"id":"spend","pct":5,"usedUsd":1,"limitUsd":20,"period":"month"}]},"future":1},
        {"agent":"claude","account":"default","name":"Default","input":100,"output":20,"responses":1,"costUsd":0.1,"today":{}},
        {"agent":"agy","account":"work","name":"work","input":200,"output":60,"responses":2,"costUsd":0.2,"today":{}},
        {"agent":"agy","account":"default","name":"Default","input":100,"output":40,"responses":1,"costUsd":0.1,"today":{},
         "limits":{"at":$at,"windows":[{"id":"gemini-weekly","pct":6.2},{"id":"no-pct"}]}}
      ]}"""

    @Test fun `each plan of an agent has its own numbers and limits, added up across machines`() {
        val t = Usage.merge(listOf(answered("Desk", split("Desk", 1_000, 30), "Desk"), answered("Lab", split("Lab", 2_000, 35), "Lab")))
        val (claude, agy) = Usage.plans(t).let { p -> p.first { it.agent == "claude" } to p.first { it.agent == "agy" } }
        assertEquals("Antigravity", agy.label)
        assertEquals(listOf("work", "Default"), claude.split.map { it.name })
        val work = claude.split[0]
        assertEquals(UsageBucket(input = 800, output = 160, responses = 8, costUsd = 0.8), work.usage)
        assertEquals(2L, work.today.responses)
        assertEquals(listOf("Desk", "Lab"), work.machines)
        // The reading reported last.
        assertEquals(2_000L, work.at)
        assertEquals(listOf("fiveHour", "spend"), work.windows.map { it.id })
        assertEquals(35.0, work.windows[0].window.pct, 0.0)
        // The same account name under another agent is another plan.
        assertEquals(listOf("work", "Default"), agy.split.map { it.name })
        assertEquals(listOf("gemini-weekly"), agy.split[1].windows.map { it.id })
        assertEquals("gemini-weekly", Usage.windowLabel("gemini-weekly"))
        assertEquals("Weekly", Usage.windowLabel("sevenDay"))
        // The plans carry the limits, so the status line's reading isn't drawn a second time.
        assertTrue(claude.accounts.isEmpty())
        assertNull(claude.unsplit)
    }

    @Test fun `what a machine didn't split is shown as that, with its own limits`() {
        val t = Usage.merge(listOf(answered("Desk", split("Desk", 1_000, 30), "Desk"), answered("Lab", lab, "usage-2")))
        val claude = Usage.plans(t).first { it.agent == "claude" }
        assertEquals(listOf("work", "Default"), claude.split.map { it.name })
        assertEquals(6L, claude.unsplit?.usage?.responses)
        assertEquals(listOf("Lab"), claude.unsplit?.machines)
        // Lab's limits are in no plan; Desk's are in work's.
        assertEquals(listOf(listOf("Lab")), claude.accounts.map { it.machines })
        // Plans without limits leave the machine's reading where it was.
        val bare = split("Desk", 1_000, 30).replace("\"windows\"", "\"none\"")
        assertEquals(listOf(listOf("Desk")), Usage.plans(Usage.merge(listOf(answered("Desk", bare, "Desk")))).first { it.agent == "claude" }.accounts.map { it.machines })
    }

    @Test fun `one plan of an agent is not named`() {
        val one = """{"t":"usage","id":"u","byAgent":[{"agent":"agy","input":10,"responses":1}],
          "byAccount":[{"agent":"agy","account":"work","name":"work","input":10,"responses":1,"today":{}}]}"""
        val plan = Usage.plans(Usage.merge(listOf(answered("Desk", one, "u")))).single()
        assertTrue(plan.split.isEmpty())
        assertNull(plan.unsplit)
    }

    @Test fun `an only plan shows its limits, whatever the agent, and once`() {
        val one = """{"t":"usage","id":"u","byAgent":[{"agent":"claude","input":20,"responses":1},{"agent":"agy","input":10,"responses":1}],
          "limits":{"fiveHour":{"pct":40,"resetsAt":1796000000}},
          "byAccount":[
            {"agent":"claude","account":"work","name":"work","input":20,"responses":1,"limits":{"at":5,"windows":[{"id":"fiveHour","pct":40,"resetsAt":1796000000}]}},
            {"agent":"agy","account":"default","name":"Default","input":10,"responses":1,"limits":{"at":5,"windows":[{"id":"gemini-weekly","pct":6}]}}]}"""
        val (claude, agy) = Usage.plans(Usage.merge(listOf(answered("Desk", one, "u")))).let { it[0] to it[1] }
        assertTrue(agy.split.isEmpty())
        assertEquals(listOf("gemini-weekly"), agy.lone?.windows?.map { it.id })
        assertEquals(listOf("fiveHour"), claude.lone?.windows?.map { it.id })
        // The status line read the same account: not a second set of bars.
        assertTrue(claude.accounts.isEmpty())
    }

    @Test fun `one account's limits are drawn once when a reading has fewer windows`() {
        val five = LimitWindow(30.0, 1796000000)
        val week = LimitWindow(10.0, 1796500000)
        val spend = LimitWindow(5.0)
        val merged = Usage.accounts(listOf("Desk" to PlanLimits(five, week, at = 1), "Lab" to PlanLimits(five, at = 2)))
        assertEquals(listOf(listOf("Desk", "Lab")), merged.map { it.machines })
        assertEquals(PlanLimits(five, week, at = 2), merged[0].limits)
        // The same five hours with another week is another account; without a reset time there is too little to say.
        assertEquals(2, Usage.accounts(listOf("Desk" to PlanLimits(five, week), "Lab" to PlanLimits(five, LimitWindow(80.0, 1796500000)))).size)
        assertEquals(2, Usage.accounts(listOf("Desk" to PlanLimits(LimitWindow(0.0)), "Lab" to PlanLimits(LimitWindow(0.0), spend = spend))).size)
        // A plan and the status line: the plan keeps the windows only the status line had.
        val text = """{"t":"usage","id":"u","byAgent":[{"agent":"claude","input":30,"responses":2}],
          "limits":{"fiveHour":{"pct":30,"resetsAt":1796000000},"sevenDay":{"pct":10,"resetsAt":1796500000}},
          "byAccount":[
            {"agent":"claude","account":"work","name":"work","input":20,"responses":1,"limits":{"at":5,"windows":[{"id":"fiveHour","pct":30,"resetsAt":1796000000},{"id":"spend","pct":5}]}},
            {"agent":"claude","account":"default","name":"Default","input":10,"responses":1}]}"""
        val claude = Usage.plans(Usage.merge(listOf(answered("Desk", text, "u")))).single()
        assertEquals(listOf("fiveHour", "sevenDay", "spend"), claude.split[0].windows.map { it.id })
        assertTrue(claude.accounts.isEmpty())
        // A reading no plan carries (an account unused in the window) stays.
        val other = text.replaceFirst("\"pct\":30", "\"pct\":77")
        assertEquals(1, Usage.plans(Usage.merge(listOf(answered("Desk", other, "u")))).single().accounts.size)
    }

    @Test fun `plans show without a row in By agent`() {
        val text = """{"t":"usage","id":"u","byAgent":[],"limits":{"fiveHour":{"pct":1,"resetsAt":1796000000}},
          "byAccount":[
            {"agent":"claude","account":"work","name":"work","input":20,"responses":1},
            {"agent":"claude","account":"default","name":"Default","input":10,"responses":1}]}"""
        val claude = Usage.plans(Usage.merge(listOf(answered("Desk", text, "u")))).single()
        assertEquals(listOf("work", "Default"), claude.split.map { it.name })
        assertEquals(30L, claude.usage.input)
        assertEquals(1, claude.accounts.size)
    }
}
