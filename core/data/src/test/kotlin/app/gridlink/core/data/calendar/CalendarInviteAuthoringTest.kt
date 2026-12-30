package app.gridlink.core.data.calendar

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Unit tests for calendar invite authoring, attendee status tracking, iTIP REQUEST/CANCEL
 * generation, and JSCalendar participant round-tripping (GitHub #53).
 */
class CalendarInviteAuthoringTest {

    private val zone: ZoneId = ZoneId.of("America/New_York")
    private val nowMillis: Long = Instant.parse("2026-12-24T09:00:00Z").toEpochMilli()
    private val day: LocalDate = LocalDate.of(2026, 12, 24)
    private val nineAm: LocalDateTime = LocalDateTime.of(day, LocalTime.of(9, 0))
    private val tenAm: LocalDateTime = LocalDateTime.of(day, LocalTime.of(10, 0))

    @Test
    fun `parses ATTENDEE PARTSTAT, ROLE and CN in ICalendar and ICalendarStream`() {
        val rawIcs = listOf(
            "BEGIN:VCALENDAR",
            "VERSION:2.0",
            "METHOD:REQUEST",
            "BEGIN:VEVENT",
            "UID:invite-53",
            "SUMMARY:Product Design Sync",
            "DTSTART:20261224T140000Z",
            "DTEND:20261224T150000Z",
            "ORGANIZER;CN=Tate Gridlink:mailto:tate@gridlink.me",
            "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED;CN=Avery Chen:mailto:avery@gridlink.me",
            "ATTENDEE;ROLE=OPT-PARTICIPANT;PARTSTAT=TENTATIVE;CN=\"Loxwell, Dara\":mailto:dara@mailbox.org",
            "ATTENDEE:mailto:waiting@example.com",
            "END:VEVENT",
            "END:VCALENDAR",
        ).joinToString("\r\n")

        val parsedInvite = ICalendar.parse(rawIcs)!!
        assertEquals("tate@gridlink.me", parsedInvite.organizerEmail)
        assertEquals("Tate Gridlink", parsedInvite.organizerCn)
        assertEquals(3, parsedInvite.attendees.size)
        assertEquals("ACCEPTED", parsedInvite.attendees[0].partstat)
        assertEquals("REQ-PARTICIPANT", parsedInvite.attendees[0].role)
        assertEquals("Avery Chen", parsedInvite.attendees[0].cn)
        assertEquals("TENTATIVE", parsedInvite.attendees[1].partstat)
        assertEquals("OPT-PARTICIPANT", parsedInvite.attendees[1].role)
        assertEquals("Loxwell, Dara", parsedInvite.attendees[1].cn)
        assertEquals("NEEDS-ACTION", parsedInvite.attendees[2].partstat)
        assertEquals("REQ-PARTICIPANT", parsedInvite.attendees[2].role)

        val streamEvent = ICalendarStream.parse(rawIcs, zone).single()
        assertEquals("tate@gridlink.me", streamEvent.organizerEmail)
        assertEquals("Tate Gridlink", streamEvent.organizerCn)
        assertEquals(listOf("ACCEPTED", "TENTATIVE", "NEEDS-ACTION"), streamEvent.attendees.map { it.partstat })

        val occurrence = ICalendarStream.occurrences(listOf(streamEvent), day..day, zone).single()
        assertEquals("Tate Gridlink", occurrence.organizerCn)
        assertEquals(3, occurrence.attendees.size)
    }

    @Test
    fun `parses RFC 8984 participants and owner roles in JsCalendar`() {
        val jsRaw = """
            {
              "@type": "Event",
              "id": "ev-53",
              "uid": "js-53",
              "title": "Q1 Architecture Review",
              "start": "2026-12-25T14:00:00",
              "duration": "PT1H",
              "timeZone": "America/New_York",
              "participants": {
                "org": {
                  "@type": "Participant",
                  "name": "Avery Chen",
                  "email": "avery@gridlink.me",
                  "roles": { "owner": true }
                },
                "p1": {
                  "@type": "Participant",
                  "name": "Jules Marchetti",
                  "sendTo": { "imip": "mailto:jules@gridlink.me" },
                  "participationStatus": "accepted",
                  "roles": { "attendee": true }
                },
                "p2": {
                  "@type": "Participant",
                  "name": "Andre Maciel",
                  "email": "andre.maciel@mailbox.org",
                  "participationStatus": "tentative",
                  "roles": { "optional": true }
                },
                "p3": {
                  "@type": "Participant",
                  "email": "declined@example.com",
                  "participationStatus": "declined",
                  "roles": { "attendee": true }
                }
              }
            }
        """.trimIndent()

        val jsParsed = JsCalendar.parse(jsRaw, zone).single()
        assertEquals("avery@gridlink.me", jsParsed.organizerEmail)
        assertEquals("Avery Chen", jsParsed.organizerCn)
        assertEquals(3, jsParsed.attendees.size)
        assertEquals("jules@gridlink.me", jsParsed.attendees[0].email)
        assertEquals("ACCEPTED", jsParsed.attendees[0].partstat)
        assertEquals("andre.maciel@mailbox.org", jsParsed.attendees[1].email)
        assertEquals("TENTATIVE", jsParsed.attendees[1].partstat)
        assertEquals("OPT-PARTICIPANT", jsParsed.attendees[1].role)
        assertEquals("DECLINED", jsParsed.attendees[2].partstat)
    }

    @Test
    fun `buildEvent and patchEvent write ORGANIZER and ATTENDEEs and preserve PARTSTAT on text edits`() {
        val guests = listOf(
            Attendee(email = "avery@gridlink.me", cn = "Avery Chen", partstat = "ACCEPTED"),
            Attendee(email = "jules@gridlink.me", cn = "Jules Marchetti", partstat = "TENTATIVE"),
        )
        val created = ICalendar.buildEvent(
            uid = "sync-53",
            summary = "Product Design Sync",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            location = "Studio B",
            description = "Initial agenda",
            nowMillis = nowMillis,
            organizerEmail = "tate@gridlink.me",
            organizerCn = "Tate",
            attendees = guests,
        )
        assertFalse("Stored event must not carry METHOD", "METHOD:" in created)
        val initialParsed = ICalendarStream.parse(created, zone).single()
        assertEquals("tate@gridlink.me", initialParsed.organizerEmail)
        assertEquals("Tate", initialParsed.organizerCn)
        assertEquals(listOf("ACCEPTED", "TENTATIVE"), initialParsed.attendees.map { it.partstat })

        val renamed = ICalendar.patchEvent(
            raw = created,
            uid = "sync-53",
            touched = setOf(EventField.TITLE, EventField.NOTES),
            summary = "Product Design Sync (Updated)",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            location = "Studio B",
            description = "Updated agenda",
            category = null,
            reminders = emptyList(),
        )
        assertNotNull(renamed)
        val afterRename = ICalendar.parse(renamed)!!
        assertEquals("Product Design Sync (Updated)", afterRename.title)
        assertEquals(0, afterRename.sequence)
        assertEquals(listOf("ACCEPTED", "TENTATIVE"), afterRename.attendees.map { it.partstat })
    }

    /** GitHub #53: a guest's calendar may ignore an update whose number has not moved. */
    @Test
    fun `a new place is a new revision and keeps the answers`() {
        val created = ICalendar.buildEvent(
            uid = "place-53",
            summary = "Product Design Sync",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            location = "Studio B",
            description = null,
            nowMillis = nowMillis,
            organizerEmail = "tate@gridlink.me",
            organizerCn = "Tate",
            attendees = listOf(Attendee(email = "avery@gridlink.me", cn = "Avery Chen", partstat = "ACCEPTED")),
        )
        val written = ICalendar.patchEvent(
            raw = created,
            uid = "place-53",
            touched = setOf(EventField.LOCATION),
            summary = "Product Design Sync",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            location = "Studio C",
            description = null,
            category = null,
            reminders = emptyList(),
        )!!
        assertEquals("one revision number, not two", 1, "SEQUENCE:".toRegex().findAll(written).count())
        val moved = ICalendar.parse(written)!!
        assertEquals(1, moved.sequence)
        assertEquals(listOf("ACCEPTED"), moved.attendees.map { it.partstat })
    }

    @Test
    fun `patchEvent adds guests and resets PARTSTAT with bumped SEQUENCE when TIME changes`() {
        val guests = listOf(
            Attendee(email = "avery@gridlink.me", cn = "Avery Chen", partstat = "ACCEPTED"),
            Attendee(email = "jules@gridlink.me", cn = "Jules Marchetti", partstat = "TENTATIVE"),
        )
        val created = ICalendar.buildEvent(
            uid = "sync-time-53",
            summary = "Product Design Sync",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            location = "Studio B",
            description = null,
            nowMillis = nowMillis,
            organizerEmail = "tate@gridlink.me",
            organizerCn = "Tate",
            attendees = guests,
        )

        val withThirdGuest = ICalendar.patchEvent(
            raw = created,
            uid = "sync-time-53",
            touched = setOf(EventField.ATTENDEES),
            summary = "Product Design Sync",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            location = "Studio B",
            description = null,
            category = null,
            reminders = emptyList(),
            organizerEmail = "tate@gridlink.me",
            organizerCn = "Tate",
            attendees = guests + Attendee(email = "andre@mailbox.org", cn = "Andre Maciel"),
        )!!
        assertEquals(
            listOf("ACCEPTED", "TENTATIVE", "NEEDS-ACTION"),
            ICalendar.parse(withThirdGuest)!!.attendees.map { it.partstat },
        )

        val rescheduled = ICalendar.patchEvent(
            raw = withThirdGuest,
            uid = "sync-time-53",
            touched = setOf(EventField.TIME),
            summary = "Product Design Sync",
            start = LocalDateTime.of(day, LocalTime.of(11, 0)),
            end = LocalDateTime.of(day, LocalTime.of(12, 0)),
            allDay = false,
            zone = zone,
            location = "Studio B",
            description = null,
            category = null,
            reminders = emptyList(),
        )!!
        val afterReschedule = ICalendar.parse(rescheduled)!!
        assertEquals(1, afterReschedule.sequence)
        assertEquals(
            listOf("NEEDS-ACTION", "NEEDS-ACTION", "NEEDS-ACTION"),
            afterReschedule.attendees.map { it.partstat },
        )
    }

    @Test
    fun `patchAttendeePartstat updates existing attendee or appends new replying attendee`() {
        val stored = ICalendar.buildEvent(
            uid = "reply-53",
            summary = "Sprint Planning",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            location = null,
            description = null,
            nowMillis = nowMillis,
            organizerEmail = "tate@gridlink.me",
            organizerCn = "Tate",
            attendees = listOf(
                Attendee(email = "avery@gridlink.me", cn = "Avery Chen", partstat = "NEEDS-ACTION"),
            ),
        )

        val updated = ICalendar.patchAttendeePartstat(
            raw = stored,
            uid = "reply-53",
            attendeeEmail = "AVERY@gridlink.me",
            attendeeCn = "Avery Chen",
            partstat = "accepted",
        )!!
        val parsed1 = ICalendar.parse(updated)!!
        assertEquals(1, parsed1.attendees.size)
        assertEquals("ACCEPTED", parsed1.attendees[0].partstat)
        assertEquals("Avery Chen", parsed1.attendees[0].cn)

        val appended = ICalendar.patchAttendeePartstat(
            raw = updated,
            uid = "reply-53",
            attendeeEmail = "alias@gridlink.me",
            attendeeCn = "Alias Guest",
            partstat = "DECLINED",
        )!!
        val parsed2 = ICalendar.parse(appended)!!
        assertEquals(2, parsed2.attendees.size)
        assertEquals("DECLINED", parsed2.attendees[1].partstat)
        assertEquals("Alias Guest", parsed2.attendees[1].cn)
    }

    @Test
    fun `buildInviteRequest and buildInviteCancel emit valid RFC 5546 iTIP payloads`() {
        val stored = ICalendar.buildEvent(
            uid = "itip-53",
            summary = "Architecture Sync",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            location = "Boardroom 3B",
            description = null,
            nowMillis = nowMillis,
            organizerEmail = "tate@gridlink.me",
            attendees = listOf(Attendee(email = "avery@gridlink.me", cn = "Avery Chen")),
        )

        val requestIcs = ICalendar.buildInviteRequest(stored)
        val parsedRequest = ICalendar.parse(requestIcs)!!
        assertEquals("REQUEST", parsedRequest.method)
        assertFalse(parsedRequest.cancelled)
        assertEquals(0, parsedRequest.sequence)

        val cancelIcs = ICalendar.buildInviteCancel(stored)
        val parsedCancel = ICalendar.parse(cancelIcs)!!
        assertEquals("CANCEL", parsedCancel.method)
        assertEquals("CANCELLED", parsedCancel.status)
        assertTrue(parsedCancel.cancelled)
        assertEquals(1, parsedCancel.sequence)
    }

    @Test
    fun `JsCalendarWrite creates and patches participants and patchParticipantStatus updates status`() {
        val created = JsCalendarWrite.create(
            uid = "js-write-53",
            calendarId = "work",
            title = "Design Review",
            start = nineAm,
            end = tenAm,
            allDay = false,
            zone = zone,
            organizerEmail = "tate@gridlink.me",
            organizerCn = "Tate",
            attendees = listOf(
                Attendee(email = "avery@gridlink.me", cn = "Avery Chen", partstat = "ACCEPTED"),
            ),
        )
        assertEquals(
            "mailto:tate@gridlink.me",
            created["replyTo"]?.jsonObject?.get("imip")?.jsonPrimitive?.content,
        )
        val rawWithId = created.toString().replaceFirst("{", "{\"id\":\"e1\",")
        val roundTripped = JsCalendar.parse(rawWithId, zone).single()
        assertEquals("tate@gridlink.me", roundTripped.organizerEmail)
        assertEquals("Tate", roundTripped.organizerCn)
        assertEquals(1, roundTripped.attendees.size)
        assertEquals("ACCEPTED", roundTripped.attendees[0].partstat)

        val statusPatch = JsCalendarWrite.patchParticipantStatus(
            raw = rawWithId,
            attendeeEmail = "avery@gridlink.me",
            attendeeCn = "Avery Chen",
            partstat = "DECLINED",
        )!!
        assertEquals(JsonPrimitive("declined"), statusPatch["participants/p1/participationStatus"])
    }

    @Test
    fun `JsCalendar parses jscalendarbis calendarAddress and organizerCalendarAddress from Stalwart`() {
        val stalwartJson = """
            {
              "id": "b0",
              "uid": "gl2114-organiser-sync@gridlink.me",
              "title": "Q1 Release Sync",
              "start": "2026-12-24T15:00:00",
              "duration": "PT1H",
              "timeZone": "Etc/UTC",
              "organizerCalendarAddress": "mailto:avery@gridlink.me",
              "participants": {
                "org-uuid": {
                  "calendarAddress": "mailto:avery@gridlink.me",
                  "name": "Avery Chen",
                  "participationStatus": "accepted",
                  "roles": { "chair": true }
                },
                "synth-org": {
                  "calendarAddress": "mailto:avery@gridlink.me",
                  "name": "Avery Chen"
                },
                "g1": {
                  "calendarAddress": "mailto:clara@voss-studio.example",
                  "name": "Clara Voss",
                  "participationStatus": "accepted",
                  "expectReply": true,
                  "roles": { "required": true }
                },
                "g2": {
                  "calendarAddress": "mailto:marcus@brightmar.example",
                  "name": "Marcus Bell",
                  "participationStatus": "tentative",
                  "expectReply": true,
                  "roles": { "required": true }
                }
              }
            }
        """.trimIndent()
        val parsed = JsCalendar.parse(stalwartJson, zone).single()
        assertEquals("avery@gridlink.me", parsed.organizerEmail)
        assertEquals("Avery Chen", parsed.organizerCn)
        assertEquals(2, parsed.attendees.size)
        assertEquals("clara@voss-studio.example", parsed.attendees[0].email)
        assertEquals("ACCEPTED", parsed.attendees[0].partstat)
        assertEquals("marcus@brightmar.example", parsed.attendees[1].email)
        assertEquals("TENTATIVE", parsed.attendees[1].partstat)
    }
}
