#!/bin/bash
# $1: which | closures | app-debug | app-release. $2: repeats.
P=ios/Packages/AppCore; T=$P/Tests/AppCoreTests; N=${2:-5}; C=debug
[ "$1" = app-release ] && C=release
X=(-c $C --package-path $P); [ $C = release ] && X+=(-Xswiftc -enable-testing)
build() { swift build --build-tests "${X[@]}" > build.txt 2>&1 || { echo "P2 $1 BUILD FAILED"; grep error: build.txt | head -5; return 1; }; }
one() { # label, then extra arguments
  local l=$1 ok=0 bad=0 ab=0 ran=0; shift
  for i in $(seq 1 $N); do
    if perl -e 'alarm 90; exec @ARGV' swift test --skip-build "${X[@]}" "$@" > out.txt 2>&1; then ok=$((ok+1)); else bad=$((bad+1)); fi
    grep -q "freed pointer" out.txt && ab=$((ab+1))
    ran=$(grep -oE "Test run with [0-9]+ test" out.txt | tail -1 | grep -oE "[0-9]+")
  done
  echo "P2 $l ok=$ok bad=$bad aborts=$ab tests=${ran:--}"
}
case $1 in
which)
  build which || exit 1
  for t in $(swift test list --skip-build "${X[@]}" 2>/dev/null | grep -oE "UnreadFeedTests/[A-Za-z0-9_]+" | sort -u); do one "which $t" --filter "$t"; done;;
closures)
  F=$T/UnreadFeedTests.swift; cp $F /tmp/feedtests.swift
  for v in asis nanoseconds argument; do
    cp /tmp/feedtests.swift $F
    [ $v = nanoseconds ] && sed -i '' 's/{ _ in try await Task.sleep(for: .seconds(3600)) }/{ _ in try await Task.sleep(nanoseconds: 3_600_000_000_000) }/' $F
    [ $v = argument ] && sed -i '' 's/{ _ in try await Task.sleep(for: .seconds(3600)) }/{ try await Task.sleep(for: $0 + .seconds(3600)) }/' $F
    build $v && one "suite $v"
  done; cp /tmp/feedtests.swift $F;;
app-*)
  cp scripts/tmp-ul769/AbortProbeTests.swift $T/
  build $1 && for t in probeAppCancel probeAppFinish probeLiteralCancel probeArgumentCancel probeNanosecondsCancel; do one "$C $t" --filter "AbortProbeTests/$t"; done
  rm $T/AbortProbeTests.swift;;
esac
