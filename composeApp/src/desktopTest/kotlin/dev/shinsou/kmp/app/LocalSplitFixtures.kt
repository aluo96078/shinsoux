package dev.shinsou.kmp.app

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.backup.BackupV2AttachmentCandidate
import dev.shinsou.kmp.backup.BackupV2BinaryCodec
import dev.shinsou.kmp.backup.BackupV2PortableState
import dev.shinsou.kmp.backup.PortableContentBackupV2RestoreCoordinator
import dev.shinsou.kmp.backup.PortableContentBackupV2Service
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.access.HostContentBodyOfflineStoreAuthorizer
import dev.shinsou.kmp.content.acquisition.EpubArchiveEntry
import dev.shinsou.kmp.content.acquisition.EpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.local.LocalChapterNaming
import dev.shinsou.kmp.local.LocalContentManager
import java.nio.file.Path

/*
 * Fixtures of the local-split tests of docs/architecture/0009 stage S6 that need the whole app wiring:
 * backup and restore, the search index and the sync identities of split books.
 */

internal val localSplitNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" })

/** A text with a leading blurb and [chapters] chapters ("第N章 標題N"), each of six paragraphs. */
internal fun splitBookText(chapters: Int): String = buildString {
    append("這是一段在第一章之前的說明文字，它沒有標題。\n\n")
    repeat(chapters) { index ->
        append("第").append(index + 1).append("章 標題").append(index + 1).append('\n')
        repeat(6) { line -> append("內文 ").append(index + 1).append('-').append(line).append("\n\n") }
    }
}

internal fun splitTxt(name: String, text: String) = ImportedDocument("$name.txt", text.encodeToByteArray())

internal class LocalSplitMemoryStore : KeyValueStore {
    val values = HashMap<String, String>()
    override suspend fun getString(key: String): String? = values[key]
    override suspend fun putString(key: String, value: String) {
        values[key] = value
    }
    override suspend fun remove(key: String) {
        values.remove(key)
    }
}

internal class LocalSplitNoFiles : AppFileSystem {
    override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
    override suspend fun read(relativePath: String): ByteArray? = null
    override suspend fun exists(relativePath: String): Boolean = false
    override suspend fun delete(relativePath: String): Boolean = false
    override suspend fun deleteTree(relativeDirectory: String): Boolean = false
    override suspend fun list(relativeDirectory: String): List<String> = emptyList()
    override fun uri(relativePath: String): String = "memory://$relativePath"
}

/** One device: its own database, library, search index and local content manager. */
internal class LocalDevice(
    directory: Path,
    name: String,
    val books: MutableMap<String, List<EpubArchiveEntry>> = HashMap(),
    excluded: (ShinsouRepository) -> Set<PublicationKey> = { emptySet() },
) {
    val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("$name.sqlite").toAbsolutePath()}")
    val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
    val repository = ShinsouRepository()
    val features = ContentFeatureRuntime(foundation = foundation, nowEpochMillis = { 100 }).also { runtime ->
        runtime.searchExcludedPublications = { excluded(repository) }
    }
    private val extractor = EpubArchiveExtractor { bytes, _ -> books.getValue(bytes.decodeToString().removePrefix("epub:")) }
    val store = LocalSplitMemoryStore()
    val manager = LocalContentManager(
        repository,
        LocalSplitNoFiles(),
        contentFoundation = foundation,
        epubArchiveExtractor = extractor,
        migrationStore = store,
        chapterNaming = localSplitNaming,
    )

    fun epub(name: String, entries: List<EpubArchiveEntry>): ImportedDocument {
        books[name] = entries
        return ImportedDocument("$name.epub", "epub:$name".encodeToByteArray())
    }

    /** What the app's backup action writes. */
    fun backup(): ByteArray {
        val publications = foundation.publications.all()
        val created = PortableContentBackupV2Service.create(
            state = BackupV2PortableState(
                legacySnapshot = repository.currentSnapshot,
                publications = publications,
                annotations = foundation.annotations.list(includeTombstones = true),
                rightsGrants = foundation.rightsGrants.all(),
                auxiliary = foundation.portableAuxiliaryState(),
            ),
            candidates = BackupV2AttachmentCandidate.allOf(publications),
            blobStore = foundation.blobStore,
            operationGate = features.operationGate,
            createdAtEpochMillis = 10,
        )
        return BackupV2BinaryCodec.encode(created.archive)
    }

    suspend fun restore(encoded: ByteArray) {
        val decoded = BackupV2BinaryCodec.decodeInspected(encoded)
        PortableContentBackupV2RestoreCoordinator(
            repository = repository,
            foundation = foundation,
            offlineStoreAuthorizer = HostContentBodyOfflineStoreAuthorizer(
                authority = foundation.rightsAuthority,
                durableGrant = foundation.rightsGrants::find,
                nowEpochMillis = { 100 },
            ),
        ).restore(decoded.inspection, encoded)
    }

    fun chaptersOf(mangaId: Long): List<Chapter> =
        repository.currentSnapshot.chapters.filter { it.mangaId == mangaId }.sortedBy { it.chapterNumber }

    fun close() {
        features.close()
        foundation.close()
        driver.close()
    }
}

/** Two devices over one directory, the second sharing the first's EPUB sources. */
internal suspend fun withLocalDevices(
    excluded: (ShinsouRepository) -> Set<PublicationKey> = { emptySet() },
    block: suspend (LocalDevice, LocalDevice) -> Unit,
) {
    val directory = java.nio.file.Files.createTempDirectory("shinsou-split-devices")
    val source = LocalDevice(directory, "source", excluded = excluded)
    val target = LocalDevice(directory, "target", source.books, excluded)
    try {
        block(source, target)
    } finally {
        source.close()
        target.close()
        directory.toFile().deleteRecursively()
    }
}

/** A zip-free EPUB: [documents] spine documents and a navigation document with [labels] by spine index. */
internal fun epubEntries(documents: Int, labels: Map<Int, String>): List<EpubArchiveEntry> {
    val list = ArrayList<EpubArchiveEntry>()
    fun add(path: String, text: String) {
        val bytes = text.encodeToByteArray()
        list += EpubArchiveEntry(path, bytes, compressedSizeBytes = bytes.size.toLong().coerceAtLeast(1))
    }
    fun doc(index: Int) = "ch${index.toString().padStart(3, '0')}.xhtml"
    add("mimetype", "application/epub+zip")
    add(
        "META-INF/container.xml",
        """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles>""" +
            """<rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
    )
    add(
        "OEBPS/content.opf",
        buildString {
            append("""<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="id" version="3.0">""")
            append("""<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:backup-round-trip</dc:identifier>""")
            append("<dc:title>Tale</dc:title><dc:language>en</dc:language></metadata><manifest>")
            append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
            append("""<item id="css" href="style.css" media-type="text/css"/>""")
            for (index in 0 until documents) append("""<item id="d$index" href="Text/${doc(index)}" media-type="application/xhtml+xml"/>""")
            append("</manifest><spine>")
            for (index in 0 until documents) append("""<itemref idref="d$index"/>""")
            append("</spine></package>")
        },
    )
    add(
        "OEBPS/nav.xhtml",
        buildString {
            append("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>""")
            labels.toSortedMap().forEach { (index, label) -> append("""<li><a href="Text/${doc(index)}">$label</a></li>""") }
            append("</ol></nav></body></html>")
        },
    )
    add("OEBPS/style.css", "p{margin:0}")
    for (index in 0 until documents) {
        add(
            "OEBPS/Text/${doc(index)}",
            """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Doc $index</title><link rel="stylesheet" href="../style.css"/></head>""" +
                "<body><p>Document $index</p><p>${"text ".repeat(900)}</p></body></html>",
        )
    }
    return list
}

/** The local titles of [repository] that are not in the library: what the composition leaves out of the search index. */
internal fun retiredLocalPublications(repository: ShinsouRepository): Set<PublicationKey> =
    repository.currentSnapshot.mangas
        .filter { it.source == dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID && !it.favorite }
        .mapNotNull { dev.shinsou.kmp.domain.model.decodeTypedLocalPublicationUrl(it.url) }
        .toSet()

/** The unit key of the chapter whose URL is [chapterUrl] (`local://typed/v1/<publication>/<acquisition>/<unit>`). */
internal fun unitOfChapterUrl(chapterUrl: String): String = chapterUrl.substringAfterLast('/')

/** Samples the heap used while it runs, to report the peak a scenario needs (an upper bound: garbage counts). */
internal class HeapPeak : AutoCloseable {
    @Volatile
    var peakBytes = 0L
        private set
    @Volatile
    private var running = true
    private val thread = Thread {
        val runtime = Runtime.getRuntime()
        while (running) {
            peakBytes = maxOf(peakBytes, runtime.totalMemory() - runtime.freeMemory())
            Thread.sleep(10)
        }
    }.apply {
        isDaemon = true
        start()
    }

    val peakMegabytes: Long get() = peakBytes / (1024 * 1024)

    override fun close() {
        running = false
        thread.join()
    }
}

/** Whether the scale tests run at their full size (`SHINSOU_PERF_FULL=1`, as in the reader tests). */
internal fun localSplitScaleFull(): Boolean =
    System.getProperty("shinsou.perf.full") == "true" || System.getenv("SHINSOU_PERF_FULL") == "1"
