package dev.shinsou.kmp.local

import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.encodeTypedLocalPublicationUrl

/**
 * Repairs the library rows of the typed local titles the content store holds
 * ([LocalContentManager.repairTypedContentLegacyProjection]): one title per publication (its
 * publication-scoped URL) and one chapter per unit, however many a split text has. Existing rows
 * are never overwritten, so favorite/progress/category changes remain intact.
 *
 * A title written before docs/architecture/0009 stage S2 has the old `publication/acquisition` URL:
 * it is given the publication URL here, keeping its id (so its chapters, history, categories and
 * favorite stay), which is also what makes it a work the sync and the library recognise.
 */
internal class LocalTypedProjectionRepair(
    private val repository: ShinsouRepository,
    private val controller: LocalTypedContentController,
    private val projection: LocalTypedProjection,
) {
    suspend fun repair(): LocalTypedProjectionRepairResult {
        var mangasCreated = 0
        var chaptersCreated = 0
        var urlsRewritten = 0
        val snapshot = repository.currentSnapshot
        val localMangaByUrl = snapshot.mangas.filter { it.source == LOCAL_SOURCE_ID }
            .associateByTo(HashMap(), Manga::url)
        val chapterUrlsByManga = HashMap<Long, MutableSet<String>>()
        snapshot.chapters.forEach { chapterUrlsByManga.getOrPut(it.mangaId) { HashSet() } += it.url }
        val candidates = controller.legacyProjectionCandidates { outline ->
            // Its title (under the publication URL) and every chapter are there: nothing to read in full.
            val acquisition = outline.acquisitions.single()
            localMangaByUrl[encodeTypedLocalPublicationUrl(outline.key)]
                ?.let { manga -> chapterUrlsByManga[manga.id].orEmpty() }
                ?.let { urls ->
                    acquisition.units.all { unit ->
                        TypedLocalChapterReference(outline.key, acquisition.id, unit.key).encode() in urls
                    }
                } == true
        }
        candidates.forEach { content ->
            val publicationUrl = typedMangaUrl(content.chapterUrl)
            val legacyUrl = legacyTypedMangaUrl(content.chapterUrl)
            val manga = localMangaByUrl[publicationUrl] ?: run {
                val legacy = localMangaByUrl[legacyUrl]
                if (legacy != null) {
                    repository.upsertManga(legacy.copy(url = publicationUrl)).also {
                        localMangaByUrl.remove(legacyUrl)
                        urlsRewritten++
                    }
                } else {
                    repository.upsertManga(projection.manga(content, publicationUrl)).also { mangasCreated++ }
                }.also { localMangaByUrl[publicationUrl] = it }
            }
            val present = chapterUrlsByManga[manga.id].orEmpty()
            val missing = projection.chapters(content, manga.id).filter { it.url !in present }
            if (missing.isNotEmpty()) {
                repository.upsertChapters(missing)
                chaptersCreated += missing.size
            }
        }
        return LocalTypedProjectionRepairResult(mangasCreated, chaptersCreated, urlsRewritten)
    }
}
