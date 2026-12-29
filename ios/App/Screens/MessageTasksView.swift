import AppCore
import SwiftUI

/// The tasks made from a message, under it (UL-642), the web's `MessageTasks`: a row each with the key, the
/// title and the status. A tap opens the card.
struct MessageTasksView: View {
    let tasks: [MessageTask]
    let open: (TaskRoute) -> Void
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(tasks) { task in
                Button { open(task.route) } label: { row(task) }
                    .buttonStyle(.plain)
                    .hoverEffect(.highlight)
                    .accessibilityLabel(
                        Text("Task \(task.key), \(task.title), \(task.statusKind.label ?? task.status)"))
            }
        }
        .padding(.top, 4)
    }

    private func row(_ task: MessageTask) -> some View {
        Group {
            if typeSize.isAccessibilitySize {
                // The key and the status would leave no room for the title beside them.
                VStack(alignment: .leading, spacing: 4) {
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 8) {
                            key(task).fixedSize()
                            status(task).fixedSize()
                        }
                        VStack(alignment: .leading, spacing: 4) {
                            key(task)
                            status(task)
                        }
                    }
                    title(task)
                }
                .padding(.vertical, 8)
            } else {
                HStack(spacing: 8) {
                    key(task).fixedSize()
                    title(task)
                    status(task).fixedSize()
                }
            }
        }
        .padding(.horizontal, 10)
        .frame(minHeight: 44)
        .background(.quaternary.opacity(0.5), in: .rect(cornerRadius: 10))
        .contentShape(.rect)
    }

    private func key(_ task: MessageTask) -> some View {
        Text(verbatim: task.key).font(.caption.monospaced()).foregroundStyle(.secondary).lineLimit(1)
    }

    /// One line, so that a change of the title moves nothing in the feed.
    private func title(_ task: MessageTask) -> some View {
        Text(verbatim: task.title).font(.subheadline).lineLimit(1)
    }

    private func status(_ task: MessageTask) -> some View {
        TaskStatusChip(label: task.statusKind.label ?? task.status, kind: task.statusKind).lineLimit(1)
    }
}

/// "Task WEB-12 created", over the window: the reader stays with the messages and can go to the task. With
/// VoiceOver it stays until it is closed. It goes with its task or project.
struct MadeTaskBanner: View {
    let navigation: AppNavigation
    let store: TaskStore?
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver

    var body: some View {
        if let route = navigation.madeTask(in: store) {
            MadeBanner(text: "Task \(route.taskKey) created") {
                navigation.open(task: route)
            } onClose: {
                navigation.madeTask = nil
            }
            .task(id: route) {
                AccessibilityNotification.Announcement(String(localized: "Task \(route.taskKey) created")).post()
                guard !voiceOver, (try? await Task.sleep(for: .seconds(8))) != nil else { return }
                navigation.madeTask = nil
            }
            // Not shown any more, and it does not come back with the project.
            .onDisappear { if navigation.madeTask == route { navigation.madeTask = nil } }
        }
    }
}

/// A plaque over the window: something was made, and can be opened.
struct MadeBanner: View {
    let text: LocalizedStringKey
    let onOpen: () -> Void
    let onClose: () -> Void

    var body: some View {
        HStack(spacing: 12) {
            Text(text).font(.subheadline).lineLimit(2)
            Button("Open", action: onOpen).fontWeight(.semibold)
            Button(action: onClose) {
                Image(systemName: "xmark").font(.footnote).foregroundStyle(.secondary)
            }
            .accessibilityLabel("Close")
        }
        .buttonStyle(.borderless)
        .padding(.horizontal, 16)
        .frame(minHeight: 48)
        .background(.regularMaterial, in: .capsule)
        .shadow(radius: 8, y: 2)
        .padding(.horizontal)
        .accessibilityElement(children: .contain)
    }
}
