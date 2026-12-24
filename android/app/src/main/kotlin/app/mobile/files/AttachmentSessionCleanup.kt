package app.mobile.files

import app.mobile.auth.SignIns
import app.mobile.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * While signed in, a launch drops old downloads and what is left of uploads. The files of a session that
 * ends go with it ([app.mobile.auth.AccountCleanup]).
 */
@Singleton
class AttachmentSessionCleanup @Inject constructor(
    private val signIns: SignIns,
    private val downloads: AttachmentDownloader,
    private val uploads: AttachmentUploads,
    @ApplicationScope private val scope: CoroutineScope,
) {
    fun start() {
        scope.launch {
            signIns.changes.collect { signIn ->
                if (signIn == null) return@collect
                launch { downloads.cleanUp() }
                launch { uploads.cleanUp() }
            }
        }
    }
}
