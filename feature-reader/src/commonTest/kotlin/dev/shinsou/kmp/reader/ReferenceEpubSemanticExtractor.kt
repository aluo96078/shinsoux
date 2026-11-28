package dev.shinsou.kmp.reader

import dev.shinsou.kmp.content.acquisition.BoundedXmlParser
import dev.shinsou.kmp.content.acquisition.StrictTextDecoder
import dev.shinsou.kmp.content.acquisition.XmlContentNode
import dev.shinsou.kmp.content.acquisition.XmlElement
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.EpubSpineNavigation

/**
 * The semantic extractor as it was before it was a stream (docs/reports/0012, second round): the whole document is a tree
 * ([BoundedXmlParser]) and the text nodes are collected from it. It is kept as the oracle the streaming extractor is compared with, for
 * every document: the same [EpubSemanticDocument], or both refuse it. Copied verbatim from the version of 2026-11-25 but for its name and
 * the limits, which are the ones of the extractor.
 */
internal object ReferenceEpubSemanticExtractor {
    fun extract(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        xhtmlBytes: ByteArray,
    ): EpubSemanticDocument = extract(
        navigation = navigation,
        documentIndex = documentIndex,
        xhtmlBytes = xhtmlBytes,
        cancellationCheckpoint = {},
    )

    fun extract(
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        xhtmlBytes: ByteArray,
        cancellationCheckpoint: () -> Unit,
    ): EpubSemanticDocument {
        cancellationCheckpoint()
        require(xhtmlBytes.size.toLong() <= 16L * 1024 * 1024) {
            "EPUB XHTML exceeds the semantic extraction limit"
        }
        val spine = navigation.representation.documents.getOrNull(documentIndex)
            ?: throw IllegalArgumentException("EPUB semantic document index is out of range")
        val semanticXml = semanticXmlBytes(xhtmlBytes, cancellationCheckpoint)
        val root = BoundedXmlParser.parse(
            semanticXml,
            16L * 1024 * 1024,
            cancellationCheckpoint,
        )
        require(root.localName.equals("html", ignoreCase = true)) {
            "EPUB content document has the wrong root element"
        }
        val collected = ArrayList<ReferenceTextRun>()
        collectRootContent(root, navigation, documentIndex, collected, cancellationCheckpoint)
        require(collected.isNotEmpty()) { "EPUB content document contains no readable body text" }
        require(collected.size <= REFERENCE_MAX_BLOCKS) {
            "EPUB content document has too many text nodes"
        }

        val canonical = StringBuilder(minOf(REFERENCE_MAX_TEXT, xhtmlBytes.size))
        val blocks = ArrayList<EpubSemanticTextBlock>(collected.size)
        collected.forEachIndexed { index, run ->
            if (index % 256 == 0) cancellationCheckpoint()
            if (index > 0 && collected[index - 1].blockGroupPath != run.blockGroupPath) {
                canonical.append('\n')
            }
            val start = canonical.length
            canonical.append(run.text)
            require(canonical.length <= REFERENCE_MAX_TEXT) {
                "EPUB semantic text exceeds the configured limit"
            }
            val end = canonical.length
            blocks += EpubSemanticTextBlock(
                blockId = Sha256.hex(
                    "epub-semantic:${navigation.representationId}:${spine.resourceId}:${run.cfiBase}"
                        .encodeToByteArray(),
                ),
                startUtf16 = start,
                endUtf16 = end,
                cfiBase = run.cfiBase,
            )
        }
        return EpubSemanticDocument(
            representationId = navigation.representationId,
            resourceId = spine.resourceId,
            resourceHref = spine.href,
            documentIndex = documentIndex,
            canonicalText = canonical.toString(),
            blocks = blocks,
        ).also { cancellationCheckpoint() }
    }

    private fun collectRootContent(
        root: XmlElement,
        navigation: EpubSpineNavigation,
        documentIndex: Int,
        output: MutableList<ReferenceTextRun>,
        cancellationCheckpoint: () -> Unit,
    ) {
        var elementOrdinal = 0
        root.content.forEach { node ->
            cancellationCheckpoint()
            if (node !is XmlContentNode.Element) return@forEach
            elementOrdinal++
            val child = node.value
            if (child.localName.equals("body", ignoreCase = true)) {
                collectElement(
                    element = child,
                    elementPath = "/${elementOrdinal * 2}",
                    blockGroupPath = "/${elementOrdinal * 2}",
                    packageStep = (documentIndex + 1) * 2,
                    ignored = false,
                    output = output,
                    cancellationCheckpoint = cancellationCheckpoint,
                )
            }
        }
        require(output.isNotEmpty()) {
            "EPUB content document has no readable body element"
        }
    }

    private fun collectElement(
        element: XmlElement,
        elementPath: String,
        blockGroupPath: String,
        packageStep: Int,
        ignored: Boolean,
        output: MutableList<ReferenceTextRun>,
        cancellationCheckpoint: () -> Unit,
    ) {
        cancellationCheckpoint()
        val localName = element.localName.lowercase()
        val skip = ignored || localName in NON_SEMANTIC_ELEMENTS
        val currentBlockGroup = if (localName in SEMANTIC_BLOCK_ELEMENTS) elementPath else blockGroupPath
        var elementOrdinal = 0
        element.content.forEach { node ->
            cancellationCheckpoint()
            when (node) {
                is XmlContentNode.Text -> {
                    // EPUB CFI character-data steps are positioned between element siblings:
                    // `/1` before the first element, `/3` after it, `/5` after the second, etc.
                    // The bounded parser coalesces adjacent character data, so the number of
                    // preceding element siblings is the authoritative DOM text-node identity.
                    val textStep = elementOrdinal * 2 + 1
                    if (!skip && node.value.isNotBlank()) {
                        output += ReferenceTextRun(
                            text = node.value,
                            cfiBase = "epubcfi(/6/$packageStep!$elementPath/$textStep:0)",
                            blockGroupPath = currentBlockGroup,
                        )
                    }
                }
                is XmlContentNode.Element -> {
                    elementOrdinal++
                    collectElement(
                        element = node.value,
                        elementPath = "$elementPath/${elementOrdinal * 2}",
                        blockGroupPath = currentBlockGroup,
                        packageStep = packageStep,
                        ignored = skip,
                        output = output,
                        cancellationCheckpoint = cancellationCheckpoint,
                    )
                }
            }
        }
    }
}

private data class ReferenceTextRun(
    val text: String,
    val cfiBase: String,
    val blockGroupPath: String,
)

/**
 * EPUB XHTML commonly carries a legacy public DOCTYPE. We never resolve it (or any entity from
 * it), but the semantic parser may safely discard one bounded declaration without weakening the
 * stricter OPF/container parser used during acquisition.
 */
private fun semanticXmlBytes(source: ByteArray, cancellationCheckpoint: () -> Unit): ByteArray {
    var text = StrictTextDecoder.decode(
        source,
        normalizeLineEndings = true,
        cancellationCheckpoint = cancellationCheckpoint,
    ).text
    cancellationCheckpoint()
    val doctypeStart = text.indexOf("<!DOCTYPE", ignoreCase = true)
    if (doctypeStart >= 0) {
        val doctypeEnd = text.indexOf('>', doctypeStart + 9)
        require(doctypeEnd >= 0 && doctypeEnd - doctypeStart <= MAX_EPUB_DOCTYPE_CHARS) {
            "EPUB XHTML DOCTYPE is invalid or too large"
        }
        val declaration = text.substring(doctypeStart, doctypeEnd + 1)
        require('[' !in declaration && ']' !in declaration && declaration.count { it == '<' } == 1) {
            "EPUB XHTML internal entity subsets are not supported"
        }
        require(text.substring(0, doctypeStart).none { it == '<' } ||
            text.substring(0, doctypeStart).trimStart().startsWith("<?xml")) {
            "EPUB XHTML DOCTYPE must precede the document element"
        }
        text = text.removeRange(doctypeStart, doctypeEnd + 1)
    }
    // The bounded parser receives canonical UTF-8 bytes, so keep an optional declaration honest.
    XML_DECLARATION_ENCODING.find(text.take(MAX_XML_DECLARATION_SCAN_CHARS))?.let { match ->
        cancellationCheckpoint()
        text = text.replaceRange(
            match.range,
            match.groupValues[1] + "UTF-8" + match.groupValues[3],
        )
    }
    cancellationCheckpoint()
    return text.encodeToByteArray()
}

private val NON_SEMANTIC_ELEMENTS: Set<String> = setOf(
    "head",
    "script",
    "style",
    "template",
    "noscript",
    "iframe",
    "object",
)
private val SEMANTIC_BLOCK_ELEMENTS: Set<String> = setOf(
    "address", "article", "aside", "blockquote", "dd", "div", "dl", "dt", "figcaption",
    "figure", "footer", "h1", "h2", "h3", "h4", "h5", "h6", "header", "li", "main",
    "nav", "ol", "p", "pre", "section", "table", "tbody", "td", "tfoot", "th", "thead",
    "tr", "ul",
)

private const val REFERENCE_MAX_TEXT: Int = 5_000_000
private const val REFERENCE_MAX_BLOCKS: Int = 100_000
private const val MAX_EPUB_DOCTYPE_CHARS: Int = 2_048
private const val MAX_XML_DECLARATION_SCAN_CHARS: Int = 1_024
private val XML_DECLARATION_ENCODING =
    Regex("(?i)(<\\?xml[^>]*?encoding\\s*=\\s*([\"']))[^\"']+([\"'][^>]*?\\?>)")
