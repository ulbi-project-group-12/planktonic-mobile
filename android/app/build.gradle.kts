import java.time.Duration

// :app module. AGP 9 has built-in Kotlin: do not apply org.jetbrains.kotlin.android.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
    alias(libs.plugins.hilt)
    alias(libs.plugins.roborazzi)
}

// The product name and slug come from packages/config/product.ts (name-guard, D-35), so this file
// never spells the name and a rename stays a one-file change. Read through a provider so the
// configuration cache is invalidated when the file changes.
val productSource: String =
    providers.fileContents(rootProject.layout.projectDirectory.file("../packages/config/product.ts"))
        .asText.get()

// Prettier writes single quotes, but keeps double quotes when that needs fewer escapes
// ("O'Brien Chat"), so both are read. The only escapes accepted are \' \" and \\; anything else
// (\n, \u…, a template literal, an expression) fails the build instead of producing a wrong name.
// ios/scripts/product-xcconfig.sh reads the file by the same rules.
fun productConst(name: String): String {
    val literal = Regex("""^export const $name = (?:'((?:[^'\\]|\\['"\\])+)'|"((?:[^"\\]|\\['"\\])+)");$""", RegexOption.MULTILINE)
        .find(productSource) ?: error("cannot read $name from packages/config/product.ts (it must be one quoted string)")
    val body = literal.groupValues[1].ifEmpty { literal.groupValues[2] }
    return body.replace(Regex("""\\(.)"""), "$1")
}

// A string resource is not literal: aapt2 rejects a bare apostrophe, drops bare double quotes, and
// reads a backslash or a leading @ or ? as markup. Escape them so the label is the name as written.
fun androidStringResource(value: String): String =
    value.replace("\\", "\\\\").replace("'", "\\'").replace("\"", "\\\"")
        .replace(Regex("^([@?])"), "\\\\$1")

val productDisplayName = productConst("PRODUCT_DISPLAY_NAME")
// An application id segment must start with a letter and hold only letters, digits and underscores.
// The slug (lowercase letters, digits, hyphens; scripts/check-product-name.mjs) has its hyphens
// turned into underscores, and gets a leading "a" when it does not start with a letter, so "123-notes"
// becomes "a123_notes". A slug that is already valid keeps its id.
val productIdSegment = productConst("PRODUCT_SLUG").replace('-', '_')
    .let { if (it.first().isLetter()) it else "a$it" }

// The custom scheme GitHub returns to after sign-in (UL-514), one per environment like the
// application id: "app.<slug>" in release, ".staging" and ".dev" after it. A URI scheme allows
// letters, digits, "+", "-" and "." (RFC 3986), so the slug keeps its hyphens. The server's
// GITHUB_OAUTH_NATIVE_REDIRECT_URI for that environment must be "<scheme>:/oauth/github".
val oauthSchemeBase = "app." + productConst("PRODUCT_SLUG").lowercase()

fun com.android.build.api.dsl.ApplicationBuildType.oauthScheme(suffix: String) {
    val scheme = oauthSchemeBase + suffix
    manifestPlaceholders["oauthScheme"] = scheme
    buildConfigField("String", "OAUTH_REDIRECT_SCHEME", quoted(scheme))
}

// The three environments (UL-510) are the three build types, as on iOS (Debug, Staging, Release):
//
// - debug   → dev: the api from `pnpm dev` on this machine. The emulator reaches the host at 10.0.2.2,
//             so the default is http://10.0.2.2:3001 (API_PORT); `-PdevApiUrl=…` or DEV_API_URL
//             overrides it, for a phone on the same network for instance.
// - staging → https://staging.<domain>, installed next to the store app (`.staging` id).
// - release → prod, https://app.<domain>.
//
// The domain is never in the repository (docs/server-setup.md): pass `-PappDomain=example.com`, set
// APP_DOMAIN, or put `appDomain=…` in ~/.gradle/gradle.properties. Without it a staging or release
// build still builds (CI has no domain) and the app shows a configuration error instead of guessing.
val appDomain: String = providers.gradleProperty("appDomain")
    .orElse(providers.environmentVariable("APP_DOMAIN")).getOrElse("").trim()
require(appDomain.isEmpty() || Regex("""^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$""").matches(appDomain)) {
    "appDomain must be a lowercase host name such as example.com, got '$appDomain'"
}
// Sign in with Google (UL-529): the WEB OAuth client id of the Google Cloud project (Credential
// Manager's serverClientId; the Android client id only binds the package and signing key). Never in
// the repository: `-PgoogleWebClientId=…`, GOOGLE_WEB_CLIENT_ID, or ~/.gradle/gradle.properties.
// Without it the build has no Google button.
val googleWebClientId: String = providers.gradleProperty("googleWebClientId")
    .orElse(providers.environmentVariable("GOOGLE_WEB_CLIENT_ID")).getOrElse("").trim()
require(googleWebClientId.isEmpty() || Regex("""^[0-9A-Za-z_-]+\.apps\.googleusercontent\.com$""").matches(googleWebClientId)) {
    "googleWebClientId must be an OAuth client id ending in .apps.googleusercontent.com"
}
val devApiUrl: String = providers.gradleProperty("devApiUrl")
    .orElse(providers.environmentVariable("DEV_API_URL")).getOrElse("http://10.0.2.2:3001").trim()
require(Regex("""^https?://[^\s"\\]+$""").matches(devApiUrl)) { "devApiUrl must be an http(s) URL, got '$devApiUrl'" }

/*
 * Push (UL-520): the Firebase project's values, from Gradle properties or the environment, never
 * committed (no google-services.json). All empty: a build without push. The app id is per build type,
 * since each package (.dev, .staging, release) is its own Android app in the Firebase project.
 */
fun setting(property: String, variable: String): String =
    providers.gradleProperty(property).orElse(providers.environmentVariable(variable)).getOrElse("").trim()

val firebaseApiKey = setting("firebaseApiKey", "FIREBASE_API_KEY")
val firebaseProjectId = setting("firebaseProjectId", "FIREBASE_PROJECT_ID")
val firebaseSenderId = setting("firebaseSenderId", "FIREBASE_SENDER_ID")
require(firebaseApiKey.isEmpty() || Regex("""^[A-Za-z0-9_-]{20,100}$""").matches(firebaseApiKey)) { "firebaseApiKey is not a Firebase API key" }
require(firebaseProjectId.isEmpty() || Regex("""^[a-z][a-z0-9-]{4,40}$""").matches(firebaseProjectId)) { "firebaseProjectId is not a project id" }
require(firebaseSenderId.isEmpty() || Regex("""^[0-9]{1,20}$""").matches(firebaseSenderId)) { "firebaseSenderId must be the project number" }

/** `firebaseAppId` (release), `firebaseAppIdStaging`, `firebaseAppIdDev`; FIREBASE_APP_ID[_STAGING|_DEV]. */
fun firebaseAppId(buildType: String): String {
    val id = setting("firebaseAppId$buildType", "FIREBASE_APP_ID" + if (buildType.isEmpty()) "" else "_${buildType.uppercase()}")
    require(id.isEmpty() || Regex("""^1:[0-9]+:android:[0-9a-f]+$""").matches(id)) { "firebaseAppId$buildType is not a Firebase Android app id" }
    return id
}

/*
 * Play releases (UL-521, docs/android-release.md). CI passes the tag's version and the run number;
 * a local build keeps 0.1.0 (1). The upload key is a keystore file from CI's secrets; without it the
 * release build is unsigned, as before. Play App Signing holds the app signing key.
 */
val appVersionName = setting("versionName", "ANDROID_VERSION_NAME").ifEmpty { "0.1.0" }
require(Regex("""^(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})$""").matches(appVersionName)) {
    "versionName must be x.y.z (X-App-Version, UL-493), got '$appVersionName'"
}
val appVersionCode = setting("versionCode", "ANDROID_VERSION_CODE").ifEmpty { "1" }.toIntOrNull()
require(appVersionCode != null && appVersionCode in 1..2_100_000_000) { "versionCode must be a number from 1 to 2100000000" }
val uploadKeystore = setting("uploadKeystoreFile", "ANDROID_UPLOAD_KEYSTORE_FILE")

// App Links (UL-513): the host of the sign-in links in letters, the same web origin the build's api
// lives on. Without a domain (CI) or in the debug build (a local http server, which cannot verify)
// the filter names a host that cannot exist, so no link is ever routed to that build.
val noAppLinkHost = "app-links.invalid"

fun appLinkHost(subdomain: String) = if (appDomain.isEmpty()) noAppLinkHost else "$subdomain.$appDomain"

/** A Kotlin string literal for a BuildConfig field; the values above hold no quote or backslash. */
fun quoted(value: String) = "\"$value\""

android {
    namespace = "app.mobile"
    // Compose UI 1.13 requires compileSdk 37.1.
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "app.$productIdSegment"
        minSdk { version = release(26) }
        targetSdk { version = release(36) }
        versionCode = appVersionCode
        // Sent as X-App-Version and compared with the server's minimum (UL-493): kept x.y.z above.
        versionName = appVersionName
        resValue("string", "app_name", androidStringResource(productDisplayName))
        buildConfigField("String", "APP_DOMAIN", quoted(appDomain))
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", quoted(googleWebClientId))
        buildConfigField("String", "DEV_API_URL", quoted(devApiUrl))
        buildConfigField("String", "FIREBASE_API_KEY", quoted(firebaseApiKey))
        buildConfigField("String", "FIREBASE_PROJECT_ID", quoted(firebaseProjectId))
        buildConfigField("String", "FIREBASE_SENDER_ID", quoted(firebaseSenderId))
        manifestPlaceholders["appLinkHost"] = appLinkHost("app")
    }

    signingConfigs {
        if (uploadKeystore.isNotEmpty()) {
            create("upload") {
                storeFile = file(uploadKeystore)
                storePassword = System.getenv("ANDROID_UPLOAD_STORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_UPLOAD_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_UPLOAD_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            buildConfigField("String", "APP_ENVIRONMENT", quoted("dev"))
            buildConfigField("String", "FIREBASE_APP_ID", quoted(firebaseAppId("Dev")))
            manifestPlaceholders["appLinkHost"] = noAppLinkHost
            oauthScheme(".dev")
        }
        create("staging") {
            initWith(getByName("release"))
            applicationIdSuffix = ".staging"
            // No release key yet (UL-521): a staging build is signed with the debug key so it installs.
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            buildConfigField("String", "APP_ENVIRONMENT", quoted("staging"))
            buildConfigField("String", "FIREBASE_APP_ID", quoted(firebaseAppId("Staging")))
            manifestPlaceholders["appLinkHost"] = appLinkHost("staging")
            oauthScheme(".staging")
        }
        release {
            signingConfig = signingConfigs.findByName("upload")
            buildConfigField("String", "APP_ENVIRONMENT", quoted("prod"))
            buildConfigField("String", "FIREBASE_APP_ID", quoted(firebaseAppId("")))
            oauthScheme("")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
        resValues = true
    }

    androidResources {
        // Per-app language (Android 13+): the system settings list the locales the app has strings
        // for, read from res/ (values = en, see res/resources.properties; values-ru = ru).
        generateLocaleConfig = true
    }

    lint {
        // NewApi keeps minSdk honest; MissingTranslation keeps ru and en complete. Others stay warnings.
        error += listOf("NewApi", "MissingTranslation")
        abortOnError = true
        // Lint itself sometimes crashes on the first test file it reads ("Error while resolving …" in its
        // Kotlin analysis), and a rerun passes. Test sources ship nowhere, so only the app is checked.
        ignoreTestSources = true
    }

    sourceSets {
        // The shared contract fixtures (packages/contracts/fixtures), as in the :api tests.
        getByName("test").resources.srcDir("../../packages/contracts/fixtures")
    }

    testOptions {
        // Plain JVM unit tests: android.* calls return defaults instead of throwing.
        unitTests.isReturnDefaultValues = true
        // The screenshot tests (UL-536) render real resources under Robolectric.
        unitTests.isIncludeAndroidResources = true
        // A test that waits for ever fails the run instead of holding it unnoticed. CI takes about 16 minutes.
        unitTests.all { it.timeout = Duration.ofMinutes(20) }
    }
}

room {
    // Each schema version lands here; committed, so a later migration can be tested against it. The
    // Room plugin, not the bare KSP argument: with the argument, the debug, staging and release KSP
    // tasks write the same JSON files at once and one of them reads a half-written file.
    schemaDirectory("$projectDir/schemas")
}

// `make run`: install the debug build and open it on the running emulator or device.
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        val adb = sdkComponents.adb
        val applicationId = variant.applicationId
        tasks.register<Exec>("runDebug") {
            group = "install"
            description = "Installs the debug build and starts it on the connected device."
            dependsOn("installDebug")
            executable(adb.get().asFile.path)
            argumentProviders += CommandLineArgumentProvider {
                listOf("shell", "am", "start", "-W", "-n", "${applicationId.get()}/app.mobile.MainActivity")
            }
        }
    }
}

dependencies {
    implementation(project(":api"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.credentials)
    // Passkeys on Android 13 and older go through Google Play services (UL-533).
    implementation(libs.androidx.credentials.play.services)
    implementation(libs.googleid)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.material3.navigation.suite)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.compose.material3.adaptive.navigation3)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.work.runtime)
    implementation(libs.firebase.messaging)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.markdown)
    // Only its QR encoder is used (UL-717); the release build does not shrink, so all of it ships.
    implementation(libs.zxing.core)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    // createComposeRule() needs an empty activity in the debug manifest.
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
