// Generated-only API module: src/main/kotlin is produced by `pnpm gen:mobile` (openapi-generator,
// scripts/gen-mobile.mjs). Only this build file and src/test are hand-written. Never hand-edit the
// generated sources.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.retrofit)
    api(libs.retrofit.kotlinx.serialization)
    api(libs.retrofit.scalars)
    api(libs.okhttp)
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
}

// The shared contract fixtures (packages/contracts/fixtures) are test resources.
sourceSets {
    test {
        resources.srcDir("../../../packages/contracts/fixtures")
    }
}
