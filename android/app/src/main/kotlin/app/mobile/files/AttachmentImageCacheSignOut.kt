package app.mobile.files

import android.content.Context
import app.mobile.auth.SignOutHook
import coil3.imageLoader
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Image bytes decoded from one account's signed links must not survive into the next account. */
@Singleton
class AttachmentImageCacheSignOut @Inject constructor(
    @ApplicationContext private val context: Context,
) : SignOutHook {
    override suspend fun onSignOut() {
        withContext(Dispatchers.IO) {
            val loader = context.imageLoader
            loader.memoryCache?.clear()
            try {
                loader.diskCache?.clear()
            } catch (_: IOException) {
                // A full disk must stop neither the other hooks nor a sign-in. What is left is keyed by
                // the ended sign-in, and the next session's start clears again.
            }
        }
    }
}
