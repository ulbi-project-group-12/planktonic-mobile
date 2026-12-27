import SwiftUI

/// The mark of somebody known to be online (UL-597). There is none for the others: they are offline, or it
/// is not known.
struct OnlineDot: View {
    @ScaledMetric(relativeTo: .body) private var size = 9

    var body: some View {
        Circle()
            .fill(.green)
            .frame(width: size, height: size)
            .accessibilityElement()
            .accessibilityLabel("Online")
    }
}

/// The title of a direct message. The dot keeps its place, so the name does not move when it comes and goes.
struct DirectMessageTitle: View {
    let name: String
    let online: Bool

    var body: some View {
        HStack(spacing: 6) {
            OnlineDot().opacity(online ? 1 : 0)
            Text(verbatim: name).font(.headline).lineLimit(1)
        }
        // As the bar's own title, which does not grow with the text size.
        .dynamicTypeSize(...DynamicTypeSize.large)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: name))
        .accessibilityValue(online ? Text("Online") : Text(verbatim: ""))
        .accessibilityAddTraits(.isHeader)
    }
}
