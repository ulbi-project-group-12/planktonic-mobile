import AppCore
import SwiftUI

/// "No access to the app or recovery codes?" (UL-722): what a recovery does, then the letter that is on
/// its way. It takes the place of the code entry, which stays one step back: the ticket is still good.
struct TwoFactorRecoveryView: View {
    let recovery: TwoFactorRecovery
    /// The sign-in expired meanwhile, and its code step has been left.
    let onExpired: () -> Void
    @AccessibilityFocusState private var titleFocused: Bool
    @AccessibilityFocusState private var failureFocused: Bool

    var body: some View {
        VStack(spacing: 12) {
            // One title for both states, so that VoiceOver has where to go when they change.
            Text(recovery.request == .notSent ? "Recover account access" : "Recovery email sent")
                .font(.title2.bold())
                .multilineTextAlignment(.center)
                .accessibilityAddTraits(.isHeader)
                .accessibilityFocused($titleFocused)
            switch recovery.request {
            case .notSent:
                ResetNote(
                    "We will email you a recovery request. If it is not cancelled, two-factor authentication will be disabled after a safety delay and every session of the account will end.")
                if hasProblem {
                    VStack(spacing: 12) {
                        problem
                        FailureText(failure: recovery.warning)
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityFocused($failureFocused)
                }
                Button(action: send) {
                    Text("Send recovery email").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .disabled(recovery.busy || recovery.isWaiting)
                // Also when it is opened again while the first request is still out.
                if recovery.busy {
                    ProgressView("Requesting the letter…")
                        .font(.callout)
                }
            case .sent(let executeAt?):
                ResetNote(
                    "If the request is not cancelled, two-factor authentication will be disabled at \(executeAt.formatted(date: .abbreviated, time: .shortened)). Check your email: the letter can cancel the request.")
            case .sent(nil):
                ResetNote(
                    "If the request is not cancelled, two-factor authentication will be disabled after a safety delay. Check your email: the letter can cancel the request.")
            }
            Button("Back to the code", action: recovery.close)
        }
        .onAppear { titleFocused = true }
    }

    private var hasProblem: Bool {
        recovery.failure != nil || recovery.warning != nil || recovery.isWaiting
    }

    @ViewBuilder private var problem: some View {
        if recovery.countdown != nil {
            TimelineView(.periodic(from: .now, by: 1)) { _ in
                if let seconds = recovery.countdown {
                    Text("Too many attempts. Try again in \(seconds) s.")
                        .font(.callout)
                        .foregroundStyle(.orange)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        } else {
            FailureText(failure: recovery.failure)
        }
    }

    private func send() {
        Task {
            if await recovery.send() {
                onExpired()
            } else if recovery.request != .notSent {
                titleFocused = true
            } else if hasProblem {
                failureFocused = true
            }
        }
    }
}
