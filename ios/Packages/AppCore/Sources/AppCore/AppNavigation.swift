import Foundation
import Observation

/// The app's top-level sections: tabs on iPhone, the sidebar on iPad (UL-535).
public enum AppSection: String, CaseIterable, Hashable, Sendable {
    case chats, tasks, search, profile
}

/// The two halves of the Tasks section (UL-660).
public enum TasksSegment: Sendable {
    case myWork, projects
}

/// A message to show in its channel's history (a saved message, UL-605): the channel opens around
/// its seq instead of at the newest end.
public struct MessageTarget: Equatable, Sendable {
    public let channelID: String
    public let messageID: String
    public let seq: Int64
    /// Tells two requests for the same message apart, so tapping it again jumps again.
    public let request: Int

    public init(channelID: String, messageID: String, seq: Int64, request: Int) {
        self.channelID = channelID
        self.messageID = messageID
        self.seq = seq
        self.request = request
    }
}

/// The thread of a message (UL-599).
public struct ThreadTarget: Hashable, Sendable {
    public let channelID: String
    public let rootID: String

    public init(channelID: String, rootID: String) {
        self.channelID = channelID
        self.rootID = rootID
    }
}

/// One screen of the iPhone chats stack above the list.
public enum ChatsRoute: Hashable, Sendable {
    case channel(String)
    case thread(ThreadTarget)
}

/// One navigation state for both layouts (UL-535): the iPhone `TabView` and the iPad
/// `NavigationSplitView` draw the same section and channel. Rotating, or a Split View window
/// crossing the compact/regular width, swaps the layout and keeps the place.
@MainActor
@Observable
public final class AppNavigation {
    /// Tells this window from the app's others.
    public let windowID = UUID()
    public var section: AppSection = .chats {
        didSet {
            if section != oldValue { moves += 1 }
            madeChannelIsOpen()
        }
    }
    /// The open channel of the current workspace; nil shows the channel list.
    public var channelID: String? {
        didSet {
            if channelID != oldValue { moves += 1 }
            madeChannelIsOpen()
            if let thread, channelID?.caseInsensitiveCompare(thread.channelID) != .orderedSame { closeThread() }
        }
    }
    /// The thread open in that channel: pushed over it on iPhone, a column beside it on iPad.
    public private(set) var thread: ThreadTarget? {
        didSet { if thread != oldValue { moves += 1 } }
    }
    /// The open task of the Tasks section (UL-634): pushed on iPhone, the third column on iPad.
    public var tasksPath: [TaskRoute] = [] {
        didSet { if tasksPath != oldValue { moves += 1 } }
    }
    /// "My work" or the projects: "My work" at first, then as the reader left it.
    public var tasksSegment: TasksSegment = .myWork
    /// The project picked in the Tasks section, by workspace slug.
    public var taskProjects: [String: String] = [:]

    /// The picked project of [slug] while it is one of [keys], else the first one.
    public func taskProject(in slug: String, of keys: [String]) -> String? {
        if let picked = taskProjects[slug], keys.contains(picked) { return picked }
        return keys.first
    }

    /// The one way to a task from anywhere in the app.
    public func open(task route: TaskRoute) {
        moves += 1
        // From elsewhere "back" shows the task's project, not "My work".
        if section != .tasks { tasksSegment = .projects }
        section = .tasks
        tasksPath = [route]
        madeTask = nil
        showsChannelSwitcher = false
        showsNotifications = false
    }

    /// Counts the changes of the section, channel, thread and task, and every channel or message opened,
    /// also in the channel on screen: a late answer can tell that the reader went elsewhere.
    private(set) var moves = 0
    /// Counts what the reader asked for that is no move yet: a sheet that waits for the one on screen, and
    /// another workspace, also when they are back in the first one.
    private var wishes = 0

    /// Differs once the reader wanted something else.
    var place: [Int] { [moves, wishes] }

    /// The shell has gone for good: another screen took its place, like the one of a password-reset link, or the
    /// window was closed. What is said to this navigation reaches nobody then. Said by whoever takes the shell away,
    /// never by `onDisappear`: that one also comes when a sheet covers the whole screen, as on an iPhone in landscape.
    @ObservationIgnored public private(set) var isGone = false
    public func shellIsGone() { isGone = true }

    /// An opened link: its sheet shows once the present one has gone.
    public func noteWish() { wishes += 1 }

    /// A channel that was created while the reader went on to something else (UL-618): it is told of, not opened.
    private var madeChannel: MadeChannel?

    func tell(_ made: MadeChannel) {
        if !keepsOpen(channel: made.id) { madeChannel = made }
    }

    /// What the window tells of: while a list names the channel, and not under a sheet.
    public func madeChannel(in directory: ChannelDirectory) -> MadeChannel? {
        guard !feedIsCovered, let madeChannel, directory.lists(madeChannel.id) else { return nil }
        return madeChannel
    }

    /// Changes with what `noteMadeChannel` has to hear of.
    public func madeChannelListing(in directory: ChannelDirectory) -> [String: Bool] {
        madeChannel.map { [$0.id: directory.lists($0.id)] } ?? [:]
    }

    /// The channel to be told of is in the lists of [directory], or is not. Lost again, it does not come back.
    public func noteMadeChannel(in directory: ChannelDirectory) {
        guard let made = madeChannel else { return }
        if directory.lists(made.id) {
            madeChannel?.wasListed = true
        } else if made.wasListed {
            madeChannel = nil
        }
    }

    public func closeMadeChannel(_ id: String) { if madeChannel?.id == id { madeChannel = nil } }

    /// The reader is there, by whatever way.
    private func madeChannelIsOpen() {
        if let madeChannel, keepsOpen(channel: madeChannel.id) { self.madeChannel = nil }
    }

    /// The message being forwarded (UL-607): its sheet stands over the window.
    public var forwarding: ForwardMessage?
    /// The task being made from a message (UL-642): the same.
    public var makingTask: NewTask?
    /// The task just made from a message. The reader stays where they are, and the window offers to open it.
    public var madeTask: TaskRoute?

    /// It while [store] still has the task: nothing of a lost project or task is offered.
    public func madeTask(in store: TaskStore?) -> TaskRoute? {
        madeTask.flatMap { store?.item($0) == nil ? nil : $0 }
    }
    /// Why "Open original" of a forwarded message opened nothing, and whether that is being said. The
    /// reason stays after it was: the alert's title must not change while it closes.
    public private(set) var originalOutcome = ChannelDirectory.OriginalOutcome.unavailable
    public var showsOriginalOutcome = false

    /// The last "Open original": the answer to an earlier one opens and says nothing.
    private(set) var originalLookup = 0

    func beginOriginalLookup() -> Int {
        showsOriginalOutcome = false
        originalLookup += 1
        return originalLookup
    }

    func originalNotOpened(_ outcome: ChannelDirectory.OriginalOutcome) {
        originalOutcome = outcome
        showsOriginalOutcome = true
    }
    /// ⌘K: jump to a channel.
    public var showsChannelSwitcher = false {
        didSet { if showsChannelSwitcher, !oldValue { wishes += 1 } }
    }
    /// The notification centre (UL-670): it closes once a place has opened.
    public var showsNotifications = false {
        didSet { if showsNotifications, !oldValue { wishes += 1 } }
    }
    /// ⌘N: bumped on each request for a new message; the composer (UL-505) follows it.
    public private(set) var composeRequests = 0
    /// A new message needs a workspace; the toolbar button and ⌘N follow this.
    public var canCompose = false

    public init() {}

    /// The iPhone chats stack: empty (the list), the open channel, and over it the open thread.
    public var chatsPath: [ChatsRoute] {
        get {
            guard let channelID else { return [] }
            return [.channel(channelID)] + (thread.map { [.thread($0)] } ?? [])
        }
        set {
            var (channel, thread): (String?, ThreadTarget?)
            for route in newValue {
                switch route {
                case .channel(let id): channel = id
                case .thread(let target): thread = target
                }
            }
            channelID = channel
            self.thread = thread
        }
    }

    /// Whether [id] is the open channel of the section on screen. A screen of it that goes while this
    /// holds was only covered or rotated: the reader has not left the channel.
    public func keepsOpen(channel id: String) -> Bool {
        section == .chats && channelID?.caseInsensitiveCompare(id) == .orderedSame
    }

    /// Opens the thread of a message of the open channel.
    public func open(thread rootID: String, in channelID: String) {
        guard self.channelID?.caseInsensitiveCompare(channelID) == .orderedSame else { return }
        thread = ThreadTarget(channelID: channelID, rootID: rootID)
    }

    public func closeThread() {
        thread = nil
    }

    /// The thread that [directory] shows in this window has changed: it ends with its channel. Asked again now, as a switch of
    /// the workspace and a thread of the new one can come in one turn: a view then hears of the old thread's end after that.
    public func followThread(in directory: ChannelDirectory) {
        if directory.shownThread(in: windowID) == nil { closeThread() }
    }

    /// The iPad sidebar. A `List` clears its selection at times; a section is always shown.
    public var sidebarSelection: AppSection? {
        get { section }
        set { if let newValue { section = newValue } }
    }

    /// A message the channel shows once it opens (or at once, if it is open); taken by the feed.
    public private(set) var messageTarget: MessageTarget?
    private var targetRequests = 0

    /// The reader asked for the channel itself, so a thread over it closes too.
    public func open(channel id: String) {
        moves += 1
        closeThread()
        section = .chats
        channelID = id
        showsChannelSwitcher = false
        showsNotifications = false
    }

    /// Opens the channel around one of its messages.
    public func open(channel id: String, message messageID: String, seq: Int64) {
        targetRequests += 1
        messageTarget = MessageTarget(channelID: id, messageID: messageID, seq: seq, request: targetRequests)
        open(channel: id)
    }

    /// The seq the channel was asked to show, once: the feed of [channelID] takes it when it opens
    /// or when a new request arrives while it is open. Another channel's target stays.
    public func takeMessageTarget(for channelID: String) -> Int64? {
        guard let target = messageTarget, target.channelID.caseInsensitiveCompare(channelID) == .orderedSame else {
            return nil
        }
        messageTarget = nil
        return target.seq
    }

    /// Sheets covering the app right now. Messages behind one are not on screen (UL-769).
    private var covers: Set<UUID> = []
    public var feedIsCovered: Bool { !covers.isEmpty }

    /// A sheet appeared or went away; each passes its own id, so a repeated call changes nothing.
    public func cover(_ id: UUID, shown: Bool) {
        if shown { covers.insert(id) } else { covers.remove(id) }
    }

    /// Files were picked for a channel that was lost under the picker. Its composer is gone by then, so the
    /// window says it.
    public var filesNotAdded = false

    public func attach(_ sources: [UploadSource], to uploads: AttachmentUploads) {
        if !uploads.attach(sources) { filesNotAdded = true }
    }

    /// The workspace this window shows, as last told.
    private var workspaceSlug: String?

    /// A workspace was shown once: before that the window has left none.
    private var hasShownWorkspace = false

    /// The window has gone to another workspace than [slug], or to none. The directory follows a moment later.
    func hasLeft(workspace slug: String) -> Bool { hasShownWorkspace && workspaceSlug != slug }

    /// Told by the shell once the choice has changed, and before that by whoever chose it to open a channel
    /// there: the second word must not close that channel again.
    public func shows(workspace slug: String?) {
        guard slug != workspaceSlug else { return }
        // Not the first settling of the list at launch.
        if workspaceSlug != nil { workspaceChanged() }
        workspaceSlug = slug
        hasShownWorkspace = true
    }

    /// Another workspace: its channels are different ones.
    public func workspaceChanged() {
        channelID = nil
        messageTarget = nil
        tasksPath = []
        forwarding = nil
        makingTask = nil
        madeTask = nil
        madeChannel = nil
        wishes += 1
        showsOriginalOutcome = false
    }

    public func requestCompose() {
        guard canCompose else { return }
        section = .chats
        composeRequests += 1
    }
}
