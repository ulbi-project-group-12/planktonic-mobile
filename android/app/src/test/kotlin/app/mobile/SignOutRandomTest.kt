package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.auth.AccountCleanup
import app.mobile.auth.AuthRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionNotStoredException
import app.mobile.auth.SignOutHook
import app.mobile.auth.Tokens
import app.mobile.push.PushDeviceResponse
import app.mobile.push.PushDevicesApi
import app.mobile.push.PushRegistrar
import app.mobile.push.PushTokenSource
import app.mobile.push.RegisterPushDeviceRequest
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sign-outs, sign-ins, ends by the server, new push tokens and late answers in any order (UL-1017). */
@OptIn(ExperimentalCoroutinesApi::class)
class SignOutRandomTest {
    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** One phone. Answers wait in [held] until the test lets them go, or for ever. */
    private class Phone(test: TestScope, private val random: Random, private val mayFail: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val held = mutableListOf<CompletableDeferred<Unit>>()
        private var lets = false
        val store = MemoryTokenStore()

        suspend fun hold() {
            if (lets || random.nextInt(3) == 0) return
            CompletableDeferred<Unit>().also(held::add).await()
        }

        fun letAllGo() {
            lets = true
            held.forEach { it.complete(Unit) }
        }

        /** The token that FCM delivers to. */
        var token = "fcm-0"
        private var tokens = 0
        var deletionFailed = false

        /** FCM is asked for the token and has not said it. */
        var reading = 0

        fun newToken() {
            token = "fcm-${++tokens}"
        }

        private val fcm = object : PushTokenSource {
            override val available = true

            override fun prepare() = Unit

            override suspend fun token(): String {
                reading++
                try {
                    return token.also { hold() }
                } finally {
                    reading--
                }
            }

            override suspend fun delete() {
                val fails = mayFail && random.nextInt(4) == 0
                // Goes on when nobody waits for it.
                scope.async {
                    hold()
                    if (fails) deletionFailed = true else newToken()
                }.await()
                if (fails) throw IOException("offline")
            }
        }

        /**
         * Whom the server sends the pushes of each token: the last who registered it, one token for each. It is told
         * of no sign-out here, the worst case.
         */
        val owners = mutableMapOf<String, Int>()

        /** The sign-ins of which a registration did not reach the server: until the next one there may be no better. */
        val unheard = mutableSetOf<Int>()
        private val devices = object : PushDevicesApi {
            override suspend fun register(body: RegisterPushDeviceRequest): PushDeviceResponse {
                val signIn = checkNotNull(store.signIns.current)
                if (mayFail && !lets && random.nextInt(4) == 0) {
                    unheard += signIn
                    throw IOException("offline")
                }
                unheard -= signIn
                owners.values.remove(signIn)
                owners[body.token] = signIn
                hold()
                return PushDeviceResponse("id")
            }
        }
        val pushState = MemoryPushState()
        val registrar = PushRegistrar(fcm, SessionApi(devices), store.signIns, pushState, "1", scope, clock = { 0L })

        /** What the app keeps for an account: the sign-in it is of. */
        var kept: Int? = null
        private var cleaning = 0
        private val cache = object : SignOutHook {
            override suspend fun onSignOut() {
                assertEquals("one at a time", 1, ++cleaning)
                try {
                    if (random.nextBoolean()) hold()
                    // Not while a session is replaced: that one would go on, and its push token is deleted already.
                    if (mayFail && !lets && store.signIns.current == null && random.nextInt(4) == 0) throw IllegalStateException("disk")
                    kept = null
                } finally {
                    cleaning--
                }
            }
        }
        private val users = FakeCurrentUserDao()
        private val hooks = linkedSetOf(registrar, cache)
        val repository = AuthRepository(
            store, users, FakeLoginApi { error("not used") }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }), FakeEmailVerificationApi(),
            SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi { hold() }), FakeTwoFactorApi(), FakeEmailLinkApi(),
            FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), hooks, store.signIns,
        )
        val screen = authViewModel(repository, store)

        init {
            registrar.start()
            AccountCleanup(store.signIns, users, hooks, scope).start()
        }

        private var pairs = 0

        /** As the ways in do: one that could not erase what was there signs nobody in. */
        fun signIn() = scope.launch {
            try {
                repository.beginSession(Tokens("a${++pairs}", "r$pairs"))
            } catch (_: SessionNotStoredException) {
            }
        }

        fun keep() = scope.launch {
            store.signIns.boundOr(Unit) {
                hold()
                write { kept = signIn }
            }
        }

        fun close() {
            screen.viewModelScope.cancel()
            scope.cancel()
        }
    }

    @Test
    fun whateverTheOrderNothingIsLeftForTheNextPerson() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        repeat(400) { seed ->
            val random = Random(seed)
            val phone = Phone(this, random, mayFail = seed % 2 == 1)
            runCurrent()
            var confirmedIn: Int? = null
            repeat(40) { step ->
                val at = "seed $seed, step $step"
                val signIn = phone.store.signIns.current
                when (random.nextInt(12)) {
                    0, 1 -> phone.signIn()
                    2, 3 -> if (signIn != null) phone.screen.signOut()
                    4 -> phone.store.session.value?.let { phone.store.rotate(it.tokens.refreshToken, null) }
                    5 -> phone.registrar.onForeground()
                    6 -> {
                        phone.newToken()
                        phone.registrar.onNewToken(phone.token)
                    }
                    7 -> phone.keep()
                    8 -> if (signIn != null) {
                        phone.screen.confirmEmail("token")
                        confirmedIn = signIn
                    }
                    9 -> advanceTimeBy(random.nextLong(6_000))
                    else -> if (phone.held.isNotEmpty()) phone.held.removeAt(random.nextInt(phone.held.size)).complete(Unit)
                }
                runCurrent()
                val now = phone.store.signIns.current
                if (phone.screen.notice.value != null) assertEquals("$at: a notice of another sign-in", confirmedIn, now)
                if (now != null && phone.kept != null) assertEquals("$at: kept of another sign-in", now, phone.kept)
                val owner = phone.owners[phone.token]
                if (now != null && phone.reading == 0 && now !in phone.unheard && owner != null) assertEquals("$at: pushes of another sign-in", now, owner)
                assertEquals(at, phone.repository.isSigningOut, phone.screen.signingOut.value)
            }
            phone.letAllGo()
            advanceTimeBy(60_000)
            runCurrent()
            val at = "seed $seed at the end"
            assertFalse(at, phone.screen.signingOut.value)
            val last = phone.store.signIns.current
            if (last != null && last in phone.unheard) {
                // Its last registration failed: the next launch, front or token sends it again.
            } else if (last != null) {
                assertEquals("$at: the pushes reach who is signed in", last, phone.owners[phone.token])
                assertTrue(at, phone.pushState.registered)
            } else if (!phone.deletionFailed) {
                assertNull("$at: pushes for nobody", phone.owners[phone.token])
                assertFalse(at, phone.pushState.registered)
            }
            phone.close()
            advanceUntilIdle()
        }
    }
}
