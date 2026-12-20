package app.mobile

import androidx.lifecycle.SavedStateHandle
import app.mobile.auth.SessionApi
import app.mobile.auth.AppLinks
import app.mobile.auth.AppleSignIn
import app.mobile.auth.AuthRepository
import app.mobile.auth.EncryptedPendingGitHubStore
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.GoogleSignInRepository
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.PasskeyRepository
import app.mobile.ui.auth.AuthViewModel
import app.mobile.workspace.PendingInvite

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
    passkeys: PasskeyRepository = PasskeyRepository(FakePasskeyApi(), SessionApi(FakePasskeyApi()), store.signIns, store, repository),
    google: GoogleSignInRepository = GoogleSignInRepository(FakeGoogleApi(), store, repository, ""),
    apple: AppleSignIn = AppleSignIn(
        FakeAppleAndroidApi(), EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile()), store, repository, "app.example.dev",
    ),
    pendingInvite: PendingInvite = PendingInvite(),
) = AuthViewModel(repository, appLinks, savedState, github, redirects, passkeys, google, apple, pendingInvite)
