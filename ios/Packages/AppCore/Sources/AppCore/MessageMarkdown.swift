import Foundation

/// A mention found in a message body (UL-595): one user, or everyone in the channel.
public enum MentionKind: Hashable, Codable, Sendable {
    case user(String)
    case here
}

/// The custom attribute on a mention run. The run's own text is the source token; resolving it
/// for display keeps the attribute, so the view can still tint it as a mention.
public struct MentionAttribute: AttributedStringKey {
    public typealias Value = MentionKind
    public static let name = "planktonic.mention"
}

extension AttributeDynamicLookup {
    public var mention: MentionAttribute { MentionAttribute() }
}

/// A message body as blocks to draw (UL-505), with the web's rules for chat messages
/// (apps/web/src/shared/ui/markdown/markdown.tsx):
/// - GitHub-flavoured Markdown (Foundation's full CommonMark parser, with strikethrough and tables).
/// - A plain newline inside a paragraph is a line break (`softBreaks`), outside code.
/// - Links only for `http`, `https` and `mailto`; any other scheme stays plain text.
/// - Images are never loaded: an image becomes a link to its address, labelled by its alt text.
public struct MessageMarkdown: Equatable, Sendable {
    public struct Block: Equatable, Sendable, Identifiable {
        public enum Kind: Equatable, Sendable {
            case paragraph
            case heading(level: Int)
            /// [ordinal] is nil for a bullet; [depth] counts from 1.
            case listItem(ordinal: Int?, depth: Int)
            /// A later paragraph of the same list item: indented, no marker of its own.
            case listItemContinuation(depth: Int)
            case code(language: String?)
            case table
            case thematicBreak
        }

        public let id: Int
        public let kind: Kind
        /// Inside a quote (at any depth).
        public let quoted: Bool
        public let text: AttributedString
    }

    public let blocks: [Block]

    public static let allowedSchemes: Set<String> = ["http", "https", "mailto"]

    public init(_ body: String) {
        let source = Self.hardBreaks(Self.labelBareImages(Self.prepareMentionSource(body)))
        let options = AttributedString.MarkdownParsingOptions(
            allowsExtendedAttributes: false, interpretedSyntax: .full,
            failurePolicy: .returnPartiallyParsedIfPossible)
        guard var parsed = try? AttributedString(markdown: source, options: options) else {
            blocks = [Block(id: 0, kind: .paragraph, quoted: false, text: AttributedString(body))]
            return
        }
        Self.sanitize(&parsed)
        blocks = Self.split(Self.restoreMentions(in: parsed))
    }

    static let hereSentinel = "\u{E000}here\u{E000}"
    private static let mentionSourcePattern = userMentionPattern + "|\u{E000}here\u{E000}"

    /// Rewrites `<!here>` before Markdown parsing: CommonMark would otherwise read it as raw
    /// HTML (at a line start, as an HTML block that swallows the line). A private-use character
    /// already in the body is neutralized first, and an escaped `\<!here>` is not converted.
    static func prepareMentionSource(_ body: String) -> String {
        let clean = body.replacingOccurrences(of: "\u{E000}", with: "\u{FFFD}")
        var result = ""
        var cursor = clean.startIndex
        while let range = clean.range(of: hereMentionToken, range: cursor..<clean.endIndex) {
            var backslashes = 0
            var probe = range.lowerBound
            while probe > clean.startIndex {
                probe = clean.index(before: probe)
                guard clean[probe] == "\\" else { break }
                backslashes += 1
            }
            result += clean[cursor..<range.lowerBound]
            result += backslashes % 2 == 0 ? hereSentinel : hereMentionToken
            cursor = range.upperBound
        }
        result += clean[cursor...]
        return result
    }

    /// After parsing, mention-shaped text becomes a mention run outside code. In inline code and
    /// code blocks the token stays text; only the sentinel that stood in for `<!here>` is put back.
    private static func restoreMentions(in text: AttributedString) -> AttributedString {
        guard let expression = try? NSRegularExpression(pattern: mentionSourcePattern) else { return text }
        var result = AttributedString()
        for run in text.runs {
            let original = AttributedString(text[run.range])
            let plain = String(original.characters)
            let matches = expression.matches(in: plain, range: NSRange(location: 0, length: plain.utf16.count))
            guard !matches.isEmpty else {
                result.append(original)
                continue
            }
            let inlineCode = run.inlinePresentationIntent?.contains(.code) == true
            let blockCode = run.presentationIntent?.components.contains { component in
                if case .codeBlock = component.kind { return true }
                return false
            } == true
            var cursor = original.startIndex
            for match in matches {
                guard let stringRange = Range(match.range, in: plain),
                    let lower = AttributedString.Index(stringRange.lowerBound, within: original),
                    let upper = AttributedString.Index(stringRange.upperBound, within: original)
                else { continue }
                if cursor < lower { result.append(AttributedString(original[cursor..<lower])) }
                let token = String(plain[stringRange])
                if blockCode || inlineCode {
                    var piece = AttributedString(original[lower..<upper])
                    if token == hereSentinel, let attributes = piece.runs.first?.attributes {
                        piece = AttributedString(hereMentionToken, attributes: attributes)
                    }
                    result.append(piece)
                } else {
                    var piece = AttributedString(original[lower..<upper])
                    if token == hereSentinel {
                        piece.mention = .here
                    } else if token.hasPrefix("<@"), token.hasSuffix(">") {
                        piece.mention = .user(String(token.dropFirst(2).dropLast()).lowercased())
                    }
                    result.append(piece)
                }
                cursor = upper
            }
            if cursor < original.endIndex { result.append(AttributedString(original[cursor...])) }
        }
        return result
    }

    /// The text shown for a mention run: `@Name` for a user the client knows, `@here` for the
    /// channel, and the localized placeholder for someone no longer known. Known mentions are
    /// strong; the unknown placeholder is italic and deliberately not strong, as on the web.
    /// Names are looked up at render time so a member joining or renaming does not reparses bodies.
    public static func resolveMentions(
        in text: AttributedString,
        currentUserID: String? = nil,
        unknownUserLabel: String = "unknown user",
        nameOf: (String) -> String?
    ) -> AttributedString {
        var result = AttributedString()
        for run in text.runs {
            guard let mention = run.mention else {
                result.append(AttributedString(text[run.range]))
                continue
            }
            let label: String
            var unknown = false
            switch mention {
            case .here:
                label = "@here"
            case .user(let id):
                if let name = nameOf(id.lowercased()) {
                    label = "@\(name)"
                } else {
                    label = "@\(unknownUserLabel)"
                    unknown = true
                }
            }
            var piece = AttributedString(label, attributes: run.attributes)
            var intent = piece.inlinePresentationIntent ?? []
            if unknown {
                intent.remove(.stronglyEmphasized)
                intent.insert(.emphasized)
            } else {
                intent.insert(.stronglyEmphasized)
            }
            piece.inlinePresentationIntent = intent
            result.append(piece)
        }
        return result
    }

    /// Whether this mention addresses the reader: `@here` always does, a user mention when ids
    /// match (the server treats UUID letter case as insignificant).
    public static func isReaderMention(_ mention: MentionKind, currentUserID: String?) -> Bool {
        switch mention {
        case .here: return true
        case .user(let id): return id.lowercased() == currentUserID?.lowercased()
        }
    }

    /// Convenience lookup over a names dictionary, for the feed.
    public static func resolveMentions(
        in text: AttributedString,
        names: [String: String],
        currentUserID: String? = nil,
        unknownUserLabel: String = "unknown user"
    ) -> AttributedString {
        resolveMentions(in: text, currentUserID: currentUserID, unknownUserLabel: unknownUserLabel) {
            names[$0.lowercased()]
        }
    }

    /// A one-piece plain-text preview of a body (the pinned messages list, VoiceOver labels):
    /// the rendered blocks one per line, mention tokens shown as the feed shows them.
    public static func plainPreview(
        _ body: String, names: [String: String], currentUserID: String? = nil,
        unknownUserLabel: String = "unknown user"
    ) -> String {
        MessageMarkdown(body).blocks.map { block in
            String(
                resolveMentions(
                    in: block.text, names: names, currentUserID: currentUserID, unknownUserLabel: unknownUserLabel
                ).characters)
        }
        .joined(separator: "\n")
    }

    /// Plain newlines inside paragraphs become CommonMark hard breaks (two trailing spaces), the
    /// way the web's remark-soft-breaks shows Shift+Enter. Fenced code keeps its lines as they are.
    static func hardBreaks(_ body: String) -> String {
        let lines = body.components(separatedBy: "\n")
        var fence: (character: Character, length: Int)?
        var output: [String] = []
        for (index, line) in lines.enumerated() {
            // A fence may sit in a quote: look past the `>` markers.
            let content = Self.unquoted(line)
            if let open = fence {
                output.append(line)
                let run = content.prefix { $0 == open.character }
                if run.count >= open.length, content.dropFirst(run.count).allSatisfy(\.isWhitespace) {
                    fence = nil
                }
                continue
            }
            if let opener = Self.fenceOpener(content) {
                fence = opener
                output.append(line)
                continue
            }
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            let next = index + 1 < lines.count ? Self.unquoted(lines[index + 1]) : ""
            let indentedCode = line.hasPrefix("    ") && !Self.continuesListItem(lines, at: index)
            let breaks = !Self.unquoted(line).isEmpty && !next.isEmpty && !indentedCode && !line.hasPrefix("\t")
                // Already a hard break: two spaces, or a backslash.
                && !line.hasSuffix("  ") && !trimmed.hasSuffix("\\")
            output.append(breaks ? line + "  " : line)
        }
        return output.joined(separator: "\n")
    }

    /// The line without leading `>` quote markers and spaces.
    private static func unquoted(_ line: String) -> Substring {
        var rest = Substring(line)
        while true {
            let trimmed = rest.drop { $0 == " " }
            guard trimmed.first == ">" else { return trimmed.drop { $0 == " " || $0 == "\t" } }
            rest = trimmed.dropFirst()
        }
    }

    /// A fence opener: three or more backticks (with no backtick in its info string, else it is
    /// inline code) or tildes.
    private static func fenceOpener(_ content: Substring) -> (character: Character, length: Int)? {
        guard let first = content.first, first == "`" || first == "~" else { return nil }
        let run = content.prefix { $0 == first }
        guard run.count >= 3 else { return nil }
        if first == "`", content.dropFirst(run.count).contains("`") { return nil }
        return (first, run.count)
    }

    /// An indented line inside a list item (after a `- `, `* `, `+ ` or `1. ` line without a
    /// blank line between) continues the item rather than starting indented code.
    private static func continuesListItem(_ lines: [String], at index: Int) -> Bool {
        var cursor = index - 1
        while cursor >= 0 {
            let line = lines[cursor]
            if line.trimmingCharacters(in: .whitespaces).isEmpty { return false }
            let trimmed = line.drop { $0 == " " }
            if trimmed.hasPrefix("- ") || trimmed.hasPrefix("* ") || trimmed.hasPrefix("+ ")
                || trimmed.prefixMatch(of: #/[0-9]{1,9}[.)] /#) != nil
            {
                return true
            }
            cursor -= 1
        }
        return false
    }

    /// `![](url)` has no text to carry a link: the web labels it with its address.
    static func labelBareImages(_ body: String) -> String {
        body.replacing(/!\[\]\(([^()\s]+)\)/) { match in "![\(match.output.1)](\(match.output.1))" }
    }

    /// Unsafe links lose their link; images become links to their address, labelled by the alt
    /// text (an image without alt text shows its address).
    private static func sanitize(_ text: inout AttributedString) {
        for run in text.runs {
            if let url = run.imageURL {
                text[run.range].imageURL = nil
                // An image inside a link keeps the link's target, as on the web.
                if let target = run.link, isAllowed(target) {
                    text[run.range].link = target
                } else {
                    text[run.range].link = isAllowed(url) ? url : nil
                }
            } else if let url = run.link, !isAllowed(url) {
                text[run.range].link = nil
            }
        }
    }

    static func isAllowed(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased() else { return false }
        return allowedSchemes.contains(scheme)
    }

    /// One block per innermost block intent, in order. A table becomes one block: its cells
    /// joined by " | ", its rows by line breaks.
    private static func split(_ text: AttributedString) -> [Block] {
        var blocks: [Block] = []
        var currentIdentity: Int?
        var tableIdentity: Int?
        var rowIdentity: Int?
        var listItemIdentity: Int?
        for (intent, range) in text.runs[\.presentationIntent] {
            let piece = AttributedString(text[range])
            guard let intent else {
                blocks.append(Block(id: blocks.count, kind: .paragraph, quoted: false, text: piece))
                currentIdentity = nil
                tableIdentity = nil
                continue
            }
            if let table = intent.components.first(where: { Self.isTable($0.kind) })?.identity {
                let row = intent.components.first(where: { Self.isTableRow($0.kind) })?.identity
                let cell = intent.components.first?.identity
                if table == tableIdentity, var last = blocks.popLast() {
                    var joined = last.text
                    if row != rowIdentity {
                        joined.append(AttributedString("\n"))
                    } else if cell != currentIdentity {
                        joined.append(AttributedString(" | "))
                    }
                    joined.append(piece)
                    last = Block(id: last.id, kind: .table, quoted: last.quoted, text: joined)
                    blocks.append(last)
                } else {
                    blocks.append(Block(id: blocks.count, kind: .table, quoted: isQuoted(intent), text: piece))
                }
                tableIdentity = table
                rowIdentity = row
                currentIdentity = cell
                continue
            }
            tableIdentity = nil
            let identity = intent.components.first?.identity
            if identity != nil, identity == currentIdentity, var last = blocks.popLast() {
                var joined = last.text
                joined.append(piece)
                last = Block(id: last.id, kind: last.kind, quoted: last.quoted, text: joined)
                blocks.append(last)
                continue
            }
            currentIdentity = identity
            var kind = kind(of: intent)
            if case .listItem(_, let depth) = kind {
                // The innermost list item: its first block carries the marker, the rest indent.
                let item = intent.components.first(where: { Self.isListItem($0.kind) })?.identity
                if item == listItemIdentity { kind = .listItemContinuation(depth: depth) }
                listItemIdentity = item
            } else {
                listItemIdentity = nil
            }
            blocks.append(Block(id: blocks.count, kind: kind, quoted: isQuoted(intent), text: piece))
        }
        return blocks
    }

    private static func kind(of intent: PresentationIntent) -> Block.Kind {
        for component in intent.components {
            switch component.kind {
            case .header(let level): return .heading(level: level)
            case .codeBlock(let languageHint): return .code(language: languageHint)
            case .thematicBreak: return .thematicBreak
            default: continue
            }
        }
        // Components run innermost first: the first list item is this block's own.
        var ordinal: Int?
        var ordered: Bool?
        var depth = 0
        for component in intent.components {
            switch component.kind {
            case .listItem(let number): if ordinal == nil { ordinal = number }
            case .orderedList:
                depth += 1
                if ordered == nil { ordered = true }
            case .unorderedList:
                depth += 1
                if ordered == nil { ordered = false }
            default: break
            }
        }
        guard let ordinal else { return .paragraph }
        return .listItem(ordinal: ordered == true ? ordinal : nil, depth: max(depth, 1))
    }

    private static func isListItem(_ kind: PresentationIntent.Kind) -> Bool {
        if case .listItem = kind { return true }
        return false
    }

    private static func isTable(_ kind: PresentationIntent.Kind) -> Bool {
        if case .table = kind { return true }
        return false
    }

    private static func isTableRow(_ kind: PresentationIntent.Kind) -> Bool {
        switch kind {
        case .tableRow, .tableHeaderRow: return true
        default: return false
        }
    }

    private static func isQuoted(_ intent: PresentationIntent) -> Bool {
        intent.components.contains { $0.kind == .blockQuote }
    }
}
