package eu.kanade.tachiyomi.data.suggestions

import kotlinx.serialization.Serializable

@Serializable
data class MangaSuggestion(
    val title: String,
    val category: String,
    val provider: String,
    val coverUrl: String? = null,
    val sourceUrl: String? = null,
)

@Serializable
data class SuggestionSection(
    val provider: String,
    val category: String,
    val items: List<MangaSuggestion>,
)

@Serializable
data class CachedSuggestions(
    val fetchedAt: Long,
    val sections: List<SuggestionSection>,
)

data class SuggestionsState(
    val isLoading: Boolean = false,
    val sections: List<SuggestionSection> = emptyList(),
    val flatItems: List<MangaSuggestion> = emptyList(),
    val libraryTitles: Set<String> = emptySet(),
)
