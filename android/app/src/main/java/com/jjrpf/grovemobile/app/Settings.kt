package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

/** Which look the app wears. */
enum class ThemeChoice(val key: String, val label: String) {
    System("system", "Follow the phone"), Dark("dark", "Dark"), Light("light", "Light");

    fun isDark(phoneIsDark: Boolean) = when (this) { System -> phoneIsDark; Dark -> true; Light -> false }

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: System }
}

/**
 * The phone's own choices, kept in its private preferences. [hiddenGroves] are grove ids the
 * Grove page leaves out, per bridge (a bridge id maps to its hidden grove ids). The notification
 * fields are the defaults a new subscription starts with (`Prefs` in the bridge protocol): which
 * kinds to be told about, and whether to be quiet.
 */
data class Settings(
    val theme: ThemeChoice = ThemeChoice.System,
    val hiddenGroves: Map<String, Set<String>> = emptyMap(),
    val notifyKinds: Map<String, Boolean> = NOTICE_KINDS.associateWith { true },
    val quiet: Boolean = false,
    /** How firm the buzz under taps and results is: one of [HAPTIC_LEVELS]. */
    val haptics: String = "medium",
    /** An ongoing notification while agents work (#76). Off until asked for. */
    val ongoing: Boolean = false,
    /** Whether the first-time Taildrop Inbox send guide has been dismissed. */
    val inboxTipSeen: Boolean = false,
    /** The list layouts being tried; only an edge or debug build follows them ([ListLook.of]). */
    val headerLook: HeaderLook = HeaderLook.Bar,
    val rowLook: RowLook = RowLook.Slim,
) {
    fun hidden(bridgeId: String): Set<String> = hiddenGroves[bridgeId].orEmpty()

    fun withGroveShown(bridgeId: String, groveId: String, shown: Boolean): Settings {
        val now = hidden(bridgeId).let { if (shown) it - groveId else it + groveId }
        return copy(hiddenGroves = if (now.isEmpty()) hiddenGroves - bridgeId else hiddenGroves + (bridgeId to now))
    }

    fun withKind(kind: String, on: Boolean) = copy(notifyKinds = notifyKinds + (kind to on))

    /** The `prefs` object `notify.subscribe` takes. */
    fun notifyPrefs(): JSONObject = JSONObject().put("kinds", JSONObject(notifyKinds as Map<*, *>)).put("quiet", quiet)

    fun encode(): String = JSONObject()
        .put("theme", theme.key)
        .put("quiet", quiet)
        .put("haptics", haptics)
        .put("kinds", JSONObject(notifyKinds as Map<*, *>))
        .put("hidden", JSONObject().also { o -> hiddenGroves.forEach { (b, g) -> o.put(b, JSONArray(g.toList())) } })
        .also { if (ongoing) it.put("ongoing", true) }
        .also { if (inboxTipSeen) it.put("inboxTipSeen", true) }
        .put("headerLook", headerLook.key)
        .put("rowLook", rowLook.key)
        .toString()

    companion object {
        /** The notice kinds the bridge knows (`Prefs.kinds`), with the words a person reads. */
        val HAPTIC_LEVELS = listOf("off", "light", "medium", "strong")
        val NOTICE_KINDS = listOf("waiting", "finished", "pr", "review", "agent")
        fun kindLabel(kind: String) = when (kind) {
            "waiting" -> "An agent is waiting on me"
            "finished" -> "An agent finished"
            "pr" -> "My pull requests change"
            "review" -> "Someone asks me to review"
            "agent" -> "Agent messages (grove notify)"
            else -> kind
        }

        /**
         * Reads what [encode] wrote; anything missing or odd falls back to the default. A `layout`
         * saved by an older build (which pages sat in the bar) is read past and ignored: the bar is
         * the same for everyone now.
         */
        fun decode(json: String?): Settings {
            val o = try { JSONObject(json ?: return Settings()) } catch (e: Exception) { return Settings() }
            val kinds = o.optJSONObject("kinds")
            val hidden = o.optJSONObject("hidden")
            return Settings(
                theme = ThemeChoice.of(o.optString("theme")),
                quiet = o.optBoolean("quiet", false),
                haptics = when (val h = o.opt("haptics")) {
                    is Boolean -> if (h) "medium" else "off" // the first build kept a plain switch
                    is String -> h.takeIf { it in HAPTIC_LEVELS } ?: "medium"
                    else -> "medium"
                },
                notifyKinds = NOTICE_KINDS.associateWith { kinds?.optBoolean(it, true) ?: true },
                hiddenGroves = hidden?.keys()?.asSequence()?.mapNotNull { b ->
                    val ids = hidden.optJSONArray(b)?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }.toSet() }
                    if (ids.isNullOrEmpty()) null else b to ids
                }?.toMap().orEmpty(),
                ongoing = o.opt("ongoing") == true,
                inboxTipSeen = o.opt("inboxTipSeen") == true,
                headerLook = HeaderLook.of(o.optString("headerLook")),
                rowLook = RowLook.of(o.optString("rowLook")),
            )
        }
    }
}

/** The grove state with the groves a person hid taken out: their rows, reviews and the grove itself. */
fun GroveState.without(hidden: Set<String>): GroveState =
    if (hidden.isEmpty()) this else copy(
        groves = groves.filterNot { it.id in hidden },
        rows = rows.filterNot { it.grove in hidden },
        reviews = reviews.filterNot { it.grove in hidden },
    )

/** What `update.check` came back with, in words for the Settings page. */
data class UpdateResult(val updated: Boolean, val text: String)

/** [channel] is the bridge's update channel (stable or edge), when it says one. */
fun describeUpdate(updated: Boolean, reason: String, version: String, from: String, to: String, restart: Boolean, channel: String = ""): UpdateResult {
    val on = if (channel.isNotEmpty()) " on $channel" else ""
    if (updated) return UpdateResult(true, "Updated$on ${from.ifEmpty { "?" }} → ${to.ifEmpty { "?" }}" + if (restart) ". The bridge is restarting; the app reconnects by itself." else ".")
    val details = listOf(version, if (channel.isNotEmpty()) "$channel channel" else "").filter { it.isNotEmpty() }
    return UpdateResult(false, reason.ifEmpty { "up to date" }.replaceFirstChar { it.uppercase() } + (if (details.isNotEmpty()) " (${details.joinToString(", ")})" else "") + ".")
}

/**
 * This app's version and channel for Settings, and how it updates: a stable build from the
 * releases, an edge build (its own app, "Grove Edge") from the edge pre-releases.
 */
fun describeApp(version: String, channel: String): Pair<String, String> =
    if (channel == "edge") "This app: $version (edge)" to "An edge build, beside the stable app: it checks edge pre-releases for updates and may change or break before a stable release."
    else "This app: $version" to "Checks GitHub Releases (or a connected bridge) for new APKs."
