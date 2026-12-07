package dev.shinsou.kmp.local

import java.io.File
import kotlin.test.Test

/**
 * docs/architecture/0012 stage T1: the extreme-EPUB matrix on the desktop JVM. Off by default (it is minutes and gigabytes);
 * `SHINSOU_PERF_EXTREME=1` turns it on, `SHINSOU_STRESS_SCENARIO=C1,C7` (or `all`, which leaves out the 4.5 GiB E1) picks the scenarios, and the heap is the
 * test JVM's (`SHINSOU_PERF_HEAP=128m`, the build passes it as `-Xmx`). Each scenario is imported twice, as rich text and with the EPUB
 * layout kept, and recorded in `build/reports/0012-stress.txt` (see [ExtremeStressHarness]).
 *
 * Further variables: `SHINSOU_STRESS_DOC_BYTES` (the size of the spine documents of C1 and C7, 22,000), `SHINSOU_STRESS_E1_GIB` (4.5) and
 * `SHINSOU_STRESS_E1_CHAPTERS` (600), `SHINSOU_STRESS_TIMEOUT_MIN` (45); `SHINSOU_STRESS_WRITE=<id>` writes the scenario's book to
 * `SHINSOU_STRESS_OUT` (`/tmp/shinsou-stress/ext/<id>.epub`) instead of importing it.
 */
class ExtremeEpubStressTest {
    private val enabled = System.getenv("SHINSOU_PERF_EXTREME") == "1"

    private class Scenario(
        val id: String,
        val title: String,
        val spec: () -> ExtremeEpubSpec,
        val modes: List<StressMode> = StressMode.entries,
        val heavy: Boolean = false,
    )

    private val docBytes: Long get() = System.getenv("SHINSOU_STRESS_DOC_BYTES")?.toLongOrNull() ?: 22_000L

    private val scenarios: List<Scenario> = listOf(
        Scenario("S0", "smoke: a small book of every kind of entry", {
            ExtremeEpubSpec(
                spineDocuments = 12, documentBytes = 30_000, documentMethod = ExtremeMethod.DEFLATE, metadataMethod = ExtremeMethod.DEFLATE,
                toc = ExtremeToc.Levels(listOf(2, 2, 3)), ncx = true, images = 4, imageBytes = 200_000, imageMethod = ExtremeMethod.DEFLATE,
            )
        }),
        Scenario("C1", "50,000 flat nav entries, 50,000 spine documents (nav above 4 MiB)", {
            ExtremeEpubSpec(spineDocuments = 50_000, documentBytes = docBytes, toc = ExtremeToc.Flat(50_000), tocLabelBytes = 90)
        }),
        Scenario("C1n", "50,000 nav entries over 3,000 documents (nav above 4 MiB, the rest small)", {
            ExtremeEpubSpec(spineDocuments = 3_000, documentBytes = 8_000, toc = ExtremeToc.Flat(50_000), tocLabelBytes = 90)
        }),
        Scenario("C7", "EPUB 2, NCX only, 50,000 entries over 50,000 documents", {
            ExtremeEpubSpec(spineDocuments = 50_000, documentBytes = docBytes, toc = ExtremeToc.Flat(50_000), nav = false, ncx = true)
        }),
        Scenario("C7n", "EPUB 2, NCX only, 40,000 entries over 3,000 documents (NCX above 4 MiB, the rest small)", {
            ExtremeEpubSpec(spineDocuments = 3_000, documentBytes = 8_000, toc = ExtremeToc.Flat(40_000), tocLabelBytes = 40, nav = false, ncx = true)
        }),
        Scenario("C2", "four levels, 20,000 leaves, nav below 4 MiB", {
            ExtremeEpubSpec(spineDocuments = 20_000, documentBytes = 6_000, toc = ExtremeToc.Levels(listOf(10, 10, 20, 10)), tocLabelBytes = 100)
        }),
        Scenario("C3", "80 nested levels", {
            ExtremeEpubSpec(spineDocuments = 80, documentBytes = 8_000, toc = ExtremeToc.Chain(80))
        }),
        Scenario("C4b", "one 30 MiB document with 8,000 #fragment entries", {
            ExtremeEpubSpec(
                spineDocuments = 1, documentBytes = (System.getenv("SHINSOU_STRESS_C4B_MIB")?.toLongOrNull() ?: 30L) * MIB, documentKind = ExtremeDocKind.SECTIONED,
                toc = ExtremeToc.Flat(8_000), tocFragmentsInFirstDocument = true,
            )
        }),
        Scenario("C4", "one 100 MiB document with 8,000 #fragment entries", {
            ExtremeEpubSpec(
                spineDocuments = 1, documentBytes = 100L * MIB, documentKind = ExtremeDocKind.SECTIONED,
                toc = ExtremeToc.Flat(8_000), tocFragmentsInFirstDocument = true,
            )
        }),
        Scenario("C5", "hostile labels (10 KB, emoji, RTL, control), broken and duplicate targets", {
            ExtremeEpubSpec(
                spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelBytes = 10_000,
                tocLabelStyle = ExtremeLabelStyle.HOSTILE, tocBrokenEvery = 7, tocDuplicateEvery = 5, ncx = true,
            )
        }),
        Scenario("C5a", "300 entries with labels of 10 KB (nothing else odd)", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelBytes = 10_000)
        }),
        Scenario("C5b", "300 entries with emoji, RTL marks and zero-width characters in short labels", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.HOSTILE)
        }),
        Scenario("C5d", "300 entries with a C1 control character (U+0085) in the label", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.CONTROL)
        }),
        Scenario("C5e", "300 entries with line breaks, tabs and indentation inside the label (a pretty-printed navigation)", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.WHITESPACE)
        }),
        Scenario("C5b1", "300 entries with an emoji in the label", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.EMOJI)
        }),
        Scenario("C5b2", "300 entries with Hebrew letters in the label", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.RTL)
        }),
        Scenario("C5b3", "300 entries with a bidi override and a right-to-left mark in the label", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.BIDI_OVERRIDE)
        }),
        Scenario("C5b4", "300 entries with a zero-width space in the label", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.ZERO_WIDTH)
        }),
        Scenario("C5f", "300 entries with a line break and indentation before and after the title", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.WHITESPACE_EDGE)
        }),
        Scenario("C5g", "300 entries with a line break between the words of the title", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.NEWLINE_INNER)
        }),
        Scenario("C5h", "300 entries with a tab between the words of the title", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocLabelStyle = ExtremeLabelStyle.TAB_INNER)
        }),
        Scenario("C5c", "300 entries, every 7th a broken link, every 5th a duplicate target", {
            ExtremeEpubSpec(spineDocuments = 300, documentBytes = 8_000, toc = ExtremeToc.Flat(300), tocBrokenEvery = 7, tocDuplicateEvery = 5)
        }),
        Scenario("C6", "100,000 page-list entries", {
            ExtremeEpubSpec(spineDocuments = 200, documentBytes = 8_000, pageListItems = 100_000)
        }),
        Scenario("D1", "one 30 MB paragraph with no tag in it", {
            ExtremeEpubSpec(spineDocuments = 1, documentBytes = System.getenv("SHINSOU_STRESS_D1_BYTES")?.toLongOrNull() ?: 30_000_000, documentKind = ExtremeDocKind.LONG_PARAGRAPH)
        }),
        Scenario("D1a", "one paragraph of ASCII text with no tag in it (a line of one byte a character), the size from SHINSOU_STRESS_D1A_BYTES (33,000,000)", {
            ExtremeEpubSpec(spineDocuments = 1, documentBytes = System.getenv("SHINSOU_STRESS_D1A_BYTES")?.toLongOrNull() ?: 33_000_000, documentKind = ExtremeDocKind.LONG_ASCII_PARAGRAPH)
        }),
        // Documents the renderer takes (at most 8 MiB each) with more markup in all than the held path takes: read in parts (docs/reports/0012, second round).
        Scenario("H4", "4 dense documents of 7.99 MiB each (32 MiB of markup in all)", {
            ExtremeEpubSpec(spineDocuments = 4, documentRecords = 63_000, documentKind = ExtremeDocKind.DENSE, toc = ExtremeToc.Flat(4))
        }),
        Scenario("H16", "16 dense documents of 4 MiB each (64 MiB of markup in all)", {
            ExtremeEpubSpec(spineDocuments = 16, documentRecords = 31_500, documentKind = ExtremeDocKind.DENSE, toc = ExtremeToc.Flat(16))
        }),
        // 249,000 records and the heading are within the 250,000 blocks of a document the rich reading takes (250,000 records and the heading are one over: TOO_LARGE).
        Scenario("D1b", "documents of 249,000 blocks and about 398,000 spans (about 32 MiB each)", {
            val documents = System.getenv("SHINSOU_STRESS_D1B_DOCS")?.toIntOrNull() ?: 4
            ExtremeEpubSpec(spineDocuments = documents, documentRecords = System.getenv("SHINSOU_STRESS_D1B_RECORDS")?.toLongOrNull() ?: 249_000, documentKind = ExtremeDocKind.DENSE, toc = ExtremeToc.Flat(documents))
        }),
        Scenario("PN", "N small XHTML documents, N from SHINSOU_STRESS_PN (5,000)", {
            val count = System.getenv("SHINSOU_STRESS_PN")?.toIntOrNull() ?: 5_000
            ExtremeEpubSpec(spineDocuments = count, documentBytes = 2_000, toc = ExtremeToc.Flat(count))
        }),
        Scenario("P2a", "10,000 XHTML documents (the chapter limit)", {
            ExtremeEpubSpec(spineDocuments = 10_000, documentBytes = 3_000, toc = ExtremeToc.Flat(10_000))
        }),
        Scenario("P2b", "10,001 XHTML documents (one past the chapter limit)", {
            ExtremeEpubSpec(spineDocuments = 10_001, documentBytes = 3_000, toc = ExtremeToc.Flat(10_001))
        }),
        // docs/architecture/0011 section 6.2: an archive of exactly 100,000 entries (the most a book may have), every document with its picture.
        Scenario("P100k", "100,000 ZIP entries: 49,998 small XHTML documents, each with its own picture", {
            ExtremeEpubSpec(spineDocuments = 49_998, documentBytes = 2_000, images = 49_998, imageBytes = 200, toc = ExtremeToc.Flat(49_998))
        }),
        Scenario("E1", "about 4.5 GiB, ZIP64, every entry DEFLATE", {
            val chapters = System.getenv("SHINSOU_STRESS_E1_CHAPTERS")?.toIntOrNull() ?: 600
            val gib = System.getenv("SHINSOU_STRESS_E1_GIB")?.toDoubleOrNull() ?: 4.5
            val imageBytes = ((gib * 1024 * MIB - chapters * 30_000L) / chapters).toLong().coerceIn(1_000L, Int.MAX_VALUE.toLong()).toInt()
            ExtremeEpubSpec(
                spineDocuments = chapters, documentBytes = 80_000, documentMethod = ExtremeMethod.DEFLATE, metadataMethod = ExtremeMethod.DEFLATE,
                images = chapters, imageBytes = imageBytes, imageMethod = ExtremeMethod.DEFLATE, imageDeflate = ExtremeDeflate.STORED_BLOCKS,
                toc = ExtremeToc.Flat(chapters), zip = ExtremeZip.ZIP64_FULL,
            )
        }, heavy = true),
    )

    @Test
    fun theExtremeScenarios() {
        if (!enabled) return
        val wanted = (System.getenv("SHINSOU_STRESS_SCENARIO") ?: "all").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val chosen = if (wanted.any { it.equals("all", ignoreCase = true) }) {
            scenarios.filter { !it.heavy }
        } else {
            wanted.map { id -> scenarios.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: error("No scenario $id; known: ${scenarios.map { it.id }}") }
        }
        System.getenv("SHINSOU_STRESS_WRITE")?.let { id ->
            val scenario = scenarios.first { it.id.equals(id, ignoreCase = true) }
            val target = File(System.getenv("SHINSOU_STRESS_OUT") ?: "/tmp/shinsou-stress/ext/${scenario.id}.epub")
            target.parentFile.mkdirs()
            ExtremeEpubSource(scenario.spec()).writeTo(target)
            println("wrote ${target.absolutePath} (${target.length()} bytes)")
            return
        }
        chosen.forEach { scenario ->
            println("== ${scenario.id}: ${scenario.title} (max heap ${Runtime.getRuntime().maxMemory() / MIB} MB)")
            val records = ArrayList<StressRecord>()
            if (scenario.heavy && File("/tmp").usableSpace < 15L * 1024 * MIB) {
                val skipped = StressRecord(scenario.id, StressMode.RICH)
                skipped.detail = "not run: less than 15 GiB free in /tmp (${File("/tmp").usableSpace / MIB} MiB)"
                ExtremeStressHarness.write(listOf(skipped))
                return@forEach
            }
            val started = System.nanoTime()
            val source = try {
                ExtremeEpubSource(scenario.spec())
            } catch (failure: Throwable) {
                val broken = StressRecord(scenario.id, StressMode.RICH)
                broken.detail = "the generator itself failed: ${failure.javaClass.simpleName}: ${failure.message}"
                ExtremeStressHarness.write(listOf(broken))
                return@forEach
            }
            val initMillis = (System.nanoTime() - started) / 1_000_000
            val onlyModes = System.getenv("SHINSOU_STRESS_MODES")?.split(',')?.map { it.trim().uppercase() }
            scenario.modes.filter { onlyModes == null || it.name in onlyModes || it.name.substringBefore('_') in onlyModes }.forEach { mode ->
                val record = ExtremeStressHarness.run(scenario.id, mode, "${scenario.id}.epub", source)
                record.notes += "generator: ${source.entryCount} entries, ${source.tocEntryCount} table of contents entries, made in $initMillis ms; " +
                    "package ${source.packageBytes / 1024} KiB, nav ${source.navBytes / 1024} KiB, ncx ${source.ncxBytes / 1024} KiB (limit 4096 KiB each)"
                records += record
                ExtremeStressHarness.write(listOf(record))
            }
        }
    }
}
