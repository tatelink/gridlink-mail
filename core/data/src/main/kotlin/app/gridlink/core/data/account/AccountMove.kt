package app.gridlink.core.data.account

/**
 * The user's account order (2.1.15, asked for by a reader with fifteen accounts).
 *
 * ## Where the order lives
 * In the account list itself. [AccountStore] keeps every account in ONE JSON array and every
 * reader goes through [AccountStore.accounts], so the array's order already is "the order" for the
 * drawer, the From picker, All inboxes, the widget picker and Settings. Reordering rewrites the
 * array; nothing reads a second key. That is also why an install that never reorders keeps today's
 * order, a new account lands at the end (it is appended), a removal leaves the rest in place, and a
 * settings backup carries the order (it exports the list as stored).
 */
enum class AccountMove { UP, DOWN, TOP, BOTTOM }

/** Whether [move] would change where [id] sits in this list of account ids. */
fun List<String>.canMove(id: String, move: AccountMove): Boolean {
    val at = indexOf(id)
    if (at < 0 || size < 2) return false
    return when (move) {
        AccountMove.UP, AccountMove.TOP -> at > 0
        AccountMove.DOWN, AccountMove.BOTTOM -> at < lastIndex
    }
}

/** This list of ids with [id] moved by [move]; unchanged when the move cannot happen. */
fun List<String>.moved(id: String, move: AccountMove): List<String> {
    if (!canMove(id, move)) return this
    val at = indexOf(id)
    val to = when (move) {
        AccountMove.UP -> at - 1
        AccountMove.DOWN -> at + 1
        AccountMove.TOP -> 0
        AccountMove.BOTTOM -> lastIndex
    }
    return toMutableList().apply { add(to, removeAt(at)) }
}

/**
 * [all] rearranged so the accounts named in [orderedIds] appear in that order.
 *
 * Settings lists only the accounts it can manage, so [orderedIds] is usually a subset:
 *  - A shared (delegated) account has no row there and travels with the login it belongs to,
 *    placed straight after it, so a login and its shared mailboxes stay together everywhere.
 *  - Any other account the ids leave out (an imported account still waiting for its sign-in) keeps
 *    its own slot; the named ones are dealt into the slots they held between them.
 * Unknown or repeated ids are ignored. Fewer than two usable ids changes nothing.
 */
fun applyAccountOrder(all: List<StoredAccount>, orderedIds: List<String>): List<StoredAccount> {
    val ids = all.mapTo(HashSet()) { it.id }
    // A shared account whose login is gone has nothing to follow, so it is its own group.
    val heads = all.filter { !it.isShared || it.loginId !in ids }
    val groups = heads.associate { head ->
        head.id to listOf(head) + all.filter { it.isShared && it.loginId == head.id && it.id != head.id }
    }
    val wanted = orderedIds.distinct().filter { it in groups }
    if (wanted.size < 2) return all
    val wantedSet = wanted.toSet()
    val next = wanted.iterator()
    return heads.flatMap { head -> groups.getValue(if (head.id in wantedSet) next.next() else head.id) }
}
