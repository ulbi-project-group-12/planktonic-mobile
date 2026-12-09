// :app module. AGP 9 has built-in Kotlin: do not apply org.jetbrains.kotlin.android.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The product name and slug come from packages/config/product.ts (name-guard, D-35), so this file
// never spells the name and a rename stays a one-file change. Read through a provider so the
// configuration cache is invalidated when the file changes.
val productSource: String =
    providers.fileContents(rootProject.layout.projectDirectory.file("../../packages/config/product.ts"))
        .asText.get()

// Prettier writes single quotes, but keeps double quotes when that needs fewer escapes
// ("O'Brien Chat"), so both are read. The only escapes accepted are \' \" and \\; anything else
// (\n, \u…, a template literal, an expression) fails the build instead of producing a wrong name.
// apps/ios/scripts/product-xcconfig.sh reads the file by the same rules.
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

android {
    namespace = "app.mobile"
    // Compose UI 1.13 requires compileSdk 37.1.
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "app.$productIdSegment"
        minSdk { version = release(26) }
        targetSdk { version = release(36) }
        versionCode = 1
        versionName = "0.1.0"
        resValue("string", "app_name", androidStringResource(productDisplayName))
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        resValues = true
    }

    lint {
        // NewApi keeps minSdk honest; other issues stay warnings.
        error += "NewApi"
        abortOnError = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
}
