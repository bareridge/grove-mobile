package com.jjrpf.grovemobile.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Secret requests on screen: a card per waiting request (Approve with a fingerprint, Deny), and
// the pairing and history in Settings. Thin on purpose: SecretsController decides, this draws.

/** "1:05 left", or "Expired". */
internal fun secretTimeLeft(expires: Long, now: Long): String {
    val s = ((expires - now) / 1000).coerceAtLeast(0)
    return if (expires <= now) "Expired" else "%d:%02d left".format(s / 60, s % 60)
}

/** A request's history line: "approved · once", "denied", "expired". */
internal fun secretOutcomeWords(e: SecretEntry): String = when {
    e.outcome == "approved" && e.scope == SecretScope.Worktree.wire -> "approved for $WORKTREE_GRANT_MINUTES min in this worktree"
    e.outcome == "approved" && e.scope == "enroll" -> "approved: a browser can now open the vault without the phone, until it's switched off"
    e.outcome == "approved" && e.scope == "vault" -> "approved, the vault unsealed for this one read"
    e.outcome == "approved" -> "approved, once"
    e.outcome == "sent" && e.scope == "vault" -> "sent, sealed to the agent, and remembered in the vault"
    e.outcome == "sent" -> "sent, sealed to the agent"
    else -> e.outcome
}

/**
 * The requests waiting for this phone's answer. With [worktree] ("repo/folder") only that
 * worktree's; without, all of them (the Grove page). Draws nothing when none wait.
 */
@Composable
fun SecretCards(controller: SecretsController, worktree: String? = null, mark: MarkStyle? = null, only: ((PendingSecret) -> Boolean)? = null) {
    val ui by controller.ui.collectAsState()
    val shown = ui.pending.filter { (worktree == null || it.worktree == worktree) && (only == null || only(it)) }
    if (shown.isEmpty()) return
    // While a value can be typed, the phone's screen can't be captured or shown in recents.
    val typing = shown.any { it.isInput }
    val context = LocalContext.current
    DisposableEffect(typing) {
        if (typing) ScreenGuard.hold(context)
        onDispose { if (typing) ScreenGuard.release(context) }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(shown.size) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { now = System.currentTimeMillis(); delay(1000) } } }
    Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.forEach { r -> SecretCard(controller, r, ui, now, mark) }
        ui.message?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun SecretCard(controller: SecretsController, r: PendingSecret, ui: SecretsUi, now: Long, mark: MarkStyle? = null) {
    val scope = rememberCoroutineScope()
    var scopeChoice by rememberSaveable(r.id) { mutableStateOf(SecretScope.Once) }
    val lapsed = r.lapsed(now)
    // Not rememberSaveable: a typed value never goes into saved state.
    var typed by remember(r.id) { mutableStateOf("") }
    var shown by remember(r.id) { mutableStateOf(false) }
    // A chosen file's text stands in for a typed value; not saved state either.
    var file by remember(r.id) { mutableStateOf<PickedSecretFile?>(null) }
    var fileProblem by remember(r.id) { mutableStateOf<String?>(null) }
    // The send in flight, so Cancel can stop its sealing.
    var sending by remember(r.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // Leaving the card, or the request lapsing, stops the send and lets the file go (the wipe waits for a send that cannot stop).
    val fileNow = rememberUpdatedState(file)
    val sendingNow = rememberUpdatedState(sending)
    DisposableEffect(r.id) { onDispose { sendingNow.value?.cancel(); fileNow.value?.wipe() } }
    LaunchedEffect(lapsed) { if (lapsed) { fileNow.value?.let { dropFile(sendingNow.value, it) }; file = null; typed = "" } }
    val vaultUi by controller.vaultUi.collectAsState()
    // Off unless ticked, for this one secret.
    var keep by rememberSaveable(r.id) { mutableStateOf(false) }
    // Whether the vault can remember this secret, or hold one for an agent to read, is asked when the card shows.
    LaunchedEffect(r.id) { if (r.isInput || r.isVault) controller.vault?.refresh() }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (r.isEnroll) "Keep the vault in a browser" else if (r.isPair) "Register a browser passkey" else if (r.isApprove) "Approval requested" else if (r.isInput) "Secret needed" else if (r.isVault) "Stored secret requested" else "Secret requested", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                Text(secretTimeLeft(r.expires, now), color = if (lapsed) Bad else Quiet, style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // On a linked group's page the machine's own square says which machine asked.
                mark?.let { MachineSquare(it, null, 18.dp) }
                Text(listOf(r.machine, r.worktree, r.agent).filter { it.isNotEmpty() }.joinToString(" · "), color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
            val pair = r.pairDetail
            if (pair == null && !r.isEnroll) Text(if (r.isApprove) r.what else if (r.isInput) r.label.ifEmpty { r.name } else if (r.isVault) r.name else r.ref, fontWeight = FontWeight.SemiBold)
            if (r.isApprove && r.detail.isNotEmpty()) Text(r.detail)
            if (pair != null) {
                // The browser and passkey names are what the desktop page claims; only the match code is checked by the person.
                if (pair.browser.isNotEmpty()) Text("Browser (as it says): ${pair.browser}")
                if (pair.passkeyName.isNotEmpty()) Text("Passkey name (as it says): ${pair.passkeyName}")
                run {
                    // The security point of this card: the person approves only if their desktop shows this same code.
                    Text(own("Check the code on your desktop first"), Modifier.padding(top = 6.dp), fontWeight = FontWeight.Bold, color = Warn)
                    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).border(2.dp, Warn, RoundedCornerShape(12.dp)).padding(vertical = 16.dp)) {
                        Text(pair.matchCode, Modifier.fillMaxWidth(), fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, fontSize = 40.sp, textAlign = TextAlign.Center)
                    }
                    Text(own("Approve only if your desktop shows this same code. If it differs, or you didn't ask for this, tap Deny."), fontWeight = FontWeight.Bold)
                }
            }
            r.enrollCode?.let { code ->
                // What the page says about itself (a passkey's name can hold a newline or anything): shown small, capped, and apart from the code.
                if (r.detail.isNotEmpty()) Text("The page says (not checked):\n${r.detail}", color = Quiet, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Text(own("Check the code on your desktop first"), Modifier.padding(top = 6.dp), fontWeight = FontWeight.Bold, color = Warn)
                Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).border(2.dp, Warn, RoundedCornerShape(12.dp)).padding(vertical = 16.dp)) {
                    // Worked out on this phone from the browser's key: the bridge sends no code.
                    Text(code, Modifier.fillMaxWidth(), fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, fontSize = 32.sp, textAlign = TextAlign.Center)
                }
                Text(own("Approve only if your desktop shows this same code. If it differs, or you didn't ask for this, tap Deny."), fontWeight = FontWeight.Bold)
            }
            if (r.isInput && r.label.isNotEmpty() && r.label != r.name) Text("for ${r.name}", color = Quiet, style = MaterialTheme.typography.bodySmall)
            if (r.reason.isNotEmpty()) Text(r.reason)
            if (r.command.isNotEmpty()) Text("Asked by: ${r.command}", color = Quiet, style = MaterialTheme.typography.bodySmall)
            if (r.isInput && !lapsed) {
                Text("Fingerprint ${r.fingerprint}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                Text(own("Send only if this matches the one in the agent's terminal. The value is sealed on this phone to that process alone; nothing stores it."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                val chosen = file
                if (chosen != null) {
                    PickedFileRow(chosen, enabled = !ui.busy || ui.progress?.cancellable == true) { dropFile(sending, chosen); file = null; typed = "" }
                } else {
                    val onFile: (FileRead) -> Unit = { res ->
                        when (res) {
                            is FileRead.Ok -> { file = res.file; typed = res.file.text; fileProblem = null }
                            is FileRead.Refused -> fileProblem = res.why
                        }
                    }
                    val fieldLabel = r.label.ifEmpty { r.name }.ifEmpty { "Type or paste the value" }
                    if (r.wantsFile) {
                        // The asker wants a file: the picker leads, and typing is the second choice.
                        ChooseFileButton(onFile, Modifier.fillMaxWidth(), enabled = !ui.busy, limit = ui.fileLimit, label = "Choose a file", primary = true)
                        Text(own("Or type it instead"), color = Quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                        SecureField(typed, { typed = it }, shown, label = fieldLabel)
                        LinkButton(if (shown) "Hide" else "Show") { shown = !shown }
                    } else {
                        SecureField(typed, { typed = it }, shown, label = fieldLabel)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            LinkButton(if (shown) "Hide" else "Show") { shown = !shown }
                            ChooseFileButton(onFile, enabled = !ui.busy, limit = ui.fileLimit)
                        }
                    }
                }
                fileProblem?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
                // A file the vault can't hold (it takes none, or this one is too big for it) is sent without keeping it, and the card says so.
                val bytesChosen = chosen?.takeIf { it.isFile }
                val canKeep = vaultUi.canStore && (bytesChosen == null || (vaultUi.fileLimit > 0 && bytesChosen.size <= vaultUi.fileLimit))
                if (vaultUi.canStore && !canKeep) Text(own("The Grove vault on this bridge can't remember this file, so it will only be sent."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                if (canKeep) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(keep, role = Role.Checkbox, onValueChange = { keep = it }), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(keep, onCheckedChange = null)
                        Spacer(Modifier.size(10.dp))
                        Column {
                            Text(own("Remember in Grove vault"), style = MaterialTheme.typography.bodyMedium)
                            Text(own("Keeps it sealed on the bridge's machine for later requests, opened only by your fingerprint here. Off unless you tick it."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } else if (vaultUi.available && vaultUi.installed && !vaultUi.setup) {
                    Text(own("The Grove vault can remember secrets: set it up in Settings → Vault."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                } else if (vaultUi.available && vaultUi.setup && !vaultUi.hasKey) {
                    Text(own("This phone doesn't hold the vault key, so it can't remember this: Settings → Vault."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                }
                if (!ui.registered) Text(own("Pair this phone first: Settings → Secrets."), color = Bad, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(own("Deny"), { typed = ""; file?.let { dropFile(sending, it) }; file = null; scope.launch { controller.deny(r) } }, Modifier.weight(1f), danger = true, enabled = !ui.busy && ui.registered)
                    PillButton(own("Send"), {
                        sending = scope.launch { if (controller.provide(r, typed, keep && canKeep, file)) { typed = ""; file = null } }
                    }, Modifier.weight(1f), primary = true, enabled = !ui.busy && ui.registered && r.id !in ui.unsure && (typed.isNotEmpty() || file?.isFile == true))
                }
                // Handed over and not answered, also after a reconnect: no second send until the bridge says what happened.
                if (r.id in ui.unsure) Text(own("This may already have arrived: check the agent's terminal. It can't be sent again from here until the bridge answers."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                ui.progress?.let { SendProgressRow(it) { sending?.cancel() } }
            } else if (r.isVault && !lapsed) {
                // An agent wants a secret the vault holds: approving unseals it for this one read, then it seals again.
                Text(if (r.isEnroll) "Approving gives that browser a copy of the vault's key, sealed so only it can open it, to open the vault with its passkey. Your fingerprint opens the key here." else "Approving unseals the Grove vault on ${r.machine.ifEmpty { "the bridge's machine" }} for this one read, then seals it again. The vault's key opens only with your fingerprint.", color = Quiet, style = MaterialTheme.typography.bodySmall)
                if (!ui.registered) Text(own("Pair this phone first: Settings → Secrets."), color = Bad, style = MaterialTheme.typography.bodySmall)
                else if (!vaultUi.hasKey) Text(own("This phone doesn't hold the vault key: restore it from your backup in Settings → Vault."), color = Bad, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(own("Deny"), { scope.launch { controller.deny(r) } }, Modifier.weight(1f), danger = true, enabled = !ui.busy && ui.registered)
                    PillButton(own("Approve"), { scope.launch { controller.approve(r, SecretScope.Once) } }, Modifier.weight(1f), primary = true, enabled = !ui.busy && ui.registered && vaultUi.hasKey)
                }
            } else if ((r.isApprove || r.isPair) && !lapsed) {
                // A yes for this one step: it releases nothing and is remembered nowhere. The card shows exactly what is signed.
                val intact = approveRefMatches(r)
                if (!intact) Text(own("This request's text doesn't match what it asks to sign, so it can't be approved."), color = Bad, style = MaterialTheme.typography.bodySmall)
                if (!ui.registered) Text(own("Pair this phone first: Settings → Secrets."), color = Bad, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(own("Deny"), { scope.launch { controller.deny(r) } }, Modifier.weight(1f), danger = true, enabled = !ui.busy && ui.registered)
                    PillButton(own("Approve"), { scope.launch { controller.approve(r, SecretScope.Once) } }, Modifier.weight(1f), primary = true, enabled = !ui.busy && ui.registered && intact)
                }
            } else if (!lapsed) {
                // The picker: this request, or this reference in this worktree for a while (needs a worktree to be about).
                listOf(SecretScope.Once to "This request", SecretScope.Worktree to "This reference for $WORKTREE_GRANT_MINUTES min in this worktree").forEach { (s, label) ->
                    val on = s == SecretScope.Once || r.worktree.isNotEmpty()
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).selectable(scopeChoice == s, enabled = on, role = Role.RadioButton) { scopeChoice = s }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(scopeChoice == s, onClick = null, enabled = on)
                        Spacer(Modifier.size(10.dp))
                        Text(label, color = if (on) MaterialTheme.colorScheme.onSurface else Quiet, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (!ui.registered) Text(own("Pair this phone first: Settings → Secrets."), color = Bad, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(own("Deny"), { scope.launch { controller.deny(r) } }, Modifier.weight(1f), danger = true, enabled = !ui.busy && ui.registered)
                    PillButton(own("Approve"), { scope.launch { controller.approve(r, scopeChoice) } }, Modifier.weight(1f), primary = true, enabled = !ui.busy && ui.registered)
                }
            }
        }
    }
}

/** Settings → Secrets, for one bridge: pairing this phone, revoking its key, and what was asked lately. */
@Composable
fun SecretsSettings(bridgeName: String, controller: SecretsController) {
    val ui by controller.ui.collectAsState()
    val scope = rememberCoroutineScope()
    var code by rememberSaveable(bridgeName) { mutableStateOf("") }
    var confirmRevoke by remember { mutableStateOf(false) }
    LaunchedEffect(controller) { controller.passkeys.refresh() }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(bridgeName, fontWeight = FontWeight.SemiBold)
            when {
                !ui.supported -> Text(ui.unsupportedWhy, color = Bad, style = MaterialTheme.typography.bodySmall)
                ui.registered -> {
                    Text(own("This phone can approve this bridge's secret requests, with your fingerprint or screen lock. The key stays in the phone's Keystore."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                    PillButton(own("Revoke this phone's key"), { confirmRevoke = true }, Modifier.fillMaxWidth(), danger = true, enabled = !ui.busy)
                }
                else -> {
                    Text(own("To approve secrets from this phone, run bun run secrets:pair on the bridge's machine and enter its code. The phone makes a key that needs your fingerprint (or screen lock) every time it signs."), color = Quiet, style = MaterialTheme.typography.bodySmall)
                    SheetField("Pairing code", code, { code = it.filter(Char::isDigit).take(8) }, "8 digits", androidx.compose.ui.text.input.KeyboardType.NumberPassword)
                    PillButton(own("Pair this phone"), { scope.launch { controller.register(code); if (controller.ui.value.registered) code = "" } }, Modifier.fillMaxWidth(), primary = true, enabled = !ui.busy && code.isNotEmpty())
                }
            }
            ui.message?.let { Text(it, color = if (it.startsWith("Paired") || it.startsWith("This phone's key was deleted")) Quiet else Bad, style = MaterialTheme.typography.bodySmall) }
            PasskeysSection(controller.passkeys)
            if (ui.history.isNotEmpty()) {
                Text(own("Recent"), color = Quiet, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
                ui.history.take(10).forEach { e ->
                    Column(Modifier.padding(vertical = 2.dp)) {
                        Text(e.ref, style = MaterialTheme.typography.bodyMedium)
                        Text((listOf(secretOutcomeWords(e)) + listOf(e.worktree, e.agent).filter { it.isNotEmpty() } + secretWhen(e.at)).joinToString(" · "), color = Quiet, style = MaterialTheme.typography.bodySmall)
                    }
                }
                LinkButton(own("Clear this list")) { controller.clearHistory() }
            }
        }
    }
    if (confirmRevoke) ConfirmDialog(
        "Revoke this phone's key?", "The key is deleted from this phone, so it can't approve anything again. To approve with this bridge later, pair it again with a new code.", "Revoke", danger = true,
        onYes = { confirmRevoke = false; controller.revoke() }, onNo = { confirmRevoke = false },
    )
}

/** The desktop passkeys, under this phone's pairing: drawn only when the bridge lists them (an older one shows nothing new). */
@Composable
private fun PasskeysSection(controller: PasskeysController) {
    val ui by controller.ui.collectAsState()
    val scope = rememberCoroutineScope()
    var asked by remember { mutableStateOf<Passkey?>(null) }
    if (!ui.available) return
    Text(own("Desktop passkeys"), color = Quiet, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
    if (ui.passkeys.isEmpty()) Text(own("None registered. Typing a secret at a desktop needs a passkey: run grove secret pair-browser on the bridge's machine."), color = Quiet, style = MaterialTheme.typography.bodySmall)
    ui.passkeys.forEach { p ->
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.title, style = MaterialTheme.typography.bodyMedium)
                if (p.created > 0) Text("Registered " + secretWhen(p.created), color = Quiet, style = MaterialTheme.typography.bodySmall)
            }
            LinkButton(own("Remove")) { if (!ui.busy) asked = p }
        }
    }
    ui.message?.let { Text(it, color = if (ui.ok) Quiet else Bad, style = MaterialTheme.typography.bodySmall) }
    asked?.let { p ->
        ConfirmDialog(
            "Remove ${p.title}?", "That desktop browser can no longer approve typed secrets until a passkey is registered there again. Your fingerprint (or screen lock) confirms it.", "Remove", danger = true,
            onYes = { asked = null; if (!ui.busy) scope.launch { controller.remove(p) } }, onNo = { asked = null },
        )
    }
}

private fun secretWhen(at: Long): String =
    java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(at))

/** Whether the window may be captured: off while any request takes a typed value (screenshots, recents, screen sharing). */
internal object ScreenGuard {
    private var holders = 0

    private fun window(context: Context): Window? {
        var c = context
        while (c is ContextWrapper) {
            if (c is Activity) return c.window
            c = c.baseContext
        }
        return null
    }

    /** A screen that takes a secret is showing. */
    val held: Boolean get() = holders > 0

    fun hold(context: Context) {
        if (holders++ == 0) window(context)?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun release(context: Context) {
        if (--holders <= 0) { holders = 0; window(context)?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

/**
 * Where a secret is typed or pasted: a password field (hidden unless [visible], no suggestions), told not to
 * learn from it (`IME_FLAG_NO_PERSONALIZED_LEARNING`), kept out of autofill. Paste works as in any field.
 */
@Composable
internal fun SecureField(value: String, onChange: (String) -> Unit, visible: Boolean, placeholder: String = "Type or paste the value", label: String = placeholder) {
    val textColor = OnBg.toArgb()
    val hintColor = Quiet.toArgb()
    val labelNow = rememberUpdatedState(label)
    val onChangeNow = rememberUpdatedState(onChange)
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(Panel2, RoundedCornerShape(16.dp)).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
        AndroidView(
            cover = false, // a password field: its value is dots, and its words are masked below
            modifier = Modifier.fillMaxWidth(),
            factory = { ctx ->
                EditText(ctx).apply {
                    background = null
                    setPadding(0, 0, 0, 0)
                    textSize = 16f
                    setTextColor(textColor)
                    setHintTextColor(hintColor)
                    hint = said(placeholder)
                    contentDescription = said(labelNow.value)
                    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                    setSingleLine(true)
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.isPassword = true
                            info.contentDescription = said(labelNow.value)
                            if (android.os.Build.VERSION.SDK_INT >= 26) info.hintText = said(labelNow.value)
                            val len = (host as? EditText)?.text?.length ?: 0
                            info.text = if (len > 0) "\u2022".repeat(len) else null
                        }
                    }
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                        override fun afterTextChanged(s: Editable?) { onChangeNow.value(s?.toString().orEmpty()) }
                    })
                }
            },
            update = { et ->
                val variation = if (visible) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
                val wanted = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                if (et.inputType != wanted) { et.inputType = wanted; et.setSelection(et.text.length) }
                if (et.hint?.toString() != placeholder) et.hint = said(placeholder)
                if (et.contentDescription?.toString() != said(label)) et.contentDescription = said(label)
                if (et.text.toString() != value) et.setText(value)
            },
        )
    }
}
