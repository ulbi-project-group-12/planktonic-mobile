import Foundation
import Testing

@testable import AppCore

/// UL-875: two people on one phone whose reads, writes and deletions fail now and then, with ends of the
/// app and of the session, a locked Keychain, locked files and changes of the clock in any order. No message
/// is lost but by its author, none is shown to another person, and none is sent again by itself.
@MainActor
struct OutboxChaosTests {
    /// More with `OUTBOX_SEEDS=1000 swift test --filter OutboxChaos`.
    nonisolated static let seeds = ProcessInfo.processInfo.environment["OUTBOX_SEEDS"].flatMap(UInt64.init) ?? 60
    struct Msg { let key: String; let author: String; let channel: String; var root: String? = nil }

    /// marksWork: the marks file can always be read and written; then nothing erased may ever be back.
    @Test(arguments: 0..<seeds, [true, false]) func chaos(seed: UInt64, marksWork: Bool) async {
        var rng = SeededRandom(mixing: seed &+ 991_000)
        func pct(_ n: Int) -> Bool { Int.random(in: 0..<100, using: &rng) < n }
        let device = await Device.started()
        var written: [Msg] = [], gone: Set<String> = [], unsure: Set<String> = [], frozen: [String: Int] = [:]
        /// Deleted by the reader, and kept by the device as not to be sent: only their own Retry sends them.
        var unwanted: Set<String> = []
        var log: [String] = []
        var level = 0
        let fm = FileManager.default
        func chaos() -> DeviceStorage.Chaos? {
            level == 0 ? nil : .init(random: SeededRandom(mixing: rng.next()), level: level, marks: !marksWork)
        }
        func apply() {
            let chaos = chaos()
            device.app.storage.chaos.withLock { $0 = chaos }
        }
        func names() -> Set<String> { Set((try? fm.contentsOfDirectory(atPath: device.directory.path(percentEncoded: false))) ?? []) }
        func me() -> String? { device.app.session.user?.id }
        func set(_ mode: Int, _ file: String) {
            try? fm.setAttributes([.posixPermissions: mode], ofItemAtPath: device.directory.appending(path: file).path(percentEncoded: false))
        }
        /// What the device's note of a leave names, also while the app could not read it.
        func noted(_ channel: String) -> Set<String> {
            (try? device.app.storage.files.loadLeaveNotes())?.channels[channel] ?? []
        }
        func posts(_ key: String) async -> Int { await device.server.allPosts.count { $0.key == key } }
        func check() async {
            let c = Comment(rawValue: "seed \(seed) \(marksWork): \(log.joined(separator: " "))")
            for ch in World.channels.keys {
                for (_, m) in device.app.everything(ch) {
                    #expect(me() != nil && m.body.hasPrefix("by \(me() ?? "?")"), c)
                    if marksWork { #expect(!gone.contains(m.clientMsgId), c) }
                }
            }
            for p in await device.server.allPosts {
                #expect(p.body.hasPrefix("by \(p.author)"), c)
                // Never a reply into the channel, nor into another thread.
                if let m = written.first(where: { $0.key == p.key }) { #expect(m.root == p.root && m.channel == p.channel, c) }
            }
            for (k, n) in frozen { #expect(await posts(k) == n, "resent, \(c)") }
            let files = names()
            let keys = await device.server.storedKeys
            #expect(Set(keys).count == keys.count, c)
            let stored = Set(keys)
            for m in written where !gone.contains(m.key) && !unsure.contains(m.key) {
                #expect(stored.contains(m.key) || files.contains(m.key + ".json"), "LOST \(m.key) \(c)")
            }
        }
        /// What a removal excuses from "LOST" is only what its person wrote in that channel.
        func excused(_ keys: Set<String>, by who: String, in channel: String) {
            for m in written where keys.contains(m.key) {
                #expect(m.author == who && m.channel == channel, "TAKEN \(m) by \(who) in \(channel), seed \(seed) \(marksWork): \(log.joined(separator: " "))")
            }
        }
        /// A new reply and a Retry take the failed ones of their thread along.
        func pressed(_ ch: String, _ root: String) {
            for m in device.app.replies(ch, to: root) where !unwanted.contains(m.clientMsgId) { frozen[m.clientMsgId] = nil }
        }
        func enter() async {
            let n = pct(55) ? "ada" : "grace"; log.append("in:\(n)")
            await device.app.signIn(n); await device.app.directory.load(workspace: "team")
        }
        func restart(_ keychainLocked: Bool = false) async {
            log.append(keychainLocked ? "RESTART-LOCKED" : "RESTART")
            let steps = pct(20) ? Int.random(in: 1...6, using: &rng) : nil
            device.keychain.locked.withLock { $0 = keychainLocked }
            // The first settle of a start has the faults too.
            device.chaos = chaos()
            await device.restart(stepsLeft: steps)
            (device.chaos, device.startFaults) = (nil, .init())
        }
        for _ in 0..<50 {
            if device.app.life.over { await restart() }
            let ch = [World.general, World.random].randomElement(using: &rng)!
            let a = Int.random(in: 0..<33, using: &rng); log.append("\(a)")
            switch a {
            case 0...6:
                guard let who = me() else { await enter(); break }
                if pct(40) {
                    let root = World.roots.randomElement(using: &rng)!
                    let id = device.app.reply("by \(who) \(written.count)", in: ch, to: root).id
                    guard let id else { break }
                    written.append(Msg(key: id, author: who, channel: ch, root: root))
                    pressed(ch, root)
                    break
                }
                if let id = device.app.feed(ch).send("by \(who) \(written.count)").id { written.append(Msg(key: id, author: who, channel: ch)) }
            case 7, 8: 
                let fault: OutboxServer.Fault = [.unavailable, .offline, .answerLost, .refused].randomElement(using: &rng)!
                if pct(50) { await device.server.fail([fault]) } else { await device.server.failReplies([fault]) }
            case 9:
                guard me() != nil, let (root, m) = device.app.everything(ch).filter({ $0.message.delivery == .failed }).randomElement(using: &rng) else { break }
                frozen[m.clientMsgId] = nil
                unwanted.remove(m.clientMsgId)
                if let root {
                    device.app.thread(ch, root).retry(m.clientMsgId)
                    pressed(ch, root)
                } else { device.app.feed(ch).retry(m.clientMsgId) }
            case 10:
                guard me() != nil, let (root, m) = device.app.everything(ch).filter({ $0.message.delivery == .failed }).randomElement(using: &rng) else { break }
                if root.map({ device.app.thread(ch, $0).discard(m.clientMsgId) }) ?? device.app.feed(ch).discard(m.clientMsgId) { gone.insert(m.clientMsgId) } else if
                    let record = device.files.first(where: { $0.clientMsgId == m.clientMsgId }), record.failed,
                    record.rootId == nil ? record.retryAt == nil : record.refused == true
                {
                    unwanted.insert(m.clientMsgId)
                    frozen[m.clientMsgId] = await posts(m.clientMsgId)
                }
            case 11...13: // the server ends it
                guard let who = me() else { break }
                await device.settle()
                let stored = Set(await device.server.storedKeys)
                let mine = written.filter { $0.author == who && !stored.contains($0.key) && !gone.contains($0.key) }.map(\.key)
                for k in mine where frozen[k] == nil { frozen[k] = await posts(k) }
                await device.app.forceOut()
                if device.app.life.over { for k in mine { frozen[k] = nil } } else if pct(70) { await enter() }
            case 14, 15: // sign-out
                guard let who = me() else { break }
                let mine = written.filter { $0.author == who }.map(\.key)
                await device.settle()
                let wasOver = device.app.life.over
                await device.app.signOut()
                for k in mine { frozen[k] = nil }
                if wasOver || device.app.life.over { unsure.formUnion(mine) } else {
                    gone.formUnion(mine)
                    if pct(70) { await enter() }
                }
            case 16: await restart()
            case 17: await restart(true); if pct(40) { await enter()
                // The old session is replaced, not ended by its person: nothing more goes out by itself.
                } else { await restart() }
            case 18, 19: level = [0, 10, 40, 100].randomElement(using: &rng)!; log.append("chaos\(level)"); apply()
            case 20, 21:
                if let f = names().filter({ $0.hasSuffix(".json") }).sorted().randomElement(using: &rng) {
                    log.append("lock"); try? fm.setAttributes([.posixPermissions: 0], ofItemAtPath: device.directory.appending(path: f).path(percentEncoded: false))
                }
            case 24: // The clock is set back or ahead: what is there was written at another time.
                log.append("clock")
                let shift = Double.random(in: -48...48, using: &rng) * 3600
                for file in device.files {
                    var moved = StoredMessage(
                        clientMsgId: file.clientMsgId, channelId: file.channelId, authorId: file.authorId,
                        signIn: file.signIn, body: file.body, createdAt: file.createdAt.addingTimeInterval(shift),
                        failed: file.failed, afterSeq: file.afterSeq,
                        endedAt: file.endedAt?.addingTimeInterval(shift), searchUntil: file.searchUntil,
                        keptSince: file.keptSince)
                    if let root = file.rootId { moved = moved.asReply(to: root) }
                    (moved.refused, moved.isFinal, moved.drafts) = (file.refused, file.isFinal, file.drafts)
                    try? device.app.storage.files.save(moved)
                }
            case 22:
                for f in names() where f.hasSuffix(".json") { try? fm.setAttributes([.posixPermissions: 0o600], ofItemAtPath: device.directory.appending(path: f).path(percentEncoded: false)) }
            case 25, 26: // The channel is taken away, and is back at once (UL-945).
                guard let who = me(), !device.app.life.over else { break }
                await device.settle()
                // Also those noted there whose records cannot be read now.
                var there = Set(device.app.everything(ch).map(\.message.clientMsgId))
                    .union(device.app.session.outbox?.notes.messages(of: ch) ?? [])
                let onDisk = noted(ch)
                log.append("removed")
                await device.app.realtime.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(ch)"]}]"#)!)
                let notes = try? device.app.storage.files.loadLeaveNotes()
                let marks = try? device.app.storage.files.loadRevoked()
                let files = names()
                // Notes that this run could not read before are read again with the removal, and go with it.
                there.formUnion(onDisk.filter {
                    notes?.owed?.contains($0) == true || marks?.clientMsgIds.contains($0) == true
                        || !files.contains($0 + ".json")
                })
                excused(there, by: who, in: ch)
                for k in there {
                    let isOwed = notes?.owed?.contains(k) == true
                    if marks?.clientMsgIds.contains(k) == true || !files.contains(k + ".json") {
                        gone.insert(k); frozen[k] = await posts(k)
                    } else {
                        // Only owed, when the app has just ended: in sight again if the notes stay unreadable.
                        unsure.insert(k)
                        if isOwed { frozen[k] = await posts(k) }
                    }
                }
                await device.app.directory.load(workspace: "team")
            case 27, 28: // The app ends during a leave that the server never gets.
                guard me() != nil, let queue = device.app.session.outbox, !device.app.life.over else { break }
                log.append("leave")
                queue.leaveBegan(ch)
                device.app.life.end()
                let noted = (try? device.app.storage.files.loadLeaveNotes())?.channels[ch] ?? []
                for k in noted where !gone.contains(k) && names().contains(k + ".json") { frozen[k] = await posts(k) }
            case 29: // The notes cannot be read for a while, or ever.
                if pct(50) { log.append("lock-notes"); set(0, "leaves.notes") } else if names().contains("leaves.notes") {
                    log.append("break-notes"); try? Data("{".utf8).write(to: device.directory.appending(path: "leaves.notes"))
                }
            case 30: set(0o600, "leaves.notes")
            case 31, 32: // The app ends between the note of a confirmed loss and its first record (UL-945).
                guard let who = me(), !device.app.life.over else { break }
                await device.settle()
                // One that a start would send, and mostly a disk that fails then.
                if pct(40), let id = device.app.reply("by \(who) \(written.count)", in: ch).id {
                    written.append(Msg(key: id, author: who, channel: ch, root: World.root))
                    pressed(ch, World.root)
                }
                if let id = device.app.feed(ch).enqueue("by \(who) \(written.count)") { written.append(Msg(key: id, author: who, channel: ch)) }
                var there = Set(device.app.everything(ch).map(\.message.clientMsgId))
                    .union(device.app.session.outbox?.notes.messages(of: ch) ?? [])
                let onDisk = noted(ch)
                log.append("removed-end")
                if pct(70) { level = 40 }
                // The next start can neither delete nor mark it.
                if !marksWork, pct(50) { (device.startFaults.delete, device.startFaults.revoke) = (true, true) }
                device.app.life.end(after: 1)
                await device.app.realtime.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(ch)"]}]"#)!)
                let owed = (try? device.app.storage.files.loadLeaveNotes())?.owed ?? []
                // As above: read again with the removal.
                there.formUnion(onDisk.intersection(owed))
                excused(there, by: who, in: ch)
                // Never sent by itself; in sight only if the notes stay unreadable.
                for k in there {
                    unsure.insert(k)
                    if owed.contains(k) { frozen[k] = await posts(k) }
                }
            default: device.app.life.end(after: Int.random(in: 0...10, using: &rng))
            }
            if pct(60) { await device.settle() }
            await check()
        }
        level = 0; apply()
        device.startFaults = .init()
        for f in names() where f.hasSuffix(".json") { try? fm.setAttributes([.posixPermissions: 0o600], ofItemAtPath: device.directory.appending(path: f).path(percentEncoded: false)) }
        await device.server.heal()
        device.keychain.locked.withLock { $0 = false }
        await device.restart(); await device.settle(); await check()
        for name in ["ada", "grace"] {
            let who = name == "ada" ? World.ada : World.grace
            await device.app.forceOut()
            await device.app.signIn(name); await device.app.directory.load(workspace: "team")
            _ = await until { device.files.filter { $0.authorId == who }.allSatisfy { $0.searchUntil == nil } }
            let stored = Set(await device.server.storedKeys)
            let seen = Set(World.channels.keys.flatMap { device.app.everything($0) }.map(\.message.clientMsgId))
            let want = Set(written.filter { $0.author == who && !gone.contains($0.key) && !unsure.contains($0.key) && !stored.contains($0.key) }.map(\.key))
            #expect(want.isSubset(of: seen), "LOST at end seed \(seed) \(marksWork) \(name): \(log.joined(separator: " "))")
            if marksWork { #expect(seen.isDisjoint(with: gone), "BACK seed \(seed) \(name): \(log.joined(separator: " "))") }
        }
        await device.app.forceOut()
        await device.app.signIn("ada"); await device.app.signOut(); await device.app.signIn("grace"); await device.app.signOut()
        #expect(names().isEmpty, "left: \(names())")
    }
}
