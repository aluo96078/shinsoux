package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.DecodedText
import dev.shinsou.kmp.content.acquisition.LocalContentFormat
import dev.shinsou.kmp.content.acquisition.LargeTextOutcome
import dev.shinsou.kmp.content.acquisition.LargeTextScan
import dev.shinsou.kmp.content.acquisition.LegacyTextCandidate
import dev.shinsou.kmp.content.acquisition.SourceTextEncoding
import dev.shinsou.kmp.content.acquisition.TextDecodingOutcome
import dev.shinsou.kmp.content.acquisition.TextEncodingHint
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.decodeTextSource
import dev.shinsou.kmp.content.acquisition.isLargeTextPlanVersion
import dev.shinsou.kmp.content.acquisition.decodeTextSourceOfferingEveryReading
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.LocalTextEncodingCandidate
import dev.shinsou.kmp.contract.LocalTextEncodingQuestion
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey

/** A TXT to decode: its name, bytes and the identity it has when it is Unicode text. */
internal class TextToResolve(val documentName: String, val bytes: ByteArray, val unicodeImportId: String)

/** A TXT's decoded text and the import identity its encoding gives it. */
internal class ResolvedText(
    val stableImportId: String,
    val decoded: DecodedText,
    val supersededChapterUrls: List<String>,
    /** The import ids the file's titles of other readings are held under ([TextChoice.relatedBaseImportIds]): what the answer to a question about its split is checked against. */
    val relatedBaseImportIds: List<String> = emptyList(),
)

/**
 * What one import of one TXT has decoded of it, for the duration of that import: asking the user how to split it comes back through
 * [LocalTypedContentController.prepare] again, and the text, already decoded, is not decoded a second time. The cache holds file data only
 * ([TextDecodeMemo]: what the bytes decode to), never library state: the identity a text is imported under and the titles it replaces
 * ([ResolvedText]) are worked out again by each attempt ([LocalTextResolver.resolve]), because the library may have changed while the user was
 * answering (docs/reports/0013 section 9.L). Keyed by the document's digest identity and the encoding request, so a changed answer decodes again.
 *
 * A text too large to hold (docs/architecture/0011) is kept as a handle ([LargeTextWork]): what the
 * first pass learned of the file and the files its decoding wrote, never the text. The cache owns
 * them: [close] it when the import of the document is over.
 */
internal class LocalResolvedTextCache : AutoCloseable {
    private var key: String? = null
    private var memo: TextDecodeMemo? = null
    private var large: LargeTextWork? = null

    /** How many times a text was actually decoded, as opposed to taken from the cache. */
    var resolutions: Int = 0
        private set

    /** What the bytes of the document [key] decode to, remembered from one attempt to the next. */
    fun decodeMemo(key: String): TextDecodeMemo {
        memo?.takeIf { this.key == key }?.let { return it }
        return TextDecodeMemo { resolutions++ }.also {
            this.key = key
            memo = it
        }
    }

    /** The large text's work of this import: [open]ed once, then kept. */
    fun largeWork(open: () -> LargeTextWork): LargeTextWork =
        large ?: open().also { large = it; resolutions++ }

    /** Releases the large text's files; the cache holds no other resource. */
    override fun close() {
        large?.close()
        large = null
        memo = null
        key = null
    }
}

/** [block]'s result; null when it fails (a reading the bytes do not have). A cancellation is no failure of the reading: it goes on. */
@Suppress("TooGenericExceptionCaught", "SwallowedException") // Whatever makes the decoding fail means "no such reading"; the cancellation is rethrown.
private inline fun <R : Any> unlessItFails(block: () -> R): R? =
    try {
        block()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        null
    }

/** The outcomes of decoding one TXT's bytes, by the hint they were decoded with: file data only. [onDecode] is told of each decoding that actually ran. */
internal class TextDecodeMemo(private val onDecode: () -> Unit = {}) {
    private val byHint = HashMap<TextEncodingHint, TextDecodingOutcome>()
    private var everyReading: TextDecodingOutcome? = null

    fun decode(hint: TextEncodingHint, run: () -> TextDecodingOutcome): TextDecodingOutcome =
        byHint[hint] ?: run().also { byHint[hint] = it; onDecode() }

    fun decodeEveryReading(run: () -> TextDecodingOutcome): TextDecodingOutcome =
        everyReading ?: run().also { everyReading = it; onDecode() }
}

/** What a decoding of a text says: the reading nobody's choice leaves, and for a legacy Chinese text the readings to choose between. */
internal class TextReading(val encoding: SourceTextEncoding, val legacy: LegacyTextReadings?)

/** The readings a text has when it is, or may be, legacy Chinese text; see [TextDecodingOutcome.Legacy]. */
internal class LegacyTextReadings(
    val candidates: List<LegacyTextCandidate>,
    val confident: Boolean,
    val recommended: SourceTextEncoding,
)

/** How a text decodes: with an encoding [decode]d as the hint says, or offering [decodeEveryReading]. */
internal class TextDecoding(
    val decode: (TextEncodingHint) -> TextReading,
    val decodeEveryReading: () -> TextReading,
    /** The import id the canonical text of the file read as [TextEncodingHint] has ([baseImportIdOfText]), when it is cheap to know and the file reads that way; a title cut again from its stored text is held under it. */
    val canonicalImportId: (TextEncodingHint) -> String? = { null },
)

/** What resolving a text decided: the identity of its import, the reading to decode, and the titles the choice replaces. */
internal class TextChoice(
    val stableImportId: String,
    val encoding: SourceTextEncoding,
    val supersededChapterUrls: List<String>,
    /** The import ids the file's titles of every reading are held under: the file's own, and the one the text of that reading gives. */
    val relatedBaseImportIds: List<String> = emptyList(),
)

/** The plan the library holds for a file, the import id it was found under and the publication it belongs to. */
internal class StoredTextPlan(val plan: TextSplitPlan, val baseImportId: String, val key: PublicationKey)

/**
 * What the library holds of the text of [input] that decides how it is imported: [stored], the plan of a split title the import goes on with
 * (and the id it was found under), and [unsplitKept], whether the file is held as the unsplit title an earlier version imported and that title is
 * the one kept as it is. At most one of the two is the answer.
 */
internal class HeldTextChoice(val stored: StoredTextPlan?, val unsplitKept: Boolean)

/** What the library says about the titles of a file: which have a row, and whether the split ones are looked for. */
internal class LibraryLookup(
    val isInLibrary: (chapterUrl: String) -> Boolean,
    /** Look for the split title each reading of the file would make, as well as its unsplit one. */
    val probeSplits: Boolean,
)

/**
 * Decodes a local TXT and gives it its identity ([resolve]), and finds the titles the library
 * already holds for the other readings of the same file. Part of [LocalTypedContentController].
 */
internal class LocalTextResolver(
    private val foundation: ContentFoundationRuntime,
    private val publicationKeyFor: (stableImportId: String) -> PublicationKey,
) {
    /**
     * Decodes a TXT and gives it its identity: Unicode text keeps the plain digest identity, a
     * legacy reading adds its encoding. The user is asked when more than one reading is plausible,
     * or when the file is already in the library and its reading is not plainly Unicode, which is
     * how a wrong reading is replaced. A user who asked to choose is asked whenever the bytes have
     * more than one reading: detection cannot tell every legacy text from valid UTF-8.
     */
    fun resolve(
        text: TextToResolve,
        request: LocalTextEncodingRequest,
        library: LibraryLookup,
        cancellationCheckpoint: () -> Unit,
        /** What the bytes decoded to on an earlier attempt: the library is asked again, the bytes are not decoded again. */
        memo: TextDecodeMemo = TextDecodeMemo(),
    ): ResolvedText {
        var first: TextDecodingOutcome? = null
        val decoding = TextDecoding(
            decode = { hint ->
                memo.decode(hint) { decodeTextSource(text.bytes, hint, cancellationCheckpoint) }.also { if (first == null) first = it }.asReading()
            },
            decodeEveryReading = {
                memo.decodeEveryReading { decodeTextSourceOfferingEveryReading(text.bytes, cancellationCheckpoint) }
                    .also { if (first == null) first = it }.asReading()
            },
            canonicalImportId = { hint ->
                // A reading the bytes do not have is no reading: nothing is held under it. A cancellation is not that, and goes on.
                unlessItFails { baseImportIdOfText(memo.decode(hint) { decodeTextSource(text.bytes, hint, cancellationCheckpoint) }.decoded.text) }
            },
        )
        val choice = choose(text.documentName, { text.unicodeImportId }, request, library, decoding)
        return ResolvedText(choice.stableImportId, checkNotNull(first).decoded, choice.supersededChapterUrls, choice.relatedBaseImportIds)
    }

    /** [resolve] for a text too large to hold, read through its first-pass [scan]: it decodes nothing, and gives only the choice. */
    fun resolveLarge(
        documentName: String,
        scan: LargeTextScan,
        request: LocalTextEncodingRequest,
        library: LibraryLookup,
    ): TextChoice = choose(
        documentName,
        { "local-${LocalContentFormat.PLAIN_TEXT.name.lowercase()}:sha256:${scan.sha256Hex}" },
        request,
        library,
        TextDecoding(
            decode = { hint -> scan.outcome(hint).asReading() },
            decodeEveryReading = { scan.outcomeOfferingEveryReading().asReading() },
        ),
    )

    /**
     * The shared rules of [resolve] and [resolveLarge], over how the text decodes ([decoding]); [unicodeImportId] is asked
     * once the text has decoded, so a file that does not decode fails with that reason first.
     */
    private fun choose(
        documentName: String,
        unicodeImportId: () -> String,
        request: LocalTextEncodingRequest,
        library: LibraryLookup,
        decoding: TextDecoding,
    ): TextChoice {
        val choice = request.chosen
        val hint = choice?.let(::hintOf) ?: TextEncodingHint.AUTO
        val outcome = if (choice == null && request.askAlways) decoding.decodeEveryReading() else decoding.decode(hint)
        val chosen = outcome.encoding.toLocalTextEncoding()
        val importId = unicodeImportId()
        val imported = importedReadings(importId, library, decoding)
        val importedChapters = imported.urls
        val readings = outcome.legacy
            ?: readingsBesideImported(decoding, choice, chosen, importedChapters.keys)
        val unclear = readings
            ?.takeIf { choice == null && it.candidates.size > 1 }
            ?.takeIf { request.askAlways || it.isUnclear(chosen, importedChapters.keys) }
        if (unclear != null) {
            throw LocalTextEncodingChoiceRequired(
                LocalTextEncodingQuestion(
                    documentName = documentName,
                    candidates = unclear.candidates.map { candidate ->
                        LocalTextEncodingCandidate(candidate.encoding.toLocalTextEncoding(), candidate.preview)
                    },
                    // For valid UTF-8 that looks like legacy text this is the legacy reading.
                    recommended = unclear.recommended.toLocalTextEncoding(),
                    imported = importedChapters.keys.toList(),
                ),
            )
        }
        // Plain Unicode text read without a choice leaves other readings the user chose alone.
        val replaces = choice != null || outcome.legacy != null
        return TextChoice(
            stableImportId = importIdOf(importId, chosen),
            encoding = outcome.encoding,
            supersededChapterUrls = importedChapters.filterKeys { replaces && it != chosen }.values.flatten().distinct(),
            relatedBaseImportIds = imported.baseImportIds,
        )
    }

    /**
     * The chapter URLs of the titles the library holds for each reading of the file ([unicodeImportId]), when they are in the library
     * ([LibraryLookup.isInLibrary]), and the import ids they are held under. A reading is held as the unsplit title an earlier
     * version imported or, with [LibraryLookup.probeSplits], as a split title: the publication key of a split
     * title is that of its base import id plus the digest of the plan it is cut by, and every split title stores its own plan. So the split titles
     * of the store are matched by key against each reading's base ids, with the plans they hold (the user's included). Every title found is
     * listed, not the first: one reading can be held under several cuts. A base id of a reading is the file's own (its digest and the encoding) and
     * the one the canonical text of that reading gives ([TextDecoding.canonicalImportId]): a title cut again on the detail page is cut from the stored text,
     * and is held under the latter. Nothing but the keys of the store is looked at, except that reading's text, once, when a split title exists.
     */
    private fun importedReadings(unicodeImportId: String, library: LibraryLookup, decoding: TextDecoding): ImportedReadings {
        val splitTitles = if (library.probeSplits) splitLocalTexts() else emptyList()
        // The readings' texts are decoded only when the store holds a text a title of another reading could be (a title cut again is held under its text's id).
        val holdsTexts = library.probeSplits && foundation.publications.allOutlines().any { publication ->
            publication.acquisitions.singleOrNull()?.origin == AcquisitionOrigin.LocalText
        }
        val baseIds = LinkedHashSet<String>()
        val urls = LocalTextEncoding.entries.mapNotNull { encoding ->
            val importId = importIdOf(unicodeImportId, encoding)
            val canonical = if (holdsTexts) decoding.canonicalImportId(hintOf(encoding))?.takeIf { it != importId } else null
            baseIds += listOfNotNull(importId, canonical)
            // The file itself (its digest and the reading) is what the key of a title says: that is a title of this file. A title found only by the text
            // (its canonical id, which any file of the same text has) is this file's when it says so: its plan names the file it was cut from. One that does
            // not (an unsplit title, a title of an earlier version) is not known to be, and is left alone: another book that happens to read the same is not replaced.
            val ofFile = listOfNotNull(foundation.publications.findOutline(publicationKeyFor(importId))?.localChapterUrl()) +
                splitTitles.filter { title -> title.publication.key == publicationKeyFor(importId + title.importIdSuffix) }.map { it.publication.localChapterUrl() }
            val ofText = canonical?.let { base ->
                splitTitles.filter { title -> title.fileOrigin == importId && title.publication.key == publicationKeyFor(base + title.importIdSuffix) }
                    .map { it.publication.localChapterUrl() }
            }.orEmpty()
            (ofFile + ofText).filterNotNull().filter(library.isInLibrary).distinct().takeIf { it.isNotEmpty() }?.let { encoding to it }
        }.toMap()
        return ImportedReadings(urls, baseIds.toList())
    }

    /** The titles of the readings of a file the library holds ([importedReadings]): their chapter URLs by reading, and the import ids they are held under. */
    private class ImportedReadings(val urls: Map<LocalTextEncoding, List<String>>, val baseImportIds: List<String>)

    private fun hintOf(encoding: LocalTextEncoding): TextEncodingHint = when (encoding) {
        LocalTextEncoding.GB18030 -> TextEncodingHint.GB18030
        LocalTextEncoding.BIG5 -> TextEncodingHint.BIG5
        LocalTextEncoding.UTF_8 -> TextEncodingHint.UTF_8
    }

    /**
     * The import id [plan] is applied to for a file read as [resolved] (null for text read back from the store).
     * Normally the id of the file itself. A title the background conversion made of an unsplit one has the id of
     * its canonical text instead ([baseImportIdOfText]; the converted title cannot know the bytes of the file it
     * came from, which differ from the canonical text in line endings, a byte order mark or an encoding), so the
     * same file imported again with that cut must find that title and not make a second one.
     */
    fun baseImportIdFor(
        resolved: ResolvedText?,
        fileImportId: String,
        plan: TextSplitPlan,
        isInLibrary: (chapterUrl: String) -> Boolean,
    ): String =
        if (resolved == null) fileImportId else baseImportIdFor(baseImportIdOfText(resolved.decoded.text), fileImportId, plan, isInLibrary, large = false)

    /**
     * [baseImportIdFor] when the id of the canonical text ([baseImportIdOfText], or [baseImportIdOfTextDigest]) is known; [large] is for
     * a text too large to hold, whose plan is in its id the large way. The title of the exact file ([fileImportId]: its digest and encoding)
     * is the one imported again whenever the library holds it; only without it does a title that carries the canonical text's id
     * stand for the file. A title that left the library is neither: it is not a title to go back to, and the file then has its own id.
     */
    fun baseImportIdFor(
        ofText: String,
        fileImportId: String,
        plan: TextSplitPlan,
        isInLibrary: (chapterUrl: String) -> Boolean,
        large: Boolean,
    ): String {
        if (ofText == fileImportId) return fileImportId
        fun held(base: String): Boolean {
            val id = if (large) plan.largeImportId(base) else plan.splitImportId(base)
            return foundation.publications.findOutline(publicationKeyFor(id))?.localChapterUrl()?.let(isInLibrary) == true
        }
        return if (!held(fileImportId) && held(ofText)) ofText else fileImportId
    }

    /**
     * The plan the library already holds for the file whose own import ids are [baseImportIds] (the id of the file first: its digest and
     * encoding; then the id of the canonical text a converted title has), so that importing the file again (or after a restore that brought its
     * title without its body) is the same publication, cut the same way, whatever the detector would make of the text now. The
     * title must be in the library ([isInLibrary]: a title that left it is not a title to go back to). [large] picks a text
     * too large to hold ([isLargeTextPlanVersion]) or one that is not; the stored plan of the other kind is no match. The first of
     * [baseImportIds] that has a title wins (the exact file before the normalised text, so two files that differ only in line endings keep
     * their own books); among the titles of one id, one without its body ([lacksBody]: the restored one is the one that needs the file)
     * comes first, then the lowest key. The choice does not depend on the order the store lists its titles in. When several titles remain
     * that way (the same file cut by two plans), the choice is this one and the others are not touched; the answer carries the id it was found under,
     * so that staging goes to that very title ([StoredTextPlan.baseImportId]) and does not look again. Null when there is none.
     */
    fun storedSplitPlan(
        baseImportIds: () -> List<String>,
        large: Boolean,
        isInLibrary: (chapterUrl: String) -> Boolean,
        lacksBody: (PublicationKey) -> Boolean = { false },
    ): StoredTextPlan? {
        val stored = foundation.publications.allOutlines().mapNotNull { publication ->
            val acquisition = publication.acquisitions.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalText }
            val plan = acquisition?.splitPlanJson?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }
            plan?.takeIf { isLargeTextPlanVersion(it.detectorVersion) == large && (large || it.chapters.size >= 2) }
                ?.takeIf { publication.localChapterUrl()?.let(isInLibrary) == true }
                ?.let { StoredPlan(publication.key, it, if (large) it.largeImportId("") else it.splitImportId("")) }
        }
        if (stored.isEmpty()) return null
        return baseImportIds().firstNotNullOfOrNull { base ->
            stored.filter { it.key == publicationKeyFor(base + it.importIdSuffix) }
                .sortedWith(compareBy<StoredPlan> { !lacksBody(it.key) }.thenBy { it.key.value })
                .firstOrNull()?.let { StoredTextPlan(it.plan, base, it.key) }
        }
    }

    /**
     * A line for every title of the store that is the file of one of [baseImportIds] as a text, unsplit or cut by any plan it stores, sorted: its key
     * (which has its plan in it), whether it is in the library ([isInLibrary]) and whether it lacks its body ([lacksBody]). What [storedSplitPlan] and
     * the lookups beside it choose from, in full, so that a change of any title they could choose is a change of this.
     */
    fun describeHeld(baseImportIds: List<String>, isInLibrary: (chapterUrl: String) -> Boolean, lacksBody: (PublicationKey) -> Boolean): String =
        foundation.publications.allOutlines().mapNotNull { publication ->
            val acquisition = publication.acquisitions.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalText } ?: return@mapNotNull null
            val suffix = planSuffixOf(acquisition.splitPlanJson)
            val ofFile = baseImportIds.any { base ->
                publication.key == publicationKeyFor(base) || suffix.isNotEmpty() && publication.key == publicationKeyFor(base + suffix)
            }
            if (!ofFile) return@mapNotNull null
            val member = if (publication.localChapterUrl()?.let(isInLibrary) == true) "+" else "-"
            "${publication.key.value}$member${if (lacksBody(publication.key)) "!" else ""}"
        }.sorted().joinToString(",")

    private class StoredPlan(val key: PublicationKey, val plan: TextSplitPlan, val importIdSuffix: String)

    /** A stored split local TXT, and what its plan adds to the import id of the file it was cut from. */
    private class SplitLocalText(val publication: Publication, val importIdSuffix: String, val fileOrigin: String?)

    private fun splitLocalTexts(): List<SplitLocalText> = foundation.publications.allOutlines().mapNotNull { publication ->
        val acquisition = publication.acquisitions.singleOrNull()
            ?.takeIf { it.origin == AcquisitionOrigin.LocalText && it.units.size > 1 }
        val plan = acquisition?.splitPlanJson?.let { json -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull() }
        // The empty base id leaves just what the plan adds: "#split-v1:<digest>".
        plan?.let { SplitLocalText(publication, it.splitImportId(""), it.fileOrigin) }
    }

    /**
     * Every reading of a file read plainly as Unicode without a choice, when the library has it
     * in another reading: the one the user corrected it to (GBK text that is also valid UTF-8,
     * say). Asking then keeps that reading ([dev.shinsou.kmp.contract.KeepImportedTextEncoding])
     * or lets the user choose, instead of bringing the wrong reading back. Null otherwise.
     */
    private fun readingsBesideImported(
        decoding: TextDecoding,
        choice: LocalTextEncoding?,
        chosen: LocalTextEncoding,
        imported: Set<LocalTextEncoding>,
    ): LegacyTextReadings? = if (choice == null && imported.any { it != chosen }) {
        decoding.decodeEveryReading().legacy
    } else {
        null
    }

    /**
     * The user should choose: no reading is clearly likelier, the library has another reading, or
     * it has this one and the reading is not plainly Unicode (asking is how a wrong one is fixed).
     */
    private fun LegacyTextReadings.isUnclear(chosen: LocalTextEncoding, imported: Set<LocalTextEncoding>): Boolean =
        !confident || imported.any { it != chosen } || imported.isNotEmpty() && chosen != LocalTextEncoding.UTF_8

    private fun importIdOf(unicodeImportId: String, encoding: LocalTextEncoding): String = when (encoding) {
        LocalTextEncoding.UTF_8 -> unicodeImportId
        LocalTextEncoding.GB18030,
        LocalTextEncoding.BIG5,
        -> "$unicodeImportId:${encoding.name.lowercase()}"
    }

    private fun TextDecodingOutcome.asReading(): TextReading = TextReading(
        encoding = decoded.sourceEncoding,
        legacy = (this as? TextDecodingOutcome.Legacy)?.let { LegacyTextReadings(it.candidates, it.confident, it.recommended) },
    )

    private fun LargeTextOutcome.asReading(): TextReading = TextReading(
        encoding = decoded.encoding,
        legacy = legacy?.let { LegacyTextReadings(it.candidates, it.confident, it.recommended) },
    )

    /** A legacy encoding as itself; any Unicode encoding as [LocalTextEncoding.UTF_8], one identity. */
    private fun SourceTextEncoding.toLocalTextEncoding(): LocalTextEncoding = when (this) {
        SourceTextEncoding.GB18030 -> LocalTextEncoding.GB18030
        SourceTextEncoding.BIG5 -> LocalTextEncoding.BIG5
        SourceTextEncoding.UTF_8,
        SourceTextEncoding.UTF_16_LE,
        SourceTextEncoding.UTF_16_BE,
        -> LocalTextEncoding.UTF_8
    }

}
