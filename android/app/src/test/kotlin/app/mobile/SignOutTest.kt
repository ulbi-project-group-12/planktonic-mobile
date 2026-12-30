package app.mobile

import app.mobile.auth.AuthRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.SignOutHook
import app.mobile.auth.Tokens
import app.mobile.auth.alone
import app.mobile.auth.contextOfOwnWork
import app.mobile.data.local.CurrentUserDao
import app.mobile.ui.auth.Notice
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the person sees of a sign-out, and what the next one does not (UL-1017). */
@OptIn(ExperimentalCoroutinesApi::class)
class SignOutTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val logout = FakeLogoutApi()
    private var clearFails = false
    private var hook: suspend () -> Unit = {}
    private val dao = object : CurrentUserDao by users {
        // Room throws what is no IOException.
        override suspend fun clear() = if (clearFails) throw IllegalStateException("disk") else users.clear()
    }
    private val repository = AuthRepository(
        store, dao, FakeLoginApi { error("not used") }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }), FakeEmailVerificationApi(),
        SessionApi(FakeEmailVerificationApi()), SessionApi(logout), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
        SessionApi(FakeUsersApi()), FakeAppLanguage(), setOf(SignOutHook { hook() }), store.signIns,
    )

    private fun onMain(test: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        test()
    }

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun aSecondTapWhileSigningOutSendsNothing() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        val viewModel = authViewModel(repository, store)
        val answer = CompletableDeferred<Unit>()
        logout.answer = { answer.await() }
        assertFalse(viewModel.signingOut.value)

        viewModel.signOut()
        assertTrue(viewModel.signingOut.value)
        viewModel.signOut()
        assertEquals(1, logout.sent.size)

        answer.complete(Unit)
        runCurrent()
        assertFalse(viewModel.signingOut.value)
        assertNull(store.session.value)
    }

    @Test
    fun aSignOutStillRunningIsSeenByANewScreen() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        logout.answer = { awaitCancellation() }
        authViewModel(repository, store).signOut()

        val recreated = authViewModel(repository, store)
        assertTrue(recreated.signingOut.value)
        recreated.signOut()
        assertEquals(1, logout.sent.size)
    }

    @Test
    fun aSignOutWhoseEraseFailsLeavesTheSignInScreenAndNoCrash() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        val viewModel = authViewModel(repository, store)
        clearFails = true

        // An exception that nobody catches fails the test at its end.
        viewModel.signOut()
        runCurrent()

        assertNull(store.session.value)
        assertFalse(viewModel.signingOut.value)
        assertNull(viewModel.form.value.result)
        clearFails = false
        repository.beginSession(Tokens("b1", "s1"))
        assertEquals("b1", store.current.tokens.accessToken)
    }

    /** The ways a sign-in ends. In each the last account had just confirmed its address. */
    @Test
    fun aNoticeOfTheLastAccountIsNotShownToTheNext() = onMain {
        val ends = listOf<Pair<String, suspend () -> Unit>>(
            "the server ended it" to { store.rotate(store.current.tokens.refreshToken, null) },
            "another one took its place" to { repository.beginSession(Tokens("c1", "t1")) },
            "signed out by another screen" to { repository.signOut() },
        )
        for ((name, end) in ends) {
            repository.beginSession(Tokens("a1", "r1"))
            val viewModel = authViewModel(repository, store)
            viewModel.confirmEmail("token")
            assertEquals(name, Notice.EMAIL_CONFIRMED, viewModel.notice.value)
            end()
            runCurrent()
            assertNull(name, viewModel.notice.value)
        }
    }

    @Test
    fun theTapTakesTheNoticeAwayAlsoWhenAnotherCallEndsTheSession() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        val viewModel = authViewModel(repository, store)
        viewModel.confirmEmail("token")
        logout.answer = { awaitCancellation() }
        viewModel.signOut()
        assertNull(viewModel.notice.value)
    }

    @Test
    fun aWriteInsideAWriteFailsAtOnce() {
        store.save(Tokens("a", "r"))
        assertThrows(AssertionError::class.java) {
            runTest { store.signIns.bound { write { write { } } } }
        }
        assertThrows("also in a bound of its own", AssertionError::class.java) {
            runTest { store.signIns.bound { write { store.signIns.bound { write { } } } } }
        }
        // The lock is free again.
        runTest { assertEquals(1, store.signIns.bound { write { 1 } }) }
    }

    @Test
    fun aWriteInsideAChangeFailsAtOnce() {
        store.save(Tokens("a", "r"))
        for (nested in listOf<suspend () -> Unit>({ store.signIns.bound { write { } } }, { store.signIns.change { } })) {
            assertThrows(AssertionError::class.java) { runTest { store.signIns.change(nested) } }
        }
    }

    @Test
    fun workOfAnotherScopeIsNotNested() = runTest {
        store.save(Tokens("a", "r"))
        val order = mutableListOf<String>()
        store.signIns.bound {
            write {
                backgroundScope.launch { store.signIns.bound { write { order += "after" } } }
                // With the context of the one who started it, as a repair that a sign-in starts.
                backgroundScope.launch(contextOfOwnWork()) { store.signIns.bound { write { order += "after too" } } }
                runCurrent()
                order += "first"
            }
        }
        runCurrent()
        assertEquals(listOf("first", "after", "after too"), order)
    }

    @Test
    fun aContextThatOutlivesItsBlockTakesTheLockAgain() = runTest {
        val lock = Mutex()
        val late = lock.alone { currentCoroutineContext().minusKey(Job) }
        backgroundScope.launch(late) { lock.alone(failsNested = false) { assertTrue(lock.isLocked) } }.join()
    }

    @Test
    fun inAReleaseANestedBlockRunsUnderTheLockThatIsHeld() = runTest {
        val lock = Mutex()
        val other = Mutex()
        lock.alone(failsNested = false) {
            assertEquals(1, lock.alone(failsNested = false) { 1 })
            assertTrue("the inner one leaves it held", lock.isLocked)
            // Another lock is taken as always.
            other.alone { assertTrue(other.isLocked) }
        }
        assertFalse(lock.isLocked)
    }
}
