package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * One accept this device owes. It is written down **before** the accept is sent ([work] null until the server answered): a lost
 * answer or a closed screen leaves it behind, and a cycle sends the accept again (the server repeats it) and finishes the local
 * write. It belongs to one **account** ([identity]: server and user, not the login): a sign-in of the same account again keeps it, any other account
 * drops it.
 */
@Serializable
internal data class PendingAccept(val shareId: String, val identity: String, val work: WireWork? = null)

/**
 * Accepted shares whose library record this device still has to write (an encrypted account's library is not the server's to
 * write). The list is persisted; every sync cycle completes what is pending, after its pull. Only the cycle lock holder may call
 * these.
 */
internal class SyncPendingAccepts(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val clocks: SyncClockKeeper,
    private val puller: SyncPuller,
) {
    private val store = context.store
    private val serializer = ListSerializer(PendingAccept.serializer())

    /** The account that is signed in: server and user; null when signed out. Another login of the same account is the same account. */
    fun identity(): String? {
        val url = store.meta(META_SERVER_URL)
        val user = store.meta(META_USER_ID)
        return if (url == null || user == null) null else "$url|$user"
    }

    /** Entries an earlier build wrote carry the login generation as a third part; the account is the first two. */
    fun pending(): List<PendingAccept> =
        store.meta(META_PENDING_ACCEPTS)?.let { runCatching { SyncWireJson.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()
            .map { it.copy(identity = it.identity.split('|').take(ACCOUNT_PARTS).joinToString("|")) }

    private fun save(list: List<PendingAccept>) {
        store.setMeta(META_PENDING_ACCEPTS, if (list.isEmpty()) null else SyncWireJson.encodeToString(serializer, list))
    }

    /** Writes the accept down before it is sent. [identity] is the sign-in the request is made under. */
    fun add(shareId: String, identity: String) {
        val current = pending()
        if (current.none { it.shareId == shareId && it.identity == identity }) save(current + PendingAccept(shareId, identity))
    }

    /** The server answered: [work] is what to write, or null when the server added it to the library itself (nothing to do). */
    fun answered(shareId: String, identity: String, work: WireWork?) {
        save(
            pending().mapNotNull { entry ->
                when {
                    entry.shareId != shareId || entry.identity != identity -> entry
                    work == null -> null
                    else -> entry.copy(work = work)
                }
            },
        )
    }

    /**
     * Finishes the pending accepts of the current sign-in (anything else is dropped), after a pull: an entry the server has not
     * answered yet gets its accept sent again; a title that is in the library gets no field written, only one that is not gets
     * its default fields.
     */
    suspend fun complete(): Boolean {
        val current = identity()
        val all = pending()
        val list = all.filter { it.identity == current }
        if (list.size != all.size) save(list)
        val url = context.baseUrl
        var wrote = false
        for (entry in list) {
            val work = entry.work ?: acceptAgain(url, entry)
            if (work != null) {
                addMissing(work)
                answered(entry.shareId, entry.identity, null)
                wrote = true
            }
        }
        if (wrote) projectWrites()
        return wrote
    }

    private suspend fun projectWrites() {
        try {
            puller.applyUnapplied(force = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (logged: Exception) {
            // The records are stored and marked unapplied; the next cycle projects them.
            Log.warn("Sync", logged) { "Adding the accepted work to the library failed; the next sync cycle retries" }
        }
    }

    /** Sends the accept again. The work to write, or null when there is nothing to write (done by the server, or gone for good). */
    private suspend fun acceptAgain(url: String, entry: PendingAccept): WireWork? {
        val share = try {
            tokens.authed { context.api.answerShare(url, it, entry.shareId, "accept") }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SyncApiException) {
            // A refusal that will not change (the share is gone) ends the entry; anything else is retried by the next cycle.
            if (failure.status in CLIENT_ERRORS && !failure.isTransient && !failure.isUnauthorized) answered(entry.shareId, entry.identity, null)
            null
        }
        if (share?.addedToLibrary == true) answered(entry.shareId, entry.identity, null)
        return share?.work?.takeIf { !share.addedToLibrary }
    }

    private fun addMissing(work: WireWork) {
        val existing = store.loadRecord(SyncKinds.LIBRARY, work.hash)
        if (existing?.state?.isLive == true) return
        val live = LwwMerge.LocalDeleted(false, clocks.nextClock(), dirty = true)
        val fields = existing?.state?.fields.orEmpty() + mapOf(
            "addedAt" to LwwMerge.LocalField(JsonPrimitive(context.nowMillis()), clocks.nextClock(), dirty = true),
            "categoryIds" to LwwMerge.LocalField(JsonArray(emptyList()), clocks.nextClock(), dirty = true),
        )
        store.saveRecord(
            StoredRecord(
                kind = SyncKinds.LIBRARY,
                key = work.hash,
                workHash = work.hash,
                workJson = SyncWireJson.encodeToString(WireWork.serializer(), work),
                state = LwwMerge.LocalState(fields = fields, deleted = live, cleared = existing?.state?.cleared),
                seq = existing?.seq ?: 0,
                unapplied = true,
            ),
        )
        clocks.persistClock()
    }

    private companion object {
        const val META_PENDING_ACCEPTS = "pending_accepts"
        const val ACCOUNT_PARTS = 2
        val CLIENT_ERRORS = 400..499
    }
}
