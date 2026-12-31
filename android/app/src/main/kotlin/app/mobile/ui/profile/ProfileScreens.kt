package app.mobile.ui.profile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.auth.ApiIssue
import app.mobile.auth.AuthResult
import app.mobile.auth.User
import app.mobile.notifications.QuietTime
import app.mobile.notifications.knownZone
import app.mobile.profile.languageDisplayName
import app.mobile.profile.NameProblem
import app.mobile.profile.acceptedTimeZones
import app.mobile.profile.profileNameProblem
import app.mobile.profile.trimmedProfileName
import app.mobile.settings.Appearance
import app.mobile.ui.auth.AuthViewModel
import app.mobile.ui.auth.FormState
import app.mobile.ui.auth.Notice
import app.mobile.ui.auth.PasskeyPromptHost
import app.mobile.ui.auth.PasswordField
import app.mobile.ui.auth.ResultText
import app.mobile.ui.auth.rememberRetryCountdown
import java.time.ZoneId
import java.util.TimeZone

/** Which of the profile tab's screens is up; saved, so rotation keeps the open editor. */
private enum class ProfileScreen { MAIN, EDIT, SETTINGS, LINKED_ACCOUNTS, SECURITY, DEVICES, NOTIFICATIONS, SAVED }

/**
 * The profile tab (UL-713): the account with its edit action, the email confirmation and passkey
 * cards, the settings and sign-out. The editor and the settings replace the tab's content, as the
 * sheets of iOS's ProfileView do. [saved] is the list of saved messages (UL-606); without it there is no way to one.
 */
@Composable
fun ProfileHome(user: User?, authViewModel: AuthViewModel, onSignOut: () -> Unit, saved: (@Composable (onBack: () -> Unit) -> Unit)? = null) {
    // One per account: a save still out for the last one must not show in the next one's editor.
    val profileViewModel: ProfileViewModel = viewModel(key = "profile-${user?.id}")
    var screen by rememberSaveable { mutableStateOf(ProfileScreen.MAIN) }
    val quietTime = viewModel<QuietTimeViewModel>().quietTime
    // The editor needs a loaded profile; without one (offline right after sign-in) it cannot open.
    val current = if (screen == ProfileScreen.EDIT && user == null) ProfileScreen.MAIN else screen
    when (current) {
        ProfileScreen.MAIN -> ProfileMainScreen(
            user,
            language = user?.locale ?: profileViewModel.currentLanguage(),
            authViewModel,
            onSignOut,
            onEdit = {
                profileViewModel.clearSave()
                screen = ProfileScreen.EDIT
            },
            onSettings = { screen = ProfileScreen.SETTINGS },
            onLinkedAccounts = { screen = ProfileScreen.LINKED_ACCOUNTS },
            onSecurity = { screen = ProfileScreen.SECURITY },
            onDevices = { screen = ProfileScreen.DEVICES },
            notifications = { NotificationsRow(quietTime, user?.timeZone, onClick = { screen = ProfileScreen.NOTIFICATIONS }) },
            onSaved = saved?.let { { screen = ProfileScreen.SAVED } },
        )
        // `current` is only EDIT with a loaded profile, so the user is never null here.
        ProfileScreen.EDIT -> user?.let { key(it.id) { EditProfileScreen(it, profileViewModel, onClose = { screen = ProfileScreen.MAIN }) } }
        ProfileScreen.SETTINGS -> SettingsScreen(profileViewModel, onBack = { screen = ProfileScreen.MAIN })
        ProfileScreen.LINKED_ACCOUNTS -> LinkedAccountsScreen(viewModel<LinkedAccountsViewModel>().accounts, onBack = { screen = ProfileScreen.MAIN })
        ProfileScreen.SECURITY -> SecurityScreen(viewModel<SecurityViewModel>().twoFactor, onBack = { screen = ProfileScreen.MAIN })
        ProfileScreen.DEVICES -> DevicesScreen(viewModel<DevicesViewModel>().devices, onBack = { screen = ProfileScreen.MAIN })
        ProfileScreen.SAVED -> saved?.invoke { screen = ProfileScreen.MAIN }
        ProfileScreen.NOTIFICATIONS -> NotificationSettingsScreen(quietTime, user?.timeZone, onBack = { screen = ProfileScreen.MAIN })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProfileMainScreen(
    user: User?,
    language: String,
    authViewModel: AuthViewModel,
    onSignOut: () -> Unit,
    onEdit: () -> Unit,
    onSettings: () -> Unit,
    onLinkedAccounts: () -> Unit,
    onSecurity: () -> Unit,
    onDevices: () -> Unit,
    /** The row that opens the notification settings ([NotificationsRow]). */
    notifications: @Composable () -> Unit = {},
    onSaved: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            // No actions: they would squeeze the title at large fonts and lie under the environment badge.
            title = { BarTitle(R.string.nav_profile) },
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).padding(bottom = BelowContent),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (user != null) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(user.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                        Text(user.email, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(user.timeZone, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            profileLanguageLabel(language),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (onSaved != null) OutlinedButton(onClick = onSaved, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.saved_title)) }
                if (user != null) OutlinedButton(onClick = onEdit, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.profile_edit)) }
                OutlinedButton(onClick = onSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_title)) }
                OutlinedButton(onClick = onLinkedAccounts, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.linked_accounts_title)) }
                OutlinedButton(onClick = onSecurity, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.security_title)) }
                OutlinedButton(onClick = onDevices, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.devices_title)) }
                notifications()
                val notice by authViewModel.notice.collectAsStateWithLifecycle()
                when (notice) {
                    Notice.EMAIL_CONFIRMED -> NoticeText(stringResource(R.string.verify_confirmed))
                    Notice.CONFIRMATION_SENT -> NoticeText(stringResource(R.string.verify_sent))
                    Notice.ALREADY_SIGNED_IN -> NoticeText(stringResource(R.string.email_link_already_signed_in))
                    Notice.PASSKEY_ADDED -> NoticeText(stringResource(R.string.passkey_added))
                    null -> Unit
                }
                if (user != null && !user.emailVerified) {
                    val form by authViewModel.form.collectAsStateWithLifecycle()
                    ConfirmEmailCard(
                        user.email,
                        form,
                        link = authViewModel.confirmationLink,
                        onLink = { authViewModel.confirmationLink = it },
                        onConfirm = authViewModel::confirmEmail,
                        onResend = authViewModel::resendConfirmation,
                    )
                }
                val addPasskeyForm by authViewModel.addPasskeyForm.collectAsStateWithLifecycle()
                PasskeyPromptHost(authViewModel, creating = true)
                AddPasskeyCard(addPasskeyForm, authViewModel::addPasskey)
                val signingOut by authViewModel.signingOut.collectAsStateWithLifecycle()
                SignOutButton(signingOut, onSignOut)
            }
        }
    }
}

/** Without an answer of the server a sign-out takes 10 seconds: the button says that it runs, also to TalkBack. */
@Composable
private fun SignOutButton(signingOut: Boolean, onSignOut: () -> Unit) {
    OutlinedButton(
        onClick = onSignOut,
        enabled = !signingOut,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        if (signingOut) {
            CircularProgressIndicator(Modifier.padding(end = 8.dp).size(16.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
        }
        Text(stringResource(if (signingOut) R.string.sign_out_progress else R.string.sign_out_action))
    }
}

/** Opens the notification settings, and says until when "do not disturb" is on (UL-675). */
@Composable
private fun NotificationsRow(quietTime: QuietTime, profileZone: String?, onClick: () -> Unit) {
    val state by quietTime.state.collectAsStateWithLifecycle()
    // Another device may have changed it meanwhile.
    LifecycleStartEffect(quietTime) {
        quietTime.loadDnd()
        onStopOrDispose {}
    }
    val until = state.activeUntil
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(
            if (until == null) {
                stringResource(R.string.quiet_title)
            } else {
                stringResource(R.string.quiet_row_active, dndEndText(until, knownZone(profileZone) ?: ZoneId.systemDefault()))
            },
        )
    }
}

/** One line at any font size: a narrow bar would break a word letter by letter. */
@Composable
internal fun BarTitle(text: Int) {
    Text(stringResource(text), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** Under the last control, so the "New message" button of the main screen never covers it. */
internal val BelowContent = 96.dp

@Composable
private fun NoticeText(text: String) {
    Text(text, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
}

/** A language by its code: the app's text for en and ru, the system's name for an unknown one. */
@Composable
private fun profileLanguageLabel(code: String): String = when (code) {
    "en" -> stringResource(R.string.language_en)
    "ru" -> stringResource(R.string.language_ru)
    else -> languageDisplayName(code)
}

/** Name, time zone and language. Client validation mirrors packages/contracts/src/user.ts. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditProfileScreen(user: User, viewModel: ProfileViewModel, onClose: () -> Unit) {
    // What the editor opened with: a reload behind it must not turn an untouched field into an edit.
    val initialName = rememberSaveable { user.name }
    val initialTimeZone = rememberSaveable { user.timeZone }
    val initialLanguage = rememberSaveable { user.locale ?: viewModel.currentLanguage() }
    var name by rememberSaveable { mutableStateOf(initialName) }
    var timeZone by rememberSaveable { mutableStateOf(initialTimeZone) }
    var language by rememberSaveable { mutableStateOf(initialLanguage) }
    var pickingZone by rememberSaveable { mutableStateOf(false) }
    val save by viewModel.save.collectAsStateWithLifecycle()
    // A save that outlived a rotation closes the editor when it succeeds, like one started now.
    LaunchedEffect(save.result) {
        if (save.result == AuthResult.Success) {
            viewModel.clearSave()
            onClose()
        }
    }
    val nameProblem = profileNameProblem(name)
    val issues = (save.result as? AuthResult.Invalid)?.issues ?: emptyList()
    val nameServerError = serverIssueText(issues, "name")
    val zoneServerError = serverIssueText(issues, "tz")
    val languageServerError = serverIssueText(issues, "locale")
    // A server problem at a known field shows there; anything else gets the general line.
    val fieldless = save.result != null && save.result != AuthResult.Success &&
        issues.none { it.path in setOf("name", "tz", "locale") }
    val newName = trimmedProfileName(name).takeIf { it != initialName }
    val newTimeZone = timeZone.takeIf { it != initialTimeZone }
    val newLanguage = language.takeIf { it != initialLanguage }
    val changed = newName != null || newTimeZone != null || newLanguage != null
    val retryIn = rememberRetryCountdown(save.result)
    // An edit answers the last error; a rate limit stays until its countdown is over.
    val onEdited = { if (retryIn == 0) viewModel.clearSave() }
    // As the arrow: a save that is out keeps the editor open.
    BackHandler { if (!save.busy) onClose() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        TopAppBar(
            title = { BarTitle(R.string.profile_edit_title) },
            navigationIcon = {
                IconButton(onClick = onClose, enabled = !save.busy) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).padding(bottom = BelowContent),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = {
                            name = it
                            onEdited()
                        },
                        label = { Text(stringResource(R.string.field_name)) },
                        singleLine = true,
                        enabled = !save.busy,
                        isError = nameProblem != null || nameServerError != null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.PersonFullName },
                    )
                    Text(
                        nameErrorText(nameProblem, nameServerError) ?: stringResource(R.string.profile_name_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (nameProblem != null || nameServerError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.shownWith(save.takeIf { nameServerError != null }),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedCard(onClick = { pickingZone = true }, enabled = !save.busy, modifier = Modifier.fillMaxWidth().semantics { role = Role.Button }) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text(stringResource(R.string.field_time_zone), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(timeZone, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    Text(
                        zoneServerError ?: stringResource(R.string.profile_time_zone_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (zoneServerError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.shownWith(save.takeIf { zoneServerError != null && nameServerError == null }),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.field_language), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.selectableGroup()) {
                        LanguageRow("en", stringResource(R.string.language_en), language, !save.busy) {
                            language = it
                            onEdited()
                        }
                        LanguageRow("ru", stringResource(R.string.language_ru), language, !save.busy) {
                            language = it
                            onEdited()
                        }
                        // Saved by a newer app or the web: shown and kept until the user picks another.
                        if (initialLanguage != "en" && initialLanguage != "ru") {
                            LanguageRow(initialLanguage, languageDisplayName(initialLanguage), language, !save.busy) {
                                language = it
                                onEdited()
                            }
                        }
                    }
                    Text(
                        languageServerError ?: stringResource(
                            if (viewModel.perAppLanguageSupported) R.string.profile_language_hint else R.string.profile_language_hint_device,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (languageServerError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.shownWith(save.takeIf { languageServerError != null && zoneServerError == null && nameServerError == null }),
                    )
                }
                if (fieldless) {
                    // Beside the button. A countdown is not announced: it changes every second.
                    Box(Modifier.shownWith(save, announced = save.result !is AuthResult.RateLimited)) { ResultText(save.result, retryIn) }
                }
                Button(
                    onClick = { viewModel.saveProfile(newName, newTimeZone, newLanguage) },
                    enabled = !save.busy && retryIn == 0 && changed && nameProblem == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.action_save)) }
            }
        }
    }
    if (pickingZone) {
        TimeZoneDialog(
            current = timeZone,
            onPick = {
                timeZone = it
                onEdited()
                pickingZone = false
            },
            onDismiss = { pickingZone = false },
        )
    }
}

/** Scrolls to a message when [cause] brings it and lets TalkBack read it: the action may be far below it. */
@Composable
internal fun Modifier.shownWith(cause: Any?, announced: Boolean = cause != null): Modifier {
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(cause) {
        if (cause != null) {
            // Once it is laid out.
            withFrameNanos {}
            requester.bringIntoView()
        }
    }
    val spoken = if (announced) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
    return bringIntoViewRequester(requester).then(spoken)
}

/** The name problem in the user's language; a server answer only when the client has nothing to say. */
@Composable
private fun nameErrorText(problem: NameProblem?, serverError: String?): String? = when (problem) {
    NameProblem.TOO_SHORT -> stringResource(R.string.error_name_too_short)
    NameProblem.TOO_LONG -> stringResource(R.string.error_name_too_long)
    NameProblem.NULL_CHARACTER -> stringResource(R.string.error_name_null_character)
    null -> serverError
}

/** One validation issue of the api answer translated, by the same codes the web translates. */
@Composable
private fun serverIssueText(issues: List<ApiIssue>, path: String): String? {
    val issue = issues.firstOrNull { it.path == path } ?: return null
    return when (issue.code) {
        "validation.too_short" -> stringResource(R.string.error_name_too_short)
        "validation.too_long" -> stringResource(R.string.error_name_too_long)
        "validation.null_character" -> stringResource(R.string.error_name_null_character)
        "user.time_zone_invalid", "validation.required" ->
            if (path == "tz") stringResource(R.string.error_time_zone_invalid) else stringResource(R.string.error_name_too_short)
        "validation.invalid_value" -> if (path == "locale") stringResource(R.string.error_language_invalid) else stringResource(R.string.error_invalid_fields)
        else -> stringResource(R.string.error_invalid_fields)
    }
}

/** A radio row of the language list; the row itself is the TalkBack target, not the button alone. */
@Composable
private fun LanguageRow(code: String, label: String, selected: String, enabled: Boolean, onPick: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .selectable(selected = selected == code, enabled = enabled, role = Role.RadioButton) { onPick(code) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected == code, onClick = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 8.dp))
    }
}

/** The device's IANA catalog filtered to the api's shape, searchable as on the web. */
@Composable
private fun TimeZoneDialog(current: String, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val zones = remember { acceptedTimeZones(TimeZone.getAvailableIDs(), current) }
    val shown = remember(zones, query) {
        val needle = query.trim()
        if (needle.isEmpty()) zones else zones.filter { it.contains(needle, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
        title = { Text(stringResource(R.string.field_time_zone)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.profile_time_zone_search)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(Modifier.heightIn(max = 360.dp).selectableGroup()) {
                    items(shown, key = { it }) { zone ->
                        Row(
                            Modifier.fillMaxWidth()
                                .selectable(selected = zone == current, role = Role.RadioButton) { onPick(zone) }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = zone == current, onClick = null)
                            Text(zone, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                    if (shown.isEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.profile_time_zone_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    }
                }
            }
        },
    )
}

/** Theme, language and what this build is, as iOS's SettingsView. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(viewModel: ProfileViewModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val theme by viewModel.theme.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { BarTitle(R.string.settings_title) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).padding(bottom = BelowContent),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                SettingsSection(stringResource(R.string.settings_appearance)) {
                    Column(Modifier.selectableGroup()) {
                        ThemeRow(Appearance.SYSTEM, stringResource(R.string.settings_theme_system), theme, viewModel::setTheme)
                        ThemeRow(Appearance.LIGHT, stringResource(R.string.settings_theme_light), theme, viewModel::setTheme)
                        ThemeRow(Appearance.DARK, stringResource(R.string.settings_theme_dark), theme, viewModel::setTheme)
                    }
                }
                SettingsSection(stringResource(R.string.field_language)) {
                    Text(
                        stringResource(
                            if (viewModel.perAppLanguageSupported) R.string.settings_language_follows_profile else R.string.settings_language_device,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SettingsSection(stringResource(R.string.settings_about)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        AboutLine(stringResource(R.string.settings_version), viewModel.versionText)
                        if (viewModel.environment != app.mobile.config.AppEnvironment.PROD) {
                            AboutLine(stringResource(R.string.settings_environment), environmentName(viewModel.environment))
                            viewModel.server?.let { AboutLine(stringResource(R.string.settings_server), it) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun environmentName(environment: app.mobile.config.AppEnvironment): String = stringResource(
    when (environment) {
        app.mobile.config.AppEnvironment.DEV -> R.string.environment_dev
        app.mobile.config.AppEnvironment.STAGING -> R.string.environment_staging
        app.mobile.config.AppEnvironment.PROD -> R.string.environment_prod
    },
)

@Composable
private fun AboutLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.semantics { heading() })
        content()
    }
}

@Composable
private fun ThemeRow(appearance: Appearance, label: String, selected: Appearance, onPick: (Appearance) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .selectable(selected = selected == appearance, role = Role.RadioButton) { onPick(appearance) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected == appearance, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 8.dp))
    }
}

/** The address is not confirmed yet: paste the link (or its token) from the letter, or ask again. */
@Composable
private fun ConfirmEmailCard(
    email: String,
    form: FormState,
    link: String,
    onLink: (String) -> Unit,
    onConfirm: (String) -> Unit,
    onResend: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.verify_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.verify_body, email), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = link,
                onValueChange = onLink,
                label = { Text(stringResource(R.string.verify_field)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val retryIn = rememberRetryCountdown(form.result)
            ResultText(form.result, retryIn)
            Button(onClick = { onConfirm(link) }, enabled = !form.busy && retryIn == 0 && link.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.verify_action))
            }
            TextButton(onClick = onResend, enabled = !form.busy && retryIn == 0, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.verify_resend))
            }
        }
    }
}

/**
 * Adding a passkey (UL-533). The api asks for the password when the account has one and the
 * two-factor code when it is on; an account with neither leaves both empty.
 */
@Composable
private fun AddPasskeyCard(form: FormState, onAdd: (String, String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    // Not saved with the instance state: a password stays in memory only.
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.passkey_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.passkey_body), style = MaterialTheme.typography.bodyMedium)
            if (open) {
                PasswordField(password, R.string.field_password, ImeAction.Next, ContentType.Password) { password = it }
                // Six digits, or a recovery code with letters (XXXX-XXXX).
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text(stringResource(R.string.passkey_code_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(R.string.passkey_reauth_hint), style = MaterialTheme.typography.bodySmall)
                // A 429 (too many re-authentication attempts) waits out its Retry-After like the other forms.
                val retryIn = rememberRetryCountdown(form.result)
                ResultText(form.result, retryIn)
                Button(onClick = { onAdd(password, code) }, enabled = !form.busy && retryIn == 0, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.passkey_add))
                }
            } else {
                OutlinedButton(onClick = { open = true }, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.passkey_add))
                }
            }
        }
    }
}
