package dev.shinsou.kmp.local

import dev.shinsou.kmp.contract.LocalWorkProgressSession
import dev.shinsou.kmp.contract.localWorkReporter
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

/*
 * How the long work of this package tells the screen where it is (docs/architecture/0011 section 3.8, stage S8).
 *
 * Every pass over a file, every chunk of a decode and every chapter of a publication already calls the cancellation checkpoint it was
 * given. The checkpoint made of a coroutine context ([ImportCheckpoint]) also carries the [LocalWorkProgressSession] of that context's
 * reporter, so a pass reports where it is without a second parameter in each of the signatures between the screen and the pass. A
 * checkpoint that is not one (a test's lambda, the background conversion's) reports to nobody.
 */

/** The cancellation checkpoint of work running in [context], which also carries its progress. */
internal class ImportCheckpoint(private val context: CoroutineContext) : () -> Unit {
    val progress: LocalWorkProgressSession = LocalWorkProgressSession(context.localWorkReporter())

    override fun invoke() {
        context.ensureActive()
    }
}

/** The checkpoint of the work running in [context]: it throws when the work is cancelled, and it reports to the context's reporter. */
internal fun checkpointOf(context: CoroutineContext): () -> Unit = ImportCheckpoint(context)

/** Where the pass that was handed this checkpoint reports; nowhere when the checkpoint is not an [ImportCheckpoint]. */
internal fun (() -> Unit).progressSession(): LocalWorkProgressSession =
    (this as? ImportCheckpoint)?.progress ?: LocalWorkProgressSession.None
