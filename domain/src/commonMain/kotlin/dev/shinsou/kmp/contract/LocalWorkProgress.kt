package dev.shinsou.kmp.contract

import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/*
 * Progress of the long-running local work (docs/architecture/0011 section 3.8, stage S8): an import of a large TXT or EPUB, the
 * maintenance of a book (re-splitting, reading an EPUB as rich text, upgrading, going back to the EPUB layout) and the backup and
 * restore of the content store. The work itself is in the content layers; the screens only see these values.
 *
 * How the two meet: the screen puts a [LocalWorkReporterContext] into the coroutine context it runs the work in, and the work reads
 * it where it already checks for cancellation (the checkpoint every chunk calls). Nothing about a work's signature changes, and a work
 * run without a reporter (a test, sync, the background conversion) reports to nobody.
 */

/** What kind of work is running: it names the work in the screen and in the notification. */
public enum class LocalWorkKind {
    IMPORT,
    RESPLIT,
    READ_AS_RICH_TEXT,
    UPGRADE_TO_RICH_TEXT,
    BACK_TO_EPUB_LAYOUT,
    BACKUP,
    RESTORE,
}

/** The stage of the work; each has its own name in the user's language. */
public enum class LocalWorkPhase {
    /** Looking at the file, making room for it. */
    PREPARING,

    /** Reading the file through (its digest, what each reading of it is). */
    READING_FILE,

    /** Decoding the text into the scratch file. */
    DECODING_TEXT,

    /** Finding the chapters of the text. */
    FINDING_CHAPTERS,

    /** Checking an EPUB (its entries, whether it can be read as text). */
    CHECKING_BOOK,

    /** Extracting the text and the layout of an EPUB. */
    EXTRACTING_TEXT,

    /** Writing the chapters (or the entries) into the library. */
    SAVING_CHAPTERS,

    /** The last short step: the commit. */
    FINISHING,

    /** Collecting what goes into a backup. */
    CREATING_BACKUP,

    /** Writing the backup file. */
    WRITING_BACKUP,

    /** Putting a backup back. */
    RESTORING_BACKUP,
}

/** What the numbers of a [LocalWorkProgress] count. */
public enum class LocalWorkUnit {
    /** Nothing is known: the stage is shown without a number. */
    NONE,
    BYTES,
    CHAPTERS,
    ITEMS,
}

/**
 * Where a work is. [done] of [total] in [unit] within [phase]; [total] is 0 when it is not known. [resumedChapters] is how many
 * chapters of this run an earlier, interrupted import of the same file had written already (section 3.8): the screen says the import
 * goes on from where it was.
 */
public data class LocalWorkProgress(
    val phase: LocalWorkPhase,
    val unit: LocalWorkUnit = LocalWorkUnit.NONE,
    val done: Long = 0L,
    val total: Long = 0L,
    val resumedChapters: Int = 0,
    /**
     * Which book of a batch import this is ([batchIndex] of [batchTotal], from 1; both 0 outside a batch) and its [batchName]: the screen says
     * "book 2 of 7: name" and shows [phase]/[done] as that book's own progress. Stamped on every report of the book by [BatchLocalWorkReporter].
     */
    val batchIndex: Int = 0,
    val batchTotal: Int = 0,
    val batchName: String? = null,
) {
    /** 0..1, or null when there is no total to measure against. */
    public val fraction: Float?
        get() = if (unit == LocalWorkUnit.NONE || total <= 0L) null else (done.coerceIn(0L, total).toDouble() / total).toFloat()
}

/** Whoever shows the progress; called from the thread the work runs on, so it must be cheap and thread-safe. */
public fun interface LocalWorkReporter {
    public fun report(progress: LocalWorkProgress)

    /**
     * The work is about to do what cannot be undone or stopped half way (a restore's one commit): from here it cannot be cancelled. False
     * when the user has asked to cancel already, and then the work must stop (throw a cancellation) instead; true otherwise, and the
     * screen no longer offers a cancel. Without a screen nothing can cancel, so the answer is true.
     */
    public fun enterPointOfNoReturn(): Boolean = true

    public companion object {
        public val None: LocalWorkReporter = LocalWorkReporter { }
    }
}

/**
 * The reporter of one book of a batch import: what the work reports of the book is stamped with the book's place ([LocalWorkProgress.batchIndex] of
 * [batchTotal], [name]) before it goes to [inner]. The batch runs each of its books with this in its context, so the work itself never knows it is
 * one of several.
 */
public class BatchLocalWorkReporter(
    private val inner: LocalWorkReporter,
    private val index: Int,
    private val total: Int,
    private val name: String,
) : LocalWorkReporter {
    override fun report(progress: LocalWorkProgress) {
        inner.report(progress.copy(batchIndex = index, batchTotal = total, batchName = name))
    }

    override fun enterPointOfNoReturn(): Boolean = inner.enterPointOfNoReturn()

    /** Tells the screen the book has begun, before the work has reported anything of it. */
    public fun begin() {
        report(LocalWorkProgress(LocalWorkPhase.PREPARING))
    }
}

/** The coroutine context element the screen hands the work: where to report. */
public class LocalWorkReporterContext(public val reporter: LocalWorkReporter) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<LocalWorkReporterContext>
}

/** The reporter of the work running in this context; one that reports to nobody when there is none. */
public fun CoroutineContext.localWorkReporter(): LocalWorkReporter = this[LocalWorkReporterContext]?.reporter ?: LocalWorkReporter.None

/**
 * The reporting side of one work: it keeps the stage the work is in, so a pass over a file only says how far it is, and a number
 * never leaps back inside a stage. Written by the thread of the work.
 */
public class LocalWorkProgressSession(private val reporter: LocalWorkReporter) {
    @Volatile
    private var phase: LocalWorkPhase = LocalWorkPhase.PREPARING

    @Volatile
    private var unit: LocalWorkUnit = LocalWorkUnit.NONE

    @Volatile
    private var total: Long = 0L

    @Volatile
    private var done: Long = 0L

    @Volatile
    private var resumed: Int = 0

    private var published: Long = 0L

    /** Whether anything listens; a work that would measure something only for the screen skips it when nobody does. */
    public val isListening: Boolean get() = reporter !== LocalWorkReporter.None

    /** The work enters [phase]; [unit] and [total] say what its numbers will count (unknown: [LocalWorkUnit.NONE]). */
    public fun phase(phase: LocalWorkPhase, unit: LocalWorkUnit = LocalWorkUnit.NONE, total: Long = 0L) {
        this.phase = phase
        this.unit = unit
        this.total = total
        this.done = 0L
        this.published = 0L
        publish()
    }

    /** [done] of the current stage's total is behind; ignored when it is not further than before. */
    public fun advance(done: Long) {
        if (done <= this.done && this.unit != LocalWorkUnit.NONE) return
        this.done = done
        publish()
    }

    /**
     * [bytes] more of the current stage were read. A pass reads in chunks of kilobytes, so only a quarter of a mebibyte of them, or the
     * end of the stage, is published; a stage that counts something else ignores it.
     */
    public fun addBytes(bytes: Long) {
        if (unit != LocalWorkUnit.BYTES) return
        val next = if (total > 0L) minOf(done + bytes, total) else done + bytes
        done = next
        if (next - published >= PUBLISH_EVERY_BYTES || (total in 1..next)) {
            published = next
            publish()
        }
    }

    /** The current stage's total turns out to be [total] (known only once a pass has started). */
    public fun total(total: Long) {
        this.total = total
        publish()
    }

    /** The work reaches its point of no return ([LocalWorkReporter.enterPointOfNoReturn]); false: stop, it was cancelled. */
    public fun pointOfNoReturn(): Boolean = reporter.enterPointOfNoReturn()

    /** [chapters] of this run were written by an earlier import of the same file. */
    public fun resumed(chapters: Int) {
        if (chapters == resumed) return
        resumed = chapters
        publish()
    }

    private fun publish() {
        reporter.report(LocalWorkProgress(phase, unit, done, total, resumed))
    }

    public companion object {
        private const val PUBLISH_EVERY_BYTES: Long = 256L * 1024L

        /** A session nobody listens to. */
        public val None: LocalWorkProgressSession = LocalWorkProgressSession(LocalWorkReporter.None)
    }
}
