import APIClient
import Foundation
import OpenAPIRuntime
import OpenAPIURLSession

/// Builds the generated client for one configuration.
public enum APIFactory {
    /// The api writes dates with `Date.toISOString()` (`2026-11-01T10:00:00.000Z`), which the
    /// runtime's default `.iso8601` rejects for its milliseconds (UL-504).
    static let serverConfiguration = Configuration(dateTranscoder: ServerDateTranscoder())

    /// API answers are never cacheable for this client: file signing and download answers carry
    /// short-lived presigned links, and even memory-only reuse would outlive the access decision
    /// that made them. Native sign-in uses bearer tokens, so the session carries no cookies either.
    public static func uncachedTransport() -> URLSessionTransport {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.urlCache = nil
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        return URLSessionTransport(
            configuration: .init(session: URLSession(configuration: configuration)))
    }

    public static func client(
        configuration: AppConfiguration,
        transport: any ClientTransport = APIFactory.uncachedTransport(),
        onUpdateRequired: @escaping @Sendable (UpdateRequirement) async -> Void
    ) -> Client {
        Client(
            serverURL: configuration.apiBaseURL,
            configuration: serverConfiguration,
            transport: transport,
            middlewares: [
                AppHeadersMiddleware(
                    appVersion: configuration.appVersion, onUpdateRequired: onUpdateRequired)
            ]
        )
    }

    /// The client the signed-in app uses (UL-499). Middlewares, outermost first: the native headers
    /// and the 426 watch; what a refusal takes is told; error answers become `APIError`; the access token, with one refresh and a
    /// retry on 401. The refresh itself goes through a client without the auth middleware, so a
    /// refresh can never start another one. [onSessionEnded] runs when the server rejects the
    /// refresh token: the pair is already gone from [tokens] by then.
    ///
    /// The result sends nothing by itself: `SessionClient.current` hands out a client that belongs to
    /// one sign-in (UL-781).
    public static func authenticatedClient(
        configuration: AppConfiguration,
        transport: any ClientTransport = APIFactory.uncachedTransport(),
        tokens: any TokenStore,
        onSessionEnded: @escaping @Sendable () async -> Void,
        onUpdateRequired: @escaping @Sendable (UpdateRequirement) async -> Void
    ) -> SessionClient {
        let headers = AppHeadersMiddleware(
            appVersion: configuration.appVersion, onUpdateRequired: onUpdateRequired)
        let refreshClient = Client(
            serverURL: configuration.apiBaseURL,
            configuration: serverConfiguration,
            transport: transport,
            middlewares: [headers, APIErrorMiddleware()]
        )
        let refresher = TokenRefresher(
            tokens: tokens,
            refresh: { refreshToken in
                let answer = try await refreshClient.authRefresh(
                    body: .json(.init(refreshToken: refreshToken))
                ).ok.body.json
                // X-Client: ios always gets the new refresh token in the body (UL-492).
                guard let rotated = answer.refreshToken else {
                    throw APIError(status: 502, code: "app.refresh_token_missing")
                }
                return SessionTokens(accessToken: answer.accessToken, refreshToken: rotated)
            },
            onSessionEnded: onSessionEnded
        )
        let (sightings, refusedPlaces) = (ChannelSightings(), RefusedPlaces())
        return SessionClient(tokens: tokens, sightings: sightings, refusedPlaces: refusedPlaces) { signIn in
            Client(
                serverURL: configuration.apiBaseURL,
                configuration: serverConfiguration,
                transport: transport,
                middlewares: [
                    headers, RefusedPlacesMiddleware(places: refusedPlaces, signIn: signIn), APIErrorMiddleware(),
                    AuthMiddleware(tokens: tokens, refresher: refresher, signIn: signIn),
                    ChannelSightingsMiddleware(sightings: sightings), AttachmentRepairMiddleware(),
                    DepartureMiddleware(),
                ]
            )
        }
    }

    /// The iOS rule of `GET /api/config/mobile`, for `UpdateGate`.
    public static func iosRule(from client: Client) async throws -> MobilePlatformRule {
        let config = try await client.configMobile().ok.body.json
        return MobilePlatformRule(minVersion: config.ios.minVersion, storeURL: config.ios.storeUrl)
    }
}

/// ISO 8601 with or without fractional seconds; written with milliseconds, as the api does.
struct ServerDateTranscoder: DateTranscoder {
    private static let fractional = Date.ISO8601FormatStyle(includingFractionalSeconds: true)
    private static let whole = Date.ISO8601FormatStyle()

    func encode(_ date: Date) throws -> String {
        date.formatted(Self.fractional)
    }

    func decode(_ string: String) throws -> Date {
        if let date = try? Self.fractional.parse(string) { return date }
        if let date = try? Self.whole.parse(string) { return date }
        throw DecodingError.dataCorrupted(
            .init(
                codingPath: [], debugDescription: "Expected an ISO 8601 date, got \(string)",
                underlyingError: UnreadableDate()))
    }

    /// Tells an answer with an unreadable date from one that is no such answer at all.
    struct UnreadableDate: Error {}
}
