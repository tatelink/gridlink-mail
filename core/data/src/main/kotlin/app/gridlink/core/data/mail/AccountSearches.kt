package app.gridlink.core.data.mail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * [search] for every one of [accountIds] at once, the merged answer so far going to [onProgress]
 * whenever one of them finds something or finishes. Waiting for the slowest instead showed nothing
 * from any server until the last folder of the last account had answered.
 *
 * Every hit is tagged with its account, so results open in the right one. An account that fails is
 * reported and makes the answer incomplete: dropped without a trace it would look like an account
 * that simply holds no match. Merged fairly per account, see [mergeAccountSearches].
 */
internal suspend fun searchAccountsProgressively(
    accountIds: List<String>,
    limit: Int,
    onProgress: suspend (MailSearchResult) -> Unit,
    onAccountFailed: (accountId: String, error: Throwable) -> Unit,
    search: suspend (accountId: String, onPartial: suspend (MailSearchResult) -> Unit) -> MailSearchResult,
): MailSearchResult = coroutineScope {
    val answers = LinkedHashMap<String, MailSearchResult>()
    accountIds.forEach { answers[it] = MailSearchResult(emptyList(), complete = false) }
    val arriving = Channel<Pair<String, MailSearchResult>>(Channel.UNLIMITED)
    val asking = launch {
        accountIds.forEach { id ->
            launch {
                val whole = try {
                    search(id) { partial -> arriving.send(id to partial.copy(complete = false)) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    onAccountFailed(id, error)
                    null
                }
                whole?.let { arriving.send(id to it) }
            }
        }
    }
    asking.invokeOnCompletion { arriving.close() }
    for ((id, answer) in arriving) {
        answers[id] = answer.copy(emails = answer.emails.map { it.copy(accountId = id) })
        onProgress(mergeAccountSearches(answers.values.toList(), limit).copy(complete = false))
    }
    mergeAccountSearches(answers.values.toList(), limit)
}
