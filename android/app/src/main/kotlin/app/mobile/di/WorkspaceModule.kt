package app.mobile.di

import app.mobile.api.apis.InviteApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.apis.WorkspaceOwnershipApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.SignOutHook
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.WorkspaceDao
import app.mobile.workspace.CurrentWorkspaceStore
import app.mobile.workspace.PreferencesCurrentWorkspaceStore
import app.mobile.workspace.WorkspaceMembersRepository
import app.mobile.workspace.WorkspaceRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds

@Module
@InstallIn(SingletonComponent::class)
object WorkspaceProvidersModule {
    @Provides
    fun workspaceDao(database: AppDatabase): WorkspaceDao = database.workspaceDao()

    @Provides
    fun workspaceApi(retrofit: SessionRetrofit): SessionApi<WorkspaceApi> = retrofit.create(WorkspaceApi::class.java)

    @Provides
    @SingleShot
    fun singleShotWorkspaceApi(@SingleShot retrofit: SessionRetrofit): SessionApi<WorkspaceApi> = retrofit.create(WorkspaceApi::class.java)

    @Provides
    @SingleShot
    fun singleShotWorkspaceOwnershipApi(@SingleShot retrofit: SessionRetrofit): SessionApi<WorkspaceOwnershipApi> = retrofit.create(WorkspaceOwnershipApi::class.java)

    @Provides
    fun inviteApi(retrofit: SessionRetrofit): SessionApi<InviteApi> = retrofit.create(InviteApi::class.java)
}

@Module
@InstallIn(SingletonComponent::class)
interface WorkspaceBindingsModule {
    @Binds
    fun currentWorkspaceStore(store: PreferencesCurrentWorkspaceStore): CurrentWorkspaceStore

    @Binds
    @IntoSet
    fun workspaceSignOut(repository: WorkspaceRepository): SignOutHook

    @Binds
    @IntoSet
    fun projectPagesSignOut(pages: app.mobile.projects.ProjectPages): SignOutHook

    @Binds
    @IntoSet
    fun newProjectsSignOut(projects: app.mobile.projects.NewProjects): SignOutHook

    @Binds
    @IntoSet
    fun workspaceMembersSignOut(members: WorkspaceMembersRepository): SignOutHook

    /** Declares the set, so it exists even when no feature contributes to it. */
    @Multibinds
    fun signOutHooks(): Set<SignOutHook>
}
