import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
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
    env: { PATH: process.env.PATH, RUNNER_TEMP: work, ARCHIVE_DRY_RUN: '1', ...inputs, ...env },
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
