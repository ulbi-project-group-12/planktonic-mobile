# iOS app

Native iOS client: SwiftUI, Swift 6 with strict concurrency, an XcodeGen project. This directory is
the skeleton from UL-490: an empty app that builds. Screens, the generated API client and sign-in
arrive with the later phase A tickets.

## Machine requirements

- macOS with **Xcode 26 or newer** installed at `/Applications/Xcode.app` (another location: pass
  `DEVELOPER_DIR=/path/to/Xcode.app/Contents/Developer`). The Command Line Tools alone are not
  enough, and `xcode-select` may keep pointing at them: the Makefile picks the full Xcode for you.
- An iOS Simulator runtime (Xcode → Settings → Components). The build targets a generic simulator,
  so no particular device has to exist.
- **XcodeGen** 2.48 or newer: `brew install xcodegen`.
- GNU Make, which macOS ships.

No Apple developer account, certificate or provisioning profile is needed: simulator builds are
ad-hoc signed.

## Build

From the repository root:

```sh
pnpm ios:build
```

or `make -C apps/ios build`. It writes `Config/Product.xcconfig` (the product name and slug from
`packages/config/product.ts`), generates the Xcode project and builds the Debug app for the
simulator. `make -C apps/ios project` only generates the project; `make -C apps/ios clean` removes
it and the derived data.

## Where the project is generated

Outside CI the `.xcodeproj` is generated outside the checkout, in
`~/Library/Developer/mobile-xcode/<key>/apps/ios/App.xcodeproj`, with derived data in
`~/Library/Developer/Xcode/DerivedData/mobile-<key>` (`<key>` is a hash of the checkout path, so
worktrees do not collide). The reason: `xcodebuild` can hang for good on a project inside iCloud
Drive while it syncs. The generated directory mirrors this one through symlinks, so editing a file
in Xcode edits the file in the repository. Open that project in Xcode, or run `xed` on it. Never
commit a generated project: `*.xcodeproj` is git-ignored here.

In CI (`CI` set) the project is generated in place.

## Product name

The app never spells the product name. The display name and the bundle id (`app.<slug>`, Debug
`app.<slug>.dev`) come from `packages/config/product.ts`, the single source the `name-guard` check
enforces.

## CI

The `ios` job in `.github/workflows/ci.yml` runs `make -C apps/ios build` on a macOS runner. It runs
only when a pull request touches `apps/ios/`, `packages/contracts/`, the product name or the
workflow (`scripts/mobile-changed.mjs`), and on every push to `main`. It is not a required check.
