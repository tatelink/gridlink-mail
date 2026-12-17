package app.gridlink.ui.gridlink

import android.content.res.Resources
import android.text.format.DateFormat
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import app.gridlink.R
import app.gridlink.core.data.calendar.Recurrence
import app.gridlink.ui.home.gridlinkRepeatText
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkRadii
import app.gridlink.ui.theme.GridlinkSpacing
import app.gridlink.ui.theme.GridlinkTheme
import app.gridlink.ui.theme.GridlinkType
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The ways of repeating the event form offers, each with the RRULE it writes.
 *
 * 🔴 None of them names a day. Weekly means "on the day this event is on", and saying so by leaving
 * BYDAY out is what keeps it true when the event is later moved to another day. [WEEKDAYS] is the
 * one rule that cannot be said without days, and [gridlinkRepeatDay] keeps its start on one of them.
 */
internal enum class GridlinkRepeat(val rule: String?) {
    NEVER(null),
    DAILY("FREQ=DAILY"),
    WEEKDAYS("FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"),
    WEEKLY("FREQ=WEEKLY"),
    TWO_WEEKS("FREQ=WEEKLY;INTERVAL=2"),
    MONTHLY("FREQ=MONTHLY"),
    YEARLY("FREQ=YEARLY"),
}

/** How many times a counted series may run. One is not a series, and 365 is a year of days. */
internal val REPEAT_COUNTS = 2..365

/** Where "after a number of times" starts when it is first chosen. */
internal const val REPEAT_COUNT_DEFAULT = 10

/** The rule without its end, parts upper-cased, so two spellings of one rule compare equal. */
private fun ruleParts(rrule: String): Set<String> = rrule.uppercase().split(';')
    .map { it.trim() }
    .filterNot { it.isEmpty() || it.startsWith("COUNT=") || it.startsWith("UNTIL=") || it == "INTERVAL=1" }
    .toSet()

/** Which of the form's own choices [rrule] is, or null when it is a rule some other calendar wrote. */
internal fun gridlinkRepeatOf(rrule: String?): GridlinkRepeat? {
    if (rrule.isNullOrBlank()) return GridlinkRepeat.NEVER
    val parts = ruleParts(rrule)
    return GridlinkRepeat.entries.firstOrNull { it.rule != null && ruleParts(it.rule) == parts }
}

/** How many times [rrule] runs, or null when it does not end by counting. */
internal fun gridlinkRepeatCount(rrule: String?): Int? = Recurrence.parse(rrule)?.count

/** [rrule] ending after [count] times, or never when null. Every other part is kept as written. */
internal fun gridlinkRepeatEnding(rrule: String, count: Int?): String {
    val kept = rrule.split(';').map { it.trim() }.filterNot {
        it.isEmpty() || it.startsWith("COUNT=", ignoreCase = true) || it.startsWith("UNTIL=", ignoreCase = true)
    }
    return (kept + listOfNotNull(count?.let { "COUNT=$it" })).joinToString(";")
}

/** The day the event must start on for [rrule] to include it: a weekday series never starts at a weekend. */
internal fun gridlinkRepeatDay(day: LocalDate, rrule: String?): LocalDate = when {
    gridlinkRepeatOf(rrule) != GridlinkRepeat.WEEKDAYS -> day
    day.dayOfWeek == DayOfWeek.SATURDAY -> day.plusDays(2)
    day.dayOfWeek == DayOfWeek.SUNDAY -> day.plusDays(1)
    else -> day
}

/** The day a counted series last falls on, or null when it has no count. */
internal fun gridlinkRepeatLast(rrule: String?, start: LocalDate): LocalDate? {
    val rule = Recurrence.parse(rrule)?.takeIf { it.count != null } ?: return null
    return Recurrence.expand(rule, start, start..start.plusYears(LAST_DAY_SEARCH_YEARS)).lastOrNull()
}

/** Far enough for the longest series on offer, [REPEAT_COUNTS] years of a yearly one. */
private const val LAST_DAY_SEARCH_YEARS = 2_000L

/** How an event repeats, for the form's row: one of its own choices, or the rule said in words. */
internal fun gridlinkRepeatLabel(res: Resources, locale: Locale, rrule: String?, start: LocalDate): String =
    when (gridlinkRepeatOf(rrule)) {
        GridlinkRepeat.NEVER -> res.getString(R.string.gl_cal_repeat_never)
        GridlinkRepeat.DAILY -> res.getString(R.string.gl_rec_daily)
        GridlinkRepeat.WEEKDAYS -> res.getString(R.string.gl_cal_repeat_weekdays)
        GridlinkRepeat.WEEKLY -> res.getString(R.string.gl_rec_weekly)
        GridlinkRepeat.TWO_WEEKS -> res.getQuantityString(R.plurals.gl_rec_every_weeks, 2, 2)
        GridlinkRepeat.MONTHLY -> res.getString(R.string.gl_rec_monthly)
        GridlinkRepeat.YEARLY -> res.getString(R.string.gl_rec_yearly)
        null -> rrule?.let { gridlinkRepeatText(res, locale, gridlinkRepeatEnding(it, null), start) }
            ?: res.getString(R.string.gl_cal_repeat_other)
    }

/** When a series ends, for the form's row: never, after so many times, or the date it already had. */
internal fun gridlinkRepeatEndLabel(res: Resources, locale: Locale, rrule: String, start: LocalDate): String {
    val rule = Recurrence.parse(rrule)
    val count = rule?.count
    val until = rule?.until
    return when {
        count != null -> {
            val times = res.getQuantityString(R.plurals.gl_rec_times, count, count)
            val last = gridlinkRepeatLast(rrule, start) ?: return times
            res.getString(
                R.string.gl_rec_with_end,
                times,
                res.getString(R.string.gl_rec_until, repeatDate(locale, last)),
            )
        }
        until != null -> res.getString(R.string.gl_rec_until, repeatDate(locale, until))
        else -> res.getString(R.string.gl_cal_repeat_ends_never)
    }
}

private fun repeatDate(locale: Locale, day: LocalDate): String =
    DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "dMMMyyyy"), locale).format(day)

/** The whole of it on one line, for reading: "Every 2 weeks · 9 times, until Apr 7, 2027". */
internal fun gridlinkRepeatSummary(res: Resources, locale: Locale, rrule: String, start: LocalDate): String {
    val label = gridlinkRepeatLabel(res, locale, rrule, start)
    val rule = Recurrence.parse(rrule)
    if (rule?.count == null && rule?.until == null) return label
    return "$label · ${gridlinkRepeatEndLabel(res, locale, rrule, start)}"
}

/** Pick how the event repeats. One question, one answer, so a tap picks and closes. */
@Composable
internal fun GridlinkRepeatPickerSheet(
    selected: String?,
    /** The rule the event came with, offered as its own row when it is none of the form's choices. */
    original: String?,
    start: LocalDate,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val res = LocalContext.current.resources
    val locale = LocalConfiguration.current.locales[0]
    val choices = remember(original) {
        listOfNotNull(original?.takeIf { gridlinkRepeatOf(it) == null }) + GridlinkRepeat.entries.map { it.rule }
    }
    GridlinkCenterSheet(onDismiss = onDismiss, modifier = modifier) {
        GridlinkSheetHeading(title = stringResource(R.string.gl_cal_repeat), icon = Icons.Outlined.Repeat)
        GridlinkSheetDivider()
        Column {
            choices.forEach { rule ->
                RepeatChoiceRow(
                    label = gridlinkRepeatLabel(res, locale, rule, start),
                    selected = if (rule == null || selected == null) {
                        rule == selected
                    } else {
                        ruleParts(rule) == ruleParts(selected)
                    },
                    onClick = {
                        // The end is kept across a change of rhythm: "ten times" does not stop being
                        // what was asked for because daily became weekly. The event's own foreign rule
                        // comes back whole, its end included.
                        onPick(
                            if (rule == null || rule == original) {
                                rule
                            } else {
                                gridlinkRepeatEnding(rule, gridlinkRepeatCount(selected))
                            },
                        )
                        onDismiss()
                    },
                )
            }
        }
        GridlinkSheetFooterSpace()
    }
}

/**
 * Pick when a series ends: never, or after a number of times.
 *
 * Stays open on a tap, like the reminder sheet, because choosing "after" raises a second question,
 * and closes on Done. The last day is worked out and shown, since "after 10 times" of a two-weekly
 * event is a date nobody has in their head.
 */
@Composable
internal fun GridlinkRepeatEndSheet(
    rrule: String,
    start: LocalDate,
    onChange: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val res = LocalContext.current.resources
    val locale = LocalConfiguration.current.locales[0]
    val rule = remember(rrule) { Recurrence.parse(rrule) }
    val count = rule?.count
    GridlinkCenterSheet(onDismiss = onDismiss, modifier = modifier) {
        GridlinkSheetHeading(
            title = stringResource(R.string.gl_cal_picker_ends),
            icon = Icons.Outlined.Repeat,
            subline = gridlinkRepeatLabel(res, locale, rrule, start),
        )
        GridlinkSheetDivider()
        Column {
            RepeatChoiceRow(
                label = stringResource(R.string.gl_cal_repeat_ends_never),
                selected = count == null && rule?.until == null,
                onClick = { onChange(gridlinkRepeatEnding(rrule, null)) },
            )
            RepeatChoiceRow(
                label = stringResource(R.string.gl_cal_repeat_ends_after),
                selected = count != null,
                onClick = { if (count == null) onChange(gridlinkRepeatEnding(rrule, REPEAT_COUNT_DEFAULT)) },
            )
            if (count != null) {
                RepeatCount(count = count, onCount = { onChange(gridlinkRepeatEnding(rrule, it)) })
            }
        }
        GridlinkSheetDivider()
        GridlinkSheetAction(
            label = stringResource(R.string.gl_thread_done),
            icon = Icons.Outlined.Check,
            onClick = onDismiss,
            subline = gridlinkRepeatEndLabel(res, locale, rrule, start),
        )
        GridlinkSheetFooterSpace()
    }
}

/** The number of times: arrows for one more or one fewer, the slider for getting near it. */
@Composable
private fun RepeatCount(count: Int, onCount: (Int) -> Unit) {
    Column(Modifier.padding(horizontal = GridlinkSpacing.chrome, vertical = GridlinkSpacing.s8)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GridlinkStepButton(
                forward = false,
                onClick = { onCount((count - 1).coerceIn(REPEAT_COUNTS)) },
                label = stringResource(R.string.gl_cal_repeat_fewer),
            )
            Text(
                text = pluralStringResource(R.plurals.gl_rec_times, count, count),
                style = GridlinkType.senderName,
                color = GridlinkTheme.colors.textPrimary,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
            GridlinkStepButton(
                forward = true,
                onClick = { onCount((count + 1).coerceIn(REPEAT_COUNTS)) },
                label = stringResource(R.string.gl_cal_repeat_more),
            )
        }
        // Stops at 60 because a slider over the whole range would move six at a time under a thumb.
        // A longer count set with the arrows, or that came with the event, parks the knob at the end.
        GridlinkSlider(
            value = count.coerceAtMost(SLIDER_MOST).toFloat(),
            onValueChange = { onCount(it.roundToInt()) },
            valueRange = REPEAT_COUNTS.first.toFloat()..SLIDER_MOST.toFloat(),
            steps = SLIDER_MOST - REPEAT_COUNTS.first - 1,
        )
    }
}

private const val SLIDER_MOST = 60

/** One answer in a sheet: the reminder sheet's row, outlined when it is the one in force. */
@Composable
private fun RepeatChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = GridlinkTheme.colors
    val shape = RoundedCornerShape(GridlinkRadii.pill)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = GridlinkSpacing.s12, vertical = GridlinkSpacing.s4),
    ) {
        Text(
            text = label,
            style = GridlinkType.senderName,
            color = if (selected) colors.accent else colors.textPrimary,
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .then(
                    if (selected) Modifier.border(GridlinkDimens.hairline, colors.selection, shape) else Modifier,
                )
                .padding(horizontal = GridlinkSpacing.s16, vertical = GridlinkSpacing.s12),
        )
    }
}
