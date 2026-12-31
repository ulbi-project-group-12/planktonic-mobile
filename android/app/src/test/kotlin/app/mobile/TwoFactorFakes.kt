package app.mobile

import app.mobile.api.apis.ReauthApi
import app.mobile.api.apis.TwoFactorApi
import app.mobile.api.models.AuthReauth200Response
import app.mobile.api.models.AuthReauthRequest
import app.mobile.api.models.AuthReauthSendCode200Response
import app.mobile.api.models.AuthReauthStatus200Response
import app.mobile.api.models.AuthTwoFactorDisableRequest
import app.mobile.api.models.AuthTwoFactorSetupConfirm200Response
import app.mobile.api.models.AuthTwoFactorSetupConfirmRequest
import app.mobile.api.models.AuthTwoFactorSetupStart200Response
import app.mobile.api.models.AuthTwoFactorStatus200Response
import app.mobile.auth.DeviceSessions
import app.mobile.auth.Reauthentication
import app.mobile.auth.SessionApi
import app.mobile.auth.TwoFactorSettings
import app.mobile.data.Clock
import java.time.OffsetDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

const val ACCOUNT_PASSWORD = "correct horse"
const val APP_CODE = "123456"
const val LETTER_CODE = "654321"

fun refusal(status: Int, code: String, retryAfterSeconds: Int? = null) =
    httpError(status, """{"statusCode":$status,"code":"$code"${retryAfterSeconds?.let { ""","retryAfterSeconds":$it""" }.orEmpty()}}""")

/**
 * The account of [name] as the server has it, with the rules of two-factor.service.ts and reauth.service.ts. [before] runs
 * before a request has its effect, [after] between the effect and the answer; both get the request's name.
 */
class FakeSecurityServer(var name: String = "ada") : TwoFactorApi by FakeTwoFactorApi(), ReauthApi {
    var enabled = false
    var codes = emptyList<String>()
    var pending: String? = null
    var hasPassword = true
    var admin = false

    /** The re-authentication window is open. */
    var recent = false
    var letters = 0
    val requests = mutableListOf<String>()
    var before: suspend (String) -> Unit = {}
    var after: suspend (String) -> Unit = {}
    private var made = 0

    fun sent(request: String) = requests.count { it == request }

    private suspend fun <T> answer(request: String, effect: () -> T): T {
        requests += request
        before(request)
        val answer = effect()
        after(request)
        return answer
    }

    fun newCodes(): List<String> {
        made += 1
        codes = List(10) { "${name.uppercase().padEnd(4, 'X')}-${"ABCDEFGHJK"[it]}${('A' + made / 26 % 26)}${'A' + made % 26}2" }
        return codes
    }

    fun turnOn(): List<String> {
        enabled = true
        pending = null
        return newCodes()
    }

    override suspend fun authTwoFactorStatus() = answer("status") { AuthTwoFactorStatus200Response(enabled, codes.size) }

    override suspend fun authTwoFactorSetupStart() = answer("setup") {
        if (!hasPassword) throw refusal(409, "auth.two_factor_password_required")
        if (enabled) throw refusal(409, "auth.two_factor_already_enabled")
        if (!recent) throw refusal(403, "auth.reauth_required")
        made += 1
        val secret = "${name.uppercase()}SECRET$made"
        pending = secret
        AuthTwoFactorSetupStart200Response("otpauth://totp/Chat:$name%40example.com?secret=$secret&issuer=Chat", secret)
    }

    override suspend fun authTwoFactorSetupConfirm(authTwoFactorSetupConfirmRequest: AuthTwoFactorSetupConfirmRequest) = answer("confirm") {
        if (!recent) throw refusal(403, "auth.reauth_required")
        if (enabled) throw refusal(409, "auth.two_factor_already_enabled")
        if (pending == null) throw refusal(409, "auth.two_factor_setup_not_started")
        if (authTwoFactorSetupConfirmRequest.code != APP_CODE) throw refusal(403, "auth.two_factor_invalid")
        AuthTwoFactorSetupConfirm200Response(turnOn())
    }

    private fun prove(body: AuthTwoFactorDisableRequest) {
        if (!enabled) throw refusal(409, "auth.two_factor_not_enabled")
        if (body.password != ACCOUNT_PASSWORD) throw refusal(403, "auth.invalid_credentials")
        if (body.code != APP_CODE && body.code !in codes) throw refusal(403, "auth.two_factor_invalid")
    }

    override suspend fun authTwoFactorDisable(authTwoFactorDisableRequest: AuthTwoFactorDisableRequest) = answer("disable") {
        if (admin) throw refusal(409, "platform.two_factor_locked")
        prove(authTwoFactorDisableRequest)
        enabled = false
        codes = emptyList()
    }

    override suspend fun authTwoFactorRecoveryCodes(authTwoFactorDisableRequest: AuthTwoFactorDisableRequest) = answer("codes") {
        prove(authTwoFactorDisableRequest)
        AuthTwoFactorSetupConfirm200Response(newCodes())
    }

    private val inTenMinutes = OffsetDateTime.parse("2026-12-30T10:10:00Z")
    private val method get() = if (hasPassword) "password" else "email_code"

    override suspend fun authReauthStatus() = answer("method") { AuthReauthStatus200Response(inTenMinutes.takeIf { recent }, method) }

    override suspend fun authReauth(authReauthRequest: AuthReauthRequest) = answer("proof") {
        val proof = (if (hasPassword) authReauthRequest.password else authReauthRequest.code)?.value ?: throw refusal(409, "auth.reauth_method_unavailable")
        if (proof != if (hasPassword) ACCOUNT_PASSWORD else LETTER_CODE) throw refusal(403, "auth.reauth_invalid")
        if (!hasPassword && letters == 0) throw refusal(403, "auth.reauth_invalid")
        recent = true
        if (!hasPassword) letters = 0
        AuthReauth200Response(inTenMinutes, method)
    }

    override suspend fun authReauthSendCode() = answer("letter") {
        if (hasPassword) throw refusal(409, "auth.reauth_method_unavailable")
        letters += 1
        AuthReauthSendCode200Response(inTenMinutes, 60)
    }
}

class ElapsedClock(var elapsed: Long = 5_000L) : Clock {
    override fun now() = error("not used")

    override fun elapsedRealtime() = elapsed
}

private val here = CoroutineScope(Dispatchers.Unconfined)

fun reauthentication(store: MemoryTokenStore, api: ReauthApi, clock: Clock, scope: CoroutineScope = here) =
    Reauthentication(SessionApi(api), SessionApi(api), store.signIns, clock, scope)

/** The process's two-factor settings; the work runs at once, on the caller's thread. */
fun twoFactorSettings(
    store: MemoryTokenStore,
    server: FakeSecurityServer,
    clock: Clock = ElapsedClock(),
    devices: DeviceSessions = deviceSessions(store, FakeSessionsApi()),
    scope: CoroutineScope = here,
) = TwoFactorSettings(SessionApi(server), SessionApi(server), reauthentication(store, server, clock, scope), devices, store.signIns, clock, scope)

/** The server of whoever is signed in when a request leaves. */
class RoutedSecurityServer(private val now: () -> FakeSecurityServer) : TwoFactorApi by FakeTwoFactorApi(), ReauthApi {
    override suspend fun authTwoFactorStatus() = now().authTwoFactorStatus()

    override suspend fun authTwoFactorSetupStart() = now().authTwoFactorSetupStart()

    override suspend fun authTwoFactorSetupConfirm(authTwoFactorSetupConfirmRequest: AuthTwoFactorSetupConfirmRequest) =
        now().authTwoFactorSetupConfirm(authTwoFactorSetupConfirmRequest)

    override suspend fun authTwoFactorDisable(authTwoFactorDisableRequest: AuthTwoFactorDisableRequest) = now().authTwoFactorDisable(authTwoFactorDisableRequest)

    override suspend fun authTwoFactorRecoveryCodes(authTwoFactorDisableRequest: AuthTwoFactorDisableRequest) = now().authTwoFactorRecoveryCodes(authTwoFactorDisableRequest)

    override suspend fun authReauthStatus() = now().authReauthStatus()

    override suspend fun authReauth(authReauthRequest: AuthReauthRequest) = now().authReauth(authReauthRequest)

    override suspend fun authReauthSendCode() = now().authReauthSendCode()

    fun settings(store: MemoryTokenStore, clock: Clock) = TwoFactorSettings(
        SessionApi(this), SessionApi(this), reauthentication(store, this, clock), deviceSessions(store, FakeSessionsApi()), store.signIns, clock, here,
    )
}
