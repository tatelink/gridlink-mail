package app.gridlink.ui.gridlink

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ShortText
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Hd
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PhotoSizeSelectActual
import androidx.compose.material.icons.outlined.PhotoSizeSelectLarge
import androidx.compose.material.icons.outlined.PhotoSizeSelectSmall
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import app.gridlink.R
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkRadii
import app.gridlink.ui.theme.GridlinkSpacing
import app.gridlink.ui.theme.GridlinkTheme
import app.gridlink.ui.theme.GridlinkType
import kotlinx.coroutines.CancellationException

/**
 * The pictures in the composer, on screen (support 12-17-2026; design: the Gemini-approved review
 * page gridlink-2112-pictures). The text rules live in GridlinkPictures.kt and the files in
 * GridlinkPictureFiles.kt; this is only what the user sees and touches.
 *
 * Each picture sits on its own line of the message, and that line is stretched to the picture's
 * height (see [GridlinkBodyMarks.pictureHeights]); [GridlinkPictureLayer] draws the picture into
 * the gap. Tapping one selects it (blue outline) and swaps the formatting row for
 * [GridlinkPictureBar]: the four sizes with what each file weighs, and a menu. Long-press opens the
 * same menu straight away.
 */

/** Height over width for a picture whose size is not known yet: a common photo shape. */
private const val UNKNOWN_SHAPE_RATIO = 0.75f

/** Space above and below a picture inside its line, so it never touches the words around it. */
private val PICTURE_MARGIN = 8.dp

/**
 * How big [picture] is drawn in a text column [columnPx] wide: its share of the column, never
 * wider than the file it sends (a 320-pixel file is not stretched), shape kept. In pixels.
 */
fun pictureDisplayPx(picture: GridlinkPicture, columnPx: Int, density: Density): Pair<Int, Int> {
    if (columnPx <= 0) return 0 to 0
    val share = columnPx * picture.size.percent / 100
    val fileWidthPx = with(density) { picture.sentWidth.dp.roundToPx() }
    val width = if (picture.sentWidth > 0) minOf(share, fileWidthPx) else share
    val height = if (picture.sourceWidth > 0) {
        (width.toLong() * picture.sourceHeight / picture.sourceWidth).toInt()
    } else {
        (width * UNKNOWN_SHAPE_RATIO).toInt()
    }
    return width to height
}

/** The line height each picture's line needs, for [GridlinkBodyMarks.pictureHeights]. */
fun pictureLineHeights(pictures: List<GridlinkPicture>, columnPx: Int, density: Density): List<TextUnit> {
    if (columnPx <= 0) return emptyList()
    val margin = with(density) { PICTURE_MARGIN.roundToPx() } * 2
    return pictures.map { picture ->
        val height = pictureDisplayPx(picture, columnPx, density).second + margin
        with(density) { height.toSp() }
    }
}

/**
 * The pictures, drawn over their stretched lines. Lives in the body field's overlay slot, so its
 * coordinates are the text's own.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GridlinkPictureLayer(
    text: String,
    pictures: List<GridlinkPicture>,
    layout: TextLayoutResult?,
    columnPx: Int,
    selectedCid: String?,
    onSelect: (String) -> Unit,
    onMenu: (String) -> Unit,
) {
    val measured = layout ?: return
    // The layout can lag the text by a frame; drawing against a stale one would put a picture on
    // the wrong line, so wait for the one that matches.
    if (measured.layoutInput.text.text != text) return
    val offsets = pictureOffsets(text)
    pictures.forEachIndexed { index, picture ->
        val at = offsets.getOrNull(index) ?: return@forEachIndexed
        // Keyed by picture, so removing one never hands its neighbour's state to another.
        key(picture.cid) {
            PictureOnItsLine(picture, at, measured, columnPx, picture.cid == selectedCid, onSelect, onMenu)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PictureOnItsLine(
    picture: GridlinkPicture,
    at: Int,
    measured: TextLayoutResult,
    columnPx: Int,
    selected: Boolean,
    onSelect: (String) -> Unit,
    onMenu: (String) -> Unit,
) {
    val density = LocalDensity.current
    val colors = GridlinkTheme.colors
    run {
        val line = measured.getLineForOffset(at)
        val top = measured.getLineTop(line)
        val bottom = measured.getLineBottom(line)
        val (width, height) = pictureDisplayPx(picture, columnPx, density)
        if (width <= 0 || height <= 0) return
        val y = (top + (bottom - top - height) / 2).toInt()
        val shape = RoundedCornerShape(GridlinkRadii.field)
        val description = picture.alt.ifBlank { stringResource(R.string.gl_compose_picture_label) }
        Box(
            modifier = Modifier
                .offset { IntOffset(0, y) }
                .size(with(density) { width.toDp() }, with(density) { height.toDp() })
                .clip(shape)
                .background(colors.surfaceRaised)
                .then(
                    if (selected) Modifier.border(2.dp, colors.accent, shape) else Modifier,
                )
                // 🔴 Never focusable, for the formatting buttons' reason: a tap that moved focus out of
                // the message would close the keyboard and fold the bar it is about to open.
                .focusProperties { canFocus = false }
                .combinedClickable(
                    onClick = { onSelect(picture.cid) },
                    onLongClick = { onMenu(picture.cid) },
                )
                .semantics { contentDescription = description },
        ) {
            GridlinkPictureImage(picture, columnPx)
        }
    }
}

/** The picture itself, decoded off the main thread. */
@Composable
private fun GridlinkPictureImage(picture: GridlinkPicture, columnPx: Int) {
    val context = LocalContext.current
    // Decoded once at the column's width and scaled down for smaller sizes, so changing the size
    // never blanks the picture while it decodes again (Gemini review).
    val bitmap by produceState<Bitmap?>(null, picture.cid, picture.sourceWidth, columnPx) {
        value = GridlinkPictureFiles.preview(context, picture, columnPx)
    }
    bitmap?.let {
        Image(
            bitmap = it.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * What each size's file weighs, made on first ask and kept with the picture's files. A size that
 * cannot be made (the file is gone) is simply missing.
 */
@Composable
private fun rememberSizeWeights(picture: GridlinkPicture): Map<GridlinkPictureSize, Long> {
    val context = LocalContext.current
    val weights by produceState(emptyMap<GridlinkPictureSize, Long>(), picture.cid, picture.sourceWidth) {
        val out = mutableMapOf<GridlinkPictureSize, Long>()
        val edge = maxOf(picture.sourceWidth, picture.sourceHeight)
        for (size in GridlinkPictureSize.entries.filter { it.available(edge) || it == picture.size }) {
            try {
                out[size] = GridlinkPictureFiles.render(context, picture.copy(size = size)).length()
                value = out.toMap()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                // A size that cannot be made is simply not weighed.
            }
        }
    }
    return weights
}

/** One glyph per size, so the menu is not the same picture icon five times over (Gemini review). */
private fun sizeIcon(size: GridlinkPictureSize): ImageVector = when (size) {
    GridlinkPictureSize.SMALL -> Icons.Outlined.PhotoSizeSelectSmall
    GridlinkPictureSize.MEDIUM -> Icons.Outlined.PhotoSizeSelectLarge
    GridlinkPictureSize.LARGE -> Icons.Outlined.PhotoSizeSelectActual
    GridlinkPictureSize.ORIGINAL -> Icons.Outlined.Hd
}

private fun sizeLabel(size: GridlinkPictureSize): Int = when (size) {
    GridlinkPictureSize.SMALL -> R.string.gl_compose_picture_small
    GridlinkPictureSize.MEDIUM -> R.string.gl_compose_picture_medium
    GridlinkPictureSize.LARGE -> R.string.gl_compose_picture_large
    GridlinkPictureSize.ORIGINAL -> R.string.gl_compose_picture_original
}

/**
 * The formatting row's place while a picture is selected: the four sizes, each with its file's
 * weight, then the menu. A size that would enlarge the picture is shown but cannot be picked.
 */
@Composable
fun GridlinkPictureBar(
    picture: GridlinkPicture,
    onSize: (GridlinkPictureSize) -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = GridlinkTheme.colors
    val weights = rememberSizeWeights(picture)
    val edge = maxOf(picture.sourceWidth, picture.sourceHeight)
    // The sizes scroll if a large font or a long translation needs it; the menu button is pinned
    // outside that scroll so it can never be pushed off the screen (Gemini review).
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(GridlinkSpacing.s4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GridlinkPictureSizes(picture, weights, edge, onSize)
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .focusProperties { canFocus = false }
                .combinedClickableIf(true, onMenu),
        ) {
            Icon(
                imageVector = Icons.Outlined.MoreVert,
                contentDescription = stringResource(R.string.gl_compose_picture_more),
                tint = colors.textSecondary,
            )
        }
    }
}

/** The four size choices of [GridlinkPictureBar]; a size that would enlarge the picture shows a dash. */
@Composable
private fun GridlinkPictureSizes(
    picture: GridlinkPicture,
    weights: Map<GridlinkPictureSize, Long>,
    edge: Int,
    onSize: (GridlinkPictureSize) -> Unit,
) {
    val colors = GridlinkTheme.colors
    val context = LocalContext.current
    run {
        GridlinkPictureSize.entries.forEach { size ->
            val current = size == picture.size
            val enabled = current || size.available(edge)
            val shape = RoundedCornerShape(GridlinkRadii.pill)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clip(shape)
                    .then(
                        if (current) {
                            Modifier
                                .background(colors.accent.copy(alpha = 0.16f), shape)
                                .border(GridlinkDimens.hairline, colors.accent, shape)
                        } else {
                            Modifier
                        },
                    )
                    .focusProperties { canFocus = false }
                    .combinedClickableIf(enabled && !current) { onSize(size) }
                    .padding(horizontal = GridlinkSpacing.s12, vertical = GridlinkSpacing.s4),
            ) {
                Text(
                    text = stringResource(sizeLabel(size)),
                    style = GridlinkType.senderName,
                    color = when {
                        current -> colors.accent
                        enabled -> colors.textPrimary
                        else -> colors.textSecondary.copy(alpha = 0.5f)
                    },
                )
                Text(
                    text = when {
                        !enabled -> "–"
                        else -> weights[size]?.let { Formatter.formatShortFileSize(context, it) } ?: " "
                    },
                    style = GridlinkType.metadata,
                    color = colors.textSecondary,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableIf(enabled: Boolean, onClick: () -> Unit): Modifier =
    if (enabled) combinedClickable(onClick = onClick) else this

/**
 * Everything that can be done to one picture, for the bar's menu and for a long-press: the sizes
 * with what each weighs, then replace, describe, send as an attachment, and remove.
 */
@Composable
fun GridlinkPictureMenu(
    picture: GridlinkPicture,
    onSize: (GridlinkPictureSize) -> Unit,
    onReplace: () -> Unit,
    onDescribe: () -> Unit,
    onAsAttachment: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = GridlinkTheme.colors
    val context = LocalContext.current
    val weights = rememberSizeWeights(picture)
    val edge = maxOf(picture.sourceWidth, picture.sourceHeight)
    GridlinkCenterSheet(onDismiss = onDismiss) {
        GridlinkSheetHeading(
            title = stringResource(R.string.gl_compose_picture_label),
            icon = Icons.Outlined.Image,
            subline = picture.alt.takeIf { it.isNotBlank() },
        )
        GridlinkPictureSize.entries.forEach { size ->
            val current = size == picture.size
            val enabled = current || size.available(edge)
            val (w, h) = scaled(picture.sourceWidth, picture.sourceHeight, size)
            val weight = weights[size]?.let { Formatter.formatShortFileSize(context, it) }
            val subline = when {
                !enabled -> stringResource(R.string.gl_compose_picture_too_small)
                w > 0 && weight != null -> stringResource(R.string.gl_compose_picture_size_detail, w, h, weight)
                w > 0 -> stringResource(R.string.gl_compose_picture_size_pixels, w, h)
                else -> null
            }
            GridlinkSheetAction(
                label = stringResource(sizeLabel(size)),
                icon = sizeIcon(size),
                subline = subline,
                // The current size closes the menu rather than reading as disabled.
                onClick = when {
                    current -> onDismiss
                    enabled -> ({ onSize(size) })
                    else -> null
                },
                highlighted = current,
                trailing = if (current) {
                    { Icon(Icons.Outlined.Check, contentDescription = null, tint = colors.accent) }
                } else {
                    null
                },
            )
        }
        GridlinkSheetDivider()
        GridlinkSheetAction(stringResource(R.string.gl_compose_picture_replace), Icons.Outlined.SwapHoriz, onReplace)
        GridlinkSheetAction(
            stringResource(R.string.gl_compose_picture_describe),
            Icons.AutoMirrored.Outlined.ShortText,
            onDescribe,
        )
        GridlinkSheetAction(
            stringResource(R.string.gl_compose_picture_as_attachment),
            Icons.Outlined.AttachFile,
            onAsAttachment,
        )
        GridlinkSheetAction(
            label = stringResource(R.string.gl_compose_picture_remove),
            icon = Icons.Outlined.DeleteOutline,
            onClick = onRemove,
            tint = colors.destructive,
        )
        GridlinkSheetFooterSpace()
    }
}

/** The description screen readers say for the picture, and what shows if it cannot load. */
@Composable
fun GridlinkPictureDescriptionDialog(
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = GridlinkTheme.colors
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val shape = RoundedCornerShape(GridlinkRadii.pill)
    GridlinkDialog(
        title = stringResource(R.string.gl_compose_picture_describe),
        confirmLabel = stringResource(R.string.gl_compose_picture_describe_save),
        onConfirm = { onConfirm(value.text.trim()) },
        onDismiss = onDismiss,
    ) {
        BasicTextField(
            value = value,
            onValueChange = { value = it },
            singleLine = true,
            textStyle = GridlinkType.senderName.copy(color = colors.textPrimary),
            cursorBrush = SolidColor(colors.accent),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onConfirm(value.text.trim()) }),
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surface, shape)
                .border(GridlinkDimens.hairline, colors.surfaceBorder, shape)
                .padding(horizontal = GridlinkSpacing.s16, vertical = GridlinkSpacing.s12)
                .focusRequester(focusRequester),
        )
        Text(
            text = stringResource(R.string.gl_compose_picture_describe_note),
            style = GridlinkType.metadata,
            color = colors.textSecondary,
            modifier = Modifier.padding(top = GridlinkSpacing.s8),
        )
        Spacer(Modifier.height(GridlinkSpacing.s4))
        // Inside the body and a frame late: see [GridlinkLinkDialog].
        LaunchedEffect(Unit) {
            withFrameNanos { }
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }
}

/** "Picture removed · Undo", where the send refusal and attach progress are said. */
@Composable
fun GridlinkPictureUndoLine(onUndo: () -> Unit, modifier: Modifier = Modifier) {
    val colors = GridlinkTheme.colors
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.gl_compose_picture_removed),
            style = GridlinkType.metadata,
            color = colors.textSecondary,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.gl_compose_picture_undo),
            style = GridlinkType.senderName,
            color = colors.accent,
            modifier = Modifier
                .clip(RoundedCornerShape(GridlinkRadii.pill))
                .combinedClickableIf(true, onUndo)
                .padding(horizontal = GridlinkSpacing.s12, vertical = GridlinkSpacing.s4),
        )
    }
}

/** The body as it was before a picture was removed, so Undo puts back exactly that. */
data class GridlinkPictureUndo(
    val body: TextFieldValue,
    val spans: List<GridlinkSpan>,
    val pictures: List<GridlinkPicture>,
    /** The body right after the removal; Undo is offered only while it still looks like this. */
    val afterText: String = "",
    val afterSpans: List<GridlinkSpan> = emptyList(),
    val afterPictures: List<GridlinkPicture> = emptyList(),
)
