package app.mobile

import app.mobile.tasks.TaskAccess
import app.mobile.tasks.TaskFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What went out before a refusal was heard opens nothing, whichever was asked first (UL-1095). */
class TaskAccessOrderTest {
    private var moment = 0L
    private val access = TaskAccess { ++moment }

    @Test
    fun aListAskedForBeforeTheRefusalWasHeardDoesNotOpen() {
        val refusal = ++moment
        val list = ++moment
        access.refuse("WEB", TaskFailure.FORBIDDEN, refusal)
        assertFalse(access.admit("WEB", list))
        assertEquals(TaskFailure.FORBIDDEN, access.block("WEB"))
        assertTrue(access.admit("WEB", ++moment))
    }

    @Test
    fun norDoesOneAskedForBetweenTwoRefusals() {
        val second = ++moment
        access.refuseWorkspace(++moment)
        val list = ++moment
        access.refuseWorkspace(second)
        assertFalse(access.admitWorkspace(list))
        assertTrue(access.isRefused)
        assertTrue(access.admitWorkspace(++moment))
    }
}
