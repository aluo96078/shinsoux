package dev.shinsou.kmp.contract

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import dev.shinsou.kmp.domain.model.ReaderImageTransform

// R4-1 (docs/architecture/0006): host contracts shared by the plugin, local and UI layers.

/** Immutable random-access picker result; large files need not live in the Kotlin heap. */
public interface ImportedDocumentSource {
    public val byteSize: Long
    /** Returns exactly [byteCount] bytes or throws when the provider changed/truncated. */
    public fun read(offset: Long, byteCount: Int): ByteArray

    /**
     * Releases what [read] kept open (a file handle or descriptor) once the import is over. A
     * source may keep one open for the whole import instead of reopening the file for every read.
     */
    public fun close(): Unit = Unit
}

public class ImportedDocument(
    public val name: String,
    public val source: ImportedDocumentSource,
) {
    public constructor(name: String, contents: ByteArray) : this(name, ByteArrayImportedDocumentSource(contents))

    public val byteSize: Long get() = source.byteSize

    /** See [ImportedDocumentSource.close]; never throws. */
    public fun close() {
        try {
            source.close()
        } catch (_: Exception) {
            // Closing a read-only source loses nothing.
        }
    }

    /** Compatibility materialization for bounded images, text and legacy callers. */
    public val contents: ByteArray
        get() {
            require(byteSize <= Int.MAX_VALUE.toLong()) { "Imported document cannot fit in memory" }
            val output = ByteArray(byteSize.toInt())
            var offset = 0
            while (offset < output.size) {
                val count = minOf(IMPORTED_DOCUMENT_READ_CHUNK_BYTES, output.size - offset)
                val chunk = source.read(offset.toLong(), count)
                require(chunk.size == count) { "Imported document source returned a truncated read" }
                chunk.copyInto(output, offset)
                offset += count
            }
            return output
        }
}

private class ByteArrayImportedDocumentSource(
    private val bytes: ByteArray,
) : ImportedDocumentSource {
    override val byteSize: Long get() = bytes.size.toLong()

    override fun read(offset: Long, byteCount: Int): ByteArray {
        require(offset in 0..bytes.size.toLong() && byteCount >= 0 &&
            byteCount.toLong() <= bytes.size.toLong() - offset) {
            "Imported document source read is out of bounds"
        }
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + byteCount)
    }
}

private const val IMPORTED_DOCUMENT_READ_CHUNK_BYTES: Int = 64 * 1024

/** One title [ContentCallbacks.importLocalDocuments] added to the built-in local source. */
public data class LocalImportResult(
    val mangaId: Long,
    val chapterId: Long,
    val title: String,
    val pageCount: Int,
    /**
     * Chapters of a rich EPUB text (docs/architecture/0010) whose layout was cut down to fit the store: they keep their
     * blocks and pictures and lose styles, links, anchors and tables. 0 for every other title.
     */
    val layoutDegradedChapters: Int = 0,
    /** Chapters of a rich EPUB text that have no layout at all and read as plain text. */
    val layoutlessChapters: Int = 0,
    /** The book as a whole lost some layout (objects, anchors or spans beyond the limits of the extraction). */
    val bookLayoutDegraded: Boolean = false,
) {
    /** Whether any layout was lost to the limits of the store, which the user is to be told. */
    val layoutDegraded: Boolean get() = layoutDegradedChapters > 0 || layoutlessChapters > 0 || bookLayoutDegraded
}

/** Why an entry of a batch import was left out without being imported. */
public enum class LocalImportSkipReason {
    /** A file of a type the library does not import (DOCX, 7z, PDF...). */
    UNSUPPORTED_TYPE,

    /** An archive inside an archive: not unpacked. */
    NESTED_ARCHIVE,

    /** The user chose to skip the file (the question about its text encoding). */
    USER_SKIPPED,

    /** A short TXT next to the pictures of a comic archive: taken for its note (a readme, a credit page), not imported as a book. */
    NOTE_TEXT,

    /** A file of an archive whose entry is at fault (a symbolic link, data overlapping another's, a header that disagrees with the archive's directory, a path the archive has twice). */
    INVALID_ENTRY,

    /** The file is a title this batch has imported already (the same file twice, or two files that are the same book): it is not counted again. */
    DUPLICATE,
}

/**
 * The code page the names of the entries of a ZIP are read in (docs/architecture/0011 section 8.2). [AUTO] reads a name as UTF-8 when it is
 * valid UTF-8 and otherwise guesses among GBK/Big5 and CP437; the others are the user's choice when the guess was wrong, and apply to every name
 * of the archive that is not flagged as UTF-8 by its own header.
 */
public enum class ZipNameEncoding { AUTO, UTF_8, GBK, BIG5, SHIFT_JIS, CP437 }

/** A book of a batch import that was not imported: [name] (for a book inside an archive, `archive › path`) and why ([error], shown in the user's language by the screen). */
public class LocalImportFailure(public val name: String, public val error: Throwable)

/** An entry of a batch import that was left out ([LocalImportSkipReason]). */
public class LocalImportSkipped(public val name: String, public val reason: LocalImportSkipReason)

/**
 * What a batch import ([ContentCallbacks.importLocalBatch]) did, filled in as it goes: the caller keeps it, so it still has what was done
 * when the import is cancelled half way (the books done stay in the library). Written by the import, one book at a time; read by the caller
 * once the import has ended.
 */
public class LocalBatchImportLog {
    @kotlin.concurrent.Volatile
    public var imported: List<LocalImportResult> = emptyList()
        private set

    @kotlin.concurrent.Volatile
    public var failed: List<LocalImportFailure> = emptyList()
        private set

    @kotlin.concurrent.Volatile
    public var skipped: List<LocalImportSkipped> = emptyList()
        private set

    /** How many books the batch has, once the selection is read (0 before). */
    @kotlin.concurrent.Volatile
    public var total: Int = 0
        private set

    public fun recordTotal(count: Int) {
        total = count
    }

    public fun recordImported(results: List<LocalImportResult>) {
        imported = imported + results
    }

    /** Which entry of the batch each imported title came from ("archive › path inside it" for a book of a ZIP, the file name for a file), by title id. */
    @kotlin.concurrent.Volatile
    public var importedFrom: Map<Long, String> = emptyMap()
        private set

    public fun recordImportedFrom(results: List<LocalImportResult>, entryName: String) {
        importedFrom = importedFrom + results.associate { it.mangaId to entryName }
    }

    public fun recordFailed(failure: LocalImportFailure) {
        failed = failed + failure
    }

    public fun recordSkipped(entry: LocalImportSkipped) {
        skipped = skipped + entry
    }

    /**
     * Keeps only the imported titles [stillThere] says are in the library: a later book of the batch can replace an earlier one (the same TXT
     * read in another encoding), and the summary counts what the library has, not what was written on the way.
     */
    public fun retainImported(stillThere: (LocalImportResult) -> Boolean) {
        imported = imported.filter(stillThere)
        importedFrom = importedFrom.filterKeys { id -> imported.any { it.mangaId == id } }
    }

    /** Whether some ZIP of the batch had non-ASCII names the archive does not say are UTF-8 (read by a guessed code page): the summary then offers to read them as another. */
    @kotlin.concurrent.Volatile
    public var legacyNames: Boolean = false
        private set

    /** The encoding the names of the ZIPs of this batch were read with ([ZipNameEncoding.AUTO] unless the user chose). */
    @kotlin.concurrent.Volatile
    public var nameEncoding: ZipNameEncoding = ZipNameEncoding.AUTO
        private set

    public fun recordNameEncoding(encoding: ZipNameEncoding) {
        nameEncoding = encoding
    }

    public fun recordLegacyNames() {
        legacyNames = true
    }

    /** Whether the names of some ZIP were not even valid UTF-8, so a code page was really guessed for them (the summary is then shown even for a single book). */
    @kotlin.concurrent.Volatile
    public var guessedNames: Boolean = false
        private set

    public fun recordGuessedNames() {
        guessedNames = true
    }
}

/** An encoding the user can choose for a TXT import. */
public enum class LocalTextEncoding {
    /** Simplified Chinese (GB18030, a superset of GBK and GB2312). */
    GB18030,

    /** Traditional Chinese. */
    BIG5,

    /** Unicode: a file that is valid UTF-8 but may also be legacy Chinese text. */
    UTF_8,
}

/** One reading of a TXT import: its encoding and the start of the text it gives. */
public data class LocalTextEncodingCandidate(
    val encoding: LocalTextEncoding,
    val preview: String,
)

/**
 * A TXT file reads as valid text in more than one encoding and the import cannot tell which is
 * right, the file is already in the library, or the user asked to choose: the user chooses. The message quotes
 * the user's file name and text, so it is shown, never logged.
 */
public data class LocalTextEncodingQuestion(
    val documentName: String,
    val candidates: List<LocalTextEncodingCandidate>,
    val recommended: LocalTextEncoding,
    /** Encodings this file is already imported in. Choosing another replaces those titles. */
    val imported: List<LocalTextEncoding>,
)

/** Keeps a reading already in the library, else takes the likelier one: never replaces a title. */
public val KeepImportedTextEncoding: suspend (LocalTextEncodingQuestion) -> LocalTextEncoding? =
    { question -> question.imported.firstOrNull() ?: question.recommended }

/** Why a chapter of a [LocalTextSplitQuestion] deserves a second look. */
public enum class LocalTextSplitSuspicion {
    OUT_OF_ORDER,
    DUPLICATE,
    TOO_SHORT,
    TOO_LONG,
    LOW_CONFIDENCE,
}

/** What a [LocalTextSplitEntry] is: a heading line, the text before the first heading, or a section cut by size. */
public enum class LocalTextSplitKind {
    HEADING,
    LEADING,
    PART,
}

/**
 * One chapter the import detected in a TXT: it starts at [startUtf16] (a line start of the decoded
 * text) and ends where the next one starts. [title] is blank for [LocalTextSplitKind.LEADING] and
 * [LocalTextSplitKind.PART] entries, which the UI names itself. [contextBefore] and [contextAfter]
 * are a few characters of the line before the chapter and of the line after its heading, so the
 * user can judge the heading.
 */
public data class LocalTextSplitEntry(
    val startUtf16: Int,
    val title: String,
    val kind: LocalTextSplitKind,
    val partNumber: Int?,
    val volumeTitle: String?,
    val suspicions: Set<LocalTextSplitSuspicion>,
    val contextBefore: String,
    val contextAfter: String,
)

/**
 * Where the chapters of a [LocalTextSplitQuestion] come from (docs/architecture/0010 section 3.8): the text outline
 * detector (every TXT), or, for an EPUB read as rich text, the book's own navigation or its heading elements.
 */
public enum class LocalTextSplitSource {
    DETECTOR,
    NAVIGATION,
    HEADINGS,
}

/** The chapters another [LocalTextSplitSource] makes of the same text, which the preview offers instead of the detected ones. */
public data class LocalTextSplitAlternative(
    val source: LocalTextSplitSource,
    val entries: List<LocalTextSplitEntry>,
)

/** How an EPUB is read as text (docs/architecture/0010 section 3.9), which tells the import preview its shape. */
public enum class LocalEpubReadingClass {
    /** Nothing a plain text would lose. */
    TEXT,

    /** Pictures, tables, ruby, vertical writing and the like, kept perhaps approximately; [LocalTextSplitQuestion.approximations] says which. */
    RICH,

    /** The book has to be read in its own layout ([LocalTextSplitQuestion.layoutReason]). */
    LAYOUT_REQUIRED,
}

/** Why a book has to be read in its own EPUB layout. */
public enum class LocalEpubLayoutReason {
    FIXED_LAYOUT,
    IMAGE_DOMINANT,
    MEDIA_DOMINANT,
    SCRIPTED,
    UNREADABLE_DOCUMENT,
    EMPTY,
    TOO_LARGE,
    EXTRACTION_FAILED,
    LARGE_BOOK,
}

/** What a rich EPUB text shows only approximately. */
public enum class LocalEpubApproximationKind {
    TABLE_GRID,
    TABLE_CARDS,
    VECTOR_GRAPHIC,
    MEDIA_PLACEHOLDER,
    MATH_AS_TEXT,
    INLINE_PICTURE_DROPPED,
    VERTICAL_LEFT_TO_RIGHT,
    HORIZONTAL_BLOCK_IN_VERTICAL,
    VERTICAL_BLOCK_IN_HORIZONTAL,
    BIDIRECTIONAL_TEXT,
}

/** [count] things of [kind] in a book that its rich text shows only approximately. */
public data class LocalEpubApproximation(val kind: LocalEpubApproximationKind, val count: Int)

/** The starts of the sections a text has when it is cut by size alone, about [sectionChars] each. */
public data class LocalTextSizeSplit(val sectionChars: Int, val starts: List<Int>)

/**
 * A TXT would be imported as several chapters and the user may adjust that first: the import asks
 * before it writes anything. The question quotes the user's file name and text, so it is shown,
 * never logged. It holds no copy of the text: only where the chapters start and a few characters
 * around each.
 */
public data class LocalTextSplitQuestion(
    val documentName: String,
    /** The length of the decoded text in UTF-16 units; the last chapter ends here. */
    val textLength: Int,
    /** The chapters the detector found, in order; the first starts at 0. */
    val detected: List<LocalTextSplitEntry>,
    /** The text cut by size, for each section length the user can choose. */
    val sizeSplits: List<LocalTextSizeSplit>,
    val detectorVersion: Int,
    /** The plan the user confirmed last time does not fit what the library can store: say so. */
    val previousPlanTooLarge: Boolean = false,
    /**
     * The text is that of an EPUB that holds nothing but text (docs/architecture/0009 section 3.10): the
     * user chooses between reading it as a text, cut as this question says, and keeping the EPUB with its layout.
     */
    val offersEpubLayout: Boolean = false,
    /** Where [detected] comes from; a TXT is always cut by the detector. */
    val source: LocalTextSplitSource = LocalTextSplitSource.DETECTOR,
    /** The chapters of the other sources that can cut this text, to choose instead of [detected]. */
    val alternatives: List<LocalTextSplitAlternative> = emptyList(),
    /** How the EPUB the question is about reads as text; null for a TXT (docs/architecture/0010 section 3.9). */
    val readingClass: LocalEpubReadingClass? = null,
    /** What a [LocalEpubReadingClass.RICH] book shows only approximately. */
    val approximations: List<LocalEpubApproximation> = emptyList(),
    /** Why a [LocalEpubReadingClass.LAYOUT_REQUIRED] book cannot be read as text. */
    val layoutReason: LocalEpubLayoutReason? = null,
    /** The book is written vertically: as text it is shown vertically, which the reading settings can change. */
    val verticalWriting: Boolean = false,
    /**
     * The library holds this very file as a text of an earlier version (docs/architecture/0010 section 3.10): the user may
     * upgrade it to rich text ([LocalTextSplitChoice.upgradeToRichText]) or cancel; there is no chapter split to adjust.
     */
    val offersUpgrade: Boolean = false,
    /**
     * The text is too large to hold in memory (docs/architecture/0011): it is cut by the large-text rules, so no choice makes it one
     * chapter, only chapters of at most a size (the "one chapter" choice is then "cut by size only").
     */
    val largeText: Boolean = false,
    /**
     * The plan the library already holds for this very file (canonical JSON), which [detected] shows: confirming the preview without
     * an edit answers with exactly this plan (its flags and titles included), not one made again from the rows, so the book stays
     * the same publication. Null when the library holds none.
     */
    val storedPlanJson: String? = null,
    /**
     * The title the chapters of [detected] were found under ([dev.shinsou.kmp.content.acquisition.TextSplitPlan.titleHint]): a plan the user
     * edits keeps it, so the book can be cut again, or found on another device, with the same evidence.
     */
    val titleHint: String? = null,
    /**
     * The question is asked in a batch import (docs/architecture/0011 section 8.11): the preview offers one more answer, "the rest automatically"
     * ([LocalTextSplitChoice.applyToRest]). Always false for a single import.
     */
    val offersApplyToRest: Boolean = false,
)

/**
 * The user's answer to a [LocalTextSplitQuestion]: the split plan to import with, as its canonical
 * JSON (the plan type belongs to the content layer, which this module does not depend on). With
 * [keepEpubLayout] (only for a question that [LocalTextSplitQuestion.offersEpubLayout]) the plan is
 * not used: the EPUB is imported as an EPUB.
 */
public data class LocalTextSplitChoice(
    val planJson: String,
    val keepEpubLayout: Boolean = false,
    /** The answer to a question that [LocalTextSplitQuestion.offersUpgrade]: the held text becomes rich text; the plan is not used. */
    val upgradeToRichText: Boolean = false,
    /**
     * Only for a question that [LocalTextSplitQuestion.offersApplyToRest]: this book is imported by [planJson] (the default plan), and every book of
     * the batch after it is imported without being asked, by its default plan (an EPUB as rich text unless it has to keep its layout).
     */
    val applyToRest: Boolean = false,
)

/**
 * What re-splitting a local TXT into other chapters did ([ContentCallbacks.resplitLocalText],
 * docs/architecture/0009 section 3.6). [mangaId] is the title that holds the chapters now: another
 * one than the title that was split, unless [changed] is false (the chosen split is the current one).
 */
public data class LocalResplitResult(
    val mangaId: Long,
    val changed: Boolean,
    val chapterCount: Int,
    /** Reading positions carried over to the new chapters, and those that could not be placed. */
    val progressMapped: Int = 0,
    val progressUnmapped: Int = 0,
    val chaptersMarkedRead: Int = 0,
    val bookmarksMapped: Int = 0,
    /** Highlights and notes moved to a new chapter, and those that cross a chapter border (they stay on the old title). */
    val annotationsMapped: Int = 0,
    val annotationsUnmapped: Int = 0,
    /** Of [progressMapped], the positions of an EPUB that could only be placed at the start of their document. */
    val progressApproximated: Int = 0,
)

/** What the menu of a local title can do with how it is read (docs/architecture/0010 sections 3.10 and 3.11). */
public enum class LocalBookTextAction {
    /** An EPUB title that can be read as rich text ([ContentCallbacks.convertLocalEpubToText]). */
    READ_AS_RICH_TEXT,

    /** A text an earlier version made of an EPUB, whose EPUB the content store still holds ([ContentCallbacks.upgradeLocalTextToRich]). */
    UPGRADE_TO_RICH_TEXT,

    /** A rich text of an EPUB the content store still holds ([ContentCallbacks.revertLocalRichToEpub]). */
    BACK_TO_EPUB_LAYOUT,
}

/**
 * Background upkeep of the local library the host runs by itself (docs/architecture/0009 section 3.6):
 * the conversion of single-chapter TXT titles to chapters. The UI tells it what is open and shows its notice.
 */
public interface LocalLibraryMaintenance {
    /** How many titles the background conversion has converted and nobody was told about yet. */
    public val convertedTitles: kotlinx.coroutines.flow.StateFlow<Int>

    /** The notice was shown. */
    public fun acknowledgeConvertedTitles()

    /**
     * The titles open in the reader right now ([provider] is asked each time a title is about to
     * be converted): those wait for the next pass, since their reading position would be written
     * to the title that goes out of the library.
     */
    public fun setOpenTitles(provider: () -> Set<Long>)

    /**
     * Where this upkeep writes the library; the shell runs its own store actions on it, so the two never
     * write at once. Null: the upkeep brings its own.
     */
    public val libraryWriteDispatcher: kotlinx.coroutines.CoroutineDispatcher?
        get() = null
}

/** Network/source operations needed by detail, updates, downloads, and the reader. */
public interface ContentCallbacks {
    /** Copies selected image or ZIP-based comic documents into the built-in source 0. */
    @Suppress("LongParameterList") // Every parameter but the documents has a default; a call names the ones it sets.
    public suspend fun importLocalDocuments(
        documents: List<ImportedDocument>,
        /** Explicit opt-in for rights-allowed TXT/EPUB bodies; ordinary import remains device-only. */
        syncContentBodies: Boolean = false,
        /**
         * Runs each library write of the import (a title's short content commit together with its
         * Manga/Chapter rows, or their rollback) where the app orders its store writes. Parsing
         * and hashing stay outside, so a large import does not hold up the writes queued behind it.
         */
        writeLibrary: suspend (suspend () -> Unit) -> Unit = { it() },
        /**
         * Asks which encoding a TXT is in ([LocalTextEncodingQuestion]); null skips that file.
         * Called outside [writeLibrary], and it may wait for the user.
         */
        chooseTextEncoding: suspend (LocalTextEncodingQuestion) -> LocalTextEncoding? = KeepImportedTextEncoding,
        /**
         * The user asked to choose the encoding: [chooseTextEncoding] is asked for every TXT
         * without a byte order mark that has more than one valid reading (UTF-8, GB18030, Big5),
         * also where the import would be sure. Detection cannot tell every legacy text from valid
         * UTF-8, and the picked file is not kept, so this is how a wrong reading is corrected:
         * importing the file again and choosing replaces the title it has.
         */
        alwaysChooseTextEncoding: Boolean = false,
        /**
         * Asks how a TXT that would become several chapters is split ([LocalTextSplitQuestion]),
         * after its encoding is settled and before anything is written. Null returns cancel the
         * whole import: nothing is kept, not even the titles of earlier files of the same call.
         * Called outside [writeLibrary], and it may wait for the user. Without it (the default) a
         * TXT is split by the detected chapters without asking, which is what sync and restore want.
         */
        chooseTextSplit: (suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice?)? = null,
    ): List<LocalImportResult> = emptyList()

    /**
     * Imports the [documents] one book after another as one work (docs/architecture/0011 section 8): each TXT, EPUB and CBZ is a book, each
     * ZIP is unpacked into the TXT and EPUB books it holds (or taken as a comic when it holds only pictures), and the pictures picked loose make
     * one comic, as in [importLocalDocuments]. A book that fails or is skipped does not stop the others; each book that is done is kept, and
     * cancelling the work (or the process ending) keeps those and takes back only the book it was in. A TXT or EPUB is asked about as in
     * [importLocalDocuments] when [chooseTextSplit] is given (cancelling the question skips only that book; an answer with
     * [LocalTextSplitChoice.applyToRest] stops the questions for the books after it); without it a TXT is cut by the chapters the detector
     * finds and an EPUB is not converted to rich text. What happened to each book is in [log], which the caller reads when the
     * import ends, however it ends. The other parameters are those of [importLocalDocuments].
     */
    @Suppress("LongParameterList") // Every parameter but the documents and the log has a default; a call names the ones it sets.
    public suspend fun importLocalBatch(
        documents: List<ImportedDocument>,
        log: LocalBatchImportLog,
        syncContentBodies: Boolean = false,
        writeLibrary: suspend (suspend () -> Unit) -> Unit = { it() },
        chooseTextEncoding: suspend (LocalTextEncodingQuestion) -> LocalTextEncoding? = KeepImportedTextEncoding,
        alwaysChooseTextEncoding: Boolean = false,
        zipNameEncoding: ZipNameEncoding = ZipNameEncoding.AUTO,
        chooseTextSplit: (suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice?)? = null,
    ) {
        documents.forEach(ImportedDocument::close)
    }

    /**
     * Whether [mangaId] is a local TXT title whose chapters can be cut again ([resplitLocalText]), or
     * an EPUB imported as one unit whose navigation gives chapters ([resplitLocalEpub]).
     */
    public suspend fun canResplitLocalText(mangaId: Long): Boolean = false

    /**
     * Cuts the local EPUB title [mangaId], imported as one unit, into the chapters of its navigation
     * (docs/architecture/0009 section 3.7): the title is replaced by a new one that carries its reading
     * state over, as [resplitLocalText] does. Null when [mangaId] is not such an EPUB or its navigation
     * gives fewer than two chapters. There is nothing to choose, so there is no question.
     */
    public suspend fun resplitLocalEpub(
        mangaId: Long,
        writeLibrary: suspend (suspend () -> Unit) -> Unit = { it() },
    ): LocalResplitResult? = null

    /**
     * Whether [mangaId] is a local EPUB title that can be read as (rich) text instead (docs/architecture/0010
     * section 3.11), which [convertLocalEpubToText] does.
     */
    public suspend fun canConvertLocalEpubToText(mangaId: Long): Boolean = false

    /**
     * The question for reading the local EPUB title [mangaId] as a text, prefilled with the chapters its
     * text is cut into; null when the title is not an EPUB that can be read as text.
     */
    public suspend fun localEpubTextSplitQuestion(mangaId: Long): LocalTextSplitQuestion? = null

    /**
     * What the menu of the local title [mangaId] offers to change how it is read (docs/architecture/0010): reading an
     * EPUB as rich text, upgrading a text of an earlier version, or going back to the EPUB's layout; null for any other title.
     */
    public suspend fun localBookTextAction(mangaId: Long): LocalBookTextAction? = null

    /**
     * Why the local EPUB title [mangaId] cannot be read as rich text, when that is known without reading it (docs/architecture/0011
     * stage S8): the menu then shows the entry disabled, with the reason, instead of offering what the reading would refuse. Null for a
     * title that can be (or whose answer is only known by reading it), and for any title that is not such an EPUB.
     */
    public suspend fun localRichTextBlocker(mangaId: Long): LocalEpubLayoutReason? = null

    /**
     * The question about cutting [mangaId] again ([localTextSplitQuestion], [localEpubTextSplitQuestion]) was dismissed or answered with no
     * cut: what was kept for its answer (a large book read into a scratch file; docs/architecture/0011 stage S8) is released and deleted.
     * An answer takes it, a timeout and a kill release it too; calling this when nothing is kept does nothing.
     */
    public suspend fun discardSplitQuestion(mangaId: Long) {}

    /**
     * Whether the local title [mangaId] is in the library without the body of one of its chapters (a backup left it out because it
     * did not fit; docs/architecture/0011 section 3.9): it opens nothing until its original file is imported again.
     */
    public suspend fun localBookNeedsReimport(mangaId: Long): Boolean = false

    /**
     * How many bytes an import that did not finish (cancelled, killed, crashed) left in the content store: the chapters it had written,
     * which importing the same file again takes over (docs/architecture/0011 section 3.8). Zero when there is none.
     */
    public suspend fun interruptedImportBytes(): Long = 0L

    /** Gives up the interrupted imports: what [interruptedImportBytes] counts is removed. Returns the bytes it freed. */
    public suspend fun discardInterruptedImports(): Long = 0L

    /**
     * Replaces the text [mangaId], which an earlier version made of an EPUB, by the rich text of that EPUB, which the content
     * store still holds: the cut the title has is kept, the reading state carried over exactly. Null when [mangaId] has no such EPUB.
     */
    public suspend fun upgradeLocalTextToRich(
        mangaId: Long,
        writeLibrary: suspend (suspend () -> Unit) -> Unit = { it() },
    ): LocalResplitResult? = null

    /**
     * Replaces the rich text [mangaId] by the EPUB it was made of, which stays in the content store: the reading position is
     * carried over approximately. Null when [mangaId] is not such a rich text.
     */
    public suspend fun revertLocalRichToEpub(
        mangaId: Long,
        writeLibrary: suspend (suspend () -> Unit) -> Unit = { it() },
    ): LocalResplitResult? = null

    /**
     * Replaces the local EPUB title [mangaId] by its text cut as [choice] says, carrying the reading state
     * over as [resplitLocalText] does; null when [mangaId] is not an EPUB of plain text. The EPUB
     * stays in the content store, out of the library. [writeLibrary] is [importLocalDocuments]'s.
     */
    public suspend fun convertLocalEpubToText(
        mangaId: Long,
        choice: LocalTextSplitChoice,
        writeLibrary: suspend (suspend () -> Unit) -> Unit = { it() },
    ): LocalResplitResult? = null

    /**
     * The question for cutting the local TXT title [mangaId] into other chapters, prefilled with
     * the chapters it has now (the detected ones for a title that was never split); null when the
     * title is not a local TXT.
     */
    public suspend fun localTextSplitQuestion(mangaId: Long): LocalTextSplitQuestion? = null

    /**
     * Cuts the local TXT title [mangaId] as [choice] says. The title is replaced by a new one that
     * carries its reading state over; null when [mangaId] is not a local TXT. [writeLibrary] is
     * [importLocalDocuments]'s.
     */
    public suspend fun resplitLocalText(
        mangaId: Long,
        choice: LocalTextSplitChoice,
        writeLibrary: suspend (suspend () -> Unit) -> Unit = { it() },
    ): LocalResplitResult? = null

    public suspend fun refreshLibrary(mangaIds: Set<Long>)

    public suspend fun refreshManga(mangaId: Long)

    /** Resolves a persisted source-relative manga URL into the canonical external URL. */
    public suspend fun resolveMangaOriginalUrl(mangaId: Long): String?

    /** Resolves a persisted chapter URL into a safe HTTP(S) URL suitable for an external browser. */
    public suspend fun resolveChapterOriginalUrl(mangaId: Long, chapterId: Long): String?

    public suspend fun loadReaderChapter(mangaId: Long, chapterId: Long): ReaderChapter

    public suspend fun enqueueDownload(mangaId: Long, chapterId: Long)

    public suspend fun retryDownload(itemId: String)

    public suspend fun removeDownload(itemId: String)

    /** Removes a queue entry unless it finished downloading by the time the removal runs. */
    public suspend fun removeUnfinishedDownload(itemId: String): Unit = removeDownload(itemId)

    public suspend fun reorderDownloads(orderedIds: List<String>)

    public suspend fun clearCompletedDownloads()

    public suspend fun pauseDownloads(paused: Boolean)

    /** Whether the chapter download queue is paused as a whole. */
    public val downloadsPaused: StateFlow<Boolean>

    public companion object {
        public val None: ContentCallbacks = EmptyContentCallbacks()
    }
}

/**
 * A host without network sources: nothing to refresh, read or download. The interface members
 * carry no defaults (R4-2, docs/architecture/0006) so a production implementation cannot leave
 * one out by accident; [ContentCallbacks.None] and test fakes extend this class instead.
 */
public open class EmptyContentCallbacks : ContentCallbacks {
    override suspend fun refreshLibrary(mangaIds: Set<Long>): Unit = Unit
    override suspend fun refreshManga(mangaId: Long): Unit = Unit
    override suspend fun resolveMangaOriginalUrl(mangaId: Long): String? = null
    override suspend fun resolveChapterOriginalUrl(mangaId: Long, chapterId: Long): String? = null
    override suspend fun loadReaderChapter(mangaId: Long, chapterId: Long): ReaderChapter = ReaderChapter()
    override suspend fun enqueueDownload(mangaId: Long, chapterId: Long): Unit = Unit
    override suspend fun retryDownload(itemId: String): Unit = Unit
    override suspend fun removeDownload(itemId: String): Unit = Unit
    override suspend fun reorderDownloads(orderedIds: List<String>): Unit = Unit
    override suspend fun clearCompletedDownloads(): Unit = Unit
    override suspend fun pauseDownloads(paused: Boolean): Unit = Unit
    override val downloadsPaused: StateFlow<Boolean> = MutableStateFlow(false)
}

public data class ReaderChapter(
    val pages: List<ReaderPage> = emptyList(),
    val referer: String? = null,
    val sourceHeaders: Map<String, String> = emptyMap(),
    /** Typed text/EPUB/image session; protected sessions must never be downgraded to legacy pages. */
    val typedSession: TypedReaderContentSession? = null,
)

public data class ReaderPage(
    val index: Int,
    val imageUrl: String = "",
    /** Host-fetched bytes for plugin-controlled remote content; Coil never sees the remote URL. */
    val imageBytes: ByteArray? = null,
    val headers: Map<String, String> = emptyMap(),
    val local: Boolean = false,
    val imageTransform: ReaderImageTransform? = null,
    /** Encoded height of a local [imageUrl] page, read once so [imageTransform] needs no full-size decode. */
    val imageNaturalHeight: Int? = null,
    /**
     * Resolves viewer HTML only when this page is about to be displayed. Large galleries can
     * therefore open without fetching hundreds of viewer pages up front. The returned page must
     * contain a final image URL and no further resolver.
     */
    val imageResolver: (suspend () -> ReaderPage)? = null,
    /** Display-only request URL (fragment stripped) for developer-mode diagnostics; never fetched. */
    val diagnosticUrl: String? = null,
)

/** Display-only URL for diagnostics: drops the `#...` fragment, which can carry request headers. */
public fun diagnosticUrl(url: String?): String? =
    url?.substringBefore('#')?.trim()?.takeIf(String::isNotEmpty)
