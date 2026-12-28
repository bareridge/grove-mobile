package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

// Linked groups (#61): a name for two or more bridges of the phone's list, opened like one
// bridge. A group is a way of looking, not a connection: every bridge keeps its own, and an
// action on a row goes to the row's own bridge and grove, as anywhere else. Groups are the
// phone's own, kept beside the bridge list; nothing about them reaches a bridge. Plain Kotlin,
// so the JVM tests cover it; GroupPages.kt only draws it. web/bridges.js does the same.

/** One linked group: its name and its bridges' ids, in the bridge list's order. */
data class LinkedGroup(val id: String, val name: String, val members: List<String>) {
    val usable: Boolean get() = members.size >= LinkedGroups.MIN_MEMBERS
}

object LinkedGroups {
    /** A group needs this many bridges to be one. */
    const val MIN_MEMBERS = 2
    /** What [AppModel.selected] holds for a group, before its id: a bridge id is never like it. */
    const val PREFIX = "group:"

    fun encode(list: List<LinkedGroup>): String =
        JSONArray(list.map { JSONObject().put("id", it.id).put("name", it.name).put("members", JSONArray(it.members)) }).toString()

    /** Reads what [encode] wrote, keeping only members still in [bridges] (in their order); anything odd is left out. */
    fun decode(json: String?, bridges: List<Bridge>): List<LinkedGroup> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = try { JSONArray(json) } catch (e: Exception) { return emptyList() }
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").ifEmpty { return@mapNotNull null }
            val name = o.optString("name").trim().take(40).ifEmpty { return@mapNotNull null }
            val ids = o.optJSONArray("members")?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String } }.orEmpty()
            LinkedGroup(id, name, inOrder(ids, bridges))
        }.distinctBy { it.id }
    }

    /** Members as the list has them: known bridges only, in the list's order, each once. */
    fun inOrder(ids: Collection<String>, bridges: List<Bridge>): List<String> = bridges.map { it.id }.filter { it in ids }

    /**
     * Makes a group ([id] null) or changes one. Returns the new list and the reason it wasn't
     * saved, if it wasn't (the same words as the web app's).
     */
    fun save(list: List<LinkedGroup>, bridges: List<Bridge>, id: String?, name: String, members: Collection<String>, newId: () -> String): Pair<List<LinkedGroup>, String?> {
        val n = name.trim().take(40)
        if (n.isEmpty()) return list to "Give the group a name."
        val m = inOrder(members.toSet(), bridges)
        if (m.size < MIN_MEMBERS) return list to "A group needs at least two bridges."
        if (id != null && list.none { it.id == id }) return list to "That group isn't in the list any more."
        if (list.any { it.id != id && it.name.equals(n, ignoreCase = true) }) return list to "There is already a group called $n."
        val next = LinkedGroup(id ?: newId(), n, m)
        return (if (id != null) list.map { if (it.id == id) next else it } else list + next) to null
    }

    fun remove(list: List<LinkedGroup>, id: String): List<LinkedGroup> = list.filterNot { it.id == id }

    /** A bridge forgotten on this phone leaves its groups; one left with a single bridge isn't usable until edited. */
    fun withoutBridge(list: List<LinkedGroup>, bridgeId: String): List<LinkedGroup> =
        list.map { g -> if (bridgeId in g.members) g.copy(members = g.members - bridgeId) else g }

    fun selectionOf(group: LinkedGroup) = PREFIX + group.id
    fun groupIdOf(selected: String?): String? = selected?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)
}

/** What one member bridge shows the group: whether it is connected (and why not), its board and panes, with hidden groves taken out. */
data class Member(val bridge: Bridge, val conn: Conn, val grove: GroveState?, val panes: List<Pane>, val notices: List<Notice> = emptyList())

/** Something drawn on a group's page, with the bridge it came from: where every tap on it goes. */
data class OnBridge<T>(val bridge: Bridge, val item: T)

/** What a group's Grove page draws, from its members' boards. */
object GroupBoard {
    /** The members in view: every one, or the machine picked by its chip ("" for all). */
    fun inView(members: List<Member>, machine: String): List<Member> =
        if (machine.isEmpty()) members else members.filter { it.bridge.id == machine }.ifEmpty { members }

    /** Whether grove keeps the pins, names or use of anything the members show: the page then has grove's order. */
    fun sharedOrder(members: List<Member>, book: AgentBook): Boolean =
        members.any { usesSharedOrder(it.bridge.id, it.grove?.rows.orEmpty(), it.panes, book) }

    /**
     * Every member's lists ([boardList]) as one page's, each entry with its bridge: the first member's, then the
     * next one's, in the bridge list's order. Epic steps stay under their own bridge's integration branch. With
     * [sorting] merged, each section is ordered by use across the machines, ties in the order above.
     */
    fun list(members: List<Member>, book: AgentBook, filter: String, query: String, sorting: Sorting? = null): BoardList<OnBridge<Row>, OnBridge<Pane>> {
        val per = members.map { m ->
            val s = sorting?.let { Sorting(it.order, it.merged, it.moved, it.settled && (m.grove?.remote ?: true)) }
            m.bridge to boardList(m.bridge.id, m.grove?.rows.orEmpty(), m.panes, book, filter, query, s)
        }
        fun <T> all(of: (BoardList<Row, Pane>) -> List<T>) = per.flatMap { (b, l) -> of(l).map { OnBridge(b, it) } }
        val order = sorting?.takeIf { it.merged }?.order
        // A branch and the steps under it move together.
        fun rows(list: List<OnBridge<Row>>): List<OnBridge<Row>> {
            if (order == null) return list
            val units = ArrayList<MutableList<OnBridge<Row>>>()
            for (x in list) {
                val head = units.lastOrNull()?.first()
                if (head != null && head.bridge.id == x.bridge.id && nestedUnder(x.item, listOf(head.item))) units.last().add(x) else units.add(mutableListOf(x))
            }
            return units.sortedByDescending { order.useOf(rowKey(it.first().bridge.id, it.first().item)) }.flatten()
        }
        fun panes(list: List<OnBridge<Pane>>, needsFirst: Boolean): List<OnBridge<Pane>> = if (order == null) list else list.sortedWith(
            compareBy<OnBridge<Pane>> { needsFirst && it.item.status != "blocked" && it.item.status != "done" }.thenByDescending { order.useOf(paneKey(it.bridge.id, it.item)) },
        )
        return BoardList(
            rows(all { it.pinned }), panes(all { it.pinnedPanes }, false),
            BOARD_GROUPS.mapNotNull { (key, _) ->
                val inGroup = rows(all { l -> l.groups.firstOrNull { it.first == key }?.second.orEmpty() })
                if (inGroup.isEmpty()) null else key to inGroup
            },
            panes(all { it.agents }, true), all { it.terminals },
        )
    }

    /** Review requests from every member, the same PR once (from the first bridge that lists it). */
    fun reviews(members: List<Member>, query: String): List<OnBridge<Review>> {
        val q = query.trim()
        return members.flatMap { m -> m.grove?.reviews.orEmpty().map { OnBridge(m.bridge, it) } }
            .filter { q.isEmpty() || "${it.item.repo} ${it.item.title} ${it.item.author}".contains(q, ignoreCase = true) }
            .distinctBy { it.item.url.ifEmpty { "${it.bridge.id}\u0000${it.item.repo}\u0000${it.item.number}" } }
    }

    /** What needs you on every member, for the Grove tab's badge. */
    fun needsYou(members: List<Member>): Int = members.sumOf { needsYouCount(it.grove?.rows.orEmpty(), it.panes) }

    /** The newest notices of every member, newest first. */
    fun notices(members: List<Member>, max: Int = 20): List<OnBridge<Notice>> =
        members.flatMap { m -> m.notices.map { OnBridge(m.bridge, it) } }.sortedByDescending { it.item.at }.take(max)

    /**
     * The machines in view that answered `switch.get` with a timeline, each with only its own groves' reads, keyed by
     * bridge in [reads]. A bridge or grove that doesn't know it is left out, so it shows nothing.
     */
    fun switches(shown: List<Member>, reads: Map<String, Map<String, SwitchRead>>): List<Pair<Member, Map<String, SwitchRead>>> =
        shown.mapNotNull { m ->
            val ids = m.grove?.groves.orEmpty().map { it.id }
            val mine = reads[m.bridge.id].orEmpty().filterKeys { it in ids }
            if (mine.values.none { it.error.isEmpty() }) null else m to mine
        }

    /** "2 of 3 online" when one is down, "" when every member is online. */
    fun health(members: List<Member>): String {
        val up = members.count { it.conn == Conn.Online }
        return if (up == members.size) "" else "$up of ${members.size} online"
    }

    /** One line per member that isn't online, saying why, for the top of the page. */
    fun downNotes(members: List<Member>): List<String> = members.mapNotNull { m ->
        when (val c = m.conn) {
            Conn.Online -> null
            Conn.Connecting -> "${m.bridge.name} is connecting…"
            is Conn.Offline -> "${m.bridge.name} is offline: ${c.why}"
        }
    }

    /** A machine's chip: its name, and its state when it isn't online. */
    fun machineLabel(m: Member): String = when (m.conn) {
        Conn.Online -> m.bridge.name
        Conn.Connecting -> "${m.bridge.name} · connecting"
        is Conn.Offline -> "${m.bridge.name} · offline"
    }

    /** A grove's badge on a group's page: its name, with its machine's, since two machines can both have a "local". */
    fun badge(grove: String, groves: List<GroveInfo>, bridge: Bridge): String {
        val name = groves.firstOrNull { it.id == grove }?.name ?: grove
        return if (name.isEmpty()) bridge.name else "$name · ${bridge.name}"
    }

    /** Bridges for Start work from a group: the group's (the picked machine's first), then the rest. */
    fun startOrder(all: List<Bridge>, members: List<Member>, machine: String): List<Bridge> {
        val first = (members.firstOrNull { it.bridge.id == machine } ?: members.firstOrNull { it.conn == Conn.Online } ?: members.firstOrNull())?.bridge
        val mine = members.map { it.bridge }
        return listOfNotNull(first) + mine.filter { it.id != first?.id } + all.filter { b -> mine.none { it.id == b.id } }
    }
}
