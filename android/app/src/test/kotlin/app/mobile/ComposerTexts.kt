package app.mobile

import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedViewModel

/** Texts without mentions, as most tests write them. */
fun FeedViewModel.send(text: String): Boolean = send(ComposerText(text))

fun FeedViewModel.setEditText(text: String) = setEditText(ComposerText(text))

fun FeedViewModel.saveEdit(text: String, reviewed: Int? = null): Boolean = saveEdit(ComposerText(text), reviewed)

fun FeedViewModel.sendEditAsNew(text: String): Boolean = sendEditAsNew(ComposerText(text))

/** What the field of [channelId] has while no edit is open. */
fun FeedViewModel.draftOf(channelId: String): String = composer(channelId).draft.text
