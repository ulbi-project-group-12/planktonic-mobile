import APIClient
import Foundation
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let messagesPath = "/api/channels/\(channel)/messages"

private func message(seq: Int, author: String = grace, body: String = "hello", key: String? = nil) -> String {
    let clientMsgId = key ?? String(format: "0190f5c4-0000-7000-8000-%012d", seq)
    return #"{"id":"\#(String(format: "0190f5c4-0000-7000-9000-%012d", seq))","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(author)","clientMsgId":"\#(clientMsgId)","body":"\#(body)","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
}

private func page(_ seqs: ClosedRange<Int>, hasMore: Bool) -> String {
    #"{"messages":[\#(seqs.map { message(seq: $0) }.joined(separator: ","))],"hasMore":\#(hasMore)}"#
}

private let members = #"{"canInvite":false,"inviteCandidates":[],"members":[{"userId":"\#(grace)","name":"Grace","role":"MEMBER","canRemove":false}]}"#

@MainActor
private func feed(_ transport: ScriptedTransport) -> MessageFeed {
    attachmentFeed(transport, clock: ManualClock())
}

/// The newest page is 101...200; older pages are asked with `beforeSeq`.
private func historyServer() -> ScriptedTransport {
    ScriptedTransport { path, _, _ in
        switch path {
        case messagesPath: return (200, page(101...200, hasMore: true))
        case messagesPath + "?beforeSeq=101": return (200, page(1...100, hasMore: false))
        case "/api/workspaces/team/channels/\(channel)/members": return (200, members)
        default: return (404, #"{"statusCode":404,"message":"Not found"}"#)
        }
    }
}



private func probeFile(_ n: Int) -> String {
    String(format: "00000000-0000-4000-8000-%012d", n)
}

private func pendingImageMessage(seq: Int, fileId: String, ready: Bool = false) -> String {
    var copy = message(seq: seq)
    copy.removeLast()
    let status = ready ? "READY" : "PENDING"
    let width = ready ? "9" : "null"
    let height = ready ? "9" : "null"
    return copy + #", "attachments": [{"fileId":"\#(fileId)","name":"photo.png","mime":"image/png","size":1200,"status":"\#(status)","width":\#(width),"height":\#(height)}]}"#
}

private func pageBody(rows: [String]) -> String {
    #"{"messages":[\#(rows.joined(separator: ","))],"hasMore":false}"#
}

private func liveRow(_ seq: Int) -> FeedMessage {
    FeedMessage(
        id: String(format: "0190f5c4-0000-7000-9000-%012d", seq),
        clientMsgId: String(format: "live-%012d", seq), seq: Int64(seq), authorId: grace,
        body: "live", createdAt: Date(timeIntervalSince1970: 1_765_000_000), version: 1)
}

private let feedImageFile = "00000000-0000-4000-8000-0000000001a1"

private func imageMessage(seq: Int, ready: Bool) -> String {
    var copy = message(seq: seq)
    copy.removeLast()
    let status = ready ? "READY" : "PENDING"
    let width = ready ? "100" : "null"
    let height = ready ? "100" : "null"
    return copy + #", "attachments": [{"fileId":"\#(feedImageFile)","name":"photo.png","mime":"image/png","size":1200,"status":"\#(status)","width":\#(width),"height":\#(height)}]}"#
}

private func imagePage(seq: Int, ready: Bool) -> String {
    #"{"messages":[\#(imageMessage(seq: seq, ready: ready))],"hasMore":false}"#
}

@MainActor
private func attachmentFeed(_ transport: ScriptedTransport, clock: ManualClock) -> MessageFeed {
    let api: Client = client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
    return MessageFeed(
        client: api, workspaceSlug: "team", channelID: channel, authorID: ada,
        outbox: Outbox(client: api, accountID: ada, clock: clock), clock: clock)
}

@MainActor
struct MessageFeedTests {

    @Test func aPendingImageInTheNewestPageIsReadAgainUntilItSettles() async {
        let ready = Flag()
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=11") || path == messagesPath {
                return (200, imagePage(seq: 11, ready: await ready.raised > 0))
            }
            return (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        await feed.loadLatest()
        #expect(feed.messages.first?.attachments.first?.status == .pending)
        #expect(await eventually { clock.waiting == 1 })
        _ = await ready.raise()
        clock.advance(by: .seconds(2))

        #expect(await eventually { await MainActor.run { feed.messages.first?.attachments.first?.status == .ready } })
        #expect(feed.messages.first?.attachments.first?.width == 100)
    }

    @Test func aPendingImageInAnOpenHistoryWindowIsReadAgain() async {
        let ready = Flag()
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=11") || path == messagesPath {
                return (200, imagePage(seq: 11, ready: await ready.raised > 0))
            }
            return (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        #expect(await feed.jumpTo(seq: 11))
        #expect(feed.messages.first?.attachments.first?.status == .pending)
        #expect(await eventually { clock.waiting == 1 })
        _ = await ready.raise()
        clock.advance(by: .seconds(2))

        #expect(await eventually { await MainActor.run { feed.messages.first?.attachments.first?.status == .ready } })
    }


    @Test func aRereadStartedBeforeAChannelReturnDoesNotVerifyItsRows() async {
        let started = Flag()
        let release = Flag()
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=11") {
                _ = await started.raise()
                await release.untilRaised()
                return (200, imagePage(seq: 11, ready: true))
            }
            if path == messagesPath { return (200, imagePage(seq: 11, ready: false)) }
            return (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        await feed.loadLatest()
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(2))
        #expect(await eventually { await started.raised > 0 })

        feed.suspend()
        feed.resume()
        #expect(feed.unverifiedSeqsForTests.contains(11))
        _ = await release.raise()

        #expect(await eventually { await MainActor.run { feed.messages.first?.attachments.first?.status == .ready } })
        #expect(feed.unverifiedSeqsForTests.contains(11))
    }

    @Test func aReconnectGrantsOneMoreSmallRereadRound() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=11") || path == messagesPath {
                return (200, imagePage(seq: 11, ready: false))
            }
            if path.hasPrefix(messagesPath + "?afterSeq=") { return (200, #"{"messages":[],"hasMore":false}"#) }
            return (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        await feed.loadLatest()
        for (pause, count) in [(2, 1), (5, 2), (10, 3)] {
            #expect(await eventually { clock.waiting == 1 })
            clock.advance(by: .seconds(pause))
            #expect(await eventually {
                await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == count
            })
        }
        #expect(await eventually { clock.waiting == 0 })

        #expect(await feed.catchUp())
        for (pause, count) in [(2, 4), (5, 5), (10, 6)] {
            #expect(await eventually { clock.waiting == 1 })
            clock.advance(by: .seconds(pause))
            #expect(await eventually {
                await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == count
            })
        }
        #expect(await eventually { clock.waiting == 0 })

        #expect(await feed.catchUp())
        for (pause, count) in [(2, 7), (5, 8), (10, 9)] {
            #expect(await eventually { clock.waiting == 1 })
            clock.advance(by: .seconds(pause))
            #expect(await eventually {
                await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == count
            })
        }
        #expect(await eventually { clock.waiting == 0 })

        #expect(await feed.catchUp())
        clock.advance(by: .seconds(120))
        try? await Task.sleep(for: .milliseconds(20))
        #expect(await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == 9)
    }

    @Test func aReconnectDuringARereadRoundGrantsAnotherRound() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=11") || path == messagesPath {
                return (200, imagePage(seq: 11, ready: false))
            }
            if path.hasPrefix(messagesPath + "?afterSeq=") { return (200, #"{"messages":[],"hasMore":false}"#) }
            return (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        await feed.loadLatest()
        #expect(await eventually { clock.waiting == 1 })
        #expect(await feed.catchUp())
        for (pause, count) in [(2, 1), (5, 2), (10, 3), (2, 4)] {
            clock.advance(by: .seconds(pause))
            #expect(await eventually {
                await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == count
            })
            #expect(await eventually { clock.waiting == 1 })
        }
    }

    @Test func pendingImageRereadsAreBounded() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=11") || path == messagesPath {
                return (200, imagePage(seq: 11, ready: false))
            }
            return (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        await feed.loadLatest()
        for (pause, count) in [(2, 1), (5, 2), (10, 3)] {
            #expect(await eventually { clock.waiting == 1 })
            clock.advance(by: .seconds(pause))
            #expect(await eventually {
                await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == count
            })
        }
        clock.advance(by: .seconds(120))
        try? await Task.sleep(for: .milliseconds(20))
        #expect(await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == 3)
    }


    @Test func aCatchUpRestartsPendingImageRereadsInAHistoryWindow() async {
        let ready = Flag()
        let answered = Flag()
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=11") || path == messagesPath {
                let settled = await ready.raised > 0
                await answered.raise()
                return (200, imagePage(seq: 11, ready: settled))
            }
            return (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        #expect(await feed.jumpTo(seq: 11))
        for (pause, count) in [(2, 2), (5, 3), (10, 4)] {
            #expect(await eventually { clock.waiting == 1 })
            clock.advance(by: .seconds(pause))
            #expect(await eventually { await answered.raised == count })
        }
        #expect(await eventually { clock.waiting == 0 })
        _ = await ready.raise()

        #expect(await feed.catchUp())
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(2))

        #expect(await eventually { await MainActor.run { feed.messages.first?.attachments.first?.status == .ready } })
        #expect(await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == 5)
    }

    /// Asked for before the worker settled the image, answered after a re-read showed it settled.
    @Test func anOlderPageDoesNotPutASettledImageBackToPending() async {
        for (status, settled) in [("READY", FeedAttachmentStatus.ready), ("REJECTED", .rejected)] {
            let slow = Flag()
            let asked = Flag()
            let transport = ScriptedTransport { path, _, _ in
                if path.contains("aroundSeq=11") {
                    return (200, imagePage(seq: 11, ready: true)
                        .replacingOccurrences(of: "READY", with: status))
                }
                if path == messagesPath {
                    if await asked.raise() == 2 { await slow.untilRaised() }
                    return (200, imagePage(seq: 11, ready: false))
                }
                return (200, members)
            }
            let clock = ManualClock()
            let feed = attachmentFeed(transport, clock: clock)
            await feed.loadLatest()
            let older = Task { await feed.loadLatest() }
            #expect(await eventually { await asked.raised == 2 })
            #expect(await eventually { clock.waiting == 1 })
            clock.advance(by: .seconds(2))
            #expect(await eventually {
                await MainActor.run { feed.messages.first?.attachments.first?.status == settled }
            })

            await slow.raise()
            #expect(await older.value)

            #expect(feed.messages.first?.attachments.first?.status == settled)
        }
    }

    @Test func settlementsAreRememberedUpToTheirLimit() {
        var memory = AttachmentSettlementMemory(limit: 2)
        for file in ["a", "b", "b", "c"] { memory.remember(.rejected, for: file) }

        #expect(memory["a"] == nil)
        #expect(memory["b"] == .rejected)
        #expect(memory["c"] == .rejected)
    }


    @Test func malformedAttachmentsOnAPageDoNotDropTheirMessage() async {
        let validFile = "00000000-0000-4000-8000-0000000001a2"
        var row = message(seq: 11)
        row.removeLast()
        let valid = #"{"fileId":"\#(validFile)","name":"doc.pdf","mime":"application/pdf","size":12,"status":"READY","width":null,"height":null}"#
        let malformed = #"{"fileId":123,"name":"bad.pdf","mime":"application/pdf","size":-1,"status":"READY"}"#
        row += #", "attachments": [\#(valid),\#(malformed),42]}"#
        let rowWithAttachments = row
        let transport = ScriptedTransport { path, _, _ in
            path == messagesPath ? (200, #"{"messages":[\#(rowWithAttachments)],"hasMore":false}"#) : (200, members)
        }
        let feed = feed(transport)

        #expect(await feed.loadLatest())
        #expect(feed.messages.map(\.seq) == [11])
        #expect(feed.messages.first?.attachments.map(\.fileId) == [validFile])
    }


    @Test func aReturnToTheChannelGrantsOneMoreSmallRereadRound() async {
        let transport = ScriptedTransport { path, _, _ in
            path.hasPrefix(messagesPath) ? (200, imagePage(seq: 11, ready: false)) : (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)
        func rereads(upTo end: Int) async {
            for (pause, count) in [(2, end - 2), (5, end - 1), (10, end)] {
                #expect(await eventually { clock.waiting == 1 })
                clock.advance(by: .seconds(pause))
                #expect(await eventually {
                    await transport.sent.filter { $0.path.contains("aroundSeq=11") }.count == count
                })
            }
            #expect(await eventually { clock.waiting == 0 })
        }

        await feed.beginVisit(unread: nil)
        await rereads(upTo: 3)
        feed.endVisit()
        await feed.beginVisit(unread: nil)
        await rereads(upTo: 6)
    }

    @Test func aStuckImageDoesNotRestartRereadsForEveryNewMessage() async {
        let file = probeFile(1)
        let row = pendingImageMessage(seq: 1, fileId: file)
        let transport = ScriptedTransport { path, _, _ in
            path.hasPrefix(messagesPath) ? (200, pageBody(rows: [row])) : (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        await feed.loadLatest()
        for (pause, count) in [(2, 1), (5, 2), (10, 3)] {
            #expect(await eventually { clock.waiting == 1 })
            clock.advance(by: .seconds(pause))
            #expect(await eventually {
                await transport.sent.filter { $0.path.contains("aroundSeq=1") }.count == count
            })
        }
        #expect(await eventually { clock.waiting == 0 })
        let settledCount = await transport.sent.filter { $0.path.contains("aroundSeq=1") }.count
        #expect(settledCount == 3)

        for seq in 2...4 {
            _ = await feed.receive(liveRow(seq))
            clock.advance(by: .seconds(10))
            await quiet(rounds: 3)
        }

        #expect(await transport.sent.filter { $0.path.contains("aroundSeq=1") }.count == 3)
    }

    @Test func pendingRereadsChooseTheNewestFilesFirst() async {
        let seqs = [1, 60, 120, 200]
        let initialRows = seqs.map { pendingImageMessage(seq: $0, fileId: probeFile($0)) }
        let transport = ScriptedTransport { path, _, _ in
            if path == messagesPath { return (200, pageBody(rows: initialRows)) }
            if path.contains("aroundSeq=") {
                let requested = Int(path.components(separatedBy: "aroundSeq=").last?.prefix(while: \.isNumber).description ?? "0") ?? 0
                let rows = seqs.filter { abs($0 - requested) <= 25 }.map {
                    pendingImageMessage(seq: $0, fileId: probeFile($0), ready: $0 == 200)
                }
                return (200, pageBody(rows: rows))
            }
            return (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        await feed.loadLatest()
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(2))
        #expect(await eventually {
            await transport.sent.filter { $0.path.contains("aroundSeq=") }.count == 3
        })
        let firstRound = await transport.sent.map(\.path).filter { $0.contains("aroundSeq=") }
        #expect(firstRound.count == 3)
        #expect(firstRound[0].contains("aroundSeq=200"))
        #expect(firstRound[1].contains("aroundSeq=120"))
        #expect(firstRound[2].contains("aroundSeq=60"))

        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(5))
        #expect(await eventually {
            await transport.sent.filter { $0.path.contains("aroundSeq=") }.count == 6
        })
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(10))
        #expect(await eventually {
            await transport.sent.filter { $0.path.contains("aroundSeq=") }.count == 9
        })
        #expect(await eventually { await MainActor.run { feed.messages.last?.attachments.first?.status == .ready } })
    }

    @Test func pendingImagesCoveredByOnePageShareItsReadInThatRound() async {
        let rows = [
            pendingImageMessage(seq: 199, fileId: probeFile(199)),
            pendingImageMessage(seq: 200, fileId: probeFile(200)),
        ]
        let transport = ScriptedTransport { path, _, _ in
            path.hasPrefix(messagesPath) ? (200, pageBody(rows: rows)) : (200, members)
        }
        let clock = ManualClock()
        let feed = attachmentFeed(transport, clock: clock)

        await feed.loadLatest()
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(2))
        #expect(await eventually {
            await transport.sent.filter { $0.path.contains("aroundSeq=") }.count == 1
        })
        await quiet(rounds: 3)

        let asked = await transport.sent.map(\.path).filter { $0.contains("aroundSeq=") }
        #expect(asked.count == 1)
        #expect(asked.first?.contains("aroundSeq=200") == true)
    }

    @Test func historyLoadsUpwardsOldestFirst() async {
        let feed = feed(historyServer())
        await feed.loadLatest()
        #expect(feed.loadedOnce)
        #expect(feed.messages.map(\.seq) == (101...200).map { Int64($0) })
        #expect(feed.hasOlder)
        #expect(feed.names[grace] == "Grace")

        await feed.loadOlder()
        #expect(feed.messages.count == 200)
        #expect(feed.messages.first?.seq == 1)
        #expect(feed.messages.last?.seq == 200)
        #expect(!feed.hasOlder)

        // Nothing older: no request.
        await feed.loadOlder()
        #expect(feed.messages.count == 200)
    }

    @Test func reopeningKeepsOlderPagesThatStillJoinUp() async {
        let feed = feed(historyServer())
        await feed.loadLatest()
        await feed.loadOlder()
        await feed.loadLatest()
        #expect(feed.messages.count == 200)
        #expect(!feed.hasOlder)
    }

    @Test func aSentMessageShowsAtOnceAndIsSentOnlyWhenStored() async throws {
        let transport = ScriptedTransport { path, _, body in
            if path == messagesPath, !body.isEmpty {
                let key = body.firstMatch(of: /"clientMsgId":"([0-9a-f-]+)"/)!.output.1
                return (201, message(seq: 7, author: ada, body: "hi", key: String(key)))
            }
            return (200, #"{"messages":[],"hasMore":false}"#)
        }
        let feed = feed(transport)
        let key = try #require(feed.enqueue("  hi \n"))
        #expect(feed.outbox.map(\.delivery) == [.sending])
        #expect(feed.outbox.first?.body == "hi")
        #expect(feed.timeline.count == 1)

        await feed.deliver(key)
        #expect(feed.outbox.isEmpty)
        #expect(feed.messages.map(\.seq) == [7])
        #expect(feed.messages.first?.clientMsgId == key)
        #expect(feed.messages.first?.delivery == .sent)
    }

    @Test func aFailedMessageIsRetriedWithTheSameKey() async throws {
        let down = Flag()
        let transport = ScriptedTransport { path, _, body in
            guard path == messagesPath, !body.isEmpty else { return (200, #"{"messages":[],"hasMore":false}"#) }
            if await down.raised == 0 {
                await down.raise()
                return (503, #"{"statusCode":503,"message":"Unavailable"}"#)
            }
            let key = body.firstMatch(of: /"clientMsgId":"([0-9a-f-]+)"/)!.output.1
            return (201, message(seq: 3, author: ada, body: "again", key: String(key)))
        }
        let feed = feed(transport)
        let key = try #require(feed.enqueue("again"))
        await feed.deliver(key)
        #expect(feed.outbox.map(\.delivery) == [.failed])
        #expect(feed.messages.isEmpty)

        #expect(feed.prepareRetry(key))
        // Already on its way: a second tap does nothing.
        #expect(!feed.prepareRetry(key))
        await feed.deliver(key)
        #expect(feed.outbox.isEmpty)
        #expect(feed.messages.map(\.clientMsgId) == [key])

        let posts = await transport.sent.filter { $0.path == messagesPath && !$0.body.isEmpty }
        #expect(posts.count == 2)
        #expect(posts.allSatisfy { $0.body.contains(#""clientMsgId":"\#(key)""#) })
    }

    @Test func aFailedMessageCanBeDiscarded() async throws {
        let feed = feed(ScriptedTransport { _, _, _ in (503, #"{"statusCode":503,"message":"Unavailable"}"#) })
        let key = try #require(feed.enqueue("lost"))
        await feed.deliver(key)
        feed.discard(key)
        #expect(feed.outbox.isEmpty)
    }


    @Test func mentionSuggestionsExcludeTheReaderAndHereFollowsTheConversationKind() {
        let transport = historyServer()
        let api: Client = client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        let group = MessageFeed(
            client: api, workspaceSlug: "team", channelID: channel, authorID: ada,
            conversationNames: [grace: "Grace", ada: "Ada"], conversationIsGroup: true, clock: ManualClock())
        #expect(group.offersHere)
        #expect(group.mentionCandidates.map(\.userId) == [grace])

        let direct = MessageFeed(
            client: api, workspaceSlug: "team", channelID: channel, authorID: ada,
            conversationNames: [grace: "Grace"], conversationIsGroup: false, clock: ManualClock())
        #expect(!direct.offersHere)
    }

    @Test func aDraftsPickedMentionsEncodeOnceForTheOutboxBody() throws {
        let feed = feed(historyServer())
        feed.draft = "hi @Grace and @Graceful"
        feed.recordMentionPick(label: "Grace", userId: grace.uppercased())
        let encoded = feed.prepareDraftForSend()
        #expect(encoded == "hi <@\(grace)> and @Graceful")
        let id = try #require(feed.enqueue(encoded))
        #expect(feed.outbox.map(\.id) == [id])
        #expect(feed.outbox.first?.body == encoded)

        // Editing the label away forgets the pick; a retry still owns the already encoded body.
        feed.draft = "hi"
        feed.pruneMentionPicks()
        #expect(feed.mentionPicks.isEmpty)
        #expect(feed.outbox.first?.body == encoded)
    }

    @Test func emptyAndOverlongTextsAreNotSent() {
        let feed = feed(historyServer())
        #expect(feed.enqueue(" \n ") == nil)
        #expect(feed.enqueue(String(repeating: "a", count: MessageFeed.maxLength + 1)) == nil)
        // Counted in UTF-16 units, as the server counts.
        #expect(!MessageFeed.fits(String(repeating: "\u{1F600}", count: MessageFeed.maxLength / 2 + 1)))
        #expect(MessageFeed.fits(String(repeating: "a", count: MessageFeed.maxLength)))
        #expect(feed.outbox.isEmpty)
    }

    @Test func aMessageSentPastUnloadedOnesFetchesThem() async throws {
        // Shown: 101...200. Others wrote 201...250 meanwhile; ours is stored as 251.
        let opened = Flag()
        let transport = ScriptedTransport { path, _, body in
            if path == messagesPath, !body.isEmpty {
                let key = body.firstMatch(of: /"clientMsgId":"([0-9a-f-]+)"/)!.output.1
                return (201, message(seq: 251, author: ada, body: "late", key: String(key)))
            }
            if path == messagesPath {
                if await opened.raised == 0 {
                    await opened.raise()
                    return (200, page(101...200, hasMore: true))
                }
                return (200, page(152...251, hasMore: true))
            }
            return (200, members)
        }
        let feed = feed(transport)
        await feed.loadLatest()
        let key = try #require(feed.enqueue("late"))
        await feed.deliver(key)
        // 201...250 were fetched: no hole between what was shown and the message sent.
        #expect(feed.messages.compactMap(\.seq) == Array(101...251).map { Int64($0) })
    }

    @Test func aConversationTakesNamesFromTheListAndNeverAsksForMembers() async {
        let transport = historyServer()
        let feed = MessageFeed(
            client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            workspaceSlug: "team", channelID: channel, authorID: ada, conversationNames: [grace: "Grace H."], clock: ManualClock())
        await feed.loadLatest()
        await feed.loadLatest()
        #expect(feed.names[grace] == "Grace H.")
        #expect(await transport.count("/api/workspaces/team/channels/\(channel)/members") == 0)
    }

    @Test func aReloadedConversationRosterReachesTheOpenFeedAndKeepsTheDraft() {
        let feed = MessageFeed(
            client: client(historyServer(), InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            workspaceSlug: "team", channelID: channel, authorID: ada, conversationNames: [grace: "Grace H."],
            conversationMembers: [MentionCandidate(userId: grace, name: "Grace H.")], conversationIsGroup: true, clock: ManualClock())
        feed.draft = "hi @Grace H."
        feed.recordMentionPick(label: "Grace H.", userId: grace)
        feed.updateConversationRoster([MentionCandidate(userId: ada, name: "Ada")], names: [ada: "Ada"])
        #expect(feed.mentionCandidates.isEmpty)
        #expect(feed.draft == "hi @Grace H.")
        #expect(feed.mentionPicks.count == 1)
    }

    @Test func aFailedOlderPageCanBeAskedAgain() async {
        let down = Flag()
        let transport = ScriptedTransport { path, _, _ in
            if path == messagesPath { return (200, page(101...200, hasMore: true)) }
            if path.contains("beforeSeq") {
                if await down.raised == 0 {
                    await down.raise()
                    return (503, #"{"statusCode":503,"message":"Unavailable"}"#)
                }
                return (200, page(1...100, hasMore: false))
            }
            return (200, members)
        }
        let feed = feed(transport)
        await feed.loadLatest()
        await feed.loadOlder()
        #expect(feed.olderFailed)
        #expect(feed.hasOlder)
        await feed.loadOlder()
        #expect(!feed.olderFailed)
        #expect(feed.messages.count == 200)
    }

    @Test func aFirstLoadFailureIsReported() async {
        let feed = feed(ScriptedTransport { _, _, _ in (404, #"{"statusCode":404,"code":"channel.not_found","message":"Not found"}"#) })
        await feed.loadLatest()
        #expect(!feed.loadedOnce)
        #expect(feed.loadFailure != nil)
    }
}

struct ClientMessageIDTests {
    @Test func isALowercaseVersion7UUID() throws {
        let id = ClientMessageID.make(now: Date(timeIntervalSince1970: 1_765_360_800.5))
        #expect(id.wholeMatch(of: /[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/) != nil)
        // The first 48 bits are the Unix time in milliseconds.
        let hex = id.replacingOccurrences(of: "-", with: "").prefix(12)
        #expect(UInt64(hex, radix: 16) == 1_765_360_800_500)
        #expect(UUID(uuidString: id) != nil)
    }

    @Test func eachMessageGetsItsOwnKey() {
        let now = Date()
        #expect(ClientMessageID.make(now: now) != ClientMessageID.make(now: now))
    }
}
