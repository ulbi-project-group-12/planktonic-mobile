package app.mobile

import app.mobile.api.apis.LinkedAccountsApi
import app.mobile.api.models.AuthCompleteGithubLink200Response
import app.mobile.api.models.AuthCompleteGithubNativeRequest
import app.mobile.auth.AuthRepository
import app.mobile.auth.EncryptedPendingGitHubStore
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.LinkStep
import app.mobile.auth.LinkedAccounts
import app.mobile.auth.LinkedAccountsFailure
import app.mobile.auth.LinkedAccountsQuestion
import app.mobile.auth.LinkedAccountsState
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.Pkce
import app.mobile.auth.SessionApi
import app.mobile.auth.SignOutHook
import app.mobile.auth.Tokens
import app.mobile.di.AppModule
import java.io.IOException
import java.net.URISyntaxException
import java.time.OffsetDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val REDIRECT = "app.example.dev:/oauth/github"
val LINK_STATE = "l".repeat(43)
val LINK_PAGE = "https://github.com/login/oauth/authorize?state=$LINK_STATE&prompt=select_account"

fun githubAccount(login: String = "octocat") =
    AuthCompleteGithubLink200Response("$login@example.com", OffsetDateTime.parse("2026-12-01T10:00:00Z"), login, "github")

/** The server's list; [onList] runs before each answer. */
class FakeLinkedAccountsApi(var account: AuthCompleteGithubLink200Response? = null) : LinkedAccountsApi {
    var lists = 0
    var unlinks = 0
    var onList: suspend () -> Unit = {}
    var onUnlink: suspend () -> Unit = { account = null }

    override suspend fun authListLinkedAccounts(): List<AuthCompleteGithubLink200Response> {
        lists += 1
        val answer = listOfNotNull(account)
        onList()
        return answer
    }

    override suspend fun authUnlinkGithub() {
        unlinks += 1
        onUnlink()
    }
}

/** Linking GitHub (UL-721): the flow through the browser, whose it is, and what its failures say. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkedAccountsTest {
    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val server = FakeLinkedAccountsApi()
    private val api = FakeGitHubNativeApi().apply {
        linkStartAnswer = { startResponse(LINK_PAGE, LINK_STATE, REDIRECT) }
        linkCompleteAnswer = { githubAccount().also { server.account = it } }
    }
    private val file = MemorySecretFile()
    private val pending = EncryptedPendingGitHubStore(FakeCipher(), file)
    private val signInPending = EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile())
    private var redirects = OAuthRedirects()
    private var accounts = linkedAccounts(store, redirects, api, server, pending)
    private val auth = AuthRepository(
        store, FakeCurrentUserDao(), FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
        FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(),
        FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), setOf(SignOutHook { accounts.onSignOut() }), store.signIns,
    )
    private val signIn = GitHubSignIn(api, signInPending, store, auth, "app.example.dev")
    private val state: LinkedAccountsState get() = accounts.state.value

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** What takes the browsers' redirects in the app, for signing in and linking alike. */
    private fun app() = authViewModel(auth, store, github = signIn, redirects = redirects, linked = accounts)

    /** The process ends with its memory; what is stored on the device stays. */
    private fun restartProcess() {
        redirects = OAuthRedirects()
        accounts = linkedAccounts(store, redirects, api, server, pending)
    }

    private fun openGitHub() {
        accounts.enter()
        accounts.link()
        assertEquals(LINK_PAGE, state.openInBrowser)
        accounts.onBrowserOpened()
        assertEquals(LinkStep.IN_BROWSER, state.step)
    }

    private fun comeBack(query: String) {
        redirects.deliver("$REDIRECT?$query")
        accounts.onResumed()
    }

    @Test
    fun linkingSendsTheCodeWithTheVerifierOnceAndReadsTheListAgain() {
        app()
        openGitHub()
        assertNull(state.openInBrowser)
        val verifier = pending.load()!!.verifier
        assertEquals(Pkce.challenge(verifier), api.linkStarts.single().codeChallenge)
        assertFalse("never stored in the clear", String(file.bytes!!).contains(verifier))

        comeBack("code=abc&state=$LINK_STATE")
        comeBack("code=abc&state=$LINK_STATE")

        assertEquals(listOf(AuthCompleteGithubNativeRequest("abc", verifier, LINK_STATE)), api.linkCompletes)
        assertEquals("octocat", state.github?.login)
        assertEquals(LinkStep.IDLE, state.step)
        assertNull(state.actionFailure)
        assertFalse(state.cancelled)
        assertNull("the verifier is gone", file.bytes)
        assertTrue("no sign-in came of it", api.completes.isEmpty())
        assertEquals(Tokens("a1", "r1"), store.tokens.value)
    }

    @Test
    fun aRedirectWithAnotherStateOrNoneSendsNothingAndEndsTheFlow() {
        app()
        for (query in listOf("code=abc&state=${"x".repeat(43)}", "code=abc", "error=access_denied&state=other", "error=access_denied")) {
            openGitHub()
            comeBack(query)

            assertEquals(query, LinkedAccountsFailure.STATE_INVALID, state.actionFailure)
            assertEquals(LinkStep.IDLE, state.step)
            assertNull(file.bytes)
            comeBack("code=abc&state=$LINK_STATE")
        }
        assertTrue(api.linkCompletes.isEmpty())
    }

    @Test
    fun aRedirectWithoutAStartedLinkIsIgnored() {
        app()
        accounts.enter()
        val before = state

        comeBack("code=abc&state=$LINK_STATE")

        assertEquals(before, state)
        assertTrue(api.linkCompletes.isEmpty())
        assertTrue(api.completes.isEmpty())
    }

    @Test
    fun aSignInsRedirectIsNotTakenForALink() = runTest {
        // An unfinished sign-in is waiting too: each redirect goes to its own flow.
        app()
        openGitHub()
        signIn.start()
        val signInState = signInPending.load()!!.state

        redirects.deliver("$REDIRECT?code=abc&state=$signInState")

        assertEquals(1, api.completes.size)
        assertTrue(api.linkCompletes.isEmpty())
    }

    @Test
    fun aClosedPageIsACancellationAndNotAFailure() {
        app()
        openGitHub()
        accounts.onResumed()

        assertTrue(state.cancelled)
        assertNull(state.actionFailure)
        assertEquals(LinkStep.IDLE, state.step)
        assertNull(file.bytes)
        comeBack("code=late&state=$LINK_STATE")
        assertTrue(api.linkCompletes.isEmpty())

        accounts.leave()
        assertFalse("said once", state.cancelled)
    }

    @Test
    fun decliningOnGitHubIsACancellationButAnotherErrorIsNot() {
        app()
        openGitHub()
        comeBack("error=access_denied&state=$LINK_STATE")
        assertTrue(state.cancelled)
        assertNull(state.actionFailure)

        openGitHub()
        comeBack("error=server_error&state=$LINK_STATE")
        assertFalse(state.cancelled)
        assertEquals(LinkedAccountsFailure.UPSTREAM, state.actionFailure)
        assertTrue(api.linkCompletes.isEmpty())
    }

    @Test
    fun aRedirectThatRestartsTheProcessFinishesTheLink() {
        openGitHub()
        restartProcess()
        redirects.deliver("$REDIRECT?code=abc&state=$LINK_STATE")

        app()

        assertEquals("abc", api.linkCompletes.single().code)
        assertEquals("octocat", state.github?.login)
        assertTrue(api.completes.isEmpty())
        assertEquals(Tokens("a1", "r1"), store.tokens.value)
    }

    @Test
    fun aFailureAfterARestartWaitsForTheScreen() {
        openGitHub()
        restartProcess()
        api.linkCompleteAnswer = { throw httpError(409, """{"code":"auth.github_account_taken"}""") }
        redirects.deliver("$REDIRECT?code=abc&state=$LINK_STATE")
        app()

        accounts.enter()

        assertEquals(LinkedAccountsFailure.ACCOUNT_TAKEN, state.actionFailure)
    }

    @Test
    fun aLinkThatFailsAfterTheScreenWasLeftIsNoNewsForTheNextVisit() {
        val gate = CompletableDeferred<Unit>()
        api.linkCompleteAnswer = {
            gate.await()
            throw httpError(409, """{"code":"auth.github_account_taken"}""")
        }
        app()
        openGitHub()
        comeBack("code=abc&state=$LINK_STATE")

        accounts.leave()
        gate.complete(Unit)
        accounts.enter()

        assertNull(state.actionFailure)
        assertEquals(LinkStep.IDLE, state.step)
    }

    @Test
    fun whatComesOfAPageLeftOpenIsNoNewsForTheNextVisit() {
        app()
        for (query in listOf("code=abc&state=$LINK_STATE", "code=abc&state=other", "error=access_denied&state=$LINK_STATE")) {
            api.linkCompleteAnswer = { throw httpError(409, """{"code":"auth.github_account_taken"}""") }
            openGitHub()
            // A password reset link takes the screen's place while GitHub is open.
            accounts.leave()
            redirects.deliver("$REDIRECT?$query")
            accounts.enter()

            assertNull(query, state.actionFailure)
            assertFalse(query, state.cancelled)
            assertEquals(LinkStep.IDLE, state.step)
            accounts.leave()
        }
        openGitHub()
        accounts.leave()
        accounts.enter()
        accounts.onResumed()
        assertFalse("closed in an earlier visit", state.cancelled)
        assertEquals(LinkStep.IDLE, state.step)
        assertNull(file.bytes)
    }

    @Test
    fun anAccountThatChangedUnderTheQuestionIsAskedAboutAnew() {
        for (question in LinkedAccountsQuestion.entries) {
            server.account = githubAccount()
            accounts.reload()
            accounts.ask(question)
            server.account = githubAccount("hubot")

            accounts.confirm(question)

            assertEquals(question, state.question)
            assertEquals("hubot", state.github?.login)
            assertEquals(LinkStep.IDLE, state.step)
            assertEquals(0, server.unlinks)
            assertTrue(api.linkStarts.isEmpty())
            accounts.dismissQuestion()
        }
        accounts.ask(LinkedAccountsQuestion.UNLINK)
        server.account = githubAccount()
        accounts.confirm(LinkedAccountsQuestion.UNLINK)
        accounts.confirm(LinkedAccountsQuestion.UNLINK)
        assertEquals("the second yes is about the account shown now", 1, server.unlinks)
    }

    @Test
    fun withoutAnAccountAnyMoreUnlinkingIsDoneAndReplacingLinks() {
        server.account = githubAccount()
        accounts.enter()
        accounts.ask(LinkedAccountsQuestion.UNLINK)
        server.account = null
        accounts.confirm(LinkedAccountsQuestion.UNLINK)
        assertEquals(0, server.unlinks)
        assertNull(state.github)
        assertNull(state.question)
        assertEquals(LinkStep.IDLE, state.step)

        server.account = githubAccount()
        accounts.reload()
        accounts.ask(LinkedAccountsQuestion.REPLACE)
        server.account = null
        accounts.confirm(LinkedAccountsQuestion.REPLACE)
        assertEquals(LINK_PAGE, state.openInBrowser)
    }

    @Test
    fun aRefreshWhileTheListIsCheckedDoesNotLoseTheTap() {
        accounts.enter()
        val gate = CompletableDeferred<Unit>()
        server.onList = { gate.await() }
        accounts.link()

        accounts.reload()
        gate.complete(Unit)

        assertEquals(LINK_PAGE, state.openInBrowser)
        assertFalse(state.loading)
    }

    @Test
    fun aFlowLeftBeforeTheProcessEndedIsForgotten() {
        openGitHub()
        restartProcess()

        app()

        assertNull(file.bytes)
        comeBack("code=abc&state=$LINK_STATE")
        assertTrue(api.linkCompletes.isEmpty())
    }

    @Test
    fun aLinkOfOneAccountNeverCompletesForTheNext() = runTest {
        app()
        openGitHub()

        auth.beginSession(Tokens("b1", "s1"))

        assertNull(file.bytes)
        assertEquals("nothing of the last account is shown", LinkedAccountsState(), state)
        comeBack("code=abc&state=$LINK_STATE")
        assertTrue(api.linkCompletes.isEmpty())
    }

    @Test
    fun aSignOutDropsTheLinkAlsoAcrossARestart() = runTest {
        openGitHub()
        auth.signOut()
        assertNull(file.bytes)

        restartProcess()
        auth.beginSession(Tokens("b1", "s1"))
        redirects.deliver("$REDIRECT?code=abc&state=$LINK_STATE")
        app()
        assertTrue(api.linkCompletes.isEmpty())
    }

    @Test
    fun aSessionThatEndsByItselfTakesTheVerifierWithIt() {
        app()
        openGitHub()

        store.rotate("r1", null)

        assertNull(file.bytes)
        assertEquals(LinkedAccountsState(), state)
    }

    @Test
    fun answersForTheLastAccountChangeNothing() = runTest {
        val start = CompletableDeferred<Unit>()
        api.linkStartAnswer = {
            start.await()
            startResponse(LINK_PAGE, LINK_STATE, REDIRECT)
        }
        accounts.enter()
        accounts.link()
        auth.beginSession(Tokens("b1", "s1"))
        start.complete(Unit)
        assertNull(file.bytes)
        assertEquals(LinkedAccountsState(), state)

        val complete = CompletableDeferred<Unit>()
        api.linkStartAnswer = { startResponse(LINK_PAGE, LINK_STATE, REDIRECT) }
        api.linkCompleteAnswer = {
            complete.await()
            githubAccount()
        }
        app()
        openGitHub()
        comeBack("code=abc&state=$LINK_STATE")
        assertEquals(LinkStep.COMPLETING, state.step)
        auth.beginSession(Tokens("c1", "t1"))
        val lists = server.lists
        complete.complete(Unit)
        assertEquals(LinkedAccountsState(), state)
        assertEquals("the last account's work sends nothing more", lists, server.lists)
    }

    @Test
    fun aDoubleTapStartsOneFlow() {
        val gate = CompletableDeferred<Unit>()
        accounts.enter()
        server.onList = { gate.await() }

        accounts.link()
        accounts.link()
        gate.complete(Unit)
        accounts.link()

        assertEquals(1, api.linkStarts.size)
    }

    @Test
    fun anAccountLinkedMeanwhileIsAskedAboutBeforeItIsReplaced() {
        accounts.enter()
        server.account = githubAccount("hubot")

        accounts.link()

        assertEquals(LinkedAccountsQuestion.REPLACE, state.question)
        assertEquals("hubot", state.github?.login)
        assertTrue(api.linkStarts.isEmpty())

        accounts.confirm(LinkedAccountsQuestion.REPLACE)
        accounts.confirm(LinkedAccountsQuestion.REPLACE)
        assertEquals(1, api.linkStarts.size)
        assertEquals(LINK_PAGE, state.openInBrowser)
    }

    @Test
    fun withoutAFreshListNothingIsStarted() {
        accounts.enter()
        server.onList = { throw IOException("offline") }

        accounts.link()

        assertEquals(LinkedAccountsFailure.OFFLINE, state.loadFailure)
        assertEquals(LinkStep.IDLE, state.step)
        assertTrue(api.linkStarts.isEmpty())
    }

    @Test
    fun aScreenLeftDuringTheStartOpensNoBrowser() {
        val gate = CompletableDeferred<Unit>()
        api.linkStartAnswer = {
            gate.await()
            startResponse(LINK_PAGE, LINK_STATE, REDIRECT)
        }
        accounts.enter()
        accounts.link()

        accounts.leave()
        accounts.enter()
        gate.complete(Unit)

        assertNull(state.openInBrowser)
        assertEquals(LinkStep.IDLE, state.step)
        assertNull(file.bytes)
    }

    @Test
    fun onlyGitHubsPageWithAReturnToThisBuildIsOpened() {
        accounts.enter()
        for (answer in listOf(startResponse("https://evil.example/login", LINK_STATE, REDIRECT), startResponse(LINK_PAGE, LINK_STATE, "app.other:/oauth/github"))) {
            api.linkStartAnswer = { answer }
            accounts.link()
            assertEquals(LinkedAccountsFailure.UNAVAILABLE, state.actionFailure)
            assertNull(state.openInBrowser)
            assertNull(file.bytes)
        }
    }

    @Test
    fun aDeviceWithoutABrowserIsSaid() {
        accounts.enter()
        accounts.link()

        accounts.onBrowserMissing()

        assertEquals(LinkedAccountsFailure.NO_BROWSER, state.actionFailure)
        assertEquals(LinkStep.IDLE, state.step)
        assertNull(file.bytes)
    }

    @Test
    fun aRefusedLinkIsExplainedAndTheListReadAgain() {
        app()
        val refusals = listOf(
            Triple(409, "auth.github_account_taken", LinkedAccountsFailure.ACCOUNT_TAKEN),
            Triple(403, "auth.github_no_verified_email", LinkedAccountsFailure.NO_VERIFIED_EMAIL),
            Triple(400, "auth.github_state_invalid", LinkedAccountsFailure.STATE_INVALID),
            Triple(429, "auth.too_many_github_requests", LinkedAccountsFailure.RATE_LIMITED),
            Triple(502, "auth.github_upstream", LinkedAccountsFailure.UPSTREAM),
            Triple(503, "auth.github_unavailable", LinkedAccountsFailure.UNAVAILABLE),
            Triple(409, "auth.something_new", LinkedAccountsFailure.GENERAL),
            Triple(503, "server.maintenance", LinkedAccountsFailure.GENERAL),
        )
        for ((status, code, failure) in refusals) {
            api.linkCompleteAnswer = { throw httpError(status, """{"code":"$code"}""") }
            openGitHub()
            val lists = server.lists
            comeBack("code=abc&state=$LINK_STATE")

            assertEquals(code, failure, state.actionFailure)
            assertEquals(LinkStep.IDLE, state.step)
            assertEquals(lists + 1, server.lists)
        }
        api.linkCompleteAnswer = { throw IOException("offline") }
        openGitHub()
        comeBack("code=abc&state=$LINK_STATE")
        assertEquals(LinkedAccountsFailure.OFFLINE, state.actionFailure)
    }

    @Test
    fun unlinkingAsksFirstAndSendsOnce() {
        server.account = githubAccount()
        accounts.enter()
        accounts.confirm(LinkedAccountsQuestion.UNLINK)
        assertEquals("not asked yet", 0, server.unlinks)

        accounts.ask(LinkedAccountsQuestion.UNLINK)
        assertEquals(0, server.unlinks)
        accounts.confirm(LinkedAccountsQuestion.UNLINK)
        accounts.confirm(LinkedAccountsQuestion.UNLINK)

        assertEquals(1, server.unlinks)
        assertNull(state.github)
        assertNull(state.actionFailure)
        assertEquals(LinkStep.IDLE, state.step)
    }

    @Test
    fun unlinkFailures() {
        server.account = githubAccount()
        accounts.enter()
        fun unlink(status: Int, body: String): LinkedAccountsFailure? {
            server.onUnlink = { throw httpError(status, body) }
            accounts.ask(LinkedAccountsQuestion.UNLINK)
            accounts.confirm(LinkedAccountsQuestion.UNLINK)
            return state.actionFailure
        }

        assertEquals(LinkedAccountsFailure.UNLINK_LOCKED_OUT, unlink(409, """{"code":"auth.github_unlink_locked_out"}"""))
        assertNotNull("the link is still there", state.github)
        assertEquals(LinkedAccountsFailure.GENERAL, unlink(404, """{"code":"request.not_found"}"""))
        assertEquals(LinkedAccountsFailure.GENERAL, unlink(500, "<html>"))
        assertNull("already gone, as asked", unlink(404, """{"code":"auth.account_not_linked"}"""))
    }

    @Test
    fun anOldListNeverReplacesANewerOne() {
        val old = CompletableDeferred<Unit>()
        server.onList = { old.await() }
        accounts.enter()
        server.onList = {}
        server.account = githubAccount()
        accounts.reload()

        old.complete(Unit)

        assertEquals("octocat", state.github?.login)
        assertFalse(state.loading)
    }

    /** A second request would unlink an account that was linked after the first. */
    @Test
    fun anUnlinkIsSentOnceAlsoWhenA503AsksForItAgainAtOnce() = runBlocking {
        var linked = true
        val octocat = """{"email":"octocat@example.com","linkedAt":"2026-12-01T10:00:00Z","login":"octocat","provider":"github"}"""
        RepeatingServer(store, onRepeated = { linked = false }) { if (linked) "[$octocat]" else "[]" }.use { proxy ->
            val accounts = LinkedAccounts(
                SessionApi(api), AppModule.linkedAccountsApi(proxy.regular), AppModule.singleShotLinkedAccountsApi(proxy.singleShot),
                pending, redirects, store.signIns, "app.example.dev", CoroutineScope(Dispatchers.Unconfined),
            )
            accounts.enter()
            withTimeout(10_000) { accounts.state.first { it.github != null && !it.loading } }
            accounts.ask(LinkedAccountsQuestion.UNLINK)
            accounts.confirm(LinkedAccountsQuestion.UNLINK)
            withTimeout(10_000) { accounts.state.first { it.github == null && it.step == LinkStep.IDLE } }

            assertEquals(1, proxy.requests.count { it.startsWith("DELETE") })
        }
    }

    @Test
    fun anAnswerThatCannotBeReadIsAFailedLoad() = runBlocking {
        val good = """{"email":"octocat@example.com","linkedAt":"2026-12-01T10:00:00Z","login":"octocat","provider":"github"}"""
        for (body in listOf("[$good]", "[${good.replace("2026-12-01T10", "yesterday")}]")) {
            val accounts = linkedAccounts(store, list = answering(body).create(LinkedAccountsApi::class.java))
            accounts.enter()
            // The thread of the last round may still hold the sign-in lock: then the load has not even begun here.
            val read = withTimeout(10_000) { accounts.state.first { it.loaded || it.loadFailure != null } }
            assertFalse(read.loading)
            assertEquals(body, LinkedAccountsFailure.GENERAL.takeIf { body != "[$good]" }, read.loadFailure)
        }

        // The address of GitHub's page.
        api.linkStartAnswer = { throw URISyntaxException("a b", "space") }
        accounts.enter()
        accounts.link()
        val failed = withTimeout(10_000) { accounts.state.first { it.actionFailure != null } }
        assertEquals(LinkedAccountsFailure.GENERAL, failed.actionFailure)
        assertEquals(LinkStep.IDLE, failed.step)
    }

    @Test
    fun aFailedReloadKeepsTheAccountShown() {
        server.account = githubAccount()
        accounts.enter()
        server.onList = { throw IOException("offline") }

        accounts.reload()

        assertEquals("octocat", state.github?.login)
        assertEquals(LinkedAccountsFailure.OFFLINE, state.loadFailure)
    }
}
