package app.mobile

import org.junit.Assert.assertNotNull
import app.mobile.chats.ChannelInviteLink
import app.mobile.auth.SessionApi
import androidx.lifecycle.SavedStateHandle
import app.mobile.api.models.TokenPair
import app.mobile.auth.AppDestination
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.Session
import app.mobile.auth.TokenResponse
import app.mobile.auth.Tokens
import app.mobile.ui.auth.Notice
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthViewModelTest {
    private val store = MemoryTokenStore()
    private val login = FakeLoginApi { throw twoFactorRequired() }
    private val twoFactor = FakeTwoFactorApi()
    private val emailLinkSignIn = FakeEmailLinkSignInApi()
    private val repository = AuthRepository(
        store, FakeCurrentUserDao(), login, FakeRegisterApi(), SessionApi(FakeMeApi { me() }), FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), twoFactor,
        FakeEmailLinkApi(), emailLinkSignIn, SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns)
    private val appLinks = appLinksFor()

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun aPasswordThatNeedsASecondFactorOpensTheSecondStepNotAnError() = runTest {
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        viewModel.signIn("ada@example.com", "pw")
        advanceUntilIdle()

        assertTrue(viewModel.twoFactorPending.value)
        assertNull(viewModel.form.value.result)

        viewModel.completeTwoFactor("123456")
        advanceUntilIdle()

        assertFalse(viewModel.twoFactorPending.value)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.session.collect {} }
        advanceUntilIdle()
        assertTrue(viewModel.session.value is Session.SignedIn)
    }

    @Test
    fun aWrongCodeStaysOnTheSecondStep() = runTest {
        twoFactor.answer = { throw httpError(401, """{"statusCode":401,"code":"auth.two_factor_invalid"}""") }
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        viewModel.signIn("ada@example.com", "pw")
        viewModel.completeTwoFactor("000000")
        advanceUntilIdle()

        assertTrue(viewModel.twoFactorPending.value)
        assertEquals(AuthResult.TwoFactorInvalid, viewModel.form.value.result)
    }

    @Test
    fun anExpiredTicketGoesBackToThePasswordAndIsNeverRetried() = runTest {
        twoFactor.answer = { throw httpError(401, """{"statusCode":401,"code":"auth.two_factor_challenge_invalid"}""") }
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        viewModel.signIn("ada@example.com", "pw")
        viewModel.completeTwoFactor("000000")
        advanceUntilIdle()

        assertFalse(viewModel.twoFactorPending.value)
        assertEquals(AuthResult.TwoFactorExpired, viewModel.form.value.result)
        viewModel.completeTwoFactor("123456")
        advanceUntilIdle()
        assertEquals(1, twoFactor.sent.size)
    }

    @Test
    fun backToPasswordDropsTheTicket() = runTest {
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        viewModel.signIn("ada@example.com", "pw")
        advanceUntilIdle()
        viewModel.cancelTwoFactor()

        assertFalse(viewModel.twoFactorPending.value)
        login.answer = { TokenResponse(accessToken = "a1", refreshToken = "r1") }
        viewModel.completeTwoFactor("123456")
        advanceUntilIdle()
        assertEquals(0, twoFactor.sent.size)
    }

    private val link = "https://app.example.com/login/link#$LINK_TOKEN"

    @Test
    fun aSignInLinkThatOpenedTheAppSignsInOnce() = runTest {
        appLinks.offer(link)
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        advanceUntilIdle()

        assertEquals(listOf(LINK_TOKEN), emailLinkSignIn.tokens)
        assertNull(appLinks.emailLinkToken.value)
        assertEquals(Tokens("alink", "rlink"), store.tokens.value)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.session.collect {} }
        advanceUntilIdle()
        assertTrue(viewModel.session.value is Session.SignedIn)

        // The same token offered again by a stale intent is spent by nobody: the user is signed in.
        appLinks.offer(link)
        advanceUntilIdle()
        assertEquals(1, emailLinkSignIn.tokens.size)
        assertEquals(Notice.ALREADY_SIGNED_IN, viewModel.notice.value)
    }

    @Test
    fun aLinkForAnAccountWithTwoFactorOpensTheSecondStep() = runTest {
        emailLinkSignIn.answer = { throw twoFactorRequired() }
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        appLinks.offer(link)
        advanceUntilIdle()

        assertTrue(viewModel.twoFactorPending.value)
        assertNull(viewModel.form.value.result)
        assertNull(store.tokens.value)

        viewModel.completeTwoFactor("123456")
        advanceUntilIdle()
        assertEquals(TICKET, twoFactor.sent.single().ticket)
        assertFalse(viewModel.twoFactorPending.value)
    }

    @Test
    fun aUsedOrExpiredLinkSaysSo() = runTest {
        emailLinkSignIn.answer = { throw httpError(400, """{"statusCode":400,"code":"auth.email_link_invalid"}""") }
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        appLinks.offer(link)
        advanceUntilIdle()

        assertEquals(AuthResult.Invalid("auth.email_link_invalid"), viewModel.form.value.result)
        assertNull(store.tokens.value)
    }

    @Test
    fun aLinkOfAnotherHostIsIgnored() = runTest {
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        appLinks.offer("https://evil.example.org/login/link#$LINK_TOKEN")
        advanceUntilIdle()

        assertTrue(emailLinkSignIn.tokens.isEmpty())
        assertNull(viewModel.form.value.result)
    }

    @Test
    fun theCodeFromTheLetterSignsInAndKeepsWhereToContinue() = runTest {
        emailLinkSignIn.answer = { TokenPair(accessToken = "alink", next = "/invite/abc", refreshToken = "rlink") }
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        viewModel.requestEmailLink(" ada@example.com ")
        advanceUntilIdle()
        assertEquals("ada@example.com", viewModel.emailLinkSentTo.value)

        viewModel.signInWithEmailCode("012345")
        advanceUntilIdle()

        assertEquals(listOf("ada@example.com" to "012345"), emailLinkSignIn.codes)
        assertNull(viewModel.emailLinkSentTo.value)
        assertEquals(AppDestination.Invite("abc"), viewModel.destination.value)
        viewModel.consumeDestination()
        assertNull(viewModel.destination.value)
    }

    /** UL-1017: the next person does not open what the last one was sent to. */
    @Test
    fun whereToContinueGoesWithItsSignIn() = runTest {
        emailLinkSignIn.answer = { TokenPair(accessToken = "alink", next = "/invite/abc", refreshToken = "rlink") }
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        viewModel.requestEmailLink("ada@example.com")
        advanceUntilIdle()
        viewModel.signInWithEmailCode("012345")
        advanceUntilIdle()
        assertEquals(AppDestination.Invite("abc"), viewModel.destination.value)

        store.rotate("rlink", null)
        advanceUntilIdle()
        assertNull(viewModel.destination.value)
    }

    /** UL-621: the letter was asked for on the page of an invitation. */
    @Test
    fun anInvitationToAChannelBehindALetterWaitsWhereAnOpenedOneDoes() = runTest {
        val place = "/channel-invite/team/${idOf("secret")}/${idOf("invite")}"
        emailLinkSignIn.answer = { TokenPair(accessToken = "alink", next = place, refreshToken = "rlink") }
        val pending = pendingChannelInvite(store.signIns)
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle(), channelInvite = pending)
        viewModel.requestEmailLink("ada@example.com")
        advanceUntilIdle()
        viewModel.signInWithEmailCode("012345")
        advanceUntilIdle()

        assertEquals(idOf("invite").toString(), pending.opened.value?.link?.inviteId)
        assertNull(viewModel.destination.value)
    }

    /** UL-621: the forms promise an invitation only to whom it will be shown. */
    @Test
    fun theFormsPromiseAnInvitationToAChannelOnlyWhileItIsNobodys() = runTest {
        val pending = pendingChannelInvite(store.signIns)
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle(), channelInvite = pending)
        store.save(null)
        pending.open(ChannelInviteLink("team", idOf("secret").toString(), idOf("invite").toString()))
        advanceUntilIdle()
        assertTrue(viewModel.invitePending.value)

        store.save(Tokens(token(ME), "refresh"))
        pending.claim()
        store.save(null)
        advanceUntilIdle()

        assertNotNull("it waits for the same person", pending.opened.value)
        assertFalse(viewModel.invitePending.value)
    }

    /** UL-621: the first who signs in owns the link, also when the session ends before any signed-in screen shows. */
    @Test
    fun anInvitationToAChannelIsTheFirstPersonsBeforeAnyScreenShows() = runTest {
        val link = ChannelInviteLink("team", idOf("secret").toString(), idOf("invite").toString())
        val pending = pendingChannelInvite(store.signIns)
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle(), channelInvite = pending)
        store.save(null)
        pending.open(link)
        emailLinkSignIn.answer = { throw IOException("offline") }
        viewModel.requestEmailLink("ada@example.com")
        advanceUntilIdle()
        viewModel.signInWithEmailCode("012345")
        advanceUntilIdle()
        assertTrue("a sign-in that failed is nobody's", viewModel.invitePending.value)

        // The token names nobody: the profile says later who it is.
        store.save(Tokens("a", "refresh"))
        advanceUntilIdle()
        store.noteUser("$ME")
        advanceUntilIdle()
        store.save(null)
        advanceUntilIdle()
        assertFalse(viewModel.invitePending.value)

        store.save(Tokens(token(ME), "refresh"))
        advanceUntilIdle()
        assertEquals("the same person", link, pending.claim()?.link)
        store.save(null)
        advanceUntilIdle()

        store.save(Tokens(token(idOf("user:Alan")), "refresh"))
        advanceUntilIdle()
        assertNull(pending.claim())
        assertNull(pending.opened.value)
    }

    @Test
    fun noCodeIsSentBeforeALetterWasRequested() = runTest {
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        viewModel.signInWithEmailCode("012345")
        advanceUntilIdle()

        assertTrue(emailLinkSignIn.codes.isEmpty())
    }

    @Test
    fun aLinkThroughTheSecondFactorStillKeepsWhereToContinue() = runTest {
        emailLinkSignIn.answer = { throw twoFactorRequired() }
        twoFactor.answer = { TokenResponse(accessToken = "a2fa", next = "/invite/abc", refreshToken = "r2fa") }
        val viewModel = authViewModel(repository, store, appLinks, SavedStateHandle())
        appLinks.offer(link)
        advanceUntilIdle()
        viewModel.completeTwoFactor("123456")
        advanceUntilIdle()

        assertEquals(AppDestination.Invite("abc"), viewModel.destination.value)
    }

    @Test
    fun theAddressOfTheSentLetterSurvivesProcessDeath() = runTest {
        val saved = SavedStateHandle()
        authViewModel(repository, store, appLinks, saved).requestEmailLink("ada@example.com")
        advanceUntilIdle()

        val restored = authViewModel(repository, store, appLinks, SavedStateHandle(mapOf("emailLinkAddress" to saved.get<String>("emailLinkAddress"))))
        assertEquals("ada@example.com", restored.emailLinkSentTo.value)
        restored.signInWithEmailCode("012345")
        advanceUntilIdle()
        assertEquals(listOf("ada@example.com" to "012345"), emailLinkSignIn.codes)
    }
}
