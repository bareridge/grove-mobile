package com.jjrpf.grovemobile.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** The agent names and pins the pages read, and how to change them (from [AppModel.agents]). */
class AgentNaming(val book: AgentBook, val update: ((AgentBook) -> AgentBook) -> Unit)

val LocalAgents = compositionLocalOf { AgentNaming(AgentBook()) {} }

/** Long-press on an agent: name it, and pin it to the top of its page. */
@Composable
fun AgentDialog(bridgeId: String, p: Pane, onClose: () -> Unit) {
    val naming = LocalAgents.current
    val own = agentLabel(p)
    var name by remember { mutableStateOf(naming.book.label(bridgeId, p)) }
    var pin by remember { mutableStateOf(naming.book.pinned(bridgeId, p)) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("This agent") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.semantics { contentDescription = "Name" })
                Text("Blank uses its own: $own", color = Quiet, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(pin, role = Role.Switch, onValueChange = { pin = it }), verticalAlignment = Alignment.CenterVertically) {
                    Text("Pinned at the top", Modifier.weight(1f))
                    Switch(pin, onCheckedChange = null)
                }
            }
        },
        confirmButton = { TextButton(onClick = { naming.update { it.withName(bridgeId, p, name).withPin(bridgeId, p, pin) }; onClose() }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

/**
 * A bridge's name and its square: one of ten Material icons, or any other Material icon or emoji
 * found by the search (letters typed there can be used as they are), on a colour.
 */
@Composable
fun EditBridgeDialog(bridge: Bridge, index: Int, onSave: (name: String, icon: String, color: Long?) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var name by remember { mutableStateOf(bridge.name) }
    var icon by remember { mutableStateOf(bridge.icon) }
    var color by remember { mutableStateOf(bridge.color) }
    var query by remember { mutableStateOf("") }
    val all = remember { runCatching { parseCodepoints(context.assets.open("material_icons.codepoints").bufferedReader().readLines()) }.getOrDefault(emptyList()) }
    val shown = machineMark(bridge.copy(name = name.ifBlank { bridge.name }, icon = icon, color = color), index)
    val paint = remember { android.graphics.Paint() }
    val choices: List<String> = remember(query) {
        if (query.isBlank()) TOP_ICONS.map { (n, cp) -> iconMark(n, cp) }
        else buildList {
            searchIcons(all, query, 30).forEach { (n, cp) -> add(iconMark(n, cp)) }
            searchEmoji(query, 30).filter { paint.hasGlyph(it) }.forEach { add(it) }
            // What was typed, as it is: an emoji pasted in, or one or two letters.
            cleanMark(query).takeIf { it.isNotEmpty() && (it.length <= 2 || paint.hasGlyph(it)) && it !in this }?.let { add(0, it) }
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Edit bridge") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.semantics { contentDescription = "Name" })
                Text(bridge.url.removePrefix("https://"), color = Quiet, style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MachineSquare(shown, "Its square", 46.dp)
                    OutlinedTextField(query, { query = it }, label = { Text("Search icons and emoji") }, singleLine = true, modifier = Modifier.semantics { contentDescription = "Search icons and emoji" })
                }
                LazyVerticalGrid(GridCells.Adaptive(44.dp), Modifier.fillMaxWidth().height(if (query.isBlank()) 96.dp else 190.dp)) {
                    items(choices) { c ->
                        val on = c == icon
                        Box(
                            Modifier.padding(2.dp).size(40.dp).clip(RoundedCornerShape(10.dp)).background(if (on) Panel2 else Color.Transparent)
                                .clickable(role = Role.Button) { icon = c }.semantics { contentDescription = materialIcon(c)?.first?.replace('_', ' ') ?: c; selected = on },
                            contentAlignment = Alignment.Center,
                        ) {
                            val cp = materialIcon(c)?.second
                            if (cp != null) Text(String(Character.toChars(cp)), fontFamily = MaterialIconsFont, fontSize = 24.sp, color = OnBg, modifier = Modifier.clearAndSetSemantics {})
                            else Text(c, fontSize = 22.sp, color = OnBg)
                        }
                    }
                    if (choices.isEmpty()) item { Text("Nothing found.", color = Quiet) }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MARK_COLORS.forEach { c ->
                        val on = (color ?: shown.color) == c
                        Box(
                            Modifier.size(30.dp).clip(CircleShape).background(Color(c)).then(if (on) Modifier.border(3.dp, OnBg, CircleShape) else Modifier)
                                .clickable(role = Role.Button) { color = c }.semantics { contentDescription = if (on) "Colour, picked" else "Colour"; selected = on },
                        )
                    }
                }
                TextButton(onClick = { icon = ""; color = null }) { Text("Use the default square") }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(name, icon, color) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

