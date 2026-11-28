package dev.shinsou.kmp.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.BoundedEpubArchiveExtractor
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.contract.ImportedDocument
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.files.AppFileSystem
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.reader.EpubPublicationResourceResolver
import dev.shinsou.kmp.reader.EpubRenderRequestFactory
import dev.shinsou.kmp.reader.EpubResourceReadGate
import dev.shinsou.kmp.reader.EpubSemanticDocumentFactory
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * A text converted to EPUB by calibre (a package at the archive root, a hash for its title, one
 * navigation point, a spine document per slice of text, listed against the order of its manifest) is
 * imported as a chapter per spine document, and each of them is shown as any EPUB is: its document and
 * what it links resolve through the private scheme from the content store.
 * The book is synthetic; it only has the shape of the one a reader reported.
 */
class LocalCalibreEpubImportTest {
    private val documents = 6
    private val hexTitle = "513aa11af294405ca1f0f96b88e9605f"

    private class MemoryStore : KeyValueStore {
        val values = HashMap<String, String>()
        override suspend fun getString(key: String): String? = values[key]
        override suspend fun putString(key: String, value: String) { values[key] = value }
        override suspend fun remove(key: String) { values.remove(key) }
    }

    private class NoFiles : AppFileSystem {
        override suspend fun write(relativePath: String, bytes: ByteArray) = Unit
        override suspend fun read(relativePath: String): ByteArray? = null
        override suspend fun exists(relativePath: String): Boolean = false
        override suspend fun delete(relativePath: String): Boolean = false
        override suspend fun deleteTree(relativeDirectory: String): Boolean = false
        override suspend fun list(relativeDirectory: String): List<String> = emptyList()
        override fun uri(relativePath: String): String = "memory://$relativePath"
    }

    private fun docName(index: Int) = "index_split_${index.toString().padStart(3, '0')}.html"

    private fun book(): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun put(name: String, body: String, stored: Boolean = false) {
                val bytes = body.encodeToByteArray()
                val entry = ZipEntry(name)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.compressedSize = bytes.size.toLong()
                    entry.crc = java.util.zip.CRC32().also { it.update(bytes) }.value
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
            put("mimetype", "application/epub+zip", stored = true)
            // A directory entry as Java and calibre write it: an empty deflate stream of two bytes.
            zip.putNextEntry(ZipEntry("META-INF/"))
            zip.closeEntry()
            put(
                "META-INF/container.xml",
                """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            )
            put(
                "toc.ncx",
                """<?xml version='1.0' encoding='utf-8'?><ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><head><meta content="x" name="dtb:uid"/></head><docTitle><text>$hexTitle</text></docTitle><navMap><navPoint id="n1" playOrder="1"><navLabel><text>Start</text></navLabel><content src="${docName(0)}"/></navPoint></navMap></ncx>""",
            )
            // Written in a different order than the spine, as the archive of the original is.
            (0 until documents).reversed().forEach { index ->
                val paragraphs = (0 until 40).joinToString("\n") { "\t<p class=\"calibre1\">Chapter ${index * 40 + it} ${"文字".repeat(60)}</p>\n" }
                put(
                    docName(index),
                    """<?xml version='1.0' encoding='utf-8'?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>$hexTitle</title><meta http-equiv="Content-Type" content="text/html; charset=utf-8"/><link href="stylesheet.css" rel="stylesheet" type="text/css"/><link href="page_styles.css" rel="stylesheet" type="text/css"/></head><body class="calibre">$paragraphs</body></html>""",
                )
            }
            put("page_styles.css", "@page { margin-bottom: 5pt; margin-top: 5pt }")
            put("stylesheet.css", ".calibre { display: block; margin: 0 5pt }\n.calibre1 { display: block; margin: 1em 0 }")
            // The manifest lists the documents against the spine: html<N> .. html1 for split 0 .. N-1.
            val manifest = (0 until documents).joinToString("") { index ->
                """<item href="${docName(index)}" id="html${documents - index}" media-type="application/xhtml+xml"/>"""
            }
            val spine = (0 until documents).joinToString("") { index -> """<itemref idref="html${documents - index}"/>""" }
            put(
                "content.opf",
                """<?xml version='1.0' encoding='utf-8'?><package xmlns="http://www.idpf.org/2007/opf" unique-identifier="uuid_id" version="2.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf"><dc:title>$hexTitle</dc:title><dc:language>en</dc:language><dc:creator>Unknown</dc:creator><dc:identifier id="uuid_id" opf:scheme="uuid">044423a0-6dd3-4043-8b8b-b72adf6c262d</dc:identifier></metadata><manifest>$manifest<item href="page_styles.css" id="page_css" media-type="text/css"/><item href="stylesheet.css" id="css" media-type="text/css"/><item href="toc.ncx" id="ncx" media-type="application/x-dtbncx+xml"/></manifest><spine toc="ncx">$spine</spine></package>""",
            )
        }
        return output.toByteArray()
    }

    private suspend fun <T> withManager(block: suspend (LocalContentManager, ShinsouRepository, ContentFoundationRuntime) -> T): T {
        val database = Files.createTempFile("shinsou-calibre-epub", ".sqlite")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            val foundation = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.V2_ACTIVE })
            val repository = ShinsouRepository()
            val manager = LocalContentManager(
                repository,
                NoFiles(),
                contentFoundation = foundation,
                epubArchiveExtractor = BoundedEpubArchiveExtractor(),
                chapterNaming = LocalChapterNaming(beginning = { "開頭" }, part = { "第${it}部分" }),
                migrationStore = MemoryStore(),
            )
            return block(manager, repository, foundation)
        } finally {
            driver.close()
            Files.deleteIfExists(database)
        }
    }

    @Test
    fun everyChapterOfTheBookRendersItsDocumentAndStylesheets() = runTest {
        withManager { manager, repository, foundation ->
            val imported = manager.importLocalDocuments(listOf(ImportedDocument("為了捧我推出道.epub", book()))).single()
            val chapters = repository.currentSnapshot.chapters.filter { it.mangaId == imported.mangaId }.sortedBy { it.chapterNumber }
            assertEquals(documents, chapters.size, "a chapter per spine document, as the navigation has none to go by")

            val factory = EpubRenderRequestFactory(foundation.blobStore)
            val semantic = EpubSemanticDocumentFactory(foundation.blobStore)
            chapters.forEachIndexed { index, row ->
                val session = assertNotNull(manager.loadReaderChapter(imported.mangaId, row.id).typedSession)
                val navigation = session.content.navigation as EpubSpineNavigation
                assertEquals(listOf(docName(index)), navigation.representation.documents.map { it.href })
                val request = factory.create(navigation, 0, resourceReadGate = EpubResourceReadGate { read -> read() })
                val resolver = EpubPublicationResourceResolver(request)
                val page = assertNotNull(resolver.resolve(request.documentUrl)).bytes.decodeToString()
                assertTrue("Chapter ${index * 40}" in page, "the document of chapter $index")
                listOf("stylesheet.css", "page_styles.css").forEach { css ->
                    assertTrue(resolver.contains(request.publicationRootUrl + css), "$css of chapter $index")
                    assertNotNull(resolver.resolve(request.publicationRootUrl + css))
                }
                assertTrue(semantic.createCancellable(navigation, 0, EpubResourceReadGate { read -> read() }).blocks.isNotEmpty())
            }
        }
    }

    @Test
    fun aPlaceholderPackageTitleGivesWayToTheFileNameWithoutChangingTheBooksIdentity() = runTest {
        withManager { manager, repository, foundation ->
            // One archive: the zip writer stamps entries with the clock, so two builds of it can differ by a second.
            val bytes = book()
            val imported = manager.importLocalDocuments(listOf(ImportedDocument("為了捧我推出道.epub", bytes))).single()

            assertEquals("為了捧我推出道", repository.manga(imported.mangaId)?.title)
            assertEquals("為了捧我推出道", foundation.publications.all().single().title)
            // The same file under another name is the same publication: the title is display text only.
            val key = foundation.publications.all().single().key
            manager.importLocalDocuments(listOf(ImportedDocument("another name.epub", bytes)))
            assertEquals(listOf(key), foundation.publications.all().map { it.key })
        }
    }
}
