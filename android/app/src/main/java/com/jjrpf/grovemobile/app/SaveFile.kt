package com.jjrpf.grovemobile.app

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

// Saving a stored file to the phone (GH-85): the file is brought back with the same fingerprint as a reveal, then written where the person chose
// through the system's save dialog. Nothing is written before they pick a place, nothing goes on the clipboard, and a file that isn't text is never previewed.

/** What a revealed value is: text to show, or a stored file whose bytes are held in memory only (one owner, [PickedSecretFile]) until saved or dismissed. */
sealed class Revealed {
    data class Text(val value: String) : Revealed() {
        override fun toString() = "Text(…)"
    }

    /** [shown] is the file's text when it really is text (small, valid UTF-8, no control bytes); null for anything else, which is never previewed. */
    class File(val file: PickedSecretFile, val shown: String?) : Revealed() {
        override fun toString() = "File(${file.name}, ${file.size} bytes)"
    }
}

/** The most of a text file that is shown as a value; a bigger one is only saved. */
const val TEXT_PREVIEW_MAX = 64 * 1024

/** The text of [bytes] when they really are text: small, valid UTF-8, no NUL or other control bytes (but newlines and tabs). Null otherwise: no preview of binary data. */
fun textPreview(bytes: ByteArray): String? {
    if (bytes.isEmpty() || bytes.size > TEXT_PREVIEW_MAX) return null
    val s = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: java.nio.charset.CharacterCodingException) { return null }
    return if (s.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) null else s
}

/** Where a file is written: the document the person chose. A fake in the tests; [DocumentSink] on the phone. */
interface SaveSink {
    /** Writes [len] bytes of [bytes] from [off]; throws when they can't be written. */
    fun write(bytes: ByteArray, off: Int, len: Int)

    /** Flushes to storage and closes, throwing when it didn't make it. Returns the size now stored, or null when it can't be told. */
    fun commit(): Long?

    /** Closes quietly, after a failure or a cancel. */
    fun abort()

    /** Deletes what was created (the save dialog makes an empty document first); false when it can't be. */
    fun delete(): Boolean

    /** Renames it, for when it can't be deleted; false when it can't be. */
    fun rename(to: String): Boolean
}

/** What was left at the place the person chose when a save didn't finish. */
enum class Leftover { Deleted, MarkedIncomplete, Remains }

/** How a save ended: [Saved], or [Cancelled] or [Failed] with what was done about the half-written file. */
sealed class SaveEnd {
    data class Saved(val bytes: Long) : SaveEnd()
    data class Cancelled(val left: Leftover) : SaveEnd()
    data class Failed(val why: String, val left: Leftover) : SaveEnd()
}

/** The suffix a half-written file that can't be deleted is renamed to. */
const val INCOMPLETE = ".incomplete"

/** A half-written file's name when it can't be deleted: ends in [INCOMPLETE] and fits within 255 UTF-8 bytes. */
fun incompleteName(name: String): String {
    var base = safeFilename(name)
    while (base.isNotEmpty() && base.toByteArray(Charsets.UTF_8).size + INCOMPLETE.length > 255) {
        base = base.substring(0, base.offsetByCodePoints(base.length, -1))
    }
    return base + INCOMPLETE
}

/** Closes [sink] quietly and deletes what was created, or renames it to end in [INCOMPLETE] when it can't be. */
internal fun cleanupSink(sink: SaveSink, name: String): Leftover {
    try { sink.abort() } catch (_: Exception) { }
    return if (try { sink.delete() } catch (_: Exception) { false }) Leftover.Deleted
    else if (try { sink.rename(incompleteName(name)) } catch (_: Exception) { false }) Leftover.MarkedIncomplete
    else Leftover.Remains
}

/** The words for how a save ended, for the file called [name]. */
fun saveWords(end: SaveEnd, name: String): String = when (end) {
    is SaveEnd.Saved -> "Saved $name (${fileSizeWords(end.bytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())}) to the place you chose."
    is SaveEnd.Cancelled -> "Cancelled: nothing was saved." + leftoverWords(end.left)
    is SaveEnd.Failed -> "Couldn't save $name: ${end.why}" + leftoverWords(end.left)
}

private fun leftoverWords(l: Leftover) = when (l) {
    Leftover.Deleted -> ""
    Leftover.MarkedIncomplete -> " A half-written file was left; it is named to end in $INCOMPLETE: delete it."
    Leftover.Remains -> " A half-written file may remain where you chose: delete it."
}

private const val SAVE_CHUNK = 64 * 1024

/**
 * Writes [file]'s bytes through [sink] in pieces, [progress] saying how far (0 to 1) and a cancel landing between pieces. The file is claimed only while writing,
 * so a wipe asked for meanwhile waits and nothing is zeroed under the write; its hash is checked first, and what the sink says it stored must be the whole of it.
 * If it doesn't end in [SaveEnd.Saved] the document is deleted, or renamed to end in [INCOMPLETE] when it can't be, and the answer says which.
 * Never throws for a cancel: the answer is [SaveEnd.Cancelled], and the caller decides whether to rethrow.
 */
suspend fun saveBytes(file: PickedSecretFile, sink: SaveSink, progress: (Float) -> Unit = {}): SaveEnd {
    val raw = file.claim()
    var why: String? = null
    var cancelled = false
    try {
        if (raw == null) why = "There is nothing left to save."
        else if (!file.intact()) why = "That file changed in memory, so nothing was written. Open it again."
        else {
            var off = 0
            while (off < raw.size) {
                currentCoroutineContext().ensureActive()
                val n = minOf(SAVE_CHUNK, raw.size - off)
                sink.write(raw, off, n)
                off += n
                progress(off.toFloat() / raw.size)
            }
            currentCoroutineContext().ensureActive()
            val stored = sink.commit()
            if (stored != null && stored != raw.size.toLong()) why = "only ${fileSizeWords(stored.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())} of ${fileSizeWords(raw.size)} were stored."
            else return SaveEnd.Saved(raw.size.toLong())
        }
    } catch (e: CancellationException) {
        cancelled = true
    } catch (e: Exception) {
        why = (e.message ?: "The write failed.").trimEnd('.') + "."
    } finally {
        if (raw != null) file.release()
    }
    // It did not finish: close, then take away what was made, even when this was cancelled.
    val left = withContext(NonCancellable) { cleanupSink(sink, file.name) }
    return if (cancelled) SaveEnd.Cancelled(left) else SaveEnd.Failed(why ?: "The write failed.", left)
}

/** A document the person chose in the system save dialog, written through the content resolver. */
class DocumentSink(private val resolver: ContentResolver, private val uri: Uri) : SaveSink {
    private var pfd: ParcelFileDescriptor? = null
    private var out: FileOutputStream? = null

    private fun open(): FileOutputStream {
        out?.let { return it }
        val p = resolver.openFileDescriptor(uri, "wt") ?: throw IOException("The place you chose can't be written to.")
        pfd = p
        return FileOutputStream(p.fileDescriptor).also { out = it }
    }

    override fun write(bytes: ByteArray, off: Int, len: Int) = open().write(bytes, off, len)

    override fun commit(): Long? {
        val o = open()
        val p = pfd
        o.flush()
        // Some providers hand out a descriptor that can't be synced (a pipe); a real failure to write still throws above or on close.
        try { o.fd.sync() } catch (e: java.io.SyncFailedException) { }
        val size = try { p?.statSize } catch (e: Exception) { null }
        out = null
        pfd = null
        var firstError: Throwable? = null
        try { o.close() } catch (t: Throwable) { firstError = t }
        try { p?.close() } catch (t: Throwable) { if (firstError == null) firstError = t }
        if (firstError != null) throw firstError
        return size?.takeIf { it >= 0 }
    }

    override fun abort() {
        val o = out
        val p = pfd
        out = null
        pfd = null
        try { o?.close() } catch (_: Exception) { }
        try { p?.close() } catch (_: Exception) { }
    }

    override fun delete(): Boolean = DocumentsContract.deleteDocument(resolver, uri)

    override fun rename(to: String): Boolean = DocumentsContract.renameDocument(resolver, uri, to) != null
}
