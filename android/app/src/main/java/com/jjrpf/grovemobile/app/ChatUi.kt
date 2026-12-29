package com.jjrpf.grovemobile.app

import android.net.Uri
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.withContext
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp


/** A pane's conversation, the way the web app's chat draws it: the transcript, tool calls you can open, a dialog to answer, and a box to write in. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(client: BridgeClient, pane: Pane, onTerminal: () -> Unit, draft: String = "", onDraftUsed: () -> Unit = {}, onMore: (() -> Unit)? = null, moreLabel: CharSequence = own("Worktree actions"), secrets: SecretsController? = null, worktree: String? = null, onBack: () -> Unit) {
    val chat = client.chat
    val st by chat.state.collectAsState()
    androidx.compose.runtime.DisposableEffect(pane.id, pane.helper) { chat.open(pane.id, pane); onDispose { chat.close() } }
    val conn by client.conn.collectAsState()
    val pending by chat.pending.collectAsState(emptyList())
    val sendingKey by (client.outbox?.sending ?: kotlinx.coroutines.flow.MutableStateFlow<String?>(null)).collectAsState()
    val attachments by chat.attachments.collectAsState()
    val notice by chat.notice.collectAsState()
    val commands by chat.commands.collectAsState()
    val extensions by client.extensions.collectAsState()
    val visuals = remember(client, pane.id, extensions) { VisualsEnv(client.visuals, pane.id, Visuals.servesFiles(extensions)) }
    val working = pane.status == "working"
    val blocked = pane.status == "blocked"
    var text by rememberSaveable { mutableStateOf("") }
    // A prompt link's draft goes in the box for the person to read and send; whatever they had written stays above it.
    LaunchedEffect(draft) {
        if (draft.isNotEmpty()) {
            text = if (text.isBlank()) draft else text.trimEnd() + "\n\n" + draft
            onDraftUsed()
        }
    }
    val list = rememberLazyListState()
    val backdrop = rememberBackdrop()
    var dockHeight by remember { mutableStateOf(0.dp) }
    var sheet by remember { mutableStateOf("") }
    val density = androidx.compose.ui.platform.LocalDensity.current
    // A secret request from this agent opens over the chat once; closing it keeps the request pending, behind a chip that reopens it.
    val secretUi = secrets?.ui?.collectAsState()
    val mySecrets = if (secrets == null) emptyList() else SecretSelect.forChat(secretUi?.value?.pending.orEmpty(), pane, worktree)
    var secretsOpen by remember { mutableStateOf(false) }
    var secretsSeen by rememberSaveable { mutableStateOf(listOf<String>()) }
    val mySecretIds = mySecrets.map { it.id }
    LaunchedEffect(mySecretIds) {
        if (mySecretIds.isEmpty()) secretsOpen = false
        else SecretSelect.nextToOpen(mySecrets, secretsSeen)?.let { secretsSeen = secretsSeen + it.id; secretsOpen = true }
    }
    if (secrets != null && secretsOpen && mySecrets.isNotEmpty()) {
        GroveSheet(onClose = { secretsOpen = false }) { SecretCards(secrets, only = { r -> r.id in mySecretIds }) }
    }

    // Follow the end of the conversation, unless you scrolled up to read: always on a new conversation.
    val total = st.items.size + st.queued.size + pending.size
    LaunchedEffect(st.resets) { if (total > 0) list.scrollToItem(list.layoutInfo.totalItemsCount) }
    LaunchedEffect(total, st.items.lastOrNull(), working, st.prompt, dockHeight) {
        val info = list.layoutInfo
        val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
        if (last >= info.totalItemsCount - 3) list.animateScrollToItem((info.totalItemsCount - 1).coerceAtLeast(0))
    }

    val context = LocalContext.current
    fun nameOf(u: Uri): String? = try {
        context.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) { null }
    fun stamp() = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
    fun attachUri(u: Uri, name: String) {
        // A big file is read again after a kill when the picker allows keeping the permission; if not, the app asks for the file once more.
        if (AndroidSource.sizeOf(context, u) > BigUploads.SMALL_MAX) {
            try { context.contentResolver.takePersistableUriPermission(u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }
        chat.attachPicked(name, if (AttachNames.isImage(name)) u.toString() else "", u.toString(), AndroidSource(context, u))
    }
    // After a kill, an upload's file may have to be picked again; it must be the same one.
    var repicking by remember { mutableStateOf(-1) }
    val repick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { u: Uri? ->
        val id = repicking; repicking = -1
        if (u != null && id >= 0) chat.repickAttachment(id, AndroidSource(context, u))
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
        for (u in uris) attachUri(u, nameOf(u) ?: "file")
    }
    // A camera shot is written to the app's cache for the camera app, uploaded, and the file deleted.
    var shot by remember { mutableStateOf<java.io.File?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = shot; shot = null
        if (f != null) {
            if (ok) {
                val u = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                chat.attach(AttachNames.photo(stamp()), preview = u.toString()) { f.readBytes() }
            } else f.delete()
        }
    }
    fun launchCamera() {
        val dir = java.io.File(context.cacheDir, "captures").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // earlier shots are uploaded by now
        val f = java.io.File(dir, "shot-${System.nanoTime()}.jpg")
        shot = f
        try {
            camera.launch(androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f))
        } catch (_: android.content.ActivityNotFoundException) {
            shot = null
            f.delete()
            chat.say("No camera app is available on this device.")
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) launchCamera() else chat.say("Allow the camera in Settings to take a photo.") }
    fun takePhoto() {
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) launchCamera()
        else cameraPermission.launch(android.Manifest.permission.CAMERA)
    }
    var pasted by remember { mutableStateOf(0) }
    val onPaste: (Uri, String) -> Unit = { u, mime -> attachUri(u, nameOf(u) ?: AttachNames.pasted(mime, stamp(), pasted++)) }

    Column(Modifier.fillMaxSize().background(Bg).statusBarsPadding()) {
        PaneHeader((if (pane.agent.isEmpty() || pane.helper.isNotEmpty()) pane.name else LocalAgents.current.book.label(client.bridge.id, pane)).ifEmpty { "Terminal" }, paneSub(pane), pane.status, onBack, onMore, moreLabel)
        PaneModes(terminal = false, onChat = {}, onTerminal = onTerminal)
        Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxSize().backdropSource(backdrop), state = list, contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = dockHeight + 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            offlineWords(conn !is Conn.Online, st.savedAt, System.currentTimeMillis(), client.bridge.name, helper = pane.helper.isNotEmpty())?.let { w -> item(key = "offline") { Note(w) } }
            if (st.note.isNotEmpty()) item(key = "note") { Text(st.note, color = Quiet, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) }
            // Each item is its own selection (long-press, drag the handles, the system's Copy); one
            // selection across a lazy list loses its ends when they scroll out of composition.
            items(st.items, key = { it.id }) { ProvideVisuals(visuals) { Column { SelectionContainer { ChatRow(it, running = working || blocked) }; ItemVisuals(it) } } }
            if (st.queued.isNotEmpty()) {
                item(key = "queued-label") { Text(own("Queued"), color = Quiet, style = MaterialTheme.typography.labelMedium) }
                items(st.queued, key = { "q" + it.id }) { SelectionContainer { UserBubble(it.text, queued = true) } }
            }
            if (pending.isNotEmpty()) {
                item(key = "pending-label") { Text(own("Not sent yet"), color = Quiet, style = MaterialTheme.typography.labelMedium) }
                items(pending, key = { "o" + it.key }) { e ->
                    Column(horizontalAlignment = Alignment.End, modifier = Modifier.fillMaxWidth()) {
                        SelectionContainer { UserBubble(e.text, queued = true) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(pendingWords(e, sending = e.key == sendingKey, online = conn is Conn.Online), color = if (e.error.isNotEmpty()) Bad else Quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f, fill = false))
                            if (e.error.isNotEmpty()) LinkButton(own("Retry")) { chat.retry(e.key) }
                            if (e.key != sendingKey) LinkButton(own("Discard")) { chat.discard(e.key) }
                        }
                    }
                }
            }
            st.prompt?.let { p -> item(key = "prompt") { PromptCard(p, onChoose = chat::choose, onKeys = chat::keys, from = pane.helper) } }
            if (working) item(key = "working") { Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(16.dp).clearAndSetSemantics {}, strokeWidth = 2.dp, color = Accent); Spacer(Modifier.width(8.dp)); Text(own("Working…"), color = Quiet) } }
        }
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { dockHeight = with(density) { it.height.toDp() } }) {
        Box(Modifier.matchParentSize().backdropBlur(backdrop, androidx.compose.ui.graphics.RectangleShape, Panel2.copy(alpha = Palette.PROMPT_BAR_TINT), opaque = true))
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (notice.isNotEmpty()) Text(notice, color = Bad, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp))
            // A request waiting behind the closed sheet: one tap brings it back.
            if (mySecrets.isNotEmpty() && !secretsOpen) PillButton(own("Secret request"), { secretsOpen = true }, Modifier.fillMaxWidth(), primary = true)
            if (attachments.isNotEmpty()) {
                if (attachments.any { it.upload == null }) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (a in attachments) if (a.upload == null) AttachmentChip(a) { chat.removeAttachment(a.id) }
                }
                for (a in attachments) a.upload?.let { v ->
                    UploadCard(
                        a, v,
                        onPause = { chat.pauseAttachment(a.id) }, onResume = { chat.resumeAttachment(a.id) }, onMobile = { chat.allowMobile(a.id) },
                        onPick = { repicking = a.id; repick.launch("*/*") }, onCancel = { chat.removeAttachment(a.id) },
                    )
                }
            }
            st.meta?.let { m -> if (m.model.isNotEmpty() || m.context > 0) ChatStrip(modelName(m.model), contextPercent(m), onModel = { sheet = "model" }, onUsage = { sheet = "usage" }, modelBusy = working) }
            val suggestions = SlashMenu.suggest(commands, SlashMenu.query(text))
            if (suggestions.isNotEmpty()) SlashMenuList(suggestions) { text = SlashMenu.insert(it) }
            Composer(text, { text = it }, "Message", canSend = text.isNotBlank() || attachments.isNotEmpty(), onAttach = { sheet = "attach" }, onPaste = onPaste, onSend = { if (chat.submit(text, pane.agent)) text = "" }, working = working, onStop = { chat.keys(listOf("esc")) })
        }
        }
        }
    }
    when (sheet) {
        "attach" -> AttachSheet(
            onTakePhoto = { sheet = ""; takePhoto() },
            onChooseFiles = {
                sheet = ""
                try { pick.launch("*/*") } catch (_: android.content.ActivityNotFoundException) { chat.say("No file picker is available on this device.") }
            },
            onClose = { sheet = "" },
        )
        "model" -> ModelSheet(busy = working, current = st.meta?.model.orEmpty(), onPick = { alias -> sheet = ""; chat.submit("/model $alias", pane.agent) }, onClose = { sheet = "" })
        "usage" -> UsageSheet(st.meta, onCompact = { sheet = ""; chat.submit("/compact", pane.agent) }, onOpenUsage = { sheet = ""; chat.submit("/usage", pane.agent); onTerminal() }, onClose = { sheet = "" })
    }
}


/** The slash commands that fit what is typed, tappable, over the box. A tap puts the command in the box (with a space for arguments); sending stays the person's. */
@Composable
private fun SlashMenuList(items: List<SlashCommand>, onPick: (SlashCommand) -> Unit) {
    Column(Modifier.fillMaxWidth().border(1.dp, OnBg.copy(alpha = 0.14f), RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp))) {
        for (c in items) Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Use /${c.name.removePrefix("/")}") { onPick(c) }.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Text("/" + c.name.removePrefix("/"), color = OnBg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            if (c.description.isNotEmpty()) Text(c.description, color = Quiet, fontSize = 12.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

/**
 * The line over a chat while its bridge is away: what you're reading is the phone's copy,
 * and how old it is. Null while online.
 */
internal fun offlineWords(offline: Boolean, savedAt: Long, now: Long, bridge: String, helper: Boolean = false): String? {
    if (!offline) return null
    val saved = if (savedAt > 0) " Showing the copy saved on this phone ${ago(now - savedAt)}." else ""
    // Nothing written to a helper is queued: it is refused while the bridge is away.
    val sending = if (helper) "you can write to a helper then" else "what you send waits until then"
    return "Offline.$saved It refreshes when $bridge is back; $sending."
}

internal fun ago(ms: Long): String {
    val min = ms / 60_000
    return when {
        min < 1 -> "just now"
        min < 60 -> "$min min ago"
        min < 48 * 60 -> "${min / 60} h ago"
        else -> "${min / (24 * 60)} days ago"
    }
}

/** Under a prompt not yet typed into its pane: why it is still here. */
internal fun pendingWords(e: OutboxEntry, sending: Boolean, online: Boolean): String = when {
    e.error.isNotEmpty() -> "Not sent: ${e.error}"
    sending -> "Sending…"
    online -> "Waiting to send"
    else -> "Pending · sends when the bridge is back"
}

/** Where the pane lives, under its name: the worktree and, if the workspace has several, the tab. */
internal fun paneSub(p: Pane): String = listOf(p.agent, listOf(p.workspace, p.tab).filter { it.isNotBlank() }.joinToString(" › ")).filter { it.isNotBlank() }.joinToString(" · ")

/** "claude-sonnet-5-5" as "Sonnet 5.5", the way the web app shows a model. */
internal fun modelName(id: String): String {
    val m = Regex("claude-(opus|sonnet|haiku|fable)-(\\d+)(?:-(\\d+))?").find(id) ?: return id.ifEmpty { "Model" }
    return m.groupValues[1].replaceFirstChar { it.uppercase() } + " " + m.groupValues[2] + (if (m.groupValues[3].isNotEmpty()) "." + m.groupValues[3] else "")
}

/** How much of the context window is used; the window is a million tokens unless the conversation already holds more. */
internal fun contextPercent(m: ChatMeta, window: Long = 1_000_000): Int =
    if (m.context <= 0) 0 else minOf(100, Math.round(m.context * 100.0 / maxOf(window, m.context)).toInt())

internal fun metaLine(m: ChatMeta): String = listOfNotNull(m.model.ifEmpty { null }, if (m.context > 0) "${tokens(m.context)} in context" else null).joinToString(" · ")

internal fun tokens(n: Long): String = if (n >= 1_000_000) String.format(java.util.Locale.US, "%.1fM", n / 1e6) else if (n >= 1000) "${(n + 50) / 1000}.${((n + 50) % 1000) / 100}k".replace(Regex("\\.0k"), "k") else n.toString()

@Composable
internal fun AttachmentChip(a: Attachment, onRemove: () -> Unit) {
    val context = LocalContext.current
    // A small decoded copy for the thumbnail, never the full picture.
    val thumb by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, a.preview) {
        value = if (a.preview.isEmpty()) null else withContext(kotlinx.coroutines.Dispatchers.IO) { thumbnail(context, Uri.parse(a.preview)) }
    }
    val failed = a.state == Attachment.State.Failed
    Row(Modifier.height(if (thumb != null) 56.dp else 36.dp).border(1.dp, OnBg.copy(alpha = 0.14f), RoundedCornerShape(18.dp)).padding(start = if (thumb != null) 4.dp else 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        thumb?.let { Image(it, "Preview of ${a.name}", Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)), contentScale = androidx.compose.ui.layout.ContentScale.Crop); Spacer(Modifier.width(8.dp)) }
        if (a.state == Attachment.State.Uploading) {
            CircularProgressIndicator(Modifier.size(12.dp).semantics { contentDescription = "Uploading ${a.name}"; stateDescription = own("In progress") }, strokeWidth = 2.dp, color = Accent)
            Spacer(Modifier.width(6.dp))
        }
        Text(if (failed) "${a.name}: ${a.error}" else a.name, color = if (failed) Bad else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall, maxLines = 1, modifier = Modifier.widthIn(max = 180.dp))
        Box(
            Modifier.size(28.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .clickable(role = Role.Button, onClickLabel = "Remove ${a.name}", onClick = onRemove)
                .semantics { contentDescription = "Remove ${a.name}" },
            contentAlignment = Alignment.Center,
        ) { Text(own("✕"), color = Quiet, modifier = Modifier.clearAndSetSemantics {}) }
    }
}

/** A big upload: how far it is, how fast, and what can be done with it. A cancel shows as one only once the bridge has said so. */
@Composable
internal fun UploadCard(a: Attachment, v: UploadView, onPause: () -> Unit, onResume: () -> Unit, onMobile: () -> Unit, onPick: () -> Unit, onCancel: () -> Unit) {
    val bad = v.phase == UploadPhase.Failed || v.phase == UploadPhase.CancelPending
    val status = UploadText.line(v).substringBefore('\n')
    val pct = UploadText.percent(v)
    val progressState = if (status.contains("%")) status else "$pct%, $status"
    Column(Modifier.fillMaxWidth().border(1.dp, OnBg.copy(alpha = 0.14f), RoundedCornerShape(18.dp)).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(v.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, maxLines = 1, modifier = Modifier.weight(1f))
            if (v.phase != UploadPhase.Cancelling) TextButton(onCancel, Modifier.heightIn(min = 48.dp)) { Text(if (v.phase == UploadPhase.Done) "Remove" else "Cancel", color = Quiet) }
        }
        if (v.phase == UploadPhase.Sending || v.phase == UploadPhase.Hashing || v.phase == UploadPhase.Paused || v.phase == UploadPhase.Unreadable || v.phase == UploadPhase.Waiting || v.phase == UploadPhase.AskMobile || v.phase == UploadPhase.Interrupted)
            LinearProgressIndicator(progress = { pct / 100f }, Modifier.fillMaxWidth().semantics { contentDescription = "Upload ${v.name}"; stateDescription = progressState }, color = Accent)
        else if (v.phase == UploadPhase.Starting || v.phase == UploadPhase.Finishing || v.phase == UploadPhase.Cancelling)
            LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = "Upload ${v.name}"; stateDescription = status }, color = Accent)
        Text(UploadText.line(v), color = if (bad) Bad else Quiet, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (v.phase) {
                UploadPhase.Hashing, UploadPhase.Starting, UploadPhase.Sending, UploadPhase.Waiting -> TextButton(onPause, Modifier.heightIn(min = 48.dp)) { Text(own("Pause"), color = Accent) }
                UploadPhase.Unreadable -> TextButton(onPick, Modifier.heightIn(min = 48.dp)) { Text(own("Pick the file again"), color = Accent) }
                UploadPhase.AskMobile -> TextButton(onMobile, Modifier.heightIn(min = 48.dp)) { Text(own("Send on mobile data"), color = Accent) }
                UploadPhase.Paused, UploadPhase.Interrupted, UploadPhase.Failed, UploadPhase.CancelPending ->
                    if (v.needsFile && v.phase != UploadPhase.CancelPending) TextButton(onPick, Modifier.heightIn(min = 48.dp)) { Text(own("Pick the file again"), color = Accent) }
                    else TextButton(onResume, Modifier.heightIn(min = 48.dp)) { Text(if (v.phase == UploadPhase.Failed || v.phase == UploadPhase.CancelPending) "Try again" else "Resume", color = Accent) }
                else -> {}
            }
        }
    }
}

/** A picture decoded at about thumbnail size (null when it can't be read). */
private fun thumbnail(context: android.content.Context, uri: Uri): androidx.compose.ui.graphics.ImageBitmap? = try {
    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
    var sample = 1
    while (opts.outWidth / (sample * 2) >= 192 && opts.outHeight / (sample * 2) >= 192) sample *= 2
    context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) }?.asImageBitmap()
} catch (e: Exception) { null }

@Composable
private fun ChatRow(it: ChatItem, running: Boolean) {
    when (it.kind) {
        "user" -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) { UserBubble(it.text); CopyButton(copyText(it), "Copy message", showLabel = false) }
        "assistant" -> Column { Markdown(it.text); CopyButton(copyText(it), "Copy message", Modifier.padding(top = 2.dp), showLabel = false) }
        "thinking" -> Folded("Thinking") { Markdown(it.text) }
        "tool" -> ToolRow(it, running)
        "card" -> CardView(it.card ?: ChatCard(""))
        else -> Text(it.text.ifEmpty { it.summary }, color = Quiet, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun UserBubble(text: String, queued: Boolean = false) {
    val shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 4.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Box(
            Modifier.fillMaxWidth(0.85f).then(if (queued) Modifier.border(1.5.dp, Line, shape) else Modifier.background(Pal.userBubble.color(), shape)).padding(horizontal = 13.dp, vertical = 9.dp),
        ) {
            if (queued) androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides Quiet) { Markdown(text) } else Markdown(text)
        }
    }
}

@Composable
private fun Folded(title: String, content: @Composable () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column {
        Text((if (open) "▾ " else "▸ ") + title, color = Quiet, style = MaterialTheme.typography.labelLarge, modifier = Modifier.clickable(role = Role.Button) { open = !open }.semantics { stateDescription = if (open) "Expanded" else "Collapsed" }.padding(vertical = 2.dp))
        if (open) content()
    }
}

@Composable
private fun ToolRow(it: ChatItem, running: Boolean) {
    var open by rememberSaveable(it.id) { mutableStateOf(false) }
    val hasMore = it.detail.isNotEmpty() || it.resultText.isNotEmpty()
    val (mark, color) = when (it.resultOk) { true -> "✓" to Accent; false -> "✕" to Bad; null -> (if (running) "…" else "·") to Quiet }
    Column(Modifier.fillMaxWidth().background(Surface, RoundedCornerShape(8.dp)).clickable(enabled = hasMore) { open = !open }.then(if (hasMore) Modifier.semantics { stateDescription = if (open) "Expanded" else "Collapsed" } else Modifier).padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(it.tool.ifEmpty { "tool" }, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Text(it.summary, color = Quiet, style = MaterialTheme.typography.bodySmall, maxLines = 1, modifier = Modifier.weight(1f))
            Text(mark, color = color)
        }
        if (open) {
            if (it.detail.isNotEmpty()) CodeText(it.detail)
            if (it.resultText.isNotEmpty()) CodeText(it.resultText, if (it.resultOk == false) Bad else null)
        }
    }
}

@Composable
private fun CodeText(text: String, color: androidx.compose.ui.graphics.Color? = null) {
    Column(Modifier.padding(top = 6.dp).fillMaxWidth().background(Pal.codeBg.color(), RoundedCornerShape(6.dp))) {
        CopyButton(text, "Copy output", Modifier.align(Alignment.End))
        Text(text, Modifier.horizontalScroll(rememberScrollState()).padding(start = 8.dp, end = 8.dp, bottom = 8.dp), color = color ?: MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Monospace, fontSize = 12.sp, softWrap = false)
    }
}

@Composable
private fun CardView(c: ChatCard) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (c.title.isNotEmpty()) Text(c.title, fontWeight = FontWeight.SemiBold)
            if (c.sub.isNotEmpty()) Text(c.sub, color = Quiet, style = MaterialTheme.typography.bodySmall)
            c.pct?.let { LinearProgressIndicator(progress = { it / 100f }, Modifier.fillMaxWidth().semantics { contentDescription = c.title.ifEmpty { "Progress" }; stateDescription = "$it%" }, color = if (it >= 90) Bad else if (it >= 70) Warn else Accent) }
            for ((k, v) in c.rows) Row { Text(k, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall); Text(v, color = Quiet, style = MaterialTheme.typography.bodySmall) }
            if (c.text.isNotEmpty()) CodeText(c.text)
        }
    }
}

/** A permission ask or question on the agent's screen: its choices as buttons, or arrow keys when they couldn't be read. */
@Composable
internal fun PromptCard(p: ScreenPrompt, onChoose: (PromptOption) -> Unit, onKeys: (List<String>) -> Unit, from: String = "") {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (from.isNotEmpty()) Text(waitsFor(from), color = Warn, style = MaterialTheme.typography.labelLarge)
            if (p.context.isNotEmpty()) SelectionContainer { Text(p.context, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
            if (p.options.isNotEmpty()) {
                for (o in p.options) OutlinedButton(onClick = { onChoose(o) }, Modifier.fillMaxWidth()) { Text(o.label, fontWeight = if (o.index == p.selected) FontWeight.Bold else FontWeight.Normal) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((label, key, desc) in listOf(Triple("↑", "up", "Up"), Triple("↓", "down", "Down"), Triple("Enter", "enter", "Enter"))) {
                        OutlinedButton(onClick = { onKeys(listOf(key)) }, modifier = if (label != desc) Modifier.semantics { contentDescription = desc } else Modifier) {
                            Text(label, modifier = if (label != desc) Modifier.clearAndSetSemantics {} else Modifier)
                        }
                    }
                }
            }
            Text(own("To answer in your own words, write below. Photos and files go along."), color = Quiet, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { onKeys(listOf("esc")) }) { Text(own("Esc"), color = Quiet) }
        }
    }
}

/** The attach menu: take a photo with the camera or pick photos and files from the phone. */
@Composable
internal fun AttachSheet(onTakePhoto: () -> Unit, onChooseFiles: () -> Unit, onClose: () -> Unit) {
    GroveSheet(onClose) {
        SheetTitle(own("Attach"), "Photos and files go to the computer your agent runs on.")
        PillButton(own("Take a photo"), onTakePhoto, Modifier.fillMaxWidth(), primary = true)
        Spacer(Modifier.height(8.dp))
        PillButton(own("Choose photos or files"), onChooseFiles, Modifier.fillMaxWidth())
    }
}

private val MODELS = listOf(Triple("Default", "default", "The model your account picks"), Triple("Opus", "opus", "Most capable"), Triple("Sonnet", "sonnet", "Fast and balanced"), Triple("Haiku", "haiku", "Fastest"))

/** Switches the model by typing `/model <alias>` into the agent, which only works while it is idle (web's Model sheet). */
@Composable
internal fun ModelSheet(busy: Boolean, current: String, onPick: (String) -> Unit, onClose: () -> Unit) {
    GroveSheet(onClose) {
        SheetTitle(own("Model"), if (busy) "The agent is working. Wait until it's idle to switch." else "Switches the model for this conversation.")
        val buzz = rememberBuzz()
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Panel2)) {
            MODELS.forEachIndexed { i, (label, alias, desc) ->
                if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
                val now = alias != "default" && current.contains(alias)
                Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { buzz(); onPick(alias) }.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(label, fontSize = 17.sp, color = if (busy) Quiet else OnBg, fontWeight = if (now) FontWeight.Bold else FontWeight.Normal)
                        Text(desc, fontSize = 13.sp, color = Quiet)
                    }
                    if (now) Text(own("Current"), fontSize = 13.sp, color = Accent)
                }
            }
        }
    }
}

/** What the context ring counts: tokens of the window, the conversation's totals, and the commands to compact or open /usage. */
@Composable
internal fun UsageSheet(meta: ChatMeta?, onCompact: () -> Unit, onOpenUsage: () -> Unit, onClose: () -> Unit) {
    GroveSheet(onClose) {
        val pct = meta?.let { contextPercent(it) } ?: 0
        val window = meta?.let { maxOf(1_000_000L, it.context) } ?: 1_000_000L
        SheetTitle(own("Usage"), if (meta != null && meta.context > 0) "Context: ${tokens(meta.context)} of ${tokens(window)} tokens ($pct%)" else "No usage yet in this conversation.")
        val color = if (pct >= 90) Bad else if (pct >= 70) Warn else Accent
        Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Panel2).semantics { contentDescription = own("Context usage"); stateDescription = "$pct%"; progressBarRangeInfo = ProgressBarRangeInfo(pct / 100f, 0f..1f) }) { Box(Modifier.fillMaxWidth(pct / 100f).fillMaxHeight().background(color)) }
        if (meta != null) {
            SheetKv("Model", modelName(meta.model))
            meta.totals?.let { t ->
                SheetKv("Responses", t.responses.toString())
                SheetKv("Input", tokens(t.input))
                SheetKv("Output", tokens(t.output))
                SheetKv("Cache read", tokens(t.cacheRead))
                SheetKv("Cache written", tokens(t.cacheCreate))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton(own("Agent's /usage"), onOpenUsage, Modifier.weight(1f), primary = true)
            PillButton(own("Compact"), onCompact, Modifier.weight(1f))
        }
        Text(own("“Agent's /usage” runs the command in the terminal view. Press Esc there to close it."), fontSize = 13.sp, color = Quiet, modifier = Modifier.padding(top = 10.dp))
    }
}
