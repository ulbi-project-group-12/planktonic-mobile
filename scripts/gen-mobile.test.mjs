// Tests for the spec normalization in scripts/gen-mobile.mjs (UL-491). Run: `npm test`.
// The generators themselves run in the ios and android CI jobs (`npm run check:mobile`).
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, relative } from 'node:path';
import { describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  addSwiftUnknownVariant,
  addUnknownVariant,
  checkBooleanTag,
  checkBooleanTagsPatched,
  checkNoAny,
  checkSwiftBooleanTags,
  checkSwiftBooleanTagsPatched,
  checkSwiftUnionsPatched,
  checkUnionsPatched,
  dropEmptyAnswers,
  dropEnumValuesLine,
  flattenListParameters,
  markBooleanTags,
  normalizeSpec,
  nullableRequestFields,
  patchKotlinNullable,
  patchSwiftNullable,
  reportStale,
  schemaNodes,
  typeAnyValues,
} from './gen-mobile.mjs';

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

  describe('string enums (UL-778)', () => {
    const language = { type: 'string', enum: ['en', 'ru'], nullable: true };
    const json = (/** @type {any} */ schema) => ({ content: { 'application/json': { schema } } });
    const ref = (/** @type {string} */ name) => ({ $ref: `#/components/schemas/${name}` });
    const spec = {
      paths: {
        '/a': {
          parameters: [{ name: 'sort', schema: { type: 'string', enum: ['new', 'old'] } }],
          post: {
            parameters: [{ name: 'kind', schema: { type: 'string', enum: ['x', 'y'] } }],
            requestBody: json({ type: 'object', properties: { locale: language, in: ref('In') } }),
            responses: {
              200: json({
                type: 'object',
                properties: {
                  locale: language,
                  provider: { type: 'string', enum: ['github'] },
                  // A property that is called like a keyword.
                  enum: { type: 'string', enum: ['p', 'q'] },
                  tags: { type: 'array', items: { type: 'string', enum: ['t', 'u'] } },
                  code: { ...ref('Code'), description: 'Why.' },
                  shared: ref('Shared'),
                  source: ref('Source'),
                },
              }),
            },
          },
        },
      },
      components: {
        schemas: {
          Code: { type: 'string', enum: ['a.b', 'c.d'] },
          In: { type: 'object', properties: { mode: { type: 'string', enum: ['m', 'n'] } } },
          Shared: { type: 'object', properties: { code: ref('Code') } },
          Gone: {
            type: 'object',
            properties: {
              state: { type: 'string', enum: ['GONE'] },
              kind: { type: 'string', enum: ['k', 'l'] },
            },
          },
          Source: {
            oneOf: [
              ref('Gone'),
              {
                type: 'object',
                properties: {
                  state: { type: 'string', enum: ['HERE'] },
                  kind: { type: 'string', enum: ['k', 'l'] },
                  inner: {
                    type: 'object',
                    properties: { only: { type: 'string', enum: ['one'] } },
                  },
                },
              },
            ],
          },
        },
      },
    };
    const out = /** @type {any} */ (normalizeSpec(spec));
    const post = out.paths['/a'].post;
    const answer = post.responses[200].content['application/json'].schema.properties;
    const schemas = out.components.schemas;

    it('become plain strings in responses', () => {
      assert.deepEqual(answer.locale, { nullable: true, type: 'string' });
      assert.deepEqual(answer.provider, { type: 'string' });
      assert.deepEqual(answer.enum, { type: 'string' });
      assert.deepEqual(answer.tags.items, { type: 'string' });
    });

    it('stay in requests and parameters', () => {
      const body = post.requestBody.content['application/json'].schema.properties;
      assert.deepEqual(body.locale.enum, ['en', 'ru']);
      assert.deepEqual(post.parameters[0].schema.enum, ['x', 'y']);
      assert.deepEqual(out.paths['/a'].parameters[0].schema.enum, ['new', 'old']);
      assert.deepEqual(schemas.In.properties.mode.enum, ['m', 'n']);
    });

    it('stay as a component, while a response that refers to it gets a string', () => {
      assert.deepEqual(schemas.Code.enum, ['a.b', 'c.d']);
      assert.deepEqual(answer.code, { description: 'Why.', type: 'string' });
      assert.deepEqual(schemas.Shared.properties.code, { type: 'string' });
      assert.deepEqual(answer.shared, ref('Shared'));
    });

    it('stay where one value tells the variants of a union apart', () => {
      const [gone, here] = [schemas.Gone, schemas.Source.oneOf[1]];
      assert.deepEqual(gone.properties.state.enum, ['GONE']);
      assert.deepEqual(here.properties.state.enum, ['HERE']);
      assert.deepEqual(gone.properties.kind, { type: 'string' });
      assert.deepEqual(here.properties.kind, { type: 'string' });
      assert.deepEqual(here.properties.inner.properties.only, { type: 'string' });
    });

    it('are opened once: a second run changes nothing', () => {
      assert.equal(JSON.stringify(normalizeSpec(out)), JSON.stringify(out));
    });

    it('of several values stay where only they tell two variants apart', () => {
      const limit = (/** @type {string[]} */ code, /** @type {string[]} */ required = ['code']) => ({
        type: 'object',
        properties: { code: { type: 'string', enum: code }, scope: { type: 'string', enum: ['u', 'w'] } },
        required: [...required, 'scope'],
      });
      const answers = (/** @type {any[]} */ ...anyOf) =>
        /** @type {any} */ (
          normalizeSpec({ paths: { '/a': { get: { responses: { 429: json({ anyOf }) } } } } })
        ).paths['/a'].get.responses[429].content['application/json'].schema.anyOf;
      const codes = (/** @type {any[]} */ variants) => variants.map((v) => v.properties.code.enum);

      const [tokens, requests] = [['t.own', 't.all'], ['r.own', 'r.all']];
      const two = answers(limit(tokens), limit(requests));
      assert.deepEqual(codes(two), [tokens, requests]);
      // The same values in both tell nothing apart.
      assert.deepEqual(two[0].properties.scope, { type: 'string' });
      // A single value in the earlier variant already does.
      assert.deepEqual(codes(answers(limit(['r']), limit(tokens))), [['r'], undefined]);
      // Neither do shared codes, and required fields of their own already do.
      assert.deepEqual(codes(answers(limit(tokens), limit(['t.all', 'r.all']))), [undefined, undefined]);
      assert.deepEqual(
        codes(answers(limit(tokens, ['code', 'resetAt']), limit(requests, ['code', 'retryAfterMs']))),
        [undefined, undefined],
      );
    });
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

describe('unions', () => {
  /** @param {any} spec @returns {{ at: string, variants: any[] }[]} unions of objects */
  const unions = (spec) => {
    const resolve = (/** @type {any} */ schema) =>
      schema.$ref ? spec.components.schemas[schema.$ref.split('/').at(-1)] : schema;
    /** @type {{ at: string, variants: any[] }[]} */
    const found = [];
    const walk = (/** @type {any} */ node, /** @type {string} */ at) => {
      if (node === null || typeof node !== 'object') return;
      const variants = (node.oneOf ?? node.anyOf)?.map?.(resolve);
      if (variants?.every((/** @type {any} */ v) => v.properties)) found.push({ at, variants });
      for (const [key, value] of Object.entries(node)) walk(value, `${at}/${key}`);
    };
    walk(spec, '');
    return found;
  };

  /**
   * `earlier` reads every object of `later`, so a client that tries them in order loses it. Only a
   * string enum tells them apart, or a required one-value boolean, which both clients check
   * (markBooleanTags).
   */
  const hides = (/** @type {any} */ earlier, /** @type {any} */ later) =>
    (earlier.required ?? []).every((/** @type {string} */ key) => later.required?.includes(key)) &&
    !Object.entries(earlier.properties).some(([key, property]) => {
      const other = later.properties[key];
      if (property.type === 'boolean') {
        return (
          property.enum?.length === 1 &&
          !property.nullable &&
          earlier.required?.includes(key) &&
          other?.enum?.length === 1 &&
          other.enum[0] !== property.enum[0]
        );
      }
      return (
        property.type === 'string' &&
        property.enum &&
        !other?.enum?.some((/** @type {any} */ v) => property.enum.includes(v))
      );
    });

  it('in the pinned document list no variant that hides a later one (UL-782)', () => {
    const path = new URL('../openapi/openapi.json', import.meta.url);
    const found = unions(normalizeSpec(JSON.parse(readFileSync(path, 'utf8'))));
    assert.ok(found.length > 0);
    for (const { at, variants } of found) {
      variants.forEach((later, j) => {
        for (const earlier of variants.slice(0, j)) assert.ok(!hides(earlier, later), at);
      });
    }
  });

  it('a variant hides a later one that only adds keys', () => {
    const closed = { properties: { readable: {} }, required: ['readable'] };
    const open = { properties: { readable: {}, rootId: {} }, required: ['readable', 'rootId'] };
    assert.equal(hides(closed, open), true);
    assert.equal(hides(open, closed), false);
  });

  it("the order of a task thread's variants does not matter: a boolean tells them apart (UL-826)", () => {
    const path = new URL('../openapi/openapi.json', import.meta.url);
    const threads = unions(normalizeSpec(JSON.parse(readFileSync(path, 'utf8')))).filter(
      ({ variants }) => variants.some((variant) => variant.properties.readable),
    );
    assert.ok(threads.length > 0);
    for (const { variants } of threads) {
      assert.equal(hides(variants[0], variants[1]), false);
      assert.equal(hides(variants[1], variants[0]), false);
    }
  });
});

describe('flattenListParameters', () => {
  const id = { type: 'string', format: 'uuid' };
  const list = { type: 'array', items: id };

  it('turns a query parameter of one value or a list into the list', () => {
    const spec = { parameters: [{ in: 'query', name: 'ids', schema: { anyOf: [id, list] } }] };
    const out = flattenListParameters(spec);
    assert.deepEqual(out, { parameters: [{ in: 'query', name: 'ids', schema: list }] });
    assert.deepEqual(flattenListParameters(out), out);
  });

  it('refuses any other union in a query parameter, also in a list, a component or an allOf', () => {
    const union = { oneOf: [{ type: 'integer' }, list] };
    const components = { schemas: { Union: union } };
    for (const schema of [
      union,
      { type: 'array', items: union },
      { $ref: '#/components/schemas/Union' },
      { allOf: [{ description: 'No union.' }, union] },
      { type: 'array', items: { allOf: [{ $ref: '#/components/schemas/Union' }] } },
    ]) {
      assert.throws(
        () => flattenListParameters({ components, parameters: [{ in: 'query', name: 'a', schema }] }),
        /query parameter a: .* union/,
      );
    }
  });

  it('leaves plain parameters and the unions of bodies alone', () => {
    const spec = {
      parameters: [
        { in: 'query', name: 'b', schema: id },
        { in: 'query', name: 'c', schema: { allOf: [id] } },
      ],
      body: { schema: { anyOf: [id, list] } },
    };
    assert.deepEqual(flattenListParameters(spec), spec);
  });
});

describe('dropEmptyAnswers (UL-815)', () => {
  const json = (/** @type {any} */ schema) => ({ content: { 'application/json': { schema } } });
  const spec = (/** @type {any} */ responses, /** @type {any} */ requestBody = undefined) => ({
    paths: { '/a': { post: { requestBody, responses } } },
  });
  const empty = { type: 'object', properties: {} };

  it('drops the content of a successful answer without fields, and nothing else of it', () => {
    const out = dropEmptyAnswers(
      spec({ 200: { description: 'Signed out', ...json(empty) }, 201: json({ type: 'object' }) }),
    );
    assert.deepEqual(out, spec({ 200: { description: 'Signed out' }, 201: {} }));
    assert.deepEqual(dropEmptyAnswers(out), out);
  });

  it('drops it as the API exports it, once normalized', () => {
    const exported = spec({ 200: json({ ...empty, additionalProperties: {} }) });
    const out = dropEmptyAnswers(normalizeSpec(exported));
    assert.deepEqual(out.paths['/a'].post.responses[200], {});
  });

  it('leaves fields, maps, any JSON, lists, errors and requests alone', () => {
    const input = spec(
      {
        200: json({ type: 'object', properties: { a: { type: 'string' } } }),
        201: json({ type: 'object', additionalProperties: { type: 'string' } }),
        202: json({}),
        203: json({ type: 'array', items: empty }),
        204: { description: 'Nothing' },
        400: json(empty),
      },
      json(empty),
    );
    const snapshot = structuredClone(input);
    assert.deepEqual(dropEmptyAnswers(input), snapshot);
    assert.deepEqual(input, snapshot);
  });

  it('leaves an object alone that gets its fields another way', () => {
    const other = { $ref: '#/components/schemas/Other' };
    for (const fields of [
      other,
      { allOf: [other] },
      { anyOf: [other] },
      { oneOf: [other] },
      { required: ['id'] },
    ]) {
      for (const schema of [
        { type: 'object', ...fields },
        { ...empty, ...fields },
      ]) {
        const input = spec({ 200: json(schema) });
        assert.deepEqual(dropEmptyAnswers(input), input);
      }
    }
  });
});

describe('checkNoAny (UL-815)', () => {
  it('fails for a method that returns or takes Any, also inside another type', () => {
    for (const method of [
      'suspend fun a(@Path("id") id: kotlin.String): kotlin.Any',
      'suspend fun a(@Body body: kotlin.Any): Answer',
      'suspend fun a(): kotlin.collections.List<kotlin.Any>',
    ]) {
      assert.throws(() => checkNoAny('LogoutApi.kt', `    ${method}\n`), /LogoutApi\.kt: a .*Any/);
    }
  });

  it('accepts other methods and the word in a comment', () => {
    checkNoAny('A.kt', '     * Not kotlin.Any\n    suspend fun a(@Body body: Anyone): Answer\n');
    checkNoAny('A.kt', '     * val a: kotlin.Any\n    // val b: kotlin.Any\n');
  });

  it('fails for a model property of Any, also nullable or inside another type (UL-1018)', () => {
    for (const property of [
      '    val after: kotlin.Any?,',
      '    val `value`: kotlin.Any?,',
      '    @Contextual val after: kotlin.Any,',
      '    val after: kotlin.collections.Map<kotlin.String, kotlin.Any>? = null,',
      '    value class Wrapper(val value: kotlin.Any) : Union',
    ]) {
      assert.throws(
        () => checkNoAny('Entry.kt', `data class Entry (\n${property}\n)\n`),
        /Entry\.kt: the property (after|value) is kotlin\.Any/,
      );
    }
  });

  it('accepts the helpers of an enum, which take Any (UL-1018)', () => {
    checkNoAny(
      'ErrorCode.kt',
      '        fun encode(data: kotlin.Any?): kotlin.String? = if (data is ErrorCode) "$data" else null\n' +
        '        fun decode(data: kotlin.Any?): ErrorCode? = data?.let {\n' +
        '          val normalizedData = "$it".lowercase()\n',
    );
  });
});

describe('typeAnyValues (UL-1018)', () => {
  const any = { $ref: '#/components/schemas/JsonValue' };
  const anyMap = { type: 'object', additionalProperties: any };
  const of = (/** @type {any} */ schema) => ({ components: { schemas: { Model: schema } } });

  it('types an untyped property, list item and map value as JsonValue', () => {
    const input = of({
      type: 'object',
      properties: {
        untyped: {},
        described: { description: 'Masked' },
        list: { type: 'array', items: {} },
        map: { type: 'object', additionalProperties: { description: 'x' } },
        // Names that are also keywords of a schema.
        type: {},
        items: {},
      },
    });
    const snapshot = structuredClone(input);
    const out = typeAnyValues(input);
    assert.deepEqual(out.components.schemas.Model.properties, {
      untyped: any,
      described: any,
      list: { type: 'array', items: any },
      map: anyMap,
      type: any,
      items: any,
    });
    assert.deepEqual(out.components.schemas.JsonValue, { description: 'Any JSON value.' });
    assert.deepEqual(input, snapshot);
    assert.deepEqual(typeAnyValues(out), out);
  });

  it('makes an object without declared fields a map of JsonValue', () => {
    const out = typeAnyValues(
      of({
        type: 'object',
        required: ['details'],
        properties: {
          details: { type: 'object', properties: {} },
          bare: { type: 'object' },
          list: { type: 'array', items: { type: 'object', properties: {} } },
        },
      }),
    );
    assert.deepEqual(out.components.schemas.Model, {
      type: 'object',
      required: ['details'],
      properties: { details: anyMap, bare: anyMap, list: { type: 'array', items: anyMap } },
    });
  });

  it('keeps nullable, so a request with it is not lost unnoticed', () => {
    const out = typeAnyValues(of({ type: 'object', properties: { a: { nullable: true } } }));
    assert.deepEqual(out.components.schemas.Model.properties.a, { ...any, nullable: true });
  });

  it('leaves typed, composed and enum schemas and bodies themselves alone', () => {
    const other = { $ref: '#/components/schemas/Other' };
    const input = {
      paths: {
        '/a': {
          post: {
            requestBody: { content: { 'application/json': { schema: {} } } },
            responses: { 200: { content: { 'application/json': { schema: {} } } } },
          },
        },
      },
      ...of({
        type: 'object',
        properties: {
          string: { type: 'string' },
          ref: other,
          allOf: { allOf: [other] },
          composed: { type: 'object', allOf: [other] },
          oneOf: { oneOf: [other] },
          anyOf: { anyOf: [other] },
          enum: { enum: ['a'] },
          map: { type: 'object', additionalProperties: { type: 'string' } },
          fields: { type: 'object', properties: { a: { type: 'string' } } },
        },
      }),
    };
    assert.deepEqual(typeAnyValues(input), input);
  });

  it('leaves no value of the pinned document without a type', () => {
    const pinned = JSON.parse(
      readFileSync(new URL('../openapi/openapi.json', import.meta.url), 'utf8'),
    );
    const out = typeAnyValues(dropEmptyAnswers(flattenListParameters(normalizeSpec(pinned))));
    const shapes = ['$ref', 'allOf', 'anyOf', 'enum', 'items', 'not', 'oneOf', 'properties', 'type'];
    const left = [...schemaNodes(out)]
      .flatMap((node) => [
        ...Object.values(node.properties ?? {}),
        node.items,
        node.additionalProperties,
      ])
      .filter(
        (value) =>
          typeof value === 'object' &&
          (!shapes.some((keyword) => keyword in value) ||
            (value.type === 'object' &&
              !value.additionalProperties &&
              Object.keys(value.properties ?? {}).length === 0 &&
              !['$ref', 'allOf', 'anyOf', 'oneOf', 'required'].some((key) => key in value))),
      );
    assert.deepEqual(left, []);
  });
});

describe('addUnknownVariant', () => {
  const generated = [
    'sealed interface Scope {',
    '    @JvmInline',
    '    value class ScopeOneOfValue(val value: ScopeOneOf) : Scope',
    '',
    '}',
    '',
    'object ScopeSerializer : KSerializer<Scope> {',
    '        when (value) {',
    '            is Scope.ScopeOneOfValue -> jsonEncoder.encodeSerializableValue(ScopeOneOf.serializer(), value.value)',
    '        }',
    '        throw SerializationException("Cannot deserialize Scope. Tried: ${errorMessages.joinToString(", ")}")',
    '}',
  ].join('\n');

  it('declares, writes and reads the unknown variant, after the known ones', () => {
    const lines = addUnknownVariant(generated).split('\n');
    const at = (/** @type {string} */ text) => lines.findIndex((line) => line.includes(text));
    assert.ok(
      at('value class Unknown(val value: kotlinx.serialization.json.JsonObject) : Scope') > 0,
    );
    assert.equal(at('is Scope.Unknown -> jsonEncoder.encodeJsonElement'), at('when (value)') + 1);
    assert.equal(at('return Scope.Unknown(jsonElement)'), at('throw Serialization') - 1);
  });

  it('is idempotent and leaves other files alone', () => {
    const once = addUnknownVariant(generated);
    assert.equal(addUnknownVariant(once), once);
    const plain = 'data class A(val b: Int)';
    assert.equal(addUnknownVariant(plain), plain);
  });

  it('fails when the generator changed the shape of a union', () => {
    assert.throws(
      () => addUnknownVariant(generated.replace('Cannot deserialize', 'No match for')),
      /unexpected shape/,
    );
  });
});

describe('checkUnionsPatched', () => {
  const union = { oneOf: [{ type: 'object' }, { type: 'string' }] };
  const spec = {
    components: {
      schemas: {
        Scope: union,
        Same: { properties: { scope: { nullable: true, ...union } } },
        ErrorParams: { additionalProperties: { anyOf: [{ type: 'string' }, { type: 'number' }] } },
      },
    },
  };

  const patched =
    '    value class Unknown(val value: kotlinx.serialization.json.JsonObject) : Scope';

  it('accepts one patched file per different union', () => {
    checkUnionsPatched(spec, [patched, 'class A']);
  });

  it('fails when the declaration of a union changed, so it was not patched', () => {
    const source = addUnknownVariant('sealed class Scope {\n}');
    assert.throws(() => checkUnionsPatched(spec, [source]), /1 different unions, but only 0/);
  });
});

describe('boolean tags of a union (UL-799)', () => {
  const tag = (/** @type {boolean} */ value) => ({ type: 'boolean', enum: [value] });
  const hidden = { type: 'object', properties: { readable: tag(false) }, required: ['readable'] };
  const Open = {
    type: 'object',
    properties: { readable: { ...tag(true), description: 'Access.' }, id: { type: 'string' } },
    required: ['readable', 'id'],
  };
  const spec = {
    components: {
      schemas: { Open, Thread: { oneOf: [{ $ref: '#/components/schemas/Open' }, hidden] } },
    },
  };
  const generated = [
    '/**',
    ' * @param readable Always false in this variant.',
    ' */',
    'data class ThreadOneOf1 (',
    '    val readable: kotlin.Boolean',
    '',
    ') {',
    '',
    '}',
  ].join('\n');

  it('are named in the description of a variant, inline or a component', () => {
    const snapshot = structuredClone(spec);
    const out = markBooleanTags(spec);
    const { Open: open, Thread: thread } = out.components.schemas;
    assert.equal(open.properties.readable.description, 'Access. Always true in this variant.');
    assert.equal(thread.oneOf[1].properties.readable.description, 'Always false in this variant.');
    assert.deepEqual(markBooleanTags(out), out);
    assert.deepEqual(spec, snapshot);
  });

  it('are left alone outside a union, and when they can be absent or null', () => {
    const properties = { readable: tag(true) };
    const nullable = { readable: { ...tag(true), nullable: true } };
    for (const schema of [
      hidden,
      { oneOf: [{ properties }] },
      { oneOf: [{ properties: nullable, required: ['readable'] }] },
    ]) {
      const input = { components: { schemas: { A: schema } } };
      assert.deepEqual(markBooleanTags(input), input);
    }
  });

  it('are checked by the generated class', () => {
    const once = checkBooleanTag(generated);
    assert.ok(
      once.includes(
        ') {\n    init {\n        require(readable == false) { "readable must be false in this variant" }\n    }\n',
      ),
    );
    assert.equal(checkBooleanTag(once), once);
    const longer = generated.replace('Always false', 'Access. Always true');
    assert.ok(checkBooleanTag(longer).includes('require(readable == true)'));
    const plain = generated.replace(' Always false in this variant.', '');
    assert.equal(checkBooleanTag(plain), plain);
  });

  it('fail the run when the generated class changed, so it does not check them', () => {
    assert.throws(() => checkBooleanTag(generated.replace(') {', ')')), /unexpected shape/);
    const checked = checkBooleanTag(generated);
    checkBooleanTagsPatched(spec, [checked, checked]);
    assert.throws(
      () => checkBooleanTagsPatched(spec, [checked, generated]),
      /2 different variants .* only 1/,
    );
  });
});

describe('a boolean tag the clients could not check (UL-826, UL-832)', () => {
  const tag = (/** @type {boolean} */ value) => ({ type: 'boolean', enum: [value] });
  const variant = (/** @type {any} */ readable, /** @type {any} */ more = {}) => ({
    type: 'object',
    properties: { readable, ...more },
    required: ['readable', ...Object.keys(more)],
  });
  const id = { id: { type: 'string' } };
  const yes = { $ref: '#/components/schemas/Yes' };
  const mark = (/** @type {any[]} */ ...oneOf) =>
    markBooleanTags(
      normalizeSpec({ components: { schemas: { Yes: tag(true), Thread: { oneOf } } } }),
    );
  const refused = /#\/components\/schemas\/Thread: the clients cannot check the boolean readable /;

  it('fails the run in a variant wrapped in allOf', () => {
    assert.throws(() => mark({ allOf: [variant(tag(true), id)] }, variant(tag(false))), refused);
    // `required` may stand beside the allOf.
    const { required, ...open } = variant(tag(true), id);
    assert.throws(() => mark({ allOf: [open], required }, variant(tag(false))), refused);
  });

  it('fails the run as a $ref to a boolean component', () => {
    assert.throws(() => mark(variant(yes, id), variant(tag(false))), refused);
    assert.throws(() => mark(variant({ allOf: [yes] }, id), variant(tag(false))), refused);
  });

  it('fails the run, and ends, in a component that refers to itself', () => {
    const $ref = '#/components/schemas/Loop';
    const Loop = { allOf: [{ $ref }, variant(tag(true), id)] };
    const Thread = { oneOf: [{ $ref }, variant(tag(false))] };
    assert.throws(() => markBooleanTags({ components: { schemas: { Loop, Thread } } }), refused);
  });

  it('fails the run when another part of an allOf declares the field again', () => {
    const plain = { type: 'object', properties: { readable: { type: 'boolean' } } };
    const either = {
      type: 'object',
      properties: { readable: { type: 'boolean', enum: [true, false] } },
    };
    for (const again of [plain, either]) {
      assert.throws(
        () => mark({ allOf: [variant(tag(true)), again] }, variant(tag(false))),
        refused,
      );
      assert.throws(
        () => mark({ allOf: [again, variant(tag(true))] }, variant(tag(false))),
        refused,
      );
    }
    // The variant's own field hides nothing either.
    const { required } = variant(tag(true));
    const own = { ...plain, required, allOf: [variant(tag(true))] };
    assert.throws(() => mark(own, variant(tag(false))), refused);
  });

  it('fails the run when the other variant does not declare it', () => {
    const other = { type: 'object', properties: id };
    assert.throws(() => mark({ allOf: [variant(tag(true))] }, other), refused);
    assert.throws(() => mark(other, variant(yes)), refused);
  });

  it('fails the run when the variants differ only in their required fields', () => {
    const reason = { reason: { type: 'string' } };
    assert.throws(() => mark(variant(yes, id), variant(tag(false), reason)), refused);
    assert.throws(
      () => mark(variant(yes, id), { type: 'object', properties: reason, required: ['reason'] }),
      refused,
    );
  });

  it('fails the run in a union nested in a variant', () => {
    const more = { more: { type: 'string' } };
    for (const nested of [
      { oneOf: [variant(tag(true), id), variant(tag(true), more)] },
      { anyOf: [variant(tag(true), id), { type: 'object', properties: more }] },
      { allOf: [{ oneOf: [variant(tag(true), id), variant(tag(true), more)] }] },
    ]) {
      assert.throws(() => mark(nested, variant(tag(false))), refused);
      assert.throws(() => mark(variant(tag(false)), nested), refused);
    }
    // One of its variants has the same value as the plain one, the other has not.
    const both = { oneOf: [variant(tag(true), id), variant(tag(false), more)] };
    assert.throws(() => mark(both, variant(tag(true))), refused);
  });

  it('fails the run when it can be null', () => {
    for (const values of [[true], [true, null]]) {
      const nullable = { type: 'boolean', enum: values, nullable: true };
      assert.throws(() => mark(variant(nullable, id), variant(tag(false))), refused);
    }
  });

  it('fails the run when a string field does not tell the variants apart', () => {
    const kind = (/** @type {string[]} */ ...values) => ({
      kind: { type: 'string', enum: values },
    });
    const shared = [variant(yes, kind('a', 'b')), variant(tag(false), kind('b'))];
    // Not normalized: that would open the enum of two values.
    const schemas = { Yes: tag(true), Thread: { oneOf: shared } };
    assert.throws(() => markBooleanTags({ components: { schemas } }), refused);
    // Required, but one of the variants does not say what it is.
    const undeclared = (/** @type {any} */ readable) => ({
      ...variant(readable),
      required: ['readable', 'kind'],
    });
    assert.throws(() => mark(undeclared(yes), variant(tag(false), kind('b'))), refused);
    assert.throws(() => mark(variant(yes, kind('a')), undeclared(tag(false))), refused);
  });

  it('fails the run when both variants are wrapped in allOf, which has no type', () => {
    const wrapped = (/** @type {boolean} */ value) => ({ allOf: [variant(tag(value), id)] });
    assert.throws(() => mark(wrapped(true), wrapped(false)), refused);
  });

  it('fails the run beside a nested union, which reads any object as unknown', () => {
    const kind = (/** @type {string} */ value) => ({ kind: { type: 'string', enum: [value] } });
    const primitives = { oneOf: [{ type: 'string' }, { type: 'integer' }] };
    const schemas = { Yes: tag(true), Primitives: primitives };
    for (const nested of [
      primitives,
      { anyOf: primitives.oneOf },
      { type: 'string', ...primitives },
      { type: 'string', nullable: true, allOf: [primitives] },
      { $ref: '#/components/schemas/Primitives' },
      { oneOf: [variant(tag(true)), variant(tag(true), id)] },
    ]) {
      const Thread = { oneOf: [nested, variant(yes, id)] };
      const spec = normalizeSpec({ components: { schemas: { ...schemas, Thread } } });
      assert.throws(() => markBooleanTags(spec), refused);
    }
    // The string enum is checked inside the nested union, which then reads the object as unknown.
    const inner = { oneOf: [variant(yes, kind('A'))] };
    assert.throws(() => mark(inner, variant(tag(false), kind('B'))), refused);
  });

  it('fails the run in a field that is a union itself', () => {
    const field = { oneOf: [tag(true), { type: 'string' }] };
    assert.throws(() => mark(variant(field, id), variant(tag(false))), refused);
    assert.throws(() => mark(variant(yes, id), variant(field)), refused);
    const either = { oneOf: [tag(true), tag(false)] };
    assert.throws(() => mark(variant(either, id), variant(tag(false))), /or as a plain boolean/);
  });

  it('is found among many unions without trying their combinations', () => {
    const unions = Array.from({ length: 40 }, (_, i) => ({
      oneOf: ['a', 'b'].map((name) => ({ properties: { [`${name}${i}`]: { type: 'string' } } })),
    }));
    const wide = { allOf: [variant(yes, id), ...unions] };
    assert.throws(() => mark(wide, variant(tag(false))), refused);
    mark(wide, variant(tag(true)));
    // A component that is reached by many paths is read once.
    /** @type {Record<string, any>} */
    const schemas = { S40: variant(tag(true), id), Thread: { oneOf: [] } };
    for (let i = 0; i < 40; i += 1) {
      const next = { $ref: `#/components/schemas/S${i + 1}` };
      schemas[`S${i}`] = { allOf: [next, { ...next }] };
    }
    schemas.Thread.oneOf = [{ $ref: '#/components/schemas/S0' }, variant(tag(false))];
    assert.throws(() => markBooleanTags({ components: { schemas } }), refused);
  });

  it('is accepted when no check is needed', () => {
    const kind = (/** @type {string} */ value) => ({ kind: { type: 'string', enum: [value] } });
    mark(variant(yes, kind('A')), variant(tag(false), kind('B')));
    mark({ allOf: [variant(yes, id)] }, variant(tag(true)));
    mark({ oneOf: [variant(yes, id), variant(tag(true))] }, variant(tag(true)));
    mark(variant(yes, id), { type: 'string' });
    // The other variant may leave the string out: the first one requires it.
    const optional = { ...variant(tag(false), kind('B')), required: ['readable'] };
    mark(variant(yes, kind('A')), optional);
    // The variants of a nested union are not compared with each other.
    const other = { type: 'object', properties: { more: { type: 'string' } } };
    mark({ oneOf: [variant(tag(true), id), other] }, variant(tag(true)));
    mark(variant(yes, id), { type: 'array', items: { oneOf: [{ type: 'string' }, {}] } });
    mark({ oneOf: [variant(yes, id)] }, { type: 'string' });
    // Alone in its union, optional, or either value: it tells nothing apart.
    mark(variant(yes, id));
    mark({ type: 'object', properties: { readable: yes, ...id } }, variant(tag(false)));
    mark({ allOf: [variant({ type: 'boolean' }, id)] }, variant(tag(false)));
    mark(variant({ type: 'boolean' }, id), { oneOf: [{ type: 'string' }, { type: 'integer' }] });
  });
});

describe('the version of the document (UL-832)', () => {
  it('fails the run when it is not 3.0', (t) => {
    const dir = mkdtempSync(join(tmpdir(), 'gen-mobile-'));
    t.after(() => rmSync(dir, { recursive: true }));
    const path = join(dir, 'openapi.json');
    writeFileSync(path, JSON.stringify({ openapi: '3.1.0', paths: {} }));
    const root = fileURLToPath(new URL('../', import.meta.url));
    const script = join(root, 'scripts/gen-mobile.mjs');
    const args = [script, '--platform', 'ios', '--spec', relative(root, path)];
    // An empty PATH: a run that is not refused must not find a generator.
    const run = spawnSync(process.execPath, args, { encoding: 'utf8', env: { PATH: dir } });
    assert.equal(run.status, 1);
    assert.match(run.stderr, /OpenAPI 3\.0\.x, but the document is 3\.1\.0/);
  });
});

describe('reportStale (UL-826)', () => {
  it('sets the step output the android workflow uploads the client on', (t) => {
    t.mock.method(console, 'error', () => {});
    const dir = mkdtempSync(join(tmpdir(), 'gen-mobile-'));
    t.after(() => rmSync(dir, { recursive: true }));
    const output = join(dir, 'output');
    reportStale('M a.kt', output);
    assert.equal(readFileSync(output, 'utf8'), 'stale=true\n');
    reportStale('M a.kt', undefined);
    const workflow = new URL('../.github/workflows/android.yml', import.meta.url);
    assert.ok(readFileSync(workflow, 'utf8').includes("steps.client.outputs.stale == 'true'"));
  });
});

describe('a oneOf that is not a schema (UL-825)', () => {
  const data = { oneOf: ['a', 'b'] };
  const metadata = {
    'x-note': data,
    paths: {
      '/a': {
        get: {
          'x-note': data,
          parameters: [{ name: 'a', example: data, examples: { one: { value: data } } }],
          responses: { 'x-note': data, 200: { content: { 'a/b': { example: data } } } },
        },
      },
    },
    components: {
      schemas: {
        A: { default: data, enum: [data], example: data, properties: { b: { example: data } } },
      },
    },
  };

  it('is not counted in examples, extensions, defaults and enum values', () => {
    checkSwiftUnionsPatched(metadata, []);
    checkUnionsPatched(metadata, []);
  });

  it('is counted where a name only looks like metadata', () => {
    const schema = { oneOf: [{}, {}] };
    const answer = { content: { 'x-a/b': { schema } }, headers: { 'x-total': { schema } } };
    for (const [spec, count] of /** @type {[any, number][]} */ ([
      [{ paths: { '/a': { get: { responses: { default: answer } } } } }, 2],
      [{ components: { schemas: { example: schema } } }, 1],
      [{ properties: { default: schema, 'x-a': schema, properties: schema } }, 3],
      [{ patternProperties: { 'x-a': schema, default: schema } }, 2],
      [{ $defs: { 'x-a': schema, example: schema } }, 2],
      [{ callbacks: { 'x-a': { '{$url}': { post: answer } }, default: { '{$url}': answer } } }, 4],
      [{ paths: { default: { get: answer }, 'x-a': { get: answer } } }, 2],
      // A shared answer may be called `x-a` (UL-826); in an operation that is an extension.
      [{ components: { responses: { 'x-a': answer, default: answer } } }, 4],
      [{ components: { 'x-a': answer }, responses: { 'x-a': answer } }, 0],
      [{ properties: { components: { responses: { 'x-a': answer } } } }, 0],
      [{ properties: { properties: { type: 'object', example: data } } }, 0],
    ])) {
      if (count === 0) checkSwiftUnionsPatched(spec, []);
      else assert.throws(() => checkSwiftUnionsPatched(spec, []), new RegExp(`has ${count} oneOf`));
    }
  });
});

describe('addSwiftUnknownVariant (UL-798)', () => {
  // The shape swift-openapi-generator 1.14 writes for a `oneOf` without a discriminator.
  const generated = [
    '        @frozen public enum Scope: Codable, Hashable, Sendable {',
    '            case case1(Components.Schemas.Scope.Case1Payload)',
    '            public init(from decoder: any Swift.Decoder) throws {',
    '                var errors: [any Swift.Error] = []',
    '                do {',
    '                    self = .case1(try .init(from: decoder))',
    '                    return',
    '                } catch {',
    '                    errors.append(error)',
    '                }',
    '                throw Swift.DecodingError.failedToDecodeOneOfSchema(',
    '                    type: Self.self,',
    '                    codingPath: decoder.codingPath,',
    '                    errors: errors',
    '                )',
    '            }',
    '            public func encode(to encoder: any Swift.Encoder) throws {',
    '                switch self {',
    '                case let .case1(value):',
    '                    try value.encode(to: encoder)',
    '                }',
    '            }',
    '        }',
    '',
  ].join('\n');

  it('declares, reads and writes the case unknown, after the known variants', () => {
    const lines = addSwiftUnknownVariant(generated).split('\n');
    const at = (/** @type {string} */ text) => lines.findIndex((line) => line.includes(text));
    assert.equal(
      lines[at('public init(from decoder') - 1],
      '            case unknown(OpenAPIRuntime.OpenAPIObjectContainer)',
    );
    assert.ok(at('self = .unknown(try .init(from: decoder))') > at('self = .case1('));
    assert.equal(at('self = .unknown('), at('failedToDecodeOneOfSchema') - 5);
    assert.equal(at('case let .unknown(value):'), at('switch self {') + 1);
    checkSwiftUnionsPatched({ oneOf: [{}, {}] }, [lines.join('\n')]);
  });

  it('patches every union of a file, nested ones at their own indentation', () => {
    const nested = generated.replaceAll(/^/gm, '        ');
    const out = addSwiftUnknownVariant(`${generated}${nested}`);
    assert.equal(out.split('self = .unknown(').length - 1, 2);
    assert.ok(out.includes('                    case unknown(OpenAPIRuntime.OpenAPIObjectContainer)'));
  });

  it('is idempotent and leaves other code alone', () => {
    const once = addSwiftUnknownVariant(generated);
    assert.equal(addSwiftUnknownVariant(once), once);
    const plain = 'public struct A: Codable {\n    public var b: Swift.Int\n}\n';
    assert.equal(addSwiftUnknownVariant(plain), plain);
  });

  it('the check counts the unions of the document, not the generator output', () => {
    const spec = { components: { schemas: { Scope: { oneOf: [{}, {}] } } } };
    const patched = addSwiftUnknownVariant(generated);
    checkSwiftUnionsPatched(spec, [patched, 'class A']);
    // The generator renamed its error: nothing is patched and nothing says oneOf, still a failure.
    const renamed = generated.replace('failedToDecodeOneOfSchema', 'noOneOfSchemaMatched');
    assert.throws(
      () => checkSwiftUnionsPatched(spec, [addSwiftUnknownVariant(renamed)]),
      /1 oneOf unions, but 0 generated Swift unions/,
    );
    assert.throws(() => checkSwiftUnionsPatched({}, [patched]), /0 oneOf unions, but 1/);
    assert.throws(
      () => checkSwiftUnionsPatched({}, ['throw Swift.DecodingError.unknownOneOfDiscriminator(']),
      /discriminator/,
    );
  });

  it('the committed client has the case unknown in every union of the pinned document', () => {
    const dir = new URL('../ios/Packages/APIClient/Sources/APIClient/Generated/', import.meta.url);
    const sources = readdirSync(dir).map((name) => readFileSync(new URL(name, dir), 'utf8'));
    const path = new URL('../openapi/openapi.json', import.meta.url);
    checkSwiftUnionsPatched(normalizeSpec(JSON.parse(readFileSync(path, 'utf8'))), sources);
  });
});

/**
 * @param {any} spec
 * @returns {string[]} each variant the clients check, as `its fields: its checks`
 */
function expectedChecks(spec) {
  const variants = new Set();
  for (const node of schemaNodes(spec)) {
    for (const schema of [node.oneOf, node.anyOf].filter(Array.isArray).flat()) {
      variants.add(schema.$ref ? spec.components.schemas[schema.$ref.split('/').pop()] : schema);
    }
  }
  return [...variants].flatMap(({ properties = {}, required = [] }) => {
    const checks = Object.entries(properties)
      .filter(([name, { type, enum: values, nullable }]) => {
        return type === 'boolean' && values?.length === 1 && !nullable && required.includes(name);
      })
      .map(([name, property]) => `guard self.${name} == ${property.enum[0]} else {`);
    return checks.length ? [`${Object.keys(properties).sort()}: ${checks.sort()}`] : [];
  });
}

describe('checkSwiftBooleanTags (UL-826)', () => {
  // The shape swift-openapi-generator 1.14 writes for a variant with a described property.
  const generated = [
    '    public struct Case1Payload: Codable, Hashable, Sendable {',
    '        /// - Remark: Generated from `#/a/id`.',
    '        public var id: Swift.String?',
    '        /// Access. Always true in this variant.',
    '        ///',
    '        /// - Remark: Generated from `#/a/readable`.',
    '        public var readable: Swift.Bool',
    '        /// Creates a new `Case1Payload`.',
    '        ///',
    '        /// - Parameters:',
    '        ///   - id:',
    '        ///   - readable: Access. Always true in this variant.',
    '        public init(',
    '            id: Swift.String? = nil,',
    '            readable: Swift.Bool',
    '        ) {',
    '            self.id = id',
    '            self.readable = readable',
    '        }',
    '        public enum CodingKeys: String, CodingKey {',
    '            case id',
    '            case readable',
    '        }',
    '    }',
    '',
  ].join('\n');
  const variant = {
    properties: { readable: { type: 'boolean', enum: [true] }, id: { type: 'string' } },
    required: ['readable'],
  };

  it('gives the struct a decoder that reads every property and refuses the other value', () => {
    const out = checkSwiftBooleanTags(generated);
    const decoder = [
      '        public init(from decoder: any Swift.Decoder) throws {',
      '            let container = try decoder.container(keyedBy: CodingKeys.self)',
      '            self.id = try container.decodeIfPresent(Swift.String.self, forKey: .id)',
      '            self.readable = try container.decode(Swift.Bool.self, forKey: .readable)',
      '            guard self.readable == true else {',
      '                throw Swift.DecodingError.dataCorruptedError(',
      '                    forKey: .readable,',
      '                    in: container,',
      '                    debugDescription: "readable must be true in this variant"',
      '                )',
      '            }',
      '        }',
      '        public enum CodingKeys: String, CodingKey {',
    ].join('\n');
    assert.ok(out.includes(decoder), out);
    assert.ok(
      checkSwiftBooleanTags(generated.replaceAll('Always true', 'Always false')).includes(
        'guard self.readable == false else {',
      ),
    );
  });

  it('patches every struct of a file, each at its own indentation', () => {
    const nested = generated.replaceAll(/^(?=.)/gm, '    ');
    const out = checkSwiftBooleanTags(`${generated}${nested}`);
    assert.equal(out, `${checkSwiftBooleanTags(generated)}${checkSwiftBooleanTags(nested)}`);
    checkSwiftBooleanTagsPatched({ oneOf: [variant, structuredClone(variant)] }, [out]);
  });

  it('is idempotent and leaves other code alone', () => {
    const once = checkSwiftBooleanTags(generated);
    assert.equal(checkSwiftBooleanTags(once), once);
    const plain = generated.replaceAll(' Always true in this variant.', '');
    assert.equal(checkSwiftBooleanTags(plain), plain);
  });

  it('fails when the generated struct changed', () => {
    for (const [from, to] of [
      ['public var readable: Swift.Bool', 'public var readable: Swift.Bool?'],
      ['public var id: Swift.String?', 'public var id: Swift.String? {'],
      ['public struct', 'public final class'],
      ['public enum CodingKeys: String, CodingKey {', 'enum Keys: CodingKey {'],
      ['public init(\n', 'public init(from decoder: any Swift.Decoder) throws {}\n        public init(\n'],
    ]) {
      const changed = generated.replace(from, () => to);
      assert.notEqual(changed, generated);
      assert.throws(() => checkSwiftBooleanTags(changed), /unexpected shape/, from);
    }
  });

  it('the check counts the variants of the document, so a lost description fails the run', () => {
    const { $ref, components } = {
      $ref: '#/components/schemas/Open',
      components: { schemas: { Open: variant } },
    };
    const spec = { components, oneOf: [{ $ref }], anyOf: [{ $ref }] };
    const out = checkSwiftBooleanTags(generated);
    checkSwiftBooleanTagsPatched(spec, [out, 'class A']);
    const plain = generated.replaceAll(' Always true in this variant.', '');
    assert.throws(
      () => checkSwiftBooleanTagsPatched(spec, [checkSwiftBooleanTags(plain)]),
      /1 variants .* but 0 generated Swift structs/,
    );
    assert.throws(() => checkSwiftBooleanTagsPatched({}, [out]), /0 variants .* but 1/);
  });

  it('the checks expected of the committed client skip metadata and nullable fields', () => {
    const { id, readable } = variant.properties;
    const nullable = { properties: { id, readable: { ...readable, nullable: true } } };
    const union = { oneOf: [variant, { ...nullable, required: ['readable'] }] };
    const copy = () => structuredClone(union);
    const A = { ...copy(), 'x-note': copy(), example: copy(), default: copy() };
    const spec = { components: { schemas: { A } } };
    assert.deepEqual(expectedChecks(spec), ['id,readable: guard self.readable == true else {']);
    // As the generator does.
    const marked = JSON.stringify(markBooleanTags(spec));
    assert.equal(marked.split('Always true in this variant.').length, 2);
  });

  it('the committed client checks every boolean tag of the pinned document', () => {
    const dir = new URL('../ios/Packages/APIClient/Sources/APIClient/Generated/', import.meta.url);
    const sources = readdirSync(dir).map((name) => readFileSync(new URL(name, dir), 'utf8'));
    const path = new URL('../openapi/openapi.json', import.meta.url);
    const spec = normalizeSpec(JSON.parse(readFileSync(path, 'utf8')));
    checkSwiftBooleanTagsPatched(spec, sources);

    const expected = expectedChecks(spec);
    // The same from the code of each struct.
    const actual = sources.flatMap((source) => {
      const lines = source.split('\n');
      return lines.flatMap((line, start) => {
        const indent = /^( *)public struct /.exec(line)?.[1];
        if (indent === undefined) return [];
        const body = lines.slice(start, lines.indexOf(`${indent}}`, start));
        const own = body.filter((text) => /^ */.exec(text)?.[0].length === indent.length + 8);
        const checks = own.map((text) => text.trim()).filter((text) => text.startsWith('guard '));
        const fields = own.flatMap((text) => /^ +case (\w+)$/.exec(text)?.[1] ?? []);
        return checks.length ? [`${fields.sort()}: ${checks.sort()}`] : [];
      });
    });
    assert.ok(expected.length > 0);
    assert.deepEqual(actual.sort(), expected.sort());
  });
});

describe('null in a request (UL-879)', () => {
  const text = { type: 'string' };
  const nullable = { type: 'string', nullable: true };
  const json = (/** @type {any} */ schema) => ({ content: { 'application/json': { schema } } });
  /** @param {any} schema @param {any} [more] a document whose only request has this body */
  const request = (schema, more = {}) => ({
    ...more,
    paths: { '/api/tasks/{key}': { patch: { operationId: 'Task_update', requestBody: json(schema) } } },
  });
  const body = {
    type: 'object',
    properties: { title: text, afterId: nullable, dueAt: nullable },
    required: ['title', 'afterId'],
  };
  const field = (/** @type {string} */ property, /** @type {boolean} */ required) => ({
    operationId: 'Task_update',
    method: 'patch',
    path: '/api/tasks/{key}',
    property,
    required,
  });
  const fields = [field('afterId', true), field('dueAt', false)];

  describe('nullableRequestFields', () => {
    it('finds the fields of a request body that may be null, required or not', () => {
      assert.deepEqual(nullableRequestFields(request(body)), fields);
    });

    it('does not look at answers, parameters and data', () => {
      const spec = /** @type {any} */ (request({ type: 'object', properties: { title: text } }));
      const operation = spec.paths['/api/tasks/{key}'].patch;
      operation.parameters = [{ name: 'q', in: 'query', schema: nullable }];
      operation.responses = { 200: json(body) };
      operation.requestBody.content['application/json'].example = { nullable: true };
      assert.deepEqual(nullableRequestFields(spec), []);
    });

    it('fails, naming the operation, where the clients could not send the null', () => {
      const object = { type: 'object', properties: { a: nullable } };
      const direct = (/** @type {any} */ schema) => request({ type: 'object', properties: { x: schema } });
      const components = { schemas: { Part: object, Text: nullable } };
      const multipart = request({ type: 'object' });
      /** @type {any} */ (multipart.paths['/api/tasks/{key}'].patch.requestBody.content)['multipart/form-data'] =
        { schema: object };
      const referred = /** @type {any} */ (request({}, { components: { requestBodies: { B: json(object) } } }));
      referred.paths['/api/tasks/{key}'].patch.requestBody = { $ref: '#/components/requestBodies/B' };
      for (const [name, spec] of Object.entries({
        nested: direct(object),
        'nested in a nullable field': direct({ ...object, nullable: true }),
        list: direct({ type: 'array', items: nullable }),
        union: direct({ oneOf: [text, nullable] }),
        'component field': request({ $ref: '#/components/schemas/Part' }, { components }),
        'component value': { ...direct({ $ref: '#/components/schemas/Text' }), components },
        allOf: request({ allOf: [object] }),
        body: request({ type: 'object', nullable: true }),
        'other content': multipart,
        'body component': referred,
      })) {
        assert.throws(
          () => nullableRequestFields(spec),
          /^Error: Task_update: #\/.+ may be null, but the clients/,
          name,
        );
      }
    });

    it('ends in a component that refers to itself', () => {
      const Tree = { type: 'object', properties: { child: { $ref: '#/components/schemas/Tree' } } };
      const spec = request({ $ref: '#/components/schemas/Tree' }, { components: { schemas: { Tree } } });
      assert.deepEqual(nullableRequestFields(spec), []);
    });
  });

  describe('patchKotlinNullable', () => {
    const api = `interface TasksApi {
    /**
     * PATCH api/tasks/{key}
     */
    @PATCH("api/tasks/{key}")
    suspend fun taskUpdate(@Path("key") key: kotlin.String, @Body taskUpdateRequest: TaskUpdateRequest): Task
}
`;
    const model = `@Serializable

data class TaskUpdateRequest (

    @SerialName(value = "title")
    val title: kotlin.String,

    @Contextual @SerialName(value = "afterId")
    val afterId: java.util.UUID?,

    @SerialName(value = "dueAt")
    val dueAt: kotlin.collections.List<kotlin.String>? = null

) {
`;
    const patch = (/** @type {string} */ source, api_ = api, more = {}) =>
      patchKotlinNullable(fields, { 'TasksApi.kt': api_ }, { 'TaskUpdateRequest.kt': source, ...more });

    it('wraps a required and an optional field and leaves the others alone', () => {
      assert.equal(
        patch(model)['TaskUpdateRequest.kt'],
        model
          .replace(
            '@Contextual @SerialName(value = "afterId")\n    val afterId: java.util.UUID?,',
            '@SerialName(value = "afterId")\n    val afterId: app.mobile.json.Nullable<@Contextual java.util.UUID>,',
          )
          .replace(
            'kotlin.collections.List<kotlin.String>? = null',
            'app.mobile.json.Nullable<kotlin.collections.List<kotlin.String>>? = null',
          ),
      );
    });

    it('is idempotent and leaves other files alone', () => {
      const once = patch(model, api, { 'Task.kt': 'class Task' });
      assert.equal(once['Task.kt'], 'class Task');
      assert.deepEqual(patch(once['TaskUpdateRequest.kt'], api, { 'Task.kt': 'class Task' }), once);
    });

    it('fails, naming the field, when the generator changed its output', () => {
      for (const [from, to] of [
        ['@SerialName(value = "afterId")', '@SerialName("afterId")'],
        ['java.util.UUID?,', 'java.util.UUID? = null,'],
        ['java.util.UUID?,', 'java.util.UUID,'],
      ]) {
        assert.throws(() => patch(model.replace(from, to)), /Task_update: the field afterId may be null, but/, to);
      }
      const optional = model.replace('>? = null', '>?');
      assert.throws(() => patch(optional), /the field dueAt may be null, but/);
      const moved = api.replace('@PATCH("api', '@PATCH("/api');
      assert.throws(() => patch(model, moved), /no generated Kotlin method sends it/);
    });

    it('fails when an answer or another class uses the class of the body', () => {
      const answer = api.replace('): Task\n', '): TaskUpdateRequest\n');
      assert.throws(() => patch(model, answer), /TaskUpdateRequest is not only a request body/);
      const more = { 'Task.kt': 'val last: TaskUpdateRequest' };
      assert.throws(() => patch(model, api, more), /TaskUpdateRequest is not only a request body/);
      patch(model, api, { 'Base.kt': 'class TaskUpdateRequestBase' });
    });
  });

  describe('patchSwiftNullable', () => {
    const at = '#/paths/api/tasks/{key}/PATCH/requestBody/json';
    const struct = `                public struct JsonPayload: Codable, Hashable, Sendable {
                    /// - Remark: Generated from \`${at}/afterId\`.
                    public struct AfterIdPayload: Codable, Hashable, Sendable {
                        public init() {}
                    }
                    /// - Remark: Generated from \`${at}/afterId\`.
                    public var afterId: Operations.AfterIdPayload?
                    /// - Remark: Generated from \`${at}/dueAt\`.
                    public var dueAt: Foundation.Date?
                    /// - Remark: Generated from \`${at}/title\`.
                    public var title: Swift.String?
                    public init(
                        afterId: Operations.AfterIdPayload? = nil,
                        dueAt: Foundation.Date? = nil,
                        title: Swift.String? = nil
                    ) {
                        self.afterId = afterId
                    }
                }
`;
    const patch = (/** @type {string} */ source, of = fields) =>
      patchSwiftNullable(of, { 'Types.swift': 'enum Types {}\n', 'Operations.swift': source });

    it('wraps the property and the parameter, a required one without a default', () => {
      const out = patch(struct);
      assert.equal(out['Types.swift'], 'enum Types {}\n');
      assert.equal(
        out['Operations.swift'],
        struct
          .replace('afterId: Operations.AfterIdPayload? = nil', 'afterId: Nullable<Operations.AfterIdPayload>')
          .replace('var afterId: Operations.AfterIdPayload?', 'var afterId: Nullable<Operations.AfterIdPayload>')
          .replaceAll('dueAt: Foundation.Date?', 'dueAt: Nullable<Foundation.Date>?'),
      );
    });

    it('patches an initializer on one line', () => {
      const one = struct.replace(/public init\(\n[^)]*\)/, 'public init(dueAt: Foundation.Date? = nil)');
      assert.match(
        patch(one, [field('dueAt', false)])['Operations.swift'],
        /public init\(dueAt: Nullable<Foundation\.Date>\? = nil\) \{/,
      );
    });

    it('is idempotent', () => {
      const once = patch(struct);
      assert.deepEqual(patchSwiftNullable(fields, once), once);
    });

    it('fails, naming the field, when the generator changed its output', () => {
      const cut = struct.slice(0, struct.indexOf('                    public init(\n'));
      for (const changed of [
        struct.replaceAll('Generated from', 'From'),
        struct.replaceAll('/PATCH/requestBody', '/patch/requestBody'),
        struct.replace('var afterId: Operations.AfterIdPayload?', 'var afterId: Operations.AfterIdPayload'),
        struct.replace('afterId: Operations.AfterIdPayload? = nil', 'afterId: Operations.AfterIdPayload?'),
        cut,
        // The next struct has an initializer, this one lost its own.
        `${cut}                }\n                public struct B {\n${struct}`,
      ]) {
        assert.notEqual(changed, struct);
        assert.throws(() => patch(changed), /Task_update: the field afterId may be null, but/);
      }
    });
  });

  it('every such field of the pinned document is wrapped in both committed clients, and no other', () => {
    const path = new URL('../openapi/openapi.json', import.meta.url);
    const found = nullableRequestFields(normalizeSpec(JSON.parse(readFileSync(path, 'utf8'))));
    assert.ok(found.length > 0);
    const read = (/** @type {string} */ dir) => {
      const url = new URL(dir, import.meta.url);
      return Object.fromEntries(
        readdirSync(url).map((name) => [name, readFileSync(new URL(name, url), 'utf8')]),
      );
    };
    const count = (/** @type {Record<string, string>} */ files, /** @type {RegExp} */ pattern) =>
      Object.values(files).reduce((sum, source) => sum + (source.match(pattern)?.length ?? 0), 0);

    const swift = read('../ios/Packages/APIClient/Sources/APIClient/Generated/');
    assert.equal(count(swift, /^ *public var \S+: Nullable</gm), found.length);
    assert.equal(count(swift, /\bNullable</g), found.length * 2);
    assert.deepEqual(patchSwiftNullable(found, swift), swift);

    const kotlin = '../android/api/src/main/kotlin/app/mobile/api/';
    const models = read(`${kotlin}models/`);
    assert.equal(count(models, /^ *val \S+: app\.mobile\.json\.Nullable</gm), found.length);
    assert.deepEqual(patchKotlinNullable(found, read(`${kotlin}apis/`), models), models);
  });
});
