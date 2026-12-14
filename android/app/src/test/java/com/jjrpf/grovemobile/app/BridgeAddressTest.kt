package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeAddressTest {
    @Test fun `a bare host becomes its https address`() {
        assertEquals("https://box.tail1234.ts.net", BridgeAddress.parse("box.tail1234.ts.net"))
        assertEquals("https://box.tail1234.ts.net", BridgeAddress.parse("  HTTPS://Box.Tail1234.ts.net/some/path?x=1 "))
        assertEquals("https://box.example.test:8443", BridgeAddress.parse("https://box.example.test:8443/"))
    }

    @Test fun `plain http and other things are never accepted`() {
        for (bad in listOf("http://box.ts.net", "ftp://box.ts.net", "", "   ", "two words.ts.net", "https://", "https://bad_host.ts.net", "javascript:alert(1)")) assertNull(bad, BridgeAddress.parse(bad))
    }

    @Test fun `the websocket address is wss`() {
        assertEquals("wss://box.ts.net/ws", BridgeAddress.wsUrl("https://box.ts.net"))
        assertEquals("wss://box.ts.net:8443/ws", BridgeAddress.wsUrl("https://box.ts.net:8443"))
    }

    @Test fun `a default name is the first label`() {
        assertEquals("box", BridgeAddress.defaultName("https://box.tail1234.ts.net:8443"))
    }
}
