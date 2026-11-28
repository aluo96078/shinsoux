package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.blob.readWithin
import dev.shinsou.kmp.content.acquisition.EpubSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.domain.content.ContentManifest
import dev.shinsou.kmp.domain.content.ContentRepresentation
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.encodeTypedLocalPublicationUrl

/** The references of every chapter of [this], or null when one is not a typed local chapter URL. */
internal fun LocalTypedImport.references(): List<TypedLocalChapterReference>? =
    chapters.map { chapter -> TypedLocalChapterReference.parse(chapter.chapterUrl) ?: return null }

/** The acquisition and unit [reference] names, when this publication has them. */
internal fun Publication.unitOf(reference: TypedLocalChapterReference): Pair<Acquisition, PublicationUnit>? =
    acquisitions.singleOrNull { it.id == reference.acquisitionId }?.let { acquisition ->
        acquisition.units.singleOrNull { it.key == reference.unitKey }?.let { acquisition to it }
    }

/** [unitOf] for every reference; null when this publication lacks one of the units. */
internal fun Publication.unitsOf(references: List<TypedLocalChapterReference>): List<Pair<Acquisition, PublicationUnit>>? =
    references.map { unitOf(it) ?: return null }

/** The units of this acquisition in reading order: by ordinal, and in stored order where there is none. */
internal fun Acquisition.orderedUnits(): List<PublicationUnit> = units.sortedBy { it.ordinal ?: Int.MAX_VALUE }

/** The typed chapter URL of the first chapter of a local publication, with or without its body. */
internal fun Publication.localChapterUrl(): String? = acquisitions.singleOrNull()?.let { acquisition ->
    acquisition.orderedUnits().firstOrNull()?.let { unit -> TypedLocalChapterReference(key, acquisition.id, unit.key).encode() }
}

/**
 * The library description of this local publication: one [LocalTypedChapter] per unit, in reading
 * order, whether the publication is the single unit of an unsplit import or the units of a split text.
 * Throws [LocalContentUnavailableException] when the publication is not a local graph of one
 * acquisition whose units all have a readable manifest.
 */
internal fun Publication.toLocalTypedImport(
    /** The manifest of a unit; a publication read as an outline gives it from the unit's own row, one unit at a time. */
    manifestOf: (PublicationUnit) -> ContentManifest? = { unit -> unit.latestManifest },
): LocalTypedImport {
    val acquisition = acquisitions.singleOrNull() ?: unavailable("The typed local publication is not singular.")
    val units = acquisition.orderedUnits().ifEmpty { unavailable("The typed local publication has no unit.") }
    // The plan is a text plan for a TXT and an EPUB plan for an EPUB (the origin tells); it only names the chapters.
    val plan = acquisition.splitPlanJson?.takeIf { acquisition.origin == AcquisitionOrigin.LocalText }
        ?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }
    val epubPlan = acquisition.splitPlanJson?.takeIf { acquisition.origin == AcquisitionOrigin.LocalEpub }
        ?.let { json -> runCatching { EpubSplitPlan.fromCanonicalJson(json) }.getOrNull() }
    val chapters = units.mapIndexed { index, unit ->
        val representation = manifestOf(unit)?.representations?.singleOrNull()
            ?: unavailable("The typed local publication has no readable representation.")
        val ordinal = unit.ordinal ?: index
        val planned = plan?.chapters?.getOrNull(ordinal)
        val plannedEpub = epubPlan?.chapters?.getOrNull(ordinal)
        LocalTypedChapter(
            chapterUrl = TypedLocalChapterReference(key, acquisition.id, unit.key).encode(),
            title = unit.title,
            volumeTitle = planned?.volumeTitle,
            ordinal = ordinal,
            kind = planned?.kind ?: plannedEpub?.kind,
            partNumber = planned?.partNumber ?: plannedEpub?.partNumber,
            itemCount = when (representation) {
                is ContentRepresentation.PlainText -> representation.blocks.size
                is ContentRepresentation.EpubSpine -> representation.documents.size
                // Counted when it was stored: its documents are in its metadata blob, which a list of chapters does not read.
                is dev.shinsou.kmp.domain.content.ExternalEpubSpine -> representation.documentCount
                is ContentRepresentation.ImageSequence -> representation.pages.size
            },
        )
    }
    return LocalTypedImport(
        title = title,
        chapterUrl = chapters.first().chapterUrl,
        itemCount = chapters.first().itemCount,
        acquiredAtEpochMillis = acquisition.acquiredAtEpochMillis,
        chapters = chapters,
    )
}

internal fun unavailable(message: String): Nothing = throw LocalContentUnavailableException(message)

/**
 * The body [reference] names, read into memory when it is at most [boundBytes] (docs/architecture/0011 stage S5): a larger one
 * is [LocalContentUnavailableException] saying what is too large, not a body of any size allocated or a crash. Null when it is missing.
 */
internal fun dev.shinsou.kmp.content.blob.ContentBlobStore.readLocalBody(
    reference: dev.shinsou.kmp.domain.content.BlobRef,
    boundBytes: Long,
    what: String,
): ByteArray? {
    if (reference.byteSize > boundBytes) unavailable("The local $what is too large to open here (${reference.byteSize} bytes).")
    return readWithin(reference, boundBytes)
}

/** What the readers of stored bodies hold in memory at most; a test lowers it to prove an over-bound body is refused (docs/architecture/0011 stage S5). */
internal class LocalReadBounds(
    val textUnitBytes: Long = MAX_LOCAL_TEXT_UNIT_READ_BYTES,
    val epubBytes: Long = MAX_LOCAL_EPUB_READ_BYTES,
)

/** The most of one text unit read into memory: 64 MiB, what a unit could be before stores took larger blobs; chapters of a large text are at most 8 MiB. */
internal const val MAX_LOCAL_TEXT_UNIT_READ_BYTES: Long = 64L * 1024 * 1024

/**
 * The most of one resource of a stored EPUB read into memory, for the rich text reading and the conversions that read the documents of a
 * book whole (a book larger than 64 MiB is read in its own layout until docs/architecture/0011 stage S7). The archive is not read
 * into memory at all ([LocalStoredEpubs.openArchive]).
 */
internal const val MAX_LOCAL_EPUB_READ_BYTES: Long = 64L * 1024 * 1024

/**
 * The library URL of the title that holds the chapter [chapterUrl] names: the publication-scoped
 * URL ([encodeTypedLocalPublicationUrl]), the same for every chapter of a book. Titles written before
 * docs/architecture/0009 stage S2 used the chapter URL without its unit ([legacyTypedMangaUrl]).
 */
internal fun typedMangaUrl(chapterUrl: String): String =
    TypedLocalChapterReference.parse(chapterUrl)?.let { encodeTypedLocalPublicationUrl(it.publicationKey) }
        ?: legacyTypedMangaUrl(chapterUrl)

/** The title URL of rows written before stage S2 of docs/architecture/0009: `local://typed/v1/<publication>/<acquisition>`. */
internal fun legacyTypedMangaUrl(chapterUrl: String): String = chapterUrl.substringBeforeLast('/')

/**
 * The names the library gives the chapters of a split text whose title is blank: its leading text
 * and its size-cut parts. The import path holds no strings, so the composition root supplies the
 * current language here; chapters are named when they are written, and keep that name.
 */
public class LocalChapterNaming(
    /** The name of the text before the first heading. */
    public val beginning: () -> String,
    /** The name of the [partNumber]th (1-based) section of a text with no headings. */
    public val part: (partNumber: Int) -> String,
) {
    public companion object {
        /** The English names, for a host that has no other language to give. */
        public val English: LocalChapterNaming = LocalChapterNaming(
            beginning = { "Beginning" },
            part = { number -> "Part $number" },
        )
    }
}

/** The library name of [chapter]: its heading (with its volume), or a [naming] name for a chapter with none. */
internal fun LocalTypedChapter.displayName(bookTitle: String, naming: LocalChapterNaming): String = when (kind) {
    null -> bookTitle
    TextSplitChapterKind.HEADING -> volumeTitle?.takeIf(String::isNotBlank)?.let { "$it \u00B7 $title" } ?: title
    TextSplitChapterKind.LEADING -> naming.beginning()
    TextSplitChapterKind.PART -> naming.part(partNumber ?: (ordinal + 1))
}
