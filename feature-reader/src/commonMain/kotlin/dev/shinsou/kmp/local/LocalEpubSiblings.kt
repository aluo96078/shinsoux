package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.epubRichBaseImportId
import dev.shinsou.kmp.content.acquisition.epubTextBaseImportId
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.PublicationKey

/** An EPUB title of the content store (in the library or out of it) and the SHA-256 of its file. */
internal class StoredEpubTitle(val key: PublicationKey, val archiveDigest: String, val chapterCount: Int)

/**
 * Finds the EPUB a text title of the library was made of (docs/architecture/0010 sections 3.10 and 3.11). A text made of an EPUB
 * has no record of its file: its publication key is derived from the import id of the file (and its plan), which cannot be
 * turned back. But the EPUB version of the file may still be in the content store (a conversion keeps it), and its digest
 * gives the keys its texts have: the one of the stored EPUB whose rich (or plain) import id makes the key of the text is the
 * EPUB the text was made of.
 */
internal class LocalEpubSiblings(
    private val foundation: ContentFoundationRuntime,
    private val publicationKeyFor: (stableImportId: String) -> PublicationKey,
) {
    /** The digest of each stored EPUB title already read: the file of a title never changes. */
    @kotlin.concurrent.Volatile
    private var digests: Map<PublicationKey, String> = emptyMap()

    /** Every EPUB title of the content store. */
    fun epubTitles(): List<StoredEpubTitle> {
        var known = digests
        val titles = foundation.publications.allOutlines().mapNotNull { outline ->
            val acquisition = outline.acquisitions.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalEpub }
            val digest = if (acquisition == null) null else known[outline.key] ?: digestOf(outline)?.also { known = known + (outline.key to it) }
            digest?.let { StoredEpubTitle(outline.key, it, acquisition?.units?.size ?: 0) }
        }
        digests = known
        return titles
    }

    private fun digestOf(outline: dev.shinsou.kmp.domain.model.Publication): String? {
        val unit = outline.acquisitions.singleOrNull()?.orderedUnits()?.firstOrNull()
        val manifest = unit?.let { foundation.publications.findUnit(it.key) }?.unit?.latestManifest
        return when (val representation = manifest?.representations?.singleOrNull()) {
            is ContentRepresentation.EpubSpine -> representation.packageGraph.archive.plaintextDigest
            // The stub of a spine kept in a metadata blob names its archive itself (docs/architecture/0011 section 6.2).
            is dev.shinsou.kmp.domain.content.ExternalEpubSpine -> representation.archive.plaintextDigest
            else -> null
        }
    }

    /**
     * The EPUB the rich text [textKey] (cut by the plan [splitPlanJson], null for one chapter) was made of; the one cut into
     * more chapters when the content store holds the file as two titles.
     */
    fun epubOfRichText(textKey: PublicationKey, splitPlanJson: String?): StoredEpubTitle? =
        epubOfText(textKey, splitPlanJson, ::epubRichBaseImportId)

    /** The EPUB the plain text [textKey] an earlier version made (cut by the plan [splitPlanJson]) was made of. */
    fun epubOfPlainText(textKey: PublicationKey, splitPlanJson: String?): StoredEpubTitle? =
        epubOfText(textKey, splitPlanJson, ::epubTextBaseImportId)

    private fun epubOfText(textKey: PublicationKey, splitPlanJson: String?, baseOf: (String) -> String): StoredEpubTitle? {
        val suffix = planSuffixOf(splitPlanJson)
        return epubTitles()
            .filter { epub -> publicationKeyFor(baseOf(epub.archiveDigest) + suffix) == textKey }
            .maxByOrNull(StoredEpubTitle::chapterCount)
    }
}
