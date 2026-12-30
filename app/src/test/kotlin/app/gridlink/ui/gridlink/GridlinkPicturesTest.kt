package app.gridlink.ui.gridlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pictures inside the body text (support 12-17-2026): what the recipient gets, what a saved draft
 * reads back, and which picture an edit takes away.
 */
class GridlinkPicturesTest {

    private val p = GRIDLINK_PICTURE_LINE
    private val porch = GridlinkPicture(
        cid = "pic1@gridlink",
        alt = "Porch light",
        sourceWidth = 4032,
        sourceHeight = 3024,
    )

    @Test fun `a picture is written as an inline cid image sized as a share of the column`() {
        val html = formattedHtml(GridlinkBody("Hi Sam\n$p\nLooks great", pictures = listOf(porch)))
        assertEquals(
            "Hi Sam<img src=\"cid:pic1@gridlink\" alt=\"Porch light\" width=\"1280\" " +
                "style=\"display:block;width:100%;max-width:1280px;height:auto;border:0\">Looks great",
            html,
        )
    }

    @Test fun `smaller sizes shrink both the file and its share of the column`() {
        val medium = porch.copy(size = GridlinkPictureSize.MEDIUM)
        assertEquals(640, medium.sentWidth)
        assertEquals(480, medium.sentHeight)
        assertTrue(pictureHtml(medium).contains("width:67%;max-width:640px"))
        assertEquals(320, porch.copy(size = GridlinkPictureSize.SMALL).sentWidth)
        assertEquals(4032, porch.copy(size = GridlinkPictureSize.ORIGINAL).sentWidth)
    }

    @Test fun `a portrait photo is limited by its long side`() {
        val tall = GridlinkPicture("t", sourceWidth = 3024, sourceHeight = 4032)
        assertEquals(960 to 1280, scaled(3024, 4032, GridlinkPictureSize.LARGE))
        assertEquals(960, tall.sentWidth)
    }

    @Test fun `a picture is never enlarged and bigger sizes are not offered for it`() {
        assertEquals(900 to 600, scaled(900, 600, GridlinkPictureSize.LARGE))
        assertFalse(GridlinkPictureSize.LARGE.available(900))
        assertTrue(GridlinkPictureSize.MEDIUM.available(900))
        assertTrue(GridlinkPictureSize.ORIGINAL.available(900))
        assertTrue(GridlinkPictureSize.LARGE.available(0))
    }

    /** Support 12-30-2026: every picture came out with one more empty line under it than was typed. */
    @Test fun `empty lines under a picture are sent as typed and read back as typed`() {
        for (blank in 0..3) {
            val text = "Hi\n$p\n" + "\n".repeat(blank) + "end"
            val html = formattedHtml(GridlinkBody(text, pictures = listOf(porch)))
            assertEquals("Hi", html.substringBefore("<img"))
            assertEquals("<br>".repeat(blank) + "end", html.substringAfter('>'))
            assertEquals(text, parseFormattedHtml(html)?.text)
        }
    }

    @Test fun `the plain part keeps the words and leaves the picture's line empty`() {
        val body = GridlinkBody("Hi Sam\n$p\nLooks great", pictures = listOf(porch))
        assertEquals("Hi Sam\n\nLooks great", formattedPlain(body))
    }

    @Test fun `a body with a picture is not plain`() {
        assertFalse(GridlinkBody("a\n$p", pictures = listOf(porch)).isPlain)
    }

    @Test fun `a stray picture character with no picture behind it sends nothing`() {
        assertEquals("a", formattedHtml(GridlinkBody("a\n$p")))
    }

    @Test fun `alt text and cid are escaped`() {
        val html = pictureHtml(GridlinkPicture("a\"b", alt = "<x> & \"y\""))
        assertTrue(html, html.startsWith("<img src=\"cid:a&quot;b\" alt=\"&lt;x&gt; &amp; &quot;y&quot;\""))
    }

    @Test fun `a saved draft reads its pictures back in order with their sizes and descriptions`() {
        val small = GridlinkPicture("b@x", size = GridlinkPictureSize.SMALL, sourceWidth = 1000, sourceHeight = 500)
        val body = GridlinkBody("Hi\n$p\nmiddle\n$p\n\nend", pictures = listOf(porch, small))
        val back = parseFormattedHtml(formattedHtml(body))
        assertNotNull(back)
        assertEquals(body.text, back!!.text)
        assertEquals(listOf("pic1@gridlink", "b@x"), back.pictures.map { it.cid })
        assertEquals("Porch light", back.pictures[0].alt)
        // Full width reads back as Original: the draft's file is the picture now.
        assertEquals(GridlinkPictureSize.ORIGINAL, back.pictures[0].size)
        assertEquals(GridlinkPictureSize.SMALL, back.pictures[1].size)
    }

    @Test fun `a picture at the very start or end of the body reads back`() {
        val body = GridlinkBody("$p\ntext\n$p", pictures = listOf(porch, porch.copy(cid = "two")))
        val back = parseFormattedHtml(formattedHtml(body))!!
        // The last picture comes back with the empty line under it, where the caret goes.
        assertEquals(body.text + "\n", back.text)
        assertEquals(2, back.pictures.size)
        // And that spacing survives the next save and reopen unchanged.
        assertEquals(back.text, parseFormattedHtml(formattedHtml(back))!!.text)
    }

    @Test fun `deleting a picture's character takes that picture and keeps the others in order`() {
        val a = porch.copy(cid = "a")
        val b = porch.copy(cid = "b")
        val c = porch.copy(cid = "c")
        val before = "x\n$p\ny\n$p\nz\n$p"
        val after = "x\n$p\ny\nz\n$p"
        assertEquals(listOf("a", "c"), picturesAfterEdit(before, after, listOf(a, b, c)).map { it.cid })
    }

    @Test fun `typing elsewhere keeps every picture`() {
        val pics = listOf(porch.copy(cid = "a"), porch.copy(cid = "b"))
        val before = "x\n$p\ny\n$p"
        val after = "xx\n$p\nyes\n$p"
        assertEquals(pics, picturesAfterEdit(before, after, pics))
    }

    @Test fun `cutting a range with two pictures takes both`() {
        val pics = listOf(porch.copy(cid = "a"), porch.copy(cid = "b"), porch.copy(cid = "c"))
        val before = "x\n$p\ny\n$p\nz\n$p"
        val after = "x\n$p"
        assertEquals(listOf("a"), picturesAfterEdit(before, after, pics).map { it.cid })
    }

    @Test fun `inserting mid-line puts the picture on its own line and the caret under it`() {
        val done = insertPicture("Hello world", emptyList(), 5, porch)
        assertEquals("Hello\n$p\n world", done.text)
        assertEquals(listOf(porch), done.pictures)
        assertEquals(8, done.caret)
    }

    @Test fun `inserting at the start of an empty line adds no extra blank lines`() {
        val done = insertPicture("Hi\n\nBye", emptyList(), 3, porch)
        assertEquals("Hi\n$p\nBye", done.text)
        assertEquals(5, done.caret)
    }

    @Test fun `a second picture is listed in text order`() {
        val other = porch.copy(cid = "pic2@gridlink")
        val done = insertPicture("A\n$p\nB", listOf(porch), 0, other)
        assertEquals(listOf(other, porch), done.pictures)
        assertEquals(2, pictureOffsets(done.text).size)
    }

    @Test fun `typing onto a picture line is moved to its own line`() {
        assertEquals("a\n$p\nb" to 5, keepPicturesOnTheirOwnLines("a\n${p}b", 4))
        assertEquals("ab\n$p\n" to 2, keepPicturesOnTheirOwnLines("ab$p", 2))
        assertEquals("x\n$p\ny" to 1, keepPicturesOnTheirOwnLines("x\n$p\ny", 1))
    }

    @Test fun `the caret never rests beside a picture`() {
        val text = "a\n$p\nb"
        assertEquals(1, pictureSafeCaret(text, 2))
        assertEquals(4, pictureSafeCaret(text, 3))
        assertEquals(5, pictureSafeCaret(text, 5))
    }

    @Test fun `a reopened draft drops a picture it could not bring back, with its line`() {
        val other = porch.copy(cid = "pic2@gridlink")
        val body = GridlinkBody("A\n$p\nB\n$p\nC", pictures = listOf(porch, other))
        val left = withoutPictures(body, listOf(null, other))
        assertEquals("A\nB\n$p\nC", left.text)
        assertEquals(listOf(other), left.pictures)
    }

    @Test fun `removing a picture takes its line and leaves the caret where it was`() {
        val other = porch.copy(cid = "pic2@gridlink")
        val gone = removePicture("A\n$p\nB\n$p\nC", listOf(porch, other), "pic2@gridlink")
        assertNotNull(gone)
        assertEquals("A\n$p\nB\nC", gone!!.text)
        assertEquals(listOf(porch), gone.pictures)
        assertEquals(6, gone.caret)
    }

    @Test fun `a pasted picture character with no picture behind it is dropped`() {
        assertEquals("Hi there", withoutStrayPictureChars("Hi ", "Hi the${p}re", 0))
        assertEquals("A\n$p\nB", withoutStrayPictureChars("A\n$p\n", "A\n$p\nB", 1))
    }

    @Test fun `a reopened Small or Medium picture can go back to its own size`() {
        assertTrue(GridlinkPictureSize.SMALL.available(320))
        assertTrue(GridlinkPictureSize.MEDIUM.available(640))
        assertFalse(GridlinkPictureSize.MEDIUM.available(320))
        assertFalse(GridlinkPictureSize.LARGE.available(1280))
    }

    @Test fun `a picture put right above another keeps an empty line between them`() {
        val other = porch.copy(cid = "pic2@gridlink")
        val done = insertPicture("A\n$p\n", listOf(porch), 1, other)
        assertEquals("A\n$p\n\n$p\n", done.text)
        assertEquals('\n', done.text[done.caret])
        assertEquals(listOf(other, porch), done.pictures)
    }

    @Test fun `a list button over a picture leaves the picture line bare`() {
        val body = GridlinkBody("• One\n• $p\n> $p\n• Two", pictures = listOf(porch, porch.copy(cid = "b")))
        val bare = barePictureLines(body)
        assertEquals("• One\n$p\n$p\n• Two", bare.text)
    }

    @Test fun `a stray picture character on a text line does not shift later pictures`() {
        val other = porch.copy(cid = "pic2@gridlink")
        val html = formattedHtml(GridlinkBody("x$p\n$p", pictures = listOf(porch, other)))
        assertTrue(html.contains("cid:pic2@gridlink"))
        assertFalse(html.contains("cid:pic1@gridlink"))
    }

    @Test fun `a picture put right in front of another keeps an empty line between them`() {
        val other = porch.copy(cid = "pic2@gridlink")
        val done = insertPicture("$p\ntext", listOf(porch), 0, other)
        assertEquals("$p\n\n$p\ntext", done.text)
        assertEquals('\n', done.text[done.caret])
    }

    @Test fun `a selection is carried across the markers taken off picture lines`() {
        val (bare, cuts) = barePictureLinesWithCuts(GridlinkBody("• One\n• $p\n• Two\nThree"))
        assertEquals("• One\n$p\n• Two\nThree", bare.text)
        // The end of "• Two" was offset 15 and moves back by the two removed characters.
        assertEquals(13, afterCuts(15, cuts))
        assertEquals(2, afterCuts(2, cuts))
    }

    @Test fun `a stray picture character never reaches the sent html`() {
        val html = formattedHtml(GridlinkBody("x$p", pictures = listOf(porch)))
        assertFalse(html.contains(p))
    }

    @Test fun `two pictures in a row from an empty body keep an empty line between them`() {
        val other = porch.copy(cid = "pic2@gridlink")
        val first = insertPicture("", emptyList(), 0, porch)
        val done = insertPicture(first.text, first.pictures, first.caret, other)
        assertEquals("$p\n\n$p\n", done.text)
        assertEquals(done.text.length, done.caret)
        assertEquals(listOf(porch, other), done.pictures)
    }

    @Test fun `two pictures on consecutive lines get the empty line, with the caret on it`() {
        assertEquals("$p\n\n$p\n" to 2, keepPicturesOnTheirOwnLines("$p\n$p", 2))
        // On that empty line the caret stays put instead of bouncing between the two pictures.
        assertEquals(2, pictureSafeCaret("$p\n\n$p", 2))
        assertEquals(2, pictureSafeCaret("$p\n\n$p", 1))
        assertEquals(2, pictureSafeCaret("$p\n\n$p", 3))
    }

    @Test fun `a draft with two pictures in a row reads back with the empty line between them`() {
        val two = listOf(porch, porch.copy(cid = "two"))
        val back = parseFormattedHtml(formattedHtml(GridlinkBody("$p\n$p", pictures = two)))!!
        assertEquals("$p\n\n$p\n", back.text)
        // And this composer's own spacing survives a save and reopen unchanged.
        val again = parseFormattedHtml(formattedHtml(GridlinkBody("$p\n\n$p", pictures = two)))!!
        assertEquals("$p\n\n$p\n", again.text)
        assertEquals(2, again.pictures.size)
    }

    @Test fun `deleting the line under the last picture keeps an empty line there for the caret`() {
        val (text, caret) = keepPicturesOnTheirOwnLines("Hi\n$p", 4)
        assertEquals("Hi\n$p\n", text)
        assertEquals(5, pictureSafeCaret(text, caret))
    }
}
