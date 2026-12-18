package app.mobile

import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.StoredSession
import app.mobile.auth.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenStoreTest {
    private val cipher = FakeCipher()

    @Test
    fun aSavedPairIsEncryptedAndReadBackByTheNextProcess() {
        val file = MemorySecretFile()
        EncryptedTokenStore(cipher, file).save(Tokens("access-1", "refresh-1"))

        val stored = String(checkNotNull(file.bytes))
        assertFalse("the file never holds the token in clear", stored.contains("refresh-1"))
        assertEquals(Tokens("access-1", "refresh-1"), EncryptedTokenStore(cipher, file).tokens.value)
    }

    @Test
    fun signingOutErasesThePersistedPair() {
        val file = MemorySecretFile()
        val store = EncryptedTokenStore(cipher, file)
        store.save(Tokens("a", "r"))
        store.save(null)

        assertNull(file.bytes)
        assertNull(store.tokens.value)
    }

    @Test
    fun dataTheKeyCannotOpenIsASignedOutStartNotACrash() {
        val file = MemorySecretFile(byteArrayOf(1, 2, 3))
        val store = EncryptedTokenStore(cipher, file)

        assertNull(store.tokens.value)
        assertNull(file.bytes)
    }

    @Test
    fun rotationKeepsTheSignInAndIsPersisted() {
        val file = MemorySecretFile()
        val store = EncryptedTokenStore(cipher, file)
        store.save(Tokens("a1", "r1"))
        val signIn = store.session.value?.signIn

        assertTrue(store.rotate("r1", Tokens("a2", "r2")))

        assertEquals(StoredSession(Tokens("a2", "r2"), checkNotNull(signIn)), store.session.value)
        assertEquals(Tokens("a2", "r2"), store.tokens.value)
        assertEquals(Tokens("a2", "r2"), EncryptedTokenStore(cipher, file).tokens.value)
    }

    @Test
    fun aStaleRefreshTokenRotatesNothing() {
        val file = MemorySecretFile()
        val store = EncryptedTokenStore(cipher, file)
        store.save(Tokens("b1", "s1"))

        assertFalse(store.rotate("r1", Tokens("a2", "r2")))
        assertFalse(store.rotate("r1", null))

        assertEquals(Tokens("b1", "s1"), store.tokens.value)
        assertEquals(Tokens("b1", "s1"), EncryptedTokenStore(cipher, file).tokens.value)
    }

    @Test
    fun everySaveIsANewSignIn() {
        val store = EncryptedTokenStore(cipher, MemorySecretFile())
        store.save(Tokens("a1", "r1"))
        val first = checkNotNull(store.session.value).signIn
        store.save(null)
        assertNull(store.session.value)
        store.save(Tokens("a1", "r1"))

        assertTrue(checkNotNull(store.session.value).signIn > first)
    }
}
