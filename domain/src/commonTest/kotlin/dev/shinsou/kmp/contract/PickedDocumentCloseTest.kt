package dev.shinsou.kmp.contract

import kotlin.test.Test
import kotlin.test.assertEquals

/** A pick whose result never reached the import (cancelled on the way back) closes what it read, so no snapshot or descriptor outlives it. */
class PickedDocumentCloseTest {
    private class CountingSource : ImportedDocumentSource {
        var closed = 0
        override val byteSize: Long = 1
        override fun read(offset: Long, byteCount: Int): ByteArray = ByteArray(byteCount)
        override fun close() {
            closed += 1
        }
    }

    @Test
    fun everyDocumentThatWasReadIsClosedAndARejectedOneHasNothingToClose() {
        val first = CountingSource()
        val second = CountingSource()
        val pick = listOf(
            PickedDocument.Read(ImportedDocument("a.zip", first)),
            PickedDocument.Rejected("b.epub", IllegalStateException("too large")),
            PickedDocument.Read(ImportedDocument("c.txt", second)),
        )

        pick.closeReadDocuments()

        assertEquals(1, first.closed)
        assertEquals(1, second.closed)
    }

    @Test
    fun readEachPickedClosesWhatItReadWhenALaterFileIsCancelled() {
        val first = CountingSource()
        var calls = 0
        val failure = runCatching {
            readEachPicked(listOf("a", "b"), ImportedDocumentLimits(maxBytesPerFile = 16), { it }) { name, _ ->
                calls += 1
                if (calls == 2) throw kotlin.coroutines.cancellation.CancellationException("cancelled")
                ImportedDocument(name, first)
            }
        }.exceptionOrNull()
        assertEquals("cancelled", failure?.message)
        assertEquals(1, first.closed)
    }
}
