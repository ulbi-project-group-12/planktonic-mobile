import CoreGraphics
import Testing

@testable import AppCore

struct AttachmentZoomGeometryTests {
    @Test func aZoomedImagePanIsClampedToItsEdges() {
        let clamped = AttachmentZoomGeometry.clampedPanOffset(
            proposed: CGSize(width: 150, height: -50),
            imageSize: CGSize(width: 100, height: 100),
            containerSize: CGSize(width: 200, height: 200), scale: 2)

        #expect(clamped == CGSize(width: 100, height: -50))
    }

    @Test func anAxisThatStillFitsDoesNotPan() {
        let clamped = AttachmentZoomGeometry.clampedPanOffset(
            proposed: CGSize(width: 150, height: 90),
            imageSize: CGSize(width: 400, height: 100),
            containerSize: CGSize(width: 200, height: 200), scale: 2)

        #expect(clamped == CGSize(width: 100, height: 0))
    }

    @Test func scaleOneAndInvalidGeometryKeepTheOffsetAtZero() {
        #expect(
            AttachmentZoomGeometry.clampedPanOffset(
                proposed: CGSize(width: 50, height: 50), imageSize: CGSize(width: 100, height: 100),
                containerSize: CGSize(width: 200, height: 200), scale: 1) == .zero)
        #expect(
            AttachmentZoomGeometry.clampedPanOffset(
                proposed: CGSize(width: 50, height: 50), imageSize: .zero,
                containerSize: CGSize(width: 200, height: 200), scale: 2) == .zero)
    }
}
