package app.mobile.di

import android.content.Context
import app.mobile.api.apis.FilesApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.SignOutHook
import app.mobile.files.AttachmentDownloader
import app.mobile.files.AttachmentImageCacheSignOut
import app.mobile.files.AttachmentUploads
import app.mobile.files.FileLinkRepository
import app.mobile.files.OkHttpUploadStorage
import app.mobile.files.UploadFiles
import app.mobile.files.UploadStorage
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object FilesProvidersModule {
    @Provides
    fun filesApi(retrofit: SessionRetrofit): SessionApi<FilesApi> = retrofit.create(FilesApi::class.java)

    @Provides
    @Singleton
    fun uploadFiles(@ApplicationContext context: Context): UploadFiles = UploadFiles(context)

    @Provides
    @Singleton
    fun uploadStorage(): UploadStorage = OkHttpUploadStorage()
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

    @Binds
    @IntoSet
    fun uploadsSignOut(uploads: AttachmentUploads): SignOutHook
}
