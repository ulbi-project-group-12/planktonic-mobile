package app.mobile

import java.io.IOException
import app.mobile.auth.SessionApi
import app.mobile.profile.ProfileLanguageSync
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.CurrentUserDao
import app.mobile.api.models.UsersUpdateMeRequest
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.TokenResponse
import app.mobile.auth.Tokens
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * The profile language and the app language reconciled (UL-713): who wins in which state, the
 * one-time backfill, and the proof that neither direction can loop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LanguageSyncTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val meApi = FakeMeApi { me(verified = true) }
    private val usersApi = FakeUsersApi()
    private val appLanguage = FakeAppLanguage()
    private val repository = AuthRepository(
        store, users, FakeLoginApi { TokenResponse(accessToken = "a1", refreshToken = "r1") }, FakeRegisterApi(), SessionApi(meApi),
        FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
        SessionApi(usersApi), appLanguage, emptySet(), store.signIns,
    )

    private suspend fun signIn() {
        assertEquals(AuthResult.Success, repository.signIn("ada@example.com", "pw"))
    }

    @Test
    fun aFirstSyncWithoutASystemChoiceAppliesTheProfileLanguage() = runTest {
        meApi.answer = { me(verified = true).copy(locale = "ru") }

        signIn()

        assertEquals(listOf("ru"), appLanguage.applied)
        assertEquals("ru", appLanguage.lastSynced())
    }

    @Test
    fun applyingIsNeverReadBackAsAUserChangeSoThereIsNoLoop() = runTest {
        meApi.answer = { me(verified = true).copy(locale = "ru") }
        signIn()

        // The applied language is now the app language; the next foreground sync must do nothing.
        repository.syncSystemLanguage()
        repository.syncSystemLanguage()

        assertTrue("no automatic write", usersApi.sent.isEmpty())
        assertEquals(listOf("ru"), appLanguage.applied)
    }

    @Test
    fun aSystemSettingsChoiceIsUploadedOnceAndDoesNotLoop() = runTest {
        meApi.answer = { me(verified = true).copy(locale = "ru") }
        signIn()
        appLanguage.applied.clear()
        // The user picks English for this app in the system settings.
        appLanguage.current = "en"
        usersApi.answer = { me(verified = true).copy(locale = it.locale?.value) }

        repository.syncSystemLanguage()

        assertEquals(listOf(UsersUpdateMeRequest.Locale.EN), usersApi.sent.map { it.locale })
        assertEquals("en", users.user.value?.locale)

        // The answer's language is already the app language: nothing to apply, nothing to send again.
        repository.syncSystemLanguage()
        repository.syncSystemLanguage()
        assertEquals(1, usersApi.sent.size)
        assertEquals("applying never undoes the user's own choice", emptyList<String>(), appLanguage.applied)
    }

    @Test
    fun aNewerServerLanguageWinsWhileTheAppLanguageDidNotMove() = runTest {
        meApi.answer = { me(verified = true).copy(locale = "ru") }
        signIn()
        appLanguage.applied.clear()

        // Changed on the web or another device; this device's app language is where the sync left it.
        meApi.answer = { me(verified = true).copy(locale = "en") }
        repository.refreshProfile()

        assertEquals(listOf("en"), appLanguage.applied)
        assertTrue(usersApi.sent.isEmpty())
    }

    @Test
    fun anUnknownLanguageIsNeverAppliedOrOverwritten() = runTest {
        meApi.answer = { me(verified = true).copy(locale = "de") }
        signIn()
        repository.syncSystemLanguage()

        assertTrue(appLanguage.applied.isEmpty())
        assertTrue("an unknown language is the user's, never overwritten", usersApi.sent.isEmpty())
    }

    @Test
    fun anAccountWithoutALanguageGetsTheAppLanguageOnce() = runTest {
        appLanguage.current = "ru"
        meApi.answer = { me(verified = true, locale = null) }
        usersApi.answer = { me(verified = true, locale = it.locale?.value) }

        signIn()

        assertEquals(listOf(UsersUpdateMeRequest.Locale.RU), usersApi.sent.map { it.locale })
        assertEquals("ru", users.user.value?.locale)

        // The backfilled profile has a language now (the server saved it): no load writes it again.
        meApi.answer = { me(verified = true, locale = "ru") }
        repository.refreshProfile()
        repository.syncSystemLanguage()
        assertEquals(1, usersApi.sent.size)
    }

    @Test
    fun aBackfillIsDroppedWhileAUsersSaveIsOutAndRetriedLater() = runTest {
        signIn()
        // A load brought a profile from before UL-451: no language saved yet.
        users.user.value = users.user.value?.copy(locale = null)
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = true, locale = null).copy(name = it.name ?: "Ada")
        }
        val save = async { repository.updateProfile(name = "Grace") }
        runCurrent()
        usersApi.sent.clear()

        repository.syncSystemLanguage()
        assertTrue("the automatic write never goes out over a user's save", usersApi.sent.isEmpty())

        gate.complete(Unit)
        assertEquals(AuthResult.Success, save.await())
        assertEquals("Grace", users.user.value?.name)

        // Once the save is done the next sync may backfill: deferred, never blocking, never lost.
        usersApi.answer = { me(verified = true).copy(locale = it.locale?.value) }
        repository.syncSystemLanguage()
        assertEquals(listOf(UsersUpdateMeRequest.Locale.EN), usersApi.sent.map { it.locale })
    }

    @Test
    fun anAutomaticWriteInFlightIsDroppedWhenAUsersSaveStarts() = runTest {
        appLanguage.current = "ru"
        meApi.answer = { me(verified = true, locale = null) }
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = true).copy(locale = it.locale?.value, name = it.name ?: "Automatic")
        }
        // The sign-in itself waits for the gated backfill, so it runs beside the test.
        val signingIn = async { repository.signIn("ada@example.com", "pw") }
        runCurrent()
        assertEquals("the backfill is out", 1, usersApi.sent.size)

        // A manual save starting meanwhile wins: the automatic answer must not overwrite it.
        usersApi.answer = { me(verified = true).copy(name = it.name ?: "Ada", locale = it.locale?.value) }
        assertEquals(AuthResult.Success, repository.updateProfile(name = "Grace"))
        gate.complete(Unit)
        assertEquals(AuthResult.Success, signingIn.await())

        assertEquals("Grace", users.user.value?.name)
    }

    @Test
    fun belowAndroid13NothingIsAppliedOrUploadedButTheBackfillStillRuns() = runTest {
        val unsupported = FakeAppLanguage(current = "ru", perAppSupported = false)
        val below = AuthRepository(
            store, users, FakeLoginApi { TokenResponse(accessToken = "a1", refreshToken = "r1") }, FakeRegisterApi(), SessionApi(meApi),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
            SessionApi(usersApi), unsupported, emptySet(), store.signIns,
        )
        meApi.answer = { me(verified = true).copy(locale = "en") }

        assertEquals(AuthResult.Success, below.signIn("ada@example.com", "pw"))

        assertTrue("the interface follows the device; the profile language cannot be applied", unsupported.applied.isEmpty())
        assertTrue(usersApi.sent.isEmpty())
    }

    @Test
    fun automaticWritesNeverQueueBehindOneAnother() = runTest {
        appLanguage.current = "ru"
        meApi.answer = { me(verified = true, locale = null) }
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = true).copy(locale = it.locale?.value)
        }
        // The sign-in itself waits for the gated backfill, so it runs beside the test.
        val signingIn = async { repository.signIn("ada@example.com", "pw") }
        runCurrent()
        assertEquals("the backfill is out", 1, usersApi.sent.size)

        // A foreground sync and a reload while it is out add nothing; a user's save never queues.
        repository.syncSystemLanguage()
        repository.refreshProfile()
        assertEquals(1, usersApi.sent.size)

        gate.complete(Unit)
        signingIn.await()
    }

    @Test
    fun anAutomaticWriteAfterAnAccountChangeIsDropped() = runTest {
        appLanguage.current = "ru"
        meApi.answer = { me(verified = true, locale = null) }
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = true).copy(locale = it.locale?.value, name = "Wrong")
        }
        // The sign-in itself waits for the gated backfill, so it runs beside the test.
        val signingIn = async { repository.signIn("ada@example.com", "pw") }
        runCurrent()
        assertEquals("the backfill is out", 1, usersApi.sent.size)

        meApi.answer = { me(verified = true).copy(name = "Grace") }
        repository.beginSession(app.mobile.auth.Tokens("b1", "s1"))
        gate.complete(Unit)
        signingIn.await()
        runCurrent()

        assertEquals("Grace", users.user.value?.name)
    }

    @Test
    fun aLanguageAppliedForOneAccountIsNotWrittenToTheNextOne() = runTest {
        val other = UUID.fromString("00000000-0000-4000-8000-000000000002")
        meApi.answer = { me(verified = true, locale = "ru") }
        signIn()
        assertTrue(repository.signOut())

        meApi.answer = { me(verified = true, locale = "en").copy(id = other) }
        signIn()
        assertEquals("the next account's own language wins", listOf("ru", "en"), appLanguage.applied)
        assertTrue(repository.signOut())

        // Back to the first account: the language set for the second one is not its choice either.
        meApi.answer = { me(verified = true, locale = "ru") }
        signIn()
        assertEquals(listOf("ru", "en", "ru"), appLanguage.applied)
        assertTrue("no profile is rewritten", usersApi.sent.isEmpty())
    }

    @Test
    fun aLanguageSetInTheSettingsBeforeTheFirstSyncIsTheUsers() = runTest {
        appLanguage.current = "ru"
        appLanguage.explicitChoice = true
        meApi.answer = { me(verified = true, locale = "en") }
        usersApi.answer = { me(verified = true, locale = it.locale?.value) }

        signIn()

        assertEquals(listOf(UsersUpdateMeRequest.Locale.RU), usersApi.sent.map { it.locale })
        assertTrue(appLanguage.applied.isEmpty())
    }

    @Test
    fun aLoadAskedBeforeTheLanguageWasSavedDoesNotBringTheOldOneBack() = runTest {
        meApi.answer = { me(verified = true, locale = "ru") }
        signIn()
        appLanguage.applied.clear()
        val gate = CompletableDeferred<Unit>()
        meApi.answer = {
            gate.await()
            me(verified = true, locale = "ru")
        }
        val load = async { repository.refreshProfile() }
        runCurrent()

        appLanguage.current = "en"
        usersApi.answer = { me(verified = true, locale = it.locale?.value) }
        repository.syncSystemLanguage()
        gate.complete(Unit)
        load.await()

        assertEquals("en", appLanguage.current())
        assertEquals("en", users.user.value?.locale)
        assertTrue(appLanguage.applied.isEmpty())
    }

    @Test
    fun savingTheNameDoesNotUndoALanguagePickedInTheSettings() = runTest {
        meApi.answer = { me(verified = true, locale = "ru") }
        signIn()
        appLanguage.applied.clear()
        appLanguage.current = "en"
        usersApi.answer = { me(verified = true, locale = it.locale?.value ?: "ru").copy(name = it.name ?: "Ada") }

        repository.updateProfile(name = "Grace")
        assertTrue("the old profile language is not applied over it", appLanguage.applied.isEmpty())

        repository.syncSystemLanguage()
        assertEquals("en", users.user.value?.locale)
    }

    @Test
    fun aLanguagePickedAgainWhileTheFirstPickIsSentIsNotLost() = runTest {
        meApi.answer = { me(verified = true, locale = "ru") }
        signIn()
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            if (usersApi.sent.size == 1) gate.await()
            me(verified = true, locale = it.locale?.value)
        }
        appLanguage.current = "en"
        val first = async { repository.syncSystemLanguage() }
        runCurrent()

        appLanguage.current = "ru"
        gate.complete(Unit)
        first.await()
        assertEquals("the newer pick stays", "ru", appLanguage.current())

        repository.syncSystemLanguage()
        assertEquals("ru", appLanguage.current())
        assertEquals("ru", users.user.value?.locale)
    }

    @Test
    fun aStoredProfileReadBeforeAnAccountChangeDoesNotSetTheLanguage() = runTest {
        val read = CompletableDeferred<Unit>()
        var slowRead = false
        val slowUsers = object : CurrentUserDao by users {
            override fun observe() = flow {
                if (slowRead) {
                    slowRead = false
                    read.await()
                    emit(CurrentUserEntity("old", "old@example.com", "Old", true, "ru", "UTC"))
                }
                emitAll(users.observe())
            }

            override suspend fun replace(user: CurrentUserEntity) = users.replace(user)
        }
        val slow = AuthRepository(
            store, slowUsers, FakeLoginApi { TokenResponse(accessToken = "a1", refreshToken = "r1") }, FakeRegisterApi(), SessionApi(meApi),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
            SessionApi(usersApi), appLanguage, emptySet(), store.signIns,
        )
        slow.beginSession(app.mobile.auth.Tokens("a1", "r1"))
        slowRead = true
        val sync = async { slow.syncSystemLanguage() }
        runCurrent()

        slow.beginSession(app.mobile.auth.Tokens("b1", "s1"))
        read.complete(Unit)
        sync.await()

        assertEquals("en", appLanguage.current())
        assertTrue(appLanguage.applied.isEmpty())
    }

    @Test
    fun anOlderLoadThatAnswersLastDoesNotBringItsLanguageBack() = runTest {
        meApi.answer = { me(verified = true, locale = "en") }
        signIn()
        val gate = CompletableDeferred<Unit>()
        meApi.answer = {
            gate.await()
            me(verified = true, locale = "en")
        }
        val older = async { repository.refreshProfile() }
        runCurrent()
        // Changed on the web between the two loads.
        meApi.answer = { me(verified = true, locale = "ru") }
        repository.refreshProfile()
        gate.complete(Unit)
        older.await()

        assertEquals("ru", users.user.value?.locale)
        assertEquals("ru", appLanguage.current())
    }

    @Test
    fun aReturnToTheAppWhileASyncIsOutIsNotLost() = runTest {
        meApi.answer = { me(verified = true, locale = "ru") }
        signIn()
        appLanguage.current = "en"
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            if (usersApi.sent.size == 1) {
                gate.await()
                throw IOException("offline")
            }
            me(verified = true, locale = it.locale?.value)
        }
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle get() = registry
        }
        ProfileLanguageSync(repository, backgroundScope).start(owner.lifecycle)
        owner.registry.currentState = Lifecycle.State.STARTED
        runCurrent()
        owner.registry.currentState = Lifecycle.State.CREATED
        owner.registry.currentState = Lifecycle.State.STARTED
        gate.complete(Unit)
        runCurrent()

        assertEquals("the second return tries again", 2, usersApi.sent.size)
        assertEquals("en", users.user.value?.locale)
    }

    @Test
    fun aLoadOvertakenBeforeItAppliesItsLanguageLeavesTheNewerOne() = runTest {
        meApi.answer = { me(verified = true, locale = "ru") }
        signIn()
        appLanguage.applied.clear()
        meApi.answer = { me(verified = true, locale = "en") }
        // A newer load stores "ru" again between this one's answer and its language.
        appLanguage.afterRead = { users.user.value = users.user.value?.copy(locale = "ru") }

        repository.refreshProfile()

        assertEquals("ru", appLanguage.current())
        assertTrue(appLanguage.applied.isEmpty())
    }

    @Test
    fun aSyncOfAnEarlierSignInLeavesTheNextAccountsChoiceAlone() = runTest {
        meApi.answer = { me(verified = true, locale = "ru") }
        signIn()
        appLanguage.applied.clear()
        // Between this sync's read of the profile and its lock, another account signs in, whose app language
        // is in sync and differs from the profile's: this sync must not apply the profile's to it.
        users.onRead = {
            users.onRead = {}
            store.save(Tokens("b1", "s1"))
            appLanguage.current = "en"
            appLanguage.markSynced("en", explicit = true)
        }

        repository.syncSystemLanguage()

        assertEquals("en", appLanguage.current())
        assertTrue(appLanguage.applied.isEmpty())
        assertEquals("en", appLanguage.lastSynced())
        assertTrue(usersApi.sent.isEmpty())
    }

    @Test
    fun aLanguagePickedInTheSettingsDuringASyncStaysAndIsSentByTheNextOne() = runTest {
        meApi.answer = { me(verified = true, locale = "en") }
        usersApi.answer = { me(verified = true, locale = it.locale?.value) }
        signIn()
        for (marker in listOf("en", "ru")) {
            appLanguage.current = "en"
            appLanguage.markSynced(marker, explicit = false)
            usersApi.sent.clear()
            // Right after the sync has compared the languages.
            appLanguage.afterRead = { appLanguage.current = "ru" }

            repository.refreshProfile()
            assertEquals("marker $marker", "ru", appLanguage.current())
            assertTrue("marker $marker", appLanguage.applied.isEmpty())

            repository.syncSystemLanguage()
            assertEquals("marker $marker", listOf(UsersUpdateMeRequest.Locale.RU), usersApi.sent.map { it.locale })
            assertEquals("marker $marker", "ru", users.user.value?.locale)
        }
    }

    @Test
    fun theDeviceLanguagePickedForTheAppDuringTheFirstSyncStays() = runTest {
        meApi.answer = { me(verified = true, locale = "ru") }
        usersApi.answer = { me(verified = true, locale = it.locale?.value) }
        appLanguage.afterRead = { appLanguage.explicitChoice = true }

        signIn()
        assertTrue(appLanguage.applied.isEmpty())

        repository.syncSystemLanguage()
        assertEquals(listOf(UsersUpdateMeRequest.Locale.EN), usersApi.sent.map { it.locale })
        assertEquals("en", appLanguage.current())
    }

    @Test
    fun anAutomaticWriteOfTheFormerAccountDoesNotSkipTheNextOnes() = runTest {
        appLanguage.current = "ru"
        meApi.answer = { me(verified = true, locale = null) }
        val former = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        usersApi.answer = {
            if (usersApi.sent.size == 1) former.await() else next.await()
            me(verified = true, locale = it.locale?.value)
        }
        val first = async { signIn() }
        runCurrent()
        val second = async { repository.beginSession(Tokens("b1", "s1")) }
        runCurrent()
        assertEquals("the next account's write is out too", 2, usersApi.sent.size)

        // The end of the former one does not let a second write of the next account out.
        former.complete(Unit)
        first.await()
        repository.syncSystemLanguage()
        assertEquals(2, usersApi.sent.size)

        next.complete(Unit)
        second.await()
        assertEquals("ru", users.user.value?.locale)
    }

    @Test
    fun aReturnToTheAppDoesNotWaitForTheFormerAccountsWrite() = runTest {
        signIn()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle get() = registry
        }
        ProfileLanguageSync(repository, backgroundScope).start(owner.lifecycle)
        usersApi.answer = {
            if (usersApi.sent.size == 1) CompletableDeferred<Unit>().await()
            me(verified = true, locale = it.locale?.value)
        }
        appLanguage.current = "ru"
        owner.registry.currentState = Lifecycle.State.STARTED
        runCurrent()
        assertEquals("the former account's write is out", 1, usersApi.sent.size)

        meApi.answer = { me(verified = true, locale = "ru") }
        repository.beginSession(Tokens("b1", "s1"))
        owner.registry.currentState = Lifecycle.State.CREATED
        appLanguage.current = "en"
        owner.registry.currentState = Lifecycle.State.STARTED
        runCurrent()

        assertEquals(listOf(UsersUpdateMeRequest.Locale.RU, UsersUpdateMeRequest.Locale.EN), usersApi.sent.map { it.locale })
        assertEquals("en", users.user.value?.locale)
    }

    @Test
    fun aLateAutomaticAnswerDoesNotUndoANewerProfile() = runTest {
        meApi.answer = { me(verified = false, locale = "en") }
        signIn()
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = false, locale = it.locale?.value)
        }
        appLanguage.current = "ru"
        val sync = async { repository.syncSystemLanguage() }
        runCurrent()

        meApi.answer = { me(verified = true, locale = "en") }
        assertEquals(AuthResult.Success, repository.confirmEmail("t"))
        gate.complete(Unit)
        sync.await()

        assertEquals("the address stays confirmed", true, users.user.value?.emailVerified)
        assertEquals("ru", users.user.value?.locale)
    }

    @Test
    fun anAutomaticAnswerDuringALoadDropsOnlyTheLoadsLanguage() = runTest {
        meApi.answer = { me(verified = false, locale = "en") }
        signIn()
        val gate = CompletableDeferred<Unit>()
        meApi.answer = {
            gate.await()
            me(verified = true, locale = "en")
        }
        val confirmation = async { repository.confirmEmail("t") }
        runCurrent()
        usersApi.answer = { me(verified = false, locale = it.locale?.value) }
        appLanguage.current = "ru"
        repository.syncSystemLanguage()
        gate.complete(Unit)
        confirmation.await()

        assertEquals("the confirmed address arrives", true, users.user.value?.emailVerified)
        assertEquals("ru", users.user.value?.locale)
        assertEquals("ru", appLanguage.current())
        assertEquals(1, usersApi.sent.size)
    }

    /** The app follows an English device, and the stored profile got "ru" with the answer of a name save. */
    private suspend fun followTheDeviceBesideARussianProfile() {
        meApi.answer = { me(verified = true, locale = "en") }
        signIn()
        usersApi.answer = { me(verified = true, locale = it.locale?.value ?: "ru") }
        repository.updateProfile(name = "Ada")
        assertEquals("ru", users.user.value?.locale)
        usersApi.sent.clear()
    }

    @Test
    fun theDeviceLanguagePickedForTheAppAfterASyncIsSentOnce() = runTest {
        followTheDeviceBesideARussianProfile()
        // English in the settings: the same language, now set for the app.
        appLanguage.explicitChoice = true

        repeat(3) { repository.syncSystemLanguage() }
        assertEquals(listOf(UsersUpdateMeRequest.Locale.EN), usersApi.sent.map { it.locale })
        assertTrue(appLanguage.applied.isEmpty())

        // Changed on another device later: that one wins here, and is not sent back.
        meApi.answer = { me(verified = true, locale = "ru") }
        repeat(2) { repository.refreshProfile() }
        assertEquals("ru", appLanguage.current())
        assertEquals(1, usersApi.sent.size)
    }

    @Test
    fun theDeviceLanguagePickedForTheAppDuringALaterSyncIsSentByTheNextOne() = runTest {
        followTheDeviceBesideARussianProfile()
        appLanguage.afterRead = { appLanguage.explicitChoice = true }

        repository.syncSystemLanguage()
        assertTrue(appLanguage.applied.isEmpty())

        repository.syncSystemLanguage()
        assertEquals(listOf(UsersUpdateMeRequest.Locale.EN), usersApi.sent.map { it.locale })
        assertEquals("en", appLanguage.current())
    }

    @Test
    fun aMarkerOfAnOlderVersionStillLetsTheServersLanguageWin() = runTest {
        followTheDeviceBesideARussianProfile()
        // Set by an earlier sync or by the user: an old marker cannot tell.
        appLanguage.explicitChoice = true
        appLanguage.syncedExplicit = null

        repository.syncSystemLanguage()

        assertEquals("ru", appLanguage.current())
        assertTrue(usersApi.sent.isEmpty())
    }

    @Test
    fun savingTheLanguageTheDeviceGivesIsNotAChoiceForTheApp() = runTest {
        meApi.answer = { me(verified = true, locale = "en") }
        usersApi.answer = { me(verified = true, locale = it.locale?.value ?: "ru") }
        signIn()
        repository.updateProfile(locale = "en")
        // Changed elsewhere since: the answer of a name save brings "ru" and does not apply it.
        repository.updateProfile(name = "Ada")
        assertEquals("ru", users.user.value?.locale)
        usersApi.sent.clear()

        appLanguage.explicitChoice = true
        repeat(2) { repository.syncSystemLanguage() }

        assertEquals(listOf(UsersUpdateMeRequest.Locale.EN), usersApi.sent.map { it.locale })
        assertTrue(appLanguage.applied.isEmpty())
    }

    @Test
    fun aSyncBesideOneThatIsApplyingALanguageDoesNotTakeTheOldOneForAPick() = runTest {
        meApi.answer = { me(verified = true, locale = "en") }
        signIn()
        meApi.answer = { me(verified = true, locale = "ru") }
        appLanguage.afterMark = { launch(start = CoroutineStart.UNDISPATCHED) { repository.syncSystemLanguage() } }

        repository.refreshProfile()
        runCurrent()

        assertTrue("the old language is not sent", usersApi.sent.isEmpty())
        assertEquals("ru", appLanguage.current())
        assertEquals("ru", users.user.value?.locale)
    }

    @Test
    fun goingBackToTheDeviceLanguageIsAChoiceToo() = runTest {
        for (oldMarker in listOf(false, true)) {
            meApi.answer = { me(verified = true, locale = "ru") }
            signIn()
            assertEquals(true, appLanguage.lastSyncedExplicit())
            // Changed elsewhere since: the answer of a name save brings "en" and does not apply it.
            usersApi.answer = { me(verified = true, locale = it.locale?.value ?: "en") }
            repository.updateProfile(name = "Ada")
            usersApi.sent.clear()
            appLanguage.applied.clear()
            // Cleared in the settings: the device is Russian, so the language stays the same.
            appLanguage.explicitChoice = false
            if (oldMarker) appLanguage.syncedExplicit = null

            repeat(2) { repository.syncSystemLanguage() }
            assertEquals("old marker $oldMarker", if (oldMarker) emptyList() else listOf(UsersUpdateMeRequest.Locale.RU), usersApi.sent.map { it.locale })
            assertEquals("old marker $oldMarker", if (oldMarker) listOf("en") else emptyList(), appLanguage.applied)

            // Changed on another device later: that one wins here, and is not sent back.
            meApi.answer = { me(verified = true, locale = "en") }
            val sent = usersApi.sent.size
            repeat(2) { repository.refreshProfile() }
            assertEquals("en", appLanguage.current())
            assertEquals(sent, usersApi.sent.size)
        }
    }

    @Test
    fun aReturnToTheAppRightAfterASignInIsNotLostWithTheFormerWorker() = runTest {
        signIn()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle get() = registry
        }
        ProfileLanguageSync(repository, backgroundScope).start(owner.lifecycle)
        runCurrent()
        usersApi.answer = { me(verified = true, locale = it.locale?.value) }

        // The worker has not seen the new sign-in yet when the pick and the return to the app come.
        repository.beginSession(Tokens("b1", "s1"))
        appLanguage.current = "ru"
        owner.registry.currentState = Lifecycle.State.STARTED
        runCurrent()

        assertEquals(listOf(UsersUpdateMeRequest.Locale.RU), usersApi.sent.map { it.locale })
        assertEquals("ru", users.user.value?.locale)
    }
}
