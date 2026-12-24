#!/bin/sh
# Archives the Release (prod) app and uploads it to App Store Connect, for TestFlight (UL-509,
# docs/ios-release.md). Run by .github/workflows/ios-release.yml.
#
#   archive.sh <version x.y.z> <build number>
#
# Environment: APPLE_TEAM_ID, APP_DOMAIN, ASC_KEY_ID, ASC_ISSUER_ID and ASC_KEY_PATH (the App Store
# Connect API key file, absolute path). RUNNER_TEMP, when set, takes the archive.
# ARCHIVE_DRY_RUN=1 checks the inputs and prints the commands without running anything.
#
# Signing is automatic with the API key. Everything about signing is in this script.
set -eu

fail() {
  echo "archive: $*" >&2
  exit 1
}

# matches <value> <extended regex>: the whole value, and only a single line can match.
matches() {
  [ "$(printf '%s' "$1" | wc -l)" -eq 0 ] && printf '%s\n' "$1" | LC_ALL=C grep -Eqx "$2"
}

[ "$#" -eq 2 ] || fail "usage: archive.sh <version x.y.z> <build number>"
version=$1
build=$2

missing=
for name in APPLE_TEAM_ID APP_DOMAIN ASC_KEY_ID ASC_ISSUER_ID ASC_KEY_PATH; do
  eval "value=\${$name:-}"
  [ -n "$value" ] || missing="$missing $name"
done
[ -z "$missing" ] || fail "missing:$missing (docs/ios-release.md)"

part='(0|[1-9][0-9]{0,8})'
matches "$version" "$part\\.$part\\.$part" || fail "the version must be x.y.z"
matches "$build" '[1-9][0-9]{0,8}' || fail "the build number must be a positive number"
matches "$APPLE_TEAM_ID" '[A-Z0-9]{10}' || fail "APPLE_TEAM_ID must be the 10 characters of the team id"
matches "$APP_DOMAIN" '[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+' || fail "APP_DOMAIN must be a bare domain, without https:// or a path"
matches "$ASC_KEY_ID" '[A-Za-z0-9]+' || fail "ASC_KEY_ID must be the key's id (letters and digits)"
matches "$ASC_ISSUER_ID" '[A-Fa-f0-9-]+' || fail "ASC_ISSUER_ID must be the issuer id (a UUID)"
case $ASC_KEY_PATH in
  /*) ;;
  *) fail "ASC_KEY_PATH must be an absolute path" ;;
esac
[ -s "$ASC_KEY_PATH" ] || fail "no API key file at ASC_KEY_PATH"
# -q: no part of the key is ever printed.
grep -q -e '-----BEGIN PRIVATE KEY-----' "$ASC_KEY_PATH" ||
  fail "ASC_PRIVATE_KEY has no BEGIN PRIVATE KEY line: put the whole text of the .p8 file into the secret"

ios=$(cd "$(dirname "$0")/.." && pwd)
work=${RUNNER_TEMP:-$(mktemp -d)}
archive="$work/App.xcarchive"
options="$work/ExportOptions.plist"

run() {
  if [ "${ARCHIVE_DRY_RUN:-}" = 1 ]; then
    echo "+ $*"
  else
    "$@"
  fi
}

run make -C "$ios" project
# The Makefile decides where the project is generated (in CI: ios/). Asking it changes nothing, so a
# dry run asks too.
# shellcheck disable=SC2016 # $(IOS_PROJECT) is for make, not for the shell.
project=$(printf 'print-project:\n\t@echo "$(IOS_PROJECT)"\n' |
  make -s --no-print-directory -C "$ios" -f Makefile -f - print-project)

# Not the Makefile's IOS_XCODEBUILD: it signs ad hoc, for the simulator.
run xcodebuild archive \
  -project "$project" -scheme App -configuration Release \
  -destination "generic/platform=iOS" \
  -archivePath "$archive" -derivedDataPath "$work/DerivedData" \
  -allowProvisioningUpdates \
  -authenticationKeyPath "$ASC_KEY_PATH" \
  -authenticationKeyID "$ASC_KEY_ID" \
  -authenticationKeyIssuerID "$ASC_ISSUER_ID" \
  DEVELOPMENT_TEAM="$APPLE_TEAM_ID" CODE_SIGN_STYLE=Automatic \
  MARKETING_VERSION="$version" CURRENT_PROJECT_VERSION="$build" \
  APP_DOMAIN="$APP_DOMAIN"

# What is about to be uploaded passes the same checks as the simulator builds (set -e: a failed
# check stops here, before the upload).
set -- "$archive"/Products/Applications/*.app
run sh "$ios/scripts/check-ats.sh" "$1" Release
run sh "$ios/scripts/check-privacy.sh" "$1"

run cp "$ios/ExportOptions.plist" "$options"
run plutil -insert teamID -string "$APPLE_TEAM_ID" "$options"

# destination=upload (ExportOptions.plist): the export is the upload.
run xcodebuild -exportArchive \
  -archivePath "$archive" -exportOptionsPlist "$options" -exportPath "$work/export" \
  -allowProvisioningUpdates \
  -authenticationKeyPath "$ASC_KEY_PATH" \
  -authenticationKeyID "$ASC_KEY_ID" \
  -authenticationKeyIssuerID "$ASC_ISSUER_ID"
