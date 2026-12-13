import Foundation
import Testing

@testable import AppCore

@MainActor
struct UpdateGateTests {
    private struct Offline: Error {}

    private func gate(
        version: String = "1.9.0", rule: @escaping @Sendable () async throws -> MobilePlatformRule
    ) throws -> UpdateGate {
        UpdateGate(appVersion: try #require(AppVersion(version)), loadRule: rule)
    }

    @Test func startsOpen() throws {
        let gate = try gate { MobilePlatformRule(minVersion: "1.0.0", storeURL: nil) }
        #expect(gate.state == .unverified)
        #expect(!gate.isUpdateRequired)
    }

    @Test func opensWhenTheBuildMeetsTheMinimum() async throws {
        let gate = try gate(version: "1.10.0") {
            MobilePlatformRule(minVersion: "1.10.0", storeURL: nil)
        }
        await gate.check()
        #expect(gate.state == .upToDate)
    }

    @Test func closesBelowTheMinimumComparingAsNumbers() async throws {
        let gate = try gate(version: "1.9.0") {
            MobilePlatformRule(minVersion: "1.10.0", storeURL: "https://apps.apple.com/app/id1")
        }
        await gate.check()
        #expect(
            gate.state
                == .updateRequired(
                    UpdateRequirement(
                        minVersion: AppVersion(major: 1, minor: 10, patch: 0),
                        storeURL: URL(string: "https://apps.apple.com/app/id1"))))
    }

    @Test func staysOpenOffline() async throws {
        let gate = try gate { throw Offline() }
        await gate.check()
        #expect(gate.state == .unverified)
    }

    @Test func ignoresAMinimumItCannotRead() async throws {
        let gate = try gate { MobilePlatformRule(minVersion: "latest", storeURL: nil) }
        await gate.check()
        #expect(gate.state == .unverified)
    }

    @Test func dropsAStoreLinkThatIsNotHttps() async throws {
        let gate = try gate {
            MobilePlatformRule(minVersion: "2.0.0", storeURL: "javascript:alert(1)")
        }
        await gate.check()
        #expect(
            gate.state
                == .updateRequired(
                    UpdateRequirement(minVersion: AppVersion(major: 2, minor: 0, patch: 0), storeURL: nil)))
    }

    @Test func aRefusalFromTheApiClosesTheGate() throws {
        let gate = try gate(version: "3.0.0") {
            MobilePlatformRule(minVersion: "1.0.0", storeURL: nil)
        }
        let requirement = UpdateRequirement(minVersion: AppVersion(major: 4, minor: 0, patch: 0), storeURL: nil)
        gate.require(requirement)
        #expect(gate.state == .updateRequired(requirement))
    }

    /// Hands each `loadRule` call a continuation the test resumes when it chooses, so answers can
    /// arrive out of order.
    private actor Responder {
        private var pending: [CheckedContinuation<MobilePlatformRule, any Error>] = []

        var count: Int { pending.count }

        func next() async throws -> MobilePlatformRule {
            try await withCheckedThrowingContinuation { pending.append($0) }
        }

        func answer(_ index: Int, minVersion: String) {
            pending[index].resume(returning: MobilePlatformRule(minVersion: minVersion, storeURL: nil))
        }

        func fail(_ index: Int) {
            pending[index].resume(throwing: Offline())
        }

        func waitFor(_ calls: Int) async {
            while pending.count < calls { await Task.yield() }
        }
    }

    @Test func anOlderAnswerArrivingLateIsIgnored() async throws {
        let responder = Responder()
        let gate = try gate(version: "1.9.0") { try await responder.next() }

        let first = Task { await gate.check() }
        await responder.waitFor(1)
        let second = Task { await gate.check() }
        await responder.waitFor(2)

        await responder.answer(1, minVersion: "2.0.0")
        await second.value
        await responder.answer(0, minVersion: "1.0.0")
        await first.value

        #expect(gate.state == .updateRequired(UpdateRequirement(minVersion: AppVersion(major: 2, minor: 0, patch: 0), storeURL: nil)))
    }

    @Test func aFailedNewerCheckDoesNotHideAnOlderAnswer() async throws {
        let responder = Responder()
        let gate = try gate(version: "1.9.0") { try await responder.next() }

        let first = Task { await gate.check() }
        await responder.waitFor(1)
        let second = Task { await gate.check() }
        await responder.waitFor(2)

        await responder.fail(1)
        await second.value
        await responder.answer(0, minVersion: "2.0.0")
        await first.value

        #expect(gate.state == .updateRequired(UpdateRequirement(minVersion: AppVersion(major: 2, minor: 0, patch: 0), storeURL: nil)))
    }

    @Test func aRefusalWinsOverACheckInFlight() async throws {
        let responder = Responder()
        let gate = try gate(version: "1.9.0") { try await responder.next() }

        let check = Task { await gate.check() }
        await responder.waitFor(1)
        let requirement = UpdateRequirement(minVersion: AppVersion(major: 3, minor: 0, patch: 0), storeURL: nil)
        gate.require(requirement)
        await responder.answer(0, minVersion: "1.0.0")
        await check.value

        #expect(gate.state == .updateRequired(requirement))
    }

    @Test func aLaterCheckCanOpenTheGateAgain() async throws {
        let gate = try gate(version: "1.9.0") { MobilePlatformRule(minVersion: "1.0.0", storeURL: nil) }
        gate.require(UpdateRequirement(minVersion: AppVersion(major: 3, minor: 0, patch: 0), storeURL: nil))
        await gate.check()
        #expect(gate.state == .upToDate)
    }
}
