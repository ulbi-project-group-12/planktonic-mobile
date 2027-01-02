package app.mobile.ui.auth

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.EmailLink
import app.mobile.auth.GoogleOutcome
import app.mobile.auth.GooglePrompts
import app.mobile.auth.PasskeyOutcome
import app.mobile.auth.PasskeyPrompt
import app.mobile.auth.PasskeyPrompts
import app.mobile.auth.Session
import app.mobile.auth.User
import app.mobile.ui.SecureWindow
import app.mobile.ui.chats.ChannelInfoRoute
import app.mobile.ui.chats.ChannelInviteHost
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.MadeChannelHost
import app.mobile.ui.chats.NewChannelHost
import app.mobile.ui.chats.NewChannelViewModel
import app.mobile.ui.chats.NewMessageHost
import app.mobile.ui.chats.ProjectScreens
import app.mobile.ui.chats.rememberChatsHost
import app.mobile.ui.projects.NewProjectRoute
import app.mobile.ui.projects.ProjectEditRoute
import app.mobile.ui.projects.ProjectRoute
import app.mobile.ui.projects.ProjectsViewModel
import app.mobile.ui.chats.rememberOnlinePeople
import app.mobile.ui.feed.ChannelFeedRoute
import app.mobile.ui.feed.ForwardHost
import app.mobile.ui.feed.ForwardNoticeHost
import app.mobile.ui.feed.ForwardViewModel
import app.mobile.ui.feed.OpenRequest
import app.mobile.ui.feed.PinsRoute
import app.mobile.ui.feed.ThreadRoute
import app.mobile.ui.feed.ThreadTextsViewModel
import app.mobile.ui.feed.composerTexts
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.notifications.NotificationsRoute
import app.mobile.ui.notifications.NotificationsViewModel
import app.mobile.ui.profile.ProfileHome
import app.mobile.ui.saved.SavedRoute
import app.mobile.ui.search.SearchRoute
import app.mobile.ui.tasks.MadeTaskNotice
import app.mobile.ui.tasks.MyWorkActions
import app.mobile.ui.tasks.NewTaskHost
import app.mobile.ui.tasks.TaskCardRoute
import app.mobile.ui.tasks.TasksListDetail
import app.mobile.ui.tasks.TasksSection
import app.mobile.ui.tasks.TasksViewModel
import app.mobile.ui.push.NotificationPrompt
import app.mobile.ui.workspace.WorkspaceGate
import app.mobile.ui.workspace.WorkspaceMembersRoute
import app.mobile.ui.workspace.WorkspaceMembersViewModel
import kotlin.math.min
import kotlinx.coroutines.delay

/** Minimum password length (PASSWORD_MIN_LENGTH in packages/contracts/src/auth/register.ts). */
const val PASSWORD_MIN_LENGTH = 15

/** Below the root gate: the sign-in flow, or [signedIn] with the user once there is a session. */
@Composable
fun SessionRoot(
    viewModel: AuthViewModel = viewModel(),
    resetViewModel: PasswordResetViewModel = viewModel(),
    signedIn: @Composable (user: User?, onSignOut: () -> Unit) -> Unit = { user, onSignOut ->
        // The chats tab lists the workspace's conversations (UL-516) and opens their feeds
        // (UL-517); the profile tab holds the account (UL-511/UL-512).
        // First: what an ended process had written in threads is there before a screen asks, also behind an invitation.
        viewModel<ThreadTextsViewModel>()
        val projectsViewModel: ProjectsViewModel = viewModel()
        val newProject by projectsViewModel.newProject.collectAsStateWithLifecycle()
        val newProjectWish by projectsViewModel.newWish.collectAsStateWithLifecycle()
        val membersViewModel: WorkspaceMembersViewModel = viewModel()
        val membersWish by membersViewModel.wish.collectAsStateWithLifecycle()
        WorkspaceGate(onNewProject = if (newProject.canCreate == true) projectsViewModel::wishNew else null, onMembers = membersViewModel::wishOpen) { workspaces, switcher ->
            val chatsViewModel: ChatsViewModel = viewModel()
            val tasksViewModel: TasksViewModel = viewModel()
            val newChannelViewModel: NewChannelViewModel = viewModel()
            val forwardViewModel: ForwardViewModel = viewModel()
            val notificationsViewModel: NotificationsViewModel = viewModel()
            val unreadNotifications by notificationsViewModel.unread.collectAsStateWithLifecycle()
            val host = rememberChatsHost(chatsViewModel, newChannelViewModel)
            val tasksUi by tasksViewModel.ui.collectAsStateWithLifecycle()
            val tasksNow by tasksViewModel.now.collectAsStateWithLifecycle()
            val tasksConnection by tasksViewModel.connection.collectAsStateWithLifecycle()
            val openedTask by tasksViewModel.openedTask.collectAsStateWithLifecycle()
            val newTask by tasksViewModel.newTask.collectAsStateWithLifecycle()
            val forward by forwardViewModel.state.collectAsStateWithLifecycle()
            val madeTask by tasksViewModel.madeTask.collectAsStateWithLifecycle()
            Box(Modifier.fillMaxSize()) {
                MainScaffold(
                    chats = host.chats,
                    profile = { open ->
                        ProfileHome(user, viewModel, onSignOut, saved = { onBack -> SavedRoute({ host.chats.rowOf(it)?.name }, open, onBack) })
                    },
                    workspaceSwitcher = switcher,
                    search = { open -> SearchRoute(open) },
                    online = rememberOnlinePeople(viewModel()),
                    onNewMessage = host.onNewMessage,
                    openedChannel = host.opened,
                    takeOpened = host.takeOpened,
                    departed = host.departed,
                    onDepartedClosed = host.onDepartedClosed,
                    conversation = { channelId, onOpenThread ->
                        ChannelFeedRoute(
                            channelId,
                            onOpenThread,
                            onMakeTask = { item -> item.id?.let { tasksViewModel.startTaskFromMessage(channelId, it, item.body) } },
                            onOpenTask = { tasksViewModel.openTask(it.projectKey, it.key) },
                            onForward = { item -> forwardViewModel.start(channelId, item) },
                            onOpenOriginal = forwardViewModel::openOriginal,
                        )
                    },
                    thread = { channelId, rootId, beside, onClose -> ThreadRoute(channelId, rootId, beside, onClose, forwardViewModel::openOriginal) },
                    pins = { channelId -> PinsRoute(channelId) },
                    notifications = { onBack -> NotificationsRoute(notificationsViewModel, tasksViewModel::openTask, onBack) },
                    unreadNotifications = unreadNotifications,
                    notice = { NotificationPrompt() },
                    channelInfo = { channelId, title, onBack ->
                        ChannelInfoRoute(channelId, title, onBack, typed = composerTexts(channelId))
                    },
                    workspaceSlug = workspaces.current?.slug,
                    tasks = { backStack, adaptiveInfo, shell ->
                        val mentions by tasksViewModel.mentions.collectAsStateWithLifecycle()
                        TasksListDetail(
                            backStack,
                            tasksUi,
                            tasksNow,
                            tasksConnection,
                            adaptiveInfo,
                            title = switcher,
                            onPickProject = tasksViewModel::pickProject,
                            onRefresh = tasksViewModel::refresh,
                            onNewTask = tasksViewModel::startNewTask,
                            card = { route, showBack, onBack ->
                                TaskCardRoute(route, tasksViewModel, showBack, onBack, { shell.open(OpenRequest(it)) }, isOverProject = shell.section == TasksSection.PROJECTS)
                            },
                            section = shell.section,
                            onSection = shell.onSection,
                            mentions = mentions,
                            myWork = MyWorkActions(
                                onShow = tasksViewModel::showMyWork,
                                onHide = tasksViewModel::hideMyWork,
                                onRefresh = tasksViewModel::refreshMyWork,
                                onRetryTasks = tasksViewModel::reloadMyTasks,
                                onRetryMentions = tasksViewModel::reloadMentions,
                                onOlder = tasksViewModel::loadOlderMentions,
                                onOpenMessage = shell.open,
                                conversationName = { host.chats.rowOf(it)?.name },
                            ),
                        )
                    },
                    openedTask = openedTask?.takeIf { tasksViewModel.isOpenedIn(workspaces.current?.slug) },
                    takeOpenedTask = tasksViewModel::takeOpenedTask,
                    onLeave = {
                        tasksViewModel.leaveMessages()
                        forwardViewModel.leave()
                    },
                    onPlace = host.onPlace,
                    onOpen = host.onOpen,
                    onPick = host.onPick,
                    projects = workspaces.current?.slug.let { slug ->
                        ProjectScreens(
                            slug,
                            overview = { key, onBack, onEdit, onTasks -> ProjectRoute(projectsViewModel, slug.orEmpty(), key, onBack, onEdit, onTasks) },
                            edit = { key, onBack -> ProjectEditRoute(projectsViewModel, slug.orEmpty(), key, onBack) },
                            new = { onBack, onOpen -> NewProjectRoute(projectsViewModel, onBack, onOpen) },
                            members = { onBack -> WorkspaceMembersRoute(membersViewModel, onBack) },
                        )
                    },
                    onPickProject = tasksViewModel::pickProject,
                    newProject = newProjectWish,
                    takeNewProject = projectsViewModel::takeNewWish,
                    members = membersWish,
                    takeMembers = membersViewModel::takeWish,
                )
                madeTask?.let { MadeTaskNotice(it, onOpen = tasksViewModel::openMadeTask, onClose = tasksViewModel::forgetMadeTask, onShown = tasksViewModel::madeTaskShown) }
                val isForwardTold = ForwardNoticeHost(forwardViewModel, isCovered = madeTask != null || newTask != null)
                MadeChannelHost(newChannelViewModel, chatsViewModel, hasOtherSheet = newTask != null || forward != null, isCovered = madeTask != null || isForwardTold)
            }
            NewMessageHost(chatsViewModel)
            NewChannelHost(newChannelViewModel)
            ForwardHost(forwardViewModel)
            NewTaskHost(tasksViewModel)
        }
        // Also without a workspace on screen: the link may be of one that was joined since.
        ChannelInviteHost()
    },
) {
    val session by viewModel.session.collectAsStateWithLifecycle()
    val reset by resetViewModel.open.collectAsStateWithLifecycle()
    // A reset link replaces the signed-in screens (UL-813): an open conversation and a message being
    // written are there again after it, but never for the next account.
    val screens = rememberSaveableStateHolder()
    LaunchedEffect(session == Session.SignedOut) {
        if (session == Session.SignedOut) screens.removeState(SIGNED_IN_SCREENS)
    }
    val current = session ?: return
    val opened = reset
    when {
        opened != null -> PasswordResetScreen(opened, resetViewModel, signedIn = current is Session.SignedIn)
        current is Session.SignedIn -> screens.SaveableStateProvider(SIGNED_IN_SCREENS) { signedIn(current.user, viewModel::signOut) }
        else -> SignedOutFlow(viewModel, resetViewModel)
    }
}

private const val SIGNED_IN_SCREENS = "signed-in"

/** The signed-out screens; only one form is on screen at a time. */
private enum class SignedOutScreen { SIGN_IN, REGISTER, EMAIL_LINK, FORGOT_PASSWORD }

@Composable
private fun SignedOutFlow(viewModel: AuthViewModel, resetViewModel: PasswordResetViewModel) {
    var screen by rememberSaveable { mutableStateOf(SignedOutScreen.SIGN_IN) }
    val form by viewModel.form.collectAsStateWithLifecycle()
    val switch = { value: SignedOutScreen ->
        viewModel.clearResult()
        viewModel.cancelEmailLink()
        screen = value
    }
    val twoFactorPending by viewModel.twoFactorPending.collectAsStateWithLifecycle()
    val recovery by viewModel.recovery.collectAsStateWithLifecycle()
    val invitePending by viewModel.invitePending.collectAsStateWithLifecycle()
    val emailLinkSentTo by viewModel.emailLinkSentTo.collectAsStateWithLifecycle()
    val openInBrowser by viewModel.openInBrowser.collectAsStateWithLifecycle()
    BrowserHost(openInBrowser, viewModel::onBrowserOpened, viewModel::onBrowserMissing, viewModel::onResumed)
    PasskeyPromptHost(viewModel, creating = false)
    GooglePromptHost(viewModel)
    when {
        twoFactorPending -> TwoFactorScreen(
            form,
            onSubmit = viewModel::completeTwoFactor,
            onBack = viewModel::cancelTwoFactor,
            access = recovery,
            onOpenRecovery = viewModel::openRecovery,
            onRequestRecovery = viewModel::requestRecovery,
            onCloseRecovery = viewModel::closeRecovery,
        )
        // Shown after an opened link failed too: the form explains why, whatever screen was open.
        screen == SignedOutScreen.REGISTER ->
            RegisterScreen(
                form,
                onRegister = viewModel::register,
                onSignIn = { switch(SignedOutScreen.SIGN_IN) },
                invitePending = invitePending,
            )
        screen == SignedOutScreen.EMAIL_LINK || emailLinkSentTo != null -> EmailLinkScreen(
            form,
            sentTo = emailLinkSentTo,
            onRequest = viewModel::requestEmailLink,
            onCode = viewModel::signInWithEmailCode,
            onChangeAddress = viewModel::cancelEmailLink,
            onPassword = { switch(SignedOutScreen.SIGN_IN) },
        )
        // A sign-in that goes on meanwhile (a letter's link) shows on the sign-in form, with its failure.
        screen == SignedOutScreen.FORGOT_PASSWORD && form == FormState() -> ForgotPasswordScreen(
            resetViewModel,
            back = R.string.reset_back_to_sign_in,
            onBack = { screen = SignedOutScreen.SIGN_IN },
        )
        else -> SignInScreen(
            form,
            onSignIn = viewModel::signIn,
            onForgotPassword = { switch(SignedOutScreen.FORGOT_PASSWORD) },
            onRegister = { switch(SignedOutScreen.REGISTER) },
            onEmailLink = { switch(SignedOutScreen.EMAIL_LINK) },
            onGitHub = viewModel::signInWithGitHub,
            onPasskey = viewModel::signInWithPasskey,
            onGoogle = viewModel::signInWithGoogle.takeIf { viewModel.googleEnabled },
            onApple = viewModel::signInWithApple,
            invitePending = invitePending,
        )
    }
}

/** Shows Credential Manager's "Sign in with Google" sheet with the activity (UL-529). */
@Composable
private fun GooglePromptHost(viewModel: AuthViewModel) {
    val activity = LocalActivity.current
    val prompt by viewModel.googlePrompt.collectAsStateWithLifecycle()
    LaunchedEffect(prompt) {
        val current = prompt ?: return@LaunchedEffect
        val outcome = activity?.let { GooglePrompts.show(it, current.serverClientId, current.nonce) }
            ?: GoogleOutcome.Failed("no activity")
        viewModel.onGoogleAnswered(outcome)
    }
}

/**
 * Shows the view model's passkey prompt with Credential Manager, which needs the activity (UL-533):
 * sign-in prompts on the signed-out screens, creation on the signed-in home, so a prompt never
 * outlives the screen it belongs to. A configuration change recreates the activity, which cancels
 * the open sheet; the new composition shows the same prompt again.
 */
@Composable
fun PasskeyPromptHost(viewModel: AuthViewModel, creating: Boolean) {
    val activity = LocalActivity.current
    val prompt by viewModel.passkeyPrompt.collectAsStateWithLifecycle()
    LaunchedEffect(prompt) {
        val current = prompt ?: return@LaunchedEffect
        if ((current is PasskeyPrompt.Create) != creating) return@LaunchedEffect
        val outcome = activity?.let { PasskeyPrompts.showSafely(it, current) } ?: PasskeyOutcome.Failed("no activity")
        viewModel.onPasskeyAnswered(outcome)
    }
}

/** Opens the provider's page [url] in a Custom Tab and tells when the user is back (UL-514, UL-721). */
@Composable
internal fun BrowserHost(url: String?, onOpened: () -> Unit, onMissing: () -> Unit, onResumed: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(url) {
        val address = url ?: return@LaunchedEffect
        try {
            CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, Uri.parse(address))
            onOpened()
        } catch (_: ActivityNotFoundException) {
            onMissing()
        }
    }
    LifecycleResumeEffect(Unit) {
        onResumed()
        onPauseOrDispose {}
    }
}

@Composable
internal fun FormColumn(vertical: Alignment.Vertical = Alignment.CenterVertically, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, vertical),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(painterResource(R.drawable.brand_mark), contentDescription = null, modifier = Modifier.size(64.dp))
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            content()
        }
    }
}

@Composable
fun SignInScreen(
    form: FormState,
    onSignIn: (String, String) -> Unit,
    onRegister: () -> Unit,
    onForgotPassword: () -> Unit = {},
    onEmailLink: () -> Unit = {},
    onGitHub: () -> Unit = {},
    onPasskey: () -> Unit = {},
    /** null in a build without a Google client id: no button. */
    onGoogle: (() -> Unit)? = null,
    onApple: () -> Unit = {},
    invitePending: Boolean = false,
) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by retain { mutableStateOf("") }
    FormColumn {
        Text(stringResource(R.string.sign_in_title), style = MaterialTheme.typography.headlineMedium)
        if (invitePending) InviteNotice()
        EmailField(email) { email = it }
        PasswordField(password, R.string.field_password, ImeAction.Done, ContentType.Password) { password = it }
        val retryIn = rememberRetryCountdown(form.result)
        ResultText(form.result, retryIn)
        Button(
            onClick = { onSignIn(email, password) },
            enabled = !form.busy && retryIn == 0 && email.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.sign_in_action)) }
        TextButton(onClick = onForgotPassword, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.sign_in_forgot_password))
        }
        OutlinedButton(onClick = onEmailLink, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.email_link_open))
        }
        onGoogle?.let {
            OutlinedButton(onClick = it, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.sign_in_google))
            }
        }
        OutlinedButton(onClick = onApple, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.sign_in_apple))
        }
        OutlinedButton(onClick = onGitHub, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.sign_in_github))
        }
        OutlinedButton(onClick = onPasskey, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.sign_in_passkey))
        }
        TextButton(onClick = onRegister, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.sign_in_to_register))
        }
    }
}

/**
 * Sign-in by email (UL-513): the address, then "check your email" with a field for the letter's
 * 6-digit code. Opening the link from the letter signs in without this screen.
 */
@Composable
fun EmailLinkScreen(
    form: FormState,
    sentTo: String?,
    onRequest: (String) -> Unit,
    onCode: (String) -> Unit,
    onChangeAddress: () -> Unit,
    onPassword: () -> Unit,
) {
    var email by rememberSaveable { mutableStateOf("") }
    // Not saved, like the passwords: it signs in.
    var code by retain(sentTo) { mutableStateOf("") }
    val retryIn = rememberRetryCountdown(form.result)
    FormColumn {
        Text(stringResource(R.string.email_link_title), style = MaterialTheme.typography.headlineMedium)
        if (sentTo == null) {
            Text(
                stringResource(R.string.email_link_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            EmailField(email) { email = it }
            ResultText(form.result, retryIn)
            Button(
                onClick = { onRequest(email) },
                enabled = !form.busy && retryIn == 0 && email.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.email_link_send)) }
        } else {
            Text(
                stringResource(R.string.email_link_sent, sentTo),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.filter(Char::isDigit).take(6) },
                label = { Text(stringResource(R.string.email_link_code_field)) },
                placeholder = { Text("123456") },
                singleLine = true,
                isError = (form.result as? AuthResult.Invalid)?.code == EMAIL_LINK_INVALID,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.SmsOtpCode },
            )
            ResultText(form.result, retryIn)
            Button(
                onClick = { onCode(code) },
                enabled = !form.busy && retryIn == 0 && EmailLink.isCode(code),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.sign_in_action)) }
            TextButton(onClick = onChangeAddress, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.email_link_change_address))
            }
        }
        TextButton(onClick = onPassword, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.email_link_to_password))
        }
    }
}

/** The error code of a wrong, used or expired link or code (apps/api email-link.service.ts). */
private const val EMAIL_LINK_INVALID = "auth.email_link_invalid"


@Composable
fun RegisterScreen(
    form: FormState,
    onRegister: (String, String, String, String) -> Unit,
    onSignIn: () -> Unit,
    invitePending: Boolean = false,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    var password by retain { mutableStateOf("") }
    var confirm by retain { mutableStateOf("") }
    val tooShort = password.isNotEmpty() && password.codePointCount(0, password.length) < PASSWORD_MIN_LENGTH
    val mismatch = confirm.isNotEmpty() && confirm != password
    FormColumn {
        Text(stringResource(R.string.register_title), style = MaterialTheme.typography.headlineMedium)
        if (invitePending) InviteNotice()
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(stringResource(R.string.field_name)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.PersonFullName },
        )
        EmailField(email) { email = it }
        PasswordField(password, R.string.field_password, ImeAction.Next, ContentType.NewPassword, isError = tooShort) {
            password = it
        }
        Text(
            stringResource(R.string.register_password_hint, PASSWORD_MIN_LENGTH),
            style = MaterialTheme.typography.bodySmall,
            color = if (tooShort) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PasswordField(confirm, R.string.field_confirm_password, ImeAction.Done, ContentType.NewPassword, isError = mismatch) {
            confirm = it
        }
        val retryIn = rememberRetryCountdown(form.result)
        ResultText(form.result, retryIn)
        Button(
            onClick = { onRegister(name, email, password, confirm) },
            enabled = !form.busy && retryIn == 0 && name.isNotBlank() && email.isNotBlank() && !tooShort && password.isNotEmpty() &&
                confirm == password,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.register_action)) }
        TextButton(onClick = onSignIn, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.register_to_sign_in))
        }
    }
}

/**
 * The second factor (UL-512): one field for both a 6-digit authenticator code and a `XXXX-XXXX`
 * recovery code. The keyboard is digits for the authenticator and letters for a recovery code, so
 * the switch below is needed, not decoration. While [access] is open, recovery without either
 * (UL-723) takes the place of the form, which keeps what was typed.
 */
@Composable
fun TwoFactorScreen(
    form: FormState,
    onSubmit: (String) -> Unit,
    onBack: () -> Unit,
    access: RecoveryState = RecoveryState(),
    onOpenRecovery: () -> Unit = {},
    onRequestRecovery: () -> Unit = {},
    onCloseRecovery: () -> Unit = {},
) {
    // Not saved, like the passwords: a recovery code is good until it is used.
    var code by retain { mutableStateOf("") }
    var recovery by rememberSaveable { mutableStateOf(false) }
    val retryIn = rememberRetryCountdown(form.result)
    if (access.open) {
        TwoFactorRecoveryScreen(access, onRequest = onRequestRecovery, onBack = onCloseRecovery)
        return
    }
    // The typed code is readable, and a recovery code is good until it is used.
    SecureWindow()
    FormColumn {
        Text(stringResource(R.string.two_factor_title), style = MaterialTheme.typography.headlineMedium)
        Text(
            stringResource(R.string.two_factor_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = code,
            onValueChange = { code = if (recovery) it.uppercase() else it.filter(Char::isDigit).take(6) },
            label = { Text(stringResource(if (recovery) R.string.two_factor_recovery_field else R.string.two_factor_code_field)) },
            placeholder = { Text(if (recovery) "XXXX-XXXX" else "123456") },
            singleLine = true,
            isError = form.result == AuthResult.TwoFactorInvalid,
            keyboardOptions = KeyboardOptions(
                // Or the keyboard may learn the code.
                autoCorrectEnabled = false,
                keyboardType = if (recovery) KeyboardType.Ascii else KeyboardType.NumberPassword,
                imeAction = ImeAction.Done,
            ),
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.SmsOtpCode },
        )
        TextButton(
            onClick = {
                recovery = !recovery
                code = ""
            },
            enabled = !form.busy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(if (recovery) R.string.two_factor_use_app else R.string.two_factor_use_recovery)) }
        TextButton(onClick = onOpenRecovery, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.two_factor_recovery_link))
        }
        ResultText(form.result, retryIn)
        Button(
            onClick = { onSubmit(code) },
            enabled = !form.busy && retryIn == 0 && AuthRepository.isTwoFactorCode(code),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.two_factor_action)) }
        TextButton(onClick = onBack, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.two_factor_back))
        }
    }
}

/**
 * Seconds until a rate-limited form may be sent again, counting down; 0 otherwise. Capped at a
 * minute, as on the web: the server's figure is an upper bound.
 */
@Composable
fun rememberRetryCountdown(result: AuthResult?): Int {
    val start = (result as? AuthResult.RateLimited)?.let { min(MAX_RETRY_WAIT, it.retryAfterSeconds ?: MAX_RETRY_WAIT) } ?: 0
    var remaining by remember(result) { mutableIntStateOf(start) }
    LaunchedEffect(result) {
        while (remaining > 0) {
            delay(1_000)
            remaining -= 1
        }
    }
    return remaining
}

internal const val MAX_RETRY_WAIT = 60

/** An invitation link was opened while signed out: it is accepted right after sign-in (UL-515). */
@Composable
private fun InviteNotice() {
    Text(stringResource(R.string.invite_sign_in_first), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun EmailField(value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(R.string.field_email)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.EmailAddress },
    )
}

/** Line breaks are dropped, as in a browser's password field: one pasted along could not be typed later. */
@Composable
fun PasswordField(
    value: String,
    @StringRes label: Int,
    imeAction: ImeAction,
    type: ContentType,
    isError: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filterNot { it == '\n' || it == '\r' }) },
        label = { Text(stringResource(label)) },
        singleLine = true,
        isError = isError,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction),
        modifier = Modifier.fillMaxWidth().semantics { contentType = type },
    )
}

/** The last failure in the user's language; nothing for success or before the first attempt. */
@Composable
fun ResultText(result: AuthResult?, retryIn: Int) {
    val text = when (result) {
        null, AuthResult.Success, AuthResult.SignInEnded -> return
        AuthResult.InvalidCredentials -> stringResource(R.string.error_invalid_credentials)
        // Handled by the view model (it opens the second step); never shown as an error.
        is AuthResult.TwoFactorRequired -> return
        AuthResult.TwoFactorInvalid -> stringResource(R.string.error_two_factor_invalid)
        AuthResult.TwoFactorExpired -> stringResource(R.string.error_two_factor_expired)
        AuthResult.RecoveryUnavailable -> stringResource(R.string.error_two_factor_recovery_unavailable)
        AuthResult.RecoveryMailUnavailable -> stringResource(R.string.error_two_factor_recovery_mail_unavailable)
        AuthResult.RecoveryUnconfirmed -> stringResource(R.string.error_two_factor_recovery_unconfirmed)
        AuthResult.RecoveryFailed -> stringResource(R.string.error_two_factor_recovery_failed)
        is AuthResult.RateLimited ->
            if (retryIn > 0) stringResource(R.string.error_rate_limited_seconds, retryIn) else stringResource(R.string.error_can_retry)
        AuthResult.EmailTaken -> stringResource(R.string.error_email_taken)
        is AuthResult.Invalid -> when (result.code) {
            "auth.password_too_short" -> stringResource(R.string.error_password_too_short, PASSWORD_MIN_LENGTH)
            "auth.password_compromised" -> stringResource(R.string.error_password_compromised)
            "auth.passwords_mismatch" -> stringResource(R.string.error_passwords_mismatch)
            "auth.email_verification_invalid" -> stringResource(R.string.error_link_expired)
            EMAIL_LINK_INVALID -> stringResource(R.string.error_email_link_invalid)
            else -> stringResource(R.string.error_invalid_fields)
        }
        AuthResult.LinkUsed -> stringResource(R.string.error_link_used)
        AuthResult.LinkExpired -> stringResource(R.string.error_link_expired)
        AuthResult.PasswordResetUnavailable -> stringResource(R.string.error_password_reset_unavailable)
        AuthResult.Offline -> stringResource(R.string.error_offline)
        AuthResult.Unavailable -> stringResource(R.string.error_unavailable)
        AuthResult.GitHubCancelled -> stringResource(R.string.error_github_cancelled)
        AuthResult.GitHubExpired -> stringResource(R.string.error_github_expired)
        AuthResult.GitHubUnavailable -> stringResource(R.string.error_github_unavailable)
        AuthResult.NoBrowser -> stringResource(R.string.error_no_browser)
        AuthResult.PasskeyCancelled -> return
        AuthResult.NoPasskey -> stringResource(R.string.error_no_passkey)
        AuthResult.PasskeyUnavailable -> stringResource(R.string.error_passkey_unavailable)
        AuthResult.PasskeyRejected -> stringResource(R.string.error_passkey_rejected)
        AuthResult.ReauthenticationFailed -> stringResource(R.string.error_reauthentication_failed)
        AuthResult.PasskeyLimit -> stringResource(R.string.error_passkey_limit)
        AuthResult.PasskeyNeedsSignIn -> stringResource(R.string.error_passkey_needs_sign_in)
        AuthResult.PasskeyUnconfirmed -> stringResource(R.string.error_passkey_unconfirmed)
        AuthResult.GoogleCancelled -> return
        AuthResult.AppleCancelled -> stringResource(R.string.error_apple_cancelled)
        AuthResult.AppleUnavailable -> stringResource(R.string.error_apple_unavailable)
        AuthResult.NoGoogleAccount -> stringResource(R.string.error_no_google_account)
        AuthResult.GoogleUnavailable -> stringResource(R.string.error_google_unavailable)
        AuthResult.ExternalTokenInvalid -> stringResource(R.string.error_external_token_invalid)
        is AuthResult.ExternalRefused -> stringResource(
            when (result.code) {
                "auth.external_no_verified_email" -> R.string.error_external_no_verified_email
                "auth.external_email_unverified" -> R.string.error_external_email_unverified
                "auth.external_email_ambiguous" -> R.string.error_external_email_ambiguous
                "auth.external_unlinked" -> R.string.error_external_unlinked
                "auth.external_account_taken" -> R.string.error_external_account_taken
                else -> R.string.error_external_refused
            },
        )
        AuthResult.AccountDeactivated -> stringResource(R.string.error_account_deactivated)
        is AuthResult.GitHubRefused -> stringResource(
            when (result.code) {
                "auth.github_no_verified_email" -> R.string.error_github_no_verified_email
                "auth.github_no_deliverable_email" -> R.string.error_github_no_deliverable_email
                "auth.github_email_unverified" -> R.string.error_github_email_unverified
                "auth.github_unlinked" -> R.string.error_github_unlinked
                "auth.github_account_taken" -> R.string.error_github_account_taken
                "auth.github_email_ambiguous" -> R.string.error_github_email_ambiguous
                else -> R.string.error_github_unavailable
            },
        )
    }
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}
