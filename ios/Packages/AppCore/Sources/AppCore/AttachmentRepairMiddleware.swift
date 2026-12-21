import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime

/// Removes malformed attachment entries from message answers before the generated decoder sees
/// them. One bad file must not take its message — or the whole page — down with it; the entries
/// that still match the contract stay. The middleware repairs the transport copy only and never
/// fills in or invents attachment data.
struct AttachmentRepairMiddleware: ClientMiddleware {
    /// Message answers are small next to this; a larger one is an error rather than a feed page.
    static let maxBodyBytes = 16 * 1024 * 1024

    /// Operations whose successful answer carries channel messages with attachments.
    static let operations: Set<String> = [
        Operations.MessagesList.id,
        Operations.MessagesCreate.id,
        Operations.MessagesUpdate.id,
        Operations.MessagesDelete.id,
        Operations.MessagesForward.id,
        Operations.ThreadsList.id,
        Operations.ThreadsCreate.id,
        Operations.ThreadsUpdate.id,
        Operations.ThreadsDelete.id,
    ]

    func intercept(
        _ request: HTTPRequest,
        body: HTTPBody?,
        baseURL: URL,
        operationID: String,
        next: @Sendable (HTTPRequest, HTTPBody?, URL) async throws -> (HTTPResponse, HTTPBody?)
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let (response, responseBody) = try await next(request, body, baseURL)
        guard Self.operations.contains(operationID), (200..<300).contains(response.status.code),
            let responseBody
        else { return (response, responseBody) }

        let data = try await Data(collecting: responseBody, upTo: Self.maxBodyBytes)
        return (response, HTTPBody(Self.repairingAttachments(in: data)))
    }

    /// The answer with every malformed attachment entry removed, or the original bytes when no
    /// repair was needed or the document itself is not JSON.
    static func repairingAttachments(in data: Data) -> Data {
        guard let object = try? JSONSerialization.jsonObject(with: data) else { return data }
        let (repaired, changed) = repair(object)
        guard changed, JSONSerialization.isValidJSONObject(repaired),
            let data = try? JSONSerialization.data(withJSONObject: repaired)
        else { return data }
        return data
    }

    private static func repair(_ value: Any) -> (Any, Bool) {
        if let array = value as? [Any] {
            var changed = false
            let repaired = array.map { item -> Any in
                let (value, itemChanged) = repair(item)
                changed = changed || itemChanged
                return value
            }
            return (repaired, changed)
        }
        guard let object = value as? [String: Any] else { return (value, false) }

        var repaired = object
        var changed = false
        for (key, item) in object {
            let (value, itemChanged) = repair(item)
            if itemChanged {
                repaired[key] = value
                changed = true
            }
        }
        guard let attachments = repaired["attachments"] else { return (repaired, changed) }
        if attachments is NSNull { return (repaired, changed) }
        guard let entries = attachments as? [Any] else {
            repaired.removeValue(forKey: "attachments")
            return (repaired, true)
        }
        let valid = entries.filter(isValidAttachment)
        if valid.count != entries.count {
            repaired["attachments"] = valid
            changed = true
        }
        return (repaired, changed)
    }

    /// The attachment fields the contract requires. Dimensions may be absent or null; when sent
    /// they must be positive upright sizes, exactly as `file:ready` validates them.
    private static func isValidAttachment(_ value: Any) -> Bool {
        guard let attachment = value as? [String: Any],
            let fileId = attachment["fileId"] as? String, UUID(uuidString: fileId) != nil,
            attachment["name"] is String,
            attachment["mime"] is String,
            attachment["status"] is String,
            let size = integer(attachment["size"]), size >= 0
        else { return false }
        for key in ["width", "height"] {
            guard let raw = attachment[key], !(raw is NSNull) else { continue }
            guard let dimension = integer(raw), dimension > 0 else { return false }
        }
        return true
    }

    private static func integer(_ value: Any?) -> Int? {
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
        let double = number.doubleValue
        guard double.rounded() == double, double >= 0, double <= Double(Int.max) else { return nil }
        return number.intValue
    }
}
