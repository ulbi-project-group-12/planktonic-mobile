package app.mobile.auth

import app.mobile.api.apis.GithubApi
import app.mobile.api.apis.LinkedAccountsApi
import app.mobile.api.models.AuthCompleteGithubNativeRequest
import app.mobile.api.models.AuthStartGithubNativeLinkRequest
import app.mobile.di.ApplicationScope
import app.mobile.di.GitHubLinkFlowStore
import app.mobile.di.OAuthRedirectScheme
import app.mobile.di.SingleShot
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import retrofit2.HttpException

/** The GitHub account the user can sign in with; the contract knows no other provider yet. */
data class LinkedAccount(val login: String, val email: String?, val linkedAt: Instant)

/** Why loading or changing the linked accounts failed, in the terms the screen explains. */
enum class LinkedAccountsFailure {
    /** The flow is unknown, spent or expired, or the redirect did not carry its state: start again. */
    STATE_INVALID,
    NO_VERIFIED_EMAIL,

    /** This GitHub account belongs to another user here. */
    ACCOUNT_TAKEN,

    /** GitHub is the last way in on a server without email sign-in: a password first. */
    UNLINK_LOCKED_OUT,
    RATE_LIMITED,
    UPSTREAM,
    UNAVAILABLE,
    NO_BROWSER,
    OFFLINE,

    /** Everything without an explanation of its own, an unknown error code included. */
    GENERAL,
    ;

    companion object {
        /** By status and `code` (packages/contracts/src/auth/github.ts); a plain 502 or 503 is not GitHub's. */
        fun of(status: Int, code: String?): LinkedAccountsFailure = when {
            status == 429 -> RATE_LIMITED
            status == 400 && code == "auth.github_state_invalid" -> STATE_INVALID
            status == 403 && code == "auth.github_no_verified_email" -> NO_VERIFIED_EMAIL
            status == 409 && code == "auth.github_account_taken" -> ACCOUNT_TAKEN
            status == 409 && code == "auth.github_unlink_locked_out" -> UNLINK_LOCKED_OUT
            status == 502 && code == "auth.github_upstream" -> UPSTREAM
            status == 503 && code == "auth.github_unavailable" -> UNAVAILABLE
            else -> GENERAL
        }
    }
}

/** The one change of the link that is going on. */
enum class LinkStep {
    IDLE,

    /** The list is checked and the flow asked for. */
    STARTING,

    /** [LinkedAccountsState.openInBrowser] waits for the screen. */
    OPENING,

    /** GitHub's page is open; its redirect, or the return without one, ends the flow. */
    IN_BROWSER,
    COMPLETING,
    UNLINKING,
}

enum class LinkedAccountsQuestion { REPLACE, UNLINK }

data class LinkedAccountsState(
    /** The list was read once; [github] is then the linked account, if any. */
    val loaded: Boolean = false,
    val github: LinkedAccount? = null,
    val loading: Boolean = false,
    val loadFailure: LinkedAccountsFailure? = null,
    val step: LinkStep = LinkStep.IDLE,
    /** The last failed change. */
    val actionFailure: LinkedAccountsFailure? = null,
    /** The user closed GitHub's page or declined there: said, but not as an error. */
    val cancelled: Boolean = false,
    /** What the screen asks before going on. */
    val question: LinkedAccountsQuestion? = null,
    /** GitHub's page for the screen to open, once. */
    val openInBrowser: String? = null,
)

/**
 * The signed-in account's GitHub link (UL-721): the same browser flow as [GitHubSignIn], over the api's
 * `native/link` routes (UL-776).
 *
 * It lives as long as the process, since GitHub's redirect may find no screen: the system may have
 * stopped the app meanwhile. Everything runs in [SignIns.bound], and what it changes, the waiting flow
 * included, in `write`. An account change clears both under the same lock ([onSignOut]), so the waiting
 * flow is always the current sign-in's, and one account's link never completes for another.
 */
@Singleton
class LinkedAccounts @Inject constructor(
    private val github: SessionApi<GithubApi>,
    private val list: SessionApi<LinkedAccountsApi>,
    /** A repeat by OkHttp itself could unlink an account that was linked since. */
    @param:SingleShot private val unlinkApi: SessionApi<LinkedAccountsApi>,
    @param:GitHubLinkFlowStore private val pending: PendingGitHubStore,
    private val redirects: OAuthRedirects,
    private val signIns: SignIns,
    @param:OAuthRedirectScheme private val scheme: String,
    @param:ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private val current = MutableStateFlow(LinkedAccountsState())
    val state: StateFlow<LinkedAccountsState> = current.asStateFlow()

    /** For the screen to load again when another sign-in begins under it. */
    val signIn: Flow<Int?> = signIns.changes

    // Changed under the sign-in lock only, like the state.
    private var visible = false

    /** Counts the visits to the screen: what one of them started is no news in the next. */
    private var visit = 0

    /** The visit the open page was started in; null for a flow an earlier process left. */
    private var flowVisit: Int? = null

    /** The account the screen showed when it asked its question. */
    private var askedAbout: LinkedAccount? = null

    /** Counts the loads: an answer never replaces a later load's. */
    private var loads = 0

    /** The screen is up; after a rotation it still is. */
    fun enter() = work {
        val entered = write {
            if (visible) return@write false
            visible = true
            true
        }
        if (entered) load()
    }

    /** The user left the screen: a page not opened yet stays closed, and old news are gone. */
    fun leave() = work {
        write {
            visible = false
            visit += 1
            if (current.value.step == LinkStep.OPENING) endFlow()
            current.update { it.copy(actionFailure = null, cancelled = false, question = null) }
        }
    }

    /** Not while a change reads the list itself: a newer load would take its answer, and the tap would be lost. */
    fun reload() = work { if (write { current.value.step !in setOf(LinkStep.STARTING, LinkStep.UNLINKING) }) load() }

    /**
     * Links GitHub from a row that shows none. The row may be old (linked on the web meanwhile), so the
     * list is read first: replacing an account is asked about.
     */
    fun link() = work {
        val startedIn = begin(LinkStep.STARTING) ?: return@work
        if (stillAsShown(null, LinkedAccountsQuestion.REPLACE, startedIn)) requestFlow(startedIn)
    }

    fun ask(question: LinkedAccountsQuestion) = work {
        write {
            if (current.value.step != LinkStep.IDLE) return@write
            askedAbout = current.value.github
            current.update { it.copy(question = question) }
        }
    }

    fun dismissQuestion() = work { write { current.update { it.copy(question = null) } } }

    /**
     * The answer yes to [question], once. The api is not told which account it was about, so the list is
     * read right before: another one linked meanwhile is asked about anew. That narrows the gap, only a
     * condition in the api could close it.
     */
    fun confirm(question: LinkedAccountsQuestion) = work {
        val unlinking = question == LinkedAccountsQuestion.UNLINK
        val startedIn = begin(if (unlinking) LinkStep.UNLINKING else LinkStep.STARTING, question) ?: return@work
        if (!stillAsShown(askedAbout, question, startedIn)) return@work
        if (unlinking) unlink(startedIn) else requestFlow(startedIn)
    }

    fun onBrowserOpened() = work {
        write { if (current.value.step == LinkStep.OPENING) current.update { it.copy(step = LinkStep.IN_BROWSER, openInBrowser = null) } }
    }

    fun onBrowserMissing() = work {
        write {
            if (current.value.step != LinkStep.OPENING) return@write
            endFlow()
            current.update { it.copy(actionFailure = LinkedAccountsFailure.NO_BROWSER) }
        }
    }

    /** The app is in front again; from GitHub's page without a redirect, that is a cancellation. */
    fun onResumed() {
        if (redirects.pending.value == null) cancel()
    }

    /** Gives up the open page, also where the browser's own window tells the app nothing. */
    fun cancel() = work {
        write {
            if (current.value.step != LinkStep.IN_BROWSER) return@write
            endFlow()
            current.update { it.copy(cancelled = visit == flowVisit) }
        }
    }

    /**
     * Takes a redirect that is no sign-in's; false without a waiting link, and then nothing happens. One
     * with another state, or none, ends the flow without a request: its page is closed by now.
     */
    fun onRedirect(uri: String): Boolean {
        if (pending.load() == null) return false
        work { complete(uri) }
        return true
    }

    /** The app starts and no redirect came: the user left the flow stored before. */
    fun forgetStale() {
        if (pending.load() == null) return
        work { write { if (current.value.step != LinkStep.COMPLETING) endFlow() } }
    }

    /** A session that ended on its own runs no [SignOutHook]; the waiting flow's verifier goes with it. */
    suspend fun forgetEndedSession() = signIns.change { if (signIns.current == null) onSignOut() }

    override suspend fun onSignOut() {
        pending.save(null)
        visible = false
        visit += 1
        askedAbout = null
        current.value = LinkedAccountsState()
    }

    /**
     * Runs [block] for the sign-in of this moment; when that is over, nothing of it is left to undo. Its
     * first step is taken at once, so calls from the main thread keep their order (the lock is fair).
     */
    private fun work(block: suspend SignedIn.() -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { signIns.boundOr(Unit) { block() } }
    }

    /** Takes the turn for a change, or null while another one runs or [answered] is not asked any more. */
    private suspend fun SignedIn.begin(step: LinkStep, answered: LinkedAccountsQuestion? = null): Int? = write {
        if (current.value.step != LinkStep.IDLE) return@write null
        if (answered != null && current.value.question != answered) return@write null
        pending.save(null)
        current.update { it.copy(step = step, actionFailure = null, cancelled = false, question = null) }
        visit
    }

    /**
     * Reads the list again before a change. False ends it: the list cannot be read, or it holds another
     * account than [shown], and then [question] is asked about that one. Without any account there is
     * nothing to replace, so linking goes on, and nothing left to unlink.
     */
    private suspend fun SignedIn.stillAsShown(shown: LinkedAccount?, question: LinkedAccountsQuestion, startedIn: Int): Boolean {
        val read = load()
        return write {
            val now = current.value.github
            if (read && (now == shown || (now == null && question == LinkedAccountsQuestion.REPLACE))) return@write true
            askedAbout = now
            current.update { it.copy(step = LinkStep.IDLE, question = question.takeIf { read && now != null && visit == startedIn }) }
            false
        }
    }

    /** In `write`: no page is open or waiting any more, and no redirect will be taken. */
    private fun endFlow() {
        pending.save(null)
        current.update { it.copy(step = LinkStep.IDLE, openInBrowser = null) }
    }

    /** True when this load's answer is what the state shows now. */
    private suspend fun SignedIn.load(): Boolean {
        val load = write {
            current.update { it.copy(loading = true) }
            ++loads
        }
        val answer = request { list { authListLinkedAccounts() } }
        return write {
            if (load != loads) return@write false
            when (answer) {
                is Answer.Failed -> current.update { it.copy(loading = false, loadFailure = answer.failure) }
                is Answer.Ok -> {
                    val account = answer.value.firstOrNull { it.provider == "github" }
                        ?.let { LinkedAccount(it.login, it.email?.takeIf(String::isNotEmpty), it.linkedAt.toInstant()) }
                    current.update { it.copy(loaded = true, github = account, loading = false, loadFailure = null) }
                }
            }
            answer is Answer.Ok
        }
    }

    private suspend fun SignedIn.requestFlow(startedIn: Int) {
        val verifier = Pkce.verifier()
        val body = AuthStartGithubNativeLinkRequest(
            codeChallenge = Pkce.challenge(verifier),
            codeChallengeMethod = AuthStartGithubNativeLinkRequest.CodeChallengeMethod.S256,
        )
        val answer = request { github { authStartGithubNativeLink(body) } }
        write {
            // Left meanwhile: GitHub must not open over another screen.
            if (visit != startedIn) return@write endFlow()
            when (answer) {
                is Answer.Failed -> current.update { it.copy(step = LinkStep.IDLE, actionFailure = answer.failure) }
                is Answer.Ok -> {
                    val flow = answer.value
                    if (!GitHubSignIn.opensGitHubAndReturns(flow, scheme)) {
                        current.update { it.copy(step = LinkStep.IDLE, actionFailure = LinkedAccountsFailure.UNAVAILABLE) }
                    } else {
                        pending.save(PendingGitHubFlow(flow.state, verifier, flow.redirectUri))
                        flowVisit = startedIn
                        current.update { it.copy(step = LinkStep.OPENING, openInBrowser = flow.authorizeUrl.toString()) }
                    }
                }
            }
        }
    }

    private suspend fun SignedIn.complete(uri: String) {
        // Spent here, whatever comes of it: a second redirect finds nothing.
        var startedIn = 0
        val flow = write {
            startedIn = flowVisit ?: visit
            pending.load()?.also {
                endFlow()
                current.update { it.copy(step = LinkStep.COMPLETING, actionFailure = null, cancelled = false, question = null) }
            }
        } ?: return
        val redirect = GitHubRedirect.parse(uri, flow.redirectUri)
        val code = when {
            redirect == null || redirect.state != flow.state -> return finishLink(startedIn, LinkedAccountsFailure.STATE_INVALID)
            redirect is GitHubRedirect.Error ->
                return if (redirect.error == "access_denied") finishLink(startedIn, null, cancelled = true) else finishLink(startedIn, LinkedAccountsFailure.UPSTREAM)
            else -> (redirect as GitHubRedirect.Code).code
        }
        val body = AuthCompleteGithubNativeRequest(code = code, codeVerifier = flow.verifier, state = flow.state)
        val answer = request { github { authCompleteGithubNativeLink(body) } }
        // Also after a failure: a lost answer may have linked the account.
        load()
        finishLink(startedIn, (answer as? Answer.Failed)?.failure)
    }

    /**
     * A failure after the user left is no news for the next visit. The first visit after a restart is the
     * one the redirect came in, so its outcome waits for the screen.
     */
    private suspend fun SignedIn.finishLink(startedIn: Int, failure: LinkedAccountsFailure?, cancelled: Boolean = false) = write {
        val here = visit == startedIn
        current.update { it.copy(step = LinkStep.IDLE, actionFailure = failure.takeIf { here }, cancelled = cancelled && here) }
    }

    private suspend fun SignedIn.unlink(startedIn: Int) {
        val answer = request { unlessNotLinked { unlinkApi { authUnlinkGithub() } } }
        load()
        write {
            val failure = (answer as? Answer.Failed)?.failure?.takeIf { visit == startedIn }
            current.update { it.copy(step = LinkStep.IDLE, actionFailure = failure) }
        }
    }

    /** `auth.account_not_linked`: already gone, as asked. Any other 404 is a failure. */
    private suspend fun unlessNotLinked(call: suspend () -> Unit) {
        try {
            call()
        } catch (error: HttpException) {
            // An error body reads once: any other 404 has no text of its own, whatever its code.
            if (error.code() != 404 || GitHubSignIn.errorCode(error.response()?.errorBody()?.string()) != "auth.account_not_linked") throw error
        }
    }

    private sealed interface Answer<out T> {
        data class Ok<T>(val value: T) : Answer<T>

        data class Failed(val failure: LinkedAccountsFailure) : Answer<Nothing>
    }

    private suspend fun <T> request(call: suspend () -> T): Answer<T> = try {
        Answer.Ok(readAnswer(call))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SignInChangedException) {
        throw ended
    } catch (error: HttpException) {
        Answer.Failed(LinkedAccountsFailure.of(error.code(), GitHubSignIn.errorCode(error.response()?.errorBody()?.string())))
    } catch (_: IOException) {
        Answer.Failed(LinkedAccountsFailure.OFFLINE)
    } catch (_: SerializationException) {
        // Not the api's answer: a Wi-Fi sign-in page, for instance.
        Answer.Failed(LinkedAccountsFailure.GENERAL)
    }
}
