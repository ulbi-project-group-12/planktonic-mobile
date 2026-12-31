package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.PasskeyApi
import app.mobile.auth.PasskeyFlags
import app.mobile.auth.PasskeyListAnswer
import app.mobile.auth.PasskeySignInApi
import app.mobile.auth.PasskeyOutcome
import app.mobile.auth.PasskeyPrompt
import app.mobile.auth.PasskeyRepository
import app.mobile.auth.PasskeyStart
import app.mobile.auth.TokenResponse
import app.mobile.auth.Tokens
import app.mobile.ui.auth.Notice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

private const val REQUEST_OPTIONS = """{"challenge":"c2lnbg","rpId":"example.com","userVerification":"required"}"""
private const val CREATION_OPTIONS = """{"rp":{"id":"example.com","name":"X"},"user":{"id":"dQ","name":"ada","displayName":"Ada"},"challenge":"bmV3","pubKeyCredParams":[{"alg":-7,"type":"public-key"}]}"""
private const val ASSERTION = """{"id":"aWQ","rawId":"aWQ","type":"public-key","response":{"clientDataJSON":"Y2Q","authenticatorData":"YWQ","signature":"c2c"}}"""
private const val ATTESTATION = """{"id":"aWQ","rawId":"aWQ","type":"public-key","response":{"clientDataJSON":"Y2Q","attestationObject":"YW8"}}"""

class FakePasskeyApi : PasskeySignInApi, PasskeyApi {
    val signIns = mutableListOf<JsonObject>()
    val optionRequests = mutableListOf<JsonObject>()
    val registrations = mutableListOf<JsonObject>()
    var signInOptionsAnswer: () -> JsonObject = { Json.parseToJsonElement("""{"options":$REQUEST_OPTIONS}""").jsonObject }
    var signInAnswer: () -> TokenResponse = { TokenResponse(accessToken = "a-pk", refreshToken = "r-pk") }
    var registrationOptionsAnswer: suspend () -> JsonObject = { Json.parseToJsonElement("""{"options":$CREATION_OPTIONS}""").jsonObject }
    var registerAnswer: () -> JsonObject = { JsonObject(emptyMap()) }

    override suspend fun list() = PasskeyListAnswer(emptyList(), PasskeyFlags(password = true, code = false))

    override suspend fun delete(id: String, body: JsonObject) = JsonObject(emptyMap())

    override suspend fun signInOptions(): JsonObject = signInOptionsAnswer()

    override suspend fun signIn(body: JsonObject): TokenResponse {
        signIns += body
        return signInAnswer()
    }

    override suspend fun registrationOptions(body: JsonObject): JsonObject {
        optionRequests += body
        return registrationOptionsAnswer()
    }

    override suspend fun register(body: JsonObject): JsonObject {
        registrations += body
        return registerAnswer()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PasskeyTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val auth = AuthRepository(
        store, users, FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
        FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns)
    private val api = FakePasskeyApi()
    private val passkeys = PasskeyRepository(api, SessionApi(api), store.signIns, store, auth, passkeySettings(store, api))

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun theServersOptionsGoToThePromptAsTheyAre() = runTest {
        val start = passkeys.signInOptions() as PasskeyStart.Prompt

        val prompt = start.prompt as PasskeyPrompt.SignIn
        assertEquals(Json.parseToJsonElement(REQUEST_OPTIONS), Json.parseToJsonElement(prompt.requestJson))
    }

    @Test
    fun theAnswerSignsInAsItIs() = runTest {
        assertEquals(AuthResult.Success, passkeys.signIn(PasskeyOutcome.Answered(ASSERTION)))

        assertEquals(Json.parseToJsonElement(ASSERTION), api.signIns.single()["credential"])
        assertEquals(Tokens("a-pk", "r-pk"), store.tokens.value)
        assertEquals(true, users.user.value?.emailVerified)
    }

    @Test
    fun promptOutcomesWithoutAnAnswer() = runTest {
        assertEquals(AuthResult.PasskeyCancelled, passkeys.signIn(PasskeyOutcome.Cancelled))
        assertEquals(AuthResult.NoPasskey, passkeys.signIn(PasskeyOutcome.NoPasskey))
        assertEquals(AuthResult.PasskeyUnavailable, passkeys.signIn(PasskeyOutcome.Failed("TYPE_NO_SCREEN_LOCK")))
        assertTrue(api.signIns.isEmpty())
    }

    @Test
    fun signInRefusals() = runTest {
        api.signInAnswer = { throw httpError(401, """{"code":"auth.passkey_invalid"}""") }
        assertEquals(AuthResult.PasskeyRejected, passkeys.signIn(PasskeyOutcome.Answered(ASSERTION)))

        api.signInAnswer = { throw httpError(429, """{"code":"auth.too_many_passkey_requests","retryAfterSeconds":60}""") }
        assertEquals(AuthResult.RateLimited(60), passkeys.signIn(PasskeyOutcome.Answered(ASSERTION)))

        api.signInAnswer = { throw httpError(403, """{"code":"auth.account_blocked"}""") }
        assertEquals(AuthResult.AccountDeactivated, passkeys.signIn(PasskeyOutcome.Answered(ASSERTION)))

        // Another 403, or one without a code, is shown as before.
        api.signInAnswer = { throw httpError(403, """{"code":"auth.other"}""") }
        assertEquals(AuthResult.ReauthenticationFailed, passkeys.signIn(PasskeyOutcome.Answered(ASSERTION)))
        api.signInAnswer = { throw httpError(403) }
        assertEquals(AuthResult.ReauthenticationFailed, passkeys.signIn(PasskeyOutcome.Answered(ASSERTION)))

        api.signInOptionsAnswer = { throw httpError(503) }
        assertEquals(PasskeyStart.Failed(AuthResult.PasskeyUnavailable), passkeys.signInOptions())

        api.signInOptionsAnswer = { throw IOException("offline") }
        assertEquals(PasskeyStart.Failed(AuthResult.Offline), passkeys.signInOptions())

        api.signInOptionsAnswer = { JsonObject(emptyMap()) }
        assertEquals(PasskeyStart.Failed(AuthResult.Unavailable), passkeys.signInOptions())

        assertEquals(AuthResult.PasskeyUnavailable, passkeys.signIn(PasskeyOutcome.Answered("not json")))
        assertNull(store.tokens.value)
    }

    @Test
    fun addingReauthenticatesWithWhatTheUserEntered() = runTest {
        store.save(Tokens("a", "r"))
        val start = passkeys.registrationOptions("correct horse battery", " 123 456 ") as PasskeyStart.Prompt
        assertTrue(start.prompt is PasskeyPrompt.Create)
        assertEquals(JsonPrimitive("correct horse battery"), api.optionRequests.single()["password"])
        assertEquals(JsonPrimitive("123456"), api.optionRequests.single()["code"])

        // An account without a password or two-factor sends an empty body.
        passkeys.registrationOptions("", "")
        assertEquals(JsonObject(emptyMap()), api.optionRequests.last())

        assertEquals(AuthResult.Success, passkeys.register(PasskeyOutcome.Answered(ATTESTATION)))
        assertEquals(Json.parseToJsonElement(ATTESTATION), api.registrations.single()["credential"])
    }

    @Test
    fun addingRefusals() = runTest {
        store.save(Tokens("a", "r"))
        api.registrationOptionsAnswer = { throw httpError(403, """{"code":"auth.invalid_password"}""") }
        assertEquals(PasskeyStart.Failed(AuthResult.ReauthenticationFailed), passkeys.registrationOptions("wrong", ""))

        api.registrationOptionsAnswer = { throw httpError(409) }
        assertEquals(PasskeyStart.Failed(AuthResult.PasskeyLimit), passkeys.registrationOptions("p", ""))

        api.registerAnswer = { throw httpError(403) }
        assertEquals(AuthResult.ReauthenticationFailed, passkeys.register(PasskeyOutcome.Answered(ATTESTATION)))

        // Adding, a 401 is the session, not the passkey.
        api.registerAnswer = { throw httpError(401) }
        assertEquals(AuthResult.Unavailable, passkeys.register(PasskeyOutcome.Answered(ATTESTATION)))
    }

    @Test
    fun aBlockedAccountIsSaidWhenAddingAPasskeyAndTheSessionStays() = runTest {
        store.save(Tokens("a", "r"))
        api.registrationOptionsAnswer = { throw httpError(403, """{"code":"auth.account_blocked"}""") }
        assertEquals(PasskeyStart.Failed(AuthResult.AccountDeactivated), passkeys.registrationOptions("p", ""))

        api.registerAnswer = { throw httpError(403, """{"code":"auth.account_blocked"}""") }
        assertEquals(AuthResult.AccountDeactivated, passkeys.register(PasskeyOutcome.Answered(ATTESTATION)))
        assertEquals(Tokens("a", "r"), store.tokens.value)
    }

    private fun viewModel() = authViewModel(auth, store, passkeys = passkeys)

    @Test
    fun theScreenPromptsThenSignsIn() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithPasskey()
        advanceUntilIdle()
        assertTrue(viewModel.passkeyPrompt.value is PasskeyPrompt.SignIn)
        assertTrue(viewModel.form.value.busy)

        viewModel.onPasskeyAnswered(PasskeyOutcome.Answered(ASSERTION))
        advanceUntilIdle()

        assertNull(viewModel.passkeyPrompt.value)
        assertEquals(Tokens("a-pk", "r-pk"), store.tokens.value)
        assertFalse(viewModel.form.value.busy)
    }

    @Test
    fun aClosedPromptSaysNothing() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithPasskey()
        advanceUntilIdle()

        viewModel.onPasskeyAnswered(PasskeyOutcome.Cancelled)
        advanceUntilIdle()

        assertFalse(viewModel.form.value.busy)
        assertNull(viewModel.form.value.result)
    }

    @Test
    fun noPasskeyOnTheDeviceSaysHowToGetOne() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithPasskey()
        advanceUntilIdle()

        viewModel.onPasskeyAnswered(PasskeyOutcome.NoPasskey)
        advanceUntilIdle()

        assertEquals(AuthResult.NoPasskey, viewModel.form.value.result)
    }

    @Test
    fun addingAPasskeyEndsWithANotice() = runTest {
        store.save(Tokens("a", "r"))
        val viewModel = viewModel()
        viewModel.addPasskey("correct horse battery", "")
        advanceUntilIdle()
        assertTrue(viewModel.passkeyPrompt.value is PasskeyPrompt.Create)

        viewModel.onPasskeyAnswered(PasskeyOutcome.Answered(ATTESTATION))
        advanceUntilIdle()

        assertEquals(Notice.PASSKEY_ADDED, viewModel.notice.value)
        assertNull(viewModel.addPasskeyForm.value.result)
        assertFalse(viewModel.addPasskeyForm.value.busy)
    }

    @Test
    fun aWrongPasswordShowsOnTheAddForm() = runTest {
        store.save(Tokens("a", "r"))
        api.registrationOptionsAnswer = { throw httpError(403) }
        val viewModel = viewModel()

        viewModel.addPasskey("wrong", "")
        advanceUntilIdle()

        assertEquals(AuthResult.ReauthenticationFailed, viewModel.addPasskeyForm.value.result)
        // The email confirmation card keeps its own result.
        assertNull(viewModel.form.value.result)
        assertNull(viewModel.passkeyPrompt.value)
    }

    @Test
    fun signingOutDropsAPendingPrompt() = runTest {
        store.save(Tokens("a", "r"))
        val viewModel = viewModel()
        viewModel.addPasskey("correct horse battery", "")
        advanceUntilIdle()
        assertTrue(viewModel.passkeyPrompt.value is PasskeyPrompt.Create)

        viewModel.signOut()
        advanceUntilIdle()

        assertNull(viewModel.passkeyPrompt.value)
        assertFalse(viewModel.addPasskeyForm.value.busy)
    }

    @Test
    fun theEndByTheServerDropsAPendingPromptAndALateResult() = runTest {
        store.save(Tokens("a", "r"))
        val viewModel = viewModel()
        viewModel.addPasskey("correct horse battery", "")
        advanceUntilIdle()
        store.rotate("r", null)
        advanceUntilIdle()
        assertNull(viewModel.passkeyPrompt.value)
        assertFalse(viewModel.addPasskeyForm.value.busy)

        store.save(Tokens("b", "s"))
        val out = CompletableDeferred<Unit>()
        api.registrationOptionsAnswer = {
            out.await()
            throw IOException("offline")
        }
        viewModel.addPasskey("correct horse battery", "")
        advanceUntilIdle()
        store.rotate("s", null)
        advanceUntilIdle()
        out.complete(Unit)
        advanceUntilIdle()
        assertNull(viewModel.passkeyPrompt.value)
        assertNull(viewModel.addPasskeyForm.value.result)
        assertFalse(viewModel.addPasskeyForm.value.busy)
    }
}
