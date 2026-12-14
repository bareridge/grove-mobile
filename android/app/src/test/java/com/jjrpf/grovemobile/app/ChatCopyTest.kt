package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatCopyTest {
    @Test fun aMessageCopiesAsWritten() {
        val md = "Run **this**:\n\n```sh\necho \"a\\tb\" | grep -E '^[a-z]+$' && cd ~/x\n```"
        assertEquals(md, copyText(ChatItem("1", "assistant", text = md)))
        assertEquals("fix the `<tag>` & go", copyText(ChatItem("2", "user", text = "fix the `<tag>` & go")))
    }

    @Test fun aToolCallCopiesWhatItsRowShows() {
        val t = ChatItem("3", "tool", tool = "Bash", summary = "ls", detail = "ls -la", resultOk = true, resultText = "a\nb")
        assertEquals("Bash ls\n\nls -la\n\na\nb", copyText(t))
        assertEquals("tool", copyText(ChatItem("4", "tool")))
    }

    @Test fun aCardCopiesItsParts() {
        val c = ChatCard("Usage", sub = "today", rows = listOf("Input" to "12k", "Output" to "3k"), text = "done")
        assertEquals("Usage\n\ntoday\n\nInput: 12k\nOutput: 3k\n\ndone", copyText(ChatItem("5", "card", card = c)))
        assertEquals("", copyText(ChatItem("6", "card")))
    }

    @Test fun otherItemsFallBackToTheirSummary() {
        assertEquals("compacted", copyText(ChatItem("7", "system", summary = "compacted")))
    }

    /** The code block's copy button copies Block.Code.text, so that text must be the block exactly. */
    @Test fun aCodeBlockKeepsEveryCharacter() {
        val code = "fun f() {\n\tval s = \"\\\"quoted\\\" <&> \$x `tick` ~~not strike~~ **not bold**\"\n    return s // ünïcødé ✓\n}\n\n  trailing indent"
        assertEquals(listOf(Block.Code(code, "kotlin")), ChatMarkdown.blocks("```kotlin\n$code\n```"))
    }
}
