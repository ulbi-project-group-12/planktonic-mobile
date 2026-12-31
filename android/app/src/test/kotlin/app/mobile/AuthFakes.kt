package app.mobile

import app.mobile.api.apis.EmailVerificationApi
import app.mobile.api.apis.LoginApi
import app.mobile.api.apis.LogoutApi
import app.mobile.api.apis.MeApi
import app.mobile.api.apis.RefreshApi
import app.mobile.api.apis.RegisterApi
import app.mobile.api.models.AuthLoginRequest
import app.mobile.api.models.AuthLogoutRequest
import app.mobile.api.models.AuthMe200Response
import app.mobile.api.models.AuthRegister201Response
import app.mobile.api.models.AuthRegisterRequest
import app.mobile.api.models.AuthResendEmailVerification202Response
import app.mobile.api.models.AuthVerifyEmailLinkRequestAnyOf
import app.mobile.api.models.EmailVerificationConfirmResponse
import app.mobile.api.models.TokenPair
import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.SecretCipher
import app.mobile.auth.SignIns
import app.mobile.auth.SecretFile
import app.mobile.auth.StoredSession
import app.mobile.auth.TokenResponse
import app.mobile.auth.TokenStore
import app.mobile.auth.Tokens
import app.mobile.data.local.CurrentUserDao
import app.mobile.data.local.CurrentUserEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response
import java.security.GeneralSecurityException
import kotlinx.coroutines.flow.StateFlow
import java.util.Base64
import java.util.UUID

/** The api gives each refusal a code; one without is not the api's, see [bareError]. */
fun httpError(code: Int, body: String = when (code) { 403 -> """{"code":"access.forbidden"}"""; 404 -> """{"code":"resource.not_found"}"""; else -> "{}" }): HttpException =
    HttpException(Response.error<Any>(code, body.toResponseBody("application/json".toMediaType())))

/** As a proxy or a deploy answers, in place of the api. */
fun bareError(code: Int): HttpException = httpError(code, "<html>$code</html>")

/** The real store over memory, starting with [initial]: these tokens name no user, so it is told that it is [ME]. */
class MemoryTokenStore private constructor(private val real: TokenStore) : TokenStore by real {
    constructor(initial: Tokens? = null) : this(EncryptedTokenStore(FakeCipher(), MemorySecretFile(), MemorySecretFile())) {
        initial?.let(::save)
        noteUser("$ME")
    }

    /** Whoever asks for the sign-in is held up by this first. */
    var onSessionRead: () -> Unit = {}

    override val session: StateFlow<StoredSession?>
        get() {
            onSessionRead()
            return real.session
        }

    /** What the device says when it is asked whether a message may leave. */
    var checkFailure: Exception? = null

    override fun mayLeave(authorId: String, signInId: String?): Boolean {
        checkFailure?.let { throw it }
        return real.mayLeave(authorId, signInId)
    }

    /** One for all repositories of a test, as in the app. */
    val signIns = SignIns(this)

    /** What an authenticated request is signed with now. */
    val current: StoredSession get() = checkNotNull(session.value)
}

/** Reversible "encryption" that fails on data it did not make, like a lost Keystore key. */
class FakeCipher : SecretCipher {
    override fun encrypt(plain: ByteArray) = MARK + plain.reversedArray()

    override fun decrypt(sealed: ByteArray): ByteArray {
        if (sealed.size < MARK.size || !sealed.copyOfRange(0, MARK.size).contentEquals(MARK)) {
            throw GeneralSecurityException("not ours")
        }
        return sealed.copyOfRange(MARK.size, sealed.size).reversedArray()
    }

    private companion object {
        val MARK = byteArrayOf(7, 7)
    }
}

class MemorySecretFile(var bytes: ByteArray? = null) : SecretFile {
    override fun read() = bytes

    override fun write(bytes: ByteArray?): Boolean {
        this.bytes = bytes
        return true
    }
}

/** An access token that names its user, as the server's do. */
fun token(who: UUID) = "h." + Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"$who","sid":"x"}""".toByteArray()) + ".s"

/**
 * The app's one preferences file: a commit that fails still changes what this process reads, and the next one
 * that works writes everything. [restart] is a new process.
 */
class FakePreferences {
    private var memory = emptyMap<String, ByteArray>()
    private var disk = emptyMap<String, ByteArray>()
    var fails = false

    /** So many of the next commits fail. */
    var failing = 0

    /** Commits of this key fail, and no other commit brings what they had to write. */
    var broken: String? = null
    private val unwritten = mutableSetOf<String>()

    fun file(key: String) = object : SecretFile {
        override fun read() = memory[key]

        override fun write(bytes: ByteArray?): Boolean {
            memory = if (bytes == null) memory - key else memory + (key to bytes)
            if (key == broken) unwritten += key
            if (key == broken || fails || failing-- > 0) return false
            unwritten -= key
            disk = memory - unwritten + disk.filterKeys { it in unwritten }
            return true
        }
    }

    fun restart() {
        memory = disk
        unwritten.clear()
    }

    /** What the next process finds, whatever this one still writes. */
    fun copyOfDisk() = FakePreferences().also {
        it.disk = disk
        it.fails = fails
        it.broken = broken
        it.restart()
    }
}

class FakeCurrentUserDao : CurrentUserDao {
    val user = MutableStateFlow<CurrentUserEntity?>(null)

    /** Test hook for each value read; it may throw as Room does. */
    var onRead: suspend () -> Unit = {}

    override fun observe(): Flow<CurrentUserEntity?> = user.onEach { onRead() }

    override suspend fun upsert(user: CurrentUserEntity) {
        this.user.value = user
    }

    override suspend fun clear() {
        user.value = null
    }
}

class FakeLoginApi(var answer: (AuthLoginRequest) -> TokenResponse) : LoginApi {
    override suspend fun authLogin(authLoginRequest: AuthLoginRequest) = answer(authLoginRequest)
}

class FakeRegisterApi(var answer: (AuthRegisterRequest) -> AuthRegister201Response = {
    AuthRegister201Response(email = it.email, id = UUID.randomUUID(), name = it.name)
}) : RegisterApi {
    var language: String? = null

    override suspend fun authRegister(acceptLanguage: String, authRegisterRequest: AuthRegisterRequest): AuthRegister201Response {
        language = acceptLanguage
        return answer(authRegisterRequest)
    }
}

class FakeMeApi(var answer: suspend () -> AuthMe200Response) : MeApi {
    override suspend fun authMe() = answer()
}

class FakeEmailVerificationApi : EmailVerificationApi {
    val confirmed = mutableListOf<String>()
    var confirmAnswer: suspend () -> Unit = {}

    override suspend fun authConfirmEmailVerification(authVerifyEmailLinkRequestAnyOf: AuthVerifyEmailLinkRequestAnyOf): EmailVerificationConfirmResponse {
        confirmAnswer()
        confirmed += authVerifyEmailLinkRequestAnyOf.token
        return EmailVerificationConfirmResponse("confirmed")
    }

    override suspend fun authResendEmailVerification(): AuthResendEmailVerification202Response =
        throw UnsupportedOperationException("not used")
}

class FakeLogoutApi(var answer: suspend () -> Unit = {}) : LogoutApi {
    val sent = mutableListOf<String?>()

    override suspend fun authLogout(authLogoutRequest: AuthLogoutRequest) {
        sent += authLogoutRequest.refreshToken
        answer()
    }
}

class FakeRefreshApi(var answer: suspend (String?) -> TokenPair) : RefreshApi {
    val sent = mutableListOf<String?>()

    override suspend fun authRefresh(authLogoutRequest: AuthLogoutRequest): TokenPair {
        sent += authLogoutRequest.refreshToken
        return answer(authLogoutRequest.refreshToken)
    }
}

fun me(verified: Boolean = false, locale: String? = "en") = AuthMe200Response(
    email = "ada@example.com",
    emailVerified = verified,
    id = UUID.fromString("00000000-0000-4000-8000-000000000001"),
    locale = locale,
    name = "Ada",
    tz = "UTC",
)

class FakeTwoFactorApi(
    var answer: (app.mobile.api.models.AuthTwoFactorLoginRequest) -> TokenResponse = {
        TokenResponse(accessToken = "a2fa", refreshToken = "r2fa")
    },
) : app.mobile.api.apis.TwoFactorApi {
    val sent = mutableListOf<app.mobile.api.models.AuthTwoFactorLoginRequest>()

    override suspend fun authTwoFactorLogin(authTwoFactorLoginRequest: app.mobile.api.models.AuthTwoFactorLoginRequest): TokenResponse {
        sent += authTwoFactorLoginRequest
        return answer(authTwoFactorLoginRequest)
    }

    override suspend fun authTwoFactorDisable(authTwoFactorDisableRequest: app.mobile.api.models.AuthTwoFactorDisableRequest): Unit =
        throw UnsupportedOperationException()

    override suspend fun authTwoFactorRecoveryCodes(
        authTwoFactorDisableRequest: app.mobile.api.models.AuthTwoFactorDisableRequest,
    ): app.mobile.api.models.AuthTwoFactorSetupConfirm200Response = throw UnsupportedOperationException()

    /** Tickets of the recovery requests; [recoveryAnswer] programs their answer. */
    val recoveryTickets = mutableListOf<String>()
    var recoveryAnswer: suspend () -> String = { "2026-12-24T10:00:00.000Z" }

    override suspend fun authTwoFactorRecoveryRequest(
        authTwoFactorRecoveryRequestRequest: app.mobile.api.models.AuthTwoFactorRecoveryRequestRequest,
    ): app.mobile.api.models.AuthTwoFactorRecoveryRequest200Response {
        recoveryTickets += authTwoFactorRecoveryRequestRequest.ticket
        return app.mobile.api.models.AuthTwoFactorRecoveryRequest200Response(java.time.OffsetDateTime.parse(recoveryAnswer()))
    }

    override suspend fun authTwoFactorRecoveryCancel(
        authTwoFactorRecoveryCancelRequest: app.mobile.api.models.AuthTwoFactorRecoveryCancelRequest,
    ): app.mobile.api.models.AuthTwoFactorRecoveryCancel200Response = throw UnsupportedOperationException()

    override suspend fun authTwoFactorSetupConfirm(
        authTwoFactorSetupConfirmRequest: app.mobile.api.models.AuthTwoFactorSetupConfirmRequest,
    ): app.mobile.api.models.AuthTwoFactorSetupConfirm200Response = throw UnsupportedOperationException()

    override suspend fun authTwoFactorSetupStart(): app.mobile.api.models.AuthTwoFactorSetupStart200Response =
        throw UnsupportedOperationException()

    override suspend fun authTwoFactorStatus(): app.mobile.api.models.AuthTwoFactorStatus200Response =
        throw UnsupportedOperationException()
}

val TICKET = "t".repeat(40)

fun twoFactorRequired() =
    httpError(401, """{"statusCode":401,"code":"auth.two_factor_required","message":"Two-factor authentication required","error":"Unauthorized","twoFactorTicket":"$TICKET"}""")

class FakeEmailLinkApi(
    var answer: (app.mobile.api.models.AuthRequestEmailLinkRequest) -> app.mobile.api.models.AuthRequestEmailLink202Response = {
        app.mobile.api.models.AuthRequestEmailLink202Response(15)
    },
) : app.mobile.api.apis.EmailLinkApi {
    val requested = mutableListOf<app.mobile.api.models.AuthRequestEmailLinkRequest>()

    override suspend fun authRequestEmailLink(
        authRequestEmailLinkRequest: app.mobile.api.models.AuthRequestEmailLinkRequest,
    ): app.mobile.api.models.AuthRequestEmailLink202Response {
        requested += authRequestEmailLinkRequest
        return answer(authRequestEmailLinkRequest)
    }

    override suspend fun authVerifyEmailLink(
        authVerifyEmailLinkRequest: app.mobile.api.models.AuthVerifyEmailLinkRequest,
    ): app.mobile.api.models.TokenPair = throw UnsupportedOperationException("the app uses EmailLinkSignInApi")
}

/** Records every verify body: a token, or the address with a code. */
class FakeEmailLinkSignInApi(
    var answer: () -> app.mobile.api.models.TokenPair = {
        app.mobile.api.models.TokenPair("alink", refreshToken = "rlink")
    },
) : app.mobile.auth.EmailLinkSignInApi {
    val tokens = mutableListOf<String>()
    val codes = mutableListOf<Pair<String, String>>()

    override suspend fun verifyToken(body: app.mobile.api.models.AuthVerifyEmailLinkRequestAnyOf): app.mobile.api.models.TokenPair {
        tokens += body.token
        return answer()
    }

    override suspend fun verifyCode(body: app.mobile.api.models.AuthVerifyEmailLinkRequestAnyOf1): app.mobile.api.models.TokenPair {
        codes += body.email to body.code
        return answer()
    }
}

/** A token of the shape EMAIL_LINK_TOKEN_PATTERN accepts (43 base64url characters). */
val LINK_TOKEN = "A".repeat(20) + "b_-" + "9".repeat(20)

fun appLinksFor(baseUrl: String = "https://app.example.com") =
    app.mobile.auth.AppLinks(app.mobile.config.AppConfiguration.Ready(app.mobile.config.AppEnvironment.PROD, baseUrl))

/** Records every profile PATCH; [answer] programs the next one. */
class FakeUsersApi(
    var answer: suspend (app.mobile.api.models.UsersUpdateMeRequest) -> app.mobile.api.models.AuthMe200Response = { me() },
) : app.mobile.api.apis.UsersApi {
    val sent = mutableListOf<app.mobile.api.models.UsersUpdateMeRequest>()

    override suspend fun usersUpdateMe(usersUpdateMeRequest: app.mobile.api.models.UsersUpdateMeRequest): app.mobile.api.models.AuthMe200Response {
        sent += usersUpdateMeRequest
        return answer(usersUpdateMeRequest)
    }
}

/** The app language in memory: [current] is what the app shows, [applied] what the profile asked for. */
class FakeAppLanguage(
    var current: String = "en",
    override val perAppSupported: Boolean = true,
    override var explicitChoice: Boolean = false,
) : app.mobile.profile.AppLanguage {
    val applied = mutableListOf<String>()
    private var synced: String? = null
    var syncedExplicit: Boolean? = null

    /** Runs after the next read of the language: what another thread does right then. */
    var afterRead: (() -> Unit)? = null

    /** Runs once, right after the next marker is stored and before its language is applied. */
    var afterMark: (() -> Unit)? = null

    override fun current(): String = current.also {
        val then = afterRead
        afterRead = null
        then?.invoke()
    }

    override fun apply(language: String) {
        applied += language
        current = language
        explicitChoice = true
    }

    override fun lastSynced(): String? = synced

    override fun lastSyncedExplicit(): Boolean? = syncedExplicit

    override fun markSynced(language: String, explicit: Boolean) {
        synced = language
        syncedExplicit = explicit
        val then = afterMark
        afterMark = null
        then?.invoke()
    }
}
