package app.gridlink.ui.gridlink

import app.gridlink.core.data.calendar.Attendee
import app.gridlink.core.data.calendar.CalendarOccurrence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/**
 * Verifies organizer, invited-guest RSVP state, and guest list status mapping between
 * [CalendarOccurrence] and [GridlinkEvent] (GitHub #53).
 */
class GridlinkInviteGuestsMappingTest {

    private val text = GridlinkDavMapping.EventText(
        untitled = "Untitled event",
        sizes = GridlinkDavMapping.SizeUnits(
            bytes = "%1\$d B",
            kilobytes = "%1\$d KB",
            megabytes = "%1\$.1f MB",
        ),
    )

    @Test
    fun `self-organised meeting maps guest statuses and excludes self from guest list`() {
        val occurrence = CalendarOccurrence(
            uid = "org-1",
            date = LocalDate.of(2026, 12, 24),
            start = LocalTime.of(9, 0),
            end = LocalTime.of(10, 0),
            summary = "Product Design Sync",
            location = "Studio B",
            organizerEmail = "tate@gridlink.me",
            organizerCn = "Tate",
            attendees = listOf(
                Attendee(email = "tate@gridlink.me", cn = "Tate", partstat = "ACCEPTED"),
                Attendee(email = "avery@gridlink.me", cn = "Avery Chen", partstat = "ACCEPTED"),
                Attendee(email = "andre@mailbox.org", cn = "Andre Maciel", partstat = "TENTATIVE"),
                Attendee(email = "jimmy@gmail.com", cn = "Jimmy", partstat = "NEEDS-ACTION"),
            ),
        )
        val mapped = GridlinkDavMapping.event(
            occurrence = occurrence,
            ownDomain = "gridlink.me",
            text = text,
            ownEmails = setOf("tate@gridlink.me", "alias@gridlink.me"),
        )

        assertTrue(mapped.isSelfOrganizer)
        assertNull(mapped.selfGuestStatus)
        assertEquals(3, mapped.guests.size)
        assertEquals(
            listOf(GridlinkGuestStatus.GOING, GridlinkGuestStatus.MAYBE, GridlinkGuestStatus.WAITING),
            mapped.guests.map { it.status },
        )
    }

    @Test
    fun `external or colleague invitation flags guest RSVP view and extracts self alias status`() {
        val occurrence = CalendarOccurrence(
            uid = "inv-1",
            date = LocalDate.of(2026, 12, 25),
            start = LocalTime.of(14, 0),
            end = LocalTime.of(15, 0),
            summary = "Q1 Architecture Review",
            location = "Boardroom 3B",
            organizerEmail = "avery@gridlink.me",
            organizerCn = "Avery Chen",
            attendees = listOf(
                Attendee(email = "alias@gridlink.me", cn = "Tate", partstat = "ACCEPTED"),
                Attendee(email = "jules@gridlink.me", cn = "Jules Marchetti", partstat = "DECLINED"),
            ),
        )
        val mapped = GridlinkDavMapping.event(
            occurrence = occurrence,
            ownDomain = "gridlink.me",
            text = text,
            ownEmails = setOf("tate@gridlink.me", "alias@gridlink.me"),
        )

        assertFalse(mapped.isSelfOrganizer)
        assertEquals("avery@gridlink.me", mapped.organizerEmail)
        assertEquals("Avery Chen", mapped.organizerName)
        assertEquals(GridlinkGuestStatus.GOING, mapped.selfGuestStatus)
        assertEquals(2, mapped.guests.size)
        assertEquals(GridlinkGuestStatus.DECLINED, mapped.guests[1].status)
    }
}
