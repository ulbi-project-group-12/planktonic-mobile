import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const manifest = fileURLToPath(new URL('../App/PrivacyInfo.xcprivacy', import.meta.url));

// Python's plist parser: it runs on the Linux runner too, where there is no plutil. That the built
// app carries the file is checked by check-privacy.sh, after `make build`.
const read = () =>
  JSON.parse(
    execFileSync(
      'python3',
      ['-I', '-c', 'import json, plistlib, sys; print(json.dumps(plistlib.load(open(sys.argv[1], "rb"))))', manifest],
      { encoding: 'utf8' },
    ),
  );

test('the privacy manifest is a valid plist that declares no tracking', () => {
  const plist = read();
  assert.equal(plist.NSPrivacyTracking, false);
  assert.deepEqual(plist.NSPrivacyTrackingDomains, []);
});

test('declares a reason for UserDefaults', () => {
  assert.deepEqual(read().NSPrivacyAccessedAPITypes, [
    {
      NSPrivacyAccessedAPIType: 'NSPrivacyAccessedAPICategoryUserDefaults',
      NSPrivacyAccessedAPITypeReasons: ['CA92.1'],
    },
  ]);
});

test('lists what the app sends', () => {
  assert.deepEqual(
    read().NSPrivacyCollectedDataTypes.map((type) => type.NSPrivacyCollectedDataType.replace('NSPrivacyCollectedDataType', '')),
    ['Name', 'EmailAddress', 'UserID', 'EmailsOrTextMessages', 'PhotosorVideos', 'AudioData', 'OtherUserContent'],
  );
});

test('every collected data type is linked, for app functionality, never for tracking', () => {
  const types = read().NSPrivacyCollectedDataTypes;
  assert.ok(types.length > 0);
  for (const type of types) {
    assert.match(type.NSPrivacyCollectedDataType, /^NSPrivacyCollectedDataType[A-Za-z]+$/);
    assert.equal(type.NSPrivacyCollectedDataTypeLinked, true);
    assert.equal(type.NSPrivacyCollectedDataTypeTracking, false);
    assert.deepEqual(type.NSPrivacyCollectedDataTypePurposes, ['NSPrivacyCollectedDataTypePurposeAppFunctionality']);
  }
});
