package app.mobile.version

/**
 * A `major.minor.patch` app version, the shape the api accepts in `X-App-Version` and answers in
 * `minVersion` (APP_VERSION_PATTERN in packages/contracts/src/mobile.ts). Compared numerically:
 * 1.10.0 is newer than 1.9.0.
 */
data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        // Mirrors APP_VERSION_PATTERN: no leading zeros, at most 9 digits a part (fits an Int).
        private val PATTERN = Regex("""^(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})$""")

        /** The version, or null when [text] is not exactly `x.y.z`. */
        fun parse(text: String): AppVersion? =
            PATTERN.matchEntire(text)?.destructured?.let { (major, minor, patch) ->
                AppVersion(major.toInt(), minor.toInt(), patch.toInt())
            }
    }
}

/** The server's minimum for this app and where to get a newer one, as last known. */
data class MobileConfig(val minVersion: String, val storeUrl: String?)

/** The app is older than the server accepts: [storeUrl] is the store page, when the server has one. */
data class UpdateRequirement(val minVersion: AppVersion, val storeUrl: String?)

/**
 * Whether [current] must be updated before it may talk to the server. No known config (first launch
 * offline) or a minimum the app cannot read never blocks: the server still answers 426 on its own,
 * and that answer lands in the same config.
 */
fun updateRequirement(current: AppVersion, config: MobileConfig?): UpdateRequirement? {
    val minimum = config?.let { AppVersion.parse(it.minVersion) } ?: return null
    return if (current < minimum) UpdateRequirement(minimum, config.storeUrl) else null
}
