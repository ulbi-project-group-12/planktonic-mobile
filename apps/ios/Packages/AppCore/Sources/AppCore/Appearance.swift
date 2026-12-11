import SwiftUI

/// The theme the user picked in Settings. `system` follows the device's light or dark mode.
public enum Appearance: String, CaseIterable, Identifiable, Sendable {
    case system
    case light
    case dark

    /// The `@AppStorage` key the choice is kept under.
    public static let storageKey = "appearance"

    public var id: String { rawValue }

    /// For `.preferredColorScheme`: nil hands the choice back to the system.
    public var colorScheme: ColorScheme? {
        switch self {
        case .system: nil
        case .light: .light
        case .dark: .dark
        }
    }
}
