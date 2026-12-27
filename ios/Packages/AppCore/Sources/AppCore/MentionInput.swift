import Foundation

/// The composer side of mentions (UL-595), a port of the web's `mention-input.ts`: the composer
/// shows `@Name` and remembers which of them were picked; only those turn into tokens on send.
public let mentionHerePickID = "here"
public let hereMentionToken = "<!here>"

/// One user mention in a body. The id is a UUID in any letter case.
public let userMentionPattern = #"<@([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})>"#

/// A mention picked from the suggestion list: what the composer shows after `@`, and whom.
public struct MentionPick: Codable, Equatable, Sendable {
    public let label: String
    public let userId: String

    public init(label: String, userId: String) {
        self.label = label
        self.userId = userId
    }
}

public struct MentionCandidate: Equatable, Sendable {
    public let userId: String
    public let name: String
    /// What `@` inserts, unique among the candidates; the name unless two people share it.
    public let label: String?

    public init(userId: String, name: String, label: String? = nil) {
        self.userId = userId
        self.name = name
        self.label = label
    }
}

/// The `@…` being typed: where its `@` is and the text after it up to the caret. Positions and
/// lengths are UTF-16 offsets, as on the web (and as the server's body length limit counts them).
public struct MentionTrigger: Equatable, Sendable {
    public let start: Int
    public let query: String

    public init(start: Int, query: String) {
        self.start = start
        self.query = query
    }
}

private let maximumQueryLength = 40
private let maximumSuggestions = 8

/// Gives every candidate a label no one else has, so a pick always points at one person: two
/// people named `Ann` become `Ann (1)` and `Ann (2)`, in list order. A generated label skips any
/// label already taken (a member really named `Ann (1)`), and `here` is reserved for `@here`.
public func withMentionLabels(
    _ candidates: [MentionCandidate], keeping picks: [MentionPick] = []
) -> [MentionCandidate] {
    // A label already picked in the draft keeps pointing at its person: they keep it, and
    // nobody else is offered the same text (a rename can make two people share a name).
    let owned = Dictionary(picks.map { ($0.userId.lowercased(), $0.label) }, uniquingKeysWith: { first, _ in first })
    let pickLabels = Set(owned.values)
    var counts: [String: Int] = [:]
    for candidate in candidates { counts[candidate.name, default: 0] += 1 }
    func reserved(_ name: String) -> Bool { name.lowercased() == mentionHerePickID }
    func keepsName(_ candidate: MentionCandidate) -> Bool {
        counts[candidate.name] == 1 && !reserved(candidate.name)
            && (!pickLabels.contains(candidate.name) || owned[candidate.userId.lowercased()] == candidate.name)
    }
    var taken = Set(candidates.filter(keepsName).map(\.name)).union(pickLabels)
    taken.insert(mentionHerePickID)
    var next: [String: Int] = [:]
    return candidates.map { candidate in
        if let label = owned[candidate.userId.lowercased()] {
            return MentionCandidate(userId: candidate.userId, name: candidate.name, label: label)
        }
        guard !keepsName(candidate) else {
            return MentionCandidate(userId: candidate.userId, name: candidate.name, label: candidate.name)
        }
        var index = next[candidate.name] ?? 1
        var label = "\(candidate.name) (\(index))"
        while taken.contains(label) {
            index += 1
            label = "\(candidate.name) (\(index))"
        }
        next[candidate.name] = index + 1
        taken.insert(label)
        return MentionCandidate(userId: candidate.userId, name: candidate.name, label: label)
    }
}

private func utf16(_ text: String) -> [UInt16] { Array(text.utf16) }

private func utf16String(_ units: ArraySlice<UInt16>) -> String {
    String(decoding: units, as: UTF16.self)
}

private func utf16Slice(_ units: [UInt16], _ range: Range<Int>) -> String {
    utf16String(units[range])
}

/// Where Markdown sees code, as UTF-16 `[start, end)` ranges: fenced blocks (backticks or
/// tildes, unclosed ones to the end), indented code lines, and inline code spans closed by a
/// backtick run of the same length. This is a deliberately small scanner, not a CommonMark
/// parser; it covers the shapes chat messages use and keeps the composer and renderer conservative.
public func codeRanges(_ text: String) -> [Range<Int>] {
    let units = utf16(text)
    guard !units.isEmpty else { return [] }

    var lines: [(start: Int, end: Int, contentEnd: Int)] = []
    var lineStart = 0
    for index in units.indices where units[index] == 10 {
        lines.append((lineStart, index + 1, index))
        lineStart = index + 1
    }
    if lineStart < units.count { lines.append((lineStart, units.count, units.count)) }

    func isEscaped(_ position: Int) -> Bool {
        var backslashes = 0
        var cursor = position - 1
        while cursor >= 0, units[cursor] == 92 {
            backslashes += 1
            cursor -= 1
        }
        return backslashes % 2 == 1
    }

    func indentation(of line: (start: Int, end: Int, contentEnd: Int)) -> (spaces: Int, tab: Bool, first: Int) {
        var cursor = line.start
        var spaces = 0
        while cursor < line.contentEnd, units[cursor] == 32 {
            spaces += 1
            cursor += 1
        }
        return (spaces, cursor < line.contentEnd && units[cursor] == 9, cursor)
    }

    /// Where a line's content starts past quote markers (`>`) and one list marker, with the
    /// spaces after them, so a fence inside a quote or a list item is still a fence. `quotes`
    /// counts the `>` markers; `listWidth` is how far a list item's content sits past them.
    func containerContent(of line: (start: Int, end: Int, contentEnd: Int))
        -> (spaces: Int, tab: Bool, first: Int, quotes: Int, listWidth: Int)
    {
        var cursor = line.start
        func skipSpaces() -> Int {
            var spaces = 0
            while cursor < line.contentEnd, units[cursor] == 32 {
                spaces += 1
                cursor += 1
            }
            return spaces
        }
        var spaces = skipSpaces()
        var quotes = 0
        while spaces <= 3, cursor < line.contentEnd, units[cursor] == 62 {
            cursor += 1
            quotes += 1
            // One space after `>` belongs to the marker.
            if cursor < line.contentEnd, units[cursor] == 32 { cursor += 1 }
            spaces = skipSpaces()
        }
        var listWidth = 0
        if spaces <= 3, cursor < line.contentEnd {
            let itemStart = cursor - spaces
            var marker = cursor
            if units[marker] == 45 || units[marker] == 42 || units[marker] == 43 {
                marker += 1
            } else {
                while marker < line.contentEnd, marker - cursor < 9, (48...57).contains(units[marker]) { marker += 1 }
                if marker > cursor, marker < line.contentEnd, units[marker] == 46 || units[marker] == 41 {
                    marker += 1
                } else {
                    marker = cursor
                }
            }
            if marker > cursor, marker < line.contentEnd, units[marker] == 32 {
                cursor = marker
                _ = skipSpaces()
                listWidth = cursor - itemStart
                spaces = 0
            }
        }
        return (spaces, cursor < line.contentEnd && units[cursor] == 9, cursor, quotes, listWidth)
    }

    /// Past exactly [quotes] `>` markers of [line], or nil when the line has fewer: the quote
    /// the fence opened in has ended there.
    func afterQuotes(_ line: (start: Int, end: Int, contentEnd: Int), _ quotes: Int) -> Int? {
        var cursor = line.start
        for _ in 0..<quotes {
            var spaces = 0
            while cursor < line.contentEnd, units[cursor] == 32, spaces < 4 {
                spaces += 1
                cursor += 1
            }
            guard spaces <= 3, cursor < line.contentEnd, units[cursor] == 62 else { return nil }
            cursor += 1
            if cursor < line.contentEnd, units[cursor] == 32 { cursor += 1 }
        }
        return cursor
    }

    func fenceRun(in line: (start: Int, end: Int, contentEnd: Int), from first: Int) -> (character: UInt16, length: Int)? {
        guard first < line.contentEnd, units[first] == 96 || units[first] == 126 else { return nil }
        let character = units[first]
        var end = first
        while end < line.contentEnd, units[end] == character { end += 1 }
        let length = end - first
        guard length >= 3 else { return nil }
        if character == 96, units[first + length..<line.contentEnd].contains(96) { return nil }
        return (character, length)
    }

    func onlyWhitespace(in line: (start: Int, end: Int, contentEnd: Int), from first: Int) -> Bool {
        units[first..<line.contentEnd].allSatisfy { $0 == 32 || $0 == 9 || $0 == 13 }
    }

    var blockRanges: [Range<Int>] = []
    var lineIndex = 0
    while lineIndex < lines.count {
        let line = lines[lineIndex]
        let indent = indentation(of: line)
        if indent.tab || indent.spaces >= 4 {
            blockRanges.append(line.start..<line.end)
            lineIndex += 1
            continue
        }
        let content = containerContent(of: line)
        if content.spaces <= 3, let opener = fenceRun(in: line, from: content.first) {
            // The fence lives in the containers of its opening line: it closes on a fence inside
            // the same containers, and ends unclosed where those containers end. Markers that the
            // opener did not have are code content (`> ~~~` inside a root fence).
            var closeIndex = lineIndex + 1
            var blockEnd = units.count
            var nextLine = lines.count
            while closeIndex < lines.count {
                let candidate = lines[closeIndex]
                guard var cursor = afterQuotes(candidate, content.quotes) else {
                    blockEnd = candidate.start
                    nextLine = closeIndex
                    break
                }
                let blank = onlyWhitespace(in: candidate, from: cursor)
                if content.listWidth > 0, !blank {
                    var spaces = 0
                    while cursor < candidate.contentEnd, units[cursor] == 32, spaces < content.listWidth {
                        spaces += 1
                        cursor += 1
                    }
                    if spaces < content.listWidth {
                        blockEnd = candidate.start
                        nextLine = closeIndex
                        break
                    }
                }
                var spaces = 0
                while cursor < candidate.contentEnd, units[cursor] == 32 {
                    spaces += 1
                    cursor += 1
                }
                if spaces <= 3, let closing = fenceRun(in: candidate, from: cursor),
                    closing.character == opener.character, closing.length >= opener.length,
                    onlyWhitespace(in: candidate, from: cursor + closing.length)
                {
                    blockEnd = candidate.end
                    nextLine = closeIndex + 1
                    break
                }
                closeIndex += 1
            }
            blockRanges.append(line.start..<blockEnd)
            lineIndex = nextLine
            continue
        }
        lineIndex += 1
    }

    func blockRange(containing position: Int) -> Range<Int>? {
        blockRanges.first { $0.contains(position) }
    }

    var ranges = blockRanges
    var cursor = 0
    while cursor < units.count {
        if let block = blockRange(containing: cursor) {
            cursor = block.upperBound
            continue
        }
        guard units[cursor] == 96, !isEscaped(cursor) else {
            cursor += 1
            continue
        }
        var openEnd = cursor
        while openEnd < units.count, units[openEnd] == 96 { openEnd += 1 }
        let length = openEnd - cursor
        var probe = openEnd
        var closeEnd: Int?
        while probe < units.count {
            if let block = blockRange(containing: probe) {
                probe = block.upperBound
                continue
            }
            // Backslashes are literal inside a code span: only the opener can be escaped.
            if units[probe] == 96 {
                var end = probe
                while end < units.count, units[end] == 96 { end += 1 }
                if end - probe == length {
                    closeEnd = end
                    break
                }
                probe = end
            } else {
                probe += 1
            }
        }
        if let closeEnd {
            ranges.append(cursor..<closeEnd)
            cursor = closeEnd
        } else {
            cursor = openEnd
        }
    }
    return ranges.sorted { $0.lowerBound < $1.lowerBound }
}

private func inRanges(_ position: Int, _ ranges: [Range<Int>]) -> Bool {
    ranges.contains { $0.contains(position) }
}

private let triggerExpression: NSRegularExpression = {
    // What may come right before `@`: the start, whitespace or an opening bracket/quote. Not a
    // letter: `ann@example.com` is an address, not a mention.
    try! NSRegularExpression(pattern: #"(?:^|[\s(\[\{"'«])@([^\s@]{0,40})\z"#)
}()

/// The mention being typed at `caret` (a UTF-16 offset), if any; nil in code or when the caret is
/// elsewhere. The caller passes the end of the text while the field has not told its caret.
public func findMentionTrigger(_ text: String, caret: Int) -> MentionTrigger? {
    let units = utf16(text)
    let caret = max(0, min(caret, units.count))
    let prefix = utf16Slice(units, 0..<caret)
    let range = NSRange(location: 0, length: caret)
    guard let match = triggerExpression.firstMatch(in: prefix, range: range),
        let queryRange = Range(match.range(at: 1))
    else { return nil }
    let query = utf16Slice(units, queryRange)
    let start = caret - query.utf16.count - 1
    if inRanges(start, codeRanges(text)) { return nil }
    return MentionTrigger(start: start, query: query)
}

/// The suggestions for `query`: people whose name, or a whitespace-separated word of it, starts
/// with it (case ignored, locale-aware), at most eight, with `here` last when offered.
public func filterMentionCandidates(
    _ candidates: [MentionCandidate], query: String, offerHere: Bool
) -> [MentionCandidate] {
    let needle = query.localizedLowercase
    func startsWithNeedle(_ value: String) -> Bool {
        let folded = value.localizedLowercase
        return folded.hasPrefix(needle) || folded.split(whereSeparator: \.isWhitespace).contains { $0.hasPrefix(needle) }
    }
    let people = candidates.filter { startsWithNeedle($0.name) }
    let here = offerHere && mentionHerePickID.hasPrefix(needle)
    var result = Array(people.prefix(here ? maximumSuggestions - 1 : maximumSuggestions))
    if here { result.append(MentionCandidate(userId: mentionHerePickID, name: mentionHerePickID)) }
    return result
}

/// Replaces the `@query` before `caret` with `@label` and a space; returns the new text and the
/// caret after the inserted mention. A whitespace already after the caret is reused instead.
public func insertMention(
    _ text: String, trigger: MentionTrigger, caret: Int, label: String
) -> (value: String, caret: Int) {
    var units = utf16(text)
    let caret = max(trigger.start, min(caret, units.count))
    let after = units[caret..<units.count]
    let hasWhitespaceAfter = after.first.flatMap { Unicode.Scalar(UInt32($0)) }.map { Character($0).isWhitespace } ?? false
    let inserted = "@\(label)\(hasWhitespaceAfter ? "" : " ")"
    units.replaceSubrange(trigger.start..<caret, with: inserted.utf16)
    let newCaret = trigger.start + inserted.utf16.count + (hasWhitespaceAfter ? 1 : 0)
    return (String(decoding: units, as: UTF16.self), newCaret)
}

private func mentionExpression(labels: [String]) -> NSRegularExpression? {
    let usable = labels.filter { !$0.isEmpty }
    guard !usable.isEmpty else { return nil }
    let alternatives = usable
        .sorted { left, right in
            if left.utf16.count == right.utf16.count { return left < right }
            return left.utf16.count > right.utf16.count
        }
        .map(NSRegularExpression.escapedPattern(for:))
        .joined(separator: "|")
    // A letter, digit or underscore on either side means another word (`@Annabel`), not this
    // mention. Longest first, so `@Ann Lee` wins over `@Ann`.
    return try? NSRegularExpression(pattern: #"(?<![\p{L}\p{N}_])@("# + alternatives + #")(?![\p{L}\p{N}_])"#)
}

private func matches(in text: String, labels: [String]) -> [(range: Range<Int>, label: String)] {
    guard let expression = mentionExpression(labels: labels) else { return [] }
    let units = utf16(text)
    return expression.matches(in: text, range: NSRange(location: 0, length: units.count)).compactMap { match in
        guard let range = Range(match.range), let labelRange = Range(match.range(at: 1)) else { return nil }
        return (range, utf16Slice(units, labelRange))
    }
}

/// The picks whose `@label` is still in the text: a deleted mention is forgotten. This check is
/// deliberately about presence, not code: a pick in code stays remembered but is never encoded.
public func keepPresentPicks(_ text: String, picks: [MentionPick]) -> [MentionPick] {
    picks.filter { pick in
        !matches(in: text, labels: [pick.label]).isEmpty
    }
}

/// The token that mentions `userId`: `<@userId>`, lower-cased as the server stores ids.
public func mentionToken(_ userId: String) -> String {
    "<@\(userId.lowercased())>"
}

/// The body sent to the server: every picked `@label` outside code becomes `<@userId>`, a picked
/// `@here` becomes `<!here>`. A hand-typed `@Name` stays text.
public func encodeMentions(_ text: String, picks: [MentionPick]) -> String {
    guard !picks.isEmpty else { return text }
    let byLabel = Dictionary(picks.map { ($0.label, $0.userId) }, uniquingKeysWith: { _, new in new })
    let found = matches(in: text, labels: Array(byLabel.keys))
    guard !found.isEmpty else { return text }
    let units = utf16(text)
    let code = codeRanges(text)
    var result = ""
    var cursor = 0
    for match in found {
        result += utf16Slice(units, cursor..<match.range.lowerBound)
        let original = utf16Slice(units, match.range)
        if inRanges(match.range.lowerBound, code) {
            result += original
        } else if let userId = byLabel[match.label] {
            result += userId == mentionHerePickID ? hereMentionToken : mentionToken(userId)
        } else {
            result += original
        }
        cursor = match.range.upperBound
    }
    result += utf16Slice(units, cursor..<units.count)
    return result
}

/// The inverse of `encodeMentions`, for editing a stored body: the token of a known person becomes
/// `@label` with its pick, `<!here>` becomes `@here`. [candidates] carry unique labels
/// (`withMentionLabels`). `encodeMentions(text, picks:)` always gives [body] back unit for unit: a
/// token that could not come back as it was (an unknown person, a letter right after it, the same
/// `@label` typed by hand elsewhere, code) stays a token.
public func decodeMentions(
    _ body: String, candidates: [MentionCandidate]
) -> (text: String, picks: [MentionPick]) {
    guard let expression = try? NSRegularExpression(pattern: userMentionPattern + "|" + hereMentionToken) else {
        return (body, [])
    }
    var labels = [mentionHerePickID: mentionHerePickID]
    for candidate in candidates where !candidate.name.isEmpty {
        labels[candidate.userId.lowercased()] = candidate.label ?? candidate.name
    }
    let units = utf16(body)
    let code = codeRanges(body)
    let tokens: [(range: Range<Int>, userId: String)] = expression
        .matches(in: body, range: NSRange(location: 0, length: units.count)).compactMap { match in
            guard let range = Range(match.range), !inRanges(range.lowerBound, code) else { return nil }
            let userId = Range(match.range(at: 1)).map { utf16Slice(units, $0).lowercased() } ?? mentionHerePickID
            return labels[userId] == nil ? nil : (range, userId)
        }

    func decoded(_ userIds: [String]) -> (text: String, picks: [MentionPick])? {
        var text: [UInt16] = []
        var cursor = 0
        for token in tokens where userIds.contains(token.userId) {
            text += units[cursor..<token.range.lowerBound]
            text += "@\(labels[token.userId] ?? "")".utf16
            cursor = token.range.upperBound
        }
        text += units[cursor...]
        let result = String(decoding: text, as: UTF16.self)
        let picks = userIds.map { MentionPick(label: labels[$0] ?? "", userId: $0) }
        return utf16(encodeMentions(result, picks: picks)) == units ? (result, picks) : nil
    }

    var userIds: [String] = []
    for token in tokens where !userIds.contains(token.userId) { userIds.append(token.userId) }
    if let whole = decoded(userIds) { return whole }
    // Somebody's token would not come back: leave out only those.
    var best: (text: String, picks: [MentionPick]) = (body, [])
    var kept: [String] = []
    for userId in userIds {
        guard let next = decoded(kept + [userId]) else { continue }
        kept.append(userId)
        best = next
    }
    return best
}

/// The distinct user ids mentioned in `body`, lower-cased, in order of first appearance.
public func mentionedUserIDs(_ body: String) -> [String] {
    guard let expression = try? NSRegularExpression(pattern: userMentionPattern) else { return [] }
    let length = body.utf16.count
    var seen: Set<String> = []
    var ids: [String] = []
    let units = utf16(body)
    for match in expression.matches(in: body, range: NSRange(location: 0, length: length)) {
        guard let range = Range(match.range(at: 1)) else { continue }
        let id = utf16Slice(units, range).lowercased()
        if seen.insert(id).inserted { ids.append(id) }
    }
    return ids
}
