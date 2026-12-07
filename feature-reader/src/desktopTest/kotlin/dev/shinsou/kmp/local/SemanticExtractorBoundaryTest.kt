package dev.shinsou.kmp.local

import dev.shinsou.kmp.reader.EpubSemanticExtractor
import dev.shinsou.kmp.reader.EpubSemanticStreamExtraction

import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.EpubPackage
import dev.shinsou.kmp.domain.content.EpubResource
import dev.shinsou.kmp.domain.content.EpubSpineDocument
import dev.shinsou.kmp.domain.content.EpubSpineNavigation
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import java.io.File
import kotlin.test.Test

/**
 * docs/reports/0012, problem 9 and its second round (item 1): what the reader's semantic extraction (search, speech and annotation,
 * [EpubSemanticExtractor], which reads a document as a stream) does with documents of every size in the heap the tests run in. Off unless
 * `SHINSOU_STRESS_SEMANTIC=1`; what each document took and what became of it is written to `build/reports/0012-stress.txt`. The documents are
 * made as they are read (no copy of one is held), so the heap measured is the extraction's alone:
 *
 *  - dense documents (133 bytes and 3.6 text nodes a record) of 5,000 records up to the one that is 8 MiB (the largest the renderer opens), and
 *    on to 3 MiB past it: the extraction reads them until it has 100,000 text nodes (27,800 records) and refuses what has more, at that node;
 *  - documents of 100,000 text nodes and as much markup that is not text (comments, scripts, attributes) as makes them 8 MiB, 16 MiB (the most the
 *    extraction reads) and 32 MiB (the most a rich text document is, refused for its size before a byte of it is read).
 */
class SemanticExtractorBoundaryTest {
    private fun emptyBlob(mediaType: String): BlobRef = BlobRef(
        blobId = "66666666-6666-4666-8666-666666666666",
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        byteSize = 0,
        mediaType = mediaType,
    )

    private fun navigation(): EpubSpineNavigation {
        val publication = PublicationKey("11111111-1111-4111-8111-111111111111")
        val unit = UnitKey(publication, "22222222-2222-4222-8222-222222222222")
        val scope = ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = publication,
            acquisitionId = "33333333-3333-4333-8333-333333333333",
            unitId = unit,
            contentRevision = 1,
        )
        val packageResource = EpubResource("package", "OPS/package.opf", ResourceRef("package", emptyBlob("application/oebps-package+xml")))
        val chapter = EpubResource("chapter", "OPS/chapter.xhtml", ResourceRef("chapter", emptyBlob("application/xhtml+xml")))
        val representation = ContentRepresentation.EpubSpine(
            representationId = "44444444-4444-4444-8444-444444444444",
            packageGraph = EpubPackage(
                archive = emptyBlob("application/epub+zip"),
                packageDocumentId = packageResource.id,
                resources = listOf(packageResource, chapter),
            ),
            documents = listOf(EpubSpineDocument("spine", chapter.href, chapter.id)),
        )
        return EpubSpineNavigation(scope, representation)
    }

    /** Generates a document of [records] dense records without holding it: the bytes come in slices. */
    private class DenseSource(private val records: Int, private val padding: Int = 0) {
        fun feedTo(sink: (ByteArray, Int, Int) -> Unit): Long {
            var total = 0L
            fun put(text: String) {
                val bytes = text.encodeToByteArray()
                total += bytes.size
                sink(bytes, 0, bytes.size)
            }
            put("<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>t</title></head><body>")
            val record = StringBuilder()
            repeat(records) { index ->
                record.setLength(0)
                record.append("<p>").append("一二三四五六七八九十零").append("<span class=\"a\">甲乙丙丁戊己</span>")
                if (index % 5 < 3) record.append("<span class=\"b\">子丑寅卯</span>") else record.append("abcdefghijklmnopqrstuvwxyzabcdefghi")
                record.append("abcdefghijklmn</p>")
                if (padding > 0) {
                    // Markup that is not text: a comment of [padding] characters between the records.
                    record.append("<!--").append("x".repeat(padding)).append("-->")
                }
                put(record.toString())
            }
            put("</body></html>")
            return total
        }
    }

    private fun run(label: String, heapMb: Long, source: DenseSource): String {
        val started = System.nanoTime()
        val before = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        var size = 0L
        val outcome = try {
            val extraction = EpubSemanticStreamExtraction(navigation(), 0, 1 shl 20) {}
            source.feedTo { bytes, offset, count ->
                size += count
                extraction.feed(bytes, offset, count)
            }
            val semantic = extraction.finish()
            "ok, ${semantic.blocks.size} text nodes, ${semantic.canonicalText.length} characters"
        } catch (_: OutOfMemoryError) {
            "OUT OF MEMORY"
        } catch (failure: IllegalArgumentException) {
            "refused: ${failure.message}"
        }
        val line = "RESULT\tsemantic extraction\t${heapMb}m\t$label, ${size / 1024} KiB\t$outcome\t${(System.nanoTime() - started) / 1_000_000} ms\theap before ${before / (1024 * 1024)} MB"
        println(line)
        return line
    }

    @Test
    fun theSemanticTextOfADocumentIsReadAsFarAsItsLimitsAllowInTheHeap() {
        if (System.getenv("SHINSOU_STRESS_SEMANTIC") != "1") return
        val heapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        val lines = ArrayList<String>()
        // The records of dense documents, up past the 8 MiB the renderer opens (63,000 records) to 100,000 (12.7 MiB).
        for (records in listOf(5_000, 25_312, 27_700, 27_900, 37_968, 63_000, 100_000)) {
            lines += run("$records dense records", heapMb, DenseSource(records))
        }
        // 100,000 text nodes (27,700 records) and padding that is not text up to the size of a document.
        for ((mib, label) in listOf(8 to "8 MiB (the renderer's largest)", 16 to "16 MiB (the extraction's largest)")) {
            // A record is about 130 bytes and a comment's markup 7 more: what is left of the size, less 64 KiB, is the comments' text.
            val padding = (mib * 1024 * 1024 - 64 * 1024) / 27_700 - 130 - 7
            lines += run("27,700 dense records, $label", heapMb, DenseSource(27_700, padding))
        }
        // More than a rich document may be (32 MiB): refused for its size, in the entry point, before any of it is read.
        val refused = try {
            EpubSemanticExtractor.extract(navigation(), 0, ByteArray(32 * 1024 * 1024))
            "ok"
        } catch (failure: IllegalArgumentException) {
            "refused: ${failure.message}"
        }
        lines += "RESULT\tsemantic extraction\t${heapMb}m\t32 MiB document\t$refused\t0 ms\t"
        val text = lines.joinToString("\n", postfix = "\n")
        File("build/reports").mkdirs()
        File("build/reports/0012-stress.txt").appendText(text)
    }
}
