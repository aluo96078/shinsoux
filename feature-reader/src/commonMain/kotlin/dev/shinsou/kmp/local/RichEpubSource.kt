package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.EpubApproximation
import dev.shinsou.kmp.content.acquisition.EpubLayoutRequirement
import dev.shinsou.kmp.content.acquisition.EpubReadingAnalysis
import dev.shinsou.kmp.content.acquisition.EpubReadingClass
import dev.shinsou.kmp.content.acquisition.RichBookContent
import dev.shinsou.kmp.content.acquisition.RichOutlinePlans
import dev.shinsou.kmp.content.acquisition.RichPackagePictures
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.contract.LocalEpubApproximation
import dev.shinsou.kmp.contract.LocalEpubApproximationKind
import dev.shinsou.kmp.contract.LocalEpubLayoutReason
import dev.shinsou.kmp.contract.LocalEpubReadingClass
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import dev.shinsou.kmp.domain.content.RichWritingMode

/** How an EPUB reads as text (docs/architecture/0010 section 3.9): its class, and what the rich text shows only approximately. */
internal class EpubReadingJudgement(val readingClass: EpubReadingClass, val approximations: List<EpubApproximation>)

/**
 * An EPUB read as rich text (docs/architecture/0010) and what publishing it needs: the book ([book]) and the chapter [plans] it
 * can be cut by, and its pictures ([pictures]: those of the archive just read, or those the content store holds of the EPUB
 * version of the same file). [digest] is the SHA-256 of the EPUB file, which the rich import id is made of.
 *
 * A book too large to hold ([RichBookContent.isLarge], docs/architecture/0011 stage S7) is on disk and the source holds a handle to
 * it, not the book. It is closed by whoever made it: the import's reading cache for a book an import read, or the source itself
 * ([close]) for one a maintenance flow read ([owned]).
 */
@Suppress("LongParameterList") // What an EPUB read as text is made of, set once where it is read.
internal class RichEpubSource(
    val digest: String,
    val title: String,
    val book: RichBookContent,
    val judgement: EpubReadingJudgement,
    val plans: RichOutlinePlans,
    /** The pictures of the book, read under the cancellation check of whoever publishes them (an import's attempt ends before a conversion uses its source). */
    val pictures: (cancellationCheckpoint: () -> Unit) -> RichPackagePictures,
    /** What this source has to close when it is done with: the book it read itself (null when somebody else owns it). */
    private val owned: AutoCloseable? = null,
) : AutoCloseable {
    override fun close() {
        owned?.close()
    }

    /** The cut of one chapter, for a book that is not to be split. */
    val singleChapterPlan: TextSplitPlan = TextSplitPlan(
        detectorVersion = 0,
        chapters = listOf(TextSplitChapter(startUtf16 = 0, title = "", kind = TextSplitChapterKind.LEADING)),
    )

    /** This book with the pictures [other] gives: the EPUB version of it the library holds, which has them already. */
    fun withPictures(other: (cancellationCheckpoint: () -> Unit) -> RichPackagePictures): RichEpubSource =
        RichEpubSource(digest, title, book, judgement, plans, other)

    /** This source, which the caller closes (the book it holds was read for it, not by an import that owns it). */
    fun owning(resource: AutoCloseable): RichEpubSource = RichEpubSource(digest, title, book, judgement, plans, pictures, resource)

    /** The question for reading this book as rich text, prefilled with the chapters of its preferred plan. */
    fun question(documentName: String, previousPlanTooLarge: Boolean, cancellationCheckpoint: () -> Unit): LocalTextSplitQuestion =
        buildRichTextSplitQuestion(documentName, book.text, plans, previousPlanTooLarge, cancellationCheckpoint, large = book.isLarge).copy(
            offersEpubLayout = true,
            readingClass = if (judgement.readingClass == EpubReadingClass.TEXT) LocalEpubReadingClass.TEXT else LocalEpubReadingClass.RICH,
            approximations = judgement.approximations.map { LocalEpubApproximation(LocalEpubApproximationKind.valueOf(it.kind.name), it.count) },
            verticalWriting = book.writingMode == RichWritingMode.VERTICAL_RL,
        )
}

/** The rich source an analysis gives: null for a book that has to be read in its own layout. */
internal fun EpubReadingAnalysis.richSource(
    digest: String,
    title: String,
    plans: RichOutlinePlans?,
    pictures: (cancellationCheckpoint: () -> Unit) -> RichPackagePictures,
): RichEpubSource? = when (this) {
    is EpubReadingAnalysis.Readable ->
        RichEpubSource(digest, title, book, EpubReadingJudgement(readingClass, approximations), checkNotNull(plans), pictures)
    is EpubReadingAnalysis.ReadableLarge ->
        RichEpubSource(digest, title, book, EpubReadingJudgement(readingClass, approximations), checkNotNull(plans), pictures)
    is EpubReadingAnalysis.LayoutRequired -> null
}

/** The question shown for a book that has to be read in its own layout: nothing to cut, only the reason and the EPUB. */
internal fun layoutRequiredQuestion(documentName: String, reason: EpubLayoutRequirement): LocalTextSplitQuestion = LocalTextSplitQuestion(
    documentName = documentName,
    textLength = 0,
    detected = emptyList(),
    sizeSplits = emptyList(),
    detectorVersion = 0,
    offersEpubLayout = true,
    readingClass = LocalEpubReadingClass.LAYOUT_REQUIRED,
    layoutReason = LocalEpubLayoutReason.valueOf(reason.name),
)

/** The question shown when the library holds the plain text an earlier version made of this very file: upgrade it, or cancel. */
internal fun upgradeQuestion(documentName: String, textLength: Int): LocalTextSplitQuestion = LocalTextSplitQuestion(
    documentName = documentName,
    textLength = textLength,
    detected = emptyList(),
    sizeSplits = emptyList(),
    detectorVersion = 0,
    offersEpubLayout = false,
    offersUpgrade = true,
)
