package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.contract.ImportedDocumentSource

/*
 * How two or more readings of one text are compared without holding any of them (docs/architecture/
 * 0011 section 3.3): the first character they differ in and, from a little before it, the start of
 * each reading, which is what [previewStartOf] and `String.previewOf` make of whole texts.
 */

/** What [compareReadings] found. [differsAt] is where the texts first differ, or their common length when they do not. */
internal class ReadingComparison(
    val differsAt: Long,
    /** The texts are the same text. */
    val equal: Boolean,
    /** For each reading in the order given, its preview from where they differ; null when not asked for. */
    val previews: List<String>?,
)

/**
 * Reads the document again through every reading of [readings] side by side and compares what they
 * decode to. A chunk of bytes goes to every reading, so while the texts agree the readings are
 * level; it stops as soon as the first difference is found and, with [wantPreviews], each preview
 * is long enough. If the readings fall more than [maxLagChars] apart without a difference (they
 * would have to read the same text from different bytes), they count as differing where they are.
 * Throws [IllegalStateException] when a reading fails: the file is not what the first pass read.
 */
@Suppress("LongParameterList") // What one comparison is told: where to read, what, how, and its limits (a test lowers them).
internal fun compareReadings(
    source: ImportedDocumentSource,
    readings: List<LargeTextReading>,
    newDecoder: (LargeTextReading) -> TextChunkDecoder,
    wantPreviews: Boolean,
    cancellationCheckpoint: () -> Unit,
    maxLagChars: Int = LOCKSTEP_MAX_LAG_CHARS,
    chunkBytes: Int = LOCKSTEP_CHUNK_BYTES,
): ReadingComparison {
    require(readings.size >= 2) { "Comparing needs two readings" }
    return ReadingLockstep(source, readings, newDecoder, wantPreviews, cancellationCheckpoint, maxLagChars, chunkBytes).run()
}

internal const val LOCKSTEP_MAX_LAG_CHARS: Int = 8 * 1024 * 1024
internal const val LOCKSTEP_CHUNK_BYTES: Int = 256 * 1024

@Suppress("LongParameterList") // See [compareReadings]: the same arguments, held for the run.
private class ReadingLockstep(
    private val source: ImportedDocumentSource,
    readings: List<LargeTextReading>,
    newDecoder: (LargeTextReading) -> TextChunkDecoder,
    private val wantPreviews: Boolean,
    private val cancellationCheckpoint: () -> Unit,
    private val maxLagChars: Int,
    private val chunkBytes: Int,
) {
    private val lanes = readings.map { Lane(it, newDecoder(it)) }
    private var compared = 0L
    private var differsAt = UNKNOWN
    private var equal = false
    private var previewsStarted = false

    fun run(): ReadingComparison {
        val size = source.byteSize
        require(size > 0) { "Comparing needs a text with bytes" }
        var offset = 0L
        do {
            cancellationCheckpoint()
            if (offset < size) offset = feedNextChunk(offset, size)
            if (differsAt == UNKNOWN) compare()
            if (differsAt != UNKNOWN && wantPreviews) feedPreviews()
            val finished = isFinished(allBytesRead = offset >= size)
            if (!finished) trim()
        } while (!finished)
        return ReadingComparison(
            differsAt = differsAt,
            equal = equal,
            previews = if (wantPreviews) lanes.map { it.previewText() } else null,
        )
    }

    /** Gives every reading the chunk of bytes at [offset]; the offset after it. */
    private fun feedNextChunk(offset: Long, size: Long): Long {
        val count = minOf(chunkBytes.toLong(), size - offset).toInt()
        val bytes = source.read(offset, count)
        require(bytes.size == count) { "Local document changed while it was being read" }
        val next = offset + count
        for (lane in lanes) lane.feed(bytes, next >= size)
        return next
    }

    /** The first difference is found and every preview is long enough (or has no more text), or the texts are read to their ends. */
    private fun isFinished(allBytesRead: Boolean): Boolean =
        (differsAt != UNKNOWN && (!wantPreviews || lanes.all { it.builderDone || it.ended })) ||
            (allBytesRead && lanes.all { it.ended })

    /** Compares every character the readings all have, then decides whether the texts differ here. */
    private fun compare() {
        val limit = lanes.minOf { it.availableEnd }
        while (compared < limit) {
            val first = lanes[0].charAt(compared)
            if (lanes.any { it.charAt(compared) != first }) {
                differsAt = compared
                return
            }
            compared++
        }
        val shortest = lanes.filter { it.ended && it.total == compared }
        when {
            shortest.isNotEmpty() -> {
                // A text ended: the first difference is its length, unless every text ended there.
                differsAt = compared
                equal = shortest.size == lanes.size
            }
            lanes.maxOf { it.availableEnd } - lanes.minOf { it.availableEnd } > maxLagChars -> differsAt = compared
        }
    }

    private fun feedPreviews() {
        if (!previewsStarted) {
            previewsStarted = true
            var start = (differsAt - LEGACY_PREVIEW_LEAD_CHARS).coerceAtLeast(0)
            if (start > 0 && lanes[0].charAt(start).isLowSurrogate()) start--
            for (lane in lanes) lane.startPreview(start)
        }
        for (lane in lanes) lane.feedPreview()
    }

    /** Drops what no comparison or preview will read: all but the lead before the compared point. */
    private fun trim() {
        for (lane in lanes) {
            val keepFrom = if (previewsStarted) lane.fedUpTo else maxOf(compared - LEGACY_PREVIEW_LEAD_CHARS - 1, 0L)
            lane.trimTo(keepFrom)
        }
    }

    private inner class Lane(val reading: LargeTextReading, private val decoder: TextChunkDecoder) {
        private val decoded = StringBuilder()
        private val queue = StringBuilder()
        private var queueStart = 0L
        private val pipeline = ReadingCharPipeline { chars, count -> queue.appendRange(chars, 0, count) }
        var ended = false
            private set
        var total = 0L
            private set
        private var builder: ReadingPreviewBuilder? = null
        var builderDone = false
            private set
        var fedUpTo = 0L
            private set
        private var skipRemaining = reading.bomBytes

        val availableEnd: Long get() = if (ended) total else queueStart + queue.length

        fun charAt(index: Long): Char = queue[(index - queueStart).toInt()]

        fun feed(bytes: ByteArray, last: Boolean) {
            val skip = minOf(skipRemaining, bytes.size)
            skipRemaining -= skip
            decoded.setLength(0)
            val ok = decoder.feed(bytes, skip, bytes.size - skip, last, decoded)
            if (ok) pipeline.accept(decoded)
            if (ok && last) pipeline.finish()
            check(ok && pipeline.valid) { "Local document changed while it was being read" }
            if (last) {
                ended = true
                total = pipeline.charCount
            }
        }

        fun startPreview(start: Long) {
            builder = ReadingPreviewBuilder(start > 0)
            fedUpTo = start
        }

        fun feedPreview() {
            val active = builder ?: return
            while (!builderDone && fedUpTo < availableEnd) {
                if (active.append(charAt(fedUpTo))) builderDone = true
                fedUpTo++
            }
        }

        fun previewText(): String = builder?.result().orEmpty()

        fun trimTo(index: Long) {
            val drop = (minOf(index, availableEnd) - queueStart).toInt()
            if (drop > 0) {
                queue.deleteRange(0, drop)
                queueStart += drop
            }
        }
    }

    private companion object {
        const val UNKNOWN: Long = -1L
    }
}
