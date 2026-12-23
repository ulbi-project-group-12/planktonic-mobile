package app.mobile

import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenStoreTest {
    private val cipher = FakeCipher()

    @Test
    fun aSavedPairIsEncryptedAndReadBackByTheNextProcess() {
        val file = MemorySecretFile()
        EncryptedTokenStore(cipher, file, MemorySecretFile()).save(Tokens("access-1", "refresh-1"))

        val stored = String(checkNotNull(file.bytes))
        assertFalse("the file never holds the token in clear", stored.contains("refresh-1"))
        assertEquals(Tokens("access-1", "refresh-1"), EncryptedTokenStore(cipher, file, MemorySecretFile()).tokens.value)
    }

    @Test
    fun signingOutErasesThePersistedPair() {
        val file = MemorySecretFile()
        val store = EncryptedTokenStore(cipher, file, MemorySecretFile())
        store.save(Tokens("a", "r"))
        store.save(null)

        assertNull(file.bytes)
        assertNull(store.tokens.value)
    }

    @Test
    fun dataTheKeyCannotOpenIsASignedOutStartNotACrash() {
        val file = MemorySecretFile(byteArrayOf(1, 2, 3))
        val store = EncryptedTokenStore(cipher, file, MemorySecretFile())

        assertNull(store.tokens.value)
        assertNull(file.bytes)
    }

    @Test
    fun rotationKeepsTheSignInAndIsPersisted() {
        val file = MemorySecretFile()
        val store = EncryptedTokenStore(cipher, file, MemorySecretFile())
        store.save(Tokens("a1", "r1"))
        val before = checkNotNull(store.session.value)

        assertTrue(store.rotate("r1", Tokens("a2", "r2")))

        assertEquals(before.copy(tokens = Tokens("a2", "r2")), store.session.value)
        assertEquals(Tokens("a2", "r2"), store.tokens.value)
        assertEquals(Tokens("a2", "r2"), EncryptedTokenStore(cipher, file, MemorySecretFile()).tokens.value)
    }

    @Test
    fun theIdOfASignInOutlivesTheProcessAndEndsWithIt() {
        val file = MemorySecretFile()
        val store = EncryptedTokenStore(cipher, file, MemorySecretFile())
        store.save(Tokens("a1", "r1"))
        val first = checkNotNull(store.session.value).signInId
        store.rotate("r1", Tokens("a2", "r2"))
        assertEquals(first, EncryptedTokenStore(cipher, file, MemorySecretFile()).session.value?.signInId)

        store.save(null)
        store.save(Tokens("a3", "r3"))
        assertNotEquals(first, EncryptedTokenStore(cipher, file, MemorySecretFile()).session.value?.signInId)
    }

    @Test
    fun aPairStoredWithoutAnIdStillSignsIn() {
        val file = MemorySecretFile(cipher.encrypt("""{"accessToken":"a","refreshToken":"r"}""".toByteArray()))
        val store = EncryptedTokenStore(cipher, file, MemorySecretFile())
        assertEquals(Tokens("a", "r"), store.tokens.value)
        assertTrue(store.rotate("r", Tokens("a2", "r2")))
        assertEquals(store.session.value, EncryptedTokenStore(cipher, file, MemorySecretFile()).session.value)
        store.save(Tokens("a3", "r3"))
        assertNotEquals("", store.session.value?.signInId)
    }

    @Test
    fun aStaleRefreshTokenRotatesNothing() {
        val file = MemorySecretFile()
        val store = EncryptedTokenStore(cipher, file, MemorySecretFile())
        store.save(Tokens("b1", "s1"))

        assertFalse(store.rotate("r1", Tokens("a2", "r2")))
        assertFalse(store.rotate("r1", null))

        assertEquals(Tokens("b1", "s1"), store.tokens.value)
        assertEquals(Tokens("b1", "s1"), EncryptedTokenStore(cipher, file, MemorySecretFile()).tokens.value)
    }

    @Test
    fun everySaveIsANewSignIn() {
        val store = EncryptedTokenStore(cipher, MemorySecretFile(), MemorySecretFile())
        store.save(Tokens("a1", "r1"))
        val first = checkNotNull(store.session.value).signIn
        store.save(null)
        assertNull(store.session.value)
        store.save(Tokens("a1", "r1"))

        assertTrue(checkNotNull(store.session.value).signIn > first)
    }
}
