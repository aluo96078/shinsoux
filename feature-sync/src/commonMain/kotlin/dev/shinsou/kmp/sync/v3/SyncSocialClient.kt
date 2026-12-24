package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MAX_REPLY_BODY
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MAX_REPORT_NOTE

/**
 * The account's social calls that need nothing but the session: shares, follows and blocks,
 * reviews, replies and reports. [SyncV3Service] keeps the ones that wait for a sync cycle.
 */
internal class SyncSocialClient(
    context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    /** Throws when the account may not write now (encryption lowered and not confirmed, social features off); asked before every send. */
    private val writeGate: suspend (generation: Long) -> Unit,
) {
    private val api = context.api

    /** A request belongs to the sign-in that was current when the call began (ADR-0015 §11.14.1). */
    private suspend fun <T> bound(block: suspend (String, String) -> T): T = tokens.withGeneration(tokens.currentGeneration, block)

    /** [bound] for a call that writes: [writeGate] is asked inside, so also the retry after a token refresh asks it again. */
    private suspend fun <T> write(block: suspend (String, String) -> T): T {
        val generation = tokens.currentGeneration
        return tokens.withGeneration(generation) { url, token ->
            writeGate(generation)
            block(url, token)
        }
    }

    suspend fun listShares(sent: Boolean, offset: Int, limit: Int): Result<WireSharePage> = runCatchingCancellable {
        bound { url, token -> api.listShares(url, token, sent, offset, limit) }
    }

    /** Received shares still waiting for an answer. */
    suspend fun pendingShares(): Result<Int> = runCatchingCancellable {
        bound { url, token -> api.pendingShares(url, token) }
    }

    suspend fun dismissShare(id: String): Result<WireShare> = runCatchingCancellable {
        write { url, token -> api.answerShare(url, token, id, "dismiss") }
    }

    /** Removes a received share from the inbox, or withdraws one that was sent. */
    suspend fun deleteShare(id: String): Result<Unit> = runCatchingCancellable {
        write { url, token -> api.deleteShare(url, token, id) }
    }

    /** Accounts whose username starts with [query]; a leading `@` is ignored. */
    suspend fun searchUsers(query: String, limit: Int): Result<List<WireUserSummary>> = runCatchingCancellable {
        val q = query.trim().removePrefix("@")
        if (q.isEmpty()) return@runCatchingCancellable emptyList()
        bound { url, token -> api.searchUsers(url, token, q, limit) }
    }

    suspend fun listRelation(relation: SyncRelation, offset: Int, limit: Int): Result<WireUserPage> = runCatchingCancellable {
        bound { url, token -> api.listRelation(url, token, relation.path, offset, limit) }
    }

    suspend fun setFollowing(userId: String, following: Boolean): Result<Unit> = runCatchingCancellable {
        bound { url, token -> api.setRelation(url, token, SyncRelation.Following.path, userId, following) }
    }

    /** Blocking also removes follows in both directions and dismisses that account's open shares. */
    suspend fun setBlocked(userId: String, blocked: Boolean): Result<Unit> = runCatchingCancellable {
        bound { url, token -> api.setRelation(url, token, SyncRelation.Blocks.path, userId, blocked) }
    }

    /** Who may share with this account: `everyone`, `following` or `nobody`. */
    suspend fun receiveSharesFrom(): Result<String> = runCatchingCancellable {
        bound { url, token -> api.sharingPreferences(url, token) }.receiveFrom
    }

    suspend fun setReceiveSharesFrom(value: String): Result<String> = runCatchingCancellable {
        bound { url, token -> api.setSharingPreferences(url, token, value) }.receiveFrom
    }

    /** The work page: average rating, review count and the caller's own review. 404 when the server does not know the work. */
    suspend fun workPage(workHash: String): Result<WireWorkPage> = runCatchingCancellable {
        bound { url, token -> api.workPage(url, token, workHash) }
    }

    /** [sort] is `newest` or `helpful`. */
    suspend fun listReviews(
        workHash: String,
        sort: String,
        offset: Int,
        limit: Int,
    ): Result<WireReviewPage> = runCatchingCancellable {
        bound { url, token -> api.listReviews(url, token, workHash, sort, offset, limit) }
    }

    suspend fun deleteReview(workHash: String): Result<Unit> = runCatchingCancellable {
        write { url, token -> api.deleteReview(url, token, workHash) }
    }

    /** Idempotent: sets or clears the caller's "helpful" vote and returns the current count. */
    suspend fun setHelpful(reviewId: String, helpful: Boolean): Result<WireVote> = runCatchingCancellable {
        write { url, token -> api.setHelpful(url, token, reviewId, helpful) }
    }

    suspend fun listReplies(reviewId: String, offset: Int, limit: Int): Result<WireReplyPage> = runCatchingCancellable {
        bound { url, token -> api.listReplies(url, token, reviewId, offset, limit) }
    }

    suspend fun writeReply(reviewId: String, body: String): Result<WireReply> = runCatchingCancellable {
        write { url, token -> api.createReply(url, token, reviewId, body.trim().take(MAX_REPLY_BODY)) }
    }

    suspend fun deleteReply(replyId: String): Result<Unit> = runCatchingCancellable {
        write { url, token -> api.deleteReply(url, token, replyId) }
    }

    /** [reason] is `spam`, `harassment`, `spoiler`, `illegal` or `other`. */
    suspend fun reportReview(reviewId: String, reason: String, note: String): Result<WireReport> = runCatchingCancellable {
        val text = note.trim().take(MAX_REPORT_NOTE).ifEmpty { null }
        write { url, token -> api.report(url, token, "reviews", reviewId, WireReportInput(reason, text)) }
    }

    suspend fun reportReply(replyId: String, reason: String, note: String): Result<WireReport> = runCatchingCancellable {
        val text = note.trim().take(MAX_REPORT_NOTE).ifEmpty { null }
        write { url, token -> api.report(url, token, "replies", replyId, WireReportInput(reason, text)) }
    }
}
