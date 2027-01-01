import Foundation
import Testing

@testable import AppCore

/// The notification centre in any order of questions, answers, losses, returns, connects, taps, workspace switches and sign-ins
/// (UL-670), against a server that knows who may see what, and a shell that follows a switch late.
@MainActor
struct NotificationModelTests {
    /// More with `NOTIFICATION_SEEDS=5000 swift test --filter NotificationModel`.
    nonisolated static let seeds = ProcessInfo.processInfo.environment["NOTIFICATION_SEEDS"].flatMap(UInt64.init) ?? 80
    nonisolated static let from = ProcessInfo.processInfo.environment["NOTIFICATION_FROM"].flatMap(UInt64.init) ?? 0

    @Test(arguments: from..<from + seeds) func whatIsShownAndOpenedIsTrue(seed: UInt64) async throws {
        let model = NotificationModel(seed: seed)
        try await model.start()
        for _ in 0..<45 { try await model.step() }
        try await model.finish()
    }
}

@MainActor
private final class NotificationModel {
    struct Failed: Error {}
    struct Tap {
        let item: StoredNotification
        let at: Int
        let opened: Int
        var isOver = false
    }
    struct Loss {
        let place: String
        let at: Int
    }

    let seed: UInt64
    let world = NotificationWorld()
    var random: SeededRandom
    var log: [String] = []
    var account = "a"
    /// Heard by this sign-in, in the order of the moments.
    var heard: [Loss] = []
    var connectedAt: (order: Int, time: ContinuousClock.Instant)?
    var isDown = false
    var connections = 0
    var loads = 0
    var tap: Tap?
    var opened = 0
    var place = ""
    /// The moment of the newest page that the server has made for this sign-in.
    var signedInAt = 0

    init(seed: UInt64) {
        self.seed = seed
        random = SeededRandom(mixing: seed)
    }

    func check(_ holds: Bool, _ what: @autoclosure () -> String) throws {
        if holds { return }
        Issue.record("seed \(seed): \(what())\n\(log.joined(separator: "\n"))")
        throw Failed()
    }

    func start() async throws {
        world.server.pageSize = 3
        for account in ["a", "b"] {
            for _ in 0..<7 { world.store([NotificationWorld.everything.randomElement(using: &random)!], for: account) }
        }
        await world.workspaces.load()
        world.workspaces.enter("team")
        await world.follow()
        world.show()
        _ = await world.settle()
        world.server.holds = { _ in true }
        (place, signedInAt) = (shown, SavedOrder.next())
    }

    // MARK: what a person may see

    /// What is open now.
    var shown: String {
        let navigation = world.navigation
        return "\(navigation.section) \(navigation.channelID ?? "-") \(navigation.thread?.rootID ?? "-") \(navigation.tasksPath)"
    }

    func isLost(_ item: StoredNotification, since moment: Int) -> Bool {
        heard.contains { loss in
            guard loss.at > moment else { return false }
            guard let place = item.place else { return true }
            return loss.place == place.slug || loss.place == "\(place.slug)/\(place.project ?? "")" || loss.place == place.channel
        }
    }

    /// The moment of the page that a text came with.
    func stamp(_ text: NotificationText) -> Int? {
        let name: String? = switch text {
        case .mention(_, let channel), .replies(_, let channel): channel
        case .taskAssigned(_, _, let title), .review(_, _, let title): title
        default: nil
        }
        return name.flatMap { Int($0.split { !$0.isNumber }.last ?? "") }
    }

    func checkAll() throws {
        let stored = world.server.items[account] ?? []
        if let rows = world.center.rows {
            let numbers = rows.compactMap { row in stored.firstIndex { $0.id == row.id } }
            try check(numbers.count == rows.count, "a row of another account")
            try check(zip(numbers, numbers.dropFirst()).allSatisfy { $0 == $1 + 1 }, "a double, a gap or a wrong order: \(numbers)")
            for (row, number) in zip(rows, numbers) where !row.text.isHidden {
                let moment = stamp(row.text)
                try check(!isLost(stored[number], since: moment ?? world.server.listedAt), "shown though it is lost: \(row)")
                if let connectedAt, world.clock.now >= connectedAt.time + NotificationCenterStore.confirmLimit {
                    try check((moment ?? world.server.listedAt) > connectedAt.order, "older than the connect: \(row)")
                }
                if let moment { try check(moment > signedInAt || signedInAt == 0 || account == "a", "of another sign-in") }
            }
        }
        if world.opening.opened != opened {
            opened = world.opening.opened
            guard let tap, !tap.isOver else { return try check(false, "opened without a wish") }
            self.tap = nil
            try check(!isLost(tap.item, since: tap.at), "opened though it is lost")
            let about = tap.item.about
            let expected: String
            switch about {
            case .mention(let channel): expected = "chats \(channel) - []"
            case .reply(let channel), .replies(let channel): expected = "chats \(channel) \(tap.item.rootID) []"
            case .assigned(_, let project):
                let isHere = world.navigation.channelID
                expected = "tasks \(isHere ?? "-") \(world.navigation.thread?.rootID ?? "-") \([TaskRoute(projectKey: project, taskKey: "\(project)-1")])"
            case .standup, .review: return try check(false, "a row without a place opened")
            }
            // What was open in the other section of the same workspace stays there.
            try check(shown == expected || about.isMessage && shown.hasPrefix(expected.dropLast(2)), "\(shown) instead of \(expected)")
            let slug = tap.item.place!.slug
            try check(world.workspaces.currentSlug == slug && world.directory.workspaceSlug == slug, "another workspace is open")
        } else {
            try check(shown == place, "\(shown) was opened by nobody, after \(place)")
        }
        place = shown
    }

    // MARK: the steps

    /// Everything that is on its way has come to the server, and what an answer starts has started.
    func rest() async throws {
        var (last, same) = ([-1], 0)
        for turn in 0..<4_000 {
            for _ in 0..<6 { await Task.yield() }
            if turn % 2 == 1 { try? await Task.sleep(for: .microseconds(50)) }
            let server = world.server
            let now = [server.asked.count, server.held.count, world.clock.waiting, world.opening.opened, loads]
            let waits = !world.center.isReading && !world.center.isReadingOlder || server.isHeld("/api/notifications")
            let looks = world.opening.openingID == nil || server.isHeld("aroundMessageId") || server.isHeld("/tasks/") || server.isHeld("/api/workspaces")
            (last, same) = (now, now == last && waits && looks && (loads == 0 || !server.held.isEmpty) ? same + 1 : 0)
            if same == 3 { return }
        }
        let center = world.center!
        try check(
            false,
            "does not come to rest: reading \(center.isReading) \(center.isReadingOlder), opening \(world.opening.openingID ?? "-"), "
                + "loads \(loads), held \(world.server.held.map(\.path)), waiting \(world.clock.waiting)")
    }

    func load(_ slug: String) {
        loads += 1
        Task {
            await world.directory.load(workspace: slug)
            loads -= 1
        }
    }

    /// Something else that the reader wants.
    func wish() { tap?.isOver = true }

    var places: [String] {
        ["team", "side", "team/WEB", "team/API", "side/OPS"] + Array(NotificationPlaces.channels.values.sorted())
            + NotificationPlaces.direct.values.sorted()
    }

    func tell(_ place: String) async {
        heard.append(Loss(place: place, at: SavedOrder.next()))
        let directory = world.directory
        let askedAt = Int.random(in: 0...1, using: &random) == 0 ? 0 : SavedOrder.next()
        switch place {
        case "team", "side": directory.workspaceRefused(to: directory.ticket(for: place)!, askedAt: askedAt)
        case _ where place.contains("/"):
            let parts = place.split(separator: "/").map(String.init)
            directory.taskRefused(
                TaskRoute(projectKey: parts[1], taskKey: "\(parts[1])-1"), Bool.random(using: &random) ? .projectGone : .forbidden,
                askedAt: askedAt, directory.ticket(for: parts[0])!)
        default:
            if Bool.random(using: &random) { directory.noteRefused(place, askedAt: askedAt) } else { directory.forget(channels: [place]) }
        }
    }

    func step() async throws {
        let server = world.server
        switch Int.random(in: 0..<100, using: &random) {
        case 0..<38:
            guard let one = server.held.randomElement(using: &random) else { return }
            let isRead = Int.random(in: 0..<5, using: &random) > 0
            let failure = [(503, "{}"), (NotificationServer.offline, ""), (429, "{}"), (403, #"{"code":"auth.email_unverified"}"#)]
                .randomElement(using: &random)!
            log.append("answer \(one.path) \(isRead ? "" : "\(failure.0)")")
            server.release(one.path, as: isRead ? nil : failure)
        case 38..<46:
            let place = places.randomElement(using: &random)!
            let isLost = server.lost[account, default: []].contains(place)
            if isLost { server.lost[account]?.remove(place) } else { server.lost[account, default: []].insert(place) }
            log.append("\(isLost ? "regains" : "loses") \(place)")
        case 46..<48: loseAndReturn()
        case 48..<54:
            let place = places.randomElement(using: &random)!
            log.append("hears of \(place)")
            await tell(place)
        case 54..<58:
            log.append("something new")
            world.store([NotificationWorld.everything.randomElement(using: &random)!], for: account)
        case 58..<63:
            log.append("refresh")
            world.center.refresh()
        case 63..<69:
            log.append("older")
            world.center.showOlder()
        case 69..<72:
            log.append("off and on screen")
            world.center.disappear(in: world.window)
            if Bool.random(using: &random) { connect() }
            world.center.appear(in: world.window)
        case 72..<77:
            log.append(isDown ? "connects" : "disconnects")
            if isDown { connect() } else { world.disconnect() }
            isDown.toggle()
        case 77..<82:
            log.append("time goes by")
            try await rest()
            world.clock.advance(by: [.seconds(1), .seconds(2), .seconds(11)].randomElement(using: &random)!)
        case 82..<91:
            guard let row = world.rows.filter({ $0.target != nil }).randomElement(using: &random) else { return }
            log.append("tap \(row.id.suffix(3)) \(row.text)")
            if world.opening.openingID != row.id {
                let item = server.items[account]!.first { $0.id == row.id }!
                tap = Tap(item: item, at: SavedOrder.next(), opened: opened)
            }
            world.opening.open(row)
        case 91..<94:
            log.append("another wish")
            wish()
            if Bool.random(using: &random) { world.opening.cancel() } else { world.navigation.section = world.navigation.section == .search ? .chats : .search }
            place = shown
        case 94..<98:
            // The shell follows late, or the reader picks a workspace.
            if Bool.random(using: &random) {
                let slug = ["team", "side"].randomElement(using: &random)!
                log.append("picks \(slug)")
                // Also the one that is open, and before the shell has heard of it.
                wish()
                world.workspaces.enter(slug)
                break
            }
            log.append("the shell follows")
            let before = world.navigation.place
            world.navigation.shows(workspace: world.workspaces.currentSlug)
            if world.navigation.place != before { wish() }
            if let slug = world.workspaces.currentSlug { load(slug) }
            place = shown
        default:
            log.append("another account")
            account = account == "a" ? "b" : "a"
            wish()
            world.signIn(account)
            (heard, connectedAt, tap, opened, signedInAt) = ([], nil, nil, 0, SavedOrder.next())
            world.show()
            load(world.workspaces.currentSlug ?? "team")
        }
        try await rest()
        try checkAll()
    }

    /// The catch-up loads the lists, however long that takes, and only then tells the feeds.
    func connect() {
        world.disconnect()
        connectedAt = (SavedOrder.next(), world.clock.now)
        world.realtime.apply(.connected)
        connections += 1
        loads += 1
        let mine = connections
        Task {
            if let slug = world.directory.workspaceSlug { await world.directory.load(workspace: slug) }
            if mine == connections, !isDown { world.directory.noteReconnected() }
            loads -= 1
        }
    }

    /// Lists come without a place that the next ones have again.
    func loseAndReturn() {
        let places = places.filter { $0 != "team" && $0 != "side" }
        let place = places.randomElement(using: &random)!
        let slug = place.contains("/") ? String(place.prefix { $0 != "/" }) : NotificationPlaces.home(of: place).slug
        log.append("out of \(place) and back")
        let projects = NotificationPlaces.projects[slug]!
        let channels = NotificationPlaces.channels.filter { $0.key.hasPrefix(slug + "/") }.map(\.value) + [NotificationPlaces.direct[slug]!]
        for lost in ["", place, ""] {
            let at = SavedOrder.next()
            let listed = Set(projects.filter { "\(slug)/\($0)" != lost })
            // Without its project a channel is not in the lists either.
            let inside = Set(channels.filter { $0 != lost && (NotificationPlaces.home(of: $0).project.map(listed.contains) ?? true) })
            world.center.listed(slug, projects: listed, joined: listed, channels: inside, answeredAt: at)
            if !lost.isEmpty { heard.append(Loss(place: lost, at: at)) }
        }
    }

    func finish() async throws {
        log.append("all is well")
        world.server.lost = [:]
        world.server.holds = { _ in false }
        while world.server.isHolding { world.server.release() }
        try await rest()
        world.opening.cancel()
        wish()
        if isDown { world.connect() }
        isDown = false
        for slug in ["side", "team"] {
            world.workspaces.enter(slug)
            await world.follow()
        }
        world.clock.advance(by: .seconds(400))
        try await rest()
        await world.follow()
        place = shown
        world.center.appear(in: world.window)
        world.center.refresh()
        try await rest()
        try check(world.isStill && !world.center.failed, "the last read did not end well")
        let ids = world.server.items[account]!.reversed().map(\.id)
        try check(!world.rows.isEmpty && world.rows.map(\.id) == Array(ids.prefix(world.rows.count)), "not the server's list")
        try check(world.hidden.isEmpty, "hidden though the reader sees it: \(world.hidden)")
        try check(world.server.count("/api/notifications") < 250, "asks too often: \(world.server.count("/api/notifications"))")
        opened = world.opening.opened
        try checkAll()
    }
}

private extension StoredNotification.About {
    var isMessage: Bool { if case .assigned = self { false } else { true } }
}
