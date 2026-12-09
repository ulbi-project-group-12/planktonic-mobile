pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

// A neutral name: the product name lives only in packages/config/product.ts (name-guard, D-35).
rootProject.name = "mobile"

include(":api")
include(":app")
