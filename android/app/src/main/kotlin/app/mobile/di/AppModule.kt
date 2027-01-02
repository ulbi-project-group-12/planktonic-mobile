package app.mobile.di

import android.content.Context
import androidx.room.Room
import app.mobile.BuildConfig
import app.mobile.api.apis.EmailLinkApi
import app.mobile.api.apis.EmailVerificationApi
import app.mobile.api.apis.GithubApi
import app.mobile.api.apis.LinkedAccountsApi
import app.mobile.api.apis.LoginApi
import app.mobile.api.apis.LogoutApi
import app.mobile.api.apis.MeApi
import app.mobile.api.apis.MobileConfigApi
import app.mobile.api.apis.PasswordResetApi
import app.mobile.api.apis.RefreshApi
import app.mobile.api.apis.ReauthApi
import app.mobile.api.apis.RegisterApi
import app.mobile.api.apis.SessionsApi
import app.mobile.api.apis.TwoFactorApi
import app.mobile.api.apis.UsersApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.auth.AppleAndroidApi
import app.mobile.auth.DeviceSessions
import app.mobile.auth.EmailLinkSignInApi
import app.mobile.auth.EncryptedPendingGitHubStore
import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.GoogleApi
import app.mobile.auth.KeystoreCipher
import app.mobile.auth.LinkedAccounts
import app.mobile.auth.PasskeyApi
import app.mobile.auth.PasskeySettings
import app.mobile.auth.PasskeySignInApi
import app.mobile.auth.PendingGitHubStore
import app.mobile.auth.PreferencesSecretFile
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.SignInCalls
import app.mobile.auth.SignOutHook
import app.mobile.auth.TokenRefresher
import app.mobile.auth.TokenStore
import app.mobile.auth.TwoFactorSettings
import app.mobile.auth.publicClient
import app.mobile.auth.refreshClient
import app.mobile.auth.sessionClient
import app.mobile.auth.singleShotClient
import app.mobile.chats.ChannelAccess
import app.mobile.chats.NoteChannelAccess
import app.mobile.chats.PendingRemovals
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.data.Clock
import app.mobile.data.MobileConfigRepository
import app.mobile.data.OfflineFirstMobileConfigRepository
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.CurrentUserDao
import app.mobile.data.local.MobileConfigDao
import app.mobile.network.ClientHeadersInterceptor
import app.mobile.network.UpdateRequiredInterceptor
import app.mobile.profile.AndroidAppLanguage
import app.mobile.profile.AppLanguage
import app.mobile.settings.PreferencesThemeStore
import app.mobile.settings.ThemeStore
import app.mobile.version.AppVersion
import dagger.Binds
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.lang.reflect.Type
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Converter
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlin.random.Random

/** A scope that lives as long as the process, for writes that must outlive a screen. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

/** Session routes whose request must not be sent twice, see [singleShotClient]. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class SingleShot

/** The client without the session's refresh logic: the refresh call itself goes through it. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class RefreshClient

/** Where Apple's pending flow waits, apart from GitHub's (UL-525). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppleFlowStore

/** Where a GitHub link's pending flow waits, apart from the sign-in's (UL-721). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class GitHubLinkFlowStore

/** The web OAuth client id for Sign in with Google, empty when the build has none (UL-529). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class GoogleWebClientId

/** The custom scheme GitHub's sign-in returns to in this build (UL-514, app/build.gradle.kts). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class OAuthRedirectScheme

/**
 * The generated client's JSON, without null fields: the api's optional fields may be absent but not
 * null, so a PATCH leaves out what it does not change (the Swift client does the same). Where null means
 * something (a task's `assigneeId`, `TaskMoveRequest`) the field is a [app.mobile.json.Nullable], which
 * is written also when it holds null (UL-879).
 */
val apiJson = Json(Serializer.kotlinxSerializationJson) { explicitNulls = false }

/** An enum in a path or a query goes out by its name in the API, as in a body. Retrofit would send the name of the Kotlin constant, which the server refuses (UL-1109). */
private object EnumParameters : Converter.Factory() {
    override fun stringConverter(type: Type, annotations: Array<out Annotation>, retrofit: Retrofit): Converter<*, String>? {
        if ((type as? Class<*>)?.isEnum != true) return null
        val serializer = serializer(type)
        return Converter<Any, String> { apiJson.encodeToJsonElement(serializer, it).jsonPrimitive.content }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    fun configuration(): AppConfiguration =
        AppConfiguration.resolve(
            AppEnvironment.fromId(BuildConfig.APP_ENVIRONMENT),
            BuildConfig.APP_DOMAIN,
            BuildConfig.DEV_API_URL,
        )

    @Provides
    @Singleton
    fun appVersion(): AppVersion =
        checkNotNull(AppVersion.parse(BuildConfig.VERSION_NAME)) {
            "versionName must be x.y.z, got ${BuildConfig.VERSION_NAME}"
        }

    @Provides
    fun clock(): Clock = Clock(System::currentTimeMillis)

    /** For pauses that differ from one device to the next. */
    @Provides
    fun random(): Random = Random.Default

    @Provides
    @Singleton
    @ApplicationScope
    fun applicationScope(): CoroutineScope = CoroutineScope(SupervisorJob())

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "app.db")
            .addMigrations(AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13)
            .fallbackToDestructiveMigrationFrom(true, *AppDatabase.PRE_RELEASE_VERSIONS)
            .build()

    @Provides
    fun mobileConfigDao(database: AppDatabase): MobileConfigDao = database.mobileConfigDao()

    @Provides
    fun currentUserDao(database: AppDatabase): CurrentUserDao = database.currentUserDao()

    /** Headers and the 426 gate, shared by both clients. */
    @Provides
    @Singleton
    @RefreshClient
    fun baseClient(
        version: AppVersion,
        repository: Lazy<MobileConfigRepository>,
        @ApplicationScope scope: CoroutineScope,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(ClientHeadersInterceptor(version))
            .addInterceptor(
                UpdateRequiredInterceptor { config ->
                    // Lazy: the repository needs the api, which needs this client.
                    scope.launch { repository.get().recordUpdateRequired(config) }
                },
            )
            .build()

    @Provides
    @Singleton
    fun refreshApi(configuration: AppConfiguration, @RefreshClient client: OkHttpClient): RefreshApi =
        retrofit(configuration, refreshClient(client)).create(RefreshApi::class.java)

    /** Public routes: signing in and what is asked before it. They never carry a token. */
    @Provides
    @Singleton
    fun publicRetrofit(configuration: AppConfiguration, @RefreshClient client: OkHttpClient): Retrofit =
        retrofit(configuration, publicClient(client))

    /** Every route that needs a session, each call bound to its sign-in (UL-783). */
    @Provides
    @Singleton
    fun sessionRetrofit(
        configuration: AppConfiguration,
        @RefreshClient base: OkHttpClient,
        store: TokenStore,
        refresher: TokenRefresher,
        access: ChannelAccess = ChannelAccess(),
        removals: PendingRemovals = PendingRemovals(),
    ): SessionRetrofit {
        val client = sessionClient(base, store, refresher).newBuilder().addInterceptor(NoteChannelAccess(access, removals)).build()
        return SessionRetrofit(retrofit(configuration, SignInCalls(client)))
    }

    @Provides
    @Singleton
    @SingleShot
    fun singleShotRetrofit(
        configuration: AppConfiguration,
        @RefreshClient base: OkHttpClient,
        store: TokenStore,
        refresher: TokenRefresher,
    ): SessionRetrofit = SessionRetrofit(retrofit(configuration, SignInCalls(singleShotClient(sessionClient(base, store, refresher)))))

    private fun retrofit(configuration: AppConfiguration, calls: Call.Factory): Retrofit =
        Retrofit.Builder()
            // A build without a domain never sends a request (the app stops at the configuration
            // error), but Retrofit still needs a well-formed base URL to be built.
            .baseUrl(((configuration as? AppConfiguration.Ready)?.apiBaseUrl ?: "http://localhost") + "/")
            .callFactory(calls)
            .addConverterFactory(EnumParameters)
            .addConverterFactory(apiJson.asConverterFactory("application/json".toMediaType()))
            .build()

    @Provides
    @Singleton
    fun mobileConfigApi(retrofit: Retrofit): MobileConfigApi = retrofit.create(MobileConfigApi::class.java)

    @Provides
    fun loginApi(retrofit: Retrofit): LoginApi = retrofit.create(LoginApi::class.java)

    @Provides
    fun registerApi(retrofit: Retrofit): RegisterApi = retrofit.create(RegisterApi::class.java)

    @Provides
    fun meApi(retrofit: SessionRetrofit): SessionApi<MeApi> = retrofit.create(MeApi::class.java)

    @Provides
    fun usersApi(retrofit: SessionRetrofit): SessionApi<UsersApi> = retrofit.create(UsersApi::class.java)

    @Provides
    fun emailVerificationApi(retrofit: Retrofit): EmailVerificationApi = retrofit.create(EmailVerificationApi::class.java)

    @Provides
    fun logoutApi(retrofit: SessionRetrofit): SessionApi<LogoutApi> = retrofit.create(LogoutApi::class.java)

    @Provides
    fun twoFactorApi(retrofit: Retrofit): TwoFactorApi = retrofit.create(TwoFactorApi::class.java)

    @Provides
    fun resendVerificationApi(retrofit: SessionRetrofit): SessionApi<EmailVerificationApi> = retrofit.create(EmailVerificationApi::class.java)

    @Provides
    fun emailLinkApi(retrofit: Retrofit): EmailLinkApi = retrofit.create(EmailLinkApi::class.java)

    /** Public: a reset needs no session, and a sign-in that changes meanwhile does not stop it (UL-813). */
    @Provides
    fun passwordResetApi(retrofit: Retrofit): PasswordResetApi = retrofit.create(PasswordResetApi::class.java)

    @Provides
    fun emailLinkSignInApi(retrofit: Retrofit): EmailLinkSignInApi = retrofit.create(EmailLinkSignInApi::class.java)

    @Provides
    fun appleAndroidApi(retrofit: Retrofit): AppleAndroidApi = retrofit.create(AppleAndroidApi::class.java)

    @Provides
    @Singleton
    @AppleFlowStore
    fun appleFlowStore(@ApplicationContext context: Context): PendingGitHubStore =
        EncryptedPendingGitHubStore(KeystoreCipher(), PreferencesSecretFile(context, "apple_flow"))

    @Provides
    fun googleApi(retrofit: Retrofit): GoogleApi = retrofit.create(GoogleApi::class.java)

    @Provides
    @GoogleWebClientId
    fun googleWebClientId(): String = BuildConfig.GOOGLE_WEB_CLIENT_ID

    @Provides
    fun passkeySignInApi(retrofit: Retrofit): PasskeySignInApi = retrofit.create(PasskeySignInApi::class.java)

    @Provides
    fun passkeyApi(retrofit: SessionRetrofit): SessionApi<PasskeyApi> = retrofit.create(PasskeyApi::class.java)

    @Provides
    @SingleShot
    fun singleShotPasskeyApi(@SingleShot retrofit: SessionRetrofit): SessionApi<PasskeyApi> = retrofit.create(PasskeyApi::class.java)

    @Provides
    fun githubApi(retrofit: Retrofit): GithubApi = retrofit.create(GithubApi::class.java)

    @Provides
    @OAuthRedirectScheme
    fun oauthRedirectScheme(): String = BuildConfig.OAUTH_REDIRECT_SCHEME

    @Provides
    @Singleton
    fun pendingGitHubStore(@ApplicationContext context: Context): PendingGitHubStore =
        EncryptedPendingGitHubStore(KeystoreCipher(), PreferencesSecretFile(context, "github_flow"))

    /** Linking belongs to the session, unlike the public sign-in routes of the same API (UL-721). */
    @Provides
    fun githubLinkApi(retrofit: SessionRetrofit): SessionApi<GithubApi> = retrofit.create(GithubApi::class.java)

    @Provides
    fun linkedAccountsApi(retrofit: SessionRetrofit): SessionApi<LinkedAccountsApi> = retrofit.create(LinkedAccountsApi::class.java)

    @Provides
    @SingleShot
    fun singleShotLinkedAccountsApi(@SingleShot retrofit: SessionRetrofit): SessionApi<LinkedAccountsApi> = retrofit.create(LinkedAccountsApi::class.java)

    @Provides
    fun sessionsApi(retrofit: SessionRetrofit): SessionApi<SessionsApi> = retrofit.create(SessionsApi::class.java)

    @Provides
    @SingleShot
    fun singleShotSessionsApi(@SingleShot retrofit: SessionRetrofit): SessionApi<SessionsApi> = retrofit.create(SessionsApi::class.java)

    /** Two-factor of the signed-in account (UL-717); [twoFactorApi] is the sign-in's. */
    @Provides
    fun twoFactorSettingsApi(retrofit: SessionRetrofit): SessionApi<TwoFactorApi> = retrofit.create(TwoFactorApi::class.java)

    @Provides
    @SingleShot
    fun singleShotTwoFactorApi(@SingleShot retrofit: SessionRetrofit): SessionApi<TwoFactorApi> = retrofit.create(TwoFactorApi::class.java)

    @Provides
    fun reauthApi(retrofit: SessionRetrofit): SessionApi<ReauthApi> = retrofit.create(ReauthApi::class.java)

    @Provides
    @SingleShot
    fun singleShotReauthApi(@SingleShot retrofit: SessionRetrofit): SessionApi<ReauthApi> = retrofit.create(ReauthApi::class.java)

    @Provides
    @Singleton
    @GitHubLinkFlowStore
    fun githubLinkFlowStore(@ApplicationContext context: Context): PendingGitHubStore =
        EncryptedPendingGitHubStore(KeystoreCipher(), PreferencesSecretFile(context, "github_link_flow"))
}

@Module
@InstallIn(SingletonComponent::class)
interface RepositoryModule {
    @Binds
    fun mobileConfigRepository(repository: OfflineFirstMobileConfigRepository): MobileConfigRepository

    @Binds
    fun tokenStore(store: EncryptedTokenStore): TokenStore

    @Binds
    fun themeStore(store: PreferencesThemeStore): ThemeStore

    @Binds
    fun appLanguage(language: AndroidAppLanguage): AppLanguage

    @Binds
    @IntoSet
    fun linkedAccountsSignOut(accounts: LinkedAccounts): SignOutHook

    @Binds
    @IntoSet
    fun deviceSessionsSignOut(devices: DeviceSessions): SignOutHook

    @Binds
    @IntoSet
    fun twoFactorSignOut(twoFactor: TwoFactorSettings): SignOutHook

    @Binds
    @IntoSet
    fun passkeysSignOut(passkeys: PasskeySettings): SignOutHook
}
