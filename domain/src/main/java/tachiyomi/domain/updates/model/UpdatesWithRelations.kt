package tachiyomi.domain.updates.model

import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.manga.model.ScanlatorFillerPages
import kotlin.time.Instant

data class UpdatesWithRelations(
    val mangaId: Long,
    val mangaTitle: String,
    val mangaCustomTitle: String?,
    val chapterId: Long,
    val chapterName: String,
    val scanlator: String?,
    val chapterUrl: String,
    val read: Boolean,
    val bookmark: Boolean,
    val lastPageRead: Int,
    val sourceId: Long,
    val dateFetch: Instant,
    val coverData: MangaCover,
    val scanlatorFillerPages: Map<String, ScanlatorFillerPages>,
) {
    val effectiveMangaTitle: String get() = mangaCustomTitle ?: mangaTitle
}
