import Foundation
import Testing

@testable import AppCore

/// UL-614: a message with files goes through the same outbox as text, and nothing of it is lost or
/// taken along by another channel, workspace or account.
@MainActor
struct MessageFilesTests {
    /// The composer of [channel] with these files uploaded.
    private func attached(_ names: String..., to device: Device, in channel: String = World.general) async -> MessageFeed {
        let feed = device.app.feed(channel)
        feed.uploads.attach(names.map { .bytes($0) })
        #expect(await until { feed.uploads.ready?.count == names.count })
        return feed
    }

    @Test func aMessageCarriesItsFilesInTheOrderPicked() async throws {
        let device = await Device.started()
        let feed = await attached("1.txt", "2.txt", to: device)
        let ids = try #require(feed.uploads.ready).map(\.fileId)
        let id = try #require(feed.enqueue("with files"))
        #expect(feed.uploads.items.isEmpty)
        #expect(storedFiles(device.uploadsRoot).isEmpty)
        #expect(device.files.first?.version == 2)
        #expect(device.files.first?.files.map(\.fileId) == ids)
        #expect(feed.outbox.first?.attachments.map(\.fileId) == ids)
        #expect(feed.outbox.first?.isUnsent == true)
        await feed.deliver(id)
        #expect(await device.server.postedFiles == [ids])
        // The server's copy takes over.
        #expect(feed.timeline.first?.isUnsent == false)
        #expect(feed.timeline.first?.attachments.map(\.name) == ["stored.txt", "stored.txt"])
        #expect(device.files.isEmpty)
    }

    @Test func aMessageMayHaveFilesOnly() async {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        #expect(feed.send("  ").id != nil)
        await device.settle()
        #expect(await device.server.bodies() == [""])
        #expect(await device.server.postedFiles.count == 1)
        #expect(feed.send("  ") == .refused)
        #expect(!MessageFeed.fits(String(repeating: "a", count: 4001), hasFiles: true))
    }

    @Test func sendWaitsForEveryFile() async {
        let device = await Device.started()
        let held = Flag()
        await device.uploadNetwork.answer { put, _ in
            if put == 1 {
                await held.untilRaised()
                return 500
            }
            return 200
        }
        let feed = device.app.feed()
        feed.draft = "text"
        feed.uploads.attach([.bytes("1.txt")])
        #expect(await until { await device.uploadNetwork.puts.count == 1 })
        #expect(device.app.directory.sendDraft(of: feed) == .refused)
        await held.raise()
        #expect(await until { feed.uploads.items.first?.state.failure != nil })
        #expect(device.app.directory.sendDraft(of: feed) == .refused)
        #expect(feed.uploads.items.count == 1)
        #expect(await device.server.posts.isEmpty)
        feed.uploads.remove(feed.uploads.items[0].id)
        #expect(device.app.directory.sendDraft(of: feed).id != nil)
        #expect(device.files.first?.files.isEmpty == true)
    }

    @Test func aMessageThatCannotBeStoredKeepsItsFiles() async {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        device.app.storage.faults.withLock { $0.save = true }
        #expect(feed.send("full disk") == .notStored)
        #expect(feed.uploads.ready?.count == 1)
        #expect(feed.send("full disk", evenIfNotStored: true).id != nil)
        #expect(feed.uploads.items.isEmpty)
        await device.settle()
        #expect(await device.server.postedFiles.map { $0?.count } == [1])
    }

    /// Two windows on one channel: the question was about other files.
    @Test func sendAnywayHoldsOnlyForWhatWasAskedAbout() async {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        feed.draft = "text"
        device.app.storage.faults.withLock { $0.save = true }
        let directory = device.app.directory
        #expect(directory.sendDraft(of: feed) == .notStored)
        let asked = feed.reviewedDraft
        feed.uploads.remove(feed.uploads.items[0].id)
        feed.uploads.attach([.bytes("2.txt")])
        #expect(await until { feed.uploads.ready?.count == 1 })
        #expect(directory.sendDraft(of: feed, evenIfNotStored: asked) == .notStored)
        #expect(feed.uploads.ready?.count == 1)
        let again = feed.reviewedDraft
        feed.draft = "other text"
        #expect(directory.sendDraft(of: feed, evenIfNotStored: again) == .notStored)
        #expect(directory.sendDraft(of: feed, evenIfNotStored: feed.reviewedDraft).id != nil)
        #expect(feed.uploads.items.isEmpty)
    }

    // MARK: records

    /// What an app of before UL-614 reads: version 1 only.
    private func readBefore(_ records: [StoredMessage]) throws -> [String] {
        struct Old: Decodable { let version: Int; let body: String }
        return try records.map { try JSONDecoder().decode(Old.self, from: JSONEncoder().encode($0)) }
            .filter { $0.version == 1 }.map(\.body)
    }

    @Test func anOlderAppLeavesAMessageWithFilesAlone() async throws {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        _ = feed.enqueue("with a file")
        _ = feed.enqueue("text only")
        #expect(device.files.map(\.version) == [2, 1])
        #expect(try readBefore(device.files) == ["text only"])
    }

    @Test func aRestartSendsTheFilesToo() async throws {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        let ids = feed.uploads.ready?.map(\.fileId)
        let id = try #require(feed.enqueue("later"))
        await device.restart()
        await device.settle()
        #expect(await device.server.posts.map(\.key) == [id])
        #expect(await device.server.postedFiles == [ids])
    }

    @Test func aLostAnswerDoublesNothing() async throws {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        await device.server.fail(.answerLost)
        let id = try #require(feed.send("once").id)
        #expect(await until { feed.outbox.first?.delivery == .failed })
        #expect(device.files.first?.files.count == 1)
        feed.retry(id)
        await device.settle()
        #expect(await device.server.posts.map(\.key) == [id, id])
        #expect(await device.server.bodies() == ["once"])
        #expect(feed.timeline.map(\.clientMsgId) == [id])
        #expect(feed.timeline.first?.attachments.map(\.name) == ["stored.txt"])
    }

    /// Removed by the server after a week: the message can only be deleted.
    @Test func filesTheServerNoLongerTakesEndTheMessage() async throws {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        await device.server.sweepFiles()
        let id = try #require(feed.send("too late").id)
        feed.send("goes on")
        // Its answer has come too, not only its request.
        #expect(await until { feed.outbox.map(\.body) == ["too late"] })
        #expect(await device.server.bodies() == ["goes on"])
        func check(_ feed: MessageFeed) {
            #expect(feed.outbox.map(\.body) == ["too late"])
            #expect(feed.outbox.map(\.delivery) == [.failed])
            #expect(feed.outbox.map(\.filesRefused) == [true])
            #expect(!feed.prepareRetry(id))
        }
        check(feed)
        await device.restart()
        await device.settle()
        check(device.app.feed())
        #expect(await device.server.posts.count == 2)
        #expect(device.app.feed().discard(id))
        #expect(device.files.isEmpty)
    }

    @Test func anotherRefusalCanStillBeRetried() async throws {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        await device.server.fail(.refused)
        let id = try #require(feed.send("refused").id)
        #expect(await until { feed.outbox.first?.delivery == .failed })
        #expect(feed.outbox.first?.filesRefused == false)
        #expect(feed.prepareRetry(id))
    }

    // MARK: whose they are

    @Test func aChannelsFilesAreItsOwn() async {
        let device = await Device.started()
        let held = Flag()
        await device.uploadNetwork.answer { put, _ in
            if put == 1 { await held.untilRaised() }
            return 200
        }
        let general = device.app.feed()
        general.uploads.attach([.bytes("general.txt")])
        #expect(await until { await device.uploadNetwork.puts.count == 1 })
        let random = await attached("random.txt", to: device, in: World.random)
        #expect(random.send("from random").id != nil)
        await device.settle()
        #expect(await device.server.postedFiles.map { $0?.count } == [1])
        await held.raise()
        #expect(await until { device.app.feed().uploads.ready?.map(\.fileId).count == 1 })
        #expect(await device.server.rows(in: World.general).isEmpty)

        device.app.directory.forget(channels: [World.general.uppercased()])
        #expect(general.uploads.items.isEmpty)
        #expect(storedFiles(device.uploadsRoot).isEmpty)
        #expect(device.app.feed().uploads.items.isEmpty)
    }

    /// Before the screens have dropped the feeds, and however the session ends.
    @Test(arguments: [false, true]) func nothingOfASignInOutlivesIt(forced: Bool) async {
        let device = await Device.started()
        let held = Flag()
        await device.uploadNetwork.answer { _, _ in
            await held.untilRaised()
            return 200
        }
        let feed = device.app.feed()
        feed.uploads.attach([.bytes("1.txt")])
        #expect(await until { await device.uploadNetwork.puts.count == 1 })
        await device.app.endSession(forced: forced)
        #expect(feed.uploads.items.isEmpty)
        #expect(storedFiles(device.uploadsRoot).isEmpty)
        feed.uploads.attach([.bytes("2.txt")])
        #expect(feed.uploads.items.isEmpty)
        device.app.signedOut()
        await device.app.signIn("grace")
        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed().uploads.items.isEmpty)
        await held.raise()
        await quiet()
        #expect(device.app.feed().uploads.items.isEmpty)
        #expect(await device.uploadNetwork.puts.count == 1)
        #expect(await device.server.issuedFiles.count == 1)
    }

    @Test func anotherWorkspaceEndsTheUploads() async {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        await device.app.directory.load(workspace: "side")
        #expect(feed.uploads.items.isEmpty)
        #expect(storedFiles(device.uploadsRoot).isEmpty)
    }

    /// Missing from one list answer: the files wait, as the draft does.
    @Test func aChannelOutOfTheListsKeepsItsFiles() async {
        let device = await Device.started()
        let feed = await attached("1.txt", to: device)
        await device.server.close(World.general)
        await device.app.directory.load(workspace: "team")
        #expect(feed.send("no") == .refused)
        #expect(feed.uploads.ready?.count == 1)
        await device.server.open(World.general)
        await device.app.directory.load(workspace: "team")
        #expect(feed.send("yes").id != nil)
    }

    @Test func aStartDeletesWhatAnEndedRunLeft() async {
        let device = await Device.started()
        _ = await attached("1.txt", to: device)
        #expect(storedFiles(device.uploadsRoot).count == 1)
        await device.restart()
        #expect(storedFiles(device.uploadsRoot).isEmpty)
    }
}
