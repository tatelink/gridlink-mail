package app.gridlink.ui.gridlink

import app.gridlink.core.data.account.CalendarPrefs
import app.gridlink.core.data.account.calendarPrefKey
import app.gridlink.core.data.calendar.CalendarAttachmentSource
import app.gridlink.core.data.calendar.CalendarOccurrence
import app.gridlink.core.data.contacts.ContactEdit
import app.gridlink.core.data.contacts.ContactPayload
import app.gridlink.core.data.db.AddressBookContactEntity
import app.gridlink.core.data.db.DavCollectionEntity
import app.gridlink.ui.gridlink.GridlinkSampleContacts.GridlinkContact
import java.time.LocalDate

/**
 * Cached CalDAV and CardDAV rows, in the shapes the Gridlink screens already draw.
 *
 * The calendar and address book's counterpart to [GridlinkFolderMapping], and it exists for the same
 * reason and under the same exemption: `ui.gridlink` is otherwise forbidden from knowing that Room or
 * a DAV server exist, but SOMETHING has to translate, and a translator that lives with the types it
 * is translating into is one that stays correct when they change. Pure Kotlin, no Compose, no
 * suspending, so it is testable on its own.
 */
object GridlinkDavMapping {

    /** Ids carry this prefix so nothing downstream can mistake a real row for a fixture. */
    const val PREFIX = "dav:"

    /**
     * One expanded occurrence as a calendar entry.
     *
     * ## 🔴 Why the id is built rather than taken
     * [CalendarOccurrence] has no href, and its [CalendarOccurrence.uid] is shared by every occurrence
     * of a repeating event: a weekly stand-up is one uid and fifty-two entries. The screens use the id
     * as an identity ([GridlinkBook.eventById], and `openEventId` which is SAVED ACROSS A FOLD), so a
     * repeated id would open January's stand-up when the user tapped March's. Date and start time are
     * what actually distinguish them, and both survive a rebuild of the list unchanged.
     *
     * [ownDomain] is the account's own domain, which is what an event with no organiser gets. That is
     * the value [GridlinkEventScreen] reads to decide there is no outside party to show, so getting it
     * from the signed-in account rather than a constant is what keeps a private appointment private.
     */
    /**
     * The account's calendars as the screens take them, in the order given (the DAO's discovery
     * order), with the account's [prefs] applied: hidden ones (and any in [hidden]) switched off,
     * local names and colours (for a server that refused a rename) shown over the server's, and the
     * server's default marked. [prefs] files each calendar under its `calendarPrefKey`.
     */
    fun calendars(
        collections: List<DavCollectionEntity>,
        hidden: Set<String> = emptySet(),
        prefs: CalendarPrefs = CalendarPrefs(),
    ): List<GridlinkCalendarInfo> =
        collections.mapIndexed { index, collection ->
            val key = calendarPrefKey(collection)
            val name = prefs.names[key]?.takeIf { it.isNotBlank() }
            val color = prefs.colors[key]?.let(::gridlinkParseCalendarColor)
            GridlinkCalendarInfo(
                id = collection.url,
                name = name ?: collection.displayName?.takeIf { it.isNotBlank() },
                tint = GridlinkCalendarTint(color ?: gridlinkParseCalendarColor(collection.color), index),
                visible = collection.url !in hidden && key !in hidden && !prefs.isHidden(collection),
                isDefault = prefs.isServerDefault(collection),
                localOnly = name != null || color != null,
                prefKey = key,
            )
        }

    /**
     * The words an event entry can need that the occurrence does not carry, resolved from string
     * resources by the caller (this object has no Android imports).
     *
     * @param untitled the title of an event that has none of its own.
     * @param sizes the unit formats an attachment's size is written with.
     */
    data class EventText(val untitled: String, val sizes: SizeUnits)

    /**
     * An attachment size's three unit formats, each with one positional argument: "%1$d B",
     * "%1$d KB", "%1$.1f MB" in English. Resources, because the symbols are not universal (French
     * writes Ko and Mo, Russian КБ and МБ).
     */
    data class SizeUnits(val bytes: String, val kilobytes: String, val megabytes: String)

    private data class MappedParticipants(
        val orgEmail: String?,
        val orgName: String?,
        val isSelfOrganizer: Boolean,
        val selfStatus: GridlinkGuestStatus?,
        val guests: List<GridlinkGuest>,
    )

    private fun mapParticipants(occurrence: CalendarOccurrence, ownEmails: Set<String>): MappedParticipants {
        val normalizedOwnEmails = ownEmails.mapTo(HashSet()) { it.trim().lowercase() }
        val orgEmail = occurrence.organizerEmail?.trim()?.takeIf { it.isNotEmpty() }
        val orgName = occurrence.organizerCn?.trim()?.takeIf { it.isNotEmpty() }
        val isSelfOrganizer = orgEmail == null ||
            (normalizedOwnEmails.isNotEmpty() && orgEmail.lowercase() in normalizedOwnEmails)
        val selfStatus = if (!isSelfOrganizer && orgEmail != null) {
            occurrence.attendees
                .firstOrNull { it.email.trim().lowercase() in normalizedOwnEmails }
                ?.let { guestStatusOf(it.partstat) }
                ?: GridlinkGuestStatus.WAITING
        } else {
            null
        }
        val guests = occurrence.attendees
            .filterNot { orgEmail != null && it.email.equals(orgEmail, ignoreCase = true) }
            .map { attendee ->
                GridlinkGuest(
                    email = attendee.email,
                    name = attendee.cn?.trim()?.takeIf { it.isNotEmpty() },
                    status = guestStatusOf(attendee.partstat),
                )
            }
        return MappedParticipants(orgEmail, orgName, isSelfOrganizer, selfStatus, guests)
    }

    /**
     * @param calendars the account's calendars. Only with more than one does an event take its
     *   calendar's colour; a single-calendar account keeps the organiser colours it always had.
     * @param text the untitled fallback and the size units, from resources.
     */
    fun event(
        occurrence: CalendarOccurrence,
        ownDomain: String,
        calendars: List<GridlinkCalendarInfo> = emptyList(),
        text: EventText,
        ownEmails: Set<String> = emptySet(),
    ): GridlinkEvent {
        val people = mapParticipants(occurrence, ownEmails)
        return GridlinkEvent(
            id = PREFIX + occurrence.uid + "@" + occurrence.date + (occurrence.start?.let { "T$it" } ?: ""),
            title = occurrence.summary?.takeIf { it.isNotBlank() } ?: text.untitled,
            date = occurrence.date,
            start = occurrence.start,
            end = occurrence.end,
            location = occurrence.location?.takeIf { it.isNotBlank() },
            domain = people.orgEmail
                ?.substringAfter('@', "")
                ?.takeIf { it.isNotBlank() }
                ?: ownDomain,
            notes = occurrence.description?.takeIf { it.isNotBlank() },
            // Straight from what the server said, never sniffed off the text. See [GridlinkEvent.notesAreHtml].
            notesAreHtml = occurrence.descriptionIsHtml,
            attachments = occurrence.attachments.map {
                GridlinkAttachment(
                    name = it.displayName,
                    size = it.size?.let { size -> byteLabel(size, text.sizes) }.orEmpty(),
                    id = PREFIX + it.managedId?.let { mid -> MID_MARK + mid + MID_END }.orEmpty() +
                        (it.blobId?.let { blob -> BLOB_MARK + blob } ?: it.href),
                    removable = it.managedId != null,
                )
            },
            category = occurrence.category?.takeIf { it.isNotBlank() },
            reminders = occurrence.reminders.distinct().sorted(),
            handle = occurrence.editHref
                ?.let { PREFIX + it + (occurrence.recurrenceDay?.let { day -> "$DAY_MARK$day" } ?: "") }
                .orEmpty(),
            repeating = occurrence.repeating,
            rrule = occurrence.rrule,
            seriesStart = occurrence.seriesStart,
            calendarId = occurrence.calendarUrl,
            calendarTint = calendars.takeIf { it.size > 1 }
                ?.firstOrNull { it.id == occurrence.calendarUrl }
                ?.tint,
            guests = people.guests,
            organizerEmail = people.orgEmail,
            organizerName = people.orgName,
            isSelfOrganizer = people.isSelfOrganizer,
            selfGuestStatus = people.selfStatus,
        )
    }

    private fun guestStatusOf(partstat: String?): GridlinkGuestStatus =
        when (partstat?.trim()?.uppercase()) {
            "ACCEPTED" -> GridlinkGuestStatus.GOING
            "TENTATIVE" -> GridlinkGuestStatus.MAYBE
            "DECLINED" -> GridlinkGuestStatus.DECLINED
            else -> GridlinkGuestStatus.WAITING
        }

    /** Separates the file from the occurrence inside a calendar handle. See [event]. */
    private const val DAY_MARK = "|@"

    /** Marks an attachment ticket as naming a JMAP blob rather than a URL. See [attachmentSource]. */
    private const val BLOB_MARK = "blob|"

    /** Opens the managed id at the front of an attachment ticket. See [attachmentManagedId]. */
    private const val MID_MARK = "mid|"

    /**
     * Closes it.
     *
     * Two characters rather than one because an RFC 8607 managed id is an opaque server token and
     * nothing forbids a bare `|` inside it. `|>` is not a sequence any server here has ever minted,
     * and a ticket is read only by the same process that wrote it, so this never has to survive a
     * format change on the wire.
     */
    private const val MID_END = "|>"

    /**
     * A calendar [GridlinkAttachment.id] taken back apart, for the downloader that issued it.
     *
     * Null for anything that is not one of this object's tickets, which is the check that stops a
     * mail chip's id (a bare part index) being read as a URL and fetched from nowhere.
     */
    fun attachmentSource(id: String): CalendarAttachmentSource? {
        if (!id.startsWith(PREFIX)) return null
        val bare = withoutManagedId(id.removePrefix(PREFIX))
        return when {
            bare.startsWith(BLOB_MARK) -> bare.removePrefix(BLOB_MARK).takeIf { it.isNotBlank() }
                ?.let(CalendarAttachmentSource::Blob)
            bare.isNotBlank() -> CalendarAttachmentSource.Url(bare)
            else -> null
        }
    }

    /**
     * The server's own name for the file inside an attachment ticket, or null when the server never
     * gave one and so cannot be asked to remove it.
     *
     * Null is the ordinary answer, not an error: only a calendar file the server is managing under
     * RFC 8607 carries a managed id at all. See [event] for why it is carried rather than derived.
     */
    fun attachmentManagedId(id: String): String? {
        if (!id.startsWith(PREFIX)) return null
        val bare = id.removePrefix(PREFIX)
        if (!bare.startsWith(MID_MARK)) return null
        val end = bare.indexOf(MID_END, MID_MARK.length)
        if (end < 0) return null
        return bare.substring(MID_MARK.length, end).takeIf { it.isNotBlank() }
    }

    /** The href or blob half of a ticket, with any managed id prefix stripped back off. */
    private fun withoutManagedId(bare: String): String {
        if (!bare.startsWith(MID_MARK)) return bare
        val end = bare.indexOf(MID_END, MID_MARK.length)
        // A ticket that opened a managed id and never closed it is malformed rather than
        // href-shaped, and treating the remains as a URL would fetch from nowhere.
        return if (end < 0) "" else bare.substring(end + MID_END.length)
    }

    /**
     * "20 KB", or empty when the server did not say how big the file is.
     *
     * ⚠️ Empty and not "unknown": the chip prints this straight, and an unknown size is a thing the
     * reader does not need told. Deliberately its own copy of the mail composer's formatter rather
     * than a shared one, because this object is pure Kotlin with no Android or view-model imports
     * and reaching into `ui.home` for four lines would be the first crack in that.
     */
    private fun byteLabel(bytes: Long, units: SizeUnits): String = when {
        bytes <= 0 -> ""
        bytes < BYTES_PER_KB -> units.bytes.format(bytes)
        bytes < BYTES_PER_KB * BYTES_PER_KB -> units.kilobytes.format(bytes / BYTES_PER_KB)
        else -> units.megabytes.format(bytes.toDouble() / BYTES_PER_KB / BYTES_PER_KB)
    }

    private const val BYTES_PER_KB = 1024L

    /**
     * A calendar [GridlinkEvent.handle] taken back apart, for the writer that issued it.
     *
     * The pair the repository's update path needs: the DAV href to PUT to, and the day of the
     * series that was being looked at (null for an event that does not repeat). Lives here beside
     * [event] on purpose, because a ticket written in one place and parsed in another is a ticket
     * whose two halves eventually disagree.
     */
    fun eventEdit(handle: String): Pair<String, LocalDate?> {
        val bare = handle.removePrefix(PREFIX)
        val mark = bare.lastIndexOf(DAY_MARK)
        if (mark < 0) return bare to null
        val day = runCatching {
            LocalDate.parse(bare.substring(mark + DAY_MARK.length))
        }.getOrNull()
        // An unparseable tail is treated as part of the href rather than dropped: guessing wrong
        // about which half a stray "|@" belongs to must not send the PUT to a truncated URL.
        return if (day == null) bare to null else bare.substring(0, mark) to day
    }

    /**
     * One cached card as an address book entry.
     *
     * ## Companies keep their names whole
     * [GridlinkContact.organization] is `given.isEmpty()`, so a company is spelled as a blank given
     * name with the whole name in [GridlinkContact.family]. That matters on a real book: an exporter
     * that writes `FN:Redoak Foodservice` alongside `N:Foodservice;Redoak;;;` produces a card with a
     * given name that is not a person's, and eleven of them turned up on the first account this ran
     * against. `isOrganization` is the parser's answer to that, and honouring it here is what stops
     * the Contacts tab filing a distributor under F for Foodservice.
     *
     * ## 🔴 The surname can never come out blank
     * [GridlinkContact.letter] calls `family.first()`. The parser already promises a non-blank
     * `fileAsFamily`, and the belt-and-braces fallback below is here because the cost of being wrong
     * is not a missing row, it is the whole Contacts tab throwing on first sync.
     *
     * ## The raw card is re-parsed here, on purpose
     * The entity's display columns are the parser's answers with fallbacks already applied, and the
     * edit form must NOT seed from those: [GridlinkContact.edit] has to be the same derivation
     * [app.gridlink.core.data.dav.DavRepository.updateContact] diffs against, or opening a card and
     * saving it untouched would write a phantom name change for every card whose display name was
     * promoted. One [ContactPayload.parse] per row per emission over a phone-sized book is cheap;
     * a second, slightly different reading of the same card is how no-op saves stop being no-ops.
     * [ContactPayload] is also what makes that guarantee hold across protocols: it picks the reader
     * the row's format calls for, so a JMAP-synced card is read here exactly as the save path
     * reads it.
     */
    fun contact(row: AddressBookContactEntity): GridlinkContact {
        val parsed = ContactPayload.parse(row)
        val family = when {
            row.isOrganization -> row.displayName
            else -> row.fileAsFamily
        }.ifBlank { row.displayName }.ifBlank { "?" }
        return GridlinkContact(
            id = PREFIX + row.href,
            given = if (row.isOrganization) "" else row.fileAsGiven,
            family = family,
            // A company's own name is not a job title, and `organization` holds exactly that for one,
            // so using it as the role would print the name twice in two weights.
            role = row.title?.takeIf { it.isNotBlank() }
                ?: row.organization?.takeIf { it.isNotBlank() && !row.isOrganization }
                ?: "",
            // The fresh parse outranks the entity columns. The columns are the parser's answers
            // frozen at sync time, and a row whose etag never changes never re-maps — so a parser
            // fix (grouped `item1.EMAIL` lines, once invisible) only reaches the screen through
            // the re-parse. Columns remain as the fallback for a raw payload that no longer reads.
            email = if (parsed != null) parsed.primaryEmail else row.primaryEmail,
            emails = parsed?.emails
                ?: row.emails.split(',').map { it.trim() }.filter { it.isNotEmpty() },
            phones = parsed?.phones.orEmpty(),
            addresses = parsed?.addresses.orEmpty(),
            company = row.organization?.takeIf { !row.isOrganization }.orEmpty(),
            jobTitle = row.title.orEmpty(),
            note = parsed?.note.orEmpty(),
            photo = parsed?.photo,
            customFields = parsed?.customFields.orEmpty(),
            edit = parsed?.let(ContactEdit::from),
        )
    }
}
