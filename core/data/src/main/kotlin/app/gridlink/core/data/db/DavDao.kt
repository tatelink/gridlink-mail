package app.gridlink.core.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** One cached item's identity and version, for the DAV fallback sync's etag diff. */
data class DavStoredEtag(val href: String, val etag: String?)

@Dao
interface DavCollectionDao {

    @Query("SELECT * FROM dav_collections WHERE accountId = :accountId AND kind = :kind ORDER BY sortOrder, url")
    fun observe(accountId: String, kind: String): Flow<List<DavCollectionEntity>>

    @Query("SELECT * FROM dav_collections WHERE accountId = :accountId AND kind = :kind ORDER BY sortOrder, url")
    suspend fun forKind(accountId: String, kind: String): List<DavCollectionEntity>

    @Upsert
    suspend fun upsertAll(collections: List<DavCollectionEntity>)

    @Query("UPDATE dav_collections SET syncToken = :token WHERE accountId = :accountId AND url = :url")
    suspend fun setSyncToken(accountId: String, url: String, token: String?)

    @Query("DELETE FROM dav_collections WHERE accountId = :accountId AND kind = :kind AND url NOT IN (:keepUrls)")
    suspend fun deleteNotIn(accountId: String, kind: String, keepUrls: List<String>)

    @Query("DELETE FROM dav_collections WHERE accountId = :accountId")
    suspend fun deleteForAccount(accountId: String)

    @Query("SELECT DISTINCT accountId FROM dav_collections")
    suspend fun accountIds(): List<String>

    /**
     * Record the collections discovery just found, WITHOUT touching their sync tokens.
     *
     * 🔴 An @Upsert of a freshly discovered row would write its null token over the stored one and
     * silently turn every later sync into a full resync. The token is therefore updated only by
     * [setSyncToken], from the collection's own REPORT.
     */
    @Transaction
    suspend fun replaceDiscovered(
        accountId: String,
        kind: String,
        discovered: List<DavCollectionEntity>,
    ) {
        val existing = forKind(accountId, kind).associateBy { it.url }
        upsertAll(discovered.map { it.copy(syncToken = existing[it.url]?.syncToken) })
        deleteNotIn(accountId, kind, discovered.map { it.url })
    }
}

@Dao
interface CalendarEventDao {

    /**
     * Every event that could put an occurrence between [fromDay] and [toDay].
     *
     * Repeating events are always returned regardless of when they started: a rule written in 2019
     * can still land on next Tuesday, and there is no way to know from the row alone. Callers
     * expand them and filter afterwards.
     *
     * Cancelled rows are excluded here rather than at expansion time, so the common read never
     * carries them.
     */
    @Transaction
    @Query(
        "SELECT * FROM calendar_events WHERE accountId = :accountId AND cancelled = 0 AND (" +
            "rrule IS NOT NULL OR (startDay <= :toDay AND COALESCE(endDay, startDay) >= :fromDay))",
    )
    fun observeInRange(accountId: String, fromDay: Long, toDay: Long): Flow<List<CalendarEventEntity>>

    /**
     * The [observeInRange] set reduced to identities: which rows it would return, and the etag
     * each was stored with.
     *
     * The full rows are heavy (every one carries its whole source file), and reading thousands
     * of them as one Flow result dies partway on a real account: "Couldn't read row N, col 0
     * from CursorWindow", at a different N each run, with nothing oversized in the table.
     * Identities run to a few hundred bytes a row, so this read stays small, and because the
     * etag is part of each row's identity here, a content edit re-emits just as a membership
     * change does. The rows themselves are loaded with [byHrefs] in bounded slices.
     */
    @Transaction
    @Query(
        "SELECT href, etag FROM calendar_events WHERE accountId = :accountId AND cancelled = 0 AND (" +
            "rrule IS NOT NULL OR (startDay <= :toDay AND COALESCE(endDay, startDay) >= :fromDay))",
    )
    fun observeRangeEtags(accountId: String, fromDay: Long, toDay: Long): Flow<List<DavStoredEtag>>

    /** Full rows for the given hrefs of one account: the slice loader behind [observeRangeEtags]. */
    @Transaction
    @Query("SELECT * FROM calendar_events WHERE accountId = :accountId AND href IN (:hrefs)")
    suspend fun byHrefs(accountId: String, hrefs: List<String>): List<CalendarEventEntity>

    @Query("SELECT * FROM calendar_events WHERE accountId = :accountId AND href = :href")
    suspend fun byHref(accountId: String, href: String): CalendarEventEntity?

    /**
     * Every cached event for an account, cancelled ones included.
     *
     * For the system-calendar mirror, which republishes the whole account each pass and has no
     * window to bound the read with. Cancelled rows are kept here, unlike [observeInRange]: the
     * mirror writes them as `STATUS_CANCELED` so a meeting called off still shows as called off in
     * the system calendar, rather than silently vanishing from it.
     */
    @Transaction
    @Query("SELECT * FROM calendar_events WHERE accountId = :accountId")
    suspend fun allForAccount(accountId: String): List<CalendarEventEntity>

    /** Href and etag of everything cached for one collection, without the bodies. */
    @Query("SELECT href, etag FROM calendar_events WHERE accountId = :accountId AND collectionUrl = :collectionUrl")
    suspend fun etagsForCollection(accountId: String, collectionUrl: String): List<DavStoredEtag>

    /**
     * The row a server event would land on if this account already had it under another protocol.
     *
     * 🔴 The uid is matched together with the recurrence-id, never alone. A repeating event and its
     * rescheduled instances share one uid across several rows, so a uid-only match would hand the
     * master's key to an override and merge the two.
     */
    @Query(
        "SELECT * FROM calendar_events WHERE accountId = :accountId " +
            "AND uid = :uid AND recurrenceId IS :recurrenceId LIMIT 1",
    )
    suspend fun byUid(accountId: String, uid: String, recurrenceId: String?): CalendarEventEntity?

    @Query("SELECT COUNT(*) FROM calendar_events WHERE accountId = :accountId")
    fun observeCount(accountId: String): Flow<Int>

    @Upsert
    suspend fun upsertAll(events: List<CalendarEventEntity>)

    /**
     * Every row one JMAP event produced, master and detached instances alike.
     *
     * The JMAP counterpart of [deleteForFile]. It cannot be an href-prefix delete, because a row
     * that kept a CalDAV href from before the account changed protocol has a key this id does not
     * appear in; see [CalendarEventEntity.remoteId].
     */
    @Query("DELETE FROM calendar_events WHERE accountId = :accountId AND remoteId = :remoteId")
    suspend fun deleteByRemoteId(accountId: String, remoteId: String)

    @Query("DELETE FROM calendar_events WHERE accountId = :accountId AND href IN (:hrefs)")
    suspend fun deleteByHrefs(accountId: String, hrefs: List<String>)

    /**
     * Every row one `.ics` produced: the file itself plus the `href#recurrence-id` rows a repeating
     * event's detached instances get. A LIKE rather than a list because the suffixes came out of the
     * previous version of the file, which is exactly what an edit has just replaced.
     */
    @Query(
        "DELETE FROM calendar_events WHERE accountId = :accountId " +
            "AND (href = :href OR href LIKE :prefix || '%' ESCAPE '\\')",
    )
    suspend fun deleteForFile(accountId: String, href: String, prefix: String)

    /** Clear ONE calendar, for a resync the server told us to start over. */
    @Query("DELETE FROM calendar_events WHERE accountId = :accountId AND collectionUrl = :collectionUrl")
    suspend fun deleteForCollection(accountId: String, collectionUrl: String)

    /** Drop events belonging to calendars that are no longer on the server. */
    @Query("DELETE FROM calendar_events WHERE accountId = :accountId AND collectionUrl NOT IN (:keepUrls)")
    suspend fun deleteNotInCollections(accountId: String, keepUrls: List<String>)

    @Query("DELETE FROM calendar_events WHERE accountId = :accountId")
    suspend fun deleteForAccount(accountId: String)

    @Query("SELECT DISTINCT accountId FROM calendar_events")
    suspend fun accountIds(): List<String>
}

@Dao
interface AddressBookContactDao {

    /**
     * The whole address book, in the order it is displayed.
     *
     * NOCASE on both keys because the sections are letters: `de Vries` and `De Vries` belong under
     * the same D, and a binary sort would file every lowercase surname after every uppercase one.
     *
     * 🔴 `@Transaction` is what keeps this from crashing (support 12-30-2026, Pixel 9: "Couldn't read
     * row 488, col 0 from CursorWindow"). A result bigger than one cursor window is read by running
     * the query again for each further window, and a sync deletes and re-inserts cards between two of
     * those runs, so a row counted by the first can be gone by the next. One transaction is one
     * snapshot for all of them. Any read here that returns many whole rows needs the same.
     */
    @Transaction
    @Query(
        "SELECT * FROM address_book_contacts WHERE accountId = :accountId " +
            "ORDER BY fileAsFamily COLLATE NOCASE, fileAsGiven COLLATE NOCASE, displayName COLLATE NOCASE",
    )
    fun observeAll(accountId: String): Flow<List<AddressBookContactEntity>>

    @Query("SELECT * FROM address_book_contacts WHERE accountId = :accountId AND href = :href")
    suspend fun byHref(accountId: String, href: String): AddressBookContactEntity?

    /** Every cached card for an account, unsorted: the system-contacts mirror's whole input. */
    @Transaction
    @Query("SELECT * FROM address_book_contacts WHERE accountId = :accountId")
    suspend fun allForAccount(accountId: String): List<AddressBookContactEntity>

    /** Href and etag of everything cached for one collection, without the bodies. */
    @Query(
        "SELECT href, etag FROM address_book_contacts " +
            "WHERE accountId = :accountId AND collectionUrl = :collectionUrl",
    )
    suspend fun etagsForCollection(accountId: String, collectionUrl: String): List<DavStoredEtag>

    /**
     * Find a card by its vCard UID — how a contact just written over JMAP is found again after
     * the sync that mirrors it back, since a JMAP write never learns the DAV href it landed at.
     */
    @Query("SELECT * FROM address_book_contacts WHERE accountId = :accountId AND uid = :uid LIMIT 1")
    suspend fun byUid(accountId: String, uid: String): AddressBookContactEntity?

    @Query("SELECT COUNT(*) FROM address_book_contacts WHERE accountId = :accountId")
    fun observeCount(accountId: String): Flow<Int>

    @Upsert
    suspend fun upsertAll(contacts: List<AddressBookContactEntity>)

    @Query("DELETE FROM address_book_contacts WHERE accountId = :accountId AND href IN (:hrefs)")
    suspend fun deleteByHrefs(accountId: String, hrefs: List<String>)

    /** The row one JMAP card produced. See [CalendarEventDao.deleteByRemoteId]. */
    @Query("DELETE FROM address_book_contacts WHERE accountId = :accountId AND remoteId = :remoteId")
    suspend fun deleteByRemoteId(accountId: String, remoteId: String)

    /** Every row one `.vcf` produced. See [CalendarEventDao.deleteForFile]. */
    @Query(
        "DELETE FROM address_book_contacts WHERE accountId = :accountId " +
            "AND (href = :href OR href LIKE :prefix || '%' ESCAPE '\\')",
    )
    suspend fun deleteForFile(accountId: String, href: String, prefix: String)

    @Query("DELETE FROM address_book_contacts WHERE accountId = :accountId AND collectionUrl = :collectionUrl")
    suspend fun deleteForCollection(accountId: String, collectionUrl: String)

    @Query("DELETE FROM address_book_contacts WHERE accountId = :accountId AND collectionUrl NOT IN (:keepUrls)")
    suspend fun deleteNotInCollections(accountId: String, keepUrls: List<String>)

    @Query("DELETE FROM address_book_contacts WHERE accountId = :accountId")
    suspend fun deleteForAccount(accountId: String)

    @Query("SELECT DISTINCT accountId FROM address_book_contacts")
    suspend fun accountIds(): List<String>
}
