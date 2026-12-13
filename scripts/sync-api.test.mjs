// Tests for scripts/sync-api.mjs. Run: `pnpm test`.
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { describe, it } from 'node:test';
import { FIXTURES, PRODUCT, SPEC, SPEC_SOURCE, isCommit, sync } from './sync-api.mjs';

const SHA = 'a'.repeat(40);

/** @param {Record<string, string>} files */
function tree(files) {
  const dir = mkdtempSync(join(tmpdir(), 'sync-api-'));
  for (const [path, body] of Object.entries(files)) {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    writeFileSync(join(dir, path), body);
  }
  return dir;
}

describe('isCommit', () => {
  it('accepts only a full lowercase commit id', () => {
    assert.equal(isCommit(SHA), true);
    assert.equal(isCommit('abc123'), false);
    assert.equal(isCommit('A'.repeat(40)), false);
    assert.equal(isCommit(`${SHA}\n`), false);
  });
});

describe('sync', () => {
  it('copies the spec, fixtures and product file, and records the commit', () => {
    const from = tree({
      [SPEC_SOURCE]: '{"openapi":"3.0.0"}',
      [`${FIXTURES}/auth-me.json`]: '{}',
      [`${FIXTURES}/README.md`]: 'not a fixture',
      [PRODUCT]: "export const PRODUCT_SLUG = 'x';\n",
    });
    const to = tree({ [`${FIXTURES}/stale.json`]: '{}' });
    sync(from, to, SHA);
    assert.equal(readFileSync(join(to, SPEC), 'utf8'), '{"openapi":"3.0.0"}');
    assert.equal(readFileSync(join(to, 'openapi/SOURCE'), 'utf8'), `${SHA}\n`);
    assert.equal(readFileSync(join(to, `${FIXTURES}/auth-me.json`), 'utf8'), '{}');
    assert.equal(existsSync(join(to, `${FIXTURES}/stale.json`)), false);
    assert.equal(existsSync(join(to, `${FIXTURES}/README.md`)), false);
    assert.equal(readFileSync(join(to, PRODUCT), 'utf8'), "export const PRODUCT_SLUG = 'x';\n");
  });

  it('refuses a checkout without the exported spec, before touching anything', () => {
    const from = tree({ [`${FIXTURES}/a.json`]: '{}', [PRODUCT]: '' });
    const to = tree({ [`${FIXTURES}/kept.json`]: '{}' });
    assert.throws(() => sync(from, to, SHA), /openapi\.json is missing/);
    assert.equal(existsSync(join(to, `${FIXTURES}/kept.json`)), true);
  });

  it('refuses a short commit id', () => {
    assert.throws(() => sync(tree({}), tree({}), 'abc'), /full commit id/);
  });
});
