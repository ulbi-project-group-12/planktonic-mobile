import Foundation
typealias Sleep = @Sendable (Duration) async throws -> Void
@MainActor final class T {
    var tasks: [Int: Task<Void, Never>] = [:]
    var done = 0
    let sleep: Sleep
    let pause: Duration
    init(_ p: Duration, _ s: @escaping Sleep) { sleep = s; pause = p }
    func finish(_ i: Int) { done += 1 }
    func finishAsync(_ i: Int) async { done += 1 }
    func tryOptional(_ i: Int) {
        let pause = pause
        let sleep = sleep
        tasks[i] = Task { [weak self] in
            try? await sleep(pause)
            guard let self, !Task.isCancelled else { return }
            self.finish(i)
        }
    }
    func tryOptionalAwait(_ i: Int) {
        let pause = pause
        let sleep = sleep
        tasks[i] = Task { [weak self] in
            try? await sleep(pause)
            guard let self, !Task.isCancelled else { return }
            await self.finishAsync(i)
        }
    }
    func doCatch(_ i: Int) {
        let pause = pause
        let sleep = sleep
        tasks[i] = Task { [weak self] in
            do { try await sleep(pause) } catch { return }
            guard let self, !Task.isCancelled else { return }
            self.finish(i)
        }
    }
    nonisolated static func wait(_ d: Duration, _ s: Sleep) async -> Bool {
        do { try await s(d) } catch { return false }
        return !Task.isCancelled
    }
    func helper(_ i: Int) {
        let pause = pause
        let sleep = sleep
        tasks[i] = Task { [weak self] in
            guard await Self.wait(pause, sleep) else { return }
            self?.finish(i)
        }
    }
    func throughSelf(_ i: Int) {
        tasks[i] = Task { [weak self] in
            guard let self else { return }
            try? await self.sleep(self.pause)
            guard !Task.isCancelled else { return }
            self.finish(i)
        }
    }
}
actor Gate { func pass() {} }
@main struct M {
    @MainActor static func main() async {
        let a = CommandLine.arguments
        let gate = Gate()
        let sleeps: [String: Sleep] = [
            "literal": { _ in try await Task.sleep(for: .seconds(3600)) },
            "for": { try await Task.sleep(for: $0) },
            "nanos": { _ in try await Task.sleep(nanoseconds: 1_000_000) },
            "gate": { _ in await gate.pass() },
            "throw": { _ in throw CancellationError() },
        ]
        let t = T(a[3] == "cancel" ? .seconds(60) : .milliseconds(1), sleeps[a[2]]!)
        for i in 0..<200 {
            switch a[1] {
            case "tryOptional": t.tryOptional(i)
            case "tryOptionalAwait": t.tryOptionalAwait(i)
            case "doCatch": t.doCatch(i)
            case "helper": t.helper(i)
            default: t.throughSelf(i)
            }
        }
        for _ in 0..<5 { await Task.yield() }
        if a[3] == "cancel" { try? await Task.sleep(nanoseconds: 2_000_000); for x in t.tasks.values { x.cancel() } }
        for x in t.tasks.values { await x.value }
        print("done", t.done)
    }
}
