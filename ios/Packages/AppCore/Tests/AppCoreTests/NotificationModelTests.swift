import Foundation
import Testing

@testable import AppCore

/// The notification centre in any order of questions, answers, losses, returns, connects, taps, workspace switches and sign-ins
/// (UL-670), and of events, markings and readings on another device (UL-1004), against a server that knows who may see what and
/// what was read, and a shell that follows a switch late.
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
    /// By events and lists of this sign-in.
    var told: [Loss] = []
    var connectedAt: (order: Int, time: ContinuousClock.Instant)?
    var isDown = false
    var connections = 0
    var loads = 0
    var tap: Tap?
    var opened = 0
    var place = ""
    /// The moment of the newest page that the server has made for this sign-in.
    var signedInAt = 0

    /// An event on its way: of this connection, or it is lost.
    var coming: [String] = []
    /// The rows of which this sign-in was told by an event, and the ones that one told to be read.
    var toldNew: Set<String> = []
    var toldRead: Set<String> = []
    /// What the number may be: an answer to this sign-in.
    var countsBefore = 0
    /// Requests for the number that may go out without a connection: one for each thing that the reader did.
    var asksWhileDown = 0
    var refreshes = 0
    /// What there was when the reader last pressed "Read all", and what they marked.
    var pressed: Set<String> = []
    /// Nothing was here then.
    var isPressedBlind = false
    /// What had been said when no failure was shown last, and when one was.
    var saidBefore = 0
    var lastShown: (said: Int, marks: Int)?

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
        world.connect()
        _ = await world.settle()
        world.server.events = [:]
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
            // Between two rows only one can be missing that no event has told of.
            try check(
                zip(numbers, numbers.dropFirst()).allSatisfy { above, below in
                    above > below && stored[(below + 1)..<above].allSatisfy { !toldNew.contains($0.id) }
                }, "a double, a gap or a wrong order: \(numbers)")
            for (row, number) in zip(rows, numbers) {
                let item = stored[number]
                try check(!row.isUnread || !toldRead.contains(row.id), "unread again: \(row)")
                let isCovered = world.server.upTo[account].map { world.server.createdAt(item) < $0 } == true
                try check(row.isUnread || world.server.isRead(item, account) || isCovered, "read by nobody: \(row)")
            }
            for (row, number) in zip(rows, numbers) where !row.text.isHidden {
                let moment = stamp(row.text)
                try check(!isLost(stored[number], since: moment ?? world.server.listedAt), "shown though it is lost: \(row)")
                if let connectedAt, world.clock.now >= connectedAt.time + NotificationCenterStore.confirmLimit {
                    try check((moment ?? world.server.listedAt) > connectedAt.order, "older than the connect: \(row)")
                }
                if let moment { try check(moment > signedInAt || signedInAt == 0 || account == "a", "of another sign-in") }
            }
        }
        let counts = (world.server.counts[account] ?? []).dropFirst(countsBefore)
        try check(world.center.unreadCount.map(counts.contains) != false, "not the server's number: \(world.center.unreadCount ?? -1)")
        try check(world.server.held.count { $0.path == NotificationServer.number } < 2, "two requests for the number")
        if isDown { try check(asksWhileDown >= 0, "asks for the number without a connection") }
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

    /// An event or a list says so.
    func tell(_ place: String) {
        told.append(Loss(place: place, at: SavedOrder.next()))
        let parts = place.split(separator: "/").map(String.init)
        if parts.count == 2 {
            world.directory.projectLost(parts[1], world.directory.ticket(for: parts[0])!)
        } else {
            world.directory.forget(channels: [place])
        }
    }

    /// What the server has refused to this sign-in, whoever had asked, and what it was told.
    var heard: [Loss] {
        told + world.server.refusals.filter { $0.account == account && $0.askedAt > signedInAt }.map { Loss(place: $0.place, at: $0.at) }
    }

    /// Another screen asks for something; the answer is held like all others.
    func ask() {
        let directory = world.directory
        let slug = directory.workspaceSlug ?? "team"
        let project = NotificationPlaces.projects[slug]!.randomElement(using: &random)!
        let route = TaskRoute(projectKey: project, taskKey: "\(project)-1")
        let channel = places.filter { !$0.contains("/") && $0.count > 4 }.randomElement(using: &random)!
        let what = Int.random(in: 0..<8, using: &random)
        log.append("asks \(what) \(slug)/\(project) \(channel.suffix(2))")
        switch what {
        case 0: directory.tasks?.readCard(route)
        case 1: directory.tasks?.readList(project)
        case 2: directory.tasks?.myWork.refresh()
        case 3:
            let isHere = NotificationPlaces.home(of: channel).slug == slug
            let feed = directory.feed(for: isHere ? channel : NotificationPlaces.channels["\(slug)/\(project)"]!, authorID: NotificationPlaces.me)
            Task { _ = await feed?.loadLatest() }
        case 4:
            let original = ForwardedOriginal(messageID: NotificationPlaces.uuid(5), channelID: channel, body: "", createdAt: .now)
            Task { await directory.openOriginal(original, navigation: AppNavigation()) }
        case 5: load(slug)
        case 6:
            guard let form = directory.tasks.map({ NewTask(store: $0, projectKey: project, clock: world.clock) }) else { return }
            form.title = "New"
            Task { _ = await form.submit(opening: AppNavigation()) }
        default: if let feed = directory.keptFeed(channel) { Task { await directory.retryClosed(feed) } }
        }
    }

    /// What the server has sent goes on its way, or is lost without a connection.
    func send() {
        if !isDown { coming += world.server.events[account] ?? [] }
        world.server.events = [:]
    }

    func cutOff() {
        send()
        coming = []
    }

    /// Mostly in the order of the server; some come twice, and some never.
    func hearOne() {
        guard !coming.isEmpty else { return }
        let index = Int.random(in: 0..<3, using: &random) > 0 ? 0 : coming.indices.randomElement(using: &random)!
        let event = coming[index]
        let fate = Int.random(in: 0..<10, using: &random)
        if fate > 1 { coming.remove(at: index) }
        log.append("event \(event.prefix(90)) \(fate == 0 ? "lost" : fate == 1 ? "and once more later" : "")")
        if fate == 0 { return _ = coming.remove(at: index) }
        world.hear(event)
        let ids = (world.server.items[account] ?? []).map(\.id)
        if event.contains("notification:new") { toldNew.formUnion(ids.filter { event.contains("{\"id\":\"\($0)\",\"type\"") }) }
        if event.contains("readAt"), event.contains("notification:read") { toldRead.formUnion(ids.filter(event.contains)) }
    }

    /// "Try again" shows only when it has something to do.
    func tryAgain() throws {
        let (isShown, unread) = (world.center.readFailed, world.rows.count(where: \.isUnread))
        world.center.retryRead()
        try check(!isShown || world.center.isReadingAll || world.rows.count(where: \.isUnread) < unread, "\"Try again\" does nothing")
    }

    /// The reader marks, or somebody reads on another device.
    func readSomething() async throws {
        let server = world.server
        switch Int.random(in: 0..<10, using: &random) {
        case 0..<4:
            let rows = world.rows.filter(\.isUnread)
            guard let row = (rows.isEmpty ? world.rows : rows).randomElement(using: &random) else { return }
            log.append("marks \(row.id.suffix(3))")
            world.center.markRead(row.id)
            guard !isDown, Int.random(in: 0..<4, using: &random) == 0 else { return }
            log.append("connects again, and the rows go")
            connect()
            try await rest()
            world.clock.advance(by: .seconds(2))
        case 4..<6:
            if Int.random(in: 0..<3, using: &random) == 0, let last = server.items[account]!.last {
                log.append("elsewhere reads all but \(last.id.suffix(3))")
                for item in server.items[account]! where item.id != last.id { server.markRead(item.id, account) }
            }
            log.append("reads all")
            world.center.readAll()
        case 6:
            log.append("marks again")
            try tryAgain()
        case 7..<9:
            guard let item = server.items[account]!.randomElement(using: &random) else { return }
            log.append("elsewhere reads \(item.id.suffix(3))")
            server.markRead(item.id, account)
        default:
            log.append("elsewhere reads all")
            server.markAllRead(account)
        }
    }

    var marksSent: Int { world.server.count(NotificationServer.read) + world.server.count(NotificationServer.readAll) }

    /// Each shown failure was said once.
    func checkSaid() throws {
        let said = world.center.readFailures
        guard world.center.readFailed else {
            if world.center.rows != nil { saidBefore = said }
            return
        }
        try check(said > saidBefore, "a failure that was not said")
        if let last = lastShown, last.marks == marksSent { try check(said == last.said, "a failure said again") }
        // One that is still out may fail without a new request.
        lastShown = world.server.held.contains { $0.path.hasPrefix("/api/read-") } ? nil : (said, marksSent)
    }

    /// A shown failure concerns a row that was there when the press was made.
    func checkFailure(atRest: Bool = false) throws {
        guard world.center.readFailed else { return }
        if atRest {
            let stored = world.server.items[account]!
            try check(
                stored.contains { !world.server.isRead($0, account) && pressed.contains($0.id) }, "a failure of nothing that was pressed: rows \(world.rows.map { ($0.id.suffix(3), $0.isUnread) }), older \(world.center.hasOlder), number \(world.center.unreadCount ?? -1), "
                    + "unread \(stored.filter { !world.server.isRead($0, account) }.map { $0.id.suffix(3) }), pressed \(pressed.map { $0.suffix(3) }.sorted())")
        } else if let rows = world.center.rows, !world.center.hasOlder, world.center.unreadCount ?? 0 <= rows.count(where: \.isUnread) {
            try check(rows.contains { $0.isUnread && pressed.contains($0.id) }, "a failure of a row that came later")
        }
    }

    func step() async throws {
        let server = world.server
        let (wasReadingAll, wasUnread) = (world.center.isReadingAll, Set(world.rows.filter(\.isUnread).map(\.id)))
        let before = (isDown: isDown, asks: server.count(NotificationServer.number), sent: sent)
        try await act()
        if !world.center.readFailed, world.center.rows != nil || world.center.isReadingAll { saidBefore = world.center.readFailures }
        if world.center.isReadingAll, !wasReadingAll {
            pressed = Set(server.items[account]!.map(\.id))
            isPressedBlind = world.center.rows == nil
        }
        // Marked one by one, or read: then it is in no failure.
        pressed.formUnion(wasUnread.subtracting(world.rows.filter(\.isUnread).map(\.id)))
        try await rest()
        // Nothing was here then: the list that comes while it is out tells.
        if isPressedBlind, world.center.isReadingAll || wasReadingAll { pressed.formUnion(server.items[account]!.map(\.id)) }
        send()
        if isDown, before.isDown {
            asksWhileDown += sent - before.sent - (server.count(NotificationServer.number) - before.asks)
        } else {
            // What the reader did before the connection went may still go out.
            asksWhileDown = 2 + server.held.count { $0.path.hasPrefix("/api/read-") }
        }
        try checkAll()
        try checkFailure()
        try checkSaid()
    }

    /// All that the reader did and that asks for the number: a marking asks with its answer.
    var sent: Int { refreshes + world.server.count(NotificationServer.read) + world.server.count(NotificationServer.readAll) }

    func act() async throws {
        let server = world.server
        switch Int.random(in: 0..<125, using: &random) {
        case 100..<114: hearOne()
        case 114..<125: try await readSomething()
        case 0..<38:
            guard let one = server.held.randomElement(using: &random) else { return }
            let isRead = Int.random(in: 0..<(one.path.hasPrefix("/api/read-") ? 2 : 5), using: &random) > 0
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
        case 48..<50:
            let place = places.filter { $0 != "team" && $0 != "side" }.randomElement(using: &random)!
            log.append("hears of \(place)")
            tell(place)
        case 50..<54:
            ask()
            if Bool.random(using: &random) { ask() }
        case 54..<58:
            log.append("something new")
            world.store([NotificationWorld.everything.randomElement(using: &random)!], for: account)
        case 58..<63:
            log.append("refresh")
            refreshes += 1
            world.center.refresh()
        case 63..<69:
            log.append("older")
            world.center.showOlder()
        case 69..<72:
            log.append("off and on screen")
            refreshes += 1
            world.center.disappear(in: world.window)
            if Bool.random(using: &random) { connect() }
            world.center.appear(in: world.window)
        case 72..<77:
            log.append(isDown ? "connects" : "disconnects")
            if isDown {
                connect()
            } else {
                cutOff()
                world.disconnect()
                isDown = true
            }
        case 77..<82:
            log.append("time goes by")
            try await rest()
            world.clock.advance(by: [.milliseconds(300), .seconds(1), .seconds(2), .seconds(11)].randomElement(using: &random)!)
        case 82..<91:
            guard let row = world.rows.randomElement(using: &random) else { return }
            log.append("tap \(row.id.suffix(3)) \(row.text)")
            // The row that is being opened may have lost its place meanwhile: a second tap of it changes nothing, and the lookup says so.
            if row.target == nil, world.opening.openingID != row.id {
                tap = nil
                world.opening.open(row)
                return try check(world.opening.openingID == nil && world.opening.failure == nil, "an earlier tap goes on")
            }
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
            cutOff()
            account = account == "a" ? "b" : "a"
            wish()
            world.signIn(account)
            (told, connectedAt, tap, opened, signedInAt) = ([], nil, nil, 0, SavedOrder.next())
            (pressed, isPressedBlind, saidBefore, lastShown) = ([], false, 0, nil)
            (toldNew, toldRead, countsBefore) = ([], [], server.counts[account]?.count ?? 0)
            refreshes += 1
            world.show()
            load(world.workspaces.currentSlug ?? "team")
        }
    }

    /// The catch-up loads the lists, however long that takes, and only then tells the feeds.
    func connect() {
        cutOff()
        world.disconnect()
        isDown = false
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
            if !lost.isEmpty { told.append(Loss(place: lost, at: at)) }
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
        cutOff()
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
        for _ in 0..<2 {
            world.clock.advance(by: .milliseconds(300))
            try await rest()
        }
        try checkFailure(atRest: true)
        try checkSaid()
        world.center.retryRead()
        for _ in 0..<2 {
            try await rest()
            world.clock.advance(by: .milliseconds(300))
        }
        try await rest()
        try check(world.isStill && !world.center.failed, "the last read did not end well")
        let ids = world.server.items[account]!.reversed().map(\.id)
        try check(!world.rows.isEmpty && world.rows.map(\.id) == Array(ids.prefix(world.rows.count)), "not the server's list")
        try check(world.hidden.isEmpty, "hidden though the reader sees it: \(world.hidden)")
        try check(world.server.count("/api/notifications") < 400, "asks too often: \(world.server.count("/api/notifications"))")
        let stored = world.server.items[account]!
        try check(world.center.unreadCount == world.server.unread(account), "not the number: \(world.center.unreadCount ?? -1)")
        try check(
            world.rows.allSatisfy { row in row.isUnread == !world.server.isRead(stored.first { $0.id == row.id }!, account) },
            "not what the server says is unread")
        try check(!world.center.readFailed && !world.center.isReadingAll, "a marking did not end")
        opened = world.opening.opened
        try checkAll()
        let asked = world.server.asked.count
        world.clock.advance(by: .seconds(3_600))
        try await rest()
        try check(world.server.asked.count == asked, "asks without a reason")
    }
}

private extension StoredNotification.About {
    var isMessage: Bool { if case .assigned = self { false } else { true } }
}
