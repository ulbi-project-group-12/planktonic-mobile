package app.mobile.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Where the token pair lives (UL-511). [tokens] is the in-memory copy every request reads; [save]
 * replaces it and the persisted copy together, so a rotated pair is never half-written.
 */
interface TokenStore {
    val tokens: StateFlow<Tokens?>

    /** The pair with its sign-in, read together; null when signed out. Never older than [tokens]. */
    val session: StateFlow<StoredSession?>

    /** Starts a new sign-in with this pair; null signs out. */
    fun save(tokens: Tokens?)

    /**
     * The outcome of a refresh: replaces the pair within the same sign-in, or removes it with null.
     * Does nothing and returns false unless [refreshToken] is still the stored one.
     */
    fun rotate(refreshToken: String, tokens: Tokens?): Boolean

    /** The sign-in of [session], or the one before when there is none; null when this process had none. */
    val last: LastSignIn?

    /**
     * The sign-ins ([StoredSession.signInId]) the person signed out of. What was written in one of them is to be
     * erased, whatever else happens; an id is never used again, so an old one covers nothing later (UL-876).
     */
    val signedOut: Set<String>

    /** The person signs out of [last]: noted before anything else is done for it, and also for the next process. */
    fun noteSignOut(): LastSignIn?

    /** Everything written in the sign-ins that earlier processes noted is erased. */
    fun forgetEarlierSignOuts()
}

/** Encrypts and decrypts a small secret; the Keystore in the app, a fake in tests. */
interface SecretCipher {
    fun encrypt(plain: ByteArray): ByteArray

    /** Throws [GeneralSecurityException] when the key is gone or the data was not made by it. */
    fun decrypt(sealed: ByteArray): ByteArray
}

/** Persists bytes under one name; SharedPreferences in the app, a map in tests. */
interface SecretFile {
    fun read(): ByteArray?

    fun write(bytes: ByteArray?)
}

/** The persisted form. A pair stored before it had an id keeps the empty one until the next sign-in. */
@Serializable
private class StoredTokens(val accessToken: String, val refreshToken: String, val signInId: String = "")

/**
 * The token pair encrypted with a non-exportable AES key in the Android Keystore, the ciphertext in
 * a private preferences file. EncryptedSharedPreferences (androidx.security-crypto) is deprecated,
 * so this uses the platform Keystore directly and needs no library. Backups are off
 * (allowBackup=false), and a pair that no longer decrypts (key lost after a restore or a lock-screen
 * reset) counts as signed out rather than a crash.
 */
@Singleton
class EncryptedTokenStore(
    private val cipher: SecretCipher,
    private val file: SecretFile,
    private val signedOutFile: SecretFile,
) : TokenStore {
    @Inject
    constructor(@ApplicationContext context: Context) : this(KeystoreCipher(), PreferencesSecretFile(context), PreferencesSecretFile(context, "signed_out"))

    // One preferences file holds both: whenever the end of a session is on disk, so is the note before it.
    private val earlier = signedOutFile.read()?.decodeToString()?.split('\n')?.toSet().orEmpty()

    @Volatile
    override var signedOut: Set<String> = earlier
        private set

    private var signIn = 0
    private val sessionState = MutableStateFlow(load()?.let { StoredSession(Tokens(it.accessToken, it.refreshToken), signIn, it.signInId) })
    override val session: StateFlow<StoredSession?> = sessionState.asStateFlow()
    private val tokensState = MutableStateFlow(sessionState.value?.tokens)
    override val tokens: StateFlow<Tokens?> = tokensState.asStateFlow()

    @Volatile
    override var last: LastSignIn? = sessionState.value?.let(::lastOf)
        private set

    @Synchronized
    override fun save(tokens: Tokens?) {
        store(tokens, signIn + 1, UUID.randomUUID().toString())
    }

    @Synchronized
    override fun rotate(refreshToken: String, tokens: Tokens?): Boolean {
        val session = sessionState.value?.takeIf { it.tokens.refreshToken == refreshToken } ?: return false
        store(tokens, signIn, session.signInId)
        return true
    }

    @Synchronized
    override fun noteSignOut(): LastSignIn? = last?.also { note(signedOut + it.id) }

    @Synchronized
    override fun forgetEarlierSignOuts() {
        if (signedOut.any { it in earlier }) note(signedOut - earlier)
    }

    private fun note(ids: Set<String>) {
        signedOut = ids
        signedOutFile.write(ids.takeIf { it.isNotEmpty() }?.joinToString("\n")?.toByteArray())
    }

    private fun lastOf(session: StoredSession) = LastSignIn(session.signIn, session.signInId, tokenUserId(session.tokens.accessToken))

    private fun store(tokens: Tokens?, signIn: Int, signInId: String) {
        val stored = tokens?.let { StoredTokens(it.accessToken, it.refreshToken, signInId) }
        file.write(stored?.let { cipher.encrypt(json.encodeToString(StoredTokens.serializer(), it).toByteArray()) })
        this.signIn = signIn
        val session = tokens?.let { StoredSession(it, signIn, signInId) }
        sessionState.value = session
        // After it: what is asked in between is still the former user's.
        if (session != null) last = lastOf(session)
        tokensState.value = tokens
    }

    private fun load(): StoredTokens? {
        val sealed = file.read() ?: return null
        return try {
            // The process ended in the middle of a sign-out: it is finished here.
            json.decodeFromString(StoredTokens.serializer(), cipher.decrypt(sealed).decodeToString()).takeIf { it.signInId !in earlier }
                .also { if (it == null) file.write(null) }
        } catch (_: GeneralSecurityException) {
            file.write(null)
            null
        } catch (_: IllegalArgumentException) {
            file.write(null)
            null
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** AES-256-GCM with a key that never leaves the Keystore. Output: 12-byte IV, then the ciphertext. */
class KeystoreCipher : SecretCipher {
    private val keyStore: KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun key(): SecretKey =
        (keyStore.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            .apply {
                init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
            }.generateKey()

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(sealed: ByteArray): ByteArray {
        if (sealed.size <= IV_BYTES) throw GeneralSecurityException("sealed data too short")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "session_tokens"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** One Base64 value in a private preferences file; commit() so a rotated pair survives a kill. */
class PreferencesSecretFile(context: Context, private val key: String = KEY) : SecretFile {
    private val preferences = context.getSharedPreferences("session", Context.MODE_PRIVATE)

    override fun read(): ByteArray? =
        preferences.getString(key, null)?.let {
            try {
                Base64.decode(it, Base64.NO_WRAP)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

    override fun write(bytes: ByteArray?) {
        preferences.edit().apply {
            if (bytes == null) remove(key) else putString(key, Base64.encodeToString(bytes, Base64.NO_WRAP))
        }.commit()
    }

    private companion object {
        const val KEY = "tokens"
    }
}
