#!/bin/sh
# The privacy manifest (App/PrivacyInfo.xcprivacy, UL-509): App Store Connect refuses an upload that
# uses a "required reason" API without it.
#
#   check-privacy.sh <App.app>   the source file is a valid plist and the built app carries it.
set -eu
cd "$(dirname "$0")/.."

fail() {
  echo "check-privacy: $*" >&2
  exit 1
}

[ "$#" -eq 1 ] || fail "usage: check-privacy.sh <App.app>"
source=App/PrivacyInfo.xcprivacy
built="$1/PrivacyInfo.xcprivacy"
plutil -lint "$source" >/dev/null || fail "$source is not a valid plist"
[ -f "$built" ] || fail "no $built: the manifest is not in the app's resources"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
plutil -convert xml1 -o "$work/source.plist" "$source"
plutil -convert xml1 -o "$work/built.plist" "$built"
cmp -s "$work/source.plist" "$work/built.plist" || fail "$built differs from $source"
echo "check-privacy: ok"
