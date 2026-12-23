package app.mobile.files

import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A session that ends on its own (a rejected refresh) runs no [SignOutHook]: like every cache of the
 * account, attachments go before the next session starts. Their bytes do not wait for that, since an app
 * the user opened a file in could go on reading it. Also at a launch while signed out, for a process
 * that ended in between. While signed in, a launch only drops old downloads and what is left of uploads.
 */
@Singleton
class AttachmentSessionCleanup @Inject constructor(
    private val signIns: SignIns,
    links: FileLinkRepository,
    private val downloads: AttachmentDownloader,
    images: AttachmentImageCacheSignOut,
    private val uploads: AttachmentUploads,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val hooks: List<SignOutHook> = listOf(links, downloads, images, uploads)

    fun start() {
        scope.launch {
            signIns.changes.collect { signIn ->
                if (signIn != null) {
                    launch { downloads.cleanUp() }
                    launch { uploads.cleanUp() }
                    return@collect
                }
                // In turn with a sign-in: once a new session is stored, what is cached is its own.
                signIns.change { if (signIns.current == null) hooks.forEach { it.onSignOut() } }
            }
        }
    }
}
