// Generated API clients for the native apps (UL-491). Run from the repo root:
//
//   npm run gen:mobile                                # regenerate both clients from openapi/openapi.json
//   npm run check:mobile -- [--platform ios|android]  # the same, then fail if the committed code changed
//
// The input is openapi/openapi.json: a pinned copy of the API's OpenAPI document, exported from
// ulbi-project-group-12/planktonic by the sync-api workflow (openapi/SOURCE names the commit).
//
//   node scripts/gen-mobile.mjs [--platform ios|android|all] [--check] [--spec <path>]
//
// - The document is normalized (normalizeSpec below) into openapi/openapi.mobile.json
//   (git-ignored), the input of both generators.
// - iOS: swift-openapi-generator, pinned in ios/tools, writes the Swift sources of the
//   APIClient package (ios/Packages/APIClient/Sources/APIClient/Generated). Needs macOS with
//   Xcode: outside CI a DEVELOPER_DIR that is not an Xcode bundle is replaced, as in
//   ios/Makefile.
//   Every `oneOf` gets the case `unknown` for the variants added to the API later
//   (addSwiftUnknownVariant, UL-798), as the Kotlin unions do. A variant told apart by a boolean
//   refuses the other value (markBooleanTags, checkSwiftBooleanTags, UL-826). The marked document is
//   openapi/openapi.mobile.json itself.
// - Android: openapi-generator (Docker image pinned by digest) writes the Kotlin sources of the
//   :api module (android/api). The package directory is removed first, so a deleted
//   operation cannot leave a stale file behind. Needs Docker. Its input goes through
//   flattenListParameters, dropEmptyAnswers and typeAnyValues first (openapi/openapi.mobile.android.json,
//   git-ignored). A union
//   (`oneOf`/`anyOf`) becomes a sealed interface with a wrapper class per variant
//   (`generateOneOfAnyOfWrappers`), and addUnknownVariant gives it one more for the variants
//   added to the API later (UL-782). A variant told apart by a boolean refuses the other value
//   (markBooleanTags, checkBooleanTag, UL-799). An answer that is an empty object is not read at all
//   (dropEmptyAnswers). A value of any JSON and an object without declared fields inside another one
//   are `JsonElement` and a map of it (typeAnyValues, UL-1018). A method or a model property with
//   `kotlin.Any` fails the run (checkNoAny, UL-815).
// - A field of a request body that may be null has the type `Nullable` in both clients (UL-879): absent
//   and null are different requests, and both serializers leave a plain null out. The type is
//   hand-written beside the generated code (Nullable.swift, Nullable.kt); nullableRequestFields finds
//   the fields, patchSwiftNullable and patchKotlinNullable change them and fail when they miss one.
// - `--check` (CI jobs ios and android): after generating, fail when the generated directories
//   differ from what git has (modified or new files), i.e. the spec changed and nobody regenerated.
//   It compares the working tree with the index, so commit or stage the generated code first.
// - Kotlin enums lose the generator's one-line `Values: A,B,C` KDoc line (dropEnumValuesLine).
//   Every new error code rewrote that single ~5k-character line of ErrorCode.kt, so any two
//   branches that added a code conflicted there; the enum body lists each value on its own lines.
//
// Zero dependencies: `node:` built-ins only.
import { execFileSync } from 'node:child_process';
import { appendFileSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const root = fileURLToPath(new URL('../', import.meta.url));

export const SWIFT_OUTPUT = 'ios/Packages/APIClient/Sources/APIClient/Generated';
export const KOTLIN_MODULE = 'android/api';
const KOTLIN_PACKAGE = 'app.mobile.api';
// openapi-generator v7.27.0 (v7.28.0 is younger than 14 days, STACK §15), pinned by digest.
const KOTLIN_GENERATOR_IMAGE =
  'openapitools/openapi-generator-cli:v7.27.0@sha256:949efd0d5cf3c093ef169887b2ebe0879ee2e8074b6476264232ce4fd8ef46d0';

/**
 * The generator input, derived from the exported document. Pure (the input is never mutated),
 * deterministic and idempotent. The rules:
 *
 * 1. `servers` is dropped: the apps choose their base URL per build, and an exported server URL
 *    would bake a host into both clients.
 * 2. `info` keeps only `title` and `version`: the description and contact change nothing in the
 *    code but would churn the generated headers.
 * 3. A numeric `enum` is dropped, and a `number` whose enum held only integers becomes an
 *    `integer`. The API uses one-value numeric enums for `statusCode` in error bodies, and
 *    openapi-generator's Kotlin output for them does not compile (a BigDecimal enum built from a
 *    string), while a JSON number would not decode into a kotlinx enum anyway.
 * 4. On an object that declares `properties`, `additionalProperties` is dropped. Two reasons:
 *    - `false`: the Swift decoder would reject a key it does not know, so a field added to a
 *      response would break every installed iOS app (UL-777). Without it both clients ignore
 *      unknown keys. In a `oneOf` the variants stay distinguishable by their required keys and
 *      one-value string enums. A one-value boolean (a task's `thread`) is a plain boolean in the
 *      generated code, so both clients get a check of its value (markBooleanTags). Variants told
 *      apart by neither are read in order; gen-mobile.test.mjs checks that none hides a later one.
 *      In an `anyOf` the generic error variant now also decodes.
 *    - anything else: openapi-generator turns such an object into a data class that also extends
 *      HashMap, which does not compile.
 * 5. A free-form map (no `properties`, `additionalProperties` of `{}` or `true`) gets the value
 *    schema `JsonValue`, added to `components.schemas` as any JSON. openapi-generator makes such a
 *    map `Map<String, Any>`, which the kotlinx.serialization compiler plugin cannot build; the
 *    Kotlin client maps `JsonValue` to `JsonElement` (`--schema-mappings` in generateKotlin). The
 *    WebAuthn extension objects (UL-530) are the maps this is for.
 * 6. A string `enum` the server sends is dropped: the field is a plain string in both clients
 *    (UL-778). Generated enums are closed, so one new value (a third language, a new channel type)
 *    would fail the whole response in every installed app. The app maps the values it knows and
 *    decides what an unknown one looks like. What stays closed:
 *    - request bodies and parameters: the app only sends values it knows;
 *    - one-value enums in the variants of a `oneOf`/`anyOf`: they tell the variants apart;
 *    - enums of several values that alone tell two variants apart (tellingEnums): such as the two
 *      daily AI limits of a 429, each with the codes of the caller and of the workspace;
 *    - an enum that is a component of its own (`ErrorCode`, `MobilePlatform`): the type stays as
 *      the list of known values, but a response that refers to it gets a string.
 *    A component used by requests and responses alike counts as a response.
 * 7. Object keys are sorted, so the same API always produces byte-identical generator input,
 *    whatever order the exporter emitted them in. Arrays keep their order (it is meaningful).
 *
 * @param {unknown} spec
 * @returns {unknown}
 */
export function normalizeSpec(spec) {
  if (spec === null || typeof spec !== 'object' || Array.isArray(spec)) {
    throw new Error('the OpenAPI document must be a JSON object');
  }
  const { info, ...rest } = /** @type {Record<string, unknown>} */ (spec);
  delete rest.servers;
  const { title, version } = /** @type {{ title?: unknown, version?: unknown }} */ (info ?? {});
  const state = { jsonValue: false };
  const fixed = /** @type {Record<string, any>} */ (
    fixSchemas(openResponseEnums({ ...rest, info: { title, version } }), state)
  );
  if (state.jsonValue) {
    fixed.components = {
      ...fixed.components,
      schemas: { ...fixed.components?.schemas, [JSON_VALUE]: { description: 'Any JSON value.' } },
    };
  }
  return sortKeys(fixed);
}

const COMPONENT = '#/components/schemas/';

/** @param {any} schema @returns {boolean} a string enum, nullable or not */
function isStringEnum(schema) {
  return Array.isArray(schema?.enum) && [schema.type].flat().includes('string');
}

/**
 * The string enums of several values that alone tell two variants of a union apart: both variants
 * require the field and share none of its values, one requires no field the other lacks, and the
 * earlier one has several values. Without them one variant would read the other's objects. Where
 * the earlier one has a single value, that value already tells them apart.
 *
 * @param {any} spec @returns {Set<any>} the schemas of those fields
 */
function tellingEnums(spec) {
  const telling = new Set();
  const within = (/** @type {any} */ a, /** @type {any} */ b) =>
    (a.required ?? []).every((/** @type {string} */ name) => b.required?.includes(name));
  for (const node of schemaNodes(spec)) {
    for (const union of [node.oneOf, node.anyOf].filter(Array.isArray)) {
      const variants = union.map((/** @type {any} */ schema) => directVariant(spec, schema));
      variants.forEach((b, j) => {
        for (const a of variants.slice(0, j)) {
          if (!within(a, b) && !within(b, a)) continue;
          for (const name of a?.required ?? []) {
            const [one, two] = [a.properties?.[name], b?.required?.includes(name) && b.properties?.[name]];
            if (!isStringEnum(one) || !isStringEnum(two) || one.enum.length === 1) continue;
            if (one.enum.some((/** @type {any} */ value) => two.enum.includes(value))) continue;
            telling.add(one).add(two);
          }
        }
      });
    }
  }
  return telling;
}

/**
 * Rule 6 on the whole document.
 * @param {Record<string, any>} spec @returns {Record<string, any>}
 */
function openResponseEnums(spec) {
  /** @type {Record<string, any>} */
  const schemas = spec.components?.schemas ?? {};
  const telling = tellingEnums(spec);

  /** The components a node refers to, directly or through other components. */
  const collect = (/** @type {any} */ node, /** @type {Set<string>} */ names) => {
    if (node === null || typeof node !== 'object') return names;
    if (typeof node.$ref === 'string' && node.$ref.startsWith(COMPONENT)) {
      const name = node.$ref.slice(COMPONENT.length);
      if (!names.has(name)) {
        names.add(name);
        collect(schemas[name], names);
      }
    }
    for (const value of Object.values(node)) collect(value, names);
    return names;
  };

  /** @param {any} node @param {boolean} variant the node is a variant of a union @returns {any} */
  const open = (node, variant = false) => {
    if (Array.isArray(node)) return node.map((item) => open(item));
    if (node === null || typeof node !== 'object') return node;
    if (typeof node.$ref === 'string' && node.$ref.startsWith(COMPONENT)) {
      const target = schemas[node.$ref.slice(COMPONENT.length)];
      if (!isStringEnum(target)) return node;
      const { $ref: _ref, ...siblings } = node;
      return { type: target.type, ...siblings };
    }
    /** @type {Record<string, any>} */
    const out = {};
    for (const [key, value] of Object.entries(node)) {
      if ((key === 'oneOf' || key === 'anyOf') && Array.isArray(value)) {
        out[key] = value.map((item) => open(item, true));
      } else if (key === 'properties' && value !== null && typeof value === 'object') {
        // A map of names, not a schema: a property may itself be called `enum` or `type`.
        out[key] = Object.fromEntries(
          Object.entries(value).map(([name, property]) => [
            name,
            variant && isStringEnum(property) && (property.enum.length === 1 || telling.has(property))
              ? property
              : open(property),
          ]),
        );
      } else {
        out[key] = open(value);
      }
    }
    if (isStringEnum(out)) delete out.enum;
    return out;
  };

  const requests = new Set();
  const responses = new Set();
  /** @type {Record<string, any>} */
  const paths = {};
  for (const [path, item] of Object.entries(spec.paths ?? {})) {
    paths[path] = {};
    for (const [method, operation] of Object.entries(/** @type {any} */ (item) ?? {})) {
      const answers = operation?.responses;
      if (answers === undefined) {
        // `parameters` shared by the operations of a path.
        collect(operation, requests);
        paths[path][method] = operation;
        continue;
      }
      collect(operation.requestBody, requests);
      collect(operation.parameters, requests);
      collect(answers, responses);
      paths[path][method] = { ...operation, responses: open(answers) };
    }
  }

  /** The variants of unions, given as components, keep what tells them apart. */
  const variants = new Set();
  const findVariants = (/** @type {any} */ node) => {
    if (node === null || typeof node !== 'object') return;
    for (const union of [node.oneOf, node.anyOf]) {
      if (!Array.isArray(union)) continue;
      for (const { $ref } of union) {
        if (typeof $ref === 'string') variants.add($ref.slice(COMPONENT.length));
      }
    }
    for (const value of Object.values(node)) findVariants(value);
  };
  findVariants(spec);

  const out = { ...spec };
  if (spec.paths) out.paths = paths;
  if (spec.components?.schemas) {
    out.components = {
      ...spec.components,
      schemas: Object.fromEntries(
        Object.entries(schemas).map(([name, schema]) => {
          const requestOnly = requests.has(name) && !responses.has(name);
          if (requestOnly || isStringEnum(schema)) return [name, schema];
          return [name, open(schema, variants.has(name))];
        }),
      ),
    };
  }
  return out;
}

/** The schema name rule 5 gives a free-form map's values. */
const JSON_VALUE = 'JsonValue';

/**
 * Rules 3 to 5, on every node of the document. `state.jsonValue` records that rule 5 applied.
 * @param {unknown} node @param {{ jsonValue: boolean }} state @returns {unknown}
 */
function fixSchemas(node, state) {
  if (Array.isArray(node)) return node.map((item) => fixSchemas(item, state));
  if (node === null || typeof node !== 'object') return node;
  /** @type {Record<string, unknown>} */
  const out = Object.fromEntries(
    Object.entries(node).map(([key, value]) => [key, fixSchemas(value, state)]),
  );
  if ((out.type === 'number' || out.type === 'integer') && Array.isArray(out.enum)) {
    if (out.enum.every((value) => Number.isInteger(value))) out.type = 'integer';
    delete out.enum;
  }
  if (
    out.properties !== null &&
    typeof out.properties === 'object' &&
    'additionalProperties' in out
  ) {
    delete out.additionalProperties;
  }
  const values = out.additionalProperties;
  if (
    out.type === 'object' &&
    !('properties' in out) &&
    (values === true ||
      (values !== null &&
        typeof values === 'object' &&
        !Array.isArray(values) &&
        Object.keys(values).length === 0))
  ) {
    out.additionalProperties = { $ref: `#/components/schemas/${JSON_VALUE}` };
    state.jsonValue = true;
  }
  return out;
}

/**
 * Drops the `Values: A,B,C` line the Kotlin generator writes into an enum's KDoc, with the empty
 * ` *` line before it. The line repeats the enum body on one line, so every added value rewrote it
 * and parallel branches always conflicted there (UL-583). Idempotent; other text is untouched.
 *
 * @param {string} source a generated Kotlin file
 * @returns {string}
 */
export function dropEnumValuesLine(source) {
  return source.replace(/(?:\n \*)?\n \* Values: [^\n]*/g, '');
}

/**
 * A query parameter that takes one value or a list of them (`anyOf: [T, T[]]`) becomes the list
 * (UL-782). For Kotlin only: Retrofit writes a parameter with `toString()`, so a union class would
 * send its own name; a list repeats the key, and a list of one is the single value. Any other
 * union in a query parameter throws for the same reason. Pure and idempotent.
 *
 * @param {any} node @param {any} [spec] the whole document, for `$ref`s @returns {any}
 */
export function flattenListParameters(node, spec = node) {
  if (Array.isArray(node)) return node.map((item) => flattenListParameters(item, spec));
  if (node === null || typeof node !== 'object') return node;
  const out = Object.fromEntries(
    Object.entries(node).map(([key, value]) => [key, flattenListParameters(value, spec)]),
  );
  const variants = out.in === 'query' ? (out.schema?.anyOf ?? out.schema?.oneOf) : undefined;
  if (Array.isArray(variants) && variants.length === 2) {
    const list = variants.find((variant) => variant.type === 'array');
    const single = variants.find((variant) => variant !== list);
    if (list && JSON.stringify(list.items) === JSON.stringify(single)) out.schema = list;
  }
  if (out.in === 'query' && hasUnion(out.schema, spec)) {
    throw new Error(
      `query parameter ${out.name}: the Kotlin client can send a union only as [T, T[]] (flattenListParameters)`,
    );
  }
  return out;
}

/** @param {any} schema @param {any} spec @returns {boolean} a union, also in a list or an `allOf` */
function hasUnion(schema, spec) {
  if (schema?.$ref) {
    return hasUnion(spec.components?.schemas?.[schema.$ref.slice(COMPONENT.length)], spec);
  }
  if (schema?.anyOf || schema?.oneOf) return true;
  if (schema?.allOf?.some((/** @type {any} */ part) => hasUnion(part, spec))) return true;
  return schema?.items ? hasUnion(schema.items, spec) : false;
}

/**
 * A successful answer that is an object without any declared field (`POST /api/auth/logout`) loses
 * its content (UL-815). For Kotlin only: the generator makes such an answer `kotlin.Any`, which
 * has no serializer, so Retrofit fails before it sends the request. Without content the method
 * returns Unit, as for a 204: Retrofit does not read the body, so an installed app also accepts an
 * empty one and fields added later. Pure and idempotent.
 *
 * @param {any} spec @returns {any}
 */
export function dropEmptyAnswers(spec) {
  const out = structuredClone(spec);
  for (const item of Object.values(out.paths ?? {})) {
    for (const operation of Object.values(/** @type {any} */ (item))) {
      for (const [status, answer] of Object.entries(operation?.responses ?? {})) {
        const media = Object.values(/** @type {any} */ (answer).content ?? {});
        if (status.startsWith('2') && media.length > 0 && media.every(isEmptyObject)) {
          delete (/** @type {any} */ (answer).content);
        }
      }
    }
  }
  return out;
}

/** What gives an object fields without `properties`. */
const FIELD_KEYWORDS = ['$ref', 'allOf', 'anyOf', 'oneOf', 'required'];

/** @param {any} media @returns {boolean} its schema is an object that declares neither fields nor a map */
function isEmptyObject({ schema }) {
  return (
    schema?.type === 'object' &&
    Object.keys(schema.properties ?? {}).length === 0 &&
    !schema.additionalProperties &&
    !FIELD_KEYWORDS.some((keyword) => keyword in schema)
  );
}

/** What says what a value is. A schema with none of these takes any JSON. */
const SHAPE_KEYWORDS = ['$ref', 'allOf', 'anyOf', 'enum', 'items', 'not', 'oneOf', 'properties', 'type'];

/**
 * Gives a type to the values openapi-generator would make `kotlin.Any`, which has no serializer
 * (UL-1018). For Kotlin only: Swift has its own containers for them. In a property, a list item or a
 * map value, a schema without a type (any JSON) becomes `JsonValue`, a `JsonElement` as rule 5 of
 * normalizeSpec makes it, and an object without declared fields becomes a map of `JsonValue`. A `$ref`
 * has no siblings, so the description goes; `nullable` stays for nullableRequestFields to see. Pure
 * and idempotent.
 *
 * @param {any} spec the normalized document @returns {any}
 */
export function typeAnyValues(spec) {
  const out = structuredClone(spec);
  let used = false;
  const jsonValue = () => {
    used = true;
    return { $ref: `${COMPONENT}${JSON_VALUE}` };
  };
  const typed = (/** @type {any} */ schema) => {
    if (schema === null || typeof schema !== 'object') return schema;
    if (!SHAPE_KEYWORDS.some((keyword) => keyword in schema)) {
      return 'nullable' in schema ? { ...jsonValue(), nullable: schema.nullable } : jsonValue();
    }
    if (!isEmptyObject({ schema })) return schema;
    const { properties: _properties, ...map } = schema;
    return { ...map, additionalProperties: jsonValue() };
  };
  for (const node of schemaNodes(out)) {
    for (const [name, property] of Object.entries(node.properties ?? {})) {
      node.properties[name] = typed(property);
    }
    for (const key of ['items', 'additionalProperties']) {
      if (key in node) node[key] = typed(node[key]);
    }
  }
  if (used) {
    out.components ??= {};
    out.components.schemas ??= {};
    out.components.schemas[JSON_VALUE] ??= { description: 'Any JSON value.' };
  }
  return out;
}

/**
 * Throws when a generated Kotlin file has a method that takes or returns `kotlin.Any`, or a property
 * of that type: there is no serializer for it, so the call would fail before it is sent (UL-815) or
 * the body could not be read (UL-1018). A function that takes it, as the helpers of an enum do, is fine.
 *
 * @param {string} name the file @param {string} source a generated Kotlin API or model
 */
export function checkNoAny(name, source) {
  const method = /suspend fun (\w+)\([^\n]*\bkotlin\.Any\b/.exec(source)?.[1];
  if (method !== undefined) {
    throw new Error(
      `${name}: ${method} takes or returns kotlin.Any, which the Kotlin client cannot send or read (dropEmptyAnswers)`,
    );
  }
  // Not in a comment: a line of KDoc starts with `*`.
  const property = /^(?![ \t]*[*/])[^\n]*?\bva[lr] `?(\w+)`?: [^=\n]*\bkotlin\.Any\b/m.exec(source)?.[1];
  if (property !== undefined) {
    throw new Error(
      `${name}: the property ${property} is kotlin.Any, which the Kotlin client cannot send or read (typeAnyValues)`,
    );
  }
}

/**
 * Gives a generated Kotlin union the variant `Unknown`, which keeps the JSON object no known variant
 * reads (UL-782). Without it one variant added to the API would fail the whole response, such as a
 * list of citations, in every installed app; enums have the same rule (rule 6 of normalizeSpec).
 * Anything but an object still fails. Idempotent; other files are untouched. Throws when the
 * generator's output no longer has the expected shape, so an upgrade cannot lose the variant.
 *
 * @param {string} source a generated Kotlin file
 * @returns {string}
 */
export function addUnknownVariant(source) {
  const name = /^sealed interface (\w+) \{$/m.exec(source)?.[1];
  if (name === undefined || source.includes('value class Unknown(')) return source;
  let out = source;
  const insert = (/** @type {string} */ anchor, /** @type {string} */ text, before = false) => {
    if (out.split(anchor).length !== 2) {
      throw new Error(`the generated union ${name} has an unexpected shape: ${anchor.trim()}`);
    }
    out = out.replace(anchor, () => (before ? text + anchor : anchor + text));
  };
  insert(
    `sealed interface ${name} {\n`,
    '    /** An object none of the variants below reads: one added to the API after this build. */\n' +
      '    @JvmInline\n' +
      `    value class Unknown(val value: kotlinx.serialization.json.JsonObject) : ${name}\n\n`,
  );
  insert(
    '        when (value) {\n',
    `            is ${name}.Unknown -> jsonEncoder.encodeJsonElement(value.value)\n`,
  );
  insert(
    `        throw SerializationException("Cannot deserialize ${name}.`,
    `        if (jsonElement is kotlinx.serialization.json.JsonObject) return ${name}.Unknown(jsonElement)\n`,
    true,
  );
  return out;
}

/** Keys whose value is data, not a schema. */
const DATA_KEYS = /^(?:x-.*|examples?|default|enum|const)$/;

/** Matches nothing: every name counts. */
const NO_NAME = /(?!)/;

/**
 * Keys whose value maps names to schemas, headers and so on, with the names to leave out: a
 * property may be called `example`, a header `x-total`, an answer `default`.
 * @type {Record<string, RegExp>}
 */
const NAME_MAPS = {
  ...Object.fromEntries(
    [
      'properties',
      'patternProperties',
      '$defs',
      'schemas',
      'parameters',
      'headers',
      'requestBodies',
      'content',
      'callbacks',
    ].map((key) => [key, NO_NAME]),
  ),
  // Here `x-` is always an extension: a path starts with a slash, an answer is a status. The shared
  // answers (`components.responses`) have free names: schemaNodes leaves none of them out.
  paths: /^x-/,
  responses: /^x-/,
};

/**
 * Every object of the document that can be a schema: examples, defaults, enum values and `x-`
 * extensions are left out, so a `oneOf` in them is not taken for a union (UL-825).
 *
 * @param {any} node @param {RegExp} [names] set for a value of NAME_MAPS: the names to leave out
 * @param {boolean} [components] the node is the document's `components`
 * @returns {Generator<any>}
 */
export function* schemaNodes(node, names, components = false) {
  if (node === null || typeof node !== 'object') return;
  if (!names) yield node;
  for (const [key, value] of Object.entries(node)) {
    if ((names ?? DATA_KEYS).test(key)) continue;
    let inner = !names && Object.hasOwn(NAME_MAPS, key) ? NAME_MAPS[key] : undefined;
    if (components && key === 'responses') inner = NO_NAME;
    yield* schemaNodes(value, inner, !names && key === 'components');
  }
}

/** @param {any} schema @returns {any[]} the variants of its `oneOf` and `anyOf` */
const variantsOf = (schema) => [schema.oneOf, schema.anyOf].filter(Array.isArray).flat();

/**
 * What markBooleanTags writes, and checkBooleanTag and checkSwiftBooleanTags read: our own text.
 * The generators copy a description into the KDoc of the class and the comment of the Swift property.
 */
const BOOLEAN_TAG = (/** @type {unknown} */ value) => `Always ${value} in this variant.`;

/**
 * Says in the description of a required one-value boolean of a union's variant which value it has
 * (UL-799, UL-826). Both generators make it a plain boolean, so `{"readable": true}` without the ids
 * of a readable thread would read as the variant for `readable: false`. checkBooleanTag and
 * checkSwiftBooleanTags turn the description into a check. Outside a union nothing changes. Pure and
 * idempotent.
 *
 * @param {any} spec @returns {any}
 */
export function markBooleanTags(spec) {
  const out = structuredClone(spec);
  for (const { name, property } of booleanTags(out)) {
    const tag = BOOLEAN_TAG(property.enum[0]);
    if (property.description?.endsWith(tag)) continue;
    property.description = property.description ? `${property.description} ${tag}` : tag;
  }
  return out;
}

/**
 * Every schema a value of this one may have to match: through `$ref`s, `allOf`s and the variants of
 * nested unions, each once. Nothing is merged, so no part hides what another one says. The variants
 * of a nested union are not told from parts that always apply: readsAnyObject says there is one.
 *
 * @param {any} spec @param {any} schema @param {Set<any>} [seen] the schemas already visited
 * @returns {any[]}
 */
function partsOf(spec, schema, seen = new Set()) {
  if (!schema || seen.has(schema)) return [];
  seen.add(schema);
  if (schema.$ref) return partsOf(spec, directVariant(spec, schema), seen);
  const inner = [...(schema.allOf ?? []), ...variantsOf(schema)];
  return [schema, ...inner.flatMap((part) => partsOf(spec, part, seen))];
}

/**
 * @param {any[]} parts
 * @returns {boolean} a union is among them: its case `unknown` reads any object in both clients
 */
const readsAnyObject = (parts) => parts.some((part) => variantsOf(part).length > 0);

/** @param {any[]} parts @param {string} name @returns {any[]} every schema they give the property */
const declared = (parts, name) => parts.flatMap((part) => part.properties?.[name] ?? []);

/** @param {any[]} parts @returns {string[]} */
const requiredBy = (parts) => parts.flatMap((part) => part.required ?? []);

/** @param {any[]} parts of a property @returns {boolean[]} the values of its one-value booleans */
const onlyBooleans = (parts) =>
  parts.flatMap(({ enum: all = [] }) => {
    const values = all.filter((/** @type {any} */ value) => value !== null);
    return values.length === 1 && typeof values[0] === 'boolean' ? values : [];
  });

/** @param {any} spec @param {any} node @param {string} [at] @returns {string | undefined} its path */
function pathOf(spec, node, at = '#') {
  if (spec === node) return at;
  if (spec === null || typeof spec !== 'object') return undefined;
  for (const [key, value] of Object.entries(spec)) {
    const found = pathOf(value, node, `${at}/${key}`);
    if (found) return found;
  }
  return undefined;
}

/**
 * Throws when a variant of a union requires a one-value boolean booleanTags cannot see, so neither
 * client would check it (UL-826, UL-832): it comes through an `allOf`, a `$ref` of its own or a
 * nested union (which reads any object as `unknown`, so checks inside it do not help), or it can be
 * null. It needs no check beside a variant that allows only the same value, or that toldApart tells
 * apart. The fields a variant requires are not enough: an object may have those of both. What it
 * cannot prove, it refuses.
 *
 * @param {any} spec @param {any} union @param {{ name: string, variant: any }[]} seen its tags
 */
function refuseHiddenTags(spec, union, seen) {
  const all = variantsOf(union).map((schema) => ({ schema, parts: partsOf(spec, schema) }));
  const field = (/** @type {any[]} */ parts, /** @type {string} */ name) =>
    partsOf(spec, { allOf: declared(parts, name) });
  for (const { schema, parts } of all) {
    const variant = directVariant(spec, schema);
    for (const name of new Set(requiredBy(parts))) {
      const values = onlyBooleans(field(parts, name));
      if (values.length === 0) continue;
      if (seen.some((tag) => tag.variant === variant && tag.name === name)) continue;
      const clash = all.some(({ parts: other }) => {
        if (other === parts || toldApart(parts, other)) return false;
        const theirs = field(other, name);
        if (readsAnyObject(other) || readsAnyObject(theirs)) return true;
        return values.some((value) => !onlyBooleans(theirs).includes(value));
      });
      if (clash) {
        throw new Error(
          `${pathOf(spec, union)}: the clients cannot check the boolean ${name} of a variant, which comes through an allOf, a $ref or a nested union, or can be null: declare it in the variant itself, required and not nullable, or as a plain boolean if it can be both true and false (booleanTags)`,
        );
      }
    }
  }
}

/**
 * @param {any[]} a a variant with fields @param {any[]} b another variant
 * @returns {boolean} a never reads a value of b: b is not an object, or a requires a string enum and
 *   shares none of its values with b. Nothing proves it for a nested union.
 */
function toldApart(a, b) {
  if (readsAnyObject(b)) return false;
  if (b.some(({ type }) => type !== undefined && type !== 'object')) return true;
  if (readsAnyObject(a)) return false;
  return requiredBy(a).some((name) => {
    const [one, two] = [declared(a, name), declared(b, name)];
    return (
      one.length > 0 &&
      two.length > 0 &&
      [...one, ...two].every(isStringEnum) &&
      !one.some((x) => two.some((y) => x.enum.some((/** @type {any} */ v) => y.enum.includes(v))))
    );
  });
}

/** @param {any} spec @param {any} schema @returns {any} the variant, or the component it names */
const directVariant = (spec, schema) =>
  schema.$ref ? spec.components?.schemas?.[schema.$ref.slice(COMPONENT.length)] : schema;

/**
 * @param {any} spec
 * @returns {{ name: string, property: any, variant: any }[]} the booleans that tell variants apart
 */
function booleanTags(spec) {
  return [...schemaNodes(spec)].flatMap((node) => {
    const tags = directTags(spec, node);
    refuseHiddenTags(spec, node, tags);
    return tags;
  });
}

/**
 * @param {any} spec @param {any} union
 * @returns {{ name: string, property: any, variant: any }[]} the tags its variants declare themselves
 */
function directTags(spec, union) {
  return variantsOf(union).flatMap((schema) => {
    const variant = directVariant(spec, schema);
    return Object.entries(variant?.properties ?? {})
      .filter(
        ([name, property]) =>
          property.type === 'boolean' &&
          property.enum?.length === 1 &&
          !property.nullable &&
          variant.required?.includes(name),
      )
      .map(([name, property]) => ({ name, property, variant }));
  });
}

/**
 * Makes a generated Kotlin class refuse the other value of a boolean markBooleanTags marked, when
 * it is read (the union then tries its next variant) and when it is built. Idempotent; other files
 * are untouched. Throws when the class no longer has the expected shape.
 *
 * @param {string} source a generated Kotlin file @returns {string}
 */
export function checkBooleanTag(source) {
  if (source.includes(TAG_CHECK)) return source;
  const tags = [
    ...source.matchAll(/^ \* @param (\S+) (?:.* )?Always (true|false) in this variant\.$/gm),
  ];
  if (tags.length === 0) return source;
  if (source.split('\n) {\n').length !== 2) {
    throw new Error('a generated variant with a boolean tag has an unexpected shape');
  }
  const checks = tags.map(
    ([, name, value]) =>
      `        require(${name} == ${value}) { "${name} must be ${value} in this variant" }\n`,
  );
  return source.replace('\n) {\n', () => `\n) {\n${TAG_CHECK}${checks.join('')}    }\n`);
}

const TAG_CHECK = '    init {\n';

/**
 * Throws when fewer generated files check a boolean tag than the document has different variants
 * with one: checkBooleanTag finds them by their KDoc, which a generator upgrade can change.
 *
 * @param {any} spec the Kotlin generator's input @param {string[]} sources the processed models
 */
export function checkBooleanTagsPatched(spec, sources) {
  const variants = new Set(booleanTags(spec).map(({ variant }) => JSON.stringify(variant)));
  const patched = sources.filter((source) => source.includes(TAG_CHECK)).length;
  if (patched < variants.size) {
    throw new Error(
      `the document has ${variants.size} different variants told apart by a boolean, but only ${patched} generated Kotlin files check it (checkBooleanTag)`,
    );
  }
}

/**
 * Throws when fewer generated files have the variant `Unknown` than the document has different
 * unions: addUnknownVariant finds a union by its declaration, so a changed declaration would
 * otherwise pass unnoticed. The generator makes one class of unions with the same variants.
 * `ErrorParams` values are not counted: they are mapped to JsonPrimitive (generateKotlin).
 *
 * @param {any} spec the Kotlin generator's input @param {string[]} sources the processed models
 */
export function checkUnionsPatched(spec, sources) {
  const unions = new Set();
  const mapped = spec.components?.schemas?.ErrorParams?.additionalProperties;
  for (const node of schemaNodes(spec)) {
    if (node === mapped) continue;
    for (const variants of [node.oneOf, node.anyOf]) {
      if (Array.isArray(variants)) unions.add(JSON.stringify(variants));
    }
  }
  const patched = sources.filter((source) => source.includes('value class Unknown(')).length;
  if (patched < unions.size) {
    throw new Error(
      `the document has ${unions.size} different unions, but only ${patched} generated Kotlin files got the variant Unknown (addUnknownVariant)`,
    );
  }
}

/**
 * @typedef {{ operationId: string, method: string, path: string, property: string, required: boolean }}
 *   NullableField a field of a request body that may be null
 */

/**
 * The fields of request bodies that may be null (UL-879). In a request null and absent differ: null
 * clears a task's assignee, an absent field leaves it, and a required field must be there even when
 * it is null. Both clients leave a plain null out, so these fields get the type `Nullable`.
 *
 * Only a direct field of an inline JSON body can be patched. Null allowed anywhere else (a nested
 * object, a list, a union, a component, the body itself, another content type) throws: the API has
 * none today, and the clients would leave it out unnoticed.
 *
 * @param {any} spec the normalized document @returns {NullableField[]}
 */
export function nullableRequestFields(spec) {
  /** @type {NullableField[]} */
  const fields = [];
  for (const [path, item] of Object.entries(spec.paths ?? {})) {
    for (const [method, operation] of Object.entries(/** @type {any} */ (item) ?? {})) {
      const body = operation?.requestBody;
      if (!body) continue;
      const operationId = operation.operationId ?? `${method.toUpperCase()} ${path}`;
      const schema = body.content?.['application/json']?.schema;
      const patched = new Set();
      for (const [property, value] of Object.entries(schema?.properties ?? {})) {
        if (/** @type {any} */ (value).nullable !== true) continue;
        const required = schema.required?.includes(property) ?? false;
        fields.push({ operationId, method, path, property, required });
        patched.add(value);
      }
      const missed = reachableNodes(spec, body).find(
        (node) => node.nullable === true && !patched.has(node),
      );
      if (missed) {
        throw new Error(
          `${operationId}: ${pathOf(spec, missed)} may be null, but the clients can send null only in a direct field of an inline JSON body (nullableRequestFields)`,
        );
      }
    }
  }
  return fields;
}

/**
 * @param {any} spec @param {any} root @param {Set<any>} [seen]
 * @returns {any[]} every schema of the node, also through `$ref`s, each once
 */
function reachableNodes(spec, root, seen = new Set()) {
  for (const node of schemaNodes(root)) {
    if (seen.has(node)) continue;
    seen.add(node);
    if (typeof node.$ref !== 'string') continue;
    const target = node.$ref
      .split('/')
      .slice(1)
      .reduce((/** @type {any} */ at, /** @type {string} */ key) => at?.[key], spec);
    if (target && !seen.has(target)) reachableNodes(spec, target, seen);
  }
  return [...seen];
}

/** @param {NullableField} field @param {string} what @returns {Error} */
const notPatched = ({ operationId, property }, what) =>
  new Error(`${operationId}: the field ${property} may be null, but ${what}`);

/** @param {string} text @returns {string} the text as a regular expression */
const literal = (text) => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/**
 * Gives the fields of nullableRequestFields the type `Nullable` in the generated Kotlin models
 * (android/api/src/main/kotlin/app/mobile/json/Nullable.kt). kotlinx leaves out a property that is
 * null (`explicitNulls = false`); the wrapper itself is not null, so it is written:
 *
 *     val afterId: java.util.UUID?,            // required
 *     val assigneeId: java.util.UUID? = null,  // optional
 *
 * become `Nullable<…>` and `Nullable<…>? = null`. `@Contextual` moves to the type it is about.
 * Idempotent. Throws when a field is not where the generator puts it, and for a model that something
 * besides a request body uses: the generator makes one class of equal schemas, and an answer has plain
 * nulls.
 *
 * @param {NullableField[]} fields
 * @param {Record<string, string>} apis the generated APIs by file name
 * @param {Record<string, string>} models the generated models by file name
 * @returns {Record<string, string>} the models, patched
 */
export function patchKotlinNullable(fields, apis, models) {
  const out = { ...models };
  const methods = Object.values(apis).join('\n');
  for (const field of fields) {
    const { method, path, property, required } = field;
    const route = `@${method.toUpperCase()}("${path.replace(/^\//, '')}")`;
    const body = new RegExp(`^ *${literal(route)}\\n(?: *@.*\\n)* *suspend fun .*@Body \\w+: (\\w+)`, 'm');
    const type = body.exec(methods)?.[1];
    const file = `${type}.kt`;
    if (type === undefined || out[file] === undefined) {
      throw notPatched(field, `no generated Kotlin method sends it: ${route}`);
    }
    const name = new RegExp(`\\b${type}\\b`);
    const elsewhere =
      Object.entries(models).some(([other, source]) => other !== file && name.test(source)) ||
      methods
        .split('\n')
        .some((line) => / fun /.test(line) && name.test(line.replace(/@Body \w+: \w+/, '')));
    if (elsewhere) throw notPatched(field, `the Kotlin class ${type} is not only a request body`);
    const declaration = new RegExp(
      `^( *)(@Contextual )?(@SerialName\\(value = "${literal(property)}"\\))\\n( *val \\S+: )(.+?)(,?)$`,
      'm',
    );
    const [found, indent, contextual = '', serialName, val, declared, comma] =
      declaration.exec(out[file]) ?? [];
    const end = required ? '' : '? = null';
    if (found === undefined) throw notPatched(field, `${file} does not declare it as expected`);
    if (declared.startsWith(KOTLIN_NULLABLE) && declared.endsWith(`>${end}`)) continue;
    const plain = required ? '?' : '? = null';
    if (declared.startsWith(KOTLIN_NULLABLE) || !declared.endsWith(plain)) {
      throw notPatched(field, `${file} does not declare it as expected: ${declared}`);
    }
    const inner = declared.slice(0, -plain.length);
    out[file] = out[file].replace(
      found,
      () =>
        `${indent}${serialName}\n${val}${KOTLIN_NULLABLE}${contextual}${inner}>${end}${comma}`,
    );
  }
  return out;
}

const KOTLIN_NULLABLE = 'app.mobile.json.Nullable<';

/**
 * Applies dropEnumValuesLine, addUnknownVariant and checkBooleanTag to every generated Kotlin model,
 * patchKotlinNullable to all of them together, and checkNoAny to every API and model.
 * @param {any} spec the Kotlin generator's input
 */
function postProcessKotlin(spec) {
  const packageDir = join(root, KOTLIN_MODULE, 'src/main/kotlin', ...KOTLIN_PACKAGE.split('.'));
  const models = join(packageDir, 'models');
  const generated = readSources(models, '.kt');
  const apis = readSources(join(packageDir, 'apis'), '.kt');
  const patched = patchKotlinNullable(
    nullableRequestFields(spec),
    apis,
    Object.fromEntries(
      Object.entries(generated).map(([name, source]) => [
        name,
        checkBooleanTag(addUnknownVariant(dropEnumValuesLine(source))),
      ]),
    ),
  );
  for (const [name, source] of Object.entries(patched)) {
    if (source !== generated[name]) writeFileSync(join(models, name), source);
  }
  const sources = Object.values(patched);
  checkUnionsPatched(spec, sources);
  checkBooleanTagsPatched(spec, sources);
  for (const [name, source] of Object.entries({ ...apis, ...patched })) checkNoAny(name, source);
}

/** @param {string} dir @param {string} extension @returns {Record<string, string>} its files by name */
function readSources(dir, extension) {
  const names = readdirSync(dir).filter((name) => name.endsWith(extension));
  return Object.fromEntries(names.map((name) => [name, readFileSync(join(dir, name), 'utf8')]));
}

/**
 * The Swift twin of addUnknownVariant (UL-798): every generated `oneOf` enum gets the case
 * `unknown(OpenAPIObjectContainer)`, which keeps a JSON object none of the known variants reads.
 * Without it swift-openapi-generator throws `failedToDecodeOneOfSchema`, so one variant added to
 * the API later would fail the whole response (a list of citations, signed files, a task's
 * `thread`) in every installed app. The known variants are still tried first and in order, so
 * they read as before; anything but an object still fails. Idempotent; other code is untouched.
 *
 * @param {string} source a generated Swift file
 * @returns {string}
 */
export function addSwiftUnknownVariant(source) {
  return source.replace(SWIFT_ONE_OF, (match, indent, tries, error) => {
    if (tries.includes('self = .unknown(')) return match;
    const i = indent;
    return [
      `${i}/// An object none of the cases above reads: one added to the API after this build.`,
      `${i}${SWIFT_UNKNOWN_CASE}`,
      `${i}public init(from decoder: any Swift.Decoder) throws {`,
      `${i}    var errors: [any Swift.Error] = []`,
      tries +
        `${i}    do {`,
      `${i}        self = .unknown(try .init(from: decoder))`,
      `${i}        return`,
      `${i}    } catch {`,
      `${i}        errors.append(error)`,
      `${i}    }`,
      `${i}    throw Swift.DecodingError.failedToDecodeOneOfSchema(`,
      `${error}${i}    )`,
      `${i}}`,
      `${i}public func encode(to encoder: any Swift.Encoder) throws {`,
      `${i}    switch self {`,
      `${i}    case let .unknown(value):`,
      `${i}        try value.encode(to: encoder)`,
      '',
    ].join('\n');
  });
}

/**
 * The decoder and the start of the encoder of a generated `oneOf` without a discriminator.
 * Groups: the indentation, the attempts at the known variants, the arguments of the error.
 */
const SWIFT_ONE_OF = new RegExp(
  [
    String.raw`^( *)public init\(from decoder: any Swift\.Decoder\) throws \{\n`,
    String.raw`\1    var errors: \[any Swift\.Error\] = \[\]\n`,
    String.raw`((?:\1    .*\n)*?)`,
    String.raw`\1    throw Swift\.DecodingError\.failedToDecodeOneOfSchema\(\n`,
    String.raw`((?:\1        .*\n)*?)`,
    String.raw`\1    \)\n\1\}\n`,
    String.raw`\1public func encode\(to encoder: any Swift\.Encoder\) throws \{\n`,
    String.raw`\1    switch self \{\n`,
  ].join(''),
  'gm',
);

/** The case addSwiftUnknownVariant declares: our own text, whatever the generator writes. */
const SWIFT_UNKNOWN_CASE = 'case unknown(OpenAPIRuntime.OpenAPIObjectContainer)';

/**
 * Throws when a generated Swift union can still fail a response on a variant added later. The
 * expected count comes from the document, not from the generator's output: swift-openapi-generator
 * writes one enum per `oneOf` in the document (a `$ref` reuses its component's), so the files must
 * declare the case unknown exactly that often. A generator upgrade that changes the shape of its
 * unions (or renames `failedToDecodeOneOfSchema`) leaves them unpatched and fails here, even when
 * none is patched. A `oneOf` with a discriminator (`unknownOneOfDiscriminator`) fails too. An
 * `anyOf` is not checked: it is a struct of optional variants, and the API's are `ErrorParams` (a
 * string or a number) and error bodies, whose generic error variant reads any error (rule 4 of
 * normalizeSpec).
 *
 * @param {any} spec the Swift generator's input @param {string[]} sources the processed files
 */
export function checkSwiftUnionsPatched(spec, sources) {
  let unions = 0;
  for (const node of schemaNodes(spec)) if (Array.isArray(node.oneOf)) unions += 1;
  const patched = sources.reduce(
    (sum, source) => sum + source.split(SWIFT_UNKNOWN_CASE).length - 1,
    0,
  );
  if (patched !== unions) {
    throw new Error(
      `the document has ${unions} oneOf unions, but ${patched} generated Swift unions got the case unknown (addSwiftUnknownVariant)`,
    );
  }
  if (sources.some((source) => source.includes('unknownOneOfDiscriminator'))) {
    throw new Error('a oneOf with a discriminator has no case unknown yet (addSwiftUnknownVariant)');
  }
}

/** The comment of the decoder checkSwiftBooleanTags writes: our own text, one per struct. */
const SWIFT_TAG_CHECK =
  '/// Refuses the other value of a boolean that tells the variants of a union apart.';

/**
 * The Swift twin of checkBooleanTag (UL-826): a generated struct with a boolean markBooleanTags
 * marked gets a decoder that refuses the other value, so the union tries its next variant and the
 * order of the variants does not matter. The decoder is the one swift-openapi-generator itself
 * writes when it cannot leave it to the compiler, plus the check. The memberwise initializer still
 * takes either value: Swift could only crash there. Idempotent; other code is untouched. Throws when
 * a struct no longer has the expected shape.
 *
 * @param {string} source a generated Swift file @returns {string}
 */
export function checkSwiftBooleanTags(source) {
  const lines = source.split('\n');
  /**
   * The tags by the line their struct starts at.
   * @type {Map<number, { name: string, value: string }[]>}
   */
  const structs = new Map();
  lines.forEach((line, i) => {
    const [, indent, value] =
      /^( +)\/\/\/ (?:.* )?Always (true|false) in this variant\.$/.exec(line) ?? [];
    if (indent === undefined) return;
    let at = i + 1;
    while (lines[at]?.startsWith(`${indent}///`)) at += 1;
    // The same text in the comment of the initializer: its parameters repeat the descriptions.
    if (lines[at]?.startsWith(`${indent}public init(`)) return;
    const name = /^ +public var (\S+): Swift\.Bool$/.exec(lines[at] ?? '')?.[1];
    const outer = indent.slice(4);
    let start = i;
    while (start >= 0 && !new RegExp(`^${outer}\\S`).test(lines[start])) start -= 1;
    if (name === undefined || !lines[start]?.startsWith(`${outer}public struct `)) {
      throw new Error(`a generated Swift boolean tag has an unexpected shape: ${lines[at]?.trim()}`);
    }
    structs.set(start, [...(structs.get(start) ?? []), { name, value }]);
  });
  // From the last one, so the lines before it keep their numbers.
  for (const [start, tags] of [...structs].reverse()) {
    const outer = /^ */.exec(lines[start])?.[0] ?? '';
    const i = `${outer}    `;
    const body = lines.slice(start + 1, lines.indexOf(`${outer}}`, start));
    if (body.includes(`${i}${SWIFT_TAG_CHECK}`)) continue;
    const keys = body.indexOf(`${i}public enum CodingKeys: String, CodingKey {`);
    const properties = body
      .filter((line) => line.startsWith(`${i}public var `))
      .map((line) => /^ +public var (\S+): ([^\s{=]+?)(\?)?$/.exec(line));
    if (
      keys === -1 ||
      properties.includes(null) ||
      body.some((line) => line.startsWith(`${i}public init(from `))
    ) {
      throw new Error(
        `a generated Swift variant with a boolean tag has an unexpected shape: ${lines[start].trim()}`,
      );
    }
    const decoder = [
      `${i}${SWIFT_TAG_CHECK}`,
      `${i}public init(from decoder: any Swift.Decoder) throws {`,
      `${i}    let container = try decoder.container(keyedBy: CodingKeys.self)`,
      ...properties.map((property) => {
        const [, name, type, optional] = /** @type {RegExpExecArray} */ (property);
        const decode = optional ? 'decodeIfPresent' : 'decode';
        return `${i}    self.${name} = try container.${decode}(${type}.self, forKey: .${name})`;
      }),
      ...tags.flatMap(({ name, value }) => [
        `${i}    guard self.${name} == ${value} else {`,
        `${i}        throw Swift.DecodingError.dataCorruptedError(`,
        `${i}            forKey: .${name},`,
        `${i}            in: container,`,
        `${i}            debugDescription: "${name} must be ${value} in this variant"`,
        `${i}        )`,
        `${i}    }`,
      ]),
      `${i}}`,
    ];
    lines.splice(start + 1 + keys, 0, ...decoder);
  }
  return lines.join('\n');
}

/**
 * Throws unless as many generated Swift structs check a boolean tag as the document has variants with
 * one: checkSwiftBooleanTags finds them by a comment, which a generator upgrade can change. The
 * generator writes one struct per variant in the document (a `$ref` reuses its component's).
 *
 * @param {any} spec the Swift generator's input @param {string[]} sources the processed files
 */
export function checkSwiftBooleanTagsPatched(spec, sources) {
  const variants = new Set(booleanTags(spec).map(({ variant }) => variant)).size;
  const patched = sources.reduce(
    (sum, source) => sum + source.split(SWIFT_TAG_CHECK).length - 1,
    0,
  );
  if (patched !== variants) {
    throw new Error(
      `the document has ${variants} variants told apart by a boolean, but ${patched} generated Swift structs check it (checkSwiftBooleanTags)`,
    );
  }
}

/**
 * The Swift twin of patchKotlinNullable (UL-879): the fields get the type `Nullable`
 * (ios/Packages/APIClient/Sources/APIClient/Nullable.swift), in the property and in the initializer
 * of its struct. The compiler's encoder leaves out an Optional that is nil, and the generated
 * initializer gives even a required field the default nil:
 *
 *     afterId: Swift.String? = nil     // required: becomes Nullable<Swift.String>, without a default
 *     assigneeId: Swift.String? = nil  // optional: becomes Nullable<Swift.String>? = nil
 *
 * Idempotent. Throws when a field is not where the generator puts it.
 *
 * @param {NullableField[]} fields @param {Record<string, string>} files the generated files by name
 * @returns {Record<string, string>} the files, patched
 */
export function patchSwiftNullable(fields, files) {
  const out = { ...files };
  for (const field of fields) {
    const { method, path, property, required } = field;
    const pointer = `${path.replace(/^\//, '')}/${method.toUpperCase()}/requestBody/json/${property}`;
    // An object's own struct has the same comment as the property.
    const comment = `/// - Remark: Generated from \`#/paths/${pointer}\`.\n`;
    const declaration = new RegExp(`${literal(comment)}( *)public var (\\S+): (.+)$`, 'm');
    const file = Object.keys(out).find((name) => declaration.test(out[name]));
    if (file === undefined) throw notPatched(field, 'the generated Swift client has no such property');
    const source = out[file];
    const match = /** @type {RegExpExecArray} */ (declaration.exec(source));
    const [found, indent, name, declared] = match;
    const from = source.indexOf(`\n${indent}public init(`, match.index);
    const to = source.indexOf(') {\n', from);
    // The struct ends at the first line that is indented less.
    const outside = source.slice(match.index, from).search(new RegExp(`\\n {0,${indent.length - 1}}\\S`));
    if (from === -1 || to === -1 || outside !== -1) {
      throw notPatched(field, 'its Swift struct has no initializer after it');
    }
    const optional = required ? '' : '?';
    const nil = required ? '' : ' = nil';
    const parameters = source.slice(from, to);
    const parameter = (/** @type {string} */ text) =>
      new RegExp(`(?<=[ (])${literal(`${name}: ${text}`)}(?=,?$)`, 'gm');
    if (declared.startsWith('Nullable<') && declared.endsWith(`>${optional}`)) {
      if (parameters.match(parameter(`${declared}${nil}`))?.length === 1) continue;
    }
    if (
      declared.startsWith('Nullable<') ||
      !declared.endsWith('?') ||
      parameters.match(parameter(`${declared} = nil`))?.length !== 1
    ) {
      throw notPatched(field, `its Swift property has an unexpected shape: ${name}: ${declared}`);
    }
    const type = `Nullable<${declared.slice(0, -1)}>${optional}`;
    out[file] =
      source.slice(0, match.index) +
      found.slice(0, -declared.length) +
      type +
      source.slice(match.index + found.length, from) +
      parameters.replace(parameter(`${declared} = nil`), () => `${name}: ${type}${nil}`) +
      source.slice(to);
  }
  return out;
}

/**
 * Applies addSwiftUnknownVariant, checkSwiftBooleanTags and patchSwiftNullable to the generated Swift
 * files, then checks that no union and no boolean tag was missed.
 * @param {any} spec the Swift generator's input
 */
function postProcessSwift(spec) {
  const dir = join(root, SWIFT_OUTPUT);
  const generated = readSources(dir, '.swift');
  const patched = patchSwiftNullable(
    nullableRequestFields(spec),
    Object.fromEntries(
      Object.entries(generated).map(([name, source]) => [
        name,
        checkSwiftBooleanTags(addSwiftUnknownVariant(source)),
      ]),
    ),
  );
  for (const [name, source] of Object.entries(patched)) {
    if (source !== generated[name]) writeFileSync(join(dir, name), source);
  }
  const sources = Object.values(patched);
  checkSwiftUnionsPatched(spec, sources);
  checkSwiftBooleanTagsPatched(spec, sources);
}

/** @param {unknown} value @returns {unknown} */
function sortKeys(value) {
  if (Array.isArray(value)) return value.map(sortKeys);
  if (value === null || typeof value !== 'object') return value;
  return Object.fromEntries(
    Object.keys(value)
      .sort()
      .map((key) => [key, sortKeys(/** @type {Record<string, unknown>} */ (value)[key])]),
  );
}

/** @param {string} command @param {string[]} args @param {NodeJS.ProcessEnv} [env] */
function run(command, args, env = process.env) {
  console.log(`$ ${command} ${args.join(' ')}`);
  execFileSync(command, args, { cwd: root, env, stdio: 'inherit' });
}

/** @param {string} spec repo-relative path of the normalized document */
function generateSwift(spec) {
  const env = { ...process.env };
  if (!env.CI && !(env.DEVELOPER_DIR ?? '').includes('.app/Contents/Developer')) {
    env.DEVELOPER_DIR = '/Applications/Xcode.app/Contents/Developer';
  }
  mkdirSync(join(root, SWIFT_OUTPUT), { recursive: true });
  run(
    'swift',
    [
      'run',
      '--package-path',
      'ios/tools',
      'swift-openapi-generator',
      'generate',
      '--config',
      'ios/tools/openapi-generator-config.yaml',
      '--output-directory',
      SWIFT_OUTPUT,
      spec,
    ],
    env,
  );
}

/** @param {string} spec repo-relative path of the normalized document */
function generateKotlin(spec) {
  rmSync(join(root, KOTLIN_MODULE, 'src/main/kotlin', ...KOTLIN_PACKAGE.split('.')), {
    recursive: true,
    force: true,
  });
  const user =
    process.getuid && process.getgid ? ['--user', `${process.getuid()}:${process.getgid()}`] : [];
  run('docker', [
    'run',
    '--rm',
    ...user,
    '-v',
    `${root}:/work`,
    KOTLIN_GENERATOR_IMAGE,
    'generate',
    '-i',
    `/work/${spec}`,
    '-g',
    'kotlin',
    '-o',
    `/work/${KOTLIN_MODULE}`,
    '--library',
    'jvm-retrofit2',
    '--additional-properties',
    [
      'serializationLibrary=kotlinx_serialization',
      'useCoroutines=true',
      `packageName=${KOTLIN_PACKAGE}`,
      'enumPropertyNaming=UPPERCASE',
      'omitGradleWrapper=true',
      'useResponseAsReturnType=false',
      'generateOneOfAnyOfWrappers=true',
    ].join(','),
    // `ErrorParams` values are `string | number`. Swift decodes the union; the Kotlin generator
    // makes it a class with fields and fails on every error that has `params` (UL-493 found it on
    // the 426). kotlinx's JsonPrimitive holds either kind, so the inline schema maps to it.
    // Rule 5's JsonValue (any JSON) is a JsonElement, not `Any`.
    '--schema-mappings',
    `ErrorParams_value=kotlinx.serialization.json.JsonPrimitive,${JSON_VALUE}=kotlinx.serialization.json.JsonElement`,
    '--global-property',
    'apis,models,supportingFiles,modelTests=false,apiTests=false,modelDocs=false,apiDocs=false',
  ]);
}

/** @param {string[]} paths repo-relative @returns {string} `git status --porcelain` lines */
function drift(paths) {
  return execFileSync('git', ['status', '--porcelain', '--untracked-files=all', '--', ...paths], {
    cwd: root,
    encoding: 'utf8',
  }).trim();
}

/**
 * Reports a stale client. For the android workflow it also sets the step output `stale`: the
 * generation and its checks passed, only the commit is stale. A generation that failed threw before
 * this, so its files are not offered (UL-826).
 *
 * @param {string} changes @param {string | undefined} output the file of GITHUB_OUTPUT
 */
export function reportStale(changes, output) {
  console.error('Generated mobile API client is stale. Run `npm run gen:mobile` and commit:');
  console.error(changes);
  if (output) appendFileSync(output, 'stale=true\n');
}

function main() {
  const { values } = parseArgs({
    options: {
      platform: { type: 'string', default: 'all' },
      check: { type: 'boolean', default: false },
      spec: { type: 'string', default: 'openapi/openapi.json' },
    },
  });
  const platform = values.platform;
  if (!['ios', 'android', 'all'].includes(platform)) {
    console.error('gen-mobile: --platform must be ios, android or all');
    process.exit(2);
  }
  const normalized = 'openapi/openapi.mobile.json';
  const normalizedAndroid = 'openapi/openapi.mobile.android.json';
  const document = JSON.parse(readFileSync(join(root, values.spec), 'utf8'));
  // 3.1 has other forms for the same schemas (`const`, a list of types), which the rules here miss.
  if (!/^3\.0\./.test(document.openapi)) {
    throw new Error(`gen-mobile reads OpenAPI 3.0.x, but the document is ${document.openapi}`);
  }
  const spec = markBooleanTags(normalizeSpec(document));
  mkdirSync(dirname(join(root, normalized)), { recursive: true });
  writeFileSync(join(root, normalized), `${JSON.stringify(spec, null, 2)}\n`);
  console.log(`gen-mobile: ${relative(root, join(root, values.spec))} -> ${normalized}`);

  /** @type {string[]} */
  const outputs = [];
  if (platform !== 'android') {
    generateSwift(normalized);
    postProcessSwift(spec);
    outputs.push(SWIFT_OUTPUT);
  }
  if (platform !== 'ios') {
    const androidSpec = typeAnyValues(dropEmptyAnswers(flattenListParameters(spec)));
    writeFileSync(join(root, normalizedAndroid), `${JSON.stringify(androidSpec, null, 2)}\n`);
    generateKotlin(normalizedAndroid);
    postProcessKotlin(androidSpec);
    outputs.push(KOTLIN_MODULE);
  }

  if (values.check) {
    const changes = drift(outputs);
    if (changes) {
      reportStale(changes, process.env.GITHUB_OUTPUT);
      process.exit(1);
    }
    console.log(`gen-mobile: ${outputs.join(', ')} match the OpenAPI document`);
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) main();
