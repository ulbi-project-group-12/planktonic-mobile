import APIClient
import Foundation
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let messagesPath = "/api/channels/\(channel)/messages"

private func id(_ seq: Int) -> String { String(format: "0190f5c4-0000-7000-9000-%012d", seq) }
private func path(_ seq: Int) -> String { messagesPath + "/" + id(seq) }

private func wire(
    _ seq: Int, _ body: String = "old", version: Int = 1, author: String = ada, deleted: Bool = false,
    byModerator: Bool = false
) -> String {
    let edited = version > 1 && !deleted ? #""2026-12-10T10:04:00.000Z""# : "null"
    let gone = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
    let key = String(format: "0190f5c4-0000-7000-8000-%012d", seq)
    return #"{"id":"\#(id(seq))","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(author)","clientMsgId":"\#(key)","body":"\#(deleted ? "" : body)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":\#(edited),"deletedAt":\#(gone),"deletedByModerator":\#(byModerator)}"#
}

private func page(_ rows: [String]) -> String { #"{"messages":[\#(rows.joined(separator: ","))],"hasMore":false}"# }

private func live(
    _ seq: Int, _ body: String = "live", version: Int, author: String = ada, deleted: Bool = false
) -> FeedMessage {
    FeedMessage(
        id: id(seq), clientMsgId: String(format: "0190f5c4-0000-7000-8000-%012d", seq), seq: Int64(seq),
        authorId: author, body: deleted ? "" : body, createdAt: Date(timeIntervalSince1970: 1_765_000_000),
        editedAt: deleted ? nil : Date(timeIntervalSince1970: 1_765_000_100),
        deletedAt: deleted ? Date(timeIntervalSince1970: 1_765_000_200) : nil, version: version)
}

private func refusal(_ status: Int, _ code: String) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"no"}"#)
}

/// Channel with Ada's message 1 and Grace's message 2. PATCH and DELETE share a path, so a test sets
/// what a change answers: the body of a DELETE is empty.
private actor Server {
    typealias Answer = @Sendable () async -> (Int, String)

    var rows = [1: wire(1), 2: wire(2, "hers", author: grace)]
    var change: Answer = { refusal(500, "server.internal") }
    /// Answers to the read of one message; empty: the row as stored.
    var reads: [Answer] = []
    var newest: Answer?
    var channelAnswer: (Int, String) = refusal(404, "channel.not_found")
    var workspaceAnswer: (Int, String) = refusal(404, "workspace.not_found")
    private(set) var changes: [String] = []
    /// The messages of the pins.
    var pins: [String] = []
    func setPins(_ messages: [String]) { pins = messages }

    func set(_ seq: Int, _ row: String) { rows[seq] = row }
    func answerChange(_ answer: @escaping Answer) { change = answer }
    func answerRead(_ answer: @escaping Answer) { reads.append(answer) }
    func answerNewest(_ answer: Answer?) { newest = answer }
    func answerChannel(_ answer: (Int, String)) { channelAnswer = answer }
    /// Held answers to the next reads of the channel, before `channelAnswer`.
    var channelReads: [Answer] = []
    func answerChannelRead(_ answer: @escaping Answer) { channelReads.append(answer) }
    func answerWorkspace(_ answer: (Int, String)) { workspaceAnswer = answer }

    func answer(_ path: String, _ body: String) async -> (Int, String) {
        if path.hasPrefix(messagesPath + "/") {
            changes.append(body)
            return await change()
        }
        if path.hasPrefix(messagesPath + "?afterSeq="), path.contains("limit=1") {
            if !reads.isEmpty { return await reads.removeFirst()() }
            let after = Int(path.dropFirst((messagesPath + "?afterSeq=").count).prefix { $0.isNumber }) ?? 0
            return (200, page([rows[after + 1]].compactMap { $0 }))
        }
        if path == messagesPath {
            if let newest { return await newest() }
            return (200, page(rows.sorted { $0.key < $1.key }.map(\.value)))
        }
        if path.hasPrefix(messagesPath) { return (200, page([])) }
        if path.hasSuffix("/pins") {
            let list = pins.map {
                #"{"channelId":"\#(channel)","messageId":"\#(id(1))","pinnedById":"\#(ada)","pinnedAt":"2026-12-10T10:10:00.000Z","message":\#($0)}"#
            }
            return (200, #"{"pins":[\#(list.joined(separator: ","))]}"#)
        }
        if path == "/api/workspaces/team/channels/\(channel)" {
            return channelReads.isEmpty ? channelAnswer : await channelReads.removeFirst()()
        }
        if path == "/api/workspaces/team" { return workspaceAnswer }
        if path.hasSuffix("/members") {
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[{"userId":"\#(grace)","name":"Grace","role":"MEMBER","canRemove":false}]}"#)
        }
        // The saved marks: a 404 would be the channel's.
        return (503, "")
    }
}

private func channelBody(manage: Bool, type: String = "PUBLIC") -> (Int, String) {
    (200, #"{"id":"\#(channel)","name":"general","description":"","type":"\#(type)","archivedAt":null,"canManageChannel":\#(manage),"projectKey":"BE"}"#)
}

private func workspaceBody(role: String) -> (Int, String) {
    (200, #"{"id":"0190f5c4-0000-7000-8000-0000000000d1","name":"Team","slug":"team","role":"\#(role)","canCreateProject":true}"#)
}

@MainActor
private func openFeed(
    _ server: Server, conversation: Bool = false, onChanged: @escaping @MainActor (FeedMessage) -> Void = { _ in }
) async -> (MessageFeed, ScriptedTransport) {
    let transport = ScriptedTransport { path, _, body in await server.answer(path, body) }
    let feed = MessageFeed(
        client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
        workspaceSlug: "team", channelID: channel, authorID: ada, conversationNames: conversation ? [grace: "Grace"] : nil,
        clock: ManualClock(), onChanged: onChanged)
    await feed.loadLatest()
    return (feed, transport)
}

private struct Save: Decodable, Equatable {
    var body: String
    var version: Int
}

/// The edits that went out, decoded: the recorded text without its spaces would hide a lost one.
private func saves(_ transport: ScriptedTransport) async -> [Save] {
    await transport.sent.filter { $0.path.hasPrefix(messagesPath + "/") }
        .compactMap { try? JSONDecoder().decode(Save.self, from: Data($0.raw.utf8)) }
}

extension MessageChanges {
    /// A press on Save, or on "Save my text over it", as the screen shows it now.
    fileprivate func save(overLatest: Bool = false) async -> SaveOutcome {
        await save(token: edit?.token ?? 0, over: overLatest ? edit?.latest?.version ?? 0 : nil)
    }
}

extension MessageFeed {
    fileprivate func type(_ text: String) { setComposerText(text, editing: changes.edit?.token) }
    fileprivate func row(_ seq: Int) -> FeedMessage? { timeline.first { $0.seq == Int64(seq) } }
}

@MainActor
struct MessageChangesTests {
    // MARK: editing

    @Test func anEditShowsAtOnceAndBecomesTheServersCopy() async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return (200, wire(1, "new", version: 2))
        }
        var told: [FeedMessage] = []
        let (feed, transport) = await openFeed(server) { told.append($0) }

        feed.changes.beginEdit(id(1))
        #expect(feed.composerText == "old")
        feed.type("  new ")
        let saving = Task { await feed.changes.save() }
        await started.untilRaised()

        #expect(feed.row(1)?.body == "new")
        #expect(feed.row(1)?.delivery == .sending)
        // The confirmed copy is not touched.
        #expect(feed.messages.first?.body == "old")
        #expect(feed.changes.edit?.saving == true)
        #expect(await saves(transport) == [Save(body: "new", version: 1)])

        await release.raise()
        #expect(await saving.value == .saved)
        #expect(feed.row(1)?.body == "new")
        #expect(feed.row(1)?.delivery == .sent)
        #expect(feed.row(1)?.editedAt != nil)
        #expect(feed.changes.edit == nil)
        // The saved list hears of it even without a socket.
        #expect(told.map(\.version) == [2])

        // The event of the same edit changes nothing.
        let before = feed.messages
        feed.replace(before[0])
        #expect(feed.messages == before)
    }

    @Test func aRefusedEditShowsTheOldTextAndKeepsTheTypedOne() async {
        for (status, problem) in [(403, MessageEdit.Problem.forbidden), (404, .notFound), (503, .failed)] {
            let server = Server()
            await server.answerChange { refusal(status, "message.refused") }
            let (feed, _) = await openFeed(server)
            feed.draft = "half a thought"
            feed.changes.beginEdit(id(1))
            feed.type("new")

            #expect(await feed.changes.save() == .failed)
            #expect(feed.row(1)?.body == "old")
            #expect(feed.row(1)?.delivery == .sent)
            #expect(feed.changes.edit?.problem == problem)
            #expect(feed.changes.edit?.saving == false)
            #expect(feed.composerText == "new")
        }
    }

    @Test func theSaveCarriesTheVersionTheEditorOpenedOn() async {
        let server = Server()
        await server.answerChange { refusal(409, "message.version_conflict") }
        let (feed, transport) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        await server.set(1, wire(1, "elsewhere", version: 2))
        feed.replace(live(1, "elsewhere", version: 2))
        feed.type("mine")

        #expect(await feed.changes.save() == .failed)
        #expect(await saves(transport) == [Save(body: "mine", version: 1)])
        #expect(feed.row(1)?.body == "elsewhere")
    }

    @Test func aConflictShowsTheNewerCopyAndOnlyOverwriteMovesTheVersion() async {
        let server = Server()
        await server.answerChange { refusal(409, "message.version_conflict") }
        let (feed, transport) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("mine")
        await server.set(1, wire(1, "elsewhere", version: 3))

        #expect(await feed.changes.save() == .failed)
        #expect(feed.changes.edit?.problem == .conflict)
        #expect(feed.changes.edit?.latest?.body == "elsewhere")
        #expect(feed.row(1)?.body == "elsewhere")
        #expect(feed.composerText == "mine")
        // Save alone does nothing until the newer copy is reviewed.
        #expect(await feed.changes.save() == .refused)

        await server.answerChange { (200, wire(1, "mine", version: 4)) }
        #expect(await feed.changes.save(overLatest: true) == .saved)
        #expect(await saves(transport).last == Save(body: "mine", version: 3))
        #expect(await server.changes.count == 2)
        #expect(feed.row(1)?.body == "mine")
        #expect(feed.changes.edit == nil)
    }

    @Test func anOlderAnswerNeverReplacesTheNewerCopyOfAConflict() async {
        let (server, reading, release) = (Server(), Flag(), Flag())
        await server.answerChange { refusal(409, "message.version_conflict") }
        await server.answerRead {
            await reading.raise()
            await release.untilRaised()
            return (200, page([wire(1, "third", version: 3)]))
        }
        let (feed, _) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("mine")
        let saving = Task { await feed.changes.save() }
        await reading.untilRaised()
        feed.replace(live(1, "fourth", version: 4))
        await release.raise()
        _ = await saving.value

        #expect(feed.changes.edit?.latest?.body == "fourth")
        #expect(feed.row(1)?.body == "fourth")
    }

    @Test func aNewerCopyThatCannotBeReadIsAskedForAgain() async {
        let server = Server()
        await server.answerChange { refusal(409, "message.version_conflict") }
        await server.answerRead { refusal(503, "server.internal") }
        let (feed, _) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("mine")
        await server.set(1, wire(1, "elsewhere", version: 2))

        _ = await feed.changes.save()
        #expect(feed.changes.edit?.latestFailed == true)
        #expect(await feed.changes.save(overLatest: true) == .refused)

        await feed.changes.retryLatest()
        #expect(feed.changes.edit?.latestFailed == false)
        #expect(feed.changes.edit?.latest?.body == "elsewhere")
    }

    /// The first answer was lost, so the second save meets its own edit.
    @Test func aConflictWithTheSameTextIsASavedEdit() async {
        let server = Server()
        await server.answerChange { refusal(409, "message.version_conflict") }
        let (feed, _) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("mine")
        await server.set(1, wire(1, "mine", version: 2))

        #expect(await feed.changes.save() == .saved)
        #expect(feed.changes.edit == nil)
        #expect(feed.row(1)?.body == "mine")
    }

    @Test func aPageReadBeforeTheEditDoesNotBringTheOldTextBack() async {
        let (server, reading, release) = (Server(), Flag(), Flag())
        let (feed, _) = await openFeed(server)
        await server.answerNewest {
            await reading.raise()
            await release.untilRaised()
            return (200, page([wire(1), wire(2, "hers", author: grace)]))
        }
        await server.answerChange { (200, wire(1, "new", version: 2)) }
        let load = Task { await feed.loadLatest() }
        await reading.untilRaised()
        feed.changes.beginEdit(id(1))
        feed.type("new")
        #expect(await feed.changes.save() == .saved)
        await release.raise()
        _ = await load.value

        #expect(feed.row(1)?.body == "new")
    }

    /// The same page, answering while the edit is still out.
    @Test func aPageDuringTheEditDoesNotTakeTheNewTextAway() async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return (200, wire(1, "new", version: 2))
        }
        let (feed, _) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("new")
        let saving = Task { await feed.changes.save() }
        await started.untilRaised()
        await feed.loadLatest()
        #expect(feed.row(1)?.body == "new")
        await release.raise()
        _ = await saving.value
    }

    @Test func aNewerLiveEditWinsOverTheAnswer() async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return (200, wire(1, "new", version: 2))
        }
        let (feed, _) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("new")
        let saving = Task { await feed.changes.save() }
        await started.untilRaised()
        feed.replace(live(1, "newest", version: 3))
        #expect(feed.row(1)?.body == "newest")
        await release.raise()
        _ = await saving.value

        #expect(feed.row(1)?.body == "newest")
        #expect(feed.row(1)?.version == 3)
    }

    @Test func theDraftAndItsPicksOutliveAnEdit() async {
        let server = Server()
        await server.answerChange { (200, wire(1, "new", version: 2)) }
        let (feed, transport) = await openFeed(server)
        feed.setComposerText("ask @Grace", editing: nil)
        feed.recordMentionPick(label: "Grace", userId: grace)

        for save in [false, true] {
            feed.changes.beginEdit(id(1))
            // The field reports the old text once more: it is the draft's, not the edit's.
            feed.setComposerText("ask @Grace!", editing: nil)
            #expect(feed.composerText == "old")
            feed.type("new")
            feed.pruneMentionPicks()
            if save { #expect(await feed.changes.save() == .saved) } else { feed.changes.cancelEdit() }
            #expect(feed.changes.edit == nil)
            #expect(feed.composerText == "ask @Grace")
            #expect(feed.prepareDraftForSend() == "ask <@\(grace)>")
        }
        #expect(await saves(transport) == [Save(body: "new", version: 1)])
    }

    @Test func textTypedDuringTheSaveStaysInTheEditor() async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return (200, wire(1, "new", version: 2))
        }
        let (feed, transport) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("new")
        let saving = Task { await feed.changes.save() }
        await started.untilRaised()
        feed.type("new and more")
        // A save under way cannot be taken back.
        feed.changes.cancelEdit()
        await release.raise()
        _ = await saving.value
        #expect(feed.composerText == "new and more")

        await server.answerChange { (200, wire(1, "new and more", version: 3)) }
        #expect(await feed.changes.save() == .saved)
        #expect(await saves(transport).last == Save(body: "new and more", version: 2))
    }

    @Test func theSameEmptyOrTooLongTextIsNotSent() async {
        let server = Server()
        let (feed, _) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("  ")
        #expect(await feed.changes.save() == .refused)
        feed.type(String(repeating: "x", count: MessageFeed.maxLength + 1))
        #expect(await feed.changes.save() == .refused)
        feed.type(" old\n")
        #expect(await feed.changes.save() == .unchanged)
        #expect(feed.changes.edit == nil)
        #expect(await server.changes.isEmpty)
    }

    @Test func anEditOfAMentionKeepsWhomItNames() async {
        let server = Server()
        await server.set(1, wire(1, "hi <@\(grace)>"))
        await server.answerChange { (200, wire(1, "x", version: 2)) }
        let (feed, transport) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        #expect(feed.composerText == "hi @Grace")
        #expect(feed.editorText(of: "hi <@\(grace)>") == "hi @Grace")
        feed.type("bye @Grace")
        _ = await feed.changes.save()
        #expect(await saves(transport) == [Save(body: "bye <@\(grace)>", version: 1)])
    }

    @Test func aDeletionEndsTheEditAndRestoresTheDraft() async {
        let (feed, _) = await openFeed(Server())
        feed.draft = "half a thought"
        feed.changes.beginEdit(id(1))
        feed.type("new")
        feed.replace(live(1, version: 2, deleted: true))
        #expect(feed.changes.edit == nil)
        #expect(feed.changes.notice == .deletedWhileEditing)
        #expect(feed.composerText == "half a thought")
    }

    /// The message is not among the rows any more: the feed shows another part of the history.
    @Test func aDeletionEndsTheEditOfARowThatIsNotLoaded() async {
        let server = Server()
        let (feed, _) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        await server.answerNewest { (200, page([wire(90, author: grace)])) }
        await feed.loadLatest()
        #expect(feed.row(1) == nil)
        feed.replace(live(1, version: 2, deleted: true))
        #expect(feed.changes.edit == nil)
    }

    // MARK: deletion

    @Test func aDeletionShowsAtOnceAndBecomesTheTombstone() async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return (200, wire(1, version: 2, deleted: true))
        }
        var told: [FeedMessage] = []
        await server.setPins([wire(1)])
        let (feed, transport) = await openFeed(server) { told.append($0) }
        await feed.pins.load()
        let pinReads = await transport.count("/api/channels/\(channel)/pins")
        let deleting = Task { await feed.changes.delete(feed.messages[0]) }
        await started.untilRaised()
        #expect(feed.row(1)?.deletedAt != nil)
        #expect(feed.messages.first?.deletedAt == nil)
        await release.raise()

        #expect(await deleting.value)
        #expect(feed.messages.first?.deletedAt != nil)
        #expect(feed.row(1)?.delivery == .sent)
        #expect(told.map(\.id) == [id(1)])
        #expect(await eventually { await transport.count("/api/channels/\(channel)/pins") > pinReads })
    }

    @Test func aFailedDeletionBringsTheRowBackAndCanBeTriedAgain() async {
        let server = Server()
        let (feed, _) = await openFeed(server)
        #expect(await !feed.changes.delete(feed.messages[0]))
        #expect(feed.row(1)?.body == "old")
        guard case .deleteFailed(let message) = feed.changes.notice else {
            Issue.record("no notice")
            return
        }
        await server.answerChange { (200, wire(1, version: 2, deleted: true)) }
        #expect(await feed.changes.delete(message))
        #expect(feed.row(1)?.deletedAt != nil)
    }

    @Test func aMessageAlreadyGoneIsReadAgain() async {
        let server = Server()
        let (feed, _) = await openFeed(server)
        await server.answerChange { refusal(404, "message.not_found") }
        await server.set(1, wire(1, version: 2, deleted: true))
        #expect(await feed.changes.delete(feed.messages[0]))
        #expect(feed.messages.first?.deletedAt != nil)
        #expect(feed.changes.notice == nil)
    }

    @Test func aRefusedModeratorLosesTheItemAndTheRightIsReadAgain() async {
        let server = Server()
        await server.answerChannel(channelBody(manage: true))
        await server.answerChange { refusal(403, "message.delete_forbidden") }
        let (feed, _) = await openFeed(server)
        feed.changes.refreshModeration()
        await feed.changes.moderationRead?.value
        #expect(feed.changes.actions(for: feed.messages[1], blocked: false).delete)

        await server.answerChannel(channelBody(manage: false))
        #expect(await !feed.changes.delete(feed.messages[1]))
        #expect(feed.changes.notice == .deleteForbidden)
        #expect(feed.row(2)?.body == "hers")
        await feed.changes.moderationRead?.value
        #expect(!feed.changes.actions(for: feed.messages[1], blocked: false).delete)
    }

    /// Between the press and the request another edit came: it was not on screen.
    @Test func overwritingARevisionThatIsNoLongerTheNewestAsksAgain() async {
        let server = Server()
        await server.answerChange { refusal(409, "message.version_conflict") }
        let (feed, transport) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("mine")
        await server.set(1, wire(1, "second", version: 2))
        _ = await feed.changes.save()
        let token = feed.changes.edit?.token ?? 0
        feed.replace(live(1, "third", version: 3))

        #expect(await feed.changes.save(token: token, over: 2) == .outdated)
        #expect(await saves(transport).count == 1)
        #expect(feed.changes.edit?.problem == .conflict)
        #expect(feed.changes.edit?.latest?.body == "third")
        #expect(feed.composerText == "mine")

        // A press meant for an editor that is gone does not save the next one.
        feed.changes.cancelEdit()
        feed.changes.beginEdit(id(1))
        feed.type("another")
        #expect(await feed.changes.save(token: token) == .refused)
        #expect(await saves(transport).count == 1)
    }

    /// The server stored "B", but its answer was lost: the old text typed back has to go out.
    @Test(arguments: [false, true])
    func theOldTextTypedBackAfterALostAnswerIsSent(reopened: Bool) async {
        let server = Server()
        let (feed, transport) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("B")
        await server.answerChange { refusal(503, "server.internal") }
        await server.set(1, wire(1, "B", version: 2))
        #expect(await feed.changes.save() == .failed)
        if reopened {
            feed.changes.cancelEdit()
            feed.changes.beginEdit(id(1))
        }

        feed.type("old")
        await server.answerChange { refusal(409, "message.version_conflict") }
        #expect(await feed.changes.save() == .failed)
        #expect(feed.changes.edit?.latest?.body == "B")

        await server.answerChange { (200, wire(1, "old", version: 3)) }
        #expect(await feed.changes.save(overLatest: true) == .saved)
        #expect(await saves(transport) == [
            Save(body: "B", version: 1), Save(body: "old", version: 1), Save(body: "old", version: 2),
        ])
        #expect(feed.row(1)?.body == "old")

        // Settled by the newer version: the same text is no request again.
        feed.changes.beginEdit(id(1))
        #expect(await feed.changes.save() == .unchanged)
    }

    /// A refusal is an answer: nothing was stored.
    @Test func theOldTextTypedBackAfterARefusalIsNotSent() async {
        let server = Server()
        await server.answerChange { refusal(403, "message.edit_forbidden") }
        let (feed, transport) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("B")
        _ = await feed.changes.save()
        feed.type("old")
        #expect(await feed.changes.save() == .unchanged)
        #expect(await saves(transport).count == 1)
    }

    @Test func anEditThatCameLiveIsSavedThoughItsAnswerWasLost() async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return refusal(503, "server.internal")
        }
        let (feed, _) = await openFeed(server)
        feed.changes.beginEdit(id(1))
        feed.type("mine")
        let saving = Task { await feed.changes.save() }
        await started.untilRaised()
        feed.replace(live(1, "mine", version: 2))
        await release.raise()

        #expect(await saving.value == .saved)
        #expect(feed.changes.edit == nil)
        #expect(feed.row(1)?.body == "mine")
    }

    /// The change's own answer was lost or refused, and a read shows how the message is now. The
    /// pins and the Saved list hold copies of their own.
    @Test(arguments: ["conflict read", "conflict, edited elsewhere", "page before a failure", "not found, edited", "not found, alive"])
    func anEditProvenByAReadReachesThePinsAndTheSavedList(_ way: String) async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.setPins([wire(1)])
        var told: [FeedMessage] = []
        let (feed, _) = await openFeed(server) { told.append($0) }
        await feed.pins.load()
        let status = way.hasPrefix("conflict") ? 409 : way == "page before a failure" ? 503 : 404
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return refusal(status, status == 404 ? "message.not_found" : "message.refused")
        }
        feed.changes.beginEdit(id(1))
        feed.type("mine")
        let saving = Task { await feed.changes.save() }
        await started.untilRaised()
        let body = ["not found, alive", "conflict, edited elsewhere"].contains(way) ? "elsewhere" : "mine"
        await server.set(1, wire(1, body, version: 2))
        if way == "page before a failure" { await feed.loadLatest() }
        #expect(told.isEmpty)
        await release.raise()

        #expect(await saving.value == (body == "mine" ? .saved : .failed))
        #expect(told.last?.body == body)
        #expect(told.last?.version == 2)
        #expect(feed.pins.pins?.first?.message.body == body)
    }

    /// The read of the conflict fails, but a page brings the user's own text meanwhile.
    @Test func anEditProvenByAPageDuringAFailedReadReachesThePinsAndTheSavedList() async {
        let (server, reading, release) = (Server(), Flag(), Flag())
        await server.setPins([wire(1)])
        var told: [FeedMessage] = []
        let (feed, _) = await openFeed(server) { told.append($0) }
        await feed.pins.load()
        await server.answerChange { refusal(409, "message.version_conflict") }
        await server.answerRead {
            await reading.raise()
            await release.untilRaised()
            return refusal(503, "server.internal")
        }
        feed.changes.beginEdit(id(1))
        feed.type("mine")
        let saving = Task { await feed.changes.save() }
        await reading.untilRaised()
        await server.set(1, wire(1, "mine", version: 2))
        await feed.loadLatest()
        await release.raise()

        #expect(await saving.value == .saved)
        #expect(told.map(\.version) == [2])
        #expect(feed.pins.pins?.first?.message.body == "mine")
    }

    @Test(arguments: [503, 404])
    func aDeletionProvenByAPageReachesThePinsAndTheSavedList(status: Int) async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.setPins([wire(1)])
        var told: [FeedMessage] = []
        let (feed, _) = await openFeed(server) { told.append($0) }
        await feed.pins.load()
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return refusal(status, status == 404 ? "message.not_found" : "message.refused")
        }
        // The read after a 404 fails too: only the page knows.
        await server.answerRead { refusal(503, "server.internal") }
        let deleting = Task { await feed.changes.delete(feed.messages[0]) }
        await started.untilRaised()
        await server.set(1, wire(1, version: 2, deleted: true))
        await server.setPins([])
        await feed.loadLatest()
        #expect(told.isEmpty)
        // A deletion is final, whoever tells of it.
        #expect(feed.pins.count == 0)
        await release.raise()

        #expect(await deleting.value)
        #expect(told.last?.deletedAt != nil)
        #expect(feed.pins.count == 0)
        #expect(feed.changes.notice == nil)
    }

    @Test func aDeletionNotFoundWithALivingCopyShowsThatCopyEverywhere() async {
        let server = Server()
        await server.setPins([wire(1)])
        var told: [FeedMessage] = []
        let (feed, _) = await openFeed(server) { told.append($0) }
        await feed.pins.load()
        await server.answerChange { refusal(404, "message.not_found") }
        await server.set(1, wire(1, "elsewhere", version: 2))

        #expect(await !feed.changes.delete(feed.messages[0]))
        #expect(feed.row(1)?.body == "elsewhere")
        #expect(told.map(\.body) == ["elsewhere"])
        #expect(feed.pins.pins?.first?.message.body == "elsewhere")
    }

    /// The right was read before the refusal: that answer must not bring the item back.
    @Test func anAnswerAboutTheRightFromBeforeTheRefusalDoesNotCount() async {
        let (server, first, firstRelease) = (Server(), Flag(), Flag())
        let (second, secondRelease) = (Flag(), Flag())
        await server.answerChange { refusal(403, "message.delete_forbidden") }
        await server.answerChannelRead {
            await first.raise()
            await firstRelease.untilRaised()
            return channelBody(manage: true)
        }
        await server.answerChannelRead {
            await second.raise()
            await secondRelease.untilRaised()
            return channelBody(manage: false)
        }
        let (feed, _) = await openFeed(server)
        feed.changes.refreshModeration()
        await first.untilRaised()
        #expect(await !feed.changes.delete(feed.messages[1]))
        await firstRelease.raise()
        await second.untilRaised()
        #expect(!feed.changes.canModerate)
        await secondRelease.raise()
        await feed.changes.moderationRead?.value
        #expect(!feed.changes.canModerate)
    }

    // MARK: the end of the sign-in

    @Test func anAnswerAfterTheSignOutWritesNothing() async {
        let (server, started, release) = (Server(), Flag(), Flag())
        await server.answerChange {
            await started.raise()
            await release.untilRaised()
            return (200, wire(1, "new", version: 2))
        }
        var told = 0
        let (feed, _) = await openFeed(server) { _ in told += 1 }
        feed.changes.beginEdit(id(1))
        feed.type("new")
        let saving = Task { await feed.changes.save() }
        await started.untilRaised()
        feed.retire()
        #expect(feed.changes.edit == nil)
        #expect(feed.changes.pending.isEmpty)
        await release.raise()

        #expect(await saving.value == .superseded)
        #expect(feed.messages.first?.body == "old")
        #expect(feed.changes.notice == nil)
        #expect(told == 0)
    }

    // MARK: who may

    @Test func theMenuFollowsTheRules() {
        func offer(
            _ message: FeedMessage, own: Bool = true, moderates: Bool = false, blocked: Bool = false,
            editing: String? = nil, changing: Bool = false
        ) -> [Bool] {
            let actions = MessageChanges.actions(
                for: message, own: own, canModerate: moderates, blocked: blocked, editing: editing, changing: changing)
            return [actions.edit, actions.delete]
        }
        let message = live(1, version: 1)
        #expect(offer(message) == [true, true])
        #expect(offer(message, own: false) == [false, false])
        #expect(offer(message, own: false, moderates: true) == [false, true])
        #expect(offer(message, moderates: true, blocked: true) == [false, false])
        #expect(offer(message, editing: id(2)) == [false, true])
        #expect(offer(message, editing: id(1)) == [false, false])
        #expect(offer(message, changing: true) == [false, false])
        #expect(offer(live(1, version: 2, deleted: true), moderates: true) == [false, false])
        for delivery in [FeedMessage.Delivery.sending, .failed] {
            let unsent = FeedMessage(
                id: "k", clientMsgId: "k", seq: nil, authorId: ada, body: "x", createdAt: .now, delivery: delivery)
            #expect(offer(unsent) == [false, false])
        }
    }

    @Test func moderationComesFromTheChannelOrTheWorkspaceRole() async {
        let cases: [(conversation: Bool, channel: (Int, String), role: String, expected: Bool)] = [
            (false, channelBody(manage: true), "MEMBER", true),
            (false, channelBody(manage: false), "OWNER", false),
            (false, refusal(503, "server.internal"), "OWNER", false),
            // Opened before the lists said that it is a conversation.
            (false, channelBody(manage: false, type: "DM"), "ADMIN", true),
            (true, channelBody(manage: true), "MEMBER", false),
            (true, channelBody(manage: false), "OWNER", true),
            (true, channelBody(manage: false), "SOMETHING_NEW", false),
        ]
        for item in cases {
            let server = Server()
            await server.answerChannel(item.channel)
            await server.answerWorkspace(workspaceBody(role: item.role))
            let (feed, _) = await openFeed(server, conversation: item.conversation)
            #expect(!feed.changes.canModerate)
            await feed.beginVisit(unread: nil)
            await feed.changes.moderationRead?.value
            #expect(feed.changes.canModerate == item.expected)
        }
    }

    @Test func aFailedReadOfTheRightIsRetriedWithTheLists() async {
        let server = Server()
        await server.answerChannel(refusal(503, "server.internal"))
        let (feed, _) = await openFeed(server)
        await feed.beginVisit(unread: nil)
        await feed.changes.moderationRead?.value
        await server.answerChannel(channelBody(manage: true))
        feed.noteListsLoaded()
        await feed.changes.moderationRead?.value
        #expect(feed.changes.canModerate)
        // Off screen nobody asks.
        feed.endVisit()
        feed.noteListsLoaded()
        #expect(feed.changes.moderationRead == nil)
    }
}

/// The directory's part: the composer's block and the channel's removal.
@MainActor
struct MessageChangesDirectoryTests {
    private func open(archived: Flag, server: Server) async -> (ChannelDirectory, MessageFeed) {
        let transport = ScriptedTransport { path, _, body in
            switch path {
            case "/api/workspaces/team/projects":
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
            case "/api/workspaces/team/projects/BE/channels":
                let date = await archived.raised > 0 ? #""2026-12-10T10:00:00.000Z""# : "null"
                return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(date),"lastReadSeq":"2","unreadCount":0,"mentionCount":0}]"#)
            case "/api/workspaces/team/direct-messages", "/api/workspaces/team/group-conversations": return (200, "[]")
            default: return await server.answer(path, body)
            }
        }
        let directory = ChannelDirectory(
            client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        await feed.loadLatest()
        return (directory, feed)
    }

    @Test func anArchivedChannelFreezesTheEdit() async {
        let (archived, server) = (Flag(), Server())
        let (directory, feed) = await open(archived: archived, server: server)
        feed.changes.beginEdit(id(1))
        let token = feed.changes.edit?.token ?? 0
        feed.setComposerText("new", editing: token)
        // The draft does not go out under the editor either.
        feed.draft = "half a thought"
        #expect(directory.sendDraft(of: feed) == .refused)

        await archived.raise()
        await directory.load(workspace: "team")
        #expect(await directory.saveEdit(of: feed, token: token) == .refused)
        #expect(await server.changes.isEmpty)
        #expect(feed.composerText == "new")
    }

    /// The question was open when the archive came.
    @Test func anArchivedChannelDeletesNothing() async {
        let (archived, server) = (Flag(), Server())
        let (directory, feed) = await open(archived: archived, server: server)
        let message = feed.messages.first { $0.id == id(1) }!
        await archived.raise()
        await directory.load(workspace: "team")
        #expect(await !directory.delete(message, of: feed))
        #expect(await server.changes.isEmpty)
        #expect(feed.changes.pending.isEmpty)
    }

    @Test func aRemovedChannelEndsTheEdit() async {
        let (directory, feed) = await open(archived: Flag(), server: Server())
        feed.changes.beginEdit(id(1))
        let token = feed.changes.edit?.token ?? 0
        directory.forget(channels: [channel])
        #expect(feed.changes.edit == nil)
        #expect(await directory.saveEdit(of: feed, token: token) == .refused)
        // The feed of the next access, or the next sign-in, starts clean.
        #expect(directory.feed(for: channel, authorID: ada)?.changes.edit == nil)
    }
}
