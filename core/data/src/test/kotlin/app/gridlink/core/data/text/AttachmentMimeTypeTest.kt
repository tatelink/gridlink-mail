package app.gridlink.core.data.text

import org.junit.Assert.assertEquals
import org.junit.Test

class AttachmentMimeTypeTest {
    private val table = mapOf("pdf" to "application/pdf")

    private fun type(declared: String?, name: String?) = attachmentMimeType(declared, name, table::get)

    /** Support 12-30-2026: a PDF sent as a bag of bytes went to an app that could not open it. */
    @Test
    fun `a generic type is answered from the name`() {
        assertEquals("application/pdf", type("application/octet-stream", "Statement.PDF "))
        assertEquals("application/pdf", type("Application/Octet-Stream; name=x", "a.b.pdf"))
        assertEquals("application/pdf", type(null, "a.pdf"))
    }

    @Test
    fun `a type the sender did name is believed`() {
        assertEquals("image/png", type("image/PNG; name=a.pdf", "a.pdf"))
    }

    @Test
    fun `a name that says nothing leaves the declared type`() {
        assertEquals("application/octet-stream", type("application/octet-stream", "statement"))
        assertEquals("application/octet-stream", type("application/octet-stream", "a.unknown"))
        assertEquals("*/*", type("", null))
    }
}
