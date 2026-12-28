package com.jjrpf.grovemobile.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun pngOf(b: Bitmap): ByteArray = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

/** The report page: write, look at the whole of it, send. A window over whatever was open, which stays as it was. */
@Composable
internal fun FeedbackScreen(model: AppModel) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val controller = model.feedback
    val ui by controller.ui.collectAsState()
    val bridges by model.bridges.collectAsState()
    val selected by model.selected.collectAsState()
    val clients = bridges.map { model.client(it) }
    val extensions = clients.map { it.extensions.collectAsState().value }
    val able = clients.filterIndexed { i, _ -> extensions[i]?.contains(Feedback.EXTENSION) == true }
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val client = able.firstOrNull { it.bridge.id == picked } ?: able.firstOrNull { it.bridge.id == selected } ?: able.firstOrNull()
    LaunchedEffect(client) { controller.check(client) }
    // What screenshot mode took goes into the draft, one at a time, so none is lost if the page closes meanwhile.
    LaunchedEffect(ui.sending) {
        while (Shots.pictures.isNotEmpty()) {
            val shot = Shots.pictures.first()
            val png = withContext(Dispatchers.Default) { pngOf(shot) }
            if (!controller.add(png)) break
            Shots.pictures.removeAt(0)
        }
    }
    val facts = FeedbackFacts(
        appVersion(context), client?.version?.collectAsState()?.value.orEmpty(),
        Build.VERSION.RELEASE.orEmpty(), "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
    )
    val why = when {
        client != null -> ""
        extensions.any { it != null } -> Feedback.UPDATE
        else -> "Not connected to a bridge yet. Your report is kept on the phone."
    }
    // A Dialog window receives zero navigation-bar insets on Android even when full-screen, so read them from the main window here.
    val bars = WindowInsets.systemBars
    Dialog(onDismissRequest = { Shots.report = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // Left to itself the dialog's window reaches under the navigation bar without being told so, and the last buttons
        // can't be tapped. Filling the screen, it gets the same coordinates as the main window whose insets we pad for.
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        FeedbackContent(
            ui, facts, why, bridges = able.map { it.bridge.id to it.bridge.name }, bridge = client?.bridge?.id.orEmpty(), onBridge = { picked = it },
            picture = controller::picture, onEdit = controller::edit, onFlatten = controller::flatten, onRemove = controller::remove,
            onTake = { Shots.start() }, onSend = { textOnly -> client?.let { controller.send(it, facts, textOnly) } },
            onDiscard = controller::discard, onOpen = { uri.openUri(it) }, onClose = { Shots.report = false },
            bars = bars,
        )
    }
}

@Composable
internal fun FeedbackContent(
    ui: FeedbackUi, facts: FeedbackFacts, why: String, bridges: List<Pair<String, String>>, bridge: String, onBridge: (String) -> Unit,
    picture: (String) -> ByteArray?, onEdit: ((FeedbackDraft) -> FeedbackDraft) -> Unit, onFlatten: (String, ByteArray) -> Unit, onRemove: (String) -> Unit,
    onTake: () -> Unit, onSend: (Boolean) -> Unit, onDiscard: () -> Unit, onOpen: (String) -> Unit, onClose: () -> Unit,
    startInPreview: Boolean = false,
    bars: WindowInsets = WindowInsets.systemBars,
) {
    val d = ui.draft
    var preview by rememberSaveable { mutableStateOf(startInPreview) }
    var marking by rememberSaveable { mutableStateOf<String?>(null) }
    var discarding by remember { mutableStateOf(false) }
    val name = marking
    if (name != null && name in d.pictures) {
        val png = remember(name) { picture(name) }
        MarkUp(d.pictures.indexOf(name) + 1, png, onDone = { flat -> if (flat != null) onFlatten(name, flat); marking = null }, bars = bars)
        return
    }
    BackHandler(enabled = preview) { preview = false }
    val status = ui.status
    Column(Modifier.fillMaxSize().background(Bg).windowInsetsPadding(bars.union(WindowInsets.ime))) {
        LargeHeader(own("Send feedback")) { ToolButton(own("Close"), onClose) { Icon(IconKind.Close, OnBg) } }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val filed = ui.filed
            if (filed != null) {
                Text("Sent. Thank you.", fontSize = 20.sp, color = OnBg)
                Text(filed.url, color = Quiet)
                if (filed.warning.isNotEmpty()) Note(filed.warning, bad = true)
                PillButton("Open the issue", { onOpen(filed.url) }, Modifier.fillMaxWidth(), primary = true)
                PillButton("Write another", { preview = false; onDiscard() }, Modifier.fillMaxWidth())
                return@Column
            }
            val problem = why.ifEmpty { if (status != null && !status.ready) status.message else "" }
            if (preview) {
                Text("This will be public: anyone can read it at github.com/${Feedback.repoOf(d.target, status)}." + status?.login?.takeIf { it.isNotEmpty() }?.let { " It is filed as @$it." }.orEmpty(), color = Warn)
                Text(Feedback.title(d.text), fontSize = 18.sp, color = OnBg)
                Text(Feedback.preview(d, facts, status), color = OnBg, fontSize = 14.sp)
                if (status?.attach == false) Note(status.message.ifEmpty { "This bridge can't attach pictures: only the text is sent." }, bad = true)
                else if (d.pictures.isNotEmpty()) {
                    Text("${d.pictures.size} picture(s). Anything private in them must already be covered.", color = Quiet, fontSize = 13.sp)
                    Pictures(d.pictures, picture)
                }
                Text("grove also masks what looks like a secret in the title and text.", color = Quiet, fontSize = 13.sp)
                if (problem.isNotEmpty()) Note(problem, bad = true)
                if (ui.problem.isNotEmpty()) Note(ui.problem, bad = true)
                if (ui.sending) LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = "Sending"; stateDescription = "In progress" })
                val takingIn = Shots.pictures.isNotEmpty()
                if (ui.offerTextOnly) PillButton("Send only the text", { onSend(true) }, Modifier.fillMaxWidth(), enabled = !ui.sending && !takingIn)
                PillButton(if (d.maybeFiled) "Send again as a new report" else "Send", { onSend(false) }, Modifier.fillMaxWidth(), primary = true, enabled = !ui.sending && !takingIn && status?.ready == true && why.isEmpty())
                PillButton("Edit", { preview = false }, Modifier.fillMaxWidth(), enabled = !ui.sending)
                return@Column
            }
            FilterRow(listOf(Feedback.APP to "The app", Feedback.GROVE to "grove"), d.target, start = 0.dp) { v -> onEdit { it.copy(target = v) } }
            FilterRow(listOf(Feedback.BUG to "Problem", Feedback.IDEA to "Idea"), d.kind, start = 0.dp) { v -> onEdit { it.copy(kind = v) } }
            val max = (status?.maxText ?: 16_000) - 300
            OutlinedTextField(d.text, { v -> onEdit { it.copy(text = v.take(max)) } }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "What happened, or your idea" }, label = { Text("What happened, or your idea") }, minLines = 5)
            if (d.pictures.isNotEmpty()) Pictures(d.pictures, picture) { i, name ->
                // One under the other: side by side they don't fit under a picture.
                Column {
                    LinkButton("Mark up") { marking = name }
                    LinkButton("Remove") { onRemove(name) }
                }
            }
            if (d.pictures.size < (status?.maxPictures ?: Feedback.MAX_PICTURES)) {
                // Not while sending: the mode would stop the send, and the draft can't take the pictures.
                PillButton("Take pictures", onTake, Modifier.fillMaxWidth(), enabled = !ui.sending)
                Text("The app goes on as usual with all your text replaced, and a camera button on top. Nothing can be sent or changed meanwhile.", color = Quiet, fontSize = 13.sp)
            }
            if (bridges.size > 1) {
                Text("Sent through", color = Quiet, fontSize = 13.sp)
                FilterRow(bridges, bridge, start = 0.dp, onPick = onBridge)
            }
            if (problem.isNotEmpty()) Note(problem, bad = true)
            if (ui.checking) LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = "Asking the bridge"; stateDescription = "In progress" })
            PillButton("Preview", { preview = true }, Modifier.fillMaxWidth(), primary = true, enabled = d.text.isNotBlank())
            if (!d.empty) LinkButton(if (discarding) "Tap again to discard this report" else "Discard") {
                if (discarding) onDiscard()
                discarding = !discarding
            }
        }
    }
}

@Composable
private fun Pictures(names: List<String>, picture: (String) -> ByteArray?, actions: (@Composable (Int, String) -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        names.forEachIndexed { i, name ->
            Column(Modifier.width(120.dp)) {
                val b = remember(name) { picture(name)?.let { BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply { inSampleSize = 4 }) }?.asImageBitmap() }
                if (b != null) Image(b, "Picture ${i + 1}", Modifier.width(120.dp)) else Text("Picture ${i + 1}", color = Quiet)
                actions?.invoke(i, name)
            }
        }
    }
}
