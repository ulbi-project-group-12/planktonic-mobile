package app.mobile

import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
}
