import Foundation

/// The second factor as the user types it (TwoFactorCodeSchema in
/// packages/contracts/src/auth/two-factor.ts): 6 authenticator digits, or one recovery code
/// shown as XXXX-XXXX from an alphabet without 0, O, 1 and I.
public enum TwoFactorCode {
    private static let recoveryAlphabet = Set("ABCDEFGHJKLMNPQRSTUVWXYZ23456789abcdefghjklmnpqrstuvwxyz")

    /// The code to send, or nil while it is not a whole code yet. Spaces are dropped (authenticator
    /// apps show `123 456`) and a recovery code typed without its dash gets one.
    public static func normalized(_ text: String) -> String? {
        let compact = text.filter { !$0.isWhitespace }
        if compact.count == 6, compact.allSatisfy({ $0.isASCII && $0.isNumber }) { return compact }
        let letters = compact.filter { $0 != "-" }
        let dashes = compact.count - letters.count
        guard letters.count == 8, dashes <= 1, letters.allSatisfy(recoveryAlphabet.contains) else { return nil }
        if dashes == 1, compact.firstIndex(of: "-") != compact.index(compact.startIndex, offsetBy: 4) {
            return nil
        }
        return "\(letters.prefix(4))-\(letters.suffix(4))".uppercased()
    }
}
