package app.gridlink.core.data.mail

import app.gridlink.core.data.settings.SortOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * The mail window's order and its subject and text filters, on the SQL the app ships.
 *
 * The one rule both serve: they are applied before the LIMIT. A window of the newest rows, sorted or
 * narrowed afterwards, would leave out exactly the mail the reader asked to see.
 */
class MailWindowSqlTest {
    private lateinit var db: Connection

    @Before fun setUp() {
        Class.forName("org.sqlite.JDBC")
        db = DriverManager.getConnection("jdbc:sqlite::memory:")
        db.createStatement().use { st ->
            st.executeUpdate(
                "CREATE TABLE emails(id TEXT, accountId TEXT, mailboxId TEXT, threadId TEXT, subject TEXT, " +
                    "preview TEXT, fromName TEXT, fromEmail TEXT, seen INTEGER, flagged INTEGER, " +
                    "hasAttachment INTEGER, sortKey INTEGER, recipientsJson TEXT, keywordsJson TEXT, " +
                    "PRIMARY KEY(accountId, id))",
            )
            st.executeUpdate("CREATE TABLE snoozed(emailId TEXT, accountId TEXT, until INTEGER)")
        }
        add("a", at = 1, name = "Zoe", subject = "First", seen = false)
        add("b", at = 2, name = "adam", subject = "Your Invoice", flagged = true)
        add("c", at = 3, name = "", email = "mia@x.y", subject = "Third", preview = "The invoice is attached")
        add("d", at = 4, name = "Zoe", subject = "Fourth")
    }

    @After fun tearDown() = db.close()

    private fun add(
        id: String,
        at: Int,
        name: String,
        subject: String,
        email: String = "$name@x.y",
        preview: String = "",
        seen: Boolean = true,
        flagged: Boolean = false,
        thread: String? = null,
    ) = db.prepareStatement(
        "INSERT INTO emails VALUES(?, 'acc', 'inbox', ?, ?, ?, ?, ?, ?, ?, 0, ?, NULL, NULL)",
    ).use { ps ->
        listOf(id, thread, subject, preview, name, email, if (seen) 1 else 0, if (flagged) 1 else 0, at)
            .forEachIndexed { i, value -> ps.setObject(i + 1, value) }
        ps.executeUpdate()
    }

    private fun window(
        function: String,
        sort: SortOrder = SortOrder.DATE_DESC,
        limit: Int = 50,
        subject: String? = null,
        text: String? = null,
        textIds: List<String> = emptyList(),
    ): List<String> {
        val ids = textIds.joinToString(", ") { "'$it'" }
        val shipped = DaoQuerySource.emailDaoQuery(function).replace("(:textIds)", "($ids)")
        val (sql, order) = DaoQuerySource.bindOrder(shipped)
        val values = mapOf(
            "accountId" to "acc", "mailboxId" to "inbox", "limit" to limit, "unread" to 0, "starred" to 0,
            "withAttachment" to 0, "tagLike" to null, "fromQuery" to null, "toQuery" to null,
            "subjectQuery" to subject, "textQuery" to text, "sort" to sort.name,
        )
        return db.prepareStatement(sql).use { ps ->
            order.forEachIndexed { i, name -> ps.setObject(i + 1, values.getValue(name)) }
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString("id")) } }
        }
    }

    private fun both(expected: List<String>, read: (String) -> List<String>) =
        listOf("observeMailboxWindow", "observeMailboxThreadWindow").forEach { assertEquals(it, expected, read(it)) }

    @Test fun `every order puts its own first and newest first between equals`() {
        both(listOf("d", "c", "b", "a")) { window(it) }
        both(listOf("a", "b", "c", "d")) { window(it, SortOrder.DATE_ASC) }
        both(listOf("b", "c", "d", "a")) { window(it, SortOrder.SENDER) }
        both(listOf("a", "d", "c", "b")) { window(it, SortOrder.UNREAD_FIRST) }
        both(listOf("b", "d", "c", "a")) { window(it, SortOrder.FLAGGED_FIRST) }
    }

    @Test fun `the order decides which rows a full window holds`() {
        both(listOf("a", "b")) { window(it, SortOrder.DATE_ASC, limit = 2) }
        both(listOf("b")) { window(it, SortOrder.FLAGGED_FIRST, limit = 1) }
        both(listOf("a")) { window(it, SortOrder.UNREAD_FIRST, limit = 1) }
    }

    @Test fun `a thread sorts as unread when any message in it is`() {
        add("t1", at = 5, name = "Ann", subject = "Plan", seen = false, thread = "t")
        add("t2", at = 6, name = "Ann", subject = "Re: Plan", thread = "t")
        assertEquals(
            listOf("t2", "a", "d", "c", "b"),
            window("observeMailboxThreadWindow", SortOrder.UNREAD_FIRST),
        )
    }

    @Test fun `the subject filter reads the subject alone, before the limit`() {
        both(listOf("b")) { window(it, limit = 1, subject = "invoice") }
    }

    @Test fun `the text filter takes a preview hit and whatever the server named, and not the subject`() {
        both(listOf("c")) { window(it, text = "invoice") }
        both(listOf("c", "a")) { window(it, text = "invoice", textIds = listOf("a")) }
        both(listOf("a")) { window(it, limit = 1, text = "nowhere", textIds = listOf("a")) }
    }
}
