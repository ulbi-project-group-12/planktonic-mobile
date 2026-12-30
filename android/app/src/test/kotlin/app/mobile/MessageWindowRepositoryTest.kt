package app.mobile

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import app.mobile.auth.SessionApi
import app.mobile.api.models.MessagesList200ResponseMessagesInnerAttachmentsInner
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.LiveMessage
import app.mobile.chats.MessageRepository
import app.mobile.chats.WindowChangeResult
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.attachments
import app.mobile.data.local.encodeAttachments
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MessageWindowRepositoryTest {
    private val workspaceApi = FakeWorkspaceApi()
    private val api = FakeMessagesApi(pageSize = 3)
    private val dao = FakeMessageDao()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, signedInStore().signIns)
    private val channel = CHANNEL.toString()

    @Test
    fun pendingRepairTargetsPreferTheNewestRowsAndShareClosePages() {
        fun row(seq: Long, status: String = "PENDING") = MessageEntity(
            authorId = "a",
            clientMsgId = "c$seq",
            channelId = channel,
            id = "id$seq",
            seq = seq,
            body = "m$seq",
            createdAt = seq,
            editedAt = null,
            deleted = false,
            deletedByModerator = false,
            version = 1,
            status = MessageStatus.SENT,
            attachmentsJson = encodeAttachments(
                listOf(MessageAttachment(fileId = "f$seq", mime = "image/png", name = "p.png", size = 1, status = status)),
            ),
        )

        // Rows within 49 below a target are covered by its page: one read settles them all,
        // and the newest of them owns the target so stuck files cannot starve recent ones.
        assertEquals(listOf(55L), MessageRepository.pendingAttachmentTargets(listOf(row(10), row(20), row(55))))

        // The page reaches its target plus 49 rows: 60 - 49 = 11, so the row at 10 needs its own.
        assertEquals(listOf(60L, 10L), MessageRepository.pendingAttachmentTargets(listOf(row(10), row(60))))
        assertEquals(listOf(59L), MessageRepository.pendingAttachmentTargets(listOf(row(10), row(59))))

        // However many rows still wait, one pass never asks for more than the bounded count,
        // and the newest ones win.
        val spread = (1L..20L).map { row(it * 1_000) }
        assertEquals(
            listOf(20_000L, 19_000L, 18_000L, 17_000L),
            MessageRepository.pendingAttachmentTargets(spread),
        )

        // Settled rows and rows without attachments ask for nothing.
        assertEquals(emptyList<Long>(), MessageRepository.pendingAttachmentTargets(listOf(row(7, status = "READY"))))
    }

    @Test
    fun theRepairDoesNotMakeTheMainReadWait() = runTest {
        api.seed(5)
        val fileId = UUID.randomUUID()
        val index = api.server.indexOfFirst { it.seq == "1" }
        api.server[index] = api.server[index].copy(
            attachments = listOf(
                MessagesList200ResponseMessagesInnerAttachmentsInner(
                    fileId = fileId, height = null, mime = "image/png", name = "p.png",
                    propertySize = 12, status = "PENDING", width = null,
                ),
            ),
        )
        messages.refreshLatest(channel)
        messages.loadOlder(channel)

        val release = CompletableDeferred<Unit>()
        val previous = api.beforeList
        api.beforeList = { afterSeq, beforeSeq, aroundSeq ->
            previous?.invoke(afterSeq, beforeSeq, aroundSeq)
            if (aroundSeq != null) release.await()
        }
        try {
            val indexNow = api.server.indexOfFirst { it.seq == "1" }
            api.server[indexNow] = api.server[indexNow].copy(
                attachments = listOf(
                    MessagesList200ResponseMessagesInnerAttachmentsInner(
                        fileId = fileId, height = 480, mime = "image/png", name = "p.png",
                        propertySize = 12, status = "READY", width = 640,
                    ),
                ),
            )

            // The newest page is read and stored even though the repair's around-read still hangs.
            val refresh = async { messages.refreshLatest(channel) }
            runCurrent()
            assertTrue(refresh.isCompleted)
            assertEquals("PENDING", messages.observeConfirmed(channel).first().first { it.body == "m1" }.attachments().single().status)

            release.complete(Unit)
            runCurrent()
            assertEquals("READY", messages.observeConfirmed(channel).first().first { it.body == "m1" }.attachments().single().status)
        } finally {
            api.beforeList = previous
            release.complete(Unit)
        }
    }

    @Test
    fun aChannelRemovedWhileTheRepairReadsKeepsNothing() = runTest {
        api.seed(5)
        val fileId = UUID.randomUUID()
        val index = api.server.indexOfFirst { it.seq == "1" }
        api.server[index] = api.server[index].copy(
            attachments = listOf(
                MessagesList200ResponseMessagesInnerAttachmentsInner(
                    fileId = fileId, height = null, mime = "image/png", name = "p.png",
                    propertySize = 12, status = "PENDING", width = null,
                ),
            ),
        )
        messages.refreshLatest(channel)
        messages.loadOlder(channel)

        val release = CompletableDeferred<Unit>()
        val previous = api.beforeList
        api.beforeList = { afterSeq, beforeSeq, aroundSeq ->
            previous?.invoke(afterSeq, beforeSeq, aroundSeq)
            if (aroundSeq != null) release.await()
        }
        try {
            val refresh = async { messages.refreshLatest(channel) }
            runCurrent()
            refresh.await()

            // The repair's around-read is still out when the channel goes: nothing of it may be stored.
            messages.removeChannels(listOf(channel))
            runCurrent()
            release.complete(Unit)
            runCurrent()

            assertEquals(emptyList<MessageEntity>(), messages.observeConfirmed(channel).first())
        } finally {
            api.beforeList = previous
            release.complete(Unit)
        }
    }

    private fun setFirstAttachment(status: String) {
        val index = api.server.indexOfFirst { it.seq == "1" }
        api.server[index] = api.server[index].copy(
            attachments = listOf(
                MessagesList200ResponseMessagesInnerAttachmentsInner(
                    fileId = UUID(0, 1), height = null, mime = "image/png", name = "p.png",
                    propertySize = 12, status = status, width = null,
                ),
            ),
        )
    }

    private suspend fun firstAttachmentStatus() =
        messages.observeConfirmed(channel).first().first { it.body == "m1" }.attachments().single().status

    private val repairReads get() = api.listArgs.count { it.third != null }

    /** The oldest message is stored with a PENDING file, and the newest page does not hold it. */
    private suspend fun TestScope.storePendingFirst() {
        api.seed(5)
        setFirstAttachment("PENDING")
        messages.refreshLatest(channel)
        messages.loadOlder(channel)
        runCurrent()
        api.listArgs.clear()
    }

    @Test
    fun repairsOfOneChannelNeverOverlap() = runTest {
        storePendingFirst()
        val release = CompletableDeferred<Unit>()
        var out = 0
        var most = 0
        api.beforeList = { _, _, aroundSeq ->
            if (aroundSeq != null) {
                out += 1
                most = maxOf(most, out)
                release.await()
                out -= 1
            }
        }

        messages.refreshLatest(channel)
        runCurrent()
        messages.refreshLatest(channel)
        // The catch-up goes the same way: it neither waits for the re-read nor starts a second one.
        val catchUp = async { messages.catchUp(channel) }
        runCurrent()
        assertTrue(catchUp.isCompleted)
        assertEquals(1, repairReads)
        release.complete(Unit)
        runCurrent()

        assertEquals(1, most)
    }

    @Test
    fun aRepairAskedForDuringAFailingOneRunsAfterIt() = runTest {
        storePendingFirst()
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, aroundSeq -> if (aroundSeq != null) release.await() }
        api.listFailureFor = { _, _, aroundSeq -> if (aroundSeq != null && repairReads == 1) IOException("offline") else null }

        messages.refreshLatest(channel)
        runCurrent()
        setFirstAttachment("READY")
        messages.refreshLatest(channel)
        release.complete(Unit)
        runCurrent()

        assertEquals("READY", firstAttachmentStatus())
        assertEquals(2, repairReads)
    }

    @Test
    fun repairsAskedForMeanwhileMakeOneMorePassAndNoLoop() = runTest {
        storePendingFirst()
        for (offline in listOf(true, false)) {
            api.listArgs.clear()
            val release = CompletableDeferred<Unit>()
            api.beforeList = { _, _, aroundSeq -> if (aroundSeq != null) release.await() }
            api.listFailureFor = { _, _, aroundSeq -> if (offline && aroundSeq != null) IOException("offline") else null }

            repeat(4) {
                messages.refreshLatest(channel)
                runCurrent()
            }
            release.complete(Unit)
            runCurrent()

            // The network keeps failing, or the file stays PENDING: neither asks again by itself.
            assertEquals("offline=$offline", 2, repairReads)
            assertEquals("PENDING", firstAttachmentStatus())

            messages.refreshLatest(channel)
            runCurrent()
            assertEquals("offline=$offline, the next open starts anew", 3, repairReads)
        }
    }

    @Test
    fun theCatchUpAloneSettlesAStoredPendingFile() = runTest {
        storePendingFirst()
        setFirstAttachment("READY")

        messages.catchUp(channel)
        runCurrent()

        assertEquals("READY", firstAttachmentStatus())
    }

    @Test
    fun aRepairPageOlderThanANewRunBringsNothingBack() = runTest {
        storePendingFirst()
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, aroundSeq -> if (aroundSeq != null) release.await() }
        messages.refreshLatest(channel)
        runCurrent()
        assertEquals(1, repairReads)

        // More than a page was missed: the newest page replaces the run while the repair is out.
        api.server += (6L..20L).map { serverMessage(it) }
        messages.refreshLatest(channel)
        assertEquals(listOf(18L, 19L, 20L), dao.seqs(channel).sorted())
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf(18L, 19L, 20L), dao.seqs(channel).sorted())
    }

    @Test
    fun aPageReadBeforeTheFileSettledDoesNotPutPendingBack() = runTest {
        api.seed(3)
        setFirstAttachment("PENDING")
        messages.refreshLatest(channel)
        runCurrent()
        // The re-read that would hide it for a moment fails.
        api.listFailureFor = { _, _, aroundSeq -> if (aroundSeq != null) IOException("offline") else null }
        val release = CompletableDeferred<Unit>()
        var held = false
        api.afterList = {
            if (!held) {
                held = true
                release.await()
            }
        }
        val late = async { messages.refreshLatest(channel) }
        runCurrent()
        setFirstAttachment("READY")
        messages.refreshLatest(channel)
        assertEquals("READY", firstAttachmentStatus())

        release.complete(Unit)
        late.await()
        runCurrent()

        assertEquals("READY", firstAttachmentStatus())
    }

    @Test
    fun aNewRunKeepsWhatAStoredFileHasSettled() = runTest {
        api.seed(5)
        messages.refreshLatest(channel)
        api.server += (6L..20L).map { serverMessage(it) }
        fun file(status: String) = MessagesList200ResponseMessagesInnerAttachmentsInner(
            fileId = UUID(0, 20), height = null, mime = "image/png", name = "p.png",
            propertySize = 12, status = status, width = null,
        )
        val last = api.server.last()
        // Stored past the end of the run, as an own message is, and settled there.
        dao.upsert(listOf(messages.entityFromWire(last.copy(attachments = listOf(file("READY"))))))
        api.server[api.server.lastIndex] = last.copy(attachments = listOf(file("PENDING")))
        api.listFailureFor = { _, _, aroundSeq -> if (aroundSeq != null) IOException("offline") else null }

        messages.refreshLatest(channel)
        runCurrent()

        assertEquals("the page replaced the run", listOf(18L, 19L, 20L), dao.seqs(channel).sorted())
        assertEquals("READY", messages.observeConfirmed(channel).first().first { it.seq == 20L }.attachments().single().status)
    }

    @Test
    fun signOutCancelsTheRunningRepair() = runTest {
        storePendingFirst()
        var cancelled = false
        api.beforeList = { _, _, aroundSeq ->
            if (aroundSeq != null) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        messages.refreshLatest(channel)
        runCurrent()
        assertEquals(1, repairReads)
        assertFalse(cancelled)

        messages.onSignOut()
        runCurrent()

        assertTrue(cancelled)
        assertEquals(1, repairReads)
    }

    @Test
    fun anAroundReadAnswersTheWindowWithoutTouchingRoom() = runTest {
        api.seed(200)

        val page = messages.readWindowAround(channel, 50, 20)

        assertEquals((40L..59L).toList(), page.messages.map { it.seq })
        assertTrue(page.hasMoreBefore)
        assertTrue(page.hasMoreAfter)
        assertNull(messages.seqRange(channel))
    }

    @Test
    fun aWindowReadUsesAFileSettlementThatArrivedFirst() = runTest {
        val fileId = UUID.randomUUID()
        val wire = serverMessage(
            50,
            attachments = listOf(
                MessagesList200ResponseMessagesInnerAttachmentsInner(
                    fileId = fileId,
                    height = null,
                    mime = "image/png",
                    name = "image.png",
                    propertySize = 12_345,
                    status = "PENDING",
                    width = null,
                ),
            ),
        )
        api.server += wire
        messages.applyFileReady(channel, wire.id.toString(), fileId.toString(), "READY", width = 640, height = 480)

        val row = messages.readWindowAround(channel, 50, 20).messages.single()

        val attachment = row.attachments().single()
        assertEquals("READY", attachment.status)
        assertEquals(640, attachment.width)
        assertEquals(480, attachment.height)
    }

    @Test
    fun anAbsentHasMoreAfterMeansUnknownNotTheLiveEnd() = runTest {
        api.seed(20)
        api.omitHasMoreAfter = true

        val page = messages.readWindowAround(channel, 20, 20)

        assertTrue(page.hasMoreAfter)
    }

    @Test
    fun onlyAWindowTouchingTheRunJoinsRoom() = runTest {
        api.seed(200)
        messages.refreshLatest(channel)
        assertEquals(198L..200L, messages.seqRange(channel)?.let { it.first..it.last })

        val detached = (190L..192L).map { messages.entityFromWire(serverMessage(it)) }
        assertFalse(messages.joinWindow(channel, detached, hasMoreBefore = true))
        assertEquals(listOf(198L, 199L, 200L), dao.seqs(channel))

        val adjacent = (195L..197L).map { messages.entityFromWire(serverMessage(it)) }
        assertTrue(messages.joinWindow(channel, adjacent, hasMoreBefore = true))
        assertEquals((195L..200L).toList(), dao.seqs(channel))
    }

    @Test
    fun aJoinInsideTheRunKeepsWhetherTheRunHasOlderMessages() = runTest {
        api.seed(200)
        messages.refreshLatest(channel)
        assertTrue(dao.history(channel)?.hasMoreBefore == true)
        val overlapping = (199L..200L).map { messages.entityFromWire(serverMessage(it)) }

        assertTrue(messages.joinWindow(channel, overlapping, hasMoreBefore = false))

        assertTrue(dao.history(channel)?.hasMoreBefore == true)
    }

    @Test
    fun aWindowWithAHoleInsideNeverJoinsRoom() = runTest {
        val rows = listOf(10L, 11L, 13L).map { messages.entityFromWire(serverMessage(it)) }

        assertFalse(messages.joinWindow(channel, rows, hasMoreBefore = true))
        assertNull(messages.seqRange(channel))
    }

    @Test
    fun aWindowEditAndDeleteUseTheServerCopy() = runTest {
        api.server += serverMessage(11, author = ME)
        val before = messages.entityFromWire(api.server.single())

        val edited = messages.editWindow(before, "edited")
        assertTrue(edited is WindowChangeResult.Done)
        assertEquals("edited", (edited as WindowChangeResult.Done).message?.body)
        assertEquals(2, edited.message?.version)

        val deleted = messages.deleteWindow(edited.message ?: before)
        assertTrue(deleted is WindowChangeResult.Done)
        assertTrue((deleted as WindowChangeResult.Done).message?.deleted == true)
    }

    /** Runs [meanwhile] while a join of 90..200 has read Room's run, 198..200, and not written yet. */
    private suspend fun TestScope.joinMeanwhile(meanwhile: suspend () -> Unit): Boolean {
        api.seed(200)
        messages.refreshLatest(channel)
        val rows = (90L..200L).map { messages.entityFromWire(serverMessage(it)) }
        val gate = CompletableDeferred<Unit>()
        var held = false
        dao.afterSeqs = {
            if (!held) {
                held = true
                gate.await()
            }
        }
        val join = async { messages.joinWindow(channel, rows, hasMoreBefore = true) }
        runCurrent()
        val other = launch { meanwhile() }
        runCurrent()
        gate.complete(Unit)
        other.join()
        return join.await()
    }

    private suspend fun assertOneRun(expected: LongRange) = assertEquals(expected.toList(), dao.seqs(channel))

    @Test
    fun aRefreshThatReplacesTheRunDuringAJoinLeavesNoHole() = runTest {
        joinMeanwhile {
            api.server += (201L..400L).map { serverMessage(it) }
            messages.refreshLatest(channel)
        }
        assertOneRun(398L..400L)
    }

    @Test
    fun aCatchUpThatResetsTheRunDuringAJoinLeavesNoHole() = runTest {
        joinMeanwhile {
            api.server += (201L..400L).map { serverMessage(it) }
            messages.catchUp(channel)
        }
        assertOneRun(398L..400L)
    }

    @Test
    fun aChannelRemovedDuringAJoinLeavesNothingBehind() = runTest {
        joinMeanwhile { messages.removeChannels(listOf(channel)) }
        assertTrue(dao.messages.value.isEmpty())
        assertNull(dao.history(channel))
    }

    @Test
    fun aSignOutDuringAJoinLeavesNothingBehind() = runTest {
        joinMeanwhile { messages.onSignOut() }
        assertTrue(dao.messages.value.isEmpty())
        assertNull(dao.history(channel))
    }

    @Test
    fun anAnswerStoredDuringARemovalOrASignOutLeavesNothingBehind() = runTest {
        val removals = listOf<suspend () -> Unit>({ messages.removeChannels(listOf(channel)) }, { messages.onSignOut() })
        for (removal in removals) {
            val row = messages.entityFromWire(serverMessage(90))
            dao.upsert(listOf(row))
            dao.afterFind = {
                dao.afterFind = {}
                launch { removal() }
                runCurrent()
            }
            messages.storeWindowAnswer(row.copy(body = "edited", version = row.version + 1), messages.removals(channel))
            runCurrent()
            assertTrue(dao.messages.value.isEmpty())
        }
    }

    /** UL-783: the message is there again, as the next sign-in or a return to the channel read it. */
    @Test
    fun anAnswerFromBeforeARemovalOrASignOutChangesNothingReadSince() = runTest {
        val row = messages.entityFromWire(serverMessage(90))
        for (removal in listOf<suspend () -> Unit>({ messages.removeChannels(listOf(channel)) }, { messages.onSignOut() })) {
            val before = messages.removals(channel)
            removal()
            dao.upsert(listOf(row))
            messages.storeWindowAnswer(row.copy(body = "of before", version = row.version + 1), before)
            assertEquals(listOf(row), dao.messages.value)
        }
    }

    @Test
    fun aLaterLiveEditDuringAStoredAnswerWins() = runTest {
        api.seed(5)
        messages.refreshLatest(channel)
        val row = messages.entityFromWire(serverMessage(5))
        var lookups = 0
        dao.afterFind = {
            if (++lookups == 2) {
                launch { messages.receiveLive(LiveMessageKind.UPDATED, serverMessage(5, body = "later").copy(version = 3)) }
                runCurrent()
            }
        }
        messages.storeWindowAnswer(row.copy(body = "answer", version = 2), messages.removals(channel))
        runCurrent()
        assertTrue(lookups >= 2)
        assertEquals("later", dao.messages.value.first { it.seq == 5L }.body)
    }

    /** Refreshes a channel, and runs [meanwhile] while the newest page is out. */
    private suspend fun TestScope.refreshWhile(meanwhile: suspend () -> Unit) {
        val page = CompletableDeferred<Unit>()
        api.beforeList = { _, _, _ ->
            api.beforeList = null
            page.await()
        }
        val refresh = launch { messages.refreshLatest(channel) }
        runCurrent()
        meanwhile()
        page.complete(Unit)
        refresh.join()
    }

    @Test
    fun aRefreshThatStartedEmptyKeepsTheRunThatJoinedMeanwhile() = runTest {
        api.seed(200)
        val rows = (130L..200L).map { messages.entityFromWire(serverMessage(it)) }
        refreshWhile { assertTrue(messages.joinWindow(channel, rows, hasMoreBefore = true)) }
        assertOneRun(130L..200L)
    }

    @Test
    fun aLiveMessageBeyondAGapDoesNotKeepTheOldRun() = runTest {
        api.seed(10)
        messages.refreshLatest(channel)
        api.server += (11L..200L).map { serverMessage(it) }
        refreshWhile { dao.upsert(listOf(messages.entityFromWire(serverMessage(200)))) }
        assertOneRun(198L..200L)
    }

    /** Runs [read], and [meanwhile] once the server has answered its first page but before it arrives. */
    private suspend fun TestScope.whileAnswerIsOut(read: suspend () -> Unit, meanwhile: suspend () -> Unit) {
        val answer = CompletableDeferred<Unit>()
        api.afterList = {
            api.afterList = null
            answer.await()
        }
        val reading = launch { read() }
        runCurrent()
        meanwhile()
        answer.complete(Unit)
        reading.join()
    }

    private suspend fun growTo(seq: Long) {
        api.server += (api.server.size + 1L..seq).map { serverMessage(it) }
        messages.refreshLatest(channel)
    }

    @Test
    fun anOlderPageOfAReplacedRunLeavesNoHole() = runTest {
        api.seed(200)
        messages.refreshLatest(channel)
        whileAnswerIsOut({ messages.loadOlder(channel) }) { growTo(400) }
        assertOneRun(398L..400L)
    }

    @Test
    fun aNewestPageOlderThanTheRunLeavesNoHole() = runTest {
        api.seed(200)
        whileAnswerIsOut({ messages.refreshLatest(channel) }) { growTo(400) }
        assertOneRun(398L..400L)
    }

    @Test
    fun aCatchUpPageOlderThanTheRunLeavesNoHole() = runTest {
        api.seed(10)
        messages.refreshLatest(channel)
        api.server += serverMessage(11)
        whileAnswerIsOut({ messages.catchUp(channel) }) { growTo(400) }
        assertOneRun(398L..400L)
    }

    @Test
    fun aCatchUpKeepsTheHistoryThatJoinedMeanwhile() = runTest {
        api.seed(10)
        messages.refreshLatest(channel)
        api.server += (11L..200L).map { serverMessage(it) }
        val rows = (5L..200L).map { messages.entityFromWire(serverMessage(it)) }
        whileAnswerIsOut({ messages.catchUp(channel) }) { assertTrue(messages.joinWindow(channel, rows, hasMoreBefore = true)) }
        assertOneRun(5L..200L)
    }

    @Test
    fun aPageStartingAtALiveMessageBeyondAGapLeavesNoHole() = runTest {
        api.seed(10)
        messages.refreshLatest(channel)
        api.server += (11L..200L).map { serverMessage(it) }
        dao.upsert(listOf(messages.entityFromWire(serverMessage(198))))
        messages.refreshLatest(channel)
        assertOneRun(198L..200L)
    }

    @Test
    fun aPageThatReplacesTheRunKeepsWhatCameAfterIt() = runTest {
        api.seed(10)
        messages.refreshLatest(channel)
        api.server += (11L..200L).map { serverMessage(it) }
        whileAnswerIsOut({ messages.refreshLatest(channel) }) {
            val edited = serverMessage(199, body = "edited").copy(version = 2)
            dao.upsert(listOf(edited, serverMessage(201)).map { messages.entityFromWire(it) })
        }
        assertOneRun(198L..201L)
        assertEquals("edited", dao.messages.value.first { it.seq == 199L }.body)
    }

    @Test
    fun anOlderMessageStoredAloneStillGetsItsHistory() = runTest {
        api.seed(3)
        dao.upsert(listOf(messages.entityFromWire(serverMessage(1))))
        messages.refreshLatest(channel)
        assertOneRun(1L..3L)
        assertEquals(false, dao.history(channel)?.hasMoreBefore)
    }

    @Test
    fun anAnswerThatArrivesAfterARemovalOrASignOutStoresNothing() = runTest {
        val removals = listOf<suspend () -> Unit>({ messages.removeChannels(listOf(channel)) }, { messages.onSignOut() })
        val reads = listOf<suspend () -> Unit>(
            { messages.refreshLatest(channel) },
            { messages.loadOlder(channel) },
            { messages.catchUp(channel) },
        )
        for (removal in removals) {
            for (read in reads) {
                api.server.clear()
                api.seed(10)
                messages.refreshLatest(channel)
                api.server += serverMessage(11)
                whileAnswerIsOut(read, removal)
                assertTrue(dao.messages.value.isEmpty())
                assertNull(dao.history(channel))
            }
        }
    }

    @Test
    fun anOlderPageFromBeforeARemovalStoresNothingInTheChannelOpenedAgain() = runTest {
        val removals = listOf<suspend () -> Unit>({ messages.removeChannels(listOf(channel)) }, { messages.onSignOut() })
        for (removal in removals) {
            dao.clear()
            api.server.clear()
            api.seed(200)
            messages.refreshLatest(channel)
            whileAnswerIsOut({ messages.loadOlder(channel) }) {
                removal()
                api.server[196] = serverMessage(197, body = "edited").copy(version = 2)
                messages.refreshLatest(channel)
            }
            // The same oldest message as before, so only the removal tells the old page apart.
            assertOneRun(198L..200L)
            messages.loadOlder(channel)
            assertOneRun(195L..200L)
            assertEquals("edited", dao.messages.value.first { it.seq == 197L }.body)
        }
    }

    @Test
    fun aCancelledChangeLeavesTheLastConfirmedCopy() = runTest {
        val mine = serverMessage(5, author = ME)
        val key = mine.clientMsgId.toString()
        val changes = listOf<suspend () -> Unit>(
            { messages.edit(ME.toString(), key, "edited") },
            { messages.delete(ME.toString(), key) },
        )
        api.server += mine
        messages.refreshLatest(channel)
        for ((turn, change) in changes.withIndex()) {
            val before = messages.observe(channel).first().single()
            api.changeFailure = { awaitCancellation() }
            val changing = launch { change() }
            runCurrent()
            assertTrue(messages.observe(channel).first().single().body != before.body)
            val live = mine.copy(body = "live $turn", version = before.version + 1)
            messages.receiveLive(LiveMessageKind.UPDATED, live)
            changing.cancelAndJoin()
            // The page before said that it has no reactions, and the event says nothing of them.
            assertEquals(messages.entityFromWire(live).copy(reactionsJson = "[]"), messages.observe(channel).first().single())
        }
    }

    @Test
    fun aChangeCancelledAsItIsRefusedLeavesTheLastConfirmedCopy() = runTest {
        val mine = serverMessage(5, author = ME)
        val key = mine.clientMsgId.toString()
        val changes = listOf<suspend () -> Unit>(
            { messages.edit(ME.toString(), key, "edited") },
            { messages.delete(ME.toString(), key) },
        )
        api.server += mine
        messages.refreshLatest(channel)
        for (change in changes) {
            for (duringTheConflictRead in listOf(false, true)) {
                lateinit var changing: Job
                var reached = false
                suspend fun cancel(suspending: Boolean) {
                    reached = true
                    changing.cancel()
                    if (suspending) yield()
                }
                api.changeFailure = {
                    if (!duringTheConflictRead) cancel(suspending = false)
                    if (duringTheConflictRead) httpError(409) else java.io.IOException("offline")
                }
                api.beforeList = { _, _, _ -> cancel(suspending = true) }
                changing = launch { change() }
                changing.join()
                assertTrue(reached && changing.isCancelled)
                assertEquals(messages.entityFromWire(mine).copy(reactionsJson = "[]"), messages.observe(channel).first().single())
                assertNull("nothing is left over it", messages.ownChanges.value.showing(messages.entityFromWire(mine)))
            }
        }
    }

    @Test
    fun rowsAreNeverStoredWithoutTheirHistory() = runTest {
        api.seed(200)
        val rows = (190L..200L).map { messages.entityFromWire(serverMessage(it)) }
        val writes = listOf<suspend () -> Unit>(
            { messages.joinWindow(channel, rows, hasMoreBefore = true) },
            { messages.refreshLatest(channel) },
        )
        for (write in writes) {
            dao.clear()
            val stored = CompletableDeferred<Unit>()
            dao.afterUpsert = { stored.await() }
            val writing = launch { write() }
            runCurrent()
            assertTrue(dao.messages.value.isNotEmpty())
            writing.cancel()
            stored.complete(Unit)
            writing.join()
            assertEquals(true, dao.history(channel)?.hasMoreBefore)
        }
    }

    @Test
    fun aLiveMessageDuringARemovalLeavesNothingBehind() = runTest {
        api.seed(5)
        messages.refreshLatest(channel)
        dao.afterSeqs = {
            dao.afterSeqs = {}
            launch { messages.removeChannels(listOf(channel)) }
            runCurrent()
        }
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(6))
        runCurrent()
        assertTrue(dao.messages.value.isEmpty())
    }

    @Test
    fun aChangeOrASendAnsweredAfterARemovalStoresNothing() = runTest {
        val mine = serverMessage(5, author = ME)
        val key = mine.clientMsgId.toString()
        val changes = listOf<suspend () -> Unit>(
            { messages.edit(ME.toString(), key, "edited") },
            { messages.delete(ME.toString(), key) },
        )
        for (refused in listOf(false, true)) {
            for (change in changes) {
                api.server.clear()
                api.server += mine
                messages.refreshLatest(channel)
                api.changeFailure = {
                    messages.removeChannels(listOf(channel))
                    if (refused) java.io.IOException("offline") else null
                }
                change()
                assertTrue(dao.messages.value.isEmpty())
            }
        }
        // Closed by the removal: nothing goes out before a read.
        messages.refreshLatest(channel)
        messages.send(channel, "hello")
        api.createFailure = {
            dao.messages.value = emptyList()
            null
        }
        messages.drain(channel)
        assertTrue(dao.messages.value.isEmpty())
    }

    @Test
    fun aLiveEditWhileTheUsersOwnStartsIsNotOverwritten() = runTest {
        val mine = serverMessage(5, author = ME)
        api.server += mine
        messages.refreshLatest(channel)
        api.changeFailure = { java.io.IOException("offline") }
        dao.afterFind = {
            dao.afterFind = {}
            launch { messages.receiveLive(LiveMessageKind.UPDATED, mine.copy(body = "later", version = 3)) }
            runCurrent()
        }
        messages.edit(ME.toString(), mine.clientMsgId.toString(), "edited")
        runCurrent()
        assertEquals("later", dao.messages.value.single().body)
    }

    @Test
    fun aLiveEditWhileARefusedOneGoesBackIsNotOverwritten() = runTest {
        val mine = serverMessage(5, author = ME)
        api.server += mine
        messages.refreshLatest(channel)
        api.changeFailure = {
            launch { messages.receiveLive(LiveMessageKind.UPDATED, mine.copy(body = "later", version = 3)) }
            runCurrent()
            java.io.IOException("offline")
        }
        messages.edit(ME.toString(), mine.clientMsgId.toString(), "edited")
        runCurrent()
        assertEquals("later", dao.messages.value.single().body)
    }

    @Test
    fun aWindowReadBeforeItsChannelWasRemovedNeverJoins() = runTest {
        val rows = (90L..92L).map { messages.entityFromWire(serverMessage(it)) }
        val beforeRemoval = messages.removals(channel)
        messages.removeChannels(listOf(channel.uppercase()))
        assertFalse(messages.joinWindow(channel, rows, hasMoreBefore = true, removals = beforeRemoval))
        val beforeSignOut = messages.removals(channel)
        messages.onSignOut()
        assertFalse(messages.joinWindow(channel, rows, hasMoreBefore = true, removals = beforeSignOut))
        assertTrue(dao.messages.value.isEmpty())
        // Back in the channel, a window read since then joins again.
        assertTrue(messages.joinWindow(channel, rows, hasMoreBefore = true, removals = messages.removals(channel)))
    }

    @Test
    fun aLiveCopyWithAMalformedSeqReachesNobody() = runTest {
        val received = mutableListOf<LiveMessage>()
        backgroundScope.launch { messages.liveMessages.collect { received += it } }
        runCurrent()
        for (kind in LiveMessageKind.entries) messages.receiveLive(kind, serverMessage(5).copy(seq = "five"))
        messages.receiveLive(LiveMessageKind.UPDATED, serverMessage(6))
        runCurrent()
        assertEquals(listOf("6"), received.map { it.message.seq })
    }
}
