package app.mobile.files

import android.content.Context
import app.mobile.auth.SignOutHook
import coil3.imageLoader
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
            loader.diskCache?.clear()
        }
    }
}
