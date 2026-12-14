package com.jjrpf.grovemobile.app

import java.net.URI

/** A bridge is reached at an HTTPS address, the one `tailscale serve` prints. Plain HTTP is never used. */
object BridgeAddress {
    /** "host.tailnet.ts.net", "https://host/", " HTTPS://Host:8443/x " become "https://host" or "https://host:8443"; null if it isn't one. */
    fun parse(input: String): String? {
        var s = input.trim()
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        if (!s.contains("://")) s = "https://$s"
        val uri = try { URI(s) } catch (e: Exception) { return null }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        val host = uri.host?.lowercase() ?: return null
        if (host.isEmpty() || !host.matches(Regex("[a-z0-9]([a-z0-9.-]*[a-z0-9])?"))) return null
        return "https://" + host + (if (uri.port > 0) ":${uri.port}" else "")
    }

    /** The WebSocket address of a bridge's base address. */
    fun wsUrl(base: String) = "wss://" + base.removePrefix("https://") + "/ws"

    /** A name to show for an address that has none: its first label. */
    fun defaultName(base: String) = base.removePrefix("https://").substringBefore(':').substringBefore('.')
}
