package com.jjrpf.grovemobile.app

// Switching a worktree's agent and its permission mode from the phone (#72). What each choice is
// called lives here, in plain Kotlin the JVM tests reach; whether grove allows a switch is grove's
// answer after the tap, shown as it is. grove's refusals (agent busy, not offered, Windows restart)
// are not re-derived anywhere in the app.

/** One of grove's four permission modes, safest first. [id] is what `grove mode` takes. */
data class PermissionMode(val id: String, val label: String, val about: String, val danger: Boolean = false)

val PERMISSION_MODES = listOf(
    PermissionMode("ask", "Ask", "Asks before editing files or running commands."),
    PermissionMode("edits", "Edits", "Edits files freely; still asks before commands."),
    PermissionMode("auto", "Auto", "Runs most things on its own; a few destructive commands stay blocked."),
    PermissionMode("full", "Full", "Runs everything without asking. Only for work you trust.", danger = true),
)

/** An agent kind `grove switch-agent` takes, with the name drawn for it. grove refuses one its pack doesn't offer. */
data class AgentChoice(val id: String, val label: String)

val AGENT_CHOICES = listOf(AgentChoice("claude", "Claude"), AgentChoice("opencode", "OpenCode"), AgentChoice("codex", "Codex"))

fun modeLabel(mode: String) = PERMISSION_MODES.firstOrNull { it.id == mode }?.label?.lowercase() ?: mode

fun agentLabel(agent: String) = AGENT_CHOICES.firstOrNull { it.id == agent }?.label ?: agent

/**
 * The mode to show for a row: the entry of the agent kind running in it ([agentKind], from its pane),
 * else the first one grove sent. Null when this grove sends none: nothing is drawn.
 */
fun modeOf(r: Row, agentKind: String = ""): AgentMode? = r.modes.firstOrNull { agentKind.isNotEmpty() && it.agent == agentKind } ?: r.modes.firstOrNull()

/** The agents offered as a switch target: all but the one already running. */
fun switchTargets(current: String): List<AgentChoice> = AGENT_CHOICES.filter { it.id != current }

/** What the confirmation of a switch says; the agent's busy state is grove's to refuse, so it is only named. */
fun switchAgentBody(folder: String, agent: String, model: String): String {
    val on = model.trim().takeIf { it.isNotEmpty() }?.let { " on $it" }.orEmpty()
    return "Stops the agent in $folder and starts ${agentLabel(agent)}$on in the same workspace, briefed with a note of the conversation so far. grove refuses while the agent is working or waiting on you."
}

fun modeBody(m: PermissionMode) = m.about + " grove checks it first and says if it can't."
