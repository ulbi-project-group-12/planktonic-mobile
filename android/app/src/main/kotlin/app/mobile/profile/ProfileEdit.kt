package app.mobile.profile

import java.util.Locale

/** Name validation of packages/contracts/src/user.ts, checked before anything is sent. */
enum class NameProblem { TOO_SHORT, TOO_LONG, NULL_CHARACTER }

fun profileNameProblem(name: String): NameProblem? {
    val trimmed = name.trim()
    val length = trimmed.codePointCount(0, trimmed.length)
    return when {
        length < 2 -> NameProblem.TOO_SHORT
        length > 15 -> NameProblem.TOO_LONG
        trimmed.contains('\u0000') -> NameProblem.NULL_CHARACTER
        else -> null
    }
}

fun trimmedProfileName(name: String): String = name.trim()

// `Area/Location` with capitalised segments, as the web contract accepts; UTC is valid but is not
// in every platform catalog. Legacy one-word links such as EST stay out.
private val IANA_NAME = Regex("""^[A-Z][A-Za-z0-9_+-]*(?:/[A-Z][A-Za-z0-9_+-]*){1,2}$""")

fun isAcceptedTimeZone(zone: String): Boolean = zone == "UTC" || IANA_NAME.matches(zone)

/** The device's IANA catalog filtered to the api's shape, with the current zone kept selectable. */
fun acceptedTimeZones(ids: Array<String>, current: String? = null): List<String> =
    (ids.filter(::isAcceptedTimeZone) + "UTC" + listOfNotNull(current?.takeIf(::isAcceptedTimeZone))).distinct().sorted()

/** A language this version does not know still gets the platform's localized name when it has one. */
fun languageDisplayName(code: String, displayLocale: Locale = Locale.getDefault()): String {
    val localized = Locale.forLanguageTag(code).getDisplayLanguage(displayLocale)
    return localized.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) } ?: code
}
