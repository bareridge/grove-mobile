package com.jjrpf.grovemobile.app

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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

// The Vault page (Settings → Vault): see, edit, add and delete what a bridge's vault remembers, and set the vault
// up or restore its key. One page, no search, folders or history. Thin on purpose: VaultController decides and
// vaultOffers (VaultPage.kt) says what is offered; this draws. The window can't be captured while the page is
// open, and a value lives only in this page's own state: nothing is cached, leaving the page forgets it.

/** The Vault page. With more than one bridge, the machine is picked at the top. */
@Composable
fun VaultPage(model: AppModel, embedded: Boolean, back: () -> Unit) {
    val bridges by model.bridges.collectAsState()
    var picked by rememberSaveable { mutableStateOf("") }
    val bridge = bridges.firstOrNull { it.id == picked } ?: bridges.firstOrNull()
    val context = LocalContext.current
    DisposableEffect(Unit) {
        ScreenGuard.hold(context)
        onDispose { ScreenGuard.release(context) }
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        LargeHeader(own("Vault")) { ToolButton(own("Back"), back) { Icon(IconKind.Back, OnBg) } }
        if (bridge == null) { EmptyNote("Add a bridge first."); return@Column }
        if (bridges.size > 1) FilterRow(bridges.map { it.id to it.name }, bridge.id) { picked = it }
        // A new bridge, a new page: whatever was shown for the last one is forgotten.
        key(bridge.id) {
            val secrets = model.secrets(bridge)
            val vault = secrets.vault
            if (vault == null) Note("This phone can't use the vault here.", bad = true)
            else VaultBody(bridge.name, vault, secrets, embedded)
        }
    }
}

@Composable
private fun VaultBody(bridgeName: String, vault: VaultController, secrets: SecretsController, embedded: Boolean) {
    val ui by vault.ui.collectAsState()
    val sui by secrets.ui.collectAsState()
    val scope = rememberCoroutineScope()
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var restoreText by remember { mutableStateOf("") }
    var confirmRemove by remember { mutableStateOf(false) }
    val state = vaultPageState(ui)
    val offers = vaultOffers(ui)
    BackHandler(enabled = open != null || adding) { open = null; adding = false }
    // Leaving the page forgets the names: the next visit asks for the list again.
    DisposableEffect(Unit) { onDispose { vault.leave() } }
    // Opening the page asks for one fingerprint, to list the names: nothing is unsealed but names.
    LaunchedEffect(sui.registered) {
        vault.refresh()
        val now = vault.ui.value
        if (sui.registered && vaultOffers(now).list && now.names == null) vault.loadNames()
    }
    val pad = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, top = 8.dp, bottom = if (embedded) 110.dp else 32.dp)
    Column(pad, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val quiet = MaterialTheme.typography.bodySmall
        val name = open
        when {
            state == VaultPageState.NoVault -> Text("$bridgeName has no vault turned on, or can't be reached.", color = Quiet, style = quiet)
            state == VaultPageState.Unsupported -> Text(ui.unsupportedWhy, color = Bad, style = quiet)
            state == VaultPageState.NotInstalled -> Text(own("The vault isn't installed on this bridge's machine, so secrets can't be remembered."), color = Quiet, style = quiet)
            state == VaultPageState.NotSetUp -> {
                Text(own("A secret you type can be remembered in a sealed vault on the bridge's machine, and read back for an agent only when you approve it. The key stays on this phone, behind your fingerprint or face; a backup goes in your 1Password."), color = Quiet, style = quiet)
                if (!sui.registered) Text(own("Pair this phone first: Settings → Secrets."), color = Bad, style = quiet)
                PillButton(own("Set up the vault"), { scope.launch { vault.setUp() } }, Modifier.fillMaxWidth(), primary = true, enabled = !ui.busy && sui.registered)
            }
            state == VaultPageState.NoKey -> {
                Text(own("The vault is set up, but this phone doesn't hold its key. Paste the backup key from your 1Password to bring it back."), color = Quiet, style = quiet)
                if (!sui.registered) Text(own("Pair this phone first: Settings → Secrets."), color = Bad, style = quiet)
                SecureField(restoreText, { restoreText = it }, false, "Paste the vault's backup key")
                PillButton(own("Restore the key"), { scope.launch { if (vault.restore(restoreText)) restoreText = "" } }, Modifier.fillMaxWidth(), primary = true, enabled = !ui.busy && sui.registered && restoreText.isNotBlank())
            }
            name != null -> VaultDetail(name, vault, ui, offers, onGone = { open = null })
            else -> {
                offers.note?.let { Text(it, color = Quiet, style = quiet) }
                if (!sui.registered) Text(own("Pair this phone first: Settings → Secrets."), color = Bad, style = quiet)
                val names = ui.names
                if (adding) VaultAdd(vault, ui, names, onDone = { adding = false })
                else PillButton(own("Add a secret"), { adding = true }, Modifier.fillMaxWidth(), primary = true, enabled = !ui.busy && sui.registered)
                when {
                    names == null -> PillButton(own("Show remembered names"), { scope.launch { vault.loadNames() } }, Modifier.fillMaxWidth(), enabled = !ui.busy && sui.registered)
                    names.isEmpty() -> EmptyNote("Nothing is remembered yet. Add a secret here, or tick \"Remember in Grove vault\" when you send one.")
                    else -> names.forEach { n ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = "Open $n") { open = n }, verticalAlignment = Alignment.CenterVertically) {
                            Text(n, Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                        }
                    }
                }
                LinkButton(own("Remove the key from this phone")) { confirmRemove = true }
            }
        }
        ui.message?.let { Text(it, color = if (ui.ok) Quiet else Bad, style = quiet) }
    }
    ui.backup?.let { VaultBackupDialog(it) { vault.dismissBackup() } }
    if (confirmRemove) ConfirmDialog(
        "Remove the vault key from this phone?", "This phone can no longer unseal the vault, so it can't remember or read anything until you restore the key from your backup. The vault and its secrets stay as they are.", "Remove", danger = true,
        onYes = { confirmRemove = false; vault.forgetKey() }, onNo = { confirmRemove = false },
    )
}

/** One remembered name: its value (masked, with Show and Copy) when the bridge can reveal it, a field to change it, and Delete. */
@Composable
internal fun VaultDetail(name: String, vault: VaultController, ui: VaultUi, offers: VaultOffers, onGone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Not rememberSaveable: a value never goes into saved state.
    var ed by remember(name) { mutableStateOf(VaultEdit()) }
    var shown by remember(name) { mutableStateOf(false) }
    var copied by remember(name) { mutableStateOf(false) }
    var confirmDelete by remember(name) { mutableStateOf(false) }
    // A stored file comes back as bytes held by this one owner until it is saved or dismissed; its text (when it really is text) is shown as a value is.
    var held by remember(name) { mutableStateOf<PickedSecretFile?>(null) }
    var heldText by remember(name) { mutableStateOf<String?>(null) }
    var heldShown by remember(name) { mutableStateOf(false) }
    var saveJob by remember(name) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var revealJob by remember(name) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val heldNow = androidx.compose.runtime.rememberUpdatedState(held)
    val saveJobNow = androidx.compose.runtime.rememberUpdatedState(saveJob)
    val revealJobNow = androidx.compose.runtime.rememberUpdatedState(revealJob)
    val take: (Revealed?) -> Unit = { r ->
        when (r) {
            is Revealed.Text -> { ed = ed.revealed(r.value); copied = false }
            is Revealed.File -> { held?.let { dropFile(saveJob, it) }; held = r.file; heldText = r.shown; heldShown = false; copied = false }
            null -> {}
        }
    }
    // One fingerprint to read it, only on a bridge that can.
    LaunchedEffect(name) {
        if (offers.view) revealJob = scope.launch { take(vault.revealItem(name)) }
    }
    // Leaving the page cancels a reveal or save in progress and lets the file go (the wipe waits for the write to stop).
    DisposableEffect(name) { onDispose { ed = VaultEdit(); revealJobNow.value?.cancel(); saveJobNow.value?.cancel(); heldNow.value?.wipe(); heldText = null } }
    // The system's save dialog: nothing is written until the person picks a place, and what it makes is cleaned up if the save doesn't finish.
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: android.net.Uri? ->
        val f = held
        if (uri != null && f != null) {
            saveJob = scope.launch {
                val end = vault.saveFile(f, DocumentSink(context.contentResolver, uri))
                if (end is SaveEnd.Saved) {
                    dropFile(null, f)
                    if (held === f) { held = null; heldText = null; heldShown = false; copied = false }
                }
            }
        } else if (uri != null) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { try { DocumentSink(context.contentResolver, uri).delete() } catch (_: Exception) { } }
        }
    }
    Text(name, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
    if (offers.view) {
        val v = ed.value
        val f = held
        if (f != null) {
            Text("This is a file: ${f.name}", fontWeight = FontWeight.SemiBold)
            Text(fileSizeWords(f.size) + if (heldText == null) " · its contents aren't shown" else "", color = Quiet, style = MaterialTheme.typography.bodySmall)
            heldText?.let { t ->
                Text(if (heldShown) t else VAULT_MASK, fontFamily = FontFamily.Monospace, softWrap = true)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    PillButton(if (heldShown) "Hide" else "Show", { heldShown = !heldShown }, Modifier.weight(1f))
                    PillButton(if (copied) "Copied" else "Copy", { VaultClip.copy(context, "Grove vault value", t); copied = true }, Modifier.weight(1f))
                }
                Text("Copy marks the clipboard sensitive and clears it after $VAULT_CLIP_SECONDS seconds, once this app can see the clipboard again if you switch away.", color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                PillButton(own("Save to phone"), { picker.launch(safeFilename(f.name)) }, Modifier.weight(1f), primary = true, enabled = !ui.busy)
                PillButton(own("Dismiss"), { dropFile(saveJob, f); held = null; heldText = null; heldShown = false; copied = false }, Modifier.weight(1f), enabled = !ui.busy || ui.progress?.cancellable == true)
            }
            Text(own("You choose where it goes; nothing is written until you do. It is held in memory only until it is saved or dismissed."), color = Quiet, style = MaterialTheme.typography.bodySmall)
            ui.progress?.let { SendProgressRow(it) { saveJob?.cancel() } }
        } else if (v != null) {
            Text(if (shown) v else VAULT_MASK, fontFamily = FontFamily.Monospace, softWrap = true)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                PillButton(if (shown) "Hide" else "Show", { shown = !shown }, Modifier.weight(1f))
                PillButton(if (copied) "Copied" else "Copy", { VaultClip.copy(context, "Grove vault value", v); copied = true }, Modifier.weight(1f))
            }
            Text("Copy marks the clipboard sensitive and clears it after $VAULT_CLIP_SECONDS seconds, once this app can see the clipboard again if you switch away.", color = Quiet, style = MaterialTheme.typography.bodySmall)
        } else if (ui.busy) {
            val p = ui.progress
            if (p != null) SendProgressRow(p) { revealJob?.cancel() }
            else Text(own("Waiting for your fingerprint…"), color = Quiet)
        } else {
            PillButton(own("Show the value"), { revealJob = scope.launch { take(vault.revealItem(name)) } }, Modifier.fillMaxWidth())
        }
    } else {
        offers.note?.let { Text(it, color = Quiet, style = MaterialTheme.typography.bodySmall) }
    }
    Text(if (offers.view) "Change the value" else "Replace the value", color = Quiet, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
    SecureField(ed.draft, { ed = ed.typed(it) }, shown && offers.view, "New value")
    PillButton(own("Save"), { val sent = ed.draft; scope.launch { if (vault.save(name, sent)) { held?.let { dropFile(saveJob, it) }; held = null; heldText = null; heldShown = false; copied = false; ed = ed.saved(sent, offers.view) } } }, Modifier.fillMaxWidth(), primary = true, enabled = !ui.busy && ed.canSave)
    PillButton(own("Delete"), { confirmDelete = true }, Modifier.fillMaxWidth(), danger = true, enabled = !ui.busy)
    LinkButton(own("Back to the list")) { onGone() }
    if (confirmDelete) ConfirmDialog(
        "Forget $name?", "The vault deletes this secret. Agents can't read it again, and you will have to approve with your fingerprint.", "Forget", danger = true,
        onYes = { confirmDelete = false; scope.launch { if (vault.forget(name)) onGone() } }, onNo = { confirmDelete = false },
    )
}

/** Adding a secret: a name (an environment variable's, as typed input requires) and a value. Adding a name already there replaces it, and says so. */
@Composable
internal fun VaultAdd(vault: VaultController, ui: VaultUi, names: List<String>?, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    // Not rememberSaveable: a typed value never goes into saved state.
    var value by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var file by remember { mutableStateOf<PickedSecretFile?>(null) }
    var fileProblem by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val problem = vaultNameProblem(name)
    // Leaving the form stops the save and lets the file go (the wipe waits for a save that cannot stop).
    val fileNow = androidx.compose.runtime.rememberUpdatedState(file)
    val savingNow = androidx.compose.runtime.rememberUpdatedState(saving)
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { savingNow.value?.cancel(); fileNow.value?.wipe() } }
    SheetField("Name", name, { name = it.trim() }, "API_TOKEN")
    val chosen = file
    if (chosen != null) {
        PickedFileRow(chosen, enabled = !ui.busy || ui.progress?.cancellable == true) { dropFile(saving, chosen); file = null; value = "" }
    } else {
        SecureField(value, { value = it }, shown)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            LinkButton(if (shown) "Hide" else "Show") { shown = !shown }
            ChooseFileButton({ res ->
                when (res) {
                    is FileRead.Ok -> { file = res.file; value = res.file.text; fileProblem = null }
                    is FileRead.Refused -> fileProblem = res.why
                }
            }, enabled = !ui.busy, limit = ui.fileLimit)
        }
    }
    fileProblem?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
    if (name.isNotEmpty() && problem != null) Text(problem, color = Bad, style = MaterialTheme.typography.bodySmall)
    else if (vaultReplaces(name, names)) Text("$name is already remembered: this replaces its value.", color = Quiet, style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        PillButton(own("Cancel"), { value = ""; file?.let { dropFile(saving, it) }; file = null; onDone() }, Modifier.weight(1f), enabled = !ui.busy)
        PillButton(own("Save"), { saving = scope.launch { if (vault.save(name, value, file)) { value = ""; file?.wipe(); file = null; onDone() } } }, Modifier.weight(1f), primary = true, enabled = !ui.busy && problem == null && (value.isNotEmpty() || file?.isFile == true))
    }
    ui.progress?.let { SendProgressRow(it) { saving?.cancel() } }
}

/**
 * The clipboard, for a value: marked sensitive (Android 13+) and cleared after [VAULT_CLIP_SECONDS] seconds if it still holds
 * what was copied. An app that isn't in front can't read the clipboard, so then it tries again every few seconds (for up to
 * [VAULT_CLIP_GIVE_UP_SECONDS]) and clears as soon as it can see that the clip is still its own.
 */
internal object VaultClip {
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null

    fun copy(context: Context, label: String, text: String) {
        val app = context.applicationContext
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(label, text)
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        cm.setPrimaryClip(clip)
        pending?.let(handler::removeCallbacks)
        var waited = VAULT_CLIP_SECONDS
        val wipe = object : Runnable {
            override fun run() {
                val label2 = try { cm.primaryClipDescription?.label?.toString() } catch (_: Exception) { null }
                when (clipWipe(label2, label)) {
                    ClipWipe.Clear -> { try { cm.clearPrimaryClip() } catch (_: Exception) {}; pending = null }
                    ClipWipe.Retry -> if (waited < VAULT_CLIP_GIVE_UP_SECONDS) { waited += VAULT_CLIP_RETRY_SECONDS; handler.postDelayed(this, VAULT_CLIP_RETRY_SECONDS * 1000L) } else pending = null
                    ClipWipe.Drop -> pending = null
                }
            }
        }
        pending = wipe
        handler.postDelayed(wipe, VAULT_CLIP_SECONDS * 1000L)
    }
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
        title = { Text(own("Save the vault's backup key"), color = OnBg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(own("This key opens the vault. It is shown only once, and the bridge never keeps it. Save it in 1Password now: if this phone's copy is ever lost (a new phone, or new fingerprints), this is the only way back to what the vault holds."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                Text(key, color = OnBg, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(if (copied) "Copied" else "Copy", { copySensitive(context, key); copied = true }, Modifier.weight(1f))
                    PillButton(own("Send to 1Password"), { shareKey(context, key) }, Modifier.weight(1f))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (copied) clearClipboard(context); onDone() }) { Text(own("I've saved it"), color = Accent, fontWeight = FontWeight.SemiBold) }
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
        if (!Shots.refuse()) context.startActivity(Intent.createChooser(send, "Save the vault key in").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {}
}
