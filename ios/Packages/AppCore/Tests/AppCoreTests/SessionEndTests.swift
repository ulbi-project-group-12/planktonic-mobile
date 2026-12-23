import Foundation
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
        #expect(!FileManager.default.fileExists(atPath: device.directory.path()))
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
        #expect(old.draft == "hers alone")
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

    /// A channel the user has lost does not hold up the others.
    @Test func theSearchGoesOnPastALostChannel() async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("no channel"))
        await device.server.fail(.answerLost)
        let stored = try #require(device.app.feed(World.random).send("stored").id)
        #expect(await until { device.app.unsent(World.random).map(\.delivery) == [.failed] })
        await device.server.close(World.general)
        await device.app.forceOut()
        await signIn("ada", on: device)
        #expect(await until { !device.files.contains { $0.clientMsgId == stored } })
        #expect(shown(on: device).map(\.body) == ["no channel"])
    }

    /// Nobody can see it there: it goes thirty days after the end, and only then.
    @Test(arguments: [(29.0, true), (31.0, false)])
    func aMessageOfALostChannelDoesNotStayForGood(days: Double, there: Bool) async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("lost"))
        _ = try #require(device.app.feed(World.random).enqueue("in sight"))
        await device.app.forceOut()
        await device.server.failSearch(true)
        await signIn("ada", on: device)
        await quiet()
        for var record in device.files {
            #expect(record.searchUntil != nil)
            record.searchUntil = Date.now.addingTimeInterval((1 - days) * 24 * 60 * 60)
            try device.app.storage.save(record)
        }
        await device.server.close(World.general)
        await device.server.failSearch(false)
        await device.restart()
        #expect(await until { device.files.last?.searchUntil == nil })
        #expect(device.files.map(\.body) == (there ? ["lost", "in sight"] : ["in sight"]))
    }

    /// The first message of a channel is looked for from its beginning, whatever the lists said of it.
    @Test func theFirstMessageOfAnEmptyChannelHasAPlace() async throws {
        let device = await Device.started()
        #expect(device.app.feed().enqueue("listed") != nil)
        #expect(device.files.map(\.afterSeq) == [0])
        let outbox = try #require(device.app.session.outbox)
        let feed = MessageFeed(
            client: device.app.client, workspaceSlug: "team", channelID: World.random, authorID: World.ada,
            outbox: outbox)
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
        for (days, there) in [(29.9, true), (30.1, false)] {
            let device = await Device.started()
            _ = try await unsent(on: device)
            await device.app.forceOut()
            for var record in device.files {
                #expect(abs(try #require(record.endedAt).timeIntervalSinceNow) < 60)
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
        let device = await Device.started()
        _ = try await unsent(on: device)
        await device.app.forceOut()
        for var record in device.files {
            record.endedAt = Date.now.addingTimeInterval(365 * 24 * 60 * 60)
            try device.app.storage.save(record)
        }
        await device.restart()
        #expect(device.files.allSatisfy { abs($0.endedAt?.timeIntervalSinceNow ?? 1e9) < 60 })
    }

    /// Another end starts another thirty days.
    @Test func theThirtyDaysStartAgainWithTheNextEnd() async throws {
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
        #expect(device.files.allSatisfy { abs($0.endedAt?.timeIntervalSinceNow ?? 1e9) < 60 })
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

    /// The end removes everything else: what the server's limit was, damaged records, half-written files.
    /// A record the system does not open now stays for later, until its person signs out.
    @Test func onlyReadableAndLockedRecordsStay() async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("stays"))
        let locked = ClientMessageID.make()
        let files = FileManager.default
        func url(_ name: String) -> URL { device.directory.appending(path: name) }
        try files.copyItem(at: url("\(id).json"), to: url("\(locked).json"))
        try files.setAttributes([.posixPermissions: 0], ofItemAtPath: url("\(locked).json").path())
        try Data("{".utf8).write(to: url("cut.json"))
        try Data("text".utf8).write(to: url(".half-written"))
        try device.app.storage.saveLimit(SendLimit(signIn: "first", until: .now))
        await device.app.forceOut()
        #expect(Set(try files.contentsOfDirectory(atPath: device.directory.path())) == ["\(id).json", "\(locked).json"])
        #expect(try device.directory.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
        await signIn("ada", on: device)
        await device.app.signOut()
        #expect(!files.fileExists(atPath: device.directory.path()))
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
