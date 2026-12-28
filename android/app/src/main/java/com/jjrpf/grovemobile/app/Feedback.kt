package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

// A report about grove or about this app (GH-108): the draft kept on the phone, what is posted, and
// sending it through a bridge's `feedback` extension (docs/bridge-protocol.md, "Feedback").

/** The report being written. [request] is its own id: sent again with the same one, it is filed once. */
data class FeedbackDraft(
    val request: String = UUID.randomUUID().toString(),
    val target: String = Feedback.APP,
    val kind: String = Feedback.BUG,
    val text: String = "",
    /** File names of the pictures, beside the draft, as they will be sent: flattened. */
    val pictures: List<String> = emptyList(),
    /** An earlier send ended without saying whether it was filed: sending again takes a new [request]. */
    val maybeFiled: Boolean = false,
) {
    val empty: Boolean get() = text.isBlank() && pictures.isEmpty()

    fun toJson(): String = JSONObject().put("request", request).put("target", target).put("kind", kind).put("text", text)
        .put("pictures", JSONArray(pictures)).put("maybeFiled", maybeFiled).toString()

    companion object {
        fun from(text: String?): FeedbackDraft? = try {
            val o = JSONObject(text!!)
            val p = o.optJSONArray("pictures")
            FeedbackDraft(
                o.getString("request"), o.optString("target", Feedback.APP), o.optString("kind", Feedback.BUG), o.optString("text"),
                (0 until (p?.length() ?: 0)).map { p!!.getString(it) }, o.optBoolean("maybeFiled"),
            )
        } catch (e: Exception) { null }
    }
}

/** What the report says about the phone and the builds: nothing that names a machine, a repo, a folder or an agent. */
data class FeedbackFacts(val app: String, val bridge: String, val android: String, val phone: String)

/** `feedback.status`: whether this bridge can file a report now. */
data class FeedbackStatus(
    val ready: Boolean, val attach: Boolean, val message: String = "", val login: String = "",
    val repos: Map<String, String> = emptyMap(), val footer: String = "",
    val maxPictures: Int = Feedback.MAX_PICTURES, val maxPictureBytes: Long = 10_485_760, val maxText: Int = 16_000,
)

/** How a send ended. */
sealed class FeedbackSent {
    data class Filed(val url: String, val warning: String = "") : FeedbackSent()
    /** Not filed, or not known to be: the draft is kept. [maybeFiled]: look in the repository's issues before sending again. */
    data class Failed(val why: String, val maybeFiled: Boolean = false, val textOnly: Boolean = false) : FeedbackSent()
}

/** A bridge as a report sees it. */
interface FeedbackBridge {
    /** The answer to a `feedback.*` request, or null when none came in time. */
    suspend fun feedback(type: String, fields: JSONObject, timeoutMs: Long): JSONObject?
    /** `POST /upload`: the path the bridge saved it as, or why not. */
    suspend fun uploadPicture(name: String, bytes: ByteArray): Pair<String?, String?>
}

object Feedback {
    const val EXTENSION = "feedback"
    const val APP = "app"
    const val GROVE = "grove"
    const val BUG = "bug"
    const val IDEA = "idea"
    const val MAX_PICTURES = 6
    const val MAX_TITLE = 200
    const val UPDATE = "grove needs an update to send feedback: this bridge can't yet."

    /** The repositories, when a bridge didn't say (both are public either way). */
    fun repoOf(target: String, status: FeedbackStatus?): String = status?.repos?.get(target) ?: if (target == APP) "bareridge/grove-mobile" else "bareridge/grove"

    fun title(text: String): String = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(MAX_TITLE)

    fun body(text: String, f: FeedbackFacts): String =
        "${text.trim()}\n\n- App: Grove Mobile ${f.app}\n- Bridge: ${f.bridge.ifEmpty { "unknown" }}\n- Android: ${f.android}\n- Phone: ${f.phone}"

    /** The whole issue as it will be posted: what the bridge appends ([FeedbackStatus.footer]) included. */
    fun preview(d: FeedbackDraft, f: FeedbackFacts, status: FeedbackStatus?): String {
        val footer = status?.footer.orEmpty()
        return body(d.text, f) + if (footer.isEmpty()) "" else "\n\n---\n$footer\n- Kind: ${d.kind}"
    }

    fun status(answer: JSONObject?): FeedbackStatus {
        if (answer == null) return FeedbackStatus(false, false, "The bridge didn't answer. Your report is kept.")
        if (answer.optString("t") != "feedback.status") return FeedbackStatus(false, false, refusal(answer))
        val repos = answer.optJSONArray("repos")
        val limits = answer.optJSONObject("limits")
        val old = answer.optString("reason") == "old-grove"
        return FeedbackStatus(
            answer.optBoolean("ready"), answer.optBoolean("attach"),
            if (old) UPDATE else answer.optString("message"), answer.optString("login"),
            (0 until (repos?.length() ?: 0)).associate { i -> repos!!.getJSONObject(i).let { it.optString("target") to it.optString("repo") } },
            answer.optString("footer"),
            limits?.optInt("pictures", MAX_PICTURES) ?: MAX_PICTURES,
            limits?.optLong("pictureBytes", 10_485_760) ?: 10_485_760,
            limits?.optInt("text", 16_000) ?: 16_000,
        )
    }

    private fun refusal(answer: JSONObject): String {
        val m = answer.optString("message")
        return if (m.startsWith("unknown message feedback.")) UPDATE else m.ifEmpty { "The bridge refused it." }
    }

    fun sent(answer: JSONObject?): FeedbackSent {
        // No answer: the same request id again files it once, so it is safe to send as it is.
        if (answer == null) return FeedbackSent.Failed("No answer yet. Your report is kept: send it again, it is filed only once.")
        if (answer.optString("t") != "feedback.sent") return FeedbackSent.Failed(refusal(answer))
        if (answer.optBoolean("ok")) return FeedbackSent.Filed(answer.optString("url"), answer.optString("warning"))
        val reason = answer.optString("reason")
        val message = answer.optString("message").ifEmpty { "It wasn't sent." }
        return FeedbackSent.Failed(
            when (reason) {
                "old-grove" -> UPDATE
                "unknown" -> "$message It may have been filed: look in the repository's issues before sending it again."
                else -> message
            },
            maybeFiled = reason == "unknown", textOnly = reason == "gh-too-old",
        )
    }

    fun sendFields(d: FeedbackDraft, f: FeedbackFacts, paths: List<String>): JSONObject =
        JSONObject().put("request", d.request).put("target", d.target).put("kind", d.kind).put("title", title(d.text)).put("text", body(d.text, f))
            .also { if (paths.isNotEmpty()) it.put("pictures", JSONArray(paths)) }

    /** Uploads the pictures and files the report. [textOnly] leaves them out. */
    suspend fun send(bridge: FeedbackBridge, d: FeedbackDraft, f: FeedbackFacts, picture: (String) -> ByteArray?, textOnly: Boolean, maxBytes: Long = Long.MAX_VALUE): FeedbackSent {
        val paths = mutableListOf<String>()
        if (!textOnly) for ((i, name) in d.pictures.withIndex()) {
            val bytes = picture(name) ?: return FeedbackSent.Failed("Picture ${i + 1} couldn't be read. Remove it and try again.")
            if (bytes.size > maxBytes) return FeedbackSent.Failed("Picture ${i + 1} is too large to send. Remove it and try again.")
            val (path, why) = bridge.uploadPicture("feedback-${i + 1}.png", bytes)
            paths += path ?: return FeedbackSent.Failed("Couldn't upload picture ${i + 1}: ${why ?: "failed"}. Your report is kept.")
        }
        return sent(bridge.feedback("feedback.send", sendFields(d, f, paths), 5 * 60_000))
    }
}

/** The one draft, in [dir]: written on every change, so a closed app or a lost connection loses nothing. */
class FeedbackDrafts(private val dir: File) {
    private val file get() = File(dir, "draft.json")

    fun load(): FeedbackDraft = FeedbackDraft.from(try { file.readText() } catch (e: Exception) { null }) ?: FeedbackDraft()

    fun save(d: FeedbackDraft) {
        dir.mkdirs()
        val tmp = File(dir, "draft.tmp")
        tmp.writeText(d.toJson())
        tmp.renameTo(file)
    }

    /** Writes a picture and returns its name. */
    fun put(bytes: ByteArray): String {
        dir.mkdirs()
        val name = "${UUID.randomUUID()}.png"
        File(dir, name).writeBytes(bytes)
        return name
    }

    fun read(name: String): ByteArray? = try { File(dir, name).readBytes() } catch (e: Exception) { null }

    fun delete(name: String) { File(dir, name).delete() }

    fun clear() { dir.listFiles()?.forEach { it.delete() } }
}

/** What the report page shows beside the draft. */
data class FeedbackUi(
    val draft: FeedbackDraft = FeedbackDraft(),
    val checking: Boolean = false,
    val status: FeedbackStatus? = null,
    val sending: Boolean = false,
    val problem: String = "",
    /** The send failed because `gh` can't attach: offer the text alone. */
    val offerTextOnly: Boolean = false,
    val filed: FeedbackSent.Filed? = null,
)

/** The report page's state, outliving the page: a send goes on when it is closed. */
class FeedbackController(private val drafts: FeedbackDrafts, private val scope: CoroutineScope, private val takingIn: () -> Boolean = { Shots.pictures.isNotEmpty() }) {
    private val flow = MutableStateFlow(FeedbackUi(drafts.load()))
    val ui: StateFlow<FeedbackUi> = flow

    fun edit(change: (FeedbackDraft) -> FeedbackDraft) {
        if (flow.value.sending) return
        val next = change(flow.value.draft)
        drafts.save(next)
        flow.value = flow.value.copy(draft = next, problem = "", offerTextOnly = false, filed = null)
    }

    /** False while a send is under way, when the draft can't change: the picture is offered again after. */
    fun add(png: ByteArray): Boolean {
        if (flow.value.sending) return false
        if (flow.value.draft.pictures.size >= Feedback.MAX_PICTURES) return true
        val name = drafts.put(png)
        edit { it.copy(pictures = it.pictures + name) }
        return true
    }

    fun picture(name: String): ByteArray? = drafts.read(name)

    /** Swaps a picture for its flattened version: what was under a cover is gone from the phone. */
    fun flatten(name: String, png: ByteArray) {
        if (flow.value.sending) return
        val flat = drafts.put(png)
        edit { d -> d.copy(pictures = d.pictures.map { if (it == name) flat else it }) }
        drafts.delete(name)
    }

    fun remove(name: String) {
        edit { it.copy(pictures = it.pictures - name) }
        drafts.delete(name)
    }

    fun discard() {
        if (flow.value.sending) return
        drafts.clear()
        flow.value = FeedbackUi()
    }

    fun check(bridge: FeedbackBridge?) {
        if (bridge == null) { flow.value = flow.value.copy(status = null, checking = false); return }
        flow.value = flow.value.copy(checking = true, status = null)
        scope.launch {
            val status = try {
                Feedback.status(bridge.feedback("feedback.check", JSONObject(), 30_000))
            } catch (e: Exception) {
                FeedbackStatus(false, false, "Couldn't reach the bridge: ${e.message ?: "not connected"}. Your report is kept.")
            }
            flow.value = flow.value.copy(checking = false, status = status)
        }
    }

    fun send(bridge: FeedbackBridge, facts: FeedbackFacts, textOnly: Boolean = false) {
        val now = flow.value
        // A picture still on its way into the draft would miss this report and start the next one.
        if (now.sending || now.draft.text.isBlank() || takingIn()) return
        // Sending what may be filed again is the person's call, and then it is a new report.
        val draft = if (now.draft.maybeFiled) now.draft.copy(request = UUID.randomUUID().toString(), maybeFiled = false) else now.draft
        drafts.save(draft)
        flow.value = now.copy(draft = draft, sending = true, problem = "", offerTextOnly = false)
        scope.launch {
            val out = try {
                Feedback.send(bridge, draft, facts, drafts::read, textOnly || now.status?.attach == false, now.status?.maxPictureBytes ?: Long.MAX_VALUE)
            } catch (e: Exception) {
                FeedbackSent.Failed("It wasn't sent: ${e.message ?: "the connection failed"}. Your report is kept.")
            }
            when (out) {
                is FeedbackSent.Filed -> { drafts.clear(); flow.value = FeedbackUi(status = now.status, filed = out) }
                is FeedbackSent.Failed -> {
                    val kept = draft.copy(maybeFiled = out.maybeFiled)
                    drafts.save(kept)
                    flow.value = flow.value.copy(draft = kept, sending = false, problem = out.why, offerTextOnly = out.textOnly)
                }
            }
        }
    }
}
