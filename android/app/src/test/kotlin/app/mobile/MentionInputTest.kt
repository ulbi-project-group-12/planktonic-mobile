package app.mobile

import app.mobile.chats.HERE_PICK_ID
import app.mobile.chats.MentionCandidate
import app.mobile.chats.MentionPick
import app.mobile.chats.MentionTrigger
import app.mobile.chats.codeRanges
import app.mobile.chats.decodeMentions
import app.mobile.chats.encodeMentions
import app.mobile.chats.filterMentionCandidates
import app.mobile.chats.findMentionTrigger
import app.mobile.chats.insertMention
import app.mobile.chats.keepPresentPicks
import app.mobile.chats.offsetInBody
import app.mobile.chats.offsetInText
import app.mobile.chats.withMentionLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** The cases of the web's mention-input.test.ts and of MentionInputTests.swift. */
class MentionInputTest {
    private val ivan = "0190a6f2-7c4e-7a10-8b2a-0123456789ab"
    private val ann = "0190a6f2-7c4e-7a10-8b2a-ba9876543210"
    private val annLee = "0190a6f2-7c4e-7a10-8b2a-aaaaaaaaaaaa"
    private val stranger = "0190a6f2-7c4e-7a10-8b2a-bbbbbbbbbbbb"

    private val people = listOf(MentionCandidate(ivan, "Иван Петров"), MentionCandidate(ann, "Ann"), MentionCandidate(annLee, "Ann Lee"))
    private val pickAnn = listOf(MentionPick("Ann", ann))
    private val pickHere = MentionPick(HERE_PICK_ID, HERE_PICK_ID)

    private fun ids(query: String, here: Boolean) = filterMentionCandidates(people, query, here).map { it.userId }

    @Test
    fun theTriggerIsTheAtBeingTyped() {
        assertEquals(MentionTrigger(3, "Iv"), findMentionTrigger("hi @Iv", 6))
        assertEquals(MentionTrigger(0, ""), findMentionTrigger("@", 1))
        assertEquals(MentionTrigger(1, "a"), findMentionTrigger("(@a", 3))
        assertEquals("only the text before the caret", MentionTrigger(3, "Iv"), findMentionTrigger("hi @Iv and more", 6))
        assertEquals(MentionTrigger(0, "a".repeat(40)), findMentionTrigger("@" + "a".repeat(40), 41))
    }

    @Test
    fun noTriggerInAnAddressAfterTheQueryOrInCode() {
        for (text in listOf(
            "", "hi", "ann@example.com", "hi @Iv ", "hi @Iv\n", "`@Iv", "```\n@Iv", "~~~\n@Iv", "text\n\n    @Iv", "- a\n  ```\n  @", "> ```\n> @An", "@" + "a".repeat(41),
        )) assertNull(text, findMentionTrigger(text, text.length))
        assertNull(findMentionTrigger("``\n`@Iv`", 8))
        assertNull("the code ends after the caret", findMentionTrigger("` @Iv`", 5))
    }

    @Test
    fun surrogatePairsBeforeTheCaret() {
        assertEquals(MentionTrigger(6, "Ива"), findMentionTrigger("👩‍💻 @Ива", 10))
        assertEquals("👩‍💻 @Ann " to 11, insertMention("👩‍💻 @Ив", MentionTrigger(6, "Ив"), 9, "Ann"))
        assertEquals("👩‍💻 <@$ann> 👩‍💻", encodeMentions("👩‍💻 @Ann 👩‍💻", pickAnn))
        assertNull("a letter outside the basic plane is a letter", findMentionTrigger("𝒜@An", 5))
        assertEquals("𝒜@Ann", encodeMentions("𝒜@Ann", pickAnn))
    }

    @Test
    fun filteringUsesTheStartOfTheNameOrOfAWord() {
        assertEquals(listOf(ivan), ids("пет", false))
        assertEquals(listOf(ann, annLee), ids("ANN", false))
        assertEquals(emptyList<String>(), ids("van", false))
    }

    @Test
    fun atMostEightWithHereTheLast() {
        val many = (1..10).map { MentionCandidate("u$it", "Ann $it") }
        assertEquals(8, filterMentionCandidates(many, "", false).size)
        val withHere = filterMentionCandidates(many, "", true)
        assertEquals(8, withHere.size)
        assertEquals(HERE_PICK_ID, withHere.last().userId)
        assertEquals(listOf(HERE_PICK_ID), ids("he", true))
        assertEquals(emptyList<String>(), ids("he", false))
        assertEquals(emptyList<String>(), ids("hex", true))
    }

    @Test
    fun twoPeopleWithOneNameStayApart() {
        val twins = withMentionLabels(listOf(MentionCandidate(ann, "Ann"), MentionCandidate(ivan, "Ivan"), MentionCandidate(annLee, "Ann")))
        assertEquals(listOf("Ann (1)", "Ivan", "Ann (2)"), twins.map { it.label })
        val body = "<@$annLee> not <@$ann>"
        val (text, picks) = decodeMentions(body, twins)
        assertEquals("@Ann (2) not @Ann (1)", text)
        assertEquals(body, encodeMentions(text, picks))
    }

    @Test
    fun generatedLabelsSkipTakenNamesAndHere() {
        val labelled = withMentionLabels(
            listOf(MentionCandidate(ann, "Ann"), MentionCandidate(annLee, "Ann"), MentionCandidate(ivan, "Ann (1)"), MentionCandidate(stranger, "here")),
        )
        assertEquals(listOf("Ann (2)", "Ann (3)", "Ann (1)", "here (1)"), labelled.map { it.label })
    }

    @Test
    fun aPickedLabelKeepsItsPersonWhenNamesChange() {
        val labelled = withMentionLabels(listOf(MentionCandidate(ann, "Alice"), MentionCandidate(annLee, "Ann")), pickAnn)
        assertEquals(listOf("Ann", "Ann (1)"), labelled.map { it.label })
    }

    @Test
    fun insertingReplacesTheQueryAndLeavesOneSpace() {
        assertEquals("hi @Иван Петров " to 16, insertMention("hi @Iv", MentionTrigger(3, "Iv"), 6, "Иван Петров"))
        assertEquals("@Ivan next" to 6, insertMention("@I next", MentionTrigger(0, "I"), 2, "Ivan"))
    }

    @Test
    fun aPickIsForgottenWithItsLabel() {
        val picks = pickAnn + MentionPick("Ivan", ivan)
        assertEquals(pickAnn, keepPresentPicks("hi @Ann", picks))
        assertEquals(emptyList<MentionPick>(), keepPresentPicks("hi @Annabel, x@Ann", picks))
        assertEquals("the code may go again", pickAnn, keepPresentPicks("`@Ann`", picks))
    }

    @Test
    fun encodingTakesTheLongestLabelAndWholeWords() {
        val picks = pickAnn + MentionPick("Ann Lee", annLee.uppercase()) + pickHere
        assertEquals("<@$annLee>, <@$ann>, @Annabel, x@Ann, <!here>", encodeMentions("@Ann Lee, @Ann, @Annabel, x@Ann, @here", picks))
        assertEquals("<@$ann> Leeds", encodeMentions("@Ann Leeds", picks))
        assertEquals("<@$ann>", encodeMentions("@A.B (QA)", listOf(MentionPick("A.B (QA)", ann))))
    }

    @Test
    fun aHandTypedNameIsNotAMention() {
        assertEquals("@Ann hi @here", encodeMentions("@Ann hi @here", emptyList()))
        assertEquals("<@$ann> and @Bob", encodeMentions("@Ann and @Bob", pickAnn))
    }

    @Test
    fun aPickInsideCodeIsNotEncoded() {
        for (body in listOf("text\n\n    @Ann\n", "- ```\n  @Ann\n  ```", "~~~\n> ~~~\n@Ann\n~~~", "```\n@Ann")) assertEquals(body, encodeMentions(body, pickAnn))
        for ((text, body) in listOf(
            "`@Ann` @Ann\n```\n@Ann\n```" to "`@Ann` <@$ann>\n```\n@Ann\n```",
            "- item\n  ```\n  @Ann\n  ```\n- @Ann" to "- item\n  ```\n  @Ann\n  ```\n- <@$ann>",
            "\\`x @Ann \\`" to "\\`x <@$ann> \\`",
            "`@Ann\\` @Ann" to "`@Ann\\` <@$ann>",
            "> ~~~\n> @Ann\n> ~~~\n@Ann" to "> ~~~\n> @Ann\n> ~~~\n<@$ann>",
            "> ~~~\n> code\n\n@Ann" to "> ~~~\n> code\n\n<@$ann>",
        )) assertEquals(body, encodeMentions(text, pickAnn))
    }

    @Test
    fun codeIsWhereTheFeedShowsIt() {
        assertEquals(listOf(2 until 5), codeRanges("a `b` c"))
        assertEquals(listOf(2 until 9), codeRanges("a ``b`c`` d"))
        assertEquals(listOf(2 until 11), codeRanges("x\n```\ny\n```\nz"))
        assertEquals(listOf(0 until 8), codeRanges("~~~\nopen"))
        assertEquals(emptyList<IntRange>(), codeRanges("a `b"))
    }

    @Test
    fun aStoredBodyOpensWithTheNamesOfNow() {
        val (text, picks) = decodeMentions("<@$ann>, <!here> and <@$annLee>", people)
        assertEquals("@Ann, @here and @Ann Lee", text)
        assertEquals(setOf(ann, annLee, HERE_PICK_ID), picks.map { it.userId }.toSet())
        assertEquals("hi @Anna K.", decodeMentions("hi <@$ann>", listOf(MentionCandidate(ann, "Anna K."))).first)
    }

    @Test
    fun whatCannotComeBackStaysAToken() {
        for (body in listOf(
            "hi <@$stranger>", "`<@$ann>`", "<@$ann>s", "x<@$ann>", "1<!here>", "<@${ann.uppercase()}>", "@Ann is not <@$ann>", "@here <!here>", "<!here> `<@$ann>`x<!here>",
        )) {
            val (text, picks) = decodeMentions(body, people)
            assertEquals(body, encodeMentions(text, picks))
            assertTrue(body, "<@$ann>" !in body || "<@$ann>" in text)
        }
        assertEquals("`<@$ann>` @Ann", decodeMentions("`<@$ann>` <@$ann>", people).first)
        assertEquals("<@$ann>s and @Иван Петров", decodeMentions("<@$ann>s and <@$ivan>", people).first)
        assertEquals("code after a mention that starts its line", "@here `<@$ann>` @Ann", decodeMentions("<!here> `<@$ann>` <@$ann>", people).first)
        assertEquals("one glued, one free", "<@$ann>s @Ann", decodeMentions("<@$ann>s <@$ann>", people).first)
        assertEquals("the first fits, the second reads on into it", "@Ann <@$annLee>s", decodeMentions("<@$ann> <@$annLee>s", people).first)
        assertEquals("a person called here", "<@$stranger> @here", decodeMentions("<@$stranger> <!here>", people).first)
    }

    @Test
    fun encodeThenDecodeGivesTheBodyBack() {
        val pieces = listOf(
            "<@$ann>", "<@$annLee>", "<@$ivan>", "<!here>", "@Ann", "@here", " Lee", " ", "x", "`", "```\n", "\n", "    ", "👩‍💻", "é",
            "<@", ">", "\\", "\r\n", "(", "<@$stranger>",
        )
        val random = Random(596)
        repeat(2_000) {
            val body = (0..random.nextInt(9)).joinToString("") { pieces[random.nextInt(pieces.size)] }
            val (text, picks) = decodeMentions(body, people)
            assertEquals(body, encodeMentions(text, picks))
        }
    }

    @Test
    fun aPlaceInTheTextIsFoundInTheBodyAndBack() {
        val token = "<@$ann>".length
        val text = "a @Ann b @Ann `@Ann` c"
        fun inBody(offset: Int) = offsetInBody(text, pickAnn, offset)
        fun inText(offset: Int) = offsetInText(text, pickAnn, offset)

        assertEquals(listOf(0, 2, 2 + token, 3 + token), listOf(0, 2, 6, 7).map(::inBody))
        assertEquals("in a name: after it", 2 + token, inBody(4))
        assertEquals("in a token: after its name", 6, inText(5))
        assertEquals("code has no mention", encodeMentions(text, pickAnn).length, inBody(text.length))
        for (offset in text.indices - (3..5) - (10..12)) assertEquals(offset, inText(inBody(offset)))
    }
}
