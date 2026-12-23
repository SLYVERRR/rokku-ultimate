package eu.kanade.tachiyomi.data.suggestions

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class SuggestionsParsingTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `normalizeTitle strips punctuation and extra spaces`() {
        SuggestionsParser.normalizeTitle("  The Academy's: Undercover-Professor!  ") shouldBe
            "the academy s undercover professor"
    }

    @Test
    fun `extractMangaDexUuid finds uuid in url`() {
        SuggestionsParser.extractMangaDexUuid("/manga/32d76d19-8a05-4db0-9fc2-e0b0648fe9d0/solo-leveling") shouldBe
            "32d76d19-8a05-4db0-9fc2-e0b0648fe9d0"
        SuggestionsParser.extractMangaDexUuid("/manga/no-uuid-here") shouldBe null
    }

    @Test
    fun `parseAnilistResponse selects preferred titles, filters self and deduplicates`() {
        val payload = """
            {
              "data": {
                "Page": {
                  "media": [
                    {
                      "title": { "romaji": "Solo Leveling", "english": "Solo Leveling", "native": "나 혼자만 레벨업" },
                      "synonyms": [],
                      "recommendations": {
                        "edges": [
                          {
                            "node": {
                              "mediaRecommendation": {
                                "countryOfOrigin": "KR",
                                "title": { "romaji": "Solo Leveling", "english": "Solo Leveling", "native": null },
                                "synonyms": [],
                                "coverImage": { "large": "https://img/self.jpg" },
                                "siteUrl": "https://anilist.co/manga/1"
                              }
                            }
                          },
                          {
                            "node": {
                              "mediaRecommendation": {
                                "countryOfOrigin": "KR",
                                "title": { "romaji": "Omniscient Reader", "english": "Omniscient Reader's Viewpoint", "native": null },
                                "synonyms": ["ORV"],
                                "coverImage": { "large": "https://img/orv.jpg" },
                                "siteUrl": "https://anilist.co/manga/2"
                              }
                            }
                          },
                          {
                            "node": {
                              "mediaRecommendation": {
                                "countryOfOrigin": "JP",
                                "title": { "romaji": "Kagurabachi", "english": null, "native": "カグラバチ" },
                                "synonyms": ["KB"],
                                "coverImage": { "large": "https://img/kb.jpg" },
                                "siteUrl": "https://anilist.co/manga/3"
                              }
                            }
                          },
                          {
                            "node": {
                              "mediaRecommendation": {
                                "countryOfOrigin": "KR",
                                "title": { "romaji": "Omniscient Reader", "english": "Omniscient Reader's Viewpoint", "native": null },
                                "synonyms": [],
                                "coverImage": { "large": "https://img/dup.jpg" },
                                "siteUrl": "https://anilist.co/manga/4"
                              }
                            }
                          }
                        ]
                      }
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val items = SuggestionsParser.parseAnilistResponse(
            json = json,
            body = payload,
            searchFilter = "Solo Leveling",
            excludeTitle = "Solo Leveling",
        )

        items shouldHaveSize 2
        items[0].title shouldBe "Omniscient Reader's Viewpoint"
        items[0].coverUrl shouldBe "https://img/orv.jpg"
        items[1].title shouldBe "Kagurabachi"
    }

    @Test
    fun `parseMangaUpdatesSearchResponse and SeriesResponse extract community and similar`() {
        val searchPayload = """
            {
              "results": [
                {
                  "hit_title": "Solo Leveling",
                  "record": { "series_id": 123456, "title": "Solo Leveling" }
                }
              ]
            }
        """.trimIndent()
        SuggestionsParser.parseMangaUpdatesSearchResponse(json, searchPayload, "Solo Leveling") shouldBe "123456"

        val seriesPayload = """
            {
              "recommendations": [
                {
                  "series_name": "The Beginning After the End",
                  "series_url": "https://www.mangaupdates.com/series/abc",
                  "series_image": { "url": { "original": "https://img/tbate.jpg" } }
                }
              ],
              "category_recommendations": [
                {
                  "series_name": "SSS-Class Revival Hunter",
                  "series_url": "https://www.mangaupdates.com/series/def",
                  "series_image": { "url": { "original": "https://img/sss.jpg" } }
                }
              ]
            }
        """.trimIndent()

        val sections = SuggestionsParser.parseMangaUpdatesSeriesResponse(json, seriesPayload, "Solo Leveling")
        sections shouldHaveSize 2
        sections[0].category shouldBe SuggestionsRepository.CATEGORY_COMMUNITY
        sections[0].items.first().title shouldBe "The Beginning After the End"
        sections[1].category shouldBe SuggestionsRepository.CATEGORY_SIMILAR
        sections[1].items.first().title shouldBe "SSS-Class Revival Hunter"
    }

    @Test
    fun `parseJikanSearchResponse and RecommendationsResponse parse entries`() {
        val searchPayload = """
            {
              "data": [
                { "mal_id": 121496, "title": "Solo Leveling", "title_english": "Solo Leveling" }
              ]
            }
        """.trimIndent()
        SuggestionsParser.parseJikanSearchResponse(json, searchPayload, "Solo Leveling") shouldBe "121496"

        val recsPayload = """
            {
              "data": [
                {
                  "entry": {
                    "title": "Solo Leveling",
                    "url": "https://myanimelist.net/manga/121496",
                    "images": { "jpg": { "image_url": "https://img/self.jpg" } }
                  }
                },
                {
                  "entry": {
                    "title": "Nano Machine",
                    "url": "https://myanimelist.net/manga/999",
                    "images": { "jpg": { "large_image_url": "https://img/nano.jpg", "image_url": "https://img/nano_sm.jpg" } }
                  }
                }
              ]
            }
        """.trimIndent()

        val items = SuggestionsParser.parseJikanRecommendationsResponse(json, recsPayload, "Solo Leveling")
        items shouldHaveSize 1
        items[0].title shouldBe "Nano Machine"
        items[0].coverUrl shouldBe "https://img/nano.jpg"
    }

    @Test
    fun `flattenAndDeduplicate merges across providers without duplicates`() {
        val s1 = SuggestionSection(
            provider = "AniList",
            category = "Community recommendations",
            items = listOf(
                MangaSuggestion("Nano Machine", "Community recommendations", "AniList", "https://img/1.jpg"),
                MangaSuggestion("Solo Leveling", "Community recommendations", "AniList", "https://img/self.jpg"),
            ),
        )
        val s2 = SuggestionSection(
            provider = "MyAnimeList",
            category = "Community recommendations",
            items = listOf(
                MangaSuggestion("Nano Machine!", "Community recommendations", "MyAnimeList", "https://img/2.jpg"),
                MangaSuggestion("Eleceed", "Community recommendations", "MyAnimeList", "https://img/3.jpg"),
            ),
        )

        val merged = SuggestionsParser.flattenAndDeduplicate(listOf(s1, s2), excludeTitle = "Solo Leveling")
        merged.map { it.title } shouldBe listOf("Nano Machine", "Eleceed")
    }
}
