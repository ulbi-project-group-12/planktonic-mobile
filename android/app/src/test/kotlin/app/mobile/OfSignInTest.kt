package app.mobile

import app.mobile.auth.OfSignIn
import app.mobile.auth.onlyFor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OfSignInTest {
    @Test
    fun aValueIsSeenOnlyDuringItsSignIn() = runTest(UnconfinedTestDispatcher()) {
        var current: Int? = 1
        val all = MutableStateFlow<OfSignIn<String?>?>(null)
        val shown = all.onlyFor { current }
        val seen = mutableListOf<String?>()
        backgroundScope.launch { shown.collect { seen += it } }
        all.value = OfSignIn(1, "a")
        assertEquals("a", shown.value)
        // Nothing new comes, and the value is of somebody else by now.
        current = 2
        assertNull(shown.value)
        assertEquals(listOf<String?>(null), shown.replayCache)
        val late = mutableListOf<String?>()
        backgroundScope.launch { shown.collect { late += it } }
        assertEquals(listOf<String?>(null), late)
        // Two that both show nothing are one.
        all.value = OfSignIn(1, "b")
        all.value = OfSignIn(2, null)
        all.value = OfSignIn(2, "c")
        assertEquals(listOf(null, "a", null, "c"), seen)
        assertEquals(listOf(null, "c"), late)
        current = null
        assertNull(shown.value)
    }
}
