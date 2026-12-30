import Foundation
import Testing

@testable import AppCore

private let projects = #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true},{"id":"0190f5c4-0000-7000-8000-0000000000a2","name":"Mobile","key":"MOB","description":"","canCreateChannel":false}]"#
// The last one is of a type added after this version (UL-778): it is left out, the rest stays.
private let backendChannels = #"[{"id":"0190f5c4-0000-7000-8000-0000000000c1","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c2","name":"ops","description":"","type":"PRIVATE","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c3","name":"old","description":"","type":"PUBLIC","archivedAt":"2026-11-01T10:00:00.000Z","lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c4","name":"ideas","description":"","type":"FORUM","archivedAt":null,"lastReadSeq":"0","unreadCount":4,"mentionCount":0}]"#
private let directMessages = #"[{"channelId":"0190f5c4-0000-7000-8000-0000000000d1","peer":{"userId":"00000000-0000-4000-8000-000000000002","name":"Grace","active":true},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
private let groups = #"[{"channelId":"0190f5c4-0000-7000-8000-0000000000e1","participants":[{"userId":"00000000-0000-4000-8000-000000000002","name":"Grace","active":true},{"userId":"00000000-0000-4000-8000-000000000003","name":"Linus","active":false}],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#

private let general = "0190f5c4-0000-7000-8000-0000000000c1"

private let archived = "0190f5c4-0000-7000-8000-0000000000c3"

/// The channel list of project BE as the test sets it; nil fails the request.
private actor ChannelListAnswer {
    private(set) var json: String?
    init(_ json: String) { self.json = json }
    func set(_ json: String?) { self.json = json }
}

private func channelJSON(_ name: String, archived isArchived: Bool) -> String {
    let archivedAt = isArchived ? #""2026-11-01T10:00:00.000Z""# : "null"
    return #"[{"id":"\#(archived)","name":"\#(name)","description":"","type":"PUBLIC","archivedAt":\#(archivedAt),"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
}

private func listServer(_ list: ChannelListAnswer) -> ScriptedTransport {
    let base = workspaceServer()
    return ScriptedTransport { path, authorization, body in
        guard path == "/api/workspaces/team/projects/BE/channels" else {
            return await base.answer(path, authorization, body)
        }
        guard let json = await list.json else { return (500, #"{"statusCode":500,"message":"Down"}"#) }
        return (200, json)
    }
}

/// One project channel whose counts the test decides per request (1, 2, ...).
private func countingServer(
    _ id: String, _ unread: @escaping @Sendable (_ request: Int) async -> Int
) -> ScriptedTransport {
    let base = workspaceServer()
    let requests = Flag()
    return ScriptedTransport { path, authorization, body in
        guard path == "/api/workspaces/team/projects/BE/channels" else {
            return await base.answer(path, authorization, body)
        }
        let count = await unread(await requests.raise())
        return (200, #"[{"id":"\#(id)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":\#(count),"mentionCount":0}]"#)
    }
}

private func signedIn() -> InMemoryTokenStore {
    InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
}

private func workspaceServer(slug: String = "team") -> ScriptedTransport {
    ScriptedTransport { path, _, _ in
        switch path {
        case "/api/workspaces/\(slug)/projects": return (200, projects)
        case "/api/workspaces/\(slug)/projects/BE/channels": return (200, backendChannels)
        case "/api/workspaces/\(slug)/projects/MOB/channels": return (200, "[]")
        case "/api/workspaces/\(slug)/direct-messages": return (200, directMessages)
        case "/api/workspaces/\(slug)/group-conversations": return (200, groups)
        default: return (404, #"{"statusCode":404,"code":"workspace.not_found","message":"Not found"}"#)
        }
    }
}

@MainActor
struct ChannelDirectoryTests {
    @Test func listsChannelsByProjectThenConversations() async {
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")

        #expect(directory.workspaceSlug == "team")
        #expect(directory.loadFailure == nil)
        #expect(directory.projects.map(\.key) == ["BE", "MOB"])
        #expect(
            directory.projects[0].channels == [
                ChannelSummary(id: "0190f5c4-0000-7000-8000-0000000000c1", name: "general", access: .public, unreadCount: 0, mentionCount: 0),
                ChannelSummary(id: "0190f5c4-0000-7000-8000-0000000000c2", name: "ops", access: .private, unreadCount: 0, mentionCount: 0),
            ])
        #expect(directory.projects[1].channels.isEmpty)
        #expect(
            directory.conversations == [
                Conversation(id: "0190f5c4-0000-7000-8000-0000000000d1", people: ["Grace"], isGroup: false, active: true, unreadCount: 0, mentionCount: 0),
                Conversation(id: "0190f5c4-0000-7000-8000-0000000000e1", people: ["Grace", "Linus"], isGroup: true, active: true, unreadCount: 0, mentionCount: 0),
            ])
        #expect(directory.title(for: "0190f5c4-0000-7000-8000-0000000000c2") == "ops")
        #expect(directory.title(for: "0190f5c4-0000-7000-8000-0000000000e1") == "Grace, Linus")
        #expect(directory.title(for: "unknown") == nil)
        #expect(directory.totalUnreadCount == 0)
    }

    @Test func anArchivedChannelKeepsItsUnreadStateForTheOpenFeed() async {
        let transport = ScriptedTransport { path, _, _ in
            switch path {
            case "/api/workspaces/team/projects":
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
            case "/api/workspaces/team/projects/BE/channels":
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000c3","name":"old","description":"","type":"PUBLIC","archivedAt":"2026-11-01T10:00:00.000Z","lastReadSeq":"5","unreadCount":2,"mentionCount":1}]"#)
            case "/api/workspaces/team/direct-messages", "/api/workspaces/team/group-conversations":
                return (200, "[]")
            default:
                return (404, #"{"statusCode":404,"message":"Not found"}"#)
            }
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let archivedID = "0190f5c4-0000-7000-8000-0000000000c3"

        #expect(directory.isArchived(archivedID))
        #expect(directory.projects.allSatisfy { $0.channels.isEmpty })
        #expect(directory.unread(for: archivedID) == ChannelUnread(lastReadSeq: 5, unreadCount: 2, mentionCount: 1))
        #expect(directory.feed(for: archivedID, authorID: "00000000-0000-4000-8000-000000000001")?.unreadState == ChannelUnread(lastReadSeq: 5, unreadCount: 2, mentionCount: 1))
    }

    @Test func anArchivedChannelIsNamedAndMarked() async {
        let transport = workspaceServer()
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let requests = await transport.sent.count

        #expect(directory.title(for: archived) == "old")
        #expect(directory.title(for: archived.uppercased()) == "old")
        #expect(directory.isArchived(archived))
        #expect(directory.title(for: general) == "general")
        #expect(!directory.isArchived(general))
        #expect(await transport.sent.count == requests)
    }

    @Test func theTitleFollowsAChannelArchivedWhileOpenAndBack() async {
        let list = ChannelListAnswer(channelJSON("old", archived: false))
        let directory = ChannelDirectory(client: client(listServer(list), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        #expect(directory.title(for: archived) == "old")
        #expect(!directory.isArchived(archived))

        await list.set(channelJSON("old", archived: true))
        await directory.load(workspace: "team")
        #expect(directory.title(for: archived) == "old")
        #expect(directory.isArchived(archived))

        // Offline the last known name and mark stay.
        await list.set(nil)
        #expect(await directory.load(workspace: "team") == false)
        #expect(directory.title(for: archived) == "old")
        #expect(directory.isArchived(archived))

        await list.set(channelJSON("renamed", archived: false))
        await directory.load(workspace: "team")
        #expect(directory.title(for: archived) == "renamed")
        #expect(!directory.isArchived(archived))
    }

    @Test(arguments: [false, true])
    func aRemovedChannelLosesItsTitleBeforeAnyReload(isArchived: Bool) async {
        let list = ChannelListAnswer(channelJSON("old", archived: isArchived))
        let directory = ChannelDirectory(client: client(listServer(list), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        #expect(directory.title(for: archived) == "old")

        directory.forget(channels: [archived.uppercased()])
        #expect(directory.title(for: archived) == nil)
        // The reload after the event fails: the name does not come back.
        await list.set(nil)
        await directory.load(workspace: "team")
        #expect(directory.title(for: archived) == nil)
    }

    @Test func aChannelMissingFromTheListLosesItsArchivedTitle() async {
        let list = ChannelListAnswer(channelJSON("old", archived: true))
        let directory = ChannelDirectory(client: client(listServer(list), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        #expect(directory.title(for: archived) == "old")

        await list.set("[]")
        await directory.load(workspace: "team")
        #expect(directory.title(for: archived) == nil)
        #expect(!directory.isArchived(archived))
    }

    @Test func anArchivedChannelSendsNothingAndKeepsTheDraft() async throws {
        let list = ChannelListAnswer(channelJSON("old", archived: false))
        let transport = listServer(list)
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: archived, authorID: "00000000-0000-4000-8000-000000000001"))
        feed.draft = "hello @Grace"
        feed.recordMentionPick(label: "Grace", userId: "00000000-0000-4000-8000-000000000002")
        let picks = feed.mentionPicks
        #expect(directory.composerBlock(for: feed) == nil)

        // Archived while open.
        await list.set(channelJSON("old", archived: true))
        await directory.load(workspace: "team")
        #expect(directory.composerBlock(for: feed) == .archived)
        #expect(directory.sendDraft(of: feed) == .refused)
        #expect(directory.sendDraft(of: feed, evenIfNotStored: feed.reviewedDraft) == .refused)
        #expect(feed.timeline.isEmpty)
        #expect(feed.draft == "hello @Grace")
        #expect(feed.mentionPicks == picks)

        // And back: the same feed, with the same draft, sends.
        await list.set(channelJSON("old", archived: false))
        await directory.load(workspace: "team")
        #expect(directory.feed(for: archived, authorID: "00000000-0000-4000-8000-000000000001") === feed)
        #expect(directory.composerBlock(for: feed) == nil)
        #expect(feed.draft == "hello @Grace")
        guard case .queued = directory.sendDraft(of: feed) else {
            Issue.record("the draft was not sent")
            return
        }
        #expect(feed.timeline.count == 1)
    }

    @Test func aFailedMessageOfAnArchivedChannelKeepsRetryAndDiscard() async throws {
        let list = ChannelListAnswer(channelJSON("old", archived: false))
        let base = listServer(list)
        let transport = ScriptedTransport { path, authorization, body in
            if path.hasSuffix("/messages") { return (403, #"{"code":"message.send_forbidden"}"#) }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: archived, authorID: "00000000-0000-4000-8000-000000000001"))
        let id = try #require(feed.enqueue("hello"))
        await feed.deliver(id)
        #expect(feed.outbox.map(\.delivery) == [.failed])

        await list.set(channelJSON("old", archived: true))
        await directory.load(workspace: "team")
        #expect(directory.composerBlock(for: feed) == .archived)
        // `canRetry` of the row.
        #expect(feed.canSend)
        #expect(feed.prepareRetry(id))
        await feed.deliver(id)
        #expect(feed.outbox.map(\.delivery) == [.failed])
        #expect(feed.discard(id))
        #expect(feed.outbox.isEmpty)
    }

    @Test func aLostChannelIsUnavailableEvenIfItWasArchived() async throws {
        let list = ChannelListAnswer(channelJSON("old", archived: true))
        let directory = ChannelDirectory(client: client(listServer(list), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: archived, authorID: "00000000-0000-4000-8000-000000000001"))
        #expect(directory.composerBlock(for: feed) == .archived)

        await list.set("[]")
        await directory.load(workspace: "team")
        #expect(directory.composerBlock(for: feed) == .unavailable)
    }

    @Test func liveUnreadCountersMoveForwardAndNeverBack() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        directory.applyRead(channelID: channelID, lastReadSeq: 10, unreadCount: 0)

        // A foreign message adds exactly one. A repeated event for the same position does not.
        directory.applyMessage(channelID: channelID, seq: 16, own: false)
        #expect(directory.unread(for: channelID)?.unreadCount == 1)
        directory.applyMessage(channelID: channelID, seq: 16, own: false)
        #expect(directory.unread(for: channelID)?.unreadCount == 1)
        directory.applyMessage(channelID: channelID, seq: 17, own: false)
        #expect(directory.unread(for: channelID)?.unreadCount == 2)
        #expect(directory.projects[0].channels[0].unreadCount == 2)
        #expect(directory.totalUnreadCount == 2)

        // The server's count at 14 wins, floored only by foreign positions that arrived after its
        // snapshot. An older mark or event never moves the pointer back.
        directory.applyRead(channelID: channelID, lastReadSeq: 14, unreadCount: 0)
        #expect(directory.unread(for: channelID)?.lastReadSeq == 14)
        #expect(directory.unread(for: channelID)?.unreadCount == 2)
        directory.applyRead(channelID: channelID, lastReadSeq: 12, unreadCount: 0)
        #expect(directory.unread(for: channelID)?.lastReadSeq == 14)
        #expect(directory.unread(for: channelID)?.unreadCount == 2)

        // Own 15 is adjacent to the pointer: the empty interval is foreign-free, so the pointer
        // may move. It does not clear either foreign unread message.
        #expect(directory.applyMessage(channelID: channelID, seq: 15, own: true) == .moved)
        #expect(directory.unread(for: channelID)?.lastReadSeq == 15)
        #expect(directory.unread(for: channelID)?.unreadCount == 2)
    }

    @Test func anOwnMessageIsBlockedByAKnownForeignOneBetween() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        directory.applyRead(channelID: channelID, lastReadSeq: 10, unreadCount: 0)
        directory.applyMessage(channelID: channelID, seq: 11, own: false)

        // The server cannot have moved the sender's pointer to 12 in the send transaction: a
        // foreign message lies in between. Locally that fact is known, so 12 is blocked and the
        // foreign unread stays counted.
        #expect(directory.applyMessage(channelID: channelID, seq: 12, own: true) == .blocked)
        #expect(directory.unread(for: channelID)?.lastReadSeq == 10)
        #expect(directory.unread(for: channelID)?.unreadCount == 1)
    }

    @Test func anOwnMessageAcrossUnknownPositionsIsUncertainNotAGuess() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        directory.applyRead(channelID: channelID, lastReadSeq: 10, unreadCount: 0)

        // Position 11 is not known. Since seq is gapless it may be foreign, so own 12 cannot move
        // the pointer locally; the realtime store reloads the server state for this effect.
        #expect(directory.applyMessage(channelID: channelID, seq: 12, own: true) == .uncertain)
        #expect(directory.unread(for: channelID)?.lastReadSeq == 10)

        // When own 11 arrives later, the consecutive own chain proves 11 and 12 together.
        #expect(directory.applyMessage(channelID: channelID, seq: 11, own: true) == .moved)
        #expect(directory.unread(for: channelID)?.lastReadSeq == 12)
    }

    @Test func aMentionAndItsMessageAreOneUnreadPositionInEitherEventOrder() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        directory.applyRead(channelID: channelID, lastReadSeq: 10, unreadCount: 0)

        directory.applyMention(channelID: channelID, seq: 12)
        #expect(directory.unread(for: channelID) == ChannelUnread(lastReadSeq: 10, unreadCount: 1, mentionCount: 1))
        directory.applyMessage(channelID: channelID, seq: 12, own: false)
        #expect(directory.unread(for: channelID) == ChannelUnread(lastReadSeq: 10, unreadCount: 1, mentionCount: 1))
        directory.applyMention(channelID: channelID, seq: 12)
        #expect(directory.unread(for: channelID) == ChannelUnread(lastReadSeq: 10, unreadCount: 1, mentionCount: 1))

        directory.applyMessage(channelID: channelID, seq: 13, own: false)
        directory.applyMention(channelID: channelID, seq: 13)
        #expect(directory.unread(for: channelID) == ChannelUnread(lastReadSeq: 10, unreadCount: 2, mentionCount: 2))
    }

    @Test func aReloadPublishesTheMergedCountsNotTheStaleSnapshot() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let asked = Flag()
        let release = Flag()
        // The second answer was read before message 5 and arrives after it; later ones count it.
        let transport = countingServer(channelID) { request in
            if request == 2 {
                await asked.raise()
                await release.untilRaised()
            }
            return request > 2 ? 1 : 0
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let loading = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await asked.raised > 0 })
        directory.applyMessage(channelID: channelID, seq: 5, own: false)
        #expect(directory.projects[0].channels[0].unreadCount == 1)

        // The rows must keep the merged count, not fall back to the snapshot's.
        await release.raise()
        await loading.value
        #expect(directory.loadFailure == nil)
        #expect(directory.projects[0].channels[0].unreadCount == 1)
        #expect(directory.totalUnreadCount == 1)
    }

    /// A reload the directory wants waits for the one somebody asked for, whose answer settles it.
    @Test func aSettlingReloadDoesNotOvertakeARefresh() async {
        let clock = ManualClock()
        let asked = Flag()
        let release = Flag()
        let transport = countingServer(general) { request in
            await asked.raise()
            if request == 2 { await release.untilRaised() }
            return request == 1 ? 0 : 3
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: clock)
        await directory.load(workspace: "team")
        directory.applyMessage(channelID: general, seq: 5, own: false)
        #expect(await eventually { clock.waiting == 1 })
        let refresh = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await asked.raised == 2 })
        clock.advance(by: .seconds(2))
        // An own message across unknown positions wants one at once, and waits all the same.
        directory.applyMessage(channelID: general, seq: 7, own: true)
        await quiet()
        #expect(await asked.raised == 2)

        await release.raise()
        await refresh.value
        #expect(directory.unread(for: general)?.unreadCount == 3)
        // The own message came after the refresh had asked: one more list, and only one.
        #expect(await eventually { await asked.raised == 3 })
        clock.advance(by: .seconds(120))
        await quiet()
        #expect(await asked.raised == 3)
    }

    @Test func aRefreshAfterTheDoubtMakesTheSettlingReloadNeedless() async {
        let clock = ManualClock()
        let asked = Flag()
        let transport = countingServer(general) { request in
            await asked.raise()
            return request == 1 ? 0 : 1
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: clock)
        await directory.load(workspace: "team")
        directory.applyMessage(channelID: general, seq: 5, own: false)
        await directory.load(workspace: "team")
        clock.advance(by: .seconds(120))
        await quiet()
        #expect(await asked.raised == 2)
    }

    /// The next session's first load fails: what the last one wanted must not run in its place.
    @Test func aWantedReloadEndsWithTheSession() async {
        let clock = ManualClock()
        let asked = Flag()
        let broken = Flag()
        let base = countingServer(general) { _ in 0 }
        let transport = ScriptedTransport { path, authorization, body in
            guard path == "/api/workspaces/team/projects" else { return await base.answer(path, authorization, body) }
            await asked.raise()
            if await broken.raised > 0 { return (500, #"{"statusCode":500,"message":"Broken"}"#) }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: clock)
        await directory.load(workspace: "team")
        directory.applyMessage(channelID: general, seq: 5, own: false)
        #expect(await eventually { clock.waiting == 1 })
        directory.reset()
        #expect(await eventually { clock.waiting == 0 })
        await broken.raise()
        await directory.load(workspace: "team")
        #expect(directory.loadFailure != nil)
        let before = await asked.raised
        clock.advance(by: .seconds(120))
        await quiet()
        #expect(await asked.raised == before)
    }

    /// 1 and 3 are in the first list's count already, 2 is the reader's own and unknown here. The
    /// event for 3 comes while that list is on its way.
    @Test func aCountAListLeavesInDoubtIsSettledByOneMore() async {
        let clock = ManualClock()
        let asked = Flag()
        let release = Flag()
        let transport = countingServer(general) { request in
            await asked.raise()
            if request == 1 { await release.untilRaised() }
            return 2
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: clock)
        let loading = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await asked.raised == 1 })
        directory.applyMessage(channelID: general, seq: 3, own: false)
        await release.raise()
        await loading.value
        #expect(directory.unread(for: general)?.unreadCount == 3)

        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(2))
        #expect(await eventually { await directory.unread(for: general)?.unreadCount == 2 })
        clock.advance(by: .seconds(120))
        await quiet()
        #expect(await asked.raised == 2)
    }

    @Test func aReadWithoutCountsIsSettledByAList() async {
        let clock = ManualClock()
        let asked = Flag()
        let base = workspaceServer()
        let transport = ScriptedTransport { path, authorization, body in
            guard path == "/api/workspaces/team/projects/BE/channels" else {
                return await base.answer(path, authorization, body)
            }
            await asked.raise()
            let read = await asked.raised > 1
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000c1","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"\#(read ? 10 : 9)","unreadCount":\#(read ? 0 : 1),"mentionCount":0}]"#)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: clock)
        await directory.load(workspace: "team")
        directory.applyRead(channelID: general, lastReadSeq: 10)
        #expect(directory.unread(for: general) == ChannelUnread(lastReadSeq: 10, unreadCount: 1))
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(2))
        #expect(await eventually { await directory.unread(for: general)?.unreadCount == 0 })
    }

    /// An older api's `read:updated` brings no count, so the ten messages it covered stay in the
    /// local one: 19 + 10 is far past the end. 20 was posted after the press.
    @Test(arguments: [false, true]) func markAllReadDoesNotTrustACountThatIsTooHigh(feedFirst: Bool) async {
        let base = workspaceServer()
        let marks = Flag()
        let transport = ScriptedTransport { path, authorization, body in
            if path == "/api/workspaces/team/projects/BE/channels" {
                return (200, #"[{"id":"\#(general)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"9","unreadCount":10,"mentionCount":0}]"#)
            }
            if path.hasPrefix("/api/channels/\(general)/messages") {
                let seq = path.contains("limit=1") && !path.contains("around") ? 20 : 5
                return (200, #"{"messages":[{"id":"0190f5c4-0000-7000-9000-\#(String(format: "%012d", seq))","seq":"\#(seq)","channelId":"\#(general)","authorId":"someone","clientMsgId":"key-\#(seq)","body":"hello","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}],"hasMore":true,"hasMoreAfter":true}"#)
            }
            if path == "/api/channels/\(general)/read" {
                await marks.raise()
                return (200, #"{"channelId":"\#(general)","lastReadSeq":"20","unreadCount":0,"mentionCount":0}"#)
            }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        if feedFirst { _ = directory.feed(for: general, authorID: "me") }
        directory.applyRead(channelID: general, lastReadSeq: 19)
        #expect(directory.unread(for: general) == ChannelUnread(lastReadSeq: 19, unreadCount: 10))
        let feed = directory.feed(for: general, authorID: "me")!
        #expect(await feed.jumpTo(seq: 5))
        #expect(await feed.markAllRead().value == .partly)
        #expect(await marks.raised == 0)
    }

    /// 205 is known from its event alone, before or after the feed was made; 206 came after the press.
    @Test(arguments: [false, true]) func markAllReadKnowsWhatTheDirectoryHeard(feedFirst: Bool) async {
        let base = workspaceServer()
        let messages = "/api/channels/\(general)/messages"
        let transport = ScriptedTransport { path, authorization, body in
            if path.hasPrefix(messages) {
                let rows = (path.contains("limit=1") && !path.contains("around") ? 206...206 : 17...66).map {
                    #"{"id":"0190f5c4-0000-7000-9000-\#(String(format: "%012d", $0))","seq":"\#($0)","channelId":"\#(general)","authorId":"someone","clientMsgId":"key-\#($0)","body":"hello","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
                }
                return (200, #"{"messages":[\#(rows.joined(separator: ","))],"hasMore":true,"hasMoreAfter":true}"#)
            }
            if path == "/api/channels/\(general)/read" {
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                return (200, #"{"channelId":"\#(general)","lastReadSeq":"\#(seq)","unreadCount":0,"mentionCount":0}"#)
            }
            // The names, which are asked for beside the page.
            if path.hasSuffix("/members") { return (503, "") }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        if feedFirst { _ = directory.feed(for: general, authorID: "me") }
        directory.applyMessage(channelID: general, seq: 205, own: false)
        let feed = directory.feed(for: general, authorID: "me")!
        #expect(await feed.jumpTo(seq: 41))
        #expect(await feed.markAllRead().value == .all)
        #expect(feed.lastReadSeq == 205)
    }

    private nonisolated static let row = #"{"id":"\#(general)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"#

    /// One channel read up to 9; a mark's answer waits for [release] and then says [left] are unread.
    private func markServer(listed: Int, left: Int, asked: Flag, release: Flag) -> ScriptedTransport {
        let base = workspaceServer()
        return ScriptedTransport { path, authorization, body in
            if path == "/api/workspaces/team/projects/BE/channels" {
                return (200, "[" + Self.row + #""lastReadSeq":"9","unreadCount":\#(listed),"mentionCount":0}]"#)
            }
            if path.hasPrefix("/api/channels/\(general)/messages") {
                return (200, #"{"messages":[{"id":"0190f5c4-0000-7000-9000-000000000012","seq":"12","channelId":"\#(general)","authorId":"someone","clientMsgId":"key-12","body":"hello","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}],"hasMore":true}"#)
            }
            if path == "/api/channels/\(general)/read" {
                await asked.raise()
                await release.untilRaised()
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                return (200, #"{"channelId":"\#(general)","lastReadSeq":"\#(seq)","unreadCount":\#(left),"mentionCount":0}"#)
            }
            return await base.answer(path, authorization, body)
        }
    }

    enum BeforeTheAnswer: CaseIterable {
        /// Only the `read:updated` without counts.
        case nothing
        /// The list had no unread messages, the events brought them: the estimate is zero.
        case estimateIsZero
        /// 13 arrives live after it.
        case arrival
        /// A list at the new pointer answers after it, with 13 and 14.
        case newerCounts
    }

    /// An older api's `read:updated` overtakes the answer to the mark that caused it (UL-805).
    @Test(arguments: BeforeTheAnswer.allCases, [0, 1])
    func thePressSaysWhatTheServerAnswered(before: BeforeTheAnswer, left: Int) async {
        let (asked, release) = (Flag(), Flag())
        let transport = markServer(
            listed: before == .estimateIsZero ? 0 : 3, left: left, asked: asked, release: release)
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        if before == .estimateIsZero {
            for seq in Int64(10)...12 { directory.applyMessage(channelID: general, seq: seq, own: false) }
        }
        let feed = directory.feed(for: general, authorID: "me")!
        let marking = feed.markAllRead()
        #expect(await eventually { await asked.raised == 1 })
        directory.applyRead(channelID: general, lastReadSeq: 12)
        #expect(feed.unreadState == ChannelUnread(lastReadSeq: 12, unreadCount: before == .estimateIsZero ? 0 : 3))
        var expected = left
        switch before {
        case .nothing, .estimateIsZero: break
        case .arrival:
            // With one left the answer may have counted it: 13 is all there can be.
            directory.applyMessage(channelID: general, seq: 13, own: false)
            expected = 1
        case .newerCounts:
            directory.applyRead(channelID: general, lastReadSeq: 12, unreadCount: 2, mentionCount: 0)
            expected = 2
        }
        await release.raise()
        #expect(await marking.value == (expected == 0 ? .all : .partly))
        #expect(directory.unread(for: general) == ChannelUnread(lastReadSeq: 12, unreadCount: expected))
        #expect(feed.unreadState == directory.unread(for: general))
    }

    /// 13 came before the mark was sent, so its answer has counted it: with 12 unknown, only the moment
    /// of the request says so.
    @Test func applyReadPassesRequestedAt() async {
        for seen in [true, false] {
            let release = Flag()
            await release.raise()
            let transport = markServer(listed: 1, left: 1, asked: Flag(), release: release)
            let clock = ManualClock()
            let directory = ChannelDirectory(client: client(transport, signedIn()), clock: clock)
            await directory.load(workspace: "team")
            directory.applyMessage(channelID: general, seq: 13, own: false)
            #expect(directory.unread(for: general)?.unreadCount == 2)
            directory.applyRead(
                channelID: general, lastReadSeq: 10, unreadCount: 1, mentionCount: 0, requestedAt: seen ? 1 : 0)
            #expect(directory.unread(for: general) == ChannelUnread(lastReadSeq: 10, unreadCount: seen ? 1 : 2))
        }
    }

    /// 13 is handled after the press and before its work starts (UL-805).
    @Test func markAllReadStopsAtWhatWasThereAtThePressItself() async {
        let release = Flag()
        await release.raise()
        let transport = markServer(listed: 3, left: 1, asked: Flag(), release: release)
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: general, authorID: "me")!
        #expect(await feed.loadLatest())
        let marking = feed.markAllRead()
        directory.applyMessage(channelID: general, seq: 13, own: false)
        #expect(await marking.value == .partly)
        #expect(feed.unreadState == ChannelUnread(lastReadSeq: 12, unreadCount: 1))
        let marks = await transport.sent.filter { $0.path.hasSuffix("/read") }.map(\.body)
        #expect(marks == [#"{"seq":"12"}"#])
    }

    enum ScopeEnd: CaseIterable { case otherWorkspace, backAgain, newSession }

    /// The old load ends after lists of another workspace or session were applied, with an answer or
    /// with a failure (UL-805).
    @Test(arguments: ScopeEnd.allCases, [200, 503])
    func aLoadDoesNotReportTheSuccessOfAnotherScope(end: ScopeEnd, status: Int) async {
        let (asked, release) = (Flag(), Flag())
        let (team, side) = (workspaceServer(), workspaceServer(slug: "side"))
        let transport = ScriptedTransport { path, authorization, body in
            if path.hasPrefix("/api/workspaces/side/") { return await side.answer(path, authorization, body) }
            if path == "/api/workspaces/team/projects", await asked.raise() == 1 {
                await release.untilRaised()
                if status != 200 { return (status, #"{"statusCode":503,"message":"Unavailable"}"#) }
            }
            return await team.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        let old = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await asked.raised == 1 })
        switch end {
        case .otherWorkspace: #expect(await directory.load(workspace: "side"))
        case .backAgain:
            #expect(await directory.load(workspace: "side"))
            #expect(await directory.load(workspace: "team"))
        case .newSession:
            directory.reset()
            #expect(await directory.load(workspace: "team"))
        }
        await release.raise()
        #expect(await old.value == false)
        #expect(directory.loadFailure == nil)
    }

    /// Everything the list names stays; a channel it no longer names loses its feed.
    @Test func aListRetiresTheFeedsOfLostChannelsButKeepsArchivedOnes() async {
        let (kept, lost) = (general, "0190f5c4-0000-7000-8000-0000000000c2")
        let later = Flag()
        let base = workspaceServer()
        let transport = ScriptedTransport { path, authorization, body in
            guard path == "/api/workspaces/team/projects/BE/channels" else {
                return await base.answer(path, authorization, body)
            }
            let gone = await later.raised > 0
            let first = #"{"id":"\#(kept)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(gone ? #""2026-11-01T10:00:00.000Z""# : "null"),"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
            let second = #"{"id":"\#(lost)","name":"ops","description":"","type":"PRIVATE","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
            return (200, gone ? "[\(first)]" : "[\(first),\(second)]")
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let archived = directory.feed(for: kept, authorID: "me")
        let dropped = directory.feed(for: lost, authorID: "me")
        await later.raise()
        await directory.load(workspace: "team")
        #expect(directory.openFeed(lost) == nil)
        #expect(directory.openFeed(kept) === archived)
        await #expect(throws: CancellationError.self) { try await dropped?.postReadMark(1) }
    }

    @Test func aReloadAheadOfThePointerKeepsTheLiveUnreadTail() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        // The server's answer changes between loads: first the channel is fully read at 10,
        // then another device reads 11 — while a live message at 12 lands between the two.
        let read11 = Flag()
        let asked = Flag()
        let release = Flag()
        let base = workspaceServer()
        let transport = ScriptedTransport { path, authorization, body in
            if path == "/api/workspaces/team/projects/BE/channels", await read11.raised > 0 {
                // Read before message 12; an answer asked for after it counts it.
                let count = await release.raised > 0 ? 1 : 0
                await asked.raise()
                await release.untilRaised()
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000c1","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"11","unreadCount":\#(count),"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c2","name":"ops","description":"","type":"PRIVATE","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c3","name":"old","description":"","type":"PUBLIC","archivedAt":"2026-11-01T10:00:00.000Z","lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
            }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        directory.applyRead(channelID: channelID, lastReadSeq: 10, unreadCount: 0)

        // The live tail: foreign 12 arrives while the answer, read before it, is on its way.
        await read11.raise()
        let loading = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await asked.raised > 0 })
        directory.applyMessage(channelID: channelID, seq: 12, own: false)
        #expect(directory.unread(for: channelID)?.unreadCount == 1)
        await release.raise()
        await loading.value
        // The loaded pointer is ahead (11) but the live endpoint (12) survives the merge:
        // exactly one message — 12 — is unread.
        #expect(directory.unread(for: channelID)?.lastReadSeq == 11)
        #expect(directory.unread(for: channelID)?.unreadCount == 1)
        #expect(directory.projects[0].channels[0].unreadCount == 1)
    }


    @Test func mentionsRaiseAboveTheReadPointerAndAServerReloadLowersThem() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        // After the flag the server has the pointer at 11 and message 12 unread, but its mention
        // was edited away: no unread mention is left.
        let edited = Flag()
        let base = workspaceServer()
        let transport = ScriptedTransport { path, authorization, body in
            if path == "/api/workspaces/team/projects/BE/channels", await edited.raised > 0 {
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000c1","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"11","unreadCount":1,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c2","name":"ops","description":"","type":"PRIVATE","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
            }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        directory.applyMessage(channelID: channelID, seq: 11, own: false)

        directory.applyMention(channelID: channelID, seq: 11)
        #expect(directory.unread(for: channelID)?.mentionCount == 1)
        #expect(directory.projects[0].channels[0].mentionCount == 1)

        // Already read, or older than the first unread message: no badge movement.
        directory.applyRead(channelID: channelID, lastReadSeq: 10, unreadCount: 1, mentionCount: 1)
        directory.applyMention(channelID: channelID, seq: 10)
        #expect(directory.unread(for: channelID)?.mentionCount == 1)

        // The read mark carries the server's remaining mention count and brings the badge down.
        directory.applyRead(channelID: channelID, lastReadSeq: 11, unreadCount: 0, mentionCount: 0)
        #expect(directory.unread(for: channelID)?.mentionCount == 0)

        // Without a read, the server list at the same pointer wins over the optimistic increment.
        directory.applyMessage(channelID: channelID, seq: 12, own: false)
        directory.applyMention(channelID: channelID, seq: 12)
        #expect(directory.unread(for: channelID)?.mentionCount == 1)
        await edited.raise()
        await directory.load(workspace: "team")
        #expect(directory.unread(for: channelID)?.mentionCount == 0)
        #expect(directory.projects[0].channels[0].mentionCount == 0)
        #expect(directory.unread(for: channelID)?.unreadCount == 1)
    }

    @Test func aListReadBeforeThisDevicesMarkKeepsTheLocalMentionCount() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        // The list answer predates the mark: pointer 0 with three mentions above it.
        let stale = Flag()
        let base = workspaceServer()
        let transport = ScriptedTransport { path, authorization, body in
            if path == "/api/workspaces/team/projects/BE/channels", await stale.raised > 0 {
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000c1","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":5,"mentionCount":3},{"id":"0190f5c4-0000-7000-8000-0000000000c2","name":"ops","description":"","type":"PRIVATE","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
            }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        directory.applyMessage(channelID: channelID, seq: 5, own: false)
        directory.applyRead(channelID: channelID, lastReadSeq: 5, unreadCount: 0, mentionCount: 0)

        await stale.raise()
        await directory.load(workspace: "team")
        // The local pointer is ahead, so the mentions the stale answer counted are already read.
        #expect(directory.unread(for: channelID)?.lastReadSeq == 5)
        #expect(directory.unread(for: channelID)?.mentionCount == 0)
        #expect(directory.projects[0].channels[0].mentionCount == 0)
    }


    @Test func conversationSuggestionsOfferOnlyActiveParticipants() async {
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let group = directory.feed(for: "0190f5c4-0000-7000-8000-0000000000e1", authorID: "me")
        #expect(group?.mentionCandidates.map(\.name) == ["Grace"])
        // Names for rendering history still include the deactivated participant.
        #expect(group?.names["00000000-0000-4000-8000-000000000003"] == "Linus")
    }

    @Test func anotherWorkspaceNeverShowsTheOldLists() async {
        let transport = workspaceServer()
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        #expect(!directory.isEmpty)

        // "side" answers 404 everywhere: the old lists must not stay under the new name.
        await directory.load(workspace: "side")
        #expect(directory.workspaceSlug == "side")
        #expect(directory.isEmpty)
        #expect(directory.loadFailure == .workspaceNotFound)
    }

    @Test func aFailedReloadKeepsWhatIsShown() async {
        let down = Flag()
        let server = workspaceServer()
        let transport = ScriptedTransport { path, authorization, body in
            if await down.raised > 0 { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
            return await server.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        await down.raise()
        await directory.load(workspace: "team")
        #expect(directory.loadFailure == .unavailable)
        #expect(directory.projects.map(\.key) == ["BE", "MOB"])
        #expect(directory.conversations.count == 2)
    }

    @Test func resetForgetsEverything() async {
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        directory.reset()
        #expect(directory.isEmpty)
        #expect(directory.workspaceSlug == nil)
    }
}

struct ServerDateTranscoderTests {
    @Test func readsTheApisDatesWithOrWithoutMilliseconds() throws {
        let transcoder = ServerDateTranscoder()
        let withMilliseconds = try transcoder.decode("2026-11-01T10:00:00.250Z")
        let whole = try transcoder.decode("2026-11-01T10:00:00Z")
        #expect(withMilliseconds.timeIntervalSince(whole) == 0.25)
        #expect(try transcoder.encode(whole) == "2026-11-01T10:00:00.000Z")
        #expect(throws: DecodingError.self) { try transcoder.decode("1 November 2026") }
    }
}

@MainActor
struct ChannelDirectoryRaceTests {
    @Test func aProjectGoneSinceTheListIsSkipped() async {
        let server = workspaceServer()
        let transport = ScriptedTransport { path, authorization, body in
            if path.hasSuffix("/projects/MOB/channels") {
                return (404, #"{"statusCode":404,"code":"project.not_found","message":"Not found"}"#)
            }
            return await server.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        #expect(directory.loadFailure == nil)
        #expect(directory.loadedSlug == "team")
        #expect(directory.projects.first?.channels.count == 2)
    }

    @Test func feedLookupUsesTheSameLowercasedKeyEverywhere() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        guard let feed = directory.feed(for: channelID.uppercased(), authorID: "u1") else {
            Issue.record("the feed must open by the case-insensitive channel id")
            return
        }
        #expect(feed.channelID == channelID)
        #expect(directory.openFeed(channelID.uppercased()) === feed)
        directory.forget(channels: [channelID.uppercased()])
        #expect(directory.openFeed(channelID) == nil)
        #expect(directory.unread(for: channelID) == nil)
    }

    @Test func droppedFeedsKeepTheirSavedQueueButWorkspaceEndRetiresIt() async {
        // A forgotten channel can regain access and its feed can be recreated, so its saved-write
        // queue survives the feed. Another workspace and a sign-out still retire it: a write still
        // queued then must never go out later under whoever is signed in next (UL-605, UL-770).
        let first = "0190f5c4-0000-7000-8000-0000000000c1"
        let second = "0190f5c4-0000-7000-8000-0000000000c2"
        let third = "0190f5c4-0000-7000-8000-0000000000c3"
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let forgotten = directory.feed(for: first, authorID: "u1")
        let kept = directory.feed(for: second, authorID: "u1")
        directory.forget(channels: [first])
        #expect(forgotten?.saved.retired == false)
        #expect(kept?.saved.retired == false)

        await directory.load(workspace: "other")
        #expect(kept?.saved.retired == true)

        let signedOut = directory.feed(for: third, authorID: "u1")
        directory.reset()
        #expect(signedOut?.saved.retired == true)
    }

    enum Ending: CaseIterable { case signOut, otherWorkspace, lostAccess }

    /// UL-769: the shared client would sign a late mark as whoever signs in next.
    @Test(arguments: Ending.allCases) func aDroppedFeedSendsNoMoreMarks(_ ending: Ending) async {
        let id = "0190f5c4-0000-7000-8000-0000000000c1"
        let transport = workspaceServer()
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: id, authorID: "u1")
        feed?.noteVisible(seq: 1)
        switch ending {
        case .signOut: directory.reset()
        case .otherWorkspace: await directory.load(workspace: "other")
        case .lostAccess: directory.forget(channels: [id])
        }
        // A view still holds the feed: its pause ends, the reader leaves, a mark is asked for.
        await feed?.completeMarkWait(1)
        feed?.endVisit()
        await #expect(throws: (any Error).self) { try await feed?.postReadMark(1) }
        try? await Task.sleep(for: .milliseconds(40))
        #expect(await transport.count("/api/channels/\(id)/read") == 0)
    }

    @Test func aLateMarkAnswerDoesNotReachTheNextUsersLists() async {
        let id = "0190f5c4-0000-7000-8000-0000000000c1"
        let base = workspaceServer()
        let asked = Flag()
        let release = Flag()
        let transport = ScriptedTransport { path, authorization, body in
            guard path == "/api/channels/\(id)/read" else { return await base.answer(path, authorization, body) }
            await asked.raise()
            await release.untilRaised()
            return (200, #"{"channelId":"\#(id)","lastReadSeq":"7","unreadCount":0,"mentionCount":0}"#)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: id, authorID: "u1")
        let mark = Task { try await feed?.postReadMark(7) }
        #expect(await eventually { await asked.raised == 1 })

        directory.reset()
        await directory.load(workspace: "team")
        await release.raise()
        _ = await mark.result
        #expect(directory.unread(for: id)?.lastReadSeq == 0)
    }

    @Test func aMessageThatArrivedBeforeTheFirstListAnswerStaysCounted() async {
        let id = "0190f5c4-0000-7000-8000-0000000000c1"
        let base = workspaceServer()
        let asked = Flag()
        let release = Flag()
        let transport = ScriptedTransport { path, authorization, body in
            if path == "/api/workspaces/team/projects" {
                await asked.raise()
                await release.untilRaised()
            }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: ManualClock())
        let loading = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await asked.raised > 0 })
        // The answer was computed before the message: it still says nothing is unread.
        directory.applyMessage(channelID: id, seq: 1, own: false)
        await release.raise()
        await loading.value
        #expect(directory.unread(for: id)?.unreadCount == 1)
        #expect(directory.projects.first?.channels.first?.unreadCount == 1)
    }

    /// The reader's own 2 is unknown here, so nothing local can tell that the list already counted 3
    /// when its event comes. Each such event gets a list, and the pauses grow: busy traffic that
    /// keeps racing the answers cannot turn this into a loop.
    @Test func eachDoubtfulCountIsSettledByOneReloadAndThePausesGrow() async {
        let clock = ManualClock()
        let asked = Flag()
        // The n-th list has counted the first n+1 messages of somebody else: 1, 3, 4, ...
        let transport = countingServer(general) { request in
            await asked.raise()
            return request + 1
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()), clock: clock)
        await directory.load(workspace: "team")
        for (index, pause) in [2, 4, 8, 16, 32, 60, 60].enumerated() {
            let requests = index + 1
            // This message is in the last answer already, and its event comes late.
            directory.applyMessage(channelID: general, seq: Int64(requests + 2), own: false)
            #expect(directory.unread(for: general)?.unreadCount == requests + 2)
            #expect(await eventually { clock.waiting == 1 })
            clock.advance(by: .seconds(pause) - .milliseconds(1))
            #expect(clock.waiting == 1)
            #expect(await asked.raised == requests)
            clock.advance(by: .milliseconds(1))
            #expect(await eventually { await asked.raised == requests + 1 })
            #expect(await eventually { await directory.unread(for: general)?.unreadCount == requests + 2 && clock.waiting == 0 })
            await quiet(rounds: 10)
        }
        // Nothing more arrives: nothing more is asked.
        clock.advance(by: .seconds(600))
        await quiet()
        #expect(await asked.raised == 8)
    }
}
