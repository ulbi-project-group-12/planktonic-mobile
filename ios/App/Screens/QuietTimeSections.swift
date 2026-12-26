import AppCore
import SwiftUI

/// The "do not disturb" section: four server-computed choices, an exact picked time, and off.
struct DndSection: View {
    let quietTime: QuietTimeStore
    let zone: TimeZone
    let now: Date
    @Binding var showsCustomDnd: Bool

    var body: some View {
        Section {
            if quietTime.dndLoaded {
                loadedContent
            } else if let problem = quietTime.loadFailure?.dnd {
                QuietTimeFailureText(text: String(localized: "Could not load notifications."))
                QuietTimeFailureText(text: QuietTimeCopy.loadProblem(problem))
                Button("Try again") { Task { await quietTime.load() } }
                    .disabled(quietTime.loading)
            } else {
                ProgressView()
                    .accessibilityLabel("Loading do not disturb")
            }
        } header: {
            Text("Do not disturb")
        } footer: {
            Text("Telegram and push wait; the notification center keeps everything.")
        }
    }

    @ViewBuilder private var loadedContent: some View {
        if let until = quietTime.activeUntil {
            Label(
                "Paused until \(QuietTimeEndFormat.text(for: until, now: now, zone: zone))",
                systemImage: "moon.zzz")
                .foregroundStyle(.secondary)
            Button("Turn off") { Task { await quietTime.clearDnd() } }
                .disabled(quietTime.changingDnd)
            Text("Change the period")
                .font(.callout.weight(.semibold))
                .foregroundStyle(.secondary)
        } else {
            Text("Pause notifications")
                .font(.callout.weight(.semibold))
                .foregroundStyle(.secondary)
        }
        if quietTime.changingDnd {
            ProgressView()
                .controlSize(.small)
                .accessibilityLabel("Changing do not disturb")
        }
        Button("For 30 minutes") { Task { await quietTime.setDnd(.halfHour) } }
            .disabled(quietTime.changingDnd)
        Button("For 1 hour") { Task { await quietTime.setDnd(.hour) } }
            .disabled(quietTime.changingDnd)
        Button("Until morning (9:00)") { Task { await quietTime.setDnd(.morning) } }
            .disabled(quietTime.changingDnd)
        Button("Until a time…") {
            quietTime.dismissDndFailure()
            showsCustomDnd = true
        }
        .disabled(quietTime.changingDnd)
        if let failure = quietTime.dndFailure {
            QuietTimeFailureText(text: QuietTimeCopy.dndFailure(failure))
        }
        if let problem = quietTime.loadFailure?.dnd {
            QuietTimeFailureText(text: QuietTimeCopy.loadProblem(problem))
            Button("Try again") { Task { await quietTime.load() } }
                .disabled(quietTime.loading)
        }
    }
}

/// The exact-time sheet. The picker is shown and edited in the profile zone; the value itself is
/// an absolute moment, as SwiftUI dates are, and is sent unchanged to the api.
struct CustomDndSheet: View {
    let quietTime: QuietTimeStore
    let zone: TimeZone
    @Environment(\.dismiss) private var dismiss
    private let openedAt: Date
    @State private var picked: Date

    init(quietTime: QuietTimeStore, zone: TimeZone) {
        self.quietTime = quietTime
        self.zone = zone
        let now = Date()
        openedAt = now
        _picked = State(initialValue: now.addingTimeInterval(60 * 60))
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    DatePicker(
                        "Date and time", selection: $picked,
                        in: openedAt...openedAt.addingTimeInterval(7 * 24 * 60 * 60)
                    )
                    .environment(\.timeZone, zone)
                    .disabled(quietTime.changingDnd)
                    if let failure = quietTime.dndFailure {
                        QuietTimeFailureText(text: QuietTimeCopy.dndFailure(failure))
                    }
                } footer: {
                    Text("In your time zone, \(zone.identifier). At most 7 days ahead.")
                }
            }
            .navigationTitle("Do not disturb until")
            .navigationBarTitleDisplayMode(.inline)
            .interactiveDismissDisabled(quietTime.changingDnd)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                        .disabled(quietTime.changingDnd)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Turn on") { turnOn() }
                        .disabled(quietTime.changingDnd)
                }
            }
        }
    }

    private func turnOn() {
        Task {
            if await quietTime.setDnd(.until(picked)) { dismiss() }
        }
    }
}

/// Working hours, with the values kept behind the switch while it is off (the web's rule).
struct WorkHoursSection: View {
    let quietTime: QuietTimeStore
    let zone: TimeZone

    var body: some View {
        Section {
            if let stored = quietTime.workHours {
                WorkHoursEditor(quietTime: quietTime, zone: zone, initial: stored)
                if let problem = quietTime.loadFailure?.workHours {
                    QuietTimeFailureText(text: QuietTimeCopy.loadProblem(problem))
                    Button("Try again") { Task { await quietTime.load() } }
                        .disabled(quietTime.loading)
                }
            } else if let problem = quietTime.loadFailure?.workHours {
                QuietTimeFailureText(text: String(localized: "Couldn’t load working hours"))
                QuietTimeFailureText(text: QuietTimeCopy.loadProblem(problem))
                Button("Try again") { Task { await quietTime.load() } }
                    .disabled(quietTime.loading)
            } else {
                ProgressView()
                    .accessibilityLabel("Loading working hours")
            }
        } header: {
            Text("Working hours")
        } footer: {
            Text(
                "Outside these hours Telegram and push wait until the next working morning; the notification center keeps everything. Times are in your time zone, \(zone.identifier)."
            )
        }
    }
}

private struct WorkHoursEditor: View {
    let quietTime: QuietTimeStore
    let zone: TimeZone
    @State private var form: WorkHoursForm
    @State private var saved = false
    @State private var dirty = false

    init(quietTime: QuietTimeStore, zone: TimeZone, initial: WorkHours?) {
        self.quietTime = quietTime
        self.zone = zone
        _form = State(initialValue: WorkHoursForm(stored: initial))
    }

    var body: some View {
        Group {
            Toggle("Limit notifications to working hours", isOn: enabledBinding)
                .disabled(quietTime.saving)
            VStack(alignment: .leading, spacing: 8) {
                Text("Working days")
                    .font(.callout.weight(.semibold))
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 44), spacing: 8)], spacing: 8) {
                    ForEach(1...7, id: \.self) { day in
                        dayChip(day)
                    }
                }
            }
            .disabled(!form.enabled)
            DatePicker("Start", selection: timeBinding(\.start), displayedComponents: .hourAndMinute)
                .environment(\.timeZone, zone)
                .disabled(!form.enabled || quietTime.saving)
            DatePicker("workingHours.end", selection: timeBinding(\.end), displayedComponents: .hourAndMinute)
                .environment(\.timeZone, zone)
                .disabled(!form.enabled || quietTime.saving)
            if let failure = quietTime.saveFailure {
                QuietTimeFailureText(text: QuietTimeCopy.workHoursFailure(failure))
            }
            if saved {
                Text("Working hours saved")
                    .font(.callout)
                    .foregroundStyle(.green)
            }
            Button {
                save()
            } label: {
                HStack {
                    Text("Save")
                    if quietTime.saving {
                        ProgressView()
                            .controlSize(.small)
                            .accessibilityLabel("Saving working hours")
                    }
                }
            }
            .buttonStyle(.borderedProminent)
            .disabled(quietTime.saving)
        }
        .onChange(of: quietTime.workHours) { _, stored in
            // Another device (or a pull/foreground read) replaces a clean form. Text already being
            // edited is not thrown away under the finger; a successful save below settles it.
            guard !dirty, let stored else { return }
            form = WorkHoursForm(stored: stored)
            saved = false
        }
    }

    private var enabledBinding: Binding<Bool> {
        Binding(
            get: { form.enabled },
            set: { enabled in
                change { $0.enabled = enabled }
            })
    }

    private func dayChip(_ day: Int) -> some View {
        let selected = form.days.contains(day)
        return Button {
            change { form in
                if form.days.contains(day) { form.days.remove(day) } else { form.days.insert(day) }
            }
        } label: {
            Text(shortDay(day))
                .font(.callout.weight(.semibold))
                .frame(minWidth: 38, minHeight: 32)
                .foregroundStyle(selected ? Color.white : Color.primary)
                .background(selected ? Color.accentColor : Color.clear, in: Capsule())
                .overlay {
                    Capsule().stroke(selected ? Color.accentColor : Color.secondary.opacity(0.45), lineWidth: 1)
                }
        }
        .buttonStyle(.plain)
        .disabled(!form.enabled || quietTime.saving)
        .accessibilityLabel(fullDay(day))
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func shortDay(_ day: Int) -> LocalizedStringKey {
        switch day {
        case 1: "Mon"
        case 2: "Tue"
        case 3: "Wed"
        case 4: "Thu"
        case 5: "Fri"
        case 6: "Sat"
        default: "Sun"
        }
    }

    private func fullDay(_ day: Int) -> String {
        switch day {
        case 1: String(localized: "Monday")
        case 2: String(localized: "Tuesday")
        case 3: String(localized: "Wednesday")
        case 4: String(localized: "Thursday")
        case 5: String(localized: "Friday")
        case 6: String(localized: "Saturday")
        default: String(localized: "Sunday")
        }
    }

    private func timeBinding(_ keyPath: WritableKeyPath<WorkHoursForm, Int>) -> Binding<Date> {
        Binding(
            get: { Self.date(minutes: form[keyPath: keyPath], zone: zone) },
            set: { date in
                let minutes = Self.minutes(of: date, zone: zone)
                change { $0[keyPath: keyPath] = minutes }
            })
    }

    /// A fixed date only carries the wall time for the picker; its day never leaves the control.
    private static func date(minutes: Int, zone: TimeZone) -> Date {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar.date(
            from: DateComponents(year: 2000, month: 1, day: 3, hour: minutes / 60, minute: minutes % 60))!
    }

    private static func minutes(of date: Date, zone: TimeZone) -> Int {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let parts = calendar.dateComponents([.hour, .minute], from: date)
        return (parts.hour ?? 0) * 60 + (parts.minute ?? 0)
    }

    private func change(_ edit: (inout WorkHoursForm) -> Void) {
        var next = form
        edit(&next)
        form = next
        saved = false
        dirty = true
        quietTime.dismissSaveFailure()
    }

    private func save() {
        saved = false
        Task {
            if let answer = await quietTime.save(form) {
                form = answer
                dirty = false
                saved = true
            }
        }
    }
}
