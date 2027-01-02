import AppCore
import SwiftUI
import UIKit
import UserNotifications

/// Signed in (UL-535): the navigation shell every screen from UL-504 on stands in. A compact
/// width (iPhone, or a narrow Split View window on iPad) gets tabs; a regular width gets three
/// columns. The choice follows `horizontalSizeClass`, not the device, and both layouts draw one
/// `AppNavigation`, so rotating or resizing keeps the open section and channel.
///
/// It also loads the workspaces (UL-503), answers an invitation, and follows a sign-in's return
/// address (`next`, UL-501).
struct MainShell: View {
    let configuration: AppConfiguration
    let session: SessionStore
    let workspaces: WorkspaceStore
    let directory: ChannelDirectory
    let user: CurrentUser?
    /// Of this shell alone: see `RootView`.
    let navigation: AppNavigation
    @Environment(RealtimeStore.self) private var realtime
    @Environment(\.horizontalSizeClass) private var sizeClass
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @State private var showsCreate = false
    /// "New message" (UL-624), and "About channel" of a group or of a project's channel (UL-620).
    @State private var newMessage: NewConversation?
    @State private var about: GroupAbout?
    @State private var channelAbout: ChannelAbout?
    /// "New task" (UL-634).
    @State private var newTask: NewTask?
    /// "New channel" (UL-618).
    @State private var newChannel: NewChannel?

    /// Three columns need room both ways: a large iPhone in landscape is regular wide but compact
    /// tall, and keeps its tabs.
    private var columns: Bool { sizeClass == .regular && verticalSizeClass == .regular }

    var body: some View {
        // A real container, not a Group: the modifiers below must stay on this view, so a layout
        // switch neither reruns `.task` nor dismisses an open sheet.
        ZStack {
            if columns {
                SplitShell(
                    configuration: configuration, session: session, workspaces: workspaces,
                    directory: directory, user: user, navigation: navigation, onAbout: showAbout,
                    onNewTask: showNewTask, onNewChannel: showNewChannel
                ) { showsCreate = true }
            } else {
                TabShell(
                    configuration: configuration, session: session, workspaces: workspaces,
                    directory: directory, user: user, navigation: navigation, onAbout: showAbout,
                    onNewTask: showNewTask, onNewChannel: showNewChannel
                ) { showsCreate = true }
            }
        }
        .background {
            WindowEnd { [weak session, weak directory, weak navigation, id = navigation.windowID] in
                navigation?.shellIsGone()
                session?.attachments?.windowClosed(id)
                directory?.windowClosed(id)
                session?.quietTime?.windowClosed(id)
            }
        }
        .modifier(LostTextsAnnouncement(directory: directory))
        // ⌘N and ⌘K are menu commands of the scene (MobileApp `.commands`).
        .focusedSceneValue(\.appNavigation, navigation)
        .task {
            await session.refreshProfile()
            await workspaces.load()
            await openDestination()
        }
        // The channels of the current workspace; a switch reloads them.
        .task(id: workspaces.currentSlug) {
            if let slug = workspaces.currentSlug {
                await directory.load(workspace: slug)
            } else {
                directory.leaveWorkspace()
            }
        }
        // Live updates (UL-506) from the sign-in on; the app's scene phase (MobileApp) closes the
        // socket in the background and starts it again on return. Network changes are watched
        // once for the app, however many windows show this shell.
        .task {
            await realtime.start()
            realtime.watchNetwork(NetworkChanges.stream)
        }
        // The address confirmed in the profile: the socket refused before can connect now.
        .onChange(of: session.user?.emailVerified) { _, verified in
            if verified == true, realtime.refused { Task { await realtime.start() } }
        }
        .onChange(of: workspaces.currentSlug, initial: true) { old, new in
            navigation.canCompose = new != nil
            navigation.shows(workspace: new)
            // Another workspace, not the first settling of the list at launch.
            if old != nil, old != new {
                newMessage = nil
                about = nil
                channelAbout = nil
                newTask = nil
                // At once: gone from the screen, it may say so only after its workspace is back.
                newChannel?.close()
                newChannel = nil
            }
        }
        // A link opened meanwhile is a newer wish than a channel that is still being created.
        .onChange(of: workspaces.channelInvite?.id) { _, id in if id != nil { navigation.noteWish() } }
        .onChange(of: workspaces.pendingInvite) { _, invite in if invite != nil { navigation.noteWish() } }
        .alert("The files were not added.", isPresented: Bindable(navigation).filesNotAdded) {
            Button("OK", role: .cancel) {}
        }
        // ⌘N and the list's button.
        .onChange(of: navigation.composeRequests) { _, _ in
            guard newMessage == nil, !navigation.feedIsCovered else { return }
            newMessage = NewConversation(
                directory: directory, currentSlug: { [workspaces] in workspaces.currentSlug },
                currentUserID: { [session] in session.user?.id },
                profile: session)
        }
        // The thread on screen (UL-599). It ends with its channel, or when the reader closes it.
        .onChange(of: navigation.thread, initial: true) { _, thread in
            if !directory.showThread(thread, in: navigation.windowID) { navigation.closeThread() }
        }
        .onChange(of: directory.shownThread(in: navigation.windowID)) { navigation.followThread(in: directory) }
        .onChange(of: directory.totalUnreadCount, initial: true) { _, count in
            Task { await AppBadgeUpdater.shared.set(count) }
        }
        .sheet(isPresented: $showsCreate) {
            CreateWorkspaceSheet(workspaces: workspaces).coversFeed(navigation)
        }
        .sheet(item: Bindable(workspaces).pendingInvite) { invite in
            InviteSheet(workspaces: workspaces, invite: invite).coversFeed(navigation)
        }
        // An invitation to a private channel (UL-620). One of an earlier sign-in is not shown.
        .onAppear {
            workspaces.claimChannelInvite()
            directory.followNotifications()
        }
        .sheet(item: channelInvite) { invite in
            ChannelInviteSheet(
                model: ChannelInvitation(invite: invite, workspaces: workspaces, directory: directory),
                navigation: navigation
            )
            .coversFeed(navigation)
        }
        .sheet(item: $newMessage) { model in
            NewMessageSheet(model: model, navigation: navigation).coversFeed(navigation)
        }
        .sheet(item: $about) { model in
            GroupAboutSheet(model: model, directory: directory, navigation: navigation).coversFeed(navigation)
        }
        .sheet(item: $channelAbout) { model in
            ChannelAboutSheet(model: model, directory: directory, navigation: navigation).coversFeed(navigation)
        }
        .sheet(item: $newTask) { model in
            NewTaskSheet(model: model, navigation: navigation).coversFeed(navigation)
        }
        .sheet(item: Bindable(navigation).makingTask) { model in
            NewTaskSheet(model: model, navigation: navigation).coversFeed(navigation)
        }
        .sheet(item: $newChannel) { model in
            NewChannelSheet(model: model).coversFeed(navigation)
        }
        .overlay(alignment: .top) {
            VStack(spacing: 8) {
                MadeTaskBanner(navigation: navigation, store: directory.tasks)
                MadeChannelBanner(navigation: navigation, directory: directory)
            }
            // Under the navigation bar.
            .padding(.top, 52)
        }
        .sheet(item: Bindable(navigation).forwarding) { model in
            ForwardSheet(model: model, navigation: navigation).coversFeed(navigation)
        }
        .alert(
            navigation.originalOutcome == .failed ? "Couldn't open the message." : "This message is not available.",
            isPresented: Bindable(navigation).showsOriginalOutcome
        ) {
            Button("OK", role: .cancel) {}
        }
        .sheet(isPresented: Bindable(navigation).showsChannelSwitcher) {
            ChannelSwitcherSheet(directory: directory, navigation: navigation).coversFeed(navigation)
        }
        // Of all workspaces: it stays when the workspace changes.
        .sheet(isPresented: Bindable(navigation).showsNotifications) {
            NotificationsSheet(
                directory: directory, workspaces: workspaces, navigation: navigation,
                userID: { [session] in session.user?.id }
            )
            .coversFeed(navigation)
        }
    }

    private var channelInvite: Binding<PendingChannelInvite?> {
        let shown = workspaces.channelInvite
        // The sheet that goes is the one that was drawn, not one opened since.
        return Binding(get: { shown }, set: { if $0 == nil, let shown { workspaces.closeChannelInvite(shown.id) } })
    }

    private func showAbout(_ channelID: String) {
        about = GroupAbout(directory: directory, channelID: channelID)
        if about == nil {
            channelAbout = ChannelAbout(
                directory: directory, channelID: channelID, site: configuration.apiBaseURL)
        }
    }

    private func showNewTask(_ projectKey: String) {
        guard let store = directory.tasks else { return }
        newTask = NewTask(store: store, projectKey: projectKey)
    }

    private func showNewChannel(_ projectKey: String) {
        guard newChannel == nil, !navigation.feedIsCovered else { return }
        newChannel = NewChannel(directory: directory, projectKey: projectKey, navigation: navigation)
    }

    /// Where the sign-in asked to go (an emailed link with `next`, UL-501).
    private func openDestination() async {
        let destination = session.consumeDestination()
        switch destination {
        case .invite(let token)?:
            workspaces.pendingInvite = PendingInvite(token: token)
        case .workspace(let slug)?:
            await workspaces.select(slug)
        case .channelInvite?, .damagedChannelInvite?:
            // Signed out again before it came to this: it is not the next account's.
            if !Task.isCancelled, let destination { workspaces.open(channelInvite: destination) }
        case .home?, nil:
            break
        }
    }
}

/// iPhone: Chats · Tasks · Search · Profile. Chats is a stack: the channel list, then a channel.
private struct TabShell: View {
    let configuration: AppConfiguration
    let session: SessionStore
    let workspaces: WorkspaceStore
    let directory: ChannelDirectory
    let user: CurrentUser?
    let navigation: AppNavigation
    let onAbout: (String) -> Void
    let onNewTask: (String) -> Void
    let onNewChannel: (String) -> Void
    let onCreateWorkspace: () -> Void

    var body: some View {
        @Bindable var navigation = navigation
        TabView(selection: $navigation.section) {
            Tab("Chats", systemImage: "bubble.left.and.bubble.right", value: AppSection.chats) {
                NavigationStack(path: $navigation.chatsPath) {
                    ChannelListColumn(
                        workspaces: workspaces, directory: directory, navigation: navigation, user: user,
                        showsWorkspaceSwitcher: true, onNewChannel: onNewChannel, onCreateWorkspace: onCreateWorkspace
                    )
                    .navigationDestination(for: ChatsRoute.self) { route in
                        switch route {
                        case .channel(let channelID):
                            ChannelFeedView(
                                directory: directory, channelID: channelID, user: user,
                                attachments: session.attachments, navigation: navigation, threadCovers: true)
                            .modifier(AboutChannelButton(directory: directory, channelID: channelID, onAbout: onAbout))
                        case .thread(let target):
                            ThreadView(
                                directory: directory, target: target, user: user, attachments: session.attachments,
                                navigation: navigation, covers: true)
                        }
                    }
                }
            }
            Tab("Tasks", systemImage: "checklist", value: AppSection.tasks) {
                NavigationStack(path: $navigation.tasksPath) {
                    TasksRootView(
                        workspaces: workspaces, directory: directory, navigation: navigation, pushes: true,
                        onNewTask: onNewTask, userID: user?.id
                    )
                    .navigationDestination(for: TaskRoute.self) { route in
                        TaskCardView(directory: directory, route: route, navigation: navigation)
                            // Another task in the same place is another card: it is read and shown anew.
                            .id(route)
                    }
                }
            }
            Tab(value: AppSection.search, role: .search) {
                NavigationStack { MessageSearchView(directory: directory, navigation: navigation) }
            }
            Tab("Profile", systemImage: "person.crop.circle", value: AppSection.profile) {
                ProfileView(
                    configuration: configuration, session: session, user: user, window: navigation.windowID)
            }
        }
        .modifier(MinimizeTabBarOnScroll())
    }
}

/// iPad, regular width: sidebar (workspace and sections) → the section's list (channels by
/// project and direct messages, for Chats) → the channel.
private struct SplitShell: View {
    let configuration: AppConfiguration
    let session: SessionStore
    let workspaces: WorkspaceStore
    let directory: ChannelDirectory
    let user: CurrentUser?
    let navigation: AppNavigation
    let onAbout: (String) -> Void
    let onNewTask: (String) -> Void
    let onNewChannel: (String) -> Void
    let onCreateWorkspace: () -> Void

    var body: some View {
        @Bindable var navigation = navigation
        NavigationSplitView {
            List(selection: $navigation.sidebarSelection) {
                Section {
                    ForEach(AppSection.allCases, id: \.self) { section in
                        NavigationLink(value: section) {
                            Label(section.title, systemImage: section.systemImage)
                        }
                    }
                }
            }
            .navigationTitle(workspaces.current?.name ?? "")
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    WorkspaceSwitcher(workspaces: workspaces, onCreate: onCreateWorkspace)
                }
            }
        } content: {
            switch navigation.section {
            case .chats:
                // The switcher is in the sidebar here.
                ChannelListColumn(
                    workspaces: workspaces, directory: directory, navigation: navigation, user: user,
                    showsWorkspaceSwitcher: false, onNewChannel: onNewChannel, onCreateWorkspace: onCreateWorkspace)
            case .tasks:
                TasksRootView(
                    workspaces: workspaces, directory: directory, navigation: navigation, pushes: false,
                    onNewTask: onNewTask, userID: user?.id)
            case .search:
                MessageSearchView(directory: directory, navigation: navigation)
            case .profile:
                ProfileView(
                    configuration: configuration, session: session, user: user, window: navigation.windowID)
            }
        } detail: {
            if navigation.section == .chats {
                if let channelID = navigation.channelID {
                    ChannelFeedView(
                        directory: directory, channelID: channelID, user: user,
                        attachments: session.attachments, navigation: navigation, threadCovers: false)
                    .modifier(AboutChannelButton(directory: directory, channelID: channelID, onAbout: onAbout))
                    .inspector(isPresented: showsThread) {
                        if let target = navigation.thread {
                            ThreadView(
                                directory: directory, target: target, user: user, attachments: session.attachments,
                                navigation: navigation, covers: false)
                            .inspectorColumnWidth(min: 280, ideal: 340, max: 460)
                        }
                    }
                } else {
                    ContentUnavailableView("Select a channel", systemImage: "bubble.left.and.bubble.right")
                }
            } else if navigation.section == .tasks {
                if let route = navigation.tasksPath.last {
                    TaskCardView(directory: directory, route: route, navigation: navigation)
                        .id(route)
                } else {
                    ContentUnavailableView("Select a task", systemImage: AppSection.tasks.systemImage)
                }
            } else {
                // Search and profile use two columns for now.
                Color.clear
            }
        }
    }

    private var showsThread: Binding<Bool> {
        Binding(get: { navigation.thread != nil }, set: { if !$0 { navigation.closeThread() } })
    }
}

/// The channels of the current workspace by project, then its direct messages and groups
/// (UL-504). A row opens the channel: pushed on iPhone, in the detail column on iPad.
private struct ChannelListColumn: View {
    let workspaces: WorkspaceStore
    let directory: ChannelDirectory
    let navigation: AppNavigation
    let user: CurrentUser?
    /// Not from the size class: a split view reports its columns as compact.
    let showsWorkspaceSwitcher: Bool
    let onNewChannel: (String) -> Void
    let onCreateWorkspace: () -> Void
    @State private var showsSaved = false

    var body: some View {
        @Bindable var navigation = navigation
        // Selection drives the detail column on iPad. On iPhone the rows push onto the stack and a
        // selection binding would write the same state a second time.
        List(selection: showsWorkspaceSwitcher ? .constant(nil) : selection) {
            lostTexts
            if workspaces.current == nil {
                WorkspaceSummary(workspaces: workspaces, onCreate: onCreateWorkspace)
                    .listRowBackground(Color.clear)
            } else if directory.isRefused, directory.workspaceSlug == workspaces.currentSlug {
                WorkspaceRefusedView { Task { await reload() } }
                    .listRowBackground(Color.clear)
            } else {
                if let failure = directory.visibleLoadFailure {
                    WorkspaceFailureText(failure: failure)
                    if directory.listsAreHidden { Button("Try again") { Task { await reload() } } }
                }
                // The workspace's saved messages (UL-605), above the channels as in the web's sidebar.
                Section {
                    Button {
                        showsSaved = true
                    } label: {
                        Label("Saved", systemImage: "bookmark")
                    }
                    .accessibilityHint("Shows the messages you saved for yourself")
                }
                ForEach(directory.shownProjects) { project in
                    Section {
                        ForEach(project.channels) { channel in
                            ChannelRow(
                                title: channel.name,
                                systemImage: channel.access == .private ? "lock" : "number",
                                unreadCount: channel.unreadCount, mentionCount: channel.mentionCount, id: channel.id,
                                pushes: showsWorkspaceSwitcher, closed: directory.hidesName(channel.id))
                        }
                        if project.channels.isEmpty, project.channelsAreRead {
                            Text("No channels yet.").foregroundStyle(.secondary)
                        }
                    } header: {
                        ProjectHeader(project: project, onNewChannel: onNewChannel)
                    }
                }
                if !directory.shownConversations.isEmpty {
                    Section("Direct messages") {
                        ForEach(directory.shownConversations) { conversation in
                            ChannelRow(
                                title: conversation.title.isEmpty
                                    ? String(localized: "Only you are left") : conversation.title,
                                systemImage: conversation.isGroup ? "person.2" : "person",
                                unreadCount: conversation.unreadCount, mentionCount: conversation.mentionCount, id: conversation.id,
                                pushes: showsWorkspaceSwitcher, dimmed: !conversation.active,
                                online: directory.isPeerOnline(in: conversation.id),
                                closed: directory.hidesName(conversation.id))
                        }
                    }
                }
                if directory.loadedSlug != workspaces.currentSlug || directory.listsAreHidden {
                    if directory.loadFailure == nil {
                        ProgressView().frame(maxWidth: .infinity)
                    }
                } else if directory.chatProjects.isEmpty, directory.conversations.isEmpty {
                    Text("No channels yet.").foregroundStyle(.secondary)
                }
            }
        }
        .navigationTitle(workspaces.current?.name ?? String(localized: "Chats"))
        .sheet(isPresented: $showsSaved) {
            SavedMessagesSheet(directory: directory, navigation: navigation, user: user).coversFeed(navigation)
        }
        .refreshable { await reload() }
        // Not under a channel or a sheet: those that show the lists say it themselves.
        .announcing(
            hiddenListsOf: directory,
            isShown: navigation.section == .chats && !navigation.feedIsCovered
                && (!showsWorkspaceSwitcher || navigation.channelID == nil))
        .toolbar {
            if showsWorkspaceSwitcher {
                ToolbarItem(placement: .topBarLeading) {
                    WorkspaceSwitcher(workspaces: workspaces, onCreate: onCreateWorkspace)
                }
            }
            ToolbarItem(placement: .topBarTrailing) {
                NotificationBell(unread: directory.unreadNotifications) { navigation.showsNotifications = true }
            }
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    navigation.requestCompose()
                } label: {
                    Label("New message", systemImage: "square.and.pencil")
                }
                .disabled(!navigation.canCompose)
            }
        }
    }

    /// Hidden rows are not a wish to close the channel that is open beside them.
    private var selection: Binding<String?> {
        Binding(
            get: { navigation.channelID },
            set: { if $0 != nil || !directory.listsAreHidden { navigation.channelID = $0 } })
    }

    /// Of any workspace, also when this one is gone. On iPad the closed channel beside the list tells its own.
    @ViewBuilder private var lostTexts: some View {
        if let lost = directory.lostTexts {
            let texts = directory.lostTexts(beside: showsWorkspaceSwitcher ? nil : navigation.channelID)
            if !texts.isEmpty || lost.copied(in: nil) != nil {
                Section { LostTextsNotice(lost: lost, texts: texts) }
            }
        }
    }

    private func reload() async {
        await workspaces.load()
        if let slug = workspaces.currentSlug { await directory.load(workspace: slug) }
    }
}

/// The name of a project over its channels, and "New channel" (UL-618) for whoever may create one there.
private struct ProjectHeader: View {
    let project: ProjectChannels
    let onNewChannel: (String) -> Void

    var body: some View {
        HStack {
            Text(verbatim: project.name).accessibilityAddTraits(.isHeader)
            Spacer(minLength: 8)
            if project.canCreateChannel {
                Button {
                    onNewChannel(project.key)
                } label: {
                    Image(systemName: "plus").frame(minWidth: 44, minHeight: 44).contentShape(.rect)
                }
                .buttonStyle(.borderless)
                .accessibilityLabel("New channel in \(project.name)")
            }
        }
    }
}

/// One channel or conversation. The badge appears once the server counts unread messages.
private struct ChannelRow: View {
    let title: String
    let systemImage: String
    let unreadCount: Int?
    let mentionCount: Int?
    let id: String
    /// Onto the iPhone stack; otherwise the row is a selection of the list.
    let pushes: Bool
    var dimmed = false
    /// The other person of a direct message is known to be online.
    var online = false
    /// Closed to the reader: the row stays until the next list, since the channel may be the one on screen,
    /// but does not name it.
    var closed = false

    var body: some View {
        link {
            Label {
                HStack(spacing: 8) {
                    if closed { Text("Unavailable channel") } else { Text(verbatim: title) }
                    Spacer(minLength: 0)
                    if let mentionCount, mentionCount > 0, !closed {
                        Text(verbatim: "@\(mentionCount)")
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(.tint)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(.tint.opacity(0.14), in: .capsule)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            } icon: {
                Image(systemName: closed ? "lock" : systemImage)
                    .overlay(alignment: .bottomTrailing) {
                        if online { OnlineDot().accessibilityHidden(true) }
                    }
            }
            .foregroundStyle(dimmed || closed ? .secondary : .primary)
        }
        .badge(closed ? 0 : unreadCount ?? 0)
        .accessibilityValue(spokenValue)
        .hoverEffect(.highlight)
    }

    private var spokenValue: String {
        var parts = online ? [String(localized: "Online")] : []
        if let mentionCount, mentionCount > 0, !closed { parts.append(String(localized: "\(mentionCount) unread mentions")) }
        return parts.joined(separator: ", ")
    }

    private func link(@ViewBuilder label: () -> some View) -> some View {
        pushes ? NavigationLink(value: ChatsRoute.channel(id), label: label) : NavigationLink(value: id, label: label)
    }
}

/// ⌘K: find a channel or conversation of the current workspace by name and open it.
private struct ChannelSwitcherSheet: View {
    let directory: ChannelDirectory
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""

    private struct Entry: Identifiable {
        let id: String
        let title: String
        let systemImage: String
    }

    private var entries: [Entry] {
        let channels = directory.shownProjects.flatMap { project in
            project.channels.map {
                Entry(id: $0.id, title: $0.name, systemImage: $0.access == .private ? "lock" : "number")
            }
        }
        let conversations = directory.shownConversations.map {
            Entry(id: $0.id, title: $0.title, systemImage: $0.isGroup ? "person.2" : "person")
        }
        let all = (channels + conversations).filter { !directory.hidesName($0.id) }
        let needle = query.trimmingCharacters(in: .whitespaces)
        guard !needle.isEmpty else { return all }
        return all.filter { $0.title.localizedStandardContains(needle) }
    }

    var body: some View {
        NavigationStack {
            List(entries) { entry in
                Button {
                    navigation.open(channel: entry.id)
                    dismiss()
                } label: {
                    Label {
                        Text(verbatim: entry.title)
                    } icon: {
                        Image(systemName: entry.systemImage)
                    }
                }
            }
            .overlay {
                if directory.isRefused {
                    WorkspaceRefusedView { Task { await directory.reload() } }
                } else if directory.listsAreHidden {
                    HiddenLists(directory: directory).padding()
                } else if entries.isEmpty {
                    if query.trimmingCharacters(in: .whitespaces).isEmpty {
                        ContentUnavailableView("No channels yet.", systemImage: "number")
                    } else {
                        ContentUnavailableView.search(text: query)
                    }
                }
            }
            .announcing(hiddenListsOf: directory)
            .navigationTitle("Go to channel")
            .navigationBarTitleDisplayMode(.inline)
            .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
            }
        }
    }
}

extension FocusedValues {
    /// The navigation of the focused window, for its menu commands.
    @Entry var appNavigation: AppNavigation?
}

/// Hardware keyboard commands (UL-535): ⌘N writes a new message, ⌘K jumps to a channel. They
/// take the place of File › New Window: ⌘N is the messenger's own, as in Mail and Slack. As
/// menu commands they show in the iPad menu bar and in the list that holding ⌘ brings up.
struct NavigationCommands: Commands {
    @FocusedValue(\.appNavigation) private var navigation
    @FocusedValue(\.formatText) private var formatText

    var body: some Commands {
        CommandGroup(replacing: .newItem) {
            Button("New message") { navigation?.requestCompose() }
                .keyboardShortcut("n", modifiers: .command)
                .disabled(navigation?.canCompose != true)
            Button("Go to channel") { navigation?.showsChannelSwitcher = true }
                // ⌘K is a link while a composer has the focus, as on the web.
                .keyboardShortcut(formatText == nil ? KeyboardShortcut("k", modifiers: .command) : nil)
                .disabled(navigation == nil)
        }
    }
}

/// iOS 26: the tab bar shrinks while a list scrolls down (Liquid Glass).
private struct MinimizeTabBarOnScroll: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 26, *) {
            content.tabBarMinimizeBehavior(.onScrollDown)
        } else {
            content
        }
    }
}

extension AppSection {
    var title: LocalizedStringKey {
        switch self {
        case .chats: "Chats"
        case .tasks: "Tasks"
        case .search: "Search"
        case .profile: "Profile"
        }
    }

    var systemImage: String {
        switch self {
        case .chats: "bubble.left.and.bubble.right"
        case .tasks: "checklist"
        case .search: "magnifyingglass"
        case .profile: "person.crop.circle"
        }
    }
}

extension AppConfiguration {
    /// Previews only: a dev build against the local api.
    static var preview: AppConfiguration {
        AppConfiguration(
            environment: .dev,
            apiBaseURL: URL(string: "http://localhost:3001")!,
            appVersion: AppVersion(major: 0, minor: 1, patch: 0))
    }
}

/// Both size classes, as the ticket asks: compact (iPhone) and regular (iPad).
private struct MainShellPreview: View {
    @State private var navigation = AppNavigation()

    var body: some View {
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a", refreshToken: "r"))
        let client = APIFactory.authenticatedClient(
            configuration: .preview, tokens: tokens, onSessionEnded: {}, onUpdateRequired: { _ in })
        MainShell(
            configuration: .preview,
            session: SessionStore(client: client, tokens: tokens),
            workspaces: WorkspaceStore(client: client, defaults: UserDefaults(suiteName: "preview")!),
            directory: ChannelDirectory(client: client),
            user: CurrentUser(id: "1", email: "ada@example.com", name: "Ada", emailVerified: true),
            navigation: navigation)
        .environment(
            RealtimeStore(
                apiBaseURL: AppConfiguration.preview.apiBaseURL, directory: ChannelDirectory(client: client),
                token: { nil }, refreshToken: {}))
    }
}

#Preview("iPhone", traits: .portrait) {
    MainShellPreview().environment(\.horizontalSizeClass, .compact)
}

#Preview("iPad", traits: .landscapeLeft) {
    MainShellPreview().environment(\.horizontalSizeClass, .regular)
}

/// Runs [onEnd] when the window's scene ends. SwiftUI does not promise `onDisappear` then.
private struct WindowEnd: UIViewRepresentable {
    let onEnd: @MainActor @Sendable () -> Void

    func makeUIView(context: Context) -> Probe { Probe(onEnd: onEnd) }

    func updateUIView(_ view: Probe, context: Context) {}

    final class Probe: UIView {
        private let onEnd: @MainActor @Sendable () -> Void
        private var watching = false
        /// By scene, not in the view: see `didMoveToWindow`.
        private static var observers: [ObjectIdentifier: any NSObjectProtocol] = [:]

        init(onEnd: @escaping @MainActor @Sendable () -> Void) {
            self.onEnd = onEnd
            super.init(frame: .zero)
            isUserInteractionEnabled = false
        }

        @available(*, unavailable) required init?(coder: NSCoder) { fatalError("not used") }

        /// The observer outlives this view on purpose: the view may be gone before the scene says it
        /// ended. It goes when it fires, or when the next sign-in in this window takes its place.
        override func didMoveToWindow() {
            super.didMoveToWindow()
            guard !watching, let scene = window?.windowScene else { return }
            watching = true
            let id = ObjectIdentifier(scene)
            Self.stopWatching(id)
            Self.observers[id] = NotificationCenter.default.addObserver(
                forName: UIScene.didDisconnectNotification, object: scene, queue: .main
            ) { [onEnd] _ in
                MainActor.assumeIsolated {
                    Self.stopWatching(id)
                    onEnd()
                }
            }
        }

        private static func stopWatching(_ scene: ObjectIdentifier) {
            if let observer = observers.removeValue(forKey: scene) {
                NotificationCenter.default.removeObserver(observer)
            }
        }
    }
}

/// Every sheet that can open over a channel carries this: what lies behind it is not being read.
private struct CoversFeed: ViewModifier {
    let navigation: AppNavigation
    @State private var id = UUID()

    func body(content: Content) -> some View {
        content
            .onAppear { navigation.cover(id, shown: true) }
            .onDisappear { navigation.cover(id, shown: false) }
    }
}

extension View {
    func coversFeed(_ navigation: AppNavigation) -> some View { modifier(CoversFeed(navigation: navigation)) }
}
