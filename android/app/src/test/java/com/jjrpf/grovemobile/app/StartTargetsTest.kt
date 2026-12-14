package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StartTargetsTest {
    private fun grove(id: String, name: String = id) = GroveInfo(id, name, "", "", true)
    private val desk = Bridge("b1", "Desk", "https://desk.example.ts.net")
    private val pi = Bridge("b2", "Pi", "https://pi.example.ts.net")

    @Test fun `every bridge's groves are choices, the open bridge's first`() {
        val all = StartTargets.of("b2", listOf(
            BridgeGroves(desk, true, listOf(grove("win", "Windows"), grove("wsl", "WSL"))),
            BridgeGroves(pi, true, listOf(grove("main", "Home"))),
        ))
        assertEquals(listOf("b2" to "main", "b1" to "win", "b1" to "wsl"), all.map { it.bridgeId to it.grove.id })
    }

    @Test fun `the same grove id on two machines is two choices`() {
        val all = StartTargets.of("b1", listOf(BridgeGroves(desk, true, listOf(grove("main"))), BridgeGroves(pi, true, listOf(grove("main")))))
        assertEquals(2, all.size)
        assertNotEquals(all[0].key, all[1].key)
    }

    @Test fun `groves hidden in Settings are left out, per bridge`() {
        val all = StartTargets.of("b1", listOf(
            BridgeGroves(desk, true, listOf(grove("win"), grove("wsl")), hidden = setOf("wsl")),
            BridgeGroves(pi, true, listOf(grove("wsl"))),
        ))
        assertEquals(listOf("b1" to "win", "b2" to "wsl"), all.map { it.bridgeId to it.grove.id })
    }

    @Test fun `the first choice is a reachable grove, the open bridge's if it has one`() {
        val off = StartTargets.of("b1", listOf(BridgeGroves(desk, false, listOf(grove("win"))), BridgeGroves(pi, true, listOf(grove("main")))))
        assertEquals("b2", StartTargets.initial(off, "b1")?.bridgeId)
        val on = StartTargets.of("b1", listOf(BridgeGroves(desk, true, listOf(grove("win"))), BridgeGroves(pi, true, listOf(grove("main")))))
        assertEquals("b1", StartTargets.initial(on, "b1")?.bridgeId)
        assertEquals("b1", StartTargets.initial(StartTargets.of("b1", listOf(BridgeGroves(desk, false, listOf(grove("win"))))), "b1")?.bridgeId)
        assertNull(StartTargets.initial(emptyList(), "b1"))
    }

    @Test fun `labels name the machine only when there are several, and say offline`() {
        val one = StartTargets.of("b1", listOf(BridgeGroves(desk, true, listOf(grove("win", "Windows"), grove("wsl", "WSL")))))
        assertEquals("Windows", StartTargets.label(one[0], one))
        assertEquals("in WSL", StartTargets.where(one[1], one))
        val two = StartTargets.of("b1", listOf(BridgeGroves(desk, true, listOf(grove("win", "Windows"))), BridgeGroves(pi, false, listOf(grove("main", "Home")))))
        assertEquals("Windows · Desk", StartTargets.label(two[0], two))
        assertEquals("Home · Pi (offline)", StartTargets.label(two[1], two))
        assertEquals("in Home on Pi", StartTargets.where(two[1], two))
        val single = StartTargets.of("b1", listOf(BridgeGroves(desk, true, listOf(grove("win")))))
        assertEquals("", StartTargets.where(single[0], single))
    }
}
