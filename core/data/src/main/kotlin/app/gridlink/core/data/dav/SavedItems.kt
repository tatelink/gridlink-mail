package app.gridlink.core.data.dav

import app.gridlink.core.dav.DavException
import app.gridlink.core.jmap.JmapException
import java.io.IOException

/** An event or contact this phone created: its cache key, its collection and its JMAP id if it has one. */
internal data class SavedItem(val href: String, val collectionUrl: String, val remoteId: String?)

/** [gone]: the server no longer has it. [unanswered]: it could not be asked, so ask again next time. */
internal data class SavedItemsCheck(val gone: Set<String>, val unanswered: Set<String>)

/**
 * Sort [items] by what the server says about each. [exists] answers null when there was nobody to ask.
 *
 * Only a plain no counts as gone: a failure or a silence keeps the item and the question.
 */
internal suspend fun checkSavedItems(
    items: List<SavedItem>,
    exists: suspend (SavedItem) -> Boolean?,
): SavedItemsCheck {
    val answers = items.associate { item ->
        item.href to try {
            exists(item)
        } catch (_: IOException) {
            null
        } catch (_: DavException) {
            null
        } catch (_: JmapException) {
            null
        }
    }
    return SavedItemsCheck(
        gone = answers.filterValues { it == false }.keys,
        unanswered = answers.filterValues { it == null }.keys,
    )
}
