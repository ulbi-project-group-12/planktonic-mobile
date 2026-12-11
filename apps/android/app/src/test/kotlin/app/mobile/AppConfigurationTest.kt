package app.mobile

import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import org.junit.Assert.assertEquals
import org.junit.Test

class AppConfigurationTest {
    @Test
    fun devUsesTheLocalApiWithoutATrailingSlash() {
        assertEquals(
            AppConfiguration.Ready(AppEnvironment.DEV, "http://10.0.2.2:3001"),
            AppConfiguration.resolve(AppEnvironment.DEV, "", "http://10.0.2.2:3001/"),
        )
    }

    @Test
    fun stagingAndProdDeriveTheirHostFromTheDomain() {
        assertEquals(
            AppConfiguration.Ready(AppEnvironment.STAGING, "https://staging.example.com"),
            AppConfiguration.resolve(AppEnvironment.STAGING, "example.com", "http://ignored"),
        )
        assertEquals(
            AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com"),
            AppConfiguration.resolve(AppEnvironment.PROD, "example.com", "http://ignored"),
        )
    }

    @Test
    fun stagingAndProdWithoutADomainNeverGuessAHost() {
        assertEquals(
            AppConfiguration.DomainMissing(AppEnvironment.STAGING),
            AppConfiguration.resolve(AppEnvironment.STAGING, "", "http://10.0.2.2:3001"),
        )
        assertEquals(
            AppConfiguration.DomainMissing(AppEnvironment.PROD),
            AppConfiguration.resolve(AppEnvironment.PROD, "  ", "http://10.0.2.2:3001"),
        )
    }

    @Test
    fun environmentIdsMatchTheBuildTypes() {
        assertEquals(AppEnvironment.DEV, AppEnvironment.fromId("dev"))
        assertEquals(AppEnvironment.STAGING, AppEnvironment.fromId("staging"))
        assertEquals(AppEnvironment.PROD, AppEnvironment.fromId("prod"))
    }

    @Test
    fun theBuildConfigOfThisVariantResolves() {
        // The debug unit tests run against the debug BuildConfig: the dev environment.
        assertEquals(AppEnvironment.DEV, AppEnvironment.fromId(BuildConfig.APP_ENVIRONMENT))
    }
}
