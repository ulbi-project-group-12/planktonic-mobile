// Copies what the apps build from out of a planktonic checkout (the sync-api workflow). Run from
// this repo's root, after `pnpm openapi:export` in the planktonic checkout:
//
//   node scripts/sync-api.mjs --from <planktonic checkout> --sha <its commit>
//
// - apps/api/dist/openapi.json -> openapi/openapi.json, the input of scripts/gen-mobile.mjs.
// - packages/contracts/fixtures/*.json -> the same path here: the response fixtures both clients'
//   tests decode. planktonic keeps them valid against its zod contracts
//   (packages/contracts/src/fixtures.test.ts there); a fixture deleted there is deleted here.
// - packages/config/product.ts -> the same path here: the product name and slug both apps read.
// - openapi/SOURCE: the planktonic commit the copies come from.
//
// Zero dependencies: `node:` built-ins only.
import { copyFileSync, existsSync, mkdirSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const root = fileURLToPath(new URL('../', import.meta.url));

export const FIXTURES = 'packages/contracts/fixtures';
export const PRODUCT = 'packages/config/product.ts';
export const SPEC_SOURCE = 'apps/api/dist/openapi.json';
export const SPEC = 'openapi/openapi.json';

/** A full 40-character commit id, lowercase. @param {string} sha */
export function isCommit(sha) {
  return /^[0-9a-f]{40}$/.test(sha);
}

/**
 * Copies the files. Throws when the checkout lacks one of them, so a half sync never lands.
 * @param {string} from planktonic checkout @param {string} to this repo @param {string} sha
 */
export function sync(from, to, sha) {
  if (!isCommit(sha)) throw new Error(`--sha must be a full commit id, got "${sha}"`);
  for (const path of [SPEC_SOURCE, FIXTURES, PRODUCT]) {
    if (!existsSync(join(from, path))) throw new Error(`${path} is missing in ${from}`);
  }
  mkdirSync(join(to, 'openapi'), { recursive: true });
  copyFileSync(join(from, SPEC_SOURCE), join(to, SPEC));
  writeFileSync(join(to, 'openapi/SOURCE'), `${sha}\n`);

  rmSync(join(to, FIXTURES), { recursive: true, force: true });
  mkdirSync(join(to, FIXTURES), { recursive: true });
  for (const name of readdirSync(join(from, FIXTURES))) {
    if (name.endsWith('.json')) copyFileSync(join(from, FIXTURES, name), join(to, FIXTURES, name));
  }

  mkdirSync(join(to, 'packages/config'), { recursive: true });
  copyFileSync(join(from, PRODUCT), join(to, PRODUCT));
}

function main() {
  const { values } = parseArgs({
    options: { from: { type: 'string' }, sha: { type: 'string' } },
  });
  if (!values.from || !values.sha) {
    console.error('sync-api: usage: node scripts/sync-api.mjs --from <checkout> --sha <commit>');
    process.exit(2);
  }
  sync(values.from, root, values.sha);
  console.log(`sync-api: copied ${SPEC}, ${FIXTURES} and ${PRODUCT} from ${values.sha}`);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) main();
