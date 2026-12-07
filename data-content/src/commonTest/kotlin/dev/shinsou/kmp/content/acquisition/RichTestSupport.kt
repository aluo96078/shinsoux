package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichBlock
import dev.shinsou.kmp.domain.content.RichSpan
import dev.shinsou.kmp.domain.content.RichSpanKind
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import kotlin.test.assertIs

/** The head that links the stylesheet `Styles/s.css` of [textBook] from a document of `Text/`. */
internal const val LINKED_STYLESHEET = "<title>t</title><link rel=\"stylesheet\" type=\"text/css\" href=\"../Styles/s.css\"/>"

internal fun extractedBook(
    documents: List<String>,
    css: String = "p{margin:0}",
    extra: List<Pair<EpubTextResource, String>> = emptyList(),
    rightToLeft: Boolean = false,
    language: String? = null,
    limits: RichExtractionLimits = RichExtractionLimits(),
    binaries: List<Pair<EpubTextResource, ByteArray>> = emptyList(),
): RichBook {
    val book = EpubReadingBook(textBook(documents, extra, rightToLeft = rightToLeft, css = css, binaries = binaries), language)
    val extraction = extractRichBook(book, limits) {}
    val done = assertIs<RichExtraction.Done>(extraction)
    RichTextLayoutCodec.validate(done.book.layout, done.book.images.size)
    return done.book
}

/** [body] as one linked document of a book styled by [css]. */
internal fun richOf(
    body: String,
    css: String = "p{margin:0}",
    extra: List<Pair<EpubTextResource, String>> = emptyList(),
    language: String? = null,
    binaries: List<Pair<EpubTextResource, ByteArray>> = emptyList(),
): RichBook = extractedBook(listOf(xhtmlDocument(body, LINKED_STYLESHEET)), css, extra, language = language, binaries = binaries)

internal fun RichBook.lines(): List<String> = text.split('\n').dropLast(1)

/** The text of [block] in [book]. */
internal fun RichBook.textOf(block: RichBlock): String = text.substring(block.start, block.end)

/** The text each span of [kind] covers, in order. */
internal fun RichBook.spanTexts(kind: RichSpanKind): List<String> =
    layout.spans.filter { it.kind == kind }.map { text.substring(it.start, it.end) }

internal fun RichBook.spansOf(kind: RichSpanKind): List<RichSpan> = layout.spans.filter { it.kind == kind }
