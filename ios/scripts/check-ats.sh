#!/bin/sh
# Only the Debug (dev) build may carry an App Transport Security exception (UL-498 review).
#
#   check-ats.sh                      the sources: App/Info.plist has no NSAppTransportSecurity,
#                                     and App/Info-Dev.plist is Info.plist plus that key alone.
#   check-ats.sh <App.app> <config>   also a built app: Staging and Release have no ATS keys,
#                                     Debug has its exception.
set -eu
cd "$(dirname "$0")/.."

fail() {
  echo "check-ats: $*" >&2
  exit 1
}
has_ats() { plutil -extract NSAppTransportSecurity raw -o - "$1" >/dev/null 2>&1; }

has_ats App/Info.plist && fail "App/Info.plist has NSAppTransportSecurity; it belongs in App/Info-Dev.plist"
has_ats App/Info-Dev.plist || fail "App/Info-Dev.plist lost its NSAppTransportSecurity exception"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp App/Info-Dev.plist "$work/dev.plist"
plutil -remove NSAppTransportSecurity "$work/dev.plist"
# XML, not JSON: plutil sorts the keys of XML, while the order of its JSON follows no rule.
cp App/Info.plist "$work/base.plist"
plutil -convert xml1 "$work/dev.plist"
plutil -convert xml1 "$work/base.plist"
cmp -s "$work/dev.plist" "$work/base.plist" ||
  fail "App/Info-Dev.plist differs from App/Info.plist by more than NSAppTransportSecurity"

if [ "$#" -ge 2 ]; then
  built="$1/Info.plist"
  [ -f "$built" ] || fail "no $built"
  case "$2" in
    Debug) has_ats "$built" || fail "the Debug build has no ATS exception for the dev api" ;;
    *) has_ats "$built" && fail "the $2 build ships NSAppTransportSecurity" ;;
  esac
fi
echo "check-ats: ok${2:+ ($2)}"
