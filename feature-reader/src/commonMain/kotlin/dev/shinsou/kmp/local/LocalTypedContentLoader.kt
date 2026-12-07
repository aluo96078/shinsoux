package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.blob.readWithin
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.readExternalSpine
import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.contract.TypedReaderContentSession
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.content.ExternalEpubSpine
import dev.shinsou.kmp.domain.content.RichLayoutDecoding
import dev.shinsou.kmp.domain.content.RichTextLayout
import dev.shinsou.kmp.domain.content.RichTextLayoutCodec
import dev.shinsou.kmp.domain.content.UnifiedReaderContent
import dev.shinsou.kmp.domain.content.UnifiedReaderNavigationFactory
import dev.shinsou.kmp.rights.ContentAccessRequest
import dev.shinsou.kmp.rights.ContentOperation
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.rights.RightsScope

/** Opens a unit of the content store for the reader ([LocalTypedContentController.load]). */
internal class LocalTypedContentLoader(
    private val foundation: ContentFoundationRuntime,
    private val operationGate: ContentOperationGate,
    private val readBounds: LocalReadBounds = LocalReadBounds(),
) {
    /**
     * The extension source an acquisition came from, for chapters an extension download put in
     * the library (they open through this typed path, not the extension one). Null for imports.
     */
    fun extensionSourceKey(chapterUrl: String): dev.shinsou.kmp.domain.model.SourceKey? {
        val reference = TypedLocalChapterReference.parse(chapterUrl)
        val acquisition = reference?.let { foundation.publications.findOutline(it.publicationKey) }
            ?.acquisitions?.singleOrNull { it.id == reference.acquisitionId }
        return (acquisition?.origin as? dev.shinsou.kmp.domain.model.AcquisitionOrigin.ExtensionSource)
            ?.sourceBinding?.remoteEntityKey?.sourceKey
    }

    fun load(
        chapterUrl: String,
        remoteAssetScope: dev.shinsou.kmp.contract.ReaderRemoteImageFetcher? = null,
    ): TypedReaderContentSession? {
        val reference = TypedLocalChapterReference.parse(chapterUrl) ?: return null
        // The one unit, not the publication: a split text has thousands.
        val read = foundation.publications.findUnit(reference.unitKey)
            ?: unavailable(
                if (foundation.publications.findOutline(reference.publicationKey) == null) {
                    "The typed local publication no longer exists."
                } else {
                    "The typed local unit no longer exists."
                },
            )
        val publication = read.outline
        val acquisition = read.acquisition.takeIf { it.id == reference.acquisitionId }
            ?: unavailable("The typed local acquisition no longer exists.")
        val unit = read.unit
        val manifest = unit.latestManifest
            ?: unavailable("The typed local content has no readable manifest.")
        val stored = manifest.representations.singleOrNull()
            ?: unavailable("The typed local content representation is ambiguous.")
        val scope = dev.shinsou.kmp.domain.model.ReadingScope(
            schemaVersion = dev.shinsou.kmp.domain.model.ReadingScope.CURRENT_SCHEMA_VERSION,
            publicationId = publication.key,
            acquisitionId = acquisition.id,
            unitId = unit.key,
            contentRevision = manifest.contentRevision,
        )
        val access = ContentAccessRequest(
            grantReference = acquisition.rightsGrantRef,
            scope = RightsScope(
                publicationId = publication.key,
                acquisitionId = acquisition.id,
                unitId = unit.key,
                manifestId = manifest.manifestId,
                contentRevision = manifest.contentRevision,
            ),
        )
        val representation = resolved(stored, access)
        val canonicalText = when (representation) {
            is ContentRepresentation.PlainText -> {
                val bytes = operationGate.execute(access, ContentOperation.DISPLAY) {
                    foundation.blobStore.readLocalBody(representation.resource.blob, readBounds.textUnitBytes, "text chapter")
                        ?: unavailable("The local text body is missing or corrupt.")
                }
                runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrElse {
                    unavailable("The local text body is not canonical UTF-8.")
                }.also { text ->
                    if (text.length != representation.canonicalUtf16Length) {
                        unavailable("The local text body length does not match its manifest.")
                    }
                }
            }
            // An EPUB spine and an image sequence have no canonical text (a stub was read into its spine by [resolved]).
            else -> null
        }
        val richLayout = (representation as? ContentRepresentation.PlainText)?.let { plain ->
            readRichLayout(plain, canonicalText.orEmpty(), access)
        }
        val navigation = UnifiedReaderNavigationFactory.create(scope, representation, canonicalText)
        return TypedReaderContentSession(
            content = UnifiedReaderContent(navigation),
            canonicalText = canonicalText,
            access = access,
            richLayout = richLayout,
            tocTitleHint = (representation as? ContentRepresentation.PlainText)?.let { tocTitleHintOf(publication.title, acquisition.splitPlanJson) },
            // Only the scope issued for this acquisition's own source: inline images in an
            // extension chapter load through that source's declared content origins.
            remoteAssetScope = remoteAssetScope?.takeIf { scope ->
                (acquisition.origin as? dev.shinsou.kmp.domain.model.AcquisitionOrigin.ExtensionSource)
                    ?.sourceBinding?.remoteEntityKey?.sourceKey == scope.sourceKey
            },
        )
    }

    /**
     * [stored] as the reader takes it: a unit whose spine is kept in a metadata blob (docs/architecture/0011 section 6.2) reads it, and only
     * it (the one unit's metadata), under the rights of the unit; a missing blob, or one that is not this unit's, is unavailable.
     */
    private fun resolved(stored: ContentRepresentation, access: ContentAccessRequest): ContentRepresentation =
        if (stored is ExternalEpubSpine) {
            operationGate.execute(access, ContentOperation.DISPLAY) {
                try {
                    foundation.blobStore.readExternalSpine(stored)
                } catch (failure: IllegalArgumentException) {
                    Log.warn("Local", failure) { "The metadata of a chapter does not match its record" }
                    null
                }
            } ?: unavailable("The local EPUB metadata of this chapter is missing or corrupt.")
        } else {
            stored
        }

    /**
     * The layout of a rich text (docs/architecture/0010 section 3.4), or null when the text has none or it cannot be
     * used: a missing, corrupt, over-limit or newer-schema layout, or one of another text, is logged and the chapter is
     * shown as plain text rather than refused.
     */
    private fun readRichLayout(
        representation: ContentRepresentation.PlainText,
        canonicalText: String,
        access: ContentAccessRequest,
    ): RichTextLayout? {
        val rich = representation.rich ?: return null
        return try {
            val bytes = operationGate.execute(access, ContentOperation.DISPLAY) {
                foundation.blobStore.readWithin(rich.layout.blob, RichTextLayoutCodec.MAX_LAYOUT_BYTES.toLong())
            }
            usableRichLayout(representation, canonicalText, bytes)
        } catch (failure: dev.shinsou.kmp.content.access.ContentOperationDeniedException) {
            throw failure
        } catch (failure: IllegalStateException) {
            Log.warn("Local", failure) { "The rich layout of a chapter could not be read; showing plain text" }
            null
        } catch (failure: IllegalArgumentException) {
            Log.warn("Local", failure) { "The rich layout of a chapter could not be read; showing plain text" }
            null
        }
    }
}

/**
 * The layout the bytes [layoutBytes] of the rich attachment of [representation] hold, when it is one of a schema this
 * version reads, within its limits and the one of exactly [canonicalText]; null (logged) otherwise, so the chapter is shown as
 * plain text (docs/architecture/0010 section 3.4).
 */
internal fun usableRichLayout(
    representation: ContentRepresentation.PlainText,
    canonicalText: String,
    layoutBytes: ByteArray?,
): RichTextLayout? {
    val rich = representation.rich ?: return null
    return when (val decoded = layoutBytes?.let { RichTextLayoutCodec.decode(it, rich.images.size) }) {
        is RichLayoutDecoding.Decoded -> decoded.layout.takeIf { layout ->
            val matches = layout.textUtf16Length == canonicalText.length &&
                layout.textSha256 == Sha256.hex(canonicalText.encodeToByteArray())
            if (!matches) Log.warn("Local") { "The rich layout of a chapter does not belong to its text; showing plain text" }
            matches
        }
        is RichLayoutDecoding.UnsupportedSchema -> {
            Log.warn("Local") { "The rich layout of a chapter is of a newer schema; showing plain text" }
            null
        }
        is RichLayoutDecoding.Invalid, null -> {
            Log.warn("Local") { "The rich layout of a chapter is missing or invalid; showing plain text" }
            null
        }
    }
}

/** The title a text's contents are found under: the one its stored plan carries; the title the import gave it for a text with none, or a plan an earlier version made. */
internal fun tocTitleHintOf(storedTitle: String, splitPlanJson: String?): String =
    splitPlanJson?.let { json -> runCatching { dev.shinsou.kmp.content.acquisition.TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }?.titleHint
        ?: storedTitle
