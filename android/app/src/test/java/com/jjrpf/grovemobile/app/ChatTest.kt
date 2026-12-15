package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Chat messages in the shape docs/bridge-protocol.md describes, with made-up values.
class ChatTest {
    private val first = """{"t":"chat","pane":"w1:p1","reset":true,"guessed":false,"meta":{"model":"m-1","context":12345,"totals":{}},"items":[
        {"id":"u1","kind":"user","text":"Run the tests","ts":"2026-11-28T09:00:00Z","new":"field"},
        {"id":"a1:0","kind":"tool","tool":"Bash","summary":"bun test","detail":"bun test"},
        {"id":"a1:1","kind":"assistant","text":"All **12** pass."}]}"""

    private fun items(s: String) = parseChatMessage(s) as ChatMsg.Items

    @Test fun `a chat message gives its items, a tool call with no result yet, and fields it doesn't know are ignored`() {
        val m = items(first)
        assertTrue(m.reset)
        assertEquals(listOf("user", "tool", "assistant"), m.items.map { it.kind })
        assertNull(m.items[1].resultOk)
        assertEquals("bun test", m.items[1].summary)
        assertEquals(ChatMeta("m-1", 12345), m.meta)
    }

    @Test fun `a changed item replaces itself in place and a new one goes last`() {
        var s = ChatState().apply(items(first))
        s = s.apply(items("""{"t":"chat","pane":"w1:p1","reset":false,"items":[
            {"id":"a1:0","kind":"tool","tool":"Bash","summary":"bun test","result":{"ok":true,"text":"12 pass"}},
            {"id":"a2:0","kind":"assistant","text":"Done."}]}"""))
        assertEquals(listOf("u1", "a1:0", "a1:1", "a2:0"), s.items.map { it.id })
        assertEquals(true, s.items[1].resultOk)
        assertEquals("12 pass", s.items[1].resultText)
        assertEquals("m-1", s.meta?.model) // meta stays when a message has none
    }

    @Test fun `a reset replaces everything and counts, so the screen can jump to the end`() {
        val s = ChatState().apply(items(first))
        val r = s.apply(items("""{"t":"chat","pane":"w1:p1","reset":true,"items":[{"id":"n1","kind":"user","text":"hi"}]}"""))
        assertEquals(listOf("n1"), r.items.map { it.id })
        assertEquals(s.resets + 1, r.resets)
        assertEquals("No messages yet.", ChatState().apply(items("""{"t":"chat","pane":"p","reset":true,"items":[]}""")).note)
    }

    @Test fun `a queued message waits under the transcript until the agent picks it up, then moves in`() {
        var s = ChatState().apply(items(first))
        s = s.apply(items("""{"t":"chat","pane":"p","reset":false,"items":[{"id":"q1","kind":"user","text":"next","queued":true}]}"""))
        assertEquals(listOf("q1"), s.queued.map { it.id })
        assertFalse(s.items.any { it.id == "q1" })
        s = s.apply(items("""{"t":"chat","pane":"p","reset":false,"removed":["q1"],"items":[{"id":"u2","kind":"user","text":"next"}]}"""))
        assertTrue(s.queued.isEmpty())
        assertEquals("u2", s.items.last().id)
    }

    @Test fun `a guessed conversation says so`() {
        assertTrue(ChatState().apply(items("""{"t":"chat","pane":"p","reset":true,"guessed":true,"items":[{"id":"a","kind":"user","text":"x"}]}""")).note.contains("newest conversation"))
    }

    @Test fun `the unavailable states keep their sentence, and a prompt reads its options`() {
        val u = parseChatMessage("""{"t":"chat.unavailable","pane":"p","reason":"Waiting for the transcript.","waiting":true}""") as ChatMsg.Unavailable
        assertTrue(u.waiting)
        assertEquals("Waiting for the transcript.", ChatState().unavailable(u.reason).note)
        val p = parseChatMessage("""{"t":"prompt","pane":"p","prompt":{"context":"Proceed?","options":[{"index":0,"label":"Yes"},{"index":1,"label":"No"}],"selected":0}}""") as ChatMsg.Prompt
        assertEquals(listOf("Yes", "No"), p.prompt!!.options.map { it.label })
        assertNull((parseChatMessage("""{"t":"prompt","pane":"p","prompt":null}""") as ChatMsg.Prompt).prompt)
        assertTrue((parseChatMessage("""{"t":"prompt","pane":"p","prompt":{"context":"c","options":[],"selected":0}}""") as ChatMsg.Prompt).prompt!!.options.isEmpty())
    }

    @Test fun `cards are drawn from their fields, and one of a type we don't know shows its text`() {
        val c = items("""{"t":"chat","pane":"p","reset":false,"items":[
            {"id":"c1","kind":"card","card":{"type":"context","model":"m-1","used":"20k","total":"200k","pct":10,"categories":[{"name":"Messages","tokens":"5k","pct":2.5}]}},
            {"id":"c2","kind":"card","card":{"type":"usage","plan":"Pro","limits":[{"label":"Session (all models)","pct":42.4,"resets":"3pm"}],"breakdown":[]}},
            {"id":"c3","kind":"card","card":{"type":"output","command":"/cost","text":"Total: 1"}},
            {"id":"c4","kind":"card","card":{"type":"someday","text":"hello"}}]}""").items.map { it.card!! }
        assertEquals(10, c[0].pct)
        assertEquals("Messages" to "5k · 2%", c[0].rows[0])
        assertEquals("Session" to "42% · resets 3pm", c[1].rows[0])
        assertEquals("/cost", c[2].title)
        assertEquals("hello", c[3].text)
    }

    @Test fun `a message that isn't about chat is not one`() {
        assertNull(parseChatMessage("""{"t":"session","view":{}}"""))
        assertNull(parseChatMessage("not json"))
    }

    @Test fun `sending puts the attachments first, and only a slash command to an agent clears its box`() {
        assertEquals("@/up/a.png @/up/b.txt look", ChatSend.text("  look ", listOf("/up/a.png", "/up/b.txt")))
        assertEquals("@/up/a.png", ChatSend.text("", listOf("/up/a.png")))
        assertNull(ChatSend.text("   ", emptyList()))
        assertTrue(ChatSend.clears("/cost", "Claude"))
        assertFalse(ChatSend.clears("/cost", "shell"))
        assertFalse(ChatSend.clears("hello", "claude"))
        val j = org.json.JSONObject(ChatSend.message("chat-7", "w1:p1", "hi", "claude"))
        assertEquals("send", j.getString("t")); assertEquals("chat-7", j.getString("id")); assertTrue(j.getBoolean("submit")); assertFalse(j.getBoolean("clear"))
    }

    @Test fun `uploads answer with a path or the bridge's own words`() {
        assertEquals("/up/x.png" to null, readUploadAnswer(200, """{"path":"/up/x.png","name":"x.png","bytes":3,"image":true}"""))
        assertEquals(null to "That file is too large (25 MB max).", readUploadAnswer(413, """{"error":"That file is too large (25 MB max)."}"""))
        assertEquals(null to "Upload failed (403)", readUploadAnswer(403, "Bad origin"))
    }

    @Test fun `the phone names its own attachments and knows which are pictures`() {
        assertEquals("photo-20260102-030405.jpg", AttachNames.photo("20260102-030405"))
        assertEquals("pasted-20260102-030405.png", AttachNames.pasted("image/png", "20260102-030405"))
        assertEquals("pasted-20260102-030405-2.jpg", AttachNames.pasted("IMAGE/JPEG; charset=x", "20260102-030405", 2))
        assertEquals("pasted-s.bin", AttachNames.pasted("application/x-unknown", "s"))
        assertTrue(AttachNames.isImage("Screenshot.PNG")); assertTrue(AttachNames.isImage("image/webp"))
        assertFalse(AttachNames.isImage("notes.txt")); assertFalse(AttachNames.isImage("noext"))
    }

    @Test fun `markdown reads code, bold, italics, links, lists, headings and quotes`() {
        val b = ChatMarkdown.blocks("# Title\n\nSome `code`, **bold**, *it* and [a link](https://example.test/x).\n\n- one\n- two\n\n1. first\n\n> quoted\n\n```kt\nval x = 1\n```")
        assertEquals(Block.Heading(1, listOf(Span("Title"))), b[0])
        val spans = (b[1] as Block.Para).spans
        assertTrue(spans.contains(Span("code", code = true)))
        assertTrue(spans.contains(Span("bold", bold = true)))
        assertTrue(spans.contains(Span("it", italic = true)))
        assertTrue(spans.contains(Span("a link", link = "https://example.test/x")))
        assertEquals(listOf(false, true), listOf((b[2] as Block.Items).ordered, (b[3] as Block.Items).ordered))
        assertEquals(2, (b[2] as Block.Items).items.size)
        assertTrue(b[4] is Block.Quote)
        assertEquals(Block.Code("val x = 1", "kt"), b[5])
        assertEquals(listOf(Span("2 * 3 * 4")), ChatMarkdown.spans("2 * 3 * 4"))
    }

    private val cmds = listOf(
        SlashCommand("compact", "Free up context", "builtin"), SlashCommand("cost", "Show cost", "builtin"),
        SlashCommand("finish-ticket", "Open the PR for this ticket", "skill"), SlashCommand("review-pr", "Review the compact diff", "skill"),
        SlashCommand("finish-ticket", "duplicate", "command"),
    )

    @Test fun `the bridge's commands answer is read, and a pane's other answers are told apart`() {
        val m = parseChatMessage("""{"t":"commands","pane":"w1:p1","commands":[{"name":"cost","description":"Show cost","kind":"builtin","x":1},{"name":"","description":"","kind":"skill"}]}""") as ChatMsg.Commands
        assertEquals("w1:p1", m.pane)
        assertEquals(listOf(SlashCommand("cost", "Show cost", "builtin")), m.commands)
        assertEquals("""{"t":"commands","pane":"w1:p1"}""", ChatSend.commands("w1:p1"))
    }

    @Test fun `the menu opens on a lone slash word and closes once there is a space or no slash`() {
        assertEquals("", SlashMenu.query("/"))
        assertEquals("fin", SlashMenu.query("/fin"))
        assertNull(SlashMenu.query("/finish-ticket GH-1"))
        assertNull(SlashMenu.query("hello /fin"))
        assertNull(SlashMenu.query(""))
        assertTrue(SlashMenu.suggest(cmds, null).isEmpty())
    }

    @Test fun `suggestions put prefix matches first, then name, then description matches, without repeats`() {
        assertEquals(listOf("compact", "cost", "finish-ticket", "review-pr"), SlashMenu.suggest(cmds, "").map { it.name })
        assertEquals(listOf("compact", "review-pr"), SlashMenu.suggest(cmds, "COMP").map { it.name })
        assertEquals(listOf("finish-ticket", "review-pr"), SlashMenu.suggest(cmds, "i").map { it.name })
        assertEquals(listOf("compact", "review-pr"), SlashMenu.suggest(cmds, "compact").map { it.name })
        assertTrue(SlashMenu.suggest(cmds, "zzz").isEmpty())
        assertEquals(SlashMenu.MAX, SlashMenu.suggest((1..20).map { SlashCommand("c$it", "", "command") }, "").size)
    }

    @Test fun `picking a command puts it in the box with a space, once`() {
        assertEquals("/review-pr ", SlashMenu.insert(SlashCommand("review-pr", "", "skill")))
        assertEquals("/model ", SlashMenu.insert(SlashCommand("/model", "", "builtin")))
    }
}
