package app.gridlink.core.data.db

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteQuery
import app.gridlink.core.data.getOrElseUnlessCancelled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/**
 * The home-screen widget's query, hoisted out of the annotation so a test can hold it against the
 * real snooze predicate.
 *
 * 🔴 The `NOT EXISTS` clause below is `notSnoozedSql("emails")` written out longhand, and it has to
 * be: a Room `@Query` takes a compile-time constant, so it cannot call a function. That is a
 * duplicated definition of "snoozed", and duplicated definitions drift — so `EmailDaoWidgetSqlTest`
 * fails the build the moment this stops matching the one in `MailRepository`. What is at stake is
 * not tidiness: a message the user snoozed out of their inbox reappearing on the home screen is
 * snoozing not working, on the most visible surface the app has.
 *
 * A `const val` and not a plain `val`, because only a compile-time constant satisfies the
 * annotation.
 */
internal const val WIDGET_RECENT_SQL =
    "SELECT * FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId " +
        "AND NOT EXISTS (SELECT 1 FROM snoozed WHERE snoozed.emailId = emails.id " +
        "AND snoozed.accountId = emails.accountId AND snoozed.until > " +
        "(CAST(strftime('%s','now') AS INTEGER) * 1000)) " +
        "ORDER BY sortKey DESC LIMIT :limit"

/**
 * How many cached messages of one folder are unread, for the widget's counter on an IMAP account.
 *
 * Same snooze clause as [WIDGET_RECENT_SQL], for the same reason, and pinned by the same test: the
 * number on the widget has to agree with the bold rows under it.
 */
internal const val WIDGET_UNREAD_SQL =
    "SELECT COUNT(*) FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId " +
        "AND seen = 0 " +
        "AND NOT EXISTS (SELECT 1 FROM snoozed WHERE snoozed.emailId = emails.id " +
        "AND snoozed.accountId = emails.accountId AND snoozed.until > " +
        "(CAST(strftime('%s','now') AS INTEGER) * 1000))"

@Dao
interface EmailDao {

    /**
     * Paged source for the list. The sort/filter ORDER BY and the
     * mailbox-id set vary per view, so the query is built dynamically (see
     * MailRepository.pagingQuery) and run via [RawQuery]; [observedEntities] keeps
     * the pager reactive to cache changes.
     */
    @RawQuery(observedEntities = [EmailEntity::class, SnoozedEntity::class])
    fun pagingSource(query: SupportSQLiteQuery): PagingSource<Int, EmailEntity>

    /**
     * Paged source for the conversation (collapsed-thread) list: one row per thread
     * with the representative message embedded plus the thread count + unread flag.
     * Built dynamically (see MailRepository.conversationQuery).
     */
    @RawQuery(observedEntities = [EmailEntity::class, SnoozedEntity::class])
    fun conversationPagingSource(query: SupportSQLiteQuery): PagingSource<Int, ConversationRow>

    /** Distinct recent senders matching [q] (for recipient autocomplete). */
    @Query(
        "SELECT fromEmail AS email, fromName AS name FROM emails " +
            "WHERE fromEmail IS NOT NULL AND fromEmail != '' " +
            "AND (fromEmail LIKE '%' || :q || '%' OR fromName LIKE '%' || :q || '%') " +
            "GROUP BY LOWER(fromEmail) ORDER BY MAX(sortKey) DESC LIMIT :limit",
    )
    suspend fun suggestSenders(q: String, limit: Int): List<ContactRow>

    // Scoped by accountId as well as mailboxId: servers (e.g. Stalwart) number
    // mailboxes per-account, so two accounts' inboxes can share an id — without the
    // accountId these per-mailbox reads/writes would bleed across same-server accounts.
    @Transaction
    @Query("SELECT * FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId ORDER BY sortKey DESC")
    suspend fun getByMailbox(accountId: String, mailboxId: String): List<EmailEntity>

    // The id-keyed reads/writes below are scoped by accountId as well: with the composite
    // (accountId, id) key (issue #31) an email id is no longer unique across accounts, and
    // an unscoped UPDATE/DELETE would bleed into a same-server sibling account's row that
    // happens to share the id.

    /** The cached mailbox an email lives in (used to advance that mailbox's sync cursor). */
    @Query("SELECT mailboxId FROM emails WHERE accountId = :accountId AND id = :id LIMIT 1")
    suspend fun mailboxOf(accountId: String, id: String): String?

    @Query("SELECT seen FROM emails WHERE accountId = :accountId AND id = :id LIMIT 1")
    suspend fun seenOf(accountId: String, id: String): Boolean?

    @Upsert
    suspend fun upsertAll(emails: List<EmailEntity>)

    /**
     * Prune the cached page of a mailbox down to [keepIds] — window eviction, NOT removal: the
     * messages dropped here are still sitting in that folder on the server, they merely fell out
     * of the recent window the list caches.
     *
     * Which is why this must NOT touch the search index, unlike [deleteById]/[deleteByIds]: the
     * index deliberately outlives the display cache (that is what makes offline search cover more
     * than the last page), and un-indexing on eviction would hollow it out on every scroll.
     *
     * [evictFromCacheKeepingIndex] is the same rule applied to a list of ids rather than to a page.
     */
    @Query("DELETE FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId AND id NOT IN (:keepIds)")
    suspend fun deleteNotIn(accountId: String, mailboxId: String, keepIds: List<String>)

    /**
     * Like [deleteNotIn] but never touches [spareIds] — the ids we just mutated/restored locally
     * and are protecting until the server reflects the change. A full re-query page can otherwise
     * be a stale snapshot (the move-back not yet visible) and would prune a restored row; sparing
     * these keeps an optimistic Undo from being clobbered by a reconcile.
     */
    @Query(
        "DELETE FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId " +
            "AND id NOT IN (:keepIds) AND id NOT IN (:spareIds)",
    )
    suspend fun deleteNotInSparing(accountId: String, mailboxId: String, keepIds: List<String>, spareIds: List<String>)

    /**
     * Evict [ids] from the display cache and LEAVE THEIR INDEX ROWS ALONE — [deleteNotIn]'s by-id
     * sibling, for the retention window (`MailRepository.pruneRetention`) and for an action that
     * moved nothing (`MailRepository.evictAlreadyThere`: archiving what is already archived).
     *
     * Same rule, stated by id rather than by page: these messages are still sitting in their folder
     * on the server, they merely fell outside the age/count this account keeps offline — or the
     * action asked for the folder they are already in. Sending
     * them through [deleteByIds] instead un-indexed them, and offline search stopped covering
     * anything older than the sync window — on EVERY refresh, and irreversibly on IMAP, where
     * nothing re-indexes a message the cache no longer holds (the crawl `syncSearchIndex` is JMAP
     * only, and `EmailFtsDao.seedFromEmails` reads the cache).
     *
     * It exists as its own named function, rather than the retention prune calling a raw half of
     * [deleteByIds], so the cheap correct choice is available BY NAME at the call site instead of
     * being one letter away from the wrong one.
     */
    suspend fun evictFromCacheKeepingIndex(accountId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        deleteRowsByIds(accountId, ids)
    }

    @Query("UPDATE emails SET seen = :seen WHERE accountId = :accountId AND id = :id")
    suspend fun setSeen(accountId: String, id: String, seen: Boolean)

    @Query("UPDATE emails SET flagged = :flagged WHERE accountId = :accountId AND id = :id")
    suspend fun setFlagged(accountId: String, id: String, flagged: Boolean)

    /**
     * Both flags of one cached message at once — what a CONDSTORE delta carries back (RFC 7162).
     *
     * An UPDATE and deliberately not an upsert: the delta has no envelope in it, so a row that is
     * not already cached must NOT be created here. `WHERE` simply matches nothing in that case,
     * which is the right answer — that message is outside the cached window and will arrive with
     * its envelope the next time the window is read.
     *
     * `\Answered` is not among them because `emails` has no column for it; the app reads
     * answered-ness from the thread, not the flag.
     */
    @Query("UPDATE emails SET seen = :seen, flagged = :flagged WHERE accountId = :accountId AND id = :id")
    suspend fun setFlags(accountId: String, id: String, seen: Boolean, flagged: Boolean)

    /**
     * The custom keywords (tags) of one cached message, as the packed column value.
     *
     * ⚠️ The whole set at once, never one tag at a time, because that is the shape both protocols
     * hand back: a JMAP Email/set patch and an IMAP STORE both answer with the message's resulting
     * keyword set, and writing that verbatim is what keeps the cache agreeing with the server when
     * another client added a tag Gridlink has never heard of. Pass [EmailKeywords.encode] of the
     * new set; null clears every tag.
     *
     * An UPDATE, not an upsert, for the same reason as [setFlags]: a keyword set carries no
     * envelope, so it must not mint a row for a message outside the cached window.
     */
    @Query("UPDATE emails SET keywordsJson = :keywordsJson WHERE accountId = :accountId AND id = :id")
    suspend fun setKeywords(accountId: String, id: String, keywordsJson: String?)

    /** The packed keywords of one cached message, or null when it has none / is not cached. */
    @Query("SELECT keywordsJson FROM emails WHERE accountId = :accountId AND id = :id LIMIT 1")
    suspend fun keywordsOf(accountId: String, id: String): String?

    /**
     * Every distinct tag present in the cache, most-used first — what the tag manager lists as
     * "already in use" so a tag another client invented is offered rather than re-typed.
     *
     * The packed column is split in Kotlin rather than in SQL: SQLite has no split, and the
     * alternative (a side table of tag→message) would be a second copy of the same truth that
     * every sync path would have to remember to update.
     */
    suspend fun tagsInUse(accountId: String): List<String> =
        packedKeywords(accountId)
            .flatMap { EmailKeywords.decode(it) }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }

    @Query("SELECT keywordsJson FROM emails WHERE accountId = :accountId AND keywordsJson IS NOT NULL")
    suspend fun packedKeywords(accountId: String): List<String>

    /**
     * Take one message OUT OF THIS PLACE: drop its cached row and its search-index row, together in
     * one transaction, with the recovery for a failed index write sitting OUTSIDE that transaction.
     *
     * Every path that removes mail from a folder funnels through this function or [deleteByIds] —
     * swipe, menu, delete, move, archive, mark-as-spam, permanent purge, undo, reconciliation of a
     * move the server made, some twenty call sites in `MailRepository`. Un-indexing HERE instead of
     * at each of them is the point: the index cannot be left holding a message the cache no longer
     * has, and a move path written next year is covered without anyone remembering to.
     *
     * Contrast [deleteNotIn] / [deleteNotInSparing] / [evictFromCacheKeepingIndex], which must NOT
     * un-index and deliberately do not: they evict rows whose messages are still exactly where they
     * were, merely fallen out of the cached page or of the sync window. Wiring those to the index
     * would empty it as the user scrolls. The line is the whole correctness of this: here = "this
     * message left this place"; there = "this page is no longer cached".
     *
     * The un-indexing is unconditional, destination unknown — none is available at most call sites,
     * and a permanent destroy has none at all. So a move to a *searchable* folder (archive) also
     * drops the message from the offline half of search until the next index crawl
     * (`syncSearchIndex`) or cache re-seed (`seedIndexFromCache`). That is the cheap error: the
     * server half of the same union still finds it. The expensive error is the other direction — a
     * deleted message coming back in the results with its subject and preview, which is exactly
     * what un-indexing nowhere produced.
     *
     * Two properties are wanted at once, and they pull against each other: the two rows go together
     * or not at all, AND a sick index — issue #71's ground: an FTS table too damaged or too locked
     * to write — never stops a message from being deleted. These paths are network-first, the server
     * has ALREADY moved the message, so a delete reported as failed puts back in the list a message
     * that is no longer there.
     *
     * So: the pair runs in one transaction ([deleteRowAndIndexById]) with NOTHING caught inside it,
     * and the recovery sits OUTSIDE — if the transaction cannot land whole, the cache delete is
     * replayed on its own and the un-index is attempted once more, best-effort.
     *
     * The earlier shape swallowed the index failure INSIDE the transaction, and that is wrong for
     * the very failure the transaction was restored for. SQLite aborts a `SQLITE_BUSY` statement and
     * CONTINUES its transaction (the push service writing while the screen deletes); the swallowed
     * error let the block return normally, the transaction committed, and the cache row went with
     * its index row left standing — the orphan that hands a deleted message back in search FOREVER,
     * since no re-seed touches it (`EmailFtsDao.seedFromEmails` only rewrites rows whose message is
     * still cached) and only "clear cache" removes it. [EmailFtsDao.search]'s folder filter hides
     * such a row only when its label happens to be an excluded folder, which in the reported case is
     * precisely what it is not: the label is the Inbox. `runCatching` swallows
     * [CancellationException] too, so a screen closed mid-delete produced the same orphan; here a
     * cancellation propagates and nothing is committed.
     *
     * What remains: an index that stays unwritable keeps its row while the cached message goes. That
     * one is unavoidable — the delete is not optional. And the second attempt claims no more than it
     * is: it is IMMEDIATE, with no delay of any kind, so against the failure it is named for — the
     * push service holding the lock — it is one more throw of the same dice, worth its single
     * statement and no more. `DeletedMailLeavesTheIndexSqlTest` pins what a lock that does NOT clear
     * leaves behind, as a case rather than as a paragraph.
     *
     * The retry is guarded, but not with a bare `runCatching`: that swallows a
     * [CancellationException] exactly as it swallows a lock, and here the cache delete has already
     * committed — so a screen closed mid-delete would have the coroutine carry on inside a cancelled
     * scope with the failure of the index write hidden. `getOrElseUnlessCancelled` (the module's
     * named idiom for this, `app.gridlink.core.data.Cancellation`) lets the cancellation through and
     * keeps the rest best-effort.
     *
     * `MailRepository.pruneServerGone` guards an FTS delete with a `runCatching` too, but not in
     * this shape: there it is a belt-and-braces repeat of what this function has already done, with
     * no transaction of its own to replay.
     */
    suspend fun deleteById(accountId: String, id: String) {
        try {
            deleteRowAndIndexById(accountId, id)
        } catch (e: CancellationException) {
            throw e // the caller went away: commit neither half, let the next attempt do both
        } catch (e: Exception) {
            android.util.Log.w("MailSync", "deleting $id with its index row failed", e)
            deleteRowById(accountId, id)
            runCatching { unindexById(accountId, id) }.getOrElseUnlessCancelled {
                android.util.Log.w("MailSync", "un-index of $id failed; its cached row is gone anyway", it)
            }
        }
    }

    /** [deleteById]'s two halves as one all-or-nothing statement pair — see its comment for why
     *  nothing is caught in here. */
    @Transaction
    suspend fun deleteRowAndIndexById(accountId: String, id: String) {
        deleteRowById(accountId, id)
        unindexById(accountId, id)
    }

    /**
     * [deleteById] for several ids of one account — same cache-then-index pairing, same transaction
     * with nothing caught inside it, same replay outside when it cannot land whole.
     *
     * Prefer this to a loop of [deleteById] on the bulk paths: `email_fts` is an FTS4 table whose
     * `emailId` is `notindexed`, so every un-index SCANS the whole index — a 200-message selection
     * cost 200 full scans instead of one.
     */
    suspend fun deleteByIds(accountId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        try {
            deleteRowsAndIndexByIds(accountId, ids)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MailSync", "deleting ${ids.size} ids with their index rows failed", e)
            deleteRowsByIds(accountId, ids)
            runCatching { unindexByIds(accountId, ids) }.getOrElseUnlessCancelled {
                android.util.Log.w("MailSync", "un-index of ${ids.size} ids failed; cached rows gone anyway", it)
            }
        }
    }

    /** [deleteByIds]' two halves as one all-or-nothing statement pair — see [deleteById]. */
    @Transaction
    suspend fun deleteRowsAndIndexByIds(accountId: String, ids: List<String>) {
        deleteRowsByIds(accountId, ids)
        unindexByIds(accountId, ids)
    }

    // The two halves of [deleteRowAndIndexById] / [deleteRowsAndIndexByIds] — and, for the cache
    // half on its own, [evictFromCacheKeepingIndex]. Call those, not these. Both halves
    // are scoped by accountId for the same reason the rest of this DAO is (issue #31): an email id
    // is unique only within its account, so an unscoped delete would take out a same-server sibling
    // account's cached row — or its index entry.
    @Query("DELETE FROM emails WHERE accountId = :accountId AND id = :id")
    suspend fun deleteRowById(accountId: String, id: String)

    @Query("DELETE FROM emails WHERE accountId = :accountId AND id IN (:ids)")
    suspend fun deleteRowsByIds(accountId: String, ids: List<String>)

    @Query("DELETE FROM email_fts WHERE accountId = :accountId AND emailId = :id")
    suspend fun unindexById(accountId: String, id: String)

    @Query("DELETE FROM email_fts WHERE accountId = :accountId AND emailId IN (:ids)")
    suspend fun unindexByIds(accountId: String, ids: List<String>)

    /** Cached message count for one account's mailbox (end-of-pagination check). */
    @Query("SELECT COUNT(*) FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId")
    suspend fun countForMailbox(accountId: String, mailboxId: String): Int

    /**
     * Newest [limit] cached rows of a mailbox, for the home-screen widget.
     *
     * Flat and uncollapsed on purpose: a widget row is a message, not a thread, and collapsing
     * would make a five-row widget show two conversations. The list is short and read straight
     * from the cache, so this never touches the network — a widget draws while the phone is
     * offline or the app has never been opened this boot.
     *
     * 🔴 The snooze predicate is [notSnoozedSql]`("emails")` written out longhand — see
     * [WIDGET_RECENT_SQL] for why it cannot simply call it, and for the test that pins the two
     * together.
     */
    @Query(WIDGET_RECENT_SQL)
    suspend fun recentForWidget(accountId: String, mailboxId: String, limit: Int): List<EmailEntity>

    /** Unread, not-snoozed cached rows of one folder. See [WIDGET_UNREAD_SQL]. */
    @Query(WIDGET_UNREAD_SQL)
    suspend fun unreadCountForWidget(accountId: String, mailboxId: String): Int

    /**
     * Oldest cached row that is its thread's newest within the mailbox (anchor for the next
     * older page). The paging Email/query is uncollapsed, so any cached in-folder row is a
     * valid anchor — but the cache can hold members far below the contiguous window (fetched
     * by an on-expand Thread/get), and anchoring on one of those would skip the gap; the
     * oldest REPRESENTATIVE stays within the window, so the next page overlaps at worst.
     */
    @Query(
        "SELECT id FROM emails e WHERE accountId = :accountId AND mailboxId = :mailboxId " +
            "AND sortKey = (SELECT MAX(sortKey) FROM emails WHERE accountId = :accountId " +
            "AND mailboxId = :mailboxId AND COALESCE(threadId, id) = COALESCE(e.threadId, e.id)) " +
            "ORDER BY sortKey ASC LIMIT 1",
    )
    suspend fun oldestRepresentativeEmailId(accountId: String, mailboxId: String): String?

    /** Cached thread-representative row count for the mailbox (the collapsed list's length). */
    @Query(
        "SELECT COUNT(*) FROM emails e WHERE accountId = :accountId AND mailboxId = :mailboxId " +
            "AND sortKey = (SELECT MAX(sortKey) FROM emails WHERE accountId = :accountId " +
            "AND mailboxId = :mailboxId AND COALESCE(threadId, id) = COALESCE(e.threadId, e.id))",
    )
    suspend fun representativeCountForMailbox(accountId: String, mailboxId: String): Int

    /** All cached ids in one account's mailbox (for "select all" — account-scoped like
     *  [getByMailbox], so a same-server sibling account's colliding mailbox id can't
     *  leak its rows into a bulk selection). */
    @Query("SELECT id FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId")
    suspend fun idsForMailbox(accountId: String, mailboxId: String): List<String>

    /** Cached rows by id across accounts (unified-view selections; callers disambiguate
     *  by the returned rows' accountId). */
    @Transaction
    @Query("SELECT * FROM emails WHERE id IN (:ids)")
    suspend fun emailsByIds(ids: List<String>): List<EmailEntity>

    /** Cached rows by id within one account (bulk actions running under its credentials). */
    @Transaction
    @Query("SELECT * FROM emails WHERE accountId = :accountId AND id IN (:ids)")
    suspend fun emailsByIds(accountId: String, ids: List<String>): List<EmailEntity>

    /** One account's cached members of the given threads that are filed under [mailboxId]
     *  (Codeberg #50: the archived members of threads that just received a new reply).
     *  Thread-less rows (NULL threadId) never match — they can't have received a reply. */
    @Query("SELECT * FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId AND threadId IN (:threadIds)")
    suspend fun threadMembersInMailbox(accountId: String, mailboxId: String, threadIds: List<String>): List<EmailEntity>

    /**
     * All cached messages of one thread, newest first, scoped to a single account and
     * [mailboxIds] — the current view's mailboxes, plus the account's Sent folder when
     * listing an unfolded conversation — so an expanded conversation lists its members from
     * the cache with no network round-trip and never shows another folder's (Trash/Spam/
     * Drafts) members. [threadKey] is COALESCE(threadId, id) (a thread-less message is its
     * own thread). The account scope matters in the unified inbox, where two accounts can
     * share a server-assigned thread id.
     *
     * OBSERVED, like the collapsed row's chip (`conversationPagingSource` is a `@RawQuery` over
     * the same table, so it recomputes on every write to `emails`). A one-shot read made the
     * unfold a photograph taken once while the chip stayed live: a message arriving in a thread
     * already open — a notification, a refresh, a reply of one's own — moved the chip and left
     * the messages beneath it as they were, and nothing put them back in step until the folder
     * was left. Two live reads of the same write cannot drift apart; one live and one frozen
     * always do.
     */
    @Transaction
    @Query(
        "SELECT * FROM emails WHERE accountId = :accountId AND mailboxId IN (:mailboxIds) " +
            "AND COALESCE(threadId, id) = :threadKey ORDER BY sortKey DESC",
    )
    fun cachedThreadEmails(accountId: String, mailboxIds: List<String>, threadKey: String): Flow<List<EmailEntity>>

    /**
     * The newest [limit] cached messages of one mailbox, observed.
     *
     * ## Why a bounded list and not the pager
     * The list this feeds ([app.gridlink.ui.gridlink.GridlinkMessageListScreen]) holds its mail as
     * two plain lists it owns and reorders — the automated bundle sits ABOVE the timeline rather
     * than inside it, and a filed row is animated out of a list the screen is mutating. Paging
     * hands out a stream that owns its own ordering and cannot be reordered from the UI, so
     * driving that screen from a `PagingData` would mean re-deriving the split and the removal
     * animation on every page emission. A window is the shape that screen actually wants.
     *
     * ⚠️ Which makes [limit] a real product limit, not a page size: mail older than the newest
     * [limit] rows is not reachable by scrolling, because there is nothing below to reach. The
     * caller sizing it is the one that owes the user a way past it (see
     * `MailRepository.observeMailboxWindow`).
     *
     * Snoozed messages are excluded, matching every other read of this table: a snoozed message
     * is deliberately out of sight until its time comes, and a second list that ignored that
     * would put it back on screen with no explanation.
     *
     * ## The quick filters
     * [unread], [starred] and [withAttachment] are the list's filter chips
     * ([app.gridlink.core.data.mail.MailFilter]), bound as 0/1 and each one inert when off:
     * `:unread = 0 OR seen = 0` is the whole predicate, so all three off is byte-for-byte the
     * query this was before they existed. [tagLike] is the fourth, the same idea with null for
     * "off": pass [app.gridlink.core.data.db.EmailKeywords.likePattern] of the chosen tag, never a
     * hand-built `%name%`, or the tag "work" also matches a message tagged "homework".
     *
     * 🔴 They filter BEFORE the LIMIT, and that is the entire reason they are in SQL rather than a
     * `.filter {}` on the result. Applied afterwards, "Starred" would search only the newest
     * [limit] messages and find the four starred ones among them, silently answering a narrower
     * question than the chip asks — and the older starred mail it skipped is cached, right there,
     * a row the user has already seen. Here the window is the newest [limit] messages THAT MATCH.
     *
     * [textQuery] matches the cached preview, or any id in [textIds]: the messages the server's
     * body search named, since the body itself is not in this table.
     *
     * ## The order
     * 🔴 [sort] is a [app.gridlink.core.data.settings.SortOrder] name, and it is here for the same
     * reason the filters are: it decides WHICH [limit] rows the window holds, not only how they are
     * arranged. "Oldest first" over the newest rows re-sorted in Kotlin would never reach the oldest.
     * Every order falls back to newest first between equals.
     */
    @Query(
        "SELECT * FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId " +
            "AND (:unread = 0 OR seen = 0) " +
            "AND (:starred = 0 OR flagged = 1) " +
            "AND (:withAttachment = 0 OR hasAttachment = 1) " +
            "AND (:tagLike IS NULL OR keywordsJson LIKE :tagLike) " +
            "AND (:fromQuery IS NULL OR INSTR(LOWER(COALESCE(fromName, '')), :fromQuery) > 0 " +
            "OR INSTR(LOWER(COALESCE(fromEmail, '')), :fromQuery) > 0) " +
            "AND (:toQuery IS NULL OR INSTR(LOWER(COALESCE(recipientsJson, '')), :toQuery) > 0) " +
            "AND (:subjectQuery IS NULL OR INSTR(LOWER(COALESCE(subject, '')), :subjectQuery) > 0) " +
            "AND (:textQuery IS NULL OR INSTR(LOWER(COALESCE(preview, '')), :textQuery) > 0 " +
            "OR id IN (:textIds)) " +
            "AND NOT EXISTS (SELECT 1 FROM snoozed WHERE snoozed.emailId = emails.id " +
            "AND snoozed.accountId = emails.accountId AND snoozed.until > " +
            "(CAST(strftime('%s','now') AS INTEGER) * 1000)) " +
            "ORDER BY CASE WHEN :sort = 'DATE_ASC' THEN sortKey END ASC, " +
            "CASE WHEN :sort = 'SENDER' THEN " +
            "LOWER(COALESCE(NULLIF(TRIM(fromName), ''), fromEmail, '')) END ASC, " +
            "CASE WHEN :sort = 'UNREAD_FIRST' THEN seen END ASC, " +
            "CASE WHEN :sort = 'FLAGGED_FIRST' THEN flagged END DESC, " +
            "sortKey DESC LIMIT :limit",
    )
    fun observeMailboxWindow(
        accountId: String,
        mailboxId: String,
        limit: Int,
        unread: Boolean,
        starred: Boolean,
        withAttachment: Boolean,
        tagLike: String?,
        fromQuery: String? = null,
        toQuery: String? = null,
        subjectQuery: String? = null,
        textQuery: String? = null,
        textIds: List<String> = emptyList(),
        sort: String = "DATE_DESC",
    ): Flow<List<EmailEntity>>

    /**
     * [observeMailboxWindow] with conversation view on: one row per thread instead of one per
     * message, the thread's newest matching message representing it.
     *
     * ## 🔴 [threadCount] is counted WITHOUT the chip filters, and that is the point
     * The representative comes from `g`, which the chips narrow, so the row a lit chip draws is
     * always a message that matches it. The count comes from `c`, which they do not, so it is the
     * number of messages the row unfolds into — see
     * [app.gridlink.core.data.mail.MailRepository.observeThreadEmails], which is where the unfolded
     * rows come from and which is likewise unfiltered. Counting the filtered set instead would put
     * "2" on a row that opens six messages, which is the chip-versus-expansion divergence upstream's
     * conversation query carries three sub-queries to avoid.
     *
     * [threadUnread] is `MIN(seen) = 0` over that same unfiltered in-folder set: the collapsed row
     * is bold when ANY message under it is unread, because reading only the newest of six and
     * watching the row go quiet would hide the five that are still new.
     *
     * ## Scoped to ONE mailbox, unlike the paged conversation query
     * `MailRepository.conversationSql` widens the count to each account's Sent folder so a thread
     * you have replied to counts the reply. This cannot: the window is one mailbox by construction
     * and the rows it unfolds are that mailbox's. The count and the expansion agree with each other,
     * which is the invariant that matters; both simply say "in this folder".
     *
     * 🔴 Grouping is by thread key alone, not by (accountId, thread key) as the unified list must:
     * this query is pinned to a single [accountId] in its WHERE, so there is no second account whose
     * colliding thread id could be folded in. Widen it to more than one account and that changes.
     *
     * [limit] now bounds THREADS rather than messages, which is the honest reading of a window over
     * a list whose rows are threads, and means a mailbox of long conversations reaches further back
     * in this mode than in the flat one.
     */
    @Query(
        "SELECT e.*, c.threadCount AS threadCount, c.threadUnread AS threadUnread FROM emails e " +
            "JOIN (SELECT COALESCE(threadId, id) AS tkey, MAX(sortKey) AS maxKey FROM emails " +
            "WHERE accountId = :accountId AND mailboxId = :mailboxId " +
            "AND (:unread = 0 OR seen = 0) " +
            "AND (:starred = 0 OR flagged = 1) " +
            "AND (:withAttachment = 0 OR hasAttachment = 1) " +
            "AND (:tagLike IS NULL OR keywordsJson LIKE :tagLike) " +
            "AND (:fromQuery IS NULL OR INSTR(LOWER(COALESCE(fromName, '')), :fromQuery) > 0 " +
            "OR INSTR(LOWER(COALESCE(fromEmail, '')), :fromQuery) > 0) " +
            "AND (:toQuery IS NULL OR INSTR(LOWER(COALESCE(recipientsJson, '')), :toQuery) > 0) " +
            "AND (:subjectQuery IS NULL OR INSTR(LOWER(COALESCE(subject, '')), :subjectQuery) > 0) " +
            "AND (:textQuery IS NULL OR INSTR(LOWER(COALESCE(preview, '')), :textQuery) > 0 " +
            "OR id IN (:textIds)) " +
            "AND NOT EXISTS (SELECT 1 FROM snoozed WHERE snoozed.emailId = emails.id " +
            "AND snoozed.accountId = emails.accountId AND snoozed.until > " +
            "(CAST(strftime('%s','now') AS INTEGER) * 1000)) " +
            "GROUP BY tkey) g " +
            "ON COALESCE(e.threadId, e.id) = g.tkey AND e.sortKey = g.maxKey " +
            "JOIN (SELECT COALESCE(threadId, id) AS ckey, COUNT(*) AS threadCount, " +
            "MIN(seen) = 0 AS threadUnread FROM emails " +
            "WHERE accountId = :accountId AND mailboxId = :mailboxId " +
            "AND NOT EXISTS (SELECT 1 FROM snoozed WHERE snoozed.emailId = emails.id " +
            "AND snoozed.accountId = emails.accountId AND snoozed.until > " +
            "(CAST(strftime('%s','now') AS INTEGER) * 1000)) " +
            "GROUP BY ckey) c ON c.ckey = g.tkey " +
            "WHERE e.accountId = :accountId AND e.mailboxId = :mailboxId " +
            "AND (:unread = 0 OR e.seen = 0) " +
            "AND (:starred = 0 OR e.flagged = 1) " +
            "AND (:withAttachment = 0 OR e.hasAttachment = 1) " +
            "AND (:tagLike IS NULL OR e.keywordsJson LIKE :tagLike) " +
            "AND (:fromQuery IS NULL OR INSTR(LOWER(COALESCE(e.fromName, '')), :fromQuery) > 0 " +
            "OR INSTR(LOWER(COALESCE(e.fromEmail, '')), :fromQuery) > 0) " +
            "AND (:toQuery IS NULL OR INSTR(LOWER(COALESCE(e.recipientsJson, '')), :toQuery) > 0) " +
            "AND (:subjectQuery IS NULL OR INSTR(LOWER(COALESCE(e.subject, '')), :subjectQuery) > 0) " +
            "AND (:textQuery IS NULL OR INSTR(LOWER(COALESCE(e.preview, '')), :textQuery) > 0 " +
            "OR e.id IN (:textIds)) " +
            "AND NOT EXISTS (SELECT 1 FROM snoozed WHERE snoozed.emailId = e.id " +
            "AND snoozed.accountId = e.accountId AND snoozed.until > " +
            "(CAST(strftime('%s','now') AS INTEGER) * 1000)) " +
            "GROUP BY g.tkey " +
            "ORDER BY CASE WHEN :sort = 'DATE_ASC' THEN e.sortKey END ASC, " +
            "CASE WHEN :sort = 'SENDER' THEN " +
            "LOWER(COALESCE(NULLIF(TRIM(e.fromName), ''), e.fromEmail, '')) END ASC, " +
            "CASE WHEN :sort = 'UNREAD_FIRST' THEN NOT c.threadUnread END ASC, " +
            "CASE WHEN :sort = 'FLAGGED_FIRST' THEN e.flagged END DESC, " +
            "e.sortKey DESC LIMIT :limit",
    )
    fun observeMailboxThreadWindow(
        accountId: String,
        mailboxId: String,
        limit: Int,
        unread: Boolean,
        starred: Boolean,
        withAttachment: Boolean,
        tagLike: String?,
        fromQuery: String? = null,
        toQuery: String? = null,
        subjectQuery: String? = null,
        textQuery: String? = null,
        textIds: List<String> = emptyList(),
        sort: String = "DATE_DESC",
    ): Flow<List<ThreadWindowRow>>

    /**
     * Per-folder count of unread THREADS (the conversation-mode drawer badge): one row per
     * (accountId, mailboxId) with the number of threads whose in-folder part has an unread
     * member. Mirrors the collapsed list's folder-scoped sub-query `g` in
     * MailRepository.conversationSql exactly — COALESCE(threadId, id) grouped within the
     * folder, HAVING MIN(seen) = 0, same not-snoozed filter — so the badge equals the visible
     * bold conversation rows by construction. Account-scoped like the list (same-server
     * accounts can share mailbox/thread ids). Reactive: Room re-emits on any emails/snoozed
     * change, so the badge is live with no manual nudge.
     */
    // The snooze filters below correlate on accountId too: snoozes are keyed per account
    // (issue #31), so account A snoozing id X must not hide account B's same-id message.
    @Query(
        "SELECT accountId, mailboxId, COUNT(*) AS count FROM (" +
            "SELECT accountId, mailboxId, COALESCE(threadId, id) AS tk FROM emails " +
            "WHERE NOT EXISTS (SELECT 1 FROM snoozed WHERE snoozed.emailId = emails.id " +
            "AND snoozed.accountId = emails.accountId AND snoozed.until > " +
            "(CAST(strftime('%s','now') AS INTEGER) * 1000)) " +
            "GROUP BY accountId, mailboxId, tk HAVING MIN(seen) = 0" +
            ") GROUP BY accountId, mailboxId",
    )
    fun observeThreadUnreadCounts(): Flow<List<MailboxUnread>>

    /**
     * Per-folder count of unread MESSAGES (the flat-mode drawer badge), with the flat list's
     * not-snoozed filter — so the badge equals the visible bold message rows. Reactive, as
     * [observeThreadUnreadCounts].
     */
    @Query(
        "SELECT accountId, mailboxId, COUNT(*) AS count FROM emails " +
            "WHERE seen = 0 AND NOT EXISTS (SELECT 1 FROM snoozed WHERE snoozed.emailId = emails.id " +
            "AND snoozed.accountId = emails.accountId AND snoozed.until > " +
            "(CAST(strftime('%s','now') AS INTEGER) * 1000)) " +
            "GROUP BY accountId, mailboxId",
    )
    fun observeMessageUnreadCounts(): Flow<List<MailboxUnread>>

    /** Cached-message count per account, for the storage usage breakdown. */
    @Query("SELECT accountId, COUNT(*) AS messageCount FROM emails GROUP BY accountId")
    suspend fun countsByAccount(): List<AccountMessageCount>

    @Query("SELECT COUNT(*) FROM emails WHERE accountId = :accountId")
    suspend fun countForAccount(accountId: String): Int

    @Query("DELETE FROM emails")
    suspend fun deleteAll()

    @Query("DELETE FROM emails WHERE accountId = :accountId")
    suspend fun deleteForAccount(accountId: String)

    /**
     * Age (and id) of every cached row in one account's mailbox — the input the retention prune
     * decides on (`MailRepository.pruneRetention` → `retentionEvictions`).
     *
     * There is deliberately NO `DELETE … WHERE sortKey < cutoff` counterpart any more (Codeberg
     * #110): a statement that only knows the cutoff cannot know that the page the server just
     * returned is inside it, and it deleted the freshly-synced folder out from under the list.
     * Reading the ages and deciding in Kotlin keeps that decision in one testable place next to
     * the delta and sweep evictions, and the eviction itself goes through [deleteByIds].
     */
    @Query("SELECT id, sortKey FROM emails WHERE accountId = :accountId AND mailboxId = :mailboxId")
    suspend fun retentionRows(accountId: String, mailboxId: String): List<EmailRetentionRow>

    /**
     * Replace one account's cached contents of a mailbox with a fresh snapshot. [spareIds] are
     * ids protected from pruning even when the fresh page omits them (recently mutated/restored,
     * see [deleteNotInSparing]) — pass the recently-mutated set so a full re-query can't clobber
     * an optimistic Undo before the server catches up.
     */
    @Transaction
    suspend fun replaceMailbox(
        accountId: String,
        mailboxId: String,
        emails: List<EmailEntity>,
        spareIds: List<String> = emptyList(),
    ) {
        upsertAll(emails)
        if (spareIds.isEmpty()) {
            deleteNotIn(accountId, mailboxId, emails.map { it.id })
        } else {
            deleteNotInSparing(accountId, mailboxId, emails.map { it.id }, spareIds)
        }
    }
}

/**
 * Projection for [EmailDao.retentionRows]: one cached row as the retention prune sees it.
 * [sortKey] is epoch millis, and 0 on a message whose date could not be parsed — such rows are
 * undated, not ancient, and the prune never evicts them on age.
 */
data class EmailRetentionRow(
    val id: String,
    val sortKey: Long,
)

/** Projection for [EmailDao.countsByAccount]. */
data class AccountMessageCount(
    val accountId: String,
    val messageCount: Int,
)

/**
 * One collapsed conversation row of [EmailDao.observeMailboxThreadWindow]: the thread's newest
 * matching message [embedded][Embedded], plus the two aggregates the row draws.
 *
 * [threadUnread] is a separate fact from `email.seen` and is the one the row must believe: the
 * representative can be read while an older message under it is not.
 */
data class ThreadWindowRow(
    @Embedded val email: EmailEntity,
    val threadCount: Int,
    val threadUnread: Boolean,
)

/** Per-(account, folder) unread aggregate for the drawer badge (see [EmailDao.observeThreadUnreadCounts]). */
data class MailboxUnread(
    val accountId: String,
    val mailboxId: String,
    val count: Int,
)
