# iOS app tasks. Run from the repo root as `npm run ios:build`, or `make -C ios <target>`.
# GNU Make 3.81-safe (the macOS default). Paths may contain spaces: every path is quoted.
.DEFAULT_GOAL := build

# Not $(abspath ...): make functions split their argument on spaces, and checkouts live in paths
# such as "Mobile Documents".
REPO_ROOT := $(shell cd "$(CURDIR)/.." && pwd)
PRODUCT_SOURCE := $(REPO_ROOT)/packages/config/product.ts

# ---- toolchain ---------------------------------------------------------------------------------
# xcodebuild needs full Xcode. A Mac whose xcode-select points at the CommandLineTools exports
# DEVELOPER_DIR=/Library/Developer/CommandLineTools, so a plain `?=` would keep the wrong value:
# any value that is not an Xcode bundle is replaced. An Xcode path (a beta, say) or
# `make DEVELOPER_DIR=...` still wins. CI keeps the Xcode the runner selected.
ifndef CI
ifeq ($(findstring .app/Contents/Developer,$(DEVELOPER_DIR)),)
DEVELOPER_DIR := /Applications/Xcode.app/Contents/Developer
endif
export DEVELOPER_DIR
endif

# ---- where the project is generated ------------------------------------------------------------
# Outside CI the generated project lives outside the checkout: xcodebuild can hang for good in
# NSFileCoordinator on an .xcodeproj inside iCloud Drive while it syncs. The mirror recreates the
# repo layout through symlinks (ios/ entry by entry, plus packages/), so every relative path in
# project.yml resolves as it does in the repo. One mirror per checkout, keyed by its path, so two
# worktrees never share a project or derived data.
CHECKOUT_KEY := $(shell printf '%s' "$(REPO_ROOT)" | shasum | cut -c1-12)
IOS_DERIVED ?= $(HOME)/Library/Developer/Xcode/DerivedData/mobile-$(CHECKOUT_KEY)
ifdef CI
IOS_PROJECT_DIR ?= $(CURDIR)
else
IOS_MIRROR_ROOT ?= $(HOME)/Library/Developer/mobile-xcode/$(CHECKOUT_KEY)
IOS_PROJECT_DIR ?= $(IOS_MIRROR_ROOT)/ios
endif
IOS_PROJECT := $(IOS_PROJECT_DIR)/App.xcodeproj

# ---- environment -------------------------------------------------------------------------------
# One Xcode configuration per environment (UL-498, Config/*.xcconfig): Debug = dev (the api on this
# Mac), Staging, Release = prod. `make run CONFIGURATION=Staging APP_DOMAIN=example.com`.
CONFIGURATION ?= Debug
# The product domain staging and prod talk to. Never committed (docs/server-setup.md): pass it here
# or put `APP_DOMAIN = …` into the git-ignored Config/Local.xcconfig.
APP_DOMAIN ?=
# The simulator `make run` uses: a name or UDID. Empty: the booted one, else the newest iPhone.
IOS_SIMULATOR ?=

# CI builds for its own architecture only: the generic simulator destination compiles every file, the huge
# generated client too, once more for x86_64, and the Release build ran out of the job's time.
IOS_ARCHS ?= $(if $(CI),arm64)

# Simulator builds are ad-hoc signed (identity "-"): no Apple developer account is needed.
IOS_XCODEBUILD = xcodebuild -project "$(IOS_PROJECT)" -scheme App -derivedDataPath "$(IOS_DERIVED)" CODE_SIGN_IDENTITY=- CODE_SIGNING_ALLOWED=YES $(if $(APP_DOMAIN),APP_DOMAIN="$(APP_DOMAIN)") $(if $(IOS_ARCHS),ARCHS="$(IOS_ARCHS)")
IOS_APP = $(IOS_DERIVED)/Build/Products/$(CONFIGURATION)-iphonesimulator/App.app

.PHONY: build run test project product-config clean

# The product name and slug from packages/config/product.ts, as build settings (escaping and
# rules in the script).
product-config:
	@sh scripts/product-xcconfig.sh "$(PRODUCT_SOURCE)" Config/Product.xcconfig

project: product-config
	@if [ "$(IOS_PROJECT_DIR)" != "$(CURDIR)" ]; then \
		mkdir -p "$(IOS_PROJECT_DIR)"; \
		ln -sfn "$(REPO_ROOT)/packages" "$(IOS_PROJECT_DIR)/../packages"; \
		for f in "$(CURDIR)"/*; do \
			case "$$(basename "$$f")" in App.xcodeproj) continue ;; esac; \
			ln -sfn "$$f" "$(IOS_PROJECT_DIR)/$$(basename "$$f")"; \
		done; \
	fi
	cd "$(IOS_PROJECT_DIR)" && xcodegen generate --quiet

# Build for the simulator (Debug unless CONFIGURATION says otherwise). No simulator has to exist
# or boot. Then check that only Debug carries the ATS exception (scripts/check-ats.sh).
build: project
	$(IOS_XCODEBUILD) build -configuration "$(CONFIGURATION)" -destination "generic/platform=iOS Simulator"
	@sh scripts/check-ats.sh "$(IOS_APP)" "$(CONFIGURATION)"
	@sh scripts/check-privacy.sh "$(IOS_APP)"

# One command from a clean checkout to the app on screen: build, boot a simulator, install, launch.
run: build
	@sh scripts/run-simulator.sh "$(IOS_APP)" "$(IOS_SIMULATOR)"

# Package tests on the Mac, no simulator: the app logic (AppCore) and the generated API client
# (decodes packages/contracts/fixtures).
test:
	swift test --package-path Packages/AppCore
	swift test --package-path Packages/APIClient

clean:
	rm -rf "$(IOS_DERIVED)" "$(IOS_PROJECT)"
