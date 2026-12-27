package app.mobile.ui.feed

import app.mobile.chats.ThreadReply

/** Whether an open thread stays at its end, and how many new replies wait below a reader who is not there (UL-600). */
data class ThreadFollow(
    /** The reader is at the end: a new reply scrolls into view. */
    val following: Boolean = false,
    /** The newest reply that was on screen, or that the thread had when it opened: no news. */
    private val seen: Int? = null,
) {
    /** The list is at its end, or was scrolled [back]. New rows below take nobody away from the end. */
    fun moved(atEnd: Boolean, back: Boolean): ThreadFollow = when {
        atEnd -> copy(following = true)
        back -> copy(following = false)
        else -> this
    }

    /** The reader asked for the next page: they read on from where they are. */
    fun stay() = copy(following = false)

    /** The reader asked for the newest reply. */
    fun goToEnd() = copy(following = true)

    /** The thread is on screen as it is now. */
    fun shown(loadedThrough: Int, newestKnown: Int): ThreadFollow = when {
        seen == null -> copy(seen = newestKnown)
        following -> copy(seen = maxOf(seen, loadedThrough))
        else -> this
    }

    /** New replies that the reader has not come to. Own ones are none; whose one is that is not loaded, is not known. */
    fun newCount(replies: List<ThreadReply>, newestKnown: Int, readerId: String?): Int {
        if (seen == null || newestKnown <= seen) return 0
        return newestKnown - seen - replies.count { it.threadSeq > seen && it.authorId.equals(readerId, ignoreCase = true) }
    }
}
