package com.jjrpf.grovemobile.app

// Which secret requests show where (#40), apart from the Compose code so it can be tested.
// SecretsController holds the requests; these only choose among them.
object SecretSelect {
    /** The worktree ("repo/folder") whose workspace holds [pane], or null for an agent outside any worktree. */
    fun worktreeOf(pane: Pane, rows: List<Row>, panes: List<Pane>): String? =
        rows.firstOrNull { r -> panesOf(r, panes).any { it.id == pane.id } || (r.workspace != null && r.workspace == pane.workspaceId) }
            ?.let { "${it.repo}/${it.folder}" }

    /**
     * The requests that belong to a chat: its worktree's, or, with no worktree, those that name
     * no worktree but the chat's own agent. Anything else is not this chat's.
     */
    fun forChat(pending: List<PendingSecret>, pane: Pane, worktree: String?): List<PendingSecret> =
        if (worktree != null) pending.filter { it.worktree == worktree }
        else pending.filter { it.worktree.isEmpty() && pane.agent.isNotEmpty() && it.agent == pane.agent }

    /** The first of [mine] the sheet hasn't opened for yet: a request opens it once, however often it is closed. */
    fun nextToOpen(mine: List<PendingSecret>, opened: Collection<String>): PendingSecret? = mine.firstOrNull { it.id !in opened }

    /** Each machine in view with its pending requests, in the group's order; machines with none are left out. */
    fun forGroup(members: List<Member>, inView: List<Member>, pendingOf: (Bridge) -> List<PendingSecret>): List<Pair<Bridge, List<PendingSecret>>> {
        val ids = inView.map { it.bridge.id }.toSet()
        return members.filter { it.bridge.id in ids }.mapNotNull { m -> pendingOf(m.bridge).takeIf { it.isNotEmpty() }?.let { m.bridge to it } }
    }
}
