package dev.shinsou.kmp.ui.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import dev.shinsou.kmp.domain.content.BlobRef
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.PlainTextNavigation
import dev.shinsou.kmp.domain.content.ResourceRef
import dev.shinsou.kmp.domain.content.TextBlock
import dev.shinsou.kmp.domain.content.UnifiedReaderContent
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.ReadingScope
import dev.shinsou.kmp.domain.model.UnitKey
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.Rule
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** [rememberReaderTocItems] while the outline of another text is being found. */
class ReaderTocItemsTest {
    @get:Rule
    val rule = createComposeRule()

    private val body = "正文。".repeat(120)
    private val first = "第一章 起\n\n$body\n\n第二章 承\n\n$body\n"
    private val second = "第一節 甲\n\n$body\n\n第二節 乙\n\n$body\n\n第三節 丙\n\n$body\n"

    /** Runs the work only when told to, so a test can look at the state while an outline is pending. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        @Synchronized
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        @Synchronized
        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private var content by mutableStateOf<UnifiedReaderContent?>(null)
    private var text by mutableStateOf<String?>(null)
    private var items: List<ReaderTocItem>? = null

    @Test
    fun theEntriesOfTheTextBeforeAreNotShownForTheTextAfter() {
        val dispatcher = ManualDispatcher()
        content = contentOf(first, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        text = first
        rule.setContent { items = rememberReaderTocItems(content, text, dispatcher) }
        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { dispatcher.runAll(); items != null }
        assertEquals(listOf("第一章 起", "第二章 承"), items!!.map { it.title })

        // Another chapter is opened: its outline is not found yet, and the old entries are gone.
        rule.runOnIdle {
            content = contentOf(second, "cccccccc-cccc-4ccc-8ccc-cccccccccccc")
            text = second
        }
        rule.waitForIdle()
        assertNull(items, "the previous text's entries must not stay while the new outline is found")

        rule.waitUntil(CiBudget.millis(5_000.0).toLong()) { dispatcher.runAll(); items != null }
        assertNotNull(items)
        assertEquals(listOf("第一節 甲", "第二節 乙", "第三節 丙"), items!!.map { it.title })
    }

    private fun contentOf(text: String, representationId: String): UnifiedReaderContent =
        UnifiedReaderContent(PlainTextNavigation(scope(), representation(text, representationId), text))

    private fun representation(text: String, representationId: String) = ContentRepresentation.PlainText(
        representationId = representationId,
        resource = ResourceRef(
            "text-body",
            BlobRef(
                blobId = "33333333-3333-4333-8333-333333333333",
                schemaVersion = BlobRef.CURRENT_SCHEMA_VERSION,
                digestAlgorithm = BlobRef.SHA_256,
                plaintextDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                byteSize = 0,
                mediaType = "text/plain",
            ),
        ),
        canonicalUtf16Length = text.length,
        blocks = listOf(TextBlock("whole", 0, text.length)),
    )

    private fun scope(): ReadingScope {
        val publication = PublicationKey("88888888-8888-4888-8888-888888888888")
        return ReadingScope(
            schemaVersion = ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = publication,
            acquisitionId = "99999999-9999-4999-8999-999999999999",
            unitId = UnitKey(publication, "dddddddd-dddd-4ddd-8ddd-dddddddddddd"),
            contentRevision = 7,
        )
    }
}
