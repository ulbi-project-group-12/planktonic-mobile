import Observation

/// The app's top-level sections: tabs on iPhone, the sidebar on iPad (UL-535).
public enum AppSection: String, CaseIterable, Hashable, Sendable {
    case chats, tasks, search, profile
}

/// One navigation state for both layouts (UL-535): the iPhone `TabView` and the iPad
/// `NavigationSplitView` draw the same section and channel. Rotating, or a Split View window
/// crossing the compact/regular width, swaps the layout and keeps the place.
@MainActor
@Observable
public final class AppNavigation {
    public var section: AppSection = .chats
    /// The open channel of the current workspace; nil shows the channel list.
    public var channelID: String?
    /// ⌘K: jump to a channel.
    public var showsChannelSwitcher = false
    /// ⌘N: bumped on each request for a new message; the composer (UL-505) follows it.
    public private(set) var composeRequests = 0
    /// A new message needs a workspace; the toolbar button and ⌘N follow this.
    public var canCompose = false

    public init() {}

    /// The iPhone chats stack: empty (the list) or the open channel. One level for now; a thread
    /// (UL-505) will need the whole path kept here.
    public var chatsPath: [String] {
        get { channelID.map { [$0] } ?? [] }
        set { channelID = newValue.last }
    }

    /// The iPad sidebar. A `List` clears its selection at times; a section is always shown.
    public var sidebarSelection: AppSection? {
        get { section }
        set { if let newValue { section = newValue } }
    }

    public func open(channel id: String) {
        section = .chats
        channelID = id
        showsChannelSwitcher = false
    }

    /// Another workspace: its channels are different ones.
    public func workspaceChanged() {
        channelID = nil
    }

    public func requestCompose() {
        guard canCompose else { return }
        section = .chats
        composeRequests += 1
    }
}
