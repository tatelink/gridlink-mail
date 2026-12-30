package app.gridlink.ui.home

import app.gridlink.core.data.calendar.Attendee
import app.gridlink.core.data.calendar.CalendarOccurrence
import app.gridlink.ui.gridlink.GRIDLINK_UNDO_WINDOW_MS
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate

/** The wait between taking an event off the calendar and telling the server. */
@OptIn(ExperimentalCoroutinesApi::class)
class HeldEventDeletesTest {

    private val sent = mutableListOf<HeldEventDelete>()
    private val refusals = mutableListOf<String>()
    private var answer: () -> String? = { null }

    private fun TestScope.deletes() = HeldEventDeletes(
        scope = this,
        send = {
            sent += it
            answer()
        },
        onRefused = { refusals += it },
    )

    private fun delete(href: String = "/cal/a.ics", day: LocalDate? = null) = HeldEventDelete("acc", href, day)

    @Test
    fun holding_hidesTheEvent_andSendsNothing() = runTest {
        val deletes = deletes()
        deletes.hold(delete())
        runCurrent()
        assertEquals(listOf(delete()), deletes.hidden.value)
        assertNotNull(deletes.offer.value)
        assertTrue(sent.isEmpty())
    }

    /** GitHub #53: a deleted meeting has to reach the send with the people it must be cancelled for. */
    @Test
    fun theGuestsTravelWithTheDelete() = runTest {
        val guests = listOf(Attendee(email = "avery@gridlink.me"))
        val deletes = deletes()
        deletes.hold(delete().copy(guests = guests))
        deletes.commit()
        advanceUntilIdle()
        assertEquals(guests, sent.single().guests)
    }

    @Test
    fun undo_putsItBack_andNothingIsEverSent() = runTest {
        val deletes = deletes()
        deletes.hold(delete())
        deletes.undo()
        deletes.commit()
        advanceUntilIdle()
        assertTrue(deletes.hidden.value.isEmpty())
        assertNull(deletes.offer.value)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun commit_sendsOnce_keepsItHiddenUntilTheCacheHasCaughtUp_andUndoIsTooLate() = runTest {
        val deletes = deletes()
        deletes.hold(delete())
        deletes.commit()
        deletes.commit()
        deletes.undo()
        runCurrent()
        assertEquals(listOf(delete()), sent)
        assertEquals(listOf(delete()), deletes.hidden.value)
        advanceUntilIdle()
        assertEquals(1, sent.size)
        assertTrue(deletes.hidden.value.isEmpty())
    }

    @Test
    fun aBarThatNeverRanOut_stillEndsInTheDelete_andNotBeforeTheOfferWasUp() = runTest {
        val deletes = deletes()
        deletes.hold(delete())
        testScheduler.advanceTimeBy(GRIDLINK_UNDO_WINDOW_MS)
        runCurrent()
        assertTrue(sent.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf(delete()), sent)
    }

    @Test
    fun aSecondDelete_sendsTheFirst_andGetsAFullWindowOfItsOwn() = runTest {
        val deletes = deletes()
        deletes.hold(delete("/cal/a.ics"))
        val first = deletes.offer.value
        testScheduler.advanceTimeBy(GRIDLINK_UNDO_WINDOW_MS - 1)
        deletes.hold(delete("/cal/b.ics"))
        assertNotEquals(first, deletes.offer.value)
        testScheduler.advanceTimeBy(GRIDLINK_UNDO_WINDOW_MS)
        runCurrent()
        assertEquals(listOf(delete("/cal/a.ics")), sent)
        assertNotNull("the first one's timer must not end the second one's offer", deletes.offer.value)
        advanceUntilIdle()
        assertEquals(listOf(delete("/cal/a.ics"), delete("/cal/b.ics")), sent)
    }

    @Test
    fun aRefusalOrAFailure_bringsTheEventBack_andSaysWhy() = runTest {
        val deletes = deletes()
        answer = { "no permission" }
        deletes.hold(delete("/cal/a.ics"))
        deletes.commit()
        runCurrent()
        assertTrue(deletes.hidden.value.isEmpty())
        answer = { throw IOException("offline") }
        deletes.hold(delete("/cal/b.ics"))
        deletes.commit()
        advanceUntilIdle()
        assertTrue(deletes.hidden.value.isEmpty())
        assertEquals(listOf("no permission", "offline"), refusals)
    }

    @Test
    fun covers_oneDayOrTheWholeFile_inItsOwnAccountOnly() {
        val day = LocalDate.of(2026, 12, 17)
        val thursday = occurrence("/cal/a.ics", day)
        val nextThursday = occurrence("/cal/a.ics", day.plusWeeks(1))
        assertTrue(delete(day = day).covers("acc", thursday))
        assertFalse(delete(day = day).covers("acc", nextThursday))
        assertTrue(delete().covers("acc", thursday) && delete().covers("acc", nextThursday))
        assertFalse(delete().covers("other", thursday))
        assertFalse(delete("/cal/b.ics").covers("acc", thursday))
    }

    private fun occurrence(href: String, day: LocalDate) = CalendarOccurrence(
        uid = "u",
        date = day,
        start = null,
        end = null,
        summary = null,
        location = null,
        organizerEmail = null,
        editHref = href,
        recurrenceDay = day,
    )
}
