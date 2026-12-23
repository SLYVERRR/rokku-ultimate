package eu.kanade.tachiyomi.data.suggestions

import android.content.Context
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.data.track.TrackManager
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.SourceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import yokai.domain.manga.interactor.GetManga
import yokai.domain.track.interactor.GetTrack
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class SuggestionsRepository(
    private val context: Context,
    networkHelper: NetworkHelper = Injekt.get(),
    private val json: Json = Injekt.get(),
    private val getTrack: GetTrack = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val sourceManager: SourceManager = Injekt.get(),
) {
    private val client: OkHttpClient = networkHelper.client.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val cacheDir: File by lazy {
        File(context.cacheDir, "suggestions_cache").apply { mkdirs() }
    }

    private val memoryCache = ConcurrentHashMap<Long, CachedSuggestions>()

    suspend fun getSuggestions(
        mangaId: Long,
        mangaTitle: String? = null,
        forceRefresh: Boolean = false,
    ): SuggestionsState = withContext(Dispatchers.IO) {
        val manga = getManga.awaitById(mangaId)
        val title = manga?.title?.takeIf { it.isNotBlank() } ?: mangaTitle.orEmpty()
        if (title.isBlank()) {
            return@withContext SuggestionsState(isLoading = false)
        }

        val libraryTitles = getLibraryTitleSet()
        val now = System.currentTimeMillis()

        if (!forceRefresh) {
            val cached = readCache(mangaId, now)
            if (cached != null) {
                return@withContext SuggestionsState(
                    isLoading = false,
                    sections = cached.sections,
                    flatItems = SuggestionsParser.flattenAndDeduplicate(cached.sections, title),
                    libraryTitles = libraryTitles,
                )
            }
        }

        val tracks = getTrack.awaitAllByMangaId(mangaId)
        val trackedIds = tracks
            .filter { it.media_id > 0L }
            .associate { it.sync_id to it.media_id }
        val sourceName = manga?.source?.let { sourceManager.get(it)?.name }.orEmpty()
        val mangaUrl = manga?.url

        val sections = coroutineScope {
            val anilistDeferred = async {
                safeFetch("AniList") {
                    fetchAnilist(title, trackedIds[TrackManager.ANILIST])
                }
            }
            val mangaUpdatesDeferred = async {
                safeFetch("MangaUpdates") {
                    fetchMangaUpdates(title, trackedIds[TrackManager.MANGA_UPDATES])
                }
            }
            val jikanDeferred = async {
                safeFetch("MyAnimeList") {
                    fetchJikan(title, trackedIds[TrackManager.MYANIMELIST])
                }
            }
            val mangaDexDeferred = async {
                if (sourceName.contains("mangadex", ignoreCase = true) && !mangaUrl.isNullOrBlank()) {
                    safeFetch("MangaDex") {
                        fetchMangaDex(mangaUrl)
                    }
                } else {
                    emptyList()
                }
            }

            awaitAll(anilistDeferred, mangaUpdatesDeferred, jikanDeferred, mangaDexDeferred)
                .flatten()
                .filter { it.items.isNotEmpty() }
        }

        if (sections.isNotEmpty()) {
            val entry = CachedSuggestions(fetchedAt = now, sections = sections)
            writeCache(mangaId, entry)
        }

        SuggestionsState(
            isLoading = false,
            sections = sections,
            flatItems = SuggestionsParser.flattenAndDeduplicate(sections, title),
            libraryTitles = libraryTitles,
        )
    }

    suspend fun findLibraryMatch(title: String): Manga? {
        val want = SuggestionsParser.normalizeTitle(title)
        if (want.isEmpty()) return null
        return getManga.awaitFavorites().firstOrNull {
            SuggestionsParser.normalizeTitle(it.title) == want
        }
    }

    private suspend fun getLibraryTitleSet(): Set<String> {
        return getManga.awaitFavorites()
            .map { SuggestionsParser.normalizeTitle(it.title) }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private suspend fun safeFetch(
        provider: String,
        block: suspend () -> List<SuggestionSection>,
    ): List<SuggestionSection> {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Failed fetching suggestions from $provider" }
            emptyList()
        }
    }

    private suspend fun fetchAnilist(title: String, remoteId: Long?): List<SuggestionSection> {
        val bodyJson = if (remoteId != null) {
            buildJsonObject {
                put("query", ANILIST_BY_ID_QUERY)
                put(
                    "variables",
                    buildJsonObject {
                        put("id", remoteId.toInt())
                    },
                )
            }
        } else {
            buildJsonObject {
                put("query", ANILIST_BY_SEARCH_QUERY)
                put(
                    "variables",
                    buildJsonObject {
                        put("search", title)
                    },
                )
            }
        }

        val request = Request.Builder()
            .url(ANILIST_ENDPOINT)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val body = client.newCall(request).await().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }

        val items = SuggestionsParser.parseAnilistResponse(
            json = json,
            body = body,
            searchFilter = if (remoteId == null) title else null,
            excludeTitle = title,
        )
        return if (items.isNotEmpty()) {
            listOf(SuggestionSection(PROVIDER_ANILIST, CATEGORY_COMMUNITY, items))
        } else {
            emptyList()
        }
    }

    private suspend fun fetchMangaUpdates(title: String, remoteId: Long?): List<SuggestionSection> {
        val seriesId = remoteId?.toString() ?: searchMangaUpdatesSeriesId(title) ?: return emptyList()
        val request = Request.Builder()
            .url("$MANGAUPDATES_ENDPOINT/series/$seriesId")
            .get()
            .build()

        val body = client.newCall(request).await().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }

        return SuggestionsParser.parseMangaUpdatesSeriesResponse(
            json = json,
            body = body,
            excludeTitle = title,
        )
    }

    private suspend fun searchMangaUpdatesSeriesId(title: String): String? {
        val payload = buildJsonObject {
            put("search", title)
            put("stype", "title")
        }
        val request = Request.Builder()
            .url("$MANGAUPDATES_ENDPOINT/series/search")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val body = client.newCall(request).await().use { response ->
            if (!response.isSuccessful) return null
            response.body.string()
        }

        return SuggestionsParser.parseMangaUpdatesSearchResponse(json, body, title)
    }

    private suspend fun fetchJikan(title: String, remoteId: Long?): List<SuggestionSection> {
        val malId = remoteId?.toString() ?: searchJikanMangaId(title) ?: return emptyList()
        val request = Request.Builder()
            .url("$JIKAN_ENDPOINT/manga/$malId/recommendations")
            .get()
            .build()

        val body = client.newCall(request).await().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }

        val items = SuggestionsParser.parseJikanRecommendationsResponse(
            json = json,
            body = body,
            excludeTitle = title,
        )
        return if (items.isNotEmpty()) {
            listOf(SuggestionSection(PROVIDER_MAL, CATEGORY_COMMUNITY, items))
        } else {
            emptyList()
        }
    }

    private suspend fun searchJikanMangaId(title: String): String? {
        val encoded = URLEncoder.encode(title, Charsets.UTF_8.name())
        val request = Request.Builder()
            .url("$JIKAN_ENDPOINT/manga?q=$encoded&limit=5")
            .get()
            .build()

        val body = client.newCall(request).await().use { response ->
            if (!response.isSuccessful) return null
            response.body.string()
        }

        return SuggestionsParser.parseJikanSearchResponse(json, body, title)
    }

    private suspend fun fetchMangaDex(mangaUrl: String): List<SuggestionSection> {
        val uuid = SuggestionsParser.extractMangaDexUuid(mangaUrl) ?: return emptyList()
        val similarRequest = Request.Builder()
            .url("$SIMILAR_MANGA_API$uuid.json")
            .get()
            .build()

        val similarBody = client.newCall(similarRequest).await().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }

        val ids = SuggestionsParser.parseSimilarMangaIds(json, similarBody)
        if (ids.isEmpty()) return emptyList()

        val urlBuilder = "$MANGADEX_API/manga".toHttpUrlOrNull()?.newBuilder() ?: return emptyList()
        ids.take(20).forEach { urlBuilder.addQueryParameter("ids[]", it) }
        urlBuilder.addQueryParameter("includes[]", "cover_art")
        urlBuilder.addQueryParameter("limit", ids.size.coerceAtMost(20).toString())

        val batchRequest = Request.Builder()
            .url(urlBuilder.build())
            .get()
            .build()

        val batchBody = client.newCall(batchRequest).await().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }

        val items = SuggestionsParser.parseMangaDexBatchResponse(json, batchBody)
        return if (items.isNotEmpty()) {
            listOf(SuggestionSection(PROVIDER_MANGADEX, CATEGORY_SIMILAR, items))
        } else {
            emptyList()
        }
    }

    private fun readCache(mangaId: Long, now: Long): CachedSuggestions? {
        memoryCache[mangaId]?.let { cached ->
            if (now - cached.fetchedAt < CACHE_TTL_MS && cached.sections.isNotEmpty()) {
                return cached
            }
            memoryCache.remove(mangaId)
        }

        val file = File(cacheDir, "$mangaId.json")
        if (!file.exists()) return null
        return try {
            val cached = json.decodeFromString<CachedSuggestions>(file.readText())
            if (now - cached.fetchedAt < CACHE_TTL_MS && cached.sections.isNotEmpty()) {
                memoryCache[mangaId] = cached
                cached
            } else {
                file.delete()
                null
            }
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    private fun writeCache(mangaId: Long, entry: CachedSuggestions) {
        memoryCache[mangaId] = entry
        try {
            File(cacheDir, "$mangaId.json").writeText(json.encodeToString(entry))
        } catch (e: Exception) {
            Logger.w(e) { "Failed writing suggestions cache for mangaId=$mangaId" }
        }
    }

    companion object {
        internal const val PROVIDER_ANILIST = "AniList"
        internal const val PROVIDER_MANGAUPDATES = "MangaUpdates"
        internal const val PROVIDER_MAL = "MyAnimeList"
        internal const val PROVIDER_MANGADEX = "MangaDex"

        internal const val CATEGORY_COMMUNITY = "Community recommendations"
        internal const val CATEGORY_SIMILAR = "Similar titles"

        private const val ANILIST_ENDPOINT = "https://graphql.anilist.co/"
        private const val MANGAUPDATES_ENDPOINT = "https://api.mangaupdates.com/v1"
        private const val JIKAN_ENDPOINT = "https://api.jikan.moe/v4"
        private const val SIMILAR_MANGA_API = "https://api.similarmanga.com/similar/"
        private const val MANGADEX_API = "https://api.mangadex.org"
        internal const val MANGADEX_COVER_CDN = "https://uploads.mangadex.org"

        private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private const val ANILIST_REC_FIELDS = """
            recommendations(sort: [RATING_DESC], perPage: 25) {
              edges {
                node {
                  mediaRecommendation {
                    countryOfOrigin
                    title { romaji english native }
                    synonyms
                    coverImage { large }
                    siteUrl
                  }
                }
              }
            }
        """

        private const val ANILIST_BY_ID_QUERY = """
            query Recommendations(${'$'}id: Int!) {
              Page {
                media(id: ${'$'}id, type: MANGA) {
                  $ANILIST_REC_FIELDS
                }
              }
            }
        """

        private const val ANILIST_BY_SEARCH_QUERY = """
            query Recommendations(${'$'}search: String!) {
              Page {
                media(search: ${'$'}search, type: MANGA) {
                  title { romaji english native }
                  synonyms
                  $ANILIST_REC_FIELDS
                }
              }
            }
        """
    }
}

internal object SuggestionsParser {
    private val nonAlnumRegex = Regex("[^a-z0-9\\s]+")
    private val whitespaceRegex = Regex("\\s+")
    private val uuidRegex = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    fun normalizeTitle(raw: String): String {
        return raw.lowercase()
            .replace(nonAlnumRegex, " ")
            .replace(whitespaceRegex, " ")
            .trim()
    }

    fun extractMangaDexUuid(mangaUrl: String): String? {
        return uuidRegex.find(mangaUrl)?.value
    }

    fun parseAnilistResponse(
        json: Json,
        body: String,
        searchFilter: String? = null,
        excludeTitle: String? = null,
    ): List<MangaSuggestion> {
        val root = json.parseToJsonElement(body).jsonObject
        val mediaList = root["data"]?.asObjectOrNull()
            ?.get("Page")?.asObjectOrNull()
            ?.get("media")?.asArrayOrNull()
            ?: return emptyList()

        val excluded = excludeTitle?.let(::normalizeTitle).orEmpty()
        val matchedMedia = if (searchFilter != null) {
            mediaList.mapNotNull { it.asObjectOrNull() }.filter { anilistMatches(it, searchFilter) }
        } else {
            mediaList.mapNotNull { it.asObjectOrNull() }
        }

        val out = mutableListOf<MangaSuggestion>()
        val seen = HashSet<String>()
        for (media in matchedMedia) {
            val edges = media["recommendations"]?.asObjectOrNull()
                ?.get("edges")?.asArrayOrNull()
                ?: continue
            for (edge in edges) {
                val rec = edge.asObjectOrNull()
                    ?.get("node")?.asObjectOrNull()
                    ?.get("mediaRecommendation")?.asObjectOrNull()
                    ?: continue
                val siteUrl = rec["siteUrl"]?.asStringOrNull() ?: continue
                val title = selectAnilistTitle(rec)
                val normalized = normalizeTitle(title)
                if (normalized.isEmpty() || normalized == excluded || !seen.add(normalized)) continue
                val coverUrl = rec["coverImage"]?.asObjectOrNull()?.get("large")?.asStringOrNull()
                out.add(
                    MangaSuggestion(
                        title = title,
                        category = SuggestionsRepository.CATEGORY_COMMUNITY,
                        provider = SuggestionsRepository.PROVIDER_ANILIST,
                        coverUrl = coverUrl,
                        sourceUrl = siteUrl,
                    ),
                )
            }
        }
        return out
    }

    internal fun selectAnilistTitle(rec: JsonObject): String {
        val titles = rec["title"]?.asObjectOrNull()
        val english = titles?.get("english")?.asStringOrNull()?.takeIf { it.isNotBlank() }
        val romaji = titles?.get("romaji")?.asStringOrNull()?.takeIf { it.isNotBlank() }
        val native = titles?.get("native")?.asStringOrNull()?.takeIf { it.isNotBlank() }
        val synonym = rec["synonyms"]?.asArrayOrNull()
            ?.firstOrNull()?.asStringOrNull()?.takeIf { it.isNotBlank() }
        val isJp = rec["countryOfOrigin"]?.asStringOrNull() == "JP"
        return when {
            english != null -> english
            isJp && romaji != null -> romaji
            synonym != null -> synonym
            romaji != null -> romaji
            else -> native ?: "Unknown"
        }
    }

    private fun anilistMatches(media: JsonObject, search: String): Boolean {
        val query = search.lowercase()
        val titles = media["title"]?.asObjectOrNull()
        val candidates = buildList {
            titles?.get("romaji")?.asStringOrNull()?.let(::add)
            titles?.get("english")?.asStringOrNull()?.let(::add)
            titles?.get("native")?.asStringOrNull()?.let(::add)
            media["synonyms"]?.asArrayOrNull()?.forEach { it.asStringOrNull()?.let(::add) }
        }
        return candidates.any { it.lowercase().contains(query) }
    }

    fun parseMangaUpdatesSearchResponse(json: Json, body: String, targetTitle: String): String? {
        val normalizedTarget = normalizeTitle(targetTitle)
        if (normalizedTarget.isEmpty()) return null
        val results = json.parseToJsonElement(body).jsonObject["results"]?.asArrayOrNull()
            ?: return null

        val matches = LinkedHashSet<String>()
        for (result in results) {
            val hit = result.asObjectOrNull() ?: continue
            val record = hit["record"]?.asObjectOrNull()
            val candidates = listOfNotNull(
                record?.get("title")?.asStringOrNull(),
                hit["hit_title"]?.asStringOrNull(),
            )
            if (candidates.none { normalizeTitle(it) == normalizedTarget }) continue
            val seriesId = record?.get("series_id")?.asPrimitiveOrNull()?.contentOrNull
            if (!seriesId.isNullOrBlank()) matches.add(seriesId)
        }
        return matches.firstOrNull()
    }

    fun parseMangaUpdatesSeriesResponse(
        json: Json,
        body: String,
        excludeTitle: String? = null,
    ): List<SuggestionSection> {
        val root = json.parseToJsonElement(body).jsonObject
        val excluded = excludeTitle?.let(::normalizeTitle).orEmpty()

        val community = parseMangaUpdatesList(
            array = root["recommendations"]?.asArrayOrNull(),
            category = SuggestionsRepository.CATEGORY_COMMUNITY,
            excluded = excluded,
        )
        val similar = parseMangaUpdatesList(
            array = root["category_recommendations"]?.asArrayOrNull(),
            category = SuggestionsRepository.CATEGORY_SIMILAR,
            excluded = excluded,
        )

        return buildList {
            if (community.isNotEmpty()) {
                add(
                    SuggestionSection(
                        provider = SuggestionsRepository.PROVIDER_MANGAUPDATES,
                        category = SuggestionsRepository.CATEGORY_COMMUNITY,
                        items = community,
                    ),
                )
            }
            if (similar.isNotEmpty()) {
                add(
                    SuggestionSection(
                        provider = SuggestionsRepository.PROVIDER_MANGAUPDATES,
                        category = SuggestionsRepository.CATEGORY_SIMILAR,
                        items = similar,
                    ),
                )
            }
        }
    }

    private fun parseMangaUpdatesList(
        array: JsonArray?,
        category: String,
        excluded: String,
    ): List<MangaSuggestion> {
        if (array == null) return emptyList()
        val out = mutableListOf<MangaSuggestion>()
        val seen = HashSet<String>()
        for (element in array) {
            val rec = element.asObjectOrNull() ?: continue
            val title = rec["series_name"]?.asStringOrNull()?.takeIf { it.isNotBlank() } ?: continue
            val normalized = normalizeTitle(title)
            if (normalized.isEmpty() || normalized == excluded || !seen.add(normalized)) continue
            val coverUrl = rec["series_image"]?.asObjectOrNull()
                ?.get("url")?.asObjectOrNull()
                ?.get("original")?.asStringOrNull()
            val sourceUrl = rec["series_url"]?.asStringOrNull()
            out.add(
                MangaSuggestion(
                    title = title,
                    category = category,
                    provider = SuggestionsRepository.PROVIDER_MANGAUPDATES,
                    coverUrl = coverUrl,
                    sourceUrl = sourceUrl,
                ),
            )
        }
        return out
    }

    fun parseJikanSearchResponse(json: Json, body: String, targetTitle: String): String? {
        val normalizedTarget = normalizeTitle(targetTitle)
        if (normalizedTarget.isEmpty()) return null
        val data = json.parseToJsonElement(body).jsonObject["data"]?.asArrayOrNull()
            ?: return null

        for (element in data) {
            val item = element.asObjectOrNull() ?: continue
            val candidates = buildList {
                item["title"]?.asStringOrNull()?.let(::add)
                item["title_english"]?.asStringOrNull()?.let(::add)
                item["titles"]?.asArrayOrNull()?.forEach { t ->
                    t.asObjectOrNull()?.get("title")?.asStringOrNull()?.let(::add)
                }
            }
            if (candidates.any { normalizeTitle(it) == normalizedTarget }) {
                item["mal_id"]?.asPrimitiveOrNull()?.intOrNull?.let { return it.toString() }
            }
        }
        return null
    }

    fun parseJikanRecommendationsResponse(
        json: Json,
        body: String,
        excludeTitle: String? = null,
    ): List<MangaSuggestion> {
        val data = json.parseToJsonElement(body).jsonObject["data"]?.asArrayOrNull()
            ?: return emptyList()
        val excluded = excludeTitle?.let(::normalizeTitle).orEmpty()

        val out = mutableListOf<MangaSuggestion>()
        val seen = HashSet<String>()
        for (element in data) {
            val entry = element.asObjectOrNull()?.get("entry")?.asObjectOrNull() ?: continue
            val title = entry["title"]?.asStringOrNull()?.takeIf { it.isNotBlank() } ?: continue
            val normalized = normalizeTitle(title)
            if (normalized.isEmpty() || normalized == excluded || !seen.add(normalized)) continue
            val jpg = entry["images"]?.asObjectOrNull()?.get("jpg")?.asObjectOrNull()
            val coverUrl = jpg?.get("large_image_url")?.asStringOrNull()
                ?: jpg?.get("image_url")?.asStringOrNull()
            val sourceUrl = entry["url"]?.asStringOrNull()
            out.add(
                MangaSuggestion(
                    title = title,
                    category = SuggestionsRepository.CATEGORY_COMMUNITY,
                    provider = SuggestionsRepository.PROVIDER_MAL,
                    coverUrl = coverUrl,
                    sourceUrl = sourceUrl,
                ),
            )
        }
        return out
    }

    fun parseSimilarMangaIds(json: Json, body: String): List<String> {
        val matches = json.parseToJsonElement(body).jsonObject["matches"]?.asArrayOrNull()
            ?: return emptyList()
        return matches.mapNotNull { it.asObjectOrNull()?.get("id")?.asStringOrNull() }
    }

    fun parseMangaDexBatchResponse(json: Json, body: String): List<MangaSuggestion> {
        val data = json.parseToJsonElement(body).jsonObject["data"]?.asArrayOrNull()
            ?: return emptyList()
        val out = mutableListOf<MangaSuggestion>()
        for (element in data) {
            val item = element.asObjectOrNull() ?: continue
            val id = item["id"]?.asStringOrNull() ?: continue
            val titles = item["attributes"]?.asObjectOrNull()?.get("title")?.asObjectOrNull()
            val title = titles?.get("en")?.asStringOrNull()?.takeIf { it.isNotBlank() }
                ?: titles?.values?.firstNotNullOfOrNull { it.asStringOrNull()?.takeIf(String::isNotBlank) }
                ?: continue
            val coverFile = item["relationships"]?.asArrayOrNull()
                ?.mapNotNull { it.asObjectOrNull() }
                ?.firstOrNull { it["type"]?.asStringOrNull() == "cover_art" }
                ?.get("attributes")?.asObjectOrNull()
                ?.get("fileName")?.asStringOrNull()
            val coverUrl = coverFile?.let { "${SuggestionsRepository.MANGADEX_COVER_CDN}/covers/$id/$it.256.jpg" }
            out.add(
                MangaSuggestion(
                    title = title,
                    category = SuggestionsRepository.CATEGORY_SIMILAR,
                    provider = SuggestionsRepository.PROVIDER_MANGADEX,
                    coverUrl = coverUrl,
                    sourceUrl = "/manga/$id",
                ),
            )
        }
        return out
    }

    fun flattenAndDeduplicate(
        sections: List<SuggestionSection>,
        excludeTitle: String? = null,
    ): List<MangaSuggestion> {
        val excluded = excludeTitle?.let(::normalizeTitle).orEmpty()
        val seen = HashSet<String>()
        val result = mutableListOf<MangaSuggestion>()
        for (section in sections) {
            for (item in section.items) {
                val key = normalizeTitle(item.title)
                if (key.isEmpty() || key == excluded) continue
                if (seen.add(key)) {
                    result.add(item)
                }
            }
        }
        return result
    }

    private fun kotlinx.serialization.json.JsonElement.asObjectOrNull(): JsonObject? = this as? JsonObject
    private fun kotlinx.serialization.json.JsonElement.asArrayOrNull(): JsonArray? = this as? JsonArray
    private fun kotlinx.serialization.json.JsonElement.asPrimitiveOrNull(): JsonPrimitive? = this as? JsonPrimitive
    private fun kotlinx.serialization.json.JsonElement.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
}
