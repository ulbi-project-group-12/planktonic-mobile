import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private func id(_ suffix: String) -> String { "0190f5c4-0000-7000-8000-0000000000\(suffix)" }

private let general = id("c1")
private let random = id("c2")
private let ops = id("c3")
private let old = id("c4")
private let mobPublic = id("b1")
private let mobPrivate = id("b2")
private let webPublic = id("f1")
private let dmGrace = id("d1")
private let dmGone = id("d2")
private let group = id("e1")
private let original = id("91")
private let origin = id("92")
private let me = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let timeoutStatus = 599
private let offlineStatus = 598
private let date = "2026-12-10T10:00:00.000Z"

private func channel(_ channelID: String, _ name: String, _ type: String = "PUBLIC", archived: Bool = false) -> String {
    #"{"id":"\#(channelID)","name":"\#(name)","description":"","type":"\#(type)","archivedAt":\#(archived ? "\"\(date)\"" : "null"),"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
}

private func project(_ suffix: String, _ key: String, name: String? = nil, member: Bool) -> String {
    #"{"id":"\#(id(suffix))","name":"\#(name ?? "Project \(key)")","key":"\#(key)","description":"","canCreateChannel":\#(member)}"#
}

private func direct(_ channelID: String, _ name: String, active: Bool) -> String {
    #"{"channelId":"\#(channelID)","peer":{"userId":"\#(grace)","name":"\#(name)","active":\#(active)},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
}

private let forwardedJSON =
    #""forwarded":{"messageId":"\#(origin)","channelId":"\#(random)","body":"The **first** text","createdAt":"\#(date)"}"#

private func message(
    _ messageID: String, in channelID: String, body: String = "original text", extra: String = "", version: Int = 1,
    seq: Int = 1, deleted: Bool = false, key: String? = nil
) -> String {
    #"{"id":"\#(messageID)","seq":"\#(seq)","channelId":"\#(channelID)","authorId":"\#(me)","clientMsgId":"\#(key ?? messageID)","body":"\#(body)","createdAt":"\#(date)","version":\#(version),"editedAt":null,"deletedAt":\#(deleted ? "\"\(date)\"" : "null"),"deletedByModerator":false\#(extra.isEmpty ? "" : ",\(extra)")}"#
}

private func refusal(_ status: Int, _ code: String) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#)
}

private func page(_ rows: [String]) -> (Int, String) {
    (200, #"{"messages":[\#(rows.joined(separator: ","))],"hasMore":false}"#)
}

/// The server: the lists of one workspace, the source channel's messages and the forward route.
private actor ForwardServer {
    var channels = [
        "BE": [
            channel(general, "general"), channel(random, "random"), channel(ops, "ops", "PRIVATE"),
            channel(old, "old", archived: true),
        ],
        "MOB": [channel(mobPublic, "mob-public"), channel(mobPrivate, "mob-private", "PRIVATE")],
        "WEB": [channel(webPublic, "web"), channel(id("f2"), "web-private", "PRIVATE")],
    ]
    var messages = [message(original, in: general)]
    /// What the forward route answers, one per press; the last one stays.
    var forwards: [(Int, String)] = []
    /// What a read of one message answers instead of [messages].
    var around: (Int, String)?
    var listsStatus = 200
    /// One name for all the projects.
    var projectName: String?
    private var gates: [String: (arrived: Flag, release: Flag)] = [:]

    func set(channels: [String], of key: String) { self.channels[key] = channels }
    func set(messages: [String]) { self.messages = messages }
    func answer(forwards: (Int, String)...) { self.forwards = forwards }
    func answer(around: (Int, String)?) { self.around = around }
    func name(projects: String) { projectName = projects }
    func failLists(_ status: Int) { listsStatus = status }

    /// The next request whose path contains [fragment] waits for `release`.
    func hold(_ fragment: String) -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        gates[fragment] = gate
        return gate
    }

    func handle(_ path: String, _ body: String) async -> (Int, String) {
        let answer = reply(path, body)
        if let fragment = gates.keys.first(where: { path.contains($0) }), let gate = gates.removeValue(forKey: fragment) {
            await gate.arrived.raise()
            await gate.release.untilRaised()
        }
        return answer
    }

    private func reply(_ path: String, _ body: String) -> (Int, String) {
        let base = "/api/workspaces/team"
        if path.hasSuffix("/forward") {
            let next = forwards.count > 1 ? forwards.removeFirst() : forwards.first
            let key = body.firstMatch(of: /"clientMsgId":"([^"]+)"/).map { String($0.1) } ?? ""
            let target = body.firstMatch(of: /"targetChannelId":"([^"]+)"/).map { String($0.1) } ?? ""
            return next ?? (201, message(id("77"), in: target, body: "", extra: forwardedJSON, seq: 9, key: key))
        }
        if path.contains("aroundMessageId") { return around ?? page(messages) }
        if path == "\(base)/projects" {
            return (
                listsStatus,
                "[\(project("a1", "BE", name: projectName, member: true)),\(project("a2", "MOB", name: projectName, member: true)),\(project("a3", "WEB", member: false))]")
        }
        for (key, list) in channels where path == "\(base)/projects/\(key)/channels" {
            return (200, "[\(list.joined(separator: ","))]")
        }
        if path == "\(base)/direct-messages" {
            return (200, "[\(direct(dmGrace, "Grace", active: true)),\(direct(dmGone, "Linus", active: false))]")
        }
        if path == "\(base)/group-conversations" {
            return (
                200,
                #"[{"channelId":"\#(group)","participants":[{"userId":"\#(grace)","name":"Grace","active":true}],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
        }
        if path.contains("/messages") { return page(messages) }
        if path.hasSuffix("/pins") { return (200, #"{"pins":[]}"#) }
        return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
    }
}

private struct FaultyForwardTransport: ClientTransport {
    let base: ScriptedTransport

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        try Task.checkCancellation()
        let (response, answer) = try await base.send(request, body: body, baseURL: baseURL, operationID: operationID)
        switch response.status.code {
        case timeoutStatus: throw URLError(.timedOut)
        case offlineStatus: throw URLError(.notConnectedToInternet)
        default: return (response, answer)
        }
    }
}

@MainActor
private struct ForwardWorld {
    let server = ForwardServer()
    let transport: ScriptedTransport
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let directory: ChannelDirectory
    let navigation = AppNavigation()
    let clock = ManualClock()

    init() {
        let server = server
        transport = ScriptedTransport { path, _, body in await server.handle(path, body) }
        directory = ChannelDirectory(
            client: client(FaultyForwardTransport(base: transport), tokens), clock: clock)
    }

    func feed(_ channelID: String = general) async throws -> MessageFeed {
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: channelID, authorID: me))
        await feed.loadLatest()
        return feed
    }

    func sheet(from channelID: String = general, to target: String? = random) async throws -> ForwardMessage {
        await server.set(messages: [message(original, in: channelID)])
        let feed = try await feed(channelID)
        let row = try #require(feed.messages.first)
        let model = try #require(ForwardMessage(directory: directory, feed: feed, message: row, clock: clock))
        if let target { model.pick(target) }
        return model
    }

    func forwards() async -> [ScriptedTransport.Sent] {
        await transport.sent.filter { $0.path.hasSuffix("/forward") }
    }

    func keys() async -> [String] {
        await forwards().compactMap { $0.body.firstMatch(of: /"clientMsgId":"([^"]+)"/).map { String($0.1) } }
    }
}

private struct SentNote: Decodable { let note: String }

/// What can happen while a request is out.
private enum Interruption: CaseIterable {
    case sheetClosed, otherWorkspace, signedOut, anotherSignIn

    @MainActor func happen(_ world: ForwardWorld, _ model: ForwardMessage?) async {
        switch self {
        case .sheetClosed: model?.close()
        case .otherWorkspace: await world.directory.load(workspace: "other")
        case .signedOut:
            world.tokens.save(nil)
            world.directory.reset()
        case .anotherSignIn: world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "b2"))
        }
    }
}

@MainActor
struct ForwardTargetTests {
    @Test func theRuleAboutPublicChannelsIsTheWebs() {
        func at(_ kind: ForwardTarget.Kind, _ key: String? = "WEB") -> ForwardPlace {
            ForwardPlace(kind: kind, projectKey: kind == .direct || kind == .group ? nil : key)
        }
        #expect(forwardUnavailable(source: at(.publicChannel), target: at(.publicChannel, "API")) == .otherProject)
        #expect(forwardUnavailable(source: at(.publicChannel), target: at(.privateChannel, "API")) == nil)
        for closed in [ForwardTarget.Kind.privateChannel, .direct, .group] {
            #expect(forwardUnavailable(source: at(closed), target: at(.publicChannel)) == .closedToPublic)
        }
        #expect(forwardUnavailable(source: at(.privateChannel), target: at(.privateChannel)) == nil)
        #expect(forwardUnavailable(source: at(.privateChannel), target: at(.direct)) == nil)
        #expect(forwardUnavailable(source: at(.publicChannel), target: at(.publicChannel)) == nil)
        #expect(forwardUnavailable(source: at(.publicChannel), target: at(.group)) == nil)
    }

    /// Not the source, no archive, no project of others, no gone peer, no public channel of another project.
    @Test func theOfferedTargets() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        #expect(model.targets.map(\.id) == [random, ops, mobPrivate, dmGrace, group])
        #expect(model.targets.map(\.projectName) == ["Project BE", "Project BE", "Project MOB", nil, nil])
        #expect(!model.hidesPublic)
    }

    /// Only the key of a project is unique: two of one name are two sections, and the key tells them apart.
    @Test(arguments: ["Same", nil])
    func projectsOfOneNameStayApart(name: String?) async throws {
        let world = ForwardWorld()
        if let name { await world.server.name(projects: name) }
        let model = try await world.sheet()
        let projects = model.projects(of: model.targets)
        #expect(projects.map(\.id) == ["BE", "MOB"])
        #expect(projects.map(\.name) == [name ?? "Project BE", name ?? "Project MOB"])
        #expect(projects.map { $0.targets.map(\.id) } == [[random, ops], [mobPrivate]])
        #expect(projects.allSatisfy { $0.sharesName == (name != nil) })
        // Also while the search leaves one of them.
        #expect(model.projects(of: model.targets.filter { $0.id == ops }).map(\.sharesName) == [name != nil])
    }

    @Test func aPrivateSourceHidesPublicChannelsAndSaysSo() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet(from: ops, to: nil)
        #expect(model.targets.map(\.id) == [mobPrivate, dmGrace, group])
        #expect(model.hidesPublic)
    }

    @Test func theSearchIsASubstringWithoutCase() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        model.query = " RAC "
        #expect(model.targets.map(\.id) == [dmGrace, group])
        #expect(model.target?.id == random, "a search hides the choice, it does not drop it")
    }

    @Test func anUnreadCountKeepsTheProjectsMembership() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        world.directory.applyMessage(channelID: ops, seq: 5, own: false)
        #expect(model.targets.map(\.id).contains(ops))
    }

    @Test func anArchivedChosenChannelIsNotSent() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.set(channels: [channel(general, "general"), channel(random, "random", archived: true)], of: "BE")
        await world.directory.load(workspace: "team")
        #expect(!model.targets.map(\.id).contains(random))
        #expect(model.target == nil)
        #expect(!model.canSubmit)
        await model.submit()
        #expect(await world.forwards().isEmpty)
    }

    @Test(arguments: [true, false])
    func aLostOrRefusedChannelLeavesTheTargets(removed: Bool) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        if removed {
            world.directory.forget(channels: [random])
        } else {
            try #require(world.directory.feed(for: random, authorID: me)).noteRefused()
        }
        #expect(!model.targets.map(\.id).contains(random))
        #expect(!model.canSubmit)
    }

    @Test(arguments: [true, false])
    func nothingOfALostSourceShows(removed: Bool) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        #expect(model.preview == "original text")
        let feed = try #require(world.directory.keptFeed(general))
        if removed { world.directory.forget(channels: [general]) } else { feed.noteRefused() }
        #expect(model.preview == nil)
        #expect(model.hidden == .channelUnavailable)
        #expect(model.targets.isEmpty)
        #expect(!model.canSubmit)
    }

    @Test func aDeletedOriginalShowsNothing() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let feed = try #require(world.directory.keptFeed(general))
        let row = try #require(feed.messages.first)
        feed.take(row.deleted(at: .now, byModerator: false))
        #expect(model.preview == nil)
        #expect(model.hidden == .messageUnavailable)
        #expect(!model.canSubmit)
    }

    @Test func theMenuOffersForwardAlsoInAnArchive() async throws {
        let world = ForwardWorld()
        await world.server.set(messages: [message(original, in: old)])
        let feed = try await world.feed(old)
        let row = try #require(feed.messages.first)
        #expect(world.directory.canForward(row, from: feed))
        let tombstone = FeedMessage(
            id: row.id, clientMsgId: row.clientMsgId, seq: 1, authorId: me, body: "", createdAt: .now, deletedAt: .now)
        #expect(!world.directory.canForward(tombstone, from: feed))
        #expect(!world.directory.canForward(row.changing(body: "x", markdown: MessageMarkdown("x")), from: feed))
        let unsent = FeedMessage(id: "k", clientMsgId: "k", seq: nil, authorId: me, body: "x", createdAt: .now)
        #expect(!world.directory.canForward(unsent, from: feed))
        let unknown = try #require(world.directory.feed(for: id("99"), authorID: me))
        #expect(!world.directory.canForward(row, from: unknown))
        feed.noteRefused()
        #expect(!world.directory.canForward(row, from: feed))
    }
}

@MainActor
struct ForwardRequestTests {
    @Test func theRequestCarriesTheTargetTheKeyAndTheNoteAsTyped() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let target = try #require(world.directory.feed(for: random, authorID: me))
        model.note = "  look  at this "

        await model.submit()

        let sent = try #require(await world.forwards().first)
        #expect(sent.path == "/api/channels/\(general)/messages/\(original)/forward")
        #expect(sent.raw.contains(#""  look  at this ""#))
        #expect(sent.body.contains(#""targetChannelId":"\#(random)""#))
        #expect(await world.keys().allSatisfy { UUID(uuidString: $0) != nil && $0.dropFirst(14).first == "7" })
        #expect(model.copy == ForwardMessage.Copy(channelID: random, messageID: id("77"), seq: 9))
        #expect(target.messages.isEmpty && target.outbox.isEmpty, "the copy is not inserted by hand")
        #expect(!model.canSubmit)
    }

    /// (a) and (b): A got no answer, B was refused or never left, back to A: A's own key, or two copies.
    @Test(arguments: [refusal(403, "message.send_forbidden").1, ""])
    func goingBackToAPairInDoubtKeepsItsKeyAndItsWarning(second: String) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(
            forwards: (timeoutStatus, ""), (second.isEmpty ? offlineStatus : 403, second), (timeoutStatus, ""))
        await model.submit()
        model.pick(ops)
        #expect(model.failure == nil, "B is not in doubt")
        await model.submit()
        model.pick(random)
        #expect(model.failure == .unclear)
        await model.submit()
        let keys = await world.keys()
        #expect(keys.count == 3 && keys[0] == keys[2] && keys[1] != keys[0])
    }

    /// (c): the same with the note.
    @Test func goingBackToANoteInDoubtKeepsItsKeyAndItsWarning() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""), (429, "{}"), (429, "{}"))
        model.note = "a"
        await model.submit()
        #expect(model.failure == .unclear)
        model.note = "b"
        #expect(model.failure == nil, "this pair is not in doubt")
        await model.submit()
        #expect(model.failure == .rateLimited)
        model.note = "a"
        #expect(model.failure == .unclear)
        await model.submit()
        #expect(model.failure == .unclear)
        let keys = await world.keys()
        #expect(keys.count == 3 && keys[0] == keys[2] && keys[1] != keys[0])
    }

    /// One note to the server, so one key, or the second press makes a second copy. Each goes as typed.
    @Test(arguments: [
        ("hi", "hi "), ("hi", "\n\t hi\u{A0}"), ("hi", "\u{FEFF}hi\u{2028}"), ("", " \n "),
        ("caf\u{E9}", "cafe\u{301}"),
    ])
    func aNoteThatIsTheSameToTheServerKeepsItsKeyAndItsWarning(first: String, second: String) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""), (429, "{}"))
        model.note = first
        await model.submit()
        model.pick(ops)
        model.note = second
        model.pick(random)
        #expect(model.failure == .unclear)
        await model.submit()
        let keys = await world.keys()
        #expect(keys.count == 2 && Set(keys).count == 1)
        let sent = await world.forwards().compactMap { try? JSONDecoder().decode(SentNote.self, from: Data($0.raw.utf8)) }
        #expect(sent.map { Array($0.note.unicodeScalars) } == [first, second].map { Array($0.unicodeScalars) })
    }

    /// The server keeps these apart, so a press with the key of the other would lose the change.
    @Test(arguments: [("hi", "hi\u{85}"), ("hi", "\u{180E}hi"), ("hi", "hi\u{200B}"), ("hi", "Hi"), ("a b", "a  b")])
    func aNoteThatDiffersToTheServerTakesItsOwnKey(first: String, second: String) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""), (429, "{}"))
        model.note = first
        await model.submit()
        model.note = second
        await model.submit()
        #expect(model.failure == .rateLimited)
        #expect(Set(await world.keys()).count == 2)
    }

    /// Every code point that ECMAScript's `trim()` takes, and none that it leaves.
    @Test func theTrimIsJavaScripts() {
        let blank: Set<UInt32> = [
            0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0xA0, 0x1680, 0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006,
            0x2007, 0x2008, 0x2009, 0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF,
        ]
        let trimmed = (0...0xFFFF).compactMap(Unicode.Scalar.init).filter { String($0).trimmedAsOnServer.isEmpty }
        #expect(Set(trimmed.map(\.value)) == blank)
        #expect(" \u{301}a\r\n b \r\n".trimmedAsOnServer.unicodeScalars.elementsEqual("\u{301}a\r\n b".unicodeScalars))
    }

    @Test func theLetterCaseOfATargetsIdMakesNoNewKey() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""), (429, "{}"))
        await model.submit()
        await world.server.set(channels: [channel(general, "general"), channel(random.uppercased(), "random")], of: "BE")
        await world.directory.reload()
        #expect(model.target?.id == random.uppercased())
        model.pick(random.uppercased())
        #expect(model.failure == .unclear)
        await model.submit()
        let keys = await world.keys()
        #expect(keys.count == 2 && Set(keys).count == 1)
    }

    @Test func aRefusedTargetStaysAwayInAnyLetterCase() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.set(channels: [channel(general, "general"), channel(random.uppercased(), "random")], of: "BE")
        await world.directory.reload()
        #expect(model.target != nil)
        await world.server.failLists(500)
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await model.submit()
        await world.directory.reload()
        #expect(!model.targets.contains { $0.label == "random" }, "no newer list says that it is readable")
    }

    /// The warning stays, but it does not offer a try that "Forward" refuses.
    @Test func aTargetInDoubtThatIsGoneIsSaidToBeGone() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.set(channels: [channel(general, "general")], of: "BE")
        await world.server.answer(forwards: (timeoutStatus, ""), refusal(404, "channel.not_found"))
        await model.submit()
        #expect(model.failure == .unclear)
        await model.submit()
        #expect(model.failure == .unclearTargetGone && !model.canSubmit)
    }

    /// Archived, or made private while the target is public: still readable, so not "unavailable".
    @Test(arguments: [true, false])
    func aTargetInDoubtThatIsOnlyClosedIsNotSaidToBeGone(archived: Bool) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""))
        await model.submit()
        await world.server.set(
            channels: [
                channel(general, "general", archived ? "PUBLIC" : "PRIVATE"), channel(random, "random", archived: archived),
            ], of: "BE")
        await world.directory.reload()
        #expect(model.failure == (archived ? .unclearTargetArchived : .unclearTargetClosed) && !model.canSubmit)
    }

    /// The source may have been the one that was not readable, for a moment: newer lists offer the target
    /// again, and a pair in doubt can be tried with its key.
    @Test(arguments: [true, false])
    func aRefusedTargetReturnsWithNewerLists(inDoubt: Bool) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        if inDoubt {
            await world.server.answer(forwards: (timeoutStatus, ""))
            await model.submit()
        }
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await model.submit()
        // The sheet asks for the lists itself.
        for _ in 0..<400 where model.target == nil { try await Task.sleep(for: .milliseconds(5)) }
        #expect(model.target?.id == random && model.canSubmit)
        #expect(model.failure == (inDoubt ? .unclear : .failed))
        await world.server.answer()
        await model.submit()
        #expect(model.copy != nil)
        #expect(Set(await world.keys()).count == 1)
    }

    /// The server looks for a stored copy before it checks the rest, so these say nothing about one.
    @Test(arguments: [(401, ""), (400, "validation.failed"), (403, "other"), (404, "other"), (413, ""), (422, "")])
    func aRefusalThatSettlesNothingKeepsTheDoubt(status: Int, code: String) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""), refusal(status, code))
        await model.submit()
        await model.submit()
        #expect(model.failure == .unclear)
        model.pick(ops)
        model.pick(random)
        #expect(model.failure == .unclear)
    }

    @Test(arguments: [
        (403, "message.send_forbidden", ForwardMessage.Failure.sendForbidden),
        (403, "message.forward_forbidden", .forwardForbidden), (409, "message.client_msg_id_reused", .failed),
    ])
    func aRefusalAfterTheLookForACopyEndsTheDoubt(
        status: Int, code: String, failure: ForwardMessage.Failure
    ) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""), refusal(status, code))
        await model.submit()
        await model.submit()
        #expect(model.failure == failure)
    }

    /// The feed went to another part of the history: a change of the message must still reach the sheet.
    @Test(arguments: [(true, true), (true, false), (false, true), (false, false)])
    func aChangeReachesTheSheetAlsoOutsideTheShownWindow(deleted: Bool, before: Bool) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let feed = try #require(world.directory.keptFeed(general))
        let row = try #require(feed.messages.first)
        let changed = FeedMessage(
            id: row.id, clientMsgId: row.clientMsgId, seq: row.seq, authorId: me, body: deleted ? "" : "edited",
            createdAt: row.createdAt, deletedAt: deleted ? .now : nil, version: 2)
        if before { feed.take(changed) }
        await world.server.set(messages: [message(origin, in: general, seq: 50)])
        #expect(await feed.jumpTo(seq: 50))
        #expect(feed.messages.map(\.id) == [origin])
        if !before { feed.take(changed) }
        #expect(model.preview == (deleted ? nil : "edited"))
        #expect(model.hidden == (deleted ? .messageUnavailable : nil) && model.canSubmit == !deleted)
    }

    /// The server answers a read around a deleted message with its tombstone.
    @Test(arguments: [true, false])
    func theSourceReadBringsTheMessageAsItIsNow(deleted: Bool) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await world.server.answer(around: page([
            message(original, in: general, body: deleted ? "" : "edited", version: 2, deleted: deleted)
        ]))
        await model.submit()
        #expect(model.preview == (deleted ? nil : "edited"))
        #expect(model.hidden == (deleted ? .messageUnavailable : nil))
    }

    @Test func aSourceReadWithoutTheMessageShowsNothing() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await world.server.answer(around: page([]))
        await model.submit()
        #expect(model.hidden == .unconfirmed && model.preview == nil)
    }

    /// A read that succeeded meanwhile may have been answered before the access was lost.
    @Test func anOldRefusalOfTheSourceHidesIt() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let feed = try #require(world.directory.keptFeed(general))
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await world.server.answer(around: refusal(404, "channel.not_found"))
        let gate = await world.server.hold("aroundMessageId")
        let press = Task { await model.submit() }
        await gate.arrived.untilRaised()
        await feed.loadLatest()
        await gate.release.raise()
        await press.value
        #expect(feed.accessRefused && model.hidden == .channelUnavailable && model.preview == nil)
        feed.noteGranted(askedAt: SavedOrder.next())
        // The message itself still has to be found.
        #expect(model.hidden == .unconfirmed && model.preview == nil)
    }

    /// The sheet is gone by then, the feed is not.
    @Test func aRefusalOfTheSourceCountsWithoutTheSheet() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let feed = try #require(world.directory.keptFeed(general))
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await world.server.answer(around: refusal(404, "channel.not_found"))
        let gate = await world.server.hold("aroundMessageId")
        let press = Task { await model.submit() }
        await gate.arrived.untilRaised()
        model.close()
        await gate.release.raise()
        await press.value
        #expect(feed.accessRefused)
    }

    /// The target of a copy was refused, and the sheet or its workspace has gone by then.
    @Test(arguments: [false, true], [false, true])
    func aRefusalOfTheTargetCountsWithoutTheSheet(duringTheRead: Bool, byWorkspace: Bool) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        let gate = await world.server.hold(duringTheRead ? "aroundMessageId" : "/forward")
        let press = Task { await model.submit() }
        await gate.arrived.untilRaised()
        if byWorkspace {
            await world.directory.load(workspace: "other")
            await world.directory.load(workspace: "team")
        } else {
            model.close()
        }
        let feed = try #require(world.directory.feed(for: random, authorID: me))
        #expect(feed.closings == 0)
        await gate.release.raise()
        await press.value
        #expect(feed.closings == 1)
        #expect(model.failure == nil && model.copy == nil)
    }

    /// Another person's feeds hear nothing of it.
    @Test func aRefusalOfTheTargetOfAnEarlierSignInCountsForNothing() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        let gate = await world.server.hold("/forward")
        let press = Task { await model.submit() }
        await gate.arrived.untilRaised()
        world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "b2"))
        world.directory.reset()
        await world.directory.load(workspace: "team")
        let feed = try #require(world.directory.feed(for: random, authorID: me))
        await gate.release.raise()
        await press.value
        #expect(feed.closings == 0)
    }

    /// Nothing is told to a sheet that is gone.
    @Test func theSourceReadTellsAClosedSheetNothing() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await world.server.answer(around: refusal(404, "message.not_found"))
        let gate = await world.server.hold("aroundMessageId")
        let press = Task { await model.submit() }
        await gate.arrived.untilRaised()
        let hidden = model.hidden
        model.close()
        await gate.release.raise()
        await press.value
        #expect(model.hidden == hidden)
    }

    /// A refusal of the account says nothing about the source.
    @Test func aRefusalOfTheAccountDoesNotCloseTheSource() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let feed = try #require(world.directory.keptFeed(general))
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await world.server.answer(around: refusal(403, "auth.email_not_verified"))
        await model.submit()
        #expect(!feed.accessRefused)
        #expect(model.failure == .failed)
    }

    @Test func aMessageDeletedWhileInDoubtOffersNoRetry() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""))
        await model.submit()
        let feed = try #require(world.directory.feed(for: general, authorID: me))
        await world.server.set(messages: [message(original, in: general, body: "", version: 2, deleted: true)])
        await feed.loadLatest()
        #expect(model.hidden == .messageUnavailable)
        #expect(model.failure == .unclearSourceGone && !model.canSubmit)
    }

    /// "No such channel" says nothing about whether a lost copy is stored.
    @Test func aMissingChannelKeepsThePairsDoubt() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""), refusal(404, "channel.not_found"))
        await world.server.answer(around: (500, ""))
        await model.submit()
        await model.submit()
        #expect(model.failure == .unclear)
    }

    @Test(arguments: ["message.send_forbidden", "message.forward_forbidden"])
    func aSendRefusalProvesTheSourceReadable(code: String) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"), refusal(403, code))
        await world.server.answer(around: (500, ""))
        await model.submit()
        #expect(model.hidden == .unconfirmed)
        await model.submit()
        #expect(model.hidden == nil && model.preview == "original text")
    }

    /// The read after "channel not found" has what is left of the POST's 30 seconds.
    @Test func theSheetGivesUpOnTheSourceReadAtTheSameDeadline() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        let post = await world.server.hold("/forward")
        let read = await world.server.hold("aroundMessageId")
        let press = Task { await model.submit() }
        await post.arrived.untilRaised()
        while world.clock.waiting == 0 { await Task.yield() }
        world.clock.advance(by: .seconds(20))
        await post.release.raise()
        await read.arrived.untilRaised()
        while world.clock.waiting == 0 { await Task.yield() }
        world.clock.advance(by: .seconds(10))
        // Without a deadline the press would end only with the held read.
        let finished = Flag()
        Task {
            await press.value
            await finished.raise()
        }
        for _ in 0..<400 where await finished.raised == 0 { try await Task.sleep(for: .milliseconds(5)) }
        #expect(await finished.raised == 1)
        #expect(!model.sending && model.hidden == .unconfirmed && model.failure == .failed)
        await read.release.raise()
        await press.value
    }

    @Test func retryReusesTheKeyAndAChangedTargetOrNoteMakesANewOne() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (timeoutStatus, ""))
        await model.submit()
        await model.submit()
        model.note = "other"
        await model.submit()
        model.pick(ops)
        await model.submit()

        let keys = await world.keys()
        #expect(keys.count == 4)
        #expect(keys[0] == keys[1])
        #expect(keys[2] != keys[1])
        #expect(keys[3] != keys[2])
    }

    /// A 403 or 404 without a code is of a proxy: the copy may be there, so a retry has the same key (UL-1099).
    @Test(arguments: [403, 404]) func anAnswerWithoutACodeKeepsTheKey(status: Int) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: (status, "<html></html>"))
        await model.submit()
        #expect(model.failure == .unclear && model.hidden == nil)
        await model.submit()
        let keys = await world.keys()
        #expect(keys.count == 2 && keys[0] == keys[1])
        #expect(!world.directory.isClosed(general))
    }

    /// The client's own retries or the runtime must not send a second POST.
    @Test func onePressIsOneRequest() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let gate = await world.server.hold("/forward")
        let first = Task { await model.submit() }
        await gate.arrived.untilRaised()
        #expect(model.sending)
        await model.submit()
        model.pick(ops)
        #expect(model.target?.id == random)
        await gate.release.raise()
        await first.value
        #expect(await world.forwards().count == 1)
    }

    @Test(arguments: [timeoutStatus, 500, 408])
    func aLostAnswerSaysTheMessageMayHaveBeenForwarded(status: Int) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        model.note = "n"
        await world.server.answer(forwards: (status, ""))
        await model.submit()
        #expect(model.failure == .unclear)
        #expect(model.note == "n" && model.copy == nil)
    }

    @Test func noConnectionSaysSoOnlyWhileNoEarlierTryIsInDoubt() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(
            forwards: (offlineStatus, ""), (429, "{}"), (timeoutStatus, ""), (offlineStatus, ""), (429, "{}"))
        var told: [ForwardMessage.Failure?] = []
        for _ in 0..<5 {
            await model.submit()
            told.append(model.failure)
        }
        #expect(told == [.offline, .rateLimited, .unclear, .unclear, .unclear])
    }

    @Test(arguments: [
        ("message.send_forbidden", ForwardMessage.Failure.sendForbidden),
        ("message.forward_forbidden", .forwardForbidden), ("other", .failed),
    ])
    func aForbiddenAnswerKeepsTheSheetAndTheNote(code: String, failure: ForwardMessage.Failure) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        model.note = "keep me"
        await world.server.answer(forwards: refusal(403, code))
        await model.submit()
        #expect(model.failure == failure)
        #expect(model.note == "keep me" && model.copy == nil && model.hidden == nil)
        #expect(model.preview != nil)
    }

    @Test func aReusedKeyIsReplaced() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(409, "message.client_msg_id_reused"))
        await model.submit()
        await model.submit()
        let keys = await world.keys()
        #expect(model.failure == .failed)
        #expect(Set(keys).count == 2)
    }

    @Test func aMissingMessageShowsNothingOfItAndKeepsTheNote() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        model.note = "keep me"
        await world.server.answer(forwards: refusal(404, "message.not_found"))
        await model.submit()
        #expect(model.hidden == .messageUnavailable)
        #expect(model.preview == nil && !model.canSubmit)
        #expect(model.note == "keep me")
    }

    @Test func aChannelNotFoundWithAReadableSourceWasTheTarget() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let source = try #require(world.directory.feed(for: general, authorID: me))
        let target = try #require(world.directory.feed(for: random, authorID: me))
        await world.server.set(channels: [channel(general, "general")], of: "BE")
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await model.submit()
        #expect(model.failure == .targetGone)
        #expect(target.closings == 1 && source.closings == 0)
        #expect(model.preview == "original text")
        #expect(!model.targets.map(\.id).contains(random))
        #expect(!model.canSubmit)
    }

    @Test(arguments: [403, 404])
    func aChannelNotFoundFromTheSourceHidesEverything(status: Int) async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await world.server.answer(around: refusal(status, "channel.not_found"))
        await model.submit()
        #expect(model.hidden == .channelUnavailable)
        #expect(model.preview == nil && model.targets.isEmpty)
    }

    @Test func theSourcesTextStaysHiddenWhileNoReadHasSucceeded() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(
            forwards: refusal(404, "channel.not_found"), (201, message(id("77"), in: random, seq: 9)))
        await world.server.answer(around: (500, ""))
        await model.submit()
        #expect(model.hidden == .unconfirmed)
        #expect(model.preview == nil)
        #expect(model.canSubmit, "another try is offered")
        await model.submit()
        // The key may have been known: then the server did not look at the source.
        #expect(model.hidden == .unconfirmed && model.preview == nil && model.copy != nil)
    }

    @Test func aProbeThatFindsNoMessageSaysSo() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await world.server.answer(forwards: refusal(404, "channel.not_found"))
        await world.server.answer(around: refusal(404, "message.not_found"))
        await model.submit()
        #expect(model.hidden == .messageUnavailable)
    }

    @Test func theNoteIsCountedInUTF16() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        model.note = String(repeating: "😀", count: 2000)
        #expect(!model.noteTooLong && model.canSubmit)
        model.note += "a"
        #expect(model.noteTooLong && !model.canSubmit)
        await model.submit()
        #expect(await world.forwards().isEmpty)
    }

    @Test(arguments: Interruption.allCases)
    fileprivate func aLateAnswerChangesNothing(_ interruption: Interruption) async throws {
        for answer in [(201, message(id("77"), in: random, seq: 9)), refusal(403, "message.send_forbidden")] {
            let world = ForwardWorld()
            let model = try await world.sheet()
            await world.server.answer(forwards: answer)
            let gate = await world.server.hold("/forward")
            let press = Task { await model.submit() }
            await gate.arrived.untilRaised()
            await interruption.happen(world, model)
            await gate.release.raise()
            await press.value
            #expect(model.copy == nil && model.failure == nil)
            #expect(!model.openCopy(world.navigation))
            #expect(world.navigation.channelID == nil)
            if interruption != .sheetClosed { #expect(model.preview == nil && model.targets.isEmpty) }
        }
    }

    @Test func theSheetGivesUpAfterItsDeadline() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        let gate = await world.server.hold("/forward")
        let press = Task { await model.submit() }
        await gate.arrived.untilRaised()
        while world.clock.waiting == 0 { await Task.yield() }
        world.clock.advance(by: ForwardMessage.deadline)
        await press.value
        #expect(model.failure == .unclear && !model.sending && model.copy == nil)
        await gate.release.raise()
        await model.submit()
        let keys = await world.keys()
        #expect(keys.count == 2 && keys[0] == keys[1])
        #expect(model.copy != nil)
    }

    @Test func openGoesToTheCopy() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        world.navigation.forwarding = model
        await model.submit()
        #expect(model.openCopy(world.navigation))
        #expect(world.navigation.forwarding == nil)
        #expect(world.navigation.channelID == random)
        #expect(world.navigation.takeMessageTarget(for: random) == 9)
    }

    @Test func openSaysWhenTheCopysChannelIsGone() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await model.submit()
        world.directory.forget(channels: [random])
        #expect(!model.openCopy(world.navigation))
        #expect(world.navigation.channelID == nil)
    }

    @Test func openAfterAnotherWorkspaceGoesNowhere() async throws {
        let world = ForwardWorld()
        let model = try await world.sheet()
        await model.submit()
        await world.directory.load(workspace: "other")
        #expect(!model.openCopy(world.navigation))
        #expect(world.navigation.channelID == nil)
    }

    @Test func anotherWorkspaceTakesTheSheetAway() async throws {
        let world = ForwardWorld()
        world.navigation.forwarding = try await world.sheet()
        world.navigation.originalNotOpened(.failed)
        world.navigation.workspaceChanged()
        #expect(world.navigation.forwarding == nil && !world.navigation.showsOriginalOutcome)
    }
}

@MainActor
struct ForwardedMessageTests {
    private let quoted = ForwardedOriginal(
        messageID: origin, channelID: random, body: "The **first** text",
        createdAt: (try? ServerDateTranscoder().decode(date)) ?? .distantPast)

    private func copy(_ channelID: String = general, body: String = "", version: Int = 1) -> String {
        message(original, in: channelID, body: body, extra: forwardedJSON, version: version)
    }

    private func forwardedRow(_ world: ForwardWorld) async throws -> (MessageFeed, FeedMessage) {
        await world.server.set(messages: [copy()])
        let feed = try await world.feed()
        return (feed, try #require(feed.messages.first))
    }

    @Test func aPageCarriesTheCardAlsoWithoutANote() async throws {
        let world = ForwardWorld()
        let (_, row) = try await forwardedRow(world)
        #expect(row.forwarded == quoted)
        #expect(row.body.isEmpty && row.markdown.blocks.isEmpty)
        #expect(row.previewBody == "The **first** text")
    }

    @Test func everyLocalCopyKeepsItAndADeletedOneHasNone() async throws {
        let world = ForwardWorld()
        let (_, row) = try await forwardedRow(world)
        #expect(row.changing(body: "note", markdown: MessageMarkdown("note")).forwarded == quoted)
        #expect(row.replacingAttachments([]).forwarded == quoted)
        #expect(row.deleted(at: .now, byModerator: false).forwarded == nil)
        let tombstone = FeedMessage(
            id: "a", clientMsgId: "a", seq: 1, authorId: me, body: "", createdAt: .now, deletedAt: .now,
            forwarded: quoted)
        #expect(tombstone.forwarded == nil)
    }

    @Test func aMessageForwardedAgainShowsTheFirstOriginal() async throws {
        let world = ForwardWorld()
        await world.server.set(messages: [copy(body: "a note of the copy")])
        let feed = try await world.feed()
        let row = try #require(feed.messages.first)
        let model = try #require(ForwardMessage(directory: world.directory, feed: feed, message: row))
        #expect(model.preview == "The **first** text")
    }

    @Test func anEditEventKeepsTheCard() async throws {
        let world = ForwardWorld()
        let (feed, _) = try await forwardedRow(world)
        let event = try JSONDecoder().decode(RealtimeMessage.self, from: Data(copy(body: "edited", version: 2).utf8))
        let edited = try #require(event.feedMessage)
        feed.replace(edited)
        #expect(feed.messages.first?.body == "edited")
        #expect(feed.messages.first?.forwarded == quoted)
    }

    @Test(arguments: [#""forwarded":null"#, #""forwarded":{"body":1}"#, #""forwarded":"later""#])
    func anUnreadableSnapshotKeepsTheMessage(field: String) async throws {
        let wire = message(original, in: general, extra: field)
        let event = try JSONDecoder().decode(RealtimeMessage.self, from: Data(wire.utf8))
        #expect(event.feedMessage?.body == "original text")
        #expect(event.feedMessage?.forwarded == nil)
    }

    @Test func theAnswerOfAnEditKeepsTheCard() async throws {
        let world = ForwardWorld()
        let server = ScriptedTransport { _, _, _ in
            (200, message(original, in: general, body: "mine", extra: forwardedJSON, version: 2))
        }
        let other = MessageFeed(
            client: client(server, world.tokens), workspaceSlug: "team", channelID: general, authorID: me)
        #expect(try await other.update(original, body: "mine", version: 1).copy?.forwarded == quoted)
    }

    @Test func pinsSavedAndThreadRootsCarryIt() async throws {
        let inner = copy()
        let server = ScriptedTransport { path, _, _ in
            if path.hasSuffix("/pins") {
                return (
                    200,
                    #"{"pins":[{"channelId":"\#(general)","messageId":"\#(original)","pinnedById":"\#(me)","pinnedAt":"\#(date)","message":\#(inner)}]}"#)
            }
            if path.contains("/saved") {
                return (
                    200,
                    #"{"items":[{"savedAt":"\#(date)","channel":{"id":"\#(general)","name":"general","type":"PUBLIC","projectKey":"BE"},"message":\#(inner)}],"nextCursor":null}"#)
            }
            if path.contains("/replies") {
                return (200, #"{"root":\#(inner),"replies":[],"hasMore":false}"#)
            }
            return (404, "{}")
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let session: Client = client(server, tokens)
        let pins = ChannelPins(client: session, channelID: general)
        await pins.load()
        #expect(pins.pins?.first?.message.forwarded == quoted)

        let saved = SavedMessagesList(client: session, workspaceSlug: "team") {
            ChannelSavedMessages(client: session, channelID: $0)
        }
        await saved.load()
        #expect(saved.items?.first?.message.forwarded == quoted)

        let feed = MessageFeed(client: session, workspaceSlug: "team", channelID: general, authorID: me)
        feed.showThread(original, in: UUID())
        let thread = try #require(feed.threads[original])
        for _ in 0..<2000 where thread.root == nil { try await Task.sleep(for: .milliseconds(5)) }
        #expect(thread.root?.forwarded == quoted)
    }

    @Test func theOriginalOpensAtItsMessage() async throws {
        let world = ForwardWorld()
        _ = try await forwardedRow(world)
        await world.server.answer(around: page([message(origin, in: random, seq: 4)]))
        await world.directory.openOriginal(quoted, navigation: world.navigation)
        #expect(await world.transport.sent.last?.path == "/api/channels/\(random)/messages?aroundMessageId=\(origin)")
        #expect(world.navigation.channelID == random)
        #expect(world.navigation.takeMessageTarget(for: random) == 4)
        #expect(!world.navigation.showsOriginalOutcome)
    }

    /// A answers first, with the message or with a refusal: B was asked for last.
    @Test(arguments: [true, false])
    func theLastOriginalAskedForWins(firstOpens: Bool) async throws {
        let world = ForwardWorld()
        _ = try await forwardedRow(world)
        let other = ForwardedOriginal(messageID: id("93"), channelID: random, body: "B", createdAt: .now)
        await world.server.set(messages: [message(origin, in: random, seq: 4), message(id("93"), in: random, seq: 7)])
        if !firstOpens { await world.server.answer(around: refusal(404, "message.not_found")) }
        let gateA = await world.server.hold("aroundMessageId=\(origin)")
        let gateB = await world.server.hold("aroundMessageId=\(id("93"))")
        let first = Task { await world.directory.openOriginal(quoted, navigation: world.navigation) }
        await gateA.arrived.untilRaised()
        await world.server.answer(around: nil)
        let second = Task { await world.directory.openOriginal(other, navigation: world.navigation) }
        await gateB.arrived.untilRaised()
        await gateA.release.raise()
        await first.value
        #expect(world.navigation.channelID == nil && !world.navigation.showsOriginalOutcome)
        await gateB.release.raise()
        await second.value
        #expect(world.navigation.takeMessageTarget(for: random) == 7)
    }

    /// Another read let the reader in after this request went out: the open feed closes until the next one. Not when the
    /// feed is another one by now.
    @Test(arguments: [true, false])
    func anOldRefusalOfAnOriginal(replaced: Bool) async throws {
        let world = ForwardWorld()
        _ = try await forwardedRow(world)
        let asked = try #require(world.directory.feed(for: random, authorID: me))
        await world.server.answer(around: refusal(404, "channel.not_found"))
        let gate = await world.server.hold("aroundMessageId")
        let press = Task { await world.directory.openOriginal(quoted, navigation: world.navigation) }
        await gate.arrived.untilRaised()
        if replaced {
            world.directory.forget(channels: [random])
            await world.directory.reload()
        } else {
            await asked.loadLatest()
        }
        let open = try #require(world.directory.feed(for: random, authorID: me))
        #expect((open === asked) == !replaced)
        await gate.release.raise()
        await press.value
        if !replaced { #expect(open.accessRefused) }
        // No screen shows it: the lists that the refusal asks for lead to a read.
        #expect(
            await eventually {
                await MainActor.run { world.clock.advance(by: .seconds(1)) }
                return await !open.accessRefused
            })
        #expect(world.navigation.originalOutcome == .unavailable && world.navigation.showsOriginalOutcome)
    }

    @Test func theReasonStaysWhileTheAlertCloses() {
        let navigation = AppNavigation()
        navigation.originalNotOpened(.failed)
        navigation.showsOriginalOutcome = false
        #expect(navigation.originalOutcome == .failed)
    }

    @Test(arguments: [
        (403, "channel.forbidden", ChannelDirectory.OriginalOutcome.unavailable),
        (404, "channel.not_found", .unavailable), (404, "message.not_found", .unavailable),
        (403, "auth.email_not_verified", .unavailable),
        (500, "x", .failed), (offlineStatus, "x", .failed),
    ])
    func anOriginalThatCannotBeReadOpensNothing(
        status: Int, code: String, outcome: ChannelDirectory.OriginalOutcome
    ) async throws {
        let world = ForwardWorld()
        _ = try await forwardedRow(world)
        let source = try #require(world.directory.feed(for: random, authorID: me))
        await world.server.answer(around: refusal(status, code))
        await world.directory.openOriginal(quoted, navigation: world.navigation)
        #expect(world.navigation.showsOriginalOutcome && world.navigation.originalOutcome == outcome)
        #expect(world.navigation.channelID == nil)
        #expect(source.accessRefused == code.hasPrefix("channel."))
    }

    @Test func aPageWithoutTheMessageOpensNothing() async throws {
        let world = ForwardWorld()
        _ = try await forwardedRow(world)
        await world.server.answer(around: page([]))
        await world.directory.openOriginal(quoted, navigation: world.navigation)
        #expect(world.navigation.showsOriginalOutcome && world.navigation.originalOutcome == .unavailable)
        #expect(world.navigation.channelID == nil)
    }

    /// Beside the open channel the reader opened the notifications: those stay.
    @Test func aLateOriginalDoesNotCloseTheNotifications() async throws {
        for answer in [page([message(origin, in: random, seq: 4)]), refusal(404, "channel.not_found")] {
            let world = ForwardWorld()
            _ = try await forwardedRow(world)
            await world.server.answer(around: answer)
            let gate = await world.server.hold("aroundMessageId")
            let press = Task { await world.directory.openOriginal(quoted, navigation: world.navigation) }
            await gate.arrived.untilRaised()
            world.navigation.showsNotifications = true
            await gate.release.raise()
            await press.value
            #expect(world.navigation.showsNotifications && !world.navigation.showsOriginalOutcome)
            #expect(world.navigation.channelID == nil)
        }
    }

    @Test(arguments: [true, false])
    func aLateOriginalDoesNotPullTheReader(otherWorkspace: Bool) async throws {
        for answer in [page([message(origin, in: random, seq: 4)]), refusal(404, "channel.not_found")] {
            let world = ForwardWorld()
            _ = try await forwardedRow(world)
            await world.server.answer(around: answer)
            let gate = await world.server.hold("aroundMessageId")
            let press = Task { await world.directory.openOriginal(quoted, navigation: world.navigation) }
            await gate.arrived.untilRaised()
            if otherWorkspace {
                await world.directory.load(workspace: "other")
            } else {
                world.navigation.open(channel: ops)
            }
            await gate.release.raise()
            await press.value
            #expect(!world.navigation.showsOriginalOutcome)
            #expect(world.navigation.channelID == (otherWorkspace ? nil : ops))
        }
    }
}
