package eu.kanade.tachiyomi.ui.migration.manga.process

import android.view.View
import androidx.appcompat.widget.PopupMenu
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.databinding.MigrationMangaGridItemBinding
import eu.kanade.tachiyomi.databinding.MigrationProcessItemBinding
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.ui.base.holder.BaseFlexibleViewHolder
import eu.kanade.tachiyomi.ui.manga.MangaDetailsController
import eu.kanade.tachiyomi.util.view.setCards
import eu.kanade.tachiyomi.util.view.setVectorCompat
import eu.kanade.tachiyomi.util.view.withFadeTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uy.kohesive.injekt.injectLazy
import yokai.domain.chapter.interactor.GetChapter
import yokai.domain.manga.interactor.GetManga
import yokai.domain.manga.models.MangaCover
import yokai.domain.manga.models.cover
import yokai.i18n.MR
import yokai.presentation.theme.YokaiTheme
import yokai.util.lang.getString
import java.text.DecimalFormat
import yokai.presentation.manga.components.MangaCover as MangaCoverComposable

class MigrationProcessHolder(
    private val view: View,
    private val adapter: MigrationProcessAdapter,
) : BaseFlexibleViewHolder(view, adapter) {

    private val getChapter: GetChapter by injectLazy()
    private val getManga: GetManga by injectLazy()

    private val sourceManager: SourceManager by injectLazy()
    private var item: MigrationProcessItem? = null
    private val binding = MigrationProcessItemBinding.bind(view)
    private val chapterFormat = DecimalFormat("#.#")

    // Each ViewHolder owns its own scope so bind() coroutines can be
    // cancelled when the holder rebinds to a different item or is recycled,
    // instead of accumulating as parked coroutines on the dispatcher.
    private val holderScope = MainScope()
    private var bindJob: Job? = null

    // Covers render through the same Coil-Compose path (yokai.presentation.manga.components.
    // MangaCover) as Library/Browse/Global Search, instead of a manually managed ImageView -
    // see GlobalSearchMangaHolder for why the manual dispose()/CoverViewTarget approach was
    // unreliable here too (rebinds landing on an already-moved-on holder).
    private var fromCover by mutableStateOf(EMPTY_COVER)
    private var toCover by mutableStateOf(EMPTY_COVER)

    init {
        adapter.registerHolder(this)
        binding.migrationMangaCardFrom.coverThumbnail.apply {
            setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool,
            )
            setContent {
                YokaiTheme {
                    // A blank thumbnail_url (initial state / not fetched yet, e.g. while the "to"
                    // card is still waiting on a search result) is not "broken" - don't hand it to
                    // Coil, or it fails the request and renders the error/broken-image placeholder
                    // instead of the neutral loading one.
                    MangaCoverComposable(
                        data = fromCover.takeIf { it.url.isNotBlank() },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        binding.migrationMangaCardTo.coverThumbnail.apply {
            setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool,
            )
            setContent {
                YokaiTheme {
                    MangaCoverComposable(
                        data = toCover.takeIf { it.url.isNotBlank() },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        binding.migrationMenu.setVectorCompat(
            R.drawable.ic_more_vert_24dp,
            R.attr.colorOnBackground,
        )
        binding.skipManga.setVectorCompat(
            R.drawable.ic_close_24dp,
            R.attr.colorOnBackground,
        )

        // We need to post a Runnable to show the popup to make sure that the PopupMenu is
        // correctly positioned. The reason being that the view may change position before the
        // PopupMenu is shown.
        binding.migrationMenu.setOnClickListener { it.post { showPopupMenu(it) } }
        binding.skipManga.setOnClickListener {
            val currentItem = this.item ?: return@setOnClickListener
            it.post {
                val pos = adapter.getGlobalPositionOf(currentItem)
                if (pos != RecyclerView.NO_POSITION) {
                    adapter.removeManga(pos)
                }
            }
        }
        setCards(
            adapter.showOutline,
            binding.migrationMangaCardFrom.card,
            binding.migrationMangaCardFrom.unreadDownloadBadge.badgeView,
        )
        setCards(
            adapter.showOutline,
            binding.migrationMangaCardTo.card,
            binding.migrationMangaCardTo.unreadDownloadBadge.badgeView,
        )
        binding.migrationMangaCardFrom.title.maxLines = 1
        binding.migrationMangaCardTo.title.maxLines = 1
    }

    fun bind(item: MigrationProcessItem) {
        this.item = item

        // Cancel any previous bind coroutine for this holder before starting a new one.
        // Without this, every notifyItemChanged() call would park a new coroutine on
        // searchResult.get()'s mutex, exhausting the dispatcher thread pool.
        bindJob?.cancel()

        // Synchronously reset both cards before any suspend point so recycled rows never
        // flash stale covers, titles, badges, or click handlers from a previous manga.
        binding.migrationMenu.isInvisible = true
        binding.skipManga.isVisible = true
        binding.migrationMangaCardFrom.resetManga()
        binding.migrationMangaCardTo.resetManga()
        fromCover = EMPTY_COVER
        toCover = EMPTY_COVER

        bindJob = holderScope.launch {
            val (manga, source, fromStats) = withContext(Dispatchers.IO) {
                val m = item.manga.manga()
                if (m != null) {
                    Triple(m, item.manga.mangaSource(), item.manga.fromChapterStats(getChapter))
                } else {
                    Triple(null, null, null)
                }
            }

            if (!isActive || item.manga.mangaId != this@MigrationProcessHolder.item?.manga?.mangaId) {
                return@launch
            }

            if (manga != null && source != null && fromStats != null) {
                binding.migrationMangaCardFrom.attachManga(
                    manga,
                    source,
                    fromStats.first,
                    fromStats.second,
                ) { fromCover = it }
                binding.migrationMangaCardFrom.root.setOnClickListener {
                    adapter.controller.router.pushController(
                        MangaDetailsController(
                            manga,
                            true,
                        ).withFadeTransaction(),
                    )
                }

                // searchResult.get() suspends until the search completes.
                // This is safe here because bindJob is cancelled on every rebind,
                // so only one coroutine per holder is ever parked waiting here.
                val targetId = item.manga.searchResult.get()
                if (!isActive || item.manga.mangaId != this@MigrationProcessHolder.item?.manga?.mangaId) {
                    return@launch
                }

                val (searchResult, resultSource, toStats) = withContext(Dispatchers.IO) {
                    val target = targetId?.let { getManga.awaitById(it) }
                    val targetSource = target?.source?.let { sourceManager.get(it) }
                    val stats = if (target != null && targetSource != null) {
                        item.manga.toChapterStats(target, getChapter)
                    } else {
                        null
                    }
                    Triple(target, targetSource, stats)
                }

                // Guard: if this holder was rebound while we were suspended, bail out.
                if (!isActive || item.manga.mangaId != this@MigrationProcessHolder.item?.manga?.mangaId) {
                    return@launch
                }

                if (item.manga.migrationStatus == MigrationStatus.RUNNUNG) {
                    return@launch
                }

                if (searchResult != null && resultSource != null && toStats != null) {
                    binding.migrationMangaCardTo.attachManga(
                        searchResult,
                        resultSource,
                        toStats.first,
                        toStats.second,
                    ) { toCover = it }
                    binding.migrationMangaCardTo.root.setOnClickListener {
                        adapter.controller.router.pushController(
                            MangaDetailsController(
                                searchResult,
                                true,
                            ).withFadeTransaction(),
                        )
                    }
                } else {
                    toCover = EMPTY_COVER
                    binding.migrationMangaCardTo.progress.isVisible = false
                    binding.migrationMangaCardTo.compactTitle.isVisible = false
                    binding.migrationMangaCardTo.gradient.isVisible = false
                    binding.migrationMangaCardTo.title.text =
                        view.context.getString(MR.strings.no_alternatives_found)
                }
                binding.migrationMenu.isVisible = true
                binding.skipManga.isVisible = false
            }
        }
    }

    /**
     * Called when this ViewHolder is recycled. Cancels the bind coroutine so
     * no stale UI updates land on a holder that's been reused for a different item.
     */
    fun onRecycled() {
        bindJob?.cancel()
    }

    /**
     * Called when the controller view is destroyed so holderScope does not leak.
     */
    fun destroy() {
        bindJob?.cancel()
        holderScope.cancel()
    }

    private fun MigrationMangaGridItemBinding.resetManga() {
        progress.isVisible = true
        compactTitle.isVisible = false
        compactTitle.text = ""
        gradient.isVisible = false
        title.text = ""
        subtitle.text = ""
        unreadDownloadBadge.badgeView.setChapters(null)
        root.setOnClickListener(null)
    }

    private fun MigrationMangaGridItemBinding.attachManga(
        manga: Manga,
        source: Source,
        chapterCount: Int,
        latestChapter: Float,
        setCover: (MangaCover) -> Unit,
    ) {
        progress.isVisible = false

        setCover(manga.cover())

        compactTitle.isVisible = true
        gradient.isVisible = true
        compactTitle.text = manga.title.ifBlank {
            view.context.getString(MR.strings.unknown)
        }

        title.text = source.toString()

        unreadDownloadBadge.badgeView.setChapters(chapterCount)
        if (latestChapter > 0f) {
            subtitle.text = root.context.getString(
                MR.strings.latest_,
                chapterFormat.format(latestChapter),
            )
        } else {
            subtitle.text = root.context.getString(
                MR.strings.latest_,
                root.context.getString(MR.strings.unknown),
            )
        }
    }

    private fun showPopupMenu(view: View) {
        val currentItem = this.item ?: return
        val pos = adapter.getGlobalPositionOf(currentItem)
        if (pos == RecyclerView.NO_POSITION) return

        val popup = PopupMenu(view.context, view)

        popup.menuInflater.inflate(R.menu.migration_single, popup.menu)

        val mangas = currentItem.manga

        popup.menu.findItem(R.id.action_search_manually).isVisible = true
        if (mangas.searchResult.content != null) {
            popup.menu.findItem(R.id.action_migrate_now).isVisible = true
            popup.menu.findItem(R.id.action_copy_now).isVisible = true
        }

        popup.setOnMenuItemClickListener { menuItem ->
            val clickPos = adapter.getGlobalPositionOf(currentItem)
            if (clickPos != RecyclerView.NO_POSITION) {
                adapter.menuItemListener.onMenuItemClick(clickPos, menuItem)
            }
            true
        }

        popup.show()
    }

    companion object {
        private val EMPTY_COVER = MangaCover(0L, 0L, "", 0L, false)
    }
}
