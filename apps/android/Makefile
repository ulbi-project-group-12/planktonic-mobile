# Android app tasks. Run from the repo root as `pnpm android:build`, or `make -C apps/android <target>`.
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

.PHONY: build test check local-properties clean

# Gradle finds the SDK through the git-ignored local.properties.
local-properties:
	@printf 'sdk.dir=%s\n' "$(ANDROID_SDK)" > local.properties

# Debug APK: app/build/outputs/apk/debug/app-debug.apk
build: local-properties
	$(GRADLE) :app:assembleDebug

# The generated API client's tests (decode packages/contracts/fixtures).
test: local-properties
	$(GRADLE) :api:test

# What CI runs: the API client tests, both build types and Android lint (NewApi is an error).
check: local-properties
	$(GRADLE) :api:test :app:assembleDebug :app:assembleRelease :app:lintDebug

clean:
	$(GRADLE) clean
