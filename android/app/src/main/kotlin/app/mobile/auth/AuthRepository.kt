package app.mobile.auth

import android.util.Log
import app.mobile.BuildConfig
import app.mobile.api.apis.EmailLinkApi
import app.mobile.api.apis.EmailVerificationApi
import app.mobile.api.apis.LoginApi
import app.mobile.api.apis.LogoutApi
import app.mobile.api.apis.MeApi
import app.mobile.api.apis.RegisterApi
import app.mobile.api.apis.TwoFactorApi
import app.mobile.api.apis.UsersApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AuthLoginRequest
import app.mobile.api.models.AuthLogoutRequest
import app.mobile.api.models.AuthMe200Response
import app.mobile.api.models.AuthRegisterRequest
import app.mobile.api.models.AuthRequestEmailLinkRequest
import app.mobile.api.models.AuthTwoFactorLoginRequest
import app.mobile.api.models.AuthTwoFactorRecoveryRequestRequest
import app.mobile.api.models.AuthVerifyEmailLinkRequestAnyOf
import app.mobile.api.models.AuthVerifyEmailLinkRequestAnyOf1
import app.mobile.api.models.TokenPair
import app.mobile.api.models.UsersUpdateMeRequest
import app.mobile.data.local.CurrentUserDao
import app.mobile.data.local.CurrentUserEntity
import app.mobile.profile.AppLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil

/**
 * Something cached per account (bound into a set with Hilt). Every call but [SignOutHook.onSignOutAsked] holds the sign-in lock. A session
 * that ended on its own (a rejected refresh) is cleaned by [AccountCleanup], and once more before a new
 * session starts, so its data is never shown to the next account.
 */
fun interface SignOutHook {
    /**
     * The session is over, whoever ended it: everything of the account goes. What the person would lose for good
     * may wait for them, unseen, unless they signed out of it ([SignIns.signedOut], UL-876).
     */
    suspend fun onSignOut()

    /**
     * "Sign out" was pressed and noted ([SignIns.signedOut]), and the server is still to be told. What must be gone
     * even if the process ends now goes here. Without the sign-in lock: it may be held for long.
     */
    suspend fun onSignOutAsked() {}

    /** The app starts, signed in or not. */
    suspend fun onStart() {}

    /** The profile of the current sign-in is known, and is its user's. Also at every start, and perhaps more than once. */
    suspend fun onSignedIn(userId: String) {}
}

/** The signed-in user as the screens see it. */
data class User(
    val id: String,
    val email: String,
    val name: String,
    val emailVerified: Boolean,
    /** The interface, letter and push language (`en` or `ru`); null only on old accounts. */
    val locale: String?,
    /** IANA time zone id (`Europe/Berlin`). */
    val timeZone: String,
)

/**
 * The server started a session, and the phone could not make room for it (UL-1017). Every way in already turns a
 * [SerializationException] into [AuthResult.Unavailable], so this one is told the same and crashes none of them.
 */
class SessionNotStoredException(cause: Exception) : SerializationException("the session could not be stored", cause)

/** One field problem of an api validation answer (`issues[]` in packages/contracts/src/errors.ts). */
data class ApiIssue(
    val path: String,
    val code: String?,
    val minimum: Int? = null,
    val maximum: Int? = null,
)

sealed interface Session {
    data object SignedOut : Session

    /** [user] is null until `GET /api/auth/me` has answered once (offline right after sign-in). */
    data class SignedIn(val user: User?) : Session
}

sealed interface AuthResult {
    data object Success : AuthResult

    data object InvalidCredentials : AuthResult

    /** The password was right; [ticket] continues the sign-in with a second factor (UL-512). */
    data class TwoFactorRequired(val ticket: String) : AuthResult

    /** A wrong or already used authenticator or recovery code: the same ticket may try again. */
    data object TwoFactorInvalid : AuthResult

    /** The sign-in ticket is used up or expired: back to the password, never a retry with it. */
    data object TwoFactorExpired : AuthResult

    /** This account cannot switch its second factor off by email (UL-723): a platform admin, an unconfirmed address. */
    data object RecoveryUnavailable : AuthResult

    /** The server sends no recovery letters now. */
    data object RecoveryMailUnavailable : AuthResult

    data object RecoveryFailed : AuthResult

    /** No answer that says whether the letter was sent. */
    data object RecoveryUnconfirmed : AuthResult

    data class RateLimited(val retryAfterSeconds: Int?) : AuthResult

    data object EmailTaken : AuthResult

    /** The server rejected fields: [code] is the first error code, [issues] each field's problem. */
    data class Invalid(val code: String?, val issues: List<ApiIssue> = emptyList()) : AuthResult

    /** A verification link that was already used (409) or is expired, superseded or unknown (410). */
    data object LinkUsed : AuthResult

    data object LinkExpired : AuthResult

    /** The server sends no password reset letters now (UL-813). */
    data object PasswordResetUnavailable : AuthResult

    data object Offline : AuthResult

    data object Unavailable : AuthResult

    /** The user closed GitHub's page or declined the authorization (UL-514). */
    data object GitHubCancelled : AuthResult

    /** The flow's state is unknown, spent or expired, or the redirect is not this flow's: start again. */
    data object GitHubExpired : AuthResult

    /** GitHub sign-in is not set up on this server, or GitHub failed. */
    data object GitHubUnavailable : AuthResult

    /** GitHub proved the account, but it cannot sign in here; [code] says why (`auth.github_unlinked`, …). */
    data class GitHubRefused(val code: String) : AuthResult

    data object AccountDeactivated : AuthResult

    /** No browser on the device can open GitHub's page. */
    data object NoBrowser : AuthResult

    /** The user closed the passkey prompt (UL-533): shown as nothing. */
    data object PasskeyCancelled : AuthResult

    /** No passkey for this app on the device. */
    data object NoPasskey : AuthResult

    /** Passkeys are off on the server, or the device cannot make or use one. */
    data object PasskeyUnavailable : AuthResult

    /** The server did not accept the passkey (removed elsewhere, or not this site's). */
    data object PasskeyRejected : AuthResult

    /** Adding a passkey: the password or code was wrong, or the new passkey did not verify. */
    data object ReauthenticationFailed : AuthResult

    /** The sign-in that asked is over: there is nobody to tell. */
    data object SignInEnded : AuthResult

    /** Adding a passkey with neither a password nor two-factor: the sign-in is older than ten minutes. */
    data object PasskeyNeedsSignIn : AuthResult

    /** Adding a passkey: the answer was lost, it may be on the account. */
    data object PasskeyUnconfirmed : AuthResult

    /** The account already has the most passkeys it may hold. */
    data object PasskeyLimit : AuthResult

    /** The user closed the Google sheet (UL-529): shown as nothing. */
    data object GoogleCancelled : AuthResult

    /** No Google account on the device. */
    data object NoGoogleAccount : AuthResult

    /** Google sign-in is not set up in this build or on the server, or the sheet failed. */
    data object GoogleUnavailable : AuthResult

    /** The ID token or its nonce did not check out (expired, replayed): start again. */
    data object ExternalTokenInvalid : AuthResult

    /** The user closed Apple's page or cancelled there (UL-525). */
    data object AppleCancelled : AuthResult

    /** Sign in with Apple is not set up on this server, or Apple failed. */
    data object AppleUnavailable : AuthResult

    /** The provider proved the account, but it cannot sign in here; [code] says why (`auth.external_unlinked`, …). */
    data class ExternalRefused(val code: String) : AuthResult
}

/**
 * Sign-in, registration, email confirmation and sign-out (UL-511). Tokens live in [TokenStore]
 * (Keystore-encrypted), the profile in Room; [session] combines both, so screens never call the
 * network to know who is signed in.
 */
@Singleton
class AuthRepository @Inject constructor(
    private val store: TokenStore,
    private val users: CurrentUserDao,
    private val loginApi: LoginApi,
    private val registerApi: RegisterApi,
    private val meApi: SessionApi<MeApi>,
    private val emailVerificationApi: EmailVerificationApi,
    private val resendVerificationApi: SessionApi<EmailVerificationApi>,
    private val logoutApi: SessionApi<LogoutApi>,
    private val twoFactorApi: TwoFactorApi,
    private val emailLinkApi: EmailLinkApi,
    private val emailLinkSignInApi: EmailLinkSignInApi,
    private val usersApi: SessionApi<UsersApi>,
    private val appLanguage: AppLanguage,
    private val signOutHooks: Set<@JvmSuppressWildcards SignOutHook>,
    private val signInWork: SignIns,
) {
    // Manual profile saves are a generation: a load or an older save must not overwrite a newer one.
    private val profileWriteGeneration = AtomicLong(0)
    // Saves out per sign-in: an overlapping load of the same account is dropped, but a save one
    // account has out never stands in the way of the next account's first load.
    private val explicitWritesInFlight = HashMap<Int, Int>()
    // Sign-ins with an automatic locale write out: one at a time for each, and none waits for another's.
    private val automaticWritesOut = ConcurrentHashMap.newKeySet<Int>()
    // Counts the automatic writes stored: a load asked before one may still carry the old language.
    private val automaticWriteGeneration = AtomicLong(0)
    // Loads in the order they were asked: one that answers after a later one was stored is dropped.
    private val loadsAsked = AtomicLong(0)
    private var lastLoadStored = 0L
    // The sign-in last asked to end. It never comes back, so nothing has to be taken off here afterwards.
    private val signingOutOf = MutableStateFlow<Int?>(null)
    // The sign-in the last sign-out ended; read and written in [SignIns.change].
    private var signedOut: Int? = null

    val session: Flow<Session> =
        combine(store.tokens.map { it != null }.distinctUntilChanged(), users.observe()) { signedIn, user ->
            if (!signedIn) Session.SignedOut else Session.SignedIn(user?.toUser())
        }.distinctUntilChanged()

    suspend fun signIn(email: String, password: String): AuthResult = call {
        val answer = loginApi.authLogin(AuthLoginRequest(email = email.trim(), password = password))
        startSession(answer.accessToken, answer.refreshToken)
    }

    /**
     * Second step of a sign-in with two-factor authentication (UL-512): the ticket from
     * [AuthResult.TwoFactorRequired] and a 6-digit authenticator code or a `XXXX-XXXX` recovery code.
     */
    suspend fun completeTwoFactor(ticket: String, code: String, onNext: (AppDestination) -> Unit = {}): AuthResult = call {
        val answer = twoFactorApi.authTwoFactorLogin(AuthTwoFactorLoginRequest(code = code.trim(), ticket = ticket))
        val result = startSession(answer.accessToken, answer.refreshToken)
        // A sign-in by the letter keeps its `next` through the second step (two-factor.service.ts).
        if (result == AuthResult.Success) onNext(AppDestination.parse(answer.next))
        result
    }

    /**
     * Asks to switch two-factor authentication off when the device and the recovery codes are lost
     * (UL-723). The server emails a letter that can cancel it, and [onSent] gets the time it happens
     * unless cancelled, or null when that time cannot be read. The [ticket] stays good for a code.
     */
    suspend fun requestTwoFactorRecovery(ticket: String, onSent: (Instant?) -> Unit): AuthResult = call {
        try {
            withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                val executeAt = try {
                    twoFactorApi.authTwoFactorRecoveryRequest(AuthTwoFactorRecoveryRequestRequest(ticket)).executeAt.toInstant()
                } catch (_: DateTimeParseException) {
                    null
                }
                onSent(executeAt)
                AuthResult.Success
            } ?: AuthResult.RecoveryUnconfirmed
        } catch (error: HttpException) {
            // By status: this public route has one meaning for each, and 503 comes with a general code.
            when (error.code()) {
                401 -> AuthResult.TwoFactorExpired
                409 -> AuthResult.RecoveryUnavailable
                // The whole wait, also one of more than a day: the button is held until it is over (UL-900).
                429 -> AuthResult.RateLimited(retryAfterSeconds(errorBody(error.response()?.errorBody()?.string()), Int.MAX_VALUE.toDouble()))
                503 -> AuthResult.RecoveryMailUnavailable
                in 500..599 -> AuthResult.RecoveryUnconfirmed
                else -> AuthResult.RecoveryFailed
            }
        } catch (_: IOException) {
            AuthResult.RecoveryUnconfirmed
        } catch (_: SerializationException) {
            AuthResult.RecoveryUnconfirmed
        }
    }

    /**
     * Emails a sign-in link and code (UL-513). The server answers the same for any well-formed
     * address, registered or not, so success says only that the request was accepted.
     */
    suspend fun requestEmailLink(email: String): AuthResult = call {
        emailLinkApi.authRequestEmailLink(AuthRequestEmailLinkRequest(email.trim()))
        AuthResult.Success
    }

    /**
     * Signs in with the token of the letter's link (UL-513). With two-factor authentication on, the
     * result is [AuthResult.TwoFactorRequired], as for a password. [onNext] gets the `next` path
     * the link was requested with, once the session has started.
     */
    suspend fun signInWithEmailLink(token: String, onNext: (AppDestination) -> Unit = {}): AuthResult = call {
        emailLinkSession(emailLinkSignInApi.verifyToken(AuthVerifyEmailLinkRequestAnyOf(token)), onNext)
    }

    /** The same with the address and the letter's 6-digit code, typed by hand. */
    suspend fun signInWithEmailCode(email: String, code: String, onNext: (AppDestination) -> Unit = {}): AuthResult = call {
        emailLinkSession(emailLinkSignInApi.verifyCode(AuthVerifyEmailLinkRequestAnyOf1(code = code.trim(), email = email.trim())), onNext)
    }

    private suspend fun emailLinkSession(answer: TokenPair, onNext: (AppDestination) -> Unit): AuthResult {
        val result = startSession(answer.accessToken, answer.refreshToken)
        if (result == AuthResult.Success) onNext(AppDestination.parse(answer.next))
        return result
    }

    private suspend fun startSession(accessToken: String, refreshToken: String?): AuthResult {
        // A native client always gets the refresh token in the body (X-Client, UL-492).
        refreshToken ?: return AuthResult.Unavailable
        beginSession(Tokens(accessToken, refreshToken))
        return AuthResult.Success
    }

    /**
     * Saves a new session from any way in (the password, a letter, GitHub, Google, Apple, a passkey).
     * What the previous account left cached (the profile, workspaces, a pending push) goes first. If that fails
     * (Room), nobody is signed in: [SessionNotStoredException].
     */
    suspend fun beginSession(tokens: Tokens) {
        signInWork.change {
            try {
                // The profile first, as in [signOut]: a message being written must not find it after the hooks.
                users.clear()
                signOutHooks.forEach { it.onSignOut() }
                store.save(tokens)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (BuildConfig.DEBUG) Log.w("AuthRepository", "sign-in: ${error::class.simpleName}")
                throw SessionNotStoredException(error)
            }
        }
        refreshProfile()
    }

    /** Registers, then signs in with the same credentials: the server sends the confirmation letter. */
    suspend fun register(name: String, email: String, password: String, confirmPassword: String): AuthResult {
        val registered = call {
            registerApi.authRegister(acceptLanguage(), AuthRegisterRequest(confirmPassword = confirmPassword, email = email.trim(), name = name.trim(), password = password))
            AuthResult.Success
        }
        return if (registered == AuthResult.Success) signIn(email, password) else registered
    }

    /** Confirms the address with the token from the letter, or the whole link pasted from it. */
    suspend fun confirmEmail(tokenOrLink: String): AuthResult = call {
        emailVerificationApi.authConfirmEmailVerification(AuthVerifyEmailLinkRequestAnyOf(verificationToken(tokenOrLink)))
        if (store.tokens.value != null) refreshProfile()
        AuthResult.Success
    }

    suspend fun resendConfirmation(): AuthResult = signInWork.boundOr(AuthResult.SignInEnded) {
        call {
            resendVerificationApi { authResendEmailVerification() }
            AuthResult.Success
        }
    }

    /**
     * Reloads the profile into Room; offline or failing, the stored one stays. An answer that comes
     * after the sign-in changed is dropped: it may be another account's.
     */
    suspend fun refreshProfile() = signInWork.boundOr(Unit) {
        val saves = profileWriteGeneration.get()
        val automatic = automaticWriteGeneration.get()
        val load = loadsAsked.incrementAndGet()
        val overlappedManualSave = manualSaveOut(signIn)
        try {
            val me = meApi { authMe() }
            var loaded: CurrentUserEntity? = null
            write {
                // A save started before or during this load can be newer than the answer: never undo it.
                if (overlappedManualSave || profileWriteGeneration.get() != saves) return@write
                if (load < lastLoadStored) return@write
                lastLoadStored = load
                var entity = me.toEntity()
                // Only the language of this answer may be older than the automatic write; the rest is news.
                if (automaticWriteGeneration.get() != automatic) entity = entity.copy(locale = users.observe().first()?.locale)
                store.noteUser(entity.id)
                users.replace(entity)
                loaded = entity
            }
            loaded?.let { reconcileLanguage(it.locale) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /** Reconciles the stored profile's language with the app language currently in use. */
    suspend fun syncSystemLanguage() = signInWork.boundOr(Unit) {
        val user = users.observe().first() ?: return@boundOr
        reconcileLanguage(user.locale)
    }

    /** The current sign-in, to tell an answer asked for in an earlier one, also of the same account. */
    val signIn: Int? get() = store.session.value?.signIn

    /** [signIn] as it changes; a token refresh keeps it. */
    val signIns: Flow<Int?> = signInWork.changes

    /** The current sign-in is being signed out of. Here and not in a screen: a new one must see it too (UL-1017). */
    val isSigningOut: Boolean get() = signIn.let { it != null && it == signingOutOf.value }

    /** [isSigningOut] as it changes. */
    val signingOut: Flow<Boolean> = combine(signingOutOf, signInWork.changes) { _, _ -> isSigningOut }.distinctUntilChanged()

    /** Grows when a password reset has ended the sign-ins that waited for their second factor. */
    val unfinishedEnded: StateFlow<Int> = signInWork.unfinishedEnded

    /**
     * Saves the given profile fields (UL-713); null leaves one as the server has it. An unknown
     * [locale] is omitted, never rewritten. Only a save of the language changes the app's language.
     * The answer of a save a newer one overtook changes nothing locally.
     */
    suspend fun updateProfile(name: String? = null, timeZone: String? = null, locale: String? = null): AuthResult = signInWork.boundOr(AuthResult.SignInEnded) {
        // Out before it is counted: an automatic write sees one or the other, whenever it looks.
        manualSaveStarted(signIn)
        val save = profileWriteGeneration.incrementAndGet()
        try {
            call {
                val answer = usersApi { usersUpdateMe(UsersUpdateMeRequest(locale = updateLocale(locale), name = name, tz = timeZone)) }
                write {
                    if (profileWriteGeneration.get() != save) return@write
                    users.replace(answer.toEntity())
                    if (locale != null) applyProfileLanguage(answer.locale)
                }
                AuthResult.Success
            }
        } finally {
            manualSaveFinished(signIn)
        }
    }

    private fun manualSaveStarted(signIn: Int) = synchronized(explicitWritesInFlight) {
        explicitWritesInFlight[signIn] = (explicitWritesInFlight[signIn] ?: 0) + 1
    }

    private fun manualSaveFinished(signIn: Int) = synchronized(explicitWritesInFlight) {
        val left = (explicitWritesInFlight[signIn] ?: 1) - 1
        if (left > 0) explicitWritesInFlight[signIn] = left else explicitWritesInFlight.remove(signIn)
    }

    /** True while this sign-in has a save out; another sign-in's saves do not count here. */
    private fun manualSaveOut(signIn: Int): Boolean = synchronized(explicitWritesInFlight) {
        (explicitWritesInFlight[signIn] ?: 0) > 0
    }

    /**
     * Profile and system app language can both change. The marker is the app language the last sync
     * left on this device: while the app language still matches it, the server's newer value wins and
     * is applied; when it does not, the user changed the app language in the system settings and that
     * value is written to the profile. One direction per state, so applying a language is never read
     * back as the user's change and cannot loop.
     */
    private suspend fun SignedIn.reconcileLanguage(saved: String?) {
        if (saved == null) {
            // Accounts from before UL-451 have no language: save what the user is reading once.
            writeAutomaticLocale(appLanguage.current())
            return
        }
        if (!AppLanguage.isKnown(saved) || !appLanguage.perAppSupported) return
        // Decided in [write]: another sync's marker is never seen without the language it applies.
        val picked: String? = write {
            val explicit = appLanguage.explicitChoice
            val current = appLanguage.current()
            val synced = appLanguage.lastSynced()
            val syncedExplicit = appLanguage.lastSyncedExplicit()
            // Without a marker yet, a language set for this app is the user's. Later, so is setting or
            // clearing one, even when the language stays the same; an old marker cannot tell.
            val pickedInSettings =
                if (synced == null) explicit else current != synced || (syncedExplicit != null && syncedExplicit != explicit)
            if (current != saved && pickedInSettings) return@write current
            // Only while it is still the stored one: a newer load or save brings its own.
            if (users.observe().first()?.locale != saved) return@write null
            // Picked in the settings since the check above: that choice stays, and the next sync sends it.
            val unchanged = appLanguage.current() == current && appLanguage.explicitChoice == explicit
            if (current == saved) appLanguage.markSynced(saved, explicit) else if (unchanged) applyProfileLanguage(saved)
            null
        }
        // Outside it: a request never holds the lock.
        if (picked != null) writeAutomaticLocale(picked)
    }

    /** Called in [SignedIn.write], so a language never arrives after its account is gone. */
    private fun applyProfileLanguage(language: String?) {
        if (language == null || !AppLanguage.isKnown(language) || !appLanguage.perAppSupported) return
        val differs = appLanguage.current() != language
        // Applying sets a language for the app: marked as such, so it is never taken for the user's pick.
        appLanguage.markSynced(language, explicit = differs || appLanguage.explicitChoice)
        if (differs) appLanguage.apply(language)
    }

    /**
     * Backfill and system-setting uploads are automatic: they do not advance the manual-save
     * generation and are dropped when a manual save is out or starts meanwhile. They also never
     * wait for another automatic write, so a user's save is never queued behind them. Only the
     * language of the answer is stored: a load may have brought a newer profile meanwhile.
     */
    private suspend fun SignedIn.writeAutomaticLocale(language: String) {
        // Before the check below: a save that starts right after the check still drops this answer.
        val saves = profileWriteGeneration.get()
        if (!AppLanguage.isKnown(language) || manualSaveOut(signIn)) return
        if (!automaticWritesOut.add(signIn)) return
        try {
            val answer = usersApi { usersUpdateMe(UsersUpdateMeRequest(locale = updateLocale(language))) }
            write {
                if (profileWriteGeneration.get() != saves) return@write
                automaticWriteGeneration.incrementAndGet()
                users.replace(users.observe().first()?.copy(locale = answer.locale) ?: answer.toEntity())
                // Picked again in the settings while this was out: the next sync sends the newer choice.
                if (appLanguage.current() == language) applyProfileLanguage(answer.locale) else appLanguage.markSynced(language, appLanguage.explicitChoice)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Offline or refused: the next profile load or foreground sync may try again.
        } finally {
            automaticWritesOut.remove(signIn)
        }
    }

    private fun updateLocale(locale: String?): UsersUpdateMeRequest.Locale? = when (locale) {
        "en" -> UsersUpdateMeRequest.Locale.EN
        "ru" -> UsersUpdateMeRequest.Locale.RU
        else -> null
    }

    /**
     * Ends the session on the server (`POST /api/auth/logout` with this device's refresh token), then
     * locally. Offline or without an answer for 10 seconds, the local session still ends: the server one expires with its refresh token.
     * False when another sign-in started meanwhile: that session and its data are left alone; also when
     * another call has ended this one. Once started it runs to its end: a caller that is cancelled during
     * the request (a closed screen) must not leave the user signed in. Throws when the data could not be erased:
     * the session is over all the same, and [AccountCleanup] erases it at once and at the next start.
     */
    suspend fun signOut(): Boolean = withContext(NonCancellable) {
        // Before anything that waits: the 401 of the request, or the end of the process, looks like a session the
        // server ended, and then the unsent messages would be kept.
        val asked = store.noteSignOut()
        signingOutOf.value = asked?.signIn
        endSession(asked)
    }

    private suspend fun endSession(asked: LastSignIn?): Boolean {
        // Also before the request: if the note does not reach the disk, nothing else tells the next process.
        signOutHooks.forEach {
            try {
                it.onSignOutAsked()
            } catch (error: Exception) {
                // The person must be able to leave. [SignOutHook.onSignOut] or the next start does it.
                if (BuildConfig.DEBUG) Log.w("AuthRepository", "sign-out: ${error::class.simpleName}")
            }
        }
        store.retryNotes()
        val ending = store.session.value?.takeIf { it.signIn == asked?.signIn }
        if (ending != null) {
            try {
                val answered = withTimeoutOrNull(LOGOUT_TIMEOUT_MS) {
                    signInWork.bound(ending.signIn) { logoutApi { authLogout(AuthLogoutRequest(ending.tokens.refreshToken)) } }
                    true
                }
                if (answered == null && BuildConfig.DEBUG) Log.w("AuthRepository", "logout: no answer in ${LOGOUT_TIMEOUT_MS / 1_000} s")
            } catch (_: IOException) {
                // Offline, or the sign-in is over.
            } catch (error: Exception) {
                // The local sign-out goes on, but a logout that can never work must not stay unseen (UL-815).
                if (BuildConfig.DEBUG) Log.w("AuthRepository", "logout: ${error::class.simpleName}: ${error.message}")
            }
        }
        return signInWork.change {
            // No session is no proof that it is this one's end: another may have begun and ended meanwhile.
            if (store.last?.signIn != asked?.signIn) return@change false
            if (asked != null && asked.signIn == signedOut) return@change false
            store.save(null)
            users.clear()
            // Everything else cached for this account (workspaces, ...) goes with the session.
            signOutHooks.forEach { it.onSignOut() }
            signedOut = asked?.signIn
            true
        }
    }

    private fun acceptLanguage(): String = if (Locale.getDefault().language == "ru") "ru" else "en"

    companion object {
        private const val LOGOUT_TIMEOUT_MS = 10_000L

        /** Every sign-in way answers a blocked account with 403 and this code (UL-565). */
        internal const val ACCOUNT_BLOCKED = "auth.account_blocked"

        /** In all: the server sends the letter before it answers, for up to 10 seconds. */
        private const val RECOVERY_TIMEOUT_MS = 20_000L

        /** The longest window of the api's limits; a longer wait is a mistake. */
        private const val MAX_RETRY_AFTER_SECONDS = 24 * 60 * 60.0

        /** Runs a request; a failure becomes the result that explains it. */
        internal suspend fun call(block: suspend () -> AuthResult): AuthResult =
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: HttpException) {
                errorResult(error.code(), error.response()?.errorBody()?.string())
            } catch (_: IOException) {
                AuthResult.Offline
            } catch (_: SerializationException) {
                // Not the api's answer: a Wi-Fi sign-in page, for instance.
                AuthResult.Unavailable
            }

        /** Maps an error answer to a result by status and `code` (packages/contracts/src/auth). */
        fun errorResult(status: Int, body: String?): AuthResult {
            val json = errorBody(body)
            val code = json?.get("code")?.jsonPrimitive?.contentOrNull
            return when {
                status == 401 && code == "auth.two_factor_required" ->
                    json?.get("twoFactorTicket")?.jsonPrimitive?.contentOrNull?.let(AuthResult::TwoFactorRequired)
                        ?: AuthResult.Unavailable
                status == 401 && code == "auth.two_factor_invalid" -> AuthResult.TwoFactorInvalid
                status == 401 && code == "auth.two_factor_challenge_invalid" -> AuthResult.TwoFactorExpired
                status == 401 -> AuthResult.InvalidCredentials
                status == 403 && code == ACCOUNT_BLOCKED -> AuthResult.AccountDeactivated
                status == 429 -> AuthResult.RateLimited(retryAfterSeconds(json))
                status == 409 && code == "auth.email_taken" -> AuthResult.EmailTaken
                status == 409 -> AuthResult.LinkUsed
                status == 410 -> AuthResult.LinkExpired
                code == "auth.password_reset_unavailable" -> AuthResult.PasswordResetUnavailable
                status == 400 -> {
                    val issues = issueList(json)
                    AuthResult.Invalid(issues.firstOrNull()?.code ?: code, issues)
                }
                else -> AuthResult.Unavailable
            }
        }

        private fun errorBody(body: String?): JsonObject? = body?.let {
            try {
                Serializer.kotlinxSerializationJson.parseToJsonElement(it) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /**
         * The wait of a 429: the routes with limits of their own send `retryAfterSeconds`, the general
         * limit (`request.rate_limited`) sends `retryAfterMs`. Null without a believable one.
         */
        private fun retryAfterSeconds(json: JsonObject?, longest: Double = MAX_RETRY_AFTER_SECONDS): Int? {
            fun number(key: String) = (json?.get(key) as? JsonPrimitive)?.doubleOrNull
            val seconds = number("retryAfterSeconds") ?: number("retryAfterMs")?.div(1_000) ?: return null
            return ceil(seconds).takeIf { it in 1.0..longest }?.toInt()
        }

        private fun issueList(json: JsonObject?): List<ApiIssue> =
            ((json?.get("issues") as? kotlinx.serialization.json.JsonArray) ?: emptyList()).mapNotNull { element ->
                val issue = element as? JsonObject ?: return@mapNotNull null
                val path = issue["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val params = issue["params"] as? JsonObject
                ApiIssue(
                    path = path,
                    code = issue["code"]?.jsonPrimitive?.contentOrNull,
                    minimum = params?.get("minimum")?.jsonPrimitive?.intOrNull,
                    maximum = params?.get("maximum")?.jsonPrimitive?.intOrNull,
                )
            }

        // TwoFactorCodeSchema in packages/contracts/src/auth/two-factor.ts.
        private val TWO_FACTOR_CODE = Regex("""^(\d{6}|[A-Za-z2-9]{4}-[A-Za-z2-9]{4})$""")

        /** Whether [code] has the shape the server accepts, before sending it. */
        fun isTwoFactorCode(code: String): Boolean = TWO_FACTOR_CODE.matches(code.trim())

        /** The `token` query parameter of a pasted link, or the text itself when it is a bare token. */
        fun verificationToken(tokenOrLink: String): String {
            val text = tokenOrLink.trim()
            val query = text.substringAfter('?', missingDelimiterValue = "")
            if (query.isEmpty()) return text
            return query.substringBefore('#').split('&')
                .firstOrNull { it.startsWith("token=") }
                ?.removePrefix("token=")
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                ?: text
        }
    }
}

private fun CurrentUserEntity.toUser() = User(id, email, name, emailVerified, locale, timeZone)

private fun AuthMe200Response.toEntity() = CurrentUserEntity(id.toString(), email, name, emailVerified, locale, tz)
