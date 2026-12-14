package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Both looks are readable everywhere, and the light one is really light: the light-mode prompt bar once frosted
 * the page over the dark page colour (#47), because that colour was written into the bar instead of taken from
 * the theme.
 */
class PaletteTest {
    private fun readable(what: String, fg: Long, bg: Long, min: Double = 4.5) {
        val c = contrast(fg, bg)
        assertTrue("$what: contrast %.2f, needs %.1f".format(c, min), c >= min)
    }

    private fun check(p: Palette) {
        val look = if (p.dark) "dark" else "light"
        for ((name, surface) in listOf("page" to p.bg, "card" to p.panel, "raised" to p.panel2, "code" to p.codeBg, "your message" to p.userBubble)) {
            readable("$look: text on $name", p.text, surface)
        }
        for ((name, fg) in listOf("muted" to p.muted, "accent" to p.accent, "warn" to p.warn, "bad" to p.bad, "ok" to p.ok)) {
            readable("$look: $name on the page", fg, p.bg)
            readable("$look: $name on a card", fg, p.panel)
        }
        readable("$look: text on the accent", p.onAccent, p.accent)
        // The frosted bars: the page blurred over its own colour, tinted. Behind the bars' outlined controls a
        // blur of the page averages toward the page colour, so that is what the controls' text is read on.
        val promptBar = over(p.panel2, Palette.PROMPT_BAR_TINT, p.bg)
        readable("$look: text on the prompt bar", p.text, promptBar)
        readable("$look: muted on the prompt bar", p.muted, promptBar)
        val tabBar = over(p.panel2, Palette.TAB_BAR_TINT, p.bg)
        readable("$look: accent on the tab bar", p.accent, tabBar)
        readable("$look: muted on the tab bar", p.muted, tabBar)
    }

    @Test fun `the dark look is readable`() = check(Palette.Dark)

    @Test fun `the light look is readable`() = check(Palette.Light)

    @Test fun `the light look is light and the dark look dark, all the way to the frosted bars`() {
        for (p in listOf(Palette.Light, Palette.Dark)) {
            val surfaces = listOf(p.bg, p.panel, p.panel2, p.codeBg, p.userBubble, over(p.panel2, Palette.PROMPT_BAR_TINT, p.bg), over(p.panel2, Palette.TAB_BAR_TINT, p.bg))
            for (s in surfaces) assertEquals("%08X in the %s look".format(s, if (p.dark) "dark" else "light"), p.dark, luminance(s) < 0.18)
        }
        assertEquals(Palette.Light, Palette.of(false))
        assertEquals(Palette.Dark, Palette.of(true))
    }

    @Test fun `the terminal stays dark and readable in both looks`() {
        readable("terminal", Palette.TERMINAL_FG, Palette.TERMINAL_BG, 7.0)
    }

    @Test fun `contrast is measured as WCAG does`() {
        assertEquals(21.0, contrast(0xFF000000, 0xFFFFFFFF), 0.01)
        assertEquals(1.0, contrast(0xFF777777, 0xFF777777), 0.001)
        assertEquals(0xFF808080, over(0xFFFFFFFF, 0.5f, 0xFF000000))
        assertEquals(0xFFFFFFFF, over(0xFFFFFFFF, 1f, 0xFF000000))
        assertEquals(0xFF000000, over(0xFFFFFFFF, 0f, 0xFF000000))
    }

    /** A colour written into a screen ignores the theme. Every one comes from [Palette] (or is a fixed avatar hue). */
    @Test fun `no screen writes a colour of its own`() {
        val dir = File("src/main/java/com/jjrpf/grovemobile/app")
        assertTrue("run from the app module: ${dir.absolutePath}", dir.isDirectory)
        val literal = Regex("""Color\(0x[0-9A-Fa-f]+""")
        val found = dir.listFiles()!!.filter { it.name.endsWith(".kt") && it.name != "Palette.kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line -> if (literal.containsMatchIn(line)) "${f.name}:${i + 1}: ${line.trim()}" else null }
        }
        assertEquals("colours written outside Palette.kt:\n" + found.joinToString("\n"), emptyList<String>(), found)
    }
}
