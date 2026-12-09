// Tests for apps/ios/scripts/product-xcconfig.sh (UL-490). Run: `pnpm test:root`.
// The escaping is checked on the text; that Xcode reads it back literally was checked by building
// the app with such a name (PR #163).
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { after, describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

const script = join(dirname(fileURLToPath(import.meta.url)), 'product-xcconfig.sh');
// A directory with a space, as checkouts under "Mobile Documents" have.
const dir = mkdtempSync(join(tmpdir(), 'product xcconfig '));
after(() => rmSync(dir, { recursive: true, force: true }));

/**
 * @param {string} nameLiteral the name as written in product.ts, quotes included
 * @param {string} slug
 * @returns {string} the generated xcconfig
 */
function generateFrom(nameLiteral, slug) {
  const source = join(dir, 'product.ts');
  const out = join(dir, 'Config', 'Product.xcconfig');
  writeFileSync(
    source,
    `export const PRODUCT_DISPLAY_NAME = ${nameLiteral};\nexport const PRODUCT_SLUG = '${slug}';\n`,
  );
  execFileSync('sh', [script, source, out], { stdio: ['ignore', 'pipe', 'pipe'] });
  return readFileSync(out, 'utf8');
}

/** @param {string} name @param {string} slug */
const generate = (name, slug) => generateFrom(`'${name}'`, slug);

/** @param {string} xcconfig @param {string} key */
function value(xcconfig, key) {
  const line = xcconfig.split('\n').find((l) => l.startsWith(`${key} = `));
  return line?.slice(key.length + 3);
}

describe('product-xcconfig.sh', () => {
  it('writes a plain name and slug unchanged', () => {
    const out = generate('Acme Chat', 'acme-chat');
    assert.equal(value(out, 'APP_DISPLAY_NAME'), 'Acme Chat');
    assert.equal(value(out, 'APP_SLUG'), 'acme-chat');
  });

  it('breaks up every // so it never starts a comment', () => {
    const out = generate('Acme // Chat ///', 'acme');
    assert.equal(value(out, 'APP_DISPLAY_NAME'), 'Acme /$()/ Chat /$()/$()/');
    assert.equal(value(out, 'APP_DISPLAY_NAME')?.includes('//'), false);
  });

  it('rejects a dollar, which Xcode would expand as a build setting', () => {
    assert.throws(() => generate('Pay $(HOME)', 'acme'), /must not contain \$/);
  });

  it('leaves an unchanged file untouched', () => {
    generate('Acme', 'acme');
    const out = join(dir, 'Config', 'Product.xcconfig');
    const before = statSync(out).mtimeMs;
    generate('Acme', 'acme');
    assert.equal(statSync(out).mtimeMs, before);
  });

  it('rejects a name with surrounding spaces, which Xcode would trim', () => {
    assert.throws(() => generate(' Acme', 'acme'));
  });

  it('rejects a trailing backslash, which would continue the xcconfig line', () => {
    assert.throws(() => generateFrom(`'Acme\\\\'`, 'acme'), /must not end with a backslash/);
    assert.throws(() => generateFrom(`"Acme \\\\"`, 'acme'), /must not end with a backslash/);
  });

  it('reads a double-quoted name, as prettier writes one with an apostrophe', () => {
    const out = generateFrom(`"O'Brien Chat"`, 'acme');
    assert.equal(value(out, 'APP_DISPLAY_NAME'), "O'Brien Chat");
  });

  it('unescapes quotes and backslashes in either quote style', () => {
    assert.equal(value(generateFrom(`'O\\'Brien'`, 'acme'), 'APP_DISPLAY_NAME'), "O'Brien");
    assert.equal(value(generateFrom(`"Say \\"hi\\""`, 'acme'), 'APP_DISPLAY_NAME'), 'Say "hi"');
    assert.equal(value(generateFrom(`'A\\\\B'`, 'acme'), 'APP_DISPLAY_NAME'), 'A\\B');
  });

  it('rejects what is not one plain string literal instead of writing a wrong name', () => {
    for (const literal of [`'Acme\\nChat'`, `'Acme' + 'Chat'`, '`Acme`', `"Acme'`]) {
      assert.throws(() => generateFrom(literal, 'acme'), /cannot read/, literal);
    }
  });
});
