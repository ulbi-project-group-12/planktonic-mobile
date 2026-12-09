import SwiftUI

/// Entry point. The screens arrive with UL-498 (app skeleton); this target only proves the
/// toolchain builds.
@main
struct MobileApp: App {
    var body: some Scene {
        WindowGroup {
            RootView()
        }
    }
}

struct RootView: View {
    /// The display name comes from the build settings (Config/Product.xcconfig), never a literal.
    private let displayName =
        Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String ?? ""

    var body: some View {
        Text(displayName)
            .font(.largeTitle)
    }
}

#Preview {
    RootView()
}
