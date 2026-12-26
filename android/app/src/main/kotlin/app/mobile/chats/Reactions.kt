package app.mobile.chats

import app.mobile.data.local.Reaction

/** What the picker offers, the web's set in its order (`REACTION_EMOJIS`). */
val REACTION_EMOJIS = listOf("👍", "👎", "❤️", "😂", "🎉", "🙏", "👀", "🔥", "🚀", "✅", "❌", "🤔", "😮", "😢", "👏", "💯")

/**
 * The chips after the reader puts [emoji] ([on]) or takes it back (the web's `toggleReaction`). Putting what is
 * there and taking back what is not change nothing, as on the server.
 */
fun toggleReaction(chips: List<Reaction>, emoji: String, on: Boolean): List<Reaction> {
    val known = chips.firstOrNull { it.emoji == emoji }
    if ((known?.mine == true) == on) return chips
    if (known == null) return chips + Reaction(emoji, 1, mine = true)
    val count = known.count + if (on) 1 else -1
    return if (count > 0) chips.map { if (it === known) Reaction(emoji, count, mine = on) else it } else chips - known
}

/** Whether the reader has [emoji] here. */
fun List<Reaction>.has(emoji: String): Boolean = any { it.emoji == emoji && it.mine }

/** A chip without `mine`, which `reaction:changed` does not know. */
data class ReactionCount(val emoji: String, val count: Int)

/** `reaction:changed` (UL-247): somebody put or took back [emoji]; [counts] has every chip after it. */
data class ReactionChange(
    val channelId: String,
    val messageId: String,
    val actorId: String,
    val emoji: String,
    /** Whether the actor has [emoji], read together with the counts. */
    val actorReacted: Boolean,
    val counts: List<ReactionCount>,
)

internal fun List<Reaction>.counts(): List<ReactionCount> = map { ReactionCount(it.emoji, it.count) }

/** These chips, but [emoji] as [other] has it. */
internal fun List<Reaction>.keeping(emoji: String, other: List<Reaction>): List<Reaction> {
    val index = indexOfFirst { it.emoji == emoji }
    val kept = other.firstOrNull { it.emoji == emoji }
    val rest = filterNot { it.emoji == emoji }
    if (kept == null) return rest
    val place = if (index < 0) rest.size else index
    return rest.take(place) + kept + rest.drop(place)
}
