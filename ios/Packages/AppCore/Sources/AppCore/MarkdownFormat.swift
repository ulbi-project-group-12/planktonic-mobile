import Foundation

/// The four buttons of the formatting bar, as on the web.
public enum MarkdownFormat: CaseIterable, Sendable {
    case bold, list, link, code
}

public struct MarkdownFormatResult: Equatable, Sendable {
    public let text: String
    /// UTF-16 offsets, like the selection given.
    public let selection: Range<Int>
    /// Markers were removed instead of added.
    public var unwrapped = false
}

/// Applies [format] to the [selection] of [text] (UTF-16 offsets): the web's `applyMarkdownFormat`
/// (`markdown-format.ts`, UL-192, UL-469), rule for rule, so both write the same Markdown.
public func applyMarkdownFormat(_ text: String, selection: Range<Int>, format: MarkdownFormat) -> MarkdownFormatResult {
    let units = Array(text.utf16)
    let start = min(max(selection.lowerBound, 0), units.count)
    let field = Field(units: units, start: start, end: min(max(selection.upperBound, start), units.count))
    switch format {
    case .bold: return field.unwrapInline(marker: [asterisk, asterisk]) ?? field.wrapBold()
    case .list: return field.list()
    case .link: return field.link()
    case .code:
        if field.selected.contains(newline) { return field.fence() }
        return field.unwrapCode() ?? field.wrapCode()
    }
}

/// The offset of [index] in [text], nil when it is not one of its places: a caret can be older than the text.
public func utf16Offset(of index: String.Index, in text: String) -> Int? {
    index.samePosition(in: text.utf16).map { text.utf16.distance(from: text.utf16.startIndex, to: $0) }
}

private typealias Units = [UInt16]

private let asterisk = UInt16(UInt8(ascii: "*"))
private let backtick = UInt16(UInt8(ascii: "`"))
private let newline = UInt16(UInt8(ascii: "\n"))
private let space = UInt16(UInt8(ascii: " "))

private struct Field {
    let units: Units
    let start: Int
    let end: Int

    var before: Units { Units(units[..<start]) }
    var selected: Units { Units(units[start..<end]) }
    var after: Units { Units(units[end...]) }

    private func result(
        _ parts: [Units], _ start: Int, length: Int = 0, unwrapped: Bool = false
    ) -> MarkdownFormatResult {
        MarkdownFormatResult(
            text: String(decoding: parts.joined(), as: UTF16.self), selection: start..<(start + length),
            unwrapped: unwrapped)
    }

    // MARK: bold

    /// Removes the markers right around the selection, so that a second press undoes the first. A longer run of
    /// the character is no such marker. Inside inline code markers are literal text, so code is blanked out first.
    func unwrapInline(marker: Units) -> MarkdownFormatResult? {
        let masked = maskCodeSpans(units)
        let (before, after) = (Units(masked[..<start]), Units(masked[end...]))
        let isExact =
            trailingRun(of: marker[0], in: before) == marker.count
            && leadingRun(of: marker[0], in: after) == marker.count
        guard isExact, endsWithOpener(before, of: marker[0], length: marker.count) else { return nil }
        return result(
            [Units(units[..<(start - marker.count)]), selected, Units(units[(end + marker.count)...])],
            start - marker.count, length: selected.count, unwrapped: true)
    }

    /// `** text**` is not bold in CommonMark: the spaces at the edges stay outside the markers.
    func wrapBold() -> MarkdownFormatResult {
        let marker = [asterisk, asterisk]
        let blank = selected.prefix(while: isWhitespace).count
        let isBlank = blank == selected.count
        let lead = isBlank ? 0 : blank
        let trail = isBlank ? 0 : selected.reversed().prefix(while: isWhitespace).count
        let core = Units(selected[lead..<(selected.count - trail)])
        let from = start + lead
        return result(
            [Units(units[..<from]), marker, core, marker, Units(units[(from + core.count)...])], from + marker.count,
            length: core.count)
    }

    // MARK: link and list

    func link() -> MarkdownFormatResult {
        // The caret goes to what is missing: the text, or the address.
        let caret = selected.isEmpty ? start + 1 : start + selected.count + 3
        return result([before, Units("[".utf16), selected, Units("]()".utf16), after], caret)
    }

    /// Every touched line, whole.
    func list() -> MarkdownFormatResult {
        let marker = Units("- ".utf16)
        let lineStart = (before.lastIndex(of: newline) ?? -1) + 1
        guard !selected.isEmpty else {
            return result([Units(units[..<lineStart]), marker, Units(units[lineStart...])], start + marker.count)
        }
        let lineEnd = units[(end - 1)...].firstIndex(of: newline) ?? units.count
        let lines = units[lineStart..<lineEnd].split(separator: newline, omittingEmptySubsequences: false)
        let listed = Units(lines.map { marker + $0 }.joined(separator: [newline]))
        return result(
            [Units(units[..<lineStart]), listed, Units(units[lineEnd...])], start + marker.count,
            length: end - start + marker.count * (lines.count - 1))
    }

    // MARK: code

    /// Several lines: a fence longer than any run of backticks inside, on lines of its own.
    func fence() -> MarkdownFormatResult {
        let fence = Units(repeating: backtick, count: max(3, longestBacktickRun(selected) + 1))
        let lead: Units = before.isEmpty || before.last == newline ? [] : [newline]
        let end: Units = selected.last == newline ? [] : [newline]
        let trail: Units = after.isEmpty || after.first == newline ? [] : [newline]
        return result(
            [before, lead, fence, [newline], selected, end, fence, trail, after], start + lead.count + fence.count + 1,
            length: selected.count)
    }

    /// Removes the code span right around the selection, with the space of padding it may have.
    func unwrapCode() -> MarkdownFormatResult? {
        for pad in [0, 1] {
            if pad == 1, !(before.last == space && after.first == space) { continue }
            let (outerBefore, outerAfter) = (Units(before.dropLast(pad)), Units(after.dropFirst(pad)))
            let ticks = trailingRun(of: backtick, in: outerBefore)
            guard ticks > 0, leadingRun(of: backtick, in: outerAfter) == ticks,
                endsWithOpener(outerBefore, of: backtick, length: ticks)
            else { continue }
            let cut = ticks + pad
            return result(
                [Units(before.dropLast(cut)), selected, Units(after.dropFirst(cut))], start - cut,
                length: selected.count, unwrapped: true)
        }
        return nil
    }

    /// A code span that touches the selection is merged with it under one delimiter: apart, the first backtick
    /// would close at the last one and the inner ones would show.
    func wrapCode() -> MarkdownFormatResult {
        var (from, to) = (start, end)
        var (head, tail) = (Units(), Units())
        for span in codeSpans(units) {
            if span.upperBound == start, span.lowerBound < start {
                (from, head) = (span.lowerBound, codeSpanContent(Units(units[span])))
            } else if span.lowerBound == end, span.upperBound > end {
                (to, tail) = (span.upperBound, codeSpanContent(Units(units[span])))
            }
        }
        let code = head + selected + tail
        let marker = Units(repeating: backtick, count: longestBacktickRun(code) + 1)
        let needsPad = code.first == backtick || code.last == backtick || hasPadding(code)
        let pad: Units = needsPad ? [space] : []
        return result(
            [Units(units[..<from]), marker, pad, code, pad, marker, Units(units[to...])],
            from + marker.count + pad.count + head.count, length: selected.count)
    }
}

/// JavaScript's `trim()`; a half of a surrogate pair is no space.
private func isWhitespace(_ unit: UInt16) -> Bool {
    Unicode.Scalar(unit).map { $0.properties.isWhitespace && $0 != "\u{85}" || $0 == "\u{FEFF}" } ?? false
}

private func leadingRun(of unit: UInt16, in units: some Sequence<UInt16>) -> Int {
    units.prefix { $0 == unit }.count
}

private func trailingRun(of unit: UInt16, in units: Units) -> Int { leadingRun(of: unit, in: units.reversed()) }

/// The runs of [unit], in order.
private func runs(of unit: UInt16, in units: ArraySlice<UInt16>) -> [Range<Int>] {
    var (runs, index) = ([Range<Int>](), units.startIndex)
    while let from = units[index...].firstIndex(of: unit) {
        index = units[from...].firstIndex { $0 != unit } ?? units.endIndex
        runs.append(from..<index)
    }
    return runs
}

private func longestBacktickRun(_ units: Units) -> Int { runs(of: backtick, in: units[...]).map(\.count).max() ?? 0 }

private func firstBlankLine(in units: ArraySlice<UInt16>) -> Int? {
    units.indices.dropLast().first { units[$0] == newline && units[$0 + 1] == newline }
}

/// Whether the run of markers that ends [before] opens a span rather than closing an earlier one. Spans do not
/// cross a blank line, so an odd number of such runs in the paragraph means that the last one is open. So the
/// neighbours of `gap` in `**one**gap**two**` keep their markers.
private func endsWithOpener(_ before: Units, of unit: UInt16, length: Int) -> Bool {
    let blankLine = before.indices.dropLast().last { before[$0] == newline && before[$0 + 1] == newline }
    let paragraph = before[(blankLine.map { $0 + 1 } ?? 0)...]
    return runs(of: unit, in: paragraph).count { $0.count == length } % 2 == 1
}

/// The inline code spans, delimiters included. A run of backticks opens one only if a later run of the same
/// length closes it before a blank line (CommonMark 0.31.2).
private func codeSpans(_ units: Units) -> [Range<Int>] {
    let ticks = runs(of: backtick, in: units[...])
    var (spans, index) = ([Range<Int>](), 0)
    while index < ticks.count {
        let open = ticks[index]
        guard let close = ticks.indices.first(where: { $0 > index && ticks[$0].count == open.count }),
            firstBlankLine(in: units[open.lowerBound..<ticks[close].lowerBound]) == nil
        else {
            index += 1
            continue
        }
        spans.append(open.lowerBound..<ticks[close].upperBound)
        index = close + 1
    }
    return spans
}

/// The same length, with spaces in the place of inline code.
private func maskCodeSpans(_ units: Units) -> Units {
    codeSpans(units).reduce(into: units) { masked, span in
        masked.replaceSubrange(span, with: repeatElement(space, count: span.count))
    }
}

/// A space on both sides of something: CommonMark strips one from each side.
private func hasPadding(_ code: Units) -> Bool {
    code.first == space && code.last == space && code.contains { $0 != space }
}

private func codeSpanContent(_ span: Units) -> Units {
    let ticks = leadingRun(of: backtick, in: span)
    let inner = Units(span.dropFirst(ticks).dropLast(ticks))
    return hasPadding(inner) ? Units(inner.dropFirst().dropLast()) : inner
}
