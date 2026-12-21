import CoreGraphics

/// Geometry of the full-screen image viewer, independent of SwiftUI so the pan limits are testable.
public enum AttachmentZoomGeometry {
    /// Clamps a drag offset for an image shown with `scaledToFit` and magnified by [scale].
    /// The image may move only while it is larger than its container; an axis that still fits
    /// stays centred. At scale one the offset is always zero, so horizontal paging owns the drag.
    public static func clampedPanOffset(
        proposed: CGSize, imageSize: CGSize, containerSize: CGSize, scale: CGFloat
    ) -> CGSize {
        guard scale > 1, imageSize.width > 0, imageSize.height > 0,
            containerSize.width > 0, containerSize.height > 0
        else { return .zero }
        let fit = min(containerSize.width / imageSize.width, containerSize.height / imageSize.height)
        let width = imageSize.width * fit * scale
        let height = imageSize.height * fit * scale
        let horizontal = max(0, (width - containerSize.width) / 2)
        let vertical = max(0, (height - containerSize.height) / 2)
        return CGSize(
            width: min(max(proposed.width, -horizontal), horizontal),
            height: min(max(proposed.height, -vertical), vertical))
    }
}
