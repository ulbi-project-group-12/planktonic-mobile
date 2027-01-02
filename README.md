# planktonic-mobile

Native apps of [planktonic](https://github.com/ulbi-project-group-12/planktonic): the iOS app
(SwiftUI) and the Android app (Kotlin, Jetpack Compose). They lived in planktonic as `apps/ios` and
`apps/android` until 2026-12-13 and moved here with their history, so that a web or API pull
request there no longer has to regenerate the Swift and Kotlin clients.

| Path                          | What                                                                       |
| ----------------------------- | -------------------------------------------------------------------------- |
| `ios/`                        | iOS app ([README](ios/README.md))                                          |
| `android/`                    | Android app ([README](android/README.md))                                  |
| `openapi/openapi.json`        | pinned copy of planktonic's OpenAPI document; `openapi/SOURCE` its commit  |
| `packages/contracts/fixtures` | response fixtures both clients' tests decode, copied from planktonic       |
| `packages/config/product.ts`  | product name and slug both apps read, copied from planktonic               |
| `scripts/gen-mobile.mjs`      | generates both API clients from `openapi/openapi.json`                     |
| `scripts/sync-api.mjs`        | copies the three items above out of a planktonic checkout                  |

The copied planktonic files keep their paths (`packages/…`). Paths the code comments mention that
are not in this repo (`packages/contracts/src/…`, `apps/api/…`, `apps/web/…`, `docs/…`, `pnpm dev`,
`check:cyrillic`, `name-guard`) are in planktonic.
Never edit the copied files here: change them in planktonic, then sync.

## API document

The apps talk to planktonic's API through clients generated from its OpenAPI document. This repo
holds a copy of that document, so a build never needs a planktonic checkout:

- The **sync-api** workflow (`.github/workflows/sync-api.yml`) runs every night and on demand
  (Actions → sync-api → Run workflow; a planktonic branch, tag or commit may be given, `main` by
  default). It exports the document from planktonic (`pnpm openapi:export`), copies the document,
  the fixtures and the product file, regenerates both clients, and opens a pull request
  `sync/api-<planktonic sha>`. When nothing changed it does nothing.
- If hand-written code uses an operation that changed, ci fails on that pull request: fix the app
  on the same branch.
- Locally, to try an API branch before it merges: in a planktonic checkout run
  `pnpm openapi:export`, then here
  `node scripts/sync-api.mjs --from <planktonic checkout> --sha <its commit> && npm run gen:mobile`.
- **No Docker for the Kotlin client**: push the branch and run the `android` workflow on it. When the
  committed client is stale, the run keeps the regenerated one as the `kotlin` artifact: replace
  `android/api/src/main/kotlin/app/mobile/api` and `android/api/.openapi-generator/FILES` with it.
  A generation that stopped with an error leaves no artifact: fix the error first.
- **Enums in responses are strings** (UL-778): the generated enums are closed, so a value added to
  the API would break every installed app. Compare with the values you know and always decide what
  an unknown one looks like: a general view, or left out. Requests keep their enums, and so does
  a field whose values are what tells the variants of a union apart (the AI limits of a 429). The
  rules are in `normalizeSpec` (`scripts/gen-mobile.mjs`).
- **Unions in Kotlin** (`oneOf`, `anyOf`, UL-782): a sealed interface with one wrapper class per
  variant, read in the document's order, plus `Unknown`, which keeps the JSON object no variant
  reads. A `when` over a union always decides what `Unknown` looks like, as for an unknown enum value.
  A known variant with a missing or wrong field is `Unknown` too. A variant told apart by a boolean
  (a task's `thread`) refuses the other value (UL-799), in Swift too (UL-826).
- **Null in requests** (UL-879): a field of a request body that may be null has the type `Nullable` in
  both clients, so "do not change" (absent) and "clear" (null) are different values. The type is written
  by hand beside the generated code. Null allowed in a nested object, a list, a union or a component of
  a request stops the generation: decide the rule for it first (`nullableRequestFields`).
- **Empty answers in Kotlin** (UL-815): a successful answer without any field returns `Unit` and its
  body is not read.
- **Any JSON in Kotlin** (UL-1018): a value without a type is a `JsonElement`, and an object without
  declared fields inside another one is a `Map<String, JsonElement>`. A method or a model property with
  `kotlin.Any` fails the generation: nothing could send or read it.

Regenerating needs macOS with Xcode for Swift and Docker for Kotlin (`scripts/gen-mobile.mjs`).
Nobody has to regenerate by hand: the workflow does both on GitHub's runners.

## Commands

Node 26 (`.nvmrc`); no `npm install` is needed, the scripts use Node built-ins only.

```sh
npm test                                   # the scripts' unit tests
npm run check:mobile -- --platform ios     # Swift client matches openapi/openapi.json
npm run check:mobile -- --platform android # Kotlin client matches it
make -C ios test && make -C ios build
make -C android check
```

## CI

One workflow per platform, each with path filters, so an Android change never waits for the macOS
runner and the other way round:

- `ios` (`.github/workflows/ios.yml`, macOS): Swift client check, package tests, Debug and Release
  simulator builds. Runs for `ios/`, the API document, `packages/`, the generator.
- `android` (`.github/workflows/android.yml`, Ubuntu): Kotlin client check, unit tests, all three
  build types, Android lint. Runs for `android/`, the API document, `packages/`, the generator.
- `scripts` (`.github/workflows/scripts.yml`): the scripts' tests, and that the pinned document is
  there.

## Releases

Tags, one prefix per platform, each guarded by a tag ruleset in `.github/rulesets/`:

- `android-vX.Y.Z` on `main`: uploads to Google Play's internal testing track
  (`.github/workflows/android-release.yml`, [docs/android-release.md](docs/android-release.md)).
- `ios-vX.Y.Z` on `main`: uploads to TestFlight (`.github/workflows/ios-release.yml`,
  [docs/ios-release.md](docs/ios-release.md)).

## Repository settings (lead)

- Settings → Actions → General → "Allow GitHub Actions to create and approve pull requests": on,
  or sync-api cannot open its pull requests.
- The tag rulesets `.github/rulesets/android-release-tags.json` and `ios-release-tags.json` (only an
  org admin creates `android-v*` / `ios-v*` tags), and the `play` environment with the Play
  secrets (docs/android-release.md), and the `testflight` environment with the App Store Connect
  key (docs/ios-release.md), before the first release from this repo.
