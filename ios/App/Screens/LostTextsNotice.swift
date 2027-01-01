import AppCore
import SwiftUI
import UIKit

/// What the person wrote in channels they have lost, to copy or to close (UL-1105). It names no channel: nothing of one is shown
/// after its loss.
struct LostTextsNotice: View {
    let lost: LostTexts
    /// Those told here, the oldest first.
    let texts: [LostText]
    /// The closed channel it stands in. Nil: the list of channels.
    var channelID: String?
    @State private var isOpen = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if !texts.isEmpty {
                if channelID == nil { Text("You have lost access to a channel.").font(.headline) }
                LostTextsSummary(texts: texts)
                if hasText {
                    DisclosureGroup("Show my text", isExpanded: $isOpen) {
                        VStack(alignment: .leading, spacing: 8) {
                            ForEach(typed) { text in
                                Text(verbatim: text.preview)
                                    .lineLimit(6)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .padding(8)
                                    .background(.quaternary, in: .rect(cornerRadius: 8))
                            }
                        }
                    }
                }
            }
            if let isDone = lost.copied(in: channelID) {
                if isDone {
                    Text("Text copied.")
                } else {
                    Text("Could not copy the text.").foregroundStyle(.red)
                }
            }
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { buttons }
                VStack(alignment: .leading, spacing: 8) { buttons }
            }
            .buttonStyle(.bordered)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
    }

    private var typed: [LostText] { texts.filter { !$0.preview.allSatisfy(\.isWhitespace) } }
    private var hasText: Bool { !typed.isEmpty }

    @ViewBuilder private var buttons: some View {
        if hasText {
            Button(action: copy) { Text("Copy my text").frame(minHeight: 30) }
                .frame(minHeight: 44)
        }
        Button {
            if texts.isEmpty { lost.closeCopied() } else { lost.close(texts) }
        } label: {
            Text("Close").frame(minHeight: 30)
        }
        .frame(minHeight: 44)
    }

    private func copy() {
        lost.copy(texts, in: channelID) { text in
            let board = UIPasteboard.general
            let before = board.changeCount
            board.string = text
            return board.changeCount != before
        }
        let word =
            lost.copied(in: channelID) == true ? String(localized: "Text copied.") : String(localized: "Could not copy the text.")
        AccessibilityNotification.Announcement(word).post()
    }
}

/// What became of them, in a sentence for each kind.
private struct LostTextsSummary: View {
    let texts: [LostText]

    var body: some View {
        let words = LostTextsWords(texts)
        if words.notSent > 0 { Text("\(words.notSent) messages of yours were not sent.") }
        if words.maySent > 0 { Text("\(words.maySent) messages of yours may not have been sent.") }
        if words.files == .not { Text("The attached files were not sent.") }
        if words.files == .maybe { Text("The attached files may not have been sent.") }
        if words.edit == .not { Text("Your edit was not saved.") }
        if words.edit == .maybe { Text("Your edit may not have been saved.") }
        if words.hasUnread { Text("Something you wrote there could not be read and was deleted.") }
    }
}

/// Tells VoiceOver that something was lost, wherever the reader is: the notice stands in the list of channels. After what it is
/// saying, never over it. What was there at the start is not news.
struct LostTextsAnnouncement: ViewModifier {
    let directory: ChannelDirectory

    func body(content: Content) -> some View {
        content.onChange(of: directory.lostTexts?.shown.map(\.id) ?? []) { old, new in
            guard directory.lostTexts?.isNews == true, !Set(new).subtracting(old).isEmpty else { return }
            var words = AttributedString(localized: "You have lost access to a channel.")
            words.append(AttributedString(" "))
            words.append(AttributedString(localized: "What you wrote there is in the list of channels."))
            words.accessibilitySpeechAnnouncementPriority = .low
            AccessibilityNotification.Announcement(words).post()
        }
    }
}

/// The word that a channel is closed, and under it what the person lost there.
struct ClosedPlace<Word: View>: View {
    let directory: ChannelDirectory
    let channelID: String
    @ViewBuilder let word: Word

    var body: some View {
        let texts = directory.lostTexts(in: channelID)
        if let lost = directory.lostTexts, !texts.isEmpty || lost.copied(in: channelID) != nil {
            ScrollView {
                VStack(spacing: 16) {
                    word
                    LostTextsNotice(lost: lost, texts: texts, channelID: channelID)
                        .padding()
                        .background(.background.secondary, in: .rect(cornerRadius: 12))
                }
                .frame(maxWidth: 560)
                .padding()
                .frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
        } else {
            word
        }
    }
}
