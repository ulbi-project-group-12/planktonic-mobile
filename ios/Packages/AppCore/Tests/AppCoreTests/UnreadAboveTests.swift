import Foundation
import Testing

@testable import AppCore

private let aboveMe = "00000000-0000-4000-8000-000000000001"
private let aboveOther = "00000000-0000-4000-8000-000000000002"

private func row(_ seq: Int64, own: Bool = false) -> SeqAuthorship {
    SeqAuthorship(seq: seq, authorId: own ? aboveMe : aboveOther)
}

struct UnreadAboveTests {
    @Test func theFirstUnreadIsTheFirstForeignPositionNotTheNextSeq() {
        let rows = [row(11, own: true), row(12, own: true), row(13)]
        #expect(firstUnreadInLoaded(rows, lastReadSeq: 10, currentUserID: aboveMe) == 13)
        #expect(firstUnreadPosition(
            unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1), messages: rows, currentUserID: aboveMe) == 13)
    }

    @Test func aGapInLoadedRowsProvesNoFirstUnread() {
        let rows = [row(11, own: true), row(13)]
        #expect(firstUnreadInLoaded(rows, lastReadSeq: 10, currentUserID: aboveMe) == nil)
        // The fallback is only the earliest possible position, never a count-derived page choice.
        #expect(firstUnreadPosition(
            unread: ChannelUnread(lastReadSeq: 10, unreadCount: 2), messages: rows, currentUserID: aboveMe) == 11)
    }

    @Test func theOpeningDecisionNeverUsesTheCountAsADistance() {
        let unread = ChannelUnread(lastReadSeq: 100, unreadCount: 80)
        // More than a page is unread, yet the newest page starts at the boundary and proves it:
        // opening at the live end is correct because the reader can read down contiguously.
        let live = (101...150).map { row(Int64($0)) }
        #expect(firstUnreadTarget(unread: unread, liveMessages: live, currentUserID: aboveMe) == nil)

        // Only five are unread, but they end before this newest page starts. The count says
        // nothing about distance, so the feed opens at the earliest possible unread position.
        let few = ChannelUnread(lastReadSeq: 80, unreadCount: 5)
        #expect(firstUnreadTarget(unread: few, liveMessages: live, currentUserID: aboveMe) == 81)
    }

    @Test func acrossAHoleTheBarKeepsTheServersTotal() {
        let unread = ChannelUnread(lastReadSeq: 10, unreadCount: 30)
        let rows = (40...89).map { row(Int64($0)) }
        let counter = UnreadAboveCounter(
            unread: unread, messages: rows, currentUserID: aboveMe, liveReachesEnd: false)
        #expect(counter.count(firstVisibleSeq: 50, readThroughSeq: 10) == 30)
    }

    @Test func aWindowWithoutAHoleAboveTheScreenCountsItsOwnRows() {
        // 200 unread from 101; the window around it is loaded, the live end is far away.
        let rows = (75...124).map { row(Int64($0), own: $0 == 102) }
        let counter = UnreadAboveCounter(
            unread: ChannelUnread(lastReadSeq: 100, unreadCount: 200), messages: rows,
            currentUserID: aboveMe, liveReachesEnd: false)
        #expect(counter.count(firstVisibleSeq: 104, readThroughSeq: 100) == 2)
        // One missing row may be anything: the total stays.
        let holed = UnreadAboveCounter(
            unread: ChannelUnread(lastReadSeq: 100, unreadCount: 200), messages: rows.filter { $0.seq != 102 },
            currentUserID: aboveMe, liveReachesEnd: false)
        #expect(holed.count(firstVisibleSeq: 104, readThroughSeq: 100) == 200)
    }

    @Test func contiguousRowsToTheLiveEndCountOnlyForeignPositionsAboveTheViewport() {
        // 11 and 12 are read through; 13 and 16 are own; 14, 15 and 17 lie above visible 18.
        let rows = [
            row(11), row(12), row(13, own: true), row(14), row(15), row(16, own: true),
            row(17), row(18), row(19), row(20),
        ]
        let counter = UnreadAboveCounter(
            unread: ChannelUnread(lastReadSeq: 10, unreadCount: 8), messages: rows,
            currentUserID: aboveMe, liveReachesEnd: true)
        #expect(counter.count(firstVisibleSeq: 18, readThroughSeq: 12) == 3)
    }

    @Test func rowsReadContiguouslyLeaveTheBarBeforeTheServerConfirms() {
        let rows = (11...20).map { row(Int64($0)) }
        let counter = UnreadAboveCounter(
            unread: ChannelUnread(lastReadSeq: 10, unreadCount: 8), messages: rows,
            currentUserID: aboveMe, liveReachesEnd: true)
        #expect(counter.count(firstVisibleSeq: 18, readThroughSeq: 10) == 7)
        #expect(counter.count(firstVisibleSeq: 18, readThroughSeq: 16) == 1)
        #expect(counter.count(firstVisibleSeq: 18, readThroughSeq: 17) == 0)
    }

    /// 11...16 were read here and the server has not confirmed it; a jump took their rows away.
    @Test func rowsReadHereAreNotCountedAfterAJumpReplacedThePage() {
        let unread = ChannelUnread(lastReadSeq: 10, unreadCount: 90)
        for reachesEnd in [false, true] {
            let counter = UnreadAboveCounter(
                unread: unread, messages: (51...100).map { row(Int64($0)) }, currentUserID: aboveMe,
                liveReachesEnd: reachesEnd)
            // At the live end the rows below the screen are known, 81...100.
            let below = reachesEnd ? 20 : 0
            #expect(counter.count(firstVisibleSeq: 81, readThroughSeq: 16, readHere: 6) == 84 - below)
            #expect(counter.count(firstVisibleSeq: 81, readThroughSeq: 10) == 90 - below)
            // The rows above the screen are a fact, whatever the count says.
            #expect(counter.count(firstVisibleSeq: 81, readThroughSeq: 16, readHere: 90) == 30)
        }
    }

    /// 11 and 13 are own: the second message counted above 10 is 14.
    @Test func theCountedEndIsTheLastMessageOfTheCount() {
        let rows = [row(11, own: true), row(12), row(13, own: true), row(14), row(15, own: true), row(16)]
        var walk = CountedEnd(ProvenUnread(pointer: 10, count: 2), currentUserID: aboveMe.uppercased())
        walk.pass(rows, holes: false)
        #expect(walk.end == 14 && walk.left == 0)

        // Position 12 is missing and may be anybody's.
        let holed = rows.filter { $0.seq != 12 }
        var loaded = CountedEnd(ProvenUnread(pointer: 10, count: 2), currentUserID: aboveMe)
        loaded.pass(holed, holes: false)
        #expect(loaded.end == 11 && loaded.left == 2)
        loaded.pass(holed, holes: true)
        #expect(loaded.end == 14 && loaded.left == 0)
        var missing = CountedEnd(ProvenUnread(pointer: 10, count: 2), currentUserID: aboveMe)
        missing.pass([row(20)], holes: true)
        #expect(missing.end == 12 && missing.left == 0)
    }

    @Test func knownForeignRowsAboveTheViewportAreAFloorEvenWhenTheServerLags() {
        // The loaded rows do not reach the live end contiguously enough for an exact count, but
        // the two foreign rows before the viewport are facts and survive a stale smaller total.
        let rows = [row(11), row(12), row(30)]
        let counter = UnreadAboveCounter(
            unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1), messages: rows,
            currentUserID: aboveMe, liveReachesEnd: false)
        #expect(counter.count(firstVisibleSeq: 30, readThroughSeq: 10) == 2)
    }

    @Test func nothingIsCountedWithoutAVisibleRowOrAFirstUnread() {
        let rows = [row(11), row(12)]
        let counter = UnreadAboveCounter(
            unread: ChannelUnread(lastReadSeq: 10, unreadCount: 2), messages: rows,
            currentUserID: aboveMe, liveReachesEnd: true)
        #expect(counter.count(firstVisibleSeq: nil, readThroughSeq: 10) == 0)
        #expect(counter.count(firstVisibleSeq: 11, readThroughSeq: 10) == 0)
    }
}

struct NewDividerTests {
    @Test func theDividerAdvancesOverContiguousOwnRowsOnly() {
        let rows = [row(10), row(11, own: true), row(12, own: true), row(13)]
        #expect(newDividerSeq(messages: rows, firstUnreadSeq: 11, hasOlder: true, currentUserID: aboveMe) == 13)
        // A gap stops the proof: the divider stays at the earliest position rather than visually
        // skipping a foreign unread row that may hide in it.
        #expect(newDividerSeq(
            messages: [row(10), row(11, own: true), row(13)], firstUnreadSeq: 11, hasOlder: true,
            currentUserID: aboveMe) == 11)
    }

    @Test func theDividerNeverAppearsAboveAPageThatMerelyStartsLater() {
        #expect(newDividerSeq(
            messages: [row(20), row(21)], firstUnreadSeq: 15, hasOlder: true, currentUserID: aboveMe) == nil)
        #expect(newDividerSeq(
            messages: [row(20), row(21)], firstUnreadSeq: 15, hasOlder: false, currentUserID: aboveMe) == 20)
    }
}

struct FeedViewportTests {
    @Test func aRowCountsAsShownOnceHalfOfItIsInsideTheViewport() {
        let viewport = FeedViewport(top: 100, bottom: 500)
        #expect(viewport.shows(rowTop: 100, rowBottom: 140))
        #expect(viewport.shows(rowTop: 80, rowBottom: 120))
        #expect(!viewport.shows(rowTop: 70, rowBottom: 110))
        // Laid out by the lazy stack, but past either edge.
        #expect(!viewport.shows(rowTop: 500, rowBottom: 540))
        #expect(!viewport.shows(rowTop: 40, rowBottom: 100))
    }

    @Test func aRowTallerThanTheViewportCountsWhenItFillsHalfOfIt() {
        let viewport = FeedViewport(top: 0, bottom: 400)
        // Half of a 2000-point message never fits; it must still be readable.
        #expect(viewport.shows(rowTop: -300, rowBottom: 1700))
        #expect(!viewport.shows(rowTop: 250, rowBottom: 2250))
    }

    @Test func aRowUnderTheUnreadBarIsNotShown() {
        #expect(FeedViewport(top: 100, bottom: 500).shows(rowTop: 105, rowBottom: 145))
        #expect(!FeedViewport(top: 100, bottom: 500, coveredTop: 50).shows(rowTop: 105, rowBottom: 145))
    }

    @Test func theBarDoesNotMakeLessOfARowEnough() {
        let viewport = FeedViewport(top: 0, bottom: 100, coveredTop: 60)
        // 20 of 50 points; 25 are half.
        #expect(!viewport.shows(rowTop: 80, rowBottom: 130))
        #expect(viewport.shows(rowTop: 75, rowBottom: 125))
        // A long message needs half the screen, or all that the bar leaves.
        #expect(!viewport.shows(rowTop: 61, rowBottom: 1000))
        #expect(viewport.shows(rowTop: 60, rowBottom: 1000))
        #expect(viewport.shows(rowTop: -500, rowBottom: 500))
        let lowBar = FeedViewport(top: 0, bottom: 400, coveredTop: 60)
        #expect(!lowBar.shows(rowTop: 201, rowBottom: 2000))
        #expect(lowBar.shows(rowTop: 200, rowBottom: 2000))
    }

    @Test func nothingIsShownInAViewportWithoutRoom() {
        #expect(!FeedViewport(top: 100, bottom: 100).shows(rowTop: 90, rowBottom: 110))
        #expect(!FeedViewport(top: 100, bottom: 130, coveredTop: 50).shows(rowTop: 90, rowBottom: 200))
    }
}
