import Testing

@testable import AppCore

/// A list that has nothing but the rule.
@MainActor
private final class Owner {
    let clock = ManualClock()
    var rule = UnconfirmedRows()
    private(set) var ends = 0

    @discardableResult func connect(hasRows: Bool = true, isShown: Bool = true) -> Bool {
        rule.connected(hasRows: hasRows, isShown: isShown, on: clock) { [weak self] in
            self?.ends += 1
            self?.rule.settle()
        }
    }
    func pass(_ time: Duration) async {
        clock.advance(by: time)
        await quiet(rounds: 5)
    }
}

@MainActor
struct UnconfirmedRowsTests {
    private let owner = Owner()

    @Test func rowsOnScreenHaveTwoSeconds() async {
        #expect(!owner.connect() && owner.rule.isInDoubt)
        await owner.pass(.milliseconds(1_999))
        #expect(owner.ends == 0)
        await owner.pass(.milliseconds(1))
        #expect(owner.ends == 1 && !owner.rule.isInDoubt)
    }

    @Test func connectsInARowShareTheTimeOfTheFirst() async {
        owner.connect()
        await owner.pass(.milliseconds(1_500))
        owner.connect()
        await owner.pass(.milliseconds(500))
        #expect(owner.ends == 1)
        await owner.pass(.seconds(5))
        #expect(owner.ends == 1)
    }

    @Test func aGoodReadEndsItAndTheNextConnectBeginsAnew() async {
        owner.connect()
        await owner.pass(.seconds(1))
        owner.rule.settle()
        await owner.pass(.seconds(5))
        #expect(owner.ends == 0)
        owner.connect()
        await owner.pass(.milliseconds(1_999))
        #expect(owner.ends == 0)
        await owner.pass(.milliseconds(1))
        #expect(owner.ends == 1)
    }

    /// The time was over, but the turn of the list had not come yet when the good read did.
    @Test func aReadThatWinsTheLastMomentKeepsTheRows() async {
        owner.connect()
        owner.clock.advance(by: .seconds(2))
        owner.rule.settle()
        await quiet(rounds: 5)
        #expect(owner.ends == 0)
    }

    @Test func rowsThatNobodySeesGoAtOnce() {
        #expect(owner.connect(isShown: false) && !owner.rule.isInDoubt)
        #expect(!owner.connect(hasRows: false) && !owner.rule.isInDoubt)
        #expect(!owner.connect(hasRows: false, isShown: false))
    }

    @Test func onlyAnAnswerToALaterQuestionConfirms() {
        let before = SavedOrder.next()
        owner.connect()
        #expect(!owner.rule.isConfirmed(by: before) && owner.rule.isConfirmed(by: SavedOrder.next()))
    }

    @Test func aFailureTakesTheRowsInDoubtAndWithoutAConnection() {
        #expect(!owner.rule.failed(isConnected: true) && owner.rule.failed(isConnected: false))
        owner.connect()
        #expect(owner.rule.failed(isConnected: true) && owner.rule.failed(isConnected: false))
        owner.rule.settle()
        #expect(!owner.rule.failed(isConnected: true))
    }
}
