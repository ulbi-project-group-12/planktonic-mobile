import AppCore
import SwiftUI

/// Notification delivery settings (UL-674): "do not disturb" and the working hours of the
/// signed-in account. The store owns every answer and race; the screen only presents it.
struct NotificationSettingsView: View {
    let quietTime: QuietTimeStore
    let user: CurrentUser?
    /// The window this screen is in: another one may show the same store.
    let window: UUID
    @State private var screenID = UUID()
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
        // Unsaved working hours live while a settings screen is open: the store counts them.
        .onAppear { quietTime.screenOpened(screenID, window: window) }
        .onDisappear { quietTime.screenClosed(screenID) }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await quietTime.load() } }
        }
        // Every window sees the count change; the first to ask gets the news, so it is said once.
        .onChange(of: quietTime.newsCount) {
            let news = quietTime.takeNews().map(QuietTimeCopy.news)
            guard !news.isEmpty else { return }
            // In one announcement: a second one would cut the first short.
            AccessibilityNotification.Announcement(news.joined(separator: " ")).post()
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
        case .unconfirmed:
            String(localized: "No clear answer: “Do not disturb” may have been changed. Try again.")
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
        case .unconfirmed:
            String(localized: "No clear answer: the working hours may have been saved. Try again.")
        case .general:
            String(localized: "Couldn’t save working hours")
        }
    }

    static var changedElsewhere: String {
        String(localized: "Working hours were changed elsewhere. Saving will replace them.")
    }

    static func news(_ news: QuietTimeNews) -> String {
        switch news {
        case .dndOn:
            String(localized: "Do not disturb is on")
        case .dndOff:
            String(localized: "Do not disturb is off")
        case .dndFailed(let failure):
            dndFailure(failure)
        case .workHoursSaved:
            String(localized: "Working hours saved")
        case .workHoursFailed(let failure):
            workHoursFailure(failure)
        case .workHoursChangedElsewhere:
            changedElsewhere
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
