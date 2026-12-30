import Foundation
import Testing

@testable import AppCore

/// UL-611: what is typed and not sent survives the end of the app, for its person only, and a sent text never
/// comes back. Real files; the app can end between any two steps.
@MainActor
struct DraftTests {
    private let root = "0190f5c4-0000-7000-8000-00000000aaaa"

    private func composer(_ device: Device, _ channel: String = World.general) throws -> ThreadComposer {
        let feed = device.app.feed(channel)
        device.app.session.outbox?.openComposer(of: root, in: feed)
        return try #require(feed.threadComposers[root])
    }

    /// The pause of the writing passes.
    private func pass(_ device: Device) async {
        #expect(await until { device.clock.waiting > 0 })
        device.clock.advance(by: DraftStore.writePause)
    }

    // MARK: kept

    @Test func aDraftOfAChannelAndOfAThreadComeBackAfterARestart() async throws {
        let device = await Device.started()
        let feed = device.app.feed()
        feed.draft = "hi @Grace"
        feed.recordMentionPick(label: "Grace", userId: World.grace)
        device.app.feed(World.random).draft = "elsewhere"
        try composer(device).draft = "a reply"
        #expect(device.drafts.isEmpty)
        await pass(device)
        #expect(await until { device.drafts == ["a reply", "elsewhere", "hi @Grace"] })

        await device.restart()
        #expect(device.app.feed().draft == "hi @Grace")
        #expect(device.app.feed().draftBody == "hi <@\(World.grace)>")
        #expect(device.app.feed(World.random).draft == "elsewhere")
        #expect(device.app.feed(World.side).draft.isEmpty)
        #expect(try composer(device).draft == "a reply")
    }

    /// In the background at once; while somebody types, once a second at most.
    @Test func typingWritesOnceASecondAndTheBackgroundAtOnce() async {
        let device = await Device.started()
        let feed = device.app.feed()
        for text in ["a", "ab", "abc"] { feed.draft = text }
        #expect(await until { device.clock.waiting == 1 })
        device.clock.advance(by: .milliseconds(500))
        feed.draft = "abcd"
        #expect(device.app.drafts.written.withLock { $0 }.isEmpty)
        // Counted from the first letter: who types on is not made to wait.
        device.clock.advance(by: .milliseconds(500))
        #expect(await until { device.drafts == ["abcd"] })
        feed.draft = "abcde"
        device.app.session.outbox?.saveDrafts()
        #expect(device.app.drafts.written.withLock { $0 } == ["abcd", "abcde"])
        device.app.session.outbox?.saveDrafts()
        #expect(device.app.drafts.written.withLock { $0 }.count == 2)
    }

    @Test func leavingTheChannelWritesAtOnce() async {
        let device = await Device.started()
        let feed = device.app.feed()
        await feed.beginVisit(unread: nil)
        feed.draft = "half"
        feed.endVisit()
        #expect(device.drafts == ["half"])
    }

    /// By itself, with a pause that doubles up to a minute: the person may have stopped typing.
    @Test func aFailedWriteIsTriedAgainWithoutALoop() async {
        let device = await Device.started()
        device.app.drafts.faults.withLock { $0.save = true }
        device.app.feed().draft = "one"
        for pause in [1, 2, 4, 8, 16, 32, 60, 60] {
            #expect(await until { device.clock.waiting == 1 })
            let tries = device.app.life.steps
            device.clock.advance(by: .seconds(pause) - .milliseconds(1))
            await quiet()
            #expect(device.app.life.steps == tries, "\(pause)")
            device.clock.advance(by: .milliseconds(1))
            #expect(await until { device.app.life.steps == tries + 1 }, "\(pause)")
        }
        #expect(device.app.feed().draft == "one")
        #expect(device.drafts.isEmpty)
        device.app.drafts.faults.withLock { $0.save = false }
        #expect(await until { device.clock.waiting == 1 })
        device.clock.advance(by: .seconds(60))
        #expect(await until { device.drafts == ["one"] })
        #expect(await until { device.clock.waiting == 0 })
        // The next write waits a second again.
        device.app.feed().draft = "two"
        await pass(device)
        #expect(await until { device.drafts == ["two"] })
    }

    /// Nothing is lost with it: the next list, connect or write is enough.
    @Test func aFailedErasureWaitsForNoTimer() async {
        let device = await Device.started()
        device.app.feed().draft = "one"
        device.app.session.outbox?.saveDrafts()
        device.app.drafts.faults.withLock { ($0.save, $0.delete, $0.saveMarks) = (true, true, true) }
        device.app.feed().draft = ""
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == ["one"])
        await quiet()
        #expect(device.clock.waiting == 0)
        device.app.drafts.faults.withLock { ($0.save, $0.delete, $0.saveMarks) = (false, false, false) }
        await device.open()
        #expect(device.drafts.isEmpty)
    }

    @Test func aSignOutEndsTheTries() async {
        let device = await Device.started()
        device.app.drafts.faults.withLock { $0.save = true }
        device.app.feed().draft = "one"
        await pass(device)
        #expect(await until { device.clock.waiting == 1 })
        await device.app.signOut()
        #expect(await until { device.clock.waiting == 0 })
        #expect(device.drafts.isEmpty)
    }

    @Test(arguments: ["", " \n"]) func anEmptiedDraftIsErased(text: String) async {
        let device = await Device.started()
        device.app.feed().draft = "one"
        device.app.session.outbox?.saveDrafts()
        device.app.feed().draft = text
        device.app.session.outbox?.saveDrafts()
        #expect(DraftFiles(directory: device.draftsDirectory).scan().records.isEmpty)
        await device.restart()
        #expect(device.app.feed().draft.isEmpty)
    }

    @Test func anOpenEditIsNotStoredAndLeavesTheDraftAlone() async throws {
        let device = await Device.started()
        await device.server.post("old", by: World.ada)
        let feed = device.app.feed()
        await feed.loadLatest()
        feed.draft = "the draft"
        feed.changes.beginEdit(try #require(feed.timeline.first?.id))
        let token = try #require(feed.changes.edit?.token)
        feed.setComposerText("edited", editing: token)
        // The bar works on what the field shows, and not on an edit that is over.
        #expect(feed.format(.bold, selection: 0..<6, editing: token)?.text == "**edited**")
        #expect(feed.format(.bold, selection: 0..<6, editing: nil) == nil)
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == ["the draft"])
        await device.restart()
        #expect(device.app.feed().composerText == "the draft")
    }

    @Test func theBarFormatsTheEndWithoutACaretAndCodeTakesAMentionsPick() async {
        let device = await Device.started()
        let feed = device.app.feed()
        feed.draft = "hi "
        #expect(feed.format(.bold, selection: nil, editing: nil)?.selection == 5..<5)
        #expect(feed.draft == "hi ****")
        feed.draft = "@Grace"
        feed.recordMentionPick(label: "Grace", userId: World.grace)
        _ = feed.format(.code, selection: 0..<6, editing: nil)
        #expect(feed.draftBody == "`@Grace`")
    }

    /// Two windows show one feed; another workspace ends the feed and not the draft.
    @Test func aDraftOutlivesTheWorkspaceItIsWrittenIn() async throws {
        let device = await Device.started()
        let feed = device.app.feed()
        #expect(device.app.feed() === feed)
        feed.draft = "here"
        try composer(device).draft = "a reply"
        #expect(device.app.directory.lostBySwitching(to: "side").isEmpty)
        await device.app.directory.load(workspace: "side")
        // The old screen shows and writes nothing.
        #expect(feed.draft.isEmpty)
        feed.draft = "late"
        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed() !== feed)
        #expect(device.app.feed().draft == "here")
        #expect(try composer(device).draft == "a reply")
    }

    // MARK: sent

    @Test func sendingTakesOnlyItsOwnDraft() async throws {
        let device = await Device.started()
        device.app.feed().draft = "sent"
        device.app.feed(World.random).draft = "kept"
        try composer(device).draft = "a reply"
        device.app.session.outbox?.saveDrafts()
        #expect(device.app.directory.sendDraft(of: device.app.feed()).id != nil)
        #expect(device.app.feed().draft.isEmpty)
        #expect(device.drafts == ["a reply", "kept"])
        #expect(device.app.directory.sendReply(of: try composer(device), in: device.app.feed()).id != nil)
        #expect(device.drafts == ["kept"])
    }

    @Test func aMessageThatCannotBeStoredLeavesTheDraft() async {
        let device = await Device.started()
        let feed = device.app.feed()
        feed.draft = "full"
        device.app.session.outbox?.saveDrafts()
        device.app.storage.faults.withLock { ($0.saveLate, $0.delete, $0.revoke) = (true, true, true) }
        #expect(device.app.directory.sendDraft(of: feed) == .notStored)
        #expect(feed.draft == "full")
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == ["full"])
        // What is written from here on is not that message, though the device has kept its record.
        feed.draft = "full, and more"
        device.app.session.outbox?.saveDrafts()
        await device.restart()
        let next = device.app.feed()
        #expect(next.draft == "full, and more")
        #expect(device.app.directory.sendDraft(of: next).id != nil)
        #expect(device.drafts.isEmpty)
    }

    @Test func aDraftSentWithoutACopyIsErased() async {
        let device = await Device.started()
        let feed = device.app.feed()
        feed.draft = "full"
        device.app.session.outbox?.saveDrafts()
        device.app.storage.faults.withLock { $0.save = true }
        #expect(device.app.directory.sendDraft(of: feed) == .notStored)
        #expect(device.app.directory.sendDraft(of: feed, evenIfNotStored: feed.reviewedDraft).id != nil)
        #expect(device.drafts.isEmpty)
    }

    /// The app ends after any number of steps of a send: the text is either still a draft or sent, never both.
    @Test func aSentTextNeverComesBackWhereverTheAppEnds() async {
        var (kept, sent) = (0, 0)
        for steps in 0..<12 {
            let device = await Device.started()
            device.app.feed().draft = "once"
            device.app.session.outbox?.saveDrafts()
            device.app.life.end(after: steps)
            _ = device.app.directory.sendDraft(of: device.app.feed())
            await device.settle()
            await device.restart()
            await device.settle()
            let isDraft = device.app.feed().draft == "once"
            let isSent = await device.server.bodies() == ["once"]
            #expect(isDraft != isSent, "\(steps)")
            if isDraft { kept += 1 } else { sent += 1 }
            #expect(device.drafts == (isDraft ? ["once"] : []))
        }
        #expect(kept > 0 && sent > 0)
    }

    /// The app ended between the message and its draft, and the message cannot be read at the next start. So its
    /// text is in the field again; what the person writes there is no longer that message.
    @Test(arguments: [false, true]) func aDraftEditedBeforeItsMessageWasReadStays(edited: Bool) async {
        let device = await Device.started()
        device.app.feed().draft = "once"
        device.app.session.outbox?.saveDrafts()
        device.app.life.end(after: 1)
        _ = device.app.directory.sendDraft(of: device.app.feed())
        #expect(device.files.count == 1 && device.drafts == ["once"])
        device.startFaults.hide = true
        await device.restart()
        #expect(device.app.feed().draft == "once")
        if edited { device.app.feed().draft = "once more" }
        device.app.session.outbox?.saveDrafts()
        device.startFaults = .init()
        await device.restart()
        #expect(device.app.feed().draft == (edited ? "once more" : ""))
        await device.settle()
        #expect(await device.server.bodies() == ["once"])
    }

    /// The write failed, and its record is there all the same.
    @Test func aDraftWrittenByAFailedWriteIsMarkedToo() async {
        let device = await Device.started()
        device.app.drafts.faults.withLock { $0.saveLate = true }
        device.app.feed().draft = "once"
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == ["once"])
        device.app.drafts.faults.withLock { ($0.save, $0.delete) = (true, true) }
        device.app.feed().draft = ""
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == ["once"])
        await device.restart()
        #expect(device.app.feed().draft.isEmpty)
    }

    /// Something else is unread, so the drafts are read again: what was sent meanwhile is not taken up anew.
    @Test func aSentTextIsNotReadAgain() async throws {
        let device = await Device.started()
        device.app.feed().draft = "once"
        device.app.session.outbox?.saveDrafts()
        try Data(#"{"version":99}"#.utf8).write(to: device.draftsDirectory.appending(path: "later.json"))
        await device.restart()
        let feed = device.app.feed()
        #expect(feed.draft == "once")
        device.app.drafts.faults.withLock { ($0.save, $0.delete, $0.saveMarks) = (true, true, true) }
        #expect(device.app.directory.sendDraft(of: feed).id != nil)
        device.app.session.outbox?.retryNotes()
        #expect(feed.draft.isEmpty)
        await device.settle()
    }

    /// The device still has the draft of the last start, and the text was changed and sent within a second.
    /// Also when the device takes the message and not the draft.
    @Test(arguments: [false, true]) func anOlderVersionOfASentTextDoesNotComeBackEither(broken: Bool) async {
        var sent = 0
        for steps in 0..<12 {
            let device = await Device.started()
            device.app.feed().draft = "older"
            device.app.session.outbox?.saveDrafts()
            await device.restart()
            device.app.feed().draft = "newer"
            device.app.drafts.faults.withLock { $0.save = broken }
            if broken { device.app.session.outbox?.saveDrafts() }
            device.app.life.end(after: steps)
            _ = device.app.directory.sendDraft(of: device.app.feed())
            await device.restart()
            await device.settle()
            let isSent = await device.server.bodies() == ["newer"]
            #expect(device.app.feed().draft.isEmpty == isSent, "\(steps)")
            if isSent { sent += 1 }
        }
        #expect(sent > 0)
    }

    enum Broken: CaseIterable { case delete, deleteAndSave, deleteAndMarks, untilConfirmed }

    @Test(arguments: Broken.allCases) func aSentTextNeverComesBackWhenItCannotBeErased(broken: Broken) async {
        let device = await Device.started()
        device.app.feed().draft = "once"
        device.app.session.outbox?.saveDrafts()
        device.app.drafts.faults.withLock {
            $0.delete = true
            $0.save = [.deleteAndSave, .untilConfirmed].contains(broken)
            $0.saveMarks = [.deleteAndMarks, .untilConfirmed].contains(broken)
        }
        if broken == .untilConfirmed { await device.server.hold() }
        #expect(device.app.directory.sendDraft(of: device.app.feed()).id != nil)
        if broken == .untilConfirmed {
            #expect(await eventually { await device.server.isHolding })
            // Only the message says so, until now.
            device.app.drafts.faults.withLock { $0 = .init() }
            await device.server.release()
        }
        #expect(await until { device.files.isEmpty })
        await device.restart()
        #expect(device.app.feed().draft.isEmpty)
        #expect(device.drafts.isEmpty)
    }

    /// Written after the send that could not be erased: another draft.
    @Test func theNextDraftIsNotTakenForTheSentOne() async {
        let device = await Device.started()
        device.app.feed().draft = "once"
        device.app.session.outbox?.saveDrafts()
        await device.server.hold()
        #expect(device.app.directory.sendDraft(of: device.app.feed()).id != nil)
        device.app.feed().draft = "next"
        device.app.session.outbox?.saveDrafts()
        await device.restart()
        #expect(device.app.feed().draft == "next")
        await device.server.release()
    }

    @Test func aFailedMessageItsRetryAndItsRemovalLeaveTheNextDraft() async throws {
        let device = await Device.started()
        let feed = device.app.feed()
        feed.draft = "fails"
        await device.server.fail(.refused)
        let id = try #require(device.app.directory.sendDraft(of: feed).id)
        #expect(await until { feed.outbox.first?.delivery == .failed })
        feed.draft = "next"
        #expect(feed.discard(id))
        #expect(feed.draft == "next")
        await device.restart()
        #expect(device.app.feed().outbox.isEmpty)
    }

    // MARK: read late

    @Test(arguments: [false, true]) func textTypedBeforeTheStoredDraftArrivedWins(typed: Bool) async {
        let device = await Device.started()
        device.app.feed().draft = "stored"
        device.app.session.outbox?.saveDrafts()
        device.startDraftFaults.hide = true
        await device.restart()
        let feed = device.app.feed()
        #expect(feed.draft.isEmpty)
        // A space says nothing yet.
        feed.draft = typed ? "typed" : " "
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == [typed ? "typed" : "stored"])
        device.app.drafts.faults.withLock { $0.hide = false }
        device.app.session.outbox?.retryNotes()
        #expect(feed.draft == (typed ? "typed" : "stored"))
        #expect(device.drafts == [typed ? "typed" : "stored"])
        device.startDraftFaults = .init()
        await device.restart()
        #expect(device.app.feed().draft == (typed ? "typed" : "stored"))
    }

    /// Typed and emptied again before the device could be read: the field was seen to be empty.
    @Test func anEmptiedFieldDoesNotFillWithTheStoredDraft() async {
        let device = await Device.started()
        device.app.feed().draft = "stored"
        device.app.session.outbox?.saveDrafts()
        device.startDraftFaults.hide = true
        await device.restart()
        device.app.feed().draft = "typed"
        device.app.feed().draft = ""
        device.app.drafts.faults.withLock { $0.hide = false }
        device.app.session.outbox?.retryNotes()
        #expect(device.app.feed().draft.isEmpty)
        #expect(device.drafts.isEmpty)
    }

    /// An emptied draft that could only be marked: the next one is not marked with it.
    @Test(arguments: ["", " "]) func whatIsWrittenAfterAnErasureThatFailedStays(blank: String) async {
        let device = await Device.started()
        device.app.feed().draft = "one"
        device.app.session.outbox?.saveDrafts()
        device.app.drafts.faults.withLock { ($0.delete, $0.save) = (true, true) }
        device.app.feed().draft = blank
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == ["one"])
        device.app.drafts.faults.withLock { $0 = .init() }
        device.app.feed().draft = "two"
        device.app.session.outbox?.saveDrafts()
        await device.restart()
        #expect(device.app.feed().draft == "two")
    }

    @Test func damagedMarksHideNothing() async throws {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        try Data("?".utf8).write(to: device.draftsDirectory.appending(path: "over.marks"))
        await device.restart()
        #expect(device.app.feed().draft == "half")
    }

    /// What must not be shown is known only to the marks: without them nothing is.
    @Test func nothingShowsWhileTheMarksCannotBeRead() async {
        let device = await Device.started()
        device.app.feed().draft = "sent"
        device.app.feed(World.random).draft = "kept"
        device.app.session.outbox?.saveDrafts()
        device.app.drafts.faults.withLock { ($0.delete, $0.save) = (true, true) }
        #expect(device.app.directory.sendDraft(of: device.app.feed()).id != nil)
        await device.settle()
        device.startDraftFaults = .init(delete: true, readMarks: true)
        await device.restart()
        #expect(device.app.feed().draft.isEmpty && device.app.feed(World.random).draft.isEmpty)
        device.app.drafts.faults.withLock { $0.readMarks = false }
        device.app.session.outbox?.retryNotes()
        #expect(device.app.feed().draft.isEmpty)
        #expect(device.app.feed(World.random).draft == "kept")
    }

    /// Removed from the channel while the device could not read its drafts.
    @Test func aChannelLostBeforeItsDraftWasReadStaysLost() async {
        let device = await Device.started()
        device.app.feed().draft = "stored"
        device.app.session.outbox?.saveDrafts()
        device.startDraftFaults.hide = true
        await device.restart()
        device.app.drafts.faults.withLock { $0.delete = true }
        device.app.directory.forget(channels: [World.general])
        // It is on the device still, and nobody has to be asked about it any more.
        #expect(device.drafts == ["stored"])
        #expect(!device.app.directory.unsent(in: World.general).unread)
        device.app.drafts.faults.withLock { $0 = .init() }
        device.app.session.outbox?.retryNotes()
        #expect(device.drafts.isEmpty)
        #expect(device.app.session.outbox?.drafts.text(at: DraftPlace(channelID: World.general)) == "")
    }

    // MARK: the end of a session

    @Test func aSignOutErasesTheLeaversDraftsAndNobodyElses() async throws {
        let device = await Device.started()
        device.app.feed().draft = "Ada's"
        await device.app.forceOut()
        await device.app.signIn("grace")
        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed().draft.isEmpty)
        device.app.feed().draft = "Grace's"
        try composer(device).draft = "Grace's reply"
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == ["Ada's", "Grace's", "Grace's reply"])
        // Typed in the last second: never written.
        device.app.feed().draft = "Grace's last"
        await device.app.signOut()
        #expect(device.drafts == ["Ada's"])

        await device.app.signIn("ada")
        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed().draft == "Ada's")
        // Of this sign-in now: the thirty days are over.
        let record = try #require(DraftFiles(directory: device.draftsDirectory).scan().records.first)
        #expect(record.signIn == device.app.tokens.session?.key && record.endedAt == nil)
    }

    /// Started offline: whose drafts these are is known by their sign-in only.
    @Test func aSignOutBeforeTheProfileCameErasesToo() async {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        await device.server.failProfile(true)
        await device.restart()
        #expect(device.app.session.user == nil)
        await device.app.signOut()
        #expect(device.drafts.isEmpty)
    }

    /// The screen is still there after the sign-out.
    @Test func anOldScreenWritesNothing() async {
        let device = await Device.started()
        let feed = device.app.feed()
        await device.app.endSession(forced: false)
        feed.draft = "late"
        #expect(feed.draft.isEmpty)
        #expect(device.drafts.isEmpty)
    }

    @Test(arguments: [false, true]) func aSignOutHoldsWhateverTheDeviceRefuses(unreadable: Bool) async {
        let device = await Device.started()
        device.app.feed().draft = "Ada's"
        device.app.session.outbox?.saveDrafts()
        if unreadable {
            device.startDraftFaults.hide = true
            await device.restart()
        }
        device.app.drafts.faults.withLock { ($0.delete, $0.save) = (true, true) }
        await device.app.signOut()
        #expect(device.drafts == ["Ada's"])
        device.startDraftFaults = .init()
        await device.restart(online: false)
        #expect(device.drafts.isEmpty)
        await device.app.signIn("ada")
        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed().draft.isEmpty)
    }

    /// At every step of the sign-out, also when the drafts cannot be read just then.
    @Test(arguments: [false, true]) func aSignOutThatTheAppDoesNotLiveThroughStillErases(unreadable: Bool) async {
        for steps in 0..<8 {
            let device = await Device.started()
            device.app.feed().draft = "one"
            device.app.feed(World.random).draft = "two"
            device.app.session.outbox?.saveDrafts()
            device.app.drafts.faults.withLock { $0.hide = unreadable }
            device.app.life.end(after: steps)
            await device.app.signOut()
            await device.restart()
            if device.app.session.user == nil {
                await device.app.signIn("ada")
                await device.app.directory.load(workspace: "team")
            }
            let shown = [World.general, World.random].map { device.app.feed($0).draft }
            // Marked in the first step, all together.
            #expect(shown == (steps == 0 ? ["one", "two"] : ["", ""]), "\(steps)")
        }
    }

    @Test func aSessionEndedByTheServerKeepsTheLastWordsForThirtyDays() async throws {
        let device = await Device.started()
        device.app.feed().draft = "unfinished"
        await device.app.forceOut()
        #expect(device.drafts == ["unfinished"])
        let files = DraftFiles(directory: device.draftsDirectory)
        let ended = try #require(files.scan().records.first?.endedAt)
        #expect(files.settle(signIn: nil, now: ended + Outbox.keptFor - 1).records.count == 1)
        // The clock went back, and the wait starts again.
        #expect(files.settle(signIn: "other", now: ended - 60).records.first?.endedAt == ended - 60)
        // Of the current sign-in: no term.
        let key = try #require(files.scan().records.first?.signIn)
        #expect(files.settle(signIn: key, now: ended + 2 * Outbox.keptFor).records.first?.endedAt == nil)
        files.settle(signIn: nil, now: ended)
        #expect(files.settle(signIn: nil, now: ended + Outbox.keptFor).records.isEmpty)
        #expect(device.drafts.isEmpty)
    }

    /// The Keychain cannot be read at the start: nobody is known to have signed out.
    @Test func aLockedKeychainEndsNoSession() async {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        device.keychain.locked.withLock { $0 = true }
        await device.restart(online: false)
        #expect(DraftFiles(directory: device.draftsDirectory).scan().records.first?.endedAt == nil)
        device.keychain.locked.withLock { $0 = false }
        await device.restart()
        #expect(device.app.feed().draft == "half")
    }

    // MARK: any order

    /// Any order of typing, sending, restarts, removals and a device that now and then cannot read or erase.
    /// Every text is written once, so the field shows the last one, or nothing once it is sent, emptied or lost.
    @Test(arguments: 0..<60) func anyOrderKeepsTheRules(seed: UInt64) async {
        var random = SeededRandom(mixing: seed)
        let device = await Device.started()
        var over: Set<String> = []
        let fields = [
            DraftPlace(channelID: World.general), DraftPlace(channelID: World.random),
            DraftPlace(channelID: World.general, rootID: World.root),
        ]
        func draft(_ field: DraftPlace) -> any ComposerDraft {
            field.rootID.map { device.app.thread(field.channelID, $0) } ?? device.app.feed(field.channelID)
        }
        /// What each field has to show, once the device can be read.
        var expected = Dictionary(uniqueKeysWithValues: fields.map { ($0, "") })
        /// The loss of a channel takes its threads too.
        func lose(_ channel: String) {
            for field in fields where field.channelID == channel {
                over.formUnion([expected[field] ?? "", draft(field).draft].filter { !$0.isEmpty })
                expected[field] = ""
            }
        }
        for step in 0..<40 {
            let field = fields[Int.random(in: 0..<3, using: &random)]
            let channel = field.channelID
            let feed = draft(field)
            var what = "\(seed)/\(step) \(channel.suffix(2)) \(field.rootID == nil ? "" : "thread ")"
            switch Int.random(in: 0..<11, using: &random) {
            case 0...2:
                what += "type"
                if !feed.draft.isEmpty { over.insert(feed.draft) }
                feed.draft = "text \(step)"
                expected[field] = feed.draft
            case 3:
                what += "empty"
                // An empty field says nothing about a draft that is not read yet.
                guard !feed.draft.isEmpty else { continue }
                over.insert(feed.draft)
                feed.draft = ""
                expected[field] = ""
            case 4:
                what += "send"
                let text = feed.draft
                let directory = device.app.directory
                let sent =
                    if let thread = feed as? ThreadComposer {
                        directory.sendReply(of: thread, in: device.app.feed(channel))
                    } else { directory.sendDraft(of: device.app.feed(channel)) }
                if sent.id != nil {
                    over.insert(text)
                    expected[field] = ""
                }
            case 5, 6:
                what += "restart"
                device.app.session.outbox?.saveDrafts()
                device.startDraftFaults.delete = Bool.random(using: &random)
                device.startDraftFaults.hide = Int.random(in: 0..<3, using: &random) == 0
                await device.restart()
            case 9:
                // The file is broken while the app is closed.
                what += "damage"
                device.app.session.outbox?.saveDrafts()
                for name in (try? FileManager.default.contentsOfDirectory(atPath: device.draftsDirectory.path)) ?? [] {
                    let file = device.draftsDirectory.appending(path: name)
                    let draft = (try? Data(contentsOf: file)).flatMap { try? JSONDecoder().decode(StoredDraft.self, from: $0) }
                    if draft?.channelId == channel, draft?.rootId == field.rootID { try? Data("{".utf8).write(to: file) }
                }
                expected[field] = ""
                await device.restart()
            case 10:
                what += "lose before the profile"
                device.app.session.outbox?.saveDrafts()
                device.startDraftFaults.delete = false
                lose(channel)
                await device.server.failProfile(true)
                await device.restart()
                device.app.directory.forget(channels: [channel])
                await device.server.failProfile(false)
                await device.open()
            case 7:
                what += "heal"
                device.app.drafts.faults.withLock { $0 = .init() }
                device.app.session.outbox?.retryNotes()
            default:
                what += "lose"
                // Known limit: neither read nor deleted, a draft is there again after a restart.
                guard device.app.drafts.faults.withLock({ !$0.hide || !$0.delete }) else { continue }
                lose(channel)
                device.app.directory.forget(channels: [channel])
                await device.app.directory.load(workspace: "team")
            }
            let isHidden = device.app.drafts.faults.withLock { $0.hide }
            for field in fields {
                let shown = draft(field).draft
                #expect(!over.contains(shown), "\(what) shows \(shown)")
                #expect(shown == expected[field] || (isHidden && shown.isEmpty), "\(what) shows \(shown), not \(expected[field] ?? "")")
            }
        }
        await device.settle()
    }

    // MARK: the channel

    @Test(arguments: [false, true]) func aLostChannelTakesItsDraftsAndThoseOfItsThreads(broken: Bool) async throws {
        let device = await Device.started()
        device.app.feed().draft = "one"
        try composer(device).draft = "two"
        device.app.feed(World.random).draft = "kept"
        device.app.session.outbox?.saveDrafts()
        // Neither has been opened in this run.
        await device.restart()
        device.app.drafts.faults.withLock { ($0.delete, $0.save) = (broken, broken) }
        device.app.directory.forget(channels: [World.general.uppercased()])
        await device.restart()
        #expect(device.drafts == ["kept"])
        #expect(device.app.feed().draft.isEmpty)
        #expect(try composer(device).draft.isEmpty)
    }

    /// The app ends at any step of the removal: all of the channel's drafts are gone, or none yet.
    @Test func aRemovalThatTheAppDoesNotLiveThroughIsWhole() async throws {
        for steps in 0..<5 {
            let device = await Device.started()
            device.app.feed().draft = "one"
            try composer(device).draft = "two"
            device.app.session.outbox?.saveDrafts()
            device.app.life.end(after: steps)
            device.app.directory.forget(channels: [World.general])
            await device.restart()
            #expect(device.drafts == (steps == 0 ? ["one", "two"] : []), "\(steps)")
        }
    }

    /// Its files are deleted by their names: the app may end before they can be read.
    @Test func aChannelLostWhileItsDraftsCannotBeReadStaysLostAfterARestart() async throws {
        let device = await Device.started()
        device.app.feed().draft = "one"
        try composer(device).draft = "two"
        device.app.feed(World.random).draft = "kept"
        device.app.session.outbox?.saveDrafts()
        device.startDraftFaults.hide = true
        await device.restart()
        device.app.directory.forget(channels: [World.general.uppercased()])
        device.startDraftFaults = .init()
        await device.restart()
        #expect(device.drafts == ["kept"])
        #expect(device.app.feed().draft.isEmpty)
    }

    /// The socket can be there before the profile: nobody has the drafts yet to take them.
    @Test func aRemovalBeforeTheProfileCameTakesTheDraftsToo() async throws {
        let device = await Device.started()
        device.app.feed().draft = "one"
        try composer(device).draft = "two"
        device.app.feed(World.random).draft = "kept"
        device.app.session.outbox?.saveDrafts()
        // Not sent yet when the app ends.
        _ = device.app.feed().put("unsent")
        #expect(device.files.count == 1)
        await device.server.failProfile(true)
        await device.restart()
        #expect(device.app.session.outbox == nil)
        device.app.directory.forget(channels: [World.general.uppercased()])
        await device.server.failProfile(false)
        await device.open()
        #expect(device.app.feed().draft.isEmpty)
        #expect(try composer(device).draft.isEmpty)
        #expect(device.drafts == ["kept"])
        #expect(device.files.isEmpty)
        #expect(await !device.server.bodies().contains("unsent"))
        // Once: what is written after the return stays.
        device.app.feed().draft = "later"
        await device.app.session.refreshProfile()
        #expect(device.app.feed().draft == "later")
    }

    /// The removal was one of the person who is gone.
    @Test func aRemovalOfAnEarlierSignInTakesNothingOfTheNext() async {
        let device = await Device.started()
        device.app.feed().draft = "Ada's"
        await device.app.forceOut()
        await device.app.signIn("grace")
        await device.server.failProfile(true)
        await device.restart()
        device.app.directory.forget(channels: [World.general])
        await device.app.forceOut()
        await device.server.failProfile(false)
        await device.app.signIn("ada")
        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed().draft == "Ada's")
    }

    enum Reading: CaseIterable { case comesBack, staysAway }

    /// Leaving deletes the drafts, so a question that could not count them is not enough. Nobody is locked in:
    /// the next question says so, and its "Leave" counts.
    @Test(arguments: Reading.allCases) func aLeaveAsksAboutDraftsItCouldNotRead(reading: Reading) async throws {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        device.startDraftFaults.hide = true
        await device.restart()
        let navigation = AppNavigation()
        let leave = ChannelLeave(
            directory: device.app.directory, ticket: try #require(device.app.directory.requestTicket()),
            channelID: World.general)
        let first = leave.unsent()
        #expect(first.unread && !first.draft && !first.isEmpty)
        if reading == .comesBack { device.app.drafts.faults.withLock { $0.hide = false } }
        let told = reading == .comesBack ? first : ChannelLeave.Unsent(ids: [], items: [], unread: false)
        await leave.leave(closing: navigation, told: told)
        #expect(leave.leaveFailed && !leave.left)
        #expect(await device.server.leaves == 0)
        #expect(device.drafts == ["half"])
        let next = try #require(leave.unsentSince)
        #expect(next.unread == (reading == .staysAway) && next.draft == (reading == .comesBack))

        await leave.leave(closing: navigation, told: leave.unsent())
        #expect(leave.left)
        #expect(await device.server.leaves == 1)
        #expect(device.drafts.isEmpty)
    }

    /// A file that nobody can read is no reason to ask in every other channel.
    @Test(arguments: ["{", #"{"version":99}"#]) func aBrokenDraftElsewhereIsNotAskedAbout(content: String) async throws {
        let device = await Device.started()
        device.app.feed(World.random).draft = "half"
        device.app.session.outbox?.saveDrafts()
        let name = try #require(FileManager.default.contentsOfDirectory(atPath: device.draftsDirectory.path).first)
        try Data(content.utf8).write(to: device.draftsDirectory.appending(path: name))
        await device.restart()
        // It starts nothing by itself.
        await quiet()
        #expect(device.clock.waiting == 0)
        #expect(device.app.directory.unsent(in: World.general).isEmpty)
        #expect(device.app.directory.unsent(in: World.random).unread)
        device.app.feed().draft = "here"
        #expect(!device.app.directory.unsent(in: World.general).unread)
        device.app.session.outbox?.saveDrafts()
        #expect(!device.app.directory.unsent(in: World.general).unread)
        // A lost channel takes the broken file with it.
        device.app.directory.forget(channels: [World.random])
        #expect(try FileManager.default.contentsOfDirectory(atPath: device.draftsDirectory.path).count == 1)
        #expect(device.drafts == ["here"])
    }

    /// Missing from the lists is not the word of the server, and a draft is no reason to ask for it.
    @Test func aChannelMissingFromTheListsKeepsItsDraft() async {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        await device.server.close(World.general)
        // The channel is open here, so it is asked about; the answer says nothing.
        await device.server.answerReads((503, "{}"))
        await device.app.directory.load(workspace: "team")
        #expect(await until { !device.app.directory.lostChannels.isAsking })
        #expect(await device.server.reads == [World.general])
        #expect(device.drafts == ["half"])
        // Now it would say that the channel is lost, and nobody asks.
        await device.server.answerReads(nil)
        await device.restart()
        #expect(await until { !device.app.directory.lostChannels.isAsking })
        #expect(await device.server.reads == [World.general])
        #expect(device.drafts == ["half"])
        await device.server.open(World.general)
        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed().draft == "half")
    }

    @Test func anArchivedChannelKeepsItsDraft() async {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        await device.server.archive(World.general)
        await device.restart()
        #expect(device.app.feed().draft == "half")
        #expect(device.app.directory.sendDraft(of: device.app.feed()) == .refused)
        #expect(device.app.feed().draft == "half")
    }

    /// The question before a leave names a draft of a thread that has not been opened since the start.
    @Test func aStoredDraftOfAThreadCountsAsUnsent() async throws {
        let device = await Device.started()
        try composer(device).draft = "half"
        device.app.session.outbox?.saveDrafts()
        await device.restart()
        #expect(device.app.directory.unsent(in: World.general).draft)
        // Another thread there is open, with nothing in it.
        device.app.session.outbox?.openComposer(of: "other", in: device.app.feed())
        #expect(device.app.session.outbox?.channels == [])
    }

    // MARK: the files

    @Test func theFilesStayOutOfBackupsAndNameNobody() async throws {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        let values = try device.draftsDirectory.resourceValues(forKeys: [.isExcludedFromBackupKey])
        #expect(values.isExcludedFromBackup == true)
        let names = try FileManager.default.contentsOfDirectory(atPath: device.draftsDirectory.path)
        #expect(names.count == 1)
        #expect(!names[0].contains(World.ada) && !names[0].contains(World.general))
    }

    /// Damaged or of a later version: not shown and not deleted, but for a sign-out or a new text in its place.
    @Test(arguments: ["{", #"{"version":99}"#], [false, true])
    func filesOfAnotherKindHurtNobody(content: String, typed: Bool) async throws {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        let files = DraftFiles(directory: device.draftsDirectory)
        let name = try #require(FileManager.default.contentsOfDirectory(atPath: device.draftsDirectory.path).first)
        let file = device.draftsDirectory.appending(path: name)
        try Data(content.utf8).write(to: file)
        #expect(files.scan() == ([], false))
        try Data("?".utf8).write(to: device.draftsDirectory.appending(path: "over.marks"))
        await device.restart()
        #expect(device.app.feed().draft.isEmpty)
        #expect(FileManager.default.fileExists(atPath: file.path))
        if typed {
            device.app.feed().draft = "new"
            device.app.session.outbox?.saveDrafts()
            #expect(device.drafts == ["new"])
            #expect(!device.app.directory.unsent(in: World.general).unread)
        }
        await device.app.signOut()
        #expect(!FileManager.default.fileExists(atPath: file.path))
    }

    /// Of a later version though it reads like one of today, or not where its text says.
    @Test(arguments: [false, true]) func aDraftThatCouldNotBeDeletedIsNotShown(moved: Bool) async throws {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        let name = try #require(FileManager.default.contentsOfDirectory(atPath: device.draftsDirectory.path).first)
        let file = device.draftsDirectory.appending(path: name)
        if moved {
            let other = name.split(separator: "-").dropLast().joined(separator: "-") + "-0.json"
            try FileManager.default.moveItem(at: file, to: device.draftsDirectory.appending(path: other))
        } else {
            let text = try #require(String(data: Data(contentsOf: file), encoding: .utf8))
            let later = text.replacingOccurrences(of: #""version":1"#, with: #""version":99"#)
            #expect(later != text)
            try Data(later.utf8).write(to: file)
        }
        #expect(DraftFiles(directory: device.draftsDirectory).scan() == ([], false))
        await device.restart()
        #expect(device.app.feed().draft.isEmpty)
        #expect(device.app.directory.unsent(in: World.general).unread)
        await device.app.signOut()
        let left = try FileManager.default.contentsOfDirectory(atPath: device.draftsDirectory.path)
        #expect(!left.contains { $0.hasSuffix(".json") })
    }
}
