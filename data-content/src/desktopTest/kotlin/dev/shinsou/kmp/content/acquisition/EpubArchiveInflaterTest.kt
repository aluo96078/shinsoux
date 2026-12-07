package dev.shinsou.kmp.content.acquisition

import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The incremental raw-deflate inflater of EPUB archives, against what `java.util.zip.Deflater` makes (docs/architecture/0011 stage S6). */
class EpubArchiveInflaterTest {
    @Test
    fun realStreamsExpandIdenticallyWhateverTheInputAndOutputSlicing() {
        val random = Random(7)
        val bodies = listOf(
            ByteArray(0),
            ByteArray(1) { 9 },
            ByteArray(200_000) { (it % 251).toByte() },
            ByteArray(300_000).also(random::nextBytes),
            ("第一章 ".repeat(50_000)).encodeToByteArray(),
        )
        bodies.forEach { body ->
            val compressed = rawDeflate(body)
            listOf(1 to 1, 7 to 3, 64 to 4096, 4096 to 1, 65_536 to 65_536).forEach { (inputSlice, outputSlice) ->
                assertContentEquals(body, inflate(compressed, inputSlice, outputSlice), "input $inputSlice, output $outputSlice")
            }
        }
    }

    @Test
    fun aTruncatedOrCorruptedStreamIsAnErrorAndNeverAnEndlessLoop() {
        val compressed = rawDeflate(ByteArray(100_000) { (it * 31 % 253).toByte() })
        assertFailsWith<IllegalArgumentException> {
            // Cut short: more input is wanted than there is (the caller notices and stops feeding).
            val inflater = RawInflater()
            try {
                inflater.setInput(compressed, 0, compressed.size / 2)
                val output = ByteArray(1 shl 20)
                var guard = 0
                while (!inflater.isFinished) {
                    val count = inflater.inflate(output, 0, output.size)
                    if (count == 0 && inflater.needsInput) throw IllegalArgumentException("ended early")
                    check(guard++ < 1_000)
                }
            } finally {
                inflater.close()
            }
        }
        val corrupted = compressed.copyOf().also { it[10] = (it[10].toInt() xor 0x5a).toByte(); it[11] = (it[11].toInt() xor 0xa5).toByte() }
        assertFailsWith<IllegalArgumentException> { inflate(corrupted, 4096, 4096) }
    }

    @Test
    fun theOutputIsBoundedByTheLengthAsked() {
        val compressed = rawDeflate(ByteArray(10_000) { 1 })
        val inflater = RawInflater()
        try {
            inflater.setInput(compressed, 0, compressed.size)
            val output = ByteArray(100)
            val count = inflater.inflate(output, 10, 50)
            assertEquals(50, count)
            assertTrue(!inflater.isFinished)
        } finally {
            inflater.close()
        }
    }

    private fun inflate(compressed: ByteArray, inputSlice: Int, outputSlice: Int): ByteArray {
        val inflater = RawInflater()
        val result = ByteArrayOutputStream()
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
                result.write(output, 0, count)
                check(count > 0 || inflater.isFinished || !inflater.needsInput || fed < compressed.size) { "The stream ended early" }
            }
            assertEquals(0, inflater.remainingInput)
            assertEquals(compressed.size, fed)
        } finally {
            inflater.close()
            inflater.close()
        }
        return result.toByteArray()
    }

    private fun rawDeflate(bytes: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        return try {
            deflater.setInput(bytes)
            deflater.finish()
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                check(count > 0) { "Raw DEFLATE fixture made no progress" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } finally {
            deflater.end()
        }
    }
}
