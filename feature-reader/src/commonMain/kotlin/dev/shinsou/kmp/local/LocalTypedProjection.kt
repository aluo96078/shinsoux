package dev.shinsou.kmp.local

import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga

/**
 * The library rows of a typed local title: the compatibility Manga and Chapter rows the library
 * lists, made from what the content store holds. [chapterNaming] names the chapters that have no
 * title of their own, in the app's language of the moment they are written.
 */
internal class LocalTypedProjection(
    private val now: () -> Long,
    private val chapterNaming: LocalChapterNaming,
) {
    fun manga(
        content: LocalTypedImport,
        mangaUrl: String,
        timestamp: Long = content.acquiredAtEpochMillis ?: now(),
    ): Manga = Manga(
        source = LOCAL_SOURCE_ID,
        favorite = true,
        dateAdded = timestamp,
        url = mangaUrl,
        title = content.title,
        description = "Imported local publication",
        genre = listOf("Local"),
        updateStrategy = 1,
        initialized = true,
        lastModifiedAt = timestamp,
        favoriteModifiedAt = timestamp,
        version = 1,
    )

    /**
     * One library chapter per unit: the unit's chapter URL, [Chapter.chapterNumber] its 1-based
     * ordinal, and [Chapter.sourceOrder] counted from the newest chapter (0 is the last one), the
     * order the reader's navigation and every other multi-chapter title use.
     */
    fun chapters(
        content: LocalTypedImport,
        mangaId: Long,
        timestamp: Long = content.acquiredAtEpochMillis ?: now(),
    ): List<Chapter> = content.chapters.map { chapter ->
        Chapter(
            mangaId = mangaId,
            url = chapter.chapterUrl,
            name = chapter.displayName(content.title, chapterNaming),
            chapterNumber = (chapter.ordinal + 1).toDouble(),
            sourceOrder = content.chapters.size - 1 - chapter.ordinal,
            dateFetch = timestamp,
            dateUpload = timestamp,
            lastModifiedAt = timestamp,
        )
    }
}
