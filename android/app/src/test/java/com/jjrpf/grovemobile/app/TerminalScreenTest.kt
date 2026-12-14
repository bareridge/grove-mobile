package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TerminalScreenTest {
    private fun screen(cols: Int = 20, rows: Int = 5) = TerminalScreen(cols, rows)
    private fun TerminalScreen.w(s: String) = write(s.toByteArray(Charsets.UTF_8))

    @Test fun `text, lines and carriage returns land where a terminal puts them`() {
        val s = screen()
        s.w("one\r\ntwo\r\nthree")
        assertEquals(listOf("one", "two", "three", "", ""), (0 until 5).map(s::text))
        assertEquals(5, s.cursorX); assertEquals(2, s.cursorY)
    }

    @Test fun `a full screen scrolls and the first line goes`() {
        val s = screen(10, 3)
        s.w("a\r\nb\r\nc\r\nd")
        assertEquals(listOf("b", "c", "d"), (0 until 3).map(s::text))
    }

    @Test fun `a long line wraps at the right edge, not before`() {
        val s = screen(5, 3)
        s.w("12345")
        assertEquals(0, s.cursorY) // the wrap waits for the next character
        s.w("6")
        assertEquals("12345", s.text(0)); assertEquals("6", s.text(1))
    }

    @Test fun `cursor moves and erase draw over what was there`() {
        val s = screen()
        s.w("hello world\u001b[1;7Hthere\u001b[K")
        assertEquals("hello there", s.text(0))
        s.w("\u001b[2J\u001b[H")
        assertEquals("", s.text(0))
        s.w("\u001b[3;4Hx")
        assertEquals("   x", s.text(2))
    }

    @Test fun `colours and styles are kept on the cells they were set for`() {
        val s = screen()
        s.w("\u001b[1;31mR\u001b[0mp\u001b[38;5;208mO\u001b[48;2;1;2;3mT\u001b[0m")
        assertEquals(TerminalScreen.Cell('R'.code, 1, -1, TerminalScreen.BOLD), s.cell(0, 0))
        assertEquals(TerminalScreen.Cell('p'.code, -1, -1, 0), s.cell(1, 0))
        assertEquals(208, s.cell(2, 0).fg)
        assertEquals(TerminalScreen.TRUE or 0x010203, s.cell(3, 0).bg)
    }

    @Test fun `utf-8 is read whole, also when it arrives in pieces`() {
        val s = screen()
        val bytes = "é→".toByteArray(Charsets.UTF_8)
        s.write(bytes.copyOfRange(0, 1)); s.write(bytes.copyOfRange(1, 3)); s.write(bytes.copyOfRange(3, bytes.size))
        assertEquals("é→", s.text(0))
    }

    @Test fun `titles, charsets and modes are skipped without printing`() {
        val s = screen()
        s.w("\u001b]0;a title\u0007\u001b(B\u001b[?25lA\u001b[?2004h")
        assertEquals("A", s.text(0))
        assertFalse(s.cursorVisible)
        s.w("\u001b]0;other\u001b\\B\u001b[?25h")
        assertEquals("AB", s.text(0))
    }

    @Test fun `a scroll region keeps its header and footer`() {
        val s = screen(6, 4)
        s.w("head\u001b[2;3r\u001b[3;1Hx\r\ny")
        s.w("\u001b[4;1Hfoot")
        assertEquals(listOf("head", "x", "y", "foot"), (0 until 4).map(s::text))
        s.w("\u001b[3;1H\r\nz") // scrolls the region only: x leaves, the footer stays
        assertEquals(listOf("head", "y", "z", "foot"), (0 until 4).map(s::text))
    }

    @Test fun `delete and insert characters shift the line`() {
        val s = screen()
        s.w("abcdef\u001b[1;3H\u001b[2P")
        assertEquals("abef", s.text(0))
        s.w("\u001b[1;2H\u001b[1@")
        assertEquals("a bef", s.text(0))
    }

    @Test fun `a resize keeps the top-left and a reset blanks the screen`() {
        val s = screen(10, 4)
        s.w("abc\r\ndef")
        s.resize(4, 2)
        assertEquals("abc", s.text(0)); assertEquals("def", s.text(1))
        s.reset()
        assertEquals("", s.text(0))
    }
}
