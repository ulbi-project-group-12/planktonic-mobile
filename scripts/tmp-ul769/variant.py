import sys
p='ios/Packages/AppCore/Sources/AppCore/ChannelReadTracker.swift'
s=open(p).read(); v=sys.argv[1]
a='''            try? await sleep(pause)
            guard let self, !Task.isCancelled else { return }
            self.completeDwell(seq)
'''
assert s.count(a)==1
if v=='doCatch':
    s=s.replace(a,'''            do { try await sleep(pause) } catch { return }
            guard let self, !Task.isCancelled else { return }
            self.completeDwell(seq)
''')
elif v=='helper':
    s=s.replace(a,'''            guard await Self.wait(pause, sleep) else { return }
            self?.completeDwell(seq)
''')
    b='    private func startDwell('
    assert s.count(b)==1
    s=s.replace(b,'''    private nonisolated static func wait(
        _ pause: Duration, _ sleep: @Sendable (Duration) async throws -> Void
    ) async -> Bool {
        do { try await sleep(pause) } catch { return false }
        return !Task.isCancelled
    }

'''+b)
open(p,'w').write(s)
