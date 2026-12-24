package app.gridlink.ui.gridlink

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import app.gridlink.R
import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.data.account.AccountStore
import app.gridlink.core.data.account.MailProtocol
import app.gridlink.core.data.mail.MailRepository
import app.gridlink.core.jmap.DownloadLimits
import app.gridlink.core.jmap.OutgoingLimits
import app.gridlink.core.jmap.model.EmailBodyPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * How a file picked or shared into the app becomes something the composer can show and the sender
 * can carry.
 *
 * ## Why this is its own thing and not a method on [GridlinkSender]
 * Same reasoning as that interface, one step earlier. Attaching is real work against a real
 * account: it reads a content provider, enforces a size ceiling, and on JMAP it uploads a blob
 * over the network before the user has typed a word. None of that exists in the screenshot
 * harness, and the composer still has to render there with an attach button that does something
 * honest. Splitting it out means [GridlinkComposeScreen] takes a staging function or takes none,
 * and never has to know which kind of build it is in.
 *
 * ## The handle, and why the bytes are not in [GridlinkAttachment]
 * The chip the composer draws is a name and a size. What the outbox needs is an [EmailBodyPart]:
 * an uploaded blob id on JMAP, a staged file path on IMAP. Those are the engine's vocabulary, and
 * [GridlinkComposeScreen] deliberately does not speak it. So the attachment carries an opaque
 * [GridlinkAttachment.id] and the attacher keeps the part behind it, exactly as the thread view's
 * chips already work. The composer moves labels around; whoever staged the file can still find it.
 */
interface GridlinkAttacher {

    /**
     * Stage the file at [uri] and return the chip for it.
     *
     * Throws with a message worth showing when the file cannot be attached: too large, unreadable,
     * or (on JMAP) not uploadable right now. A throw means nothing was attached, which is the only
     * safe failure — a draft that quietly holds fewer files than the user chose is #70's rule
     * broken before the message is even written.
     */
    suspend fun stage(uri: Uri): GridlinkAttachment

    /**
     * Stage a file this app made itself, under [name] and [type]: a picture from the message body
     * that the user chose to send as an attachment instead. Same rules and failures as [stage].
     */
    suspend fun stageFile(file: File, name: String, type: String): GridlinkAttachment

    /**
     * Take over the files already hanging on the saved draft [emailId], and return their chips.
     *
     * 🔴 This is what stops resuming a draft from destroying its attachment. A saved draft is
     * reopened with [GridlinkComposeDraft.draftEmailId] set, which makes the next save a REPLACE of
     * the server copy — so a composer that came back holding no files replaces a message that had
     * one with a message that has none, and the file is gone with no error and nothing to undo. The
     * chips have to come back, and something has to be holding the parts behind them.
     *
     * Returns empty for a draft with nothing attached, and for a build with no engine. Throws with a
     * showable message when a file that IS there cannot be taken over, for [stage]'s reason: coming
     * back one file short is the failure this whole thing exists to prevent.
     */
    suspend fun adopt(emailId: String): List<GridlinkAttachment>

    /**
     * Whether this attacher has a file behind [attachment].
     *
     * Pure and fast, because [GridlinkSender.check] runs on the send tap, on the main thread, over
     * a draft that is still on screen. It is the question that decides whether the send happens.
     */
    fun holds(attachment: GridlinkAttachment): Boolean

    /**
     * The parts behind [attachments], for whoever is about to send or save them.
     *
     * 🔴 Throws on an id this attacher never minted rather than skipping it. The sample reply's
     * attachment is a name and a size with no bytes anywhere, and sending the draft that holds it
     * must fail loudly instead of going out one file short.
     */
    fun parts(attachments: List<GridlinkAttachment>): List<EmailBodyPart>
}

/**
 * The real one: reads the file, caps it, and stages it the way the account's protocol needs.
 *
 * IMAP has no blob store, so the bytes go to a cache file and travel into the MIME at delivery.
 * JMAP uploads now and keeps the blob id, which is also why attaching can fail with the phone
 * offline while everything else in the composer carries on working.
 *
 * ⚠️ Held for the life of the host composition, not per composer. A draft can outlive the screen
 * it was typed on (rotation, a fold), and the map is what its chips point at.
 */
class GridlinkFileAttacher(
    private val context: Context,
    private val repository: MailRepository,
    private val accounts: AccountStore,
) : GridlinkAttacher {

    // Process-scoped so staged files survive MainActivity recreation on rotation or fold/unfold.
    private val staged: MutableMap<String, EmailBodyPart> get() = STAGED_PARTS

    private companion object {
        val STAGED_PARTS = ConcurrentHashMap<String, EmailBodyPart>()
        val COUNTER = AtomicLong(0)
    }

    override suspend fun stage(uri: Uri): GridlinkAttachment {
        val credentials = accounts.load() ?: error(context.getString(R.string.gl_compose_attach_no_account))
        val resolver = context.contentResolver
        val type = resolver.getType(uri)
        // Both columns are documented nullable, and a provider that returns a row with a null SIZE
        // is ordinary (Downloads, several cloud providers). Reading either unguarded crashes on a
        // perfectly normal file.
        val meta = resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { c ->
            if (c.moveToFirst()) {
                (if (c.isNull(0)) null else c.getString(0)) to (if (c.isNull(1)) -1L else c.getLong(1))
            } else {
                null
            }
        }
        val name = meta?.first?.takeIf { it.isNotBlank() } ?: context.getString(R.string.compose_attachment_fallback)
        // Refused before a byte is read when the provider was willing to say how big it is. -1 means
        // it was not, and that file is capped while it is read instead — a declared size is a hint,
        // and the one file crafted to lie about it must not be the one that gets to allocate freely.
        DownloadLimits.enforce(meta?.second ?: -1L, OutgoingLimits.ATTACHMENT_MAX_BYTES)
        val bytes = withContext(Dispatchers.IO) {
            resolver.openInputStream(uri)?.use {
                OutgoingLimits.readAtMost(it, OutgoingLimits.ATTACHMENT_MAX_BYTES)
            }
        } ?: error(context.getString(R.string.gl_compose_attach_read_failed, name))
        return stageBytes(credentials, bytes, name, type)
    }

    override suspend fun stageFile(file: File, name: String, type: String): GridlinkAttachment {
        val credentials = accounts.load() ?: error(context.getString(R.string.gl_compose_attach_no_account))
        DownloadLimits.enforce(file.length(), OutgoingLimits.ATTACHMENT_MAX_BYTES)
        val bytes = withContext(Dispatchers.IO) { file.readBytes() }
        return stageBytes(credentials, bytes, name, type)
    }

    /** The bytes staged the way the account's protocol needs: a spooled file for IMAP, an upload for JMAP. */
    private suspend fun stageBytes(
        credentials: AccountCredentials,
        bytes: ByteArray,
        name: String,
        type: String?,
    ): GridlinkAttachment {
        val part = if (credentials.protocol == MailProtocol.IMAP) {
            EmailBodyPart(
                partId = spool(name, bytes).absolutePath,
                type = type,
                size = bytes.size.toLong(),
                name = name,
                disposition = "attachment",
            )
        } else {
            repository.uploadAttachment(credentials, bytes, type, name)
        }
        return keep(part, name, bytes.size.toLong())
    }

    override suspend fun adopt(emailId: String): List<GridlinkAttachment> {
        val credentials = accounts.load() ?: error(context.getString(R.string.gl_compose_attach_no_account_reopen))
        // Cheap: the draft's body was fetched moments ago to rebuild the composer, and this reads
        // it back out of the same cache. `markRead = false` for the reason the draft fetch has it —
        // resuming your own draft must not flip it to read on the server.
        val body = repository.openMessage(credentials, emailId, markRead = false)
        // Same filter the reader's chips use: a part with a Content-ID is an image the body draws
        // inline, and re-attaching one as a file would grow a paperclip the draft never had.
        val parts = body.email.attachments.filter { it.cid.isNullOrBlank() }
        return parts.map { part ->
            val name = part.name?.takeIf { it.isNotBlank() } ?: context.getString(R.string.compose_attachment_fallback)
            // The outgoing ceiling, not the download one: this file is about to be sent again, and a
            // draft written by a client with a bigger limit must fail here rather than at delivery.
            DownloadLimits.enforce(part.size, OutgoingLimits.ATTACHMENT_MAX_BYTES)
            val held = if (credentials.protocol == MailProtocol.IMAP) {
                // 🔴 IMAP has to come down and go back up. The part's `partId` is a SECTION NUMBER
                // in the stored message, and the IMAP delivery path reads `partId` as a local file
                // path — handing it the section would have the outbox try to read a file called "2".
                val bytes = repository.downloadAttachment(
                    credentials, part, emailId, OutgoingLimits.ATTACHMENT_MAX_BYTES,
                )
                EmailBodyPart(
                    partId = spool(name, bytes).absolutePath,
                    type = part.type,
                    size = bytes.size.toLong(),
                    name = name,
                    disposition = "attachment",
                )
            } else {
                // JMAP needs nothing: the blob is already on the server and the id in this part is
                // what the next send would reference anyway. Re-uploading it would spend a round
                // trip to arrive at the same blob.
                part
            }
            keep(held, name, held.size)
        }
    }

    override fun holds(attachment: GridlinkAttachment): Boolean = staged.containsKey(attachment.id)

    override fun parts(attachments: List<GridlinkAttachment>): List<EmailBodyPart> =
        attachments.map { attachment ->
            staged[attachment.id] ?: error(context.getString(R.string.gl_compose_attach_missing_file, attachment.name))
        }

    /** Record [part] under a fresh id and return the chip that points at it. */
    private fun keep(part: EmailBodyPart, name: String, size: Long): GridlinkAttachment {
        val id = "staged:${COUNTER.incrementAndGet()}"
        staged[id] = part
        return GridlinkAttachment(
            name = name,
            size = Formatter.formatShortFileSize(context, size),
            id = id,
        )
    }

    /** [bytes] parked in the outgoing staging dir, which is where IMAP delivery reads them from. */
    private suspend fun spool(name: String, bytes: ByteArray): File {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return withContext(Dispatchers.IO) {
            File(context.cacheDir, "outgoing").apply { mkdirs() }
                // Nano-time prefixed so two files sharing a name cannot overwrite each other in the
                // staging dir, which the outbox copies out of at enqueue.
                .let { File(it, "${System.nanoTime()}-$safe") }
                .apply { writeBytes(bytes) }
        }
    }
}
