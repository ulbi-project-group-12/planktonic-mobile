package app.mobile.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.config.AppConfiguration
import app.mobile.version.AppVersion
import app.mobile.profile.AppLanguage
import app.mobile.settings.Appearance
import app.mobile.settings.ThemeStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One profile save at a time; [result] keeps Success once so the editor can close itself. */
data class ProfileSaveState(val busy: Boolean = false, val result: AuthResult? = null)

@HiltViewModel
class ProfileViewModel @Inject constructor(
    private val repository: AuthRepository,
    private val themeStore: ThemeStore,
    private val appLanguage: AppLanguage,
    configuration: AppConfiguration,
    version: AppVersion,
) : ViewModel() {
    /** The About lines of the settings screen; a build without a server never reaches the session. */
    val server: String? = (configuration as? AppConfiguration.Ready)?.apiBaseUrl
    val environment = configuration.environment
    val versionText: String = version.toString()
    val theme: StateFlow<Appearance> = themeStore.appearance
    val perAppLanguageSupported: Boolean get() = appLanguage.perAppSupported

    private val saveState = MutableStateFlow(ProfileSaveState())
    val save: StateFlow<ProfileSaveState> = saveState.asStateFlow()

    /** The app language an account without a saved one starts from (`en` or `ru`). */
    fun currentLanguage(): String = appLanguage.current()

    fun setTheme(appearance: Appearance) = themeStore.set(appearance)

    /** Null fields are not sent, so a save does not undo a change made meanwhile on the web. */
    fun saveProfile(name: String?, timeZone: String?, locale: String?) {
        if (saveState.value.busy) return
        saveState.value = ProfileSaveState(busy = true)
        val signIn = repository.signIn
        viewModelScope.launch {
            val result = repository.updateProfile(name = name, timeZone = timeZone, locale = locale)
            // Signed out and in again meanwhile: the result is not for the editor open now.
            saveState.value = ProfileSaveState(result = result.takeIf { repository.signIn == signIn })
        }
    }

    fun clearSave() {
        if (!saveState.value.busy) saveState.value = ProfileSaveState()
    }
}
