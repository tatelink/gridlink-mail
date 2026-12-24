package app.gridlink.core.data.calendar

import app.gridlink.core.data.text.ContentLine
import app.gridlink.core.data.text.ContentLines

/**
 * RFC 5545 / RFC 5546 attendee authoring, `PARTSTAT` patching, and iTIP `METHOD:REQUEST` /
 * `METHOD:CANCEL` rewriting helpers backing [ICalendar].
 */
internal object ICalendarInvites {

    const val DEFAULT_PARTSTAT = "NEEDS-ACTION"
    const val DEFAULT_ROLE = "REQ-PARTICIPANT"
    private const val MAX_FOLD_OCTETS = 75

    fun partstatOf(line: ContentLine): String =
        line.param("PARTSTAT")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: DEFAULT_PARTSTAT

    fun roleOf(line: ContentLine): String =
        line.param("ROLE")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ROLE

    fun initialAttendeeLines(
        organizerEmail: String?,
        organizerCn: String?,
        attendees: List<Attendee>,
    ): List<String> = buildList {
        val cleanOrganizer = sanitizeSingleLine(organizerEmail)
        if (cleanOrganizer != null) {
            add(buildOrganizerProperty(cleanOrganizer, organizerCn))
        }
        sanitizeAttendees(attendees).forEach { guest ->
            add(buildAttendeeProperty(guest.email, guest.cn, guest.partstat, guest.role))
        }
    }

    fun patchEventAttendees(
        logicals: List<List<String>>,
        eventBegin: Int,
        eventEnd: Int,
        touched: Set<EventField>,
        organizerEmail: String?,
        organizerCn: String?,
        attendees: List<Attendee>,
    ): Pair<Boolean, List<String>> {
        val existing = attendeesIn(logicals, eventBegin, eventEnd)
        val shouldRewrite = EventField.ATTENDEES in touched ||
            attendees.isNotEmpty() ||
            (EventField.TIME in touched && existing.isNotEmpty())
        if (!shouldRewrite) return false to emptyList()
        val incoming = if (EventField.ATTENDEES in touched || attendees.isNotEmpty()) {
            sanitizeAttendees(attendees)
        } else {
            existing
        }
        if (incoming.isEmpty()) return true to emptyList()
        val hasOrganizer = hasTopLevelProperty(logicals, eventBegin, eventEnd, "ORGANIZER")
        val lines = buildPatchedLines(
            hasOrganizer = hasOrganizer,
            existing = existing,
            incoming = incoming,
            timeChanged = EventField.TIME in touched,
            organizerEmail = sanitizeSingleLine(organizerEmail),
            organizerCn = organizerCn,
        )
        return true to lines
    }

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
        val span = findTargetVevent(logicals, uid) ?: return null
        val updatedBody = rewriteAttendeeStatusInBody(logicals, span, cleanEmail, attendeeCn, status)
        return replaceVeventBody(logicals, span, updatedBody).joinToString(terminator)
    }

    fun buildInviteRequest(rawEventIcs: String): String =
        rewriteCalendarForItip(rawEventIcs, method = "REQUEST", cancelEvents = false)

    fun buildInviteCancel(rawEventIcs: String): String =
        rewriteCalendarForItip(rawEventIcs, method = "CANCEL", cancelEvents = true)

    private data class VeventSpan(
        val begin: Int,
        val end: Int,
        val uid: String,
        val hasRecurrenceId: Boolean,
    )

    private fun rewriteAttendeeStatusInBody(
        logicals: List<List<String>>,
        span: VeventSpan,
        cleanEmail: String,
        attendeeCn: String?,
        status: String,
    ): List<String> {
        var matched = false
        var depth = 0
        val out = ArrayList<String>()
        for (i in (span.begin + 1) until span.end) {
            val logical = logicals[i]
            val name = nameOf(logical)
            if (name == "BEGIN") {
                depth++
                out.addAll(logical)
            } else if (name == "END") {
                depth--
                out.addAll(logical)
            } else if (depth == 0 && name == "ATTENDEE") {
                val rewritten = tryRewriteAttendee(logical, cleanEmail, attendeeCn, status)
                if (rewritten != null) {
                    matched = true
                    out.addAll(rewritten)
                } else {
                    out.addAll(logical)
                }
            } else {
                out.addAll(logical)
            }
        }
        if (!matched) {
            out.addAll(fold(buildAttendeeProperty(cleanEmail, attendeeCn, status, DEFAULT_ROLE)).split("\r\n"))
        }
        return out
    }

    private fun tryRewriteAttendee(
        logical: List<String>,
        targetEmail: String,
        fallbackCn: String?,
        status: String,
    ): List<String>? {
        val parsed = ContentLines.parse(unfolded(logical)) ?: return null
        if (!emailOf(parsed.value).equals(targetEmail, ignoreCase = true)) return null
        val cn = parsed.param("CN")?.takeIf { it.isNotBlank() } ?: fallbackCn
        val role = roleOf(parsed)
        return fold(buildAttendeeProperty(targetEmail, cn, status, role)).split("\r\n")
    }

    private fun replaceVeventBody(
        logicals: List<List<String>>,
        span: VeventSpan,
        updatedBody: List<String>,
    ): List<String> {
        val out = ArrayList<String>()
        for (i in logicals.indices) {
            if (i == span.begin) {
                out.addAll(logicals[i])
                out.addAll(updatedBody)
            } else if (i !in (span.begin + 1) until span.end) {
                out.addAll(logicals[i])
            }
        }
        return out
    }

    private fun findTargetVevent(logicals: List<List<String>>, uid: String?): VeventSpan? {
        val spans = scanVevents(logicals)
        val wantedUid = uid?.trim()?.takeIf { it.isNotEmpty() }
        if (wantedUid != null) {
            spans.firstOrNull { it.uid == wantedUid && !it.hasRecurrenceId }?.let { return it }
            spans.firstOrNull { it.uid == wantedUid }?.let { return it }
        }
        return spans.firstOrNull()
    }

    private fun scanVevents(logicals: List<List<String>>): List<VeventSpan> {
        val spans = ArrayList<VeventSpan>()
        var begin = -1
        var depth = 0
        var seenUid = ""
        var hasRecurrenceId = false
        for ((index, logical) in logicals.withIndex()) {
            val name = nameOf(logical)
            val comp = if (name == "BEGIN" || name == "END") valueOf(logical).trim().uppercase() else ""
            if (begin < 0) {
                if (name == "BEGIN" && comp == "VEVENT") {
                    begin = index
                    depth = 0
                    seenUid = ""
                    hasRecurrenceId = false
                }
            } else if (name == "END" && comp == "VEVENT" && depth == 0) {
                spans += VeventSpan(begin, index, seenUid, hasRecurrenceId)
                begin = -1
            } else {
                depth += depthDelta(name)
                if (depth == 0 && name == "UID") seenUid = valueOf(logical).trim()
                if (depth == 0 && name == "RECURRENCE-ID") hasRecurrenceId = true
            }
        }
        return spans
    }

    private fun depthDelta(name: String): Int = when (name) {
        "BEGIN" -> 1
        "END" -> -1
        else -> 0
    }

    private fun rewriteCalendarForItip(
        rawEventIcs: String,
        method: String,
        cancelEvents: Boolean,
    ): String {
        val withMethod = ensureCalendarMethod(logicalLines(rawEventIcs.trimEnd('\r', '\n')), method)
        val finalLogicals = if (cancelEvents) cancelAllVevents(withMethod) else withMethod
        return finalLogicals.flatten().joinToString("\r\n") + "\r\n"
    }

    private fun ensureCalendarMethod(
        logicals: List<List<String>>,
        method: String,
    ): List<List<String>> {
        val out = ArrayList<List<String>>(logicals.size + 1)
        var depth = 0
        var emitted = false
        for (logical in logicals) {
            val name = nameOf(logical)
            val comp = if (name == "BEGIN" || name == "END") valueOf(logical).trim().uppercase() else ""
            if (depth == 1 && name == "METHOD") {
                if (!emitted) {
                    out += listOf("METHOD:$method")
                    emitted = true
                }
                continue
            }
            val closesCalendar = name == "END" && comp == "VCALENDAR"
            val beforeChildOrEnd = name == "BEGIN" || closesCalendar
            if (depth == 1 && !emitted && beforeChildOrEnd) {
                out += listOf("METHOD:$method")
                emitted = true
            }
            depth += depthDelta(name)
            out += logical
        }
        return out
    }

    private fun cancelAllVevents(logicals: List<List<String>>): List<List<String>> {
        val spans = scanVevents(logicals).associateBy { it.begin }
        val out = ArrayList<List<String>>(logicals.size + 2)
        var i = 0
        while (i < logicals.size) {
            val span = spans[i]
            if (span == null) {
                out += logicals[i]
                i++
            } else {
                out += cancelSingleVevent(logicals.subList(span.begin, span.end + 1))
                i = span.end + 1
            }
        }
        return out
    }

    private fun cancelSingleVevent(veventLogicals: List<List<String>>): List<List<String>> {
        val out = ArrayList<List<String>>(veventLogicals.size + 2)
        var depth = 0
        var seq = 0
        out += veventLogicals.first()
        for (idx in 1 until veventLogicals.lastIndex) {
            val logical = veventLogicals[idx]
            val name = nameOf(logical)
            depth += depthDelta(name)
            if (depth == 0 && name == "SEQUENCE") {
                seq = valueOf(logical).trim().toIntOrNull() ?: 0
            } else if (depth != 0 || name != "STATUS") {
                out += logical
            }
        }
        out += listOf("STATUS:CANCELLED")
        out += listOf("SEQUENCE:${seq + 1}")
        out += veventLogicals.last()
        return out
    }

    private fun attendeesIn(
        logicals: List<List<String>>,
        eventBegin: Int,
        eventEnd: Int,
    ): List<Attendee> {
        val list = ArrayList<Attendee>()
        var depth = 0
        for (i in (eventBegin + 1) until eventEnd) {
            val logical = logicals[i]
            val name = nameOf(logical)
            depth += depthDelta(name)
            if (depth != 0 || name != "ATTENDEE") continue
            parseAttendeeLogical(logical)?.let(list::add)
        }
        return list
    }

    private fun parseAttendeeLogical(logical: List<String>): Attendee? {
        val rawLine = unfolded(logical)
        val parsed = ContentLines.parse(rawLine) ?: return null
        val mail = emailOf(parsed.value).takeIf { it.isNotEmpty() } ?: return null
        return Attendee(
            email = mail,
            cn = parsed.param("CN")?.takeIf { it.isNotBlank() },
            raw = rawLine,
            partstat = partstatOf(parsed),
            role = roleOf(parsed),
        )
    }

    private fun hasTopLevelProperty(
        logicals: List<List<String>>,
        eventBegin: Int,
        eventEnd: Int,
        targetName: String,
    ): Boolean {
        var depth = 0
        for (i in (eventBegin + 1) until eventEnd) {
            val name = nameOf(logicals[i])
            depth += depthDelta(name)
            if (depth == 0 && name == targetName) return true
        }
        return false
    }

    private fun buildPatchedLines(
        hasOrganizer: Boolean,
        existing: List<Attendee>,
        incoming: List<Attendee>,
        timeChanged: Boolean,
        organizerEmail: String?,
        organizerCn: String?,
    ): List<String> = buildList {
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

    private fun emailOf(value: String): String =
        value.trim().replaceFirst(Regex("(?i)^mailto:"), "").trim()

    private fun quoteParam(value: String): String {
        val clean = value.replace("\"", "")
        return if (clean.any { it == ',' || it == ';' || it == ':' }) "\"$clean\"" else clean
    }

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

    private fun unfolded(logical: List<String>): String =
        logical.first() + logical.drop(1).joinToString("") { it.drop(1) }

    private fun nameOf(logical: List<String>): String {
        val first = logical.first()
        val cut = first.indexOfFirst { it == ':' || it == ';' }
        return if (cut < 0) "" else first.substring(0, cut).trim().uppercase()
    }

    private fun valueOf(logical: List<String>): String {
        val text = unfolded(logical)
        var inQuote = false
        for (i in text.indices) {
            when (text[i]) {
                '"' -> inQuote = !inQuote
                ':' -> if (!inQuote) return text.substring(i + 1)
            }
        }
        return ""
    }

    private fun fold(line: String): String {
        if (line.toByteArray(Charsets.UTF_8).size <= MAX_FOLD_OCTETS) return line
        val out = StringBuilder()
        var lineBytes = 0
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            val chars = Character.charCount(cp)
            val piece = line.substring(i, i + chars)
            val bytes = piece.toByteArray(Charsets.UTF_8).size
            if (lineBytes + bytes > MAX_FOLD_OCTETS) {
                out.append("\r\n ")
                lineBytes = 1
            }
            out.append(piece)
            lineBytes += bytes
            i += chars
        }
        return out.toString()
    }
}
