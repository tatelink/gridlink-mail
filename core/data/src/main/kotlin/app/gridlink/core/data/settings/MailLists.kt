package app.gridlink.core.data.settings

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** What "All inboxes" is remembered under, beside the folders of [folderSortKey]. */
const val ALL_INBOXES_SORT_KEY = "all-inboxes"

/** The name one folder's order is remembered under. Folder ids are unique only within an account. */
fun folderSortKey(accountId: String, mailboxId: String): String = "$accountId/$mailboxId"

/**
 * The accounts "All inboxes" merges, out of [accountIds] (the ones with an inbox to show).
 *
 * Empty when there is nothing to merge, which is one account or none. With every account left out
 * (the last included one was removed from the phone) it is all of them again: an "All inboxes"
 * that can only ever be blank helps nobody.
 */
fun mergedInboxAccounts(accountIds: List<String>, excluded: Set<String>): List<String> = when {
    accountIds.size < 2 -> emptyList()
    else -> accountIds.filterNot { it in excluded }.ifEmpty { accountIds }
}

/** The per-folder orders as one stored string. */
internal object FolderSortCodec {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), String.serializer())

    fun encode(sorts: Map<String, SortOrder>): String =
        json.encodeToString(serializer, sorts.mapValues { it.value.name })

    /** Total: an unreadable value, or an order this build does not know, reads as newest first. */
    fun decode(raw: String?): Map<String, SortOrder> {
        if (raw.isNullOrBlank()) return emptyMap()
        val names = runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyMap())
        return names.mapNotNull { (key, name) ->
            runCatching { SortOrder.valueOf(name) }.getOrNull()?.let { key to it }
        }.toMap()
    }
}
