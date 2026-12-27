import AppCore
import SwiftUI

extension MarkdownFormat {
    var title: LocalizedStringResource {
        switch self {
        case .bold: "Bold"
        case .list: "List"
        case .link: "Link"
        case .code: "Code"
        }
    }

    var systemImage: String {
        switch self {
        case .bold: "bold"
        case .list: "list.bullet"
        case .link: "link"
        case .code: "chevron.left.forwardslash.chevron.right"
        }
    }

    var shortcut: KeyboardShortcut {
        switch self {
        case .bold: KeyboardShortcut("b", modifiers: .command)
        case .list: KeyboardShortcut("8", modifiers: [.command, .shift])
        case .link: KeyboardShortcut("k", modifiers: .command)
        case .code: KeyboardShortcut("e", modifiers: .command)
        }
    }
}

/// The formatting buttons of a composer (UL-611), on the bar that comes and goes with the keyboard.
struct FormattingBar: ToolbarContent {
    let format: (MarkdownFormat) -> Void

    var body: some ToolbarContent {
        ToolbarItemGroup(placement: .keyboard) {
            HStack(spacing: 4) {
                ForEach(MarkdownFormat.allCases, id: \.self) { item in
                    Button {
                        format(item)
                    } label: {
                        Image(systemName: item.systemImage)
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(.rect)
                    }
                    .accessibilityLabel(Text(item.title))
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityLabel("Formatting")
            Spacer()
        }
    }
}

/// Formats the text of a composer. Equal for the same composer, so that a letter typed there does not build the
/// menus anew.
struct FormatText: Equatable {
    let composer: ObjectIdentifier
    let format: (MarkdownFormat) -> Void

    static func == (left: Self, right: Self) -> Bool { left.composer == right.composer }
}

extension FocusedValues {
    /// Of the composer with the focus; nil without one.
    @Entry var formatText: FormatText?
}

/// The same for a hardware keyboard. Only while a composer has the focus: ⌘K is "Go to channel" otherwise.
struct FormattingCommands: Commands {
    @FocusedValue(\.formatText) private var formatText

    var body: some Commands {
        CommandMenu("Formatting") {
            ForEach(MarkdownFormat.allCases, id: \.self) { item in
                Button {
                    formatText?.format(item)
                } label: {
                    Text(item.title)
                }
                .keyboardShortcut(formatText == nil ? nil : item.shortcut)
                .disabled(formatText == nil)
            }
        }
    }
}

extension TextSelection {
    /// The first range in UTF-16 units; nil when it does not belong to [text], which another window may have changed.
    func offsets(in text: String) -> Range<Int>? {
        let range: Range<String.Index>? =
            switch indices {
            case .selection(let range): range
            case .multiSelection(let ranges): ranges.ranges.first
            @unknown default: nil
            }
        guard let range, let start = utf16Offset(of: range.lowerBound, in: text),
            let end = utf16Offset(of: range.upperBound, in: text), start <= end
        else { return nil }
        return start..<end
    }

    init?(offsets: Range<Int>, in text: String) {
        guard let range = Range(NSRange(offsets), in: text) else { return nil }
        self.init(range: range)
    }
}
