import Testing

@testable import AppCore

@MainActor
struct AppNavigationTests {
    @Test func bothLayoutsShowTheSamePlace() {
        let navigation = AppNavigation()
        // iPhone: push a channel in the chats stack.
        navigation.chatsPath = [.channel("c1")]
        // iPad (after a rotation or a wider window): the split view reads the same state.
        #expect(navigation.sidebarSelection == .chats)
        #expect(navigation.channelID == "c1")
        // Back on iPhone: the stack is rebuilt from it.
        #expect(navigation.chatsPath == [.channel("c1")])
        navigation.chatsPath = []
        #expect(navigation.channelID == nil)
    }

    @Test func theSidebarAlwaysShowsASection() {
        let navigation = AppNavigation()
        navigation.sidebarSelection = .tasks
        #expect(navigation.section == .tasks)
        navigation.sidebarSelection = nil
        #expect(navigation.section == .tasks)
    }

    @Test func shortcutsGoToTheChats() {
        let navigation = AppNavigation()
        navigation.section = .profile
        navigation.showsChannelSwitcher = true
        navigation.open(channel: "c2")
        #expect(navigation.section == .chats)
        #expect(navigation.channelID == "c2")
        #expect(!navigation.showsChannelSwitcher)

        navigation.section = .search
        navigation.requestCompose()
        // No workspace yet: nothing to write in.
        #expect(navigation.section == .search)
        #expect(navigation.composeRequests == 0)
        navigation.canCompose = true
        navigation.requestCompose()
        #expect(navigation.section == .chats)
        #expect(navigation.composeRequests == 1)
    }

    @Test func anotherWorkspaceClosesTheChannel() {
        let navigation = AppNavigation()
        navigation.open(channel: "c1")
        navigation.workspaceChanged()
        #expect(navigation.channelID == nil)
        #expect(navigation.section == .chats)
    }

    @Test func aMessageTargetOpensItsChannelAndIsTakenOnceByThatChannel() {
        let navigation = AppNavigation()
        navigation.section = .profile
        navigation.open(channel: "C1", message: "m1", seq: 42)
        #expect(navigation.section == .chats)
        #expect(navigation.channelID == "C1")
        // Another channel's feed leaves it for the right one.
        #expect(navigation.takeMessageTarget(for: "c2") == nil)
        #expect(navigation.takeMessageTarget(for: "c1") == 42)
        #expect(navigation.takeMessageTarget(for: "c1") == nil)

        // The same message asked for again is a new request.
        navigation.open(channel: "c1", message: "m1", seq: 42)
        let first = navigation.messageTarget
        navigation.open(channel: "c1", message: "m1", seq: 42)
        #expect(navigation.messageTarget != first)

        navigation.workspaceChanged()
        #expect(navigation.messageTarget == nil)
    }

    @Test func aThreadIsPushedOverItsChannelAndTheWayBackClosesIt() {
        let navigation = AppNavigation()
        navigation.open(channel: "c1")
        navigation.open(thread: "m1", in: "C1")
        let target = ThreadTarget(channelID: "C1", rootID: "m1")
        #expect(navigation.thread == target)
        #expect(navigation.chatsPath == [.channel("c1"), .thread(target)])
        navigation.chatsPath = [.channel("c1")]
        #expect(navigation.thread == nil)
        #expect(navigation.channelID == "c1")
        // Not of the channel on screen.
        navigation.open(thread: "m1", in: "c2")
        #expect(navigation.thread == nil)
    }

    @Test func anotherTabOrChannelLeavesTheChannelAndAThreadDoesNot() {
        let navigation = AppNavigation()
        navigation.open(channel: "c1")
        navigation.open(thread: "m1", in: "c1")
        #expect(navigation.keepsOpen(channel: "C1"))
        navigation.section = .search
        #expect(!navigation.keepsOpen(channel: "c1"))
        navigation.section = .chats
        #expect(navigation.keepsOpen(channel: "c1"))
        navigation.channelID = "c2"
        #expect(!navigation.keepsOpen(channel: "c1"))
    }

    /// A group made meanwhile must not take the reader away from the thread (`NewConversation`).
    @Test func openingAndClosingAThreadIsAMove() {
        let navigation = AppNavigation()
        navigation.open(channel: "c1")
        var moves = navigation.moves
        func moved() -> Bool {
            defer { moves = navigation.moves }
            return navigation.moves > moves
        }
        navigation.open(thread: "m1", in: "c1")
        #expect(moved())
        navigation.chatsPath = [.channel("c1")]
        #expect(moved())
        navigation.chatsPath = [.channel("c1"), .thread(ThreadTarget(channelID: "c1", rootID: "m2"))]
        #expect(moved())
        // The stack writes back what it shows: nobody went anywhere.
        navigation.chatsPath = navigation.chatsPath
        #expect(!moved())
    }

    @Test func anotherChannelClosesTheThread() {
        let navigation = AppNavigation()
        func openThread() {
            navigation.open(channel: "c1")
            navigation.open(thread: "m1", in: "c1")
            #expect(navigation.thread != nil)
        }
        openThread()
        navigation.channelID = "c2"
        #expect(navigation.thread == nil)
        openThread()
        navigation.workspaceChanged()
        #expect(navigation.thread == nil)
        openThread()
        // A message of the same channel: the thread would cover it on a phone.
        navigation.open(channel: "c1", message: "m2", seq: 2)
        #expect(navigation.thread == nil)
        openThread()
        navigation.section = .search
        navigation.section = .chats
        #expect(navigation.thread != nil)
    }
}
