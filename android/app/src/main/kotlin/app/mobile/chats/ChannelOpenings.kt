package app.mobile.chats

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A conversation that the shell is to open: [slug] is its workspace and [asked] the place of the user's wish in the order
 * of all of them, see [ChannelOpenings.ask]. One that [yields] was no direct wish to go there (a channel just created): it
 * gives way to any newer wish, also to one that led nowhere yet. [isWanted] is asked last, when the shell takes it.
 * [onEnd] is told exactly once whether the shell shows the conversation.
 */
class ChannelOpening(
    val channelId: String,
    val signIn: Int,
    val slug: String,
    val asked: Int,
    val yields: Boolean = false,
    val isWanted: () -> Boolean = { true },
    /** The message to show there (UL-608); null opens the conversation as the list does. */
    val seq: Long? = null,
    /** The thread to open over it (UL-671). */
    val threadRootId: String? = null,
    private val onEnd: (isOpen: Boolean) -> Unit = {},
) {
    private var isEnded = false

    /** Older wishes for the same conversation: they end as this one does. */
    private val joined = mutableListOf<ChannelOpening>()

    internal fun isOfSamePlace(other: ChannelOpening) =
        channelId.equals(other.channelId, ignoreCase = true) && signIn == other.signIn && slug == other.slug

    internal fun join(older: ChannelOpening) {
        synchronized(this) { joined += older }
    }

    internal fun end(isOpen: Boolean) {
        val others = synchronized(this) {
            if (isEnded) return
            isEnded = true
            joined.toList()
        }
        onEnd(isOpen)
        others.forEach { it.end(isOpen) }
    }
}

/**
 * The one way by which a tapped notification, an accepted invitation, a new conversation and a new channel reach the
 * shell (UL-619): one opening waits at a time, and the wish that was asked last wins, whichever is ready first.
 */
class ChannelOpenings {
    private var asks = 0

    /** The newest wish that got as far as the shell. */
    private var won = 0

    /** The workspace in which a conversation was opened last, and the newest wish by then. */
    private var usedIn: String? = null
    private var usedAt = 0

    private val waitingState = MutableStateFlow<ChannelOpening?>(null)
    val waiting: StateFlow<ChannelOpening?> = waitingState.asStateFlow()

    private val shownState = MutableStateFlow<String?>(null)

    /** The conversation that the shell shows now, whoever opened it. */
    val shown: StateFlow<String?> = shownState.asStateFlow()

    /** The shell tells what it shows, after each change; null for another tab or the bare list. */
    fun show(channelId: String?) {
        shownState.value = channelId
    }

    fun isShown(channelId: String): Boolean = shownState.value.equals(channelId, ignoreCase = true)

    /** The user asks for something now: a conversation, another sheet, another place. */
    @Synchronized
    fun ask(): Int = ++asks

    /**
     * The user asks for a conversation that opens at once, from the list or as a saved message (UL-606): nothing asked for
     * before leads elsewhere, and the workspace [slug] on screen is the user's own.
     */
    @Synchronized
    fun go(slug: String?) {
        won = ++asks
        usedIn = slug
        usedAt = asks
    }

    /** A newer wish was ready before: this one is not to lead the user anywhere. */
    @Synchronized
    fun isOvertaken(asked: Int): Boolean = asked < won

    /** Nothing was asked for since the wish [asked]: the user is still where it was made. */
    @Synchronized
    fun isNewest(asked: Int): Boolean = asked == asks

    /** A conversation of [slug] was opened since the wish [asked]: that workspace is the user's own by now. */
    @Synchronized
    fun isAdopted(slug: String, asked: Int): Boolean = asked <= usedAt && usedIn == slug

    fun offer(opening: ChannelOpening) {
        val end = synchronized(this) {
            val former = waitingState.value
            when {
                !givesWay(opening) -> {
                    won = opening.asked
                    usedIn = opening.slug
                    usedAt = opening.asked
                    if (former?.isOfSamePlace(opening) == true) opening.join(former)
                    waitingState.value = opening
                    former?.takeUnless { it.isOfSamePlace(opening) }?.let { it to false }
                }
                former != null && former.isOfSamePlace(opening) -> {
                    former.join(opening)
                    null
                }
                // The newer wish led to the same conversation, and the user is still there.
                former == null && isShown(opening.channelId) -> opening to true
                else -> opening to false
            }
        }
        end?.let { (ended, isOpen) -> ended.end(isOpen) }
    }

    /** The shell opens the conversation now if this is true: checked again, since much may have come after the offer. */
    fun take(opening: ChannelOpening, signIn: Int?, slug: String?): Boolean {
        val isNewest = synchronized(this) {
            if (waitingState.value !== opening) return false
            waitingState.value = null
            !givesWay(opening)
        }
        val opens = isNewest && opening.signIn == signIn && opening.slug == slug && opening.isWanted()
        if (opens) show(opening.channelId)
        opening.end(opens)
        return opens
    }

    /** Whoever asked for it does not wait any more. */
    fun withdraw(opening: ChannelOpening) {
        waitingState.compareAndSet(opening, null)
        opening.end(false)
    }

    /** The sign-in is over. */
    fun clear() {
        val former = synchronized(this) {
            shownState.value = null
            waitingState.value.also { waitingState.value = null }
        }
        former?.end(false)
    }

    private fun givesWay(opening: ChannelOpening) = opening.asked < won || (opening.yields && opening.asked < asks)
}
