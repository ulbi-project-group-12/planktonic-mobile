import AppCore
import SwiftUI

/// Shown instead of the app once the api says this version is below the minimum (UL-493). Nothing
/// else is reachable from here: the api would refuse every request with 426 anyway.
struct UpdateRequiredView: View {
    let requirement: UpdateRequirement
    @Environment(\.openURL) private var openURL

    var body: some View {
        VStack(spacing: 24) {
            Spacer()
            BrandHeader(markSize: 72)
            VStack(spacing: 12) {
                Text("Update required")
                    .font(.title2.bold())
                Text("This version is no longer supported. Install version \(requirement.minVersion.description) or later to continue.")
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            if let storeURL = requirement.storeURL {
                Button {
                    openURL(storeURL)
                } label: {
                    Text("Update")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
            } else {
                Text("The update will be available in the App Store soon.")
                    .font(.footnote)
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(24)
    }
}

#Preview {
    UpdateRequiredView(
        requirement: UpdateRequirement(
            minVersion: AppVersion(major: 1, minor: 10, patch: 0),
            storeURL: URL(string: "https://apps.apple.com/app/id0000000000")))
}
