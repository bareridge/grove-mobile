package com.jjrpf.grovemobile.app

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Screenshot mode's two rules in plain Kotlin: what stays readable, and what a bridge may be sent. */
class ShotTest {
    @After fun off() { Shots.end(); Shots.report = false; Shots.say = {} }

    @Test fun `only the app's own words stay readable`() {
        assertEquals("xxxx-000 Xx", masked("demo/123 Ab").text)
        assertEquals("Settings", masked(own("Settings")).text)
        assertEquals("Actions for xxxx", masked(words(own("Actions for "), "desk")).text)
        // Twice through is the same as once.
        assertEquals("On xxxx", masked(masked(words(own("On "), "desk"))).text)
        // The same length, emoji and wide letters included, so layouts keep their shape.
        val odd = "héllo 世界 🙂\n\tx"
        assertEquals(odd.length, masked(odd).length)
        assertFalse(masked(odd).text.any { it in "hélo世界🙂" })
        // A word that happens to be one of the app's is still not the app's.
        assertEquals("Xxxxxxxx", masked("Settings").text)
    }

    @Test fun `off, text is as it is`() {
        assertEquals("demo", shown("demo").toString())
        assertEquals("demo", said("demo"))
    }

    @Test fun `why something was refused can be read`() {
        Shots.start()
        assertEquals(Shots.WHY, said(Shots.WHY))
    }

    @Test fun `what is only on the phone isn't removed either`() {
        var forgot = 0
        var cleared = 0
        val keys = object : VaultKeyHolder {
            override val supported = true
            override val why = ""
            override fun has() = true
            override suspend fun save(key: ByteArray) {}
            override suspend fun open() = ByteArray(32)
            override fun forget() { forgot++ }
        }
        val store = object : SecretStore {
            override fun deviceId(bridge: String): String? = null
            override fun setDeviceId(bridge: String, id: String?) {}
            override fun history(bridge: String): List<SecretEntry> = emptyList()
            override fun setHistory(bridge: String, list: List<SecretEntry>) { cleared++ }
        }
        val signer = object : SecretSigner {
            override val supported = true
            override val why = ""
            override fun publicKey() = ByteArray(32)
            override suspend fun sign(text: String) = ByteArray(64)
            override fun delete() {}
        }
        val link = object : Link {
            override suspend fun call(type: String, fields: JSONObject) = Msg.Ok(1, false)
        }
        val vault = VaultController("b1", link, signer, keys, store)
        val secrets = SecretsController("b1", link, signer, store)
        Shots.start()
        vault.forgetKey()
        secrets.clearHistory()
        assertEquals(0, forgot)
        assertEquals(0, cleared)
        Shots.end()
        vault.forgetKey()
        secrets.clearHistory()
        assertEquals(1, forgot)
        assertEquals(1, cleared)
    }

    @Test fun `a bridge is only sent what reads`() {
        val said = mutableListOf<String>()
        Shots.say = { said += it }
        val send = PaneRequests.send("1", "p1", "hello")
        assertTrue(Shots.allows(send))
        Shots.start()
        for (frame in listOf("""{"t":"grove.watch"}""", PaneRequests.watch("p1", 80, 24), PaneRequests.chat("p1"), GroveDo.listTickets(null, true))) assertTrue(frame, Shots.allows(frame))
        assertTrue(said.isEmpty())
        for (frame in listOf(send, PaneRequests.keys("2", "p1", listOf("enter")), GroveDo.worktree("3", "remove", "g", "r", "f"), """{"t":"update.check"}""", """{"t":"preview.open"}""", """{"t":"something.new"}""", "not json")) {
            assertFalse(frame, Shots.allows(frame))
        }
        assertFalse(Shots.allowsType("vault.unseal"))
        assertEquals(Shots.WHY, said.first())
    }
}
