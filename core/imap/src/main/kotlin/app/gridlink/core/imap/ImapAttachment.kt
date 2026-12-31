package app.gridlink.core.imap

/**
 * One attachment as raw bytes, never an empty file standing in for a missing one. When the server has
 * nothing under [section], the part is cut out of the whole message instead, which is where the
 * section number came from. [announcedSize] is the size the message gave it: with one and still no
 * bytes, this fails, so the reader is told rather than handed 0 KB (support 12-31-2026).
 */
fun ImapSession.attachmentBytes(uid: Long, section: String, encoding: String?, announcedSize: Long): ByteArray {
    val direct = MimeParser.decodeBytes(fetchSection(uid, section), encoding)
    if (direct.isNotEmpty() || announcedSize <= 0) return direct
    val part = MimeParser.partAt(fetchSource(uid), section)
    val cut = part?.let { (cte, body) -> MimeParser.decodeBytes(body, cte) }
    if (cut == null || cut.isEmpty()) throw ImapException("The server sent nothing for this attachment")
    return cut
}
