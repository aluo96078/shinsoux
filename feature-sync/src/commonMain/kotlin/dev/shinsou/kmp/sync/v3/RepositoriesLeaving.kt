package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.logging.Log
import kotlinx.coroutines.CancellationException

/** The questions "may this repository address leave the device" of a push (docs/architecture/0017 sections 9.18 and 9.19), apart from the service that asks them. */
internal class RepositoriesLeaving(
    private val repositoriesSyncable: suspend (Set<String>) -> Set<String>,
    private val addressGate: RepositoryAddressGate,
    private val gateMemory: RepositoryGateMemory,
) {
    /**
     * Whether each repository this device wants live may leave it right now: https, and accepted by
     * [repositoriesSyncable] (the composition passes "pinned to a publisher"), asked in one call. Asked on every try of a
     * push request, outside any store transaction, as the predicate takes locks of its own. A
     * failure to ask refuses (nothing leaves), and changes no state: the next try asks again.
     */
    suspend fun readGate(candidates: Map<String, RepoWant>): Map<String, Boolean> {
        val live = candidates.filterValues { it == RepoWant.Live }.keys
        val answer = mayLeave(live)
        // A name that got no answer is not in the map: it is neither allowed nor refused, so the last answer the count rests on stays (section 9.24).
        return live.filter { it !in answer.undecided }.associateWith { it in answer.allowed }
    }

    /**
     * Which of [urls] may be in what this device uploads: https and accepted by [repositoriesSyncable] (the
     * composition passes "pinned to a publisher"), all asked in one call so that they are judged by one
     * snapshot of the trust state; then the address each name resolves to, under no lock. The pin is asked again once the
     * addresses are known when the gate had to wait for DNS: a pin released meanwhile must not be sent with. The one answer
     * for repository records, the repository of a package and the repository a work names; a failure to ask refuses all of them.
     */
    suspend fun mayLeave(urls: Set<String>): GateAnswer {
        val candidates = urls.filterTo(HashSet()) { isSyncableRepositoryUrl(it) }
        val answer = if (candidates.isEmpty()) {
            GateAnswer(emptySet(), emptySet(), false)
        } else {
            try {
                val pinned = repositoriesSyncable(candidates).filterTo(HashSet()) { it in candidates }
                val judged = addressGate.judged(pinned)
                val allowed = if (judged.waited && judged.allowed.isNotEmpty()) {
                    repositoriesSyncable(judged.allowed).filterTo(HashSet()) { it in judged.allowed }
                } else {
                    judged.allowed
                }
                GateAnswer(allowed, judged.undecided, judged.waited)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (logged: Exception) {
                Log.warn("Sync", logged) { "Deciding whether repositories may sync failed; they stay on this device for now" }
                GateAnswer(emptySet(), candidates, false)
            }
        }
        gateMemory.note(urls, answer.allowed, answer.undecided)
        return answer
    }
}

/**
 * A repository that can never leave the device as it is written: not https, or a host that is written as a local or private address
 * (section 9.28). Every other refusal (the name resolves to a network that is not public, is not pinned, got no answer) can change.
 */
internal fun isPermanentlyRefused(url: String): Boolean =
    !isSyncableRepositoryUrl(url) ||
        (repositoryHostOf(url)?.let { host -> (host.startsWith("[") || host.all { it.isDigit() || it == '.' }) && !isPubliclyRoutableAddress(host) } ?: true)
