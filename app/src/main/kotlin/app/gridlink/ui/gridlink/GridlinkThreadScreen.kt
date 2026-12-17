package app.gridlink.ui.gridlink

import android.content.Context
import android.text.format.DateFormat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.outlined.Forward
import androidx.compose.material.icons.automirrored.outlined.ReplyAll
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.HideImage
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.Sell
import androidx.compose.material.icons.outlined.Snooze
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Unsubscribe
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.gridlink.R
import app.gridlink.core.data.settings.ThreadToolbarAction
import app.gridlink.ui.emailhtml.EmailRemoteContent
import app.gridlink.ui.gridlink.GridlinkSampleContacts.GridlinkContact
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkMotion
import app.gridlink.ui.theme.GridlinkRadii
import app.gridlink.ui.theme.GridlinkSpacing
import app.gridlink.ui.theme.GridlinkTheme
import app.gridlink.ui.theme.GridlinkType
import app.gridlink.ui.theme.gridlinkSenderBarColor
import app.gridlink.ui.theme.isLightSurface
import app.gridlink.util.MailDates
import kotlinx.coroutines.delay
import java.time.format.DateTimeFormatter

/**
 * Reading one message. Brief deliverable §11.5.
 *
 * ## Why this is not a [GridlinkScaffold]
 * Same reason [GridlinkComposeScreen] is not: the scaffold's job is one of the four peer
 * destinations, and it carries the chrome row and the nav pill that say so. A thread is somewhere
 * you went *from* the inbox and come back out of, so it takes the whole window and offers exactly
 * one way out. What it must not do is look like a different app, so it copies the scaffold's
 * metrics exactly: the same `chrome` pad down both edges, the same 28dp glass panel filling the
 * remaining height, and the same 64dp control baseline underneath it.
 *
 * ## The animation lives in [GridlinkRoot], not here
 * This composable draws a thread at rest and knows nothing about how it arrived. The slide, the
 * parallax on the list behind it and the back gesture are all one shared 0..1 value owned by the
 * root, because the entrance and the drag out have to be the same number read forwards and
 * backwards. Putting any of it here would give the gesture a second source of truth.
 *
 * ## ⚠️ §7's shared element morph is deferred
 * The brief asks for the tapped row's colour bar and sender line to morph into the thread header.
 * What lands here instead is a plain horizontal push, with continuity carried by the identity bar:
 * the same [GridlinkDimens.senderBarWidth] in the same domain colour is the first thing in the
 * panel, so the eye has something to follow even though nothing literally travels. A real morph
 * needs `SharedTransitionLayout` driven by a `SeekableTransitionState` (so the back gesture can
 * scrub it), and interpolating between two text sizes means re-laying-out the text every frame.
 * That is a real piece of work and it is worth doing, but it is worth doing on its own, not
 * smuggled into the screen that has to exist first. Same trade already recorded for the composer's
 * send button.
 */
@Composable
fun GridlinkThreadScreen(
    message: GridlinkMessage,
    onBack: () -> Unit,
    onAction: (GridlinkThreadAction) -> Unit,
    modifier: Modifier = Modifier,
    initiallyConfirmingUnsubscribe: Boolean = false,
    /**
     * True when this is §7's reading pane rather than a screen over the list. Forwarded straight to
     * [GridlinkDetailFrame], which is where what it changes is written down.
     */
    embedded: Boolean = false,
    /**
     * Whether this sender is on the standing images allowlist.
     *
     * 🔴 Passed in rather than read here. The list lives in the app's settings store, and nothing in
     * this package is allowed to know that a settings store exists — the same rule that keeps the
     * debug gallery drawing every screen with no account and no database. Defaulting to false is
     * also the right default for a preview: blocked.
     */
    imagesAlwaysAllowed: Boolean = false,
    /** Add or remove this sender from that list. No-op by default, for the gallery. */
    onAlwaysAllowImages: (allowed: Boolean) -> Unit = {},
    /**
     * Open the tapped attachment in a viewer. 🔴 Null, the default, keeps the chips as the plain
     * labels the gallery has always drawn — see [GridlinkRoot]'s parameter of the same name for why
     * this is nullable where the screen's other callbacks are no-ops.
     */
    onOpenAttachment: ((GridlinkAttachment) -> Unit)? = null,
    /**
     * Keep the tapped attachment somewhere the phone's file manager can find it. Nullable for
     * [onOpenAttachment]'s reason: null draws no save button at all, rather than one that cannot
     * save anything.
     */
    onSaveAttachment: ((GridlinkAttachment) -> Unit)? = null,
    /** One line under the chips about the download in flight, or null — which is almost always. */
    attachmentStatus: String? = null,
    /**
     * Which actions the reader put on the bottom bar.
     *
     * 🔴 Passed in for [imagesAlwaysAllowed]'s reason and it is the same rule: nothing in this
     * package knows a settings store exists, so this arrives as a plain value and the default is
     * [ThreadToolbarAction.DEFAULTS] — what the bar held before it was customisable, which is what
     * the debug gallery and every preview should draw.
     */
    toolbarActions: Set<ThreadToolbarAction> = ThreadToolbarAction.DEFAULTS,
    /**
     * Put a tag on this message, or take it off.
     *
     * 🔴 Nullable, and null hides the Tags row in the More sheet entirely — [onOpenAttachment]'s
     * rule. The debug gallery has no account and no repository, so a picker there could tick a box
     * and change nothing; an action that cannot act should not be offered. Reading the tags is
     * always on, because that half needs nothing but the message.
     */
    onSetTag: ((keyword: String, applied: Boolean) -> Unit)? = null,
    /** Open the tag manager in Settings. Null in the gallery, where Settings is not reachable. */
    onManageTags: (() -> Unit)? = null,
    /**
     * Fetch this message's raw headers for the More sheet's "View headers" (issue #60).
     *
     * Null hides the row, [onOpenAttachment]'s rule: the debug gallery has no server to ask, and a
     * sheet that could only ever say "could not load" is a control that cannot act.
     */
    loadHeaders: (suspend () -> List<GridlinkHeader>)? = null,
    /**
     * The meeting invitation this message carries, or null for mail that carries none — which is
     * almost all of it, and which draws no card and costs no space.
     *
     * 🔴 A finished [GridlinkInvite], not a parsed .ics: the loader converts, for the package rule
     * that keeps the calendar layer out of here. See [GridlinkInviteCard].
     */
    invite: GridlinkInvite? = null,
    /** Send an RSVP (ACCEPTED / TENTATIVE / DECLINED). Null draws no buttons — [onOpenAttachment]'s rule. */
    onRespondToInvite: ((partstat: String) -> Unit)? = null,
    /** Hand the event to the phone's calendar app. Null draws no button. */
    onAddToCalendar: (() -> Boolean)? = null,
    /** Hand the raw .ics to whatever can open it, for an invitation this app could not read. */
    onOpenInvitation: (() -> Unit)? = null,
    /** The sender's read-receipt request, or null. See [GridlinkReceiptRow]: never answered for them. */
    receipt: GridlinkReceipt? = null,
    /** Send the receipt. Null draws no button, so the gallery cannot send mail from no account. */
    onSendReceipt: (() -> Unit)? = null,
    /** This message's S/MIME verdict, or null for mail carrying no signature. See [GridlinkSignedRow]. */
    signed: GridlinkSigned? = null,
    /**
     * True while this message has the whole display: no list beside it, no chrome above it, and no
     * system bars. Tate asked for a maximize that "blows up the email to literally full screen",
     * in BOTH the folded and the unfolded layout, which is why this is a flag on the screen rather
     * than something the two-pane host does on its own.
     *
     * 🔴 Owned by the caller, not remembered here. In two panes the scaffold has to stop drawing the
     * list and take the pane's detail over the whole window, so it is the scaffold's state; a copy
     * kept here as well would be a second answer to "is this maximized" that could disagree with the
     * layout the user is actually looking at.
     */
    maximized: Boolean = false,
    /**
     * Toggle [maximized]. 🔴 Null draws NO maximize button at all, the same rule every other
     * nullable callback here follows: the debug gallery draws this screen with nothing behind it, so
     * a button that could take the message full screen but leave the gallery's own chrome in place
     * is a control that lies about what it does.
     */
    onToggleMaximize: (() -> Unit)? = null,
) {
    val colors = GridlinkTheme.colors
    val mode = GridlinkTheme.look
    var confirmingUnsubscribe by remember(message.id, initiallyConfirmingUnsubscribe) {
        mutableStateOf(initiallyConfirmingUnsubscribe)
    }
    // 🔴 Keyed on the message id, so it resets when a different message opens. "Show images" is a
    // decision about the message in front of you and it must not travel: in the reading pane the
    // screen is not disposed between messages, so a remembered `true` would silently un-block the
    // next sender's tracking pixels.
    var showOnce by remember(message.id) { mutableStateOf(false) }
    // Keyed on the message id like everything else here: a More sheet left open in the reading pane
    // must not survive into a different message's actions.
    var showingMore by remember(message.id) { mutableStateOf(false) }
    // Same key, same reason: a picker left open must not follow the reading pane onto another
    // message and put the next reader's taps on the wrong mail.
    var showingTags by remember(message.id) { mutableStateOf(false) }
    // Same key again: headers fetched for one message must never be drawn under the next one.
    var showingHeaders by remember(message.id) { mutableStateOf(false) }
    // The rows the More sheet always carries on a live mailbox, whatever the bar holds. They are why
    // More has to show even when every enabled action fits on the bar; see [gridlinkToolbarLayout].
    val hasSheetRows = onSetTag != null || loadHeaders != null
    val tagDefinitions = rememberMailTagDefinitions()
    val tags = remember(message.tags, tagDefinitions) { resolveTags(message.tags, tagDefinitions) }
    val hasRemoteContent = remember(message.body) { EmailRemoteContent.referencedBy(message.body) }
    val showRemote = showOnce || imagesAlwaysAllowed
    // A short message ends its card shortly after its last line instead of drawing a full-height
    // panel that is mostly empty glass. The WebView cannot report a height shorter than itself (its
    // scroll range is never below its viewport), so the body first lays out in a hidden sliver
    // ([BODY_PROBE_HEIGHT]); the range it reports from there is the real document height. Taller
    // than the room it has, it gets the room as before; shorter, the card ends at the text.
    // 🔴 Maximized skips all of it: that mode is a request for the whole window.
    var bodyFit by remember(message.id, message.body) { mutableStateOf(BodyFit()) }
    var bodyRoomPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val bodyEndPadPx = with(density) { GridlinkSpacing.s8.roundToPx() }
    val bodyProbePx = with(density) { BODY_PROBE_HEIGHT.roundToPx() }
    val probingBody = !maximized && bodyFit.probing
    val hasOther = invite != null || message.attachments.isNotEmpty()
    // 🔴 Not while the body is a notice. An empty page measures next to nothing, and a card cut to
    // that height cut off the very line saying it was loading or empty.
    val noticeInBody = message.body.isBlank() && (message.bodyLoading || !hasOther)
    val fitBodyPx = bodyFit.fitPx?.takeIf {
        !maximized && !noticeInBody && bodyRoomPx > 0 && it + bodyEndPadPx < bodyRoomPx
    }
    // 🔴 Unsubscribe is the one action here that talks to someone else. Every other button
    // rearranges mail that is already on the device, and this one tells a sender you exist and are
    // reading. It gets asked first, wherever it was tapped from.
    val dispatch: (GridlinkThreadAction) -> Unit = { action ->
        if (action == GridlinkThreadAction.UNSUBSCRIBE) {
            confirmingUnsubscribe = true
        } else {
            onAction(action)
        }
    }

    // 🔴 What the star shows until the mailbox catches up with it.
    //
    // [message] is resolved live out of the cached rows on every recomposition, so `message.starred`
    // IS the truth and it updates on its own — but not until the write has been round-tripped to the
    // server and written back to Room, which is a few hundred milliseconds of a button that looks
    // dead. This holds the answer the user just gave in the meantime.
    //
    // It clears itself the moment the truth agrees, rather than on a timer, so there is exactly one
    // source of this state for all but that handful of frames. ⚠️ A write that FAILS never agrees,
    // so the star stays lit on a message that was not starred until the thread is closed and
    // reopened (`remember(message.id)`). That is the same shape of failure every other action here
    // has — [onAction] reports nothing back — and fixing it properly means an error surface on the
    // thread, which does not exist yet for archive either.
    //
    // It is also what makes the star work in the debug gallery, where nothing is wired and
    // `message.starred` can never change.
    var pendingStar by remember(message.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(message.starred) {
        if (pendingStar == message.starred) pendingStar = null
    }
    val starred = pendingStar ?: message.starred

    GridlinkDetailFrame(
        title = message.subject,
        titleStyle = GridlinkType.threadTitle,
        onBack = onBack,
        modifier = modifier,
        embedded = embedded,
        maximized = maximized,
        fitToContent = fitBodyPx != null,
        titleAction = {
            // Two controls in the frame's one slot, as a Row rather than a second slot on the frame.
            // The slot is specified as "one [GridlinkDimens.headerControl] of height beside the
            // title", and a row of two circles is still exactly that height, so both layouts place
            // it the way they already place one.
            Row(
                horizontalArrangement = Arrangement.spacedBy(GridlinkSpacing.s12),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 🔴 Before the star, so the star keeps the trailing position it has always had.
                // Muscle memory for the star is worth more than the new button being first.
                if (onToggleMaximize != null) {
                    GridlinkDetailCircleButton(
                        icon = Icons.Outlined.Fullscreen,
                        label = stringResource(R.string.gridlink_full_screen),
                        onClick = onToggleMaximize,
                    )
                }
                GridlinkDetailToggleButton(
                    icon = Icons.Outlined.StarBorder,
                    activeIcon = Icons.Filled.Star,
                    // Names the state it will move TO, like every other toggle in the app. A control
                    // labelled with what it currently is reads as a status line to a screen reader
                    // and leaves "what happens if I press it" unanswered.
                    label = stringResource(
                        if (starred) R.string.a11y_unfavourite else R.string.settings_thread_action_star,
                    ),
                    active = starred,
                    onClick = {
                        val next = !starred
                        pendingStar = next
                        onAction(
                            if (next) GridlinkThreadAction.STAR else GridlinkThreadAction.UNSTAR,
                        )
                    },
                )
            }
        },
        // 🔴 Embedded only, and it is the same block either way — not a second copy of the sender
        // written for the pane. In two panes the frame draws it above the glass with the subject
        // (see [GridlinkDetailFrame]); folded, there is no band to put it in, so it stays the first
        // thing inside the panel exactly as before.
        header = if (embedded) {
            { GridlinkThreadSender(message, banded = true) }
        } else {
            null
        },
        bottom = {
            // ⚠️ Recomputed per message, not remembered against the setting alone: `hasUnsubscribe`
            // is a property of the message and it arrives LATE, with the body fetch. The bar
            // correctly changes shape when it lands (see [GridlinkThreadMoreSheet]).
            val layout = gridlinkToolbarLayout(
                enabled = toolbarActions,
                hasUnsubscribe = message.unsubscribe != null,
                slots = SLOTS,
                hasSheetRows = hasSheetRows,
            )
            if (layout.inBar.isEmpty() && !layout.showMore) {
                // Every switch off and nothing contextual to offer. An empty pill is a control that
                // does nothing sitting where controls go, so the row gives its width to nothing and
                // Reply keeps its circle at the end. Turning everything off is allowed, and this is
                // what it is allowed to look like.
                Spacer(Modifier.weight(1f))
            } else {
                GridlinkThreadActionPill(
                    layout = layout,
                    starred = starred,
                    onAction = dispatch,
                    onMore = { showingMore = true },
                    modifier = Modifier.weight(1f),
                )
            }
            GridlinkDetailAccentButton(
                icon = Icons.AutoMirrored.Filled.Reply,
                label = stringResource(R.string.message_reply),
                onClick = { onAction(GridlinkThreadAction.REPLY) },
            )
        },
    ) {
        // 🔴 No outer verticalScroll any more, and that is the whole shape of this screen. The body
        // is a WebView that owns its own scroll so Blink can cull what is offscreen (see
        // [GridlinkMessageBody]); an outer scroll would have to measure it to its full content
        // height, which defeats that and puts two scroll containers on one drag. So everything else
        // is pinned and the body takes the space that is left.
        Column(modifier = if (fitBodyPx != null) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) {
            // 🔴 Above the sender block, which is what "under the subject" means here: the subject
            // is the frame's title, so this is the first thing inside the panel and the tags read as
            // belonging to the subject rather than to the person who sent it. Put below the sender
            // they would read as facts about the sender, which is exactly what they are not.
            //
            // It draws nothing at all when there are no tags — no reserved row, no empty box. Most
            // mail carries none, and a permanent gap under every subject would cost the reading room
            // the body wants for the sake of a feature that is off on that message.
            if (tags.isNotEmpty()) {
                GridlinkTagChipRow(
                    tags = tags,
                    modifier = Modifier.padding(
                        start = GridlinkSpacing.rowHorizontal,
                        end = GridlinkSpacing.rowHorizontal,
                        top = GridlinkSpacing.s12,
                    ),
                )
            }

            if (!embedded) {
                // The gap under the floating restore button, and only while it is floating there.
                // headerControl is the button, s12 is the padding it is placed with, s8 keeps the
                // chevron off its edge rather than exactly against it.
                GridlinkThreadSender(
                    message = message,
                    trailingGap = if (maximized) {
                        GridlinkDimens.headerControl + GridlinkSpacing.s12 + GridlinkSpacing.s8
                    } else {
                        0.dp
                    },
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(GridlinkDimens.hairline)
                        .background(colors.divider),
                )
            }

            // Only when blocking would actually change what is on screen. A banner over a message
            // that never asked for anything is noise, and noise is how a privacy control stops
            // being read.
            //
            // 🔴 There is no banner once images ARE allowed. There used to be: a standing bar
            // reading "Images always load from X." with a Stop action, on the argument that a
            // permission you cannot see and cannot revoke where you granted it is not really a
            // permission. Tate killed it, and the argument was answering the wrong question.
            // The bar was permanent, sat above the first line of every message from every sender
            // ever allowed, and said nothing the loaded pictures underneath it did not already say.
            // Revoke lives in Settings → Privacy, which lists every allowed sender with a per-sender
            // remove and a clear-all, so the permission is both visible and revocable — in the one
            // place you would go to audit it, rather than smeared across every message it affects.
            // 🔴 First, above the images banner and the invitation both. Whether this message is
            // really from the person it names governs how everything under it should be read, and a
            // verdict discovered halfway down a long mail is a verdict discovered too late.
            signed?.let { GridlinkSignedRow(signed = it) }

            if (hasRemoteContent && !showRemote) {
                GridlinkImagesBanner(
                    sender = message.sender,
                    onShowOnce = { showOnce = true },
                    onAlwaysAllow = { onAlwaysAllowImages(true) },
                )
            }

            // 🔴 Above the body, and pinned like everything else here rather than scrolling with it.
            // A meeting request's prose is usually the organiser's client talking to itself — the
            // same times again in a table, or nothing at all — so the part that answers "what is
            // this and when" goes where the eye lands, and the message keeps its place underneath.
            invite?.let {
                GridlinkInviteCard(
                    invite = it,
                    onRespond = onRespondToInvite,
                    onAddToCalendar = onAddToCalendar,
                    onOpenInvitation = onOpenInvitation,
                )
            }

            // Under the invitation and above the body: it is about this message rather than part of
            // it, and a reader who scrolls to the end of a long mail has already decided what to do.
            receipt?.let { GridlinkReceiptRow(receipt = it, onSend = onSendReceipt) }

            // 🔴 The failed fetch gets said out loud, and it takes the body's place rather than
            // sitting above it: there is no body to sit above. Gated on the body being empty as
            // well as the error being set, because a message that arrived and then failed
            // something later still has prose worth reading, and swapping it for an apology would
            // be the worse of the two bugs. See [GridlinkMessage.bodyError].
            val bodyError = message.bodyError?.takeIf { message.body.isBlank() }
            if (bodyError != null) {
                GridlinkBodyErrorNotice(
                    reason = bodyError,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
            } else {
                // The slot keeps the body in the same place in the tree in all three states
                // (probing, fitted, filling), so the WebView is never recreated by the switch.
                val bodySlot = if (fitBodyPx != null) {
                    Modifier.height(with(density) { (fitBodyPx + bodyEndPadPx).toDp() })
                } else {
                    Modifier
                        .weight(1f)
                        .onSizeChanged { bodyRoomPx = it.height }
                }
                Box(modifier = bodySlot.fillMaxWidth()) {
                    GridlinkMessageBody(
                        html = message.body,
                        blockRemote = !showRemote,
                        // The palette's text and accent, so nothing in the markup can paint itself
                        // invisible. 🔴 A body carrying `#000000` because it looked right in Day
                        // would be unreadable in Night, which is what the whole-page invert in a
                        // dark theme is for. There is no background to pass: the renderer is
                        // transparent so the frosted panel reads through it. See
                        // [GridlinkMessageBody].
                        text = colors.textPrimary,
                        link = colors.accent,
                        dark = !mode.isLightSurface,
                        plainText = message.bodyIsPlainText,
                        inlineImages = message.inlineImages,
                        // Only a report taller than the body's current box is a measurement (the
                        // range is never shorter than the viewport), but any report ends the probe.
                        // See [afterReport].
                        onContentHeightPx = { px ->
                            val shown = bodyFit.fitPx?.plus(bodyEndPadPx) ?: bodyProbePx
                            bodyFit = bodyFit.afterReport(px, shown)
                        },
                        modifier = when {
                            probingBody ->
                                Modifier
                                    .fillMaxWidth()
                                    .height(BODY_PROBE_HEIGHT)
                                    .graphicsLayer { alpha = 0f }
                            fitBodyPx != null -> Modifier.fillMaxSize()
                            else ->
                                Modifier
                                    .fillMaxSize()
                                    .gridlinkEdgeFade(fadeTop = false)
                        },
                    )
                    // Over the renderer rather than instead of it, so the WebView keeps its place.
                    GridlinkBodyStatus(
                        message = message,
                        hasOther = hasOther,
                        modifier = Modifier.align(Alignment.TopStart),
                    )
                }
            }

            if (message.attachments.isNotEmpty()) {
                // Pinned under the body rather than following it. It used to sit at the end of the
                // prose, which was fine when the whole screen scrolled as one; with the body
                // scrolling inside itself, an attachment placed after it would be unreachable.
                // Two files are drawn as they are. From three up they fold into one line, because the
                // body above only gets what is left: a message with ten files had no room for its
                // own text (support, 2026-12-14). Unfolded, the list scrolls inside a fixed height.
                val folds = message.attachments.size > ATTACHMENTS_UNFOLDED
                var unfolded by remember(message.id) { mutableStateOf(false) }
                Column(
                    modifier = Modifier.padding(
                        start = GridlinkSpacing.s20,
                        end = GridlinkSpacing.s20,
                        top = GridlinkSpacing.s8,
                        bottom = GridlinkSpacing.s12,
                    ),
                    verticalArrangement = Arrangement.spacedBy(GridlinkSpacing.s8),
                ) {
                    if (folds) {
                        GridlinkAttachmentFold(
                            count = message.attachments.size,
                            unfolded = unfolded,
                            onToggle = { unfolded = !unfolded },
                        )
                    }
                    if (!folds || unfolded) {
                        Column(
                            modifier = if (folds) {
                                Modifier
                                    .heightIn(max = ATTACHMENTS_MAX_HEIGHT)
                                    .verticalScroll(rememberScrollState())
                            } else {
                                Modifier
                            },
                            verticalArrangement = Arrangement.spacedBy(GridlinkSpacing.s8),
                        ) {
                            message.attachments.forEach { attachment ->
                                GridlinkAttachmentChip(
                                    attachment = attachment,
                                    onOpen = onOpenAttachment?.let { open -> { open(attachment) } },
                                    onSave = onSaveAttachment?.let { save -> { save(attachment) } },
                                )
                            }
                        }
                    }
                    attachmentStatus?.let { line ->
                        Text(
                            text = line,
                            style = GridlinkType.timestamp,
                            color = colors.textSecondary,
                        )
                    }
                }
            }
        }

        // 🔴 Restore floats over the message instead of sitting where Maximize was. The header band
        // is exactly what maximizing gave up, so the control that undoes it cannot live there, and
        // the alternative — keeping a strip of chrome so the button has a home — is not the "literally
        // full screen" he asked for. Top-right, over the message's own top margin, which is the one
        // part of a mail that is reliably empty.
        //
        // ⚠️ It does NOT fade out after a delay. A control that hides itself is a control the reader
        // has to remember exists, and this one is the way out of a mode with no system bars in it.
        if (maximized && onToggleMaximize != null) {
            GridlinkDetailCircleButton(
                icon = Icons.Outlined.FullscreenExit,
                label = stringResource(R.string.gridlink_exit_full_screen),
                onClick = onToggleMaximize,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(GridlinkSpacing.s12),
            )
        }
    }

    // Hides the status and navigation bars while this message owns the display, and puts them back
    // on the way out however the reader leaves. See [GridlinkImmersive] for why that is a
    // DisposableEffect rather than a pair of calls.
    GridlinkImmersive(enabled = maximized)

    if (showingMore) {
        GridlinkThreadMoreSheet(
            message = message,
            // The same split the bar made, computed the same way from the same three inputs, so the
            // sheet can never offer an action that is also sitting on the bar behind it. 🔴 `slots`
            // has to match the bar's or the two disagree about what overflowed.
            layout = gridlinkToolbarLayout(
                enabled = toolbarActions,
                hasUnsubscribe = message.unsubscribe != null,
                slots = SLOTS,
                hasSheetRows = hasSheetRows,
            ),
            starred = starred,
            onAction = { action ->
                showingMore = false
                dispatch(action)
            },
            onTags = onSetTag?.let {
                {
                    showingMore = false
                    showingTags = true
                }
            },
            onViewHeaders = loadHeaders?.let {
                {
                    showingMore = false
                    showingHeaders = true
                }
            },
            onDismiss = { showingMore = false },
        )
    }

    if (showingHeaders && loadHeaders != null) {
        GridlinkHeadersSheet(
            subject = message.subject,
            load = loadHeaders,
            onDismiss = { showingHeaders = false },
        )
    }

    if (showingTags && onSetTag != null) {
        GridlinkTagPickerSheet(
            definitions = tagDefinitions,
            applied = message.tags,
            onSetTag = onSetTag,
            onManageTags = onManageTags?.let {
                {
                    showingTags = false
                    it()
                }
            },
            onDismiss = { showingTags = false },
        )
    }

    if (confirmingUnsubscribe) {
        GridlinkDialog(
            title = stringResource(R.string.gl_thread_unsubscribe_title, message.sender),
            confirmLabel = stringResource(R.string.gl_thread_unsubscribe),
            onConfirm = {
                confirmingUnsubscribe = false
                onAction(GridlinkThreadAction.UNSUBSCRIBE)
            },
            onDismiss = { confirmingUnsubscribe = false },
        ) {
            Text(
                // ⚠️ States the side effect, which is the entire reason this dialog exists. An
                // unsubscribe request is a signed confirmation to a bulk sender that the address is
                // live and monitored, and for a sender acting in bad faith that is worth more than
                // the mail they were sending. Anyone who cares should archive instead, and they can
                // only decide that if the app says so.
                //
                // 🔴 Three sentences, because the three methods genuinely do three different things
                // and one shared sentence would be wrong for two of them. The old copy said "sends
                // a request" for all of them, which was a plain lie about the mailto path, where
                // nothing goes anywhere until the reader presses send on a draft they can read.
                text = gridlinkUnsubscribeWarning(message),
                style = GridlinkType.body,
                color = colors.textSecondary,
            )
        }
    }
}

/** How many files are drawn without folding them away. */
private const val ATTACHMENTS_UNFOLDED = 2

/** How tall the unfolded file list may grow before it scrolls: a little over four files. */
private val ATTACHMENTS_MAX_HEIGHT = 220.dp

/** "7 attachments", standing in for the seven until it is tapped. Dressed as their chip. */
@Composable
private fun GridlinkAttachmentFold(count: Int, unfolded: Boolean, onToggle: () -> Unit) {
    val colors = GridlinkTheme.colors
    val shape = RoundedCornerShape(GridlinkRadii.pill)
    val turn by animateFloatAsState(
        // The list opens above the action bar and below this line, so shut points down.
        targetValue = if (unfolded) 180f else 0f,
        animationSpec = GridlinkMotion.standard(),
        label = "attachmentChevron",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceRaised, shape)
            .border(GridlinkDimens.hairline, colors.surfaceBorder, shape)
            .clickable(
                onClickLabel = stringResource(
                    if (unfolded) R.string.gl_thread_attachments_hide else R.string.gl_thread_attachments_show,
                ),
                onClick = onToggle,
            )
            .padding(horizontal = GridlinkSpacing.s16, vertical = GridlinkSpacing.s12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.AttachFile,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = pluralStringResource(R.plurals.gl_thread_attachments, count, count),
            style = GridlinkType.chip,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f).padding(start = GridlinkSpacing.s8),
        )
        Icon(
            imageVector = Icons.Filled.ExpandMore,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(20.dp).rotate(turn),
        )
    }
}

/**
 * What an empty body means, when it means something: still coming, or arrived with nothing in it.
 *
 * 🔴 Both used to be a blank page under a healthy header, which is what a broken app looks like
 * (support, 2026-12-12). [hasOther] keeps the second line off mail that is only a file or an
 * invitation, where the empty body is not news. The wait is named only once it is long enough to
 * notice, so a message already on the phone does not flash a word on its way in.
 */
@Composable
private fun GridlinkBodyStatus(message: GridlinkMessage, hasOther: Boolean, modifier: Modifier = Modifier) {
    if (message.body.isNotBlank()) return
    var waited by remember(message.id) { mutableStateOf(false) }
    LaunchedEffect(message.id) {
        delay(BODY_LOADING_NOTICE_MS)
        waited = true
    }
    val said = when {
        message.bodyLoading -> R.string.gl_thread_body_loading.takeIf { waited }
        hasOther -> null
        else -> R.string.gl_thread_body_empty
    } ?: return
    Text(
        text = stringResource(said),
        style = GridlinkType.body,
        color = GridlinkTheme.colors.textSecondary,
        modifier = modifier.padding(horizontal = GridlinkSpacing.s20, vertical = GridlinkSpacing.s16),
    )
}

/** How long a body may take before the page says it is loading. */
private const val BODY_LOADING_NOTICE_MS = 400L

/**
 * Who sent it and when, on one line, with the raw address and the to-line a tap away.
 *
 * 🔴 No avatar circle and no sender initials. §9 bans them in the list and the ban does not stop at
 * the list: the identity bar is this design's answer to "which sender is this at a glance", and an
 * avatar next to it would be a second, weaker answer to the same question.
 *
 * ## 🔴 Why the address hides, when the whole point of showing it was that it should not
 * This block was three lines, and the reasoning was sound: a display name is what a phishing attempt
 * controls completely, so a header showing only "HR Benefits" has hidden the one field worth
 * checking. What that argument missed is the cost. Tate, on a folded display: the header "takes
 * up a huge part of screen real estate". Three metadata lines plus a banner before a word of the
 * message is a header that has to be scrolled past on every single message to pay for a check that
 * is worth making on a few.
 *
 * So it collapses rather than disappears, and the chevron is load-bearing: it is the difference
 * between a field the app is hiding and a field the reader has not opened yet. Anyone who wants to
 * verify a sender is one tap from the full address, in the place they already look for it, and the
 * other ninety-nine messages cost one line. A checkbox in Settings would have been the wrong
 * answer, because the reader who needs this needs it on *this* message and cannot know in advance
 * which one that is.
 *
 * ⚠️ Collapsed state is per-composition and deliberately not remembered across messages. Expanding
 * one sender is a question about that sender, not a preference.
 */
/*
 * [banded] draws the same block above the reading pane's glass instead of inside it, which is where
 * it lives in two panes now that the subject moved up there ("take the subject and the header out of
 * the window and display above in the newly created space"). Two things change and nothing else:
 * the sender-domain colour bar goes, because it is an edge marker for a row inside a panel and in
 * the band it would sit outside the pane's left margin, and the horizontal padding goes with it so
 * the sender name starts on the same pixel column as the subject directly above it. The vertical
 * padding tightens because the band already pads itself; the point of the move was reading room.
 */
@Composable
private fun GridlinkThreadSender(
    message: GridlinkMessage,
    modifier: Modifier = Modifier,
    banded: Boolean = false,
    trailingGap: Dp = 0.dp,
) {
    val colors = GridlinkTheme.colors
    val mode = GridlinkTheme.look
    var expanded by remember(message.address) { mutableStateOf(false) }
    val chevronTurn by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = GridlinkMotion.standard(),
        label = "senderChevron",
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        if (!banded) {
            Box(
                modifier = Modifier
                    .width(GridlinkDimens.senderBarWidth)
                    .fillMaxHeight()
                    .background(gridlinkSenderBarColor(mode, message.domain)),
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                // The whole block is the target, not the chevron. A 24dp glyph is a miserable thing
                // to hit on a phone, and there is nothing else in this header to tap.
                .clickable { expanded = !expanded }
                .padding(
                    start = if (banded) 0.dp else GridlinkSpacing.rowHorizontal,
                    // 🔴 [trailingGap] on the END only. Maximized floats the restore button over this
                    // corner, and the chevron is the last thing in this row: without the gap the
                    // button lands squarely on it, which hides the one control that says the address
                    // is being withheld rather than missing. The gap moves the row's own contents in,
                    // it does not move the block, so the sender name still starts where it did.
                    end = (if (banded) 0.dp else GridlinkSpacing.rowHorizontal) + trailingGap,
                    top = if (banded) GridlinkSpacing.s4 else GridlinkSpacing.s16,
                    bottom = if (banded) GridlinkSpacing.s4 else GridlinkSpacing.s16,
                ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = message.sender,
                    style = GridlinkType.senderName,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = message.timestamp,
                    style = GridlinkType.timestamp,
                    color = colors.textSecondary,
                    modifier = Modifier.padding(start = GridlinkSpacing.s8),
                )
                Icon(
                    imageVector = Icons.Filled.ExpandMore,
                    // Names the thing behind the chevron rather than the chevron, because a screen
                    // reader user cannot see that the address is the part being withheld.
                    contentDescription = stringResource(
                        if (expanded) {
                            R.string.gl_thread_sender_hide_details
                        } else {
                            R.string.gl_thread_sender_show_details
                        },
                    ),
                    tint = colors.textSecondary,
                    modifier = Modifier
                        .padding(start = GridlinkSpacing.s8)
                        .size(18.dp)
                        .rotate(chevronTurn),
                )
            }
            if (expanded) {
                val fullDate = rememberFullMailDate(message.receivedAt)
                Text(
                    text = message.address,
                    style = GridlinkType.metadata,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = GridlinkSpacing.s8),
                )
                // 🔴 The real To header once the body fetch has supplied it ([GridlinkMessage.toLine]),
                // the signed-in address until then. The fallback used to be the whole line, and it
                // says who is READING, not what the header holds: a message delivered to an alias
                // claimed it was addressed to the main identity, on the one screen whose job is to
                // let you check exactly that (GitHub #43). A bcc'd message legitimately shows the
                // header's recipients rather than you — that is what the header says.
                //
                // Blank is the chrome's default (see [GridlinkChromeConfig]), and "to " on its own
                // is worse than no line at all, so when neither source knows, the whole row goes.
                val readerAddress = LocalGridlinkChrome.current.config.account
                val toLine = message.toLine.joinToString(", ").ifBlank { readerAddress }
                if (toLine.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.gl_thread_sender_to, toLine),
                        style = GridlinkType.metadata,
                        color = colors.textSecondary,
                        // Two, not one: with several recipients a single ellipsised line can cut off
                        // the very address the reader opened this block to find.
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // The stamp in the row above is the list's short one ("18 Aug", "Yesterday");
                // this is the whole thing, in the phone's own date order and 12/24-hour clock.
                if (fullDate.isNotBlank()) {
                    Text(
                        text = fullDate,
                        style = GridlinkType.metadata,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * The blocked-images notice, and the two ways out of it.
 *
 * 🔴 It is in the message, not in a menu. Upstream puts the same two controls behind the overflow,
 * which is a defensible place for a setting and the wrong place for this: the reader is looking at a
 * message with holes in it and needs to be told why, in the same glance. A control the reader has to
 * go looking for is one they will only find after deciding the app is broken.
 *
 * The two actions are genuinely different promises and the labels say so. **Show** is once, for this
 * message, and is forgotten the moment it closes. **Always** writes the sender into a list that
 * outlives the app being killed, and from then on their mail loads pictures on open. That second one
 * is a standing permission granted to somebody else, so it names them rather than saying "always".
 */
@Composable
private fun GridlinkImagesBanner(
    sender: String,
    onShowOnce: () -> Unit,
    onAlwaysAllow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = GridlinkTheme.colors
    val show = stringResource(R.string.gl_thread_images_show)
    val always = stringResource(R.string.gl_thread_images_always)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surfaceRaised)
            .padding(
                start = GridlinkSpacing.s20,
                end = GridlinkSpacing.s12,
                top = GridlinkSpacing.s8,
                bottom = GridlinkSpacing.s8,
            ),
    ) {
        // 🔴 The two actions never shrink, so whatever they leave is all the sentence gets. With a
        // large font in half a fold that was one syllable a line, all the way down the screen
        // (GitHub #46). When there is no room for prose beside them, they go underneath it.
        val actions = with(LocalDensity.current) {
            listOf(show, always).sumOf { measurer.measure(it, GridlinkType.chip, maxLines = 1).size.width }.toDp()
        } + GridlinkSpacing.s8 * 4
        val stacked = maxWidth - actions - BANNER_ICON - GridlinkSpacing.s12 * 2 < BANNER_PROSE_MIN.gridlinkGrown()
        val buttons: @Composable RowScope.() -> Unit = {
            GridlinkImagesBannerAction(label = show, onClick = onShowOnce)
            GridlinkImagesBannerAction(label = always, onClick = onAlwaysAllow)
        }
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.HideImage,
                    contentDescription = null,
                    tint = colors.textSecondary,
                    modifier = Modifier.size(BANNER_ICON),
                )
                Text(
                    // States the consequence, which is the entire reason the block exists. "Images blocked"
                    // alone reads as a limitation of the app; this reads as a thing it did on purpose.
                    text = stringResource(R.string.gl_thread_images_blocked, sender),
                    style = GridlinkType.metadata,
                    color = colors.textSecondary,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = GridlinkSpacing.s12),
                )
                if (!stacked) buttons()
            }
            if (stacked) Row(modifier = Modifier.align(Alignment.End), content = buttons)
        }
    }
}

private val BANNER_ICON = 18.dp

/** The narrowest the banner's sentence may get before its actions move to a line of their own. */
private val BANNER_PROSE_MIN = 120.dp

/** One word in the banner, tappable. A text button, because two of them beside prose is enough. */
@Composable
private fun GridlinkImagesBannerAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = GridlinkTheme.colors
    Text(
        text = label,
        style = GridlinkType.chip,
        color = colors.accent,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(GridlinkRadii.pill))
            .clickable(onClick = onClick)
            .padding(horizontal = GridlinkSpacing.s8, vertical = GridlinkSpacing.s8),
    )
}

// GridlinkImagesAllowedBanner used to live here: a standing "Images always load from X." bar with a
// Stop action, shown on every message from an allowed sender. It is gone. The reasoning for it was
// that a permission you cannot see and cannot revoke where you granted it is not really a
// permission — true, and satisfied by Settings → Privacy, which lists every allowed sender with a
// remove and a clear-all. What the bar actually did was spend a permanent line at the top of every
// affected message restating what the loaded images below it already showed.

/**
 * One attachment, as a chip.
 *
 * Shared with [GridlinkEventScreen], which draws the same chip for a file hung off an appointment.
 * It lives here because this is where it was written and where the harder case (save button, four
 * files on one message) is; a calendar attachment is the same object with a different ticket
 * inside it, and giving it a chip of its own would be two chips to keep looking alike.
 *
 * Clickable exactly when [onOpen] is non-null. The rule this replaces ("deliberately not clickable,
 * nothing in this prototype can open a file") survives as the null branch: a fixture's chip, with
 * no bytes anywhere behind it, still refuses to highlight under the thumb and then do nothing.
 *
 * ## 🔴 Save is a separate button, not a long-press
 * The body of the chip keeps doing exactly what it did — one tap, opens. The review corpus's
 * clearest single warning is against changing a gesture people already have in their fingers
 * ("the long press timing has been changed so now opens an email if you don't hold it long
 * enough and has ruined [it]", and a whole cluster of 1-stars behind it), so saving gets its own
 * visible target instead of a hidden hold. It is also the discoverable answer: nobody long-presses
 * a file to find out whether an app they just installed can keep it.
 */
@Composable
internal fun GridlinkAttachmentChip(
    attachment: GridlinkAttachment,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null,
    onSave: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
) {
    val colors = GridlinkTheme.colors
    val shape = RoundedCornerShape(GridlinkRadii.pill)
    // Either trailing button costs the chip the same height, so the padding is decided once. Both at
    // once never happens and is not designed for: saving is a reader's verb over a message, removing
    // is a writer's verb over an appointment, and no chip is ever both.
    val trailing = onSave != null || onRemove != null
    Row(
        modifier = modifier
            .clip(shape)
            .background(colors.surfaceRaised, shape)
            .border(GridlinkDimens.hairline, colors.surfaceBorder, shape)
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
            // 🔴 The padding shrinks around the save button so the chip does NOT get taller for
            // having one. The button is a 36dp target that already contains its own breathing room,
            // and 12dp of chip padding on top of it would grow a 44dp chip to 60 — a third again
            // for one icon, in the one place a message with four files can least afford it.
            .padding(
                start = GridlinkSpacing.s16,
                end = if (trailing) GridlinkSpacing.s4 else GridlinkSpacing.s16,
                top = if (trailing) GridlinkSpacing.s4 else GridlinkSpacing.s12,
                bottom = if (trailing) GridlinkSpacing.s4 else GridlinkSpacing.s12,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.AttachFile,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = attachment.name,
            style = GridlinkType.chip,
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f, fill = false)
                .padding(start = GridlinkSpacing.s8),
        )
        Text(
            text = attachment.size,
            style = GridlinkType.timestamp,
            color = colors.textSecondary,
            modifier = Modifier.padding(start = GridlinkSpacing.s12),
        )
        if (onSave != null) {
            Box(
                modifier = Modifier
                    .padding(start = GridlinkSpacing.s8)
                    .size(36.dp)
                    .clip(CircleShape)
                    // Its own clickable INSIDE the chip's: Compose gives the tap to the innermost
                    // handler, so the save target does not also open the file behind it.
                    .clickable(onClick = onSave),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.FileDownload,
                    // Named for where it ends up, not for the mechanism: "download" is what the
                    // tap already did when it opened the file, and the difference the user cares
                    // about is that this one is still there tomorrow.
                    contentDescription = stringResource(R.string.gl_thread_attachment_save, attachment.name),
                    tint = colors.textSecondary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (onRemove != null) {
            Box(
                modifier = Modifier
                    .padding(start = GridlinkSpacing.s8)
                    .size(36.dp)
                    .clip(CircleShape)
                    // Inside the chip's own clickable, for the save button's reason: the innermost
                    // handler takes the tap, so removing a file cannot also download it first.
                    .clickable(onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    // Named for what it does to the appointment, not to the chip. The file leaves
                    // the server, so "remove from this event" is the honest label and "clear" or
                    // "dismiss" would both suggest the chip is what is going away.
                    contentDescription = stringResource(
                        R.string.gl_thread_attachment_remove_from_event,
                        attachment.name,
                    ),
                    tint = colors.textSecondary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * Everything you can do to an open message.
 *
 * 🔴 [REPLY] is the accent circle, [FORWARD] and [ARCHIVE] share the pill with a More slot, and the
 * rest live behind More ([GridlinkThreadMoreSheet]). Reply is deliberately not in the pill as well:
 * two controls that do the same thing on one 64dp baseline is how you end up tapping the wrong one,
 * and the circle is already the loudest object on the screen. The circle carries the word "Reply"
 * for the same reason, see [GridlinkDetailAccentButton].
 *
 * ## 🔴 [STAR] and [UNSTAR] are the exception: they are up at the title, not down at the baseline
 * Everything else in this enum is a one-way verb that ends with the message somewhere else, so the
 * baseline is where they belong. Starring is a switch on the message you are looking at, it is
 * reversible, and its whole point is that you can see the answer without pressing anything. None of
 * that fits a row of verbs. The two other places it could have gone are closed: the pill is settled
 * at three slots after Tate called four "way too crowded" (see [GridlinkThreadActionPill]), and
 * burying a switch under More would hide the state as well as the control. So it is a lit circle
 * beside the subject, which is [GridlinkDetailFrame]'s `titleAction` slot.
 *
 * Two entries rather than one TOGGLE because everything downstream is a set-a-value call, not a
 * flip-whatever-you-find call. A single TOGGLE would have to re-read the current state somewhere
 * else in the chain, and that is exactly where a double tap turns into a lost write.
 */
enum class GridlinkThreadAction {
    REPLY,
    REPLY_ALL,
    FORWARD,
    ARCHIVE,
    SPAM,
    UNSUBSCRIBE,
    STAR,
    UNSTAR,
    DELETE,
    MOVE,
    MARK_UNREAD,
    PRINT,
    SNOOZE,
}

/**
 * Where a [ThreadToolbarAction] the reader enabled actually goes when it is pressed.
 *
 * Two enums rather than one, and the seam is deliberate. [ThreadToolbarAction] is a preference: it
 * is persisted by name, it is exported in backups, and it must not change shape because the UI grew
 * a case. This one is a dispatch instruction, and it has entries no switch will ever offer (REPLY
 * owns the accent circle, UNSTAR is the other half of a toggle, UNSUBSCRIBE is contextual). Fusing
 * them would put the settings screen's stability at the mercy of the reading screen's wiring.
 *
 * 🔴 STAR is the one entry that cannot be mapped without knowing the message. Everything downstream
 * is a set-a-value call rather than a flip-what-you-find call (see [GridlinkThreadAction]), so the
 * caller passes [starred] and gets the action that moves it to the other state.
 */
internal fun ThreadToolbarAction.gridlinkThreadAction(starred: Boolean): GridlinkThreadAction = when (this) {
    ThreadToolbarAction.REPLY_ALL -> GridlinkThreadAction.REPLY_ALL
    ThreadToolbarAction.FORWARD -> GridlinkThreadAction.FORWARD
    ThreadToolbarAction.ARCHIVE -> GridlinkThreadAction.ARCHIVE
    ThreadToolbarAction.DELETE -> GridlinkThreadAction.DELETE
    ThreadToolbarAction.MOVE -> GridlinkThreadAction.MOVE
    ThreadToolbarAction.MARK_UNREAD -> GridlinkThreadAction.MARK_UNREAD
    ThreadToolbarAction.STAR -> if (starred) GridlinkThreadAction.UNSTAR else GridlinkThreadAction.STAR
    ThreadToolbarAction.PRINT -> GridlinkThreadAction.PRINT
    ThreadToolbarAction.JUNK -> GridlinkThreadAction.SPAM
    ThreadToolbarAction.SNOOZE -> GridlinkThreadAction.SNOOZE
}

/**
 * The words on the button, matched to the words on the switch that put it there.
 *
 * 🔴 Star is the only one whose label depends on state, for [GridlinkDetailToggleButton]'s reason:
 * a control names what it will DO, so on a starred message the button says "Remove star". Every
 * other action reads the same in the bar, in the More sheet and in settings, and it has to: the
 * settings screen is a map of this bar.
 */
@Composable
internal fun gridlinkToolbarLabel(action: ThreadToolbarAction, starred: Boolean): String = stringResource(
    when (action) {
        ThreadToolbarAction.REPLY_ALL -> R.string.settings_thread_action_reply_all
        ThreadToolbarAction.FORWARD -> R.string.settings_thread_action_forward
        ThreadToolbarAction.ARCHIVE -> R.string.settings_thread_action_archive
        ThreadToolbarAction.DELETE -> R.string.settings_thread_action_delete
        ThreadToolbarAction.MOVE -> R.string.settings_thread_action_move
        ThreadToolbarAction.MARK_UNREAD -> R.string.settings_thread_action_mark_unread
        ThreadToolbarAction.STAR -> if (starred) R.string.a11y_unfavourite else R.string.settings_thread_action_star
        ThreadToolbarAction.PRINT -> R.string.settings_thread_action_print
        ThreadToolbarAction.JUNK -> R.string.settings_thread_action_junk
        ThreadToolbarAction.SNOOZE -> R.string.settings_thread_action_snooze
    },
)

/** The glyph for each, shared by the bar and the sheet so one action never wears two icons. */
internal fun gridlinkToolbarIcon(action: ThreadToolbarAction, starred: Boolean): ImageVector = when (action) {
    ThreadToolbarAction.REPLY_ALL -> Icons.AutoMirrored.Outlined.ReplyAll
    ThreadToolbarAction.FORWARD -> Icons.AutoMirrored.Outlined.Forward
    ThreadToolbarAction.ARCHIVE -> Icons.Outlined.Archive
    ThreadToolbarAction.DELETE -> Icons.Outlined.Delete
    ThreadToolbarAction.MOVE -> Icons.Outlined.DriveFileMove
    ThreadToolbarAction.MARK_UNREAD -> Icons.Outlined.MarkEmailUnread
    ThreadToolbarAction.STAR -> if (starred) Icons.Filled.Star else Icons.Outlined.StarBorder
    ThreadToolbarAction.PRINT -> Icons.Outlined.Print
    ThreadToolbarAction.JUNK -> Icons.Outlined.Report
    ThreadToolbarAction.SNOOZE -> Icons.Outlined.Snooze
}

/**
 * How the enabled actions are split between the bar's slots and its More sheet.
 *
 * 🔴 Three slots total and the third is More whenever anything is left over, which is the shape
 * Tate settled on when four labelled controls made the reading pane "way too crowded". So the
 * honest reading of "shows the first three" is: three when three is all there is, otherwise two and
 * a door to the rest. A bar that grew a fourth slot for a reader who enabled a fourth action would
 * reintroduce the crowding the overflow was built to fix.
 *
 * ⚠️ Unsubscribe counts toward the overflow without being in [enabled]. It is contextual — it exists
 * only on a message carrying a `List-Unsubscribe` header — so it can never hold a permanent slot,
 * but it is real content in the sheet and the More button has to appear for it. That is why a
 * message with an unsubscribe header can show two actions where the one below it shows three: the
 * bar reflects what THIS message can do.
 */
internal data class GridlinkToolbarLayout(
    val inBar: List<ThreadToolbarAction>,
    val inSheet: List<ThreadToolbarAction>,
    val showMore: Boolean,
)

internal fun gridlinkToolbarLayout(
    enabled: Set<ThreadToolbarAction>,
    hasUnsubscribe: Boolean,
    slots: Int = SLOTS,
    /**
     * True when the sheet carries rows of its own that are not toolbar actions (Tags, View
     * headers). Unsubscribe's rule: real content in the sheet, so More has to appear for it even
     * when every enabled action fits on the bar. Without it a reader with three actions or fewer
     * could never reach Tags or the headers at all.
     */
    hasSheetRows: Boolean = false,
): GridlinkToolbarLayout {
    // The enum's order, never the set's. A Set has no order worth trusting, and the whole
    // fixed-order decision rests on this line.
    val ordered = ThreadToolbarAction.entries.filter { it in enabled }
    val showMore = ordered.size > slots || hasUnsubscribe || hasSheetRows
    val room = if (showMore) slots - 1 else slots
    val inBar = when {
        ordered.size <= room -> ordered
        // 🔴 One slot is the one case enum order gets wrong. It would hand the last control to
        // Forward, and Tate named the survivor when he cut the pane to two: *"its gonna only be
        // able to hold one control + more. so do archive and more"*. Forward is a compose action
        // that opens a whole screen anyway, so a tap through More costs it nothing; Archive is the
        // one that has to be reachable without opening anything.
        room == 1 && ThreadToolbarAction.ARCHIVE in ordered -> listOf(ThreadToolbarAction.ARCHIVE)
        else -> ordered.take(room)
    }
    // ⚠️ Filtered, not dropped. `drop(inBar.size)` was right only while the bar was always a
    // prefix of [ordered], and the one-slot rule above breaks that.
    return GridlinkToolbarLayout(
        inBar = inBar,
        inSheet = ordered.filterNot { it in inBar },
        showMore = showMore,
    )
}

/** Slots on the bar, More included. See [GridlinkThreadActionPill]. */
private const val SLOTS = 3

// PANE_SLOTS (2) used to live here: the reading pane's bar held one control plus More, because three
// slots plus Reply plus the scaffold's parked "+" read as cramped on the real device. The "+" now
// sits with the list in two panes, so the pane's bar is the folded bar again (three slots, Forward
// back on it) and the one-slot rule in [gridlinkToolbarLayout] is only reached by a narrow window.

/**
 * The secondary actions, in the same shell the nav pill uses on the list.
 *
 * The bottom of every screen in this app is one wide pill plus one accent circle, and a thread that
 * arranged its actions any other way would read as a different product. Reply gets the circle, which
 * is the same relationship the list has between navigation and Compose.
 *
 * ## 🔴 Three slots, the third being More
 * This pill used to hold four contextual actions, and in §7's reading pane four labelled slots plus
 * the Reply circle plus the scaffold's parked "+" put six controls on one baseline about 460dp wide.
 * Tate called it "way too crowded" and picked the overflow. The same three slots everywhere, full
 * screen included — a pill that changed its population with the window would be two bars to learn.
 *
 * ## What is IN those slots is now the reader's
 * Tate, 2026-08-10: "the dynamic control bar at the bottom in unfolded mode should be
 * customizable, make that an option in settings." The count did not change and the crowding verdict
 * still stands; only the contents moved into [ThreadToolbarAction], and [gridlinkToolbarLayout] does
 * the fitting. This composable is now pure rendering: it is handed a decided layout and draws it.
 *
 * ⚠️ Deliberately NOT a reorderable list. He picked fixed order over drag-to-arrange, so there is
 * nothing here that reads a stored position — see [ThreadToolbarAction] for why the enum's own
 * declaration order is the whole ordering mechanism.
 */
@Composable
private fun GridlinkThreadActionPill(
    layout: GridlinkToolbarLayout,
    starred: Boolean,
    onAction: (GridlinkThreadAction) -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GridlinkDetailActionPill(modifier = modifier) {
        layout.inBar.forEach { action ->
            GridlinkDetailActionItem(
                label = gridlinkToolbarLabel(action, starred),
                icon = gridlinkToolbarIcon(action, starred),
                onClick = { onAction(action.gridlinkThreadAction(starred)) },
                // 🔴 Equal weights, so two enabled actions each take half the pill rather than
                // sitting at its left end. The pill is the same width whatever is in it, and a bar
                // whose buttons moved when a setting changed would be a different bar every time.
                modifier = Modifier.weight(1f),
            )
        }
        if (layout.showMore) {
            GridlinkDetailActionItem(
                label = stringResource(R.string.message_more),
                icon = Icons.Outlined.MoreHoriz,
                onClick = onMore,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * What the pill's More slot opens: the actions worth having that are not worth a permanent slot.
 *
 * ## 🔴 Which actions, and why it depends on the message
 * Two sources, in this order: the message's own Unsubscribe if it has one, then whatever the
 * reader's enabled set could not fit on the bar ([gridlinkToolbarLayout]). The first is contextual
 * and cannot be configured; the second is entirely their choice, Reply all and Junk included, which
 * is why this sheet no longer names a single action of its own.
 *
 * This used to hard-code "Reply all OR Unsubscribe, then Spam", and the OR was the interesting part:
 * on a bulk mailing, replying to everyone means replying to a no-reply robot and a mailing list. It
 * is gone because Reply all is now a switch — a reader who never wants it turns it off everywhere
 * rather than having the app guess per message — and Reply is still on the circle regardless.
 *
 * 🔴 The signal is the message's own `List-Unsubscribe` header and nothing else. It used to be
 * [GridlinkMessage.automated] — a guess off the local part of the address — with a note here saying
 * to swap it when real mail landed, and the two do disagree exactly as that note predicted: plenty
 * of bulk mail ships no header, and plenty of newsletters come from a named human. The header
 * arrives with the body, so on a message whose fetch has not answered yet this shows Reply all and
 * changes when it does. Appearing late is the honest failure; offering it on a guess is not.
 */
@Composable
private fun GridlinkThreadMoreSheet(
    message: GridlinkMessage,
    layout: GridlinkToolbarLayout,
    starred: Boolean,
    onAction: (GridlinkThreadAction) -> Unit,
    onTags: (() -> Unit)?,
    onViewHeaders: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    GridlinkCenterSheet(onDismiss = onDismiss) {
        // Restates which message is being acted on, same rule as the folder sheet: the sheet covers
        // the thing it acts on, and on the reading pane that thing may not be the only message on
        // screen.
        GridlinkSheetHeading(
            title = message.sender,
            icon = Icons.Outlined.Email,
            subline = message.subject,
        )
        GridlinkSheetDivider()
        // 🔴 First, above the reader's own overflow. It is the only row here that is about THIS
        // message rather than about the reader's layout, and it is the one they opened the sheet
        // for on a message that has it.
        if (message.unsubscribe != null) {
            GridlinkSheetAction(
                label = stringResource(R.string.gl_thread_unsubscribe),
                icon = Icons.Outlined.Unsubscribe,
                onClick = { onAction(GridlinkThreadAction.UNSUBSCRIBE) },
            )
        }
        // 🔴 Tags live here and not on the bar, deliberately. The bar is the reader's own set of
        // one-tap verbs and every entry in it is a switch in Settings; tagging is not a verb but a
        // second sheet, so a slot for it would be a button that opens another button. It sits above
        // the overflow with Unsubscribe for the same reason that one does: both are about THIS
        // message rather than about the reader's chosen layout.
        if (onTags != null) {
            GridlinkSheetAction(
                label = stringResource(R.string.settings_tags_title),
                icon = Icons.Outlined.Sell,
                onClick = onTags,
            )
        }
        // About THIS message too, so it sits with Tags above the reader's overflow.
        if (onViewHeaders != null) {
            GridlinkSheetAction(
                label = stringResource(R.string.message_view_headers),
                icon = Icons.Outlined.Code,
                onClick = onViewHeaders,
            )
        }
        // Everything the bar could not fit, in the same order it would have shown them. The sheet is
        // the continuation of the bar, not a second menu with its own opinions, so an action never
        // changes name or icon on the way in here.
        layout.inSheet.forEach { action ->
            GridlinkSheetAction(
                label = gridlinkToolbarLabel(action, starred),
                icon = gridlinkToolbarIcon(action, starred),
                onClick = { onAction(action.gridlinkThreadAction(starred)) },
            )
        }
        GridlinkSheetFooterSpace()
    }
}

/**
 * Builds a reply to [message].
 *
 * 🔴 It does not reuse [GridlinkComposeDraft.Reply], which is hard-wired to the Ridley thread for
 * the brief's §1d mockup. Opening the Dalton Energy statement and getting a reply addressed to Ridley
 * with a schedule PDF quoted under it would be a demo that lies, which is the one thing the sample
 * data rules in [GridlinkSample] exist to prevent.
 *
 * The recipient is matched out of [GridlinkSampleContacts] by sender and domain (see
 * [GridlinkSampleContacts.forSender]) so a reply to someone in the address book carries their real
 * card, and falls back to a card built from the message header when it does not, which is what a
 * reply to a no-reply robot should look like.
 */
internal fun gridlinkReplyTo(context: Context, message: GridlinkMessage): GridlinkComposeRequest {
    val known = GridlinkSampleContacts.forSender(message.sender, message.domain)
    val recipient = known ?: GridlinkContact(
        id = message.id,
        given = "",
        family = message.sender,
        role = message.domain,
        email = message.address,
    )
    val subject = if (message.subject.startsWith("Re: ", ignoreCase = true)) {
        message.subject
    } else {
        "Re: ${message.subject}"
    }
    return GridlinkComposeRequest(
        draft = GridlinkComposeDraft(
            title = context.getString(R.string.message_reply),
            recipients = listOf(recipient),
            recipientQuery = "",
            subject = subject,
            body = "",
            quoted = gridlinkReplyQuote(context, message),
            attachments = emptyList(),
        ),
        focus = GridlinkComposeField.BODY,
    )
}

/**
 * Builds a reply-all to [message] from the list row alone: the sender in TO and the "Reply all"
 * title.
 *
 * [GridlinkMessage] carries one sender and no To or Cc list, so this is only the starting point.
 * The host fetches the original on the account that owns it and [gridlinkAddressedReply] replaces
 * the addressing with [gridlinkReplyAllAddressing] (everyone on the original minus the sending
 * account's own addresses, CC kept as CC) and adds the In-Reply-To and References. If that fetch
 * fails the reply goes to the sender only and the composer says so.
 */
internal fun gridlinkReplyAllTo(context: Context, message: GridlinkMessage): GridlinkComposeRequest {
    val reply = gridlinkReplyTo(context, message)
    return reply.copy(draft = reply.draft.copy(title = context.getString(R.string.message_reply_all)))
}

/**
 * Builds a forward of [message].
 *
 * Three things differ from a reply and each is load-bearing. There is no recipient, because a
 * forward is the one compose action where the app cannot guess who it is for, so the TO field takes
 * focus instead of the body. The attachment travels, because a forwarded invoice without the invoice
 * is the most annoying possible outcome. And the subject is prefixed "Fwd: " rather than "Re: ",
 * which is the only thing telling the far end this is a relay and not a conversation.
 *
 * 🔴 [attachments] comes from the caller, and it must be chips something is actually holding the
 * bytes behind (see [GridlinkAttacher.adopt]). It used to be `message.attachments`, which is the
 * READER's chips: those carry a part index as their id ("0", "1"), no attacher ever minted them, and
 * so every forward of a message with a file refused to send with "has no file behind it. Remove and
 * attach again to send." The file travelling is the whole point of the paragraph above, so the
 * caller stages it first and hands the staged chips in. Defaults to none for the screenshot build,
 * where there is no attacher and therefore no honest chip to show.
 */
internal fun gridlinkForward(
    context: Context,
    message: GridlinkMessage,
    attachments: List<GridlinkAttachment> = emptyList(),
): GridlinkComposeRequest {
    val subject = if (message.subject.startsWith("Fwd: ", ignoreCase = true)) {
        message.subject
    } else {
        "Fwd: ${message.subject}"
    }
    return GridlinkComposeRequest(
        draft = GridlinkComposeDraft(
            title = context.getString(R.string.message_forward),
            recipients = emptyList(),
            recipientQuery = "",
            subject = subject,
            body = "",
            quoted = gridlinkForwardQuote(context, message),
            attachments = attachments,
        ),
        focus = GridlinkComposeField.TO,
    )
}

/**
 * [iso] as a full date and time ("Tue, Aug 18, 2026, 9:41 AM"), or "" when there is none.
 *
 * Built from the phone's own settings rather than a fixed pattern: the locale picks the order and
 * the words, and the system 12/24-hour switch picks the clock, which a pattern read off the
 * language alone would ignore.
 */
@Composable
private fun rememberFullMailDate(iso: String?): String {
    val context = LocalContext.current
    val locale = context.resources.configuration.locales[0]
    val is24 = DateFormat.is24HourFormat(context)
    return remember(iso, locale, is24) {
        val skeleton = if (is24) "EEEdMMMyyyyHHmm" else "EEEdMMMyyyyhmma"
        val pattern = DateFormat.getBestDateTimePattern(locale, skeleton)
        MailDates.formatWith(iso, DateTimeFormatter.ofPattern(pattern, locale))
    }
}

/** The hidden sliver a body lays out in first, so the height it reports is its own. */
private val BODY_PROBE_HEIGHT = 1.dp
