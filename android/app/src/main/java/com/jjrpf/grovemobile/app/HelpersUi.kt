package com.jjrpf.grovemobile.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The line under a pane's header: a task's helpers, or whose helper this is. Null draws nothing. */
val LocalPaneBar = compositionLocalOf<(@Composable () -> Unit)?> { null }

/** "3 helpers", on a task's card and in its chat: amber while one of them waits for you. */
@Composable
fun HelpersChip(helpers: List<Helper>, onClick: () -> Unit) =
    SmallChip(helperCount(helpers.size), if (helpers.any { it.stage == "waiting_user" }) Tone.Warn else Tone.Quiet, onClick = onClick)

/** The list behind the chip: each helper's name, its part and where it stands. */
@Composable
fun HelpersSheet(row: Row, onOpen: (Helper) -> Unit, onClose: () -> Unit) = GroveSheet(onClose) {
    SheetTitle(own("Helpers"), row.folder)
    row.helpers.forEachIndexed { i, h ->
        if (i > 0) RowDivider(0.dp)
        val opens = helperOpens(h)
        Row(
            Modifier.fillMaxWidth().let { if (opens) it.clickable(onClickLabel = own("Open")) { onOpen(h) } else it }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                RowName(h.name)
                if (h.task.isNotEmpty()) Text(h.task, fontSize = 13.5.sp, color = Quiet, maxLines = 3, overflow = TextOverflow.Ellipsis)
                val stage = helperStage(h.stage)
                // grove's stages are the app's own words here; an unknown one is grove's, and masked like any other text.
                val label: CharSequence = if (stage != h.stage) own(stage) else stage
                if (stage.isNotEmpty()) Text(
                    if (h.merged) words(label, own(" · merged")) else label,
                    fontSize = 13.sp, color = if (h.stage == "waiting_user") Warn else Quiet,
                )
            }
            if (h.stage == "waiting_user") NeedsDot() else if (h.stage == "working") WorkingSpinner()
        }
    }
}

/** In a helper's chat or screen: whose it is, and the way back to the task. */
@Composable
fun HelperBar(at: HelperAt, ended: Boolean, onBack: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
) {
    LinkButton(own("‹ Back to the task"), onBack)
    Text(
        words(own(if (ended) "Ended · helper of " else "Helper of "), at.row.folder),
        fontSize = 13.sp, color = Quiet, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
    )
}

/** Under a task's own pane: the way to its helpers. */
@Composable
fun TaskHelpersBar(row: Row, onClick: () -> Unit) = Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) { HelpersChip(row.helpers, onClick) }

/** The head of a helper's prompt: its name, and that it is waiting. */
internal fun waitsFor(name: String) = words(name, own(" is waiting for you"))
