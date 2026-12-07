package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.BlobPublishReceipt
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.ContentBlobStoreException
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.MAX_CONTENT_METADATA_JSON_CHARS
import dev.shinsou.kmp.domain.content.MAX_STORABLE_TEXT_BLOCKS
import dev.shinsou.kmp.domain.content.RICH_LAYOUT_MEDIA_TYPE
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.RichTextAttachment
import dev.shinsou.kmp.domain.content.RichTextLayout
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.TextBlock
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.UnitKey

/*
 * Publishing a text too large to hold, a chapter at a time (docs/architecture/0011 section 3.3, pass 4). The chapters are
 * read twice from the decoded text on disk: round 4a computes what every chapter is (digest, size, seed, block count) and
 * keeps only that; the whole graph is checked and authorized; round 4b reads each chapter again, makes its blocks,
 * streams its text into the blob store and keeps the manifest. No round holds the text of more than one chapter, and no
 * round holds the blocks of more than one. The blob of a chapter has an id derived from the import, so an import that was
 * interrupted finds the blobs the earlier one published and does not write them again (section 3.8).
 */

/** What a publication of a large text made: its chapters and how many of their blobs an earlier, interrupted import had published. */
@Suppress("LongParameterList") // What one publication of a large text made, set once where it is built.
public class LargeTextAcquisitionMetadata(
    public val sourceEncoding: SourceTextEncoding,
    public val hadByteOrderMark: Boolean,
    /** The plan the text was cut by. */
    public val splitPlan: TextSplitPlan,
    /** The blocks of all chapters together: at most [LargeTextRules.BLOCK_BUDGET] (more only for a book of more chapters than that). */
    public val blockCount: Int,
    /** How many chapter blobs were published by this import. */
    public val publishedChapters: Int,
    /** How many chapter blobs an earlier import of the same file had published already, and this one claimed instead. */
    public val reusedChapters: Int,
    /** Chapters of a rich import whose layout lost its styles to the store's limits (docs/architecture/0010); 0 for any other import. */
    public val layoutDegradedChapters: Int = 0,
    /** Chapters of a rich import that have no layout at all (it did not fit even cut down): they read as plain text. */
    public val layoutlessChapters: Int = 0,
)

/**
 * What a rich import of a book too large to hold adds to the publication of a large text (docs/architecture/0011 stage S7): the
 * [book], whose layout is cut chapter by chapter, the resources of its pictures ([images], as the EPUB version of the same file
 * names them, so the blobs are shared) and how to claim the blob of the picture at an index ([publishImage]).
 */
internal class LargeRichInput(
    val book: LargeRichBook,
    val images: List<ResourceRef>,
    val publishImage: (Int) -> BlobPublishReceipt,
)

/**
 * The most blocks a chapter of [chapterChars] characters of a text of [totalChars] has: its share of
 * [LargeTextRules.BLOCK_BUDGET] by length, at least one, and never more than a manifest can store.
 */
internal fun largeBlockCap(chapterChars: Int, totalChars: Int): Int =
    (LargeTextRules.BLOCK_BUDGET.toLong() * chapterChars / maxOf(totalChars, 1)).toInt().coerceIn(1, MAX_STORABLE_TEXT_BLOCKS)

/**
 * The blocks of a chapter, as ranges of its own text: a block per paragraph, or consecutive paragraphs merged when the
 * chapter has more than [cap]. The chapter's own headings do not cut blocks (the chapter is a unit already, and a heading
 * quoted in a body would make a chapter that cannot fit its cap).
 *
 * The ranges are the ones [paragraphRanges] and [mergedBlockRanges] give (a test proves it), made without a list of every
 * paragraph: a chapter of 8 MiB of one-character paragraphs has millions of them, more than a phone's heap holds as objects.
 * The paragraphs are counted, then visited once more to keep only the starts and ends the blocks need (docs/architecture/0011 stage S5).
 */
internal fun largeBlockRanges(chapterText: String, cap: Int, cancellationCheckpoint: () -> Unit): List<TextRange> {
    var paragraphCount = 0
    forEachParagraph(chapterText, cancellationCheckpoint) { _, _ -> paragraphCount++ }
    if (paragraphCount == 0) return listOf(TextRange(0, 0))
    val blockCount = if (paragraphCount <= cap) {
        paragraphCount
    } else {
        blockCountOf(paragraphCount, smallestParagraphsPerBlock(listOf(paragraphCount), cap))
    }
    // Block i holds paragraphs [first(i), first(i + 1)): the cut points at whole multiples of paragraphCount / blockCount.
    fun first(block: Int): Int = (paragraphCount.toLong() * block / blockCount).toInt()
    val starts = IntArray(blockCount)
    val ends = IntArray(blockCount)
    var block = 0
    var paragraph = 0
    forEachParagraph(chapterText, cancellationCheckpoint) { start, end ->
        if (block + 1 < blockCount && paragraph == first(block + 1)) block++
        if (paragraph == first(block)) starts[block] = start
        ends[block] = end
        paragraph++
    }
    return List(blockCount) { TextRange(starts[it], ends[it]) }
}

/**
 * Calls [action] with the start and end of every paragraph of [text] (a run of lines that are not blank), in order: what
 * [paragraphRanges] lists, without the list.
 */
internal fun forEachParagraph(text: String, cancellationCheckpoint: () -> Unit, action: (start: Int, end: Int) -> Unit) {
    if (text.isEmpty()) return
    var paragraphStart = -1
    var paragraphEnd = 0
    var lineStart = 0
    var more = true
    while (more) {
        cancellationCheckpoint()
        val newline = text.indexOf('\n', lineStart)
        val lineEnd = if (newline < 0) text.length else newline
        if (text.isRangeBlank(lineStart, lineEnd, cancellationCheckpoint)) {
            if (paragraphStart >= 0) {
                action(paragraphStart, paragraphEnd)
                paragraphStart = -1
            }
        } else {
            if (paragraphStart < 0) paragraphStart = lineStart
            paragraphEnd = lineEnd
        }
        more = newline >= 0
        lineStart = newline + 1
    }
    if (paragraphStart >= 0) action(paragraphStart, paragraphEnd)
}

/** Publishes the chapters of a large text; see the file comment. */
internal class LargeTextPublisher(
    private val blobStore: ContentBlobStore,
    private val identityDeriver: LocalAcquisitionIdentityDeriver,
    private val authorizeOfflineStore: (byteCount: Long) -> Unit,
    private val cancellationCheckpoint: () -> Unit,
    private val progress: (chaptersDone: Int, chapterCount: Int) -> Unit,
    /** Hears how many chapters so far were taken over from an interrupted import of the same file instead of written (section 3.8). */
    private val reused: (reusedChapters: Int) -> Unit = {},
) {
    /** What round 4a knows of a chapter. */
    @Suppress("LongParameterList") // A record of what one pass measured, built in one place.
    private class Draft(
        val index: Int,
        val seed: String,
        val start: Int,
        val end: Int,
        val digest: String,
        val byteSize: Long,
        val title: String,
        val blockCap: Int,
        val blockCount: Int,
        /** What the chapter's layout is (rich imports); null for a chapter that has none. */
        var layout: LayoutDraft? = null,
    )

    /** What round 4a knows of the layout of a chapter: its size and digest as stored, the pictures it names and whether it lost its styles. */
    private class LayoutDraft(val byteSize: Long, val digest: String, val imageIndexes: List<Int>, val degraded: Boolean)

    @Suppress("LongParameterList") // What one publication of a large text is made of.
    fun acquire(
        target: LocalAcquisitionTarget,
        text: CharSequence,
        encoding: SourceTextEncoding,
        hadByteOrderMark: Boolean,
        plan: TextSplitPlan,
        rich: LargeRichInput? = null,
    ): ContentAcquisitionResult<LargeTextAcquisitionMetadata> {
        cancellationCheckpoint()
        plan.validateAgainst(text, MAX_TEXT_SPLIT_CHAPTERS, cancellationCheckpoint)
        require(target.stableImportId == plan.largeImportId(TextSplitPlan.baseImportId(target.stableImportId))) {
            "A large text target needs the import id of its plan"
        }
        val drafts = measureChapters(text, plan)
        val slicer = rich?.let { input ->
            RichLayoutSlicer(
                input.book.sliceSource(),
                drafts.map(Draft::start),
                drafts.map { identityDeriver.unitId(target, LocalContentFormat.PLAIN_TEXT, it.seed) },
            )
        }
        if (rich != null && slicer != null) measureLayouts(rich, slicer, drafts)
        val outlineUnits = drafts.map { draft ->
            PublicationUnit(
                key = unitKeyOf(target, draft),
                title = draft.title,
                manifestRevisions = emptyList(),
                ordinal = draft.index,
            )
        }
        // Everything the stored graph holds is known before the first blob is written.
        requireGraphFitsTheStore(target, plan, outlineUnits, drafts)
        authorizeOfflineStore(drafts.sumOf(Draft::byteSize) + (rich?.let { offlineBytesOfLayouts(it, drafts) } ?: 0L))

        val receipts = ArrayList<BlobPublishReceipt>(drafts.size)
        var done = false
        try {
            val published = publishChapters(target, text, encoding, drafts, receipts, rich, slicer)
            val result = ContentAcquisitionResult(
                publicationDraft = splitPublication(target, plan, published.units),
                metadata = LargeTextAcquisitionMetadata(
                    sourceEncoding = encoding,
                    hadByteOrderMark = hadByteOrderMark,
                    splitPlan = plan,
                    blockCount = drafts.sumOf(Draft::blockCount),
                    publishedChapters = published.publishedChapters,
                    reusedChapters = published.reusedChapters,
                    layoutDegradedChapters = drafts.count { it.layout?.degraded == true },
                    layoutlessChapters = if (rich == null) 0 else drafts.count { it.layout == null },
                ),
                publishedBlobs = receipts,
            )
            done = true
            return result
        } finally {
            // A failure partway (cancellation too, which goes on) gives up the receipts; the blobs stay, for the next import of the file.
            if (!done) blobStore.releasePendingReceipts(receipts)
        }
    }

    /** Round 4a: what every chapter is, from its text read once; the text of a chapter is dropped before the next is read. */
    private fun measureChapters(text: CharSequence, plan: TextSplitPlan): List<Draft> {
        val occurrences = HashMap<String, Int>()
        val drafts = ArrayList<Draft>(plan.chapters.size)
        plan.chapters.forEachIndexed { index, chapter ->
            cancellationCheckpoint()
            val start = chapter.startUtf16
            val end = plan.chapters.getOrNull(index + 1)?.startUtf16 ?: text.length
            // The limit is checked on the text, a block at a time, before the chapter is read into memory: a plan that puts most of a huge text into one chapter
            // (a plan another device sent) must be refused, not be allocated first.
            require(utf8BytesOf(text, start, end, cancellationCheckpoint) <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES) { "A chapter of a large text has too many bytes" }
            val chapterText = text.substring(start, end)
            val byteSize = chapterText.utf8ByteSize(0, chapterText.length, cancellationCheckpoint)
            require(byteSize <= LargeTextRules.MAX_CHAPTER_UTF8_BYTES) { "A chapter of a large text has too many bytes" }
            val digest = chapterText.sha256Hex(0, chapterText.length, cancellationCheckpoint)
            val occurrence = occurrences[digest] ?: 0
            occurrences[digest] = occurrence + 1
            val cap = largeBlockCap(end - start, text.length)
            drafts += Draft(
                index = index,
                seed = identityDeriver.chapterSeed(digest, occurrence),
                start = start,
                end = end,
                digest = digest,
                byteSize = byteSize,
                title = chapter.title.ifBlank { (index + 1).toString() },
                blockCap = cap,
                blockCount = largeBlockRanges(chapterText, cap, cancellationCheckpoint).size,
            )
        }
        return drafts
    }

    /**
     * Round 4a for a rich import: the layout of every chapter cut from the layout of the book (the chapter and the document it lies in
     * at a time), its stored size and digest, and the pictures it names. A chapter that has no layout (more than a layout holds) has none.
     */
    private fun measureLayouts(rich: LargeRichInput, slicer: RichLayoutSlicer, drafts: List<Draft>) {
        drafts.forEach { draft ->
            cancellationCheckpoint()
            draft.layout = slicer.slice(draft.index)?.let { chapter ->
                val bytes = RichTextLayoutCodec.encode(chapter.layout, chapter.bookImageIndexes.size)
                LayoutDraft(bytes.size.toLong(), Sha256.hex(bytes), chapter.bookImageIndexes, chapter.degraded)
            }?.takeIf { layout ->
                // A chapter that names more pictures than one stored manifest can list (a manifest has a reference for each) reads as plain
                // text, like a chapter with more blocks than a layout holds, and the import says so; a book is not refused for one such chapter.
                manifestEstimate(draft, layout) <= MAX_CONTENT_METADATA_JSON_CHARS
            }
        }
        check(drafts.all { draft -> draft.layout?.imageIndexes?.all { it in rich.images.indices } != false }) {
            "A layout names a picture the book does not have"
        }
    }

    /** What the stored manifest of [draft] takes at most: its blocks, and a reference for its layout and each picture the layout names. */
    private fun manifestEstimate(draft: Draft, layout: LayoutDraft?): Long =
        MANIFEST_JSON_OVERHEAD_CHARS + draft.blockCount.toLong() * MAX_BLOCK_JSON_CHARS +
            (layout?.let { 1L + it.imageIndexes.size } ?: 0L) * RICH_RESOURCE_JSON_CHARS

    /** The bytes the layouts and the distinct pictures of the chapters add to what the store holds. */
    private fun offlineBytesOfLayouts(rich: LargeRichInput, drafts: List<Draft>): Long {
        val layouts = drafts.sumOf { it.layout?.byteSize ?: 0L }
        val pictures = drafts.flatMap { it.layout?.imageIndexes.orEmpty() }.distinct().sumOf { rich.images[it].blob.byteSize }
        return layouts + pictures
    }

    private class Published(val units: List<PublicationUnit>, val publishedChapters: Int, val reusedChapters: Int)

    /** Round 4b: each chapter read again, its blocks made, its blob published (or claimed, when an earlier import published it) and its unit kept. */
    @Suppress("LongParameterList") // What round 4b has of the import.
    private fun publishChapters(
        target: LocalAcquisitionTarget,
        text: CharSequence,
        encoding: SourceTextEncoding,
        drafts: List<Draft>,
        receipts: MutableList<BlobPublishReceipt>,
        rich: LargeRichInput?,
        slicer: RichLayoutSlicer?,
    ): Published {
        val units = ArrayList<PublicationUnit>(drafts.size)
        val imageReceipts = HashMap<Int, BlobPublishReceipt>()
        var reusedChapters = 0
        drafts.forEach { draft ->
            cancellationCheckpoint()
            val chapterText = text.substring(draft.start, draft.end)
            val blocks = blocksOf(target, draft, chapterText)
            val reference = blobRefOf(target, draft)
            val claimed = blobStore.claimExistingVerified(reference)
            val receipt = claimed ?: publishChapter(chapterText, reference)
            if (claimed != null) {
                reusedChapters++
                reused(reusedChapters)
            }
            receipts += receipt
            val parts = if (rich != null && slicer != null && draft.layout != null) {
                publishRich(rich, slicer, target, draft, imageReceipts, receipts)
            } else {
                null
            }
            units += assembleUnit(target, draft, encoding, receipt.reference, blocks, parts)
            progress(draft.index + 1, drafts.size)
        }
        return Published(units, drafts.size - reusedChapters, reusedChapters)
    }

    private fun blobRefOf(target: LocalAcquisitionTarget, draft: Draft): BlobRef = BlobRef(
        blobId = identityDeriver.blobId(
            target,
            LocalContentFormat.PLAIN_TEXT,
            identityDeriver.chapterLogicalPath(draft.seed),
            draft.digest,
            draft.byteSize,
            TEXT_MEDIA_TYPE,
        ),
        schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
        digestAlgorithm = BlobRef.SHA_256,
        plaintextDigest = draft.digest,
        byteSize = draft.byteSize,
        mediaType = TEXT_MEDIA_TYPE,
    )

    private fun publishChapter(chapterText: String, reference: BlobRef): BlobPublishReceipt {
        val stage = blobStore.beginStage(reference.byteSize, TEXT_MEDIA_TYPE)
        var published = false
        return try {
            chapterText.forEachUtf8Chunk(0, chapterText.length, cancellationCheckpoint, stage::append)
            blobStore.publish(stage.seal(reference)).also { published = true }
        } catch (refused: ContentBlobStoreException.InvalidStage) {
            // Another import of this book published it between the claim and now: it is claimed after all.
            blobStore.claimExistingVerified(reference) ?: throw refused
        } finally {
            if (!published) stage.abort()
        }
    }

    private fun blocksOf(target: LocalAcquisitionTarget, draft: Draft, chapterText: String): List<TextBlock> {
        val ranges = largeBlockRanges(chapterText, draft.blockCap, cancellationCheckpoint)
        check(ranges.size == draft.blockCount) { "A large text changed while it was being imported" }
        val occurrences = HashMap<String, Int>()
        return ranges.map { range ->
            cancellationCheckpoint()
            val digest = chapterText.sha256Hex(range.start, range.end, cancellationCheckpoint)
            val occurrence = occurrences[digest] ?: 0
            occurrences[digest] = occurrence + 1
            TextBlock(
                blockId = identityDeriver.blockId(target, draft.seed, digest, occurrence),
                startUtf16 = range.start,
                endUtf16 = range.end,
            )
        }
    }

    /**
     * Publishes the layout of a chapter (its blob has an id derived from the import, like its text's, so an import made again claims it)
     * and claims the blobs of its pictures, which the EPUB version of the same file shares.
     */
    @Suppress("LongParameterList") // What the layout and pictures of one chapter are made from.
    private fun publishRich(
        rich: LargeRichInput,
        slicer: RichLayoutSlicer,
        target: LocalAcquisitionTarget,
        draft: Draft,
        imageReceipts: MutableMap<Int, BlobPublishReceipt>,
        receipts: MutableList<BlobPublishReceipt>,
    ): RichParts {
        val measured = checkNotNull(draft.layout)
        val chapter = checkNotNull(slicer.slice(draft.index)) { "A large book changed while it was being imported" }
        val bytes = RichTextLayoutCodec.encode(chapter.layout, chapter.bookImageIndexes.size)
        check(bytes.size.toLong() == measured.byteSize && Sha256.hex(bytes) == measured.digest) { "A large book changed while it was being imported" }
        val logicalPath = "layout/" + Sha256.hex(draft.seed.encodeToByteArray()) + ".json"
        val expected = BlobRef(
            blobId = identityDeriver.blobId(target, LocalContentFormat.PLAIN_TEXT, logicalPath, measured.digest, measured.byteSize, RICH_LAYOUT_MEDIA_TYPE),
            schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
            digestAlgorithm = BlobRef.SHA_256,
            plaintextDigest = measured.digest,
            byteSize = measured.byteSize,
            mediaType = RICH_LAYOUT_MEDIA_TYPE,
        )
        val receipt = blobStore.claimExistingVerified(expected) ?: publishBytes(bytes, expected)
        receipts += receipt
        val images = chapter.bookImageIndexes.map { global ->
            imageReceipts.getOrPut(global) { rich.publishImage(global).also { receipts += it } }
            rich.images[global]
        }
        val attachment = RichTextAttachment(
            layoutSchemaVersion = RichTextLayout.RICH_LAYOUT_SCHEMA_VERSION,
            layout = ResourceRef(identityDeriver.resourceId(target, LocalContentFormat.PLAIN_TEXT, logicalPath), receipt.reference),
            images = images,
            writingMode = rich.book.writingMode,
        )
        return RichParts(attachment, "\u0000" + receipt.reference.plaintextDigest)
    }

    private fun publishBytes(bytes: ByteArray, expected: BlobRef): BlobPublishReceipt {
        val stage = blobStore.beginStage(expected.byteSize, expected.mediaType)
        var published = false
        return try {
            stage.append(bytes)
            blobStore.publish(stage.seal(expected)).also { published = true }
        } catch (refused: ContentBlobStoreException.InvalidStage) {
            blobStore.claimExistingVerified(expected) ?: throw refused
        } finally {
            if (!published) stage.abort()
        }
    }

    private fun unitKeyOf(target: LocalAcquisitionTarget, draft: Draft): UnitKey =
        UnitKey(target.publicationKey, identityDeriver.unitId(target, LocalContentFormat.PLAIN_TEXT, draft.seed))

    @Suppress("LongParameterList") // What one unit of the publication is made of.
    private fun assembleUnit(
        target: LocalAcquisitionTarget,
        draft: Draft,
        encoding: SourceTextEncoding,
        blob: BlobRef,
        blocks: List<TextBlock>,
        rich: RichParts? = null,
    ): PublicationUnit {
        val representation = ContentRepresentation.PlainText(
            representationId = identityDeriver.representationId(target, LocalContentFormat.PLAIN_TEXT, draft.seed),
            resource = ResourceRef(
                id = identityDeriver.resourceId(
                    target,
                    LocalContentFormat.PLAIN_TEXT,
                    identityDeriver.chapterLogicalPath(draft.seed),
                ),
                blob = blob,
            ),
            canonicalUtf16Length = draft.end - draft.start,
            sourceEncoding = encoding.canonicalName,
            blocks = blocks,
            rich = rich?.attachment,
        )
        val manifest = ContentManifest(
            manifestId = identityDeriver.manifestId(
                target,
                LocalContentFormat.PLAIN_TEXT,
                Sha256.hex((blob.plaintextDigest + "\u0000" + encoding.canonicalName + rich?.identitySuffix.orEmpty()).encodeToByteArray()),
                draft.seed,
            ),
            schemaVersion = ContentManifest.CURRENT_SCHEMA_VERSION,
            contentRevision = target.contentRevision,
            representations = listOf(representation),
            declaredSizeBytes = if (rich == null) blob.byteSize else declaredBytesOf(blob, rich),
        )
        return PublicationUnit(
            key = unitKeyOf(target, draft),
            title = draft.title,
            manifestRevisions = listOf(manifest),
            ordinal = draft.index,
        )
    }

    private fun splitPublication(target: LocalAcquisitionTarget, plan: TextSplitPlan, units: List<PublicationUnit>): Publication =
        Publication(
            key = target.publicationKey,
            title = target.publicationTitle,
            acquisitions = listOf(
                Acquisition(
                    id = identityDeriver.acquisitionId(target, LocalContentFormat.PLAIN_TEXT),
                    origin = AcquisitionOrigin.LocalText,
                    units = units,
                    contentRevision = target.contentRevision,
                    acquiredAtEpochMillis = target.acquiredAtEpochMillis,
                    splitPlanJson = plan.canonicalJson(),
                ),
            ),
        )

    /**
     * Throws [TextSplitTooLargeException] when what the store keeps for this book cannot fit its per-row limit: the
     * outline of all units with the plan (encoded exactly), or the manifest of a unit (bounded by its block count).
     */
    private fun requireGraphFitsTheStore(
        target: LocalAcquisitionTarget,
        plan: TextSplitPlan,
        outlineUnits: List<PublicationUnit>,
        drafts: List<Draft>,
    ) {
        // A layout and each picture a chapter names are one more resource reference in its manifest.
        val largestManifest = drafts.maxOf { draft -> manifestEstimate(draft, draft.layout) }
        val rough = plan.estimatedOutlineJsonChars()
        cancellationCheckpoint()
        val outlineChars = if (rough > MAX_CONTENT_METADATA_JSON_CHARS.toLong() * 2) {
            rough
        } else {
            SPLIT_PERSISTENCE_JSON
                .encodeToString(Publication.serializer(), splitPublication(target, plan, outlineUnits)).length.toLong()
        }
        val estimate = maxOf(largestManifest, outlineChars)
                if (estimate > MAX_CONTENT_METADATA_JSON_CHARS) throw TextSplitTooLargeException(estimate, MAX_CONTENT_METADATA_JSON_CHARS)
    }
}

/** The text blob and what the rich attachment adds, each distinct blob once: what a manifest declares. */
private fun declaredBytesOf(text: BlobRef, rich: RichParts): Long =
    (listOf(text, rich.attachment.layout.blob) + rich.attachment.images.map { it.blob }).distinctBy(BlobRef::blobId).sumOf { it.byteSize }

/** What a resource reference takes of a stored manifest at most: its id, its blob and its names. */
private const val RICH_RESOURCE_JSON_CHARS: Long = 700L
