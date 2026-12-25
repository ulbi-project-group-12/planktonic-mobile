import AppKit
import SwiftUI
import Testing

@testable import AppCore

@MainActor
struct FeedRowTests {
    private final class Reports {
        var last: Bool?
    }

    /// The message is 60 points high and only its thread line below it is in the viewport, or also
    /// [visible] points of the message.
    private func showsAboveThread(_ visible: Double) async -> Bool? {
        let reports = Reports()
        let row = FeedRow(viewport: FeedViewport(top: 60 - visible, bottom: 500)) { reports.last = $0 } header: {
        } message: {
            Color.blue.frame(height: 60)
        } footer: {
            Color.green.frame(height: 80)
        }
        let size = NSSize(width: 200, height: 140)
        let window = NSWindow(contentRect: NSRect(origin: .zero, size: size), styleMask: .borderless, backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.contentView = NSHostingView(rootView: row.ignoresSafeArea())
        window.layoutIfNeeded()
        await quiet(rounds: 20)
        return reports.last
    }

    @Test func theThreadLineDoesNotCountAsAPartOfTheMessage() async {
        #expect(await showsAboveThread(1) == false)
        #expect(await showsAboveThread(31) == true)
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
        } footer: {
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
