package com.jjrpf.grovemobile.app

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class MarkdownTest {
    private fun sp(s: String) = ChatMarkdown.spans(s)
    private fun bl(s: String) = ChatMarkdown.blocks(s)

    @Test fun emphasisNestsAndMixes() {
        assertEquals(listOf(Span("a "), Span("b", bold = true), Span(" c")), sp("a **b** c"))
        assertEquals(listOf(Span("x", italic = true)), sp("_x_"))
        assertEquals(listOf(Span("x", bold = true, italic = true)), sp("***x***"))
        assertEquals(listOf(Span("bold ", bold = true), Span("and it", bold = true, italic = true), Span(" more", bold = true)), sp("**bold *and it* more**"))
        assertEquals(listOf(Span("gone", strike = true)), sp("~~gone~~"))
    }

    @Test fun plainSymbolsStayText() {
        assertEquals(listOf(Span("snake_case_name and 2 * 3")), sp("snake_case_name and 2 * 3"))
        assertEquals(listOf(Span("a * b")), sp("a * b"))
        assertEquals(listOf(Span("*not closed")), sp("*not closed"))
    }

    @Test fun codeSpansWinOverEmphasis() {
        assertEquals(listOf(Span("a*b*", code = true)), sp("`a*b*`"))
        assertEquals(listOf(Span("a`b", code = true)), sp("``a`b``"))
        assertEquals(listOf(Span("`open")), sp("`open"))
    }

    @Test fun linksImagesAndUrls() {
        assertEquals(listOf(Span("see "), Span("it", link = "https://e.test/a(b)"), Span(".")), sp("see [it](https://e.test/a(b))."))
        assertEquals(listOf(Span("bold", bold = true, link = "https://e.test")), sp("[**bold**](https://e.test)"))
        assertEquals(listOf(Span("logo", link = "https://e.test/l.png", image = true)), sp("![logo](https://e.test/l.png)"))
        assertEquals(listOf(Span("go "), Span("https://e.test/x", link = "https://e.test/x"), Span(".")), sp("go https://e.test/x."))
        assertEquals(listOf(Span("https://e.test", link = "https://e.test")), sp("<https://e.test>"))
        assertEquals(listOf(Span("[not a link]")), sp("[not a link]"))
    }

    @Test fun escapesAndBreaks() {
        assertEquals(listOf(Span("*literal* [x]")), sp("\\*literal\\* \\[x]"))
        assertEquals(listOf(Span("a\nb")), sp("a  \nb"))
        assertEquals(listOf(Span("a\nb")), sp("a<br>b"))
    }

    @Test fun headingsOfEveryKind() {
        assertEquals(Block.Heading(3, listOf(Span("Three"))), bl("### Three ###")[0])
        assertEquals(Block.Heading(6, listOf(Span("Six"))), bl("###### Six")[0])
        assertEquals(Block.Heading(1, listOf(Span("Under"))), bl("Under\n=====")[0])
        assertEquals(Block.Heading(2, listOf(Span("Under"))), bl("Under\n-----")[0])
        assertEquals(listOf(Block.Para(listOf(Span("#nospace")))), bl("#nospace"))
    }

    @Test fun codeBlocks() {
        assertEquals(listOf(Block.Code("a\n  b", "py")), bl("```py\na\n  b\n```"))
        assertEquals(listOf(Block.Code("x\n```\ny", "")), bl("````\nx\n```\ny\n````"))
        assertEquals(listOf(Block.Code("x")), bl("~~~\nx\n~~~"))
        assertEquals(listOf(Block.Code("half", "")), bl("```\nhalf")) // cut off mid-block
        assertEquals(listOf(Block.Code("a\n\n b")), bl("    a\n\n     b"))
        // Fenced code keeps its tabs (a Makefile needs them); outside it a tab is still indentation.
        assertEquals(listOf(Block.Code("all:\n\tcc -o x x.c\n\t\techo \"a\tb\"", "make")), bl("```make\nall:\n\tcc -o x x.c\n\t\techo \"a\tb\"\n```"))
        assertEquals(listOf(Block.Code("x")), bl("\tx"))
        val inList = bl("- run:\n\t```\n\tgo\tfmt\n\t\tindented\n\t```") .single() as Block.Items
        assertEquals(Block.Code("go\tfmt\n\tindented"), inList.items[0].blocks[1])
    }

    @Test fun listsNestAndNumber() {
        val b = bl("1. one\n2. two\n   - inner a\n   - inner b\n3. three") [0] as Block.Items
        assertTrue(b.ordered); assertEquals(3, b.items.size)
        val inner = b.items[1].blocks.filterIsInstance<Block.Items>().single()
        assertEquals(2, inner.items.size); assertTrue(!inner.ordered)
        val three = bl("3. c\n4. d")[0] as Block.Items
        assertEquals(3, three.start)
        val two = bl("- a\n  - b\n    - c") [0] as Block.Items
        val deep = (two.items[0].blocks[1] as Block.Items).items[0].blocks[1] as Block.Items
        assertEquals(listOf(Span("c")), (deep.items[0].blocks[0] as Block.Para).spans)
    }

    @Test fun listItemsKeepParagraphsAndCode() {
        val l = bl("- first\n\n  more text\n\n  ```\n  code\n  ```\n- second") [0] as Block.Items
        assertEquals(2, l.items.size)
        assertEquals(listOf("Para", "Para", "Code"), l.items[0].blocks.map { it::class.simpleName })
        val lazy = bl("- one\ncontinues\n- two")[0] as Block.Items
        assertEquals(2, lazy.items.size)
        assertEquals(listOf(Span("one\ncontinues")), (lazy.items[0].blocks[0] as Block.Para).spans)
    }

    @Test fun taskLists() {
        val l = bl("- [x] done\n- [ ] todo") [0] as Block.Items
        assertEquals(listOf<Boolean?>(true, false), l.items.map { it.task })
        assertEquals(listOf(Span("done")), (l.items[0].blocks[0] as Block.Para).spans)
    }

    @Test fun quotesNestAndHoldBlocks() {
        val q = bl("> a\n> - x\n> - y\n>\n> > deep") [0] as Block.Quote
        assertTrue(q.blocks[1] is Block.Items)
        assertTrue(q.blocks[2] is Block.Quote)
        assertEquals(1, bl("> lazy\ncontinues").size)
    }

    @Test fun tables() {
        val t = bl("| Name | N |\n|:--|--:|\n| a | 1 |\n| `b|c` | **2** |\n\nafter") 
        val tab = t[0] as Block.Table
        assertEquals(listOf(Align.Start, Align.End), tab.align)
        assertEquals(2, tab.rows.size)
        assertEquals(listOf(Span("b|c", code = true)), tab.rows[1][0])
        assertEquals(listOf(Span("2", bold = true)), tab.rows[1][1])
        assertTrue(t[1] is Block.Para)
        assertEquals(1, bl("a | b\nno table here").size)
    }

    @Test fun rulesAndParagraphs() {
        assertEquals(listOf(Block.Para(listOf(Span("a"))), Block.Rule, Block.Para(listOf(Span("b")))), bl("a\n\n---\n\nb"))
        assertEquals(listOf(Block.Rule), bl("***"))
        assertEquals(listOf(Block.Para(listOf(Span("one\ntwo")))), bl("one\ntwo"))
        assertEquals(emptyList<Block>(), bl(""))
        assertEquals(listOf(Block.Para(listOf(Span("a - b")))), bl("a - b"))
    }
}

class ChatDockTest {
    @Test fun modelNamesReadLikeTheWeb() {
        assertEquals("Sonnet 5.5", modelName("claude-sonnet-5-5"))
        assertEquals("Opus 4", modelName("claude-opus-4"))
        assertEquals("Fable 5.2", modelName("claude-fable-5-2-20260101"))
        assertEquals("gpt-x", modelName("gpt-x"))
        assertEquals("Model", modelName(""))
    }

    @Test fun contextFillsAgainstAMillion() {
        assertEquals(12, contextPercent(ChatMeta("m", 117_200)))
        assertEquals(0, contextPercent(ChatMeta("m", 0)))
        assertEquals(100, contextPercent(ChatMeta("m", 2_000_000)))
        assertEquals(59, contextPercent(ChatMeta("m", 118_000), window = 200_000))
    }

    @Test fun paneSubNamesTheWorktreeAndTab() {
        val p = Pane("1", "w", "GH-1-Name (repo)", "n", "claude", "idle", "", tab = "2")
        assertEquals("claude · GH-1-Name (repo) › 2", paneSub(p))
        assertEquals("GH-1-Name (repo)", paneSub(p.copy(tab = "", agent = "")))
    }

    @Test fun metaTotalsAreReadWhenSentAndOptionalOtherwise() {
        val with = parseChatMessage("""{"t":"chat","pane":"p","reset":false,"guessed":false,"meta":{"model":"m","context":5,"totals":{"input":1,"output":2,"cacheRead":3,"cacheCreate":4,"responses":6}},"items":[]}""") as ChatMsg.Items
        assertEquals(ChatTotals(1, 2, 3, 4, 6), with.meta?.totals)
        val without = parseChatMessage("""{"t":"chat","pane":"p","reset":false,"guessed":false,"meta":{"model":"m","context":5},"items":[]}""") as ChatMsg.Items
        assertNull(without.meta?.totals)
    }

    @Test fun switchingModelAndCompactingClearTheInputFirst() {
        for (text in listOf("/model opus", "/compact", "/usage")) {
            val j = org.json.JSONObject(ChatSend.message("chat-1", "p", text, "claude"))
            assertEquals(text, j.getString("text")); assertTrue(j.getBoolean("clear")); assertTrue(j.getBoolean("submit"))
        }
    }

    @Test fun tokensSwitchToMillions() {
        assertEquals("1.0M", tokens(1_000_000)); assertEquals("2.0M", tokens(1_985_000)); assertEquals("92.9k", tokens(92_900))
    }
}
