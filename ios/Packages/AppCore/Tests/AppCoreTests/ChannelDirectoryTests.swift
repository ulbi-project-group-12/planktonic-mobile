import Foundation
import Testing

@testable import AppCore

private let projects = #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true},{"id":"0190f5c4-0000-7000-8000-0000000000a2","name":"Mobile","key":"MOB","description":"","canCreateChannel":false}]"#
// The last one is of a type added after this version (UL-778): it is left out, the rest stays.
private let backendChannels = #"[{"id":"0190f5c4-0000-7000-8000-0000000000c1","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c2","name":"ops","description":"","type":"PRIVATE","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c3","name":"old","description":"","type":"PUBLIC","archivedAt":"2026-11-01T10:00:00.000Z","lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c4","name":"ideas","description":"","type":"FORUM","archivedAt":null,"lastReadSeq":"0","unreadCount":4,"mentionCount":0}]"#
private let directMessages = #"[{"channelId":"0190f5c4-0000-7000-8000-0000000000d1","peer":{"userId":"00000000-0000-4000-8000-000000000002","name":"Grace","active":true},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
private let groups = #"[{"channelId":"0190f5c4-0000-7000-8000-0000000000e1","participants":[{"userId":"00000000-0000-4000-8000-000000000002","name":"Grace","active":true},{"userId":"00000000-0000-4000-8000-000000000003","name":"Linus","active":false}],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#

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
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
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
        let directory = ChannelDirectory(client: client(transport, signedIn()))
        await directory.load(workspace: "team")
        let archivedID = "0190f5c4-0000-7000-8000-0000000000c3"

        #expect(directory.isArchived(archivedID))
        #expect(directory.projects.allSatisfy { $0.channels.isEmpty })
        #expect(directory.unread(for: archivedID) == ChannelUnread(lastReadSeq: 5, unreadCount: 2, mentionCount: 1))
        #expect(directory.feed(for: archivedID, authorID: "00000000-0000-4000-8000-000000000001")?.unreadState == ChannelUnread(lastReadSeq: 5, unreadCount: 2, mentionCount: 1))
    }

    @Test func liveUnreadCountersMoveForwardAndNeverBack() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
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
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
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
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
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
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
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
            await requests.raise()
            let count = await unread(await requests.raised)
            return (200, #"[{"id":"\#(id)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":\#(count),"mentionCount":0}]"#)
        }
    }

    @Test func aReloadPublishesTheMergedCountsNotTheStaleSnapshot() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let asked = Flag()
        let release = Flag()
        // The second answer was read before message 5 and arrives after it; later ones count it.
        let transport = countingServer(channelID) { request in
            if request == 2 {
                await asked.raise()
                _ = await eventually { await release.raised > 0 }
            }
            return request > 2 ? 1 : 0
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()))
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

    /// The settling reload is already scheduled when somebody refreshes: their answer still counts.
    @Test func aSettlingReloadDoesNotOvertakeARefresh() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let release = Flag()
        let transport = countingServer(channelID) { request in
            if request > 2 { _ = await eventually { await release.raised > 0 } }
            return request == 1 ? 0 : 3
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()))
        await directory.load(workspace: "team")
        directory.applyMessage(channelID: channelID, seq: 5, own: false)
        await directory.load(workspace: "team")
        #expect(directory.unread(for: channelID)?.unreadCount == 3)
        await release.raise()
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
                await asked.raise()
                // Read before message 12; an answer asked for after it counts it.
                let count = await release.raised > 0 ? 1 : 0
                _ = await eventually { await release.raised > 0 }
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000c1","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"11","unreadCount":\#(count),"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c2","name":"ops","description":"","type":"PRIVATE","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c3","name":"old","description":"","type":"PUBLIC","archivedAt":"2026-11-01T10:00:00.000Z","lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
            }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()))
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
        let directory = ChannelDirectory(client: client(transport, signedIn()))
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
        let directory = ChannelDirectory(client: client(transport, signedIn()))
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
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
        await directory.load(workspace: "team")
        let group = directory.feed(for: "0190f5c4-0000-7000-8000-0000000000e1", authorID: "me")
        #expect(group?.mentionCandidates.map(\.name) == ["Grace"])
        // Names for rendering history still include the deactivated participant.
        #expect(group?.names["00000000-0000-4000-8000-000000000003"] == "Linus")
    }

    @Test func anotherWorkspaceNeverShowsTheOldLists() async {
        let transport = workspaceServer()
        let directory = ChannelDirectory(client: client(transport, signedIn()))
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
        let directory = ChannelDirectory(client: client(transport, signedIn()))
        await directory.load(workspace: "team")
        await down.raise()
        await directory.load(workspace: "team")
        #expect(directory.loadFailure == .unavailable)
        #expect(directory.projects.map(\.key) == ["BE", "MOB"])
        #expect(directory.conversations.count == 2)
    }

    @Test func resetForgetsEverything() async {
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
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
        let directory = ChannelDirectory(client: client(transport, signedIn()))
        await directory.load(workspace: "team")
        #expect(directory.loadFailure == nil)
        #expect(directory.loadedSlug == "team")
        #expect(directory.projects.first?.channels.count == 2)
    }

    @Test func feedLookupUsesTheSameLowercasedKeyEverywhere() async {
        let channelID = "0190f5c4-0000-7000-8000-0000000000c1"
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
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
        let directory = ChannelDirectory(client: client(workspaceServer(), signedIn()))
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
        let directory = ChannelDirectory(client: client(transport, signedIn()))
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
            _ = await eventually { await release.raised > 0 }
            return (200, #"{"channelId":"\#(id)","lastReadSeq":"7","unreadCount":0,"mentionCount":0}"#)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()))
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
                _ = await eventually { await release.raised > 0 }
            }
            return await base.answer(path, authorization, body)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()))
        let loading = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await asked.raised > 0 })
        // The answer was computed before the message: it still says nothing is unread.
        directory.applyMessage(channelID: id, seq: 1, own: false)
        await release.raise()
        await loading.value
        #expect(directory.unread(for: id)?.unreadCount == 1)
        #expect(directory.projects.first?.channels.first?.unreadCount == 1)
    }

    /// The reader's own 2 is unknown here, so nothing local can tell that the list already counted
    /// 3 when its event comes: one reload settles it without waiting for anybody.
    @Test func aCountThatMayBeTooHighIsSettledByOneReload() async {
        let id = "0190f5c4-0000-7000-8000-0000000000c1"
        let base = workspaceServer()
        let path = "/api/workspaces/team/projects/BE/channels"
        let transport = ScriptedTransport { asked, authorization, body in
            guard asked == path else { return await base.answer(asked, authorization, body) }
            return (200, #"[{"id":"\#(id)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":2,"mentionCount":0}]"#)
        }
        let directory = ChannelDirectory(client: client(transport, signedIn()))
        await directory.load(workspace: "team")
        directory.applyMessage(channelID: id, seq: 3, own: false)
        #expect(directory.unread(for: id)?.unreadCount == 3)
        #expect(await eventually { await directory.unread(for: id)?.unreadCount == 2 })

        // The settling answer opens no new race: the next message asks for nothing.
        let asked = await transport.count(path)
        #expect(asked == 2)
        try? await Task.sleep(for: .milliseconds(30))
        directory.applyMessage(channelID: id, seq: 4, own: false)
        try? await Task.sleep(for: .milliseconds(30))
        #expect(await transport.count(path) == asked)
        #expect(directory.unread(for: id)?.unreadCount == 3)
    }
}
