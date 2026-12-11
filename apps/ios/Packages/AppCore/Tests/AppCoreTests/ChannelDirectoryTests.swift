import Foundation
import Testing

@testable import AppCore

private let projects = #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true},{"id":"0190f5c4-0000-7000-8000-0000000000a2","name":"Mobile","key":"MOB","description":"","canCreateChannel":false}]"#
private let backendChannels = #"[{"id":"0190f5c4-0000-7000-8000-0000000000c1","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c2","name":"ops","description":"","type":"PRIVATE","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"0190f5c4-0000-7000-8000-0000000000c3","name":"old","description":"","type":"PUBLIC","archivedAt":"2026-11-01T10:00:00.000Z","lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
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
                ChannelSummary(id: "0190f5c4-0000-7000-8000-0000000000c1", name: "general", access: .public),
                ChannelSummary(id: "0190f5c4-0000-7000-8000-0000000000c2", name: "ops", access: .private),
            ])
        #expect(directory.projects[1].channels.isEmpty)
        #expect(
            directory.conversations == [
                Conversation(id: "0190f5c4-0000-7000-8000-0000000000d1", people: ["Grace"], isGroup: false, active: true),
                Conversation(id: "0190f5c4-0000-7000-8000-0000000000e1", people: ["Grace", "Linus"], isGroup: true, active: true),
            ])
        #expect(directory.title(for: "0190f5c4-0000-7000-8000-0000000000c2") == "ops")
        #expect(directory.title(for: "0190f5c4-0000-7000-8000-0000000000e1") == "Grace, Linus")
        #expect(directory.title(for: "unknown") == nil)
        // The server counts unread messages now (UL-229); the app does not show them yet (UL-504).
        #expect(directory.projects[0].channels.allSatisfy { $0.unreadCount == nil })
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
}
