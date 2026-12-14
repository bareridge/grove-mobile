package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AnsiColorTest {
    @Test fun `the 256 palette's cube and grays follow xterm, true colour passes through`() {
        assertEquals(0xFF0000 and 0x00FFFF.inv(), ansiRgb(16 + 36 * 5).and(0xFF0000)) // the cube's top red
        assertEquals(0x000000, ansiRgb(16))
        assertEquals(0xFFFFFF, ansiRgb(231))
        assertEquals(0x080808, ansiRgb(232))
        assertEquals(0xEEEEEE, ansiRgb(255))
        assertEquals(0x123456, ansiRgb(TerminalScreen.TRUE or 0x123456))
    }
}
