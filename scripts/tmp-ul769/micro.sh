#!/bin/bash
# Every pattern × sleep × ending, in a process of its own.
for opt in -Onone -O; do
  swiftc -swift-version 6 $opt -parse-as-library scripts/tmp-ul769/micro.swift -o /tmp/micro$opt || exit 1
  for p in tryOptional tryOptionalAwait doCatch helper throughSelf; do for s in literal for nanos gate throw; do for e in cancel finish; do
    [ $s$e = literalfinish ] && continue
    perl -e 'alarm 20; exec @ARGV' /tmp/micro$opt $p $s $e > /tmp/m.txt 2>&1; rc=$?
    echo "MICRO $opt $p $s $e rc=$rc $(grep -o 'freed pointer.*' /tmp/m.txt | head -1)"
  done; done; done
done
