package app.mobile

import app.mobile.profile.AppLanguage
import app.mobile.profile.NameProblem
import app.mobile.profile.acceptedTimeZones
import app.mobile.profile.isAcceptedTimeZone
import app.mobile.profile.languageDisplayName
import app.mobile.profile.profileNameProblem
import app.mobile.profile.trimmedProfileName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The contract's profile rules checked before anything is sent (packages/contracts/src/user.ts). */
class ProfileEditValidationTest {
    @Test
    fun namesFollowTheContractAfterTrimming() {
        assertNull(profileNameProblem("Ada"))
        assertNull(profileNameProblem("ab"))
        assertNull(profileNameProblem("  Ada  "))
        assertEquals("the trimmed name is what would be sent", "Ada", trimmedProfileName("  Ada  "))

        assertEquals(NameProblem.TOO_SHORT, profileNameProblem("a"))
        assertEquals(NameProblem.TOO_SHORT, profileNameProblem(""))
        assertEquals(NameProblem.TOO_SHORT, profileNameProblem("   "))
        assertEquals(NameProblem.TOO_SHORT, profileNameProblem(" a"))
    }

    @Test
    fun theLimitCountsUnicodeScalarsLikeTheWeb() {
        assertNull(profileNameProblem("a".repeat(15)))
        assertEquals(NameProblem.TOO_LONG, profileNameProblem("a".repeat(16)))
        // An astral character is one scalar, as zod counts it: fifteen emoji are fine.
        assertNull(profileNameProblem("\uD83D\uDE00".repeat(15)))
        assertEquals(NameProblem.TOO_LONG, profileNameProblem("\uD83D\uDE00".repeat(16)))
    }

    @Test
    fun theNullCharacterIsRefused() {
        assertEquals(NameProblem.NULL_CHARACTER, profileNameProblem("Ad\u0000a"))
        // A null character alone is too short first; both rules come from the same contract.
        assertEquals(NameProblem.TOO_SHORT, profileNameProblem("\u0000"))
    }

    @Test
    fun timeZonesFollowTheIanaShapeTheApiAccepts() {
        assertTrue(isAcceptedTimeZone("Europe/Berlin"))
        assertTrue(isAcceptedTimeZone("America/Argentina/Buenos_Aires"))
        assertTrue(isAcceptedTimeZone("UTC"))

        // Legacy one-word links, offsets and lowercase spellings stay out (the web's IANA_NAME).
        assertFalse(isAcceptedTimeZone("EST"))
        assertFalse(isAcceptedTimeZone("+05:00"))
        assertFalse(isAcceptedTimeZone("europe/berlin"))
        assertFalse(isAcceptedTimeZone("Europe/Berlin/Extra/Deep"))
    }

    @Test
    fun theCatalogIsFilteredUtcIsPresentAndTheCurrentZoneSurvives() {
        val zones = acceptedTimeZones(arrayOf("Europe/Berlin", "EST", "America/New_York", "GMT"))

        assertEquals(listOf("America/New_York", "Europe/Berlin", "UTC"), zones)
        // A zone the server uses but this device's catalog spells differently stays selectable.
        val withCurrent = acceptedTimeZones(arrayOf("Europe/Kiev"), "Europe/Kyiv")
        assertEquals(listOf("Europe/Kiev", "Europe/Kyiv", "UTC"), withCurrent)
    }

    @Test
    fun anUnknownLanguageGetsThePlatformsLocalizedName() {
        assertEquals("German", languageDisplayName("de", Locale.ENGLISH))
        assertEquals("Deutsch", languageDisplayName("de", Locale.GERMAN))
    }

    @Test
    fun theAppLanguageIsTheFirstSupportedOneOfThePriorityList() {
        assertEquals("ru", AppLanguage.supported(listOf("de", "ru", "en")))
        assertEquals("en", AppLanguage.supported(listOf("en", "ru")))
        assertEquals("en", AppLanguage.supported(listOf("de", "fr")))
        assertEquals("en", AppLanguage.supported(emptyList()))
    }
}
