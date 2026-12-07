package dev.shinsou.kmp.content.acquisition

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The incremental raw-deflate inflater on every target; the streams are written by [TestDeflate] (docs/architecture/0011 stage S6). */
class RawInflaterTest {
    /** Feeds [compressed] in slices of [inputSlice] and takes at most [outputSlice] bytes per call; null when the stream is not complete. */
    private fun inflate(compressed: ByteArray, inputSlice: Int, outputSlice: Int): ByteArray {
        val inflater = RawInflater()
        val result = ByteSink()
        try {
            val output = ByteArray(outputSlice)
            var fed = 0
            while (!inflater.isFinished) {
                if (inflater.needsInput && fed < compressed.size) {
                    val count = minOf(inputSlice, compressed.size - fed)
                    inflater.setInput(compressed, fed, count)
                    fed += count
                }
                val count = inflater.inflate(output, 0, output.size)
                result.bytes(output, 0, count)
                if (count == 0 && !inflater.isFinished && inflater.needsInput && fed >= compressed.size) {
                    throw IllegalArgumentException("The stream ended early")
                }
            }
            assertEquals(0, inflater.remainingInput)
            assertEquals(compressed.size, fed)
        } finally {
            inflater.close()
            inflater.close()
        }
        return result.toByteArray()
    }

    @Test
    fun storedBlocksOfAnySizeAreExpandedWhateverTheSlicing() {
        val body = ByteArray(70_000) { (it * 13 % 256).toByte() }
        listOf(0, 1, 5, 65_535, 70_000).forEach { size ->
            val data = body.copyOf(size)
            val compressed = TestDeflate.storedBlocks(data, blockSize = 1_000)
            listOf(1 to 1, 3 to 7, 100 to 1_000, 65_536 to 65_536).forEach { (inputSlice, outputSlice) ->
                assertContentEquals(data, inflate(compressed, inputSlice, outputSlice), "size $size, slices $inputSlice/$outputSlice")
            }
        }
    }

    @Test
    fun aFixedHuffmanRunWithBackReferencesIsExpanded() {
        listOf(1L, 2L, 3L, 4L, 10L, 11L, 257L, 258L, 259L, 1_000L, 100_000L).forEach { count ->
            val expected = ByteArray(count.toInt()) { 0xC3.toByte() }
            val compressed = TestDeflate.fixedRun(0xC3, count)
            assertContentEquals(expected, inflate(compressed, 1, 33), "run of $count")
            assertContentEquals(expected, inflate(compressed, 64 * 1024, 64 * 1024), "run of $count")
        }
    }

    @Test
    fun theOutputNeverExceedsTheLengthAsked() {
        val compressed = TestDeflate.fixedRun(7, 10_000)
        val inflater = RawInflater()
        try {
            inflater.setInput(compressed, 0, compressed.size)
            val output = ByteArray(100) { 1 }
            assertEquals(50, inflater.inflate(output, 10, 50))
            assertTrue(output.take(10).all { it == 1.toByte() })
            assertTrue(output.drop(60).all { it == 1.toByte() })
            assertFalse(inflater.isFinished)
        } finally {
            inflater.close()
        }
    }

    @Test
    fun malformedStreamsAreErrorsAndNeverLoopOrWriteOutsideTheOutput() {
        val reservedBlockType = byteArrayOf(0x07, 0, 0, 0)
        val lengthComplementWrong = byteArrayOf(0x01, 0x05, 0x00, 0x00, 0x00, 1, 2, 3, 4, 5)
        val distanceBeforeTheStart = byteArrayOf(0x03, 0x02, 0, 0)
        listOf(reservedBlockType, lengthComplementWrong, distanceBeforeTheStart).forEachIndexed { index, bytes ->
            assertFailsWith<IllegalArgumentException>("stream $index") { inflate(bytes, 4, 16) }
        }
    }

    @Test
    fun aStreamCutShortIsNotFinishedAndItsCallerCanTellFromNeedsInput() {
        val whole = TestDeflate.storedBlocks(ByteArray(5_000) { 9 })
        val inflater = RawInflater()
        try {
            inflater.setInput(whole, 0, whole.size - 100)
            val output = ByteArray(10_000)
            var total = 0
            while (true) {
                val count = inflater.inflate(output, total, output.size - total)
                if (count == 0) break
                total += count
            }
            assertFalse(inflater.isFinished)
            assertTrue(inflater.needsInput)
            assertTrue(total < 5_000)
        } finally {
            inflater.close()
        }
    }

    @Test
    fun trailingBytesAfterTheEndOfTheStreamAreReportedAsRemainingInput() {
        val whole = TestDeflate.storedBlocks(ByteArray(10) { 1 }) + byteArrayOf(9, 9, 9)
        val inflater = RawInflater()
        try {
            inflater.setInput(whole, 0, whole.size)
            val output = ByteArray(100)
            var total = 0
            while (!inflater.isFinished) total += inflater.inflate(output, total, output.size - total)
            assertEquals(10, total)
            assertEquals(3, inflater.remainingInput)
        } finally {
            inflater.close()
        }
    }
}
