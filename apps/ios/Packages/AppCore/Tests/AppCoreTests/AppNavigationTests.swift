import Testing

@testable import AppCore

@MainActor
struct AppNavigationTests {
    @Test func bothLayoutsShowTheSamePlace() {
        let navigation = AppNavigation()
        // iPhone: push a channel in the chats stack.
        navigation.chatsPath = ["c1"]
        // iPad (after a rotation or a wider window): the split view reads the same state.
        #expect(navigation.sidebarSelection == .chats)
        #expect(navigation.channelID == "c1")
        // Back on iPhone: the stack is rebuilt from it.
        #expect(navigation.chatsPath == ["c1"])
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
}
