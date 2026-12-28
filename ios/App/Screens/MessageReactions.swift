import AppCore
import SwiftUI

/// The reactions under a message (UL-601), the web's `MessageReactions`: a chip per emoji, the reader's
/// own marked, and a button for another one. Without [toggle] they only tell.
struct ReactionChips: View {
    let reactions: [Reaction]
    let toggle: ((String) -> Void)?
    let add: () -> Void

    var body: some View {
        ChipRows(spacing: 6) {
            ForEach(reactions) { reaction in
                if let toggle {
                    Button { toggle(reaction.emoji) } label: { chip(reaction) }
                        .buttonStyle(.plain)
                        .hoverEffect(.highlight)
                        .accessibilityLabel(actionLabel(reaction))
                } else {
                    chip(reaction)
                        .accessibilityElement()
                        .accessibilityLabel(label(reaction))
                }
            }
            if toggle != nil {
                Button(action: add) {
                    Image(systemName: "face.smiling")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .modifier(ChipShape(mine: false))
                }
                .buttonStyle(.plain)
                .hoverEffect(.highlight)
                .accessibilityLabel("Add reaction")
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Reactions")
    }

    private func chip(_ reaction: Reaction) -> some View {
        HStack(spacing: 4) {
            Text(verbatim: reaction.emoji)
            Text(reaction.count, format: .number)
                .monospacedDigit()
                .fontWeight(reaction.mine ? .semibold : .regular)
                .foregroundStyle(reaction.mine ? AnyShapeStyle(.tint) : AnyShapeStyle(.secondary))
        }
        .font(.footnote)
        .modifier(ChipShape(mine: reaction.mine))
    }

    private func count(_ reaction: Reaction) -> String { String(localized: "\(reaction.count) reactions") }

    private func label(_ reaction: Reaction) -> Text {
        reaction.mine
            ? Text("\(reaction.emoji) \(count(reaction)), including yours")
            : Text(verbatim: "\(reaction.emoji) \(count(reaction))")
    }

    private func actionLabel(_ reaction: Reaction) -> Text {
        reaction.mine
            ? Text("\(reaction.emoji) \(count(reaction)), including yours. Remove yours")
            : Text("\(reaction.emoji) \(count(reaction)). React too")
    }
}

/// A capsule in a place high enough for a finger.
private struct ChipShape: ViewModifier {
    let mine: Bool

    func body(content: Content) -> some View {
        content
            .lineLimit(1)
            .padding(.horizontal, 9)
            .frame(minWidth: 40, minHeight: 30)
            .background(mine ? AnyShapeStyle(.tint.opacity(0.15)) : AnyShapeStyle(.fill.tertiary), in: .capsule)
            .overlay {
                if mine { Capsule().strokeBorder(.tint, lineWidth: 1) }
            }
            .frame(minHeight: 44)
            .contentShape(.rect)
    }
}

/// One after another, in as many rows as the width needs.
private struct ChipRows: Layout {
    let spacing: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) -> CGSize {
        places(of: subviews, width: proposal.width ?? .infinity).size
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) {
        let places = places(of: subviews, width: bounds.width).origins
        for (subview, place) in zip(subviews, places) {
            subview.place(at: CGPoint(x: bounds.minX + place.x, y: bounds.minY + place.y), proposal: .unspecified)
        }
    }

    private func places(of subviews: Subviews, width: CGFloat) -> (origins: [CGPoint], size: CGSize) {
        var origins: [CGPoint] = []
        var next = CGPoint.zero
        var size = CGSize.zero
        for subview in subviews {
            let chip = subview.sizeThatFits(.unspecified)
            // The sizes come back rounded: a row that just fits must not break.
            if next.x > 0, next.x + chip.width > width + 0.5 { next = CGPoint(x: 0, y: size.height) }
            origins.append(next)
            size.width = max(size.width, next.x + chip.width)
            size.height = max(size.height, next.y + chip.height)
            next.x += chip.width + spacing
        }
        return (origins, size)
    }
}

/// The choice of a reaction and the news about one that was not saved.
struct ReactionDialogs: ViewModifier {
    let feed: MessageFeed
    /// The message that a reaction is chosen for.
    @Binding var target: FeedMessage?
    let navigation: AppNavigation
    let onScreen: Bool

    func body(content: Content) -> some View {
        content
            .sheet(item: $target) { message in
                ReactionPicker(feed: feed, messageID: message.id).coversFeed(navigation)
            }
            .alert(title, isPresented: noticePresented) {
                Button("OK", role: .cancel) {}
            }
            // What failed while the reader was elsewhere is no news on the next visit.
            .onAppear { feed.reactions.notice = nil }
    }

    /// A sheet over the feed would swallow it, so it waits.
    private var noticePresented: Binding<Bool> {
        Binding(
            get: { feed.reactions.notice != nil && onScreen && !navigation.feedIsCovered && !feed.isClosed },
            set: { if !$0 { feed.reactions.notice = nil } })
    }

    private var title: LocalizedStringKey {
        switch feed.reactions.notice {
        case .forbidden: "You cannot react to messages in this channel."
        case .messageNotFound: "Message not found."
        case .failed, nil: "The reaction was not saved. Try again."
        }
    }
}

/// The web's set in a grid. A press puts the emoji, or takes back one the reader has, and closes it.
private struct ReactionPicker: View {
    let feed: MessageFeed
    let messageID: String
    @Environment(\.dismiss) private var dismiss

    /// The message as it is now; nil when it takes no reaction any more.
    private var message: FeedMessage? {
        feed.timeline.first { $0.id == messageID }.flatMap { feed.canReact(to: $0) ? $0 : nil }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 4), spacing: 8) {
                    ForEach(Reaction.offered, id: \.self) { emoji in button(emoji) }
                }
                .padding()
            }
            .navigationTitle("Add reaction")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
        // Deleted, archived, removed or out of the rows meanwhile.
        .onChange(of: message == nil, initial: true) { _, gone in
            if gone { dismiss() }
        }
    }

    private func button(_ emoji: String) -> some View {
        let mine = message.map { feed.reactions(of: $0).contains { $0.emoji == emoji && $0.mine } } ?? false
        return Button {
            if let message { feed.toggleReaction(emoji, on: message) }
            dismiss()
        } label: {
            Text(verbatim: emoji)
                .font(.largeTitle)
                .frame(maxWidth: .infinity, minHeight: 56)
                .background(mine ? AnyShapeStyle(.tint.opacity(0.15)) : AnyShapeStyle(.clear), in: .rect(cornerRadius: 12))
                .overlay {
                    if mine { RoundedRectangle(cornerRadius: 12).strokeBorder(.tint, lineWidth: 1) }
                }
                .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .hoverEffect(.highlight)
        .accessibilityLabel("React with \(emoji)")
        .accessibilityAddTraits(mine ? .isSelected : [])
    }
}
