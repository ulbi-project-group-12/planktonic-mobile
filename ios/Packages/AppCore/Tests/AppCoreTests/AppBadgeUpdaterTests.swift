import Foundation
import Testing

@testable import AppCore

@Suite("App badge updater")
struct AppBadgeUpdaterTests {
    actor Writes {
        private(set) var values: [Int] = []
        func append(_ value: Int) { values.append(value) }
    }

    actor AuthorizationProbe {
        private var calls = 0
        func next() -> BadgeAuthorization {
            calls += 1
            return calls == 1 ? .notDetermined : .authorized
        }
    }

    @Test func racingUpdatesEndAtTheNewestCount() async {
        let writes = Writes()
        let updater = AppBadgeUpdater(
            authorization: { .authorized },
            requestAuthorization: {},
            write: { count in
                await writes.append(count)
                try? await Task.sleep(for: .milliseconds(5))
            })

        await updater.set(1)
        await updater.set(2)
        await updater.set(3)
        #expect(await eventually {
            let values = await writes.values
            return values.last == 3
        })
        let values = await writes.values
        #expect(values == values.sorted())
    }

    @Test func theFirstWriteAsksOnlyForBadgePermission() async {
        let probe = AuthorizationProbe()
        let writes = Writes()
        let requests = Flag()
        let updater = AppBadgeUpdater(
            authorization: { await probe.next() },
            requestAuthorization: { await requests.raise() },
            write: { count in await writes.append(count) })

        await updater.set(7)
        #expect(await eventually { await writes.values == [7] })
        #expect(await requests.raised == 1)
    }

    @Test func aDeniedPermissionSkipsTheWrite() async {
        let writes = Writes()
        let requests = Flag()
        let updater = AppBadgeUpdater(
            authorization: { .denied },
            requestAuthorization: { await requests.raise() },
            write: { count in await writes.append(count) })

        await updater.set(7)
        try? await Task.sleep(for: .milliseconds(30))
        #expect(await writes.values.isEmpty)
        #expect(await requests.raised == 0)
    }

    @Test func signedOutZeroDoesNotAskForPermission() async {
        let writes = Writes()
        let requests = Flag()
        let updater = AppBadgeUpdater(
            authorization: { .notDetermined },
            requestAuthorization: { await requests.raise() },
            write: { count in await writes.append(count) })

        await updater.set(0)
        try? await Task.sleep(for: .milliseconds(30))
        #expect(await requests.raised == 0)
        #expect(await writes.values.isEmpty)
    }

}
