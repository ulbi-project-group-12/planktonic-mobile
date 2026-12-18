import AppCore
import SwiftUI

/// How a message row names where it lives: a project channel by its name, a conversation by
/// the directory's people, with the saved screen's fallbacks when the conversation is not listed.
@MainActor
enum MessageChannelLabel {
    static func title(
        kind: SavedMessage.ChannelKind, id: String, name: String?, directory: ChannelDirectory
    ) -> String {
        switch kind {
        case .publicChannel, .privateChannel:
            return "# " + (name ?? directory.title(for: id) ?? "")
        case .direct:
            return directory.title(for: id).flatMap { $0.isEmpty ? nil : $0 }
                ?? String(localized: "Direct message")
        case .group:
            return directory.title(for: id).flatMap { $0.isEmpty ? nil : $0 }
                ?? String(localized: "Group conversation")
        case .other:
            return (name ?? directory.title(for: id)).flatMap { $0.isEmpty ? nil : $0 }
                ?? String(localized: "Conversation")
        }
    }

    static func systemImage(_ kind: SavedMessage.ChannelKind) -> String {
        switch kind {
        case .publicChannel: "number"
        case .privateChannel: "lock"
        case .direct: "person"
        case .group: "person.2"
        case .other: "bubble.left"
        }
    }
}
