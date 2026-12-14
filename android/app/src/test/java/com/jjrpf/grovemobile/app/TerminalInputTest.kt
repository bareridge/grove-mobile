package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalInputTest {
    private fun text(s: String) = Typed.Text(s)
    private fun keys(vararg k: String) = Typed.Keys(k.toList())
    private val s = DirectInput.SENTINEL

    @Test fun `direct typing sends each character as the box gains it`() {
        val d = DirectInput()
        assertEquals(listOf(text("l")), d.change(s + "l"))
        assertEquals(listOf(text("s")), d.change(s + "ls"))
        assertEquals(s + "ls", d.boxText)
    }

    @Test fun `a swiped word or a picked suggestion arrives whole`() {
        val d = DirectInput()
        assertEquals(listOf(text("git ")), d.change(s + "git "))
        assertEquals(listOf(text("status")), d.change(s + "git status"))
    }

    @Test fun `an autocorrection is backspaces and the new word, so the terminal ends up as the box`() {
        val d = DirectInput()
        d.change(s + "teh")
        assertEquals(listOf(keys("backspace", "backspace"), text("he ")), d.change(s + "the "))
    }

    @Test fun `backspace on an empty box deletes the sentinel, which is one backspace, and the box starts again`() {
        val d = DirectInput()
        assertEquals(listOf(keys("backspace")), d.change(""))
        assertEquals(s, d.boxText)
        d.change(s + "ab")
        assertEquals(listOf(keys("backspace")), d.change(s + "a"))
    }

    @Test fun `a newline is Enter, and the box is emptied after it`() {
        val d = DirectInput()
        d.change(s + "ls")
        assertEquals(listOf(text(" -la"), keys("enter")), d.change(s + "ls -la\n"))
        assertEquals(s, d.boxText)
        assertEquals(listOf(keys("enter")), d.change(s + "\n"))
    }

    @Test fun `an armed modifier goes on the first character typed, and is then spent`() {
        val d = DirectInput()
        assertEquals(listOf(keys("ctrl+c")), d.change(s + "c", StickyKey.Ctrl))
        assertTrue(d.usedModifier)
        assertEquals(s, d.boxText) // Ctrl+C isn't text in the terminal, so the box doesn't keep it
        assertEquals(listOf(text("x")), d.change(s + "x"))
        assertFalse(d.usedModifier)
        // A backspace with Ctrl armed doesn't spend it.
        assertEquals(listOf(keys("backspace")), d.change(s, StickyKey.Ctrl))
        assertFalse(d.usedModifier)
    }

    @Test fun `a long run of typing is forgotten by the box, not by the terminal`() {
        val d = DirectInput()
        val long = "x".repeat(DirectInput.MAX_KEPT + 1)
        assertEquals(listOf(text(long)), d.change(s + long))
        assertEquals(s, d.boxText)
    }

    @Test fun `an emoji isn't split when the box changes after it`() {
        val d = DirectInput()
        d.change(s + "😀")
        assertEquals(listOf(keys("backspace", "backspace"), text("😁")), d.change(s + "😁"))
    }

    @Test fun `with a modifier, a capital is shift, Ctrl+bracket is Esc, and a symbol stays text`() {
        assertEquals(listOf(keys("ctrl+shift+a")), withModifier("A", StickyKey.Ctrl))
        assertEquals(listOf(keys("alt+b"), text("ack")), withModifier("back", StickyKey.Alt))
        assertEquals(listOf(keys("esc")), withModifier("[", StickyKey.Ctrl))
        assertEquals(listOf(keys("ctrl+space")), withModifier(" ", StickyKey.Ctrl))
        assertEquals(listOf(text("|")), withModifier("|", StickyKey.Ctrl))
        assertEquals(emptyList<Typed>(), withModifier("", StickyKey.Ctrl))
    }

    @Test fun `bar keys send their key, with the armed modifier on a named one`() {
        val up = KeyBar.main.flatten().first { it.key == "up" }
        assertEquals(listOf(keys("up")), barKey(up, null))
        assertEquals(listOf(keys("ctrl+up")), barKey(up, StickyKey.Ctrl))
        val ctrlC = KeyBar.main.flatten().first { it.key == "ctrl+c" }
        assertEquals(listOf(keys("ctrl+c")), barKey(ctrlC, StickyKey.Alt)) // already has its modifier
        val pipe = KeyBar.main.flatten().first { it.text == "|" }
        assertEquals(listOf(text("|")), barKey(pipe, null))
        assertEquals(listOf(text("|")), barKey(pipe, StickyKey.Ctrl)) // no key for Ctrl+|, so plain
        assertEquals(emptyList<Typed>(), barKey(KeyBar.main.flatten().first { it.modifier == StickyKey.Ctrl }, null))
        assertEquals(emptyList<Typed>(), barKey(KeyBar.main.flatten().first { it.more }, null))
    }

    @Test fun `every key of the bar is one the bridge accepts, and each row fits a phone`() {
        // The grammar in the protocol: optional ctrl+/alt+/shift+, then a name from its list.
        val names = setOf("enter", "esc", "tab", "up", "down", "left", "right", "backspace", "delete", "pageup", "pagedown", "home", "end", "space")
        val all = KeyBar.main.flatten() + KeyBar.more
        for (k in all) {
            k.key?.let { key ->
                val parts = key.split('+')
                assertTrue(key, parts.dropLast(1).all { it in setOf("ctrl", "alt", "shift") })
                assertTrue(key, parts.last() in names || Regex("[a-z0-9]|f\\d{1,2}").matches(parts.last()))
            }
            assertTrue(k.label, k.key != null || k.text != null || k.modifier != null || k.more)
        }
        (KeyBar.main + listOf(KeyBar.more)).forEach { assertTrue("a row of ${it.size}", it.size <= 8) }
        // The issue's main keys are all on the two main rows.
        val main = KeyBar.main.flatten()
        for (k in listOf("esc", "tab", "up", "down", "left", "right", "ctrl+c", "ctrl+d")) assertTrue(k, main.any { it.key == k })
        for (t in listOf("|", "~", "/")) assertTrue(t, main.any { it.text == t })
        assertTrue(main.any { it.modifier == StickyKey.Ctrl } && main.any { it.modifier == StickyKey.Alt })
    }

    @Test fun `neighbouring sends merge, and keys stay within the 32 a message takes`() {
        assertEquals(listOf(text("ab"), keys("enter")), merge(listOf(text("a"), text("b"), keys("enter"))))
        val many = merge(listOf(Typed.Keys(List(40) { "backspace" })))
        assertEquals(listOf(32, 8), many.map { (it as Typed.Keys).keys.size })
    }

    @Test fun `input choices default by pane kind and are remembered per pane`() {
        val p = InputPrefs()
        val key = InputPrefs.paneKey("bridge-1", "w1:p1")
        assertEquals(InputMode.Composed, p.mode(key, agent = true))
        assertEquals(InputMode.Direct, p.mode(key, agent = false))
        assertTrue(p.enterAfter(key))
        val q = p.withMode(key, InputMode.Direct).withEnterAfter(key, false)
        assertEquals(InputMode.Direct, q.mode(key, agent = true))
        assertFalse(q.enterAfter(key))
        assertEquals(InputMode.Composed, q.mode(InputPrefs.paneKey("bridge-2", "w1:p1"), agent = true)) // same pane id, another bridge
        assertEquals(q, InputPrefs.decode(q.encode()))
    }

    @Test fun `junk in storage is no choices, and only the newest choices are kept`() {
        assertEquals(InputPrefs(), InputPrefs.decode(null))
        assertEquals(InputPrefs(), InputPrefs.decode("not json"))
        assertEquals(InputPrefs(), InputPrefs.decode("""{"modes":{"b/w1:p1":"direct"}}"""))
        assertEquals(InputPrefs(), InputPrefs.decode("""{"modes":[["b/w1:p1","telepathy"],["",""],"x"],"enter":[["b/w1:p1","yes"]]}"""))
        var p = InputPrefs()
        repeat(InputPrefs.KEEP + 5) { p = p.withMode("b/w$it:p1", InputMode.Direct) }
        assertEquals(InputPrefs.KEEP, p.modes.size)
        assertFalse("b/w0:p1" in p.modes)
        assertTrue("b/w${InputPrefs.KEEP + 4}:p1" in p.modes)
        // Choosing again makes a pane the newest, and the order survives being saved.
        p = p.withMode("b/w5:p1", InputMode.Composed).withMode("b/new:p1", InputMode.Direct)
        assertTrue("b/w5:p1" in p.modes && "b/w6:p1" !in p.modes)
        assertEquals(p.modes.keys.toList(), InputPrefs.decode(p.encode()).modes.keys.toList())
    }
}
