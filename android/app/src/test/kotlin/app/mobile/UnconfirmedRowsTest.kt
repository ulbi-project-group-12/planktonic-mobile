package app.mobile

import app.mobile.realtime.ListTrust
import app.mobile.realtime.UnconfirmedLists
import app.mobile.realtime.UnconfirmedRows
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rule for what shows after a connect (UL-1122), by itself. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnconfirmedRowsTest {
    private val went = mutableListOf<Boolean>()
    private val rows = UnconfirmedRows { isDue -> went += isDue() }

    private fun TestScope.after(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    @Test
    fun `rows on screen have their time and the others go at once`() = runTest {
        assertFalse(rows.connected(backgroundScope, hasRows = false, isShown = true))
        assertFalse(rows.isInDoubt)
        assertTrue(rows.connected(backgroundScope, hasRows = true, isShown = false))
        assertFalse(rows.isInDoubt)
        assertFalse(rows.connected(backgroundScope, hasRows = true, isShown = true))
        after(1_999)
        assertEquals(emptyList<Boolean>(), went)
        after(1)
        assertEquals(listOf(true), went)
        assertFalse(rows.isInDoubt)
    }

    @Test
    fun `the next connect does not begin the time anew`() = runTest {
        rows.connected(backgroundScope, hasRows = true, isShown = true)
        after(1_500)
        rows.connected(backgroundScope, hasRows = true, isShown = true)
        after(500)
        assertEquals(listOf(true), went)
        after(5_000)
        assertEquals(1, went.size)
    }

    @Test
    fun `a good read ends it and a failed one takes the rows`() = runTest {
        rows.connected(backgroundScope, hasRows = true, isShown = true)
        rows.settle()
        assertFalse("a later failure of a live list", rows.failed(isLive = true))
        assertTrue("without a connection", rows.failed(isLive = false))
        rows.connected(backgroundScope, hasRows = true, isShown = true)
        assertTrue(rows.failed(isLive = true))
        after(5_000)
        assertEquals(emptyList<Boolean>(), went)
    }

    private val lists = UnconfirmedLists()
    private val trust get() = listOf("team", "other").map(lists::now)

    @Test
    fun `only the workspace on screen has the time`() = runTest {
        assertEquals("stored lists show before the first connect", listOf(ListTrust.SHOWN, ListTrust.SHOWN), trust)
        lists.connected(backgroundScope, "team", asked = 4)
        assertEquals(listOf(ListTrust.SHOWN, ListTrust.AWAITED), trust)
        after(2_000)
        assertEquals(listOf(ListTrust.AWAITED, ListTrust.AWAITED), trust)
        lists.answered("team", 4)
        assertEquals("asked for before the connect", ListTrust.AWAITED, trust[0])
        lists.failed("team", 4)
        assertEquals("that one's failure is no news either", ListTrust.AWAITED, trust[0])
        lists.failed("team", 5)
        assertEquals(ListTrust.FAILED, trust[0])
        lists.answered("team", 6)
        assertEquals(ListTrust.SHOWN, trust[0])
        lists.failed("team", 7)
        assertEquals("good since the connect", ListTrust.SHOWN, trust[0])
    }

    @Test
    fun `connects share the time, a good list begins a new one, and a hidden list waits for its read`() = runTest {
        lists.connected(backgroundScope, "team", asked = 1)
        after(1_500)
        lists.connected(backgroundScope, "team", asked = 2)
        after(499)
        assertEquals(ListTrust.SHOWN, trust[0])
        after(1)
        assertEquals(ListTrust.AWAITED, trust[0])
        lists.connected(backgroundScope, "team", asked = 3)
        assertEquals("what is hidden gets no time", ListTrust.AWAITED, trust[0])
        lists.answered("team", 4)
        lists.connected(backgroundScope, "team", asked = 4)
        after(1_999)
        assertEquals(ListTrust.SHOWN, trust[0])
        lists.clear()
        after(5_000)
        assertEquals(listOf(ListTrust.SHOWN, ListTrust.SHOWN), trust)
    }

    @Test
    fun `a workspace that is known later has what is left of the time`() = runTest {
        lists.connected(backgroundScope, null, asked = 1)
        assertEquals("nobody knows yet which one is on screen", listOf(ListTrust.SHOWN, ListTrust.SHOWN), trust)
        after(1_500)
        lists.opened("team")
        assertEquals(listOf(ListTrust.SHOWN, ListTrust.AWAITED), trust)
        lists.opened("other")
        assertEquals("said once", listOf(ListTrust.SHOWN, ListTrust.AWAITED), trust)
        after(499)
        assertEquals(ListTrust.SHOWN, trust[0])
        after(1)
        assertEquals(ListTrust.AWAITED, trust[0])
        // What is hidden at a connect stays so, known or not.
        lists.connected(backgroundScope, null, asked = 2)
        assertEquals(ListTrust.AWAITED, trust[0])
        lists.opened("team")
        assertEquals(ListTrust.AWAITED, trust[0])
    }

    @Test
    fun `the time of an unknown workspace goes on over the next connects`() = runTest {
        for (next in listOf(null, "team")) {
            lists.clear()
            lists.connected(backgroundScope, null, asked = 1)
            after(1_500)
            lists.connected(backgroundScope, next, asked = 2)
            after(499)
            assertEquals(ListTrust.SHOWN, trust[0])
            after(1)
            assertEquals("$next", listOf(ListTrust.AWAITED, ListTrust.AWAITED), trust)
        }
        // One that the connect before had begun goes on too.
        lists.clear()
        lists.connected(backgroundScope, "team", asked = 1)
        after(1_500)
        lists.connected(backgroundScope, null, asked = 2)
        after(500)
        assertEquals(ListTrust.AWAITED, trust[0])
    }

    @Test
    fun `a read that fails before the workspace is known hides its list alone`() = runTest {
        lists.connected(backgroundScope, null, asked = 1)
        lists.failed("team", 2)
        assertEquals(listOf(ListTrust.FAILED, ListTrust.SHOWN), trust)
        lists.opened("team")
        assertEquals(ListTrust.FAILED, trust[0])
    }

    @Test
    fun `a failure in the time of a connect hides the list at once`() = runTest {
        lists.connected(backgroundScope, "team", asked = 1)
        lists.failed("team", 2)
        assertEquals(ListTrust.FAILED, trust[0])
        lists.connected(backgroundScope, null, asked = 2)
        assertEquals(listOf(ListTrust.AWAITED, ListTrust.AWAITED), trust)
    }
}
