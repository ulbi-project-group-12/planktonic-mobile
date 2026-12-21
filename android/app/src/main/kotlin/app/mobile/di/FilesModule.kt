package app.mobile.di

import app.mobile.api.apis.FilesApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.SignOutHook
import app.mobile.files.AttachmentDownloader
import app.mobile.files.AttachmentImageCacheSignOut
import app.mobile.files.FileLinkRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
object FilesProvidersModule {
    @Provides
    fun filesApi(retrofit: SessionRetrofit): SessionApi<FilesApi> = retrofit.create(FilesApi::class.java)
}

@Module
@InstallIn(SingletonComponent::class)
interface FilesBindingsModule {
    @Binds
    @IntoSet
    fun fileLinksSignOut(repository: FileLinkRepository): SignOutHook

    @Binds
    @IntoSet
    fun downloadsSignOut(downloader: AttachmentDownloader): SignOutHook

    @Binds
    @IntoSet
    fun imageCacheSignOut(cleanup: AttachmentImageCacheSignOut): SignOutHook
}
