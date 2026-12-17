package app.gridlink.core.data.dav

import app.gridlink.core.dav.DavException
import app.gridlink.core.jmap.JmapException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/** Only a plain "the server does not have it" may take something off the phone. */
class SavedItemsTest {

    private fun item(href: String) = SavedItem(href, "https://dav.example.invalid/cal/", remoteId = null)

    @Test fun onlyAPlainNoIsGone_andWhatCouldNotBeAskedIsKeptForNextTime() = runBlocking {
        val items = listOf("there", "gone", "nobody", "offline", "refused", "jmap").map(::item)
        val checked = checkSavedItems(items) {
            when (it.href) {
                "there" -> true
                "gone" -> false
                "nobody" -> null
                "offline" -> throw IOException("no network")
                "refused" -> throw DavException("busy", 503)
                else -> throw JmapException("busy")
            }
        }
        assertEquals(setOf("gone"), checked.gone)
        assertEquals(setOf("nobody", "offline", "refused", "jmap"), checked.unanswered)
    }

    @Test fun nothingSaved_asksNothing() = runBlocking {
        val checked = checkSavedItems(emptyList()) { error("asked about ${it.href}") }
        assertEquals(SavedItemsCheck(emptySet(), emptySet()), checked)
    }
}
