package com.jjrpf.grovemobile.app

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

// Share links in the app (docs/bridge-protocol.md#share-links): a prompt link opens as a draft, and a
// worktree's sheet makes and revokes watch links and approves what a viewer wrote. The bridge decides
// what a link is worth and says why when it refuses; the app shows its words as they are (Share.kt).

/** The draft a prompt link carries, once its bridge has read it back. Nothing is sent from here. */
@Composable
fun PromptLinkSheet(model: AppModel, opened: OpenedPrompt) {
    val onClose = model::closePrompt
    val bridge = opened.bridge
    if (bridge == null) {
        GroveSheet(onClose) {
            SheetTitle(own("Prompt link"), opened.ref.bridge?.let { "It is from $it, a bridge this phone doesn't have." } ?: "It doesn't say which bridge made it.")
            Text(
                if (opened.ref.bridge != null) "Add that bridge to this app, then open the link again."
                else "This phone has more than one bridge. Open the link's https form, which names its bridge.",
                color = Quiet, modifier = Modifier.padding(vertical = 8.dp),
            )
            PillButton(own("Close"), onClose, Modifier.fillMaxWidth().padding(top = 12.dp))
        }
        return
    }
    val client = model.client(bridge)
    var reply by remember(opened) { mutableStateOf<ShareReply?>(null) }
    LaunchedEffect(opened) { reply = client.share("share.prompt.open", Share.promptOpen(opened.ref.link)) }
    val grove by client.grove.collectAsState()
    val session by client.session.collectAsState()
    val clipboard = LocalClipboardManager.current
    GroveSheet(onClose) {
        when (val r = reply) {
            null -> {
                SheetTitle(own("Prompt link"), "Asking ${bridge.name} to read it…")
            }
            is ShareReply.Draft -> {
                val d = r.draft
                SheetTitle("Prompt for ${listOf(d.repo, d.folder).filter { it.isNotEmpty() }.joinToString("/")}", "From ${bridge.name}. Nothing is sent until you send it.")
                Text(d.text, color = OnBg, modifier = Modifier.fillMaxWidth().background(Panel2, RoundedCornerShape(16.dp)).padding(14.dp))
                if (d.expires > 0) Text("Link: " + Share.left(d.expires, System.currentTimeMillis()), color = Quiet, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                val state = grove
                val target = if (state == null) null else Share.target(state, session?.panes.orEmpty(), d)
                when (target) {
                    null -> Text(own("Reading the board…"), color = Quiet, modifier = Modifier.padding(top = 10.dp))
                    is DraftTarget.Nowhere -> Text(target.why, color = Quiet, modifier = Modifier.padding(top = 10.dp))
                    is DraftTarget.Chat -> PillButton(own("Open its chat with this draft"), { model.openWithDraft(bridge.id, target.pane.id, d.text) }, Modifier.fillMaxWidth().padding(top = 14.dp), primary = true)
                }
                PillButton(own("Copy"), { clipboard.setText(AnnotatedString(d.text)) }, Modifier.fillMaxWidth().padding(top = 10.dp))
            }
            is ShareReply.Failed -> {
                SheetTitle(own("Prompt link"), "")
                Text(r.message, color = Bad, modifier = Modifier.padding(vertical = 8.dp))
            }
            else -> SheetTitle(own("Prompt link"), "The bridge answered something unexpected.")
        }
        PillButton(own("Close"), onClose, Modifier.fillMaxWidth().padding(top = 10.dp))
    }
}

/** A worktree's share links: make a watch link, see and revoke the ones there are, and approve or drop what a viewer wrote. */
@Composable
fun ShareSheet(client: BridgeClient, r: Row, onClose: () -> Unit) {
    val all by client.shareLinks.collectAsState()
    DisposableEffect(client) { client.watchShare(true); onDispose { client.watchShare(false) } }
    val mine = all?.of(r.grove, r.repo, r.folder)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var minutes by remember { mutableStateOf(Share.DEFAULT_MINUTES) }
    var viewer by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<String?>(null) }
    var fresh by remember { mutableStateOf<ShareReply.Link?>(null) }
    var revoking by remember { mutableStateOf<WatchLinkInfo?>(null) }
    val now = System.currentTimeMillis()

    fun ask(type: String, fields: org.json.JSONObject, done: (ShareReply) -> Unit = {}) {
        busy = true; said = null
        scope.launch {
            val a = client.share(type, fields)
            busy = false
            if (a is ShareReply.Failed) said = a.message
            done(a)
        }
    }

    revoking?.let { l ->
        ConfirmDialog("Revoke this link?", "Anyone watching ${r.folder} through it is cut off at once, and it opens nothing more.", "Revoke", danger = true,
            onYes = { revoking = null; ask("share.link.revoke", Share.linkRevoke(l.id)) }, onNo = { revoking = null })
    }
    GroveSheet(onClose) {
        SheetTitle("Share ${r.folder}", "Let someone on your tailnet watch this agent's chat, read-only, for a while. What they write waits for you.")
        when {
            mine == null -> Text(own("Asking the bridge…"), color = Quiet, modifier = Modifier.padding(vertical = 8.dp))
            !mine.watch -> Text(own("Watch links are off on this bridge. Its owner turns them on with GM_SHARE_WATCH=on."), color = Quiet, modifier = Modifier.padding(vertical = 8.dp))
            else -> {
                Text(own("Lasts"), color = Quiet, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                FilterRow(Share.DURATIONS.map { it.first.toString() to it.second }, minutes.toString(), start = 0.dp) { minutes = it.toInt() }
                SheetField("Only this Tailscale login (optional)", viewer, { viewer = it }, "anyone with the link")
                PillButton(if (busy) "Working…" else "Make a watch link", {
                    ask("share.link.create", Share.linkCreate(r.grove, r.repo, r.folder, minutes, viewer)) { a -> if (a is ShareReply.Link) fresh = a }
                }, Modifier.fillMaxWidth().padding(top = 12.dp), primary = true, enabled = !busy)
            }
        }
        said?.let { Text(it, color = Bad, modifier = Modifier.padding(top = 8.dp)) }
        fresh?.let { l ->
            Column(Modifier.fillMaxWidth().padding(top = 14.dp).background(Panel2, RoundedCornerShape(16.dp)).padding(14.dp)) {
                Text(own("New link"), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = OnBg)
                Text(l.url, color = OnBg, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp))
                Text(own("This is the only time it is shown: the bridge keeps no copy of it."), color = Quiet, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(own("Copy"), { clipboard.setText(AnnotatedString(l.url)) }, Modifier.weight(1f))
                    PillButton(own("Send…"), {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, l.url)
                        if (!Shots.refuse()) context.startActivity(Intent.createChooser(send, "Send the link"))
                    }, Modifier.weight(1f))
                }
            }
        }
        if (mine != null && mine.messages.isNotEmpty()) {
            Text(own("Waiting for you"), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = OnBg, modifier = Modifier.padding(top = 18.dp))
            mine.messages.forEach { m ->
                Column(Modifier.fillMaxWidth().padding(top = 8.dp).background(Panel2, RoundedCornerShape(16.dp)).padding(14.dp)) {
                    Text("From ${m.from.ifEmpty { "a viewer" }}", color = Quiet, fontSize = 13.sp)
                    Text(m.text, color = OnBg, modifier = Modifier.padding(vertical = 6.dp))
                    Text(own("Approving types it into the agent and presses Enter."), color = Quiet, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PillButton(own("Approve"), { ask("share.decide", Share.decide(m.id, true)) }, Modifier.weight(1f), primary = true, enabled = !busy)
                        PillButton(own("Deny"), { ask("share.decide", Share.decide(m.id, false)) }, Modifier.weight(1f), danger = true, enabled = !busy)
                    }
                }
            }
        }
        if (mine != null && mine.links.isNotEmpty()) {
            Text(own("Links"), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = OnBg, modifier = Modifier.padding(top = 18.dp))
            mine.links.forEach { l ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(Share.left(l.expires, now), color = OnBg)
                        Text(listOfNotNull("${l.watching} watching", l.viewer.takeIf { it.isNotEmpty() }?.let { "only $it" }).joinToString(" · "), color = Quiet, fontSize = 13.sp)
                    }
                    LinkButton(own("Revoke")) { revoking = l }
                }
            }
        }
        PillButton(own("Close"), onClose, Modifier.fillMaxWidth().padding(top = 16.dp))
    }
}
