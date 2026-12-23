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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

// Choosing a file to send as a secret (a `.pem` key, a service-account JSON). Today's bridges take
// only a typed value (UTF-8, at most MAX_INPUT_BYTES), so a text file small enough is sent as exactly
// that, as if it had been pasted; anything else is refused in plain words. The file is read into
// memory only: no copy is made, nothing is cached, logged or put in saved state, and the screen shows
// the file's name and size, never its contents. Sending the file's raw bytes as a file kind waits for
// the bridge side (bareridge/grove#113).

/** A chosen file, as far as the screen needs: its name and size, and the text to send when it can go as a text value. */
class PickedSecretFile(val name: String, val size: Int, val text: String) {
    // Never print the contents: a stray toString (a log line, a crash report) must not leak the secret.
    override fun toString() = "PickedSecretFile(name=$name, size=$size)"
}

sealed class FileRead {
    class Ok(val file: PickedSecretFile) : FileRead()
    class Refused(val why: String) : FileRead()
}

private const val NEEDS_UPDATE = "This bridge can't take that file yet: it needs updating. Until then it takes a text file of up to $MAX_INPUT_BYTES bytes."

/** How many bytes to read at most: one more than a text value may be, to tell "exactly at the limit" from "over it". */
const val FILE_READ_CAP = MAX_INPUT_BYTES + 1

/**
 * What a file's [bytes] (at most [FILE_READ_CAP] read; [truncated] when the file had more) can be sent as. Plain Kotlin, so it is
 * tested on the JVM. Text means valid UTF-8 with no NUL byte, and not empty.
 */
fun classifyPickedFile(name: String, bytes: ByteArray, truncated: Boolean = false): FileRead {
    val label = name.ifEmpty { "That file" }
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

/** "1.2 KB" style size for the screen. */
fun fileSizeWords(bytes: Int): String = if (bytes < 1024) "$bytes bytes" else "%.1f KB".format(bytes / 1024.0)

/** Reads the chosen document into memory (at most [FILE_READ_CAP] bytes) and classifies it. Nothing is written anywhere. */
internal fun readPickedFile(context: Context, uri: Uri): FileRead {
    return try {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0).orEmpty() else ""
        }.orEmpty()
        val buf = ByteArray(FILE_READ_CAP)
        var n = 0
        var more = false
        context.contentResolver.openInputStream(uri)?.use { input ->
            while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
            more = n == buf.size && input.read() >= 0
        } ?: return FileRead.Refused("That file couldn't be opened.")
        val bytes = buf.copyOf(n)
        buf.fill(0)
        val res = classifyPickedFile(name, bytes, more)
        bytes.fill(0)
        res
    } catch (e: Exception) {
        FileRead.Refused("That file couldn't be read.")
    }
}

/** A "Choose file" button: the system document picker, the answer to [onRead]. */
@Composable
internal fun ChooseFileButton(onRead: (FileRead) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) onRead(readPickedFile(context, uri))
    }
    PillButton("Choose file", { pick.launch(arrayOf("*/*")) }, modifier, enabled = enabled)
}

/** What stands where the secure field was once a file is chosen: its name and size, and a way back. */
@Composable
internal fun PickedFileRow(file: PickedSecretFile, onClear: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(file.name.ifEmpty { "File" }, fontWeight = FontWeight.SemiBold)
            Text(fileSizeWords(file.size) + " · its contents stay hidden", color = Quiet, style = MaterialTheme.typography.bodySmall)
        }
        LinkButton("Remove") { onClear() }
    }
}
