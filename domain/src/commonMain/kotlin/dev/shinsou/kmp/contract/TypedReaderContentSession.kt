package dev.shinsou.kmp.contract

import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.RichTextLayout
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.domain.content.UnifiedReaderContent

/** Trusted host result that pairs materialized reader bytes with their exact current grant scope. */
@Suppress("LongParameterList") // What one opened chapter holds; every part but the content and its rights has a default.
public class TypedReaderContentSession(
    public val content: UnifiedReaderContent,
    canonicalText: String? = null,
    public val access: ContentAccessRequest,
    /**
     * Rendition-specific page restored from local history. A text locator remains the durable,
     * reflow-safe position; the reader consumes this hint only for its first visual pagination.
     */
    public val initialVisualPageIndex: Int? = null,
    /** Page count paired with the restored visual page under the saved rendition/document. */
    public val initialVisualPageCount: Int? = null,
    /** Null for local/imported content; remote text images require this exact credential-free scope. */
    public val remoteAssetScope: ReaderRemoteImageFetcher? = null,
    /**
     * How the canonical text is drawn (docs/architecture/0010): headings, emphasis, pictures. Null for a text with no layout,
     * or whose layout could not be read or does not belong to its text, which is then shown as plain text.
     */
    public val richLayout: RichTextLayout? = null,
    /**
     * The title the book's chapters were found under, which its table of contents is found under too (docs/architecture/0011 section 8.7): the one
     * its stored plan carries, not whatever the title is called now. Null for content with no such title.
     */
    public val tocTitleHint: String? = null,
) {
    private val retainedCanonicalText: String? = canonicalText

    public val canonicalText: String?
        get() = retainedCanonicalText

    init {
        require(initialVisualPageIndex == null || initialVisualPageIndex >= 0) {
            "Initial reader page index must be non-negative"
        }
        require(initialVisualPageCount == null || initialVisualPageCount > 0) {
            "Initial reader page count must be positive"
        }
        require(initialVisualPageCount == null || initialVisualPageIndex == null ||
            initialVisualPageIndex < initialVisualPageCount
        ) { "Initial reader page must be inside its document" }
        val reading = content.navigation.scope
        val rights = access.scope
        require(rights.publicationId == reading.publicationId &&
            rights.acquisitionId == reading.acquisitionId &&
            rights.unitId == reading.unitId &&
            rights.contentRevision == reading.contentRevision
        ) { "Reader content and rights scope do not match" }
        when (val representation = content.representation) {
            is ContentRepresentation.PlainText -> requireNotNull(canonicalText) {
                "A plain-text reader session needs canonical text"
            }.also { text ->
                require(text.length == representation.canonicalUtf16Length) {
                    "Reader canonical text length does not match its representation"
                }
                require(richLayout == null || (representation.rich != null && richLayout.textUtf16Length == text.length)) {
                    "The rich layout does not describe the canonical text"
                }
            }
            is ContentRepresentation.ImageSequence,
            is ContentRepresentation.EpubSpine,
            is dev.shinsou.kmp.domain.content.ExternalEpubSpine,
            -> {
                require(canonicalText == null) { "Only plain-text sessions may retain canonical text" }
                require(richLayout == null) { "Only plain-text sessions may have a rich layout" }
            }
        }
    }

    override fun toString(): String =
        "TypedReaderContentSession(kind=${content.representation.kind}, " +
            "initialVisualPageIndex=$initialVisualPageIndex, " +
            "initialVisualPageCount=$initialVisualPageCount, canonicalText=<redacted>)"
}
