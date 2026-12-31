package app.gridlink.core.imap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

/** Every PDF of one reader saved as 0 bytes (support 12-31-2026): the app asked for a section one too far. */
class AttachmentSectionTest {
    private val pdf = ByteArray(300) { (it * 7).toByte() }
    private val pdf64 = Base64.getMimeEncoder().encodeToString(pdf)

    private fun mail(preamble: String, inner: String = "text/plain", first: String = "Hello") =
        "Subject: Bill\r\nContent-Type: multipart/mixed; boundary=\"b1\"\r\n\r\n" + preamble +
            "--b1\r\nContent-Type: $inner\r\n\r\n$first\r\n" +
            "--b1\r\nContent-Type: application/pdf; name=\"bill.pdf\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n\r\n$pdf64\r\n--b1--\r\n"

    private fun sectionOf(raw: String) = MimeParser.parseBody(raw).attachments.single().section

    @Test fun `a line of text ahead of the first part is not a part`() {
        val raw = mail("This is a multi-part message in MIME format.\r\n\r\n")
        assertEquals("2", sectionOf(raw))
        assertEquals("Hello", MimeParser.parseBody(raw).text?.trim())
        assertEquals("2", sectionOf(mail("")))
    }

    @Test fun `an inner boundary that begins with the outer one does not cut the outer part`() {
        val inner = "--b1-alt\r\nContent-Type: text/plain\r\n\r\nHi\r\n" +
            "--b1-alt\r\nContent-Type: text/html\r\n\r\n<p>Hi</p>\r\n--b1-alt--\r\n"
        val raw = mail("", inner = "multipart/alternative; boundary=\"b1-alt\"", first = inner)
        assertEquals("2", sectionOf(raw))
        assertEquals("<p>Hi</p>", MimeParser.parseBody(raw).html?.trim())
    }

    @Test fun `text after the last part is not a part, and a blank part keeps its number`() {
        val raw = mail("").replace("--b1--\r\n", "--b1--\r\nsent by a list server\r\n")
        assertEquals("2", sectionOf(raw))
        assertEquals("Hello", MimeParser.parseBody(raw).text?.trim())
        val blank = mail("").replaceFirst("--b1\r\n", "--b1\r\n\r\n--b1\r\n")
        assertEquals("3", sectionOf(blank))
        assertEquals("Hello", MimeParser.parseBody(blank).text?.trim())
    }

    private fun literal(item: String, content: String) = "* 1 FETCH (UID 7 $item {${content.length}}\r\n$content)\r\n"

    @Test fun `a line about flags ahead of the attachment is not taken for it`() {
        FakeImapServer { tag, line ->
            if (line.startsWith("UID FETCH")) {
                "* 1 FETCH (FLAGS (\\Seen))\r\n" + literal("BODY[2]", pdf64) + ok(tag)
            } else {
                ok(tag)
            }
        }.use { server ->
            server.session().use { assertArrayEquals(pdf, it.attachmentBytes(7, "2", "base64", 400)) }
        }
    }

    @Test fun `a section the server has nothing for is cut out of the whole message`() {
        val raw = mail("")
        FakeImapServer { tag, line ->
            when {
                "BODY.PEEK[]" in line -> literal("BODY[]", raw) + ok(tag)
                "BODY.PEEK[2]" in line -> "* 1 FETCH (UID 7 BODY[2] NIL)\r\n" + ok(tag)
                else -> ok(tag)
            }
        }.use { server ->
            server.session().use { assertArrayEquals(pdf, it.attachmentBytes(7, "2", "base64", 400)) }
        }
    }

    @Test fun `nothing at all is an error, not an empty file, unless the file is empty`() {
        FakeImapServer { tag, _ -> ok(tag) }.use { server ->
            server.session().use { session ->
                assertThrows(ImapException::class.java) { session.attachmentBytes(7, "2", "base64", 400) }
                assertEquals(0, session.attachmentBytes(7, "2", "base64", 0).size)
            }
        }
    }
}
