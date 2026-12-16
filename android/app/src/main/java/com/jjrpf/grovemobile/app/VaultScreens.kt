package com.jjrpf.grovemobile.app

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

// The Grove vault in Settings → Secrets, under the phone's pairing: set it up, show the backup key once,
// restore it, list the stored names and forget one. Thin on purpose: VaultController decides, this draws.
// Nothing here is drawn for a bridge without the vault, so a bridge that never turns it on looks as before.

/** The vault's part of Settings → Secrets for one bridge. [paired] is whether this phone is registered with the bridge. */
@Composable
fun VaultSection(vault: VaultController, paired: Boolean) {
    val ui by vault.ui.collectAsState()
    val scope = rememberCoroutineScope()
    // Not rememberSaveable: the backup key being pasted never goes into saved state.
    var restoreText by remember { mutableStateOf("") }
    var forgetName by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    LaunchedEffect(paired) { vault.refresh() }
    if (!ui.available) return
    Column(Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Grove vault", fontWeight = FontWeight.SemiBold)
        when {
            !ui.supported -> Text(ui.unsupportedWhy, color = Bad, style = MaterialTheme.typography.bodySmall)
            !ui.installed -> Text("The vault isn't installed on the bridge's machine, so secrets can't be remembered.", color = Quiet, style = MaterialTheme.typography.bodySmall)
            !ui.setup -> {
                Text("A secret you type here can be remembered in a sealed vault on the bridge's machine, and read back for an agent only when you approve it. The key stays on this phone, behind your fingerprint or face; a backup goes in your 1Password.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                if (!paired) Text("Pair this phone first, above.", color = Bad, style = MaterialTheme.typography.bodySmall)
                PillButton("Set up the vault", { scope.launch { vault.setUp() } }, Modifier.fillMaxWidth(), primary = true, enabled = !ui.busy && paired)
            }
            !ui.hasKey -> {
                Text("The vault is set up, but this phone doesn't hold its key. Paste the backup key from your 1Password to bring it back.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                SecureField(restoreText, { restoreText = it }, false, "Paste the vault's backup key")
                PillButton("Restore the key", { scope.launch { if (vault.restore(restoreText)) restoreText = "" } }, Modifier.fillMaxWidth(), primary = true, enabled = !ui.busy && paired && restoreText.isNotBlank())
            }
            else -> {
                Text("This phone holds the vault key. It opens only with your fingerprint or face, once for each thing asked of the vault.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                val names = ui.names
                if (names == null) {
                    PillButton("Show remembered secrets", { scope.launch { vault.loadNames() } }, Modifier.fillMaxWidth(), enabled = !ui.busy)
                } else if (names.isEmpty()) {
                    Text("Nothing is remembered yet. Tick \"Remember in Grove vault\" when you send a secret.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                } else {
                    names.forEach { n ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(n, Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                            LinkButton("Forget") { forgetName = n }
                        }
                    }
                }
                LinkButton("Remove the key from this phone") { confirmRemove = true }
            }
        }
        ui.message?.let { Text(it, color = if (ui.ok) Quiet else Bad, style = MaterialTheme.typography.bodySmall) }
    }
    ui.backup?.let { VaultBackupDialog(it) { vault.dismissBackup() } }
    forgetName?.let { n ->
        ConfirmDialog(
            "Forget $n?", "The vault deletes this secret. Agents can't read it again, and you will have to approve with your fingerprint.", "Forget", danger = true,
            onYes = { forgetName = null; scope.launch { vault.forget(n) } }, onNo = { forgetName = null },
        )
    }
    if (confirmRemove) ConfirmDialog(
        "Remove the vault key from this phone?", "This phone can no longer unseal the vault, so it can't remember or read anything until you restore the key from your backup. The vault and its secrets stay as they are.", "Remove", danger = true,
        onYes = { confirmRemove = false; vault.forgetKey() }, onNo = { confirmRemove = false },
    )
}

/**
 * The vault's key, shown once, to be saved in the person's 1Password. The window can't be captured while it shows;
 * a copy is marked sensitive and removed from the clipboard when the dialog closes. It can't be dismissed by a tap outside.
 */
@Composable
private fun VaultBackupDialog(key: String, onDone: () -> Unit) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        ScreenGuard.hold(context)
        onDispose { ScreenGuard.release(context) }
    }
    AlertDialog(
        onDismissRequest = {},
        containerColor = Panel, shape = RoundedCornerShape(22.dp),
        title = { Text("Save the vault's backup key", color = OnBg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This key opens the vault. It is shown only once, and the bridge never keeps it. Save it in 1Password now: if this phone's copy is ever lost (a new phone, or new fingerprints), this is the only way back to what the vault holds.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                Text(key, color = OnBg, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(if (copied) "Copied" else "Copy", { copySensitive(context, key); copied = true }, Modifier.weight(1f))
                    PillButton("Send to 1Password", { shareKey(context, key) }, Modifier.weight(1f))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (copied) clearClipboard(context); onDone() }) { Text("I've saved it", color = Accent, fontWeight = FontWeight.SemiBold) }
        },
    )
}

private fun copySensitive(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText("Grove vault key", text)
    // Keeps the key out of the clipboard preview some keyboards and launchers show (Android 13+).
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    cm.setPrimaryClip(clip)
}

private fun clearClipboard(context: Context) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    try { cm.clearPrimaryClip() } catch (_: Exception) {}
}

/** The system share sheet, where 1Password (or any other place the person keeps it) can take the key. */
private fun shareKey(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_TITLE, "Grove vault key")
    try {
        context.startActivity(Intent.createChooser(send, "Save the vault key in").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {}
}
