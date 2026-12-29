import Foundation
import Testing

@testable import AppCore

/// Any order of events against one rule: every message the user sent and did not remove is either on
/// the server exactly once or visible to its author once they are signed in, and to nobody else
/// (UL-809), also after the server has ended a session (UL-875).
@MainActor
struct OutboxModelTests {
    /// More with `OUTBOX_SEEDS=2000 swift test --filter OutboxModel`.
    nonisolated static let seeds = ProcessInfo.processInfo.environment["OUTBOX_SEEDS"].flatMap(UInt64.init) ?? 60

    @Test(arguments: 0..<seeds) func everyMessageIsOnTheServerOrInSight(seed: UInt64) async {
        let model = Model(seed: seed, device: await Device.started())
        for _ in 0..<40 { await model.step() }
        await model.finish()
    }
}

@MainActor
private final class Model {
    struct Written { let key, author, channel, body: String; let signIn: Int; var root: String? = nil }

    let seed: UInt64
    let device: Device
    var random: SeededRandom
    var written: [Written] = []
    var typed = 0
    var signIn = 0
    var workspace = "team"
    /// Removed by the user, by the loss of the channel or by the sign-out: never seen again.
    var gone: Set<String> = []
    /// By message of a channel confirmed as lost: the send requests it may have had by now.
    var mostPosts: [String: Int] = [:]
    /// The disk failed, and the user or the model knows it: may be lost, may come back.
    var unsure: Set<String> = []
    /// Sent although the device could not store it (UL-822): only these may be lost with the app.
    var unstored: Set<String> = []
    /// Sent again on request, so no longer in the order written.
    var failed: Set<String> = []
    var log: [String] = []

    init(seed: UInt64, device: Device) {
        (self.seed, self.device) = (seed, device)
        random = SeededRandom(mixing: seed)
    }

    var app: Device.Run { device.app }
    func chance(_ percent: Int) -> Bool { Int.random(in: 0..<100, using: &random) < percent }
    var channels: [String] { World.channels.filter { $0.value == workspace }.keys.sorted() }
    func allUnsent() -> [(channel: String, root: String?, message: FeedMessage)] {
        World.channels.keys.sorted().flatMap { channel in app.everything(channel).map { (channel, $0.root, $0.message) } }
    }
    struct Row {
        let feed: MessageFeed
        let thread: ThreadComposer?
        let id: String
        @MainActor func retry() { if let thread { thread.retry(id) } else { feed.retry(id) } }
        /// False: it is still there.
        @MainActor func discard() -> Bool { thread?.discard(id) ?? feed.discard(id) }
    }
    private func thread(of root: String?, in channel: String) -> ThreadComposer? { root.map { app.thread(channel, $0) } }
    /// A failed message or reply on a screen of the open workspace.
    func failedRow() -> Row? {
        allUnsent().filter { $0.message.delivery == .failed && channels.contains($0.channel) }
            .randomElement(using: &random).map {
                Row(feed: app.feed($0.channel), thread: thread(of: $0.root, in: $0.channel), id: $0.message.clientMsgId)
            }
    }

    func step() async {
        if app.life.over {
            log.append("restart")
            await check()
            loseUnstored()
            await restart()
            // It ended on the way in.
            if app.session.user == nil { await enter() }
        }
        await act()
        if chance(50) { await device.settle() }
        await check()
    }

    /// What was sent without being stored ends with the app; anything else unsent is on the device.
    private func loseUnstored() {
        let stored = Set(device.files.map(\.clientMsgId))
        unsure.formUnion(allUnsent().map(\.message.clientMsgId).filter { !stored.contains($0) && unstored.contains($0) })
    }

    private func act() async {
        let channel = channels.randomElement(using: &random)!
        let action = Int.random(in: 0..<24, using: &random)
        log.append("\(action)")
        switch action {
        case 0...6:
            typed += 1
            let body = "message \(typed) <@\(World.grace)>"
            if chance(40) {
                let root = World.roots.randomElement(using: &random)!
                // What failed there goes first, in its place.
                noteFailed()
                if let key = app.reply(body, in: channel, to: root, anyway: chance(30)).id {
                    written.append(
                        Written(
                            key: key, author: app.session.user!.id, channel: channel, body: body, signIn: signIn,
                            root: root))
                    if !device.files.contains(where: { $0.clientMsgId == key }) { unstored.insert(key) }
                }
                return
            }
            if let key = app.feed(channel).send(body, evenIfNotStored: chance(30)).id {
                written.append(
                    Written(key: key, author: app.session.user!.id, channel: channel, body: body, signIn: signIn))
                if !device.files.contains(where: { $0.clientMsgId == key }) { unstored.insert(key) }
            }
        case 7, 8:
            // It can have failed since the last check.
            noteFailed()
            if let row = failedRow() { row.retry() }
        case 9:
            guard let row = failedRow() else { return }
            if row.discard() { gone.insert(row.id) }
        case 10, 11: 
            let fault = OutboxServer.Fault.allCases.randomElement(using: &random)!
            if chance(50) { await device.server.fail([fault]) } else { await device.server.failReplies([fault]) }
        case 12: await device.server.hold()
        case 13: await device.server.release()
        case 14:
            if let row = await device.server.rows.randomElement(using: &random) {
                await app.realtime.handle(device.server.event(row))
            }
            if let reply = await device.server.replies.randomElement(using: &random) {
                await app.realtime.handle(device.server.event(reply))
            }
        case 15: await app.feed(channel).loadLatest()
        case 16:
            workspace = workspace == "team" ? "side" : "team"
            await app.directory.load(workspace: workspace)
        case 17: await end()
        case 18:
            let faults = DeviceStorage.Faults(save: chance(40), delete: chance(40), revoke: chance(40), notes: chance(30))
            app.storage.faults.withLock { $0 = faults }
        case 19: app.storage.faults.withLock { $0 = .init() }
        case 20: app.life.end()
        case 21: app.life.end(after: Int.random(in: 1...8, using: &random))
        case 22: await lose(channel)
        default: await device.server.allow(Int.random(in: 0...2, using: &random))
        }
    }

    private func end() async {
        let wipeFails = chance(30)
        app.storage.faults.withLock { $0.wipe = wipeFails }
        let byPerson = chance(50)
        log.append(byPerson ? "sign-out" : "ended")
        let author = app.session.user!.id
        let faults = app.storage.faults.withLock { $0 }
        let own = Set(written.filter { $0.author == author }.map(\.key))
        loseUnstored()
        if byPerson {
            // Neither deleted nor marked, a message may come back.
            if faults.delete && faults.revoke { unsure.formUnion(own) }
            await app.signOut()
        } else {
            await app.forceOut()
        }
        #expect(allUnsent().isEmpty)
        // The app may have ended on the way out, or may end now.
        if app.life.over || chance(30) {
            await restart()
            // It ended before the session did. The messages may be gone already: that comes first.
            if app.session.user != nil {
                if byPerson { unsure.formUnion(own) }
                return
            }
        }
        app.storage.faults.withLock { $0.wipe = false }
        if byPerson { gone.formUnion(own.subtracting(unsure)) }
        signIn += 1
        await enter()
    }

    private func enter(_ name: String? = nil) async {
        await app.signIn(name ?? (chance(50) ? "ada" : "grace"))
        await app.directory.load(workspace: workspace)
    }

    /// The channel goes, for good (the event) or from one list only, and is there again later.
    private func lose(_ channel: String) async {
        await device.server.close(channel)
        let byEvent = chance(50)
        let reads = await device.server.reads.count { $0 == channel }
        let there = Set(app.everything(channel).map(\.message.clientMsgId))
        // One per channel may be on its way to the device's network: its sender is at work, and no request is out.
        let queue = app.session.outbox
        let isSending = queue?.busyChannels.contains(channel) == true && queue?.pausedChannels.contains(channel) == false
        var next = Set((isSending ? app.unsent(channel).first { $0.delivery == .sending }?.clientMsgId : nil).map { [$0] } ?? [])
        // And one per thread.
        for root in World.roots {
            if let first = app.replies(channel, to: root).first(where: { $0.delivery == .sending }) { next.insert(first.clientMsgId) }
        }
        let before = device.server.sends.withLock { $0 }
        let starting = next.filter { before.open[$0, default: 0] == 0 }
        if byEvent {
            await app.realtime.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!)
        } else {
            // The list lacks it, and the server confirms that it is lost (UL-945).
            await app.directory.load(workspace: workspace)
            _ = await until { !self.app.directory.lostChannels.isAsking }
        }
        let isTold = await device.server.reads.count { $0 == channel } > reads
        if byEvent || isTold {
            let faults = app.storage.faults.withLock { $0 }
            // The app may have ended on the way to the first write.
            if app.life.over || (faults.delete && faults.revoke && faults.notes) {
                unsure.formUnion(there)
            } else {
                gone.formUnion(there)
                for key in there {
                    let left = left(key)
                    mostPosts[key] = left + (starting.contains(key) && left == before.left[key, default: 0] ? 1 : 0)
                }
            }
        }
        if chance(50) { await device.settle() }
        noteFailed()
        await device.server.open(channel)
        await app.directory.load(workspace: workspace)
    }

    /// The send requests that left the device; `posts` are those that came to the server.
    private func left(_ key: String) -> Int { device.server.sends.withLock { $0.left[key, default: 0] } }
    private func posts(_ key: String) async -> Int { await device.server.allPosts.count { $0.key == key } }

    /// The app ends: nothing more of it leaves the device.
    private func restart() async {
        device.app.life.end()
        for key in mostPosts.keys { mostPosts[key] = left(key) }
        await device.restart(workspace: workspace)
    }

    private func noteFailed() {
        failed.formUnion(allUnsent().filter { $0.message.delivery == .failed }.map(\.message.clientMsgId))
    }

    private func check() async {
        noteFailed()
        let context = Comment(rawValue: "seed \(seed): \(log.joined(separator: " "))")
        let unsent = allUnsent()
        let inSight = Set(unsent.map(\.message.clientMsgId))
        let rows = await device.server.storedKeys
        let stored = Set(rows)
        let byKey = Dictionary(uniqueKeysWithValues: written.map { ($0.key, $0) })
        // Once, as its author, in its channel, with its text.
        #expect(stored.count == rows.count, context)
        for post in await device.server.allPosts {
            let message = byKey[post.key]
            #expect(message?.author == post.author && message?.channel == post.channel && message?.root == post.root
                && message?.body == post.body, context)
        }
        for (key, most) in mostPosts { #expect(await posts(key) <= most, "sent after the loss, \(context)") }
        // In sight once, where it was written, and only by its author.
        #expect(inSight.count == unsent.count, context)
        for (channel, root, message) in unsent {
            let known = byKey[message.clientMsgId]
            #expect(known?.author == app.session.user?.id && known?.channel == channel && known?.root == root
                && known?.body == message.body, context)
        }
        #expect(inSight.isDisjoint(with: gone), context)
        if app.session.user != nil {
            for channel in channels {
                let shown = app.feed(channel).timeline.map(\.clientMsgId)
                #expect(Set(shown).count == shown.count, context)
            }
            let author = app.session.user?.id
            let expected = written.filter { $0.author == author }.map(\.key)
                .filter { !gone.contains($0) && !unsure.contains($0) }
            // The others' wait on the device.
            let waiting = written.filter { $0.author != author }.map(\.key)
                .filter { !gone.contains($0) && !unsure.contains($0) }
            let files = Set(device.files.map(\.clientMsgId))
            #expect(waiting.allSatisfy { stored.contains($0) || files.contains($0) }, context)
            #expect(expected.allSatisfy { stored.contains($0) || inSight.contains($0) }, context)
        }
        // What became a reply is no draft any more.
        for (channel, root) in World.channels.keys.flatMap({ id in World.roots.map { (id, $0) } }) {
            let draft = app.session.outbox?.drafts.body(at: DraftPlace(channelID: channel, rootID: root))
            #expect(!written.contains { $0.body == draft }, context)
        }
        // In the order written, unless the user was told that it had failed.
        for (channel, root) in World.channels.keys.flatMap({ id in ([nil] + World.roots).map { (id, $0) } }) {
            for number in 0...signIn {
                let order = written.filter { $0.channel == channel && $0.root == root && $0.signIn == number }.map(\.key)
                    .filter { !failed.contains($0) && !unsure.contains($0) }
                #expect(rows.filter(Set(order).contains) == order.filter(stored.contains), context)
            }
        }
    }

    /// Everything works again: what is left reaches the server, and nothing stays behind.
    func finish() async {
        log.append("finish")
        await device.server.heal()
        await device.server.release()
        await check()
        loseUnstored()
        await restart()
        await device.settle()
        await check()
        await sendAll()
        let next = app.session.user?.id == World.ada ? "grace" : "ada"
        await app.forceOut()
        signIn += 1
        await enter(next)
        await sendAll()
        #expect(device.files.isEmpty, "seed \(seed)")
    }

    private func sendAll() async {
        for _ in 0..<2 {
            workspace = workspace == "team" ? "side" : "team"
            await app.directory.load(workspace: workspace)
            // Also one refused just before its session ended, seen as failed only by this sign-in.
            noteFailed()
            await device.settle()
            // Each answer frees the next: a refused reply goes only by its own Retry.
            while let row = failedRow() {
                row.retry()
                await device.settle()
            }
        }
        await check()
        let author = app.session.user?.id
        #expect(allUnsent().isEmpty && !device.files.contains { $0.authorId == author }, "seed \(seed)")
    }
}
