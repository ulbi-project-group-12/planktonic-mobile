package app.mobile.di

import app.mobile.api.apis.TasksApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.SignOutHook
import app.mobile.tasks.TaskRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
object TasksProvidersModule {
    @Provides
    fun tasksApi(retrofit: SessionRetrofit): SessionApi<TasksApi> = retrofit.create(TasksApi::class.java)

    @Provides
    @SingleShot
    fun singleShotTasksApi(@SingleShot retrofit: SessionRetrofit): SessionApi<TasksApi> = retrofit.create(TasksApi::class.java)
}

@Module
@InstallIn(SingletonComponent::class)
interface TasksBindingsModule {
    @Binds
    @IntoSet
    fun taskSignOut(repository: TaskRepository): SignOutHook

    @Binds
    @IntoSet
    fun projectSignOut(repository: app.mobile.tasks.ProjectRepository): SignOutHook
}
