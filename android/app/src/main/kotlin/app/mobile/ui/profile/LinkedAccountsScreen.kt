package app.mobile.ui.profile

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.auth.LinkStep
import app.mobile.auth.LinkedAccount
import app.mobile.auth.LinkedAccounts
import app.mobile.auth.LinkedAccountsFailure
import app.mobile.auth.LinkedAccountsQuestion
import app.mobile.auth.LinkedAccountsState
import app.mobile.ui.auth.BrowserHost
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

/** Hands the screen the process's [LinkedAccounts], which outlives it. */
@HiltViewModel
class LinkedAccountsViewModel @Inject constructor(val accounts: LinkedAccounts) : ViewModel()

/** The external accounts the user can sign in with (UL-721), as iOS's LinkedAccountsView: GitHub today. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkedAccountsScreen(accounts: LinkedAccounts, onBack: () -> Unit) {
    val state by accounts.state.collectAsStateWithLifecycle()
    val signIn by accounts.signIn.collectAsStateWithLifecycle(null)
    val activity = LocalActivity.current
    LaunchedEffect(signIn) { accounts.enter() }
    DisposableEffect(accounts) {
        // An activity that goes without finishing is not left: rotated, or destroyed under GitHub's page.
        onDispose {
            val comesBack = activity is LifecycleOwner && activity.lifecycle.currentState == Lifecycle.State.DESTROYED && !activity.isFinishing
            if (!comesBack) accounts.leave()
        }
    }
    BrowserHost(state.openInBrowser, accounts::onBrowserOpened, accounts::onBrowserMissing, accounts::onResumed)
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { BarTitle(R.string.linked_accounts_title) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        PullToRefreshBox(
            isRefreshing = state.loading && state.loaded && state.step == LinkStep.IDLE,
            onRefresh = accounts::reload,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).padding(bottom = BelowContent),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(
                        stringResource(R.string.linked_accounts_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    state.actionFailure?.let { Failure(R.string.linked_accounts_action_failed, it) }
                    if (state.cancelled) {
                        Text(
                            stringResource(R.string.linked_accounts_cancelled),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.shownWith(Unit),
                        )
                    }
                    if (state.loaded) {
                        GitHubCard(state, accounts)
                    } else if (state.loadFailure == null) {
                        Progress(R.string.linked_accounts_loading, Modifier.align(Alignment.CenterHorizontally))
                    }
                    state.loadFailure?.let {
                        Failure(R.string.linked_accounts_load_failed, it)
                        OutlinedButton(onClick = accounts::reload, enabled = !state.loading, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.action_retry))
                        }
                    }
                }
            }
        }
    }
    when (state.question) {
        LinkedAccountsQuestion.REPLACE -> Question(
            R.string.linked_accounts_replace_title,
            R.string.linked_accounts_replace_body,
            R.string.linked_accounts_replace,
            destructive = false,
            onConfirm = { accounts.confirm(LinkedAccountsQuestion.REPLACE) },
            onDismiss = accounts::dismissQuestion,
        )
        LinkedAccountsQuestion.UNLINK -> Question(
            R.string.linked_accounts_unlink_title,
            R.string.linked_accounts_unlink_body,
            R.string.linked_accounts_unlink,
            destructive = true,
            onConfirm = { accounts.confirm(LinkedAccountsQuestion.UNLINK) },
            onDismiss = accounts::dismissQuestion,
        )
        null -> Unit
    }
}

@Composable
private fun GitHubCard(state: LinkedAccountsState, accounts: LinkedAccounts) {
    val account = state.github
    val idle = state.step == LinkStep.IDLE
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // One TalkBack stop, read again when the link changes.
            Column(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // A brand, the same in every language.
                Text("GitHub", style = MaterialTheme.typography.titleMedium)
                accountLines(account).forEach {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            when (state.step) {
                LinkStep.IDLE -> Unit
                LinkStep.UNLINKING -> Progress(R.string.linked_accounts_unlinking)
                else -> Progress(R.string.linked_accounts_linking)
            }
            // A browser with a window of its own may never bring the app back by itself.
            if (state.step == LinkStep.IN_BROWSER) {
                OutlinedButton(onClick = accounts::cancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) }
            }
            if (account == null) {
                val hint = stringResource(R.string.linked_accounts_link_hint)
                OutlinedButton(
                    onClick = accounts::link,
                    enabled = idle,
                    modifier = Modifier.fillMaxWidth().semantics { onClick(label = hint, action = null) },
                ) { Text(stringResource(R.string.linked_accounts_link)) }
            } else {
                OutlinedButton(onClick = { accounts.ask(LinkedAccountsQuestion.REPLACE) }, enabled = idle, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.linked_accounts_replace))
                }
                val label = stringResource(R.string.linked_accounts_unlink_label, account.login)
                OutlinedButton(
                    onClick = { accounts.ask(LinkedAccountsQuestion.UNLINK) },
                    enabled = idle,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                ) { Text(stringResource(R.string.linked_accounts_unlink)) }
            }
        }
    }
}

@Composable
private fun accountLines(account: LinkedAccount?): List<String> {
    account ?: return listOf(stringResource(R.string.linked_accounts_none))
    val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()).format(account.linkedAt)
    return listOfNotNull("@${account.login}", account.email, stringResource(R.string.linked_accounts_since, date))
}

@Composable
private fun Progress(@StringRes label: Int, modifier: Modifier = Modifier) {
    val text = stringResource(label)
    CircularProgressIndicator(
        modifier.semantics {
            contentDescription = text
            liveRegion = LiveRegionMode.Polite
        },
    )
}

@Composable
private fun Failure(@StringRes title: Int, failure: LinkedAccountsFailure) {
    Box(Modifier.shownWith(failure)) {
        Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text(stringResource(failure.text), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private val LinkedAccountsFailure.text: Int
    get() = when (this) {
        LinkedAccountsFailure.STATE_INVALID -> R.string.linked_accounts_error_state
        LinkedAccountsFailure.NO_VERIFIED_EMAIL -> R.string.linked_accounts_error_no_verified_email
        LinkedAccountsFailure.ACCOUNT_TAKEN -> R.string.linked_accounts_error_taken
        LinkedAccountsFailure.UNLINK_LOCKED_OUT -> R.string.linked_accounts_error_locked_out
        LinkedAccountsFailure.RATE_LIMITED -> R.string.linked_accounts_error_rate_limited
        LinkedAccountsFailure.UPSTREAM -> R.string.linked_accounts_error_upstream
        LinkedAccountsFailure.UNAVAILABLE -> R.string.linked_accounts_error_unavailable
        LinkedAccountsFailure.NO_BROWSER -> R.string.linked_accounts_error_no_browser
        LinkedAccountsFailure.OFFLINE -> R.string.linked_accounts_error_offline
        LinkedAccountsFailure.GENERAL -> R.string.linked_accounts_error_general
    }

@Composable
private fun Question(
    @StringRes title: Int,
    @StringRes body: Int,
    @StringRes confirm: Int,
    destructive: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        // At a large font the text is taller than the dialog.
        text = { Text(stringResource(body), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors(),
            ) { Text(stringResource(confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
