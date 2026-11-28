package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.TextSplitTooLargeException
import dev.shinsou.kmp.contract.LocalTextEncoding
import dev.shinsou.kmp.contract.LocalTextEncodingQuestion
import dev.shinsou.kmp.contract.LocalTextSplitChoice
import dev.shinsou.kmp.contract.LocalTextSplitQuestion
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Lets the import lock go while a question waits for the user (docs/architecture/0011 section 8.11): the import holds the lock, and a person
 * can take minutes to answer, which would stall the background conversion and every other import. [open] runs [block] without the lock and takes it back
 * before it returns or throws (a cancellation does not skip that: the caller's own release of the lock is then the one that balances).
 */
internal interface ImportLockGap {
    suspend fun <T> open(block: suspend () -> T): T
}

/** The gap of [lock], which the caller holds; none while [canRelease] says the import has written something a stranger could meet. */
internal class MutexLockGap(private val lock: Mutex, private val canRelease: () -> Boolean = { true }) : ImportLockGap {
    override suspend fun <T> open(block: suspend () -> T): T {
        if (!canRelease()) return block()
        lock.unlock()
        try {
            return block()
        } finally {
            withContext(NonCancellable) { lock.lock() }
        }
    }
}

/** The user cancelled the import in the split preview: it rolls back and returns nothing; it is no failure. */
internal class LocalImportCancelledByUser : Exception("The user cancelled the import")

/** What one document's import came to ([result]) and whether the user answered "the rest automatically" for it ([applyToRest]). */
internal class LocalTextImportAnswer<out T : Any>(val result: T, val applyToRest: Boolean)

/**
 * The questions an import of one TXT asks the user, in order: its encoding when it is unclear (the
 * user may skip the file), then, when [chooseSplit] is given and the text would be split into chapters,
 * how to split it (the user may cancel the import; in a batch only that book, which the batch skips). Each is asked before anything is written;
 * the answers are kept for the later attempts, and the text, decoded once, for all of them
 * ([LocalResolvedTextCache]). Without [chooseSplit] nobody is asked about the split. The object serves a whole batch: once the user
 * answers a split question with [LocalTextSplitChoice.applyToRest] ([applyingToRest]), no later book is asked about, and an EPUB is still
 * staged as rich text by its default plan ([LocalTextSplitRequest.preferRich]).
 */
internal class LocalTextImportQuestions(
    private val chooseEncoding: suspend (LocalTextEncodingQuestion) -> LocalTextEncoding?,
    private val alwaysChooseEncoding: Boolean,
    private val chooseSplit: (suspend (LocalTextSplitQuestion) -> LocalTextSplitChoice?)?,
    /** Whether a file the library holds already is imported as the title it is, not by the default ([LocalTextSplitRequest.reuseHeld]): a batch's way. */
    private val reuseHeldChoice: Boolean = false,
    /** The questions are those of a batch: each says so ([LocalTextSplitQuestion.offersApplyToRest]), so that the user can answer for the rest. */
    private val inBatch: Boolean = false,
) {
    /** The user answered "the rest automatically": the books after that one are imported without a question. */
    private var applyingToRest = false

    /**
     * Makes the user's "the rest automatically" ([LocalTextImportAnswer.applyToRest]) the batch's way from the next book on. The caller does it once
     * the book is in for good (its supersede finalisation written), not when its attempt returns: a book that fails afterwards is rolled back and
     * must not decide the rest (docs/reports/0013 section 9.L).
     */
    fun applyToRestFrom(answer: LocalTextImportAnswer<*>) {
        if (answer.applyToRest) applyingToRest = true
    }

    /** What one import of one document has been told so far. */
    private class Round(askAlways: Boolean) {
        var request = LocalTextEncodingRequest(askAlways = askAlways)
        var plan: TextSplitPlan? = null
        var keepEpubLayout = false
        var upgrade = false

        /** The user answered "the rest automatically" for this book: it becomes the batch's way once this book is imported for good, not before (its plan may not fit, its finalisation may fail). */
        var applyToRest = false
        var askedEncoding = false

        /** What the library held of the file when the split answer was asked for ([LocalTextSplitChoiceRequired.heldState]); the answer holds only against it. */
        var answeredAgainst: String? = null
        var staleAnswers = 0
        var splitAsks = 0
        var rejectedPlans = 0
        val cache = LocalResolvedTextCache()
        val epubCache = LocalEpubReadingCache()

        /** What the library held when the answer now in force was asked for; null while there is no answer. */
        fun answerBasis(): String? = answeredAgainst.takeIf { plan != null || keepEpubLayout || upgrade }

        /** The answer is no longer good (the library changed the titles of the file while it was given): it is dropped, and the import goes on from what the library holds now. */
        fun dropStaleAnswer(stale: LocalTextSplitAnswerStale) {
            if (++staleAnswers >= MAX_SPLIT_ASKS) throw LocalContentImportException("The chapter split was asked about too many times.", stale)
            plan = null
            keepEpubLayout = false
            upgrade = false
            // "The rest automatically" was part of the answer that went stale: it decides nothing for the books after this one.
            applyToRest = false
            answeredAgainst = null
        }
    }

    /**
     * Runs [attempt] with the answers so far, asking whatever it needs and running it again; its result,
     * or null when the user skips the file. Throws [LocalImportCancelledByUser] when they cancel.
     */
    suspend fun <T : Any> run(
        documentName: String,
        lockGap: ImportLockGap? = null,
        attempt: suspend (LocalTextEncodingRequest, TextSplitPlan?, LocalTextSplitRequest) -> T,
    ): LocalTextImportAnswer<T>? {
        val round = Round(alwaysChooseEncoding)
        try {
            val result = runRound(documentName, round, lockGap, attempt) ?: return null
            // What the user answered for the rest travels with the result: the caller applies it when the book is really in ([applyToRestFrom]).
            return LocalTextImportAnswer(result, round.applyToRest)
        } finally {
            // A large text's scratch files, and those of a large EPUB's book, live as long as the import of its document.
            round.cache.close()
            round.epubCache.close()
        }
    }

    private suspend fun <T : Any> runRound(
        documentName: String,
        round: Round,
        lockGap: ImportLockGap?,
        attempt: suspend (LocalTextEncodingRequest, TextSplitPlan?, LocalTextSplitRequest) -> T,
    ): T? {
        while (true) {
            val split = LocalTextSplitRequest(
                ask = chooseSplit != null && !applyingToRest && round.plan == null && !round.keepEpubLayout && !round.upgrade,
                previousPlanTooLarge = round.rejectedPlans > 0,
                textCache = round.cache,
                keepEpubLayout = round.keepEpubLayout,
                epubCache = round.epubCache,
                upgrade = round.upgrade,
                reuseHeld = reuseHeldChoice,
                preferRich = applyingToRest,
                answeredAgainst = round.answerBasis(),
            )
            try {
                return attempt(round.request, round.plan, split)
            } catch (required: LocalTextEncodingChoiceRequired) {
                if (round.askedEncoding) throw required
                round.askedEncoding = true
                round.request = LocalTextEncodingRequest((lockGap.around { chooseEncoding(required.question) }) ?: return null)
            } catch (required: LocalTextSplitChoiceRequired) {
                takeSplitAnswer(required.question, documentName, round, lockGap)
                round.answeredAgainst = required.heldState
            } catch (stale: LocalTextSplitAnswerStale) {
                round.dropStaleAnswer(stale)
            } catch (tooLarge: TextSplitTooLargeException) {
                // The user's plan does not fit the library: ask again, saying so, a few times.
                if (round.plan == null || ++round.rejectedPlans >= MAX_SPLIT_ASKS) throw tooLarge.asFailure(documentName)
                round.plan = null
                // The default plan the user applied to the rest does not fit either: this book is asked about again, and the rest is not decided yet.
                round.applyToRest = false
            }
        }
    }

    /** Asks [question] and keeps the answer in [round]: the plan to import with, that the EPUB keeps its layout, or that a held text is upgraded. */
    private suspend fun takeSplitAnswer(question: LocalTextSplitQuestion, documentName: String, round: Round, lockGap: ImportLockGap?) {
        val answer = askSplit(question, round, lockGap)
        // Each answer sets it afresh: a later one that does not say "the rest" takes back an earlier one that did.
        round.applyToRest = answer.applyToRest && inBatch
        // The user keeps the EPUB's layout (offered for every EPUB, the only way for one that needs it): it imports as an EPUB.
        round.keepEpubLayout = answer.keepEpubLayout && question.offersEpubLayout
        // The user upgrades the plain text the library holds of this EPUB: there is no plan to read.
        round.upgrade = answer.upgradeToRichText && question.offersUpgrade
        round.plan = if (round.keepEpubLayout || round.upgrade) null else parsePlan(documentName, answer)
    }

    private suspend fun askSplit(question: LocalTextSplitQuestion, round: Round, lockGap: ImportLockGap?): LocalTextSplitChoice {
        val asker = checkNotNull(chooseSplit) { "A split question needs somebody to ask" }
        if (++round.splitAsks > MAX_SPLIT_ASKS) throw LocalContentImportException("The chapter split was asked about too many times.")
        val asked = if (inBatch) question.copy(offersApplyToRest = true) else question
        return lockGap.around { asker(asked) } ?: throw LocalImportCancelledByUser()
    }

    private fun parsePlan(documentName: String, choice: LocalTextSplitChoice): TextSplitPlan =
        try {
            TextSplitPlan.fromCanonicalJson(choice.planJson)
        } catch (invalid: IllegalArgumentException) {
            throw LocalContentImportException("The chapter split chosen for “$documentName” is not valid.", invalid)
        }

    private fun TextSplitTooLargeException.asFailure(documentName: String) =
        LocalContentImportException("The chapter split of “$documentName” does not fit the library: $message", this, LocalImportFailureReason.FILE_TOO_LARGE)

    private suspend fun <T> ImportLockGap?.around(block: suspend () -> T): T = if (this == null) block() else open(block)

    private companion object {
        /** How many times one TXT's split is asked about: the first time, and again when the user's plan did not fit. */
        const val MAX_SPLIT_ASKS: Int = 4
    }
}
