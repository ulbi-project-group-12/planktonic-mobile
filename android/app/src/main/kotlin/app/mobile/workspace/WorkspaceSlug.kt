package app.mobile.workspace

/** WORKSPACE_SLUG_PATTERN and RESERVED_WORKSPACE_SLUGS in packages/contracts/src/workspace.ts. */
object WorkspaceSlug {
    private val PATTERN = Regex("""^[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?$""")
    private val RESERVED = setOf("create")
    const val NAME_MAX_LENGTH = 80

    fun isValid(slug: String): Boolean = PATTERN.matches(slug) && slug !in RESERVED

    /**
     * A slug suggested from the name, as the web does (slugify.ts): Russian letters transliterated,
     * everything but latin letters and digits turned into hyphens, at most 40 characters.
     */
    fun suggest(name: String): String =
        transliterate(name.lowercase())
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(40)
            .trimEnd('-')

    // Latin for the Russian lowercase alphabet U+0430..U+044F in order (hard and soft signs drop
    // out), and U+0451 separately. Code points, so this source stays free of Cyrillic (UL-457).
    private val LATIN = listOf(
        "a", "b", "v", "g", "d", "e", "zh", "z", "i", "y", "k", "l", "m", "n", "o", "p",
        "r", "s", "t", "u", "f", "kh", "ts", "ch", "sh", "shch", "", "y", "", "e", "yu", "ya",
    )

    internal fun transliterate(text: String): String = buildString {
        for (char in text) {
            when (char.code) {
                in 0x0430..0x044F -> append(LATIN[char.code - 0x0430])
                0x0451 -> append("yo")
                else -> append(char)
            }
        }
    }
}

/**
 * The token of an invitation link (`https://<host>/invite/<token>`), or of a bare pasted token. The
 * token is a secret (apps/api/src/core/logging/request-logging.ts): never log it.
 */
object InviteLink {
    private val TOKEN = Regex("""^[A-Za-z0-9_-]{16,256}$""")

    fun token(text: String): String? {
        val trimmed = text.trim()
        if (TOKEN.matches(trimmed)) return trimmed
        val path = trimmed.substringAfter("://", missingDelimiterValue = trimmed)
            .substringAfter('/', missingDelimiterValue = "")
            .substringBefore('?').substringBefore('#')
        val segments = path.split('/').filter { it.isNotEmpty() }
        val index = segments.indexOf("invite")
        val candidate = segments.getOrNull(index + 1)?.takeIf { index >= 0 && segments.size == index + 2 } ?: return null
        return candidate.takeIf(TOKEN::matches)
    }
}
