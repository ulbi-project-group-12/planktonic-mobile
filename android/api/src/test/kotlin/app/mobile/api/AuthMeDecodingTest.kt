package app.mobile.api

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AuthMe200Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * Decodes the shared `/auth/me` fixtures (packages/contracts/fixtures, a test resources directory,
 * see api/build.gradle.kts) with the generated model and the generated Serializer, the same JSON
 * configuration the Retrofit converter uses. The contracts package checks the same fixtures
 * against its zod schema, so the three sides cannot drift apart.
 */
class AuthMeDecodingTest {
    private val json = Serializer.kotlinxSerializationJson

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { "missing fixture $name" }
            .use { it.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun decodesASignedInUser() {
        val me = json.decodeFromString<AuthMe200Response>(fixture("auth-me.json"))

        assertEquals(UUID.fromString("0b5c3f4e-8d2a-4f6b-9c1e-7a3d5e9f2b10"), me.id)
        assertEquals("Ada Lovelace", me.name)
        assertEquals("ada@example.com", me.email)
        assertEquals("Europe/Moscow", me.tz)
        assertEquals(AuthMe200Response.Locale.RU, me.locale)
        assertTrue(me.emailVerified)
    }

    @Test
    fun decodesANullLocale() {
        val me = json.decodeFromString<AuthMe200Response>(fixture("auth-me.locale-null.json"))

        assertNull(me.locale)
        assertFalse(me.emailVerified)
    }

    /** An installed app must keep reading the profile after the API adds a field (UL-777). */
    @Test
    fun ignoresAFieldAddedLater() {
        val body = fixture("auth-me.json").trimEnd().removeSuffix("}") + ""","addedLater":{"nested":[1,2]}}"""

        assertEquals("Ada Lovelace", json.decodeFromString<AuthMe200Response>(body).name)
    }
}
