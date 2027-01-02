package app.mobile

import app.mobile.search.SearchFilters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** With real threads: an answer that is being applied can no longer be cancelled, only recognised. */
class SearchRaceTest {
    private fun until(condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue("It did not happen", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    /** [meets] runs while the answer to the first search, held back till then, waits for the repository's lock. */
    private fun whileTheFirstAnswerWaits(answer: (SearchWorld) -> Unit, meets: (SearchWorld) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val world = SearchWorld(TestScope(), scope)
            answer(world)
            world.server.holds = true
            world.search.openWorkspace("team")
            world.search.submit("deploy")
            until { world.server.asked.size == 1 }
            var isArmed = false
            // Runs on the thread that sets the state, while it holds the repository's lock.
            scope.launch(Dispatchers.Unconfined) {
                world.search.state.collect {
                    if (!isArmed) return@collect
                    isArmed = false
                    world.server.asked[0].gate.complete(Unit)
                    // The answer arrives and waits for the lock.
                    Thread.sleep(500)
                }
            }
            isArmed = true
            world.search.applyFilters(SearchFilters(authorId = "${idOf("user:Ada")}"))
            until { world.server.asked.size == 2 }
            Thread.sleep(200)
            meets(world)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun anAnswerThatWaitsToBeAppliedWhileTheFiltersChangeIsDropped() = whileTheFirstAnswerWaits({}) { world ->
        assertNull(world.search.state.value.hits)
        assertTrue(world.search.state.value.loading)
    }

    @Test
    fun aLimitThatItBringsStillHoldsTheNextSearch() = whileTheFirstAnswerWaits({ it.fail(httpError(429, """{"code":"request.rate_limited","retryAfterMs":60000}""")) }) { world ->
        // Of the first search nothing shows, but the limit is the reader's.
        assertNull(world.search.state.value.failure)
        assertEquals(60L, world.search.state.value.waitSeconds)
    }
}
