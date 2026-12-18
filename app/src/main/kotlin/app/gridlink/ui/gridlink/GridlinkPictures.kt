package app.gridlink.ui.gridlink

import androidx.compose.runtime.Immutable

/**
 * Pictures inside the body text (support request 12-17-2026, Jimmy: "insert pictures inline in the
 * email text, with resizing"). Design approved by the Gemini review, round 3, 12-17-2026.
 *
 * 🔴 A picture is ONE character in the body, [GRIDLINK_PICTURE_CHAR], alone on its own line, and
 * its details live in [GridlinkBody.pictures] in the same order the characters appear: the n-th
 * picture character is the n-th [GridlinkPicture]. That keeps the body a plain `String` edited by an
 * ordinary text field, exactly like the marks in [GridlinkSpan] (see the note at the top of
 * GridlinkFormatting.kt), and every existing edit, undo and caret rule keeps working.
 *
 * The sizes really change the file that is sent, like Apple Mail's Small / Medium / Large / Actual
 * Size, and not only how big it looks: Thunderbird's "resize" only changes the display and still
 * sends the full photo, which is the complaint this avoids. They also set how wide it shows in the
 * email, as a share of the text column, so what the composer shows is what the recipient sees on a
 * phone or a computer.
 */
const val GRIDLINK_PICTURE_CHAR: Char = '\uFFFC'

/** The picture's line, exactly: the character and nothing else. */
internal const val GRIDLINK_PICTURE_LINE: String = GRIDLINK_PICTURE_CHAR.toString()

/**
 * One of the four sizes.
 *
 * [maxEdge] is the longest side of the file sent, in pixels; null keeps the original untouched.
 * [percent] is the width in the email as a share of the text column. A picture is never enlarged:
 * a size whose [maxEdge] is not smaller than the original is offered greyed out (see [available]).
 */
enum class GridlinkPictureSize(val maxEdge: Int?, val percent: Int) {
    SMALL(maxEdge = 320, percent = 33),
    MEDIUM(maxEdge = 640, percent = 67),
    LARGE(maxEdge = 1280, percent = 100),
    ORIGINAL(maxEdge = null, percent = 100),
    ;

    /**
     * Whether this size makes sense for a picture whose longest side is [sourceEdge] pixels: it must
     * never enlarge it. Small and Medium also change how wide it shows, so they stay available when
     * the picture is exactly their size (a reopened Small draft is 320 pixels and must be able to go
     * back to Small, Gemini review of the built feature). Large shows like Original, so it has to
     * actually shrink the file to be worth offering. ORIGINAL is always available; an unknown size
     * allows all.
     */
    fun available(sourceEdge: Int): Boolean = when {
        maxEdge == null || sourceEdge <= 0 -> true
        percent < FULL_WIDTH -> maxEdge <= sourceEdge
        else -> maxEdge < sourceEdge
    }
}

private const val FULL_WIDTH = 100

/** New pictures start at Large: sharp on any screen, and a camera photo drops from MBs to ~200 KB. */
val GRIDLINK_PICTURE_DEFAULT: GridlinkPictureSize = GridlinkPictureSize.LARGE

/**
 * One picture in the body.
 *
 * [cid] is the Content-ID the HTML points at (`<img src="cid:...">`) and the inline part carries,
 * without angle brackets. [sourceWidth] and [sourceHeight] are the original's, after its EXIF
 * rotation; 0 when unknown (a picture read back from a saved draft before its file is loaded).
 * [alt] is the description read aloud by screen readers.
 */
@Immutable
data class GridlinkPicture(
    val cid: String,
    val size: GridlinkPictureSize = GRIDLINK_PICTURE_DEFAULT,
    val alt: String = "",
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
) {
    /** The width in pixels of the file that will be sent at [size]; 0 when the source is unknown. */
    val sentWidth: Int get() = scaled(sourceWidth, sourceHeight, size).first

    /** The height in pixels of the file that will be sent at [size]; 0 when the source is unknown. */
    val sentHeight: Int get() = scaled(sourceWidth, sourceHeight, size).second
}

/**
 * The pixel size of [width] x [height] scaled so the longest side is at most [size]'s edge, keeping
 * the shape. Never enlarges, never rounds a side down to nothing.
 */
fun scaled(width: Int, height: Int, size: GridlinkPictureSize): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 0 to 0
    val edge = size.maxEdge ?: return width to height
    val longest = maxOf(width, height)
    if (longest <= edge) return width to height
    val ratio = edge.toDouble() / longest
    return maxOf(1, Math.round(width * ratio).toInt()) to maxOf(1, Math.round(height * ratio).toInt())
}

/**
 * The `<img>` the HTML part carries for [picture].
 *
 * `width:N%` makes the share of the column hold on every screen; `max-width` (the file's own width)
 * stops a small file being stretched blurry across a wide desktop window; `height:auto` keeps the
 * shape. `display:block` puts it on its own line in every client, matching the composer.
 */
internal fun pictureHtml(picture: GridlinkPicture): String {
    val out = StringBuilder("<img src=\"cid:").append(attrEscape(picture.cid)).append('"')
    out.append(" alt=\"").append(attrEscape(picture.alt)).append('"')
    val width = picture.sentWidth
    if (width > 0) out.append(" width=\"").append(width).append('"')
    out.append(" style=\"display:block;width:").append(picture.size.percent).append('%')
    if (width > 0) out.append(";max-width:").append(width).append("px")
    out.append(";height:auto;border:0\">")
    return out.toString()
}

/** Every picture character's offset in [text], in order. */
fun pictureOffsets(text: String): List<Int> {
    val out = mutableListOf<Int>()
    var at = text.indexOf(GRIDLINK_PICTURE_CHAR)
    while (at >= 0) {
        out.add(at)
        at = text.indexOf(GRIDLINK_PICTURE_CHAR, at + 1)
    }
    return out
}

/**
 * The pictures still in [after] once an edit turned [before] into it, given the pictures [before]
 * had. A picture character that was deleted takes its picture with it; the survivors keep their
 * order. Works for any single edit, typed, pasted or cut: the text the two share at the start and
 * at the end is untouched, and every picture character inside the changed middle of [before] is
 * gone unless the middle of [after] still has it (a paste that moved it), which is matched by
 * count.
 */
fun picturesAfterEdit(before: String, after: String, pictures: List<GridlinkPicture>): List<GridlinkPicture> {
    if (pictures.isEmpty()) return pictures
    val oldOffsets = pictureOffsets(before)
    if (oldOffsets.size != pictures.size) return pictures.take(pictureOffsets(after).size)
    var prefix = 0
    val shortest = minOf(before.length, after.length)
    while (prefix < shortest && before[prefix] == after[prefix]) prefix++
    var suffix = 0
    while (suffix < shortest - prefix &&
        before[before.length - 1 - suffix] == after[after.length - 1 - suffix]
    ) {
        suffix++
    }
    val changedEnd = before.length - suffix
    val keptAfterMiddle = after.substring(prefix, after.length - suffix).count { it == GRIDLINK_PICTURE_CHAR }
    val out = mutableListOf<GridlinkPicture>()
    var middleKept = 0
    oldOffsets.forEachIndexed { index, offset ->
        val inMiddle = offset in prefix until changedEnd
        if (!inMiddle) {
            out.add(pictures[index])
        } else if (middleKept < keptAfterMiddle) {
            out.add(pictures[index])
            middleKept++
        }
    }
    return out
}

/** What [insertPicture] produced: the new text, the pictures in order, and where the caret goes. */
data class GridlinkPictureInsert(val text: String, val pictures: List<GridlinkPicture>, val caret: Int)

/**
 * [picture] put into [text] at [at], on a line of its own: a line break is added before it unless
 * it already starts a line, and after it unless a line break already follows. The caret lands at
 * the start of the line after the picture, ready to keep typing under it.
 */
fun insertPicture(
    text: String,
    pictures: List<GridlinkPicture>,
    at: Int,
    picture: GridlinkPicture,
): GridlinkPictureInsert {
    val where = at.coerceIn(0, text.length)
    val before = if (where > 0 && text[where - 1] != '\n') "\n" else ""
    // An existing line break after the caret is reused, unless a picture follows it: then an empty
    // line is kept between the two so the caret has somewhere to stand.
    val next = text.getOrNull(where)
    val after = when {
        next == GRIDLINK_PICTURE_CHAR -> "\n\n"
        next == '\n' && text.getOrNull(where + 1) != GRIDLINK_PICTURE_CHAR -> ""
        else -> "\n"
    }
    val out = text.substring(0, where) + before + GRIDLINK_PICTURE_LINE + after + text.substring(where)
    val index = text.substring(0, where).count { it == GRIDLINK_PICTURE_CHAR }.coerceAtMost(pictures.size)
    val list = pictures.toMutableList().apply { add(index, picture) }
    // Right under another picture (two in a row from an empty body): the gap line goes in too.
    val (spaced, caret) = keepPicturesOnTheirOwnLines(out, where + before.length + 2)
    return GridlinkPictureInsert(spaced, list, caret)
}

/**
 * [text] with a line break added wherever something was typed onto a picture's line, and [caret]
 * moved to match. Typing right before a picture puts the words on the line above it; right after,
 * on the line below. Two pictures on consecutive lines get an empty line between them, and a
 * picture at the very end gets one under it: the only places a caret can stand without being drawn
 * beside one. Returns the input unchanged when every picture is already alone.
 */
fun keepPicturesOnTheirOwnLines(text: String, caret: Int): Pair<String, Int> {
    if (text.indexOf(GRIDLINK_PICTURE_CHAR) < 0) return text to caret
    val out = StringBuilder()
    var moved = caret
    text.forEachIndexed { index, char ->
        val glued = index > 0 && text[index - 1] != '\n'
        val underPicture = index >= 2 && text[index - 1] == '\n' && text[index - 2] == GRIDLINK_PICTURE_CHAR
        if (char == GRIDLINK_PICTURE_CHAR && (glued || underPicture)) {
            out.append('\n')
            if (caret > index) moved++
        }
        out.append(char)
        if (char == GRIDLINK_PICTURE_CHAR && index + 1 < text.length && text[index + 1] != '\n') {
            out.append('\n')
            if (caret > index) moved++
        }
    }
    // A picture last in the body keeps an empty line under it, where the caret goes after it.
    if (text.last() == GRIDLINK_PICTURE_CHAR) out.append('\n')
    return out.toString() to moved
}

/**
 * Where a bare caret should sit so it is never drawn beside a picture: a picture's line is as tall
 * as the picture, and a caret on it would be too. Just before a picture it moves to the end of the
 * line above; just after, to the start of the line below. Anywhere else it stays.
 */
fun pictureSafeCaret(text: String, caret: Int): Int {
    if (caret < text.length && text[caret] == GRIDLINK_PICTURE_CHAR && caret > 0) return caret - 1
    val previous = caret - 1
    val afterPicture = previous >= 0 && previous < text.length && text[previous] == GRIDLINK_PICTURE_CHAR
    return if (afterPicture && caret < text.length && text[caret] == '\n') caret + 1 else caret
}

/**
 * [body] without the pictures whose entry in [kept] is null (a reopened draft whose picture could
 * not be brought back), each taking its line with it so no empty gap is left behind.
 */
fun withoutPictures(body: GridlinkBody, kept: List<GridlinkPicture?>): GridlinkBody {
    var text = body.text
    var spans = body.spans
    val offsets = pictureOffsets(text)
    for (index in offsets.indices.reversed()) {
        if (kept.getOrNull(index) != null) continue
        val at = offsets[index]
        val end = if (at + 1 < text.length && text[at + 1] == '\n') at + 2 else at + 1
        val next = text.removeRange(at, end)
        spans = remapSpans(spans, text, next)
        text = next
    }
    return GridlinkBody(text, spans, kept.take(offsets.size).filterNotNull())
}

/** The picture [cid] removed from [text] with its line, and the caret where it was. */
fun removePicture(text: String, pictures: List<GridlinkPicture>, cid: String): GridlinkPictureInsert? {
    val index = pictures.indexOfFirst { it.cid == cid }
    val at = pictureOffsets(text).getOrNull(index) ?: return null
    val end = if (at + 1 < text.length && text[at + 1] == '\n') at + 2 else at + 1
    return GridlinkPictureInsert(text.removeRange(at, end), pictures.filterIndexed { i, _ -> i != index }, at)
}

/**
 * [after] with any picture character an edit brought in from outside removed (one pasted from
 * another app, or typed with a special keyboard), when it has more than the [pictures] the body
 * holds. Only the changed middle is touched; the user's own pictures are where they were.
 */
fun withoutStrayPictureChars(before: String, after: String, pictures: Int): String {
    if (after.count { it == GRIDLINK_PICTURE_CHAR } <= pictures) return after
    var prefix = 0
    val shortest = minOf(before.length, after.length)
    while (prefix < shortest && before[prefix] == after[prefix]) prefix++
    var suffix = 0
    while (suffix < shortest - prefix && before[before.length - 1 - suffix] == after[after.length - 1 - suffix]) {
        suffix++
    }
    val middle = after.substring(prefix, after.length - suffix).filter { it != GRIDLINK_PICTURE_CHAR }
    return after.substring(0, prefix) + middle + after.substring(after.length - suffix)
}

/**
 * [body] with every picture's line made bare again after a line button touched it: tapping Bulleted
 * list, Quote or a heading over a selection that holds a picture puts "• " or "> " in front of the
 * picture character, which would paint over the marker and send the picture inside a list item.
 * Only a line whose other characters are nothing but such a marker is cleaned; anything else is left
 * to [keepPicturesOnTheirOwnLines].
 */
fun barePictureLines(body: GridlinkBody): GridlinkBody = barePictureLinesWithCuts(body).first

/**
 * [barePictureLines], plus every cut it made as (offset in the original text, characters removed),
 * so a selection can be carried across it with [afterCuts].
 */
fun barePictureLinesWithCuts(body: GridlinkBody): Pair<GridlinkBody, List<Pair<Int, Int>>> {
    if (body.text.indexOf(GRIDLINK_PICTURE_CHAR) < 0) return body to emptyList()
    var text = body.text
    var spans = body.spans
    val cuts = mutableListOf<Pair<Int, Int>>()
    val lines = text.split('\n')
    var end = text.length
    for (index in lines.indices.reversed()) {
        val line = lines[index]
        val start = end - line.length
        if (line != GRIDLINK_PICTURE_LINE && line.count { it == GRIDLINK_PICTURE_CHAR } == 1) {
            val rest = line.replace(GRIDLINK_PICTURE_LINE, "")
            if (rest.substring(lineMarker(rest)?.length ?: 0).isBlank()) {
                val next = text.substring(0, start) + GRIDLINK_PICTURE_LINE + text.substring(start + line.length)
                spans = remapSpans(spans, text, next)
                text = next
                cuts.add(start to line.length - 1)
            }
        }
        end = start - 1
    }
    return body.copy(text = text, spans = spans) to cuts
}

/** Where [offset] lands once the [cuts] of [barePictureLinesWithCuts] are made. */
fun afterCuts(offset: Int, cuts: List<Pair<Int, Int>>): Int =
    cuts.fold(offset) { at, (start, removed) ->
        when {
            offset <= start -> at
            offset >= start + removed -> at - removed
            else -> at - (offset - start)
        }
    }
