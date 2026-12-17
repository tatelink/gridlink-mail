package app.gridlink.ui.gridlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/** The rules behind the event form's Repeat and Ends rows (GitHub #42). */
class GridlinkRepeatTest {
    /** A Friday. */
    private val friday = LocalDate.of(2026, 12, 18)

    @Test fun `every choice the form offers is recognised again when the event is reopened`() {
        GridlinkRepeat.entries.forEach { assertEquals(it, gridlinkRepeatOf(it.rule)) }
    }

    @Test fun `an end, an interval of one and the order of the parts do not hide a choice`() {
        assertEquals(GridlinkRepeat.DAILY, gridlinkRepeatOf("INTERVAL=1;FREQ=DAILY;COUNT=5"))
        assertEquals(GridlinkRepeat.TWO_WEEKS, gridlinkRepeatOf("interval=2;freq=weekly;until=20270101"))
    }

    @Test fun `a rule the form cannot say is not mistaken for one it can`() {
        assertNull(gridlinkRepeatOf("FREQ=MONTHLY;BYDAY=2TU"))
        assertNull(gridlinkRepeatOf("FREQ=WEEKLY;BYDAY=MO,WE"))
    }

    @Test fun `setting an end replaces the old one and keeps the rest as written`() {
        val rule = "FREQ=MONTHLY;BYDAY=2TU;UNTIL=20270101T000000Z"
        assertEquals("FREQ=MONTHLY;BYDAY=2TU;COUNT=4", gridlinkRepeatEnding(rule, 4))
        assertEquals("FREQ=MONTHLY;BYDAY=2TU", gridlinkRepeatEnding(rule, null))
    }

    @Test fun `the last day of a counted series counts the first one`() {
        assertEquals(LocalDate.of(2027, 1, 1), gridlinkRepeatLast("FREQ=WEEKLY;COUNT=3", friday))
        assertEquals(LocalDate.of(2390, 12, 18), gridlinkRepeatLast("FREQ=YEARLY;COUNT=365", friday))
        assertNull(gridlinkRepeatLast("FREQ=WEEKLY", friday))
    }

    @Test fun `a weekday series starting at a weekend starts on the Monday`() {
        val weekdays = GridlinkRepeat.WEEKDAYS.rule
        assertEquals(friday, gridlinkRepeatDay(friday, weekdays))
        assertEquals(LocalDate.of(2026, 12, 21), gridlinkRepeatDay(friday.plusDays(1), weekdays))
        assertEquals(LocalDate.of(2026, 12, 21), gridlinkRepeatDay(friday.plusDays(2), weekdays))
        assertEquals(friday.plusDays(1), gridlinkRepeatDay(friday.plusDays(1), "FREQ=DAILY"))
    }
}
