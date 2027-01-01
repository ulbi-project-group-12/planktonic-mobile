import Foundation
import Security
import Synchronization
import Testing

@testable import AppCore

/// UL-875: the person's own unsent messages wait for them when the server ends the session, and only then.
@MainActor
struct SessionEndTests {
    /// One failed message, and one the app was still to send, in two channels.
    private func unsent(on device: Device) async throws -> [String] {
        await device.server.fail([.refused], in: World.general)
        let failed = try #require(device.app.feed().send("failed").id)
        await device.settle()
        let waiting = try #require(device.app.feed(World.random).enqueue("waiting"))
        return [failed, waiting]
    }

    private func signIn(_ name: String, on device: Device) async {
        await device.app.signIn(name)
        await device.app.directory.load(workspace: "team")
        await device.settle()
    }

    private func shown(on device: Device) -> [FeedMessage] {
        device.app.unsent() + device.app.unsent(World.random)
    }

    // MARK: whose they are

    /// Also when the app started again in between, signed out.
    @Test(arguments: [false, true]) func theSamePersonFindsThemNotSent(restarted: Bool) async throws {
        let device = await Device.started()
        let ids = try await unsent(on: device)
        let posts = await device.server.posts.count
        await device.app.forceOut()
        #expect(device.app.session.outbox == nil)
        if restarted { await device.restart() }

        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == ids)
        #expect(shown(on: device).map(\.body) == ["failed", "waiting"])
        #expect(shown(on: device).map(\.delivery) == [.failed, .failed])
        // The next start does not send them either.
        await device.restart()
        await device.settle()
        #expect(shown(on: device).map(\.delivery) == [.failed, .failed])
        #expect(await device.server.posts.count == posts)

        #expect(device.app.feed().discard(ids[0]))
        device.app.feed(World.random).retry(ids[1])
        await device.settle()
        #expect(await device.server.rows.map(\.key) == [ids[1]])
        #expect(device.files.isEmpty)
    }

    /// What the request and the row need is all there: files, mentions, and that the files were refused.
    @Test func aMessageWithFilesAndMentionsComesBackWhole() async throws {
        let device = await Device.started()
        let feed = device.app.feed()
        let file = FeedAttachment(
            fileId: "0190f5c4-0000-7000-8000-000000000001", name: "a.txt", mime: "text/plain", size: 5, status: .ready)
        let body = "<@\(World.grace)> <!here> \u{1F469}\u{200D}\u{1F4BB}"
        await device.server.fail(.unavailable)
        guard
            case .queued(let id)? = device.app.session.outbox?.add(
                body, files: [file], to: World.general, evenIfNotStored: false)
        else { Issue.record("not stored"); return }
        await feed.deliver(id)
        await device.app.forceOut()
        await signIn("ada", on: device)
        let message = try #require(device.app.unsent().first)
        #expect(message.body == body && message.attachments == [file] && !message.filesRefused)
        device.app.feed().retry(id)
        await device.settle()
        #expect(await device.server.rows.map(\.body) == [body])
        #expect(await device.server.postedFiles.last == [file.fileId])
    }

    /// Another person neither sees them nor deletes them, whatever they do.
    @Test func anotherPersonNeitherSeesNorDeletesThem() async throws {
        let device = await Device.started()
        let ids = try await unsent(on: device)
        let posts = await device.server.posts.count
        await device.app.forceOut()
        await signIn("grace", on: device)
        #expect(shown(on: device).isEmpty)
        #expect(device.app.feed().timeline.isEmpty)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        await device.app.directory.load(workspace: "team")
        await device.server.fail([.refused], in: World.random)
        device.app.feed(World.random).send("hers")
        await device.settle()
        await device.app.signOut()
        #expect(device.files.map(\.clientMsgId) == ids)
        // Nor does the server when it ends that person's session.
        await signIn("grace", on: device)
        #expect(shown(on: device).isEmpty)
        await device.app.forceOut()

        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == ids)
        #expect(await device.server.posts.count == posts + 1)
    }

    /// Two people wait on one phone: each finds their own.
    @Test func eachPersonFindsTheirOwn() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        await signIn("grace", on: device)
        _ = device.app.feed().enqueue("hers")
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.body) == ["failed", "waiting"])
        await device.app.signOut()
        await signIn("grace", on: device)
        #expect(shown(on: device).map(\.body) == ["hers"])
        #expect(shown(on: device).map(\.delivery) == [.failed])
    }

    // MARK: the person signs out

    /// Messages that came back from an ended session go with the sign-out like the others.
    @Test func aSignOutDeletesWhatCameBack() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        await signIn("ada", on: device)
        await device.app.signOut()
        #expect(!FileManager.default.fileExists(atPath: device.directory.path(percentEncoded: false)))
        await signIn("ada", on: device)
        #expect(shown(on: device).isEmpty)
    }

    /// The first sign-out is still out when another person has come and the server has ended that
    /// session too: its end touches nothing of theirs.
    @Test func aLateSignOutTouchesNothingOfTheNextPerson() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.server.holdLogout()
        let leaving = Task { await device.app.session.signOut() }
        #expect(await until { await device.server.isHolding })
        await device.app.forceOut()
        await signIn("grace", on: device)
        let hers = try #require(device.app.feed().enqueue("hers"))
        await device.app.forceOut()
        await device.server.release()
        await leaving.value
        #expect(device.files.map(\.clientMsgId) == [hers])
        await signIn("grace", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == [hers])
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(shown(on: device).isEmpty)
    }

    /// Neither the mark nor the deletion worked at the press, and the app ends at any step after the
    /// disk is well again: once the session is gone, the messages are.
    @Test func aSignOutWhosePressFailedKeepsNothing() async throws {
        var ended = 0
        for steps in 0..<30 {
            let device = await Device.started()
            _ = try await unsent(on: device)
            device.app.storage.faults.withLock { $0.delete = true; $0.revoke = true }
            await device.server.holdLogout()
            let leaving = Task { await device.app.session.signOut() }
            #expect(await until { await device.server.isHolding })
            #expect(device.files.count == 2)
            device.app.storage.faults.withLock { $0 = .init() }
            device.app.life.end(after: steps)
            await device.server.release()
            await leaving.value
            let over = device.app.life.over
            if over { ended += 1 }
            // Read by hand: a start would send what a session that still stands has left.
            if device.keychain.item.withLock({ $0.pair }) == nil {
                await device.restart()
                await signIn("ada", on: device)
                #expect(shown(on: device).isEmpty && device.files.isEmpty, "ended before step \(steps)")
            }
            if !over { break }
        }
        #expect(ended > 3 && ended < 30)
    }

    /// The server ends the session while the sign-out's request is out.
    @Test func theServersEndDuringASignOutKeepsNothing() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.server.holdLogout()
        let leaving = Task { await device.app.session.signOut() }
        #expect(await until { await device.server.isHolding })
        #expect(device.files.isEmpty)
        // The screens are still there: nothing more is written.
        #expect(device.app.feed().send("too late") == .refused)
        await device.app.endSession(forced: true)
        #expect(device.app.session.state == .signedOut)
        await device.server.release()
        await leaving.value
        await signIn("ada", on: device)
        #expect(shown(on: device).isEmpty)
        #expect(device.files.isEmpty)
    }

    /// The records cannot be read at the press: the app knows its messages all the same.
    @Test func aSignOutDeletesRecordsItCannotRead() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        device.app.storage.faults.withLock { $0.hide = true }
        await device.server.holdLogout()
        let leaving = Task { await device.app.session.signOut() }
        #expect(await until { await device.server.isHolding })
        #expect(device.files.isEmpty)
        await device.server.release()
        await leaving.value
    }

    /// Nothing could be deleted or marked at the press; at the end it can.
    @Test func theServersEndDuringASignOutDeletesWhatThePressCouldNot() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        device.app.storage.faults.withLock { $0.delete = true; $0.revoke = true }
        await device.server.holdLogout()
        let leaving = Task { await device.app.session.signOut() }
        #expect(await until { await device.server.isHolding })
        #expect(device.files.count == 2)
        device.app.storage.faults.withLock { $0 = .init() }
        await device.app.endSession(forced: true)
        #expect(device.files.isEmpty)
        await device.server.release()
        await leaving.value
    }

    /// Signed in again, and out before the profile came: only the token names the person.
    @Test func aSignOutBeforeTheProfileDeletesWhatWaited() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        let claims = Data(#"{"sub":"\#(World.ada)","n":"\u{44F}?>"}"#.utf8).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
        await device.server.give(accessToken: "h.\(claims).s")
        await device.server.failProfile(true)
        await device.app.signIn("ada")
        #expect(device.app.session.outbox == nil)
        #expect(device.files.count == 2)
        await device.app.signOut()
        #expect(device.files.isEmpty)
    }

    /// The profile comes while the sign-out's request is out: what waited is neither shown nor kept.
    @Test func aProfileDuringASignOutBringsNothingBack() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        await device.server.failProfile(true)
        await device.app.signIn("ada")
        await device.server.failProfile(false)
        await device.server.holdLogout()
        let leaving = Task { await device.app.session.signOut() }
        #expect(await until { await device.server.isHolding })
        await device.app.session.refreshProfile()
        await device.app.directory.load(workspace: "team")
        #expect(shown(on: device).isEmpty)
        #expect(device.app.feed().send("too late") == .refused)
        #expect(device.files.isEmpty)
        await device.server.release()
        await leaving.value
        #expect(device.files.isEmpty)
    }

    // MARK: the app ends at any step

    /// Whatever step the app ended before, the messages are there for the same person.
    @Test func theAppMayEndAnywhereWhileTheServerEndsTheSession() async throws {
        var ended = 0
        for steps in 0..<30 {
            let device = await Device.started()
            let ids = try await unsent(on: device)
            device.app.life.end(after: steps)
            await device.app.forceOut()
            await device.app.signIn("ada")
            let over = device.app.life.over
            if over { ended += 1 }
            await device.restart(stepsLeft: steps % 4)
            await device.restart()
            if device.app.session.user == nil {
                await device.app.signIn("ada")
                await device.app.directory.load(workspace: "team")
                #expect(shown(on: device).map(\.delivery) == [.failed, .failed], "ended before step \(steps)")
            }
            // Before the first step the session goes on, and with it the sending.
            await device.settle()
            let there = await device.server.rows.map(\.key) + shown(on: device).map(\.clientMsgId)
            #expect(Set(there) == Set(ids) && there.count == 2, "ended before step \(steps)")
            if !over { break }
        }
        #expect(ended > 3 && ended < 30)
    }

    /// Once the session is gone from the device, nothing of a sign-out comes back.
    @Test func theAppMayEndAnywhereInASignOut() async throws {
        var ended = 0
        for steps in 0..<30 {
            let device = await Device.started()
            _ = try await unsent(on: device)
            device.app.life.end(after: steps)
            await device.app.signOut()
            let over = device.app.life.over
            if over { ended += 1 }
            await device.restart(stepsLeft: steps % 4)
            await device.restart()
            // Before the first step nothing has happened; from then on the messages are gone.
            if steps > 0 { #expect(shown(on: device).isEmpty, "ended before step \(steps)") }
            if device.app.session.user == nil { await signIn("ada", on: device) }
            if steps > 0 {
                #expect(shown(on: device).isEmpty && device.files.isEmpty, "ended before step \(steps)")
            }
            if !over { break }
        }
        #expect(ended > 3 && ended < 30)
    }

    // MARK: at the moment of the end

    /// Pressed after the token was refused and before the app heard of it.
    @Test func aMessageWrittenAtTheEndWaitsToo() async throws {
        let device = await Device.started()
        let old = device.app.feed()
        _ = device.app.tokens.rotate(from: device.app.tokens.tokens?.refreshToken ?? "", to: nil)
        let id = try #require(old.send("last words").id)
        device.app.session.sessionEnded()
        device.app.session.sessionEnded()
        #expect(old.send("too late") == .refused)
        device.app.signedOut()
        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == [id])
        #expect(await device.server.posts.isEmpty)
    }

    /// The same person is back before the app heard of the end: the late news changes nothing.
    @Test func theSamePersonMaySignInBeforeTheEndIsHeardOf() async throws {
        let device = await Device.started()
        let ids = try await unsent(on: device)
        _ = device.app.tokens.rotate(from: device.app.tokens.tokens?.refreshToken ?? "", to: nil)
        await device.app.signIn("ada")
        device.app.session.sessionEnded()
        device.app.signedOut()
        await device.app.directory.load(workspace: "team")
        #expect(shown(on: device).map(\.clientMsgId) == ids)
        #expect(shown(on: device).map(\.delivery) == [.failed, .failed])
    }

    /// The request was out when the session ended, and its answer still says that the message is stored.
    @Test(arguments: [false, true]) func anAnswerAfterTheEndStillCounts(signedIn: Bool) async throws {
        let device = await Device.started()
        await device.server.hold()
        let sent = try #require(device.app.feed().send("on its way").id)
        let behind = try #require(device.app.feed().send("behind it").id)
        #expect(await until { await device.server.isHolding })
        await device.app.forceOut()
        #expect(device.files.map(\.clientMsgId) == [sent, behind])
        // Without the search, which would find it as well.
        await device.server.failSearch(true)
        if signedIn {
            await signIn("ada", on: device)
            #expect(shown(on: device).map(\.clientMsgId) == [sent, behind])
        }
        await device.server.release()
        #expect(await until { device.files.map(\.clientMsgId) == [behind] })
        if !signedIn { await signIn("ada", on: device) }
        #expect(await until { shown(on: device).map(\.clientMsgId) == [behind] })
        #expect(await device.server.bodies() == ["on its way"])
    }

    /// The first person's composer is still there after the next sign-in: Send stores nothing as either.
    @Test func anOldComposerWritesNothingAsTheNextPerson() async throws {
        let device = await Device.started()
        let old = device.app.feed()
        old.draft = "hers alone"
        await device.app.endSession(forced: true)
        await device.app.signIn("grace")
        #expect(device.app.directory.sendDraft(of: old) == .refused)
        // It is on the device, for her (UL-611).
        #expect(old.draft.isEmpty)
        #expect(device.drafts == ["hers alone"])
        #expect(device.files.isEmpty)
        device.app.signedOut()
        await device.app.directory.load(workspace: "team")
        #expect(shown(on: device).isEmpty && device.app.feed().timeline.isEmpty)
        #expect(await device.server.posts.isEmpty)
    }

    // MARK: stored after all

    /// The answer was lost and others wrote a lot since: no page on screen shows it.
    @Test func aStoredMessageWhoseAnswerWasLostIsNotUnsent() async throws {
        let device = await Device.started()
        await device.server.fail(.answerLost)
        let stored = try #require(device.app.feed().send("stored").id)
        await device.settle(until: .failed)
        let never = try #require(device.app.feed().enqueue("never sent"))
        for number in 0..<130 { await device.server.post("\(number)") }
        await device.app.forceOut()

        await device.server.failSearch(true)
        await signIn("ada", on: device)
        #expect(await until { await device.server.searches == 1 })
        await quiet()
        #expect(shown(on: device).map(\.clientMsgId) == [stored, never])
        // The next answer of the profile goes on.
        await device.server.failSearch(false)
        await device.app.session.refreshProfile()
        #expect(await until { shown(on: device).map(\.clientMsgId) == [never] })
        #expect(await until { device.files.map(\.searchUntil) == [nil] })
        #expect(await device.server.searches == 4)
        // Nothing is left to look for.
        await device.app.session.refreshProfile()
        await quiet()
        #expect(await device.server.searches == 4)
        #expect(await device.server.posts.count == 1)
    }

    /// The search is a request about the channel like any other: its refusal closes the channel on screen.
    @Test func aRefusedSearchClosesTheChannel() async throws {
        let device = await Device.started()
        await device.server.fail(.answerLost)
        _ = try #require(device.app.feed().send("stored").id)
        await device.settle(until: .failed)
        await device.app.forceOut()
        await device.server.failSearch(true)
        await signIn("ada", on: device)
        #expect(await until { await device.server.searches == 1 })
        await quiet()
        let feed = device.app.feed()
        #expect(feed.closings == 0)
        await device.server.failSearch(false)
        await device.server.close(World.general)
        await device.app.session.refreshProfile()
        #expect(await until { feed.closings > 0 })
    }

    /// The same while nobody has opened the channel in this sign-in.
    @Test func aRefusedSearchIsHeardWithoutAFeed() async throws {
        let device = await Device.started()
        await device.server.fail(.answerLost)
        _ = try #require(device.app.feed().send("stored").id)
        await device.settle(until: .failed)
        await device.app.forceOut()
        await device.server.failSearch(true)
        await signIn("ada", on: device)
        #expect(await until { await device.server.searches == 1 })
        await quiet()
        let directory = device.app.directory
        #expect(directory.title(for: World.general) == "general")
        await device.server.failSearch(false)
        await device.server.refuseMessages(true, of: World.general)
        await device.server.failLists(true)
        await device.app.session.refreshProfile()
        #expect(await until { directory.isClosed(World.general) })
        #expect(directory.title(for: World.general) == nil)
    }

    /// What was written long after the session cannot be it: the search ends there.
    @Test func theSearchEndsADayAfterTheSession() async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("never sent"))
        let format = ISO8601DateFormatter()
        for number in 0..<200 {
            let at = Date.now.addingTimeInterval(number < 50 ? 0 : 2 * 24 * 60 * 60)
            await device.server.post(
                "\(number)", createdAt: format.string(from: at).replacingOccurrences(of: "Z", with: ".000Z"))
        }
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(await until { device.files.first?.searchUntil == nil })
        #expect(await device.server.searches == 2)
        #expect(shown(on: device).map(\.clientMsgId) == [id])
    }

    /// A channel the user has lost, or one the server is in trouble with, does not hold up the others.
    @Test(arguments: [true, false]) func theSearchGoesOnPastAChannelThatIsRefused(lost: Bool) async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("no channel"))
        await device.server.fail(.answerLost)
        let stored = try #require(device.app.feed(World.random).send("stored").id)
        #expect(await until { device.app.unsent(World.random).map(\.delivery) == [.failed] })
        if lost {
            await device.server.close(World.general)
        } else {
            await device.server.failSearch(true, only: World.general)
        }
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(await until { !device.files.contains { $0.clientMsgId == stored } })
        // The lost one goes with the server's word (UL-945).
        #expect(await until { self.shown(on: device).map(\.body) == (lost ? [] : ["no channel"]) })
    }

    /// Without a connection one request is enough: the next answer of the profile starts again.
    @Test func theSearchStopsWithoutAConnection() async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("first"))
        _ = try #require(device.app.feed(World.random).enqueue("second"))
        await device.server.cutOff(World.general)
        await device.app.forceOut()
        await signIn("ada", on: device)
        await quiet()
        #expect(await device.server.searches == 0)
        #expect(device.files.allSatisfy { $0.searchUntil != nil })
    }

    /// Nobody can see it there: it goes thirty days after the end, and only then. Whether the search is over,
    /// or had no place to start at, changes nothing. Without the lists, which would ask sooner (UL-945). Once
    /// the server has said that the channel is lost, a newer message goes with it.
    @Test(arguments: [(29.0, true), (31.0, false)], [false, true])
    func aMessageOfALostChannelDoesNotStayForGood(age: (days: Double, there: Bool), placed: Bool) async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("lost"))
        let recent = try #require(device.app.feed().enqueue("recent"))
        _ = try #require(device.app.feed(World.random).enqueue("in sight"))
        await device.app.forceOut()
        if !placed {
            for var record in device.files {
                record.afterSeq = nil
                try device.app.storage.save(record)
            }
        }
        await signIn("ada", on: device)
        // The search is over, with the channel still there.
        #expect(await until { device.files.allSatisfy { $0.searchUntil == nil } })
        for var record in device.files {
            #expect(record.keptSince != nil)
            if record.clientMsgId != recent {
                record.keptSince = Date.now.addingTimeInterval(-age.days * 24 * 60 * 60)
            }
            try device.app.storage.save(record)
        }
        await device.server.close(World.general)
        let left = (age.there ? ["lost", "recent"] : []) + ["in sight"]
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        #expect(await until { device.files.map(\.body) == left })
        await quiet()
        #expect(device.files.map(\.body) == left)
        #expect(device.app.unsent(World.random).map(\.body) == ["in sight"])
    }

    /// A server that is in trouble has not said that the channel is lost.
    @Test func aServerErrorDoesNotMakeAChannelLost() async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("in sight"))
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(await until { device.files.allSatisfy { $0.searchUntil == nil } })
        for var record in device.files {
            record.keptSince = Date.now.addingTimeInterval(-31 * 24 * 60 * 60)
            try device.app.storage.save(record)
        }
        await device.server.failSearch(true)
        await device.restart()
        await quiet(rounds: 5)
        #expect(device.files.map(\.clientMsgId) == [id])
        #expect(shown(on: device).map(\.clientMsgId) == [id])
    }

    /// No answer about one channel, in the search or after it, does not hold up the check of the others.
    @Test(arguments: [World.general, World.random], [false, true])
    func aChannelWithoutAnAnswerDoesNotKeepTheOthers(cutOff: String, searching: Bool) async throws {
        let device = await Device.started()
        let lost = cutOff == World.general ? World.random : World.general
        _ = try #require(device.app.feed(lost).enqueue("lost"))
        let kept = try #require(device.app.feed(cutOff).enqueue("kept"))
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(await until { device.files.allSatisfy { $0.searchUntil == nil } })
        for var record in device.files {
            record.keptSince = Date.now.addingTimeInterval(-31 * 24 * 60 * 60)
            if searching, record.clientMsgId == kept { record.searchUntil = .now }
            try device.app.storage.save(record)
        }
        await device.server.close(lost)
        await device.server.cutOff(cutOff)
        await device.restart()
        #expect(await until { device.files.map(\.clientMsgId) == [kept] })
    }

    /// The thirty days of a message that is back with its author go on over another end of the session, and
    /// a clock set back does not make them longer.
    @Test func theDaysOfAKeptMessageDoNotStartOver() async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("kept"))
        await device.app.forceOut()
        await signIn("ada", on: device)
        let earlier = Date.now.addingTimeInterval(-20 * 24 * 60 * 60)
        func keep(since date: Date) throws {
            var record = try #require(device.files.first)
            record.keptSince = date
            try device.app.storage.save(record)
        }
        try keep(since: earlier)
        await device.restart()
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(device.files.first?.keptSince == earlier)
        try keep(since: .now.addingTimeInterval(5 * 24 * 60 * 60))
        await device.restart()
        let since = try #require(device.files.first?.keptSince)
        #expect(since <= .now)
    }

    /// The first message of a channel is looked for from its beginning, whatever the lists said of it.
    @Test func theFirstMessageOfAnEmptyChannelHasAPlace() async throws {
        let device = await Device.started()
        #expect(device.app.feed().enqueue("listed") != nil)
        #expect(device.files.map(\.afterSeq) == [0])
        let outbox = try #require(device.app.session.outbox)
        let feed = MessageFeed(
            client: device.app.client, workspaceSlug: "team", channelID: World.random, authorID: World.ada,
            outbox: outbox, clock: ManualClock())
        #expect(feed.enqueue("not loaded") != nil)
        #expect(device.files.last?.afterSeq == nil)
        await feed.loadLatest()
        #expect(feed.enqueue("loaded, empty") != nil)
        #expect(device.files.last?.afterSeq == 0)
    }

    /// The user is faster than the search: the server has the message once.
    @Test func aRetryOfAStoredMessageDoublesNothing() async throws {
        let device = await Device.started()
        await device.server.fail(.answerLost)
        let id = try #require(device.app.feed().send("stored").id)
        await device.settle(until: .failed)
        await device.app.forceOut()
        await device.server.failSearch(true)
        await signIn("ada", on: device)
        device.app.feed().retry(id)
        await device.settle()
        #expect(shown(on: device).isEmpty && device.files.isEmpty)
        #expect(await device.server.rows.map(\.key) == [id])
    }

    // MARK: deleted

    /// The record could not be deleted: its mark holds over the end of the session, for anybody.
    @Test(arguments: [false, true]) func aDeletedMessageDoesNotComeBack(anotherFirst: Bool) async throws {
        let device = await Device.started()
        let ids = try await unsent(on: device)
        device.app.storage.faults.withLock { $0.delete = true }
        #expect(device.app.feed().discard(ids[0]))
        await device.app.forceOut()
        #expect(device.files.count == 2)
        if anotherFirst {
            await signIn("grace", on: device)
            await device.app.forceOut()
        }
        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == [ids[1]])
        await device.restart()
        await device.settle()
        #expect(device.files.map(\.clientMsgId) == [ids[1]])
    }

    /// Thirty days after the end, whoever is signed in then.
    @Test(arguments: [nil, "ada", "grace"]) func theyAreDeletedAfterThirtyDays(next: String?) async throws {
        let began = Date.now
        for (days, there) in [(29.9, true), (30.1, false)] {
            let device = await Device.started()
            _ = try await unsent(on: device)
            await device.app.forceOut()
            for var record in device.files {
                #expect((began...Date.now).contains(try #require(record.endedAt)))
                record.endedAt = Date.now.addingTimeInterval(-days * 24 * 60 * 60)
                try device.app.storage.save(record)
            }
            if let next { await signIn(next, on: device) } else { await device.restart() }
            #expect(device.files.count == (there ? 2 : 0))
            if next == "ada" { #expect(shown(on: device).count == (there ? 2 : 0)) }
        }
    }

    /// Nobody's profile is needed for that: another person is signed in, and the start is offline.
    @Test func theyAreDeletedAtAStartWithoutAProfile() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        await signIn("grace", on: device)
        _ = device.app.feed().enqueue("hers")
        for var record in device.files where record.authorId == World.ada {
            record.endedAt = Date.now.addingTimeInterval(-31 * 24 * 60 * 60)
            try device.app.storage.save(record)
        }
        await device.server.failProfile(true)
        await device.restart()
        #expect(device.app.session.user == nil)
        #expect(device.files.map(\.body) == ["hers"])
    }

    /// The phone's clock went back after the end: the thirty days count from now.
    @Test func aClockSetBackDoesNotKeepThemLonger() async throws {
        let began = Date.now
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        for var record in device.files {
            record.endedAt = Date.now.addingTimeInterval(365 * 24 * 60 * 60)
            try device.app.storage.save(record)
        }
        await device.restart()
        #expect(device.files.allSatisfy { $0.endedAt.map((began...Date.now).contains) == true })
    }

    /// Another end starts another thirty days.
    @Test func theThirtyDaysStartAgainWithTheNextEnd() async throws {
        let began = Date.now
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        for var record in device.files {
            record.endedAt = Date.now.addingTimeInterval(-29 * 24 * 60 * 60)
            try device.app.storage.save(record)
        }
        await signIn("ada", on: device)
        #expect(device.files.map(\.endedAt) == [nil, nil])
        await device.app.forceOut()
        #expect(device.files.allSatisfy { $0.endedAt.map((began...Date.now).contains) == true })
    }

    // MARK: the files

    /// A start that could not read the session took it for ended; the next one can.
    @Test func aSessionTakenForEndedGoesOn() async throws {
        let device = await Device.started()
        let ids = try await unsent(on: device)
        device.app.storage.settle(signIn: nil)
        #expect(device.files.allSatisfy { $0.endedAt != nil })
        await device.restart()
        await device.settle()
        #expect(await device.server.rows.map(\.key) == [ids[1]])
        // Or the thirty days would count from that start.
        #expect(device.files.map(\.clientMsgId) == [ids[0]] && device.files.map(\.endedAt) == [nil])
    }

    /// The end removes what is no record: the server's limit, damaged and half-written files. A record that
    /// cannot be read stays, also at a sign-out, and goes once it can be read and is that person's.
    @Test func onlyWhatIsNoRecordGoesUnread() async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("stays"))
        let locked = try copy(id, on: device, locked: true)
        let newer = try copy(id, on: device, version: 4)
        func url(_ name: String) -> URL { device.directory.appending(path: name) }
        let all = Set([id, locked, newer].map { "\($0).json" })
        try Data("{".utf8).write(to: url("cut.json"))
        try Data("text".utf8).write(to: url(".half-written"))
        try device.app.storage.saveLimit(SendLimit(signIn: "first", until: .now))
        await device.app.forceOut()
        #expect(Set(names(on: device)) == all.union(["revoked.marks"]))
        #expect(try device.directory.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
        await signIn("ada", on: device)
        await device.app.signOut()
        #expect(Set(names(on: device)) == all.subtracting(["\(id).json"]).union(["revoked.marks"]))
        try unlock(locked, on: device)
        await device.restart()
        #expect(Set(names(on: device)) == ["\(newer).json", "revoked.marks"])
        // The newer app is back, for which it is a record like the others.
        try copy(newer, on: device, version: 1, as: newer)
        await signIn("ada", on: device)
        #expect(shown(on: device).isEmpty && device.files.isEmpty)
    }

    /// Another copy of the record [id], as if it had been written beside it.
    @discardableResult
    private func copy(
        _ id: String, on device: Device, version: Int? = nil, author: String = World.ada, signIn: String? = nil,
        createdAt: Double? = nil, locked: Bool = false, as name: String = ClientMessageID.make()
    ) throws -> String {
        var fields = try #require(
            try JSONSerialization.jsonObject(with: Data(contentsOf: device.directory.appending(path: "\(id).json")))
                as? [String: Any])
        (fields["clientMsgId"], fields["authorId"]) = (name, author)
        if let version { fields["version"] = version }
        if let signIn { fields["signIn"] = signIn }
        if let createdAt { fields["createdAt"] = createdAt }
        let file = device.directory.appending(path: "\(name).json")
        try JSONSerialization.data(withJSONObject: fields).write(to: file)
        if locked { try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: file.path(percentEncoded: false)) }
        return name
    }

    private func unlock(_ id: String, on device: Device) throws {
        try FileManager.default.setAttributes(
            [.posixPermissions: 0o600], ofItemAtPath: device.directory.appending(path: "\(id).json").path(percentEncoded: false))
    }

    private func names(on device: Device) -> [String] {
        (try? FileManager.default.contentsOfDirectory(atPath: device.directory.path(percentEncoded: false))) ?? []
    }

    // MARK: what cannot be read is no evidence

    /// Ada's message cannot be read while Grace is there and signs out.
    @Test func aSignOutLeavesAnUnreadableRecordOfAnotherPerson() async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("hers"))
        await device.app.forceOut()
        try FileManager.default.setAttributes(
            [.posixPermissions: 0], ofItemAtPath: device.directory.appending(path: "\(id).json").path(percentEncoded: false))
        await signIn("grace", on: device)
        _ = device.app.feed().enqueue("of Grace")
        await device.app.signOut()
        try unlock(id, on: device)
        await signIn("grace", on: device)
        #expect(shown(on: device).isEmpty)
        await device.app.signOut()
        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == [id])
        // Nothing is left of the sign-outs.
        #expect(try device.app.storage.loadRevoked()?.signedOut == nil)
    }

    /// Ada signs out before her profile came, while her message from an earlier session cannot be read, and
    /// the app may end during the request. Read again, it goes; what she writes after that stays, whatever
    /// the clock says and although the note could not be read, or not be taken away, in between.
    @Test(arguments: [false, true], [false, true])
    func aSignOutHoldsForWhatCouldNotBeRead(appEnds: Bool, marksFail: Bool) async throws {
        let device = await Device.started()
        let old = try #require(device.app.feed().enqueue("old"))
        await device.app.forceOut()
        try copy(old, on: device, author: World.grace, signIn: "of Grace")
        let locked = try copy(old, on: device, locked: true)
        await device.server.give(accessToken: token(of: World.ada))
        await device.server.failProfile(true)
        await device.app.signIn("ada")
        await device.server.holdLogout()
        let leaving = Task { await device.app.session.signOut() }
        #expect(await until { await device.server.isHolding })
        if appEnds { device.app.life.end() }
        await device.server.release()
        await leaving.value
        await device.server.failProfile(false)
        device.app.storage.faults.withLock { $0.hideMarks = marksFail; $0.revoke = marksFail }
        if appEnds { await device.restart() } else { await signIn("ada", on: device) }
        #expect(device.app.session.user != nil)
        #expect(names(on: device).contains("\(locked).json"))
        device.app.storage.faults.withLock { $0 = .init() }
        await device.server.fail([.refused], in: World.general)
        let new = try #require(device.app.feed().send("new").id)
        await device.settle()
        // The clock has been set back since the sign-out.
        var record = try #require(device.files.first { $0.clientMsgId == new })
        record = StoredMessage(
            clientMsgId: new, channelId: record.channelId, authorId: record.authorId, signIn: record.signIn,
            body: "new", createdAt: .now.addingTimeInterval(-7200), failed: true)
        try device.app.storage.save(record)
        await device.restart()
        try unlock(locked, on: device)
        await device.restart()
        await device.settle()
        #expect(shown(on: device).map(\.clientMsgId) == [new])
        #expect(device.files.filter { $0.authorId == World.ada }.map(\.clientMsgId) == [new])
        #expect(device.files.filter { $0.authorId == World.grace }.map(\.body) == ["old"])
        #expect(try device.app.storage.loadRevoked()?.signedOut == nil)
    }

    /// The app ended during the sign-out, so the same sign-in goes on: nothing written in it then is lost,
    /// also when that sign-in ends later.
    @Test func aSignInThatGoesOnIsNotNamed() async throws {
        let device = await Device.started()
        let old = try #require(device.app.feed().enqueue("old"))
        let locked = try copy(old, on: device, locked: true)
        await device.server.holdLogout()
        let leaving = Task { await device.app.session.signOut() }
        #expect(await until { await device.server.isHolding })
        #expect(try device.app.storage.loadRevoked()?.signedOut == nil)
        device.app.life.end()
        await device.server.release()
        await leaving.value
        await device.restart()
        await device.server.fail([.refused], in: World.general)
        let new = try #require(device.app.feed().send("new").id)
        await device.settle()
        await device.app.forceOut()
        try unlock(locked, on: device)
        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId).contains(new))
    }

    /// Written while the clock was ahead and not readable at two sign-outs, the clock set back in between.
    @Test func theClockDoesNotUndoASignOut() async throws {
        let device = await Device.started()
        let old = try #require(device.app.feed().enqueue("old"))
        let ahead = Date.now.addingTimeInterval(3600).timeIntervalSinceReferenceDate
        let locked = try copy(old, on: device, createdAt: ahead, locked: true)
        await device.app.signOut()
        await signIn("ada", on: device)
        await device.app.signOut()
        try unlock(locked, on: device)
        await signIn("ada", on: device)
        #expect(shown(on: device).isEmpty && device.files.isEmpty)
    }

    /// The first reading of a sign-in fails and a second would not: nothing is shown that the rule has not
    /// seen.
    @Test func nothingIsShownUnchecked() async throws {
        final class SecondReading: OutboxStorage {
            let inner: OutboxFiles
            let readings = Mutex(0)
            init(_ inner: OutboxFiles) { self.inner = inner }
            func scan() -> (records: [StoredMessage], complete: Bool) {
                readings.withLock { $0 += 1; return $0 } == 1 ? ([], false) : inner.scan()
            }
            func save(_ message: StoredMessage) throws { try inner.save(message) }
            func delete(_ clientMsgId: String) throws { try inner.delete(clientMsgId) }
            func loadRevoked() throws -> RevokedMessages? { try inner.loadRevoked() }
            func saveRevoked(_ revoked: RevokedMessages) throws { try inner.saveRevoked(revoked) }
            func tidy() throws { try inner.tidy() }
        }
        let device = await Device.started()
        let old = try #require(device.app.feed().enqueue("old"))
        let locked = try copy(old, on: device, locked: true)
        await device.app.signOut()
        try unlock(locked, on: device)
        let storage = SecondReading(OutboxFiles(directory: device.directory))
        let outbox = Outbox(client: device.app.client, accountID: World.ada, signIn: "next", storage: storage, clock: ManualClock())
        #expect(outbox.messages(in: World.general).isEmpty)
    }

    /// A sign-out that is not finished outlives another person's sign-out and marks written since.
    @Test func everyUnfinishedSignOutHolds() async throws {
        let device = await Device.started()
        let old = try #require(device.app.feed().enqueue("old"))
        let locked = try copy(old, on: device, locked: true)
        await device.app.signOut()
        await signIn("grace", on: device)
        let key = try #require(device.app.tokens.session?.key)
        _ = device.app.feed().enqueue("hers")
        let id = try #require(device.files.first?.clientMsgId)
        let hers = try copy(id, on: device, locked: true)
        await device.app.signOut()
        #expect(try device.app.storage.loadRevoked()?.signedOut == ["first", key])
        await signIn("ada", on: device)
        await device.server.fail([.refused], in: World.general)
        let deleted = try #require(device.app.feed().send("deleted").id)
        await device.settle()
        device.app.storage.faults.withLock { $0.delete = true }
        #expect(device.app.feed().discard(deleted))
        let marks = try #require(try device.app.storage.loadRevoked())
        #expect(marks.clientMsgIds == [deleted] && marks.signedOut?.count == 2)
        try unlock(locked, on: device)
        try unlock(hers, on: device)
        await device.restart()
        #expect(device.files.isEmpty)
    }

    /// The note alone: which sign-ins it names, and for how long.
    @Test func theNoteNamesOnlySignInsThatAreOver() async throws {
        let device = await Device.started()
        let storage = device.app.storage
        func record(_ signIn: String?) throws -> String {
            let id = ClientMessageID.make()
            try storage.save(StoredMessage(
                clientMsgId: id, channelId: World.general, authorId: World.ada, signIn: signIn, body: "b",
                createdAt: .now, failed: true))
            return id
        }
        func lock(_ id: String) throws {
            try FileManager.default.setAttributes(
                [.posixPermissions: 0], ofItemAtPath: device.directory.appending(path: "\(id).json").path(percentEncoded: false))
        }
        // Whose an earlier sign-in was comes from its record, while that can be read.
        let earlier = try record("earlier")
        let keyless = try record(nil)
        storage.settle(signIn: nil)
        #expect(try storage.loadRevoked()?.signIns == ["earlier": World.ada])
        for id in [earlier, keyless] { try lock(id) }
        // Without a key it could be anybody's.
        storage.forget(signIn: "", accountID: World.ada) { _ in true }
        #expect(try storage.loadRevoked()?.signedOut == ["earlier"])
        // Read again but not deleted: the note stays.
        for id in [earlier, keyless] { try unlock(id, on: device) }
        storage.faults.withLock { $0.delete = true }
        #expect(storage.settle(signIn: nil).records.map(\.clientMsgId) == [keyless])
        #expect(try storage.loadRevoked()?.signedOut == ["earlier"])
        // Never against the sign-in that is the current one after all.
        storage.faults.withLock { $0.delete = false }
        #expect(storage.settle(signIn: "earlier").records.count == 2)
        #expect(storage.settle(signIn: nil).records.map(\.clientMsgId) == [keyless])
    }

    /// Whose an ended sign-in was could not be noted: a record of it that can be read says so at the sign-out,
    /// for the one that cannot.
    @Test func aReadableRecordNamesItsSignIn() async throws {
        let device = await Device.started()
        let old = try #require(device.app.feed().enqueue("old"))
        _ = try copy(old, on: device, signIn: "earlier")
        let locked = try copy(old, on: device, signIn: "earlier", locked: true)
        let storage = device.app.storage
        storage.forget(signIn: "now", accountID: World.ada) { $0 != "now" }
        #expect(try storage.loadRevoked()?.signedOut == ["earlier", "first"])
        try unlock(locked, on: device)
        #expect(storage.settle(signIn: nil).records.isEmpty)
    }

    /// The current sign-in has its person noted before it has any record.
    @Test func theCurrentSignInIsNoted() async throws {
        let storage = await Device.started().app.storage
        storage.settle(signIn: "now", accountID: World.grace)
        #expect(try storage.loadRevoked()?.signIns == ["now": World.grace])
    }

    private func token(of user: String) -> String {
        let claims = Data(#"{"sub":"\#(user)"}"#.utf8).base64EncodedString().replacingOccurrences(of: "=", with: "")
        return "h.\(claims).s"
    }

    /// The token was refused, and the person signs out before the app hears of it, with no profile yet.
    @Test func aSignOutAfterTheTokenIsGoneStillKnowsThePerson() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        let claims = Data(#"{"sub":"\#(World.ada)"}"#.utf8).base64EncodedString().replacingOccurrences(of: "=", with: "")
        await device.server.give(accessToken: "h.\(claims).s")
        await device.server.failProfile(true)
        await device.app.signIn("ada")
        _ = device.app.tokens.rotate(from: device.app.tokens.tokens?.refreshToken ?? "", to: nil)
        await device.app.session.signOut()
        #expect(device.files.isEmpty)
    }

    /// Two starts more than thirty days apart that could not read the session, which still stands.
    @Test func aSessionThatCannotBeReadIsNotOver() async throws {
        let device = await Device.started()
        let ids = try await unsent(on: device)
        let before = device.files
        device.keychain.locked.withLock { $0 = true }
        await device.restart()
        #expect(device.app.session.state == .signedOut)
        #expect(device.files == before)
        for var record in device.files {
            record.endedAt = Date.now.addingTimeInterval(-31 * 24 * 60 * 60)
            try device.app.storage.save(record)
        }
        await device.restart()
        #expect(device.files.map(\.clientMsgId) == ids)
        device.keychain.locked.withLock { $0 = false }
        await device.restart()
        await device.settle()
        #expect(device.files.map(\.clientMsgId) == [ids[0]])
        #expect(await device.server.rows.map(\.key) == [ids[1]])
    }

    /// Only "no such item" says that nobody is signed in.
    @Test func theKeychainTellsUnreadableFromAbsent() {
        func store(_ status: OSStatus, _ data: Data? = nil) -> KeychainTokenStore {
            KeychainTokenStore(service: "test") { _, result in
                result.pointee = data as CFTypeRef?
                return status
            }
        }
        #expect(!store(errSecItemNotFound).isUnreadable)
        #expect(store(errSecInteractionNotAllowed).isUnreadable)
        #expect(store(errSecSuccess).isUnreadable)
        #expect(store(errSecSuccess, Data("{".utf8)).isUnreadable)
        let whole = store(errSecSuccess, Data(#"{"accessToken":"a","refreshToken":"r","signIn":"k"}"#.utf8))
        #expect(!whole.isUnreadable && whole.session?.key == "k")
        #expect(store(errSecInteractionNotAllowed).session == nil)
        // A sign-in is over only if the next start cannot find it.
        #expect(!whole.isOver("k") && whole.isOver("another"))
        #expect(store(errSecItemNotFound).isOver("k"))
        #expect(!store(errSecInteractionNotAllowed).isOver("k"))
        // The item could not be replaced: the app goes on as "new", and the next start is "k" again.
        let items = Mutex(["new"])
        let stale = KeychainTokenStore(service: "test") { _, result in
            let key = items.withLock { $0.popLast() } ?? "k"
            result.pointee = Data(#"{"accessToken":"a","refreshToken":"r","signIn":"\#(key)"}"#.utf8) as CFData
            return errSecSuccess
        }
        #expect(stale.session?.key == "new")
        #expect(!stale.isOver("k") && !stale.isOver("new") && stale.isOver("another"))
    }

    // MARK: a deletion that fails

    /// The late answer is the only one that says so: the mark keeps it over the next start.
    @Test func aStoredMessageThatCannotBeDeletedDoesNotComeBack() async throws {
        let device = await Device.started()
        await device.server.hold()
        let id = try #require(device.app.feed().send("stored").id)
        #expect(await until { await device.server.isHolding })
        await device.app.forceOut()
        device.app.storage.faults.withLock { $0.delete = true }
        await device.server.release()
        #expect(await until { (try? device.app.storage.loadRevoked())??.clientMsgIds == [id] })
        #expect(device.files.count == 1)
        await device.server.failSearch(true)
        await signIn("ada", on: device)
        #expect(shown(on: device).isEmpty)
        await device.restart()
        #expect(shown(on: device).isEmpty && device.files.isEmpty)
    }

    /// The mark of a late answer goes beside those written since.
    @Test func aLateMarkLeavesTheOthers() async throws {
        let device = await Device.started()
        await device.server.hold()
        let id = try #require(device.app.feed().send("stored").id)
        #expect(await until { await device.server.isHolding })
        await device.app.forceOut()
        await signIn("grace", on: device)
        await device.server.fail([.refused], in: World.random)
        let hers = try #require(device.app.feed(World.random).send("hers").id)
        await device.settle(until: .failed)
        device.app.storage.faults.withLock { $0.delete = true }
        #expect(device.app.feed(World.random).discard(hers))
        await device.server.release()
        #expect(await until { (try? device.app.storage.loadRevoked())??.clientMsgIds == [id, hers] })
    }

    /// Thirty days are over, and the record cannot be deleted: it does not come back for that.
    @Test func anExpiredMessageThatCannotBeDeletedStaysAway() async throws {
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        for var record in device.files {
            record.endedAt = Date.now.addingTimeInterval(-31 * 24 * 60 * 60)
            try device.app.storage.save(record)
        }
        device.app.storage.faults.withLock { $0.delete = true }
        await signIn("ada", on: device)
        #expect(shown(on: device).isEmpty && device.files.count == 2)
        // The clock was wrong, and is set right.
        for var record in device.files {
            record.endedAt = .now
            try device.app.storage.save(record)
        }
        await device.restart()
        #expect(shown(on: device).isEmpty && device.files.isEmpty)
    }

    /// Signed out of, but the marks that say so cannot be read at the next sign-in: only its author sees it,
    /// and it goes once they can be read, unless the author has pressed Retry since.
    @Test(arguments: [false, true]) func unreadableMarksHoldLater(retried: Bool) async throws {
        let device = await Device.started()
        let old = try #require(device.app.feed().enqueue("old"))
        let locked = try copy(old, on: device, locked: true)
        await device.app.signOut()
        try unlock(locked, on: device)
        device.app.storage.faults.withLock { $0.hideMarks = true }
        await signIn("grace", on: device)
        #expect(shown(on: device).isEmpty)
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == [locked])
        #expect(await until { device.files.map(\.searchUntil) == [nil] })
        #expect(device.files.map(\.signIn) == ["first"])
        #expect(await device.server.posts.isEmpty)
        if retried {
            await device.server.fail([.refused], in: World.general)
            device.app.feed().retry(locked)
            await device.settle()
        }
        await device.restart()
        #expect(shown(on: device).map(\.clientMsgId) == (retried ? [locked] : []))
        #expect(device.files.count == (retried ? 1 : 0))
    }

    /// Marks damaged for good: the messages wait, and the next sign-in works with marks again.
    @Test func damagedMarksDoNotStay() async throws {
        let device = await Device.started()
        let ids = try await unsent(on: device)
        try device.app.storage.saveRevoked(RevokedMessages(signIn: "first", clientMsgIds: []))
        try Data("{".utf8).write(to: device.directory.appending(path: "revoked.marks"))
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == ids)
        #expect(try device.app.storage.loadRevoked()?.clientMsgIds == [])
    }

    /// Records as the app wrote them before UL-875, of the session that ends after the update.
    @Test func recordsFromBeforeTheUpdateWaitToo() async throws {
        let device = await Device.started()
        let id = ClientMessageID.make()
        let now = Date.now.timeIntervalSinceReferenceDate
        try FileManager.default.createDirectory(at: device.directory, withIntermediateDirectories: true)
        try Data(
            #"{"version":1,"clientMsgId":"\#(id)","channelId":"\#(World.general)","authorId":"\#(World.ada)","signIn":"first","body":"old","createdAt":\#(now),"failed":true,"retryAt":\#(now + 600),"attempts":3,"savedAt":\#(now)}"#
                .utf8
        ).write(to: device.directory.appending(path: "\(id).json"))
        await device.restart()
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(shown(on: device).map(\.clientMsgId) == [id])
        #expect(device.app.session.outbox?.busyChannels.isEmpty == true)
        #expect(await device.server.posts.isEmpty)
    }

    @Test func theTokenNamesItsUser() {
        func user(_ token: String) -> String? { SessionTokens(accessToken: token, refreshToken: "r").userID }
        #expect(user("h.eyJzdWIiOiJ1MSJ9.s") == "u1")
        #expect(user("a1") == nil)
        #expect(user("h..s") == nil)
        #expect(user("h.e30.s") == nil)
        #expect(user("h.%%%.s") == nil)
    }
}

extension Device {
    /// Until every message in sight has [delivery]; time stands still, so nothing is sent again.
    func settle(until delivery: FeedMessage.Delivery) async {
        _ = await until { World.channels.keys.allSatisfy { self.app.unsent($0).allSatisfy { $0.delivery == delivery } } }
    }
}
