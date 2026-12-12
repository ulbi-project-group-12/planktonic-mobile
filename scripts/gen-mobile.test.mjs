// Tests for the spec normalization in scripts/gen-mobile.mjs (UL-491). Run: `pnpm test:root`.
// The generators themselves run in the ios and android CI jobs (`pnpm check:mobile`).
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { normalizeSpec } from './gen-mobile.mjs';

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

  it('drops additionalProperties next to properties, unless it is false', () => {
    const out = /** @type {any} */ (
      normalizeSpec({
        open: { type: 'object', properties: { a: { type: 'string' } }, additionalProperties: true },
        closed: { type: 'object', properties: {}, additionalProperties: false },
        map: { type: 'object', additionalProperties: { type: 'string' } },
      })
    );
    assert.equal('additionalProperties' in out.open, false);
    assert.equal(out.closed.additionalProperties, false);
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
