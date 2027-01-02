package app.mobile

import app.mobile.search.SearchFailure
import app.mobile.search.SearchFilters
import app.mobile.search.SearchRepository.Companion.DEBOUNCE_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

private val WEB = "${idOf("project:WEB")}"
private val GENERAL = "${idOf("general")}"
private val AUTHOR = "${idOf("user:Ada")}"

private fun refused(status: Int, code: String) = httpError(status, """{"code":"$code"}""")

private fun limited(waitMs: Long) = httpError(429, """{"code":"request.rate_limited","retryAfterMs":$waitMs}""")

class SearchRepositoryTest {
    @Test
    fun typingIsSearchedOnceWhenItRests() = searchWorld {
        type("d")
        later(DEBOUNCE_MS - 1)
        type("de")
        later(DEBOUNCE_MS - 1)
        type("deploy ")
        assertEquals(0, server.asked.size)
        later(DEBOUNCE_MS)
        assertEquals(listOf("deploy"), server.asked.map { it.q })
        assertEquals(listOf<Long?>(1, 2), hits())
        type("deploy")
        later(DEBOUNCE_MS)
        assertEquals(1, server.asked.size)
    }

    @Test
    fun theSearchKeySendsAtOnceAndOnlyOnce() = searchWorld {
        server.holds = true
        type("deploy")
        submit("deploy")
        submit("deploy")
        later(DEBOUNCE_MS)
        assertEquals(1, server.asked.size)
        assertEquals("20", server.asked[0].limit)
        assertNull(server.asked[0].cursor)
    }

    @Test
    fun anEmptyQueryDoesNotWipeTheResults() = searchWorld {
        submit("deploy")
        submit("  \u0000 ")
        type("")
        later(DEBOUNCE_MS)
        assertEquals(1, server.asked.size)
        assertEquals("deploy", state.query)
        assertEquals(listOf<Long?>(1, 2), hits())
    }

    @Test
    fun aStaleAnswerNeverReplacesANewerSearch() = searchWorld {
        server.holds = true
        server.answer = { if (it.q == "one") searchPage(1) else searchPage(2) }
        submit("one")
        submit("two")
        answer(1)
        answer(0)
        assertEquals("two", state.query)
        assertEquals(listOf<Long?>(2), hits())
        assertFalse(state.loading)
    }

    @Test
    fun aStaleErrorIsNotShown() = searchWorld {
        server.holds = true
        server.answer = { if (it.q == "one") throw IOException() else searchPage(2) }
        submit("one")
        submit("two")
        answer(0)
        assertNull(state.failure)
        assertTrue(state.loading)
        answer(1)
        assertNull(state.failure)
        assertEquals(listOf<Long?>(2), hits())
    }

    @Test
    fun anAnswerForOtherFiltersIsDropped() = searchWorld {
        server.holds = true
        server.answer = { if (it.authorId == null) searchPage(1) else searchPage(2) }
        submit("deploy")
        apply(SearchFilters(authorId = AUTHOR))
        answer(1)
        answer(0)
        assertEquals(listOf<Long?>(2), hits())
    }

    @Test
    fun anotherWorkspaceHasNothingOfThisOne() = searchWorld {
        server.holds = true
        apply(SearchFilters(authorId = AUTHOR))
        submit("deploy")
        type("release")
        search.openWorkspace("other")
        answer(0)
        later(DEBOUNCE_MS)
        assertEquals("other", state.slug)
        assertEquals("", state.query)
        assertTrue(state.filters.isEmpty)
        assertNull(state.hits)
        assertNull(state.failure)
        assertFalse(state.loading)
        assertEquals(1, server.asked.size)
    }

    @Test
    fun nothingIsSentOrShownAfterSignOut() = searchWorld {
        server.holds = true
        submit("deploy")
        type("release")
        signOut()
        answer(0)
        later(DEBOUNCE_MS)
        signIn("somebody")
        search.retry()
        search.loadMore()
        now()
        assertEquals(1, server.asked.size)
        assertEquals("", state.query)
        assertNull(state.hits)
        assertNull(state.slug)
    }

    @Test
    fun theFiltersGoWithTheRequest() = searchWorld {
        val filters = SearchFilters(WEB, GENERAL, AUTHOR, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3))
        apply(filters)
        assertEquals(0, server.asked.size)
        submit("deploy")
        val sent = server.asked.single()
        assertEquals(WEB, "${sent.projectId}")
        assertEquals(listOf(GENERAL), sent.channelIds?.map { "$it" })
        assertEquals(AUTHOR, "${sent.authorId}")
        val zone = ZoneId.systemDefault()
        assertEquals(LocalDate.of(2026, 12, 1).atStartOfDay(zone).toOffsetDateTime(), sent.from)
        assertEquals(LocalDate.of(2026, 12, 4).atStartOfDay(zone).toOffsetDateTime(), sent.to)
        apply(filters)
        assertEquals(1, server.asked.size)
        apply(SearchFilters())
        assertEquals(2, server.asked.size)
        assertNull(server.asked[1].projectId)
    }

    @Test
    fun aHitAlreadyShownIsNotAddedTwice() = searchWorld {
        server.answer = { if (it.cursor == null) searchPage(1, 2, next = "c1", approximate = true) else searchPage(2, 3) }
        submit("deploy")
        assertTrue(state.hasMore)
        assertTrue(state.approximate)
        server.holds = true
        search.loadMore()
        search.loadMore()
        now()
        assertEquals(2, server.asked.size)
        assertEquals("c1", server.asked[1].cursor)
        answer(1)
        assertEquals(listOf<Long?>(1, 2, 3), hits())
        assertFalse(state.hasMore)
        assertTrue(state.approximate)
        assertFalse(state.loadingMore)
    }

    @Test
    fun aFailedPageKeepsTheHitsAndTheButton() = searchWorld {
        server.answer = { if (it.cursor == null) searchPage(1, next = "c1") else throw IOException() }
        submit("deploy")
        search.loadMore()
        now()
        assertEquals(listOf<Long?>(1), hits())
        assertEquals(SearchFailure.OFFLINE, state.moreFailure)
        assertTrue(state.hasMore)
        assertNull(state.failure)
        server.answer = { searchPage(2) }
        search.loadMore()
        now()
        assertEquals(listOf<Long?>(1, 2), hits())
        assertNull(state.moreFailure)
    }

    @Test
    fun aLimitSaysTheWaitAndNothingIsSentUntilItEnds() = searchWorld {
        fail(limited(4_500))
        submit("deploy")
        assertEquals(SearchFailure.RATE_LIMITED, state.failure)
        assertEquals(5L, state.waitSeconds)
        server.answer = { searchPage(1) }
        search.retry()
        submit("release")
        type("rollback")
        later(DEBOUNCE_MS)
        apply(SearchFilters(authorId = AUTHOR))
        connect()
        assertEquals(1, server.asked.size)
        assertEquals("rollback", state.query)
        assertEquals(SearchFailure.RATE_LIMITED, state.failure)
        later(4_500)
        assertNull(state.waitSeconds)
        // Nothing repeats by itself.
        assertEquals(1, server.asked.size)
        search.retry()
        now()
        assertEquals(2, server.asked.size)
        assertEquals("rollback", server.asked[1].q)
        assertEquals(listOf<Long?>(1), hits())
    }

    @Test
    fun aLimitedPageWaitsToo() = searchWorld {
        server.answer = { if (it.cursor == null) searchPage(1, next = "c1") else throw limited(3_000) }
        submit("deploy")
        search.loadMore()
        now()
        assertEquals(SearchFailure.RATE_LIMITED, state.moreFailure)
        assertEquals(listOf<Long?>(1), hits())
        search.loadMore()
        now()
        assertEquals(2, server.asked.size)
        later(3_000)
        search.loadMore()
        now()
        assertEquals(3, server.asked.size)
    }

    @Test
    fun aSearchThatRanOutOfTimeSaysSo() = searchWorld {
        fail(refused(422, "search.timeout"))
        submit("deploy")
        assertEquals(SearchFailure.TIMEOUT, state.failure)
        assertFalse(state.loading)
    }

    @Test
    fun aHitWithoutAPositionStaysInThePage() = searchWorld {
        server.answer = { searchPage(1).let { page -> page.copy(items = page.items + searchHit(2, seq = "")) } }
        submit("deploy")
        assertEquals(listOf(1L, null), hits())
    }

    @Test
    fun hitsOfALostChannelGo_andAnOlderAnswerDoesNotBringThemBack() = searchWorld {
        server.answer = { searchPage(1).let { page -> page.copy(items = page.items + searchHit(2, channel = "random")) } }
        submit("deploy")
        server.holds = true
        submit("release")
        remove("random")
        answer(1)
        assertEquals(listOf<Long?>(1), hits())
        server.holds = false
        submit("again")
        assertEquals(listOf<Long?>(1), hits())
    }

    @Test
    fun aChannelThatAListNoLongerHasTakesItsHits() = searchWorld {
        server.answer = { searchPage(1).let { page -> page.copy(items = page.items + searchHit(2, channel = "random")) } }
        submit("deploy")
        assertEquals(listOf<Long?>(1, 2), hits())
        listed = listOf("general")
        list()
        assertEquals(listOf<Long?>(1), hits())
    }

    @Test
    fun aFilterThatLostItsChannelIsDroppedAndTheSearchRunsAgain() = searchWorld {
        apply(SearchFilters(projectId = WEB, channelId = "${idOf("random")}"))
        submit("deploy")
        remove("random")
        assertEquals(SearchFilters(projectId = WEB), state.filters)
        assertEquals(2, server.asked.size)
        assertNull(server.asked[1].channelIds)
        // A draft of the sheet that still has it does not bring it back.
        apply(SearchFilters(projectId = WEB, channelId = "${idOf("random")}"))
        assertEquals(2, server.asked.size)
        assertNull(state.filters.channelId)
    }

    @Test
    fun aFilterThatLostItsProjectIsDropped() = searchWorld {
        search.offer(setOf(WEB))
        apply(SearchFilters(projectId = WEB, authorId = AUTHOR))
        submit("deploy")
        search.offer(null)
        now()
        assertEquals(1, server.asked.size)
        search.offer(emptySet())
        now()
        assertEquals(SearchFilters(authorId = AUTHOR), state.filters)
        assertEquals(2, server.asked.size)
        assertNull(server.asked[1].projectId)
    }

    @Test
    fun aRefusedWorkspaceShowsNothingAndClosesForEverybody() = searchWorld {
        submit("deploy")
        fail(refused(404, "workspace.not_found"))
        submit("release")
        assertTrue(closed.isRefusedWorkspace("team"))
        assertNull(state.hits)
        assertEquals(SearchFailure.WORKSPACE_GONE, state.failure)
        assertEquals("release", state.query)
        submit("third")
        assertEquals(2, server.asked.size)
        assertEquals(SearchFailure.WORKSPACE_GONE, state.failure)
        // The list of its chats opens it, and it is searched once.
        server.answer = { searchPage(5) }
        search.retry()
        now()
        assertFalse(closed.isRefusedWorkspace("team"))
        assertEquals(3, server.asked.size)
        assertEquals("third", server.asked[2].q)
        assertEquals(listOf<Long?>(5), hits())
    }

    @Test
    fun whatWasAskedBeforeARefusalIsNotShown() = searchWorld {
        server.holds = true
        submit("deploy")
        tasks.closeWorkspaceInWrite("team", this)
        answer(0)
        assertNull(state.hits)
        assertEquals(SearchFailure.WORKSPACE_GONE, state.failure)
    }

    @Test
    fun anotherRefusalClosesNoWorkspace() = searchWorld {
        for (error in listOf(bareError(404), bareError(403), refused(404, "project.not_found"), refused(403, "access.forbidden"))) {
            fail(error)
            submit("deploy $error ${server.asked.size}")
            assertFalse(closed.isRefusedWorkspace("team"))
            assertEquals(SearchFailure.FAILED, state.failure)
        }
    }

    @Test
    fun afterAConnectTheHitsStayTwoSecondsAtMost() = searchWorld {
        apply(SearchFilters(authorId = AUTHOR))
        server.answer = { searchPage(1, next = "c1") }
        submit("deploy")
        server.holds = true
        connect()
        assertEquals(2, server.asked.size)
        assertEquals(listOf<Long?>(1), hits())
        search.loadMore()
        now()
        assertEquals(2, server.asked.size)
        later(1_999)
        assertEquals(listOf<Long?>(1), hits())
        later(1)
        assertNull(state.hits)
        assertTrue(state.loading)
        assertEquals("deploy", state.query)
        assertEquals(SearchFilters(authorId = AUTHOR), state.filters)
        answer(1)
        assertEquals(listOf<Long?>(1), hits())
    }

    @Test
    fun aRereadThatArrivesInTimeSwapsTheHits() = searchWorld {
        submit("deploy")
        server.answer = { searchPage(3) }
        connect()
        assertEquals(listOf<Long?>(3), hits())
        later(5_000)
        assertEquals(listOf<Long?>(3), hits())
    }

    @Test
    fun aFailedRereadTakesTheHitsAtOnce() = searchWorld {
        submit("deploy")
        fail(IOException())
        connect()
        assertNull(state.hits)
        assertEquals(SearchFailure.OFFLINE, state.failure)
        assertEquals("deploy", state.query)
    }

    @Test
    fun whatWasOutAtAConnectIsNotShown() = searchWorld {
        server.holds = true
        server.answer = { searchPage(server.asked.size) }
        submit("deploy")
        connect()
        answer(0)
        assertNull(state.hits)
        answer(1)
        assertEquals(listOf<Long?>(2), hits())
    }

    @Test
    fun aScreenThatNobodySeesIsReadWhenItIsShown() = searchWorld {
        submit("deploy")
        search.hide()
        connect()
        assertNull(state.hits)
        assertEquals(1, server.asked.size)
        search.show()
        now()
        assertEquals(2, server.asked.size)
        assertEquals(listOf<Long?>(1, 2), hits())
        search.hide()
        search.show()
        now()
        assertEquals(2, server.asked.size)
    }

    @Test
    fun theFiltersWaitForARefusedWorkspace() = searchWorld {
        val filters = SearchFilters(projectId = WEB, channelId = GENERAL)
        apply(filters)
        submit("deploy")
        tasks.closeWorkspaceInWrite("team", this)
        assertEquals(filters, state.filters)
        search.retry()
        now()
        assertEquals(filters, state.filters)
        assertEquals(GENERAL, server.asked.last().channelIds?.single().toString())
        assertEquals(listOf<Long?>(1, 2), hits())
    }

    @Test
    fun theWaitOfALimitIsTheReadersInEveryWorkspace() = searchWorld {
        fail(limited(3_000))
        submit("deploy")
        search.openWorkspace("other")
        server.answer = { searchPage(1) }
        submit("deploy")
        assertEquals(1, server.asked.size)
        assertEquals(SearchFailure.RATE_LIMITED, state.failure)
        later(3_000)
        submit("release")
        assertEquals(2, server.asked.size)
    }

    @Test
    fun hitsGoAfterTwoSecondsAlsoWhenTheRereadMayNotLeave() = searchWorld {
        server.answer = { if (it.cursor == null) searchPage(1, next = "c1") else throw limited(9_000) }
        submit("deploy")
        search.loadMore()
        now()
        connect()
        assertEquals(2, server.asked.size)
        assertEquals(listOf<Long?>(1), hits())
        later(2_000)
        assertNull(state.hits)
        assertEquals(SearchFailure.RATE_LIMITED, state.failure)
        assertEquals("deploy", state.query)
    }

    @Test
    fun hitsGoWhenAnotherRequestHearsThatTheWorkspaceIsRefused() = searchWorld {
        submit("deploy")
        tasks.closeWorkspaceInWrite("team", this)
        assertNull(state.hits)
        assertEquals(SearchFailure.WORKSPACE_GONE, state.failure)
        assertEquals("deploy", state.query)
    }

    /** A server with [count] hits, which pages them as it is asked. */
    private fun SearchWorld.paged(count: Int = 100) {
        server.answer = { asked ->
            val start = asked.cursor?.toInt() ?: 0
            val end = minOf(start + asked.limit!!.toInt(), count)
            searchPage(*IntArray(end - start) { start + it + 1 }, next = if (end < count) "$end" else null)
        }
    }

    private fun SearchWorld.limits() = server.asked.map { it.limit to it.cursor }

    private fun SearchWorld.more() {
        search.loadMore()
        now()
    }

    private fun shownUpTo(n: Long): List<Long?> = (1L..n).toList()

    @Test
    fun aRereadTakesAsManyPagesAsWereLoaded() = searchWorld {
        paged()
        submit("deploy")
        repeat(3) { more() }
        server.asked.clear()
        server.holds = true
        connect()
        answer(0)
        // Nothing of it shows before all of it is in.
        assertEquals(shownUpTo(80), hits())
        answer(1)
        assertEquals(listOf("50" to null, "30" to "50"), limits())
        assertEquals(shownUpTo(80), hits())
        assertTrue(state.hasMore)
        server.holds = false
        more()
        assertEquals("80", server.asked.last().cursor)
        assertEquals(shownUpTo(100), hits())
    }

    @Test
    fun theNumberOfPagesOutlivesTheTimerAndASecondConnect() = searchWorld {
        paged()
        submit("deploy")
        more()
        server.holds = true
        connect()
        later(2_000)
        assertNull(state.hits)
        server.asked.clear()
        server.holds = false
        connect()
        assertEquals(listOf("40" to null), limits())
        assertEquals(shownUpTo(40), hits())
    }

    @Test
    fun aPageThatWasAskedForCountsAtAConnect() = searchWorld {
        paged()
        submit("deploy")
        server.holds = true
        more()
        connect()
        assertEquals("40", server.asked.last().limit)
        answer(2)
        assertEquals(shownUpTo(40), hits())
    }

    @Test
    fun anotherSearchStartsWithOnePage() = searchWorld {
        paged()
        submit("deploy")
        more()
        submit("release")
        assertEquals("20", server.asked.last().limit)
        more()
        apply(SearchFilters(authorId = AUTHOR))
        assertEquals("20", server.asked.last().limit)
    }

    @Test
    fun aPageThatIsOutGoesWithTheOldHits() = searchWorld {
        server.answer = { if (it.cursor == null) searchPage(1, next = "c1") else throw limited(1_000) }
        submit("deploy")
        more()
        connect()
        later(1_000)
        server.answer = { searchPage(2) }
        server.holds = true
        more()
        assertTrue(state.loadingMore)
        later(1_000)
        assertNull(state.hits)
        assertFalse(state.loadingMore)
        answer(server.asked.lastIndex)
        assertNull(state.hits)
    }

    @Test
    fun theSearchKeyDuringAWaitKeepsTheHitsOfThatQuery() = searchWorld {
        server.answer = { if (it.cursor == null) searchPage(1, next = "c1") else throw limited(9_000) }
        submit("deploy")
        more()
        submit("deploy")
        assertEquals(listOf<Long?>(1), hits())
        assertEquals(2, server.asked.size)
        // Another query has no hits of its own to show.
        submit("release")
        assertNull(state.hits)
        assertEquals(SearchFailure.RATE_LIMITED, state.failure)
    }

    @Test
    fun aRequestThatHasNotLeftYetDoesNotLeaveInAnotherSignIn() = searchWorld {
        search.submit("deploy")
        // A new sign-in that no hook told of: the request is still to be sent.
        tokens.signIns.change {
            tokens.save(null)
            tokens.save(app.mobile.auth.Tokens("b", "b"))
        }
        now()
        assertEquals(0, server.asked.size)
    }
}
