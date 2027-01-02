package app.mobile

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.SearchMessages200Response
import app.mobile.search.SearchFilters
import app.mobile.search.SearchFragment
import app.mobile.search.normalizeQuery
import app.mobile.search.searchHitOf
import app.mobile.ui.search.pickedDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

class SearchModelTest {
    private val newYork = ZoneId.of("America/New_York")

    @Test
    fun nulsAreRemovedAndTheEndsTrimmed() {
        assertEquals("ab", normalizeQuery("  a\u0000b \n"))
        assertEquals("", normalizeQuery(" \u0000 "))
    }

    @Test
    fun theQueryIsCutAt200Utf16UnitsWithoutSplittingAnEmoji() {
        assertEquals("a".repeat(200), normalizeQuery("a".repeat(250)))
        // Two units, of which only one would fit.
        assertEquals("a".repeat(199), normalizeQuery("a".repeat(199) + "\uD83D\uDE80 and more"))
        assertEquals("a".repeat(198) + "\uD83D\uDE80", normalizeQuery("a".repeat(198) + "\uD83D\uDE80 and more"))
        // A letter and its accent.
        assertEquals("a".repeat(199), normalizeQuery("a".repeat(199) + "e\u0301"))
    }

    @Test
    fun toIsTheStartOfTheNextLocalDay_alsoOnADaylightSavingDay() {
        // The clock of New York jumps on 2027-03-14: that day has 23 hours.
        val (from, to) = SearchFilters(from = LocalDate.of(2027, 3, 14), to = LocalDate.of(2027, 3, 14)).apiInterval(newYork)
        assertEquals(OffsetDateTime.parse("2027-03-14T00:00-05:00"), from)
        assertEquals(OffsetDateTime.parse("2027-03-15T00:00-04:00"), to)
    }

    @Test
    fun aBackwardsRangeMeansTheSameDays() {
        val first = LocalDate.of(2027, 1, 1)
        val last = LocalDate.of(2027, 1, 5)
        assertEquals(SearchFilters(from = first, to = last).apiInterval(newYork), SearchFilters(from = last, to = first).apiInterval(newYork))
        assertNull(SearchFilters(from = first).apiInterval(newYork).second)
        assertNull(SearchFilters(to = last).apiInterval(newYork).first)
    }

    @Test
    fun anotherProjectCannotKeepTheChannel() {
        val filters = SearchFilters(projectId = "p", channelId = "c", authorId = "a")
        assertEquals(filters, filters.withProject("p"))
        assertEquals(SearchFilters(projectId = "q", authorId = "a"), filters.withProject("q"))
    }

    @Test
    fun theDayOfAPickerIsReadInUtc() {
        assertEquals(LocalDate.of(2027, 1, 2), pickedDay(1_798_848_000_000))
    }

    @Test
    fun markupInAHitStaysVisibleText() {
        val text = "<b>x</b> **y** <script>alert(1)</script>"
        val hit = searchHitOf(searchHit(1, text = text))
        assertEquals(text, hit.highlighted(SpanStyle(fontWeight = FontWeight.Bold)).text)
        assertEquals(0, hit.highlighted(SpanStyle(fontWeight = FontWeight.Bold)).spanStyles.size)
    }

    @Test
    fun onlyTheMatchedWordsAreMarkedAndNamedOnce() {
        val hit = searchHitOf(searchHit(1)).copy(
            fragments = listOf(SearchFragment("Deploy", true), SearchFragment(" and ", false), SearchFragment("deploy", true), SearchFragment(" again", false)),
        )
        val marked = hit.highlighted(SpanStyle(fontWeight = FontWeight.Bold))
        assertEquals("Deploy and deploy again", marked.text)
        assertEquals(listOf(0 to 6, 11 to 17), marked.spanStyles.map { it.start to it.end })
        assertEquals(listOf("Deploy"), hit.matchedWords)
        assertEquals(listOf(SearchFragment("note 1", false)), hit.copy(text = "note 1", fragments = emptyList()).shownFragments)
    }

    @Test
    fun anAnswerOfTheServerDecodes() {
        val id = "0190f5c4-0000-7000-9000-000000000001"
        val answer = Serializer.kotlinxSerializationJson.decodeFromString(
            SearchMessages200Response.serializer(),
            """{"items":[{"id":"$id","seq":"7","channel":{"id":"$id","name":null,"type":"DM","projectKey":null},"author":{"id":"$id","name":"Ada"},
            "createdAt":"2026-12-10T10:00:00.000Z","editedAt":"2026-12-11T10:00:00.000Z","text":"hi","fragments":[{"text":"hi","match":false}]}],
            "nextCursor":null,"approximate":true}""",
        )
        val hit = searchHitOf(answer.items.single())
        assertEquals(7L, hit.seq)
        assertNull(hit.channelName)
        assertEquals(true, hit.isEdited)
        assertNull(hit.threadRootId)
    }
}
