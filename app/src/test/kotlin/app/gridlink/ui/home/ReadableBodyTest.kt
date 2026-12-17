package app.gridlink.ui.home

import app.gridlink.core.jmap.model.Email
import app.gridlink.core.jmap.model.EmailBodyPart
import app.gridlink.core.jmap.model.EmailBodyValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which body the reader draws, when one of the two would be a blank page. */
class ReadableBodyTest {
    private fun email(html: String?, text: String?) = Email(
        id = "1",
        htmlBody = listOfNotNull(html?.let { EmailBodyPart(partId = "h", type = "text/html") }),
        textBody = listOfNotNull(text?.let { EmailBodyPart(partId = "t", type = "text/plain") }),
        bodyValues = buildMap {
            html?.let { put("h", EmailBodyValue(value = it)) }
            text?.let { put("t", EmailBodyValue(value = it)) }
        },
    )

    @Test fun `html with words in it wins over the text part`() {
        assertEquals(GridlinkBody("<p>Hi</p>", plainText = false), readableBody(email("<p>Hi</p>", "Hi")))
    }

    @Test fun `html that draws nothing gives way to the text part`() {
        val shell = "<html><head><title>x</title><style>p{color:red}</style></head>" +
            "<body><!-- none --><div>&nbsp;\u200B</div></body></html>"
        assertEquals(GridlinkBody("Your code is 123", plainText = true), readableBody(email(shell, "Your code is 123")))
    }

    @Test fun `html that draws nothing is still all there is when no text came with it`() {
        assertEquals(GridlinkBody("<p></p>", plainText = false), readableBody(email("<p></p>", null)))
    }

    @Test fun `a picture counts as content`() {
        assertTrue(htmlShowsSomething("<body><IMG src=\"https://example.com/a.png\"></body>"))
    }

    @Test fun `broken markup neither crashes nor hides text`() {
        assertTrue(htmlShowsSomething("a < b"))
        assertTrue(htmlShowsSomething("<p>fish & chips"))
        assertFalse(htmlShowsSomething("<div"))
        assertFalse(htmlShowsSomething("<style>p{}"))
    }
}
