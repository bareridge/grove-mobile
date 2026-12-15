package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    @Test fun `settings survive being saved and read`() {
        val s = Settings(ThemeChoice.Light, mapOf("b1" to setOf("g2")), Settings.NOTICE_KINDS.associateWith { it != "finished" }, quiet = true, haptics = "off")
        assertEquals(s, Settings.decode(s.encode()))
    }

    @Test fun `junk or nothing in storage is the defaults`() {
        assertEquals(Settings(), Settings.decode(null))
        assertEquals(Settings(), Settings.decode("not json"))
        assertEquals(Settings(), Settings.decode("""{"theme":"neon","hidden":{"b":[]},"kinds":{"pr":"x"}}"""))
        assertEquals(ThemeChoice.System, ThemeChoice.of(null))
        assertEquals("off", Settings.decode("""{"haptics":false}""").haptics)
        assertEquals("medium", Settings.decode("""{"haptics":true}""").haptics)
        assertEquals("strong", Settings.decode("""{"haptics":"strong"}""").haptics)
        assertEquals(Settings(), Settings.decode("""{"layout":"seven","haptics":"maybe"}"""))
    }

    @Test fun `a layout saved by an older build is read past and ignored`() {
        // The bar is the same for everyone now; every other value in the same record still counts.
        for (old in listOf("one", "two", "three", "seven", "")) {
            val s = Settings.decode("""{"layout":"$old","theme":"dark","haptics":"strong","quiet":true,"kinds":{"pr":false},"hidden":{"b1":["g2"]},"ongoing":true}""")
            assertEquals(ThemeChoice.Dark, s.theme)
            assertEquals("strong", s.haptics)
            assertTrue(s.quiet)
            assertTrue(s.ongoing)
            assertFalse(s.notifyKinds.getValue("pr"))
            assertEquals(setOf("g2"), s.hidden("b1"))
        }
        // A number or null where the text was is just as harmless.
        assertEquals(Settings(), Settings.decode("""{"layout":3}"""))
        assertEquals(Settings(), Settings.decode("""{"layout":null}"""))
        // And it is not written back.
        assertFalse(Settings().encode().contains("layout"))
    }

    @Test fun `hiding and showing a grove is per bridge, and the last one shown drops the entry`() {
        val hidden = Settings().withGroveShown("b1", "g1", false)
        assertEquals(setOf("g1"), hidden.hidden("b1"))
        assertEquals(emptySet<String>(), hidden.hidden("b2"))
        assertEquals(Settings(), hidden.withGroveShown("b1", "g1", true))
    }

    @Test fun `the theme says whether it is dark`() {
        assertTrue(ThemeChoice.Dark.isDark(false))
        assertFalse(ThemeChoice.Light.isDark(true))
        assertTrue(ThemeChoice.System.isDark(true))
        assertFalse(ThemeChoice.System.isDark(false))
    }

    @Test fun `notify prefs are the shape the bridge takes`() {
        val p = Settings(notifyKinds = mapOf("waiting" to true, "finished" to false, "pr" to true, "review" to true), quiet = true).notifyPrefs()
        assertFalse(p.getJSONObject("kinds").getBoolean("finished"))
        assertTrue(p.getBoolean("quiet"))
    }

    private fun row(id: String, grove: String) = Row(id, grove, "r", "f", "", "", "", "", "", false, null, null)

    @Test fun `a hidden grove's rows, reviews and entry are left out`() {
        val g = GroveState(
            groves = listOf(GroveInfo("a", "A", "", "", true), GroveInfo("b", "B", "", "", true)),
            rows = listOf(row("1", "a"), row("2", "b")),
            reviews = listOf(Review("a", "r", 1, "t", "x", ""), Review("b", "r", 2, "t", "x", "")),
            notes = emptyList(), error = "",
        )
        val shown = g.without(setOf("b"))
        assertEquals(listOf("a"), shown.groves.map { it.id })
        assertEquals(listOf("1"), shown.rows.map { it.id })
        assertEquals(listOf(1), shown.reviews.map { it.number })
        assertEquals(g, g.without(emptySet()))
    }

    @Test fun `update answers are told in words`() {
        assertEquals("Up to date (ab0c87f).", describeUpdate(false, "up to date", "ab0c87f", "", "", false).text)
        assertEquals("This bridge doesn't update itself.", describeUpdate(false, "this bridge doesn't update itself", "", "", "", false).text)
        assertTrue(describeUpdate(true, "", "", "aaa", "bbb", true).text.contains("aaa → bbb"))
    }

    @Test fun `a bridge's channel is told when it says one`() {
        assertEquals("Up to date (ab0c87f, edge channel).", describeUpdate(false, "up to date", "ab0c87f", "", "", false, "edge").text)
        assertEquals("Not on main (stable channel).", describeUpdate(false, "not on main", "", "", "", false, "stable").text)
        assertEquals("Updated on edge aaa → bbb.", describeUpdate(true, "", "", "aaa", "bbb", false, "edge").text)
        val u = parseMessage("""{"t":"update","updated":false,"reason":"up to date","version":"abc","channel":"edge"}""") as Msg.Update
        assertEquals("Up to date (abc, edge channel).", u.result.text)
    }

    @Test fun `an edge build says so, a stable one points at the releases`() {
        val (edgeLine, edgeHow) = describeApp("0.4.1-edge.12", "edge")
        assertEquals("This app: 0.4.1-edge.12 (edge)", edgeLine)
        assertTrue(edgeHow.contains("edge pre-release"))
        val (stableLine, stableHow) = describeApp("0.4.0", "stable")
        assertEquals("This app: 0.4.0", stableLine)
        assertTrue(stableHow.contains("GitHub Releases"))
    }

    @Test fun `update and version messages are read, a version with nothing in it is not`() {
        assertEquals(Msg.Version("abc"), parseMessage("""{"t":"version","version":"abc"}"""))
        assertEquals(null, parseMessage("""{"t":"version"}"""))
        val u = parseMessage("""{"t":"update","updated":false,"reason":"up to date","version":"abc"}""") as Msg.Update
        assertFalse(u.result.updated)
    }
}
