package app.mobile.profile

import android.app.LocaleManager
import android.content.Context
import android.annotation.SuppressLint
import android.os.Build
import android.os.LocaleList
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** The app's en/ru language and the marker that tells a change in the system settings from a server one. */
interface AppLanguage {
    /** Android 13+ has per-app languages; below it the app can only follow the device. */
    val perAppSupported: Boolean

    /** Android 13+ and the user (or this app) has an app-specific language set. */
    val explicitChoice: Boolean

    /** `en` or `ru`: the language the app's own resources are using, never the unsupported device one. */
    fun current(): String

    /** Applies a known profile language where the platform has per-app languages. */
    fun apply(language: String)

    /**
     * The app language the last sync left here. One for the device, not per account: the app language
     * is shared, so one set for an account must not look like the next account's own choice.
     */
    fun lastSynced(): String?

    /**
     * Whether the app had a language of its own ([explicitChoice]) at that sync. The app itself
     * never clears it, so one set or cleared since is the user's doing, even when the language stays
     * the same. Null for a marker of an older version.
     */
    fun lastSyncedExplicit(): Boolean?

    fun markSynced(language: String, explicit: Boolean)

    companion object {
        fun isKnown(language: String): Boolean = language == "en" || language == "ru"

        /** The first supported language in priority order; English is the app's fallback. */
        fun supported(languages: List<String?>): String =
            languages.firstOrNull { it == "en" || it == "ru" } ?: "en"

        fun supported(locales: LocaleList): String =
            supported((0 until locales.size()).map { locales.get(it)?.language })
    }
}

/** Android 13's LocaleManager for the app language; a private preferences file for the marker. */
@Singleton
class AndroidAppLanguage @Inject constructor(@ApplicationContext private val context: Context) : AppLanguage {
    private val preferences = context.getSharedPreferences("profile_language", Context.MODE_PRIVATE)

    override val perAppSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    // Null below Android 13, where an app cannot have a language of its own.
    private val system: SystemLocales? = if (perAppSupported) SystemLocales(context) else null

    override val explicitChoice: Boolean
        get() = system?.explicit == true

    override fun current(): String {
        val appLocales = system?.locales
        val locales = if (appLocales != null) appLocales else context.resources.configuration.locales
        return AppLanguage.supported(locales)
    }

    override fun apply(language: String) {
        if (!perAppSupported || !AppLanguage.isKnown(language)) return
        system?.set(language)
    }

    /** The per-app language API that exists from Android 13 on; only built when [perAppSupported]. */
    @SuppressLint("NewApi")
    private class SystemLocales(context: Context) {
        private val manager = context.getSystemService(LocaleManager::class.java)

        /** The app's own languages, or null when none is set and the app follows the device. */
        val locales: LocaleList?
            get() = manager.applicationLocales?.takeUnless { it.isEmpty }

        val explicit: Boolean
            get() = manager.applicationLocales?.isEmpty == false

        fun set(language: String) {
            manager.setApplicationLocales(LocaleList.forLanguageTags(language))
        }
    }

    override fun lastSynced(): String? = preferences.getString(SYNCED, null)

    override fun lastSyncedExplicit(): Boolean? =
        if (preferences.contains(SYNCED_EXPLICIT)) preferences.getBoolean(SYNCED_EXPLICIT, false) else null

    override fun markSynced(language: String, explicit: Boolean) {
        preferences.edit().putString(SYNCED, language).putBoolean(SYNCED_EXPLICIT, explicit).apply()
    }

    private companion object {
        const val SYNCED = "synced"
        const val SYNCED_EXPLICIT = "synced_explicit"
    }
}
