#!/usr/bin/env node
// Uploads an Android App Bundle to a Google Play track (UL-521, docs/android-release.md).
//
//   PLAY_JSON_KEY='<service account JSON>' node apps/android/scripts/play-upload.mjs \
//     <packageName> <path/to/app-release.aab> [track] [status]
//
// No dependencies: a service account JWT (RS256) is exchanged for an access token, then the Play
// Developer API's edit flow runs: insert an edit, upload the bundle, put its version code on the
// track, commit. Neither the key nor the token is ever printed.
import { createSign } from 'node:crypto';
import { readFile } from 'node:fs/promises';

const API = 'https://androidpublisher.googleapis.com/androidpublisher/v3/applications';
const UPLOAD = 'https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications';
const SCOPE = 'https://www.googleapis.com/auth/androidpublisher';
const TRACKS = new Set(['internal', 'alpha', 'beta', 'production']);
// `draft` until the app has been published once on the track's testers; `completed` afterwards.
const STATUSES = new Set(['completed', 'draft']);

function fail(message) {
  // A workflow annotation is one line: Google's JSON error bodies span several.
  console.error(`::error::${String(message).replace(/\s+/g, ' ')}`);
  process.exit(1);
}

const [packageName, aabPath, track = 'internal', status = 'completed'] = process.argv.slice(2);
if (!packageName || !/^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$/.test(packageName)) {
  fail('Usage: play-upload.mjs <packageName> <aab> [track] [status]; the package name is invalid');
}
if (!aabPath?.endsWith('.aab')) fail('The second argument must be the .aab file');
if (!TRACKS.has(track)) fail(`Unknown track "${track}"`);
if (!STATUSES.has(status)) fail(`Unknown release status "${status}"`);

let key;
try {
  key = JSON.parse(process.env.PLAY_JSON_KEY ?? '');
} catch {
  fail('PLAY_JSON_KEY is not set or is not the service account JSON');
}
if (!key?.client_email || !key?.private_key)
  fail('PLAY_JSON_KEY has no client_email or private_key');
const tokenUri = key.token_uri ?? 'https://oauth2.googleapis.com/token';

const base64url = (value) => Buffer.from(value).toString('base64url');

async function accessToken() {
  const now = Math.floor(Date.now() / 1000);
  const header = base64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
  const claims = base64url(
    JSON.stringify({
      iss: key.client_email,
      scope: SCOPE,
      aud: tokenUri,
      iat: now,
      exp: now + 3600,
    }),
  );
  const signature = createSign('RSA-SHA256')
    .update(`${header}.${claims}`)
    .sign(key.private_key, 'base64url');
  const response = await fetch(tokenUri, {
    signal: AbortSignal.timeout(60_000),
    method: 'POST',
    headers: { 'content-type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion: `${header}.${claims}.${signature}`,
    }),
  });
  const body = await response.json().catch(() => null);
  if (!response.ok || !body?.access_token)
    fail(`Google refused the service account (HTTP ${response.status})`);
  return body.access_token;
}

const token = await accessToken();

/** One API call; Google's error bodies name the problem and hold no secret. */
async function call(step, url, init = {}) {
  const response = await fetch(url, {
    // The bundle upload is the slow one; nothing should take ten minutes.
    signal: AbortSignal.timeout(10 * 60_000),
    ...init,
    headers: { authorization: `Bearer ${token}`, ...init.headers },
  });
  const text = await response.text();
  if (!response.ok) {
    throw new Error(`${step} failed (HTTP ${response.status}): ${text.slice(0, 2000)}`);
  }
  return text ? JSON.parse(text) : {};
}

const app = `${API}/${encodeURIComponent(packageName)}`;
const json = { 'content-type': 'application/json' };
let edit;
try {
  edit = await call('Creating the edit', `${app}/edits`, {
    method: 'POST',
    headers: json,
    body: '{}',
  });
} catch (error) {
  // 403/404 here: the service account has no access to the app, or Play does not see it yet.
  fail(error.message);
}
try {
  const bundle = await call(
    'Uploading the bundle',
    `${UPLOAD}/${encodeURIComponent(packageName)}/edits/${edit.id}/bundles?uploadType=media`,
    {
      method: 'POST',
      headers: { 'content-type': 'application/octet-stream' },
      body: await readFile(aabPath),
    },
  );
  await call('Updating the track', `${app}/edits/${edit.id}/tracks/${track}`, {
    method: 'PUT',
    headers: json,
    body: JSON.stringify({
      track,
      releases: [{ status, versionCodes: [String(bundle.versionCode)] }],
    }),
  });
  await call('Committing the edit', `${app}/edits/${edit.id}:commit`, { method: 'POST' });
  console.log(
    `Version code ${bundle.versionCode} of ${packageName} is on the ${track} track (${status}).`,
  );
} catch (error) {
  // An open edit blocks nothing, but deleting it keeps the console tidy.
  await fetch(`${app}/edits/${edit.id}`, {
    method: 'DELETE',
    headers: { authorization: `Bearer ${token}` },
  }).catch(() => undefined);
  fail(error.message);
}
