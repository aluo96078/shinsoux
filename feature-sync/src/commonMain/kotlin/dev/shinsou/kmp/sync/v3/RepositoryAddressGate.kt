package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.withLock
import dev.shinsou.kmp.network.isCanonicalIpLiteral
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The last question before a repository address goes to the account (docs/architecture/0017 section 9.18): a name that
 * resolves, from where this device is, to an address of the user's own network (a private range, loopback, link-local, the
 * carrier-grade range, a translated or documentation range) is not an address the account may carry, whatever its spelling
 * says. An address written as a number was judged by [isLocalRepositoryHost] already.
 *
 * Asked without holding any lock, once per try of a request for everything the try names. A name that does not resolve in
 * time, resolves to nothing, to too many answers, or to anything that is not an address, is refused for that try and not
 * remembered; one that resolved is remembered for [TTL_MILLIS] (an answer of the user's own network too, so the same batch
 * and the retry after a 401 do not ask again). Nothing here makes a connection.
 */
/** What [RepositoryAddressGate.judged] found: the URLs that may go up, those refused only because no answer came, and whether DNS was waited for. */
internal class GateAnswer(val allowed: Set<String>, val undecided: Set<String>, val waited: Boolean)

internal class RepositoryAddressGate(
    private val resolve: suspend (host: String) -> List<String>,
    private val nowMillis: () -> Long,
    private val hostTimeoutMillis: Long = HOST_TIMEOUT_MILLIS,
    private val batchTimeoutMillis: Long = BATCH_TIMEOUT_MILLIS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val maxInFlight: Int = MAX_IN_FLIGHT,
) {
    private class Verdict(val allowed: Boolean, val expiresAt: Long)

    private val cache = LinkedHashMap<String, Verdict>()
    private val lock = SynchronousLock()

    /**
     * The resolutions in progress, by name, across batches: a name whose lookup has not come back (a blocking resolver cannot be
     * cancelled) is waited for again by the next batch, not asked again. At most [maxInFlight] are in progress or stuck at once: a name
     * that finds no room is not asked and not queued, it is undecided at once (section 9.25).
     */
    private val inFlight = HashMap<String, Deferred<Boolean?>>()

    /** The names the last batches found no room for (bounded, oldest out first): they are admitted before any other name, so none waits for ever. */
    private val skipped = LinkedHashMap<String, Unit>()
    private var rotation = 0

    /** The members of [urls] whose host may be uploaded; an address written as a number is judged here by the same rule as an answer. */
    suspend fun allowed(urls: Set<String>): Set<String> = judged(urls).allowed

    /** [allowed], and which names got no answer this time (so the refusal is not a verdict), and whether it had to wait for DNS. */
    suspend fun judged(urls: Set<String>): GateAnswer {
        val hostOf = urls.associateWith(::repositoryHostOf)
        val names = hostOf.values.filterNotNull().filter(::isName).toSet()
        val (verdicts, waited) = verdictsOf(names)
        val allowed = urls.filterTo(HashSet()) { url ->
            val host = hostOf.getValue(url)
            host != null && if (isName(host)) verdicts[host] == true else isPubliclyRoutableAddress(host)
        }
        val undecided = urls.filterTo(HashSet()) { url -> hostOf.getValue(url)?.let { isName(it) && it !in verdicts } == true }
        return GateAnswer(allowed, undecided, waited)
    }

    /**
     * For each name, in one critical section and in this order: a verdict still valid in the cache, else the lookup already in flight,
     * else a new lookup registered. Nothing can finish, or be registered by another batch, between the three steps, so a name is
     * never asked twice at once and never again right after it was answered.
     */
    private suspend fun verdictsOf(names: Set<String>): Pair<Map<String, Boolean>, Boolean> {
        if (names.isEmpty()) return emptyMap<String, Boolean>() to false
        val now = nowMillis()
        val known = HashMap<String, Boolean>()
        val pending = LinkedHashMap<String, Deferred<Boolean?>>()
        val started = ArrayList<Deferred<Boolean?>>()
        lock.withLock {
            for (name in admissionOrder(names)) {
                val cached = cache[name]?.takeIf { it.expiresAt > now }
                if (cached != null) {
                    known[name] = cached.allowed
                    skipped.remove(name)
                    continue
                }
                val running = inFlight[name] ?: if (inFlight.size < maxInFlight) newLookup(name).also { inFlight[name] = it; started += it } else null
                if (running != null) {
                    pending[name] = running
                    skipped.remove(name)
                } else {
                    // No room: not asked now, asked first by the next batch that names it.
                    skipped.remove(name)
                    skipped[name] = Unit
                    while (skipped.size > MAX_SKIPPED) skipped.remove(skipped.keys.first())
                }
            }
        }
        started.forEach { it.start() } // outside the lock: the body takes it
        if (pending.isNotEmpty()) known += awaitAll(pending)
        return known to pending.isNotEmpty()
    }

    /**
     * The order names are admitted in, inside the lock: the names left out before come first, then the others in name order starting
     * from a point that moves on with every batch, so that with more names than room each of them gets its turn (section 9.26).
     */
    private fun admissionOrder(names: Set<String>): List<String> {
        val first = skipped.keys.filter { it in names }
        val others = names.filter { it !in skipped }.sorted()
        if (others.isEmpty()) return first
        val shift = rotation++ % others.size
        return first + others.drop(shift) + others.take(shift)
    }

    /**
     * Every name is waited for on its own, so the ones that answered in time are used whatever the others do; at the end of the
     * batch's time the names still out have no verdict (they are absent from the result: undecided, refused this time).
     */
    private suspend fun awaitAll(pending: Map<String, Deferred<Boolean?>>): Map<String, Boolean> {
        val results = HashMap<String, Boolean>()
        withTimeoutOrNull(batchTimeoutMillis) {
            coroutineScope {
                for ((name, deferred) in pending) {
                    launch { deferred.await()?.let { verdict -> lock.withLock { results[name] = verdict } } }
                }
            }
        }
        return lock.withLock { HashMap(results) }
    }

    /** A lookup of [name] that has not started: it runs in the gate's own scope, remembers a refusal and leaves [inFlight] when it ends. */
    private fun newLookup(name: String): Deferred<Boolean?> = scope.async(start = CoroutineStart.LAZY) {
        try {
            // Only a refusal is remembered: an allowance is asked again at every upload, since a name can be pointed at a private address at any time.
            answerOf(name)?.also { if (!it) remember(name, it) }
        } finally {
            lock.withLock { inFlight.remove(name) }
        }
    }

    /** True: every answer is a public address; false: one is not; null: no usable answer (not remembered). */
    private suspend fun answerOf(name: String): Boolean? = try {
        withTimeoutOrNull(hostTimeoutMillis) { resolve(name) }?.let(::judge)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun judge(answers: List<String>): Boolean? = when {
        answers.isEmpty() || answers.size > MAX_ANSWERS || !answers.all(::isCanonicalIpLiteral) -> null
        else -> answers.all(::isPubliclyRoutableAddress)
    }

    private fun remember(name: String, allowed: Boolean) {
        lock.withLock {
            cache.remove(name)
            cache[name] = Verdict(allowed, nowMillis() + TTL_MILLIS)
            while (cache.size > CACHE_SIZE) cache.remove(cache.keys.first())
        }
    }

    private fun isName(host: String): Boolean = !host.startsWith("[") && !host.all { it.isDigit() || it == '.' }

    companion object {
        const val HOST_TIMEOUT_MILLIS = 3_000L
        const val BATCH_TIMEOUT_MILLIS = 5_000L
        const val TTL_MILLIS = 60_000L
        const val MAX_IN_FLIGHT = 8
        private const val MAX_ANSWERS = 32
        private const val MAX_SKIPPED = 256
        private const val CACHE_SIZE = 256
    }
}
