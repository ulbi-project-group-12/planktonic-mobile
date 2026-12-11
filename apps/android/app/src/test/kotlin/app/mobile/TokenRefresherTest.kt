package app.mobile

import app.mobile.api.models.AuthRefresh200Response
import app.mobile.auth.TokenRefresher
import app.mobile.auth.Tokens
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class TokenRefresherTest {
    @Test
    fun rotatesThePairAndReturnsTheNewAccessToken() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { AuthRefresh200Response(accessToken = "a2", refreshToken = "r2") }

        assertEquals("a2", TokenRefresher(store, api).refresh("a1"))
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

        val results = List(5) { async { refresher.refresh("a1") } }
        gate.complete(Unit)

        assertEquals(List(5) { "a2" }, results.awaitAll())
        // The rotated r1 is sent once: a second send would be a reuse and end the session.
        assertEquals(listOf<String?>("r1"), api.sent)
    }

    @Test
    fun aTokenAlreadyReplacedIsReusedWithoutAnotherRefresh() = runTest {
        val store = MemoryTokenStore(Tokens("a2", "r2"))
        val api = FakeRefreshApi { error("must not refresh") }

        assertEquals("a2", TokenRefresher(store, api).refresh("a1"))
        assertEquals(emptyList<String?>(), api.sent)
    }

    @Test
    fun aRejectedRefreshEndsTheSession() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { throw httpError(401, """{"statusCode":401,"code":"auth.unauthorized"}""") }

        assertNull(TokenRefresher(store, api).refresh("a1"))
        assertNull(store.tokens.value)
    }

    @Test
    fun offlineOrAServerErrorKeepsTheSessionForTheNextAttempt() = runTest {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { throw IOException("offline") }
        val refresher = TokenRefresher(store, api)

        assertNull(refresher.refresh("a1"))
        api.answer = { throw httpError(503) }
        assertNull(refresher.refresh("a1"))
        assertEquals(Tokens("a1", "r1"), store.tokens.value)
    }

    @Test
    fun signedOutNeverRefreshes() = runTest {
        val api = FakeRefreshApi { error("must not refresh") }
        assertNull(TokenRefresher(MemoryTokenStore(), api).refresh("a1"))
    }
}
