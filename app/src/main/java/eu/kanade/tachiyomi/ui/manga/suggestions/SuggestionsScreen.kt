package eu.kanade.tachiyomi.ui.manga.suggestions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExploreOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.compose.stringResource
import eu.kanade.tachiyomi.data.suggestions.MangaSuggestion
import eu.kanade.tachiyomi.data.suggestions.SuggestionsParser
import eu.kanade.tachiyomi.data.suggestions.SuggestionsRepository
import eu.kanade.tachiyomi.data.suggestions.SuggestionsState
import eu.kanade.tachiyomi.ui.manga.MangaDetailsController
import eu.kanade.tachiyomi.ui.source.globalsearch.GlobalSearchController
import eu.kanade.tachiyomi.util.compose.LocalBackPress
import eu.kanade.tachiyomi.util.compose.LocalRouter
import eu.kanade.tachiyomi.util.compose.currentOrThrow
import eu.kanade.tachiyomi.util.isTablet
import eu.kanade.tachiyomi.util.view.withFadeTransaction
import kotlinx.coroutines.launch
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import yokai.i18n.MR
import yokai.presentation.AppBarType
import yokai.presentation.YokaiScaffold
import yokai.presentation.component.EmptyScreen

@Composable
fun SuggestionsScreen(
    mangaId: Long,
    mangaTitle: String,
    suggestionsRepository: SuggestionsRepository = remember { Injekt.get() },
) {
    val onBackPress = LocalBackPress.currentOrThrow
    val router = LocalRouter.currentOrThrow
    val scope = rememberCoroutineScope()

    var state by remember(mangaId) { mutableStateOf(SuggestionsState(isLoading = true)) }

    fun loadSuggestions(forceRefresh: Boolean) {
        scope.launch {
            state = state.copy(isLoading = true)
            state = suggestionsRepository.getSuggestions(
                mangaId = mangaId,
                mangaTitle = mangaTitle,
                forceRefresh = forceRefresh,
            )
        }
    }

    LaunchedEffect(mangaId) {
        loadSuggestions(forceRefresh = false)
    }

    fun openSuggestion(suggestion: MangaSuggestion) {
        scope.launch {
            val match = suggestionsRepository.findLibraryMatch(suggestion.title)
            if (match != null) {
                router.pushController(MangaDetailsController(match, true).withFadeTransaction())
            } else {
                router.pushController(GlobalSearchController(suggestion.title).withFadeTransaction())
            }
        }
    }

    YokaiScaffold(
        onNavigationIconClicked = onBackPress,
        title = if (mangaTitle.isNotBlank()) {
            stringResource(MR.strings.similar_to, mangaTitle)
        } else {
            stringResource(MR.strings.suggestions)
        },
        appBarType = AppBarType.SMALL,
        actions = {
            IconButton(
                onClick = { loadSuggestions(forceRefresh = true) },
                enabled = !state.isLoading,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(MR.strings.refresh),
                )
            }
        },
    ) { innerPadding ->
        when {
            state.isLoading && state.sections.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }

            state.sections.isEmpty() -> {
                EmptyScreen(
                    modifier = Modifier.padding(innerPadding),
                    image = Icons.Filled.ExploreOff,
                    message = stringResource(MR.strings.no_suggestions_found),
                    isTablet = isTablet(),
                )
            }

            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 104.dp),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = innerPadding.calculateTopPadding() + 8.dp,
                        bottom = innerPadding.calculateBottomPadding() + 16.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    state.sections.forEach { section ->
                        item(
                            key = "header|${section.provider}|${section.category}",
                            span = { GridItemSpan(maxLineSpan) },
                        ) {
                            Text(
                                text = "${section.provider} · ${section.category}",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp, bottom = 2.dp),
                            )
                        }

                        items(
                            items = section.items,
                            key = { "${section.provider}|${section.category}|${it.sourceUrl ?: it.title}" },
                        ) { suggestion ->
                            val inLibrary = SuggestionsParser.normalizeTitle(suggestion.title) in state.libraryTitles
                            SuggestionCard(
                                suggestion = suggestion,
                                inLibrary = inLibrary,
                                onClick = { openSuggestion(suggestion) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}
