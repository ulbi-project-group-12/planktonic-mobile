package app.mobile

import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.ui.AppState
import app.mobile.ui.AppViewModel
import app.mobile.version.AppVersion
import app.mobile.version.MobileConfig
import app.mobile.version.UpdateRequirement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest {
    private val dev = AppConfiguration.Ready(AppEnvironment.DEV, "http://10.0.2.2:3001")
    private val version = AppVersion(1, 2, 0)

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun readyWhenTheAppMeetsTheMinimum() = runTest {
        val repository = FakeMobileConfigRepository().apply { onRefresh = { MobileConfig("1.0.0", null) } }
        val viewModel = AppViewModel(dev, version, repository)
        viewModel.state.launchIn(backgroundScope)
        advanceUntilIdle()

        assertEquals(1, repository.refreshes)
        assertEquals(AppState.Ready(dev, version), viewModel.state.value)
    }

    @Test
    fun updateRequiredWhenTheServerRaisesTheMinimum() = runTest {
        val repository = FakeMobileConfigRepository(MobileConfig("1.0.0", null))
        repository.onRefresh = { MobileConfig("1.3.0", "https://store/app") }
        val viewModel = AppViewModel(dev, version, repository)
        viewModel.state.launchIn(backgroundScope)
        advanceUntilIdle()

        assertEquals(
            AppState.UpdateRequired(UpdateRequirement(AppVersion(1, 3, 0), "https://store/app")),
            viewModel.state.value,
        )
    }

    @Test
    fun offlineTheStoredMinimumStillApplies() = runTest {
        val repository = FakeMobileConfigRepository(MobileConfig("2.0.0", null))
        repository.onRefresh = { throw IOException("offline") }
        val viewModel = AppViewModel(dev, version, repository)
        viewModel.state.launchIn(backgroundScope)
        advanceUntilIdle()

        assertEquals(AppState.UpdateRequired(UpdateRequirement(AppVersion(2, 0, 0), null)), viewModel.state.value)
    }

    @Test
    fun aBuildWithoutADomainStopsAtTheConfigurationErrorAndNeverCallsTheServer() = runTest {
        val repository = FakeMobileConfigRepository()
        val viewModel = AppViewModel(AppConfiguration.DomainMissing(AppEnvironment.PROD), version, repository)
        advanceUntilIdle()

        assertEquals(0, repository.refreshes)
        assertEquals(AppState.ConfigurationError(AppEnvironment.PROD), viewModel.state.value)
    }
}
