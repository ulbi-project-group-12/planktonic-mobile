/// An app version as the api reads it from `X-App-Version` (UL-493): `major.minor.patch`, each part
/// a number without a leading zero and at most nine digits, the same rule as `APP_VERSION_PATTERN`
/// in packages/contracts/src/mobile.ts. Versions compare part by part as numbers, so `1.10.0` is
/// above `1.9.0`.
public struct AppVersion: Comparable, Hashable, Sendable, CustomStringConvertible {
    public let major: Int
    public let minor: Int
    public let patch: Int

    public init(major: Int, minor: Int, patch: Int) {
        self.major = major
        self.minor = minor
        self.patch = patch
    }

    /// Nil unless `string` is exactly `major.minor.patch` (no `v`, no fourth part, no `-beta`).
    public init?(_ string: String) {
        let parts = string.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3 else { return nil }
        var numbers: [Int] = []
        for part in parts {
            guard
                (1...9).contains(part.count),
                part.allSatisfy({ $0.isASCII && $0.isNumber }),
                part.count == 1 || part.first != "0",
                let number = Int(part)
            else { return nil }
            numbers.append(number)
        }
        self.init(major: numbers[0], minor: numbers[1], patch: numbers[2])
    }

    public var description: String { "\(major).\(minor).\(patch)" }

    public static func < (lhs: AppVersion, rhs: AppVersion) -> Bool {
        (lhs.major, lhs.minor, lhs.patch) < (rhs.major, rhs.minor, rhs.patch)
    }
}
