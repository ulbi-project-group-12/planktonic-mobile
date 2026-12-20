package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.api.models.UsersUpdateMeRequest
import app.mobile.auth.ApiIssue
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.Session
import app.mobile.auth.TokenResponse
import app.mobile.auth.Tokens
import app.mobile.auth.User
import app.mobile.di.apiJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Saving the profile (UL-713): the fields, the server answers, and who wins when they overlap. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileUpdateTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val meApi = FakeMeApi { me(verified = true) }
    private val usersApi = FakeUsersApi()
    private val appLanguage = FakeAppLanguage()
    private val repository = AuthRepository(
        store, users, FakeLoginApi { TokenResponse(accessToken = "a1", refreshToken = "r1") }, FakeRegisterApi(), SessionApi(meApi),
        FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
        SessionApi(usersApi), appLanguage, emptySet(), store.signIns,
    )

    private suspend fun signIn() {
        assertEquals(AuthResult.Success, repository.signIn("ada@example.com", "pw"))
    }

    @Test
    fun savingEachFieldPatchesItAndStoresTheAnswer() = runTest {
        signIn()
        usersApi.answer = { me(verified = true).copy(name = it.name ?: "Ada", tz = it.tz ?: "UTC", locale = it.locale?.value) }

        assertEquals(AuthResult.Success, repository.updateProfile(name = "Grace"))
        assertEquals("Grace", usersApi.sent.single().name)
        assertEquals("Grace", users.user.value?.name)

        assertEquals(AuthResult.Success, repository.updateProfile(timeZone = "Europe/Berlin"))
        assertEquals("Europe/Berlin", usersApi.sent.last().tz)
        assertEquals("Europe/Berlin", users.user.value?.timeZone)

        assertEquals(AuthResult.Success, repository.updateProfile(locale = "ru"))
        assertEquals(UsersUpdateMeRequest.Locale.RU, usersApi.sent.last().locale)
        assertEquals("ru", users.user.value?.locale)
    }

    @Test
    fun aSavedLanguageBecomesTheAppLanguage() = runTest {
        signIn()
        usersApi.answer = { me(verified = true).copy(locale = it.locale?.value) }

        assertEquals(AuthResult.Success, repository.updateProfile(locale = "ru"))

        assertEquals(listOf("ru"), appLanguage.applied)
        assertEquals("ru", appLanguage.lastSynced())
    }

    @Test
    fun anUnknownLanguageIsKeptLocallyAndNeverSentBack() = runTest {
        meApi.answer = { me(verified = true).copy(locale = "de") }
        signIn()

        // The user edits the name without touching the language: the PATCH omits the locale.
        usersApi.answer = { me(verified = true).copy(name = it.name ?: "Ada", locale = "de") }
        assertEquals(AuthResult.Success, repository.updateProfile(name = "Grace", locale = "de"))

        assertNull("an unknown language is omitted, never rewritten", usersApi.sent.single().locale)
        assertEquals("de", users.user.value?.locale)
    }

    @Test
    fun serverFieldErrorsKeepTheirPathCodeAndLimits() = runTest {
        signIn()
        usersApi.answer = {
            throw httpError(
                400,
                """{"statusCode":400,"code":"validation.failed","message":"Validation failed","issues":[{"path":"name","code":"validation.too_short","params":{"minimum":2},"message":"Too short"},{"path":"tz","code":"user.time_zone_invalid","message":"Expected an IANA time zone"}]}""",
            )
        }

        val result = repository.updateProfile(name = "A", timeZone = "europe/berlin")

        assertEquals(
            AuthResult.Invalid(
                "validation.too_short",
                listOf(
                    ApiIssue("name", "validation.too_short", minimum = 2),
                    ApiIssue("tz", "user.time_zone_invalid"),
                ),
            ),
            result,
        )
        assertEquals("a failed save changes nothing locally", "Ada", users.user.value?.name)
    }

    @Test
    fun anOlderLoadDoesNotUndoANewerSave() = runTest {
        signIn()
        val gate = CompletableDeferred<Unit>()
        meApi.answer = {
            gate.await()
            me(verified = true)
        }
        val load = async { repository.refreshProfile() }
        runCurrent()
        usersApi.answer = { me(verified = true).copy(name = it.name ?: "Ada") }

        assertEquals(AuthResult.Success, repository.updateProfile(name = "Grace"))
        gate.complete(Unit)
        load.await()

        assertEquals("the load's answer is older than the save: dropped", "Grace", users.user.value?.name)
    }

    @Test
    fun aLoadStartedWhileASaveIsOutIsDropped() = runTest {
        signIn()
        val saveGate = CompletableDeferred<Unit>()
        usersApi.answer = {
            saveGate.await()
            me(verified = true).copy(name = it.name ?: "Ada")
        }
        val save = async { repository.updateProfile(name = "Grace") }
        runCurrent()
        // The load starts after the save went out, so its answer knows nothing of the save either way.
        val loadGate = CompletableDeferred<Unit>()
        meApi.answer = {
            loadGate.await()
            me(verified = true)
        }
        val load = async { repository.refreshProfile() }
        runCurrent()

        saveGate.complete(Unit)
        assertEquals(AuthResult.Success, save.await())
        loadGate.complete(Unit)
        load.await()

        assertEquals("a load overlapping a save never writes its older answer over it", "Grace", users.user.value?.name)
    }

    @Test
    fun anOlderSaveDoesNotUndoANewerOne() = runTest {
        signIn()
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = true).copy(name = "First")
        }
        val first = async { repository.updateProfile(name = "First") }
        runCurrent()
        usersApi.answer = { me(verified = true).copy(name = it.name ?: "Ada") }

        assertEquals(AuthResult.Success, repository.updateProfile(name = "Second"))
        gate.complete(Unit)
        assertEquals("the stale answer still reports success to its caller, it just changes nothing", AuthResult.Success, first.await())

        assertEquals("Second", users.user.value?.name)
    }

    @Test
    fun aLateSaveAnswerAfterAnAccountChangeIsDropped() = runTest {
        signIn()
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = true).copy(name = "Late", locale = "ru")
        }
        val save = async { repository.updateProfile(name = "Late", locale = "ru") }
        runCurrent()
        meApi.answer = { me(verified = true).copy(name = "Grace") }
        repository.beginSession(Tokens("b1", "s1"))

        gate.complete(Unit)
        save.await()

        assertEquals("Grace", users.user.value?.name)
        assertEquals("the other account's language is never applied", emptyList<String>(), appLanguage.applied)
    }

    @Test
    fun theShownUserIsTheSignedInAccounts() = runTest {
        signIn()
        assertEquals(
            Session.SignedIn(User("00000000-0000-4000-8000-000000000001", "ada@example.com", "Ada", true, "en", "UTC")),
            repository.session.first(),
        )
    }

    @Test
    fun aFailedSaveLeavesTheProfileAlone() = runTest {
        signIn()
        usersApi.answer = { throw java.io.IOException("offline") }

        assertEquals(AuthResult.Offline, repository.updateProfile(name = "Grace"))
        assertEquals("Ada", users.user.value?.name)
        assertTrue(appLanguage.applied.isEmpty())
    }

    /** The api refuses null for a field that may be left out. */
    @Test
    fun aSaveSendsOnlyTheFieldsItChanges() {
        assertEquals("""{"name":"Grace"}""", apiJson.encodeToString(UsersUpdateMeRequest.serializer(), UsersUpdateMeRequest(name = "Grace")))
    }
}
