import AppCore
import SwiftUI

/// The workspace's message search (UL-678, the web's UL-381): a query goes out only on Enter,
/// filters narrow it, and choosing a hit opens the message in its channel. The store lives in
/// `ChannelDirectory`, so the field and the results survive leaving the tab or a layout switch.
struct MessageSearchView: View {
    let directory: ChannelDirectory
    let navigation: AppNavigation

    var body: some View {
        Group {
            if let search = directory.search {
                MessageSearchContent(search: search, directory: directory, navigation: navigation)
                    // Another workspace: an open filter sheet must not apply its draft there.
                    .id(ObjectIdentifier(search))
            } else {
                ContentUnavailableView(
                    "Choose a workspace to search its messages.", systemImage: "magnifyingglass")
            }
        }
        .navigationTitle("Search")
    }
}

private struct MessageSearchContent: View {
    let search: MessageSearch
    let directory: ChannelDirectory
    let navigation: AppNavigation
    @State private var showsFilters = false

    var body: some View {
        @Bindable var search = search
        content
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .navigationTitle("Search")
            .searchable(text: $search.text, prompt: "Search messages")
            .onSubmit(of: .search) {
                search.submit()
            }
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { showsFilters = true } label: {
                        Label(
                            "Search filters",
                            systemImage: search.filters.isEmpty
                                ? "line.3.horizontal.decrease.circle" : "line.3.horizontal.decrease.circle.fill")
                        .labelStyle(.iconOnly)
                    }
                    .accessibilityValue(search.filters.isEmpty ? "" : String(localized: "Active"))
                }
            }
            .sheet(isPresented: $showsFilters) {
                SearchFiltersSheet(search: search, directory: directory)
            }
            .modifier(SearchAnnouncements(search: search))
    }

    @ViewBuilder private var content: some View {
        if directory.isRefused {
            WorkspaceRefusedView { Task { await directory.reload() } }
        } else if search.query.isEmpty {
            Text("Type a query in the search field and press Enter.")
                .font(.callout)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding()
        } else if let hits = search.hits?.filter({ !directory.hidesName($0.channelID) }) {
            // Every loaded hit can be gone (its channel was lost) while more pages exist.
            if hits.isEmpty, !search.hasMore {
                Text(verbatim: String(localized: "Nothing found for “\(search.query)”."))
                    .font(.callout)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding()
            } else {
                results(hits)
            }
        } else if search.loadFailure != nil {
            VStack(spacing: 12) {
                Text("Search failed.")
                    .font(.callout)
                WorkspaceFailureText(failure: search.loadFailure)
                Button("Try again") { search.retry() }
            }
            .padding()
        } else {
            ProgressView()
                .accessibilityLabel("Searching…")
        }
    }

    private func results(_ hits: [SearchHit]) -> some View {
        List {
            Section {
                ForEach(hits) { hit in
                    row(hit)
                }
            } header: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: String(localized: "Results for \(search.query)"))
                    if search.approximate {
                        Text(verbatim: String(
                            localized: "No exact matches for “\(search.query)”. Showing similar messages."))
                    }
                }
                // The query is the user's text: never shown in capitals.
                .textCase(nil)
            }
            if search.hasMore {
                Button {
                    search.loadMore()
                } label: {
                    HStack {
                        Text("Show more")
                        if search.loadingMore { ProgressView() }
                    }
                    .frame(maxWidth: .infinity)
                }
                .disabled(search.loadingMore || search.loading)
            }
            if search.moreFailed {
                Text("Could not load more results.")
                    .font(.callout)
                    .foregroundStyle(.red)
            }
        }
        .listStyle(.insetGrouped)
    }

    private func row(_ hit: SearchHit) -> some View {
        let channel = MessageChannelLabel.title(
            kind: hit.kind, id: hit.channelID, name: hit.channelName, directory: directory)
        let date = hit.createdAt.formatted(.dateTime.day().month().year().hour().minute())
        let text = hit.highlighted
        let editedMark = hit.editedAt == nil ? "" : " " + String(localized: "(edited)")
        return Button {
            navigation.open(channel: hit.channelID, message: hit.id, seq: hit.seq)
        } label: {
            VStack(alignment: .leading, spacing: 3) {
                Label {
                    Text(verbatim: channel)
                } icon: {
                    Image(systemName: MessageChannelLabel.systemImage(hit.kind))
                }
                .font(.caption)
                .foregroundStyle(.secondary)
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    Text(verbatim: hit.authorName).font(.subheadline.bold())
                    Group {
                        Text(verbatim: date)
                        if hit.editedAt != nil { Text("(edited)") }
                    }
                    .font(.caption)
                    .foregroundStyle(.secondary)
                }
                Text(withBackground(text))
                    .font(.callout)
                    // Fragments are already cut around the matches, and cutting again could hide
                    // one. A similar message comes whole and has no match to hide.
                    .lineLimit(search.approximate ? 8 : nil)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.vertical, 2)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Message by \(hit.authorName) in \(channel), \(date)\(editedMark): \(String(text.characters))")
        .accessibilityValue(
            hit.matchedWords.isEmpty
                ? "" : String(localized: "Matches: \(hit.matchedWords.formatted(.list(type: .and, width: .narrow)))"))
        .accessibilityHint("Opens the message in the channel")
    }

    /// Matched runs are already bold through their presentation intent; the background is added
    /// here as a SwiftUI attribute. A translucent yellow is pale on white and dark on black, so the
    /// primary text keeps its contrast in both themes; emphasis never rests on colour alone.
    private func withBackground(_ highlighted: AttributedString) -> AttributedString {
        var text = highlighted
        for run in highlighted.runs where run.inlinePresentationIntent?.contains(.stronglyEmphasized) == true {
            text[run.range].swiftUI.backgroundColor = Color.yellow.opacity(0.35)
        }
        return text
    }
}

/// Announces the state changes a results list otherwise swaps silently: a first search starting,
/// its failure, an empty answer, and a later page that failed. Successful rows are there to be read, so they need no
/// announcement of their own.
private struct SearchAnnouncements: ViewModifier {
    let search: MessageSearch

    private var announcement: String {
        if search.query.isEmpty { return "" }
        if search.hits == nil, search.loading { return String(localized: "Searching…") }
        if search.hits == nil, search.loadFailure != nil { return String(localized: "Search failed.") }
        if search.hits?.isEmpty == true, !search.hasMore {
            return String(localized: "Nothing found for “\(search.query)”.")
        }
        if search.moreFailed { return String(localized: "Could not load more results.") }
        return ""
    }

    func body(content: Content) -> some View {
        content.onChange(of: announcement) { _, announcement in
            if !announcement.isEmpty {
                AccessibilityNotification.Announcement(announcement).post()
            }
        }
    }
}

/// The filter sheet. Everything edits a draft first: Done applies it once (starting the search
/// again when a query exists), Cancel drops it untouched.
private struct SearchFiltersSheet: View {
    let search: MessageSearch
    let directory: ChannelDirectory
    @Environment(\.dismiss) private var dismiss
    @State private var draft: SearchFilters

    init(search: MessageSearch, directory: ChannelDirectory) {
        self.search = search
        self.directory = directory
        _draft = State(initialValue: search.filters)
    }

    private var projectSelection: Binding<String?> {
        Binding {
            draft.projectID
        } set: {
            draft.projectID = $0
        }
    }

    private var channels: [ChannelSummary] {
        guard let projectID = draft.projectID else { return [] }
        let found = directory.searchableChannels[projectID] ?? []
        // While the lists are hidden only what is picked: it stays.
        return directory.listsAreHidden ? found.filter { $0.id == draft.channelID } : found
    }

    private var projects: [ProjectChannels] {
        directory.listsAreHidden ? directory.chatProjects.filter { $0.id == draft.projectID } : directory.chatProjects
    }

    var body: some View {
        NavigationStack {
            form
                .modifier(RefusedCover(directory: directory))
                .navigationTitle("Search filters")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Cancel") { dismiss() }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") {
                            search.applyFilters(draft)
                            dismiss()
                        }
                    }
                }
                .task {
                    _ = search.loadMembers()
                }
                // A project or channel lost while the sheet is open must not come back with Done.
                .onChange(of: directory.searchOffer, initial: true) { _, offer in
                    // Of a refused workspace nothing is on offer, and what was picked waits for it.
                    if let offer { draft.keep(within: offer) }
                }
        }
        .presentationDetents([.medium, .large])
    }

    private var form: some View {
        Form {
            Section {
                Picker("Project", selection: projectSelection) {
                    Text("Any project").tag(nil as String?)
                    ForEach(projects) { project in
                        Text(verbatim: project.name).tag(project.id as String?)
                    }
                }
                Picker("Channel", selection: $draft.channelID) {
                    Text(draft.projectID == nil ? "Choose a project first" : "Any channel")
                        .tag(nil as String?)
                    ForEach(channels) { channel in
                        Text(verbatim: "# \(channel.name)").tag(channel.id as String?)
                    }
                }
                .disabled(draft.projectID == nil)
                NavigationLink {
                    AuthorFilterPicker(search: search, selection: $draft.authorID)
                        .modifier(RefusedCover(directory: directory))
                } label: {
                    LabeledContent("Author") {
                        if let author = search.members.first(where: { $0.id == draft.authorID }) {
                            Text(verbatim: author.name)
                        } else if draft.authorID != nil {
                            Text("Member")
                        } else {
                            Text("Anyone")
                        }
                    }
                }
            }
            Section {
                OptionalDatePicker(title: "From date", clearLabel: "Clear the from date", date: $draft.from)
                OptionalDatePicker(title: "To date", clearLabel: "Clear the to date", date: $draft.to)
            }
            if !draft.isEmpty {
                Section {
                    Button("Reset filters") { draft = SearchFilters() }
                }
            }
        }
    }
}

/// The refused workspace over a screen of the filter sheet, which stays under it with what was picked.
private struct RefusedCover: ViewModifier {
    let directory: ChannelDirectory

    func body(content: Content) -> some View {
        content
            .accessibilityHidden(directory.isRefused)
            .overlay {
                if directory.isRefused {
                    WorkspaceRefusedView { Task { await directory.reload() } }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .background(Color(.systemGroupedBackground))
                }
            }
    }
}

/// A date filter that can be absent: the button sets a day, the picker edits it, Clear unsets it.
private struct OptionalDatePicker: View {
    let title: LocalizedStringKey
    /// Two dates, two Clear buttons: VoiceOver has to tell them apart.
    let clearLabel: LocalizedStringKey
    @Binding var date: Date?

    var body: some View {
        if let chosen = date {
            DatePicker(
                title,
                selection: Binding {
                    date ?? chosen
                } set: {
                    date = $0
                },
                displayedComponents: .date)
            Button("Clear") { date = nil }
                .accessibilityLabel(clearLabel)
        } else {
            Button {
                date = Date()
            } label: {
                LabeledContent(title) { Text("Any date") }
            }
        }
    }
}

/// The searchable member list behind the author row. Membership is loaded as the sheet opens;
/// when that failed this screen is also where the retry lives.
private struct AuthorFilterPicker: View {
    let search: MessageSearch
    @Binding var selection: String?
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""

    private var filtered: [SearchAuthor] {
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !needle.isEmpty else { return search.members }
        return search.members.filter { $0.name.localizedStandardContains(needle) }
    }

    var body: some View {
        Group {
            if search.membersFailed, search.members.isEmpty {
                VStack(spacing: 12) {
                    Text("Couldn’t load members.")
                        .font(.callout)
                        .foregroundStyle(.secondary)
                    Button("Try again") { loadMembers() }
                }
                .padding()
            } else {
                List {
                    Button {
                        selection = nil
                        dismiss()
                    } label: {
                        row(title: nil, selected: selection == nil)
                    }
                    ForEach(filtered) { member in
                        Button {
                            selection = member.id
                            dismiss()
                        } label: {
                            row(title: member.name, selected: selection == member.id)
                        }
                    }
                }
                .overlay {
                    if search.members.isEmpty {
                        ProgressView()
                    } else if filtered.isEmpty, !query.isEmpty {
                        ContentUnavailableView.search(text: query)
                    }
                }
            }
        }
        .announcing(
            whyGone: search.membersFailed && search.members.isEmpty
                ? String(localized: "Couldn’t load members.") : nil)
        .navigationTitle("Author")
        .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search members")
    }

    private func row(title: String?, selected: Bool) -> some View {
        HStack {
            if let title {
                Text(verbatim: title)
            } else {
                Text("Anyone")
            }
            Spacer()
            if selected {
                Image(systemName: "checkmark")
                    .foregroundStyle(.tint)
                    .accessibilityHidden(true)
            }
        }
        .contentShape(.rect)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func loadMembers() {
        Task {
            if let task = search.loadMembers() { await task.value }
        }
    }
}
