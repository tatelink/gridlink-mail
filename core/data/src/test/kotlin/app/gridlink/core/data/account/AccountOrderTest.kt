package app.gridlink.core.data.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The account order rules (2.1.15): the moves the row menu offers, and how an order that names only
 * the rows Settings shows is laid over the whole stored list.
 */
class AccountOrderTest {

    private fun account(id: String, loginId: String? = null) =
        StoredAccount(id = id, server = "https://mail.example.org", username = "$id@example.org", loginId = loginId)

    private fun List<StoredAccount>.ids() = map { it.id }

    private val abc = listOf("a", "b", "c")

    @Test fun `the top row cannot move up and the bottom row cannot move down`() {
        assertFalse(abc.canMove("a", AccountMove.UP))
        assertFalse(abc.canMove("a", AccountMove.TOP))
        assertTrue(abc.canMove("a", AccountMove.DOWN))
        assertTrue(abc.canMove("a", AccountMove.BOTTOM))
        assertFalse(abc.canMove("c", AccountMove.DOWN))
        assertFalse(abc.canMove("c", AccountMove.BOTTOM))
        AccountMove.entries.forEach { assertTrue(abc.canMove("b", it)) }
    }

    @Test fun `a single account or an unknown id has no moves`() {
        AccountMove.entries.forEach {
            assertFalse(listOf("a").canMove("a", it))
            assertFalse(abc.canMove("zz", it))
        }
    }

    @Test fun `each move puts the row where it says`() {
        assertEquals(listOf("b", "a", "c"), abc.moved("b", AccountMove.UP))
        assertEquals(listOf("a", "c", "b"), abc.moved("b", AccountMove.DOWN))
        assertEquals(listOf("c", "a", "b"), abc.moved("c", AccountMove.TOP))
        assertEquals(listOf("b", "c", "a"), abc.moved("a", AccountMove.BOTTOM))
        assertEquals(abc, abc.moved("a", AccountMove.UP))
    }

    @Test fun `a full order rewrites the list in that order`() {
        val all = listOf(account("a"), account("b"), account("c"))
        assertEquals(listOf("c", "a", "b"), applyAccountOrder(all, listOf("c", "a", "b")).ids())
    }

    @Test fun `shared accounts travel straight after their login`() {
        val all = listOf(account("a"), account("b"), account("a-shared", loginId = "a"))
        assertEquals(listOf("b", "a", "a-shared"), applyAccountOrder(all, listOf("b", "a")).ids())
    }

    @Test fun `an account the order leaves out keeps its slot`() {
        // "p" stands for an imported account still waiting to be signed in: not on the list.
        val all = listOf(account("a"), account("p"), account("b"), account("c"))
        assertEquals(listOf("c", "p", "a", "b"), applyAccountOrder(all, listOf("c", "a", "b")).ids())
    }

    @Test fun `unknown and repeated ids are ignored`() {
        val all = listOf(account("a"), account("b"))
        assertEquals(listOf("b", "a"), applyAccountOrder(all, listOf("zz", "b", "b", "a")).ids())
    }

    @Test fun `fewer than two usable ids changes nothing`() {
        val all = listOf(account("a"), account("b"))
        assertSame(all, applyAccountOrder(all, listOf("b")))
        assertSame(all, applyAccountOrder(all, emptyList()))
    }

    @Test fun `a shared account whose login is gone is its own row`() {
        val all = listOf(account("orphan", loginId = "gone"), account("a"))
        assertEquals(listOf("a", "orphan"), applyAccountOrder(all, listOf("a", "orphan")).ids())
    }
}
