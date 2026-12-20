import AppKit
import SwiftUI
import Testing

@testable import AppCore

@MainActor
struct FeedRowTests {
    private final class Reports {
        var last: Bool?
    }

    /// A message 60 points high under a divider of 40: 106 with the gap. The viewport is far taller and ends [visible]
    /// points into the message.
    private func shows(_ visible: Double, divider: Bool) async -> Bool? {
        let reports = Reports()
        let above = divider ? 46.0 : 0
        let row = FeedRow(viewport: FeedViewport(top: -500, bottom: above + visible)) { reports.last = $0 } header: {
            if divider { Color.red.frame(height: 40) }
        } message: {
            Color.blue.frame(height: 60)
        }
        let size = NSSize(width: 200, height: above + 60)
        let window = NSWindow(contentRect: NSRect(origin: .zero, size: size), styleMask: .borderless, backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.contentView = NSHostingView(rootView: row.ignoresSafeArea())
        window.layoutIfNeeded()
        await quiet(rounds: 20)
        return reports.last
    }

    /// 29 of 60 points are less than half of the message, but 75 of 106 are more than half of the two.
    @Test(arguments: [false, true]) func theDividerDoesNotCountAsAPartOfTheMessage(divider: Bool) async {
        #expect(await shows(29, divider: divider) == false)
        #expect(await shows(31, divider: divider) == true)
    }
}
