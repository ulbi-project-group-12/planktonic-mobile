import CoreGraphics
import CoreImage
import CoreImage.CIFilterBuiltins

/// A QR code, one pixel a module: dark on white in both themes, with the white border that scanners need.
public struct QRCode {
    public let image: CGImage

    /// The border in modules, as the standard asks.
    private static let border: CGFloat = 4

    /// Nil when [text] is too long for a code.
    public init?(_ text: String) {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let code = filter.outputImage else { return nil }
        let whole = code.extent.insetBy(dx: -Self.border, dy: -Self.border)
        // Nothing of it is kept for later: the text can be a secret.
        let context = CIContext(options: [.cacheIntermediates: false])
        guard let image = context.createCGImage(code.composited(over: CIImage(color: .white).cropped(to: whole)), from: whole)
        else { return nil }
        self.image = image
    }
}
