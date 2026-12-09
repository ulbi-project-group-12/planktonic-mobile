# Android app

Native Android client: Jetpack Compose, Gradle Kotlin DSL with a version catalog. This directory is
the skeleton from UL-490: an empty app that builds. Screens, the generated API client and sign-in
arrive with the later phase A tickets.

## Machine requirements

- **JDK 17 or newer**. Android Studio's bundled JBR works: on a Mac with Android Studio in
  `/Applications` and no `JAVA_HOME`, the Makefile uses it. Elsewhere set `JAVA_HOME`.
- **Android SDK** with the `android-37.1` platform and build tools 36.0.0
  (`sdkmanager "platforms;android-37.1" "build-tools;36.0.0"`, or Android Studio → SDK Manager). The
  Makefile looks in `$ANDROID_HOME`, else `~/Library/Android/sdk`, and writes the git-ignored
  `local.properties` for Gradle.
- Gradle itself is not needed: the wrapper (`./gradlew`) downloads the pinned 9.9.2 distribution and
  checks its SHA-256.
- GNU Make for the commands below (macOS and Linux ship it).

No Google Play account or signing key is needed: the release build is unsigned for now.

## Build

From the repository root:

```sh
pnpm android:build
```

or `make -C apps/android build`. The debug APK lands in `app/build/outputs/apk/debug/`.
`make -C apps/android check` is what CI runs: debug and release builds plus Android lint.

Without make (Windows), from this directory: `gradlew.bat :app:assembleDebug`. Android Studio can
open this directory as a project directly.

## Product name

The app never spells the product name. The launcher label and the application id (`app.<slug>`,
debug `app.<slug>.dev`) are read from `packages/config/product.ts` by `app/build.gradle.kts`, the
single source the `name-guard` check enforces. The Kotlin package is the neutral `app.mobile`.

## CI

The `android` job in `.github/workflows/ci.yml` runs `make -C apps/android check` on Ubuntu. It runs
only when a pull request touches `apps/android/`, `packages/contracts/`, the product name or the
workflow (`scripts/mobile-changed.mjs`), and on every push to `main`. It is not a required check.
