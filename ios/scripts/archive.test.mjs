import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, test } from 'node:test';
import { fileURLToPath } from 'node:url';

const script = fileURLToPath(new URL('archive.sh', import.meta.url));
const work = mkdtempSync(join(tmpdir(), 'archive-'));
const key = join(work, 'AuthKey.p8');
writeFileSync(key, '-----BEGIN PRIVATE KEY-----\nnot a real key\n-----END PRIVATE KEY-----\n');
after(() => rmSync(work, { recursive: true, force: true }));

const inputs = {
  APPLE_TEAM_ID: 'ABCDE12345',
  APP_DOMAIN: 'example.com',
  ASC_KEY_ID: 'KEY123',
  ASC_ISSUER_ID: '00000000-0000-0000-0000-000000000000',
  ASC_KEY_PATH: key,
};

// A dry run: the inputs are checked and the commands printed, nothing is built or uploaded.
const run = (args = ['1.2.3', '101'], env = {}) =>
  spawnSync('sh', [script, ...args], {
    encoding: 'utf8',
    env: { PATH: process.env.PATH, HOME: work, RUNNER_TEMP: work, ARCHIVE_DRY_RUN: '1', ...inputs, ...env },
  });

const refused = (result, message) => {
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, message);
  assert.doesNotMatch(result.stdout, /xcodebuild/);
};

test('passes version and build number to xcodebuild', () => {
  const result = run();
  assert.equal(result.status, 0, result.stderr);
  const [archive, upload] = result.stdout.split('\n').filter((line) => line.startsWith('+ xcodebuild'));
  assert.match(archive, / archive .* -configuration Release -destination generic\/platform=iOS /);
  assert.match(archive, / DEVELOPMENT_TEAM=ABCDE12345 CODE_SIGN_STYLE=Automatic /);
  assert.match(archive, / MARKETING_VERSION=1\.2\.3 CURRENT_PROJECT_VERSION=101 APP_DOMAIN=example\.com$/);
  assert.match(upload, / -exportArchive .* -allowProvisioningUpdates -authenticationKeyPath /);
});

test('prints the project path the real run would use', () => {
  const result = run(undefined, { IOS_PROJECT_DIR: '/elsewhere' });
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, / -project \/elsewhere\/App\.xcodeproj /);
  assert.match(run(undefined, { CI: '1' }).stdout, /\/ios\/App\.xcodeproj /);
});

test('checks the archived app before the upload', () => {
  const { stdout } = run();
  const order = [' archive ', 'check-ats.sh ', 'check-privacy.sh ', ' -exportArchive '].map((s) => stdout.indexOf(s));
  assert.ok(order.every((at, i) => at > (order[i - 1] ?? 0)), stdout);
  assert.match(stdout, /check-ats\.sh \S+\/App\.xcarchive\/Products\/Applications\/\S+\.app Release\n/);
});

// The whole script with a stand-in xcodebuild, whose "archive" is an app folder with a given fault.
// The checks need plutil, so this runs on a Mac only.
test('a fault in the archived app stops the upload', { skip: process.platform !== 'darwin' }, () => {
  const bin = join(work, 'bin');
  mkdirSync(bin);
  const app = join(work, 'App.xcarchive/Products/Applications/App.app');
  const fake = join(work, 'fake.app');
  writeFileSync(join(bin, 'xcodegen'), '#!/bin/sh\n');
  writeFileSync(
    join(bin, 'xcodebuild'),
    `#!/bin/sh\ncase $1 in\narchive) mkdir -p "${app}" && cp "${fake}"/* "${app}" ;;\n*) echo UPLOADED ;;\nesac\n`,
  );
  chmodSync(join(bin, 'xcodegen'), 0o755);
  chmodSync(join(bin, 'xcodebuild'), 0o755);
  const manifest = fileURLToPath(new URL('../App/PrivacyInfo.xcprivacy', import.meta.url));
  const info = (extra = '') =>
    `<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>${extra}</dict></plist>`;
  const upload = (plist, privacy) => {
    rmSync(fake, { recursive: true, force: true });
    rmSync(join(work, 'App.xcarchive'), { recursive: true, force: true });
    mkdirSync(fake);
    writeFileSync(join(fake, 'Info.plist'), plist);
    if (privacy !== null) writeFileSync(join(fake, 'PrivacyInfo.xcprivacy'), privacy);
    return run(undefined, { ARCHIVE_DRY_RUN: '', CI: '1', PATH: `${bin}:${process.env.PATH}` });
  };
  const good = readFileSync(manifest, 'utf8');

  const clean = upload(info(), good);
  assert.equal(clean.status, 0, clean.stderr);
  assert.match(clean.stdout, /UPLOADED/);

  for (const [plist, privacy, message] of [
    [info('<key>NSAppTransportSecurity</key><dict/>'), good, /ships NSAppTransportSecurity/],
    [info(), null, /not in the app's resources/],
    [info(), good.replace('CA92.1', '1C8F.1'), /differs from/],
  ]) {
    const result = upload(plist, privacy);
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, message);
    assert.doesNotMatch(result.stdout, /UPLOADED/);
  }
});

test('refuses a version that is not x.y.z', () => {
  for (const version of ['', '1.2', '1.2.3.4', '01.2.3', 'v1.2.3', '1.2.3-rc1', '1.2.3\n4']) {
    refused(run([version, '101']), /version must be x\.y\.z/);
  }
});

test('refuses a build number that is not a positive number', () => {
  for (const build of ['', '0', '1.2', '-1', 'x']) {
    refused(run(['1.2.3', build]), /build number/);
  }
});

test('refuses an empty team id', () => {
  refused(run(undefined, { APPLE_TEAM_ID: '' }), /missing: APPLE_TEAM_ID/);
});

test('names every missing input', () => {
  const empty = Object.fromEntries(Object.keys(inputs).map((name) => [name, '']));
  refused(run(undefined, empty), new RegExp(`missing: ${Object.keys(inputs).join(' ')} `));
});

test('refuses malformed inputs', () => {
  const wrong = {
    APPLE_TEAM_ID: 'abc',
    APP_DOMAIN: 'https://example.com',
    ASC_KEY_ID: 'a b',
    ASC_ISSUER_ID: 'me@example.com',
    ASC_KEY_PATH: 'AuthKey.p8',
  };
  for (const [name, value] of Object.entries(wrong)) {
    refused(run(undefined, { [name]: value }), new RegExp(`${name} must`));
  }
  refused(run(undefined, { ASC_KEY_PATH: join(work, 'absent.p8') }), /no API key file/);
});

test('refuses a key without its BEGIN line, and prints none of it', () => {
  const bare = join(work, 'bare.p8');
  writeFileSync(bare, 'c2VjcmV0LWtleS1ib2R5\n');
  const result = run(undefined, { ASC_KEY_PATH: bare });
  refused(result, /ASC_PRIVATE_KEY has no BEGIN PRIVATE KEY line/);
  assert.doesNotMatch(result.stdout + result.stderr, /c2VjcmV0/);
});

test('refuses a wrong number of arguments', () => {
  refused(run(['1.2.3']), /usage/);
});
