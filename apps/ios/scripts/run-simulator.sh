#!/bin/sh
# Installs and launches a built app on an iOS simulator (`make run`, UL-498):
#
#   sh apps/ios/scripts/run-simulator.sh <App.app> [simulator name or UDID]
#
# Without a simulator it takes the booted one, else the newest available iPhone, and boots it. The
# bundle id is read from the app, so the dev, staging and prod builds each launch as themselves.
set -eu

app=$1
wanted=${2:-}

if [ ! -d "$app" ]; then
  echo "run-simulator: no app at $app (run make build first)" >&2
  exit 1
fi

# One "UDID<tab>name<tab>state" row per available device, from `simctl list` lines such as
# "    iPhone 17 (UDID) (Booted)". The name may itself hold parentheses ("iPhone SE (3rd generation)").
tab=$(printf '\t')
devices=$(xcrun simctl list devices available |
  sed -n "s/^ *\(.*\) (\([0-9A-F-]\{36\}\)) (\([A-Za-z ]*\)) *\$/\2$tab\1$tab\3/p")

if [ -n "$wanted" ]; then
  case "$wanted" in
    *-*-*-*-*) device=$wanted ;;
    # A name is compared as text, never as a pattern ("QA." must not pick "QAx") or a number
    # (appending "" keeps awk from reading "01" and "1" as equal).
    *) device=$(printf '%s\n' "$devices" | WANTED=$wanted awk -F "$tab" '($2 "") == (ENVIRON["WANTED"] "") { u = $1 } END { print u }') ;;
  esac
else
  device=$(printf '%s\n' "$devices" | awk -F "$tab" '$3 == "Booted" { print $1; exit }')
  # The list runs from the oldest runtime to the newest: the last iPhone is the newest.
  [ -n "$device" ] || device=$(printf '%s\n' "$devices" | awk -F "$tab" '$2 ~ /^iPhone/ { u = $1 } END { print u }')
fi
if [ -z "$device" ]; then
  echo "run-simulator: no simulator found${wanted:+ named $wanted}; add one in Xcode (Window > Devices and Simulators)" >&2
  exit 1
fi

bundle_id=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$app/Info.plist")
# Booting a booted device fails with "current state: Booted": that is fine.
xcrun simctl boot "$device" 2>/dev/null || true
# Show the device; without a Simulator window the app still runs.
open -b com.apple.iphonesimulator --args -CurrentDeviceUDID "$device" || true
xcrun simctl install "$device" "$app"
xcrun simctl launch "$device" "$bundle_id"
