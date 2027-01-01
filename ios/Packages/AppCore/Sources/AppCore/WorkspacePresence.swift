import APIClient
import Foundation
import Observation

/// Who of one workspace is online now (UL-597): the snapshot read after every CONNECT, then
/// `presence:changed`. Known only while the events come; otherwise nobody is said to be online, and
/// nobody is ever said to be offline.
///
/// What was asked for or heard later wins (`SavedOrder`). A failed read is repeated once, when a catch-up that
/// had failed as well is through, then by the next CONNECT; after a 403 or 404, once the server has answered a
/// list that was asked for later.
@MainActor
@Observable
final class WorkspacePresence {
    /// Lowercased ids; nil while unknown.
    private(set) var online: Set<String>?

    private weak var directory: ChannelDirectory?
    private let ticket: ChannelDirectory.RequestTicket
    /// The read that is out; an answer of another one is dropped.
    @ObservationIgnored private var reading: Reading?
    @ObservationIgnored private var reads = 0
    /// What is known of one person beside the snapshots, by lowercased id. It goes over those asked for before.
    @ObservationIgnored private var news: [String: News] = [:]
    /// When the snapshot behind `online` was asked for.
    @ObservationIgnored private var snapshotAsked = 0
    /// When the newest question that found the reader in the workspace was asked.
    @ObservationIgnored private var admittedAt = 0
    /// The same of the last refusal, until the workspace is known to be back.
    @ObservationIgnored private var refusedAt: Int?
    /// The one `retry` of this connection is used up.
    @ObservationIgnored private var hasRetried = false

    private struct Reading {
        let number: Int
        /// When its last request went out.
        var askedAt: Int
        /// `retry` came meanwhile: it counts if this read fails.
        var isServerBack = false
    }

    private struct News {
        let isOnline: Bool
        let at: Int
        /// Heard, not concluded from a list.
        let isEvent: Bool
    }

    init(directory: ChannelDirectory, ticket: ChannelDirectory.RequestTicket) {
        (self.directory, self.ticket) = (directory, ticket)
    }

    var isReading: Bool { reading != nil }

    func isOnline(_ userID: String) -> Bool {
        directory?.isCurrent(ticket) == true && directory?.maySpeak(askedAt: snapshotAsked) == true && online?.contains(userID.lowercased()) == true
    }

    func load() {
        reads += 1
        let number = reads
        reading = Reading(number: number, askedAt: SavedOrder.next())
        Task { await read(number) }
    }

    /// The server answers again. A read that is out answers first.
    func retry() {
        guard reading == nil else {
            reading?.isServerBack = true
            return
        }
        guard online == nil, refusedAt == nil, !hasRetried else { return }
        hasRetried = true
        load()
    }

    private func read(_ number: Int) async {
        // The snapshot may be older than an event that came during the read: it is asked for once more.
        // What comes during that one is applied over it, or a busy workspace would be read without end.
        for isLast in [false, true] {
            guard isWaited(number) else { return }
            let askedAt = SavedOrder.next()
            reading?.askedAt = askedAt
            let answer: Set<String>
            do {
                let body = try await ticket.client.workspaceGetPresence(path: .init(slug: ticket.slug)).ok.body.json
                answer = Set(body.onlineUserIds.map { $0.lowercased() })
            } catch {
                guard isWaited(number) else {
                    // Nobody waits for the people now, but a refusal is of the whole workspace.
                    if ChannelDirectory.isRefusal(error) { directory?.workspaceRefused(to: ticket, askedAt: askedAt) }
                    return
                }
                let isServerBack = reading?.isServerBack == true
                forget()
                if ChannelDirectory.isRefusal(error) {
                    refusedAt = askedAt
                    directory?.workspaceRefused(to: ticket, askedAt: askedAt)
                    // A list asked for later has said that the reader is in.
                    if admittedAt > askedAt { load() }
                } else if isServerBack {
                    retry()
                }
                return
            }
            guard isWaited(number) else { return }
            admittedAt = max(admittedAt, askedAt)
            if !isLast, news.values.contains(where: { $0.isEvent && $0.at > askedAt }) { continue }
            news = news.filter { $0.value.at > askedAt }
            let came = news.filter(\.value.isOnline).keys
            (online, snapshotAsked) = (answer.subtracting(news.keys).union(came), askedAt)
            (reading, refusedAt) = (nil, nil)
            return
        }
    }

    private func isWaited(_ number: Int) -> Bool {
        reading?.number == number && directory?.isCurrent(ticket) == true
    }

    /// `presence:changed`. Nothing is learned from it while the rest is unknown.
    func apply(userID: String, isOnline: Bool) {
        learn(userID, News(isOnline: isOnline, at: SavedOrder.next(), isEvent: true))
    }

    private func learn(_ userID: String, _ new: News) {
        let id = userID.lowercased()
        if let known = news[id], known.at > new.at { return }
        news[id] = new
        guard new.at > snapshotAsked else { return }
        if new.isOnline { online?.insert(id) } else { online?.remove(id) }
    }

    /// The connection is over, and what was known with it.
    func disconnected() {
        hasRetried = false
        forget()
    }

    private func forget() { (online, reading) = (nil, nil) }

    /// The server refused the lists asked for at [askedAt]: the events about the workspace's people stop too.
    func listsRefused(askedAt: Int) {
        guard askedAt > admittedAt else { return }
        // A snapshot asked for later may still say that the reader is in.
        if (reading?.askedAt ?? 0) < askedAt { forget() }
        refusedAt = askedAt
    }

    /// A list asked for at [askedAt] names [people] as gone from the workspace. The events about them no longer
    /// come, so what is known of them would be out of date if they returned.
    func peopleGone(_ people: [String], askedAt: Int) {
        for id in people { learn(id, News(isOnline: false, at: askedAt, isEvent: false)) }
    }

    /// The lists asked for at [askedAt] were read, all of them.
    func listsLoaded(gone: [String], askedAt: Int, isLive: Bool) {
        admittedAt = max(admittedAt, askedAt)
        peopleGone(gone, askedAt: askedAt)
        // Asked for before the last refusal was heard, it says nothing now.
        let isOutdated = directory?.isRefused == false && directory?.maySpeak(askedAt: reading?.askedAt ?? snapshotAsked) == false
        guard isOutdated || refusedAt.map({ $0 < askedAt }) == true else { return }
        refusedAt = nil
        // Any other read that is out answers for itself.
        if isLive, reading == nil || isOutdated { load() }
    }
}
