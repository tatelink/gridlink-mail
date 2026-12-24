package app.gridlink.core.data.calendar

import app.gridlink.core.data.text.ContentLine
import app.gridlink.core.data.text.ContentLines
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A single parsed calendar event (the first VEVENT of an iCalendar object), reduced to the
 * fields the in-app invite card needs. Times are epoch milliseconds (UTC); [allDay] events
 * are anchored to midnight in the device time zone.
 */
data class ParsedEvent(
    val title: String?,
    val startMillis: Long,
    val endMillis: Long?,
    val allDay: Boolean,
    val location: String?,
    /** Organizer display name (CN) if given, else the bare e-mail (mailto: stripped). */
    val organizer: String?,
    val attendeeCount: Int,
    /** True when the event carries an RRULE (it repeats); we don't expand the rule. */
    val recurs: Boolean,
    /**
     * The RRULE's value, verbatim and unexpanded (`FREQ=MONTHLY;COUNT=4`), or null.
     *
     * 🔴 Kept beside [recurs] rather than replacing it: [recurs] answers "does this repeat", which is
     * all the reading pane needs, and a caller that only wanted to draw a line should not have to
     * care that the rule is a string. This field exists so saving an invitation can carry the rule
     * to the server unchanged instead of filing one meeting where the organiser sent four.
     * Only the FIRST RRULE, because an event with two is already outside what this app models.
     */
    val rrule: String? = null,
    val description: String?,
    /** VCALENDAR METHOD (REQUEST, CANCEL, …) in upper case, if present. */
    val method: String?,
    /** VEVENT STATUS (CONFIRMED, CANCELLED, …) in upper case, if present. */
    val status: String?,
    /** VEVENT UID — the invite's stable identity; a REPLY must echo it. */
    val uid: String? = null,
    /** VEVENT SEQUENCE (revision counter); defaults to 0 when absent. */
    val sequence: Int = 0,
    /** Organizer e-mail (mailto: stripped), needed as the REPLY recipient. */
    val organizerEmail: String? = null,
    /** Organizer display name (CN) on its own, if any. */
    val organizerCn: String? = null,
    /** Verbatim (post-unfolding) property lines so a REPLY can echo them exactly. */
    val rawUid: String? = null,
    val rawDtStart: String? = null,
    val rawDtEnd: String? = null,
    val rawSequence: String? = null,
    /** Every ATTENDEE on the event, so we can find "our" entry and reuse its CN. */
    val attendees: List<Attendee> = emptyList(),
) {
    /** A cancellation, whether signalled by the transport METHOD or the event STATUS. */
    val cancelled: Boolean get() = method == "CANCEL" || status == "CANCELLED"
}

/** One ATTENDEE line: its e-mail (mailto: stripped), optional CN,verbatim line, status and role. */
data class Attendee(
    val email: String,
    val cn: String? = null,
    val raw: String = "",
    val partstat: String = DEFAULT_PARTSTAT,
    val role: String = DEFAULT_ROLE,
)

private const val DEFAULT_PARTSTAT = "NEEDS-ACTION"
private const val DEFAULT_ROLE = "REQ-PARTICIPANT"

/**
 * The groups of an event an edit can have touched, [ICalendar.patchEvent]'s unit of rewriting.
 *
 * The calendar's counterpart to `ContactCardGroup`, and the same contract: a group not in the
 * touched set is never rewritten, so everything this app does not model (ORGANIZER, ATTENDEE,
 * X- properties, a second VEVENT in the same file) survives an edit byte for byte.
 *
 * [RECURRENCE] is the series' RRULE alone. Gridlink's own form never touches it; Android's Calendar
 * app does, when "this and following" ends a series early by adding an UNTIL. EXDATEs and
 * overrides are not part of it: a removed day is [ICalendar.excludeOccurrence]'s job.
 */
enum class EventField { TITLE, TIME, LOCATION, NOTES, CATEGORY, REMINDERS, RECURRENCE, ATTENDEES }

/**
 * How far an edit of a repeating event reaches, the answer to the question every calendar has to
 * ask before it writes: this one, or all of them.
 *
 * [THIS_EVENT] detaches the day being looked at into its own VEVENT (a RECURRENCE-ID override) and
 * leaves the rule alone; [WHOLE_SERIES] rewrites the master, so a time change moves every
 * occurrence and a date change shifts the series by the same number of days. A one-off event has
 * only one answer, and it is [WHOLE_SERIES]: the whole series IS the event.
 */
enum class EventEditScope { THIS_EVENT, WHOLE_SERIES }

/**
 * A small, dependency-free RFC 5545 reader. It unfolds, finds the first VEVENT, and pulls the
 * properties the invite card uses. It is deliberately defensive: any malformed input, unknown
 * time zone, or unparseable date yields a graceful fallback or a null result, never an exception.
 */
object ICalendar {

    /**
     * Largest .ics we will read (1 MiB). Real invitations are a few kilobytes; a huge one is
     * either broken or hostile, and reading it buys nothing — the card is skipped instead.
     */
    const val MAX_SOURCE_CHARS = 1024 * 1024

    /** Parse [raw] .ics text; returns the first event, or null if there is nothing usable. */
    fun parse(raw: String?): ParsedEvent? {
        if (raw.isNullOrBlank()) return null
        if (raw.length > MAX_SOURCE_CHARS) return null
        return try {
            val lines = ContentLines.parseAll(raw)

            var method: String? = null
            val event = ArrayList<ContentLine>()
            var inEvent = false
            var captured = false
            for (l in lines) {
                when {
                    l.name == "BEGIN" && l.value.trim().equals("VEVENT", true) ->
                        if (!captured) { inEvent = true }
                    l.name == "END" && l.value.trim().equals("VEVENT", true) ->
                        if (inEvent) { inEvent = false; captured = true }
                    inEvent -> event.add(l)
                    l.name == "METHOD" && method == null -> method = l.value.trim().uppercase()
                }
            }
            if (event.isEmpty()) return null

            fun first(name: String) = event.firstOrNull { it.name == name }

            // An event with no usable start can't be placed on a calendar — treat as unusable.
            val startLine = first("DTSTART") ?: return null
            val start = parseDate(startLine) ?: return null

            val endLine = first("DTEND")
            val end: Long? = when {
                endLine != null -> parseDate(endLine)?.millis
                else -> first("DURATION")?.let { parseDuration(it.value) }?.let { start.millis + it }
            }

            val organizerLine = first("ORGANIZER")
            val seqLine = first("SEQUENCE")
            val uidLine = first("UID")
            val attendees = event.filter { it.name == "ATTENDEE" }.map {
                Attendee(
                    email = emailOf(it.value),
                    cn = cnOf(it),
                    raw = it.raw,
                    partstat = partstatOf(it),
                    role = roleOf(it),
                )
            }

            ParsedEvent(
                title = first("SUMMARY")?.let { ContentLines.unescapeText(it.value) }?.takeIf { it.isNotBlank() },
                startMillis = start.millis,
                endMillis = end,
                allDay = start.allDay,
                location = first("LOCATION")?.let { ContentLines.unescapeText(it.value) }?.takeIf { it.isNotBlank() },
                organizer = organizerLine?.let(::organizerOf),
                attendeeCount = attendees.size,
                recurs = event.any { it.name == "RRULE" },
                rrule = first("RRULE")?.value?.trim()?.takeIf { it.isNotBlank() },
                description = first("DESCRIPTION")?.let { ContentLines.unescapeText(it.value) }?.takeIf { it.isNotBlank() },
                method = method,
                status = first("STATUS")?.value?.trim()?.uppercase()?.takeIf { it.isNotBlank() },
                uid = uidLine?.value?.trim()?.takeIf { it.isNotBlank() },
                sequence = seqLine?.value?.trim()?.toIntOrNull() ?: 0,
                organizerEmail = organizerLine?.let { emailOf(it.value) }?.takeIf { it.isNotBlank() },
                organizerCn = organizerLine?.let(::cnOf),
                rawUid = uidLine?.raw,
                rawDtStart = startLine.raw,
                rawDtEnd = endLine?.raw,
                rawSequence = seqLine?.raw,
                attendees = attendees,
            )
        } catch (t: Throwable) {
            null
        }
    }

    // ---- Dates -------------------------------------------------------------------------------

    private data class Dated(val millis: Long, val allDay: Boolean)

    private val DATE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    /**
     * Convert a DTSTART/DTEND value to epoch millis. Handles UTC (`…Z`), zoned (`TZID=`),
     * all-day (`VALUE=DATE` / bare yyyymmdd → midnight in the system zone) and floating
     * (no zone → system local time). Returns null on anything it can't read.
     */
    private fun parseDate(line: ContentLine): Dated? {
        val v = line.value.trim()
        if (v.isEmpty()) return null
        val dateOnly = line.param("VALUE").equals("DATE", true) || (v.length == 8 && !v.contains('T'))
        return try {
            if (dateOnly) {
                val date = LocalDate.parse(v, DateTimeFormatter.BASIC_ISO_DATE)
                val millis = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                Dated(millis, allDay = true)
            } else {
                val utc = v.endsWith("Z")
                val core = if (utc) v.dropLast(1) else v
                val ldt = LocalDateTime.parse(core, DATE_TIME)
                val tzid = line.param("TZID")
                val zone = when {
                    utc -> ZoneOffset.UTC
                    tzid != null -> runCatching { ZoneId.of(tzid) }.getOrNull()
                        // An invitation forwarded out of Exchange carries a Windows zone name that
                        // ZoneId cannot read; without this the card falls through to the device zone
                        // and quietly shows the wrong hour to anyone not in the organiser's.
                        ?: WindowsTimeZones.zoneFor(tzid)
                        ?: ZoneId.systemDefault()
                    else -> ZoneId.systemDefault()
                }
                Dated(ldt.atZone(zone).toInstant().toEpochMilli(), allDay = false)
            }
        } catch (t: Throwable) {
            null
        }
    }

    private val DURATION =
        Regex("^([+-]?)P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$")

    /** Parse an iCalendar DURATION (e.g. PT1H30M, P1D, P1W) to milliseconds. */
    private fun parseDuration(value: String): Long? {
        val m = DURATION.find(value.trim().uppercase()) ?: return null
        val (sign, w, d, h, min, s) = m.destructured
        fun n(x: String) = x.toLongOrNull() ?: 0L
        val seconds = n(w) * 7 * 24 * 3600 + n(d) * 24 * 3600 + n(h) * 3600 + n(min) * 60 + n(s)
        if (seconds == 0L) return null
        val ms = seconds * 1000
        return if (sign == "-") -ms else ms
    }

    // ---- Text --------------------------------------------------------------------------------

    private fun organizerOf(line: ContentLine): String? {
        line.param("CN")?.takeIf { it.isNotBlank() }?.let { return it }
        return emailOf(line.value).takeIf { it.isNotBlank() }
    }

    /** A CAL-ADDRESS value reduced to its e-mail (drops a leading `mailto:`). */
    private fun emailOf(value: String): String =
        value.trim().replaceFirst(Regex("(?i)^mailto:"), "").trim()

    private fun cnOf(line: ContentLine): String? = line.param("CN")?.takeIf { it.isNotBlank() }

    private fun partstatOf(line: ContentLine): String =
        line.param("PARTSTAT")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: DEFAULT_PARTSTAT

    private fun roleOf(line: ContentLine): String =
        line.param("ROLE")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ROLE

    // ---- REPLY (iTIP) generation ------------------------------------------------------------

    private val UTC_STAMP =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    /**
     * Build a minimal, valid iTIP REPLY (RFC 5546) VCALENDAR for [event]. The reply echoes the
     * invite's UID, ORGANIZER, DTSTART, SEQUENCE and SUMMARY verbatim where possible (safest for
     * time-zone correctness) and carries the replying [attendeeEmail] with the chosen [partstat]
     * (ACCEPTED / DECLINED / TENTATIVE). [nowMillis] supplies DTSTAMP as UTC; it is passed in so
     * this stays pure and testable. Output uses CRLF line endings and RFC 5545 75-octet folding.
     */
    fun buildReply(
        event: ParsedEvent,
        attendeeEmail: String,
        attendeeCn: String?,
        partstat: String,
        nowMillis: Long,
    ): String {
        val lines = ArrayList<String>()
        lines += "BEGIN:VCALENDAR"
        lines += "VERSION:2.0"
        lines += "PRODID:-//Gridlink Mail//EN"
        lines += "METHOD:REPLY"
        lines += "BEGIN:VEVENT"
        when {
            event.rawUid != null -> lines += event.rawUid
            event.uid != null -> lines += "UID:${event.uid}"
        }
        lines += "DTSTAMP:${UTC_STAMP.format(Instant.ofEpochMilli(nowMillis))}"
        organizerLine(event)?.let { lines += it }
        event.rawDtStart?.let { lines += it }
        lines += event.rawSequence ?: "SEQUENCE:${event.sequence}"
        lines += attendeeLine(attendeeEmail, attendeeCn, partstat)
        event.title?.let { lines += "SUMMARY:${escapeText(it)}" }
        lines += "END:VEVENT"
        lines += "END:VCALENDAR"
        return lines.joinToString("\r\n") { fold(it) } + "\r\n"
    }

    // ---- Writing a new event ------------------------------------------------------------------

    private val UTC_DATE_TIME =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    private val DATE_ONLY = DateTimeFormatter.BASIC_ISO_DATE

    /**
     * Build a complete VCALENDAR holding one new VEVENT, ready to PUT to a CalDAV collection.
     *
     * This lives beside [buildReply] because both need [fold] and [escapeText], and a second copy of
     * RFC 5545 line folding is a bug waiting to be fixed in only one of them.
     *
     * ## 🔴 Timed events are written in UTC, not in [zone]
     * The obvious alternative is `DTSTART;TZID=America/New_York:20260806T090000`, and it is a trap:
     * RFC 5545 §3.6.5 requires a matching VTIMEZONE component in the same VCALENDAR whenever a TZID
     * is used, with the full daylight-saving rules spelled out. Servers are entitled to reject an
     * object that names a zone it was not given, and writing a VTIMEZONE by hand is how an app ends
     * up shipping stale transition rules. A `Z` stamp needs none of that and is unambiguous. What it
     * costs is real but small: the event is pinned to an instant, so it does not follow the user to
     * a new zone the way "9am wherever I am" would. For an appointment created on the device, at a
     * place, on a date, an instant is the correct meaning anyway.
     *
     * ## 🔴 ...except a REPEATING timed event in a zone with daylight saving
     * An RRULE expands in the zone its DTSTART is spelled in. Spelled in UTC, a weekly 10:00 in New
     * York is 10:00 only until the clocks change, then 9:00 or 11:00 for the other half of the year,
     * on the server and on every device reading it. So a series in such a zone is written as
     * `DTSTART;TZID=<zone>` with the VTIMEZONE §3.6.5 demands, generated from java.time's own rules
     * by [vtimezone] rather than typed out by hand. A fixed-offset zone has nothing to drift
     * against and keeps the UTC spelling.
     *
     * ## 🔴 DTEND on an all-day event is EXCLUSIVE
     * A one-day event on the 6th is `DTSTART;VALUE=DATE:20260806` / `DTEND;VALUE=DATE:20260807`.
     * Writing the 6th in both makes a zero-length event, which readers disagree about: some drop it,
     * some show it, and [ICalendarStream] would coerce the span to a day and quietly disagree with
     * whatever the server's own web UI decided. The `+1` is the format, not an off-by-one.
     *
     * ## ⚠️ No ORGANIZER, deliberately
     * An event with an ORGANIZER and no ATTENDEEs is still a scheduling object as far as CalDAV
     * scheduling (RFC 6638) is concerned, and a server that implements it may act on the PUT:
     * allocate a schedule tag, or mail somebody. This writes a plain calendar entry, which is what
     * the form collects. Attendees, and the invitations that come with them, are their own feature.
     *
     * @param uid the event's stable identity; also what names the `.ics` on the server.
     * @param nowMillis supplies DTSTAMP, passed in so this stays pure and testable.
     */
    // A VEVENT's fields are what they are: every parameter below is one iCalendar property, and
    // bundling them into a holder would only move the same list somewhere else while putting a
    // second shape between the form and the wire.
    @Suppress("LongParameterList", "LongMethod")
    fun buildEvent(
        uid: String,
        summary: String,
        start: LocalDateTime,
        end: LocalDateTime?,
        allDay: Boolean,
        zone: ZoneId,
        location: String?,
        description: String?,
        nowMillis: Long,
        /** A single CATEGORIES value, or null for none. */
        category: String? = null,
        /**
         * Reminder offsets in minutes before the start; each becomes a DISPLAY VALARM with a
         * relative TRIGGER. 0 means "at the time of the event" (`TRIGGER:PT0S`).
         */
        reminders: List<Int> = emptyList(),
        /**
         * An RRULE value, verbatim, or null for a one-off. Passed through rather than re-derived:
         * an invitation's rule is the organiser's own line (see [ParsedEvent.rrule]), and
         * re-generating one from a parsed shape could only ever say less than it did.
         *
         * 🔴 On an ALL-DAY event, a rule whose UNTIL carries a time is not written. RFC 5545
         * §3.3.10 wants UNTIL to be a date when DTSTART is one, and servers are entitled to refuse
         * the mismatch. A rule with no UNTIL, or a date one, says the same thing either way.
         */
        rrule: String? = null,
        organizerEmail: String? = null,
        organizerCn: String? = null,
        attendees: List<Attendee> = emptyList(),
    ): String {
        val lines = ArrayList<String>()
        lines += "BEGIN:VCALENDAR"
        lines += "VERSION:2.0"
        val repeatRule = safeRrule(rrule)?.takeUnless { allDay && TIMED_UNTIL.containsMatchIn(it) }
        val seriesZone = seriesZoneFor(repeatRule.takeUnless { allDay }, zone)
        lines += "PRODID:-//Gridlink Mail//EN"
        seriesZone?.let { lines += vtimezone(it, start) }
        // No METHOD. A METHOD makes this an iTIP message rather than a calendar object, and the two
        // are not interchangeable: a stored event carrying METHOD:REQUEST is an invitation sitting
        // in a calendar, which is the thing that makes clients offer to accept your own appointment.
        lines += "BEGIN:VEVENT"
        lines += "UID:$uid"
        lines += "DTSTAMP:${UTC_STAMP.format(Instant.ofEpochMilli(nowMillis))}"
        if (allDay) {
            val from = start.toLocalDate()
            // An end before or on the start day would produce a zero or negative span, so the
            // minimum written is the next day: one whole day, which is what the form means by an
            // all-day event with no end.
            val until = (end?.toLocalDate() ?: from).let { if (it > from) it else from.plusDays(1) }
            lines += "DTSTART;VALUE=DATE:${DATE_ONLY.format(from)}"
            lines += "DTEND;VALUE=DATE:${DATE_ONLY.format(until)}"
        } else {
            val spell = { at: LocalDateTime -> timeValue(at, zone, seriesZone) }
            lines += "DTSTART${spell(start)}"
            // Only when it is genuinely after the start. A DTEND at or before DTSTART is invalid
            // per RFC 5545 §3.8.2.2, and omitting it makes the event a point in time, which every
            // reader handles, rather than an interval every reader has to guess about.
            end?.takeIf { it.isAfter(start) }?.let {
                lines += "DTEND${spell(it)}"
            }
        }
        repeatRule?.let { lines += "RRULE:$it" }
        lines += "SUMMARY:${escapeText(summary)}"
        location?.takeIf { it.isNotBlank() }?.let { lines += "LOCATION:${escapeText(it)}" }
        description?.takeIf { it.isNotBlank() }?.let { lines += "DESCRIPTION:${escapeText(it)}" }
        category?.takeIf { it.isNotBlank() }?.let { lines += "CATEGORIES:${escapeText(it)}" }
        val cleanOrganizer = sanitizeSingleLine(organizerEmail)
        val validAttendees = sanitizeAttendees(attendees)
        if (cleanOrganizer != null) {
            lines += buildOrganizerProperty(cleanOrganizer, organizerCn)
        }
        validAttendees.forEach { guest ->
            lines += buildAttendeeProperty(
                email = guest.email,
                cn = guest.cn,
                partstat = guest.partstat,
                role = guest.role,
            )
        }
        lines += "SEQUENCE:0"
        // ACTION and TRIGGER are both REQUIRED in a VALARM (RFC 5545 §3.6.6), and DISPLAY alarms
        // additionally require a DESCRIPTION. A relative TRIGGER with no RELATED parameter is
        // relative to DTSTART, which is exactly what "n minutes before" means.
        reminders.distinct().sorted().forEach { minutes ->
            lines += "BEGIN:VALARM"
            lines += "ACTION:DISPLAY"
            lines += "DESCRIPTION:${escapeText(summary)}"
            lines += "TRIGGER:${if (minutes == 0) "PT0S" else "-PT${minutes}M"}"
            lines += "END:VALARM"
        }
        lines += "END:VEVENT"
        lines += "END:VCALENDAR"
        return lines.joinToString("\r\n") { fold(it) } + "\r\n"
    }

    /**
     * The zone a series is spelled in, or null to spell it in UTC: only a repeating event, in a zone
     * that changes its clocks, has anything to drift against. See [buildEvent].
     */
    private fun seriesZoneFor(repeatRule: String?, zone: ZoneId): ZoneId? =
        zone.takeIf { repeatRule != null && !it.rules.isFixedOffset }

    /** A DTSTART/DTEND value with its parameters: a wall time in [seriesZone], else a UTC instant. */
    private fun timeValue(at: LocalDateTime, zone: ZoneId, seriesZone: ZoneId?): String =
        if (seriesZone != null) {
            ";TZID=${seriesZone.id}:${DATE_TIME.format(at)}"
        } else {
            ":${UTC_DATE_TIME.format(at.atZone(zone))}"
        }

    /** An UNTIL that names a time of day, which an all-day event may not carry. See [buildEvent]. */
    private val TIMED_UNTIL = Regex("UNTIL=\\d{8}T", RegexOption.IGNORE_CASE)

    /** How many years of clock changes [vtimezone] spells out after a series starts. */
    private const val VTIMEZONE_YEARS = 30L

    private const val SECONDS_PER_HOUR = 3600
    private const val SECONDS_PER_MINUTE = 60

    /**
     * A VTIMEZONE for [zone], covering a series that starts at [from].
     *
     * Every transition is listed as an explicit date (DTSTART plus RDATEs, one sub-component per
     * kind of change) instead of being re-expressed as a yearly RRULE: translating java.time's
     * "Sunday on or after the 8th" rules into RRULE parts is a second place for a zone to be got
     * wrong, while a list of the instants java.time itself computes cannot disagree with it. It
     * starts at the change in force when the series begins and runs [VTIMEZONE_YEARS] beyond it;
     * readers that know the zone by name (most of them) use their own copy of the rules anyway.
     */
    internal fun vtimezone(zone: ZoneId, from: LocalDateTime): List<String> {
        val rules = zone.rules
        val begin = from.atZone(zone).toInstant()
        val until = from.plusYears(VTIMEZONE_YEARS).atZone(zone).toInstant()
        val changes = generateSequence(rules.previousTransition(begin.plusSeconds(1))) {
            rules.nextTransition(it.instant)
        }.takeWhile { !it.instant.isAfter(until) }.toList()
        val lines = mutableListOf("BEGIN:VTIMEZONE", "TZID:${zone.id}")
        if (changes.isEmpty()) {
            val offset = offsetText(rules.getOffset(begin))
            lines += listOf(
                "BEGIN:STANDARD", "DTSTART:19700101T000000",
                "TZOFFSETFROM:$offset", "TZOFFSETTO:$offset", "END:STANDARD",
            )
        }
        changes.groupBy { Triple(rules.isDaylightSavings(it.instant), it.offsetBefore, it.offsetAfter) }
            .forEach { (key, group) ->
                val kind = if (key.first) "DAYLIGHT" else "STANDARD"
                lines += "BEGIN:$kind"
                lines += "DTSTART:${DATE_TIME.format(group.first().dateTimeBefore)}"
                lines += "TZOFFSETFROM:${offsetText(key.second)}"
                lines += "TZOFFSETTO:${offsetText(key.third)}"
                if (group.size > 1) {
                    lines += "RDATE:" + group.drop(1).joinToString(",") { DATE_TIME.format(it.dateTimeBefore) }
                }
                lines += "END:$kind"
            }
        lines += "END:VTIMEZONE"
        return lines
    }

    /** A UTC offset as RFC 5545 §3.3.14 spells it: `-0500`, or `+053000` when seconds matter. */
    private fun offsetText(offset: ZoneOffset): String {
        val total = offset.totalSeconds
        val sign = if (total < 0) "-" else "+"
        val abs = kotlin.math.abs(total)
        val hours = abs / SECONDS_PER_HOUR
        val minutes = abs % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
        val hhmm = String.format(Locale.ROOT, "%02d%02d", hours, minutes)
        val ss = abs % SECONDS_PER_MINUTE
        return sign + hhmm + if (ss != 0) String.format(Locale.ROOT, "%02d", ss) else ""
    }

    /**
     * An RRULE value fit to write, or null to write none.
     *
     * 🔴 This value came off a stranger's e-mail and is about to be uploaded to the user's own
     * calendar server, so it is **refused rather than repaired**. A CR or LF in it would let the
     * sender of an invitation write properties of their choosing into a file on the server, which is
     * the same fault the read-receipt path refuses for the same reason. A rule that does not start
     * with FREQ= is not one RFC 5545 §3.3.10 describes, and a silently-dropped rule beats an
     * invented one: the meeting still lands, it just lands once, which is visible.
     *
     * Deliberately NOT a full grammar check. Everything past FREQ= is the organiser's business; the job here is to stop the value
     * doing something a value cannot do, not to referee it.
     */
    private fun safeRrule(rrule: String?): String? {
        val value = rrule?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.any { it == '\r' || it == '\n' }) return null
        if (!value.uppercase().startsWith("FREQ=")) return null
        return value
    }

    // ---- Editing a stored event ---------------------------------------------------------------

    /**
     * Physical lines grouped into logical ones: a leading space or tab continues the line above.
     *
     * Grouping is what makes a removal safe. A property another client folded across three lines is
     * one entry here, so dropping it takes its continuations with it instead of leaving them glued
     * to whatever line came before.
     */
    private fun logicalLines(raw: String): List<MutableList<String>> {
        val logicals = ArrayList<MutableList<String>>()
        for (line in raw.split("\r\n", "\r", "\n")) {
            if ((line.startsWith(" ") || line.startsWith("\t")) && logicals.isNotEmpty()) {
                logicals.last().add(line)
            } else {
                logicals.add(mutableListOf(line))
            }
        }
        return logicals
    }

    /** The logical line as one string: continuations appended with their leading space dropped. */
    private fun unfolded(logical: List<String>): String =
        logical.first() + logical.drop(1).joinToString("") { it.drop(1) }

    private fun nameOf(logical: List<String>): String {
        val first = logical.first()
        val cut = first.indexOfFirst { it == ':' || it == ';' }
        if (cut < 0) return ""
        return first.substring(0, cut).trim().uppercase()
    }

    /**
     * The index of the colon that separates name-plus-parameters from value, or -1.
     *
     * The quote guard is for parameters like `TZID="A:B"`, whose colon is not the separator.
     */
    private fun valueColon(text: String): Int {
        var inQuote = false
        for (i in text.indices) {
            when (text[i]) {
                '"' -> inQuote = !inQuote
                ':' -> if (!inQuote) return i
            }
        }
        return -1
    }

    private fun valueOf(logical: List<String>): String {
        val text = unfolded(logical)
        val cut = valueColon(text)
        return if (cut < 0) "" else text.substring(cut + 1)
    }

    /** Everything between the property name and its value colon, `;TZID=…` included, or "". */
    private fun paramsOf(logical: List<String>): String {
        val text = unfolded(logical)
        val end = valueColon(text)
        if (end < 0) return ""
        val start = text.indexOfFirst { it == ':' || it == ';' }
        if (start < 0 || start >= end) return ""
        return text.substring(start, end)
    }

    private fun componentOf(logical: List<String>): String = valueOf(logical).trim().uppercase()

    /**
     * How a stored DTSTART spells its value, so a rewrite can spell it the same way.
     *
     * 🔴 This exists for repeating events. [buildEvent] writes UTC and that is right for a one-off,
     * but a series scheduled as `DTSTART;TZID=America/New_York:20260812T090000` means "9am wherever
     * New York is that week". Rewrite it as an instant and every occurrence on the far side of a
     * daylight-saving change moves by an hour, silently, months after the edit.
     */
    private enum class TimeKind { DATE, UTC, ZONED, FLOATING }

    private class TimeSpelling(val params: String, val kind: TimeKind)

    private fun spellingOf(logical: List<String>?): TimeSpelling? {
        val line = logical ?: return null
        val params = paramsOf(line)
        val upper = params.uppercase()
        val v = valueOf(line).trim()
        val kind = when {
            "VALUE=DATE" in upper && "VALUE=DATE-TIME" !in upper -> TimeKind.DATE
            v.length == 8 && 'T' !in v -> TimeKind.DATE
            v.endsWith("Z") -> TimeKind.UTC
            "TZID=" in upper -> TimeKind.ZONED
            else -> TimeKind.FLOATING
        }
        return TimeSpelling(params, kind)
    }

    /**
     * DTSTART (and DTEND, when there is one) for a rewritten event.
     *
     * With [keep] null the times are written in [buildEvent]'s spellings, UTC instants or
     * `VALUE=DATE` with an exclusive end. With a [keep] carrying a TZID or a floating value the
     * stored parameters ride through verbatim and [start]/[end] are written as wall times, which
     * means the caller MUST have expressed them in that zone. DTEND borrows DTSTART's parameters:
     * a file whose two ends name different zones is legal and vanishingly rare, and one zone for
     * one event is the reading every other part of this app already takes.
     */
    private fun timeLines(
        keep: TimeSpelling?,
        allDay: Boolean,
        start: LocalDateTime,
        end: LocalDateTime?,
        zone: ZoneId,
    ): List<String> {
        if (allDay) {
            val from = start.toLocalDate()
            // buildEvent's exclusive-end rule, verbatim; see its doc for why the minimum written
            // span is one whole day.
            val until = (end?.toLocalDate() ?: from).let { if (it > from) it else from.plusDays(1) }
            return listOf(
                "DTSTART;VALUE=DATE:${DATE_ONLY.format(from)}",
                "DTEND;VALUE=DATE:${DATE_ONLY.format(until)}",
            )
        }
        val wall = keep?.takeIf { it.kind == TimeKind.ZONED || it.kind == TimeKind.FLOATING }
        val params = if (wall?.kind == TimeKind.ZONED) wall.params else ""
        return buildList {
            if (wall != null) {
                add("DTSTART$params:${DATE_TIME.format(start)}")
                end?.takeIf { it.isAfter(start) }?.let {
                    add("DTEND$params:${DATE_TIME.format(it)}")
                }
            } else {
                add("DTSTART:${UTC_DATE_TIME.format(start.atZone(zone))}")
                end?.takeIf { it.isAfter(start) }?.let {
                    add("DTEND:${UTC_DATE_TIME.format(it.atZone(zone))}")
                }
            }
        }
    }

    /**
     * DTSTART and DTEND for a one-off that is becoming a series: wall times in [zone].
     *
     * 🔴 A one-off is stored as a UTC instant, which is exact for a single event and wrong for a
     * repeating one: 9am every Monday, anchored to 14:00Z, is 10am from the next clock change on.
     * [buildEvent] spells a new series in its zone for that reason, and an event that becomes one
     * by an edit has to end up the same. [times] are used only when the edit [moved] them;
     * otherwise the stored instants are converted, so a missing DTEND stays missing.
     */
    private fun seriesTimeLines(
        logicals: List<List<String>>,
        target: Vevent,
        zone: ZoneId,
        times: Pair<LocalDateTime, LocalDateTime?>,
        moved: Boolean,
    ): List<String> {
        fun stored(name: String): LocalDateTime? = propertyIn(logicals, target, name)?.let { line ->
            runCatching {
                LocalDateTime.parse(valueOf(line).trim().removeSuffix("Z"), DATE_TIME)
                    .atZone(ZoneOffset.UTC).withZoneSameInstant(zone).toLocalDateTime()
            }.getOrNull()
        }
        val start = if (moved) times.first else stored("DTSTART") ?: times.first
        val end = if (moved) times.second else stored("DTEND")
        return listOfNotNull(
            "DTSTART${timeValue(start, zone, zone)}",
            end?.takeIf { it.isAfter(start) }?.let { "DTEND${timeValue(it, zone, zone)}" },
        )
    }

    /** Whether the file already defines [zone], so a second VTIMEZONE is not written beside it. */
    private fun namesZone(logicals: List<List<String>>, zone: ZoneId): Boolean =
        logicals.any { nameOf(it) == "TZID" && valueOf(it).trim() == zone.id }

    /**
     * RECURRENCE-ID for the instance that started at [instance], spelled the way the series spells
     * its own DTSTART. The property names WHICH occurrence an override replaces, so it has to say
     * the same moment the rule generated, in the same terms, or the override attaches to nothing
     * and the day shows twice.
     */
    private fun recurrenceIdLine(
        keep: TimeSpelling?,
        instance: LocalDateTime,
        zone: ZoneId,
    ): String = when (keep?.kind) {
        TimeKind.DATE -> "RECURRENCE-ID;VALUE=DATE:${DATE_ONLY.format(instance.toLocalDate())}"
        TimeKind.ZONED -> "RECURRENCE-ID${keep.params}:${DATE_TIME.format(instance)}"
        TimeKind.FLOATING -> "RECURRENCE-ID:${DATE_TIME.format(instance)}"
        else -> "RECURRENCE-ID:${UTC_DATE_TIME.format(instance.atZone(zone))}"
    }

    /** A VEVENT's bounds inside a file's logical lines, plus the SEQUENCE it carried. */
    private class Vevent(val begin: Int, val end: Int, val sequence: Int)

    /**
     * Find one VEVENT by identity.
     *
     * [recurrenceId] null means the master: the VEVENT with this UID and NO RECURRENCE-ID. An
     * override is a different appointment wearing the same UID, and rewriting it under the master's
     * identity would reschedule the wrong day. A non-null [recurrenceId] means exactly the opposite,
     * the override that replaces that day, and then the master is the one that must not be touched.
     *
     * A RECURRENCE-ID is compared at day granularity, in [zone], which is how [ICalendarStream]
     * reads it and how the cache keys its rows. Two overrides on the same day would need
     * RANGE handling this app does not model, and there is nothing sensible to pick between them.
     */
    private fun locate(
        logicals: List<List<String>>,
        uid: String,
        recurrenceId: LocalDate?,
        zone: ZoneId,
    ): Vevent? {
        var begin = -1
        var seenUid = ""
        var seenRecurrence: LocalDate? = null
        var isOverride = false
        var depth = 0
        var sequence = 0
        for ((i, logical) in logicals.withIndex()) {
            val name = nameOf(logical)
            when {
                name == "BEGIN" && componentOf(logical) == "VEVENT" -> {
                    begin = i; seenUid = ""; seenRecurrence = null
                    isOverride = false; depth = 0; sequence = 0
                }
                begin < 0 -> Unit
                name == "END" && componentOf(logical) == "VEVENT" -> {
                    val matches = seenUid == uid.trim() && when (recurrenceId) {
                        null -> !isOverride
                        else -> seenRecurrence == recurrenceId
                    }
                    if (matches) return Vevent(begin, i, sequence)
                    begin = -1
                }
                name == "BEGIN" -> depth++
                name == "END" -> depth--
                depth > 0 -> Unit
                name == "UID" -> seenUid = valueOf(logical).trim()
                name == "RECURRENCE-ID" -> {
                    isOverride = true
                    seenRecurrence = dayOf(logical, zone)
                }
                name == "SEQUENCE" -> sequence = valueOf(logical).trim().toIntOrNull() ?: 0
            }
        }
        return null
    }

    /** A date-or-date-time property read down to the day it lands on in [zone]. */
    private fun dayOf(logical: List<String>, zone: ZoneId): LocalDate? {
        val v = valueOf(logical).trim()
        if (v.isEmpty()) return null
        val dateOnly = "VALUE=DATE" in paramsOf(logical).uppercase() || (v.length == 8 && 'T' !in v)
        return try {
            when {
                dateOnly -> LocalDate.parse(v, DATE_ONLY)
                v.endsWith("Z") -> LocalDateTime.parse(v.dropLast(1), DATE_TIME)
                    .atZone(ZoneOffset.UTC).withZoneSameInstant(zone).toLocalDate()
                else -> LocalDateTime.parse(v, DATE_TIME).toLocalDate()
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** The logical line for one property at the event's own level, or null. */
    private fun propertyIn(
        logicals: List<List<String>>,
        event: Vevent,
        name: String,
    ): List<String>? {
        var depth = 0
        for (i in (event.begin + 1) until event.end) {
            val logical = logicals[i]
            when (nameOf(logical)) {
                "BEGIN" -> depth++
                "END" -> depth--
                name -> if (depth == 0) return logical
            }
        }
        return null
    }

    /**
     * The target's inner physical lines with [remove] dropped, ready to be re-emitted.
     *
     * Properties are dropped at the event's own level ONLY. A VALARM's DESCRIPTION is the alarm's
     * text, not the event's notes, so lines inside a kept nested component always ride through;
     * [dropAlarms] removes those components whole, because a reminder set is edited as a whole.
     */
    private fun bodyLines(
        logicals: List<List<String>>,
        event: Vevent,
        remove: Set<String>,
        dropAlarms: Boolean,
    ): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var droppingAlarm = 0
        for (i in (event.begin + 1) until event.end) {
            val logical = logicals[i]
            val name = nameOf(logical)
            if (droppingAlarm > 0) {
                when (name) {
                    "BEGIN" -> droppingAlarm++
                    "END" -> droppingAlarm--
                }
                continue
            }
            when {
                name == "BEGIN" -> {
                    if (depth == 0 && componentOf(logical) == "VALARM" && dropAlarms) {
                        droppingAlarm = 1
                    } else {
                        depth++
                        out.addAll(logical)
                    }
                }
                name == "END" -> { depth--; out.addAll(logical) }
                depth > 0 -> out.addAll(logical)
                name in remove -> Unit
                else -> out.addAll(logical)
            }
        }
        return out
    }

    /** The property names a touched field group replaces, and so has to remove first. */
    private fun removedNames(touched: Set<EventField>): Set<String> = buildSet {
        if (EventField.TITLE in touched) add("SUMMARY")
        if (EventField.TIME in touched) {
            add("DTSTART"); add("DTEND"); add("DURATION"); add("SEQUENCE")
        }
        if (EventField.LOCATION in touched) add("LOCATION")
        if (EventField.NOTES in touched) add("DESCRIPTION")
        if (EventField.CATEGORY in touched) add("CATEGORIES")
        if (EventField.RECURRENCE in touched) add("RRULE")
    }

    /** The lines a touched field group writes back, minus the times (see [timeLines]). */
    /**
     * The RRULE line [patchEvent] writes when [EventField.RECURRENCE] is touched. Only a master
     * carries a rule; an override handed one would become a second series. A blank rule writes
     * nothing, which (with RRULE in the removed set) turns the series into a single event.
     */
    private fun ruleLines(touched: Set<EventField>, recurrenceId: LocalDate?, rrule: String?): List<String> {
        if (EventField.RECURRENCE !in touched || recurrenceId != null) return emptyList()
        return listOfNotNull(rrule?.trim()?.removePrefix("RRULE:")?.takeIf { it.isNotBlank() }?.let { "RRULE:$it" })
    }

    private fun fieldLines(
        touched: Set<EventField>,
        summary: String,
        location: String?,
        description: String?,
        category: String?,
        reminders: List<Int>,
    ): List<String> = buildList {
        if (EventField.TITLE in touched) add("SUMMARY:${escapeText(summary)}")
        if (EventField.LOCATION in touched) {
            location?.takeIf { it.isNotBlank() }?.let { add("LOCATION:${escapeText(it)}") }
        }
        if (EventField.NOTES in touched) {
            description?.takeIf { it.isNotBlank() }?.let { add("DESCRIPTION:${escapeText(it)}") }
        }
        if (EventField.CATEGORY in touched) {
            category?.takeIf { it.isNotBlank() }?.let { add("CATEGORIES:${escapeText(it)}") }
        }
        if (EventField.REMINDERS in touched) addAll(alarmLines(summary, reminders))
    }

    /**
     * DISPLAY VALARMs for [reminders]. ACTION and TRIGGER are both REQUIRED in a VALARM
     * (RFC 5545 §3.6.6) and a DISPLAY alarm additionally requires a DESCRIPTION; a relative TRIGGER
     * with no RELATED parameter is relative to DTSTART, which is what "n minutes before" means.
     */
    private fun alarmLines(summary: String, reminders: List<Int>): List<String> = buildList {
        reminders.distinct().sorted().forEach { minutes ->
            add("BEGIN:VALARM")
            add("ACTION:DISPLAY")
            add("DESCRIPTION:${escapeText(summary)}")
            add("TRIGGER:${if (minutes == 0) "PT0S" else "-PT${minutes}M"}")
            add("END:VALARM")
        }
    }

    /**
     * Rewrite the touched fields of ONE event inside a stored `.ics` file, leaving every other
     * byte alone.
     *
     * `VCardWrite.patch`'s idiom, ported: physical lines are grouped into logical lines (a leading
     * space or tab continues the previous one, so a removed property takes its folded
     * continuations along), the target VEVENT's touched property lines are dropped, and the
     * replacements are inserted before its END. Everything outside the target — VCALENDAR
     * properties, VTIMEZONEs, other VEVENTs in the same file, and every property this app does not
     * model — rides through verbatim.
     *
     * ## Which VEVENT
     * With [recurrenceId] null, the one whose UID equals [uid] and which carries no RECURRENCE-ID:
     * an override is a different appointment wearing the same UID, and rewriting it under the
     * master's identity would reschedule the wrong day. With a [recurrenceId] it is the exact
     * opposite, the override that already replaces that day, and then the master is what must not
     * be touched. Returns null when no such VEVENT exists, which the caller must treat as "cannot
     * edit", never as "nothing to do".
     *
     * ## What each touched field rewrites
     * [EventField.TIME] replaces DTSTART and DTEND together, drops a DURATION (a kept DURATION
     * would quietly disagree with the new DTEND), and bumps SEQUENCE (RFC 5546's signal that the
     * schedule itself changed). [EventField.REMINDERS] replaces ALL VALARM blocks; a reminder set
     * is edited as a whole. [EventField.CATEGORY] rewrites the whole CATEGORIES line, so extra
     * comma-separated values beyond the first are a documented loss on a category edit. A blank
     * value for a touched optional field writes no line, which is how iCalendar spells "cleared".
     *
     * @param summary the event's CURRENT title (touched or not): a rebuilt VALARM needs it for the
     *   DESCRIPTION a DISPLAY alarm is required to carry.
     * @param recurrenceId which day's override to patch, or null for the master.
     * @param keepTimeSpelling write the new times the way the target already spells its own, rather
     *   than in [buildEvent]'s UTC. 🔴 Required for anything that repeats: a series stored as
     *   `TZID=America/New_York` means "9am in New York", and rewriting it as an instant shifts
     *   every occurrence past the next daylight-saving change by an hour. It also obliges the
     *   caller: [start] and [end] must then be wall times in the TARGET's zone, not the viewer's.
     */
    // One flat pass over the file's lines; the branches are the fields an edit can touch.
    @Suppress("CyclomaticComplexMethod", "LongParameterList", "LongMethod")
    fun patchEvent(
        raw: String,
        uid: String,
        touched: Set<EventField>,
        summary: String,
        start: LocalDateTime,
        end: LocalDateTime?,
        allDay: Boolean,
        zone: ZoneId,
        location: String?,
        description: String?,
        category: String?,
        reminders: List<Int>,
        recurrenceId: LocalDate? = null,
        keepTimeSpelling: Boolean = false,
        /** The new RRULE value (no `RRULE:` prefix) when [EventField.RECURRENCE] is touched. */
        rrule: String? = null,
        organizerEmail: String? = null,
        organizerCn: String? = null,
        attendees: List<Attendee> = emptyList(),
    ): String? {
        if (touched.isEmpty() && attendees.isEmpty()) return raw
        val terminator = if ("\r\n" in raw) "\r\n" else "\n"

        val logicals = logicalLines(raw)
        val target = locate(logicals, uid, recurrenceId, zone) ?: return null
        val stored = spellingOf(propertyIn(logicals, target, "DTSTART"))
        val keep = if (keepTimeSpelling) stored else null
        val rule = ruleLines(touched, recurrenceId, rrule)
        val startsSeries = !allDay && rule.isNotEmpty() && propertyIn(logicals, target, "RRULE") == null
        val newSeriesZone = zone.takeIf { startsSeries && needsZone(stored, touched, it) }
        val existingAttendees = attendeesIn(logicals, target)
        val rewriteAttendees = EventField.ATTENDEES in touched ||
            attendees.isNotEmpty() ||
            (EventField.TIME in touched && existingAttendees.isNotEmpty())
        val attendeeLines = if (rewriteAttendees) {
            patchedAttendeeLines(
                logicals = logicals,
                target = target,
                existing = existingAttendees,
                incoming = if (EventField.ATTENDEES in touched || attendees.isNotEmpty()) {
                    sanitizeAttendees(attendees)
                } else {
                    existingAttendees
                },
                timeChanged = EventField.TIME in touched,
                organizerEmail = sanitizeSingleLine(organizerEmail),
                organizerCn = organizerCn,
            )
        } else {
            emptyList()
        }

        val replacements = buildList {
            addAll(
                fieldLines(touched, summary, location, description, category, reminders),
            )
            addAll(rule)
            if (newSeriesZone != null) {
                addAll(seriesTimeLines(logicals, target, newSeriesZone, start to end, EventField.TIME in touched))
            } else if (EventField.TIME in touched) {
                addAll(timeLines(keep, allDay, start, end, zone))
            }
            addAll(attendeeLines)
            if (EventField.TIME in touched) add("SEQUENCE:${target.sequence + 1}")
        }
        val removed = buildSet {
            addAll(removedNames(touched))
            if (newSeriesZone != null) {
                add("DTSTART")
                add("DTEND")
            }
            if (rewriteAttendees) {
                add("ATTENDEE")
                if (EventField.ATTENDEES in touched && attendees.isEmpty()) add("ORGANIZER")
            }
        }

        val out = ArrayList<String>()
        for (i in logicals.indices) {
            if (i == target.begin) {
                if (newSeriesZone != null && !namesZone(logicals, newSeriesZone)) {
                    out.addAll(vtimezone(newSeriesZone, start))
                }
                out.addAll(logicals[i])
                out.addAll(
                    bodyLines(
                        logicals = logicals,
                        event = target,
                        remove = removed,
                        dropAlarms = EventField.REMINDERS in touched,
                    ),
                )
                // Before the event's END, so a replacement lands inside the event it belongs to.
                replacements.forEach { out.addAll(fold(it).split("\r\n")) }
                continue
            }
            if (i > target.begin && i < target.end) continue
            out.addAll(logicals[i])
        }
        return out.joinToString(terminator)
    }

    /** Whether an event [stored] this way has to be written in [zone] before it can repeat by the clock. */
    private fun needsZone(stored: TimeSpelling?, touched: Set<EventField>, zone: ZoneId): Boolean =
        !zone.rules.isFixedOffset &&
            (stored?.kind == TimeKind.UTC || EventField.TIME in touched && stored?.kind == TimeKind.DATE)

    /**
     * Split ONE occurrence out of a repeating event: a new VEVENT carrying the master's UID and a
     * RECURRENCE-ID naming the day it replaces, inserted into the same `.ics` file.
     *
     * This is what "this event" means on a series, and it is an addition rather than a rewrite. The
     * master keeps its RRULE and every other occurrence, and readers (this app's expander included)
     * suppress the master's copy of the overridden day in favour of the override.
     *
     * ## Everything untouched is inherited by copy
     * The override starts as the master's body verbatim, minus the properties that belong to the
     * rule (RRULE, RDATE, EXDATE) and minus its schedule (DTSTART, DTEND, DURATION, SEQUENCE). So an
     * ORGANIZER, the ATTENDEEs, an X- property, the alarms when reminders were not touched: all
     * still there, on the day that was moved. The alternative, building a fresh minimal VEVENT,
     * would quietly strip an event of everything this app does not model the moment one instance
     * was renamed.
     *
     * Returns null when the file holds no master for [uid], which the caller must treat as "cannot
     * edit". Nothing is written to a file that already carries an override for this day: patch that
     * override instead ([patchEvent] with a `recurrenceId`), or the day ends up described twice.
     *
     * @param instanceStart the occurrence's ORIGINAL start (midnight for an all-day series), a wall
     *   time in the series' own zone. This is the identity the RECURRENCE-ID states, so it must be
     *   the moment the rule generated, not the moment the user has just moved it to.
     * @param start the occurrence's edited start, likewise a wall time in the series' own zone.
     */
    fun detachOccurrence(
        raw: String,
        uid: String,
        instanceStart: LocalDateTime,
        touched: Set<EventField>,
        summary: String,
        start: LocalDateTime,
        end: LocalDateTime?,
        allDay: Boolean,
        zone: ZoneId,
        location: String?,
        description: String?,
        category: String?,
        reminders: List<Int>,
    ): String? {
        val terminator = if ("\r\n" in raw) "\r\n" else "\n"
        val logicals = logicalLines(raw)
        val master = locate(logicals, uid, recurrenceId = null, zone = zone) ?: return null
        val keep = spellingOf(propertyIn(logicals, master, "DTSTART"))

        // Inherited verbatim, so these lines are already folded and must not be folded again.
        val inherited = bodyLines(
            logicals = logicals,
            event = master,
            remove = removedNames(touched) + RULE_AND_SCHEDULE,
            dropAlarms = EventField.REMINDERS in touched,
        )
        val written = buildList {
            add(recurrenceIdLine(keep, instanceStart, zone))
            addAll(timeLines(keep, allDay, start, end, zone))
            // A brand-new component starts its revision count at zero. Bumping the master's would
            // claim the series had changed, which is the one thing this edit did not do.
            add("SEQUENCE:0")
            addAll(fieldLines(touched, summary, location, description, category, reminders))
        }

        val out = ArrayList<String>()
        for (i in logicals.indices) {
            out.addAll(logicals[i])
            // After the master's END, so the override is a sibling component rather than a nested
            // one, and so the master still reads as the first VEVENT in the file.
            if (i == master.end) {
                out += "BEGIN:VEVENT"
                out += inherited
                written.forEach { out.addAll(fold(it).split("\r\n")) }
                out += "END:VEVENT"
            }
        }
        return out.joinToString(terminator)
    }

    /**
     * Remove ONE occurrence from a repeating event: an EXDATE on the master naming the day, and any
     * override already detached for that day dropped from the file.
     *
     * This is what "delete this event only" means on a series. The EXDATE is spelled the way the
     * master spells its DTSTART (the rule [detachOccurrence] follows for RECURRENCE-ID), or a reader
     * comparing it against the generated instance would never match it and the day would still
     * show. The master's SEQUENCE is bumped, because the set of occurrences changed.
     *
     * Returns null when the file holds no master for [uid], which the caller must treat as "cannot
     * edit".
     *
     * @param instanceStart the occurrence's ORIGINAL start (midnight for an all-day series), a wall
     *   time in the series' own zone.
     */
    fun excludeOccurrence(
        raw: String,
        uid: String,
        instanceStart: LocalDateTime,
        zone: ZoneId,
    ): String? {
        val terminator = if ("\r\n" in raw) "\r\n" else "\n"
        val logicals = logicalLines(raw)
        val master = locate(logicals, uid, recurrenceId = null, zone = zone) ?: return null
        val override = locate(logicals, uid, recurrenceId = instanceStart.toLocalDate(), zone = zone)
        val keep = spellingOf(propertyIn(logicals, master, "DTSTART"))
        val exdate = "EXDATE" + recurrenceIdLine(keep, instanceStart, zone).removePrefix("RECURRENCE-ID")

        val out = ArrayList<String>()
        for (i in logicals.indices) {
            if (override != null && i in override.begin..override.end) continue
            if (i == master.begin) {
                out.addAll(logicals[i])
                out.addAll(bodyLines(logicals, master, remove = setOf("SEQUENCE"), dropAlarms = false))
                out += exdate
                out += "SEQUENCE:${master.sequence + 1}"
                continue
            }
            if (i > master.begin && i < master.end) continue
            out.addAll(logicals[i])
        }
        return out.joinToString(terminator)
    }

    /** What an override must NOT inherit: the master's rule, and the master's own schedule. */
    private val RULE_AND_SCHEDULE = setOf(
        "RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "DTSTART", "DTEND", "DURATION", "SEQUENCE",
    )

    /**
     * Update one attendee's `PARTSTAT` inside a stored `.ics` (or append the `ATTENDEE` line if
     * missing when applying an incoming `METHOD:REPLY`).
     */
    fun patchAttendeePartstat(
        raw: String,
        uid: String?,
        attendeeEmail: String,
        attendeeCn: String?,
        partstat: String,
    ): String? {
        val cleanEmail = sanitizeSingleLine(attendeeEmail) ?: return null
        val status = sanitizeSingleLine(partstat)?.uppercase() ?: return null
        val terminator = if ("\r\n" in raw) "\r\n" else "\n"
        val logicals = logicalLines(raw)
        val target = locateForPartstat(logicals, uid) ?: return null

        var matched = false
        var depth = 0
        val updatedInner = ArrayList<String>()
        for (i in (target.begin + 1) until target.end) {
            val logical = logicals[i]
            val name = nameOf(logical)
            when {
                name == "BEGIN" -> {
                    depth++
                    updatedInner.addAll(logical)
                }
                name == "END" -> {
                    depth--
                    updatedInner.addAll(logical)
                }
                depth == 0 && name == "ATTENDEE" -> {
                    val parsed = ContentLines.parse(unfolded(logical))
                    val lineEmail = parsed?.let { emailOf(it.value) }.orEmpty()
                    if (lineEmail.equals(cleanEmail, ignoreCase = true)) {
                        matched = true
                        val cn = parsed?.let(::cnOf) ?: attendeeCn
                        val role = parsed?.let(::roleOf) ?: DEFAULT_ROLE
                        val rewritten = buildAttendeeProperty(cleanEmail, cn, status, role)
                        updatedInner.addAll(fold(rewritten).split("\r\n"))
                    } else {
                        updatedInner.addAll(logical)
                    }
                }
                else -> updatedInner.addAll(logical)
            }
        }
        if (!matched) {
            val appended = buildAttendeeProperty(cleanEmail, attendeeCn, status, DEFAULT_ROLE)
            updatedInner.addAll(fold(appended).split("\r\n"))
        }

        val out = ArrayList<String>()
        for (i in logicals.indices) {
            when {
                i == target.begin -> {
                    out.addAll(logicals[i])
                    out.addAll(updatedInner)
                }
                i > target.begin && i < target.end -> Unit
                else -> out.addAll(logicals[i])
            }
        }
        return out.joinToString(terminator)
    }

    /**
     * Wrap or rewrite a stored VEVENT `.ics` into an iTIP `METHOD:REQUEST` VCALENDAR (RFC 5546).
     */
    fun buildInviteRequest(rawEventIcs: String): String =
        rewriteCalendarForItip(rawEventIcs, method = "REQUEST", cancelEvents = false)

    /**
     * Wrap or rewrite a stored VEVENT `.ics` into an iTIP `METHOD:CANCEL` VCALENDAR (RFC 5546)
     * with `STATUS:CANCELLED` and bumped `SEQUENCE`.
     */
    fun buildInviteCancel(rawEventIcs: String): String =
        rewriteCalendarForItip(rawEventIcs, method = "CANCEL", cancelEvents = true)

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun rewriteCalendarForItip(
        rawEventIcs: String,
        method: String,
        cancelEvents: Boolean,
    ): String {
        val logicals = logicalLines(rawEventIcs.trimEnd('\r', '\n'))
        val out = ArrayList<String>()
        var componentDepth = 0
        var methodEmitted = false
        var inVevent = false
        var veventSubDepth = 0
        var currentSeq = 0

        for (logical in logicals) {
            val name = nameOf(logical)
            val comp = if (name == "BEGIN" || name == "END") componentOf(logical) else ""
            when {
                name == "BEGIN" && comp == "VCALENDAR" -> {
                    componentDepth = 1
                    out.addAll(logical)
                }
                name == "END" && comp == "VCALENDAR" -> {
                    if (!methodEmitted) {
                        out += "METHOD:$method"
                        methodEmitted = true
                    }
                    componentDepth = 0
                    out.addAll(logical)
                }
                componentDepth == 1 && name == "METHOD" -> {
                    if (!methodEmitted) {
                        out += "METHOD:$method"
                        methodEmitted = true
                    }
                }
                componentDepth == 1 && name == "BEGIN" -> {
                    if (!methodEmitted) {
                        out += "METHOD:$method"
                        methodEmitted = true
                    }
                    componentDepth++
                    if (comp == "VEVENT") {
                        inVevent = true
                        veventSubDepth = 0
                        currentSeq = 0
                    }
                    out.addAll(logical)
                }
                inVevent && name == "BEGIN" -> {
                    veventSubDepth++
                    out.addAll(logical)
                }
                inVevent && name == "END" && veventSubDepth > 0 -> {
                    veventSubDepth--
                    out.addAll(logical)
                }
                inVevent && veventSubDepth == 0 && name == "END" && comp == "VEVENT" -> {
                    if (cancelEvents) {
                        out += "STATUS:CANCELLED"
                        out += "SEQUENCE:${currentSeq + 1}"
                    }
                    inVevent = false
                    componentDepth--
                    out.addAll(logical)
                }
                inVevent && veventSubDepth == 0 && cancelEvents && name == "SEQUENCE" -> {
                    currentSeq = valueOf(logical).trim().toIntOrNull() ?: 0
                }
                inVevent && veventSubDepth == 0 && cancelEvents && name == "STATUS" -> Unit
                name == "BEGIN" -> {
                    componentDepth++
                    out.addAll(logical)
                }
                name == "END" -> {
                    componentDepth--
                    out.addAll(logical)
                }
                else -> out.addAll(logical)
            }
        }
        return out.joinToString("\r\n") + "\r\n"
    }

    private fun locateForPartstat(logicals: List<List<String>>, uid: String?): Vevent? {
        if (!uid.isNullOrBlank()) {
            locate(logicals, uid, recurrenceId = null, zone = ZoneOffset.UTC)?.let { return it }
        }
        var begin = -1
        var depth = 0
        var seq = 0
        for ((i, logical) in logicals.withIndex()) {
            val name = nameOf(logical)
            when {
                name == "BEGIN" && componentOf(logical) == "VEVENT" && begin < 0 -> {
                    begin = i
                    depth = 0
                    seq = 0
                }
                begin < 0 -> Unit
                name == "END" && componentOf(logical) == "VEVENT" && depth == 0 ->
                    return Vevent(begin, i, seq)
                name == "BEGIN" -> depth++
                name == "END" -> depth--
                depth == 0 && name == "SEQUENCE" -> seq = valueOf(logical).trim().toIntOrNull() ?: 0
            }
        }
        return null
    }

    private fun attendeesIn(logicals: List<List<String>>, event: Vevent): List<Attendee> {
        val list = ArrayList<Attendee>()
        var depth = 0
        for (i in (event.begin + 1) until event.end) {
            val logical = logicals[i]
            when (nameOf(logical)) {
                "BEGIN" -> depth++
                "END" -> depth--
                "ATTENDEE" -> if (depth == 0) {
                    val parsed = ContentLines.parse(unfolded(logical))
                    val mail = parsed?.let { emailOf(it.value) }.orEmpty()
                    if (mail.isNotEmpty()) {
                        list += Attendee(
                            email = mail,
                            cn = parsed?.let(::cnOf),
                            raw = unfolded(logical),
                            partstat = parsed?.let(::partstatOf) ?: DEFAULT_PARTSTAT,
                            role = parsed?.let(::roleOf) ?: DEFAULT_ROLE,
                        )
                    }
                }
            }
        }
        return list
    }

    private fun patchedAttendeeLines(
        logicals: List<List<String>>,
        target: Vevent,
        existing: List<Attendee>,
        incoming: List<Attendee>,
        timeChanged: Boolean,
        organizerEmail: String?,
        organizerCn: String?,
    ): List<String> = buildList {
        if (incoming.isEmpty()) return@buildList
        val hasOrganizer = propertyIn(logicals, target, "ORGANIZER") != null
        if (!hasOrganizer && organizerEmail != null) {
            add(buildOrganizerProperty(organizerEmail, organizerCn))
        }
        val priorByEmail = existing.associateBy { it.email.lowercase() }
        for (guest in incoming) {
            val prior = priorByEmail[guest.email.lowercase()]
            val status = when {
                timeChanged -> DEFAULT_PARTSTAT
                prior != null -> prior.partstat
                else -> guest.partstat.ifBlank { DEFAULT_PARTSTAT }
            }
            val role = prior?.role ?: guest.role.ifBlank { DEFAULT_ROLE }
            val cn = guest.cn?.takeIf { it.isNotBlank() } ?: prior?.cn
            add(buildAttendeeProperty(guest.email, cn, status, role))
        }
    }

    private fun sanitizeAttendees(attendees: List<Attendee>): List<Attendee> =
        attendees.mapNotNull { guest ->
            val cleanEmail = sanitizeSingleLine(guest.email) ?: return@mapNotNull null
            guest.copy(
                email = cleanEmail,
                cn = sanitizeSingleLine(guest.cn),
                partstat = sanitizeSingleLine(guest.partstat)?.uppercase() ?: DEFAULT_PARTSTAT,
                role = sanitizeSingleLine(guest.role)?.uppercase() ?: DEFAULT_ROLE,
            )
        }.distinctBy { it.email.lowercase() }

    private fun sanitizeSingleLine(text: String?): String? =
        text?.replace("\r", "")?.replace("\n", "")?.trim()?.takeIf { it.isNotEmpty() }

    private fun buildOrganizerProperty(email: String, cn: String?): String {
        val cnParam = sanitizeSingleLine(cn)?.let { ";CN=${quoteParam(it)}" }.orEmpty()
        return "ORGANIZER$cnParam:mailto:$email"
    }

    private fun buildAttendeeProperty(
        email: String,
        cn: String?,
        partstat: String,
        role: String,
    ): String {
        val cleanRole = sanitizeSingleLine(role)?.uppercase() ?: DEFAULT_ROLE
        val cleanStatus = sanitizeSingleLine(partstat)?.uppercase() ?: DEFAULT_PARTSTAT
        val cnParam = sanitizeSingleLine(cn)?.let { ";CN=${quoteParam(it)}" }.orEmpty()
        return "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=$cleanRole;PARTSTAT=$cleanStatus;RSVP=TRUE$cnParam:mailto:$email"
    }

    private fun organizerLine(event: ParsedEvent): String? {
        val email = event.organizerEmail?.takeIf { it.isNotBlank() } ?: return null
        val cn = event.organizerCn?.let { ";CN=${quoteParam(it)}" } ?: ""
        return "ORGANIZER$cn:mailto:$email"
    }

    private fun attendeeLine(email: String, cn: String?, partstat: String): String {
        val cnParam = cn?.takeIf { it.isNotBlank() }?.let { ";CN=${quoteParam(it)}" } ?: ""
        return "ATTENDEE;PARTSTAT=$partstat$cnParam:mailto:$email"
    }

    /** Quote a parameter value if it contains a character that requires it (RFC 5545 §3.2). */
    private fun quoteParam(value: String): String {
        val v = value.replace("\"", "")
        return if (v.any { it == ',' || it == ';' || it == ':' }) "\"$v\"" else v
    }

    /** Escape an iCalendar TEXT value: backslash, newline, comma and semicolon. */
    private fun escapeText(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace(";", "\\;")
        .replace(",", "\\,")

    /** Fold a content line to <=75 octets per RFC 5545, continuations indented with a space. */
    private fun fold(line: String): String {
        if (line.toByteArray(Charsets.UTF_8).size <= 75) return line
        val out = StringBuilder()
        var lineBytes = 0
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            val chars = Character.charCount(cp)
            val piece = line.substring(i, i + chars)
            val b = piece.toByteArray(Charsets.UTF_8).size
            if (lineBytes + b > 75) {
                out.append("\r\n ")
                lineBytes = 1 // the leading space counts toward the octet budget
            }
            out.append(piece)
            lineBytes += b
            i += chars
        }
        return out.toString()
    }
}
