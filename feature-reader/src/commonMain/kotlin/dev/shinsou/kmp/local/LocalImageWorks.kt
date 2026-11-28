package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES
import dev.shinsou.kmp.content.acquisition.EpubAcquisitionException
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.acquisition.LEGACY_EPUB_BODY_BYTES
import dev.shinsou.kmp.content.acquisition.LEGACY_TEXT_LIMIT_BYTES
import dev.shinsou.kmp.content.acquisition.LocalImagePageSource
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalBookTextAction
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalImportResult
import dev.shinsou.kmp.contract.LocalLibraryMaintenance
import dev.shinsou.kmp.contract.LocalResplitResult
import dev.shinsou.kmp.contract.LocalWorkPhase
import dev.shinsou.kmp.contract.LocalWorkProgressSession
import dev.shinsou.kmp.contract.localWorkReporter
import dev.shinsou.kmp.files.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.LocalTextEncodingQuestion
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.encodeTypedLocalPublicationUrl
import dev.shinsou.kmp.domain.model.LocalPackageKind
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.logging.QuotesExternalText
import dev.shinsou.kmp.contract.ContentCallbacks
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.contract.ImportedDocumentLimits
import dev.shinsou.kmp.contract.ReaderChapter
import dev.shinsou.kmp.contract.ReaderPage
import dev.shinsou.kmp.contract.ZipNameEncoding
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The comics a local import makes without the shared content database, and the works it reads pictures and archives into: kept apart from [LocalContentManager]. */
internal class LocalImageWorks(
    private val repository: ShinsouRepository,
    private val fileSystem: AppFileSystem,
    private val now: () -> Long,
    private val defaultDispatcher: CoroutineDispatcher,
) {
    /** Builds the direct-image work and one work per archive of [selected]. */
    suspend fun collect(selected: List<ImportedDocument>): MutableList<LocalWork> {
        val works = mutableListOf<LocalWork>()
        val directImages = selected.filter { isSupportedLocalImage(it.name) }
        if (directImages.isNotEmpty()) {
            val pages = withContext(defaultDispatcher) {
                val importContext = currentCoroutineContext()
                directImages
                    .sortedWith { left, right -> naturalPathComparator.compare(left.name, right.name) }
                    .map { document ->
                        document.toPagePayload { importContext.ensureActive() }
                    }
            }
            works += LocalWork(
                title = deriveLocalTitle(directImages.map(ImportedDocument::name)),
                packageKind = LocalPackageKind.IMAGES,
                pages = pages,
            )
        }
        selected.filter { fileExtension(it.name) in LOCAL_ARCHIVE_EXTENSIONS }
            .sortedWith { left, right -> naturalPathComparator.compare(left.name, right.name) }
            .forEach { archive -> works += archiveWork(archive, openArchivePages(archive)) }
        return works
    }

    /** The comic [archive] is, whose pages are [pages] (read out of the archive one at a time, as the import publishes them). */
    fun archiveWork(archive: ImportedDocument, pages: ArchivePages): LocalWork = LocalWork(
        title = archive.name.substringBeforeLast('.', archive.name).trim().ifBlank { "Local Manga" }.take(200),
        packageKind = if (fileExtension(archive.name) == "cbz") LocalPackageKind.CBZ else LocalPackageKind.ZIP,
        pages = emptyList(),
        archive = pages,
    )

    /** The pages of the comic archive [archive]: the picture entries of its index (an entry that is junk or at fault is left out), in natural order. */
    private suspend fun openArchivePages(archive: ImportedDocument): ArchivePages {
        val checkpoint = checkpointOf(currentCoroutineContext())
        return withContext(defaultDispatcher) {
            try {
                val zip = openZipBooks(archive, checkpoint)
                ArchivePages(zip, comicPagesOf(zip.entries))
            } catch (error: EpubAcquisitionException) {
                throw importFailure("Unable to import “${archive.name}”", error)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever ends the save takes the title back; a cancellation is rethrown as it is.
    suspend fun persist(work: LocalWork): LocalImportResult {
        require(work.pages.isNotEmpty()) { "A local manga needs at least one page." }
        require(work.pages.size <= MAX_ARCHIVE_ENTRIES) { "Local manga contains too many pages." }
        validatePageSizes(work.pages)
        val timestamp = now()
        val seed = repository.upsertManga(
            Manga(
                source = LOCAL_SOURCE_ID,
                favorite = true,
                dateAdded = timestamp,
                url = "local://import/$timestamp-${repository.currentSnapshot.revision}-${work.title.hashCode().toUInt()}",
                title = work.title,
                description = "Imported local manga",
                genre = listOf("Local"),
                updateStrategy = 1,
                initialized = true,
                lastModifiedAt = timestamp,
                favoriteModifiedAt = timestamp,
                version = 1,
            ),
        )
        val chapter = repository.upsertChapter(
            Chapter(
                mangaId = seed.id,
                url = "local://manga/${seed.id}/chapter/1",
                name = "Chapter 1",
                chapterNumber = 1.0,
                sourceOrder = 0,
                dateFetch = timestamp,
                dateUpload = timestamp,
                lastModifiedAt = timestamp,
            ),
        )
        val directory = localChapterDirectory(seed.id, chapter.id)
        // Cleanup runs under NonCancellable, then cancellation is rethrown unchanged.
        @Suppress("SuspendFunSwallowedCancellation") try {
            val pageNames = work.pages.mapIndexed { index, page ->
                val extension = page.extension.let { if (it == "jpeg") "jpg" else it }
                val fileName = "page-${(index + 1).toString().padStart(6, '0')}.$extension"
                fileSystem.write("$directory/$fileName", page.bytes)
                fileName
            }
            val manifest = LocalContentManifests.publish(fileSystem, directory, pageNames)
            val firstPage = "$directory/${manifest.pages.first()}"
            repository.upsertManga(
                seed.copy(
                    url = "local://manga/${seed.id}",
                    thumbnailUrl = fileSystem.uri(firstPage),
                    lastModifiedAt = timestamp,
                    version = seed.version + 1,
                ),
            )
            return LocalImportResult(seed.id, chapter.id, work.title, work.pages.size)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                fileSystem.deleteTree(directory)
                runCatchingCancellable { repository.deleteManga(seed.id) }
            }
            throw saveFailureOf(error, work.title)
        }
    }

    /** A cancellation and an import failure go on as they are; anything else is the failure to save the title. */
    private fun saveFailureOf(error: Throwable, title: String): Throwable =
        if (error is CancellationException || error is LocalContentImportException) error else LocalContentImportException("Unable to save local manga “$title”.", error)
}
