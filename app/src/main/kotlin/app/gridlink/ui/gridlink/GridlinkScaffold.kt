package app.gridlink.ui.gridlink

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import app.gridlink.R
import app.gridlink.core.data.contacts.ContactEdit
import app.gridlink.core.data.mail.MailFilter
import app.gridlink.core.data.settings.SortOrder
import app.gridlink.core.data.settings.ThreadToolbarAction
import app.gridlink.ui.gridlink.GridlinkSampleContacts.GridlinkContact
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkMotion
import app.gridlink.ui.theme.GridlinkRadii
import app.gridlink.ui.theme.GridlinkSpacing
import app.gridlink.ui.theme.GridlinkTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The frame every Gridlink screen sits in: backdrop, header, one panel of glass, and the floating
 * controls along the bottom.
 *
 * ## Why this is a scaffold and not three copies
 * The mail list worked out a specific set of decisions about this layout — the header does not
 * scroll, the panel is inset by the same pad line as the header text and the nav pill, the list
 * ends *above* the controls instead of sliding under them — and every one of those is a whole-app
 * decision rather than a mail decision. Folders and Calendar re-deriving them would guarantee three
 * screens that are subtly out of line with each other, and Tate reads a layout by whether its
 * edges line up.
 *
 * ## Why the nav pill is in the Column rather than over it
 * 🔴 The panel takes the remaining height, so content physically cannot render behind the nav pill.
 * A translucent bar with rows sliding beneath it is the standard move and it is wrong here: the
 * glass is already sitting on an aurora, so anything passing behind the bar becomes a third layer
 * of near-transparent colour and the bar stops reading as a solid control.
 *
 * The compose button is the one exception and it is an overlay on purpose, because it has to be able
 * to leave the column: Tate asked for it at the far right of the whole *window* when two panes
 * are showing, which is a place the 380dp list column does not reach. It still never has content
 * behind it — the list column leaves a gap where it sits, and the reading pane's action row gives up
 * its far-right slot (see [GridlinkDetailFrame]).
 *
 * [belowHeader] is for chrome that belongs to one screen rather than to the app — currently the
 * calendar's view switcher. It sits outside the panel because it acts on the panel's contents, and
 * inside a scrolling panel it would scroll away from the thing it controls.
 *
 * ## Why the menu row is here and not in the screens
 * [GridlinkChromeRow] is drawn by the scaffold rather than by the screens, because it belongs to
 * the app and not to any one of them: same hamburger, same sync state, all four tabs. Four screens
 * each passing the same arguments would work right up until one of them forgot, and what that costs
 * is the app's only route to Settings. The screens ride it instead of duplicating it: [header] is
 * the row's title seat and [trailing] its far-right seat.
 *
 * 🔴 The sheet's open state is owned here too, so nothing above the scaffold has to thread it. That
 * is fine while every menu item is a stub; the moment Settings is a real screen, whoever owns the
 * navigation owns this instead.
 *
 * ## Why §7's second pane is a slot here rather than a layout above the scaffold
 * The tempting shape is to leave this composable alone and have [GridlinkRoot] put a scaffold and a
 * thread side by side in a Row. That produces two auroras. [GridlinkBackground] sizes its blobs off
 * the width of the box it is given (`size.width * blob.radius`), so two of them side by side are not
 * one backdrop split in half, they are two differently-scaled backdrops meeting at a seam, and that
 * seam lands exactly down the middle of the widest screen the app runs on.
 *
 * Passing the reading pane in as [sidePane] keeps one background, one drawer and one set of window
 * insets spanning the whole window, and it puts the nav pill inside the 380dp column for free. That
 * last part is not a bonus, it is §7's requirement: the selection toolbar morphs out of the nav pill,
 * and the toolbar is specified to span the list pane only, so the pill has to live in that column.
 */
/**
 * How a two-pane window is divided.
 *
 * 🔴 [EVEN] is the calendar's, and it is a THIRD case rather than one of the two fixed ones because
 * Tate asked for it in those words: *"the split should go right down the middle."* Neither fixed
 * option can produce it, since both are a constant beside a remainder and the constant only lands on
 * half the window at one exact display width.
 */
enum class GridlinkPaneSplit {
    /** Mail's. List pinned at [GridlinkDimens.listPaneWidth], the opened thread takes the rest. */
    FIXED_LIST,

    /** The reverse: side pane pinned at [GridlinkDimens.detailPaneWidth], the list takes the rest. */
    FIXED_DETAIL,

    /** Half and half, whatever the window is. */
    EVEN,
}

@Composable
fun GridlinkScaffold(
    destination: GridlinkDestination,
    onSelectDestination: (GridlinkDestination) -> Unit,
    modifier: Modifier = Modifier,
    selecting: Boolean = false,
    onSelectionAction: (GridlinkSelectionAction) -> Unit = {},
    /**
     * The way out of a selection, drawn as the chrome row's leading circle while one is open.
     *
     * 🔴 Null and [selecting] are not the same question, which is why this is a separate parameter
     * rather than something derived. [selecting] says the toolbar is showing; this says there is
     * somebody above who can put the mail down. A screen that had the first without the second would
     * draw a close control that does nothing, and the honest answer there is to keep the hamburger.
     *
     * ⚠️ Whatever is passed must do exactly what the scaffold's own selection [BackHandler] does.
     * Two exits from one mode that leave different state behind is the shape of bug that only shows
     * up as "sometimes the toolbar is still there".
     */
    onClearSelection: (() -> Unit)? = null,
    onCompose: () -> Unit = {},
    belowHeader: (@Composable () -> Unit)? = null,
    /**
     * §7's reading pane. Null is the compact layout, and it is also all Folders ever passes, because
     * Folders is the last destination without a detail view to put here.
     *
     * Non-null switches this scaffold to two panes. It does NOT decide *whether* the window is wide
     * enough for that. The caller measures, because the caller is also the one that has to keep the
     * open message when the answer changes mid-session.
     */
    sidePane: (@Composable () -> Unit)? = null,
    /**
     * How the two panes divide the window. See [GridlinkPaneSplit].
     *
     * ## 🔴 Why this is a choice and not one layout
     * A mailbox and a month are opposite shapes. A list of subjects is done at 380dp and every pixel
     * past that is wasted on truncated text, while the message you opened can use everything it is
     * given, so mail pins the list. A month grid is the opposite: it is a seven-column table that
     * gets more readable at every width, and the card beside it is a column of rows.
     *
     * ⚠️ [GridlinkPaneSplit.FIXED_LIST] was the ONLY behaviour, and on the calendar Tate's word
     * for the result was that it wasted half the screen: an unfolded Fold showed a month squeezed
     * into 380dp beside six hundred dp saying "Select an event". Same layout code, wrong way round.
     */
    split: GridlinkPaneSplit = GridlinkPaneSplit.FIXED_LIST,
    /**
     * The screen's far-right control on the chrome row: the inbox's search pill, the calendar's
     * steppers. Null when the screen has nothing to put there, and also how a screen *hides* one
     * (the inbox passes null while a selection is live, so search cannot fork the list out from
     * under the toolbar's ticks).
     */
    trailing: (@Composable () -> Unit)? = null,
    /**
     * The screen's title block, drawn ON the chrome row beside the hamburger rather than below it.
     * Tate collapsed the stacked header into one line: hamburger, title, sync, [trailing], all
     * on the same horizontal, with the freed height going to the panels. See [GridlinkChromeRow].
     */
    header: @Composable () -> Unit,
    panel: @Composable BoxScope.() -> Unit,
) {
    val colors = GridlinkTheme.colors
    // 🔴 Read from a CompositionLocal rather than taken as parameters. Both of these are app-level
    // facts that four screens would otherwise have to accept and forward without ever looking at
    // them, and the first one to be added to a new screen and forgotten would silently ship a
    // hard-coded "Synced". See [LocalGridlinkChrome].
    val chrome = LocalGridlinkChrome.current
    val sync = chrome.sync
    var menuOpen by rememberSaveable(chrome.menuOpenAtStart) { mutableStateOf(chrome.menuOpenAtStart) }
    // The height of whatever chrome the list column stacks above its panel, so §7's reading pane can
    // start its glass on the same line. In two panes that is the chrome row itself plus
    // [belowHeader] (the calendar's view switcher); in one pane nothing reads it at all.
    val density = LocalDensity.current
    var headerHeight by remember { mutableStateOf(0.dp) }
    var chromeHeight by remember { mutableStateOf(0.dp) }
    // What the drawer looks through. Null on API 30 and below, where the frost is composed instead.
    val backdrop = rememberGridlinkBackdrop()
    Box(modifier = modifier.fillMaxSize()) {
        // 🔴 The captured region is the backdrop plus the screen, and the drawer is a SIBLING of it
        // rather than a child. Inside, the recording would contain the drawer, so the drawer would
        // draw a blurred picture of itself over itself, once per frame, each pass feeding the next.
        GridlinkBackground(
            modifier = Modifier.gridlinkBackdropSource(backdrop, active = menuOpen),
        ) {
            // The mail column, as a slot, because it is composed at one of two widths: the whole
            // window in the compact layout, and a fixed 380dp beside the reading pane in §7's.
            // Everything inside it is identical either way, which is the point. A second copy of
            // this body for the wide case is how a header ends up padded differently on a Fold than
            // on the same app's cover display.
            //
            // 🔴 [GridlinkChromeRow] is not in here either, but it is now a SIBLING directly above
            // this column rather than a band across the window (see the two-pane branch below). It
            // stays out of this slot for the same reason it always did: this lambda is called at two
            // widths, and the row has to be measured exactly once, where the reading pane can read
            // its height.
            //
            // ⚠️ There is no `header()` in here any more. The title used to be the column's first
            // child; it now rides the chrome row (see [GridlinkChromeRow]'s header seat), so the
            // column starts straight at [belowHeader] or at the glass.
            val mailColumn: @Composable (Modifier) -> Unit = { columnModifier ->
                // Two panes: the list's inner edge sits on the seam, not on the full chrome margin,
                // and the glass takes the pair's tighter corner. See [GRIDLINK_PANE_SEAM].
                val seamEnd = if (sidePane != null) GRIDLINK_PANE_SEAM else GridlinkSpacing.chrome
                val panelRadius = if (sidePane != null) GRIDLINK_PANE_CARD_RADIUS else GridlinkRadii.card
                Column(modifier = columnModifier) {
                    if (belowHeader != null) {
                        Box(
                            modifier = Modifier
                                // Measured so §7's reading pane can spacer itself past it and the
                                // two panels top-align. onSizeChanged sits OUTSIDE the padding on
                                // purpose: the gap the pane has to clear includes the s16 below
                                // the switcher, not just the switcher itself. Harmless in one
                                // pane — the value is only ever read through the provider below.
                                .onSizeChanged { size ->
                                    headerHeight = with(density) { size.height.toDp() }
                                }
                                .padding(
                                    start = GridlinkSpacing.chrome,
                                    end = seamEnd,
                                    bottom = GridlinkSpacing.s16,
                                ),
                        ) {
                            belowHeader()
                        }
                    }

                    // The panel: a floating sheet of glass, not a system surface.
                    //
                    // 🔴 Inset by the same [GridlinkSpacing.chrome] the header text and the nav
                    // pill use, so all three share one pad line down both edges. The inset is also
                    // what lets the aurora show down the sides, which is the only reason to have
                    // painted it.
                    val panelShape = RoundedCornerShape(panelRadius)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = GridlinkSpacing.chrome, end = seamEnd)
                            .clip(panelShape)
                            .background(colors.listSurface, panelShape)
                            .gridlinkPanelEdge(colors.surfaceBorder, panelRadius),
                        content = panel,
                    )

                    // One line of floating controls, not two. The compose button is detached from
                    // the nav pill but shares its baseline and its height, so the bottom of the
                    // screen stays a single band and the panel keeps the vertical space a stacked
                    // FAB would have taken.
                    //
                    // 🔴 The button itself is NOT in this Row. It is drawn once, over the whole
                    // window — see the overlay below. What is left here is the hole it occupies,
                    // which is why the gap is a [Spacer] and not an absence: the pill has to stop
                    // short of the button or the two would overlap, and in two panes the button
                    // hangs off the reading pane instead so the pill takes the width back.
                    //
                    // The Spacer trails the pill because the button is bottom-RIGHT now. Put it back
                    // in front and the pill would be indented from a button that is no longer there
                    // while running under the one that is.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = GridlinkSpacing.chrome,
                                top = GridlinkSpacing.s16,
                                end = seamEnd,
                                bottom = GridlinkSpacing.chrome,
                            ),
                        horizontalArrangement = Arrangement.spacedBy(GridlinkSpacing.s16),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GridlinkNavPill(
                            selected = destination,
                            onSelect = onSelectDestination,
                            selecting = selecting,
                            onSelectionAction = onSelectionAction,
                            modifier = Modifier.weight(1f),
                        )
                        if (sidePane == null) {
                            Spacer(Modifier.width(GridlinkDimens.composeButton))
                        } else {
                            // 🔴 Two panes: the "+" sits HERE, at the end of the list column's own
                            // line, exactly where it sits on a phone. It used to hang off the window's
                            // far right, which put two identical accent circles side by side under
                            // the message, Reply and New, and cost the reader's bar its Forward slot
                            // and the sender its room. Writing something new belongs with the list;
                            // the reading side's one loud button is Reply. It does not move while
                            // the window stays two panes, selection or not.
                            GridlinkComposeButton(onClick = onCompose, destination = destination)
                        }
                    }
                }
            }

            // 🔴 The system-bar inset is applied ONCE, here, rather than by each pane. Two siblings
            // each insetting themselves from `systemBars` would each take the full left AND right
            // cutout, so the gutter between the panes would silently inherit padding that belongs to
            // the outside edges of the window.
            //
            // A Box around the Column rather than the Column alone, because the compose button is
            // a sibling of the panes instead of a child of one. It was a [BoxWithConstraints] while
            // the button travelled, to measure where it slid TO; a button that never moves is just
            // an alignment, and a subcompose pass over the whole scaffold to learn that is waste.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.systemBars),
            ) {
                // The app chrome: hamburger, title, sync chip, and the screen's trailing control.
                //
                // 🔴 In two panes this is composed INSIDE the list column, not across both. It used
                // to span the window, on the argument that sync state belongs to the account rather
                // than to the inbox. Tate overruled it on the shape of the thing: *"move search
                // hourglass to right top of the left-side pane"*. The hourglass searches the LIST,
                // and parked at the window's far right it was a control sitting over the message you
                // are reading, three hundred and eighty dp from the thing it acts on.
                //
                // What that buys is the whole point of the change: the band across the top of the
                // reading pane is now free, and [GridlinkDetailFrame] spends it on the subject and
                // the sender. The two glass panels still start on the same line, because the pane
                // reads this row's measured height through [LocalGridlinkPaneHeaderHeight].
                val chromeRow: @Composable () -> Unit = {
                    GridlinkChromeRow(
                        onOpenMenu = { menuOpen = true },
                        sync = sync,
                        header = header,
                        trailing = trailing,
                        // Only while a selection is actually open. Passed unconditionally, the
                        // hamburger would be a close button on an inbox with nothing ticked.
                        onCloseSelection = onClearSelection.takeIf { selecting },
                    )
                }
                Column(modifier = Modifier.fillMaxSize()) {
                    if (sidePane == null) {
                        chromeRow()
                        mailColumn(Modifier.weight(1f).fillMaxWidth())
                    } else {
                        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            Column(
                                modifier = Modifier
                                    .then(
                                        when (split) {
                                            GridlinkPaneSplit.FIXED_LIST ->
                                                Modifier.width(GridlinkDimens.listPaneWidth)

                                            GridlinkPaneSplit.FIXED_DETAIL,
                                            GridlinkPaneSplit.EVEN,
                                            -> Modifier.weight(1f)
                                        },
                                    )
                                    .fillMaxHeight(),
                            ) {
                                Box(
                                    // Measured, not assumed: the row's height moves with the font
                                    // scale and with whether the sync chip is showing, and the pane
                                    // beside it has to clear exactly as much as it actually took.
                                    modifier = Modifier.onSizeChanged { size ->
                                        chromeHeight = with(density) { size.height.toDp() }
                                    },
                                ) {
                                    chromeRow()
                                }
                                mailColumn(Modifier.weight(1f).fillMaxWidth())
                            }
                            // No divider down the seam. Both panes inset their glass by the same
                            // [GridlinkSpacing.chrome], so the gap between the two panels is already
                            // twice that with the aurora showing through it. The backdrop IS the
                            // separator, and a hairline drawn on top of a 40dp channel of colour
                            // would be a line separating two things that are already demonstrably
                            // apart.
                            // 🔴 ALWAYS composed. There was a `sidePaneCollapsed` flag here that
                            // dropped this pane entirely while it held nothing but its placeholder,
                            // so the calendar's month could take the whole window. Tate's verdict
                            // on that, unfolded: *"clicking calendar while unfolded takes to a
                            // broken view where its stretched across the entire phone."* Two panes
                            // means two panes; a screen that silently becomes one pane when its
                            // selection empties is a layout that moves on its own. The fix for an
                            // empty pane is to put something in it, which is what the calendar now
                            // does (a scrolling agenda), not to delete the pane.
                            Box(
                                modifier = Modifier
                                    .then(
                                        when (split) {
                                            GridlinkPaneSplit.FIXED_DETAIL ->
                                                Modifier.width(GridlinkDimens.detailPaneWidth)

                                            GridlinkPaneSplit.FIXED_LIST,
                                            GridlinkPaneSplit.EVEN,
                                            -> Modifier.weight(1f)
                                        },
                                    )
                                    .fillMaxHeight(),
                            ) {
                                CompositionLocalProvider(
                                    // The chrome row plus whatever else the column stacks above
                                    // its glass. Zeroed on the belowHeader half while there is
                                    // none rather than trusting the measurement: onSizeChanged
                                    // only fires while the box is composed, so a switcher that
                                    // left would strand its last height in [headerHeight] and
                                    // push the pane down a phantom row.
                                    LocalGridlinkPaneHeaderHeight provides
                                        chromeHeight +
                                        if (belowHeader == null) 0.dp else headerHeight,
                                ) {
                                    sidePane()
                                }
                            }
                        }
                    }
                }

                /**
                 * The one compose button, bottom right of the window, always.
                 *
                 * ## 🔴 It used to travel, and that was the bug
                 * The original ask was that it slide: left of the nav pill in one pane, hard right of
                 * the window in two. Tate retracted it after living with it, and the reason is the
                 * one that matters: "when no mail is selected in folded mode, the button is on the
                 * left. when a message is opened, it switches to the right, its just confusing." A
                 * thread's Reply is a *different composable* parked at the far right by
                 * [GridlinkDetailFrame], so opening a message in one pane read as the same button
                 * jumping sides. Both are now at the same corner and neither moves, which is what
                 * made it feel like one control in the first place.
                 *
                 * ## Why it is still drawn here and not in the control row
                 * It floats over whichever pane is under it rather than displacing anything, and in
                 * two panes that right edge belongs to the reading pane, not to [mailColumn]'s fixed
                 * 380dp. A button composed inside the column could never reach past the seam. The
                 * control row still leaves a hole for it in one pane so the nav pill stops short
                 * instead of running underneath.
                 *
                 * The pane scrolls its own content and ends above the window's bottom padding, so
                 * what sits under the button is the tail of the fade, not a line of text.
                 */
                if (sidePane == null) {
                    GridlinkComposeButton(
                        onClick = onCompose,
                        destination = destination,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            // The same margins the control row uses, so the button keeps the nav
                            // pill's baseline. The button and the pill are both
                            // [GRIDLINK_PILL_HEIGHT], so matching the bottom matches the whole line.
                            .padding(end = GridlinkSpacing.chrome, bottom = GridlinkSpacing.chrome),
                    )
                }
            }
        }

        // 🔴 Outside the Column and last, and both halves matter. Outside, because it covers the
        // whole display including the system bars and the Column has already inset itself away from
        // them. Last, because this is a plain Box child with no elevation: paint order is declaration
        // order, and moved one line up it would render underneath the nav pill.
        //
        // It is drawn here rather than in a dialog window on purpose. See GridlinkSlideOutPanel for
        // the three separate ways a dialog got a full-height drawer wrong.
        if (menuOpen) {
            // 🔴 Provided here and not around the whole scaffold. The local tells a panel it may
            // look through the recorded region, and the recorded region is everything above this
            // line; handing it to the content would let something inside the recording read it.
            CompositionLocalProvider(LocalGridlinkBackdrop provides backdrop) {
                GridlinkMenuPanel(
                    account = chrome.config.account,
                    protocol = chrome.config.protocol,
                    accountCount = chrome.config.accountCount,
                    sync = sync,
                    lastSyncedAt = chrome.lastSyncedAt,
                    mode = chrome.mode,
                    followingClock = chrome.followingClock,
                    // 🔴 Does NOT close the panel. Every other row in here is a destination and
                    // closing is the right answer for those; the palette is a thing you judge by
                    // looking at it, and the panel staying up is what lets you tap through all four
                    // and watch the app behind it repaint.
                    onSelectMode = chrome::selectMode,
                    preset = chrome.preset,
                    onSelectPreset = chrome::selectPreset,
                    counts = chrome.config.menuCounts,
                    // Published up by whichever [GridlinkRoot] is composed, not passed down by the
                    // host: the tree is resolved below this point in the tree. See
                    // [GridlinkChromeState.folders].
                    folders = chrome.folders,
                    here = chrome.here,
                    // Both close FIRST, for the same reason every other row does: a drawer left up
                    // over the mailbox it just opened is the app talking over itself.
                    onSelectFolder = {
                        menuOpen = false
                        chrome.routeFolder(it.id)
                    },
                    onManageFolders = {
                        menuOpen = false
                        chrome.routeFolder(null)
                    },
                    unified = chrome.config.unifiedInbox,
                    otherAccounts = chrome.config.otherAccounts,
                    // Same order as the unified rows below, for the same reason: the list has to
                    // be what the user is looking at when it changes to the other account.
                    onSwitchAccount = {
                        menuOpen = false
                        chrome.config.onSwitchAccount(it)
                        chrome.routeInbox()
                    },
                    // Closes first, like every other row, then does BOTH halves: the preference
                    // switch and the trip back to the list. The switch alone would leave the user
                    // on whatever screen the drawer was opened over, watching a list they cannot
                    // see change behind it.
                    onSelectUnified = {
                        menuOpen = false
                        chrome.config.onSelectUnified(it)
                        chrome.routeInbox()
                    },
                    // Leaves the drawer open: the pair leaving it is the answer to the tap.
                    onHideUnified = chrome.config.onHideUnified,
                    // Closes FIRST, then acts. A row that navigates out from under an open drawer
                    // leaves the drawer up over the thing it just opened; and a row wired to
                    // nothing (which most of them still are) then simply dismisses, which is the
                    // honest behaviour for a destination that does not exist yet.
                    onSelect = {
                        menuOpen = false
                        // Drafts, Scheduled and Snoozed are scaffold destinations, not host ones:
                        // Drafts is a folder the scaffold can already open and the other two are
                        // scaffold overlays, and the HOST (which owns onSelectMenu) can reach none
                        // of them. The wish is posted on the chrome holder instead, and whichever
                        // [GridlinkRoot] is composed consumes it. See [GridlinkChromeState.menuRoute].
                        when (it) {
                            GridlinkMenuItem.DRAFTS,
                            GridlinkMenuItem.SCHEDULED,
                            GridlinkMenuItem.SNOOZED,
                            -> chrome.routeMenu(it)
                            else -> Unit
                        }
                        chrome.config.onSelectMenu(it)
                    },
                    onDismiss = { menuOpen = false },
                )
            }
        }
    }
}

/**
 * Dissolves the top and bottom edges of a scrolling region into the panel it sits in.
 *
 * The panel ends above the floating controls rather than scrolling under them, and this fade is
 * what keeps that boundary from reading as a cut. Both edges, not just the bottom: a scrolled list
 * cut dead flat against the panel's top corners is the same hard edge, and one gradient with two
 * soft ends costs the same as one with one.
 *
 * 🔴 Offscreen compositing is required, not a tuning knob. `DstIn` has to punch alpha out of the
 * content's own layer; without it the blend applies straight to the window and takes the panel and
 * the aurora down with it.
 *
 * 🔴 A caller that fades its top edge MUST also carry `contentPadding(top = listFade)`, so the first
 * row can scroll clear of the gradient and be read in full. Skip that and the top row is permanently
 * half transparent at the resting position — not "dissolving into an edge" but simply dimmer than
 * every row below it, which reads as the row being disabled. Where a scroller starts flush under a
 * header rather than at the panel's own corner there is no edge to dissolve into and no room to
 * spend on padding, so pass [fadeTop] = false instead of paying for a fade nothing needs.
 */
fun Modifier.gridlinkEdgeFade(fadeTop: Boolean = true): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val fade = GridlinkDimens.listFade.toPx()
        val height = size.height
        if (height <= fade * (if (fadeTop) 2f else 1f)) return@drawWithContent
        val stop = fade / height
        drawRect(
            brush = Brush.verticalGradient(
                colorStops = arrayOf(
                    0f to if (fadeTop) Color.Transparent else Color.Black,
                    stop to Color.Black,
                    1f - stop to Color.Black,
                    1f to Color.Transparent,
                ),
            ),
            blendMode = BlendMode.DstIn,
        )
    }

/**
 * How far the list slides for a full screen of thread travel.
 *
 * Under a third. The list is not going anywhere, it is being covered, and a back layer that keeps
 * pace with the front one reads as two panels on a conveyor rather than as depth. This is also the
 * number that decides how much of the list is still visible during a back drag, which is the part
 * that tells you where you are about to land.
 */
private const val THREAD_PARALLAX = 0.28f

/**
 * Puts the shared detail travel back at 0 whenever nothing is open and nothing is moving it.
 *
 * 🔴 The fix for *"double-tap during a fling leaves a blank pane until relaunch."* The open paths set
 * an id and launch `animateTo(1f)` as two separate steps, and the only reset was keyed on
 * `detail == null` CHANGING. When the id was set and lost again inside one busy frame (two taps
 * landing while a fling was still settling, a close finishing under a fresh open), `detail` never
 * became non-null, that key never moved, and the entrance ran to 1 with nothing to show: the list
 * parked 28% to the left under the scrim, the right side empty, and every tab inheriting it because
 * the travel is shared. This watches the state itself instead of a transition of it, so any path
 * that ends with nothing open and the travel stopped short of home is put right on the spot.
 *
 * Never fights a real animation: it waits while [progress] is running, and the close paths animate
 * to 0 BEFORE clearing the id, so by the time nothing is open they are already home.
 */
internal suspend fun returnStrandedTravel(
    progress: Animatable<Float, AnimationVector1D>,
    nothingOpen: () -> Boolean,
) {
    snapshotFlow { nothingOpen() && !progress.isRunning && progress.value != 0f }
        .collect { stranded -> if (stranded) progress.snapTo(0f) }
}

/** How dark the list goes once the thread is fully in. Enough to recede, not enough to look off. */
private const val THREAD_RECEDE_SCRIM = 0.34f

/** The thread's cast shadow: how wide it spills onto the list, and how dark it gets at the edge. */
private val THREAD_EDGE_SHADOW = 28.dp
private const val THREAD_EDGE_SHADOW_ALPHA = 0.36f

/**
 * Something that happened OUTSIDE this screen tree and wants a screen: a notification tapped in the
 * shade, a `mailto:` link followed in a browser, a message shared from another app.
 *
 * 🔴 A live channel, not a construction parameter, and that distinction is the whole reason the type
 * exists. [GridlinkRoot]'s `initial…` parameters are `rememberSaveable` KEYS: they seed state once
 * and RE-seed it whenever they change. A request delivered through one of those would be consumed,
 * then cleared by whoever sent it, and the clearing would flip the key back to null and re-initialise
 * the state it had just set — closing the very thread the user tapped the notification to open. The
 * activity is `singleTask`, so these arrive through `onNewIntent` with the tree already up, which is
 * exactly the case a construction parameter cannot serve.
 *
 * Consumed once and acknowledged through `onOpenRequestConsumed`, so a recomposition cannot replay
 * it. Same one-shot contract as [GridlinkMailContent.draftEdit], for the same reason.
 */
@Immutable
sealed interface GridlinkOpenRequest {
    /**
     * Open one message, by [GridlinkMessage.id].
     *
     * [folderId] names the mailbox holding it when that is not the inbox, and it is not optional
     * decoration. 🔴 A message renders only if it is present in one of the lists this scaffold is
     * already holding, and an id from a watched non-inbox folder is in none of them: setting the
     * open id alone would leave an empty pane while the fetch still ran and marked the message READ
     * on the server. Naming the folder loads it first, so there is something to show.
     */
    data class Message(val id: String, val folderId: String? = null) : GridlinkOpenRequest

    /** Open the composer on a draft assembled elsewhere (a `mailto:` link, a share, a quick action). */
    data class Compose(val draft: GridlinkComposeDraft) : GridlinkOpenRequest

    /**
     * Land on one of the four tabs, with nothing panelled over it.
     *
     * The agenda widget's rows use this. Unlike the two above it names a screen rather than a thing
     * on a screen, which is the honest shape for a tap that means "show me my calendar": the widget
     * knows the day it drew, and a row's event has no id this tree can address.
     *
     * 🔴 It has to be a request and not [GridlinkRoot]'s `initialDestination`, for the reason at the
     * top of this interface: the activity is `singleTask`, so a widget tap on a running app arrives
     * through `onNewIntent` with the tree already composed, and a `rememberSaveable` key would be
     * cleared on consumption and bounce the user straight back to the inbox.
     */
    data class Section(val destination: GridlinkDestination) : GridlinkOpenRequest
}

/**
 * Owns which tab is showing and hands off to the screen that answers for it.
 *
 * Deliberately thin: no navigation library, no back stack, no routes. The four destinations are
 * peers with no depth between them, so a back stack would only exist to be popped.
 *
 * The composer is the first thing here with any depth to it, and it is handled as one nullable piece
 * of state rather than as a fifth destination. It is not a peer of the four: you open it FROM one of
 * them and you come back to the one you left. 🔴 It is also drawn OVER the destination rather than
 * instead of it, so the list underneath keeps its scroll position, its selection and its swipe
 * state while you write. Swapping it into the `when` would tear all of that down and rebuild it on
 * close, and the user would come back to the top of a list they were halfway down.
 *
 * ## The thread view landed, and it still is not a back stack
 * The note that used to sit here said it would have to become one. It did not, and the reason is
 * worth keeping: **paint order is the stack**. The thread draws over the destination and the
 * composer draws over the thread, so a composer opened from a thread closes onto the thread, and a
 * composer opened from the list closes onto the list, with no route table and no pop. Back is
 * unambiguous too, because Compose's back handlers are last-registered-first, and last-registered
 * is the innermost thing composed. This holds for exactly as long as the depth stays one screen per
 * layer. A thread that can open another thread is the thing that breaks it.
 *
 * ## The open/close transition
 * One [Animatable] from 0 to 1 drives everything: the thread's slide, the list's parallax, the
 * scrim over the list, and the leading-edge shadow. It is one value and not two animations
 * (an enter and an exit) because the system back gesture has to be able to **scrub** it. A
 * transition built as "play forwards on open, play backwards on close" cannot follow a finger that
 * is halfway through a drag and changes its mind, and following the finger is the whole difference
 * between a screen that feels attached to the gesture and one that feels like it is reacting to it.
 *
 * That also settles which way the thread enters. It has to arrive along the same axis the back
 * gesture pulls it out on, or the two halves fight: a thread that expands out of the tapped row and
 * then slides off to the right on back is two unrelated animations sharing a screen.
 */
@Composable
fun GridlinkRoot(
    modifier: Modifier = Modifier,
    initialDestination: GridlinkDestination = GridlinkDestination.INBOX,
    initiallyExpanded: Boolean = false,
    initiallySelected: Set<String> = emptySet(),
    initialSearchExpanded: Boolean = false,
    initialSwipeId: String? = null,
    initialSwipeFraction: Float = 0f,
    initialCalendarView: GridlinkCalendarView = GridlinkCalendarView.MONTH,
    initialFolderActionId: String? = null,
    initialFolderStage: GridlinkFolderStage = GridlinkFolderStage.SHEET,
    initialCreateUnder: String? = null,
    initialDragFolderId: String? = null,
    initialDropTargetId: String? = null,
    initialScrubLetter: Char? = null,
    initialCompose: GridlinkComposeRequest? = null,
    initialUndoFrame: GridlinkUndoFrame? = null,
    demoRecycle: Boolean = false,
    initiallyEmpty: Boolean = false,
    initiallyLoading: Boolean = false,
    initialOpenId: String? = null,
    /**
     * A signature verdict to draw on the open sample message, or null.
     *
     * 🔴 Harness-only, and ignored the moment [mail] is supplied: with a repository behind the
     * screen the verdict must come from a real check of a real message, and nothing else may be
     * able to put a shield above someone's mail. It exists because [GridlinkSignedRow] is drawn
     * only for signed mail, so with no account there is no route to it at all, and a row nobody can
     * look at is a row nobody reviews. See the gallery's `--es signed` extra.
     */
    sampleSigned: GridlinkSigned? = null,
    /**
     * An invitation to draw on the open sample message, or null. [sampleSigned]'s twin, with the
     * same 🔴: ignored whenever [mail] is supplied, because a card offering to RSVP to a meeting
     * that does not exist is worse than no card.
     */
    sampleInvite: GridlinkInvite? = null,
    /**
     * The contact whose card is already open, by [GridlinkContact.id].
     *
     * The Contacts tab's equivalent of [initialOpenId], and it shares [initialOpenFraction] with it
     * because the two can never be open at once: the destination decides which detail exists, and
     * one destination is showing at a time.
     */
    initialContactId: String? = null,
    /**
     * The appointment whose card is already open, by [GridlinkEvent.id].
     *
     * The Calendar tab's equivalent of [initialOpenId], sharing [initialOpenFraction] with the other
     * two for the same reason: one destination shows at a time, so at most one detail exists.
     */
    initialEventId: String? = null,
    /**
     * The mailbox whose message list is already open, by [GridlinkFolder.id].
     *
     * The Folders tab's equivalent of [initialOpenId]. ⚠️ Distinct from [initialFolderActionId],
     * which opens the long-press sheet ON a folder rather than opening the folder: one is a frame of
     * the rename flow, the other is a frame of the mail inside a mailbox.
     */
    initialFolderId: String? = null,
    initialOpenFraction: Float = 1f,
    /**
     * Harness override for §7's layout: true forces two panes, false forces one, null measures.
     *
     * ⚠️ Screenshot affordance only. The emulator can be folded and unfolded from the command line,
     * but a capture of the two-pane layout should not depend on the AVD being in the right posture
     * at the right moment, and the compact layout has to stay capturable on a device that is already
     * wide. Nothing in the shipping app passes this.
     */
    forceTwoPane: Boolean? = null,
    /**
     * What the send button does.
     *
     * Defaults to [GridlinkNullSender], which refuses: a screen tree rendered with nothing behind it
     * must not be able to claim it sent mail. The gallery supplies [GridlinkOutboxSender] when the
     * shared account store has an account in it.
     */
    sender: GridlinkSender = GridlinkNullSender,
    /**
     * What the composer's attach button does, or null in a build with no files behind it.
     *
     * 🔴 Must be the same instance [sender] was built with. It holds the staged file behind each
     * chip, and a sender looking at a different one refuses every attached send.
     */
    attacher: GridlinkAttacher? = null,
    /**
     * What the new-event form's Save button does.
     *
     * Defaults to [GridlinkMemoryCalendarWriter], which keeps the event for the run. Unlike [sender]
     * the default is not a refusal, and [GridlinkCalendarWriter] explains why: nobody is on the other
     * end of an appointment that only ever existed on this device.
     */
    calendarWriter: GridlinkCalendarWriter = GridlinkMemoryCalendarWriter,
    /**
     * What the contact form's Save button does, for both a new card and an edit.
     *
     * Defaults to [GridlinkMemoryContactWriter] for exactly [calendarWriter]'s reason: a card kept
     * for the run is honest in a build with no server, and refusal is reserved for send.
     */
    contactWriter: GridlinkContactWriter = GridlinkMemoryContactWriter,
    /**
     * Fetch and open a file hung off an appointment, or null when nothing can.
     *
     * 🔴 Null is the default and it is a refusal, [sender]'s kind rather than [calendarWriter]'s: an
     * attachment is bytes that live on a server, and a tree rendered over nothing has no credentials
     * to ask for them with. [GridlinkEventScreen] draws the chip either way and makes it inert here,
     * which is the honest shape for a sample event with no file behind it.
     */
    onOpenEventAttachment: ((GridlinkAttachment) -> Unit)? = null,
    /**
     * Ask whether the server will manage files for one appointment, or null when nothing can ask.
     *
     * Three separate parameters rather than one writer object, because they are three different
     * refusals: a build with no server can answer none of them, and a build with a server can still
     * find an event the server has no URL for. Null on all three is the sample's case and the
     * default, and [GridlinkEventScreen] then draws no attach control at all.
     */
    eventAttachmentsSupported: (suspend (GridlinkEvent) -> Boolean)? = null,
    /** Pick a file and hand it to the server for one appointment. See [eventAttachmentsSupported]. */
    onAttachEventFile: ((GridlinkEvent) -> Unit)? = null,
    /** Ask the server to take a file back off one appointment. See [eventAttachmentsSupported]. */
    onRemoveEventAttachment: ((GridlinkEvent, GridlinkAttachment) -> Unit)? = null,
    /**
     * Take an event off the calendar, or null when nothing behind this tree can, in which case the
     * event card has no Delete. The caller holds the real delete back until [undoEventDelete]'s bar
     * has run out, so this must hide the event at once and must not touch the server yet.
     */
    onDeleteEvent: ((GridlinkEvent, GridlinkEventEditScope) -> Unit)? = null,
    /** The event delete being held back, or null. */
    undoEventDelete: GridlinkUndoEventDelete? = null,
    /** Drop the held delete: the event goes back on the calendar, having never left the server. */
    onUndoEventDelete: () -> Unit = {},
    /** The time to ask has run out, so the delete goes to the server now. */
    onUndoEventDeleteExpired: () -> Unit = {},
    /** RSVP directly on an invited calendar event ("ACCEPTED", "TENTATIVE", "DECLINED"). */
    onRespondToEventInvite: ((GridlinkEvent, String) -> Unit)? = null,
    /**
     * The account's mail, or null to draw [GridlinkSample]'s. See [GridlinkMailContent], including
     * the 🔴 on why null is not the same as an empty inbox.
     */
    mail: GridlinkMailContent? = null,
    /**
     * What to do about a filing, a mark-read or a mark-unread the user just asked for.
     *
     * Defaults to a no-op for [sender]'s reason: a tree rendered over nothing must not be able to
     * act as though there is a mailbox behind it. With the sample, rows still animate out and the
     * actions go nowhere, which is exactly what a sample should do.
     */
    onMailAction: (Set<String>, GridlinkMailAction) -> Unit = { _, _ -> },
    /** Mail just deleted that can still be brought back, or null. Set once the server has moved it. */
    undoDelete: GridlinkUndoDelete? = null,
    /** Put the mail in [undoDelete] back where it was. */
    onUndoDelete: () -> Unit = {},
    /** The time to ask has run out; the mail stays in the Trash and the offer goes away. */
    onUndoDeleteExpired: () -> Unit = {},
    /**
     * Fetch the body of the message just opened. Called on every open, including re-opens.
     *
     * ⚠️ Also what marks the message read on the server, because that is what opening a message
     * means. The list marks its own row read on the tap for the animation's sake; the durable half
     * happens here.
     */
    onOpenMail: (String) -> Unit = {},
    /**
     * What the search pill currently says, reported on every keystroke, with the one folder to look
     * in or null for all mail.
     *
     * Whoever supplies [mail] answers by filling [GridlinkMailContent.search]; the pacing (trim,
     * debounce, cancellation) belongs entirely to that side. Defaults to a no-op because the
     * sample needs no reporting: with [mail] null the list filters its own fixtures, which is
     * honest there and only there — the fixtures are the whole mailbox, so a local filter really
     * does search everything.
     */
    onSearchQuery: (query: String, folderId: String?) -> Unit = { _, _ -> },
    /** Reports whether the inbox search bar is expanded, so address-only filters can search too. */
    onSearchOpenChange: (Boolean) -> Unit = {},
    /**
     * A conversation row's count pill was tapped: unfold that thread, or fold it back.
     *
     * Forwarded to the inbox list and no further. The folder panel deliberately does not get it:
     * it is a place you go to see what is IN a folder, and collapsing there would answer a question
     * nobody asked it. Whoever supplies [mail] answers by filling [GridlinkMailContent.threads],
     * and the no-op default is what leaves the pill undrawn in the sample and the gallery.
     */
    onToggleThread: (String) -> Unit = {},
    /**
     * Which quick filters the inbox has lit, reported on every tap.
     *
     * Forwarded to [GridlinkMessageListScreen] and no further: nothing else in the app is narrowed
     * by them. Whoever supplies [mail] does the narrowing in SQL; this is only the report. Defaults
     * to a no-op for [onSearchQuery]'s reason, and the sample filters its own fixtures.
     */
    onFilter: (MailFilter) -> Unit = {},
    /** A new order was picked for the inbox list. Whoever supplies [mail] sorts and remembers it. */
    onSortInbox: (SortOrder) -> Unit = {},
    /** The same for one folder, by its mailbox id. */
    onSortFolder: (String, SortOrder) -> Unit = { _, _ -> },
    /** Screen-capture hook: the inbox opens with these chips already lit. */
    initialFilter: MailFilter = MailFilter.none,
    /**
     * Remember, or forget, that a sender's remote images may load.
     *
     * A parameter rather than a field on [GridlinkMailContent] because that class is `@Immutable`
     * and a lambda inside it would recompose every row on each emission. The standing permission
     * itself arrives as [GridlinkMailContent.imageAllowlist].
     *
     * Defaults to a no-op for [onMailAction]'s reason. Over the sample, "Always" then reads as a
     * button that does nothing, which is the honest outcome: there is no store to write to.
     */
    onAllowImages: (sender: String, allowed: Boolean) -> Unit = { _, _ -> },
    /**
     * Open the tapped attachment in a viewer, or null when nobody behind this screen can.
     *
     * 🔴 Nullable where the neighbours are no-ops, and the difference is drawn: the thread's chips
     * are CLICKABLE only when this is non-null. A no-op default would render every sample chip as a
     * button that highlights under the thumb and then does nothing, which is the exact thing the
     * chip's own doc used to forbid. Null keeps the fixture chips the labels they have always been.
     */
    onOpenAttachment: ((GridlinkAttachment) -> Unit)? = null,
    /**
     * Write the tapped attachment to a document the user picks, or null when nobody behind this
     * screen can. Null for [onOpenAttachment]'s reason, and with the same effect: the save button
     * is not drawn at all rather than drawn dead.
     */
    onSaveAttachment: ((GridlinkAttachment) -> Unit)? = null,
    /**
     * Answer the open message's meeting invitation, or null when nobody behind this screen can send
     * one. Null for [onOpenAttachment]'s reason: over the sample there is no account to reply AS, so
     * the card shows the event and no buttons rather than buttons that answer nobody.
     */
    onRespondToInvite: ((partstat: String) -> Unit)? = null,
    /** Hand that event to the phone's calendar app, or null. */
    onAddToCalendar: (() -> Boolean)? = null,
    /** Hand the raw invitation file to whatever can open it, or null. */
    onOpenInvitation: (() -> Unit)? = null,
    /** Send the open message's read receipt, or null when there is no account to send it from. */
    onSendReceipt: (() -> Unit)? = null,
    /**
     * Put a tag on a message, or take it off, or null when nobody behind this screen can.
     *
     * Nullable for [onOpenAttachment]'s reason and with the same effect: over the sample there is no
     * mailbox to write a keyword to, so the thread does not offer Tags at all rather than offering a
     * picker whose ticks are forgotten as soon as the sheet closes.
     */
    onSetTag: ((emailId: String, keyword: String, applied: Boolean) -> Unit)? = null,
    /** Open Settings at the tag manager, or null when there is no Settings to open. */
    onManageTags: (() -> Unit)? = null,
    /**
     * Fetch a message's raw headers by its row key, or null when there is no server to ask (the
     * gallery), which hides View headers. A row key for [onSetTag]'s reason: in the unified inbox
     * it names the account the message came from.
     */
    onLoadHeaders: (suspend (emailId: String) -> List<GridlinkHeader>)? = null,
    /**
     * Fetch what a reply needs from the original (everyone on it, its Message-ID and References) by
     * its row key, on the account it belongs to. Null in the gallery, where a reply is addressed
     * from the row alone and carries no threading.
     */
    onLoadReplyOriginal: (suspend (rowKey: String) -> GridlinkReplyOriginal)? = null,
    /**
     * The composer's From choices, active account first. Empty in the gallery, which hides the From
     * line. See [GridlinkComposeScreen]'s parameter of the same name.
     */
    fromChoices: List<GridlinkFromAccount> = emptyList(),
    /**
     * The account's mailboxes, or null to draw [GridlinkSampleTree]'s. See [GridlinkFolderContent].
     */
    folders: GridlinkFolderContent? = null,
    /**
     * Create, rename or destroy a mailbox on the server.
     *
     * Defaults to a no-op for [onMailAction]'s reason. With the sample, the tree still rewrites
     * itself locally and nothing leaves the device.
     */
    onFolderEdit: (GridlinkFolderEdit) -> Unit = {},
    /**
     * File the selected messages into the mailbox the user picked, by id.
     *
     * 🔴 Separate from [onMailAction] because [GridlinkMailAction] is an enum and a move has a
     * destination. The enum's own MOVE case is still what the thread view reports, and still has
     * nowhere to go; this is the path with an answer, and it is only ever called after the picker
     * has been shown and a folder tapped. Nothing infers a mailbox on the user's behalf.
     *
     * The id is a [GridlinkFolder.id], which for a real account is the JMAP mailbox id, so it can go
     * straight to the server. Defaults to a no-op for [onMailAction]'s reason.
     */
    onMove: (Set<String>, String) -> Unit = { _, _ -> },
    /**
     * Ask this sender to stop, by the method their own header offered.
     *
     * 🔴 Separate from [onMailAction] for the same reason [onMove] is: [GridlinkMailAction] is an
     * enum and an unsubscribe has a payload. The enum's UNSUBSCRIBE case is still reported alongside
     * this one and still does the filing — this is only the half that leaves the device.
     *
     * ⚠️ **The one callback here that talks to a stranger.** Everything else in this scaffold
     * rearranges mail already on the phone; this makes a request to a host named by the message. The
     * confirmation in front of it is not a formality (see [GridlinkThreadScreen]), and the
     * implementation must not carry the account's credentials or cookies to it. Defaults to a no-op
     * for [onMailAction]'s reason: with the sample, nothing leaves the device.
     *
     * Never called for a [GridlinkUnsubscribe] whose only method is a `mailto:` — that one opens
     * this app's own composer instead, because a draft the reader can read and send is not a request
     * anyone else needs to make on their behalf.
     */
    onUnsubscribe: (GridlinkUnsubscribe) -> Unit = {},
    /**
     * Which mailbox the user has open, by id, or null when the panel is closed.
     *
     * 🔴 A report, not a request. The scaffold owns [openFolderId] because folding destroys the
     * activity and the id has to be saved; this is how whoever supplies [folders] learns which
     * mailbox to point its window at. Called on the tap AND on the close, because a folder list left
     * observing after the panel shut is a Room query and a folder fetch nobody is looking at.
     */
    onOpenFolder: (String?) -> Unit = {},
    /**
     * The account's appointments, or null to draw [GridlinkSampleTree]'s. See
     * [GridlinkCalendarContent], including the 🔴 on why null is not the same as an empty calendar.
     */
    calendar: GridlinkCalendarContent? = null,
    /**
     * The account's address book, or null to draw [GridlinkSampleContacts]'. See
     * [GridlinkContactContent].
     */
    contacts: GridlinkContactContent? = null,
    /**
     * The signed-in account's own domain, used to tell an internal appointment from one with an
     * outside party. Defaults to the sample's, which is what a `@Preview` wants.
     */
    ownDomain: String = GridlinkSample.OWN_DOMAIN,
    /**
     * The account's scheduled sends, or null to draw the sample's. Same null contract as [mail]:
     * null means "nothing behind this screen", not "nothing waiting".
     */
    scheduled: GridlinkScheduledContent? = null,
    /**
     * Cancel one scheduled send, by [GridlinkScheduledSend.id]. Cancelling before the send time is
     * a local row delete — nothing has reached the server yet — which is why the row can promise it.
     */
    onCancelScheduled: (Long) -> Unit = {},
    /**
     * The account's snoozed mail, or null to draw the sample's. Same null contract as [mail].
     */
    snoozed: GridlinkSnoozedContent? = null,
    /**
     * Put a message away until a moment. The scaffold decides WHICH moment (the sheet is its own)
     * and hands over the answer; the caller writes the row and arms the worker.
     *
     * 🔴 The first argument is a ROW key, the same opaque string every other list action carries,
     * NOT an account/id pair: in the unified inbox it arrives account-qualified and only the host
     * knows how to undo that (`GridlinkRowKey.decode`). Taking a [GridlinkSnoozedKey] here would
     * make this screen invent an account, and two of Tate's accounts share message ids.
     */
    onSnooze: (String, Long) -> Unit = { _, _ -> },
    /** Wake a snoozed message now: drop the snooze, disarm its worker, let the message reappear. */
    onWakeSnoozed: (GridlinkSnoozedKey) -> Unit = {},
    /**
     * Open the draft with this server id in the composer, or clear the request with null.
     *
     * 🔴 A round trip, not a callback that returns the draft: the body has to be fetched, so the
     * answer arrives later as [GridlinkMailContent.draftEdit] and the scaffold opens the composer
     * when it does. Null is the scaffold acknowledging the delivery, so a draft edited, closed and
     * tapped again is a fresh request rather than a stale answer replaying.
     */
    onEditDraft: (String?) -> Unit = {},
    /**
     * Permanently destroy everything in the mailbox with this id, or null when nothing can.
     *
     * 🔴 Null is the debug gallery's answer and it is why this is nullable rather than a no-op
     * default: [GridlinkFolderMailScreen] hides the Empty button entirely when nothing is wired,
     * so the sample tree shows a Trash you can read and not one with a live-looking button that
     * silently does nothing.
     */
    onEmptyFolder: ((String) -> Unit)? = null,
    /**
     * A message or a draft arriving from outside the app while this tree is already composed. See
     * [GridlinkOpenRequest] for why this cannot be one of the `initial…` parameters above.
     */
    openRequest: GridlinkOpenRequest? = null,
    /**
     * Acknowledge [openRequest]. Called the moment it has been acted on, so the same tap cannot
     * re-open a thread the user has since backed out of.
     */
    onOpenRequestConsumed: () -> Unit = {},
    /**
     * Which actions the open message's bottom bar offers, from Settings.
     *
     * Defaults to [ThreadToolbarAction.DEFAULTS], which is the bar as it shipped, so a `@Preview` and
     * the debug gallery draw the same three buttons a reader with untouched settings sees. See
     * [GridlinkThreadScreen] for how the set becomes a bar plus a More sheet.
     */
    toolbarActions: Set<ThreadToolbarAction> = ThreadToolbarAction.DEFAULTS,
) {
    var destination by rememberSaveable(initialDestination) { mutableStateOf(initialDestination) }

    // The ticked messages, held HERE and not in the list that draws them.
    //
    // 🔴 Two separate reasons, and the screen only gets both if the state lives at this level.
    //
    // Saved, not merely remembered, because the selection has to survive the fold and neither
    // activity declares `configChanges`: unfolding recreates the activity, and without a saver
    // selecting eleven messages and opening the phone to deal with them clears all eleven at the
    // hinge, silently, with the toolbar folding away as if the user had cancelled.
    //
    // Owned by the scaffold, and not by the list that draws it, because `when (destination)` below
    // swaps whole composables with no `SaveableStateHolder` under it: a selection held one level down
    // is destroyed the instant the destination changes, silently. Tate asked for back to work
    // "from any screen", and a selection that cannot outlive the screen it was made on cannot be
    // answered from another one.
    //
    // ⚠️ Worth knowing before trusting that sentence: today the destination CANNOT change while a
    // selection is live. The nav pill morphs into the selection action bar, and the menu panel does
    // not navigate, so the inbox list is the only screen a selection can currently exist on. The
    // hoist and the `destination` line in the back handler below are a guarantee held in advance, not
    // a path anybody can walk right now. They are here so that the day the pill stays live during a
    // selection, this behaves the way it was asked to instead of losing eleven ticks to a tab tap.
    //
    // A Set has no built-in Saver because a Bundle has no set type. It survives as a list and comes
    // back as a set, which is lossless here (these are ids, so order was never information).
    // ⚠️ The saver wraps the MutableState, not the Set. `rememberSaveable { mutableStateOf(x) }`
    // auto-wraps only when it is left to pick the saver itself; hand it one and it is handed the
    // state holder, so a saver written over `Set<String>` type-checks nowhere useful.
    var selectedIds by rememberSaveable(
        initiallySelected,
        saver = listSaver<MutableState<Set<String>>, String>(
            save = { it.value.toList() },
            restore = { mutableStateOf(it.toSet()) },
        ),
    ) { mutableStateOf(initiallySelected) }

    // Not `rememberSaveable`: a request holds contacts and attachments, which is a parcelable
    // saver's worth of work for state that a real build will own outside the UI anyway.
    //
    // 🔴 One nullable request, and the opening state travels INSIDE it. Focus and the schedule sheet
    // used to be parameters of this function, which meant a gallery launch that asked for the sheet
    // put every subsequently opened composer on the sheet too, including the one the compose button
    // opens. See [GridlinkComposeRequest].
    // Activity/NavBackStackEntry-scoped ViewModel + SavedStateHandle session so folding, unfolding,
    // or rotating the device keeps the composer open with every live edit intact.
    val composeSession = rememberGridlinkComposeSession(initialCompose)
    val composing = composeSession.composing

    // The Scheduled overlay, opened from the drawer. Saveable where `composing` is not, because it
    // is one boolean: surviving the fold costs nothing here, and losing the screen at the hinge
    // would be losing the very list the user unfolded the phone to read.
    var scheduledOpen by rememberSaveable { mutableStateOf(false) }

    // The Snoozed overlay, on the same terms and for the same reasons.
    var snoozedOpen by rememberSaveable { mutableStateOf(false) }

    // Which message the snooze sheet is currently asking about, null when it is shut. The row key
    // rather than a boolean: the sheet is opened from a thread and from a swipe, and the one thing
    // it must never do is snooze whatever happens to be open instead of what was tapped.
    var snoozing by remember { mutableStateOf<String?>(null) }

    // The custom pick, one rung further out: the date sheet, then the time sheet for that date.
    // Held apart from `snoozing` because the message survives both, and folding them together is
    // how the second sheet ends up not knowing what it is scheduling.
    var snoozePickingDate by remember { mutableStateOf(false) }
    var snoozeDate by remember { mutableStateOf<LocalDate?>(null) }

    // §6c's undo window. Lives here rather than in the composer for the obvious reason: the composer
    // is gone by the time the bar is up. It is the same shape as `composing` — one nullable value
    // that is the whole of the state — and the two are mutually exclusive by construction, because
    // the only thing that opens the bar is the thing that closes the composer.
    var undoing by remember(initialUndoFrame) {
        mutableStateOf(
            initialUndoFrame?.let { GridlinkUndoSend(GRIDLINK_UNDO_SAMPLE, nonce = 0) },
        )
    }
    var undoNonce by remember { mutableIntStateOf(0) }

    /** Why the last send attempt was refused, shown on the composer that still holds the draft. */
    var sendError by remember { mutableStateOf<String?>(null) }

    /**
     * The send whose undo window is currently open, and how to take it back.
     *
     * 🔴 A holder rather than a plain lambda, because the row id does not exist yet at the moment
     * the bar appears. [GridlinkSender.enqueue] is a database write and the bar has to be on screen
     * on the send frame, so for the first instants the window is open there is genuinely nothing to
     * cancel. If the user beats the write — ten seconds is long, but a tap at 80ms is not exotic —
     * [undone] is what the write finds when it lands, and it cancels itself. Without it that undo
     * would be silently ignored and the mail would go.
     */
    val pending = remember { GridlinkPendingSend() }

    // ⚠️ Declared here rather than beside the thread-animation state below, because [sendWithUndo]
    // is a local function and Kotlin will not let it close over a val declared after it.
    val scope = rememberCoroutineScope()
    val replyAllFallback = stringResource(R.string.reply_all_original_unavailable)
    // Resolved here for the same reason: the local functions and callbacks below run outside
    // composition, where stringResource cannot be called.
    val queueFailed = stringResource(R.string.gl_list_error_queue_failed)
    val scheduleFailed = stringResource(R.string.gl_list_error_schedule_failed)
    val eventSaveFailed = stringResource(R.string.gl_list_error_event_save_failed)
    val contactSaveFailed = stringResource(R.string.gl_list_error_contact_save_failed)
    val contactDeleteFailed = stringResource(R.string.gl_list_error_contact_delete_failed)
    val draftReopenFailed = stringResource(R.string.gl_list_error_draft_reopen_failed)
    val forwardAttachFailed = stringResource(R.string.gl_list_error_forward_attach_failed)
    val draftSaveFailed = stringResource(R.string.gl_list_error_draft_save_failed)
    val sampleDraftTitle = stringResource(R.string.draft_label)

    /** Send: close the composer, start the clock, keep everything needed to put it back. */
    fun sendWithUndo(request: GridlinkComposeRequest) {
        // 🔴 Refusals are decided before anything closes. See [GridlinkSender.check].
        val refusal = sender.check(request)
        if (refusal != null) {
            sendError = refusal
            return
        }
        sendError = null
        undoNonce += 1
        undoing = GridlinkUndoSend(request, undoNonce)
        composeSession.clear()

        pending.reset()
        scope.launch {
            val cancel = runCatching { sender.enqueue(request) }.getOrElse { failure ->
                // The queue write failed, so nothing is held and nothing will be delivered. Take the
                // bar down and put the draft back with the reason on it: leaving a countdown running
                // over a message that was never queued is the exact lie this change exists to remove.
                undoing = null
                composeSession.open(request)
                sendError = failure.message ?: queueFailed
                return@launch
            }
            // Undone while the write was still in flight: honour it now.
            if (pending.undone) cancel() else pending.cancel = cancel
        }
    }

    /**
     * Schedule: close the composer and queue the message for later, with [sendWithUndo]'s contract.
     *
     * Refusals are decided before anything closes, and every one of send's refusals applies here:
     * a scheduled send is still a send, only at a time when nobody will be looking at an error.
     * No undo bar, because there is no ten-second race to win — the message sits in Scheduled,
     * cancellable from that screen until the moment it goes.
     */
    fun scheduleSend(request: GridlinkComposeRequest, sendAtMillis: Long) {
        val refusal = sender.check(request)
        if (refusal != null) {
            sendError = refusal
            return
        }
        sendError = null
        composeSession.clear()
        scope.launch {
            runCatching { sender.schedule(request, sendAtMillis) }.onFailure { failure ->
                // The row never landed, so nothing will be sent. Reopen with the reason rather
                // than letting the draft evaporate along with the promise to deliver it.
                composeSession.open(request)
                sendError = failure.message ?: scheduleFailed
            }
        }
    }

    // The open thread, and how far in it is. Two pieces of state and not one, because they do not
    // change together: the message arrives on the tap and leaves one animation LATER, and clearing
    // it on the same frame as the close would rip the thread out mid-slide.
    //
    // 🔴 The ID is `rememberSaveable` and the message is derived from it. §7 requires the open
    // thread and the selection to survive the fold, and neither activity in this app declares
    // `configChanges`, so unfolding a Fold DESTROYS and recreates the activity. Anything held in a
    // plain `remember` is gone by the time the second pane exists to show it, so the user would open
    // a message, unfold to read it larger, and land on the placeholder. A [GridlinkMessage] is not
    // parcelable and should not become so for this; the id is the identity, and the sample object
    // resolves it exactly the way a real build would resolve it from the store.
    val colors = GridlinkTheme.colors
    var openId by rememberSaveable(initialOpenId) { mutableStateOf(initialOpenId) }

    /**
     * The open message, once the user has filed it out of the list from somewhere other than the
     * thread itself. Null whenever what is open is still in the list, which is almost always.
     *
     * ## Why the pane empties at all
     * In two panes the list is beside the reading pane rather than under it, so a row can be archived
     * while its message is open. Left alone, the pane goes on showing mail that is no longer in the
     * list it sits next to, and the two halves of one screen then disagree about what exists. So
     * filing the open message empties the pane back to [GridlinkThreadPlaceholder].
     *
     * ## 🔴 Why it empties rather than advancing to the next message
     * Auto-advance is the obvious alternative and it is the same mistake the placeholder exists to
     * avoid: opening a message is not a neutral act. It marks it read, and against a real server it
     * fetches a body and fires whatever the sender embedded in it. Archiving twice quickly would
     * then have read and loaded a message nobody chose. What "next" even means is also decided by
     * the sort order rather than by the user, and during a selection archive of six messages it is
     * effectively arbitrary. If this ever wants to be fast to triage, the honest shape is an
     * explicit "archive and next" control in the pane, where the advance is the thing being tapped.
     *
     * ## 🔴 Why the id is PARKED here rather than thrown away
     * The one-line version of all this is `openId = null`, and it destroys the only fact §6a's undo
     * will need. Undoing an archive has to put the message back in the pane, not leave the reader on
     * a placeholder wondering where it went, and by then nothing would remember what had been there.
     * Kept as its own value, the pane's emptiness is derived and the undo is one assignment:
     * `filedOpenId = null` and the message is back, at the scroll position it already had.
     *
     * `rememberSaveable` for the same reason [openId] is: folding destroys the activity, and a pane
     * that resurrected a filed message on unfold would be a worse bug than the one this fixes.
     *
     * ## ⚠️ This is for removals the USER made, and only those
     * A message that disappears because a background sync found it archived on another device is a
     * different event with a different right answer. Yanking the pane out from under someone who is
     * mid-paragraph is rude, and the app has no business making the reader lose their place over
     * something they did not do: that case wants the message left up with a quiet "archived
     * elsewhere" note on it. Nothing in this fork syncs, so there is no second path to write yet.
     * When there is, it must not come through [GridlinkMessageListScreen]'s `onFiled`.
     */
    var filedOpenId by rememberSaveable(initialOpenId) { mutableStateOf<String?>(null) }

    /**
     * The open contact card, by id, for the same reason [openId] is an id: folding destroys the
     * activity and a [GridlinkContact] is not parcelable.
     *
     * Its own state rather than a shared "open thing", because a message and a contact are open on
     * two different tabs and switching between them must not throw either away. Open a message,
     * flick to Contacts, open somebody, flick back: the thread is still there.
     */
    var openContactId by rememberSaveable(initialContactId) { mutableStateOf(initialContactId) }

    /** The open appointment, by id, for the reason [openContactId] is one: folding destroys the activity. */
    var openEventId by rememberSaveable(initialEventId) { mutableStateOf(initialEventId) }

    /**
     * The day the month grid has selected, reported up by [GridlinkCalendarScreen] so the reading
     * pane can list that day's events instead of saying "Select an event". Null only for the frame
     * or two before the calendar first reports, and on every other tab, where nothing selects a day.
     *
     * ⚠️ Not saved. The calendar re-reports on arrival, so a fold would only be restoring a value
     * that is about to be overwritten by the screen that owns it.
     */
    var calendarDay by remember { mutableStateOf<LocalDate?>(null) }

    /** Goes up each time the drawer opens an inbox, so the list shows its newest mail. */
    var inboxTopRequest by remember { mutableIntStateOf(0) }

    /** The open mailbox, by id, for the reason the three above are ids: folding destroys the activity. */
    var openFolderId by rememberSaveable(initialFolderId) { mutableStateOf(initialFolderId) }

    /**
     * Which door the open mailbox was walked through, because back has to lead where you came from.
     *
     * 🔴 A mailbox has two entrances now. From the drawer it is a destination in its own right, the way
     * the Inbox is, so leaving it goes to the Inbox; from "Manage folders" it is a row in a tree that
     * is still the thing you were looking at, so leaving it goes back to that tree. Same screen, same
     * state, two exits, and without this the app has to guess — which in practice means the tree
     * appears after a drawer tap, and the "still showing in the left window pane" complaint that
     * started this work comes straight back.
     */
    var folderFromTree by rememberSaveable(initialFolderId) { mutableStateOf(false) }

    /**
     * The folder tree, which [GridlinkFolderScreen] used to own privately.
     *
     * 🔴 It had to come up here the moment a folder could be opened. [openFolderId] is an id, and an
     * id is only useful against the tree the rows are actually drawn from: with the editable copy
     * still down in the tree screen, renaming the open mailbox would retitle its row and leave the
     * panel next to it on the old name, and deleting it would leave the panel showing a folder that
     * no longer exists. One list, resolved in one place, and both of those stop being possible.
     *
     * A plain `remember`, unlike the ids: this is the whole tree and it is a demo edit buffer, so it
     * is the one thing here that legitimately does not survive the activity being destroyed. Nothing
     * writes back to [GridlinkSampleTree], so leaving the app restores the sample either way.
     *
     * 🔴 The SAMPLE's buffer only. When [folders] supplies real mailboxes they win outright and this
     * is never read. There is deliberately no optimistic overlay on a real tree: an edit that fails
     * would leave a renamed row, or a folder that does not exist, sitting in the tree with nothing to
     * correct it, and a mail client that shows you a mailbox the server does not have is worse than
     * one that takes half a second to catch up. `Mailbox/set` re-reads the folder list as part of the
     * write, so the real tree redraws by itself the moment the server has answered.
     */
    var sampleFolderTree by remember { mutableStateOf(GridlinkSampleTree.mailboxes) }
    val folderTree = folders?.tree ?: sampleFolderTree

    // 🔴 The drawer's folder list, stated once, here. The drawer is composed by the scaffold, which
    // is composed by the four screens BELOW this function, so there is no way to pass the tree down
    // to it; it is published onto the chrome holder instead and read from there. A SideEffect and
    // not a plain assignment: writing observable state during composition is what makes a frame
    // depend on the order two composables happened to run in.
    val chromeHolder = LocalGridlinkChrome.current
    SideEffect { chromeHolder.folders = folderTree }

    /**
     * Which branch the folder tree opens on: the real inbox when there is one, else the sample's.
     *
     * Derived rather than remembered, so it fills in the frame the folder list arrives on. The
     * screen turns it into state keyed on the SET, so once the id is known this stops changing and
     * the user's own expansions are theirs from then on.
     */
    val folderInitiallyExpanded = if (folders == null) {
        setOf("inbox")
    } else {
        setOfNotNull(folders.tree.firstOrNull { it.role == GridlinkFolderRole.INBOX }?.id)
    }

    // Tell whoever supplies [folders] which mailbox to read. ONE effect covering both directions,
    // rather than a call beside each of the three places that write [openFolderId]: an id set in
    // one place and cleared in two is exactly how a folder fetch gets left running behind a closed
    // panel. Re-fires on a real change only, so re-opening the same folder does not re-fetch it.
    LaunchedEffect(openFolderId) { onOpenFolder(openFolderId) }

    /**
     * The calendar and the address book, plus whatever was added this run.
     *
     * Two lists and one derived [GridlinkBook] rather than a mutable book, so the value handed down
     * the tree is immutable and changes identity when something is added. That is what makes the
     * `remember(..., book)` keys in the calendar work: a book that mutated in place would be the same
     * object before and after a save, and every cached day list would go on showing the old day.
     *
     * A plain `remember` and not `rememberSaveable`, matching [folderTree]. Both are demo edit
     * buffers, and unfolding a Fold destroys this activity, so a saver would have to parcel events
     * and contacts to preserve state that is deliberately gone at the next launch anyway.
     */
    var addedEvents by remember { mutableStateOf(emptyList<GridlinkEvent>()) }
    /** In-memory event edits by id, [editedContacts]' counterpart for the event edit form. */
    var editedEvents by remember { mutableStateOf(emptyMap<String, GridlinkEvent>()) }
    var addedContacts by remember { mutableStateOf(emptyList<GridlinkContact>()) }
    /** In-memory edits by contact id, [addedContacts]' counterpart for the edit form. */
    var editedContacts by remember { mutableStateOf(emptyMap<String, GridlinkContact>()) }

    /** In-memory deletions by contact id, [editedContacts]' counterpart for the Delete control. */
    var removedContactIds by remember { mutableStateOf(emptySet<String>()) }
    // 🔴 [calendar] and [contacts] are keys too, not just constructor arguments. They change when a
    // sync lands, and a book remembered on the added lists alone would be the same object before and
    // after, so a calendar open on screen would keep drawing the pre-sync month forever.
    val book = remember(
        addedEvents, editedEvents, addedContacts, editedContacts, removedContactIds, calendar, contacts, ownDomain,
    ) {
        GridlinkBook(
            addedEvents, editedEvents, addedContacts, editedContacts, calendar, contacts, ownDomain,
            removedContactIds = removedContactIds,
        )
    }

    /**
     * Which "+" form is open, if any.
     *
     * The same shape as [composing] and mutually exclusive with it by construction: the compose
     * button opens exactly one of the three depending on which destination is showing, so nothing has
     * to keep them apart.
     */
    var creating by remember { mutableStateOf<GridlinkCreation?>(null) }

    /** True while the new-event form's save is on the wire. */
    var savingEvent by remember { mutableStateOf(false) }

    /** Why the last save was refused, shown on the form that still holds the event. */
    var saveError by remember { mutableStateOf<String?>(null) }

    /**
     * Save an event: ask the writer, and only then close the form.
     *
     * ## 🔴 Why nothing is added locally when the writer echoes
     * A real writer stores the event where the calendar is already watching, so it comes back on its
     * own a beat later. Adding it to [addedEvents] as well would put the SAME event on the day twice,
     * from two sources that both believe they are the only one. The memory writer echoes nothing, so
     * there the local copy is the whole of it. [GridlinkCalendarWriter.echoesIntoContent] is what
     * says which, because only the writer knows.
     */
    fun saveEvent(event: GridlinkEvent) {
        savingEvent = true
        // Cleared on the attempt, not on the answer: leaving the previous refusal up while the new
        // attempt runs would have the form contradicting its own disabled Saving button.
        saveError = null
        scope.launch {
            val failure = runCatching { calendarWriter.save(event) }
                .getOrElse { t ->
                    if (t is CancellationException) throw t
                    t.message ?: eventSaveFailed
                }
            savingEvent = false
            if (failure != null) {
                saveError = failure
                return@launch
            }
            if (!calendarWriter.echoesIntoContent) {
                // 🔴 The id is minted HERE, off the ids already issued, because the form cannot
                // know them. See [gridlinkNewId].
                addedEvents = addedEvents +
                    event.copy(id = gridlinkNewId("event", addedEvents.map { it.id }))
            }
            creating = null
        }
    }

    /** The event being edited, or null. The object, not an id, for [editingContact]'s reason. */
    var editingEvent by remember { mutableStateOf<GridlinkEvent?>(null) }

    /**
     * An edit to a repeating event that is waiting on "this event, or all of them?".
     *
     * The EDITED copy, parked between Save and the write. Held here rather than answered inside
     * [GridlinkEventFormScreen] because the form's job ends when it has produced an event; which
     * occurrences that event replaces is the writer's question, and the form has no writer.
     */
    var eventScopeAsk by remember { mutableStateOf<GridlinkEvent?>(null) }

    /** A repeating event whose Delete is waiting on the same question. */
    var eventDeleteAsk by remember { mutableStateOf<GridlinkEvent?>(null) }

    /**
     * Save changes to an event: [updateContact]'s exact contract through
     * [GridlinkCalendarWriter.update]. The edited copy keeps the original's id (the form seeds it
     * from [GridlinkEventFormScreen]'s `initial`), so the shadow map lands on the right event.
     */
    fun applyEventUpdate(edited: GridlinkEvent, editScope: GridlinkEventEditScope) {
        // The event that seeded the form, captured before anything can close it: the writer diffs
        // the two to decide which fields the edit actually touched.
        val before = editingEvent ?: return
        savingEvent = true
        saveError = null
        scope.launch {
            val failure = runCatching { calendarWriter.update(before, edited, editScope) }
                .getOrElse { t ->
                    if (t is CancellationException) throw t
                    t.message ?: eventSaveFailed
                }
            savingEvent = false
            if (failure != null) {
                saveError = failure
                return@launch
            }
            if (!calendarWriter.echoesIntoContent) {
                editedEvents = editedEvents + (edited.id to edited)
            }
            editingEvent = null
        }
    }

    /**
     * Save, with the scope question put first when there is one to put.
     *
     * 🔴 A repeating event does NOT write on the Save tap. Both answers are reasonable and the
     * wrong one is invisible: "moved Thursday's stand-up" and "moved all fifty-two" look the same
     * on the day. So Save raises [eventScopeAsk] and the write happens on the answer. Everything
     * else, which is every event with one occurrence, goes straight through.
     *
     * So does a changed repeat rule: a rule belongs to the whole series and there is no "only this
     * day" version of it, so asking would be offering an answer that cannot be carried out.
     */
    fun updateEvent(edited: GridlinkEvent) {
        val before = editingEvent ?: return
        if (before.repeating && edited.rrule == before.rrule) {
            saveError = null
            eventScopeAsk = edited
            return
        }
        applyEventUpdate(edited, GridlinkEventEditScope.ALL_EVENTS)
    }

    /** The card being edited, or null. The object, not an id: it seeds the form, and the form must
     *  not re-resolve it against a book a mid-edit sync could have just reshaped. */
    var editingContact by remember { mutableStateOf<GridlinkContact?>(null) }

    /** True while a contact save is on the wire — either form, they cannot both be open. */
    var savingContact by remember { mutableStateOf(false) }
    val contactImportContext = LocalContext.current
    var contactImportRunning by remember { mutableStateOf(false) }
    var contactImportStatus by remember { mutableStateOf<String?>(null) }

    /** True while a contact delete is on the wire. Only the edit form can start one. */
    var deletingContact by remember { mutableStateOf(false) }

    /** Why the last contact save was refused, shown on the form that still holds the edit. */
    var saveContactError by remember { mutableStateOf<String?>(null) }

    /**
     * A .vcf file into this account's address book, one card at a time, through the same writer the
     * form uses. Gives up once the server has refused several in a row, since an account with no
     * address book would otherwise make one doomed request per card.
     */
    fun importContacts(uri: Uri, book: List<GridlinkContact>) {
        if (contactImportRunning) return
        contactImportRunning = true
        contactImportStatus = contactImportContext.getString(R.string.gl_list_import_reading)
        scope.launch {
            try {
                val raw = withContext(Dispatchers.IO) { readContactFile(contactImportContext, uri) }
                val plan = withContext(Dispatchers.Default) {
                    planContactImport(
                        raw,
                        existingEmails = book.flatMapTo(HashSet()) { it.emails + it.email },
                        existingNames = book.mapTo(HashSet()) { "${it.given} ${it.family}".trim() },
                    )
                }
                var imported = 0
                var failedInARow = 0
                var firstError: String? = null
                for ((index, edit) in plan.edits.withIndex()) {
                    contactImportStatus = contactImportContext.getString(
                        R.string.gl_list_import_progress,
                        index + 1,
                        plan.edits.size,
                    )
                    val failure = runCatching { contactWriter.create(edit) }.getOrElse { t ->
                        if (t is CancellationException) throw t
                        t.message ?: contactSaveFailed
                    }
                    if (failure == null) {
                        imported++
                        failedInARow = 0
                        if (!contactWriter.echoesIntoContent) {
                            addedContacts = addedContacts +
                                gridlinkContactOf(edit, gridlinkNewId("contact", addedContacts.map { it.id }))
                        }
                    } else {
                        if (firstError == null) firstError = failure
                        if (++failedInARow >= CONTACT_IMPORT_MAX_FAILURES_IN_A_ROW) break
                    }
                }
                contactImportStatus = contactImportSummary(
                    contactImportContext,
                    imported,
                    plan,
                    plan.edits.size - imported,
                    firstError,
                )
            } catch (e: IOException) {
                contactImportStatus = e.message ?: contactImportContext.getString(R.string.gl_list_import_read_failed)
            } finally {
                contactImportRunning = false
            }
        }
    }

    /** Save a new card: [saveEvent]'s exact contract, through [GridlinkContactWriter.create]. */
    fun saveContact(edit: ContactEdit) {
        savingContact = true
        saveContactError = null
        scope.launch {
            val failure = runCatching { contactWriter.create(edit) }
                .getOrElse { t ->
                    if (t is CancellationException) throw t
                    t.message ?: contactSaveFailed
                }
            savingContact = false
            if (failure != null) {
                saveContactError = failure
                return@launch
            }
            if (!contactWriter.echoesIntoContent) {
                addedContacts = addedContacts +
                    gridlinkContactOf(edit, gridlinkNewId("contact", addedContacts.map { it.id }))
            }
            creating = null
        }
    }

    /**
     * Save changes to [contact]. When the writer echoes, the refreshed card arrives back through
     * the address book content (the write path syncs before returning) and the overlay stays
     * empty; the memory writer's copy shadows the original by id instead, see
     * [GridlinkBook.editedContacts].
     */
    fun updateContact(contact: GridlinkContact, edit: ContactEdit) {
        savingContact = true
        saveContactError = null
        scope.launch {
            val failure = runCatching { contactWriter.update(contact.id, edit) }
                .getOrElse { t ->
                    if (t is CancellationException) throw t
                    t.message ?: contactSaveFailed
                }
            savingContact = false
            if (failure != null) {
                saveContactError = failure
                return@launch
            }
            if (!contactWriter.echoesIntoContent) {
                editedContacts = editedContacts + (contact.id to gridlinkContactOf(edit, contact.id))
            }
            editingContact = null
        }
    }

    /**
     * Remove [contact] for good, from the edit form's Delete control (the form has already asked
     * "are you sure"). [updateContact]'s exact shape: a refusal lands on the form's hint line and
     * the form stays open; success closes it and, when the writer does not echo, hides the card by
     * id (see [GridlinkBook.removedContactIds]).
     *
     * The detail pane closes too when it was showing this card: leaving a deleted contact open as
     * the reading pane is how a user taps Edit on something that no longer exists.
     */
    fun deleteContact(contact: GridlinkContact) {
        deletingContact = true
        saveContactError = null
        scope.launch {
            val failure = runCatching { contactWriter.delete(contact.id) }
                .getOrElse { t ->
                    if (t is CancellationException) throw t
                    t.message ?: contactDeleteFailed
                }
            deletingContact = false
            if (failure != null) {
                saveContactError = failure
                return@launch
            }
            if (!contactWriter.echoesIntoContent) {
                removedContactIds = removedContactIds + contact.id
                addedContacts = addedContacts.filterNot { it.id == contact.id }
                editedContacts = editedContacts - contact.id
            }
            editingContact = null
            if (openContactId == contact.id) openContactId = null
        }
    }

    /**
     * Which day the calendar opens pointed at, when something else already decided what is open.
     *
     * 🔴 Captured once and then never moved. Feeding the currently-open event's date in instead would
     * re-point the calendar on every tap and, worse, snap it back to today the moment the card was
     * closed, dragging the user out of whatever month they were reading. This is a starting position,
     * not a binding.
     *
     * ⚠️ The key is "has the calendar got anything in it yet", which is the one change that must be
     * allowed through. With the sample it is true on the first frame and this is a keyless remember in
     * all but name. With a real calendar the events arrive from Room a frame or two later, so a
     * restore-after-fold with an event card open would otherwise look this up against an empty book,
     * find nothing, and drop the user back on the current month with their appointment open.
     */
    val calendarStart = remember(book.events.isNotEmpty()) { openEventId?.let { book.eventById(it)?.date } }

    // The pane's emptiness is derived, never assigned. One place decides whether what is open is
    // still real, so the row highlight, the back handler and the pane cannot end up disagreeing.
    val visibleOpenId = openId?.takeIf { it != filedOpenId }

    /**
     * The open message as the cache currently has it, with the fetched body folded in, or null.
     *
     * The body is merged here rather than carried on the row because it does not arrive with the
     * row: a list fetch returns headers and the body is a second call. 🔴 Merged only when the ids
     * match, per [GridlinkOpenMessage] — a body that lands after the reader has moved on belongs to
     * a message that is no longer on screen, and pasting it under the current sender and subject
     * would look completely convincing.
     */
    val resolvedOpen = visibleOpenId?.let { id ->
        if (mail == null) {
            GridlinkSample.messageById(id)
        } else {
            val row = mail.humans.firstOrNull { it.id == id }
                ?: mail.bundle?.messages?.firstOrNull { it.id == id }
                // 🔴 The open FOLDER is a source too, not just the inbox. A message tapped in
                // Archive or Sent is not in either list above, so without this the id resolves to
                // nothing, `detail` stays null, and the tap does nothing at all with no error
                // anywhere. Safe to read here because opening a message from a folder leaves
                // [openFolderId] set, so the list it came from is still loaded behind the thread.
                ?: folders?.open?.messages?.firstOrNull { it.id == id }
                // 🔴 Search results are a source for the same reason the open folder is: a hit
                // can live anywhere in the account, so it is routinely in none of the lists
                // above, and without this tapping it would silently do nothing. Safe to read here
                // because opening a hit leaves the pill's text (and so the results) in place
                // behind the thread, exactly like the folder list it is standing in for.
                ?: mail.search?.results?.firstOrNull { it.id == id }
            val fetched = mail.open?.takeIf { it.id == id }
            row?.copy(
                body = fetched?.html.orEmpty(),
                attachments = fetched?.attachments.orEmpty(),
                // The paperclip stops being a guess the moment the fetch answers. If it said there
                // is nothing attached, there is nothing attached.
                attachmentPending = row.attachmentPending && fetched == null,
                // Both travel with the body and mean nothing without it. ⚠️ While the fetch is in
                // flight the body is "", which the renderer draws as an empty page either way, so
                // the defaults here are not a claim that the message is plain text.
                bodyIsPlainText = fetched?.plainText == true,
                // 🔴 The one thing here that is about the fetch FAILING rather than the fetch
                // answering. Without it a body that never arrived is indistinguishable from a body
                // still on its way and from a message that is genuinely empty: all three draw the
                // same blank page under a header that looks entirely healthy. See
                // [GridlinkMessage.bodyError].
                bodyError = fetched?.error,
                bodyLoading = fetched == null,
                inlineImages = fetched?.inlineImages.orEmpty(),
                // Travels with the body for the same reason: the `List-Unsubscribe` header comes
                // back on the single-message fetch, so it is null on a row and known once opened.
                // Null while in flight is correct — the action appears when the answer arrives
                // rather than being offered on a guess and then withdrawn.
                unsubscribe = fetched?.unsubscribe,
                // Travels with the body too: the To header comes back on the single-message fetch.
                // Empty while in flight, which the "to" line reads as "fall back to the reader".
                toLine = fetched?.toLine.orEmpty(),
            )
        }
    }

    /**
     * The last message that resolved, so a thread survives its own close animation.
     *
     * 🔴 Not tidiness. With the sample behind it, [GridlinkSample.messageById] resolves an id
     * forever, so a thread being closed by its own Archive button kept its content the whole way
     * off screen. Against a real mailbox the row leaves the cache the instant the archive commits,
     * which is roughly one frame into a slide that lasts twenty, and without this the user watches
     * the message they just archived turn into an empty panel and then slide away.
     *
     * The [takeIf] is what stops it becoming a leak of the wrong message: it only ever stands in for
     * the id that is currently open, so closing the thread properly still empties it.
     */
    var lastOpen by remember { mutableStateOf<GridlinkMessage?>(null) }
    SideEffect {
        if (resolvedOpen != null) lastOpen = resolvedOpen
    }
    val open = resolvedOpen ?: lastOpen?.takeIf { it.id == visibleOpenId }
    // 🔴 Against the book rather than the sample, for the same reason [openFolder] resolves against
    // the live tree below: a contact or an event added this run has to be openable, and an id that
    // only the sample can resolve would make the row you just created the one row that does nothing
    // when tapped.
    val openContact = openContactId?.let(book::contactById)
    val openEvent = openEventId?.let(book::eventById)
    // 🔴 Against the LIVE tree, not the sample. That is what makes deleting the open mailbox empty
    // the panel on its own: the id stops resolving, so `detail` goes null and every consumer of it
    // (both back handlers, the pane, the row highlight) agrees at once without being told.
    val openFolder = openFolderId?.let { folderTree.findFolder(it) }

    /**
     * What is open on the tab that is showing, or null if nothing is.
     *
     * 🔴 Derived from the destination, so a tab with no detail view cannot accidentally inherit
     * another tab's. Everything downstream (the back handlers, the reading pane, the screen drawn
     * over a compact list) asks this one value instead of testing `open != null` and then quietly
     * disagreeing with each other about which tab that was true for.
     */
    val detail: GridlinkDetail? = when (destination) {
        GridlinkDestination.INBOX -> open?.let(GridlinkDetail::Thread)
        GridlinkDestination.CONTACTS -> openContact?.let(GridlinkDetail::Contact)
        GridlinkDestination.CALENDAR -> openEvent?.let(GridlinkDetail::Event)
        // 🔴 A THREAD, not the folder. The folder itself is no longer a detail layer: it is the list
        // pane, exactly as the Inbox is, so what floats over it is the message you tapped in it. The
        // `openFolder != null` guard is what keeps a thread left open in a folder from painting over
        // the bare tree after the folder is closed.
        GridlinkDestination.FOLDERS ->
            if (openFolder != null) open?.let(GridlinkDetail::Thread) else null
    }

    // Seeded from the RESTORED ids rather than from the parameters, so a detail that survived the
    // hinge comes back at rest instead of replaying its entrance across the recreated activity.
    val progress = remember(initialOpenId, initialContactId, initialEventId, initialFolderId) {
        Animatable(
            if (openId == null && openContactId == null && openEventId == null &&
                openFolderId == null
            ) {
                0f
            } else {
                initialOpenFraction
            },
        )
    }

    // 🔴 Travel is shared by every detail view, so it has to be reset when there is nothing open.
    // Without this, opening a thread (which leaves `progress` at 1), switching to Contacts and
    // tapping somebody would run the entrance from 1 to 1: the card would appear with no arrival at
    // all, on the one tab where the animation had never played. Snapping is safe because the close
    // path animates to 0 BEFORE it clears the id, so by the time this fires it is already there.
    LaunchedEffect(detail == null) {
        if (detail == null) progress.snapTo(0f)
    }
    // The effect above only fires when `detail` CHANGES to null. This one covers the case where it
    // never became non-null at all. See [returnStrandedTravel].
    val nothingOpen by rememberUpdatedState(detail == null)
    LaunchedEffect(progress) { returnStrandedTravel(progress) { nothingOpen } }

    /**
     * True while the open message has the whole display: no list, no chrome, no system bars.
     * Tate: *"the mail view, when in either folded or unfolded mode, needs a maximize button
     * (hiding) that blows up the email to literally full screen - with a 'restore' to revert it"*.
     *
     * 🔴 It lives HERE rather than in [GridlinkThreadScreen] because in two panes maximizing is not
     * something the reading pane can do to itself: the list column, the nav pill and the compose
     * button all belong to this scaffold, and they are most of what has to get out of the way.
     *
     * ⚠️ Deliberately NOT persisted anywhere. Maximizing is a decision about the message in front of
     * you, and an app that reopened full screen tomorrow because of one long newsletter today would
     * have turned a gesture into a setting nobody chose.
     */
    var maximized by remember { mutableStateOf(false) }

    /** Drops [target] with no animation. Two panes have nothing to slide, so this is the whole close. */
    fun clearDetail(target: GridlinkDetail?) {
        // 🔴 Every close leaves the mode, and this is the one place all of them pass through. A
        // maximized flag surviving a close would take the NEXT message full screen without being
        // asked, and in two panes it would do it with the list hidden.
        maximized = false
        when (target) {
            is GridlinkDetail.Thread -> openId = null
            is GridlinkDetail.Contact -> openContactId = null
            is GridlinkDetail.Event -> openEventId = null
            null -> Unit
        }
    }

    // 🔴 What is being closed is captured BEFORE the animation, not read after it. The clear happens
    // a few hundred milliseconds later, and reading `detail` then would read whatever tab the user
    // had flicked to in the meantime, closing something they never asked to close.
    fun closeDetail() {
        val closing = detail
        scope.launch {
            progress.animateTo(0f, GridlinkMotion.standard())
            clearDetail(closing)
        }
    }

    // Filing a message from inside the thread. The list owns its own copy of the mail and should
    // keep owning it (see the note on its `humans`/`robots` state), so the thread does not reach in
    // and mutate anything: it posts a request, and the list applies it through the same `remove()`
    // path a swipe uses, which is why the row leaves with the same animation either way.
    var removeRequest by remember { mutableStateOf<GridlinkRemoveRequest?>(null) }
    var removeNonce by remember { mutableIntStateOf(0) }

    /**
     * The open message waiting on a Move destination, or null.
     *
     * ⚠️ An id and not a boolean. The picker is dismissible and the thread stays open behind it, so
     * between raising the sheet and picking a folder the user can reach the back gesture; holding the
     * id means the filing is aimed at the message the sheet was raised ON, not at whatever `detail`
     * happens to say by the time they choose.
     */
    var movingThread by remember { mutableStateOf<String?>(null) }

    /**
     * The message a folder list's long-press is waiting on a destination for, or null.
     *
     * 🔴 A second variable rather than a reuse of [movingThread], because the two are picked from
     * different screens and file by different routes: that one is the OPEN thread and files through
     * [fileOpenThread], which closes the detail layer afterwards. This one is a row in a folder list
     * that is ITSELF the detail layer, so it calls `onMove` directly and leaves the mailbox open.
     * Sharing one variable would mean one of the two pickers doing the other's filing.
     */
    var movingFromFolder by remember { mutableStateOf<GridlinkFolderMove?>(null) }

    // Print is the one thread action that leaves the app's own world and hands a document to the
    // system spooler, so it needs a Context. Read once here rather than at the dispatch site, which
    // is a lambda and not a composable scope.
    val context = LocalContext.current

    /**
     * Files the open message and goes back to the list.
     *
     * 🔴 The order matters and is the opposite of what reads naturally. `closeThread()` starts an
     * animation and returns immediately, so the request is posted first and the list applies it
     * while the thread is still sliding off. The row's collapse therefore happens behind the thread
     * and is over by the time the list is uncovered, instead of a row visibly vanishing under the
     * user's eyes on a screen they just arrived back at.
     *
     * 🔴 Only the inbox list answers a [removeRequest], and only while it is on screen. A message
     * opened from a folder used to post one to nobody: Delete in Archive did nothing at all, and
     * the request sat there until the inbox was next opened and ran it then (GitHub #49). So
     * anywhere else the write goes straight out, and the folder's own list drops the row when the
     * mailbox says it has gone.
     */
    fun fileOpenThread(id: String, action: GridlinkMailAction, moveTo: String? = null) {
        if (destination == GridlinkDestination.INBOX) {
            removeNonce += 1
            removeRequest = GridlinkRemoveRequest(setOf(id), removeNonce, action, moveTo)
        } else if (moveTo != null) {
            onMove(setOf(id), moveTo)
        } else {
            onMailAction(setOf(id), action)
        }
        closeDetail()
    }

    /**
     * Answers the snooze sheet: hands the moment over, shuts the sheet, tidies the pickers.
     *
     * Defined here rather than inside the sheet because the custom pick answers from two sheets
     * further out ([GridlinkTimePickerSheet]), and two copies of this is how one of them ends up
     * leaving `snoozing` set and snoozing the next message the user opens.
     *
     * 🔴 Closes the reading pane only when the snoozed message IS the one being read. A snooze
     * takes the message out of every list, so a pane still sitting on it would be showing mail the
     * app has stopped showing; but the same sheet is raised by a swipe, with a contact card open
     * beside it on two panes, and an unconditional close would shut that instead.
     */
    fun applySnooze(id: String, untilMillis: Long) {
        snoozing = null
        snoozeDate = null
        snoozePickingDate = false
        onSnooze(id, untilMillis)
        if ((detail as? GridlinkDetail.Thread)?.message?.id == id) closeDetail()
    }

    // 🔴 Everything below reads its calendar and address book from here. Provided at the root and
    // not at the two screens that obviously need it: the composer suggests recipients from it, the
    // event card lists what else is on the day, and the reading pane renders inside the scaffold, so
    // a provider placed lower would leave some of those on the sample and some on the book. See
    // [GridlinkBook] for why this is a CompositionLocal at all.
    CompositionLocalProvider(LocalGridlinkBook provides book) {
        BoxWithConstraints(modifier = modifier) {
            // §7's only decision, made here and nowhere else. Everything downstream is handed the answer
            // rather than re-deriving it, so there is exactly one place where "is this wide" is defined.
            val twoPane = forceTwoPane ?: (maxWidth >= GRIDLINK_PANE_BREAKPOINT)

            // 🔴 The travel value is PINNED in two panes rather than bypassed. The reading pane does not
            // slide, it is simply there, but folding the device back to one pane has to land on a thread
            // that is fully in. Left at whatever fraction the last back-drag stopped at, the first fold
            // after a cancelled swipe would show the thread parked half off the screen.
            LaunchedEffect(twoPane, detail) {
                if (twoPane && detail != null) progress.snapTo(1f)
            }

            // A screen-covering surface the back handlers below must not fire underneath. The three
            // of them used to gate on `composing` alone and lean on registration order to lose to
            // the forms' own handlers; order still does the day-to-day work, but it is a property of
            // where things sit in this file, and a form moved during a refactor would silently
            // reorder the ladder. The explicit gate makes the intent survive the move.
            val formOpen = composing != null || creating != null ||
                editingEvent != null || editingContact != null || scheduledOpen || snoozedOpen

            // The drawer's Drafts and Scheduled rows, delivered through the chrome holder because
            // the drawer is composed above this function and dispatches to the HOST, which cannot
            // reach this state. See [GridlinkChromeState.menuRoute] for why it is a channel.
            val chromeState = LocalGridlinkChrome.current
            LaunchedEffect(chromeState.menuRoute) {
                val (item, _) = chromeState.menuRoute ?: return@LaunchedEffect
                when (item) {
                    GridlinkMenuItem.DRAFTS -> {
                        // Drafts is not its own screen: it is the drafts-role mailbox, opened
                        // exactly as tapping it in the folder tree would, so the two routes cannot
                        // drift apart. Resolved by role because a real server names the id.
                        folderTree.flatten()
                            .firstOrNull { it.role == GridlinkFolderRole.DRAFTS }
                            ?.let { drafts ->
                                destination = GridlinkDestination.FOLDERS
                                openFolderId = drafts.id
                                folderFromTree = false
                                // 🔴 No entrance animation any more, and no open thread carried in.
                                // A mailbox is a LIST PANE now rather than a panel that slides over
                                // one, so there is nothing to slide; and `openId` is shared with the
                                // Inbox, so a thread left open there would paint straight over the
                                // mailbox the user just asked for.
                                openId = null
                                progress.snapTo(0f)
                            }
                    }
                    GridlinkMenuItem.SCHEDULED -> scheduledOpen = true
                    GridlinkMenuItem.SNOOZED -> snoozedOpen = true
                    else -> Unit
                }
                chromeState.consumeMenuRoute()
            }

            // The drawer's folder rows, on the same channel and for the same reason. A null id is
            // Manage folders, which is the folder screen itself; an id opens that mailbox exactly
            // the way tapping it in the tree does, so the two routes cannot drift apart.
            LaunchedEffect(chromeState.folderRoute) {
                val (folderId, _) = chromeState.folderRoute ?: return@LaunchedEffect
                destination = GridlinkDestination.FOLDERS
                if (folderId == null) {
                    // 🔴 Clears any open mailbox. Without this, Manage folders lands on the folder
                    // screen with the last-opened mailbox's mail still panelled over it, and the row
                    // the user tapped to go and rename a folder appears to have done nothing.
                    openFolderId = null
                    progress.snapTo(0f)
                } else {
                    openFolderId = folderId
                    // 🔴 From the DRAWER, so back leaves for the Inbox rather than revealing a tree
                    // the user never opened. See [folderFromTree].
                    folderFromTree = false
                    // Same two reasons as the Drafts route above: nothing slides, and the Inbox's
                    // open thread must not follow the user into a different mailbox.
                    openId = null
                    progress.snapTo(0f)
                }
                chromeState.consumeFolderRoute()
            }

            // The merged-inbox pair, on the same channel pattern. It lands on the LIST, so it has
            // to undo everything the two routes above set up: an open mailbox would panel the
            // folder screen over the list, and an open thread belongs to the account (and possibly
            // the very row-key shape) the switch just changed.
            LaunchedEffect(chromeState.inboxRoute) {
                chromeState.inboxRoute ?: return@LaunchedEffect
                destination = GridlinkDestination.INBOX
                openFolderId = null
                openId = null
                inboxTopRequest += 1
                progress.snapTo(0f)
                chromeState.consumeInboxRoute()
            }

            // The other direction: tell the drawer which row is where the user already is, so it
            // can mark it. The overlays win because they cover whatever is under them.
            val here = when {
                scheduledOpen -> GridlinkHere(item = GridlinkMenuItem.SCHEDULED)
                snoozedOpen -> GridlinkHere(item = GridlinkMenuItem.SNOOZED)
                destination == GridlinkDestination.FOLDERS && openFolderId != null ->
                    GridlinkHere(folderId = openFolderId)
                destination == GridlinkDestination.INBOX -> GridlinkHere(inbox = true)
                else -> GridlinkHere()
            }
            SideEffect { chromeState.here = here }

            // The other half of [onEditDraft]'s round trip: the body arrived, open the composer on
            // it. Acknowledged immediately so the answer cannot replay on a later recomposition.
            LaunchedEffect(mail?.draftEdit) {
                mail?.draftEdit?.let { draft ->
                    // 🔴 The files come back before the composer opens, not after. The draft arrives
                    // carrying its id, which makes the next save a REPLACE of the stored copy — so a
                    // composer that opened empty-handed would replace a draft that had a file with
                    // one that has none, silently, on the first character typed.
                    val id = draft.draftEmailId
                    val ready = if (id == null || attacher == null) {
                        draft
                    } else {
                        runCatching { attacher.adopt(id) }.fold(
                            onSuccess = { draft.copy(attachments = it) },
                            onFailure = { failure ->
                                // Could not take the files over, so this composer is no longer
                                // allowed to speak for the stored draft: the id is dropped and the
                                // save becomes a new message. The user gets a second copy to sort
                                // out, which is recoverable. Replacing the original with a copy
                                // missing its attachment is not.
                                sendError = failure.message
                                    ?: draftReopenFailed
                                draft.copy(draftEmailId = null)
                            },
                        )
                    }
                    composeSession.open(GridlinkComposeRequest(draft = ready))
                    onEditDraft(null)
                }
            }

            // A notification tap or a `mailto:` link, arriving while the app is already open. Placed
            // beside the draft round trip above because it is the same shape of thing: something from
            // outside handing this tree a screen to show, once, and being told it was taken.
            //
            // 🔴 The folder is set BEFORE the message. `openFolderId` is what asks for a mailbox to be
            // fetched (see the effect that reports it upward), and a message from a watched folder
            // exists in no list until that fetch lands. Opening the id first would spend the fetch,
            // mark the message read on the server, and show nothing.
            //
            // The message then lands on INBOX with the folder still open behind it, which is not a
            // compromise but the behaviour the folder list already has: tapping a message inside a
            // mailbox switches the destination the same way, so a notification and a tap arrive at the
            // same screen instead of at two that differ only in how you got there.
            // The id whose entrance is waiting on a fetch, or null. See the Message branch below.
            var awaitingOpenTravel by remember { mutableStateOf<String?>(null) }

            LaunchedEffect(openRequest) {
                when (val request = openRequest) {
                    null -> Unit
                    is GridlinkOpenRequest.Message -> {
                        request.folderId?.let { openFolderId = it }
                        destination = GridlinkDestination.INBOX
                        openId = request.id
                        filedOpenId = null
                        onOpenMail(request.id)
                        // Acknowledged before the animation, not after: everything the request asked
                        // for has already been written, and leaving the acknowledgement on the far
                        // side of a suspend point makes it something an interrupted animation can
                        // swallow, which would replay the whole open on the next composition.
                        onOpenRequestConsumed()
                        if (request.folderId != null) {
                            // 🔴 The travel WAITS. A message from a folder resolves only once that
                            // folder's fetch lands, so sliding the thread in now would run the whole
                            // entrance over an empty pane and leave the list sitting dimmed and
                            // shifted behind nothing until the network answered.
                            awaitingOpenTravel = request.id
                        } else if (!twoPane) {
                            // On the screen's own scope, not this effect's. The acknowledgement
                            // above clears `openRequest`, which is this effect's key, so the next
                            // frame cancels the effect: an entrance run here died a frame in and
                            // left the thread open at progress 0, invisible, with the message
                            // already marked read.
                            scope.launch { progress.animateTo(1f, GridlinkMotion.standard()) }
                        }
                    }
                    is GridlinkOpenRequest.Compose -> {
                        composeSession.open(
                            GridlinkComposeRequest(
                                draft = request.draft,
                                // Land on the first field the caller did NOT fill. A `mailto:` names its
                                // recipient, so opening focused on TO would ask the user to retype what
                                // the link already said; a share carries a subject and a body and no
                                // address at all, and that is the one case where TO is the empty field.
                                focus = when {
                                    request.draft.recipients.isEmpty() -> GridlinkComposeField.TO
                                    request.draft.subject.isBlank() -> GridlinkComposeField.SUBJECT
                                    else -> GridlinkComposeField.BODY
                                },
                            ),
                        )
                        onOpenRequestConsumed()
                    }
                    is GridlinkOpenRequest.Section -> {
                        // Everything the mail side may have panelled over the tab, undone first —
                        // the same clean-up the merged-inbox route does above and for the same
                        // reason. Arriving on Calendar with an open thread still slid across it
                        // would show the user the mail they were reading, not the calendar they
                        // just tapped.
                        openFolderId = null
                        openId = null
                        filedOpenId = null
                        progress.snapTo(0f)
                        destination = request.destination
                        onOpenRequestConsumed()
                    }
                }
            }

            // The other half of that wait: the fetch landed, so let the thread travel in now.
            //
            // Keyed on whether there IS a detail rather than on the message itself, because that is
            // the moment the pane has something to draw. The id is re-checked instead of trusted: a
            // user who backs out or opens something else while the fetch is in flight has already
            // been given a screen, and replaying an entrance onto it would be this effect animating
            // somebody else's thread. Both of those flip the key, so the stale wait is dropped on
            // the same pass.
            LaunchedEffect(awaitingOpenTravel, detail != null, twoPane) {
                val waitingFor = awaitingOpenTravel ?: return@LaunchedEffect
                if (waitingFor != visibleOpenId) {
                    awaitingOpenTravel = null
                    return@LaunchedEffect
                }
                if (detail == null) return@LaunchedEffect
                // Two panes need no travel: the effect above this one has already pinned it.
                if (!twoPane) progress.animateTo(1f, GridlinkMotion.standard())
                awaitingOpenTravel = null
            }

            // Back from any other tab returns to the Inbox before it leaves the app. Registered
            // FIRST on purpose: back callbacks fire most-recently-added first, so being composed
            // before every other handler makes this the last resort short of exiting — anything
            // open on the tab (a detail, a selection, the drawer, a search) is peeled off by its
            // own handler before this one can fire.
            BackHandler(
                enabled = destination != GridlinkDestination.INBOX &&
                    detail == null && selectedIds.isEmpty() && !formOpen,
            ) {
                destination = GridlinkDestination.INBOX
            }

            /**
             * Leave an open mailbox, by whichever door it was entered. See [folderFromTree].
             *
             * 🔴 Registered AFTER the tab handler above and BEFORE the detail handlers below, and that
             * is the whole of its behaviour: back callbacks fire most-recently-added first, so an open
             * thread is peeled off first, then the mailbox, and only then does the app go home. Reading
             * a message in Archive and pressing back three times walks that path in the order the user
             * built it, which is the only order that does not feel like the app skipped a screen.
             */
            BackHandler(
                enabled = destination == GridlinkDestination.FOLDERS && openFolderId != null &&
                    detail == null && selectedIds.isEmpty() && !formOpen,
            ) {
                openFolderId = null
                if (!folderFromTree) destination = GridlinkDestination.INBOX
            }

            // The list is out of sight: under the thread in one pane, under a maximized one in two.
            val listCovered = detail != null && (!twoPane || maximized)

            if (twoPane) {
                // A plain BackHandler, because there is nothing to scrub. The list is not underneath the
                // thread here, it is beside it, so a drag that reveals the list by degrees would be
                // revealing something already fully visible. Back empties the reading pane.
                BackHandler(enabled = detail != null && !formOpen) { clearDetail(detail) }
            } else {
                // 🔴 PredictiveBackHandler, not BackHandler. The difference is the whole point of building
                // the open as one scrubable value: this delivers the drag as a flow of progress, so the
                // thread follows the finger and follows it back if the finger changes its mind. Normal
                // completion of the flow means committed; a CancellationException means the user let go and
                // it should go back. The coroutine is still live inside that catch, which is what makes
                // animating from it legal.
                PredictiveBackHandler(enabled = detail != null && !formOpen) { events ->
                    val closing = detail
                    try {
                        events.collect { event -> progress.snapTo(1f - event.progress) }
                        progress.animateTo(0f, GridlinkMotion.standard())
                        clearDetail(closing)
                    } catch (cancelled: CancellationException) {
                        progress.animateTo(1f, GridlinkMotion.standard())
                    }
                }
            }

            // Back leaves the maximized message before it closes the thread.
            //
            // 🔴 Registered AFTER both detail handlers above, and that ordering IS the behaviour:
            // back callbacks fire most-recently-added first, so this outranks them and full screen
            // is peeled off first. Without it, back from a maximized message would close the thread
            // outright, dumping the reader back on the list from a screen that showed no list.
            //
            // A plain BackHandler on the one-pane path too, even though the handler it is shadowing
            // there is predictive: there is nothing to scrub. Leaving full screen brings the chrome
            // and the system bars back in place, it does not slide a screen off the edge, so a drag
            // that peeled the message away would be describing a close that is not happening.
            BackHandler(enabled = maximized && !formOpen) { maximized = false }

            // Back with messages ticked drops the selection and lands on the list, from wherever the
            // user happens to be. Tate: "when multiple mail messages are selected, from any
            // screen, the back swipe should unselect and return to messages list".
            //
            // 🔴 Registered AFTER the two handlers above, and that ordering is the behaviour. Back
            // callbacks fire most-recently-added first, and composition order is addition order, so
            // this one wins over closing an open thread. That is the right precedence: a selection is
            // a mode the user is IN, and the way out of a mode is the first thing back should offer.
            //
            // A plain BackHandler on purpose. Predictive back scrubs a screen off the edge, and
            // nothing here is going anywhere: the tick marks clear and the toolbar morphs back in
            // place. Dragging the list halfway off to say so would be describing the wrong action.
            //
            // ⚠️ Deliberately does NOT close an open thread as well. On one pane a selection cannot
            // coexist with one (a tap toggles a row while selecting, so nothing can be opened), and
            // on two panes the list is already on screen beside it, so there is nothing to return to.
            //
            // The `destination` line is the "from any screen" half, and see the ⚠️ on [selectedIds]
            // before believing it can fire: nothing can currently change the destination while rows
            // are ticked. It costs one assignment and it is the half that would be forgotten.
            BackHandler(enabled = selectedIds.isNotEmpty() && !formOpen) {
                selectedIds = emptySet()
                destination = GridlinkDestination.INBOX
            }

            /** What the thread's action buttons do, wherever the thread is being drawn. */
            val threadActions: (GridlinkMessage) -> (GridlinkThreadAction) -> Unit = { message ->
                fun(action: GridlinkThreadAction) {
                    when (action) {
                        // Every answer to a message goes out from the account it arrived at, which
                        // in the unified inbox is often not the active one. See
                        // [gridlinkSentFromOwner]; the From line can still change it.
                        //
                        // With a host, both read the original first: its Message-ID and References
                        // thread the answer, and reply-all needs everyone who was on it, which the
                        // list row does not carry. A plain reply whose original cannot be fetched
                        // still opens (to the sender, unthreaded); a reply-all says it fell back.
                        GridlinkThreadAction.REPLY, GridlinkThreadAction.REPLY_ALL -> {
                            val all = action == GridlinkThreadAction.REPLY_ALL
                            val rowBuilt = gridlinkSentFromOwner(
                                if (all) gridlinkReplyAllTo(context, message) else gridlinkReplyTo(context, message),
                                message.id,
                            )
                            val load = onLoadReplyOriginal
                            if (load == null) {
                                composeSession.open(rowBuilt)
                            } else {
                                scope.launch {
                                    composeSession.open(
                                        runCatching { load(message.id) }.fold(
                                            onSuccess = { gridlinkAddressedReply(rowBuilt, it, all) },
                                            onFailure = {
                                                if (all) sendError = replyAllFallback
                                                rowBuilt
                                            },
                                        ),
                                    )
                                }
                            }
                        }
                        // 🔴 The files are taken over BEFORE the composer opens, the same way
                        // resuming a draft does it above, and for a related reason. A forward's
                        // chips used to be the reader's own, whose ids are part indexes no attacher
                        // ever minted, so the send refused with "has no file behind it" and the only
                        // way out was to remove and re-attach by hand. [GridlinkAttacher.adopt]
                        // downloads the parts and stages them, which is what makes the chip real.
                        //
                        // Opening only once that lands costs a beat on IMAP (the bytes genuinely
                        // have to come down) and is still the right order: a composer that appeared
                        // instantly and grew its files a second later is a composer you can send
                        // short of what you forwarded.
                        // Like a reply, a forward of mail that arrived at an alias goes out AS the
                        // alias when the account can send as it ([gridlinkFromDeliveredTo], #43).
                        // From the open message's To line rather than a fetch: the body fetch that
                        // put this thread on screen already carried the header.
                        GridlinkThreadAction.FORWARD -> {
                            fun forwardRequest(files: List<GridlinkAttachment> = emptyList()) =
                                gridlinkFromDeliveredTo(
                                    gridlinkSentFromOwner(gridlinkForward(context, message, files), message.id),
                                    message.toLine,
                                    fromChoices,
                                )
                            if (attacher == null || message.attachments.isEmpty()) {
                                composeSession.open(forwardRequest())
                            } else {
                                scope.launch {
                                    composeSession.open(
                                        runCatching { attacher.adopt(message.id) }.fold(
                                            onSuccess = { forwardRequest(it) },
                                            onFailure = { failure ->
                                                // Forwarded WITHOUT the files, and said so. The message
                                                // is still worth sending, and a chip with nothing behind
                                                // it would only block the send a second time.
                                                sendError = failure.message
                                                    ?: forwardAttachFailed
                                                forwardRequest()
                                            },
                                        ),
                                    )
                                }
                            }
                        }

                        // All three file the message and leave, and they no longer do it under the same
                        // name. The note that used to sit here said they were identical code and must not
                        // stay that way: archive moves it, spam moves it AND trains the filter, and
                        // unsubscribe sends a request first. Each now says which one it is, and what
                        // actually happens is decided by whoever receives it.
                        GridlinkThreadAction.ARCHIVE ->
                            fileOpenThread(message.id, GridlinkMailAction.ARCHIVE)

                        GridlinkThreadAction.SPAM ->
                            fileOpenThread(message.id, GridlinkMailAction.SPAM)

                        // Same shape as archive and spam: the message is filed and the reading
                        // session is over. No confirmation, because delete here means Trash, which
                        // is a mailbox the message can be fetched back out of; the only thing in
                        // this app that asks first is Empty, which destroys mail on the server.
                        GridlinkThreadAction.DELETE ->
                            fileOpenThread(message.id, GridlinkMailAction.DELETE)

                        // 🔴 Asks, then files, in that order — the picker is what supplies the
                        // destination, and there is nothing to file until it has. Dismissing the
                        // sheet is a complete outcome that leaves the thread open and writes
                        // nothing, which is the same contract the list's own Move has.
                        GridlinkThreadAction.MOVE -> movingThread = message.id

                        // 🔴 Closes the thread, and it has to. Opening a message is what marks it
                        // read, so a Mark unread that left you looking at it would be undone by the
                        // screen you were looking at. Routed through [fileOpenThread] for the row's
                        // collapse-behind-the-animation ordering even though nothing is being
                        // filed: the row DOES leave an unread-filtered list, and on any other list
                        // the next sync brings it back within the second, unread.
                        GridlinkThreadAction.MARK_UNREAD ->
                            fileOpenThread(message.id, GridlinkMailAction.MARK_UNREAD)

                        // The one action that writes nothing and goes nowhere. The system print UI
                        // comes up over the app and the thread is still there underneath when it is
                        // dismissed, which is what printing something you are reading should do.
                        GridlinkThreadAction.PRINT -> gridlinkPrintMessage(context, message)

                        // Asks first, like Move: the sheet is what supplies the moment, and there
                        // is nothing to put away until it has. Dismissing it writes nothing and
                        // leaves the thread open, which is the same contract Move already has.
                        //
                        // 🔴 The thread is NOT closed here, and that is not an oversight: closing
                        // happens when the sheet answers, in `onPick` below, because a snooze that
                        // ended the reading session on the way to a cancelled sheet would have
                        // thrown away the message for nothing.
                        GridlinkThreadAction.SNOOZE -> snoozing = message.id

                        // 🔴 Straight to [onMailAction], NOT through `fileOpenThread`. Every other
                        // branch here ends the reading session on purpose; this one is a switch on
                        // the message in front of you, and closing the thread under it would be the
                        // app deciding you were done reading because you flagged something to come
                        // back to. The star's own lit state is the whole feedback, so there is
                        // nothing else to show and nowhere else to go.
                        GridlinkThreadAction.STAR ->
                            onMailAction(setOf(message.id), GridlinkMailAction.STAR)

                        GridlinkThreadAction.UNSTAR ->
                            onMailAction(setOf(message.id), GridlinkMailAction.UNSTAR)

                        // 🔴 The one branch that is not a filing. Which of the three things it does
                        // depends on what the sender's own header offered, and the split is here
                        // rather than inside [onUnsubscribe] because only one of the three leaves
                        // the device at all — the mailto path is this app's composer and nothing
                        // more, and handing it to a callback named "unsubscribe" would invite an
                        // implementation that helpfully sent it.
                        GridlinkThreadAction.UNSUBSCRIBE -> {
                            val method = message.unsubscribe
                            when {
                                // No method: the sheet does not offer the row without one, so this
                                // is only reachable if something else dispatched the action. File it
                                // rather than do nothing, which is the visible half of the button.
                                method == null ->
                                    fileOpenThread(message.id, GridlinkMailAction.UNSUBSCRIBE)

                                // A web method, one-click or not. The request goes out and the
                                // message is filed behind it: the reader pressed a button that says
                                // it files the message, and a request that fails does not put the
                                // mail back — they asked to be rid of it either way.
                                method.httpUrl != null -> {
                                    onUnsubscribe(method)
                                    fileOpenThread(message.id, GridlinkMailAction.UNSUBSCRIBE)
                                }

                                // ⚠️ Mailto only, and deliberately NOT filed. Nothing has been sent
                                // yet — the draft is sitting in front of the reader — and archiving
                                // the message now would clear the screen behind a request they may
                                // still abandon. The composer's own send is what completes this.
                                method.mailto != null ->
                                    composeSession.open(
                                        gridlinkSentFromOwner(
                                            gridlinkUnsubscribeDraft(context, message, method.mailto),
                                            message.id,
                                        ),
                                    )

                                // Unreachable: a [GridlinkUnsubscribe] exists only when it carries
                                // at least one of the two. File it rather than swallow the tap.
                                else ->
                                    fileOpenThread(message.id, GridlinkMailAction.UNSUBSCRIBE)
                            }
                        }
                    }
                }
            }

            /**
             * Whatever is open, drawn once. The reading pane and the compact push layer both call this,
             * so the two layouts cannot drift into showing different things for the same state.
             *
             * `embedded` is the pane; the back it wires is never reached there because the pane hides its
             * back button, but it is wired anyway so the parameter is not a lie if something else ever
             * calls into it.
             */
            val detailScreen: @Composable (GridlinkDetail, Boolean) -> Unit = { current, embedded ->
                when (current) {
                    is GridlinkDetail.Thread -> GridlinkThreadScreen(
                        message = current.message,
                        onBack = { if (embedded) clearDetail(current) else closeDetail() },
                        onAction = threadActions(current.message),
                        // 🔴 [GridlinkMessage.address], not `sender`, and lowercased on both sides:
                        // `sender` is a display name. The write half lowercases too, so an address
                        // stored in one case and asked about in another cannot silently miss.
                        // 🔴 The global switch first, then the per-sender allowlist. Blocking off
                        // means every message, so it cannot be expressed by filling the allowlist:
                        // it has to short-circuit it, and it has to leave it intact so turning
                        // blocking back on restores who the reader had already trusted.
                        imagesAlwaysAllowed = mail?.blockRemoteImages == false ||
                            current.message.address.lowercase() in
                            (mail?.imageAllowlist ?: emptySet()),
                        onAlwaysAllowImages = { onAllowImages(current.message.address, it) },
                        onOpenAttachment = onOpenAttachment,
                        onSaveAttachment = onSaveAttachment,
                        // Same id guard as the body merge above: a status line about a message that
                        // is no longer the open one is a caption under the wrong chips.
                        attachmentStatus = mail?.open
                            ?.takeIf { it.id == current.message.id }
                            ?.attachmentStatus,
                        // Same guard again, and here it is the load-bearing one: an invitation drawn
                        // under the wrong message is a meeting the reader could accept by mistake.
                        // The harness fixture is reached only with no repository behind the screen,
                        // so a real mailbox cannot end up drawing an invitation nobody sent.
                        invite = mail?.open?.takeIf { it.id == current.message.id }?.invite
                            ?: sampleInvite.takeIf { mail == null },
                        onRespondToInvite = onRespondToInvite,
                        onAddToCalendar = onAddToCalendar,
                        onOpenInvitation = onOpenInvitation,
                        // Same guard, and it matters as much: a receipt row drawn under the wrong
                        // message would tell one sender you read another's mail.
                        receipt = mail?.open?.takeIf { it.id == current.message.id }?.receipt,
                        onSendReceipt = onSendReceipt,
                        // Same guard, and the worst one to get wrong: a verdict under the wrong
                        // message would vouch for mail nobody checked.
                        signed = mail?.open?.takeIf { it.id == current.message.id }?.signed
                            ?: sampleSigned.takeIf { mail == null },
                        embedded = embedded,
                        maximized = maximized,
                        // 🔴 Null in the debug gallery's own hosting of this screen, but never here:
                        // the scaffold IS the chrome that maximizing hides, so wherever it draws a
                        // thread it can honour the button. See the parameter's doc.
                        onToggleMaximize = { maximized = !maximized },
                        toolbarActions = toolbarActions,
                        // Bound to the message the picker is actually over, so the screen below
                        // never has to be told which mail a keyword belongs to.
                        onSetTag = onSetTag?.let { set ->
                            { keyword, applied -> set(current.message.id, keyword, applied) }
                        },
                        onManageTags = onManageTags,
                        // Bound to the open message for onSetTag's reason.
                        loadHeaders = onLoadHeaders?.let { load -> { load(current.message.id) } },
                    )

                    is GridlinkDetail.Contact -> GridlinkContactScreen(
                        contact = current.contact,
                        onBack = { if (embedded) clearDetail(current) else closeDetail() },
                        // Reading a message means being on the tab that reads messages, so the card sends
                        // you there rather than growing its own thread view. The contact stays open
                        // behind it, so Contacts is where you left it when you come back.
                        onOpenMessage = { message ->
                            destination = GridlinkDestination.INBOX
                            openId = message.id
                            filedOpenId = null
                            onOpenMail(message.id)
                            // Already at 1 in a compact window, because the card that was tapped is
                            // itself fully in. The thread replaces it in place, which is the same swap
                            // the reading pane does when you tap a different row.
                            if (!twoPane) scope.launch { progress.snapTo(1f) }
                        },
                        onWrite = { composeSession.open(gridlinkWriteTo(context, it)) },
                        // The card, not its id: the form seeds from what was on screen when Edit
                        // was tapped, and must not chase a book a sync could reshape mid-edit.
                        onEdit = { editingContact = it },
                        embedded = embedded,
                    )

                    is GridlinkDetail.Event -> GridlinkEventScreen(
                        event = current.event,
                        onBack = { if (embedded) clearDetail(current) else closeDetail() },
                        // Same hand-off the contact card makes, and for the same reason: reading mail
                        // means being on the tab that reads mail. The event stays open behind it, so
                        // Calendar is where you left it when you come back.
                        onOpenMessage = { message ->
                            destination = GridlinkDestination.INBOX
                            openId = message.id
                            filedOpenId = null
                            onOpenMail(message.id)
                            if (!twoPane) scope.launch { progress.snapTo(1f) }
                        },
                        // Swaps the card in place, exactly as tapping a different row in the reading pane
                        // does. 🔴 No animation in either layout: in two panes nothing travels, and in one
                        // the card being replaced is already fully in, so running the entrance would slide
                        // the screen out and back for what is one appointment becoming another.
                        onOpenEvent = { openEventId = it.id },
                        // 🔴 Absent, not disabled, when the writer cannot edit THIS event: the
                        // real CalDAV writer says so per event ([GridlinkCalendarWriter.canUpdate],
                        // which is how a repeating event's day shows no Edit while a one-off does),
                        // and a grey button on an uneditable event is a promise being broken. The
                        // object, not its id, for the contact card's reason above.
                        onEdit = if (calendarWriter.canUpdate(current.event) && current.event.isSelfOrganizer) {
                            { editingEvent = it }
                        } else {
                            null
                        },
                        // The same test as Edit: an event the writer cannot find again cannot be
                        // deleted by it either.
                        onDelete = if (onDeleteEvent != null && calendarWriter.canUpdate(current.event)) {
                            { event ->
                                if (event.repeating) {
                                    eventDeleteAsk = event
                                } else {
                                    onDeleteEvent(event, GridlinkEventEditScope.ALL_EVENTS)
                                    openEventId = null
                                }
                            }
                        } else {
                            null
                        },
                        onOpenAttachment = onOpenEventAttachment,
                        attachmentsSupported = eventAttachmentsSupported,
                        onAttachFile = onAttachEventFile,
                        onRemoveAttachment = onRemoveEventAttachment,
                        onRespondToEventInvite = onRespondToEventInvite,
                        embedded = embedded,
                    )
                }
            }

            // §7's reading pane, or null when the window is compact. All four destinations have a detail
            // view now, so the type stays nullable for the compact case and for whatever gets added next.
            //
            // The label is the test as well as the text. Every destination names what its empty pane is
            // waiting for, and "Select a message" beside a list of people would be the app naming the
            // wrong noun. ⚠️ Folders says "folder" and not "message": the pane holds a mailbox's mail, but
            // what the tree beside it asks you to pick is a mailbox.
            val paneLabel: String = when (destination) {
                GridlinkDestination.INBOX -> stringResource(R.string.gl_list_pane_select_message)
                GridlinkDestination.CONTACTS -> stringResource(R.string.gl_list_pane_select_contact)
                GridlinkDestination.CALENDAR -> stringResource(R.string.gl_list_pane_select_event)
                // 🔴 Two answers on one tab, because the tab now has two screens. Standing in a
                // mailbox the pane is waiting for a message, exactly as it is on the Inbox; standing
                // in the tree it is waiting for a mailbox. One label for both would be wrong half the
                // time, and it is wrong about the only instruction the empty pane gives.
                GridlinkDestination.FOLDERS ->
                    stringResource(
                        if (openFolder != null) {
                            R.string.gl_list_pane_select_message
                        } else {
                            R.string.gl_list_pane_select_folder
                        },
                    )
            }
            val readingPane: (@Composable () -> Unit)? =
                if (twoPane) {
                    {
                        // Tate's rule for editing in two panes: "Editing it will cause only the
                        // right pane to change." So while a contact edit is open the pane holds the
                        // form instead of the card, and Save puts the card back — [updateContact]
                        // nulls [editingContact] on success, no extra wiring. Gated on the contacts
                        // tab so switching tabs mid-edit shows that tab's own detail rather than a
                        // contact form beside a calendar.
                        // The new-contact form lives here too — Tate: "new contact should also
                        // stay in the right pane in unfolded mode. no need for full screen, it
                        // looks weird stretched out." Same CONTACTS gate as the edit form below,
                        // and it wins over an open edit because it is the later tap: the "+" is
                        // still reachable while the pane holds the edit form, and the edit form's
                        // Edit button is not reachable while the pane holds this.
                        val paneCreating = destination == GridlinkDestination.CONTACTS &&
                            creating == GridlinkCreation.Contact
                        val editing =
                            if (destination == GridlinkDestination.CONTACTS) editingContact else null
                        // The calendar's own gate pair, the CONTACTS one's mirror: same tab gate,
                        // same creating-over-editing priority, same reason for both.
                        val creatingEvent = if (destination == GridlinkDestination.CALENDAR) {
                            creating as? GridlinkCreation.Event
                        } else {
                            null
                        }
                        val eventEditing =
                            if (destination == GridlinkDestination.CALENDAR) editingEvent else null
                        if (paneCreating) {
                            GridlinkContactFormScreen(
                                title = stringResource(R.string.gl_list_new_contact),
                                initial = null,
                                onClose = { creating = null; saveContactError = null },
                                onSave = { saveContact(it) },
                                saving = savingContact,
                                failure = saveContactError,
                                embedded = true,
                            )
                        } else if (editing != null) {
                            // Keyed so tapping a different row and then Edit starts a fresh form:
                            // the form seeds its fields once from [initial], and without the key a
                            // recomposition with a different contact would keep the old typing.
                            key(editing.id) {
                                GridlinkContactFormScreen(
                                    title = stringResource(R.string.gl_list_edit_contact),
                                    initial = editing.editSeed,
                                    onClose = { editingContact = null; saveContactError = null },
                                    onSave = { updateContact(editing, it) },
                                    onDelete = { deleteContact(editing) },
                                    saving = savingContact,
                                    deleting = deletingContact,
                                    failure = saveContactError,
                                    embedded = true,
                                )
                            }
                        } else if (creatingEvent != null) {
                            GridlinkEventFormScreen(
                                title = stringResource(R.string.gl_list_new_event),
                                date = creatingEvent.date,
                                initial = null,
                                onClose = { creating = null; saveError = null },
                                onSave = { saveEvent(it) },
                                saving = savingEvent,
                                failure = saveError,
                                embedded = true,
                            )
                        } else if (eventEditing != null) {
                            // Keyed for the contact edit form's reason: seed once per event.
                            key(eventEditing.id) {
                                GridlinkEventFormScreen(
                                    title = stringResource(R.string.gl_list_edit_event),
                                    date = eventEditing.date,
                                    initial = eventEditing,
                                    onClose = { editingEvent = null; saveError = null },
                                    onSave = { updateEvent(it) },
                                    saving = savingEvent,
                                    failure = saveError,
                                    embedded = true,
                                )
                            }
                        } else {
                            val current = detail
                            val day = calendarDay
                            when {
                                // 🔴 The calendar is the one tab whose empty pane has something
                                // true to say. Every other destination is waiting for a pick with
                                // no way to guess which one; the month has already picked a DAY,
                                // so the pane runs an agenda through it. Tate: *"when unfolded,
                                // the calendar should occupy the left side, and the right side
                                // should be a scrolling agenda view."*
                                current == null &&
                                    destination == GridlinkDestination.CALENDAR &&
                                    day != null -> GridlinkCalendarAgendaPane(
                                    date = day,
                                    onOpenEvent = { openEventId = it.id },
                                    currentId = openEventId,
                                    // Straight onto the day, with none of the open-event
                                    // housekeeping [onSelectDate] does: this pane is only ever
                                    // drawn while `current == null`, so there is no card to close.
                                    onScrollToDay = { calendarDay = it },
                                )

                                current == null -> GridlinkThreadPlaceholder(label = paneLabel)
                                // 🔴 The maximized message is drawn ONCE, over the whole window,
                                // further down this file. Leaving it composed here as well would put
                                // two copies of the same thread on screen, and the reading pane's
                                // body is a WebView: two of those means the message's remote content
                                // fetched twice and its scroll position owned by whichever copy the
                                // touch happened to land on. The empty box keeps the pane's shape
                                // under the overlay for the frame or two the toggle takes.
                                maximized -> Box(modifier = Modifier.fillMaxSize())
                                else -> detailScreen(current, true)
                            }
                        }
                    }
                } else {
                    null
                }

            Box(modifier = Modifier.fillMaxSize()) {
                // 🔴 The destination keeps composing under the thread rather than being swapped out. Same
                // reason the composer is drawn over it: the list must come back with its scroll position,
                // its selection and its swipe state intact, and it is also visible through the parallax the
                // whole time the thread is arriving, so there is nothing to swap to.
                Box(
                    modifier = Modifier.graphicsLayer {
                        // Recedes a fraction of the distance the thread travels. Equal travel would read as
                        // two screens on a conveyor; a slower back layer is what makes one look further away.
                        //
                        // 🔴 Zero in two panes, and NOT because the maths happens to cancel. It does not.
                        // `progress` is pinned at 1 while a thread is open, so without this guard the whole
                        // scaffold, both panes of it, would sit shoved a third of the window off the left
                        // edge for as long as anything was being read.
                        translationX =
                            if (twoPane) 0f else -size.width * THREAD_PARALLAX * progress.value
                    },
                ) {
                    when (destination) {
                        GridlinkDestination.INBOX -> GridlinkMessageListScreen(
                            destination = destination,
                            onSelectDestination = { destination = it },
                            mail = mail,
                            onAction = onMailAction,
                            onCompose = { composeSession.open(GridlinkComposeRequest.Fresh) },
                            sidePane = readingPane,
                            // Only in two panes. In one, the row that would be marked is underneath a
                            // full-screen thread, and it would be marked for the benefit of nobody.
                            currentId = if (twoPane) visibleOpenId else null,
                            covered = listCovered,
                            topRequest = inboxTopRequest,
                            onFiled = { ids ->
                                // Only the message the pane is actually showing. Archiving four rows
                                // none of which is open must leave the pane exactly where it was.
                                if (visibleOpenId != null && visibleOpenId in ids) {
                                    filedOpenId = visibleOpenId
                                }
                            },
                            onOpenMessage = { message ->
                                openId = message.id
                                // 🔴 Cleared on every open, not only when it matches. The demo recycle
                                // returns a filed message to the top of the list, so the same id can be
                                // opened again minutes after being parked, and a stale park would make
                                // that tap silently do nothing at all.
                                filedOpenId = null
                                // Fetches the body, and marks it read on the server. Fired on every
                                // open including a re-open: the fetch is cached, and a message the
                                // user marked unread and then opened again is read again.
                                onOpenMail(message.id)
                                // 🔴 No animation in two panes. The thread is not travelling anywhere, and
                                // running the entrance would slide the reading pane in from off-screen every
                                // time you tapped a different row in a list sitting right next to it.
                                if (!twoPane) {
                                    scope.launch { progress.animateTo(1f, GridlinkMotion.standard()) }
                                }
                            },
                            initiallyExpanded = initiallyExpanded,
                            selectedIds = selectedIds,
                            onSelectedIdsChange = { selectedIds = it },
                            initialSearchExpanded = initialSearchExpanded,
                            onSearchQuery = onSearchQuery,
                            onSearchOpenChange = onSearchOpenChange,
                            onToggleThread = onToggleThread,
                            onFilter = onFilter,
                            onSort = onSortInbox,
                            recentFolderIds = folders?.recentMoves.orEmpty(),
                            initialFilter = initialFilter,
                            initialSwipeId = initialSwipeId,
                            initialSwipeFraction = initialSwipeFraction,
                            demoRecycle = demoRecycle,
                            initiallyEmpty = initiallyEmpty,
                            loading = initiallyLoading,
                            removeRequest = removeRequest,
                            onRemoveRequestApplied = { removeRequest = null },
                            // The same list the Folders tab draws, so the picker can never offer a
                            // mailbox the tree does not have or miss one it does. The tree only:
                            // passing [folders] whole would tie the inbox's recomposition to the
                            // folder screen's own state.
                            folders = folderTree,
                            onMove = onMove,
                            // The swipe asks; the sheet that answers is composed at the scaffold's
                            // root beside the thread's, so both entry points offer the same times.
                            onSnoozeRequest = { snoozing = it },
                        )

                        // 🔴 One destination, two screens, and which one shows depends on whether a
                        // mailbox is open. That fork is the fix for "its still showing in the left
                        // window pane even when its in the sidebar menu now": a folder tapped in the
                        // drawer REPLACES the tree in this pane instead of panelling itself over it,
                        // so the mailbox list exists in exactly one place at a time. The tree is what
                        // you get when nothing is open, which is what "Manage folders" asks for.
                        GridlinkDestination.FOLDERS -> if (openFolder != null) {
                            GridlinkFolderMailScreen(
                                folder = openFolder,
                                mail = folders?.open,
                                search = mail?.search,
                                onSearchQuery = onSearchQuery.takeIf { mail != null },
                                destination = destination,
                                // 🔴 Tapping Folders while INSIDE a mailbox goes up to the tree
                                // rather than doing nothing. The pill is already lit for this tab,
                                // so a plain re-select would be the one tap on it with no effect;
                                // treating it as "up" gives the tree a route back that does not
                                // depend on the hardware back gesture.
                                onSelectDestination = { picked ->
                                    if (picked == GridlinkDestination.FOLDERS) {
                                        openFolderId = null
                                        folderFromTree = true
                                    } else {
                                        destination = picked
                                    }
                                },
                                onCompose = { composeSession.open(GridlinkComposeRequest.Fresh) },
                                sidePane = readingPane,
                                // Same rule as every other list: only in two panes, or the marked
                                // row sits under a full-screen thread and just looks stuck.
                                currentId = if (twoPane) visibleOpenId else null,
                                covered = listCovered,
                                // 🔴 Stays in the mailbox. This used to jump to the Inbox tab
                                // because the folder was itself a detail panel and a thread could
                                // not stack on top of one; the folder is the destination now, so
                                // the thread opens over it exactly as it does over the Inbox.
                                //
                                // Except in Drafts, where a tap RESUMES rather than reads. A draft
                                // opened as a thread would be a read-only page of your own
                                // unfinished sentence with Reply buttons on it, and, worse than
                                // useless, opening it live would mark your own draft read. Live
                                // drafts round-trip through [onEditDraft] because the body has to
                                // be fetched; the sample opens directly on what the row has.
                                onOpenMessage = { message ->
                                    if (openFolder.role == GridlinkFolderRole.DRAFTS) {
                                        if (folders == null) {
                                            composeSession.open(
                                                GridlinkComposeRequest(
                                                    draft = GridlinkComposeDraft(
                                                        title = sampleDraftTitle,
                                                        // The recipient the row itself just named. Left
                                                        // empty, the composer would open on a blank To
                                                        // field one tap after a line reading "To Brightmar
                                                        // Regional", which is the app contradicting
                                                        // itself inside one gesture. The address book
                                                        // wins where it knows them.
                                                        recipients = message.sentTo?.let { to ->
                                                            listOfNotNull(
                                                                GridlinkSampleContacts
                                                                    .forSender(to.name, to.domain)
                                                                    ?: gridlinkTypedRecipient(to.address),
                                                            )
                                                        }.orEmpty(),
                                                        recipientQuery = "",
                                                        subject = message.subject,
                                                        // Fixture bodies are HTML by construction and
                                                        // the composer is a plain-text field, so flatten.
                                                        body = HtmlCompat.fromHtml(
                                                            message.body,
                                                            HtmlCompat.FROM_HTML_MODE_COMPACT,
                                                        ).toString().trim(),
                                                        quoted = null,
                                                        attachments = emptyList(),
                                                    ),
                                                ),
                                            )
                                        } else {
                                            onEditDraft(message.id)
                                        }
                                    } else {
                                        openId = message.id
                                        filedOpenId = null
                                        // The same call the inbox rows make, and just as required
                                        // here: the row carries headers only, so without it the
                                        // thread opens to a blank page and the message stays unread
                                        // on the server.
                                        onOpenMail(message.id)
                                        if (!twoPane) {
                                            scope.launch {
                                                progress.animateTo(1f, GridlinkMotion.standard())
                                            }
                                        }
                                    }
                                },
                                // Bound to the folder that is OPEN, not to the one the callback is
                                // handed later: `openFolder` is captured here, so an Empty confirmed
                                // on Junk can never be carried out against whatever folder the tree
                                // has moved on to.
                                onEmpty = onEmptyFolder?.let { empty -> { empty(openFolder.id) } },
                                // 🔴 Straight through to the host, with no `fileOpenThread` in
                                // between. That helper files the message the DETAIL layer is showing
                                // and calls `closeDetail()` on the way out, which here would close
                                // the THREAD every time you archived a row in the list behind it.
                                // The row's own local hiding is what stands in for the list-collapse
                                // that helper buys elsewhere.
                                //
                                // Gated on a live account for the reason the whole screen is: with
                                // the sample behind it nothing can carry a Delete out, and
                                // [GridlinkFolderMailScreen] does not open the sheet at all rather
                                // than offering one that lies.
                                onMailAction = if (folders != null) onMailAction else null,
                                onMoveMessage = if (folders != null) {
                                    { message ->
                                        movingFromFolder = GridlinkFolderMove(setOf(message.id), openFolder.id)
                                    }
                                } else {
                                    null
                                },
                                onMoveMessages = { ids, inFolder ->
                                    movingFromFolder = GridlinkFolderMove(ids, openFolder.id.takeIf { inFolder })
                                },
                                onSort = if (folders != null) ({ onSortFolder(openFolder.id, it) }) else null,
                            )
                        } else {
                            GridlinkFolderScreen(
                                destination = destination,
                                onSelectDestination = { destination = it },
                                tree = folderTree,
                                // 🔴 Dropped on the floor when a real account is behind the tree, and
                                // that is the whole of the no-optimistic-overlay decision above. The
                                // edit still happens: [onEdit] below is what performs it, and the tree
                                // redraws from the server's own answer.
                                onTreeChange = { if (folders == null) sampleFolderTree = it },
                                onEdit = onFolderEdit,
                                loading = folders?.loading == true,
                                // Sample trees claim instant, because the sample has no protocol to
                                // be honest about and the caveat is about IMAP specifically.
                                watchIsInstant = folders?.watchIsInstant ?: true,
                                // The account's inbox, once there is one to name. The parameter's
                                // default is the sample's literal "inbox" id, which no real server ever
                                // uses, so without this a signed-in user opens the tab on a tree that is
                                // entirely collapsed and has to expand the inbox by hand every time.
                                initiallyExpanded = folderInitiallyExpanded,
                                onCompose = { composeSession.open(GridlinkComposeRequest.Fresh) },
                                initialActionFolderId = initialFolderActionId,
                                initialStage = initialFolderStage,
                                initialCreateUnder = initialCreateUnder,
                                initialDragFolderId = initialDragFolderId,
                                initialDropTargetId = initialDropTargetId,
                                sidePane = readingPane,
                                // Same rule as the other three lists: only in two panes, or the marked row
                                // sits under a full-screen panel and just looks stuck.
                                currentId = if (twoPane) openFolderId else null,
                                onOpenFolder = { folder ->
                                    openFolderId = folder.id
                                    // 🔴 From the TREE, so back comes back here rather than dropping
                                    // the user on the Inbox. See [folderFromTree].
                                    folderFromTree = true
                                    // No entrance animation in either layout any more. The mailbox is
                                    // not a panel arriving over this screen, it IS this pane a moment
                                    // later, and sliding a list pane in from off-screen is an
                                    // animation about a stack that no longer exists.
                                    openId = null
                                    scope.launch { progress.snapTo(0f) }
                                },
                            )
                        }

                        // Calendar and Contacts deliberately do NOT open the composer. Their compose button
                        // is already a "+" that promises a new appointment or a new contact, and having it
                        // write an email instead would be the app lying about what a button does. Until
                        // the two forms below existed that meant the button did nothing at all, which was
                        // the honest placeholder rather than the intended end state.
                        GridlinkDestination.CALENDAR -> GridlinkCalendarScreen(
                            destination = destination,
                            onSelectDestination = { destination = it },
                            onSetCalendarVisible = calendarWriter::setCalendarVisible,
                            onEditCalendar = calendarWriter::editCalendar,
                            onNewEvent = { day -> creating = GridlinkCreation.Event(day) },
                            initialView = initialCalendarView,
                            initialDate = calendarStart,
                            sidePane = readingPane,
                            // What the pane lists while no event is open. See [calendarDay].
                            onSelectDate = { day ->
                                // 🔴 Picking a DIFFERENT day closes the open appointment, and that
                                // is the whole fix for Tate's *"choosing another date on left pane
                                // doesnt chsnge right pane, original event stays up."* The pane
                                // shows `detail` whenever there is one, so with an event open the
                                // month grid could move under it all day and the card beside it
                                // never changed: the tap looked ignored. Closing it lets the pane
                                // fall through to that day's agenda, which is what the reader was
                                // asking to see by tapping a day.
                                //
                                // Guarded on a day already being held, because this is reported on
                                // ARRIVAL as well as on taps ([GridlinkCalendarScreen.onSelectDate]).
                                // Without the guard, opening the app straight onto an appointment
                                // would have the calendar's first report close it in the same frame.
                                if (calendarDay != null && day != calendarDay) openEventId = null
                                calendarDay = day
                            },
                            // Same rule as the other two lists: only in two panes, or the marked block
                            // sits under a full-screen card and just looks stuck.
                            // The other half of that traffic: the pane's own scrolling, coming
                            // back so the grid marks the day being read. See [calendarDay].
                            paneDate = calendarDay,
                            currentId = if (twoPane) openEventId else null,
                            onOpenEvent = { event ->
                                openEventId = event.id
                                // 🔴 No animation in two panes, exactly as the inbox and contacts do it.
                                if (!twoPane) {
                                    scope.launch { progress.animateTo(1f, GridlinkMotion.standard()) }
                                }
                            },
                            // 🔴 Null once the calendar HAS a reading pane, and this is not tidying. In
                            // two panes the month draws no day list at all (the pane holds it), so there
                            // is no split left to force and forcing one from out here could only get it
                            // wrong. The override exists to make the STACKED month photographable on a
                            // wide emulator, which is a one-pane case, so one pane is the only case that
                            // still passes it.
                            forceSplit = if (twoPane) null else forceTwoPane,
                        )

                        GridlinkDestination.CONTACTS -> GridlinkContactsScreen(
                            destination = destination,
                            onSelectDestination = { destination = it },
                            onCompose = { creating = GridlinkCreation.Contact },
                            onImportContacts = ::importContacts,
                            importStatus = contactImportStatus,
                            initialScrubLetter = initialScrubLetter,
                            sidePane = readingPane,
                            // Same rule as the inbox: only in two panes. In one, the marked row is
                            // underneath a full-screen card and marked for the benefit of nobody.
                            currentId = if (twoPane) openContactId else null,
                            onOpenContact = { contact ->
                                openContactId = contact.id
                                // 🔴 No animation in two panes, for the reason the inbox does not run one
                                // either: the card is not travelling anywhere, and playing the entrance
                                // would slide the pane in from off-screen every time you tapped a
                                // different name in a list sitting right beside it.
                                if (!twoPane) {
                                    scope.launch { progress.animateTo(1f, GridlinkMotion.standard()) }
                                }
                            },
                        )
                    }
                }

                // Depth, in one draw pass: the destination darkens as it recedes, and the thread casts a
                // shadow onto it from its leading edge. Both are read straight off the same value the slide
                // uses, so a back drag scrubs them exactly as far as it scrubs the screen.
                //
                // 🔴 Not `colors.scrim`. That token is tuned for a modal sitting ON the app, and Day's is
                // 50% of the same blue as the backdrop, which over the backdrop barely darkens anything. A
                // layer moving AWAY has to lose light, so this is plain black, and the palette's own colour
                // is the thing showing through it.
                if (progress.value > 0f && !twoPane) {
                    val edgeShadow = colors.usesShadows
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .drawBehind {
                                val fraction = progress.value
                                drawRect(
                                    color = Color.Black,
                                    alpha = THREAD_RECEDE_SCRIM * fraction,
                                )
                                if (!edgeShadow) return@drawBehind
                                // Tracks the thread's leading edge across the screen rather than sitting at
                                // a fixed offset, so the shadow arrives with the screen instead of fading up
                                // underneath it.
                                val edge = size.width * (1f - fraction)
                                val width = THREAD_EDGE_SHADOW.toPx()
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(
                                            Color.Transparent,
                                            Color.Black.copy(alpha = THREAD_EDGE_SHADOW_ALPHA * fraction),
                                        ),
                                        startX = edge - width,
                                        endX = edge,
                                    ),
                                    topLeft = Offset(edge - width, 0f),
                                    size = Size(width, size.height),
                                )
                            },
                    )
                }

                // The compact layout's detail: a screen drawn OVER the list. In two panes the same
                // composable is inside the scaffold as [readingPane] instead, so this must not also render
                // or it would be on screen twice, once beside the list and once on top of it.
                if (!twoPane) {
                    detail?.let { current ->
                        Box(
                            modifier = Modifier.graphicsLayer {
                                translationX = size.width * (1f - progress.value)
                            },
                        ) {
                            detailScreen(current, false)
                        }
                    }
                }

                // The maximized message in TWO panes: the same screen the compact layout already
                // draws over the list, drawn over both panes instead. `embedded = false` on purpose
                // — a pane that has taken the whole window is not a pane any more, so it paints its
                // own backdrop, swallows stray taps and stops leaving a gap for the compose button
                // that is now underneath it.
                //
                // 🔴 Compact is NOT included here: it is already drawing the detail above, and the
                // maximized flag reaches it through [detailScreen]. Both layouts end up at the same
                // screen with the same flag, which is the whole reason the flag lives on the screen
                // rather than on the two-pane host.
                if (twoPane && maximized) {
                    detail?.let { current -> detailScreen(current, false) }
                }

                // The two "+" forms, in the same overlay slot the composer uses and for the same reason:
                // they are full-screen things drawn over whichever list opened them, not destinations,
                // so nothing about the nav pill or the back stack changes while one is up.
                //
                // 🔴 Both branches are compact-only, exactly like the edit forms below: in two
                // panes the SAME [creating] state renders the form inside [readingPane] instead, so
                // rendering it here too would stretch it back over the whole window.
                when (val current = creating) {
                    is GridlinkCreation.Event -> if (!twoPane) {
                        GridlinkEventFormScreen(
                            title = stringResource(R.string.gl_list_new_event),
                            date = current.date,
                            initial = null,
                            // Abandoning the form takes the refusal with it, for the composer's
                            // reason: it was news about one attempt, and a reopened form reporting
                            // it would be showing history about an event nobody is trying to save
                            // any more.
                            onClose = { creating = null; saveError = null },
                            onSave = { saveEvent(it) },
                            saving = savingEvent,
                            failure = saveError,
                        )
                    }

                    GridlinkCreation.Contact -> if (!twoPane) {
                        GridlinkContactFormScreen(
                            title = stringResource(R.string.gl_list_new_contact),
                            initial = null,
                            onClose = { creating = null; saveContactError = null },
                            onSave = { saveContact(it) },
                            saving = savingContact,
                            failure = saveContactError,
                        )
                    }

                    null -> Unit
                }

                // The edit form, over whatever card opened it, in the same overlay slot as the "+"
                // forms. Seeded from the card's own edit derivation so an untouched save is a no-op
                // on the wire; see [GridlinkContact.editSeed].
                //
                // 🔴 Compact only. In two panes the SAME state renders the form inside [readingPane]
                // instead — "Editing it will cause only the right pane to change" — so rendering it
                // here too would cover both panes with the very overlay that rule bans.
                if (!twoPane) {
                    editingContact?.let { editing ->
                        GridlinkContactFormScreen(
                            title = stringResource(R.string.gl_list_edit_contact),
                            initial = editing.editSeed,
                            onClose = { editingContact = null; saveContactError = null },
                            onSave = { updateContact(editing, it) },
                            onDelete = { deleteContact(editing) },
                            saving = savingContact,
                            deleting = deletingContact,
                            failure = saveContactError,
                        )
                    }
                    // The event edit form, the contact one's mirror in every particular, including
                    // this gate: in two panes the same state renders inside [readingPane].
                    editingEvent?.let { editing ->
                        key(editing.id) {
                            GridlinkEventFormScreen(
                                title = stringResource(R.string.gl_list_edit_event),
                                date = editing.date,
                                initial = editing,
                                onClose = { editingEvent = null; saveError = null },
                                onSave = { updateEvent(it) },
                                saving = savingEvent,
                                failure = saveError,
                            )
                        }
                    }
                }

                // The Scheduled overlay: a full-screen list in BOTH layouts, unlike the details. It
                // is not a tab's detail, it is the drawer's own destination, and splitting it into a
                // pane would give it a "beside" relationship with a list it has nothing to do with.
                // Composed after the forms so its BackHandler outranks theirs is never the question:
                // formOpen gates them all, and only one of these can be open at once in practice.
                if (scheduledOpen) {
                    GridlinkScheduledScreen(
                        scheduled = scheduled,
                        onCancel = onCancelScheduled,
                        onClose = { scheduledOpen = false },
                    )
                }

                // The Snoozed overlay, on the Scheduled overlay's terms exactly.
                if (snoozedOpen) {
                    GridlinkSnoozeScreen(
                        snoozed = snoozed,
                        onWake = onWakeSnoozed,
                        onClose = { snoozedOpen = false },
                    )
                }

                // "Snooze until", over whatever asked for it: the open thread's More sheet or a
                // swipe. Both route here rather than each carrying their own picker, so the times
                // on offer cannot disagree between entry points.
                //
                // 🔴 Closes the thread when the snoozed message IS the one being read, and only
                // then. A snooze means the message goes away until a moment, so a reading pane left
                // sitting on it would be showing mail the list has already stopped showing; but the
                // same sheet is raised by a swipe with a contact card open beside it on two panes,
                // and an unconditional close would shut that instead.
                snoozing?.let { key ->
                    GridlinkSnoozeSheet(
                        // Computed when the sheet opens, not when the scaffold did: "Later today"
                        // has to be judged against the clock the user is looking at.
                        presets = remember(key) { gridlinkSnoozePresets(ZonedDateTime.now()) },
                        onPick = { millis -> applySnooze(key, millis) },
                        onPickCustom = { snoozePickingDate = true },
                        onDismiss = { snoozing = null },
                    )
                }

                // The custom pick: the calendar's own date and time sheets in sequence, the same
                // pair Send Later uses. 🔴 `snoozing` is deliberately still set underneath — it is
                // the message being snoozed, and clearing it here would leave the time sheet with
                // an answer and nothing to apply it to.
                if (snoozePickingDate) {
                    GridlinkDatePickerSheet(
                        selected = remember { LocalDate.now() },
                        onPick = { snoozeDate = it },
                        onDismiss = { snoozePickingDate = false },
                    )
                }
                snoozeDate?.let { date ->
                    GridlinkTimePickerSheet(
                        title = date.format(SCHEDULE_DATE_TITLE),
                        selected = remember { defaultScheduleTime(date) },
                        // A moment already gone is not a snooze: it would fire the instant it was
                        // set, which is an elaborate way of doing nothing.
                        notBefore = if (date == LocalDate.now()) LocalTime.now() else null,
                        onPick = { time ->
                            // The elvis is not paranoia: nothing to snooze means the sheets still
                            // have to come down, and `applySnooze` is the only thing that lowers
                            // them. Left out, a lost message id would strand the picker on screen.
                            snoozing?.let { key ->
                                applySnooze(
                                    key,
                                    date.atTime(time).atZone(ZoneId.systemDefault())
                                        .toInstant().toEpochMilli(),
                                )
                            } ?: run {
                                snoozeDate = null
                                snoozePickingDate = false
                            }
                        },
                        onDismiss = { snoozeDate = null },
                    )
                }

                // "This event or all of them", over whichever layout is showing the edit form. It
                // is composed out here, beside the pickers, rather than inside either pane: the
                // form it covers lives in two different places depending on width, and a sheet
                // that moved with it would be two sheets to keep in step.
                eventScopeAsk?.let { pending ->
                    GridlinkEventScopeSheet(
                        event = pending,
                        onPick = { picked ->
                            eventScopeAsk = null
                            applyEventUpdate(pending, picked)
                        },
                        // Dismiss is the third answer, "neither": the form stays open, unsaved,
                        // exactly as it was. Nothing to undo because nothing was written.
                        onDismiss = { eventScopeAsk = null },
                    )
                }

                // The same sheet asking the same thing of a delete.
                eventDeleteAsk?.let { doomed ->
                    GridlinkEventScopeSheet(
                        event = doomed,
                        deleting = true,
                        onPick = { picked ->
                            eventDeleteAsk = null
                            onDeleteEvent?.invoke(doomed, picked)
                            openEventId = null
                        },
                        onDismiss = { eventDeleteAsk = null },
                    )
                }

                // Move, raised from the open thread's bottom bar. The same sheet the list's own Move
                // uses, deliberately: two pickers that drew the account's folders in two different
                // orders would be two different answers to "what mailboxes do I have".
                //
                // 🔴 The pick goes through [fileOpenThread], not through [onMove] directly, so the
                // row's collapse rides the same behind-the-animation ordering as every other filing
                // from inside a thread. The destination travels in the request's `moveTo`, which is
                // what routes it to `onMove` when the list applies it.
                movingThread?.let { id ->
                    GridlinkMovePicker(
                        tree = folderTree,
                        recentIds = folders?.recentMoves.orEmpty(),
                        count = 1,
                        onDismiss = { movingThread = null },
                        onPick = { folder ->
                            movingThread = null
                            fileOpenThread(id, GridlinkMailAction.MOVE, folder.id)
                        },
                        // The mailbox being read, when there is one. On Inbox and on search there
                        // is no folder id to name, and the picker's own contract for that is null.
                        excludeId = openFolderId,
                    )
                }

                // Move, raised from a long-press in a folder list. Same picker, same tree, same
                // exclusion; only the filing differs, and [movingFromFolder] says why.
                movingFromFolder?.let { move ->
                    GridlinkMovePicker(
                        tree = folderTree,
                        recentIds = folders?.recentMoves.orEmpty(),
                        count = move.ids.size,
                        onDismiss = { movingFromFolder = null },
                        onPick = { folder ->
                            movingFromFolder = null
                            onMove(move.ids, folder.id)
                        },
                        excludeId = move.from,
                    )
                }

                composing?.let { request ->
                    GridlinkComposeScreen(
                        // Closing keeps the draft — that is [GridlinkSender.keep]'s contract — and
                        // drops the refusal either way. The refusal was about one send attempt, and
                        // a reopened composer showing why a previous send failed would be reporting
                        // history. A close that hands back null changed nothing worth saving.
                        onClose = { outcome ->
                            composeSession.clear()
                            sendError = null
                            if (outcome != null) {
                                scope.launch {
                                    runCatching { sender.keep(outcome) }.onFailure { failure ->
                                        // The draft did NOT reach the server, so the silent save
                                        // must not be silent: reopen with the text still there and
                                        // the reason on it, rather than letting "closed" stand in
                                        // for "kept".
                                        composeSession.open(outcome)
                                        sendError = failure.message
                                            ?: draftSaveFailed
                                    }
                                }
                            }
                        },
                        // Lambdas, not `::sendWithUndo`: see GridlinkMessageListScreen's
                        // onSelectionAction for why a local-function reference goes stale.
                        onSend = { sendWithUndo(it) },
                        onSchedule = { scheduledReq, millis -> scheduleSend(scheduledReq, millis) },
                        draft = request.draft,
                        initialFocus = request.focus,
                        initiallyScheduling = request.scheduling,
                        error = sendError,
                        attacher = attacher,
                        fromChoices = fromChoices,
                        session = composeSession,
                    )
                }

                // 🔴 Last, and therefore on top of everything including the composer. That ordering is not
                // cosmetic: undo, and the composer comes back OVER the bar, which is exactly right because
                // the bar has served its purpose and is on its way out. If this were declared above
                // `composing` the reopened composer would appear underneath the countdown it just cancelled.
                // A send outranks a delete: one mail is about to leave, the other is in the Trash
                // either way. The delete's clock starts when its bar does. A calendar delete comes
                // between the two, because it is also something that has not happened yet.
                if (undoing == null) {
                    undoEventDelete?.let { deleted ->
                        GridlinkUndoBar(
                            deleted = deleted,
                            onUndo = onUndoEventDelete,
                            onExpire = onUndoEventDeleteExpired,
                        )
                    }
                }
                if (undoing == null && undoEventDelete == null) {
                    undoDelete?.let { deleted ->
                        GridlinkUndoBar(
                            deleted = deleted,
                            onUndo = onUndoDelete,
                            onExpire = onUndoDeleteExpired,
                        )
                    }
                }
                undoing?.let { send ->
                    GridlinkUndoBar(
                        send = send,
                        onUndo = {
                            undoing = null
                            composeSession.open(send.request)
                            // 🔴 Take the queued row back out. The bar closing is not what stops the
                            // message any more: the outbox is holding a real row with a real worker
                            // armed behind it, and without this the composer would reopen with the
                            // draft while the original went out on schedule ten seconds later.
                            pending.undo(scope)
                        },
                        // Nothing to do on expiry, and that is the point: the hold the outbox is
                        // running IS this ring, so the worker delivers at the same moment the arc
                        // reaches zero. Cancelling here would un-send every message that was not undone.
                        onExpire = { undoing = null },
                        frozenAt = initialUndoFrame?.remaining,
                    )
                }
            }
        }
    }
}

/**
 * The draft the gallery's frozen undo frames are "sending".
 *
 * §1d's reply, because it is the only sample draft with a recipient on it and the bar's second line
 * is the recipient. A fresh draft would capture three frames of a bar with nothing to say.
 */
private val GRIDLINK_UNDO_SAMPLE = GridlinkComposeRequest(GridlinkComposeDraft.Reply)

/**
 * What the "+" is currently adding, as one value.
 *
 * Mirrors [GridlinkDetail]: one nullable state instead of a boolean per form, so two of them cannot
 * be true at once and there is one place that says what is on screen. The event branch carries its
 * day because the button knows it and the form cannot work it out.
 */
sealed interface GridlinkCreation {
    data class Event(val date: LocalDate) : GridlinkCreation
    data object Contact : GridlinkCreation
}

/**
 * What a destination can have open, as one value.
 *
 * ## Why this exists at all
 * Before it, the scaffold tested `open != null` in five places: two back handlers, the reading pane,
 * the layer drawn over a compact list, and the row highlight. Adding a second kind of detail to that
 * shape means five more tests that all have to agree about which tab they are talking about, and the
 * first one that forgets is a back button that empties the wrong pane. One nullable value derived
 * from the destination makes the disagreement impossible to write.
 *
 * ## Why the payload is the object and not another id
 * The ids are the saved state, because ids survive the activity being destroyed and objects do not.
 * This is the resolved form of that state, built fresh on every composition, and it exists so the
 * code that draws a detail is handed the thing it draws instead of looking it up again. The lookup
 * happens exactly once, where the id lives.
 *
 * ⚠️ There is deliberately no `Folder` here any more. A mailbox used to be a fourth kind of detail,
 * panelled over the folder tree, and that is exactly what produced Tate's "its still showing in the
 * left window pane even when its in the sidebar menu now" on 2026-08-12: the tree stayed on screen
 * underneath it. A folder is a LIST now, drawn in the list pane like the Inbox, so what floats over it
 * on the Folders tab is a [Thread] — the same detail the Inbox has, resolved from the same [openId].
 */
private sealed interface GridlinkDetail {
    data class Thread(val message: GridlinkMessage) : GridlinkDetail

    data class Contact(val contact: GridlinkContact) : GridlinkDetail

    data class Event(val event: GridlinkEvent) : GridlinkDetail
}

/** Mail waiting for a folder to go to, and the one it is in when it is all in the same place. */
private data class GridlinkFolderMove(val ids: Set<String>, val from: String?)
