package eu.kanade.tachiyomi.ui.migration.manga.process

import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.util.view.DeferredField
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import uy.kohesive.injekt.injectLazy
import yokai.domain.chapter.interactor.GetChapter
import yokai.domain.manga.interactor.GetManga
import kotlin.coroutines.CoroutineContext

class MigratingManga(
    private val sourceManager: SourceManager,
    val mangaId: Long,
    parentContext: CoroutineContext,
) {
    private val getManga: GetManga by injectLazy()
    val searchResult = DeferredField<Long?>()

    // <MAX, PROGRESS>
    val progress = MutableStateFlow(1 to 0)

    // A proper CoroutineScope (not just a CoroutineContext) so it can be
    // cleanly cancelled and its children are tracked. SupervisorJob means
    // one failing source search doesn't cancel sibling searches. On IO because sources can block
    // their thread, which on Dispatchers.Default starves the rest of the app.
    val migrationScope = CoroutineScope(parentContext + SupervisorJob() + Dispatchers.IO)

    // Keep a context reference for call sites that need CoroutineContext directly.
    val migrationJob: CoroutineContext get() = migrationScope.coroutineContext

    @Volatile
    var migrationStatus: Int = MigrationStatus.RUNNUNG

    @Volatile
    private var manga: Manga? = null

    @Volatile
    private var cachedFromChapterStats: Pair<Int, Float>? = null

    @Volatile
    private var cachedToChapterStats: Pair<Long, Pair<Int, Float>>? = null

    suspend fun manga(): Manga? {
        if (manga == null) manga = getManga.awaitById(mangaId)
        return manga
    }

    suspend fun mangaSource(): Source {
        return sourceManager.getOrStub(manga()?.source ?: -1)
    }

    suspend fun fromChapterStats(getChapter: GetChapter): Pair<Int, Float> {
        cachedFromChapterStats?.let { return it }
        val mangaObj = manga() ?: return 0 to -1f
        val chapters = getChapter.awaitAll(mangaObj, false)
        val stats = chapters.size to (chapters.maxOfOrNull { it.chapter_number } ?: -1f)
        cachedFromChapterStats = stats
        return stats
    }

    suspend fun toChapterStats(targetManga: Manga, getChapter: GetChapter): Pair<Int, Float> {
        val targetId = targetManga.id
        val cached = cachedToChapterStats
        if (targetId != null && cached != null && cached.first == targetId) {
            return cached.second
        }
        val chapters = getChapter.awaitAll(targetManga, false)
        val stats = chapters.size to (chapters.maxOfOrNull { it.chapter_number } ?: -1f)
        if (targetId != null) {
            cachedToChapterStats = targetId to stats
        }
        return stats
    }

    fun invalidateToChapterStats() {
        cachedToChapterStats = null
    }

    /** Cancel all in-flight coroutines for this manga entry. */
    fun cancel() {
        migrationScope.cancel()
    }

    fun toModal(): MigrationProcessItem {
        // Create the model object.
        return MigrationProcessItem(this)
    }
}

class MigrationStatus {
    companion object {
        val RUNNUNG = 0
        val MANGA_FOUND = 1
        val MANGA_NOT_FOUND = 2
    }
}
