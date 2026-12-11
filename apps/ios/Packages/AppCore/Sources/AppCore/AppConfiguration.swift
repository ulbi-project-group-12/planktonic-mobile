import Foundation

/// Where a build talks to. Each Xcode configuration is one environment (project.yml): Debug is
/// `dev`, Staging is `staging`, Release is `prod`.
public enum AppEnvironment: String, CaseIterable, Sendable {
    /// The api on the developer's Mac (`pnpm dev`), which the simulator reaches at localhost.
    case dev
    case staging
    case prod
}

/// What the build settings tell the app at launch, read from its Info.plist (App/Info.plist, filled
/// from Config/*.xcconfig).
public struct AppConfiguration: Equatable, Sendable {
    /// Info.plist keys. Values are build settings; an unset setting arrives as an empty string.
    public enum InfoKey {
        public static let environment = "AppEnvironment"
        public static let domain = "AppDomain"
        public static let apiBaseURL = "APIBaseURL"
        public static let version = "CFBundleShortVersionString"
    }

    /// A launch environment variable that replaces the api address of a `dev` build, for an api on
    /// another port or machine: `SIMCTL_CHILD_API_BASE_URL=http://192.168.1.5:3001 make run`.
    /// Other environments ignore it, so a release build cannot be pointed elsewhere.
    public static let devOverrideVariable = "API_BASE_URL"

    public enum Failure: Error, Equatable, Sendable {
        case unknownEnvironment(String)
        /// Staging and prod derive their address from the product domain, which the repository
        /// never holds: build with `make build APP_DOMAIN=…` or Config/Local.xcconfig.
        case domainMissing(AppEnvironment)
        case invalidBaseURL(String)
        case invalidVersion(String)
    }

    public let environment: AppEnvironment
    /// The server root; the generated client adds the `/api/...` paths.
    public let apiBaseURL: URL
    public let appVersion: AppVersion

    public init(environment: AppEnvironment, apiBaseURL: URL, appVersion: AppVersion) {
        self.environment = environment
        self.apiBaseURL = apiBaseURL
        self.appVersion = appVersion
    }

    /// Reads the configuration. `APIBaseURL`, when set, is the address; otherwise staging is
    /// `https://staging.<domain>` and prod `https://app.<domain>` (docs/server-setup.md), where the api
    /// answers under `/api` on the same host as the web app.
    public init(
        info: [String: Any],
        processEnvironment: [String: String] = [:]
    ) throws(Failure) {
        let rawEnvironment = Self.string(info, InfoKey.environment)
        guard let environment = AppEnvironment(rawValue: rawEnvironment) else {
            throw .unknownEnvironment(rawEnvironment)
        }
        let rawVersion = Self.string(info, InfoKey.version)
        guard let version = AppVersion(rawVersion) else { throw .invalidVersion(rawVersion) }

        var address = Self.string(info, InfoKey.apiBaseURL)
        if environment == .dev, let override = processEnvironment[Self.devOverrideVariable],
            !override.isEmpty
        {
            address = override
        }
        if address.isEmpty {
            let domain = Self.string(info, InfoKey.domain)
            guard !domain.isEmpty else { throw .domainMissing(environment) }
            let host = environment == .staging ? "staging" : "app"
            address = "https://\(host).\(domain)"
        }
        guard let url = Self.serverURL(address) else { throw .invalidBaseURL(address) }
        self.init(environment: environment, apiBaseURL: url, appVersion: version)
    }

    private static func string(_ info: [String: Any], _ key: String) -> String {
        (info[key] as? String)?.trimmingCharacters(in: .whitespaces) ?? ""
    }

    /// An http(s) URL with a host and nothing after it but an optional `/`.
    private static func serverURL(_ string: String) -> URL? {
        guard
            let components = URLComponents(string: string),
            let scheme = components.scheme?.lowercased(), scheme == "https" || scheme == "http",
            let host = components.host, !host.isEmpty, !host.hasSuffix("."),
            components.path.isEmpty || components.path == "/",
            components.query == nil, components.fragment == nil
        else { return nil }
        return components.url
    }
}
