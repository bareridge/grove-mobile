package com.jjrpf.grovemobile.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

// Choosing a file to send as a secret (a `.pem` key, a service-account JSON, a `.p12`). What a bridge takes
// is what it says (docs/bridge-protocol.md, "Files as secrets"): a bridge that says nothing about files takes a
// typed value (UTF-8, at most MAX_INPUT_BYTES), so a small text file is sent as exactly that, as if pasted; a bridge
// that says `files: true` takes the file's raw bytes, up to its `fileMax` (the vault's `vaultFileMax`), or 64 KiB when
// it says only `files: true`. The file is read into memory only, never more than the limit and only after the picker's
// own size says it fits: no copy is made, nothing is cached, logged, copied or put in saved state, and the screen shows
// the file's name and size, never its contents.

/** What a bridge takes as a file, from what it says. Plain Kotlin, tested on the JVM. */
object FileLimits {
    /** What a bridge that says `files: true` and nothing more takes (it was the only limit before bridges told it). */
    const val LEGACY = 65_536
    /** The most this app will hold in memory and seal, whatever a bridge says (a base64 5 MiB file is about 7 MB on the wire; a socket takes 16 MiB). */
    const val CEILING = 8 * 1024 * 1024

    /** The most one file may be when it is remembered and sent in one message (`together`): two sealed files must fit a 16 MiB socket message, with base64 and escaping. */
    const val TOGETHER_FILE_MAX = 5_800_000

    /** [limit] for a file that is also remembered in one message: what the vault takes, and no more than two of them in a message. */
    fun forTogether(limit: Int): Int = minOf(limit, TOGETHER_FILE_MAX)

    /** How long to wait for an answer to a message of about [wireBytes]: the usual 15 s, and time to upload it at 0.5 Mbit/s or better (at most 10 minutes). */
    fun answerTimeoutMs(wireBytes: Long, baseMs: Long = 15_000): Long = (baseMs + wireBytes * 8_000 / 500_000).coerceAtMost(600_000)

    /** The most bytes of a file to send: 0 when the bridge takes no file (a small text file goes as a typed value instead). */
    fun of(files: Boolean, told: Long?): Int =
        if (!files) 0 else if (told == null || told <= 0) LEGACY else minOf(told, CEILING.toLong()).toInt()
}

/**
 * A chosen file, as far as the screen needs: its name and size, and what to send: the [text] of a small text file, or for a bridge that takes files its raw bytes.
 *
 * Who owns the bytes: a send [claim]s them from the moment it starts and [release]s them when it ends, and only a send is ever reading them. A [wipe] asked for
 * while a send holds them (a tap on Remove, the card going away, the request lapsing) is not done then: it is done when the last send lets go, so the bytes
 * being sealed are never zeroed under it. The screen cancels the send and wipes: the wipe itself waits for the send to let go.
 */
class PickedSecretFile(val name: String, val size: Int, val text: String, private var raw: ByteArray? = null) {
    /** SHA-256 of the bytes as they were read: what a send checks them against just before sending. */
    private val digest: String? = raw?.let { hex(sha256(it)) }
    private var claims = 0
    private var wipeWhenFree = false

    /** The file's bytes, for a bridge that takes files; null for a text file that goes as a typed value (or once wiped). Sending code uses [claim], not this. */
    val bytes: ByteArray? @Synchronized get() = raw
    val isFile: Boolean @Synchronized get() = raw != null

    /** Takes the bytes for a send; null when there are none. Every non-null answer is matched by one [release]. */
    @Synchronized fun claim(): ByteArray? { val b = raw ?: return null; claims++; return b }

    /** Lets go of what [claim] gave; if a wipe was asked for meanwhile, it happens now. */
    @Synchronized fun release() { if (claims > 0) claims--; if (claims == 0 && wipeWhenFree) zero() }

    /** Clears the bytes: now when no send holds them, else as soon as the last one lets go. */
    @Synchronized fun wipe() { if (claims > 0) wipeWhenFree = true else zero() }

    private fun zero() { raw?.fill(0); raw = null; wipeWhenFree = false }

    /** True while the bytes are exactly what was read (a hash over them, so call it off the main thread). */
    fun intact(): Boolean { val b = bytes ?: return false; return digest != null && hex(sha256(b)) == digest }

    // Never print the contents: a stray toString (a log line, a crash report) must not leak the secret.
    override fun toString() = "PickedSecretFile(name=$name, size=$size)"
}

sealed class FileRead {
    class Ok(val file: PickedSecretFile) : FileRead()
    class Refused(val why: String) : FileRead()
}

private const val NEEDS_UPDATE = "This bridge can't take that file yet: it needs updating. Until then it takes a text file of up to $MAX_INPUT_BYTES bytes."

/** How many bytes to read at most for a text value: one more than it may be, to tell "exactly at the limit" from "over it". */
const val FILE_READ_CAP = MAX_INPUT_BYTES + 1

/**
 * What a file's [bytes] (at most `limit + 1` read; [truncated] when the file had more) can be sent as, for a bridge whose file [limit] is
 * given ([FileLimits.of]; 0 for one that takes no file). Plain Kotlin, so it is tested on the JVM. With no file limit, text means valid
 * UTF-8 with no NUL byte, and not empty, and goes as a typed value; with one, any non-empty file goes as it is, and [bytes] is kept in the result (not wiped).
 */
fun classifyPickedFile(name: String, bytes: ByteArray, truncated: Boolean = false, limit: Int = 0): FileRead {
    val label = name.ifEmpty { "That file" }
    if (limit > 0) {
        if (truncated || bytes.size > limit) return FileRead.Refused("$label is too big: this bridge takes a file of up to ${fileSizeWords(limit)}.")
        if (bytes.isEmpty()) return FileRead.Refused("$label is empty.")
        return FileRead.Ok(PickedSecretFile(name, bytes.size, "", bytes))
    }
    if (truncated || bytes.size > MAX_INPUT_BYTES) return FileRead.Refused("$label is too big to send as text. $NEEDS_UPDATE")
    if (bytes.isEmpty()) return FileRead.Refused("$label is empty.")
    if (bytes.any { it.toInt() == 0 }) return FileRead.Refused("$label isn't a text file. $NEEDS_UPDATE")
    val text = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: java.nio.charset.CharacterCodingException) {
        return FileRead.Refused("$label isn't a text file. $NEEDS_UPDATE")
    }
    return FileRead.Ok(PickedSecretFile(name, bytes.size, text))
}

/** "1.2 KB" / "5.0 MB" style size for the screen. */
fun fileSizeWords(bytes: Int): String =
    if (bytes < 1024) "$bytes bytes" else if (bytes < 1024 * 1024) "%.1f KB".format(bytes / 1024.0) else "%.1f MB".format(bytes / (1024.0 * 1024.0))

/**
 * A file's name as the bridge takes it: a base name of 1 to 255 bytes of UTF-8 with no `/`, `\` or control character, and not `.` or `..`.
 * The picker's name is the person's own, so what doesn't fit is replaced (`_`) rather than refused; it is only ever shown, never used as a path.
 */
fun safeFilename(raw: String): String {
    var s = buildString { raw.forEach { c -> append(if (c == '/' || c == '\\' || c.isISOControl() || c == '\u2028' || c == '\u2029') '_' else c) } }
    while (s.isNotEmpty() && s.toByteArray(Charsets.UTF_8).size > 255) s = s.substring(0, s.offsetByCodePoints(s.length, -1))
    return if (s.isEmpty() || s == "." || s == "..") "file" else s
}

/** What [readCapped] got: at most the cap in [bytes], and whether the stream had more. */
internal class Capped(val bytes: ByteArray, val more: Boolean)

/**
 * Reads [input] but never keeps more than [cap] bytes: at most `cap + 1` are read, to tell a file of exactly the cap from a bigger one.
 * The buffer starts at the size the picker said ([sizeHint], when it did) and grows only as needed; every copy left behind is wiped.
 */
internal fun readCapped(input: java.io.InputStream, cap: Int, sizeHint: Long = -1): Capped {
    var buf = ByteArray(if (sizeHint in 0..cap.toLong()) sizeHint.toInt() + 1 else minOf(cap + 1, 8192))
    var n = 0
    while (true) {
        if (n == buf.size) {
            if (buf.size > cap) break
            val bigger = ByteArray(minOf(cap + 1L, buf.size * 2L).toInt())
            buf.copyInto(bigger, 0, 0, n)
            buf.fill(0)
            buf = bigger
        }
        val r = input.read(buf, n, buf.size - n)
        if (r < 0) break
        n += r
    }
    val out = buf.copyOf(minOf(n, cap))
    buf.fill(0)
    return Capped(out, n > cap)
}

/**
 * Reads the chosen document into memory (never more than the limit, and not at all when the picker says it is bigger) and classifies it.
 * [limit] is [FileLimits.of]. Nothing is written anywhere. Blocking: call it off the main thread.
 */
internal fun readPickedFile(context: Context, uri: Uri, limit: Int = 0): FileRead {
    return try {
        var name = ""
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0).orEmpty()
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        val cap = if (limit > 0) limit else MAX_INPUT_BYTES
        name = if (limit > 0) safeFilename(name) else name
        // The picker's own size says it won't fit: refuse before reading a byte.
        if (size > cap) return classifyPickedFile(name, ByteArray(0), truncated = true, limit = limit)
        val read = context.contentResolver.openInputStream(uri)?.use { readCapped(it, cap, size) }
            ?: return FileRead.Refused("That file couldn't be opened.")
        val res = classifyPickedFile(name, read.bytes, read.more, limit)
        // A file kept for sending owns its bytes now; a text file's were decoded into the field, so they go.
        if (!(res is FileRead.Ok && res.file.isFile)) read.bytes.fill(0)
        res
    } catch (e: Exception) {
        FileRead.Refused("That file couldn't be read.")
    }
}

/**
 * A "Choose file" button: the system document picker, the answer to [onRead]. The file is read off the main thread, so the screen stays
 * alive (the button says "Reading…" meanwhile); [limit] is [FileLimits.of] for the bridge being sent to.
 */
@Composable
internal fun ChooseFileButton(onRead: (FileRead) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, limit: Int = 0, label: String = "Choose file", primary: Boolean = false) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val reading = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            reading.value = true
            scope.launch {
                val res = withContext(Dispatchers.IO) { readPickedFile(context, uri, limit) }
                reading.value = false
                onRead(res)
            }
        }
    }
    PillButton(if (reading.value) "Reading…" else label, { pick.launch(arrayOf("*/*")) }, modifier, primary = primary, enabled = enabled && !reading.value)
}

/** A file being sealed and sent: what is happening, how far, and a Cancel while that still stops it. Shared by the secret card and the vault's add form. */
@Composable
internal fun SendProgressRow(progress: SendProgress, onCancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(progress.what + "…", style = MaterialTheme.typography.bodyMedium)
        val f = progress.fraction
        val state = if (f != null) "${(f * 100f).toInt().coerceIn(0, 100)}%" else "In progress"
        if (f != null) androidx.compose.material3.LinearProgressIndicator(progress = { f }, Modifier.fillMaxWidth().semantics { contentDescription = progress.what; stateDescription = state })
        else androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = progress.what; stateDescription = state })
        if (progress.cancellable) LinkButton("Cancel") { onCancel() }
    }
}

/**
 * Lets go of a chosen [file] while a send ([job]) may be using it: the send is cancelled and the bytes are wiped right away, even if the card is gone.
 * The wipe itself waits for any send that still holds the bytes ([PickedSecretFile.wipe]), so the array being sealed is never zeroed under it:
 * it happens the moment the send has stopped, with nothing left to cancel a waiting coroutine.
 */
internal fun dropFile(job: Job?, file: PickedSecretFile) { job?.cancel(); file.wipe() }

/** What stands where the secure field was once a file is chosen: its name and size, and a way back. */
@Composable
internal fun PickedFileRow(file: PickedSecretFile, enabled: Boolean = true, onClear: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(file.name.ifEmpty { "File" }, fontWeight = FontWeight.SemiBold)
            Text(fileSizeWords(file.size) + " · its contents stay hidden", color = Quiet, style = MaterialTheme.typography.bodySmall)
        }
        if (enabled) LinkButton("Remove") { onClear() }
    }
}
