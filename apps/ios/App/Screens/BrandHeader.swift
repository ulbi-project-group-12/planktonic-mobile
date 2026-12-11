import SwiftUI

/// The mark from the brand kit (Assets: BrandMark, a light and a dark variant) above the product
/// name. The name comes from the build settings (Config/Product.xcconfig), never a literal.
struct BrandHeader: View {
    static let displayName =
        Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String ?? ""

    var markSize: CGFloat = 96

    var body: some View {
        VStack(spacing: 16) {
            Image("BrandMark")
                .resizable()
                .scaledToFit()
                .frame(width: markSize, height: markSize)
                .accessibilityHidden(true)
            Text(verbatim: Self.displayName)
                .font(.largeTitle.bold())
        }
    }
}

#Preview {
    BrandHeader()
}
