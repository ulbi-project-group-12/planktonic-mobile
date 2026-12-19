#!/bin/bash
# $1: debug or release. The same tests for each variant of the dwell task.
F=ios/Packages/AppCore/Sources/AppCore/ChannelReadTracker.swift
X=(-c "$1" --package-path ios/Packages/AppCore); [ "$1" = release ] && X+=(-Xswiftc -enable-testing)
cp $F /tmp/orig.swift
for v in asis doCatch helper; do
  cp /tmp/orig.swift $F; python3 scripts/tmp-ul769/variant.py $v
  if ! swift build --build-tests "${X[@]}" > build.txt 2>&1; then echo "PKG $1 $v BUILD FAILED"; grep error: build.txt | head -5; continue; fi
  ok=0; bad=0; ab=0
  for i in $(seq 1 60); do
    if perl -e 'alarm 90; exec @ARGV' swift test --skip-build "${X[@]}" > out.txt 2>&1; then ok=$((ok+1)); else
      bad=$((bad+1)); grep -q "freed pointer" out.txt && ab=$((ab+1)) || grep -E "✘|signal" out.txt | cut -c1-200 | head -4; fi
    [ $bad -ge 5 ] && break
  done
  echo "PKG $1 $v ok=$ok bad=$bad aborts=$ab"
done
cp /tmp/orig.swift $F
