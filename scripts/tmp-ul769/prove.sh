#!/bin/bash
# $1: debug or release, $2: full-suite runs. Nothing is retried except fetching the packages.
X=(-c "$1" --package-path ios/Packages/AppCore); [ "$1" = release ] && X+=(-Xswiftc -enable-testing)
swift --version 2>&1 | head -1
for a in 1 2 3 4; do swift package --package-path ios/Packages/AppCore resolve && break; sleep 15; done
swift build --build-tests "${X[@]}" > build.txt 2>&1 || { echo "PROVE $1 BUILD FAILED"; grep error: build.txt | head; exit 1; }
ok=0; bad=0; ab=0
for i in $(seq 1 $2); do
  if perl -e 'alarm 90; exec @ARGV' swift test --skip-build "${X[@]}" > out.txt 2>&1; then ok=$((ok+1)); else
    bad=$((bad+1)); grep -q "freed pointer" out.txt && ab=$((ab+1)); grep -E "✘|signal" out.txt | cut -c1-220 | head -4; fi
  [ $bad -ge 6 ] && break
done
grep -oE "Test run with [0-9]+ tests.*" out.txt
echo "PROVE $1 ok=$ok bad=$bad aborts=$ab"
[ $bad = 0 ]
