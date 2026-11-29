package eu.kanade.tachiyomi.ui.migration.manga.process

import android.os.SystemClock
import android.view.MenuItem
import androidx.recyclerview.widget.RecyclerView
import co.touchlab.kermit.Logger
import eu.davidea.flexibleadapter.FlexibleAdapter
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.database.models.History
import eu.kanade.tachiyomi.data.database.models.updateCoverLastModified
import eu.kanade.tachiyomi.data.library.CustomMangaManager
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.data.track.EnhancedTrackService
import eu.kanade.tachiyomi.data.track.TrackManager
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.ui.migration.MigrationFlags
import eu.kanade.tachiyomi.util.system.launchUI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import yokai.domain.category.interactor.GetCategories
import yokai.domain.category.interactor.SetMangaCategories
import yokai.domain.chapter.interactor.GetChapter
import yokai.domain.chapter.interactor.UpdateChapter
import yokai.domain.chapter.models.ChapterUpdate
import yokai.domain.history.interactor.GetHistory
import yokai.domain.history.interactor.UpsertHistory
import yokai.domain.library.custom.model.CustomMangaInfo.Companion.getMangaInfo
import yokai.domain.manga.interactor.GetManga
import yokai.domain.manga.interactor.UpdateManga
import yokai.domain.manga.models.MangaUpdate
import yokai.domain.track.interactor.GetTrack
import yokai.domain.track.interactor.InsertTrack
import yokai.domain.ui.UiPreferences
import java.util.Collections
import java.util.Date
import java.util.WeakHashMap

class MigrationProcessAdapter(
    val controller: MigrationListController,
) : FlexibleAdapter<MigrationProcessItem>(null, controller, true) {

    private val getCategories: GetCategories by injectLazy()
    private val getManga: GetManga by injectLazy()

    var items: List<MigrationProcessItem> = emptyList()
    val preferences: PreferencesHelper by injectLazy()
    val uiPreferences: UiPreferences by injectLazy()
    val sourceManager: SourceManager by injectLazy()
    val coverCache: CoverCache by injectLazy()
    val customMangaManager: CustomMangaManager by injectLazy()

    var showOutline = uiPreferences.outlineOnCovers().get()
    val menuItemListener: MigrationProcessInterface = controller

    private val enhancedServices by lazy {
        Injekt.get<TrackManager>().services.filterIsInstance<EnhancedTrackService>()
    }

    // NEW: batch safety (snapshot of items used in Migrate All)
    private var migrationBatch: List<MigrationProcessItem> = emptyList()
    private val activeHolders = Collections.newSetFromMap(WeakHashMap<MigrationProcessHolder, Boolean>())

    fun registerHolder(holder: MigrationProcessHolder) {
        activeHolders.add(holder)
    }

    fun destroy() {
        activeHolders.toList().forEach { it.destroy() }
        activeHolders.clear()
    }

    override fun updateDataSet(items: List<MigrationProcessItem>?) {
        this.items = items?.toList() ?: emptyList()
        super.updateDataSet(items)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        (holder as? MigrationProcessHolder)?.onRecycled()
    }

    interface MigrationProcessInterface {
        fun onMenuItemClick(position: Int, item: MenuItem)
        fun enableButtons()
        fun removeManga(item: MigrationProcessItem)
        fun noMigration()
        fun updateCount()
    }

    fun sourceFinished() {
        menuItemListener.updateCount()
        if (itemCount == 0) menuItemListener.noMigration()
        if (allMangasDone()) menuItemListener.enableButtons()
    }

    fun allMangasDone() = (
        items.all {
            it.manga.migrationStatus != MigrationStatus.RUNNUNG
        } && items.any { it.manga.migrationStatus == MigrationStatus.MANGA_FOUND }
        )

    fun mangasSkipped() =
        items.count { it.manga.migrationStatus == MigrationStatus.MANGA_NOT_FOUND }

    // =========================
    // FIXED MIGRATE ALL
    // =========================
    suspend fun performMigrations(copy: Boolean, onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        migrationBatch = currentItems.toList()
        val total = migrationBatch.size
        // Counts mangas actually migrated, not just processed - a manga whose search never
        // completed/matched is skipped below without migrating, but the loop still needs to
        // move on to the next one. Reporting the loop position as "current" made the dialog
        // claim e.g. "4/4" even when only 3 of 4 mangas had actually been migrated.
        var migratedCount = 0

        withContext(Dispatchers.IO) {
            var lastProgressUpdateMs = 0L
            migrationBatch.forEachIndexed { index, migratingManga ->
                val manga = migratingManga.manga
                try {
                    if (manga.searchResult.initialized) {
                        val toMangaObj = manga.searchResult.get()?.let { getManga.awaitById(it) }
                        val prevManga = manga.manga()
                        val source = toMangaObj?.let { sourceManager.get(it.source) }
                        if (toMangaObj != null && prevManga != null && source != null) {
                            val prevSource = sourceManager.get(prevManga.source)
                            migrateMangaInternal(
                                prevSource,
                                source,
                                prevManga,
                                toMangaObj,
                                !copy,
                            )
                            migratedCount++
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e(e) { "Failed to migrate manga ${manga.mangaId}" }
                }
                val now = SystemClock.elapsedRealtime()
                if (index == total - 1 || now - lastProgressUpdateMs >= 100L) {
                    lastProgressUpdateMs = now
                    val countSnapshot = migratedCount
                    withContext(Dispatchers.Main) {
                        onProgress(countSnapshot, total)
                    }
                }
            }
        }
        migrationBatch = emptyList()
    }

    fun migrateManga(position: Int, copy: Boolean) {
        launchUI {
            val item = getItem(position) ?: return@launchUI
            val manga = item.manga
            val migrated = withContext(Dispatchers.IO) {
                val toMangaObj =
                    getManga.awaitById(manga.searchResult.get() ?: return@withContext false)
                        ?: return@withContext false
                val prevManga = manga.manga() ?: return@withContext false
                val source = sourceManager.get(toMangaObj.source) ?: return@withContext false
                val prevSource = sourceManager.get(prevManga.source)
                migrateMangaInternal(
                    prevSource,
                    source,
                    prevManga,
                    toMangaObj,
                    !copy,
                )
                true
            }
            if (migrated) {
                val currentPos = getGlobalPositionOf(item)
                if (currentPos != RecyclerView.NO_POSITION) {
                    removeManga(currentPos)
                }
            }
        }
    }

    fun removeManga(position: Int) {
        val item = getItem(position) ?: return
        menuItemListener.removeManga(item)
        item.manga.cancel()
        removeItem(position)
        items = currentItems.toList()
        sourceFinished()
    }

    private suspend fun migrateMangaInternal(
        prevSource: Source?,
        source: Source,
        prevManga: Manga,
        manga: Manga,
        replace: Boolean,
    ) {
        if (controller.config == null) return
        val flags = preferences.migrateFlags().get()
        migrateMangaInternal(
            flags,
            enhancedServices,
            coverCache,
            customMangaManager,
            prevSource,
            source,
            prevManga,
            manga,
            replace,
        )
    }

    companion object {

        suspend fun migrateMangaInternal(
            flags: Int,
            enhancedServices: List<EnhancedTrackService>,
            coverCache: CoverCache,
            customMangaManager: CustomMangaManager,
            prevSource: Source?,
            source: Source,
            prevManga: Manga,
            manga: Manga,
            replace: Boolean,
        ) {
            // Update chapters read
            if (MigrationFlags.hasChapters(flags)) {
                val getChapter: GetChapter = Injekt.get()
                val updateChapter: UpdateChapter = Injekt.get()
                val getHistory: GetHistory = Injekt.get()
                val upsertHistory: UpsertHistory = Injekt.get()

                val prevMangaChapters = getChapter.awaitAll(prevManga, false)
                val maxChapterRead =
                    prevMangaChapters.filter { it.read }.maxOfOrNull { it.chapter_number } ?: 0f
                val prevChaptersByNumber = buildMap(prevMangaChapters.size) {
                    for (prev in prevMangaChapters) {
                        if (prev.isRecognizedNumber) {
                            putIfAbsent(prev.chapter_number, prev)
                        }
                    }
                }
                val dbChapters = getChapter.awaitAll(manga, false)
                val prevHistoryList = getHistory.awaitAllByMangaId(prevManga.id!!)
                val prevHistoryByChapterId = buildMap(prevHistoryList.size) {
                    for (history in prevHistoryList) {
                        putIfAbsent(history.chapter_id, history)
                    }
                }
                val historyList = mutableListOf<History>()
                val chapterUpdates = mutableListOf<ChapterUpdate>()
                for (chapter in dbChapters) {
                    if (chapter.isRecognizedNumber) {
                        var update: ChapterUpdate? = null
                        val prevChapter = prevChaptersByNumber[chapter.chapter_number]

                        if (prevChapter != null) {
                            // copy data from prevChapter -> chapter
                            update = ChapterUpdate(
                                id = chapter.id!!,
                                bookmark = prevChapter.bookmark,
                                read = prevChapter.read,
                                dateFetch = prevChapter.date_fetch,
                            )
                            prevChapter.id?.let { prevHistoryByChapterId[it] }
                                ?.let { prevHistory ->
                                    val history = History.create(chapter).apply {
                                        last_read = prevHistory.last_read
                                        time_read = prevHistory.time_read
                                    }
                                    historyList.add(history)
                                }
                        } else if (chapter.chapter_number <= maxChapterRead) {
                            update = ChapterUpdate(
                                id = chapter.id!!,
                                read = true,
                            )
                        }
                        update?.let { chapterUpdates.add(it) }
                    }
                }
                updateChapter.awaitAll(chapterUpdates)
                upsertHistory.awaitBulk(historyList)
            }
            // Update categories
            if (MigrationFlags.hasCategories(flags)) {
                val categories = Injekt.get<GetCategories>().awaitByMangaId(prevManga.id)
                Injekt.get<SetMangaCategories>().await(
                    manga.id,
                    categories.mapNotNull { it.id?.toLong() },
                )
            }
            // Update track
            if (MigrationFlags.hasTracks(flags)) {
                val tracksToUpdate =
                    Injekt.get<GetTrack>().awaitAllByMangaId(prevManga.id).mapNotNull { track ->
                        track.id = null
                        track.manga_id = manga.id!!

                        val service = enhancedServices
                            .firstOrNull { it.isTrackFrom(track, prevManga, prevSource) }
                        if (service != null) {
                            service.migrateTrack(track, manga, source)
                        } else {
                            track
                        }
                    }
                Injekt.get<InsertTrack>().awaitBulk(tracksToUpdate)
            }
            val updateManga: UpdateManga = Injekt.get()
            // Update favorite status
            if (replace) {
                prevManga.favorite = false
                updateManga.await(
                    MangaUpdate(
                        id = prevManga.id!!,
                        favorite = false,
                    ),
                )
            }

            manga.favorite = true
            // Update custom cover & info
            manga.date_added =
                if (replace) prevManga.date_added else Date().time

            if (MigrationFlags.hasCustomMangaInfo(flags)) {
                if (coverCache.getCustomCoverFile(prevManga).exists()) {
                    coverCache.setCustomCoverToCache(
                        manga,
                        coverCache.getCustomCoverFile(prevManga).inputStream(),
                    )
                    manga.updateCoverLastModified()
                }

                customMangaManager.getManga(prevManga)?.let { customManga ->
                    customMangaManager.updateMangaInfo(
                        prevManga.id,
                        manga.id,
                        customManga.getMangaInfo(),
                    )
                }
            }

            updateManga.await(
                MangaUpdate(
                    id = manga.id!!,
                    title = manga.title,
                    favorite = manga.favorite,
                    dateAdded = manga.date_added,
                ),
            )
        }
    }
}
