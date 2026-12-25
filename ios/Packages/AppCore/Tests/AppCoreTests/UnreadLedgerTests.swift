import Foundation
import Testing

@testable import AppCore

/// Repeatable random choices: a failure names its seed.
struct SeededGenerator: RandomNumberGenerator {
    var state: UInt64
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

/// The server as the api defines it, and a client that hears of it late and in pieces.
private struct UnreadModel {
    enum Kind { case foreign, mention, own }
    enum Event { case message(Int64, own: Bool), mention(Int64), read(Answer), readWithout(Answer, unread: Bool) }
    struct Answer { let state: ChannelUnread, newest: Int64 }

    var log: [Kind] = []
    var pointer: Int64 = 0
    var events: [Event] = []
    var markAnswers: [(answer: Answer, requestedAt: Int)] = []
    var listRequestedAt: Int?
    var listAnswer: Answer?

    var ledger = UnreadLedger()
    var clock = 0
    /// What the client was told of, by an event or inside an answer it applied.
    var told: Set<Int64> = []
    var toldMentions: Set<Int64> = []
    /// Events sent now are lost; nothing can be marked or loaded.
    var offline = false
    /// The newest position an event or an applied answer reached.
    var heard: Int64 = 0

    func positions(above seq: Int64, through last: Int64, _ match: (Kind) -> Bool) -> Set<Int64> {
        guard last > seq else { return [] }
        return Set((seq + 1...last).filter { match(log[Int($0) - 1]) })
    }

    func answer() -> Answer {
        let newest = Int64(log.count)
        return Answer(
            state: ChannelUnread(
                lastReadSeq: pointer,
                unreadCount: positions(above: pointer, through: newest) { $0 != .own }.count,
                mentionCount: positions(above: pointer, through: newest) { $0 == .mention }.count),
            newest: newest)
    }

    mutating func post(_ kind: Kind, eventLost: Bool) {
        let seq = Int64(log.count) + 1
        let free = positions(above: pointer, through: seq - 1) { $0 != .own }.isEmpty
        log.append(kind)
        if kind == .own, free { pointer = seq }
        if !eventLost, !offline { events.append(.message(seq, own: kind == .own)) }
        if kind == .mention, !offline { events.append(.mention(seq)) }
    }

    mutating func mark(_ seq: Int64, legacy: Bool = false, using random: inout SeededGenerator) {
        pointer = max(pointer, seq)
        // Another device read it.
        guard !offline else { return }
        events.append(legacy ? .readWithout(answer(), unread: Bool.random(using: &random)) : .read(answer()))
        markAnswers.append((answer(), clock))
    }

    mutating func tell(_ answer: Answer) {
        heard = max(heard, answer.newest)
        told.formUnion(positions(above: 0, through: answer.newest) { $0 != .own })
        toldMentions.formUnion(positions(above: 0, through: answer.newest) { $0 == .mention })
    }

    /// The order of requests and doubts, and the doubt no list has settled yet: the directory asks
    /// for a list then, and only an answer to a later request ends it.
    var ticks = 0
    var wantedAt: Int?
    var listTick = 0

    /// [own]: as in the directory, only an own message has to look at the holes beside its change.
    mutating func note(_ change: UnreadLedger.Change, own: Bool = true) {
        guard change == .uncertain || (own && ledger.mayBeTooLow) else { return }
        ticks += 1
        wantedAt = ticks
    }

    mutating func requestList() {
        ticks += 1
        listTick = ticks
        listRequestedAt = clock
    }

    mutating func apply(mark answer: Answer, requestedAt: Int? = nil) {
        let change = ledger.read(
            through: answer.state.lastReadSeq, unreadCount: answer.state.unreadCount,
            mentionCount: answer.state.mentionCount, requestedAt: requestedAt)
        if change != .none { tell(answer) }
        note(change)
    }

    mutating func handle(_ event: Event) {
        switch event {
        case .message(let seq, own: true):
            clock += 1
            note(ledger.ownMessage(seq, at: clock) == .uncertain ? .uncertain : .none)
            heard = max(heard, seq)
        case .message(let seq, own: false):
            clock += 1
            note(ledger.message(seq, at: clock), own: false)
            told.insert(seq)
            heard = max(heard, seq)
        case .mention(let seq):
            clock += 1
            note(ledger.message(seq, mentionsReader: true, at: clock), own: false)
            told.insert(seq)
            toldMentions.insert(seq)
            heard = max(heard, seq)
        case .read(let answer): apply(mark: answer)
        case .readWithout(let answer, let unread):
            let change = ledger.read(
                through: answer.state.lastReadSeq, unreadCount: unread ? answer.state.unreadCount : nil,
                mentionCount: nil)
            note(change)
            if change != .none, unread { told.formUnion(positions(above: 0, through: answer.newest) { $0 != .own }) }
        }
    }

    mutating func applyList() {
        guard let requestedAt = listRequestedAt, let answer = listAnswer else { return }
        let change = ledger.loaded(answer.state, requestedAt: requestedAt)
        if change != .none { tell(answer) }
        if wantedAt.map({ $0 < listTick }) == true { wantedAt = nil }
        note(change)
        listRequestedAt = nil
        listAnswer = nil
    }

    /// The load failed, whether or not the server had counted.
    mutating func failList() {
        listRequestedAt = nil
        listAnswer = nil
    }

    /// The count or the mentions are below the server's for what was heard of so far.
    var isTooLow: Bool {
        guard let state = ledger.state else { return false }
        // The second event of a mention can still be on its way: late, not lost.
        let coming = Set(events.compactMap { if case .mention(let seq) = $0 { seq } else { nil } })
        let mentions = positions(above: state.lastReadSeq, through: heard) { $0 == .mention }.subtracting(coming)
        return state.unreadCount < positions(above: state.lastReadSeq, through: heard) { $0 != .own }.count
            || state.mentionCount < mentions.count
    }

    /// Like `step`, but the phone goes offline now and then, and half the lists fail.
    mutating func lossyStep(shuffled: Bool, using random: inout SeededGenerator) {
        if Int.random(in: 0..<10, using: &random) == 0 { offline.toggle() }
        if listRequestedAt != nil, Int.random(in: 0..<8, using: &random) == 0 { failList() }
        step(shuffled: shuffled, ownEventsLost: false, using: &random)
    }

    mutating func step(shuffled: Bool, ownEventsLost: Bool, legacy: Bool = false, using random: inout SeededGenerator) {
        switch Int.random(in: 0..<12, using: &random) {
        case 0, 1: post(.foreign, eventLost: false)
        case 2: post(.mention, eventLost: false)
        case 3: post(.own, eventLost: ownEventsLost && Bool.random(using: &random))
        case 4:
            guard !log.isEmpty else { return }
            mark(Int64.random(in: 1...Int64(log.count), using: &random), legacy: legacy, using: &random)
        case 5: if listRequestedAt == nil { requestList() }
        case 6: if listRequestedAt != nil, listAnswer == nil { listAnswer = answer() }
        case 7: applyList()
        case 8:
            guard !markAnswers.isEmpty else { return }
            let (answer, requestedAt) = markAnswers.removeFirst()
            apply(mark: answer, requestedAt: requestedAt)
        default:
            guard !events.isEmpty else { return }
            handle(events.remove(at: shuffled ? Int.random(in: events.indices, using: &random) : 0))
        }
    }
}

struct UnreadLedgerTests {
    private func ledger(_ pointer: Int64, _ unread: Int, _ mentions: Int = 0) -> UnreadLedger {
        var ledger = UnreadLedger()
        _ = ledger.loaded(
            ChannelUnread(lastReadSeq: pointer, unreadCount: unread, mentionCount: mentions), requestedAt: 0)
        return ledger
    }

    @Test func aMessageTheListAlreadyCountedIsNotAddedByItsLateEvent() {
        // 10 is unread, 11 mentions the reader, 12 is posted while the mention's reload runs.
        var late = ledger(9, 1)
        _ = late.message(11, mentionsReader: true, at: 1)
        _ = late.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 3, mentionCount: 1), requestedAt: 1)
        _ = late.message(12, at: 2)
        #expect(late.state == ChannelUnread(lastReadSeq: 9, unreadCount: 3, mentionCount: 1))

        // The other order: the event first, then the list that counts it too.
        var early = ledger(9, 1)
        _ = early.message(11, mentionsReader: true, at: 1)
        _ = early.message(12, at: 2)
        _ = early.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 3, mentionCount: 1), requestedAt: 1)
        #expect(early.state == ChannelUnread(lastReadSeq: 9, unreadCount: 3, mentionCount: 1))
    }

    @Test func aMessageAMarkAnswerAlreadyCountedIsNotAddedByItsLateEvent() {
        var late = ledger(9, 1)
        _ = late.read(through: 10, unreadCount: 1, mentionCount: 0)
        _ = late.message(11, at: 1)
        #expect(late.state?.unreadCount == 1)

        var early = ledger(9, 1)
        _ = early.message(11, at: 1)
        _ = early.read(through: 10, unreadCount: 1, mentionCount: 0)
        #expect(early.state?.unreadCount == 1)
    }

    @Test func aMentionTheListAlreadyCountedIsNotAddedByItsLateEvent() {
        var ledger = ledger(9, 0)
        _ = ledger.message(10, at: 1)
        _ = ledger.message(11, at: 2)
        // The list was asked for after message 11, so it counts that message and its mention.
        _ = ledger.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 2, mentionCount: 1), requestedAt: 2)
        _ = ledger.message(11, mentionsReader: true, at: 3)
        #expect(ledger.state == ChannelUnread(lastReadSeq: 9, unreadCount: 2, mentionCount: 1))
    }

    @Test func aMessageAfterTheAnswerIsStillAddedInEitherOrder() {
        // The answers were computed before 11 existed: losing it would hide a message.
        var list = ledger(9, 1)
        _ = list.message(11, at: 1)
        _ = list.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 1), requestedAt: 0)
        #expect(list.state?.unreadCount == 2)

        var mark = ledger(9, 1)
        _ = mark.message(11, at: 1)
        _ = mark.read(through: 10, unreadCount: 0, mentionCount: 0)
        #expect(mark.state?.unreadCount == 1)
    }

    @Test func aLaterListBringsACountThatWasTooHighDown() {
        // 10 is the reader's own, unknown here. The list counts 11 already, its event comes late.
        var ledger = ledger(9, 1)
        #expect(ledger.message(11, at: 1) == .uncertain)
        #expect(ledger.state?.unreadCount == 2)
        _ = ledger.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 1), requestedAt: 1)
        #expect(ledger.state?.unreadCount == 1)
    }

    @Test func aReadWithoutCountsAcrossUnknownPositionsAsksForAList() {
        // The list counted 10, whose event never came: nothing says what the read covered.
        var unknown = ledger(9, 1)
        #expect(unknown.read(through: 10, unreadCount: nil, mentionCount: nil) == .uncertain)
        #expect(unknown.state == ChannelUnread(lastReadSeq: 10, unreadCount: 1))

        var known = ledger(9, 0)
        _ = known.message(10, at: 1)
        _ = known.message(11, at: 2)
        #expect(known.read(through: 10, unreadCount: nil, mentionCount: nil) == .exact)
        #expect(known.state == ChannelUnread(lastReadSeq: 10, unreadCount: 1))
    }

    @Test func aReadWithoutAMentionCountKeepsNoMoreMentionsThanUnreadMessages() {
        var read = ledger(9, 1, 1)
        _ = read.read(through: 10, unreadCount: 0, mentionCount: nil)
        #expect(read.state == ChannelUnread(lastReadSeq: 10, unreadCount: 0))

        // 11 mentions the reader and came before the read of 10: it is still one mention, not two.
        var later = ledger(9, 1)
        _ = later.message(11, mentionsReader: true, at: 1)
        #expect(later.read(through: 10, unreadCount: 2, mentionCount: nil) == .uncertain)
        #expect(later.state?.mentionCount == 1)
    }

    @Test(arguments: [false, true], [false, true])
    func readsWithoutCountsNeverHideAMessageInAnyOrder(shuffled: Bool, ownEventsLost: Bool) {
        run(shuffled: shuffled, ownEventsLost: ownEventsLost, legacy: true)
    }

    @Test(arguments: [false, true], [false, true])
    func randomOrdersNeverHideAMessageAndSettleOnTheServersCount(shuffled: Bool, ownEventsLost: Bool) {
        run(shuffled: shuffled, ownEventsLost: ownEventsLost, legacy: false)
    }

    /// Events are lost and lists fail, in any order: a count that is too low always says so, which
    /// is what asks for the list. And one answer to a later request ends the doubt.
    @Test(arguments: [false, true], [500, 4])
    func lostEventsNeverLeaveACountSilentlyTooLow(shuffled: Bool, records: Int) {
        var low = 0
        for seed in UInt64(1)...3000 {
            var random = SeededGenerator(state: seed)
            var model = UnreadModel()
            model.ledger.recordLimit = records
            for step in 0..<80 {
                model.lossyStep(shuffled: shuffled, using: &random)
                guard model.isTooLow else { continue }
                low += 1
                let said = model.ledger.mayBeTooLow
                #expect(said, "silently too low: seed \(seed), step \(step), \(String(describing: model.ledger.state)), \(model.answer().state)")
                if !said { return }
            }
            model.offline = false
            while !model.events.isEmpty { model.handle(model.events.removeFirst()) }
            model.failList()
            model.listRequestedAt = model.clock
            model.listAnswer = model.answer()
            model.applyList()
            let settled = !model.isTooLow && !model.ledger.mayBeTooLow
            #expect(settled, "still in doubt: seed \(seed), \(String(describing: model.ledger.state)), \(model.answer().state)")
            if !settled { return }
        }
        // The model does lose messages.
        #expect(low > 1000)
    }

    /// "Mark all read" pressed at any moment, with messages between the press and the mark: it never
    /// covers one that came after the press, however wrong the count is meanwhile.
    @Test(arguments: [false, true], [false, true])
    func aPressNeverMarksWhatCameAfterIt(shuffled: Bool, legacy: Bool) {
        var passed = 0
        for seed in UInt64(1)...2000 {
            var random = SeededGenerator(state: seed)
            var model = UnreadModel()
            var press: (bound: Int64, newest: Int64)?
            for step in 0..<80 {
                if Int.random(in: 0..<12, using: &random) == 0 { model.offline.toggle() }
                model.step(shuffled: shuffled, ownEventsLost: true, legacy: legacy, using: &random)
                if let pressed = press {
                    guard Int.random(in: 0..<3, using: &random) == 0 else { continue }
                    if Int64(model.log.count) > pressed.newest { passed += 1 }
                    if pressed.bound > 0 { model.mark(pressed.bound, legacy: legacy, using: &random) }
                    press = nil
                } else if Int.random(in: 0..<6, using: &random) == 0 {
                    press = (model.ledger.provenEnd, Int64(model.log.count))
                    let proven = model.ledger.provenEnd <= Int64(model.log.count)
                    #expect(proven, "seed \(seed), step \(step): \(model.ledger.provenEnd) of \(model.log.count)")
                    if !proven { return }
                }
            }
        }
        #expect(passed > 1000)
    }

    /// Whatever the order, the own events lost and the lists that failed: once everything on its way
    /// has arrived, either the count is the server's or the ledger has asked for one more list, and
    /// that one settles it (UL-805).
    @Test(arguments: [false, true], [(false, 500), (true, 500), (false, 4), (true, 4)])
    func aCountThatDiffersFromTheServersAlwaysAsksForAList(shuffled: Bool, kind: (legacy: Bool, records: Int)) {
        let legacy = kind.legacy
        var (asked, high) = (0, 0)
        for seed in UInt64(1)...4000 {
            var random = SeededGenerator(state: seed)
            var model = UnreadModel()
            model.ledger.recordLimit = kind.records
            model.requestList()
            model.listAnswer = model.answer()
            model.applyList()
            for _ in 0..<60 {
                if model.listRequestedAt != nil, Int.random(in: 0..<8, using: &random) == 0 { model.failList() }
                model.step(shuffled: shuffled, ownEventsLost: true, legacy: legacy, using: &random)
            }
            while !model.events.isEmpty { model.handle(model.events.removeFirst()) }
            while !model.markAnswers.isEmpty {
                let (answer, requestedAt) = model.markAnswers.removeFirst()
                model.apply(mark: answer, requestedAt: requestedAt)
            }
            model.failList()
            if model.wantedAt != nil {
                asked += 1
                if let state = model.ledger.state, state.unreadCount > model.answer().state.unreadCount { high += 1 }
                model.requestList()
                model.listAnswer = model.answer()
                model.applyList()
            }
            let (local, server) = (model.ledger.state, model.answer().state)
            let settled = model.wantedAt == nil && local?.unreadCount == server.unreadCount
            #expect(settled, "seed \(seed): \(String(describing: local)), the server has \(server)")
            if !settled { return }
        }
        // Both ways out were taken, and the doubts were not empty ones.
        #expect(asked > 100 && asked < 4000)
        #expect(high > 50)
    }

    /// 10 is the reader's own and unknown here. The list was asked for after 12 and counts 11 and 12.
    @Test func aLateEventBelowTheCoverageRaisesNothing() {
        var late = ledger(9, 0)
        _ = late.message(12, at: 1)
        _ = late.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 2), requestedAt: 1)
        #expect(late.message(11, at: 2) == .none)
        #expect(late.state?.unreadCount == 2)
        // A mention there may be in the answer as well: only a list can tell.
        #expect(late.message(11, mentionsReader: true, at: 3) == .uncertain)
        #expect(late.state == ChannelUnread(lastReadSeq: 9, unreadCount: 2, mentionCount: 1))
        // Above it the message is new.
        _ = late.message(13, at: 4)
        #expect(late.state?.unreadCount == 3)
    }

    @Test func aMarksAnswerSettlesTheEstimateAtItsPointer() {
        // The list counted 10...12 without their events, so the read without counts knows nothing.
        var high = ledger(9, 3)
        _ = high.read(through: 11, unreadCount: nil, mentionCount: nil)
        #expect(high.state?.unreadCount == 3)
        // 13 came after the mark was sent: its answer does not count it.
        _ = high.message(13, at: 1)
        _ = high.read(through: 11, unreadCount: 1, mentionCount: 0, requestedAt: 0)
        #expect(high.state == ChannelUnread(lastReadSeq: 11, unreadCount: 2))

        // 10 is all this device knows of; the answer has counted 11, whose event is late.
        var low = ledger(9, 0)
        _ = low.message(10, at: 1)
        _ = low.read(through: 10, unreadCount: nil, mentionCount: nil)
        #expect(low.state?.unreadCount == 0)
        _ = low.read(through: 10, unreadCount: 1, mentionCount: 0, requestedAt: 1)
        #expect(low.state?.unreadCount == 1)
        _ = low.message(11, at: 2)
        #expect(low.state?.unreadCount == 1)
    }

    @Test func aMarksAnswerReplacesNoNewerCounts() {
        var listed = ledger(9, 3)
        _ = listed.read(through: 11, unreadCount: nil, mentionCount: nil)
        _ = listed.loaded(ChannelUnread(lastReadSeq: 11, unreadCount: 2), requestedAt: 1)
        #expect(listed.read(through: 11, unreadCount: 1, mentionCount: 0, requestedAt: 0) == .none)
        #expect(listed.state?.unreadCount == 2)

        // Another device read further meanwhile, and that count is an estimate as well.
        var moved = ledger(9, 3)
        _ = moved.read(through: 11, unreadCount: nil, mentionCount: nil)
        _ = moved.read(through: 12, unreadCount: nil, mentionCount: nil)
        #expect(moved.read(through: 11, unreadCount: 1, mentionCount: 0, requestedAt: 0) == .none)
        #expect(moved.state?.lastReadSeq == 12)
    }

    @Test func aHoleAsksOnceAndOnlyForWhatNoAnswerCovers() {
        // 10...14 came before the first list, which counts them: 15 leaves no hole.
        var listed = ledger(9, 5)
        _ = listed.message(15, at: 1)
        #expect(!listed.mayBeTooLow)
        // 16 and 17 were lost.
        _ = listed.message(18, at: 2)
        #expect(listed.state?.unreadCount == 7)
        #expect(listed.mayBeTooLow)
        // A list asked for before 18 says nothing about the hole; one asked for after it does,
        // even when 16 and 17 turn out to be the reader's own.
        _ = listed.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 6), requestedAt: 1)
        #expect(listed.mayBeTooLow)
        _ = listed.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 7), requestedAt: 2)
        #expect(!listed.mayBeTooLow)
        _ = listed.message(19, at: 3)
        #expect(!listed.mayBeTooLow)
        // The same below an own message.
        _ = listed.ownMessage(21, at: 4)
        #expect(listed.mayBeTooLow)
        _ = listed.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 9), requestedAt: 4)
        #expect(!listed.mayBeTooLow)
    }

    /// The answer of a mark at the pointer known already: more was counted there than before.
    @Test func aGreaterCountAtTheSamePointerSettles() {
        var known = ledger(9, 1)
        #expect(known.read(through: 9, unreadCount: 3, mentionCount: 1, requestedAt: 0) == .exact)
        #expect(known.state == ChannelUnread(lastReadSeq: 9, unreadCount: 3, mentionCount: 1))
        #expect(known.provenEnd == 12)
        // The same or a smaller count is no newer.
        #expect(known.read(through: 9, unreadCount: 3, mentionCount: 0, requestedAt: 0) == .none)
        #expect(known.read(through: 9, unreadCount: 2, mentionCount: 0, requestedAt: 0) == .none)
        #expect(known.state == ChannelUnread(lastReadSeq: 9, unreadCount: 3, mentionCount: 1))
    }

    /// Nobody opens the channel: its records stay few, and what they no longer say is in doubt.
    @Test func droppedRecordsLeaveTheCountInDoubtUntilAList() {
        var ledger = ledger(9, 0)
        ledger.recordLimit = 10
        for seq in Int64(10)...19 { #expect(ledger.message(seq, at: Int(seq)) == .exact) }
        #expect(!ledger.mayBeTooLow)
        #expect(ledger.message(20, at: 20) == .uncertain)
        #expect(ledger.recordCount == 5)
        #expect(ledger.mayBeTooLow)
        #expect(ledger.state?.unreadCount == 11)
        // The second event of a dropped message counts nothing twice and closes no hole.
        #expect(ledger.message(12, at: 21) == .none)
        // Its mention may be counted already: only a list can tell.
        #expect(ledger.message(12, mentionsReader: true, at: 22) == .uncertain)
        #expect(ledger.ownMessage(13, at: 23) == .blocked)
        #expect(ledger.state == ChannelUnread(lastReadSeq: 9, unreadCount: 11))
        #expect(ledger.recordCount == 5)
        #expect(ledger.mayBeTooLow)
        _ = ledger.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 11, mentionCount: 1), requestedAt: 23)
        #expect(!ledger.mayBeTooLow)
        #expect(ledger.state == ChannelUnread(lastReadSeq: 9, unreadCount: 11, mentionCount: 1))
        for seq in Int64(21)...5000 {
            _ = ledger.message(seq, mentionsReader: true, at: Int(seq) + 10)
            _ = ledger.ownMessage(seq + 10000, at: Int(seq) + 10)
            #expect(ledger.recordCount <= 21)
            if ledger.recordCount > 21 { return }
        }
    }

    /// Dropped by an event that changes no count: the change says so all the same.
    @Test func recordsDroppedWithoutAChangeAreInDoubtToo() {
        // The list has counted 10...59.
        var counted = ledger(9, 50)
        counted.recordLimit = 10
        for seq in Int64(10)...19 { #expect(counted.message(seq, at: Int(seq)) == .none) }
        #expect(counted.message(20, at: 20) == .uncertain)
        // An event of a message read long ago.
        var late = ledger(9, 0)
        late.recordLimit = 10
        for seq in Int64(10)...19 { _ = late.message(seq, at: Int(seq)) }
        #expect(late.message(5, at: 20) == .uncertain)
        #expect(late.mayBeTooLow)
    }

    /// A page showed 12, and no event or count told of it.
    @Test func aPositionOnlyAPageToldOfIsInDoubtUntilAList() {
        var ledger = ledger(9, 0)
        ledger.heard(of: 12, at: 1)
        #expect(ledger.state?.unreadCount == 0)
        #expect(ledger.mayBeTooLow && ledger.provenEnd == 12)
        // A list asked for before says nothing about it.
        _ = ledger.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 0), requestedAt: 0)
        #expect(ledger.mayBeTooLow)
        _ = ledger.loaded(ChannelUnread(lastReadSeq: 9, unreadCount: 1), requestedAt: 1)
        #expect(!ledger.mayBeTooLow && ledger.state?.unreadCount == 1)
        // Its event comes late.
        #expect(ledger.message(12, at: 2) == .none)
        #expect(ledger.state?.unreadCount == 1)
    }

    private func run(shuffled: Bool, ownEventsLost: Bool, legacy: Bool) {
        for seed in UInt64(1)...1500 {
            var random = SeededGenerator(state: seed)
            var model = UnreadModel()
            for step in 0..<60 {
                model.step(shuffled: shuffled, ownEventsLost: ownEventsLost, legacy: legacy, using: &random)
                guard let state = model.ledger.state else { continue }
                let told = model.told.count { $0 > state.lastReadSeq }
                let mentions = model.toldMentions.count { $0 > state.lastReadSeq }
                let hidden = state.unreadCount < told || state.mentionCount < mentions
                #expect(!hidden, "too low: seed \(seed), step \(step), \(state), told \(told), mentions \(mentions)")
                // Events in order and no own message missed: the count is exact at every step.
                let exact = shuffled || ownEventsLost || legacy || state.unreadCount == told
                #expect(exact, "not exact: seed \(seed), step \(step), \(state), told \(told)")
                if hidden || !exact { return }
            }
            // Everything arrives, then one quiet list reload.
            while !model.events.isEmpty { model.handle(model.events.removeFirst()) }
            model.applyList()
            model.listRequestedAt = model.clock
            model.listAnswer = model.answer()
            model.applyList()
            // The local pointer may stand ahead of the server's, over the reader's own messages.
            let (local, server) = (model.ledger.state, model.answer().state)
            let between = model.positions(above: server.lastReadSeq, through: local?.lastReadSeq ?? 0) { $0 != .own }
            let settled = between.isEmpty && local.map { $0.lastReadSeq >= server.lastReadSeq } == true
                && local?.unreadCount == server.unreadCount && local?.mentionCount == server.mentionCount
            #expect(settled, "not settled: seed \(seed), \(String(describing: model.ledger.state)), \(model.answer().state)")
            if !settled { return }
        }
    }
}

@MainActor
struct FeedCoverTests {
    @Test func theFeedStaysCoveredUntilTheLastSheetIsGone() {
        let navigation = AppNavigation()
        let (first, second) = (UUID(), UUID())
        #expect(!navigation.feedIsCovered)
        navigation.cover(first, shown: true)
        navigation.cover(first, shown: true)
        navigation.cover(second, shown: true)
        navigation.cover(first, shown: false)
        #expect(navigation.feedIsCovered)
        navigation.cover(second, shown: false)
        navigation.cover(second, shown: false)
        #expect(!navigation.feedIsCovered)
    }
}
