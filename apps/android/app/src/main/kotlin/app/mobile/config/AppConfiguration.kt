package app.mobile.config

/** The server a build talks to (UL-510): one per build type, see app/build.gradle.kts. */
enum class AppEnvironment(val id: String) {
    DEV("dev"),
    STAGING("staging"),
    PROD("prod");

    companion object {
        fun fromId(id: String): AppEnvironment =
            entries.firstOrNull { it.id == id } ?: error("unknown environment '$id'")
    }
}

/**
 * Where the app finds its api. Staging and prod derive the address from the product domain, which
 * the repository never holds (docs/server-setup.md): a build made without it is [DomainMissing]
 * and shows a configuration error rather than calling a guessed host.
 */
sealed interface AppConfiguration {
    val environment: AppEnvironment

    /** [apiBaseUrl] has no trailing slash, e.g. `https://staging.example.com`. */
    data class Ready(override val environment: AppEnvironment, val apiBaseUrl: String) : AppConfiguration

    data class DomainMissing(override val environment: AppEnvironment) : AppConfiguration

    companion object {
        /** Same hosts as the iOS app (apps/ios/Config): `staging.<domain>` and `app.<domain>`. */
        fun resolve(environment: AppEnvironment, domain: String, devApiUrl: String): AppConfiguration =
            when (environment) {
                AppEnvironment.DEV -> Ready(environment, devApiUrl.trimEnd('/'))
                AppEnvironment.STAGING, AppEnvironment.PROD ->
                    if (domain.isBlank()) {
                        DomainMissing(environment)
                    } else {
                        val host = if (environment == AppEnvironment.STAGING) "staging" else "app"
                        Ready(environment, "https://$host.${domain.trim()}")
                    }
            }
    }
}
