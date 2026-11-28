package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.content.blob.ImportScratchDirectory
import dev.shinsou.kmp.crypto.Sha256
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Stage S5b (TXT) of docs/architecture/0011: the units of a stored book streamed into one text on disk are the text and the
 * digest the whole book has, whatever the chunks the bodies are read in and wherever a chunk cuts a character.
 */
class StreamedCanonicalTextTest {
    private fun withScratch(block: (ImportScratchDirectory) -> Unit) {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY.resolve("shinsou-streamed-${Random.nextLong().toULong()}".toPath())
        try {
            block(ImportScratchDirectory(directory.toString()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }

    /** [bytes] handed out [sizes] at a time, then in 3s: a reader of a blob. */
    private fun chunksOf(bytes: ByteArray, sizes: List<Int>): (Int) -> ByteArray? {
        var offset = 0
        var step = 0
        return { max ->
            if (offset >= bytes.size) {
                null
            } else {
                val count = minOf(sizes.getOrElse(step++) { 3 }, max, bytes.size - offset)
                bytes.copyOfRange(offset, offset + count).also { offset += count }
            }
        }
    }

    private val units = listOf(
        "第1章 开始\n正文，😀 emoji 与 ascii。\n\n",
        "",
        "ΑΒΓ δεζ éè 日本語のテキスト\n".repeat(50),
        "x",
        "最后一章\n" + "字".repeat(1000) + "🙂".repeat(300),
    )

    @Test
    fun theUnitsJoinedAreTheTextAndTheDigestOfTheWhole() {
        val whole = units.joinToString("")
        withScratch { directory ->
            for (sizes in listOf(listOf(1), listOf(2, 1, 3), listOf(1, 1, 1, 1, 2), listOf(7, 5), listOf(1_000_000))) {
                val session = directory.openSession()
                try {
                    val writer = StreamedCanonicalTextWriter(session)
                    val lengths = units.map { unit -> writer.append(chunksOf(unit.encodeToByteArray(), sizes)) }
                    val streamed = writer.finish()
                    assertEquals(units.map { it.length }, lengths, "sizes $sizes")
                    assertEquals(whole.length, streamed.charCount)
                    assertEquals(whole.encodeToByteArray().size.toLong(), streamed.utf8Bytes)
                    assertEquals(Sha256.hex(whole.encodeToByteArray()), streamed.sha256Hex, "the digest of the whole text")
                    assertEquals(whole, streamed.text.substring(0, streamed.charCount))
                    streamed.close()
                } finally {
                    session.close()
                }
            }
        }
    }

    @Test
    fun aBodyThatIsNotStrictUtf8IsRefusedWhereverItIsCut() {
        val bad = listOf(
            byteArrayOf(0x61, 0xc3.toByte()),
            byteArrayOf(0xff.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xe4.toByte(), 0xb8.toByte()),
            byteArrayOf(0xc0.toByte(), 0x80.toByte()),
        )
        withScratch { directory ->
            bad.forEach { body ->
                val session = directory.openSession()
                try {
                    val writer = StreamedCanonicalTextWriter(session)
                    assertFailsWith<IllegalArgumentException> { writer.append(chunksOf(body, listOf(1))) }
                    writer.abort()
                } finally {
                    session.close()
                }
            }
        }
    }

    @Test
    fun aSequenceCutAtTheEndOfAUnitIsInvalidAndNotCompletedByTheNextUnit() {
        val euro = "€".encodeToByteArray()
        withScratch { directory ->
            val session = directory.openSession()
            try {
                val writer = StreamedCanonicalTextWriter(session)
                assertFailsWith<IllegalArgumentException> { writer.append(chunksOf(euro.copyOfRange(0, 2), listOf(1))) }
                writer.abort()
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun theCancellationCheckpointIsCalledAsTheBodiesAreRead() {
        var calls = 0
        withScratch { directory ->
            val session = directory.openSession()
            try {
                val writer = StreamedCanonicalTextWriter(session) { calls++ }
                writer.append(chunksOf("a".repeat(100).encodeToByteArray(), listOf(10)))
                writer.finish().close()
            } finally {
                session.close()
            }
        }
        assertTrue(calls >= 10, "checked at every chunk: $calls")
    }
}
