package app.gridlink.ui.gridlink

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.FormatBold
import androidx.compose.material.icons.outlined.FormatClear
import androidx.compose.material.icons.outlined.FormatItalic
import androidx.compose.material.icons.outlined.FormatListBulleted
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.FormatStrikethrough
import androidx.compose.material.icons.outlined.FormatUnderlined
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import app.gridlink.R
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkRadii
import app.gridlink.ui.theme.GridlinkSpacing
import app.gridlink.ui.theme.GridlinkTheme
import app.gridlink.ui.theme.GridlinkType

/**
 * The composer's formatting controls: the toolbar, the link dialog, and the transformation that
 * paints [GridlinkSpan]s onto the body field.
 *
 * 🔴 All three are decoration over an ordinary plain-text field. The field's value is still a
 * `String` and its selection is still a `TextRange`; nothing here changes a character of the text
 * except the two list buttons, which insert real `• ` and `1. ` prefixes on purpose (see
 * [GridlinkFormatting.kt]). Someone who never taps a button sends exactly what they typed.
 */

// ---------------------------------------------------------------------------------------------
// Painting the marks
// ---------------------------------------------------------------------------------------------

/**
 * Draws [spans] over the body field's text.
 *
 * 🔴 [OffsetMapping.Identity] is only legal because this adds styles and never a character. A
 * transformation that changed the length while claiming an identity mapping puts the caret in the
 * wrong place and eventually throws on a selection the field believes is in range.
 *
 * ⚠️ Every offset is clamped rather than trusted. Spans and text are two pieces of state updated in
 * the same handler, but Compose may still hand this a text it has and spans it has not, and
 * `addStyle` past the end is a crash rather than a mis-paint. A frame of missing bold costs nothing.
 *
 * A `data class` so that a recomposition which did not change the marks does not re-run the filter:
 * equality on the span list is exactly the question "is what I would paint the same".
 */
@Immutable
data class GridlinkBodyMarks(
    val spans: List<GridlinkSpan>,
    val linkColor: Color,
    /**
     * How tall each picture's line is, in the order the picture characters appear (see
     * GridlinkPictures.kt). The character itself is painted invisible and its line is stretched to
     * the picture's height, which leaves an empty band in the text exactly where the composer then
     * draws the picture. A missing entry leaves that line at its ordinary height.
     */
    val pictureHeights: List<TextUnit> = emptyList(),
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (spans.isEmpty() && pictureHeights.isEmpty()) return TransformedText(text, OffsetMapping.Identity)
        val length = text.length
        val styled = buildAnnotatedString {
            append(text)
            for (span in spans) {
                val start = span.start.coerceIn(0, length)
                val end = span.end.coerceIn(start, length)
                if (end <= start) continue
                addStyle(styleFor(span.mark, linkColor), start, end)
            }
            pictureOffsets(text.text).forEachIndexed { index, at ->
                val height = pictureHeights.getOrNull(index) ?: return@forEachIndexed
                addStyle(SpanStyle(color = Color.Transparent), at, at + 1)
                addStyle(
                    ParagraphStyle(
                        lineHeight = height,
                        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
                    ),
                    at,
                    at + 1,
                )
            }
        }
        return TransformedText(styled, OffsetMapping.Identity)
    }
}

private fun styleFor(mark: GridlinkMark, linkColor: Color): SpanStyle = when (mark) {
    GridlinkMark.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
    GridlinkMark.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
    GridlinkMark.UNDERLINE -> SpanStyle(textDecoration = TextDecoration.Underline)
    GridlinkMark.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
    // Colour AND underline. Colour alone is the web's convention and it is the wrong one inside an
    // editor, where the accent already means "focused" on the row this text sits in.
    GridlinkMark.LINK -> SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
}

// ---------------------------------------------------------------------------------------------
// The toolbar
// ---------------------------------------------------------------------------------------------

/**
 * The four inline marks, the five line blocks, link, and a way back to plain text.
 *
 * It lives on the nav-pill baseline, in the slot the attach and send buttons vacate when the
 * keyboard comes up — which is exactly when it is wanted and never when it is not. That band is
 * empty in every other keyboard-up state, so nothing was displaced to make room.
 *
 * 🔴 The plain-text control is shown only when there is formatting to remove. The app's rule is that
 * an on/off control must never be dimmed, because dim reads as "off" and would say this message is
 * already plain; absent says the same thing without the ambiguity, and there is nothing to discover
 * here that the other buttons do not already advertise.
 *
 * ⚠️ Eleven controls no longer fit the narrowest phone this app targets, so the row scrolls
 * sideways. The order is deliberate rather than alphabetical: the four inline marks first, because
 * they are what a caret in the middle of a sentence wants, then the blocks, then link and plain
 * text. Everything that was on the bar before this grew is still left of the fold.
 */
@Composable
fun GridlinkFormatToolbar(
    bold: Boolean,
    italic: Boolean,
    underlined: Boolean,
    struck: Boolean,
    bulleted: Boolean,
    numbered: Boolean,
    quoted: Boolean,
    heading1: Boolean,
    heading2: Boolean,
    linked: Boolean,
    canClear: Boolean,
    onBold: () -> Unit,
    onItalic: () -> Unit,
    onUnderline: () -> Unit,
    onStrike: () -> Unit,
    onBulleted: () -> Unit,
    onNumbered: () -> Unit,
    onQuoted: () -> Unit,
    onHeading1: () -> Unit,
    onHeading2: () -> Unit,
    onLink: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    /** Insert a picture at the caret. First on the row, set apart by a divider; absent when null. */
    onPicture: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(GridlinkSpacing.s4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onPicture != null) {
            GridlinkFormatButton(
                Icons.Outlined.AddPhotoAlternate,
                stringResource(R.string.gl_compose_picture_insert),
                active = false,
                onClick = onPicture,
            )
            Box(
                Modifier
                    .padding(horizontal = GridlinkSpacing.s4)
                    .size(width = GridlinkDimens.hairline, height = FORMAT_GLYPH)
                    .background(GridlinkTheme.colors.divider),
            )
        }
        GridlinkFormatButton(Icons.Outlined.FormatBold, stringResource(R.string.gl_compose_format_bold), bold, onBold)
        GridlinkFormatButton(
            Icons.Outlined.FormatItalic,
            stringResource(R.string.gl_compose_format_italic),
            italic,
            onItalic,
        )
        GridlinkFormatButton(
            Icons.Outlined.FormatUnderlined,
            stringResource(R.string.gl_compose_format_underline),
            underlined,
            onUnderline,
        )
        GridlinkFormatButton(
            Icons.Outlined.FormatStrikethrough,
            stringResource(R.string.gl_compose_format_strikethrough),
            struck,
            onStrike,
        )
        GridlinkFormatButton(
            Icons.Outlined.FormatListBulleted,
            stringResource(R.string.gl_compose_format_bulleted),
            bulleted,
            onBulleted,
        )
        GridlinkFormatButton(
            Icons.Outlined.FormatListNumbered,
            stringResource(R.string.gl_compose_format_numbered),
            numbered,
            onNumbered,
        )
        GridlinkFormatButton(
            Icons.Outlined.FormatQuote,
            stringResource(R.string.gl_compose_format_quote),
            quoted,
            onQuoted,
        )
        // 🔴 Lettering, not a glyph. The icon set this app ships has nothing that says "heading
        // level one" — the nearest is a generic `Title` that would have to serve for both — and two
        // buttons a person cannot tell apart are worse than two they have to read.
        GridlinkFormatTextButton("H1", stringResource(R.string.gl_compose_format_heading), heading1, onHeading1)
        GridlinkFormatTextButton("H2", stringResource(R.string.gl_compose_format_subheading), heading2, onHeading2)
        GridlinkFormatButton(Icons.Outlined.Link, stringResource(R.string.gl_compose_format_link), linked, onLink)
        if (canClear) {
            GridlinkFormatButton(
                Icons.Outlined.FormatClear,
                stringResource(R.string.gl_compose_format_plain),
                active = false,
                onClick = onClear,
            )
        }
    }
}

/**
 * One toolbar glyph.
 *
 * 🔴 `focusProperties { canFocus = false }` before the click, and the toolbar does not work without
 * it. A `clickable` is focusable by default, so tapping bold would move focus out of the body
 * field — and the composer reads "which field owns the caret" as "is the keyboard up". Focus
 * leaving the form drops [GridlinkComposeField.NONE] in, the keyboard closes, and the toolbar
 * removes itself in the same frame as the tap that used it. Refusing focus keeps the caret exactly
 * where the mark is about to be applied, which is also the only place it can sensibly be.
 */
@Composable
private fun GridlinkFormatButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = GridlinkTheme.colors
    GridlinkFormatSlot(active, onClick, modifier) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) colors.accent else colors.textSecondary,
            modifier = Modifier.size(FORMAT_GLYPH),
        )
    }
}

/** The same button, wearing letters. See the heading controls for why one is needed at all. */
@Composable
private fun GridlinkFormatTextButton(
    text: String,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = GridlinkTheme.colors
    GridlinkFormatSlot(active, onClick, modifier) {
        Text(
            text = text,
            style = GridlinkType.senderName,
            color = if (active) colors.accent else colors.textSecondary,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

/** The tap target and the armed ring, shared so a lettered control is the same object as a glyph. */
@Composable
private fun GridlinkFormatSlot(
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = GridlinkTheme.colors
    Box(
        modifier = modifier
            .size(FORMAT_BUTTON)
            .clip(CircleShape)
            .then(
                if (active) {
                    Modifier
                        .background(colors.accent.copy(alpha = 0.16f), CircleShape)
                        .border(GridlinkDimens.hairline, colors.accent, CircleShape)
                } else {
                    Modifier
                },
            )
            .focusProperties { canFocus = false }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
        content = { content() },
    )
}

/**
 * Six of these plus their gaps fit the narrowest phone this app targets. There are eleven now, so
 * the row that holds them scrolls rather than these getting smaller: 40dp is already the floor for
 * a control someone taps with a thumb while holding the phone one-handed.
 */
private val FORMAT_BUTTON = 40.dp
private val FORMAT_GLYPH = 20.dp

// ---------------------------------------------------------------------------------------------
// The link dialog
// ---------------------------------------------------------------------------------------------

/**
 * Ask for the address, and take an empty answer as "unlink".
 *
 * [initialHref] seeds the field when the caret is already inside a link, which makes the same
 * control edit and remove one. Emptying the field is the removal gesture rather than a third button,
 * because a dialog with Cancel, Remove and Link on one row reads as two ways to not do the thing.
 *
 * ⚠️ What is confirmed is [normalizeHref]'s answer, not what was typed. `gridlink.me` becomes
 * `https://gridlink.me` and `tate@gridlink.me` becomes a `mailto:`, and anything that cannot be
 * turned into one of the two schemes this app emits leaves the button disabled rather than being
 * quietly prefixed into nonsense.
 */
@Composable
fun GridlinkLinkDialog(
    initialHref: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = GridlinkTheme.colors
    var value by remember {
        mutableStateOf(TextFieldValue(initialHref, TextRange(initialHref.length)))
    }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val typed = value.text.trim()
    val href = normalizeHref(typed)
    val removing = typed.isEmpty() && initialHref.isNotEmpty()
    val shape = RoundedCornerShape(GridlinkRadii.pill)

    GridlinkDialog(
        title = stringResource(
            if (initialHref.isEmpty()) R.string.gl_compose_link_add_title else R.string.gl_compose_link_edit_title,
        ),
        confirmLabel = stringResource(if (removing) R.string.compose_remove else R.string.gl_compose_link_confirm),
        confirmEnabled = removing || href != null,
        destructive = removing,
        onConfirm = { if (removing || href != null) onConfirm(href.orEmpty()) },
        onDismiss = onDismiss,
    ) {
        BasicTextField(
            value = value,
            onValueChange = { value = it },
            singleLine = true,
            textStyle = GridlinkType.senderName.copy(color = colors.textPrimary),
            cursorBrush = SolidColor(colors.accent),
            keyboardOptions = KeyboardOptions(
                // Uri, so the keyboard offers a slash and a dot and drops autocapitalisation. An
                // address typed into a sentence-case field arrives capitalised and, for the host
                // part, wrong-looking to everyone who reads it.
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(
                onDone = { if (removing || href != null) onConfirm(href.orEmpty()) },
            ),
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surface, shape)
                .border(GridlinkDimens.hairline, colors.surfaceBorder, shape)
                .padding(horizontal = GridlinkSpacing.s16, vertical = GridlinkSpacing.s12)
                .focusRequester(focusRequester),
        )
        // What is actually going to be sent, or why nothing is. Secondary text for the same reason
        // the folder rename dialog uses it: nothing is being destroyed and nothing is escalating.
        val note = when {
            removing -> stringResource(R.string.gl_compose_link_note_removing)
            typed.isEmpty() -> stringResource(R.string.gl_compose_link_note_hint)
            href == null -> stringResource(R.string.gl_compose_link_note_invalid)
            href != typed -> href
            else -> null
        }
        if (note != null) {
            Text(
                text = note,
                style = GridlinkType.metadata,
                color = colors.textSecondary,
                modifier = Modifier.padding(top = GridlinkSpacing.s8),
            )
        }
        Spacer(Modifier.height(GridlinkSpacing.s4))

        // Inside the body, and a frame late. Both halves were learned by crashing the folder rename
        // dialog: a [Dialog] composes its content in a subcomposition, so an effect launched beside
        // the call runs before the node exists, and composing a node is not attaching it.
        LaunchedEffect(Unit) {
            withFrameNanos { }
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }
}
