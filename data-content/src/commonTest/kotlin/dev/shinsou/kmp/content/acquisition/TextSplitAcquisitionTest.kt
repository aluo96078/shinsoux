package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ContentBlobStage
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.MAX_CONTENT_METADATA_JSON_CHARS
import dev.shinsou.kmp.domain.content.distinctBlobBytes
import dev.shinsou.kmp.domain.model.distinctBlobBytes
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.PublicationKey
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TextSplitAcquisitionTest {
    private val base = "local-plain_text:sha256:fixture"

    private fun planAt(text: String, vararg markers: String): TextSplitPlan = TextSplitPlan(
        detectorVersion = 1,
        chapters = listOf(TextSplitChapter(0, "Intro", TextSplitChapterKind.LEADING)) +
            markers.map { marker ->
                TextSplitChapter(text.indexOf(marker), marker.trim(), TextSplitChapterKind.HEADING)
            },
    )

    private fun targetFor(plan: TextSplitPlan, key: String = "11111111-1111-4111-8111-111111111111") = LocalAcquisitionTarget(
        publicationKey = PublicationKey(key),
        publicationTitle = "Book",
        stableImportId = plan.splitImportId(base),
        unitTitle = "Book",
        contentRevision = 0,
        acquiredAtEpochMillis = 100,
    )

    private val text = "Intro text\n\nChapter 1\nalpha\n\nChapter 2\nbeta\n\nChapter 3\ngamma\n"

    private fun split(text: String, plan: TextSplitPlan, store: InMemoryContentBlobStore = InMemoryContentBlobStore()) =
        TextAcquisitionService(store).acquireSplit(
            TextAcquisitionRequest(targetFor(plan), text.encodeToByteArray()),
            plan,
        )

    @Test
    fun aPlanBecomesOneUnitManifestAndBlobPerChapterWhoseTextsJoinToTheSource() {
        val plan = planAt(text, "Chapter 1", "Chapter 2", "Chapter 3")
        val store = InMemoryContentBlobStore()
        val result = split(text, plan, store)

        assertEquals(4, result.units.size)
        assertEquals(4, result.publishedBlobs.size)
        assertEquals(4, store.count)
        assertEquals(listOf(0, 1, 2, 3), result.units.map { it.ordinal })
        assertEquals(listOf("Intro", "Chapter 1", "Chapter 2", "Chapter 3"), result.units.map { it.title })
        assertEquals(AcquisitionOrigin.LocalText, result.acquisition.origin)
        assertEquals(plan, TextSplitPlan.fromCanonicalJson(requireNotNull(result.acquisition.splitPlanJson)))
        assertEquals(plan, result.metadata.splitPlan)

        val bodies = result.representations.map { representation ->
            val plain = representation as ContentRepresentation.PlainText
            val bytes = requireNotNull(store.read(plain.resource.blob))
            assertEquals(plain.canonicalUtf16Length, bytes.decodeToString().length)
            plain.blocks.forEach { block -> assertTrue(block.endUtf16 <= plain.canonicalUtf16Length) }
            bytes.decodeToString()
        }
        assertEquals(text, bodies.joinToString(""))
        // The chapter text includes its heading line.
        assertTrue(bodies[1].startsWith("Chapter 1\n"))
        assertEquals(4, result.manifests.map { it.manifestId }.distinct().size)
        assertEquals(4, result.units.map { it.key }.distinct().size)
        // The metadata chapters are ranges of the canonical text.
        assertEquals(listOf(0, text.indexOf("Chapter 1"), text.indexOf("Chapter 2"), text.indexOf("Chapter 3")), result.metadata.chapters.map { it.startUtf16 })
        assertEquals(text.length, result.metadata.chapters.last().endUtf16)
    }

    @Test
    fun theBytesOfASplitTextAreOneBlobPerChapterAndAreAskedForOnceAsTheirTotal() {
        val plan = planAt(text, "Chapter 1", "Chapter 2", "Chapter 3")
        val asked = ArrayList<Long>()
        val result = TextAcquisitionService(InMemoryContentBlobStore(), authorizeOfflineStore = { asked += it })
            .acquireSplit(TextAcquisitionRequest(targetFor(plan), text.encodeToByteArray()), plan)

        val declared = result.manifests.sumOf { requireNotNull(it.declaredSizeBytes) }
        assertEquals(text.encodeToByteArray().size.toLong(), declared, "the chapters tile the text")
        assertEquals(declared, result.manifests.distinctBlobBytes())
        assertEquals(declared, result.publicationDraft.distinctBlobBytes())
        assertEquals(listOf(declared), asked)
    }

    @Test
    fun theSingleUnitAccessorsRefuseASplitResult() {
        val result = split(text, planAt(text, "Chapter 1"))
        assertFailsWith<IllegalStateException> { result.unit }
        assertFailsWith<IllegalStateException> { result.manifest }
        assertFailsWith<IllegalStateException> { result.readingScope }
        assertEquals(2, result.readingScopes.size)
    }

    @Test
    fun theSameFileAndPlanGiveTheSameIdentitiesTwice() {
        val plan = planAt(text, "Chapter 1", "Chapter 2")
        val first = split(text, plan)
        val second = split(text, plan)
        assertEquals(first.units.map { it.key }, second.units.map { it.key })
        assertEquals(first.manifests.map { it.manifestId }, second.manifests.map { it.manifestId })
        assertEquals(first.acquisition.id, second.acquisition.id)
        assertEquals(
            first.representations.map { (it as ContentRepresentation.PlainText).blocks },
            second.representations.map { (it as ContentRepresentation.PlainText).blocks },
        )
        assertEquals(first.metadata.chapters, second.metadata.chapters)
    }

    @Test
    fun anotherPlanGivesOtherUnitIdsButBlockIdsOfAnUnchangedChapterStay() {
        val a = planAt(text, "Chapter 1", "Chapter 2", "Chapter 3")
        val b = planAt(text, "Chapter 1", "Chapter 3")
        val first = split(text, a)
        val second = split(text, b)
        // No unit id is shared, not even by the chapters whose text did not change: the store keeps
        // unit ids unique across publications.
        assertTrue(first.units.map { it.key.value }.intersect(second.units.map { it.key.value }.toSet()).isEmpty())
        assertNotEquals(first.acquisition.id, second.acquisition.id)
        fun blockIds(result: ContentAcquisitionResult<*>, title: String) =
            (result.representations[result.units.indexOfFirst { it.title == title }] as ContentRepresentation.PlainText).blocks.map { it.blockId }
        assertEquals(blockIds(first, "Chapter 3"), blockIds(second, "Chapter 3"))
        // Same file, same plan: same ids (a fresh store included).
        assertEquals(first.units.map { it.key }, split(text, a).units.map { it.key })
    }

    @Test
    fun unitIdentityDoesNotDependOnOrdinalOrTitleWithinOnePlanIdentity() {
        val plan = planAt(text, "Chapter 1", "Chapter 2")
        val target = targetFor(plan)
        val service = TextAcquisitionService(InMemoryContentBlobStore())
        val deriver = LocalAcquisitionIdentityDeriver()
        val seed = deriver.chapterSeed("c".repeat(64), 0)
        assertEquals(
            deriver.unitId(target, LocalContentFormat.PLAIN_TEXT, seed),
            deriver.unitId(target.copy(unitTitle = "other", acquiredAtEpochMillis = 5), LocalContentFormat.PLAIN_TEXT, seed),
        )
        assertNotEquals(
            deriver.unitId(target, LocalContentFormat.PLAIN_TEXT, seed),
            deriver.unitId(target, LocalContentFormat.PLAIN_TEXT, deriver.chapterSeed("c".repeat(64), 1)),
        )
        assertTrue(service.acquireSplit(TextAcquisitionRequest(target, text.encodeToByteArray()), plan).units.isNotEmpty())
    }

    @Test
    fun identicalChaptersGetDistinctIdsByOccurrence() {
        val repeated = "Intro\n\nSame\nbody\n\nSame\nbody\n\nSame\nbody\n"
        val plan = TextSplitPlan(
            1,
            listOf(
                TextSplitChapter(0, "Intro", TextSplitChapterKind.LEADING),
                TextSplitChapter(repeated.indexOf("Same"), "Same", TextSplitChapterKind.HEADING),
                TextSplitChapter(repeated.indexOf("Same", repeated.indexOf("Same") + 1), "Same", TextSplitChapterKind.HEADING),
                TextSplitChapter(repeated.lastIndexOf("Same"), "Same", TextSplitChapterKind.HEADING),
            ),
        )
        val store = InMemoryContentBlobStore()
        val result = split(repeated, plan, store)
        assertEquals(4, result.units.map { it.key }.distinct().size)
        assertEquals(4, result.manifests.map { it.manifestId }.distinct().size)
        assertEquals(4, result.publishedBlobs.map { it.reference.blobId }.distinct().size)
        val resources = result.representations.map { (it as ContentRepresentation.PlainText).resource.id }
        assertEquals(4, resources.distinct().size)
    }

    @Test
    fun exactlyDuplicatedChapterTextsAreToldApartByTheirOccurrence() {
        val repeated = "Same\nbody\nSame\nbody\nSame\nbody\n"
        val plan = TextSplitPlan(
            1,
            listOf(
                TextSplitChapter(0, "Same", TextSplitChapterKind.HEADING),
                TextSplitChapter(10, "Same", TextSplitChapterKind.HEADING),
                TextSplitChapter(20, "Same", TextSplitChapterKind.HEADING),
            ),
        )
        val result = split(repeated, plan)
        val digests = result.manifests.map { (it.representations.single() as ContentRepresentation.PlainText).resource.blob.plaintextDigest }
        assertEquals(1, digests.distinct().size, "the bodies are byte-identical")
        assertEquals(3, result.units.map { it.key.value }.distinct().size)
        assertEquals(3, result.manifests.map { it.manifestId }.distinct().size)
    }

    @Test
    fun aPlanOfOneChapterIsTheUnsplitImport() {
        val plan = TextSplitPlan(1, listOf(TextSplitChapter(0, "", TextSplitChapterKind.LEADING)))
        val target = targetFor(plan)
        assertEquals(base, target.stableImportId)
        val split = TextAcquisitionService(InMemoryContentBlobStore())
            .acquireSplit(TextAcquisitionRequest(target, text.encodeToByteArray()), plan)
        val plain = TextAcquisitionService(InMemoryContentBlobStore())
            .acquire(TextAcquisitionRequest(target, text.encodeToByteArray()))
        assertEquals(plain.unit.key, split.unit.key)
        assertEquals(plain.manifest.manifestId, split.manifest.manifestId)
        assertEquals(null, split.acquisition.splitPlanJson)
    }

    @Test
    fun theStoredPlanFieldIsAbsentWhenThereIsNoPlanSoOldRowsAndWritersStayCompatible() {
        val json = kotlinx.serialization.json.Json { encodeDefaults = true; explicitNulls = true; ignoreUnknownKeys = false }
        val plan = planAt(text, "Chapter 1")
        val unsplit = TextAcquisitionService(InMemoryContentBlobStore())
            .acquire(TextAcquisitionRequest(targetFor(plan).copy(stableImportId = base), text.encodeToByteArray()))
            .acquisition
        val encodedUnsplit = json.encodeToString(dev.shinsou.kmp.domain.model.Acquisition.serializer(), unsplit)
        assertTrue("splitPlanJson" !in encodedUnsplit)
        assertEquals(unsplit, json.decodeFromString(dev.shinsou.kmp.domain.model.Acquisition.serializer(), encodedUnsplit))

        val splitAcquisition = split(text, plan).acquisition
        val encodedSplit = json.encodeToString(dev.shinsou.kmp.domain.model.Acquisition.serializer(), splitAcquisition)
        assertTrue("splitPlanJson" in encodedSplit)
        assertEquals(splitAcquisition, json.decodeFromString(dev.shinsou.kmp.domain.model.Acquisition.serializer(), encodedSplit))
    }

    @Test
    fun theTargetMustCarryThePlanInItsImportId() {
        val plan = planAt(text, "Chapter 1")
        val wrong = targetFor(plan).copy(stableImportId = base)
        assertFailsWith<IllegalArgumentException> {
            TextAcquisitionService(InMemoryContentBlobStore())
                .acquireSplit(TextAcquisitionRequest(wrong, text.encodeToByteArray()), plan)
        }
    }

    @Test
    fun anInvalidPlanOrTooManyChaptersWritesNothing() {
        val store = InMemoryContentBlobStore()
        val badPlan = TextSplitPlan(1, listOf(TextSplitChapter(0, "a", TextSplitChapterKind.HEADING), TextSplitChapter(3, "b", TextSplitChapterKind.HEADING)))
        assertFailsWith<IllegalArgumentException> {
            TextAcquisitionService(store).acquireSplit(TextAcquisitionRequest(targetFor(badPlan), text.encodeToByteArray()), badPlan)
        }
        val plan = planAt(text, "Chapter 1", "Chapter 2")
        assertFailsWith<IllegalArgumentException> {
            TextAcquisitionService(store, policy = TextAcquisitionPolicy(maximumChapters = 2))
                .acquireSplit(TextAcquisitionRequest(targetFor(plan), text.encodeToByteArray()), plan)
        }
        assertEquals(0, store.count)
        assertEquals(0, store.pendingReceiptCount)
    }

    @Test
    fun theOfflineStoreIsAuthorizedOnceForTheTotalBeforeAnyBlobIsWritten() {
        val plan = planAt(text, "Chapter 1", "Chapter 2")
        val store = InMemoryContentBlobStore()
        val authorized = mutableListOf<Long>()
        val countAtAuthorization = mutableListOf<Int>()
        TextAcquisitionService(
            store,
            authorizeOfflineStore = { bytes ->
                authorized += bytes
                countAtAuthorization += store.count
            },
        ).acquireSplit(TextAcquisitionRequest(targetFor(plan), text.encodeToByteArray()), plan)
        assertEquals(listOf(text.encodeToByteArray().size.toLong()), authorized)
        assertEquals(listOf(0), countAtAuthorization)

        val denied = InMemoryContentBlobStore()
        assertFailsWith<IllegalStateException> {
            TextAcquisitionService(denied, authorizeOfflineStore = { error("denied") })
                .acquireSplit(TextAcquisitionRequest(targetFor(plan), text.encodeToByteArray()), plan)
        }
        assertEquals(0, denied.count)
    }

    @Test
    fun aPlanTooBigForTheStoreIsRefusedBeforeAnyBlobWrite() {
        // Titles of 200 characters in 10,000 chapters: the plan and the units outgrow one metadata row.
        val chapterCount = MAX_TEXT_SPLIT_CHAPTERS
        val source = buildString { repeat(chapterCount) { append("c").append(it).append('\n') } }
        var offset = 0
        val chapters = (0 until chapterCount).map { index ->
            TextSplitChapter(offset, "t".repeat(MAX_SPLIT_TITLE_CHARS), TextSplitChapterKind.HEADING, volumeTitle = "v".repeat(MAX_SPLIT_TITLE_CHARS))
                .also { offset += "c$index\n".length }
        }
        val plan = TextSplitPlan(1, chapters)
        val store = InMemoryContentBlobStore()
        var authorized = false
        val failure = assertFailsWith<TextSplitTooLargeException> {
            TextAcquisitionService(store, authorizeOfflineStore = { authorized = true })
                .acquireSplit(TextAcquisitionRequest(targetFor(plan), source.encodeToByteArray()), plan)
        }
        assertTrue(failure.estimatedJsonChars > MAX_CONTENT_METADATA_JSON_CHARS)
        assertEquals(MAX_CONTENT_METADATA_JSON_CHARS, failure.maximumJsonChars)
        assertEquals(0, store.count)
        assertEquals(0, store.pendingReceiptCount)
        assertEquals(false, authorized, "nothing was authorized for a split that cannot be stored")
    }

    @Test
    fun aTenThousandChapterPlanWithPlainTitlesFits() {
        val chapterCount = MAX_TEXT_SPLIT_CHAPTERS
        val source = buildString { repeat(chapterCount) { append("c").append(it).append('\n') } }
        var offset = 0
        val chapters = (0 until chapterCount).map { index ->
            TextSplitChapter(offset, "第${index + 1}章 标题", TextSplitChapterKind.HEADING)
                .also { offset += "c$index\n".length }
        }
        val plan = TextSplitPlan(1, chapters)
        val result = split(source, plan)
        assertEquals(chapterCount, result.units.size)
        assertEquals(chapterCount, result.publishedBlobs.size)
    }

    @Test
    fun aBlankTitleIsTheChaptersNumberUntilTheUiNamesIt() {
        val source = "lead\n\nChapter 1\nbody\n"
        val plan = TextSplitPlan(
            1,
            listOf(
                TextSplitChapter(0, "", TextSplitChapterKind.LEADING),
                TextSplitChapter(source.indexOf("Chapter 1"), "", TextSplitChapterKind.PART, partNumber = 2),
            ),
        )
        assertEquals(listOf("1", "2"), split(source, plan).units.map { it.title })
    }

    @Test
    fun cancellationStopsBetweenBlobsAndLeavesNothingBehind() {
        val plan = planAt(text, "Chapter 1", "Chapter 2", "Chapter 3")
        val store = InMemoryContentBlobStore()
        var checkpoints = 0
        val publishedAtCancel = mutableListOf<Int>()
        val service = TextAcquisitionService(
            store,
            cancellationCheckpoint = {
                checkpoints++
                // Past the building of the graph, inside the blob writes.
                if (store.count >= 2) {
                    publishedAtCancel += store.count
                    throw CancellationException("import left")
                }
            },
        )
        assertFailsWith<CancellationException> {
            service.acquireSplit(TextAcquisitionRequest(targetFor(plan), text.encodeToByteArray()), plan)
        }
        assertTrue(publishedAtCancel.isNotEmpty())
        assertTrue(checkpoints > 0)
        assertEquals(0, store.pendingReceiptCount, "the receipts of the blobs already written are given up")
    }

    @Test
    fun cancellationBeforeAnyWriteLeavesTheStoreUntouched() {
        val plan = planAt(text, "Chapter 1")
        val store = InMemoryContentBlobStore()
        val service = TextAcquisitionService(store, cancellationCheckpoint = { throw CancellationException("early") })
        assertFailsWith<CancellationException> {
            service.acquireSplit(TextAcquisitionRequest(targetFor(plan), text.encodeToByteArray()), plan)
        }
        assertEquals(0, store.count)
        assertEquals(0, store.pendingReceiptCount)
    }

    @Test
    fun aFailingBlobWriteGivesUpTheEarlierReceipts() {
        val plan = planAt(text, "Chapter 1", "Chapter 2")
        val inner = InMemoryContentBlobStore()
        var begun = 0
        val flaky = object : dev.shinsou.kmp.content.blob.ContentBlobStore by inner {
            override fun beginStage(expectedSizeBytes: Long?, mediaType: String): ContentBlobStage {
                if (++begun == 3) error("disk full")
                return inner.beginStage(expectedSizeBytes, mediaType)
            }
        }
        assertFailsWith<IllegalStateException> {
            TextAcquisitionService(flaky).acquireSplit(TextAcquisitionRequest(targetFor(plan), text.encodeToByteArray()), plan)
        }
        assertEquals(0, inner.pendingReceiptCount)
    }

    @Test
    fun theBlockLimitHoldsPerChapter() {
        val paragraphs = buildString { repeat(50) { append("p").append(it).append("\n\n") } }
        val source = "Intro\n\n$paragraphs"
        val plan = TextSplitPlan(
            1,
            listOf(
                TextSplitChapter(0, "", TextSplitChapterKind.LEADING),
                TextSplitChapter(source.indexOf("p0"), "all", TextSplitChapterKind.HEADING),
            ),
        )
        val result = TextAcquisitionService(InMemoryContentBlobStore(), policy = TextAcquisitionPolicy(maximumBlocks = 10))
            .acquireSplit(TextAcquisitionRequest(targetFor(plan), source.encodeToByteArray()), plan)
        val blocks = (result.representations[1] as ContentRepresentation.PlainText).blocks
        assertTrue(blocks.size <= 10, "merged into at most ten blocks, was ${blocks.size}")
        assertContentEquals(listOf(0), listOf(blocks.first().startUtf16))
    }
}
