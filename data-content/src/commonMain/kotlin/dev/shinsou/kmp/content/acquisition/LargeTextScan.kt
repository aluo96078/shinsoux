package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchSession
import dev.shinsou.kmp.contract.ImportedDocumentSource
import dev.shinsou.kmp.crypto.Sha256
import okio.buffer

/*
 * Large TXT, passes 1 and 2 (docs/architecture/0011 section 3.3). Pass 1 reads the file once, in
 * chunks, and learns everything [decodeTextSource] learns of a byte array, without holding it: the
 * digest, and for each reading (UTF-8 or the BOM's UTF-16, GB18030, Big5) whether the bytes are
 * valid in it, how long its text is, the sample its score is taken from and where it starts. The
 * outcome the user is asked about is made of those facts, by the same rules, so a file reads the
 * same whichever way it is read. Pass 2 decodes the reading that was chosen into a scratch file.
 */

/** A text of at most this many bytes, whose canonical text also fits, is imported the way it always was, in memory. */
public const val LEGACY_TEXT_LIMIT_BYTES: Long = 64L * 1024 * 1024

/**
 * How a text file is routed by its size alone. A GB18030, Big5 or UTF-16 character is at least two
 * bytes and at most three in UTF-8, so the canonical text is at most 1.5 times the file: a file up to
 * two thirds of the limit always fits ([LEGACY]), and one over the limit never does ([LARGE]). In
 * between, the reading decides ([SCAN]): see [LargeTextScan.decodedReading].
 */
public enum class TextSizeRoute { LEGACY, SCAN, LARGE }

public fun textSizeRoute(rawBytes: Long, legacyLimitBytes: Long = LEGACY_TEXT_LIMIT_BYTES): TextSizeRoute = when {
    rawBytes > legacyLimitBytes -> TextSizeRoute.LARGE
    rawBytes > legacyLimitBytes / 3 * 2 -> TextSizeRoute.SCAN
    else -> TextSizeRoute.LEGACY
}

/** One reading of a text file, as pass 1 knows it. */
@Suppress("LongParameterList") // What pass 1 learned of one reading, set once where the scan builds it.
public class LargeTextReading internal constructor(
    public val encoding: SourceTextEncoding,
    public val hadByteOrderMark: Boolean,
    /** The bytes are valid in this reading: no malformed sequence, no NUL, no lone surrogate. */
    public val valid: Boolean,
    /** Why it is not; null when it is valid. */
    public val failure: String?,
    /** Characters of the text this reading gives, line endings normalized. */
    public val charCount: Long,
    /** The UTF-8 bytes of that text, which is what a canonical blob would hold. */
    public val canonicalUtf8Bytes: Long,
    /** The first [LegacyChineseTextDecoder.LEGACY_SCORE_SAMPLE_CHARS] characters of the text. */
    internal val sample: String,
    /** What [String.previewOf] makes of the text from its start. */
    internal val headPreview: String,
    /** Bytes at the start of the file that are not text (a byte-order mark). */
    internal val bomBytes: Int,
) {
    internal val score: Int by lazy { with(LegacyChineseTextDecoder) { sample.commonHanScore() } }
}

/** What the user is shown of a text with legacy readings: [LegacyTextCandidate]s and how sure the choice is. */
public class LargeLegacyReadings internal constructor(
    public val candidates: List<LegacyTextCandidate>,
    public val confident: Boolean,
    public val recommended: SourceTextEncoding,
)

/**
 * [TextDecodingOutcome] for a text that is not in memory: [decoded] is the reading used when nobody
 * chooses, [legacy] is null for UTF-8 or UTF-16 text that has one reading.
 */
public class LargeTextOutcome internal constructor(
    public val decoded: LargeTextReading,
    public val legacy: LargeLegacyReadings?,
)

/** What pass 1 learned of a file. */
@Suppress("LongParameterList") // The readings and the facts about the file's byte-order mark, set once where the scan builds it.
public class LargeTextScan internal constructor(
    public val byteSize: Long,
    private val digest: String?,
    private val source: ImportedDocumentSource,
    private val unicode: LargeTextReading,
    private val gb18030: LargeTextReading,
    private val big5: LargeTextReading,
    private val hasUnicodeByteOrderMark: Boolean,
    private val utf32ByteOrderMark: Boolean,
    private val bomEncoding: SourceTextEncoding?,
    private val cancellationCheckpoint: () -> Unit,
    private val chunkBytes: Int,
) {
    /** SHA-256 of the file's bytes, the digest of the file's import id. Not known when no reading was valid. */
    public val sha256Hex: String get() = checkNotNull(digest) { "The file was not read to its end: no reading of it is valid" }

    /** The reading in [encoding]. */
    public fun reading(encoding: SourceTextEncoding): LargeTextReading = when (encoding) {
        SourceTextEncoding.GB18030 -> gb18030
        SourceTextEncoding.BIG5 -> big5
        unicode.encoding -> unicode
        else -> throw IllegalArgumentException("The text has no ${encoding.canonicalName} reading")
    }

    /**
     * What [decodeTextSource] makes of the file for [hint] ([TextEncodingHint.AUTO], [UTF_8][TextEncodingHint.UTF_8],
     * [GB18030][TextEncodingHint.GB18030] or [BIG5][TextEncodingHint.BIG5]). Throws IllegalArgumentException with
     * the reason when no allowed reading is valid.
     */
    public fun outcome(hint: TextEncodingHint = TextEncodingHint.AUTO): LargeTextOutcome {
        requireSupported(hint)
        val legacyHint = legacyReadingOf(hint)
        return if (legacyHint != null) chosenLegacyOutcome(legacyHint) else detectedOutcome(hint)
    }

    /** The outcome of a reading the user chose: valid, or the reason it is not. */
    private fun chosenLegacyOutcome(reading: LargeTextReading): LargeTextOutcome {
        require(reading.valid) { "Text is not valid ${reading.encoding.canonicalName}" }
        return LargeTextOutcome(
            reading,
            LargeLegacyReadings(listOf(LegacyTextCandidate(reading.encoding, reading.headPreview)), true, reading.encoding),
        )
    }

    private fun detectedOutcome(hint: TextEncodingHint): LargeTextOutcome {
        val strict = strictReading(hint)
        val outcome = if (strict == null) {
            outcomeOf(validLegacyReadings())
        } else {
            strict.takeIf { hint == TextEncodingHint.AUTO && !it.hadByteOrderMark }
                ?.let { alongsideUtf8(it) }
                ?: LargeTextOutcome(strict, null)
        }
        return requireNotNull(outcome) { "Text is not valid UTF-8, UTF-16, GB18030 or Big5" }
    }

    /** [outcome] for a user who asked to choose: every reading the bytes have is a candidate ([decodeTextSourceOfferingEveryReading]). */
    public fun outcomeOfferingEveryReading(): LargeTextOutcome {
        val automatic = outcome(TextEncodingHint.AUTO)
        if (automatic.decoded.hadByteOrderMark) return automatic
        val utf8 = automatic.decoded.takeIf { it.encoding == SourceTextEncoding.UTF_8 }
        val offered = if (utf8 == null) {
            automatic.takeIf { it.legacy != null }
        } else {
            // UTF-8 first: it is the reading kept on a tie. A legacy reading of the same text is not another reading.
            val others = validLegacyReadings().filter { !sameText(utf8, it) }
            outcomeOf(listOf(utf8) + others)
        }
        return offered?.takeIf { it.legacy != null && it.legacy.candidates.size > 1 }?.let { all ->
            val legacy = checkNotNull(all.legacy)
            LargeTextOutcome(
                automatic.decoded,
                LargeLegacyReadings(
                    legacy.candidates,
                    confident = false,
                    recommended = automatic.legacy?.recommended ?: automatic.decoded.encoding,
                ),
            )
        } ?: automatic
    }

    /**
     * The reading [outcome] would decode, without its candidates; null where [outcome] would throw
     * (the legacy path then fails with its own message). The canonical size of this reading is what
     * routes a file between the in-memory import and the large one.
     */
    public fun decodedReading(hint: TextEncodingHint = TextEncodingHint.AUTO): LargeTextReading? {
        val legacyHint = legacyReadingOf(hint)
        return when {
            hint !in SUPPORTED_HINTS -> null
            legacyHint != null -> legacyHint.takeIf { it.valid }
            else -> try {
                strictReading(hint) ?: validLegacyReadings().bestByScore()
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    /**
     * Pass 2: decodes the reading in [encoding], which must be valid, into a UTF-16LE file of [scratch],
     * normalizing line endings across chunk boundaries, and measures what the canonical text is: its
     * UTF-8 size and SHA-256 (what the import id of a text read back from the store is made of) and its
     * length. Throws IllegalArgumentException when the text has more characters than a string can,
     * IllegalStateException when the file is not what pass 1 read.
     */
    public fun decodeToScratch(
        encoding: SourceTextEncoding,
        scratch: ImportScratchSession,
        cancellationCheckpoint: () -> Unit = this.cancellationCheckpoint,
        progress: (bytesRead: Long) -> Unit = {},
    ): LargeDecodedText {
        val reading = reading(encoding)
        require(reading.valid) { reading.failure ?: "The text is not valid ${encoding.canonicalName}" }
        require(reading.charCount <= Int.MAX_VALUE) {
            "The text has ${reading.charCount} characters, more than the ${Int.MAX_VALUE} a text can have"
        }
        val path = scratch.newFile()
        val canonical = Sha256.Incremental()
        val encoder = Utf8PieceEncoder()
        val raw = Sha256.Incremental()
        val sink = scratch.fileSystem.sink(path).buffer()
        var pieceBytes = ByteArray(0)
        val pipeline = ReadingCharPipeline { chars, count ->
            if (pieceBytes.size < count * 2) pieceBytes = ByteArray(count * 2)
            for (index in 0 until count) {
                pieceBytes[index * 2] = chars[index].code.toByte()
                pieceBytes[index * 2 + 1] = (chars[index].code shr 8).toByte()
            }
            sink.write(pieceBytes, 0, count * 2)
            val (utf8, size) = encoder.encode(chars, count)
            canonical.update(utf8, 0, size)
        }
        try {
            feedAll(reading, raw, pipeline, cancellationCheckpoint, progress)
        } finally {
            sink.close()
        }
        check(pipeline.valid && pipeline.charCount == reading.charCount && pipeline.utf8Bytes == reading.canonicalUtf8Bytes) {
            "Local document changed while it was being read"
        }
        check(digest == null || raw.finish().toHex() == digest) { "Local document changed while it was being read" }
        return LargeDecodedText(
            text = PagedText.open(scratch.fileSystem, path, reading.charCount.toInt()),
            encoding = encoding,
            hadByteOrderMark = reading.hadByteOrderMark,
            charCount = reading.charCount.toInt(),
            canonicalUtf8Bytes = reading.canonicalUtf8Bytes,
            canonicalSha256Hex = canonical.finish().toHex(),
        )
    }

    private fun feedAll(
        reading: LargeTextReading,
        raw: Sha256.Incremental,
        pipeline: ReadingCharPipeline,
        cancellationCheckpoint: () -> Unit,
        progress: (Long) -> Unit,
    ) {
        val decoder = newDecoder(reading.encoding, cancellationCheckpoint)
        val decoded = StringBuilder()
        var skipRemaining = reading.bomBytes
        var offset = 0L
        while (offset < byteSize) {
            cancellationCheckpoint()
            val count = minOf(chunkBytes.toLong(), byteSize - offset).toInt()
            val bytes = source.read(offset, count)
            require(bytes.size == count) { "Local document changed while it was being read" }
            raw.update(bytes)
            val skip = minOf(skipRemaining, count)
            skipRemaining -= skip
            offset += count
            decoded.setLength(0)
            check(decoder.feed(bytes, skip, count - skip, offset >= byteSize, decoded)) {
                "Local document changed while it was being read"
            }
            pipeline.accept(decoded)
            progress(offset)
        }
        pipeline.finish()
    }

    // The same rules as LegacyChineseTextDecoder, over what pass 1 knows instead of whole texts.

    private fun requireSupported(hint: TextEncodingHint) {
        require(hint in SUPPORTED_HINTS) { "A large text is read as UTF-8, GB18030 or Big5, or detected" }
    }

    private fun legacyReadingOf(hint: TextEncodingHint): LargeTextReading? = when (hint) {
        TextEncodingHint.GB18030 -> gb18030
        TextEncodingHint.BIG5 -> big5
        else -> null
    }

    /** The Unicode reading [StrictTextDecoder] would give; null when it would fail for BOM-less text that may be legacy. */
    private fun strictReading(hint: TextEncodingHint): LargeTextReading? {
        require(!utf32ByteOrderMark) { "UTF-32 text is not supported" }
        require(bomEncoding == null || hint == TextEncodingHint.AUTO || bomEncoding == SourceTextEncoding.UTF_8) {
            "Text byte-order mark conflicts with the encoding hint"
        }
        // A text that is not valid Unicode may be legacy text, unless it says it is Unicode (a mark) or was asked to be.
        val mayBeLegacy = !unicode.valid && hint == TextEncodingHint.AUTO && !hasUnicodeByteOrderMark
        require(unicode.valid || mayBeLegacy) { unicode.failure ?: "Text is not valid Unicode" }
        return unicode.takeIf { it.valid }
    }

    private fun validLegacyReadings(): List<LargeTextReading> =
        LegacyChineseTextDecoder.LEGACY_CHINESE_ENCODINGS.map { reading(it) }.filter { it.valid }

    /** The reading with the highest score, the first of equals: GB18030 before Big5. */
    private fun List<LargeTextReading>.bestByScore(): LargeTextReading? = maxByOrNull { it.score }

    private fun alongsideUtf8(utf8: LargeTextReading): LargeTextOutcome? {
        val utf8Score = utf8.score
        val likelier = with(LegacyChineseTextDecoder) {
            if (utf8Score < MIN_CONFIDENT_SCORE && utf8.sample.mixesUnrelatedScripts()) {
                validLegacyReadings().filter { reading ->
                    reading.score > utf8Score * CONFIDENT_SCORE_RATIO && reading.sample.isMostlyCommonHan(reading.score)
                }
            } else {
                emptyList()
            }
        }
        val likeliest = if (likelier.isEmpty()) null else outcomeOf(listOf(utf8) + likelier)
        return likeliest?.let {
            LargeTextOutcome(
                utf8,
                LargeLegacyReadings(checkNotNull(it.legacy).candidates, confident = false, recommended = it.decoded.encoding),
            )
        }
    }

    private fun outcomeOf(readings: List<LargeTextReading>): LargeTextOutcome? {
        // maxByOrNull keeps the first of equal scores, so the order of the readings breaks ties.
        val best = readings.maxByOrNull { it.score } ?: return null
        val runnerUp = readings.filter { it !== best }.maxOfOrNull { it.score }
        val previews = if (readings.size < 2) {
            listOf(readings[0].headPreview)
        } else {
            checkNotNull(
                compareReadings(
                    source, readings, { newDecoder(it.encoding, cancellationCheckpoint) }, wantPreviews = true, cancellationCheckpoint,
                    chunkBytes = minOf(chunkBytes, LOCKSTEP_CHUNK_BYTES),
                ).previews,
            )
        }
        return LargeTextOutcome(
            decoded = best,
            legacy = LargeLegacyReadings(
                candidates = readings.mapIndexed { index, reading -> LegacyTextCandidate(reading.encoding, previews[index]) },
                confident = runnerUp == null ||
                    (best.score >= LegacyChineseTextDecoder.MIN_CONFIDENT_SCORE &&
                        best.score >= runnerUp * LegacyChineseTextDecoder.CONFIDENT_SCORE_RATIO),
                recommended = best.encoding,
            ),
        )
    }

    private fun sameText(left: LargeTextReading, right: LargeTextReading): Boolean =
        left.charCount == right.charCount && left.sample == right.sample &&
            compareReadings(
                source, listOf(left, right), { newDecoder(it.encoding, cancellationCheckpoint) }, wantPreviews = false, cancellationCheckpoint,
                chunkBytes = minOf(chunkBytes, LOCKSTEP_CHUNK_BYTES),
            ).equal

    private fun newDecoder(encoding: SourceTextEncoding, checkpoint: () -> Unit): TextChunkDecoder = when (encoding) {
        SourceTextEncoding.UTF_8 -> Utf8ChunkDecoder(checkpoint)
        SourceTextEncoding.UTF_16_LE -> Utf16ChunkDecoder(littleEndian = true, cancellationCheckpoint = checkpoint)
        SourceTextEncoding.UTF_16_BE -> Utf16ChunkDecoder(littleEndian = false, cancellationCheckpoint = checkpoint)
        SourceTextEncoding.GB18030, SourceTextEncoding.BIG5 ->
            requireNotNull(createLegacyChunkDecoder(encoding)) { "${encoding.canonicalName} is not available here" }
    }
}

/** A text decoded into a scratch file ([LargeTextScan.decodeToScratch]): [text] reads it through a window. */
public class LargeDecodedText internal constructor(
    public val text: PagedText,
    public val encoding: SourceTextEncoding,
    public val hadByteOrderMark: Boolean,
    public val charCount: Int,
    /** The size of the canonical text in UTF-8. */
    public val canonicalUtf8Bytes: Long,
    /** SHA-256 of the canonical text's UTF-8 bytes, what [dev.shinsou.kmp.crypto.Sha256.hex] makes of the text as a whole. */
    public val canonicalSha256Hex: String,
) : AutoCloseable {
    override fun close() {
        text.close()
    }
}

/**
 * Pass 1: reads [source] once, a chunk at a time, through every reading of it. [progress] gets the
 * bytes read so far. Memory use does not depend on the size of the file.
 */
public fun scanLargeText(
    source: ImportedDocumentSource,
    cancellationCheckpoint: () -> Unit = {},
    progress: (bytesRead: Long) -> Unit = {},
): LargeTextScan = scanLargeText(source, cancellationCheckpoint, progress, SCAN_CHUNK_BYTES)

/** [scanLargeText] reading [chunkBytes] at a time; a test makes chunks small to put boundaries inside sequences. */
internal fun scanLargeText(
    source: ImportedDocumentSource,
    cancellationCheckpoint: () -> Unit,
    progress: (bytesRead: Long) -> Unit,
    chunkBytes: Int,
): LargeTextScan {
    require(chunkBytes > 0) { "A chunk has bytes" }
    val size = source.byteSize
    require(size > 0) { "The text is empty" }
    val raw = Sha256.Incremental()
    var runs: List<ReadingRun>? = null
    var bom: ByteOrderMark? = null
    var offset = 0L
    var complete = true
    while (offset < size) {
        cancellationCheckpoint()
        val count = minOf(chunkBytes.toLong(), size - offset).toInt()
        val bytes = source.read(offset, count)
        require(bytes.size == count) { "Local document changed while it was being read" }
        if (runs == null) {
            // The mark is looked for in the first bytes of the file, however short the first chunk is.
            bom = ByteOrderMark.of(if (count >= BYTE_ORDER_MARK_PROBE_BYTES) bytes else source.read(0, minOf(size, BYTE_ORDER_MARK_PROBE_BYTES.toLong()).toInt()))
            runs = ReadingRun.all(bom, cancellationCheckpoint)
        }
        raw.update(bytes)
        offset += count
        val last = offset >= size
        for (run in runs) run.feed(bytes, last)
        progress(offset)
        if (runs.none { it.active }) {
            // No reading is valid: there is nothing to import, and the file need not be read to its end to say so.
            complete = false
            break
        }
    }
    val byteOrderMark = checkNotNull(bom)
    val readings = checkNotNull(runs).map { it.result() }
    return LargeTextScan(
        byteSize = size,
        digest = if (complete) raw.finish().toHex() else null,
        source = source,
        unicode = readings[0],
        gb18030 = readings[1],
        big5 = readings[2],
        hasUnicodeByteOrderMark = byteOrderMark.anyUnicode,
        utf32ByteOrderMark = byteOrderMark.utf32,
        bomEncoding = byteOrderMark.encoding,
        cancellationCheckpoint = cancellationCheckpoint,
        chunkBytes = chunkBytes,
    )
}

internal const val SCAN_CHUNK_BYTES: Int = 1024 * 1024

/** The hints a large text is read with: detected, or as the user chose. */
private val SUPPORTED_HINTS: Set<TextEncodingHint> =
    setOf(TextEncodingHint.AUTO, TextEncodingHint.UTF_8, TextEncodingHint.GB18030, TextEncodingHint.BIG5)
private const val BYTE_ORDER_MARK_PROBE_BYTES: Int = 4

/** What the first bytes of a file say of its encoding. */
private class ByteOrderMark(val encoding: SourceTextEncoding?, val size: Int, val utf32: Boolean, val anyUnicode: Boolean) {
    companion object {
        fun of(head: ByteArray): ByteOrderMark {
            val encoding = when {
                head.hasPrefix(UTF_8_BOM) -> SourceTextEncoding.UTF_8
                head.hasPrefix(UTF_16_LE_BOM) -> SourceTextEncoding.UTF_16_LE
                head.hasPrefix(UTF_16_BE_BOM) -> SourceTextEncoding.UTF_16_BE
                else -> null
            }
            val size = when (encoding) {
                SourceTextEncoding.UTF_8 -> UTF_8_BOM.size
                SourceTextEncoding.UTF_16_LE, SourceTextEncoding.UTF_16_BE -> UTF_16_LE_BOM.size
                else -> 0
            }
            return ByteOrderMark(
                encoding = encoding,
                size = size,
                utf32 = head.hasPrefix(UTF_32_LE_BOM) || head.hasPrefix(UTF_32_BE_BOM),
                anyUnicode = head.hasUnicodeByteOrderMark(),
            )
        }
    }
}

/** One reading of the file being scanned: decoder, checks and what it keeps. */
private class ReadingRun(
    private val encoding: SourceTextEncoding,
    private val hadByteOrderMark: Boolean,
    private val bomBytes: Int,
    private val decoder: TextChunkDecoder?,
    private var failure: String?,
) {
    private val sample = StringBuilder()
    private val head = ReadingPreviewBuilder(startsAfterLead = false)
    private var headDone = false
    private val decoded = StringBuilder()
    private val pipeline = ReadingCharPipeline { chars, count ->
        if (sample.length < LegacyChineseTextDecoder.LEGACY_SCORE_SAMPLE_CHARS) {
            sample.appendRange(chars, 0, minOf(count, LegacyChineseTextDecoder.LEGACY_SCORE_SAMPLE_CHARS - sample.length))
        }
        var index = 0
        while (!headDone && index < count) {
            if (head.append(chars[index])) headDone = true
            index++
        }
    }
    private var skipRemaining = bomBytes

    /** The reading is still valid and takes more bytes. */
    var active: Boolean = failure == null
        private set

    fun feed(bytes: ByteArray, last: Boolean) {
        if (!active) return
        val skip = minOf(skipRemaining, bytes.size)
        skipRemaining -= skip
        decoded.setLength(0)
        val chunkDecoder = checkNotNull(decoder)
        val ok = chunkDecoder.feed(bytes, skip, bytes.size - skip, last, decoded)
        if (ok) pipeline.accept(decoded)
        if (ok && last) pipeline.finish()
        if (!ok) {
            failure = chunkDecoder.failure
            active = false
        } else if (!pipeline.valid) {
            failure = pipeline.failure
            active = false
        }
    }

    fun result(): LargeTextReading = LargeTextReading(
        encoding = encoding,
        hadByteOrderMark = hadByteOrderMark,
        valid = active,
        failure = if (active) null else failure ?: "Text is not valid ${encoding.canonicalName}",
        charCount = pipeline.charCount,
        canonicalUtf8Bytes = pipeline.utf8Bytes,
        sample = sample.toString(),
        headPreview = head.result(),
        bomBytes = bomBytes,
    )

    companion object {
        /** The Unicode reading (the byte-order mark's, or UTF-8), then GB18030, then Big5. */
        fun all(bom: ByteOrderMark, cancellationCheckpoint: () -> Unit): List<ReadingRun> {
            val unicodeEncoding = bom.encoding ?: SourceTextEncoding.UTF_8
            val unicode = when {
                bom.utf32 -> ReadingRun(unicodeEncoding, false, 0, null, "UTF-32 text is not supported")
                unicodeEncoding == SourceTextEncoding.UTF_8 ->
                    ReadingRun(unicodeEncoding, bom.encoding != null, bom.size, Utf8ChunkDecoder(cancellationCheckpoint), null)
                else -> ReadingRun(
                    unicodeEncoding,
                    true,
                    bom.size,
                    Utf16ChunkDecoder(unicodeEncoding == SourceTextEncoding.UTF_16_LE, cancellationCheckpoint),
                    null,
                )
            }
            val legacy = LegacyChineseTextDecoder.LEGACY_CHINESE_ENCODINGS.map { encoding ->
                val decoder = createLegacyChunkDecoder(encoding)
                ReadingRun(encoding, false, 0, decoder, if (decoder == null) "${encoding.canonicalName} is not available here" else null)
            }
            return listOf(unicode) + legacy
        }
    }
}

private fun ByteArray.toHex(): String = joinToString("") { byte -> byte.toUByte().toString(HEX_RADIX).padStart(2, '0') }

private const val HEX_RADIX: Int = 16
