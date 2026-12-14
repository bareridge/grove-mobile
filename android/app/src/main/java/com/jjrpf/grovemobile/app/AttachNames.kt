package com.jjrpf.grovemobile.app

/** Names for attachments the phone makes itself (a camera shot, pasted content), and what counts as a picture to preview. */
object AttachNames {
    private val IMAGE = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")

    /** A photo taken in the app: `photo-20260102-030405.jpg`. [stamp] is `yyyyMMdd-HHmmss`. */
    fun photo(stamp: String) = "photo-$stamp.jpg"

    /** Content pasted into the box, named after its type; [n] keeps two pastes in one second apart. */
    fun pasted(mime: String, stamp: String, n: Int = 0): String {
        val ext = when (mime.lowercase().substringBefore(';').trim()) {
            "image/png" -> "png"; "image/jpeg", "image/jpg" -> "jpg"; "image/gif" -> "gif"; "image/webp" -> "webp"
            "text/plain" -> "txt"; "application/pdf" -> "pdf"
            else -> "bin"
        }
        return "pasted-$stamp" + (if (n > 0) "-$n" else "") + ".$ext"
    }

    /** Whether a file name (or MIME type) is one a thumbnail can be drawn for. */
    fun isImage(nameOrMime: String): Boolean {
        val m = nameOrMime.lowercase()
        return if (m.startsWith("image/")) true else m.substringAfterLast('.', "") in IMAGE
    }
}
