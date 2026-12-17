package app.gridlink.core.imap

/**
 * The name of a file the message does not name. Without an extension a saved file opens from no file manager; a type missing from
 * [EXTENSIONS] keeps the bare name rather than one made up from its subtype.
 */
internal fun unnamedFileName(mime: String): String =
    EXTENSIONS[mime.lowercase()]?.let { "attachment.$it" } ?: "attachment"

// The table names, it does not decide what is listed: a `text/*` with no disposition stays out of
// the attachments whatever it holds. `message/rfc822` and `text/calendar` are here because a
// disposition of `attachment` is read before the `message.eml` and `invite.ics` fallbacks.
private val EXTENSIONS = mapOf(
    "message/rfc822" to "eml",
    "text/calendar" to "ics",
    "text/plain" to "txt",
    "text/csv" to "csv",
    "text/html" to "html",
    "application/pdf" to "pdf",
    "application/x-pdf" to "pdf",
    "image/jpeg" to "jpg",
    "image/jpg" to "jpg",
    "image/pjpeg" to "jpg",
    "image/png" to "png",
    "image/gif" to "gif",
    "image/webp" to "webp",
    "image/heic" to "heic",
    "image/heif" to "heif",
    "image/avif" to "avif",
    "image/bmp" to "bmp",
    "image/tiff" to "tiff",
    "image/svg+xml" to "svg",
    "application/msword" to "doc",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
    "application/vnd.ms-excel" to "xls",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
    "application/vnd.ms-powerpoint" to "ppt",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
    "application/vnd.oasis.opendocument.text" to "odt",
    "application/vnd.oasis.opendocument.spreadsheet" to "ods",
    "application/vnd.oasis.opendocument.presentation" to "odp",
    "application/vnd.oasis.opendocument.graphics" to "odg",
    "application/rtf" to "rtf",
    "application/epub+zip" to "epub",
    "application/zip" to "zip",
    "application/x-zip-compressed" to "zip",
    "application/gzip" to "gz",
    "application/x-gzip" to "gz",
    "application/x-tar" to "tar",
    "application/x-7z-compressed" to "7z",
    "application/vnd.rar" to "rar",
    "application/x-rar-compressed" to "rar",
    "application/json" to "json",
    "application/xml" to "xml",
    "audio/mpeg" to "mp3",
    "audio/mp4" to "m4a",
    "audio/aac" to "aac",
    "audio/ogg" to "ogg",
    "audio/opus" to "opus",
    "audio/flac" to "flac",
    "audio/wav" to "wav",
    "audio/x-wav" to "wav",
    "video/mp4" to "mp4",
    "video/quicktime" to "mov",
    "video/webm" to "webm",
    "video/mpeg" to "mpeg",
    "video/x-msvideo" to "avi",
    "video/3gpp" to "3gp",
)

private val CONTROL_TYPES = setOf(
    "application/pgp-encrypted",
    "application/pgp-signature",
    "application/pkcs7-signature",
    "application/x-pkcs7-signature",
)

/**
 * A leaf with neither name nor disposition is still a file, save a control part, a text (a body or
 * its alternative), a `message` part other than rfc822 (a report part), and the S/MIME envelope or
 * the second part of a `multipart/encrypted`: ciphertext whose plaintext carries the real
 * attachments. A type missing its subtype (`Content-Type: text`, or empty) is no file.
 */
internal fun isUnnamedFile(mime: String, parent: String?): Boolean =
    mime.indexOf('/') in 1 until mime.lastIndex &&
        mime !in CONTROL_TYPES &&
        !mime.startsWith("text/") &&
        (!mime.startsWith("message/") || mime == "message/rfc822") &&
        mime != "application/pkcs7-mime" &&
        mime != "application/x-pkcs7-mime" &&
        parent != "multipart/encrypted"
