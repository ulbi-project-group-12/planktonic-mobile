package app.mobile.settings

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The theme the user picked in Settings; `SYSTEM` follows the device's light or dark mode. */
enum class Appearance(val stored: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    fun dark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }

    companion object {
        const val STORAGE_KEY = "appearance"

        fun stored(value: String?): Appearance = entries.firstOrNull { it.stored == value } ?: SYSTEM
    }
}

/** The device-wide choice, independent of the signed-in account and kept across sign-out. */
interface ThemeStore {
    val appearance: StateFlow<Appearance>

    fun set(appearance: Appearance)
}

/**
 * The choice over any synchronous string storage; read once at construction, so the first
 * composition already has the stored theme and no frame paints the other one.
 */
class StoredThemeStore(private val read: () -> String?, private val write: (String) -> Unit) : ThemeStore {
    private val state = MutableStateFlow(Appearance.stored(read()))
    override val appearance: StateFlow<Appearance> = state.asStateFlow()

    override fun set(appearance: Appearance) {
        write(appearance.stored)
        state.value = appearance
    }
}

/** The device storage is SharedPreferences; everything else is [StoredThemeStore], tested on the JVM. */
@Singleton
class PreferencesThemeStore @Inject constructor(@ApplicationContext context: Context) :
    ThemeStore by StoredThemeStore(
        read = { context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(Appearance.STORAGE_KEY, null) },
        write = { value ->
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(Appearance.STORAGE_KEY, value).apply()
        },
    )

private const val FILE = "settings"
