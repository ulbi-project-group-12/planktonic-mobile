package app.mobile.ui.auth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.AppDestination
import app.mobile.auth.AppLinks
import app.mobile.auth.AppleSignIn
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.GitHubStart
import app.mobile.auth.GoogleOutcome
import app.mobile.auth.GoogleSignInRepository
import app.mobile.auth.GoogleStart
import app.mobile.auth.LinkedAccounts
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.PasskeyOutcome
import app.mobile.auth.PasskeyPrompt
import app.mobile.auth.PasskeyRepository
import app.mobile.auth.PasskeyStart
import app.mobile.auth.Session
import app.mobile.chats.ChannelInviteLink
import app.mobile.chats.PendingChannelInvite
import app.mobile.data.Clock
import app.mobile.files.secondsUntil
import app.mobile.workspace.PendingInvite
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One form submission at a time: [busy] while it runs, then its [result] for the screen to show. */
data class FormState(val busy: Boolean = false, val result: AuthResult? = null)

/** An accepted recovery request (UL-723): [disabledAt] is when the second factor goes, null when the answer's time was unreadable. */
data class RecoverySent(val disabledAt: Instant?)

/**
 * Recovery without the second factor, inside its step: [open] while its screen is in place of the code
 * entry. After a 429 nothing is sent before [retryAt], on [Clock.elapsedRealtime]. [warning] says that a letter
 * may be out although none is confirmed (UL-900): [AuthResult.RecoveryUnconfirmed] or
 * [AuthResult.RecoveryMailUnavailable], which the server also answers after sending one.
 */
data class RecoveryState(
    val open: Boolean = false,
    val form: FormState = FormState(),
    val sent: RecoverySent? = null,
    val retryAt: Long? = null,
    val warning: AuthResult? = null,
)

/** The sign-ins that run in a Custom Tab. */
enum class BrowserSignIn { GITHUB, APPLE }

/** What a success just did, for a one-line confirmation on the home screen. */
enum class Notice { EMAIL_CONFIRMED, CONFIRMATION_SENT, ALREADY_SIGNED_IN, PASSKEY_ADDED }

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val repository: AuthRepository,
    private val appLinks: AppLinks,
    private val savedState: SavedStateHandle,
    private val github: GitHubSignIn,
    private val redirects: OAuthRedirects,
    private val passkeys: PasskeyRepository,
    private val google: GoogleSignInRepository,
    private val apple: AppleSignIn,
    private val linkedAccounts: LinkedAccounts,
    pendingInvite: PendingInvite,
    private val clock: Clock,
    private val pendingChannelInvite: PendingChannelInvite,
) : ViewModel() {
    /**
     * An invitation link waits for the sign-in (UL-515); the forms say so. One to a channel only while it is nobody's
     * (UL-621): after a sign-out it waits for the same person, and another one would be promised what never comes.
     */
    val invitePending: StateFlow<Boolean> =
        combine(pendingInvite.token, pendingChannelInvite.opened) { token, channel -> token != null || (channel?.link != null && channel.signIn == null) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** null until the stored session has been read: a blank frame, never a flash of the sign-in form. */
    val session: StateFlow<Session?> =
        repository.session.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val formState = MutableStateFlow(FormState())
    val form: StateFlow<FormState> = formState.asStateFlow()

    private val twoFactorTicket = MutableStateFlow<String?>(null)

    /** True while the sign-in waits for its second factor. The ticket itself never leaves this class. */
    val twoFactorPending: StateFlow<Boolean> = twoFactorTicket.map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val recoveryState = MutableStateFlow(RecoveryState())

    /** Belongs to the current ticket and goes with it. */
    val recovery: StateFlow<RecoveryState> = recoveryState.asStateFlow()

    /**
     * The pasted email confirmation link or token: in memory only, since it is a secret, and here because
     * a reset link replaces the screen for a while.
     */
    var confirmationLink by mutableStateOf("")

    private val noticeState = MutableStateFlow<Notice?>(null)
    val notice: StateFlow<Notice?> = noticeState.asStateFlow()

    // Saved: the user reads the letter in the mail app, and the process may die meanwhile; asking
    // again would replace the letter they are reading.
    private val emailLinkAddress = savedState.getMutableStateFlow<String?>(EMAIL_LINK_ADDRESS, null)

    /** The address a sign-in letter was just sent to: the screen then asks for its code (UL-513). */
    val emailLinkSentTo: StateFlow<String?> = emailLinkAddress.asStateFlow()

    private val destinationState = MutableStateFlow<AppDestination?>(null)

    /**
     * Where a sign-in by the letter asked to continue (its `next`, e.g. an invite), until the
     * signed-in screens take it with [consumeDestination].
     */
    val destination: StateFlow<AppDestination?> = destinationState.asStateFlow()
    private val browserState = MutableStateFlow<String?>(null)

    /** GitHub's (UL-514) or Apple's (UL-525) authorization address for the screen to open in a Custom Tab, once. */
    val openInBrowser: StateFlow<String?> = browserState.asStateFlow()

    /** Whose page the open Custom Tab shows; null when none is open or its redirect came back. */
    private var inBrowser: BrowserSignIn? = null
    private var completing = false

    /** The work of [form], whichever way it was sent. */
    private var formJob: Job? = null

    /** The sign-in [form] belongs to: the one it was sent in, or the one it has started. Null until it has. */
    private var formOf: Int? = null

    /** A sign-out runs: it may wait for the server for up to 10 seconds. */
    val signingOut: StateFlow<Boolean> = repository.signingOut.stateIn(viewModelScope, SharingStarted.Eagerly, repository.isSigningOut)

    private val passkeyState = MutableStateFlow<PasskeyPrompt?>(null)

    /** A passkey prompt for the screen to show with its activity (UL-533), once. */
    val passkeyPrompt: StateFlow<PasskeyPrompt?> = passkeyState.asStateFlow()

    private val addPasskeyState = MutableStateFlow(FormState())

    /** Adding a passkey on the signed-in home, apart from the email confirmation's [form]. */
    val addPasskeyForm: StateFlow<FormState> = addPasskeyState.asStateFlow()

    /** The parent of the work of adding passkeys, for a sign-out to end; a sign-in with one is [formJob]. */
    private val addPasskeyJobs = SupervisorJob(viewModelScope.coroutineContext[Job])

    /** Counts the attempts to add one, and the screen being left: an older answer to the options shows nothing. */
    private var addAttempt = 0

    private val addOptionsState = MutableStateFlow(0)

    /** Counts the options that have arrived: the server has used the code sent for them. */
    val addOptions: StateFlow<Int> = addOptionsState.asStateFlow()

    /** Set once the new passkey is on its way to the server. */
    private var registerJob: Job? = null

    init {
        // First of all: what follows may already have something to say to this sign-in.
        viewModelScope.launch {
            repository.signIns.collect {
                confirmationLink = ""
                // What was done in one sign-in is no news to the next, whoever ended it.
                noticeState.value = null
                // Nor is a form of it, busy or answered. One already sent by the next person is theirs.
                if (formOf != null && formOf != it) {
                    formOf = null
                    formJob?.cancel()
                    formState.value = FormState()
                } else if (formOf == null && it != null && formState.value.busy) {
                    // A form that signs in is that sign-in's from here on, also while the profile still loads: if it
                    // ends meanwhile, the form goes as above. What led to it is spent.
                    formOf = it
                    setTwoFactorTicket(null)
                    emailLinkAddress.value = null
                }
                if (it == null) {
                    addPasskeyJobs.cancelChildren()
                    passkeyState.value = null
                    addPasskeyState.value = FormState()
                    destinationState.value = null
                    linkedAccounts.forgetEndedSession()
                }
            }
        }
        // Keep the stored profile current (email confirmed on the web, a new name); offline it stays.
        viewModelScope.launch { repository.refreshProfile() }
        // A sign-in link that opened the app (UL-513): spent once, after any form in flight.
        viewModelScope.launch {
            appLinks.emailLinkToken.filterNotNull().collect { _ ->
                // Wait for any form in flight, then take the token and start its sign-in with no
                // suspension in between, so a form sent meanwhile can never make `submit` drop it.
                var signedIn: Boolean
                do {
                    formState.first { !it.busy }
                    signedIn = repository.session.first() is Session.SignedIn
                } while (formState.value.busy)
                val token = appLinks.takeEmailLinkToken() ?: return@collect
                if (signedIn) {
                    // Never switch accounts behind the user's back; the link stays unspent.
                    noticeState.value = Notice.ALREADY_SIGNED_IN
                } else {
                    setTwoFactorTicket(null)
                    emailLinkAddress.value = null
                    submit { twoFactorOr { repository.signInWithEmailLink(token, ::arrive) } }
                }
            }
        }
        // A flow stored before the app was stopped, with no redirect for it: the user left it.
        if (redirects.pending.value == null) {
            github.forgetStale()
            apple.forgetStale()
            linkedAccounts.forgetStale()
        }
        viewModelScope.launch { pendingChannelInvite.follow() }
        // A finished password reset: the ticket and its recovery are over, also while a code is on its way.
        viewModelScope.launch {
            repository.unfinishedEnded.drop(1).collect {
                if (twoFactorTicket.value == null) return@collect
                setTwoFactorTicket(null)
                if (!formState.value.busy) formState.value = FormState()
            }
        }
        // The browser flows' redirect, also when it restarted the process.
        viewModelScope.launch { redirects.pending.filterNotNull().collect { completeRedirect() } }
    }

    fun signInWithPasskey() {
        if (formState.value.busy || passkeyState.value != null) return
        takeForm()
        formJob = startPasskey(formState) { passkeys.signInOptions() }
    }

    /** Adding a passkey re-authenticates: the password and the two-factor code, when the account has them. */
    fun addPasskey(password: String, code: String) {
        if (addPasskeyState.value.busy || passkeyState.value != null) return
        addPasskeyState.value = FormState(busy = true)
        noticeState.value = null
        val attempt = ++addAttempt
        startPasskey(addPasskeyState, addPasskeyJobs, { attempt == addAttempt }) { passkeys.registrationOptions(password, code) }
    }

    /** The prompt's answer, from the screen. */
    fun onPasskeyAnswered(outcome: PasskeyOutcome) {
        val prompt = passkeyState.value ?: return
        passkeyState.value = null
        when (prompt) {
            is PasskeyPrompt.SignIn -> formJob = viewModelScope.launch { finish(formState, twoFactorOr { passkeys.signIn(outcome) }) }
            is PasskeyPrompt.Create -> {
                val job = viewModelScope.launch(addPasskeyJobs, CoroutineStart.LAZY) {
                    val result = passkeys.register(outcome)
                    finish(addPasskeyState, result)
                    if (result == AuthResult.Success) noticeState.value = Notice.PASSKEY_ADDED
                }
                registerJob = job
                job.start()
            }
        }
    }

    /**
     * The user left the screen that adds passkeys: no prompt comes up over another one, and what was said there is
     * over. A request for the options goes on all the same, since a 429 to it has to be waited out. A passkey already
     * made goes on to the server, and its outcome waits for the next visit.
     */
    fun leaveAddPasskey() {
        if (noticeState.value == Notice.PASSKEY_ADDED) noticeState.value = null
        if (registerJob?.isActive == true) return
        addAttempt += 1
        if (passkeyState.value is PasskeyPrompt.Create) passkeyState.value = null
        addPasskeyState.value = FormState()
    }

    private fun startPasskey(
        state: MutableStateFlow<FormState>,
        parent: CoroutineContext = EmptyCoroutineContext,
        wanted: () -> Boolean = { true },
        options: suspend () -> PasskeyStart,
    ) = viewModelScope.launch(parent) {
        val start = options()
        if (!wanted()) return@launch
        if (start is PasskeyStart.Prompt && start.prompt is PasskeyPrompt.Create) addOptionsState.value += 1
        when (start) {
            is PasskeyStart.Prompt -> passkeyState.value = start.prompt
            is PasskeyStart.Failed -> finish(state, start.result)
        }
    }

    /** Every way in starts here; [formJob] is to be its work. [of] is the sign-in it is sent in, if it needs one. */
    private fun takeForm(of: Int? = null) {
        formState.value = FormState(busy = true)
        noticeState.value = null
        formOf = of
    }

    private fun finish(state: MutableStateFlow<FormState>, result: AuthResult) {
        // A closed prompt is the user's choice, not an error.
        state.value = FormState(result = result.takeUnless { it == AuthResult.Success || it == AuthResult.PasskeyCancelled })
    }

    /** The build has a Google client id: the sign-in screen shows the button (UL-529). */
    val googleEnabled: Boolean get() = google.enabled

    private val googleState = MutableStateFlow<GoogleStart.Prompt?>(null)

    /** The Google sheet for the screen to show with its activity, once. */
    val googlePrompt: StateFlow<GoogleStart.Prompt?> = googleState.asStateFlow()

    fun signInWithGoogle() {
        if (formState.value.busy) return
        takeForm()
        formJob = viewModelScope.launch {
            when (val start = google.start()) {
                is GoogleStart.Prompt -> googleState.value = start
                is GoogleStart.Failed -> formState.value = FormState(result = start.result)
            }
        }
    }

    fun onGoogleAnswered(outcome: GoogleOutcome) {
        if (googleState.value == null) return
        googleState.value = null
        formJob = viewModelScope.launch {
            val result = twoFactorOr { google.complete(outcome) }
            formState.value = FormState(result = result.takeUnless { it == AuthResult.Success || it == AuthResult.GoogleCancelled })
        }
    }

    fun signInWithGitHub() = startInBrowser(BrowserSignIn.GITHUB) { github.start() }

    fun signInWithApple() = startInBrowser(BrowserSignIn.APPLE) { apple.start() }

    private var opening: BrowserSignIn? = null

    private fun startInBrowser(provider: BrowserSignIn, start: suspend () -> GitHubStart) {
        if (formState.value.busy) return
        takeForm()
        // One browser flow at a time: a late redirect of the other provider finds nothing waiting.
        BrowserSignIn.entries.filter { it != provider }.forEach(::cancelBrowserFlow)
        formJob = viewModelScope.launch {
            when (val started = start()) {
                is GitHubStart.Open -> {
                    opening = provider
                    browserState.value = started.authorizeUrl
                }
                is GitHubStart.Failed -> formState.value = FormState(result = started.result)
            }
        }
    }

    private fun cancelBrowserFlow(provider: BrowserSignIn?) {
        when (provider) {
            BrowserSignIn.GITHUB -> github.cancel()
            BrowserSignIn.APPLE -> apple.cancel()
            null -> Unit
        }
    }

    /** The screen opened the address: the form stays busy until the redirect or the user's return. */
    fun onBrowserOpened() {
        browserState.value = null
        inBrowser = opening
        opening = null
    }

    fun onBrowserMissing() {
        browserState.value = null
        cancelBrowserFlow(opening)
        opening = null
        formState.value = FormState(result = AuthResult.NoBrowser)
    }

    /**
     * The app is in front again. Back from the Custom Tab with no redirect (closed, or the back
     * button) means the user cancelled.
     */
    fun onResumed() {
        val provider = inBrowser ?: return
        if (completing || redirects.pending.value != null) return
        inBrowser = null
        cancelBrowserFlow(provider)
        formState.value = FormState(
            result = when (provider) {
                BrowserSignIn.GITHUB -> AuthResult.GitHubCancelled
                BrowserSignIn.APPLE -> AuthResult.AppleCancelled
            },
        )
    }

    private suspend fun completeRedirect() {
        val uri = redirects.take() ?: return
        // A link to the scheme from elsewhere: not a waiting flow, nothing to show.
        val complete: suspend (String) -> AuthResult = when {
            github.isRedirectOfPendingFlow(uri) -> github::complete
            apple.isRedirectOfPendingFlow(uri) -> apple::complete
            linkedAccounts.onRedirect(uri) -> return
            else -> {
                // No tab open (the link restarted the app): what was stored is abandoned.
                if (inBrowser == null && opening == null) {
                    github.forgetStale()
                    apple.forgetStale()
                }
                return
            }
        }
        inBrowser = null
        completing = true
        takeForm()
        // Every provider ends in the same two-factor challenge as the password (UL-512). A job of its own: the end
        // of the sign-in stops it, and not the wait for the next redirect.
        val job = viewModelScope.launch {
            val result = twoFactorOr { complete(uri) }
            formState.value = FormState(result = result.takeUnless { it == AuthResult.Success })
        }
        formJob = job
        job.join()
        completing = false
    }

    fun signIn(email: String, password: String) = submit { twoFactorOr { repository.signIn(email, password) } }

    /** Emails a sign-in link and code; on success the screen switches to entering the code. */
    fun requestEmailLink(email: String) = submit {
        val result = repository.requestEmailLink(email)
        if (result == AuthResult.Success) emailLinkAddress.value = email.trim()
        result
    }

    /** The letter's 6-digit code, typed instead of opening the link. */
    fun signInWithEmailCode(code: String) {
        val email = emailLinkAddress.value ?: return
        submit { twoFactorOr { repository.signInWithEmailCode(email, code, ::arrive) } }
    }

    /** Back from "check your email" to the address field. */
    fun cancelEmailLink() {
        if (formState.value.busy) return
        emailLinkAddress.value = null
        formState.value = FormState()
    }

    fun consumeDestination() {
        destinationState.value = null
    }

    private fun arrive(destination: AppDestination) {
        emailLinkAddress.value = null
        // Waits where an opened link does (UL-621).
        if (destination is AppDestination.ChannelInvite) pendingChannelInvite.open(ChannelInviteLink.of(destination))
        destinationState.value = destination.takeUnless { it == AppDestination.Home || it is AppDestination.ChannelInvite }
    }

    /** A sign-in that needs a second factor opens that step instead of showing an error. */
    private suspend fun twoFactorOr(signIn: suspend () -> AuthResult): AuthResult {
        val ended = repository.unfinishedEnded.value
        val result = signIn()
        if (result !is AuthResult.TwoFactorRequired) return result
        // A password reset meanwhile has ended this ticket too.
        if (repository.unfinishedEnded.value == ended) setTwoFactorTicket(result.ticket)
        return AuthResult.Success
    }

    private fun setTwoFactorTicket(ticket: String?) {
        twoFactorTicket.value = ticket
        recoveryState.value = RecoveryState()
    }

    /** The second factor (UL-512). An expired ticket sends the user back to the password form. */
    fun completeTwoFactor(code: String) {
        val ticket = twoFactorTicket.value ?: return
        submit {
            val result = repository.completeTwoFactor(ticket, code, ::arrive)
            // A password reset ended this step meanwhile: a refused code is nobody's news.
            if (result != AuthResult.Success && twoFactorTicket.value != ticket) return@submit AuthResult.Success
            if (result == AuthResult.Success || result == AuthResult.TwoFactorExpired) setTwoFactorTicket(null)
            if (result == AuthResult.Success) emailLinkAddress.value = null
            result
        }
    }

    /** "Back to password": the ticket is dropped, never reused. */
    fun cancelTwoFactor() {
        if (formState.value.busy) return
        setTwoFactorTicket(null)
        formState.value = FormState()
    }

    /** "No access to the app or recovery codes?": says what will happen, or what was already asked for. */
    fun openRecovery() {
        if (formState.value.busy || twoFactorTicket.value == null) return
        recoveryState.value = recoveryState.value.copy(open = true)
    }

    /**
     * Back to the code entry, which still works, also while a request is out: a slow one must not hold the
     * user here. A failure goes with the screen; the server's wait, the warning and a letter that was sent stay.
     */
    fun closeRecovery() {
        val current = recoveryState.value
        recoveryState.value = if (current.form.busy || recoveryWaits()) current.copy(open = false) else RecoveryState(sent = current.sent, warning = current.warning)
    }

    private fun recoveryWaits() = secondsUntil(recoveryState.value.retryAt, clock.elapsedRealtime()) > 0

    /** Asks for the recovery letter, once for a sign-in. */
    fun requestRecovery() {
        val ticket = twoFactorTicket.value ?: return
        val current = recoveryState.value
        if (!current.open || current.form.busy || current.sent != null || recoveryWaits()) return
        recoveryState.value = RecoveryState(open = true, form = FormState(busy = true), warning = current.warning)
        viewModelScope.launch {
            var sent: RecoverySent? = null
            val result = repository.requestTwoFactorRecovery(ticket) { sent = RecoverySent(it) }
            // The sign-in that asked is over or replaced: its answer says nothing about this one.
            if (twoFactorTicket.value != ticket) return@launch
            val open = recoveryState.value.open
            if (result == AuthResult.TwoFactorExpired && open) {
                setTwoFactorTicket(null)
                formState.value = FormState(result = result)
                return@launch
            }
            // Back at the code entry nothing disturbs it: a code on its way may be what spent the ticket.
            // Only what matters before another request waits for the recovery to be opened again.
            val mayBeOut = result == AuthResult.RecoveryUnconfirmed || result == AuthResult.RecoveryMailUnavailable
            val shown = result.takeIf { it != AuthResult.Success && !mayBeOut && (open || it is AuthResult.RateLimited) }
            // A later refusal takes nothing back: only a confirmed letter does.
            val warning = if (mayBeOut) result else recoveryState.value.warning.takeIf { sent == null }
            recoveryState.value = RecoveryState(
                open = open,
                form = FormState(result = shown),
                sent = sent,
                retryAt = (result as? AuthResult.RateLimited)?.retryAfterSeconds?.let { clock.elapsedRealtime() + it * 1_000L },
                warning = warning,
            )
        }
    }

    fun register(name: String, email: String, password: String, confirmPassword: String) =
        submit { repository.register(name, email, password, confirmPassword) }

    fun confirmEmail(tokenOrLink: String) =
        submit(Notice.EMAIL_CONFIRMED) {
            repository.confirmEmail(tokenOrLink).also { if (it == AuthResult.Success) confirmationLink = "" }
        }

    fun resendConfirmation() = submit(Notice.CONFIRMATION_SENT) { repository.resendConfirmation() }

    fun signOut() {
        if (repository.isSigningOut) return
        // Nothing of this session must go on into the signed-out screen.
        formJob?.cancel()
        formState.value = FormState()
        addPasskeyJobs.cancelChildren()
        passkeyState.value = null
        googleState.value = null
        addPasskeyState.value = FormState()
        noticeState.value = null
        // Started at once: a screen closed right after the tap must not drop the sign-out.
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                repository.signOut()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Room failed. The session is over all the same, and the erase is repeated without this screen.
            }
            // Nothing is reset here: the next person may be signing in already. The end of the sign-in did it.
        }
    }

    /** Forget the last error, e.g. when the user switches between sign-in and registration. */
    fun clearResult() {
        if (!formState.value.busy) formState.value = FormState()
    }

    private fun submit(onSuccess: Notice? = null, action: suspend () -> AuthResult) {
        if (formState.value.busy) return
        val signIn = repository.signIn
        takeForm(signIn)
        formJob = viewModelScope.launch {
            val result = action()
            formState.value = FormState(result = result.takeUnless { it == AuthResult.Success })
            // Only to the one who asked: the address may be the last account's by now.
            if (result == AuthResult.Success && repository.signIn == signIn) noticeState.value = onSuccess
        }
    }

    private companion object {
        const val EMAIL_LINK_ADDRESS = "emailLinkAddress"
    }
}
