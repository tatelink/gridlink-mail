package app.gridlink.ui.gridlink

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import app.gridlink.core.data.settings.ListDensity
import app.gridlink.ui.components.LocalListDensity
import app.gridlink.ui.components.LocalPreviewLines
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkSpacing

/**
 * The list-density setting, expressed as row geometry.
 *
 * ## 🔴 Density changes the padding, never the content
 * [GridlinkMessageRow]'s own header bans a third line, avatars, cards and gaps, because the brief
 * wants 13 rows on a folded Fold screen. That ban is not a density setting in disguise: it is what
 * a row IS in this app, and it holds at all three settings. So the only thing this dial turns is
 * the breathing room around two lines of text that never change.
 *
 * The two lines occupy 40dp between them, and every height below is exactly `40 + 2 * padding`.
 * That is why the padding ladder is the source of truth here and the heights are derived from it:
 * pick a padding off [GridlinkSpacing]'s scale and the height follows, so a row can never end up
 * with vertical padding that does not fit inside it.
 *
 * - COMPACT: 8dp padding, 56dp row. About 15 rows where NORMAL gets 13.
 * - NORMAL: 12dp padding, 64dp row. Unchanged from [GridlinkDimens.messageRowHeight], so an install
 *   that never touches the setting sees exactly the list it saw before this existed.
 * - SPACED: 16dp padding, 72dp row. About 11 rows.
 *
 * 🔴 Nothing here is a free number. All three paddings are rungs on [GridlinkSpacing]'s ladder
 * (s8 / s12 / s16), which the ladder's own doc says nothing may step outside of.
 *
 * ## Search rows shift by the same amount
 * A search row carries a third line and is [GridlinkDimens.searchRowHeight], 20dp taller than a
 * message row. It keeps that same 20dp offset at every density rather than scaling separately, so
 * the extra line stays the same size and only the padding around the block moves.
 */
@Composable
@ReadOnlyComposable
fun gridlinkRowVertical(): Dp = when (LocalListDensity.current) {
    ListDensity.COMPACT -> GridlinkSpacing.s8
    ListDensity.NORMAL -> GridlinkSpacing.s12
    ListDensity.SPACED -> GridlinkSpacing.s16
}

/** Height of a two-line message row at the current density. See the note above. */
@Composable
@ReadOnlyComposable
fun gridlinkRowHeight(): Dp = GRIDLINK_ROW_CONTENT * gridlinkTextGrowth(ROW_TEXT) + gridlinkRowVertical() * 2

/** Height of a three-line search result row at the current density. */
@Composable
@ReadOnlyComposable
fun gridlinkSearchRowHeight(): Dp = gridlinkPreviewRowHeight(1)

/**
 * How many lines of body preview the user asked for, 0 when they asked for none.
 *
 * 🔴 This is the ONE thing in the app allowed to add content to a row, and it exists because the
 * user turned it on. The bans at the top of [GridlinkMessageRow] (no avatars, no cards, no gaps)
 * all still hold at every setting: the preview buys its own height and nothing else moves.
 */
@Composable
@ReadOnlyComposable
fun gridlinkPreviewLines(): Int = LocalPreviewLines.current.lines

/**
 * Height of a message row carrying [lines] of preview under it.
 *
 * Each preview line costs exactly what the search row's third line costs, because it IS that line:
 * same style, same size, same colour. Deriving it from the same token is what keeps a one-line
 * preview and a search result the same height instead of two numbers that drift apart.
 *
 * ⚠️ Five lines at SPACED is a 172dp row, about four to a folded screen. That is the user asking for
 * it in as many words, and the setting names the number, so it is not a surprise; but it is why the
 * default is NONE and why nothing else in the app may reach for this.
 */
@Composable
@ReadOnlyComposable
fun gridlinkPreviewRowHeight(lines: Int): Dp =
    gridlinkRowHeight() + GRIDLINK_SEARCH_LINE * gridlinkTextGrowth(PREVIEW_TEXT) * lines

/**
 * How much bigger than designed text of [size] is being drawn, never less than 1.
 *
 * 🔴 Every height in this file is in dp and every line of text is in sp, and the two only agree
 * while the phone's font size is at its default. Above it the second line of every row was sliced
 * off by a box that had not grown with it (GitHub #46). Asked per size because Android 14 and up
 * enlarge small text more than large. Below the default the rows keep their designed height: it is
 * also the touch target.
 */
@Composable
@ReadOnlyComposable
internal fun gridlinkTextGrowth(size: TextUnit = ROW_TEXT): Float =
    with(LocalDensity.current) { (size.toDp().value / size.value).coerceAtLeast(1f) }

/** A fixed row height from [GridlinkDimens], grown with the text it has to hold. */
@Composable
@ReadOnlyComposable
internal fun Dp.gridlinkGrown(): Dp = this * gridlinkTextGrowth()

/** The size of a row's two lines, and of the preview or search line under them. */
private val ROW_TEXT = 15.sp
private val PREVIEW_TEXT = 12.sp

/**
 * What two lines of row text measure between them.
 *
 * 🔴 This is `messageRowHeight - 2 * rowVertical` at NORMAL and must stay that way: it is the one
 * fact that keeps [gridlinkRowHeight] returning exactly [GridlinkDimens.messageRowHeight] when the
 * setting is left alone. Changing either token without changing this silently retunes the whole
 * list.
 */
private val GRIDLINK_ROW_CONTENT: Dp = GridlinkDimens.messageRowHeight - GridlinkSpacing.rowVertical * 2

/** The third line a search row adds, likewise pinned to the pair of tokens it came from. */
private val GRIDLINK_SEARCH_LINE: Dp = GridlinkDimens.searchRowHeight - GridlinkDimens.messageRowHeight
