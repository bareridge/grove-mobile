package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeListTest {
    @Test fun `a list survives being saved and read`() {
        val list = listOf(Bridge("a", "Desk", "https://desk.ts.net"), Bridge("b", "Laptop", "https://laptop.ts.net:8443"))
        assertEquals(list, BridgeList.decode(BridgeList.encode(list)))
    }

    @Test fun `a bridge's square is kept, and junk in it is cut down`() {
        val list = BridgeList.restyle(listOf(Bridge("a", "Desk", "https://desk.ts.net"), Bridge("b", "Box", "https://box.ts.net")), "a", "🍓 extra", 0xFF7FD18A)
        assertEquals(Bridge("a", "Desk", "https://desk.ts.net", "🍓", 0xFF7FD18A), list[0])
        assertEquals(list, BridgeList.decode(BridgeList.encode(list)))
        // Nothing picked: its name's first letter, in the colour of its place in the list.
        assertEquals(MarkStyle("B", MARK_COLORS[1]), machineMark(list[1], 1))
        assertEquals(MarkStyle("🍓", 0xFF7FD18A), machineMark(list[0].copy(icon = "🍓"), 0))
        assertEquals(Bridge("a", "Desk", "https://desk.ts.net"), BridgeList.restyle(list, "a", "", null)[0])
    }

    @Test fun `junk and plain http in storage are dropped`() {
        assertEquals(emptyList<Bridge>(), BridgeList.decode(null))
        assertEquals(emptyList<Bridge>(), BridgeList.decode("not json"))
        assertEquals(listOf(Bridge("ok", "ok", "https://ok.ts.net")), BridgeList.decode("""[{"id":"x","url":"http://evil.test"},{"url":"https://noid.ts.net"},{"id":"ok","url":"https://ok.ts.net"},7]"""))
    }

    @Test fun `adding checks the address, names it, and refuses a repeat`() {
        var n = 0
        val (one, p1) = BridgeList.add(emptyList(), "", "box.tail1234.ts.net") { "id${++n}" }
        assertNull(p1)
        assertEquals(listOf(Bridge("id1", "box", "https://box.tail1234.ts.net")), one)
        assertNotNull(BridgeList.add(one, "Again", "https://box.tail1234.ts.net/") { "id2" }.second)
        assertNotNull(BridgeList.add(one, "Bad", "http://other.ts.net") { "id3" }.second)
    }
}

class BridgeListManageTest {
    private val list = listOf(Bridge("a", "Desk", "https://desk.ts.net"), Bridge("b", "Laptop", "https://laptop.ts.net"), Bridge("c", "Home", "https://home.ts.net"))

    @Test fun `renaming trims, caps, and a blank goes back to the address's name`() {
        assertEquals("Office", BridgeList.rename(list, "a", "  Office ")[0].name)
        assertEquals("desk", BridgeList.rename(list, "a", "  ")[0].name)
        assertEquals(40, BridgeList.rename(list, "a", "x".repeat(60))[0].name.length)
        assertEquals(list, BridgeList.rename(list, "nope", "Office"))
    }

    @Test fun `moving swaps places and stops at the ends`() {
        assertEquals(listOf("b", "a", "c"), BridgeList.move(list, "a", 1).map { it.id })
        assertEquals(listOf("a", "c", "b"), BridgeList.move(list, "c", -1).map { it.id })
        assertEquals(list, BridgeList.move(list, "a", -1))
        assertEquals(list, BridgeList.move(list, "c", 1))
        assertEquals(list, BridgeList.move(list, "nope", 1))
    }
}
