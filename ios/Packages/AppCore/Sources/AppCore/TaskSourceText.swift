import Foundation

/// The title and the description that "Create task" starts with, from the body of a message: the web's
/// `taskDraftFromMessage` (`features/create-task-from-message/model/source-text.ts`).
func taskDraft(fromMessage body: String) -> (title: String, details: String) {
    let line = body.components(separatedBy: "\n").first { !$0.trimmedAsOnServer.isEmpty } ?? ""
    return (
        strippingMarkdown(line).cut(toUTF16: NewTask.titleMax), body.cut(toUTF16: NewTask.descriptionMax)
    )
}

/// One line without the marks of Markdown (`strip-markdown.ts`). What a code span holds stays as it is.
func strippingMarkdown(_ line: String) -> String {
    var spans: [String] = []
    var text = line.replacing("(`+)([\\s\\S]*?)\\1(?!`)") { groups in
        spans.append(groups[2])
        return "\u{FFFF}\(spans.count - 1)\u{FFFF}"
    }
    text = text.replacing("(\\*{1,3})(\\S(?:.*?\\S)?|\\S)\\1") { $0[2] }
    // `\w` of JavaScript is ASCII only.
    text = text.replacing("(?<![A-Za-z0-9_\u{FFFF}])(_{1,3})(\\S(?:.*?\\S)?|\\S)\\1(?![A-Za-z0-9_\u{FFFF}])") { $0[2] }
    text = text.replacing("~~(.*?)~~") { $0[1] }
    text = text.replacing("!?\\[([^\\]]*)\\]\\([^)]*\\)") { $0[1] }
    text = text.replacing("^\\s{0,3}(#{1,6}|>|[-+*]|\\d+\\.)\\s+") { _ in "" }
    text = text.trimmedAsOnServer
    return text.replacing("\u{FFFF}(\\d+)\u{FFFF}") { groups in
        Int(groups[1]).flatMap { spans.indices.contains($0) ? spans[$0] : nil } ?? ""
    }
}

extension String {
    /// Each match of [pattern] becomes what [change] makes of its groups.
    fileprivate func replacing(_ pattern: String, _ change: ([String]) -> String) -> String {
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return self }
        let source = self as NSString
        var result = ""
        var end = 0
        for match in regex.matches(in: self, range: NSRange(location: 0, length: source.length)) {
            result += source.substring(with: NSRange(location: end, length: match.range.location - end))
            result += change(
                (0..<match.numberOfRanges).map {
                    let range = match.range(at: $0)
                    return range.location == NSNotFound ? "" : source.substring(with: range)
                })
            end = match.range.location + match.range.length
        }
        return result + source.substring(from: end)
    }

    /// At most [limit] UTF-16 units, as the server counts, and no half of a character.
    fileprivate func cut(toUTF16 limit: Int) -> String {
        guard utf16.count > limit else { return self }
        var length = 0
        return String(
            prefix { character in
                length += character.utf16.count
                return length <= limit
            })
    }
}
