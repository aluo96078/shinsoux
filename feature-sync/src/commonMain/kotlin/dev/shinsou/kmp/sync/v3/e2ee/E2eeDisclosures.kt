package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import dev.shinsou.kmp.sync.v3.SyncV3Context
import dev.shinsou.kmp.sync.v3.WireDisclosure
import dev.shinsou.kmp.sync.v3.WireWork
import kotlin.concurrent.Volatile

/**
 * 盲化帳號的揭露（ADR §5.7）：讓伺服器得知帳號持有哪些作品，好讓分享與評論可以進行；以及「不再詢問」的偏好。
 * 記住這個行程已揭露的作品雜湊，避免重複詢問。
 */
internal class E2eeDisclosures(
    context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    /** Throws when the account may not name a work now (encryption lowered and not confirmed, social features off); asked before every send. */
    private val disclosureGate: suspend (generation: Long) -> Unit,
) {
    private val store = context.store
    private val api = context.api

    /** 登出或換帳號：忘掉這個行程記住的揭露。 */
    fun clear() {
        cache = Cache(-1L, emptySet(), false)
    }

    fun autoConfirm(): Boolean = store.meta(META_AUTO_DISCLOSE) == "1"

    fun setAutoConfirm(enabled: Boolean) {
        store.setMeta(META_AUTO_DISCLOSE, if (enabled) "1" else null)
    }

    /** 偏好屬於帳號，不帶給下一個登入的人。 */
    fun forgetPreference() {
        store.setMeta(META_AUTO_DISCLOSE, null)
    }

    /**
     * What this process knows about the account's disclosures, **for one sign-in** ([generation]): a cache of another sign-in is never read, and a
     * late answer never writes into the cache of the sign-in that replaced it (a write checks the generation, and a read only takes a cache of its own).
     */
    private class Cache(val generation: Long, val hashes: Set<String>, val loaded: Boolean)

    @Volatile private var cache = Cache(-1L, emptySet(), false)

    private fun cacheOf(generation: Long): Cache = cache.takeIf { it.generation == generation } ?: Cache(generation, emptySet(), false)

    private fun requireSignIn(generation: Long) {
        if (tokens.currentGeneration != generation) throw SyncApiException(401, "unauthorized", "The sign-in changed during the disclosure")
    }

    /** [generation]: the sign-in the whole action (the question, this, the share or review) began under; nothing is sent or kept under another. */
    suspend fun disclose(work: WireWork, generation: Long = tokens.currentGeneration) {
        tokens.withGeneration(generation) { url, token ->
            // Inside, so the retry after a token refresh asks again: the state may have changed while the token was refreshed.
            disclosureGate(generation)
            api.discloseWork(url, token, work)
        }
        // An answer that arrives after another sign-in took over is not for the account now signed in.
        if (tokens.currentGeneration == generation) cache = cacheOf(generation).let { Cache(generation, it.hashes + work.hash, it.loaded) }
        requireSignIn(generation)
    }

    suspend fun list(generation: Long = tokens.currentGeneration): List<WireDisclosure> =
        tokens.withGeneration(generation) { url, token -> api.listDisclosures(url, token) }.also { list ->
            if (tokens.currentGeneration == generation) cache = Cache(generation, list.mapTo(HashSet()) { it.work.hash }, true)
        }

    suspend fun withdraw(hash: String) {
        val generation = tokens.currentGeneration
        tokens.withGeneration(generation) { url, token -> api.deleteDisclosure(url, token, hash) }
        if (tokens.currentGeneration == generation) cache = cacheOf(generation).let { Cache(generation, it.hashes - hash, it.loaded) }
    }

    /** 作品已揭露就放行，否則要有使用者確認（[confirm]）才揭露，沒有就丟 [DisclosureRequiredException]。全程只在 [generation] 這個登入之下。 */
    suspend fun ensure(workHash: String, confirm: Boolean, generation: Long, workOf: suspend (String) -> WireWork?) {
        requireSignIn(generation)
        if (workHash in cacheOf(generation).hashes) return
        if (!cacheOf(generation).loaded) {
            runCatchingCancellable { list(generation) }
                .onFailure { Log.warn("Sync", it) { "Reading the disclosures failed; asking for confirmation" } }
            requireSignIn(generation)
            if (workHash in cacheOf(generation).hashes) return
        }
        if (!confirm && !autoConfirm()) throw DisclosureRequiredException(workHash)
        val work = workOf(workHash) ?: throw SyncApiException(0, "unknown_work", "The work is not in this account's library")
        disclose(work, generation)
    }

    private companion object {
        const val META_AUTO_DISCLOSE = "e2ee_auto_disclose"
    }
}
