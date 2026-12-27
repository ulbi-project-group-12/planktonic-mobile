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

    @Test func aFailedWriteIsTriedAgainAndDoesNotLoop() async {
        let device = await Device.started()
        device.app.drafts.faults.withLock { $0.save = true }
        device.app.feed().draft = "one"
        await pass(device)
        #expect(await until { device.clock.waiting == 0 })
        #expect(device.app.feed().draft == "one")
        #expect(device.drafts.isEmpty)
        device.app.drafts.faults.withLock { $0.save = false }
        device.app.session.outbox?.saveDrafts()
        #expect(device.drafts == ["one"])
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
        #expect(device.app.directory.sendReply(of: try composer(device), in: device.app.feed()) != nil)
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
        device.app.directory.forget(channels: [World.general])
        device.app.drafts.faults.withLock { $0.hide = false }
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

    /// Missing from the lists is not the word of the server, and a draft is no reason to ask for it.
    @Test func aChannelMissingFromTheListsKeepsItsDraft() async {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        await device.server.close(World.general)
        await device.app.directory.load(workspace: "team")
        #expect(device.drafts == ["half"])
        await device.restart()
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

    /// Damaged: as if nothing were there. Of a later version: left alone, but not after a sign-out.
    @Test func filesOfAnotherKindHurtNobody() async throws {
        let device = await Device.started()
        device.app.feed().draft = "half"
        device.app.session.outbox?.saveDrafts()
        let files = DraftFiles(directory: device.draftsDirectory)
        let name = try #require(FileManager.default.contentsOfDirectory(atPath: device.draftsDirectory.path).first)
        let file = device.draftsDirectory.appending(path: name)
        try Data("{".utf8).write(to: file)
        #expect(files.scan() == ([], true))
        try Data(#"{"version":99}"#.utf8).write(to: file)
        #expect(files.scan() == ([], false))
        try Data("?".utf8).write(to: device.draftsDirectory.appending(path: "over.marks"))
        await device.restart()
        #expect(device.app.feed().draft.isEmpty)
        #expect(FileManager.default.fileExists(atPath: file.path))
        await device.app.signOut()
        #expect(!FileManager.default.fileExists(atPath: file.path))
    }
}
