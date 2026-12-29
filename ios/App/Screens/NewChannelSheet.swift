import AppCore
import SwiftUI

/// "New channel" of one project (UL-618): a name, a description, public or private.
struct NewChannelSheet: View {
    @Bindable var model: NewChannel
    @Environment(\.dismiss) private var dismiss
    @FocusState private var nameFocused: Bool

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("general", text: $model.name)
                        .focused($nameFocused)
                        .accessibilityLabel("Channel name")
                } header: {
                    Text("Channel name")
                } footer: {
                    fieldFooter(model.failure.flatMap { $0.isOfName ? $0 : nil }, model.name, NewChannel.nameMax)
                }
                Section {
                    TextField("What this channel is about", text: $model.details, axis: .vertical)
                        .lineLimit(3...8)
                        .accessibilityLabel("Description")
                } header: {
                    Text("Description")
                } footer: {
                    fieldFooter(
                        model.failure.flatMap { $0.isOfDescription ? $0 : nil }, model.details,
                        NewChannel.descriptionMax)
                }
                Section {
                    Toggle("Private channel", isOn: $model.isPrivate)
                        .accessibilityHint("Only invited people see it.")
                } footer: {
                    Text("Only invited people see it.").accessibilityHidden(true)
                }
            }
            .disabled(model.isSending)
            .safeAreaInset(edge: .bottom) { footer }
            .navigationTitle("New channel")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        model.cancel()
                        dismiss()
                    }
                    .disabled(!model.canClose)
                }
            }
        }
        .interactiveDismissDisabled(!model.canClose)
        .onAppear { nameFocused = !model.isSending }
        .task { await model.prepare() }
        .onDisappear { model.close() }
        // Its channel exists, made here or from the sheet of another window.
        .onChange(of: model.isDone) { _, isDone in if isDone { dismiss() } }
        .onChange(of: model.failure, initial: true) { _, failure in announce(failure.map(text)) }
        .onChange(of: stateText?.key, initial: true) { _, _ in announce(stateText) }
        .onChange(of: doubtText?.key, initial: true) { _, _ in announce(doubtText) }
    }

    private func announce(_ text: LocalizedStringResource?) {
        if let text { AccessibilityNotification.Announcement(String(localized: text)).post() }
    }

    @ViewBuilder private func fieldFooter(_ failure: NewChannel.Failure?, _ value: String, _ max: Int) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            if let failure { Text(text(failure)).foregroundStyle(.red) }
            TaskTextCounter(value: value, max: max)
        }
    }

    /// As in "New task": what is said of the request is above the button, which stays where it is.
    private var footer: some View {
        VStack(spacing: 8) {
            if let project = model.projectName {
                Text("In project \(project)").foregroundStyle(.secondary).lineLimit(1)
            }
            if let stateText { Text(stateText).foregroundStyle(.red) }
            if let failure = model.failure, !failure.isOfName, !failure.isOfDescription {
                Text(text(failure)).foregroundStyle(.red)
            }
            if let doubtText { Text(doubtText).foregroundStyle(.red) }
            if model.found != nil {
                Button("Open it") { if model.openFound() { dismiss() } }
                    .buttonStyle(.bordered)
                    .disabled(model.isSending)
            }
            Button {
                // Not the view's task: a request that is out ends also when the sheet goes.
                Task { await model.submit() }
            } label: {
                HStack(spacing: 8) {
                    if model.isSending { ProgressView() }
                    Text(buttonText)
                }
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(!model.canSubmit)
            .accessibilityLabel(Text(buttonText))
        }
        .font(.callout)
        .multilineTextAlignment(.center)
        // Pinned over the fields: at the largest sizes it would leave none in sight.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .padding()
        .background(.bar)
    }

    private var buttonText: LocalizedStringResource {
        if model.isSending { return "Creating\u{2026}" }
        return model.access == .loading ? "Loading the channel list\u{2026}" : "Create channel"
    }

    /// Why nothing can be created now, whatever is typed.
    private var stateText: LocalizedStringResource? {
        if model.isSending { return nil }
        if model.isResting { return "Too many attempts. Try again a little later." }
        switch model.access {
        case .gone: return "This project isn’t available to you any more."
        case .forbidden: return "You can’t create channels in this project."
        case .loading, .open: return nil
        }
    }

    private var doubtText: LocalizedStringResource? {
        if let found = model.found {
            return "The channel “\(found.name)” is in this project’s list now. It may be the one you asked for."
        }
        return model.mayExist ? "The channel may have been created. Check the list before trying again." : nil
    }

    private func text(_ failure: NewChannel.Failure) -> LocalizedStringResource {
        switch failure {
        case .nameRequired: "Enter a channel name"
        case .nameTooLong: "Channel name must be \(NewChannel.nameMax) characters or fewer"
        case .nameHasNull, .descriptionHasNull: "This text contains a character that can’t be saved."
        case .nameTaken: "This name is already used in the workspace."
        case .nameRefused: "The server didn’t accept this name."
        case .descriptionTooLong: "Description must be \(NewChannel.descriptionMax) characters or fewer"
        case .descriptionRefused: "The server didn’t accept this description."
        case .refused: "Couldn’t create the channel."
        case .offline: "No connection. Check the network and try again."
        }
    }
}

/// "Channel … created", when the reader went on to something else before it was. It waits for the sheets, which would
/// cover it. With VoiceOver it stays until it is closed. It goes with its channel.
struct MadeChannelBanner: View {
    let navigation: AppNavigation
    let directory: ChannelDirectory
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver

    var body: some View {
        ZStack {
            if let made = navigation.madeChannel(in: directory) {
                MadeBanner(text: "Channel “\(made.name)” created") {
                    navigation.open(channel: made.id)
                } onClose: {
                    navigation.closeMadeChannel(made.id)
                }
                .task(id: made.id) {
                    AccessibilityNotification.Announcement(String(localized: "Channel “\(made.name)” created")).post()
                    guard !voiceOver, (try? await Task.sleep(for: .seconds(8))) != nil else { return }
                    navigation.closeMadeChannel(made.id)
                }
            }
        }
        .onChange(of: navigation.madeChannelListing(in: directory), initial: true) { _, _ in
            navigation.noteMadeChannel(in: directory)
        }
    }
}
