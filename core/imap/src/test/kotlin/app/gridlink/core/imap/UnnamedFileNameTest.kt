package app.gridlink.core.imap

import org.junit.Assert.assertEquals
import org.junit.Test

class UnnamedFileNameTest {

    @Test fun `a known type gives its usual extension`() {
        assertEquals("attachment.pdf", unnamedFileName("application/pdf"))
        assertEquals("attachment.png", unnamedFileName("image/png"))
        assertEquals("attachment.jpg", unnamedFileName("image/jpeg"))
        val xlsx = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        assertEquals("attachment.xlsx", unnamedFileName(xlsx))
        assertEquals("attachment.odt", unnamedFileName("application/vnd.oasis.opendocument.text"))
        assertEquals("attachment.zip", unnamedFileName("application/zip"))
        assertEquals("attachment.mp3", unnamedFileName("audio/mpeg"))
        assertEquals("attachment.mp4", unnamedFileName("video/mp4"))
        assertEquals("attachment.eml", unnamedFileName("message/rfc822"))
        assertEquals("attachment.ics", unnamedFileName("text/calendar"))
        assertEquals("attachment.txt", unnamedFileName("text/plain"))
        assertEquals("attachment.csv", unnamedFileName("text/csv"))
        assertEquals("attachment.html", unnamedFileName("text/html"))
    }

    /** No extension is made up from the subtype: `attachment.octet-stream` would open nowhere. */
    @Test fun `an unknown type gives attachment alone`() {
        assertEquals("attachment", unnamedFileName("application/octet-stream"))
        assertEquals("attachment", unnamedFileName("application/x-inconnu"))
        assertEquals("attachment", unnamedFileName("image/x-inconnu"))
        assertEquals("attachment", unnamedFileName(""))
    }
}
