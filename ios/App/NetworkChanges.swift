import Foundation
import Network

/// Changes of the device's network path (UL-506): a new interface or the network coming back.
/// The first path, reported at once, is skipped: only changes count.
enum NetworkChanges {
    static func stream() -> AsyncStream<Void> {
        // Only the latest change matters: a handover's burst becomes one reconnect.
        AsyncStream(bufferingPolicy: .bufferingNewest(1)) { continuation in
            let monitor = NWPathMonitor()
            let state = PathState()
            monitor.pathUpdateHandler = { path in
                if state.changed(to: path) { continuation.yield() }
            }
            continuation.onTermination = { _ in monitor.cancel() }
            monitor.start(queue: DispatchQueue(label: "network-changes"))
        }
    }
}

/// The last path seen, on the monitor's own serial queue only.
private final class PathState: @unchecked Sendable {
    private var last: (status: NWPath.Status, interfaces: [NWInterface.InterfaceType])?

    func changed(to path: NWPath) -> Bool {
        let interfaces = path.availableInterfaces.map(\.type)
        let now = (status: path.status, interfaces: interfaces)
        defer { last = now }
        guard let last else { return false }
        return last.status != now.status || last.interfaces != now.interfaces
    }
}
