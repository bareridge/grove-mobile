package com.jjrpf.grovemobile.app

/**
 * Where Start work can run (#48): every grove of every bridge the phone knows, not only the
 * open bridge's. A grove is chosen first, then a repo of that grove, and the action goes to the
 * bridge that serves it. Nothing here decides whether a grove may start work: its bridge and
 * grove do that, and say so in the result.
 */
data class StartTarget(val bridgeId: String, val bridgeName: String, val grove: GroveInfo, val online: Boolean) {
    /** Unique across bridges: a grove id is only unique within its bridge. */
    val key: String get() = "$bridgeId\u001f${grove.id}"
}

/** One bridge as Start work sees it: whether it is connected, and the groves it last said it has. */
data class BridgeGroves(val bridge: Bridge, val online: Boolean, val groves: List<GroveInfo>, val hidden: Set<String> = emptySet())

object StartTargets {
    /** The open bridge's groves first, then the other bridges' in the list's order; groves hidden in Settings left out. */
    fun of(currentBridge: String, bridges: List<BridgeGroves>): List<StartTarget> =
        (bridges.filter { it.bridge.id == currentBridge } + bridges.filter { it.bridge.id != currentBridge })
            .flatMap { b -> b.groves.filter { it.id !in b.hidden }.map { StartTarget(b.bridge.id, b.bridge.name, it, b.online) } }

    /** The grove picked to begin with: the open bridge's first reachable one, else any reachable one, else the first. */
    fun initial(targets: List<StartTarget>, currentBridge: String): StartTarget? =
        targets.firstOrNull { it.bridgeId == currentBridge && it.online } ?: targets.firstOrNull { it.online } ?: targets.firstOrNull()

    /**
     * A target's chip: the grove's name, with its machine (the bridge's name) once the choices span
     * more than one bridge, since the same grove name can be on two machines. An offline one says so.
     */
    fun label(t: StartTarget, all: List<StartTarget>): String {
        val machines = all.map { it.bridgeId }.distinct().size > 1
        val name = if (machines) "${t.grove.name} · ${t.bridgeName}" else t.grove.name
        return if (t.online) name else "$name (offline)"
    }

    /** "in <grove> on <machine>" for the sheet's title, or "" with only one grove to choose from. */
    fun where(t: StartTarget?, all: List<StartTarget>): String = when {
        t == null || all.size < 2 -> ""
        all.map { it.bridgeId }.distinct().size > 1 -> "in ${t.grove.name} on ${t.bridgeName}"
        else -> "in ${t.grove.name}"
    }
}
