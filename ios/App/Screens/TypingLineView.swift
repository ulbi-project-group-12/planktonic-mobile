import AppCore
import SwiftUI

/// "Ann is typing…" above the field of a channel (UL-986). Its height is that of one line of its font, whoever types
/// and whatever their names are, so the feed does not move; words that do not fit get smaller, then are cut.
struct TypingLineView: View {
    let feed: MessageFeed
    /// The reader has this feed before them: VoiceOver may say who began.
    let speaks: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        let typists = feed.typists
        Text(verbatim: " ")
            .hidden()
            .frame(maxWidth: .infinity)
            .overlay(alignment: .leading) {
                if let line = TypingLine(typists.map(\.name)) {
                    Text(verbatim: Self.text(of: line))
                        .minimumScaleFactor(0.5)
                        .transition(.opacity)
                }
            }
            .font(.caption)
            .lineLimit(1)
            .foregroundStyle(.secondary)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: typists.isEmpty)
            .onChange(of: typists) { old, _ in
                guard speaks, let line = TypingLine(feed.typistsToSpeak(after: old)) else { return }
                var words = AttributedString(Self.text(of: line))
                // After what VoiceOver is saying, never over it.
                words.accessibilitySpeechAnnouncementPriority = .low
                AccessibilityNotification.Announcement(words).post()
            }
    }

    private static func text(of line: TypingLine) -> String {
        switch line {
        case .one(let name): String(localized: "\(name) is typing…")
        case .two(let first, let second): String(localized: "\(first) and \(second) are typing…")
        case .many(let first, let second, let others):
            String(localized: "\(first), \(second) and \(others) others are typing…")
        }
    }
}
