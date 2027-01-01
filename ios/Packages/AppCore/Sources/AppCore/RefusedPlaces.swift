import Foundation
import HTTPTypes
import OpenAPIRuntime
import Synchronization

/// Something the reader could see and a server's answer says they cannot any more.
enum LostPlace: Equatable, Sendable {
    case workspace(String)
    case project(String, slug: String)
    case channel(String)
    case message(String)
    case task(String, slug: String)
}

/// Hears every refusal of the api the moment it arrives (UL-670): whoever asked, whatever they do with it, and also when
/// their screen, their workspace or the wait for the answer is over. Only the notification centre listens: it shows
/// something of every workspace, and the stores that ask know only their own.
final class RefusedPlaces: Sendable {
    /// What the requests made inside `withValue` are about and only their body names, or nothing of them. Whoever makes one says it.
    @TaskLocal static var unnamed: [LostPlace] = []

    typealias Listener = @MainActor @Sendable (_ signIn: Int, [LostPlace]) -> Void

    private let kept = Mutex<Listener?>(nil)

    /// Until there is one, no answer waits for the main actor.
    var listener: Listener? { kept.withLock { $0 } }

    func listen(_ listener: @escaping Listener) { kept.withLock { $0 = listener } }
}

/// Outside of `APIErrorMiddleware`, which reads the error.
struct RefusedPlacesMiddleware: ClientMiddleware {
    let places: RefusedPlaces
    /// The one the request belongs to.
    let signIn: Int?

    func intercept(
        _ request: HTTPRequest,
        body: HTTPBody?,
        baseURL: URL,
        operationID: String,
        next: @Sendable (HTTPRequest, HTTPBody?, URL) async throws -> (HTTPResponse, HTTPBody?)
    ) async throws -> (HTTPResponse, HTTPBody?) {
        do {
            return try await next(request, body, baseURL)
        } catch {
            if let signIn, let refusal = error.apiError, let listener = places.listener {
                let lost = Self.lost(by: refusal, at: request.path ?? "", unnamed: RefusedPlaces.unnamed)
                // Before whoever asked goes on. What is asked for because of it is about other things than this request.
                if !lost.isEmpty { await RefusedPlaces.$unnamed.withValue([]) { await listener(signIn, lost) } }
            }
            throw error
        }
    }

    /// No more of it than that, or a right that the whole project needs: the app closes its tasks with those.
    private static let ofWhole: Set<String> = [
        "resource.not_found", "access.forbidden", "task.read_forbidden", "task.write_forbidden", "channel.create_forbidden",
    ]

    /// What [refusal] says is lost of the things that [path] names, and of the [unnamed]. The code tells which one; where it
    /// may be either of two, both are lost until the next list. Empty for a refusal of the account, of the right to one action,
    /// or of something beside them, like an invitation or a file.
    static func lost(by refusal: APIError, at path: String, unnamed: [LostPlace] = []) -> [LostPlace] {
        guard [403, 404].contains(refusal.status), let code = refusal.code else { return [] }
        let asked = Asked(path)
        switch code {
        case "workspace.not_found": return [asked.workspace ?? asked.channel].compactMap(\.self)
        case "project.not_found": return [asked.project].compactMap(\.self)
        case "channel.not_found": return [asked.channel].compactMap(\.self) + unnamed
        case "task.source_message_forbidden": return unnamed
        case "task.not_found": return [asked.task].compactMap(\.self)
        // Of a reply's path the code does not tell which of the two: the next read does.
        case "message.not_found": return asked.messages
        default:
            guard ofWhole.contains(code) else { return [] }
            return [asked.project ?? asked.channel ?? asked.workspace].compactMap(\.self)
        }
    }

    /// The things that a path of the api names.
    private struct Asked {
        var workspace, project, channel, task: LostPlace?
        var messages: [LostPlace] = []

        init(_ path: String) {
            let url = URLComponents(string: path)
            var parts = (url?.path ?? "").split(separator: "/").map(String.init)[...]
            if parts.first == "api" { parts.removeFirst() }
            guard ["workspaces", "channels"].contains(parts.first) else { return }
            var slug = ""
            while let name = parts.popFirst() {
                guard let id = parts.first else { break }
                switch name {
                case "workspaces": (slug, workspace) = (id, .workspace(id))
                case "projects": project = .project(id, slug: slug)
                case "channels": channel = .channel(id)
                case "tasks": task = .task(id, slug: slug)
                case "messages", "replies", "pins": messages.append(.message(id))
                default: continue
                }
                parts.removeFirst()
            }
            if let around = url?.queryItems?.first(where: { $0.name == "aroundMessageId" })?.value { messages.append(.message(around)) }
        }
    }
}
