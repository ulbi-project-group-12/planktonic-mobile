import AppCore
import SwiftUI

/// The account's sessions (UL-714): where it is signed in, and ending one device or every device
/// except this one. The store keeps the server's order; the screen only explains it.
struct DevicesView: View {
    let devices: DeviceSessions
    @State private var sessionToEnd: DeviceSession?
    @State private var confirmingEndOthers = false

    var body: some View {
        // "5 minutes ago" ages even when nothing arrives: the timeline redraws once a minute.
        TimelineView(.periodic(from: .now, by: 60)) { context in
            content(now: context.date)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .navigationTitle("Devices")
        .navigationBarTitleDisplayMode(.inline)
        .task { await devices.load() }
        .onDisappear { devices.dismissEndFailure() }
        .onChange(of: devices.endFailure) { _, failure in
            guard failure != nil else { return }
            AccessibilityNotification.Announcement(String(localized: "Couldn\u{2019}t end the session")).post()
        }
        .confirmationDialog(
            "End this session?", isPresented: endOnePresented, titleVisibility: .visible,
            presenting: sessionToEnd
        ) { session in
            Button("End", role: .destructive) {
                Task { await devices.end(session) }
            }
            Button("Cancel", role: .cancel) {}
        } message: { session in
            Text(
                verbatim: String(
                    localized: "“\(deviceLabel(session))” will be signed out. You can sign in on it again at any time."))
        }
        .confirmationDialog(
            "End all other sessions?", isPresented: $confirmingEndOthers, titleVisibility: .visible
        ) {
            Button("End", role: .destructive) {
                Task { await devices.endOtherSessions() }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Every device except this one will be signed out. You can sign in again at any time.")
        }
    }

    private var endOnePresented: Binding<Bool> {
        Binding(
            get: { sessionToEnd != nil },
            set: { presented in
                if !presented { sessionToEnd = nil }
            })
    }

    @ViewBuilder private func content(now: Date) -> some View {
        if let sessions = devices.sessions {
            list(sessions, now: now)
        } else if devices.loadFailure != nil {
            VStack(spacing: 12) {
                Text("Couldn\u{2019}t load your devices")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                WorkspaceFailureText(failure: devices.loadFailure)
                Button("Try again") { Task { await devices.load() } }
                    .disabled(devices.loading)
            }
            .padding()
        } else {
            ProgressView()
                .accessibilityLabel("Loading sessions")
        }
    }

    private func list(_ sessions: [DeviceSession], now: Date) -> some View {
        List {
            if devices.endFailure != nil {
                Section {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Couldn\u{2019}t end the session").font(.callout.weight(.semibold))
                        WorkspaceFailureText(failure: devices.endFailure)
                    }
                }
            }
            Section {
                if sessions.isEmpty {
                    Text("No active sessions")
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .center)
                }
                ForEach(sessions) { session in
                    row(session, now: now)
                }
            } footer: {
                Text("Where you\u{2019}re signed in right now. To end the current session, use Sign out.")
            }
            if devices.loadFailure != nil {
                Section {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Couldn\u{2019}t load your devices").font(.callout.weight(.semibold))
                        WorkspaceFailureText(failure: devices.loadFailure)
                        Button("Try again") { Task { await devices.load() } }
                            .disabled(devices.loading)
                    }
                }
            }
            if sessions.contains(where: { !$0.isCurrent }) {
                Section {
                    Button(role: .destructive) {
                        confirmingEndOthers = true
                    } label: {
                        HStack {
                            Text("End all other sessions")
                            if devices.endingOtherSessions {
                                ProgressView().controlSize(.small)
                                    .accessibilityLabel("Ending sessions")
                            }
                        }
                    }
                    .disabled(devices.endInFlight)
                }
            }
        }
        .listStyle(.insetGrouped)
        .refreshable { await devices.load() }
    }

    private func row(_ session: DeviceSession, now: Date) -> some View {
        let label = deviceLabel(session)
        let signedIn = Self.absolute(session.signedInAt, now: now)
        let lastActive = Self.lastActive(session.lastActiveAt, now: now)
        return HStack(alignment: .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 3) {
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    Text(verbatim: label)
                        .lineLimit(2)
                    if session.isCurrent {
                        Text("This device")
                            .font(.caption.weight(.semibold))
                            .padding(.horizontal, 8)
                            .padding(.vertical, 2)
                            .background(.tint.opacity(0.15), in: Capsule())
                            .foregroundStyle(.tint)
                    }
                }
                (Text("Signed in") + Text(verbatim: ": \(signedIn)"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                (Text("Last active") + Text(verbatim: ": \(lastActive)"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(rowAccessibility(label: label, signedIn: signedIn, lastActive: lastActive, current: session.isCurrent))
            Spacer(minLength: 8)
            if !session.isCurrent {
                if devices.endingSessionID == session.id {
                    ProgressView().controlSize(.small)
                        .accessibilityLabel("Ending sessions")
                } else {
                    Button("End", role: .destructive) {
                        sessionToEnd = session
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                    .disabled(devices.endInFlight)
                    .accessibilityLabel(String(localized: "End session: \(label)"))
                }
            }
        }
        .padding(.vertical, 2)
    }

    private func deviceLabel(_ session: DeviceSession) -> String {
        session.label(unknownDevice: String(localized: "Unknown device"))
    }

    private func rowAccessibility(label: String, signedIn: String, lastActive: String, current: Bool) -> String {
        var parts = [label]
        if current { parts.append(String(localized: "This device")) }
        parts.append(String(localized: "Signed in") + ": " + signedIn)
        parts.append(String(localized: "Last active") + ": " + lastActive)
        return parts.joined(separator: ", ")
    }

    /// "December 18 at 02:32 PM" in the platform's language; the year only outside the current one.
    nonisolated private static func absolute(_ date: Date, now: Date) -> String {
        var format = Date.FormatStyle.dateTime.day().month(.wide).hour().minute()
        if Calendar.current.compare(date, to: now, toGranularity: .year) != .orderedSame {
            format = format.year()
        }
        return date.formatted(format)
    }

    /// Fresh activity in whole minutes or hours, as on the web; from a day up the absolute time.
    nonisolated private static func lastActive(_ date: Date, now: Date) -> String {
        let age = max(0, now.timeIntervalSince(date))
        if age < 60 { return String(localized: "just now") }
        if age < 3600 {
            return ago((age / 60).rounded(.down) * 60, now: now)
        }
        if age < 24 * 3600 {
            return ago((age / 3600).rounded(.down) * 3600, now: now)
        }
        return absolute(date, now: now)
    }

    /// Relative to the timeline's [now], not to the clock: a late redraw must not add a minute.
    nonisolated private static func ago(_ seconds: TimeInterval, now: Date) -> String {
        Date.AnchoredRelativeFormatStyle(
            anchor: now.addingTimeInterval(-seconds), presentation: .named
        ).format(now)
    }
}
