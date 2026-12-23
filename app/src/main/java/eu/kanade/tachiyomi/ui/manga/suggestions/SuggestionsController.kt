package eu.kanade.tachiyomi.ui.manga.suggestions

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.core.os.bundleOf
import eu.kanade.tachiyomi.ui.base.controller.BaseComposeController

class SuggestionsController(bundle: Bundle) : BaseComposeController(bundle) {

    constructor(mangaId: Long, mangaTitle: String) : this(
        bundleOf(
            MANGA_ID to mangaId,
            MANGA_TITLE to mangaTitle,
        ),
    )

    @Composable
    override fun ScreenContent() {
        SuggestionsScreen(
            mangaId = args.getLong(MANGA_ID),
            mangaTitle = args.getString(MANGA_TITLE).orEmpty(),
        )
    }

    companion object {
        private const val MANGA_ID = "manga_id"
        private const val MANGA_TITLE = "manga_title"
    }
}
