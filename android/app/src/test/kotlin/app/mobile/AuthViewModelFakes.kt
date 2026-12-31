package app.mobile

import app.mobile.auth.SignIns
import app.mobile.chats.PendingChannelInvite
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import androidx.lifecycle.SavedStateHandle
import app.mobile.api.apis.GithubApi
import app.mobile.api.apis.LinkedAccountsApi
import app.mobile.auth.SessionApi
import app.mobile.auth.AppLinks
import app.mobile.auth.AppleSignIn
import app.mobile.auth.AuthRepository
import app.mobile.auth.EncryptedPendingGitHubStore
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.GoogleSignInRepository
import app.mobile.auth.LinkedAccounts
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.PasskeyRepository
import app.mobile.auth.PendingGitHubStore
import app.mobile.data.Clock
import app.mobile.ui.auth.AuthViewModel
import app.mobile.workspace.PendingInvite
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** The sign-in screen's view model, with idle fakes for every way in that a test does not pass. */
fun authViewModel(
    repository: AuthRepository,
    store: MemoryTokenStore,
    appLinks: AppLinks = appLinksFor(),
    savedState: SavedStateHandle = SavedStateHandle(),
    github: GitHubSignIn = GitHubSignIn(
        FakeGitHubNativeApi(), EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile()), store, repository, "app.example.dev",
    ),
    redirects: OAuthRedirects = OAuthRedirects(),
    passkeys: PasskeyRepository = PasskeyRepository(FakePasskeyApi(), SessionApi(FakePasskeyApi()), store.signIns, store, repository, passkeySettings(store, FakePasskeyApi())),
    google: GoogleSignInRepository = GoogleSignInRepository(FakeGoogleApi(), store, repository, ""),
    apple: AppleSignIn = AppleSignIn(
        FakeAppleAndroidApi(), EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile()), store, repository, "app.example.dev",
    ),
    pendingInvite: PendingInvite = PendingInvite(),
    linked: LinkedAccounts = linkedAccounts(store, redirects),
    clock: Clock = Clock { 0L },
    channelInvite: PendingChannelInvite = pendingChannelInvite(store.signIns),
) = AuthViewModel(repository, appLinks, savedState, github, redirects, passkeys, google, apple, linked, pendingInvite, clock, channelInvite)

fun pendingChannelInvite(signIns: SignIns) = PendingChannelInvite(AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com"), signIns)

/** The process's linked accounts (UL-721); [scope] runs its work at once, on the caller's thread. */
fun linkedAccounts(
    store: MemoryTokenStore,
    redirects: OAuthRedirects = OAuthRedirects(),
    github: GithubApi = FakeGitHubNativeApi(),
    list: LinkedAccountsApi = FakeLinkedAccountsApi(),
    pending: PendingGitHubStore = EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile()),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
) = LinkedAccounts(SessionApi(github), SessionApi(list), SessionApi(list), pending, redirects, store.signIns, "app.example.dev", scope)
