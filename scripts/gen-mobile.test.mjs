// Tests for the spec normalization in scripts/gen-mobile.mjs (UL-491). Run: `npm test`.
// The generators themselves run in the ios and android CI jobs (`npm run check:mobile`).
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { dropEnumValuesLine, normalizeSpec } from './gen-mobile.mjs';

describe('normalizeSpec', () => {
  it('drops servers and keeps only the title and version of info', () => {
    const out = normalizeSpec({
      openapi: '3.0.0',
      info: { title: 'API', version: '1.0.0', description: '', contact: {} },
      servers: [{ url: 'https://example.invalid' }],
      paths: {},
    });
    assert.deepEqual(out, {
      info: { title: 'API', version: '1.0.0' },
      openapi: '3.0.0',
      paths: {},
    });
  });

  it('turns a numeric enum into a plain integer or number', () => {
    const out = /** @type {any} */ (
      normalizeSpec({
        a: { type: 'number', enum: [404] },
        b: { type: 'number', enum: [1.5] },
        c: { type: 'integer', enum: [1, 2] },
        d: { type: 'string', enum: ['x'] },
      })
    );
    assert.deepEqual(out.a, { type: 'integer' });
    assert.deepEqual(out.b, { type: 'number' });
    assert.deepEqual(out.c, { type: 'integer' });
    assert.deepEqual(out.d, { enum: ['x'], type: 'string' });
  });

  it('drops additionalProperties next to properties, so clients ignore unknown keys', () => {
    const out = /** @type {any} */ (
      normalizeSpec({
        open: { type: 'object', properties: { a: { type: 'string' } }, additionalProperties: true },
        closed: {
          type: 'object',
          properties: { a: { type: 'string' } },
          additionalProperties: false,
        },
        map: { type: 'object', additionalProperties: { type: 'string' } },
      })
    );
    assert.equal('additionalProperties' in out.open, false);
    assert.equal('additionalProperties' in out.closed, false);
    assert.deepEqual(out.map.additionalProperties, { type: 'string' });
  });

  it('gives a free-form map JsonValue values, and only then adds the JsonValue schema', () => {
    const input = {
      components: { schemas: { Other: { type: 'string' } } },
      a: { type: 'object', additionalProperties: {} },
      b: { type: 'object', additionalProperties: true },
      c: { type: 'object', additionalProperties: { type: 'string' } },
      d: { type: 'object', properties: {}, additionalProperties: {} },
    };
    const out = /** @type {any} */ (normalizeSpec(input));
    const ref = { $ref: '#/components/schemas/JsonValue' };
    assert.deepEqual(out.a.additionalProperties, ref);
    assert.deepEqual(out.b.additionalProperties, ref);
    assert.deepEqual(out.c.additionalProperties, { type: 'string' });
    assert.equal('additionalProperties' in out.d, false);
    assert.deepEqual(Object.keys(out.components.schemas), ['JsonValue', 'Other']);
    assert.equal(JSON.stringify(normalizeSpec(out)), JSON.stringify(out));
    assert.equal('components' in /** @type {any} */ (normalizeSpec({ paths: {} })), false);
  });

  it('sorts object keys, keeps array order, is idempotent and does not mutate its input', () => {
    const input = { z: 1, a: { y: [3, 1, 2], b: true } };
    const snapshot = structuredClone(input);
    const once = normalizeSpec(input);
    assert.deepEqual(Object.keys(/** @type {object} */ (once)), ['a', 'info', 'z']);
    assert.deepEqual(/** @type {any} */ (once).a.y, [3, 1, 2]);
    assert.equal(JSON.stringify(normalizeSpec(once)), JSON.stringify(once));
    assert.deepEqual(input, snapshot);
  });

  it('rejects a document that is not an object', () => {
    assert.throws(() => normalizeSpec([]), /JSON object/);
  });
});

describe('dropEnumValuesLine', () => {
  const generated = [
    '/**',
    ' * Stable machine code of an error.',
    ' *',
    ' * Values: A_PERIOD_B,C_PERIOD_D',
    ' */',
    '@Serializable',
    'enum class ErrorCode(val value: kotlin.String) {',
  ].join('\n');

  it('drops the Values line and the empty line before it', () => {
    assert.equal(
      dropEnumValuesLine(generated),
      [
        '/**',
        ' * Stable machine code of an error.',
        ' */',
        '@Serializable',
        'enum class ErrorCode(val value: kotlin.String) {',
      ].join('\n'),
    );
  });

  it('drops a Values line that has no description above it', () => {
    assert.equal(dropEnumValuesLine('/**\n * Values: X,Y\n */'), '/**\n */');
  });

  it('is idempotent and leaves other files alone', () => {
    const once = dropEnumValuesLine(generated);
    assert.equal(dropEnumValuesLine(once), once);
    const plain = '/**\n * A model.\n */\ndata class A(val b: Int)';
    assert.equal(dropEnumValuesLine(plain), plain);
  });
});
