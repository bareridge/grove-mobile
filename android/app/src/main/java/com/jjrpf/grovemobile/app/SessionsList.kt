package com.jjrpf.grovemobile.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Every pane herdr has, by workspace (and by grove when the bridge serves several), each a way
 * into its live screen. A blocked agent is first, as the bridge sorts it.
 */
fun LazyListScope.sessionsSection(panes: List<Pane>, groveNames: Map<String, String>, onOpen: (Pane) -> Unit) {
    if (panes.isEmpty()) return
    for (g in groupPanes(panes)) {
        item(key = "ws-${g.key}") {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Section(g.workspace)
                groveNames[g.grove]?.let { Spacer(Modifier.width(8.dp)); Chip(it, Quiet) }
            }
        }
        items(g.panes, key = { "pane-${it.id}" }) { p ->
            Card(Modifier.fillMaxWidth().clickable { onOpen(p) }, colors = CardDefaults.cardColors(containerColor = Surface)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(statusColor(p.status), "Agent ${p.status}")
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(p.name, fontWeight = FontWeight.SemiBold)
                        Text(paneWords(p), color = Quiet, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/**
 * While the bridge is away: the chats this phone saved from it, newest first, each readable
 * with its full history (docs/how-we-work.md, "Offline chats").
 */
fun LazyListScope.savedChatsSection(saved: List<ThreadInfo>, onOpen: (Pane) -> Unit) {
    if (saved.isEmpty()) return
    item(key = "saved-head") { Section("Saved chats · on this phone") }
    items(saved, key = { "saved-${it.pane}" }) { t ->
        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { onOpen(t.toPane()) }, colors = CardDefaults.cardColors(containerColor = Surface)) {
            Column(Modifier.padding(12.dp)) {
                Text(t.agent.ifEmpty { t.name }.ifEmpty { t.pane }, fontWeight = FontWeight.SemiBold)
                Text(listOf(t.workspace, t.tab).filter { it.isNotBlank() }.joinToString(" › ").ifEmpty { t.pane } + " · saved " + ago(System.currentTimeMillis() - t.savedAt), color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
