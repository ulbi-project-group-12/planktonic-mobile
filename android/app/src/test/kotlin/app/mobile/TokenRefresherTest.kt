package app.mobile

import app.mobile.api.models.AuthRefresh200Response
import app.mobile.auth.StoredSession
import app.mobile.auth.TokenRefresher
import app.mobile.auth.Tokens
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class TokenRefresherTest {
    @Test
    fun rotatesThePairAndReturnsTheNewAccessToken() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { AuthRefresh200Response(accessToken = "a2", refreshToken = "r2") }

        assertEquals("a2", TokenRefresher(store, api).refresh(store.current))
        assertEquals(listOf<String?>("r1"), api.sent)
        assertEquals(Tokens("a2", "r2"), store.tokens.value)
    }

    @Test
    fun parallel401sShareOneRefresh() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val gate = CompletableDeferred<Unit>()
        val api = FakeRefreshApi {
            gate.await()
            AuthRefresh200Response(accessToken = "a2", refreshToken = "r2")
        }
        val refresher = TokenRefresher(store, api)
        val signed = store.current

        val results = List(5) { async { refresher.refresh(signed) } }
        gate.complete(Unit)

        assertEquals(List(5) { "a2" }, results.awaitAll())
        // The rotated r1 is sent once: a second send would be a reuse and end the session.
        assertEquals(listOf<String?>("r1"), api.sent)
    }

    @Test
    fun callsThatWaitedForAFailedRefreshDoNotRepeatIt() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val gate = CompletableDeferred<Unit>()
        val api = FakeRefreshApi {
            gate.await()
            throw IOException("the answer was lost")
        }
        val refresher = TokenRefresher(store, api)
        val signed = store.current

        val waiting = List(5) { async { refresher.refresh(signed) } }
        runCurrent()
        gate.complete(Unit)

        assertEquals(List(5) { null }, waiting.awaitAll())
        assertEquals(listOf<String?>("r1"), api.sent)
        assertEquals(Tokens("a1", "r1"), store.tokens.value)

        // A call that comes later tries again.
        api.answer = { AuthRefresh200Response(accessToken = "a2", refreshToken = "r2") }
        assertEquals("a2", refresher.refresh(signed))
    }

    @Test
    fun aTokenAlreadyReplacedIsReusedWithoutAnotherRefresh() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val signed = store.current
        store.rotate("r1", Tokens("a2", "r2"))
        val api = FakeRefreshApi { error("must not refresh") }

        assertEquals("a2", TokenRefresher(store, api).refresh(signed))
        assertEquals(emptyList<String?>(), api.sent)
    }

    @Test
    fun aRejectedRefreshEndsTheSession() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { throw httpError(401, """{"statusCode":401,"code":"auth.unauthorized"}""") }

        assertNull(TokenRefresher(store, api).refresh(store.current))
        assertNull(store.tokens.value)
    }

    @Test
    fun offlineOrAServerErrorKeepsTheSessionForTheNextAttempt() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { throw IOException("offline") }
        val refresher = TokenRefresher(store, api)
        val signed = store.current

        assertNull(refresher.refresh(signed))
        api.answer = { throw httpError(503) }
        assertNull(refresher.refresh(signed))
        assertEquals(Tokens("a1", "r1"), store.tokens.value)
    }

    @Test
    fun signedOutNeverRefreshes() = runTest {
        val api = FakeRefreshApi { error("must not refresh") }
        assertNull(TokenRefresher(MemoryTokenStore(), api).refresh(StoredSession(Tokens("a1", "r1"), 0)))
    }

    @Test
    fun aLate401OfAnEarlierSignInGetsNothingFromTheNewOne() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val old = store.current
        store.save(Tokens("b1", "s1"))
        val api = FakeRefreshApi { error("must not refresh") }

        assertNull(TokenRefresher(store, api).refresh(old))
        assertEquals(Tokens("b1", "s1"), store.tokens.value)
    }

    @Test
    fun aRefreshThatEndsAfterANewSignInChangesNothing() = runTest {
        val outcomes = listOf<() -> AuthRefresh200Response>(
            { AuthRefresh200Response(accessToken = "a2", refreshToken = "r2") },
            { AuthRefresh200Response(accessToken = "a2", refreshToken = null) },
            { throw httpError(401) },
            { throw httpError(400) },
        )
        for (outcome in outcomes) {
            val store = MemoryTokenStore(Tokens("a1", "r1"))
            val api = FakeRefreshApi {
                store.save(Tokens("b1", "s1"))
                outcome()
            }

            assertNull(TokenRefresher(store, api).refresh(store.current))
            assertEquals(Tokens("b1", "s1"), store.tokens.value)
        }
    }

    @Test
    fun aRefreshThatEndsAfterASignOutDoesNotBringTheSessionBack() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi {
            store.save(null)
            AuthRefresh200Response(accessToken = "a2", refreshToken = "r2")
        }

        assertNull(TokenRefresher(store, api).refresh(store.current))
        assertNull(store.tokens.value)
    }

    @Test
    fun aSlowRefreshOfTheLastSignInDoesNotHoldUpTheNewOne() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val gate = CompletableDeferred<Unit>()
        val api = FakeRefreshApi { sent ->
            if (sent == "r1") gate.await()
            AuthRefresh200Response(accessToken = "new-$sent", refreshToken = "next-$sent")
        }
        val refresher = TokenRefresher(store, api)
        val old = store.current
        val slow = async { refresher.refresh(old) }
        runCurrent()
        store.save(Tokens("b1", "s1"))
        val fresh = async { refresher.refresh(store.current) }
        runCurrent()

        assertTrue("the new sign-in waits for the old one", fresh.isCompleted)
        assertEquals("new-s1", fresh.await())
        gate.complete(Unit)
        assertNull(slow.await())
        assertEquals(Tokens("new-s1", "next-s1"), store.tokens.value)
    }
}
