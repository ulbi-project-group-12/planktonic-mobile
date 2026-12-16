import Foundation
import UserNotifications

enum BadgeAuthorization: Sendable {
    case authorized
    case notDetermined
    case denied
}

/// One coalescing writer for the launcher badge: only the newest count is ever applied, however
/// many updates race. The badge permission is asked once, on the first write; a refusal simply
/// keeps the icon clean.
public actor AppBadgeUpdater {
    public static let shared = AppBadgeUpdater(
        authorization: {
            switch await UNUserNotificationCenter.current().notificationSettings().authorizationStatus {
            case .authorized: return .authorized
            case .notDetermined: return .notDetermined
            default: return .denied
            }
        },
        requestAuthorization: {
            _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.badge])
        },
        write: { count in
            try? await UNUserNotificationCenter.current().setBadgeCount(count)
        })

    private var latest: Int?
    private var writing = false
    private let authorization: @Sendable () async -> BadgeAuthorization
    private let requestAuthorization: @Sendable () async -> Void
    private let write: @Sendable (Int) async -> Void

    init(
        authorization: @escaping @Sendable () async -> BadgeAuthorization,
        requestAuthorization: @escaping @Sendable () async -> Void,
        write: @escaping @Sendable (Int) async -> Void
    ) {
        self.authorization = authorization
        self.requestAuthorization = requestAuthorization
        self.write = write
    }

    public func set(_ count: Int) {
        latest = count
        guard !writing else { return }
        writing = true
        Task { await self.writeLoop() }
    }

    private func writeLoop() async {
        while let count = latest {
            latest = nil
            var status = await authorization()
            // Counts are the product's reason to ask. A signed-out zero is only cleanup and
            // must not put a system prompt in front of a signed-out user.
            if status == .notDetermined, count != 0 {
                await requestAuthorization()
                status = await authorization()
            }
            if status == .authorized {
                await write(count)
            }
        }
        writing = false
        // A count that arrived between the last read and the flag reset starts a new loop.
        if let latest { set(latest) }
    }
}
