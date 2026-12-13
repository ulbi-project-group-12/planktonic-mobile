# Android app tasks. Run from the repo root as `npm run android:build` / `npm run android:run`, or
# `make -C android <target>`.
# Without make (Windows): `gradlew.bat :app:assembleDebug` in this directory does the same build.
# GNU Make 3.81-safe. Paths may contain spaces: every path is quoted.
.DEFAULT_GOAL := build

# Gradle needs a JDK. A Mac with Android Studio but no Java on PATH uses the Studio's bundled JBR;
# an environment or command-line JAVA_HOME wins. CI sets JAVA_HOME through actions/setup-java.
ifndef CI
JAVA_HOME ?= /Applications/Android Studio.app/Contents/jbr/Contents/Home
export JAVA_HOME
endif

# Android SDK: ANDROID_HOME when set, else the Android Studio default on macOS.
ANDROID_SDK ?= $(if $(ANDROID_HOME),$(ANDROID_HOME),$(HOME)/Library/Android/sdk)

GRADLE = ./gradlew --console=plain

ADB = "$(ANDROID_SDK)/platform-tools/adb"
EMULATOR = "$(ANDROID_SDK)/emulator/emulator"
# The emulator `make run` starts when no device is connected: AVD=<name>, else the first one listed.
AVD ?= $(shell $(EMULATOR) -list-avds 2>/dev/null | head -n 1)

# Staging and release builds talk to staging.<domain> and app.<domain>; the domain is never in the
# repository. `make build-staging APP_DOMAIN=example.com` passes it to Gradle (app/build.gradle.kts).
ifdef APP_DOMAIN
export APP_DOMAIN
endif

.PHONY: build build-staging build-release run emulator test screenshots check local-properties clean

# Gradle finds the SDK through the git-ignored local.properties.
local-properties:
	@printf 'sdk.dir=%s\n' "$(ANDROID_SDK)" > local.properties

# Debug APK: app/build/outputs/apk/debug/app-debug.apk
build: local-properties
	$(GRADLE) :app:assembleDebug

# Staging (app.<slug>.staging, debug-signed) and the unsigned release (prod).
build-staging: local-properties
	$(GRADLE) :app:assembleStaging

build-release: local-properties
	$(GRADLE) :app:assembleRelease

# One command from nothing to the app on screen: starts an emulator when no device is connected,
# then installs the debug build (dev: the api from `pnpm dev`, at 10.0.2.2:3001) and opens it.
run: local-properties emulator
	$(GRADLE) :app:runDebug

emulator:
	@if [ -n "$$($(ADB) devices | sed -n '2,$$p' | grep -w device)" ]; then exit 0; fi; \
	if [ -z "$(AVD)" ]; then \
	  echo "No device connected and no emulator to start: create one in Android Studio (Device Manager)." >&2; exit 1; \
	fi; \
	echo "Starting the $(AVD) emulator"; \
	nohup $(EMULATOR) -avd "$(AVD)" >/dev/null 2>&1 & \
	$(ADB) wait-for-device; \
	until [ "$$($(ADB) shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 2; done

# The unit tests: the generated API client (decodes packages/contracts/fixtures) and the app.
test: local-properties
	$(GRADLE) :api:test :app:testDebugUnitTest

# Record the screenshot goldens (app/screenshots, UL-536) after an intended UI change; commit them.
screenshots: local-properties
	$(GRADLE) :app:recordRoborazziDebug

# What CI runs: the tests, all three build types and Android lint (NewApi and MissingTranslation
# are errors).
check: local-properties
	$(GRADLE) :api:test :app:testDebugUnitTest :app:assembleDebug :app:assembleStaging :app:assembleRelease :app:lintDebug

clean:
	$(GRADLE) clean
