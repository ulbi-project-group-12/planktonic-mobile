import APIClient
import Foundation
import Observation

/// Who of one workspace is online now (UL-597): the snapshot read after every CONNECT, then
/// `presence:changed`. Known only while the events come; otherwise nobody is said to be online, and
/// nobody is ever said to be offline.
///
/// A failed read is not repeated before the next CONNECT.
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
    @ObservationIgnored private var refused = false

    private struct Reading {
        let number: Int
        /// Who came or went since its request was sent, by lowercased id.
        var changes: [String: Bool] = [:]
    }

    init(directory: ChannelDirectory, ticket: ChannelDirectory.RequestTicket) {
        (self.directory, self.ticket) = (directory, ticket)
    }

    var isReading: Bool { reading != nil }

    func isOnline(_ userID: String) -> Bool {
        directory?.isCurrent(ticket) == true && online?.contains(userID.lowercased()) == true
    }

    func load() {
        refused = false
        reads += 1
        let number = reads
        reading = Reading(number: number)
        Task { await read(number) }
    }

    private func read(_ number: Int) async {
        // The snapshot may be older than an event that came during the read: it is asked for once more.
        // What comes during that one is applied over it, or a busy workspace would be read without end.
        for isLast in [false, true] {
            reading?.changes = [:]
            let answer = try? await ticket.client.workspaceGetPresence(path: .init(slug: ticket.slug)).ok.body.json
            guard let current = reading, current.number == number, directory?.isCurrent(ticket) == true else { return }
            guard let answer else { return clear() }
            if !isLast, !current.changes.isEmpty { continue }
            var ids = Set(answer.onlineUserIds.map { $0.lowercased() })
            for (id, isOnline) in current.changes { Self.set(id, isOnline, in: &ids) }
            (online, reading) = (ids, nil)
            return
        }
    }

    /// `presence:changed`. Nothing is learned from it while the rest is unknown.
    func apply(userID: String, isOnline: Bool) {
        let id = userID.lowercased()
        reading?.changes[id] = isOnline
        guard var ids = online else { return }
        Self.set(id, isOnline, in: &ids)
        // Every row that asks is drawn again on a change.
        if ids != online { online = ids }
    }

    private static func set(_ id: String, _ isOnline: Bool, in ids: inout Set<String>) {
        if isOnline { ids.insert(id) } else { ids.remove(id) }
    }

    /// The events stopped: what was known is no longer so.
    func clear() { (online, reading) = (nil, nil) }

    /// The server refused the workspace: the events about its people stop too.
    func refuse() {
        refused = true
        clear()
    }

    /// The workspace's lists were read. The events about the people [gone] from it no longer come, so what is
    /// known of them would be out of date if they returned.
    func listsLoaded(gone: [String], isLive: Bool) {
        for id in gone where online?.contains(id.lowercased()) == true { online?.remove(id.lowercased()) }
        if refused, isLive { load() }
    }
}
