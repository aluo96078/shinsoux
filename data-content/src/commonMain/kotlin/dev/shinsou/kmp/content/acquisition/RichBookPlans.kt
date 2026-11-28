package dev.shinsou.kmp.content.acquisition

/**
 * The split plan the text outline detector ([detectTextOutline], which is not changed) makes of the book's plain
 * text, as a plan of the rich text: the chapter starts are mapped from [RichBook.projectedText] to [RichBook.text], so a
 * picture line before a heading stays in the chapter before it. This is the detector source of [planRichOutline]
 * (which then moves a start back over the pictures of its own title page); for a book S10 would take, it cuts at the
 * same lines.
 *
 * For a book too large to hold ([RichBookContent.isLarge]) the outline is the one the large-text rules make
 * ([detectLargeTextOutline], docs/architecture/0011 section 3.3): a limit on the headings it takes, and sections as long as the
 * text needs for about 8,000 chapters when it has none.
 */
public fun RichBookContent.detectorSplitPlan(cancellationCheckpoint: () -> Unit = {}): TextSplitPlan =
    detectorSplitPlanOf(this, cancellationCheckpoint)

internal fun detectorSplitPlanOf(book: RichBookContent, cancellationCheckpoint: () -> Unit): TextSplitPlan {
    val plain = book.projectedText
    val outline = if (book.isLarge) {
        detectLargeTextOutline(plain, cancellationCheckpoint = cancellationCheckpoint)
    } else {
        detectTextOutline(plain, cancellationCheckpoint = cancellationCheckpoint)
    }
    val plainPlan = TextSplitPlan.fromOutline(outline, plain)
    val chapters = plainPlan.chapters.mapIndexed { index, chapter ->
        chapter.copy(startUtf16 = if (index == 0) 0 else lineStartOf(book.text, book.canonicalOffset(chapter.startUtf16)))
    }
    return TextSplitPlan(plainPlan.detectorVersion, chapters, plainPlan.userAdjusted)
}

/** The start of the line of [text] that holds [offset] (text an insertion put before the first character of a line belongs to that line). */
private fun lineStartOf(text: CharSequence, offset: Int): Int = if (offset <= 0) 0 else text.lastIndexOf('\n', offset - 1) + 1
