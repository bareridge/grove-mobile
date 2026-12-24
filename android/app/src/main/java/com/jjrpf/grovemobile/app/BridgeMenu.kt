package com.jjrpf.grovemobile.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** What can be done to one bridge in the list: edit (name and square), move up or down (not at an end), remove. */
@Composable
fun BridgeMenu(onRename: () -> Unit, onUp: (() -> Unit)?, onDown: (() -> Unit)?, onRemove: () -> Unit, name: String = "") {
    var open by remember { mutableStateOf(false) }
    TextButton(
        onClick = { open = true },
        modifier = Modifier.semantics { contentDescription = if (name.isNotEmpty()) "Actions for $name" else "Bridge actions" },
    ) { Text("⋮", color = Quiet, style = MaterialTheme.typography.titleLarge, modifier = Modifier.clearAndSetSemantics {}) }
    DropdownMenu(open, { open = false }) {
        DropdownMenuItem({ Text("Edit") }, { open = false; onRename() })
        if (onUp != null) DropdownMenuItem({ Text("Move up") }, { open = false; onUp() })
        if (onDown != null) DropdownMenuItem({ Text("Move down") }, { open = false; onDown() })
        DropdownMenuItem({ Text("Remove", color = Bad) }, { open = false; onRemove() })
    }
}
