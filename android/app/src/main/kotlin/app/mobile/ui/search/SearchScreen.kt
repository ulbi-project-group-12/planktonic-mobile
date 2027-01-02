package app.mobile.ui.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.search.SearchFailure
import app.mobile.search.SearchHit
import app.mobile.search.SearchState
import app.mobile.ui.feed.OpenRequest
import app.mobile.ui.saved.channelLabel
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** What the reader does on the screen. */
internal data class SearchActions(
    val onType: (String) -> Unit = {},
    val onSubmit: () -> Unit = {},
    val onFilters: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onMore: () -> Unit = {},
    val onOpen: (OpenRequest) -> Unit = {},
)

/** The message search of the workspace on screen (UL-679). */
@Composable
fun SearchRoute(onOpen: (OpenRequest) -> Unit, viewModel: SearchViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val offer by viewModel.offer.collectAsStateWithLifecycle()
    var showsFilters by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(viewModel) {
        viewModel.show()
        onDispose { viewModel.hide() }
    }
    SearchScreen(
        state, viewModel.text, offer::nameOf,
        SearchActions(viewModel::type, viewModel::submit, { showsFilters = true }, viewModel::retry, viewModel::loadMore, onOpen),
        viewModel.list,
    )
    val current = state ?: return
    if (!showsFilters) return
    val authors by viewModel.authors.collectAsStateWithLifecycle()
    DisposableEffect(current.slug) {
        viewModel.showAuthors()
        onDispose { viewModel.hideAuthors() }
    }
    SearchFiltersSheet(current.slug, current.filters, offer, authors, viewModel::reloadAuthors, onApply = viewModel::applyFilters, onClose = { showsFilters = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SearchScreen(
    state: SearchState?,
    text: String,
    conversationName: (String) -> String?,
    actions: SearchActions,
    list: LazyListState = rememberLazyListState(),
) {
    val focus = LocalFocusManager.current
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { Text(stringResource(R.string.nav_search), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            actions = {
                val active = stringResource(R.string.search_filters_active)
                val isFiltered = state?.filters?.isEmpty == false
                IconButton(onClick = actions.onFilters, enabled = state != null, modifier = Modifier.semantics { if (isFiltered) stateDescription = active }) {
                    Icon(
                        painterResource(R.drawable.ic_filter_list),
                        contentDescription = stringResource(R.string.search_filters),
                        tint = if (isFiltered) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
        OutlinedTextField(
            value = text,
            onValueChange = actions.onType,
            singleLine = true,
            label = { Text(stringResource(R.string.search_field)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                focus.clearFocus()
                actions.onSubmit()
            }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        if (state == null) return@Column
        val hits = state.hits
        // Under the last row, so that the "New message" button never covers it.
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 96.dp)) {
            if (state.query.isEmpty()) {
                item(key = "prompt") { Hint(stringResource(R.string.search_prompt)) }
                return@LazyColumn
            }
            if (hits == null) {
                if (state.failure != null) {
                    item(key = "failed") { Failure(state, state.failure, actions.onRetry) }
                } else if (state.loading) {
                    item(key = "loading") { Loading() }
                }
                return@LazyColumn
            }
            if (hits.isEmpty() && !state.hasMore) {
                item(key = "empty") { Hint(stringResource(R.string.search_empty, state.query), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                return@LazyColumn
            }
            item(key = "header") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(stringResource(R.string.search_results, state.query), style = MaterialTheme.typography.titleSmall)
                    if (state.approximate) Text(stringResource(R.string.search_approximate, state.query), style = MaterialTheme.typography.bodySmall)
                }
            }
            items(hits, key = { it.id }) { hit ->
                Hit(hit, channelLabel(hit.kind, hit.channelName, conversationName(hit.channelId)), state.approximate, actions.onOpen)
                HorizontalDivider()
            }
            if (state.loadingMore) {
                item(key = "more-loading") { Loading() }
            } else if (state.hasMore) {
                item(key = "more") {
                    Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                        TextButton(onClick = actions.onMore, enabled = !state.loading && state.waitSeconds == null) { Text(stringResource(R.string.search_more)) }
                    }
                }
            }
            state.moreFailure?.let { failure ->
                item(key = "more-failed") { Problem(failureText(failure, state.waitSeconds, isMore = true)) }
            }
        }
    }
}

@Composable
private fun Hit(hit: SearchHit, channel: String, isApproximate: Boolean, onOpen: (OpenRequest) -> Unit) {
    val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(java.time.ZoneId.systemDefault()).format(hit.createdAt.toInstant())
    val edited = stringResource(R.string.feed_edited)
    val matches = hit.matchedWords
    val spokenMatches = if (matches.isEmpty()) "" else " " + stringResource(R.string.search_matches, matches.joinToString(", "))
    val spoken = "$channel. ${hit.authorName}, $date${if (hit.isEdited) ", $edited" else ""}. ${hit.shownFragments.joinToString("") { it.text }}$spokenMatches"
    // The pair of the theme, so the words keep their contrast in light and dark; bold as well, so that they are not told by colour alone.
    val marked = SpanStyle(color = MaterialTheme.colorScheme.onTertiaryContainer, background = MaterialTheme.colorScheme.tertiaryContainer, fontWeight = FontWeight.Bold)
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Box(Modifier.fillMaxWidth()) {
        @OptIn(ExperimentalLayoutApi::class)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(channel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text(hit.authorName, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (hit.isEdited) "$date ($edited)" else date, style = MaterialTheme.typography.labelSmall, color = quiet)
            }
            // Fragments are cut around the matches already. A similar message comes whole and has no match to hide.
            Text(hit.highlighted(marked), style = MaterialTheme.typography.bodyMedium, maxLines = if (isApproximate) 8 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
        }
        Box(
            Modifier.matchParentSize()
                .clickable(onClickLabel = stringResource(R.string.saved_open), role = Role.Button) { onOpen(OpenRequest(hit.channelId, hit.seq, hit.threadRootId)) }
                .semantics { contentDescription = spoken },
        )
    }
}

@Composable
private fun failureText(failure: SearchFailure, waitSeconds: Long?, isMore: Boolean): String = when {
    failure == SearchFailure.RATE_LIMITED && waitSeconds != null -> stringResource(R.string.error_rate_limited_seconds, waitSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    failure == SearchFailure.OFFLINE -> stringResource(R.string.error_offline)
    failure == SearchFailure.TIMEOUT -> stringResource(R.string.search_timeout)
    failure == SearchFailure.WORKSPACE_GONE -> stringResource(R.string.search_workspace_gone)
    else -> stringResource(if (isMore) R.string.search_more_failed else R.string.search_failed)
}

@Composable
private fun Failure(state: SearchState, failure: SearchFailure, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Problem(failureText(failure, state.waitSeconds, isMore = false))
        TextButton(onClick = onRetry, enabled = state.waitSeconds == null || failure == SearchFailure.WORKSPACE_GONE) {
            Text(stringResource(R.string.action_retry))
        }
    }
}

@Composable
private fun Problem(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
    )
}

@Composable
private fun Loading() {
    val label = stringResource(R.string.search_loading)
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.semantics { contentDescription = label })
    }
}
