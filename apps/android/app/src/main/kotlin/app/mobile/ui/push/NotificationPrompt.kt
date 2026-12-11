package app.mobile.ui.push

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.push.PushRegistrar
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Whether the user already answered the notifications card, kept across launches. */
interface NotificationPromptStore {
    val answered: StateFlow<Boolean>

    fun answer()
}

@Singleton
class PreferencesNotificationPromptStore @Inject constructor(@ApplicationContext context: Context) : NotificationPromptStore {
    private val preferences = context.getSharedPreferences("notifications", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(preferences.getBoolean(KEY, false))
    override val answered: StateFlow<Boolean> = state.asStateFlow()

    override fun answer() {
        preferences.edit().putBoolean(KEY, true).apply()
        state.value = true
    }

    private companion object {
        const val KEY = "prompt_answered"
    }
}

@HiltViewModel
class NotificationPromptViewModel @Inject constructor(
    private val store: NotificationPromptStore,
    registrar: PushRegistrar,
) : ViewModel() {
    /** No Firebase project in this build: nothing to turn on. */
    val available: Boolean = registrar.available
    val answered: StateFlow<Boolean> = store.answered

    fun answer() = store.answer()
}

/**
 * Android 13+ asks for POST_NOTIFICATIONS. The system dialog never shows on its own: a card above the
 * conversations says what the notifications are for first, and the dialog follows "Turn on". Either
 * answer is final; the system settings change it later.
 */
@Composable
fun NotificationPrompt(viewModel: NotificationPromptViewModel = viewModel()) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !viewModel.available) return
    val context = LocalContext.current
    val answered by viewModel.answered.collectAsStateWithLifecycle()
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result ->
        granted = result
        viewModel.answer()
    }
    if (granted || answered) return
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.notifications_prompt_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.notifications_prompt_body), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = viewModel::answer) { Text(stringResource(R.string.notifications_prompt_later)) }
                TextButton(onClick = { request.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                    Text(stringResource(R.string.notifications_prompt_enable))
                }
            }
        }
    }
}
