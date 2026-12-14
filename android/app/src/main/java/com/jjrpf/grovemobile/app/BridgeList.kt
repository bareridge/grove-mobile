package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

/** One bridge the phone knows: a name for the person, and its HTTPS address. */
data class Bridge(val id: String, val name: String, val url: String, val icon: String = "", val color: Long? = null)

/** The saved list of bridges, as the JSON kept in the app's private preferences. */
object BridgeList {
    fun encode(list: List<Bridge>): String =
        JSONArray(list.map { b ->
            JSONObject().put("id", b.id).put("name", b.name).put("url", b.url)
                .also { if (b.icon.isNotEmpty()) it.put("icon", b.icon); b.color?.let { c -> it.put("color", c) } }
        }).toString()

    fun decode(json: String?): List<Bridge> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = try { JSONArray(json) } catch (e: Exception) { return emptyList() }
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            // Re-check the address: a stored one is never trusted to be https.
            val url = BridgeAddress.parse(o.optString("url")) ?: return@mapNotNull null
            val id = o.optString("id").ifEmpty { return@mapNotNull null }
            Bridge(id, o.optString("name").ifBlank { BridgeAddress.defaultName(url) }, url, cleanMark(o.optString("icon")),
                if (o.has("color")) o.optLong("color").takeIf { it != 0L } else null)
        }.distinctBy { it.id }
    }

    /** Adds a bridge by address. Returns the new list and the reason it wasn't added, if it wasn't. */
    fun add(list: List<Bridge>, name: String, address: String, newId: () -> String): Pair<List<Bridge>, String?> {
        val url = BridgeAddress.parse(address) ?: return list to "That isn't an https address. Use the one tailscale serve prints, like https://machine.tailnet.ts.net"
        if (list.any { it.url == url }) return list to "That bridge is already in the list."
        return (list + Bridge(newId(), name.trim().ifEmpty { BridgeAddress.defaultName(url) }.take(40), url)) to null
    }

    /** Gives a bridge a new name (blank goes back to the name its address gives). */
    fun rename(list: List<Bridge>, id: String, name: String): List<Bridge> =
        list.map { if (it.id == id) it.copy(name = name.trim().ifEmpty { BridgeAddress.defaultName(it.url) }.take(40)) else it }

    /** Sets a bridge's square: [icon] blank for its first letter, [color] null for its place's colour. */
    fun restyle(list: List<Bridge>, id: String, icon: String, color: Long?): List<Bridge> =
        list.map { if (it.id == id) it.copy(icon = cleanMark(icon), color = color) else it }

    /** Moves a bridge up (-1) or down (+1) the list; at either end it stays. */
    fun move(list: List<Bridge>, id: String, by: Int): List<Bridge> {
        val from = list.indexOfFirst { it.id == id }
        val to = from + by
        if (from < 0 || to < 0 || to >= list.size) return list
        return list.toMutableList().also { it.add(to, it.removeAt(from)) }
    }
}
