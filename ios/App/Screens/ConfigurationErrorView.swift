import AppCore
import SwiftUI

/// A build that cannot know its server, such as a staging or prod build made without APP_DOMAIN.
/// Only a developer sees it, so the detail is the raw reason.
struct ConfigurationErrorView: View {
    let failure: AppConfiguration.Failure

    var body: some View {
        ContentUnavailableView {
            Label("This build is not configured", systemImage: "wrench.and.screwdriver")
        } description: {
            Text(verbatim: String(describing: failure))
        }
    }
}

#Preview {
    ConfigurationErrorView(failure: .domainMissing(.prod))
}
