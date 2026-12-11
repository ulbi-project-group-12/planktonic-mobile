package app.mobile.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.security.GeneralSecurityException
import java.security.KeyStore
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

    fun save(tokens: Tokens?)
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
) : TokenStore {
    @Inject
    constructor(@ApplicationContext context: Context) : this(KeystoreCipher(), PreferencesSecretFile(context))

    private val state = MutableStateFlow(load())
    override val tokens: StateFlow<Tokens?> = state.asStateFlow()

    @Synchronized
    override fun save(tokens: Tokens?) {
        file.write(tokens?.let { cipher.encrypt(json.encodeToString(Tokens.serializer(), it).toByteArray()) })
        state.value = tokens
    }

    private fun load(): Tokens? {
        val sealed = file.read() ?: return null
        return try {
            json.decodeFromString(Tokens.serializer(), cipher.decrypt(sealed).decodeToString())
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
