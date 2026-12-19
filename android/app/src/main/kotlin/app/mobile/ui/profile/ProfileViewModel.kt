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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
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

    /** The last save and the sign-in it was started in. */
    private data class Save(val signIn: Int?, val state: ProfileSaveState)

    private val lastSave = MutableStateFlow(Save(null, ProfileSaveState()))

    /** Only a save of the current sign-in: an earlier one, also of the same account, neither blocks nor closes the editor. */
    val save: StateFlow<ProfileSaveState> = combine(lastSave, repository.signIns) { last, signIn ->
        if (last.signIn == signIn) last.state else ProfileSaveState()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ProfileSaveState())

    /** The app language an account without a saved one starts from (`en` or `ru`). */
    fun currentLanguage(): String = appLanguage.current()

    fun setTheme(appearance: Appearance) = themeStore.set(appearance)

    /** Null fields are not sent, so a save does not undo a change made meanwhile on the web. */
    fun saveProfile(name: String?, timeZone: String?, locale: String?) {
        val signIn = repository.signIn
        if (busyIn(signIn)) return
        lastSave.value = Save(signIn, ProfileSaveState(busy = true))
        viewModelScope.launch {
            val result = repository.updateProfile(name = name, timeZone = timeZone, locale = locale)
            // A later sign-in may have started its own save: that one stays.
            lastSave.update { if (it.signIn == signIn) Save(signIn, ProfileSaveState(result = result)) else it }
        }
    }

    fun clearSave() {
        if (!busyIn(repository.signIn)) lastSave.value = Save(null, ProfileSaveState())
    }

    private fun busyIn(signIn: Int?) = lastSave.value.let { it.signIn == signIn && it.state.busy }
}
