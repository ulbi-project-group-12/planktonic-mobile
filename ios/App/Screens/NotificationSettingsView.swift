import AppCore
import SwiftUI

/// Notification delivery settings (UL-674): "do not disturb" and the working hours of the
/// signed-in account. The store owns every answer and race; the screen only presents it.
struct NotificationSettingsView: View {
    let quietTime: QuietTimeStore
    let user: CurrentUser?
    @Environment(\.scenePhase) private var scenePhase
    @State private var showsCustomDnd = false

    private var zone: TimeZone {
        QuietTimeZone.zone(user?.tz ?? TimeZone.current.identifier)
    }

    var body: some View {
        Form {
            DndSection(quietTime: quietTime, zone: zone, now: Date.now, showsCustomDnd: $showsCustomDnd)
            WorkHoursSection(quietTime: quietTime, zone: zone)
        }
        .refreshable { await quietTime.load() }
        .navigationTitle("Notifications")
        .navigationBarTitleDisplayMode(.inline)
        .task { await quietTime.load() }
        .onAppear { quietTime.dismissFailures() }
        .onDisappear { quietTime.dismissFailures() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await quietTime.load() } }
        }
        .onChange(of: quietTime.dndFailure) { _, failure in
            guard let failure else { return }
            AccessibilityNotification.Announcement(QuietTimeCopy.dndFailure(failure)).post()
        }
        .onChange(of: quietTime.saveFailure) { _, failure in
            guard let failure else { return }
            AccessibilityNotification.Announcement(QuietTimeCopy.workHoursFailure(failure)).post()
        }
        .sheet(isPresented: $showsCustomDnd) {
            CustomDndSheet(quietTime: quietTime, zone: zone)
        }
    }
}

/// Failure texts shared by the sections and their VoiceOver announcements.
enum QuietTimeCopy {
    static func dndFailure(_ failure: DndFailure) -> String {
        switch failure {
        case .untilInPast:
            String(localized: "The end must be in the future.")
        case .untilTooFar:
            String(localized: "Choose a time at most 7 days ahead.")
        case .offline:
            String(localized: "Check your internet connection and try again.")
        case .general:
            String(localized: "Couldn’t change “Do not disturb”. Try again.")
        }
    }

    static func workHoursFailure(_ failure: WorkHoursSaveFailure) -> String {
        switch failure {
        case .daysRequired:
            String(localized: "Choose at least one day")
        case .endBeforeStart:
            String(localized: "The end must be after the start.")
        case .daysRepeated:
            String(localized: "Each day can be chosen once.")
        case .offline:
            String(localized: "Check your internet connection and try again.")
        case .general:
            String(localized: "Couldn’t save working hours")
        }
    }

    static func loadProblem(_ problem: QuietTimeReadProblem) -> String {
        switch problem {
        case .offline:
            String(localized: "Check your internet connection and try again.")
        case .unavailable, .unreadable, .gone:
            String(localized: "The server cannot do this right now. Try again later.")
        }
    }
}

struct QuietTimeFailureText: View {
    let text: String

    var body: some View {
        Text(verbatim: text)
            .font(.callout)
            .foregroundStyle(.red)
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}
