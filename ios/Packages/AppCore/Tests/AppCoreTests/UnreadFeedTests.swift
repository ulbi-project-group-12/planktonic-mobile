import Foundation
import Testing

@testable import AppCore

private let unreadChannel = "0190f5c4-0000-7000-8000-0000000000c1"
private let unreadAda = "00000000-0000-4000-8000-000000000001"
private let unreadGrace = "00000000-0000-4000-8000-000000000002"
private let unreadMessagesPath = "/api/channels/\(unreadChannel)/messages"
private let readPath = "/api/channels/\(unreadChannel)/read"

private func unreadMessage(seq: Int, author: String = unreadGrace) -> String {
    #"{"id":"0190f5c4-0000-7000-9000-\#(String(format: "%012d", seq))","seq":"\#(seq)","channelId":"\#(unreadChannel)","authorId":"\#(author)","clientMsgId":"0190f5c4-0000-7000-8000-\#(String(format: "%012d", seq))","body":"hello","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
}

private func unreadPage(_ seqs: ClosedRange<Int>, hasMore: Bool, hasMoreAfter: Bool? = nil) -> String {
    let after = hasMoreAfter.map { #","hasMoreAfter":\#($0)"# } ?? ""
    return #"{"messages":[\#(seqs.map { unreadMessage(seq: $0) }.joined(separator: ","))],"hasMore":\#(hasMore)\#(after)}"#
}

private func readAnswer(_ seq: Int, unread: Int = 0) -> String {
    #"{"channelId":"\#(unreadChannel)","lastReadSeq":"\#(seq)","unreadCount":\#(unread),"mentionCount":0}"#
}

@MainActor
private func unreadFeed(
    _ transport: ScriptedTransport,
    unread: ChannelUnread? = nil,
    onRead: @escaping @MainActor (ChannelUnread) -> Void = { _ in }
) -> MessageFeed {
    MessageFeed(
        client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
        workspaceSlug: "team", channelID: unreadChannel, authorID: unreadAda,
        unread: unread, readPause: .milliseconds(20), onRead: onRead)
}

private func unreadServer() -> ScriptedTransport {
    ScriptedTransport { path, _, _ in
        switch path {
        case readPath: return (200, readAnswer(12))
        case unreadMessagesPath: return (200, #"{"messages":[],"hasMore":false}"#)
        case "/api/workspaces/team/channels/\(unreadChannel)/members":
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        default: return (404, #"{"statusCode":404,"message":"Not found"}"#)
        }
    }
}

@MainActor
struct UnreadFeedTests {
    @Test func aVisibleMessageIsMarkedReadOnlyAfterThePause() async {
        let transport = unreadServer()
        let marked = Flag()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5)) { state in
            #expect(state.lastReadSeq == 12)
            Task { await marked.raise() }
        }

        feed.noteVisible(seq: 12)
        #expect(await transport.count(readPath) == 0)
        #expect(await eventually { await transport.count(readPath) == 1 })
        #expect(await eventually { await marked.raised == 1 })
        #expect(feed.lastReadSeq == 12)
        let request = await transport.sent.first { $0.path == readPath }
        #expect(request?.body.contains(#""seq":"12""#) == true)
    }

    @Test func scrollingAwayBeforeThePauseDoesNotMarkItRead() async {
        let transport = unreadServer()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5))
        feed.noteVisible(seq: 12)
        feed.noteHidden(seq: 12)
        try? await Task.sleep(for: .milliseconds(50))
        #expect(await transport.count(readPath) == 0)
    }

    @Test func timeInTheBackgroundDoesNotCountTowardThePause() async {
        let transport = unreadServer()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5))
        feed.noteVisible(seq: 12)
        feed.setReadingActive(false)
        try? await Task.sleep(for: .milliseconds(50))
        #expect(await transport.count(readPath) == 0)

        // The row is still on screen when the app returns: its second starts again.
        feed.setReadingActive(true)
        #expect(await eventually { await transport.count(readPath) == 1 })
    }

    @Test func firstUnreadOpensInAWindowAroundItsSeq() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.hasPrefix(unreadMessagesPath + "?"), path.contains("aroundSeq=41") {
                return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true))
            }
            if path.hasPrefix(unreadMessagesPath + "?afterSeq=66") {
                return (200, unreadPage(67...116, hasMore: false))
            }
            if path == "/api/workspaces/team/channels/\(unreadChannel)/members" {
                return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
            }
            return (200, unreadPage(151...200, hasMore: true))
        }
        let unread = ChannelUnread(lastReadSeq: 40, unreadCount: 100)
        let feed = unreadFeed(transport, unread: unread)

        #expect(MessageFeed.firstUnreadTarget(unread) == 41)
        #expect(await feed.beginVisit(unread: unread))
        #expect(feed.firstUnreadSeq == 41)
        #expect(feed.messages.first?.seq == 17)
        #expect(feed.messages.last?.seq == 66)
        #expect(feed.hasOlder)
        #expect(feed.hasNewer)
        let windowRequest = await transport.sent.first { $0.path.contains("aroundSeq=41") }
        #expect(windowRequest?.path.contains("limit=50") == true)

        await feed.loadNewer()
        #expect(feed.messages.last?.seq == 116)
        #expect(!feed.hasNewer)
    }

    @Test func unreadThatFitsTheNewestPageOpensAtTheLatest() async {
        let transport = ScriptedTransport { path, _, _ in
            path == unreadMessagesPath
                ? (200, unreadPage(101...150, hasMore: true))
                : (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let unread = ChannelUnread(lastReadSeq: 100, unreadCount: MessageFeed.livePageSize)
        let feed = unreadFeed(transport, unread: unread)
        #expect(MessageFeed.firstUnreadTarget(unread) == nil)
        #expect(await feed.beginVisit(unread: unread))
        #expect(feed.messages.last?.seq == 150)
        #expect(await transport.sent.allSatisfy { !$0.path.contains("aroundSeq=") })
    }

    @Test func liveMessagesWaitBelowAHistoryWindowAndDoNotCountTwice() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let unread = ChannelUnread(lastReadSeq: 40, unreadCount: 100)
        let feed = unreadFeed(transport, unread: unread)
        #expect(await feed.beginVisit(unread: unread))

        func arrival(_ seq: Int64) -> FeedMessage {
            FeedMessage(
                id: "id-\(seq)", clientMsgId: "key-\(seq)", seq: seq, authorId: unreadGrace, body: "live",
                createdAt: .now, version: 1)
        }
        #expect(await feed.receive(arrival(70)))
        #expect(feed.newBelowCount == 4) // 67, 68, 69 and 70 wait below the window.
        #expect(await feed.receive(arrival(69)))
        #expect(feed.newBelowCount == 4)
        #expect(feed.messages.last?.seq == 66)
    }

    @Test func jumpToSeqUsesTheSameWindowMechanism() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=25") { return (200, unreadPage(1...50, hasMore: false, hasMoreAfter: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport)
        let token = feed.jumpToken
        #expect(await feed.jumpTo(seq: 25))
        #expect(feed.jumpSeq == 25)
        #expect(feed.jumpToken == token + 1)
        #expect(feed.messages.contains { $0.seq == 25 })
    }
}
