package app.mobile

import app.mobile.api.models.AuthRefresh200Response
import app.mobile.auth.TokenRefresher
import app.mobile.auth.Tokens
import app.mobile.realtime.TokenRealtimeAuth
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenRealtimeAuthTest {
    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val api = FakeRefreshApi { AuthRefresh200Response(accessToken = "a2", refreshToken = "r2") }
    private val auth = TokenRealtimeAuth(store, TokenRefresher(store, api))

    @Test
    fun aRefusedTokenIsRefreshed() = runTest {
        assertEquals("a1", auth.token())
        assertEquals("a2", auth.refresh("a1"))
        assertEquals("a2", auth.token())
    }

    @Test
    fun aConnectionOfTheLastSignInGetsNoTokenOfTheNewOne() = runTest {
        auth.token()
        store.save(Tokens("b1", "s1"))

        assertNull(auth.refresh("a1"))
        assertEquals(emptyList<String?>(), api.sent)
        assertEquals(Tokens("b1", "s1"), store.tokens.value)
    }
}
