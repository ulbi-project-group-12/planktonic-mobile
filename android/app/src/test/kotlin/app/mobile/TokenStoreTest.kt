package app.mobile

import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.SecretCipher
import app.mobile.auth.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException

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

    private val preferences = FakePreferences()

    private fun nextProcess(cipher: SecretCipher = this.cipher): EncryptedTokenStore {
        preferences.restart()
        return EncryptedTokenStore(cipher, preferences.file("tokens"), preferences.file("signed_out"))
    }

    /** The process ended right after "Sign out" was noted. */
    private fun aNotedSignOut() = nextProcess().run {
        save(Tokens("a", "r"))
        noteSignOut()
    }

    /** Each condition alone, whatever the callers checked before. */
    @Test
    fun onlyAMessageOfThisSignInAndItsUserMayLeave() {
        val store = nextProcess()
        store.save(Tokens("a", "r"))
        val signIn = checkNotNull(store.session.value).signInId
        assertFalse("the user is not known", store.mayLeave("ada", signIn))
        store.noteUser("ada")
        assertTrue(store.mayLeave("ada", signIn))
        assertTrue("from before the id was stored", store.mayLeave("ada", null))
        assertFalse("another author", store.mayLeave("bob", signIn))
        assertFalse("another sign-in", store.mayLeave("ada", "older"))
        store.noteSignOut()
        assertFalse("signed out of", store.mayLeave("ada", signIn))
        store.save(null)
        assertFalse("no session", store.mayLeave("ada", signIn))
    }

    @Test
    fun aProfileDoesNotReplaceTheUserThatTheTokenNames() {
        val store = nextProcess()
        store.save(Tokens(token(ME), "r"))
        store.noteUser("bob")
        assertEquals("$ME", store.user.value)
    }

    @Test
    fun aNoteStaysAsLongAsItsPairMayBeOnDisk() {
        aNotedSignOut()
        preferences.broken = "tokens"
        repeat(3) {
            val store = nextProcess()
            assertNull("start $it", store.session.value)
            store.forgetEarlierSignOuts()
        }

        preferences.broken = null
        nextProcess().forgetEarlierSignOuts()
        nextProcess().run { assertEquals(null to emptySet<Any>(), session.value to signedOut) }
    }

    @Test
    fun aPairThatCouldNotBeRemovedGoesBeforeItsNote() {
        aNotedSignOut()
        preferences.failing = 1
        nextProcess().forgetEarlierSignOuts()
        nextProcess().run { assertEquals(null to emptySet<Any>(), session.value to signedOut) }

        // The last of the commits fails: only the note is left, and covers no later sign-in.
        aNotedSignOut()
        nextProcess().run {
            preferences.failing = 1
            forgetEarlierSignOuts()
        }
        nextProcess().run {
            assertEquals(null to 1, session.value to signedOut.size)
            save(Tokens("b", "s"))
        }
        assertEquals(Tokens("b", "s"), nextProcess().tokens.value)
    }

    /** The key does not answer in one process, and does in the next. */
    @Test
    fun aPairThatCouldNotBeReadKeepsItsNoteToo() {
        aNotedSignOut()
        preferences.broken = "tokens"
        val locked = object : SecretCipher by cipher {
            override fun decrypt(sealed: ByteArray) = throw GeneralSecurityException("no key")
        }
        nextProcess(locked).forgetEarlierSignOuts()
        assertNull(nextProcess().session.value)
    }

    /** The new pair is not on disk either, so the old one may be: this process cannot tell the note is done with. */
    @Test
    fun aNoteStaysWhenALaterSignInDidNotReachTheDisk() {
        aNotedSignOut()
        preferences.broken = "tokens"
        nextProcess().run {
            save(Tokens("b", "s"))
            forgetEarlierSignOuts()
            assertEquals("the sign-in goes on", Tokens("b", "s"), tokens.value)
        }
        assertNull(nextProcess().session.value)
    }

    @Test
    fun aLaterSignInOutlivesTheRemovalThatFailedBeforeIt() {
        for (saved in listOf(true, false)) {
            aNotedSignOut()
            preferences.failing = if (saved) 1 else 2
            nextProcess().run {
                save(Tokens("b", "s"))
                forgetEarlierSignOuts()
            }
            nextProcess().run { assertEquals("$saved", Tokens("b", "s") to emptySet<Any>(), tokens.value to signedOut) }
        }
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
