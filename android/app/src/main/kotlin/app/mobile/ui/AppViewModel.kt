package app.mobile.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.data.MobileConfigRepository
import app.mobile.version.AppVersion
import app.mobile.version.UpdateRequirement
import app.mobile.version.updateRequirement
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the app shows at its root, before any feature screen. */
sealed interface AppState {
    /** Room has not answered yet: a blank window for a frame or two. */
    data object Loading : AppState

    /** A staging or prod build made without a domain. */
    data class ConfigurationError(val environment: AppEnvironment) : AppState

    data class UpdateRequired(val requirement: UpdateRequirement) : AppState

    data class Ready(val configuration: AppConfiguration.Ready, val version: AppVersion) : AppState
}

/**
 * The root gate (UL-510): configuration, then the minimum version. The state comes from Room
 * (offline-first); the network only refreshes Room, so a failed refresh keeps the last known answer.
 */
@HiltViewModel
class AppViewModel @Inject constructor(
    configuration: AppConfiguration,
    version: AppVersion,
    private val repository: MobileConfigRepository,
) : ViewModel() {
    val state: StateFlow<AppState> = when (configuration) {
        is AppConfiguration.DomainMissing ->
            MutableStateFlow(AppState.ConfigurationError(configuration.environment)).asStateFlow()
        is AppConfiguration.Ready ->
            repository.config
                .map { config ->
                    updateRequirement(version, config)?.let(AppState::UpdateRequired)
                        ?: AppState.Ready(configuration, version)
                }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppState.Loading)
    }

    init {
        if (configuration is AppConfiguration.Ready) refresh()
    }

    /** Asks the server for its current minimum; offline or failing, the stored one stays. */
    fun refresh() {
        viewModelScope.launch {
            try {
                repository.refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Offline, a timeout or an error answer: Room keeps the last known config.
            }
        }
    }
}
