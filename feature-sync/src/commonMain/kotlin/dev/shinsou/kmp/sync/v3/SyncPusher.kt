package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.DESCRIPTORS_VERSION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.DESCRIPTOR_CHUNK
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MAX_PUSH_BYTES
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MAX_PUSH_CHARS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MAX_PUSH_RECORDS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DESCRIPTORS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DESCRIPTORS_SCAN
import dev.shinsou.kmp.sync.v3.e2ee.E2eeGate
import dev.shinsou.kmp.sync.v3.e2ee.E2eeLimits
import dev.shinsou.kmp.sync.v3.e2ee.E2eeStateMismatchException
import dev.shinsou.kmp.sync.v3.e2ee.Ident
import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import dev.shinsou.kmp.sync.v3.e2ee.WorkDescriptorRules
import dev.shinsou.kmp.sync.v3.e2ee.MAX_SPLIT_REQUESTS
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val REJECT_TOO_LARGE = "too_large"
private const val HTTP_UNPROCESSABLE = 422
private const val HTTP_TOO_LARGE = 413
private const val HTTP_OK = 200

/** How many rounds of one push the repository gate may stop by changing its answer before the push waits for the next cycle. */
private const val MAX_GATE_MOVES = 4

/**
 * The push side: sends promoted records and work descriptors, and records what the server refused.
 *
 * Two designs meet here. Every repository address that a request may name (a `package`'s repository, the repository of a work descriptor, a
 * repository record) is judged by the upload gate of docs/architecture/0017 on the **plaintext**, right before the request is built, and only
 * then is the request sealed for an encrypted account (ADR-0015): encryption and blinded keys never let an address past the gate.
 */
@OptIn(ExperimentalUuidApi::class)
internal class SyncPusher(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val puller: SyncPuller,
    private val clocks: SyncClockKeeper,
    /**
     * Which of the repository URLs may be in what goes up (https and pinned), asked once per try for every URL
     * the try may name, so the answer is one snapshot of the trust state; asked again for every try.
     */
    private val repositoriesMayLeave: suspend (Set<String>) -> GateAnswer,
) {
    private val store = context.store
    private val identity = context.identity
    private val api = context.api
    private val nowMillis = context.nowMillis

    /**
     * Titles synced before this device knew their source (an older app, or the package was
     * installed later) get the source's name, language and repository now, so the web front end can
     * show where a title comes from. Works are sent without records; the server keeps the descriptor
     * (records.md §3). Runs again whenever the installed sources change, tracked by [fingerprint].
     */
    @Suppress("CyclomaticComplexMethod") // The owed descriptors of docs/architecture/0017 under ADR-0015's session and encryption rules; each branch is one of them.
    suspend fun refreshDescriptors(fingerprint: String) {
        // 盲化帳號的作品描述只放在加密的 ident 裡，絕不送明文的 works。
        val gate = context.e2ee.openGate()
        if (gate.cipher?.blinded == true) return
        val works = describableWorks()
        // Every work when the sources changed (the fingerprint on the account is not this one, and no full description of it is half done);
        // otherwise only the works that are owed and due (stored with the account: a name that did not answer, a record that came down for
        // a title this device can describe). A work that is not due is not asked about and not sent: its name is asked again when its
        // backoff ends (section 9.28 of 0017). A full description that had to give up owed entries (the set was full) goes on the next round
        // without resending what it sent: the works that have a repository and no entry are judged again, those with an entry wait for
        // their time, and the works without a repository were sent by the round that began it (section 9.29).
        val now = nowMillis()
        val owed = store.owedEntries()
        val done = store.meta(META_DESCRIPTORS) == fingerprint
        val continuing = !done && store.meta(META_DESCRIPTORS_SCAN) == fingerprint
        val fresh = !done && !continuing
        val todo = when {
            fresh -> works.values.toList()
            else -> works.values.filter { w -> owed[w.hash]?.let { it.nextAt <= now } ?: (continuing && w.repositoryUrl != null) }
        }
        val outcome = HashMap<String, OwedDescriptor?>()
        val plan = DescribePlan(owed, fresh, now)
        try {
            todo.chunked(DESCRIPTOR_CHUNK).forEach { chunk ->
                tokens.withSessionRequest(
                    build = { describedRequest(chunk, plan, outcome, context.pushSince) },
                    send = { url, token, request -> if (request.records.isEmpty() && request.works.isEmpty()) null else api.push(url, token, request, gate.epochState) },
                )
            }
        } catch (mismatch: E2eeStateMismatchException) {
            throw mismatch // the account's encryption changed under this cycle: the caller starts over
        } catch (error: SyncApiException) {
            Log.warn("Sync", error) { "Sending work descriptors failed; retrying on the next sync cycle" }
            return // retried on the next cycle
        }
        // A work sent (with its repository, or without it because that cannot leave) is done; the ones whose repository may leave later
        // (no answer from DNS, a network that is not public yet, not pinned yet) stay owed, asked again after their backoff.
        val stillOwed = owed.values.filter { it.hash in works && it.hash !in outcome }.toMutableList()
        outcome.values.filterNotNullTo(stillOwed)
        store.transaction {
            // Past the bound some works are not remembered: the full description is not done, and goes on next round (section 9.29).
            if (store.saveOwed(stillOwed)) {
                // In this same transaction the fingerprint that was done is dropped: a return to it later (A, then B that overflowed, then A)
                // is a description that was never made, not a finished one (section 9.30).
                store.setMeta(META_DESCRIPTORS, null)
                store.setMeta(META_DESCRIPTORS_SCAN, fingerprint)
            } else {
                store.setMeta(META_DESCRIPTORS, fingerprint)
                store.setMeta(META_DESCRIPTORS_SCAN, null)
            }
        }
    }

    /**
     * What this device can say about the works of the account, by hash: from the stored records rather than the library (a title that is only in
     * the reading history has records too, and no library entry), only for what this device can say something about (for any other source the
     * stored copy may be older than what the server has), and only those the server's rules take (one refused descriptor would refuse the whole
     * request).
     */
    private fun describableWorks(): Map<String, WireWork> {
        val works = LinkedHashMap<String, WireWork>()
        for (json in store.liveWorkJson()) {
            // A stored work that does not decode is not described; it is not this device's to send.
            val stored = runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), json) }.getOrNull() ?: continue
            val described = identity.withSource(stored)
            // A package known only from a repository index adds to the stored copy; with nothing to add there is nothing to send.
            val adds = identity.describes(stored) && (described != stored || identity.hasInstalled(stored))
            if (adds && described.sourceName != null && WorkDescriptorRules.valid(described)) works[described.hash] = described
        }
        return works
    }

    /** What a refresh of the descriptors goes by: the owed entries, whether this is a full description from the start, and the time it is judged at. */
    private class DescribePlan(val owed: Map<String, OwedDescriptor>, val fresh: Boolean, val now: Long)

    /**
     * The request that sends [chunk]'s descriptors, and what it makes of each in [outcome] (null: done, else the entry that stays owed). A
     * work whose repository may not leave for now goes without it once; while it is owed and its bare descriptor went, it is not sent again.
     */
    private suspend fun describedRequest(
        chunk: List<WireWork>,
        plan: DescribePlan,
        outcome: MutableMap<String, OwedDescriptor?>,
        cursor: Long,
    ): WirePushRequest {
        val answer = repositoriesMayLeave(chunk.mapNotNullTo(HashSet()) { it.repositoryUrl })
        val sending = ArrayList<WireWork>(chunk.size)
        for (work in chunk) {
            val repository = work.repositoryUrl
            val mayLater = repository != null && repository !in answer.allowed && !isPermanentlyRefused(repository)
            val held = if (plan.fresh) null else plan.owed[work.hash]
            if (mayLater && held?.bareSent == true) {
                outcome[work.hash] = held.backedOff(plan.now)
                continue
            }
            outcome[work.hash] = if (mayLater) (held ?: OwedDescriptor(work.hash, addedAt = plan.now)).copy(bareSent = true).backedOff(plan.now) else null
            sending += if (repository != null && repository !in answer.allowed) work.copy(repositoryUrl = null) else work
        }
        return WirePushRequest(Uuid.random().toString(), cursor, sending, emptyList())
    }

    /** Identifies what the installed sources say about themselves; null when nothing is installed. */
    fun sourcesFingerprint(sources: Map<Pair<String, String>, SyncSourceInfo>): String? {
        if (sources.isEmpty()) return null
        var hash = -0x340d631b7bdddcdbL // FNV-1a 64
        sources.entries
            .map { (key, info) ->
                listOf(key.first, key.second, info.name, info.language, info.repositoryUrl).joinToString("\u0000") { it.orEmpty() }
            }
            .sorted()
            .forEach { line ->
                for (char in line) hash = (hash xor char.code.toLong()) * 0x100000001b3L
                hash = (hash xor 0x1eL) * 0x100000001b3L
            }
        return "v$DESCRIPTORS_VERSION:" + hash.toULong().toString(16)
    }

    // ---- push -------------------------------------------------------------------------------

    /**
     * One record ready to go: its wire form, the descriptor of its work (when the work is sent in the clear), the work as it went (the gate may
     * have taken its repository out) and the repository addresses the request names because of it.
     */
    private class Prepared(
        val record: StoredRecord,
        val wire: WirePushRecord,
        val work: WireWork?,
        val sentWorkJson: String?,
        val named: Set<String>,
    )

    /** The halving of one refused batch has a request budget ([MAX_SPLIT_REQUESTS]); what it has not located by then is deferred to the next cycle. */
    private class SplitBudget {
        var requests = 0
        val exhausted: Boolean get() = requests >= MAX_SPLIT_REQUESTS
    }

    /** What one push of a batch (bisected when refused as a whole) works with. */
    private class PushRun(val gate: E2eeGate, val budget: SplitBudget, val round: Round, val deferred: MutableMap<Pair<String, String>, Int>)

    /** What one round (one batch, bisected when refused as a whole) did. */
    private class Round {
        var applied = 0
        var accepted = 0
        var parked = 0
        var unlocated = 0

        /** An attempt of this round found the gate's answer changed: nothing of that batch went. */
        var gateMoved = false
        val ingestible = ArrayList<WireRecord>()
    }

    /**
     * The gate's answer changed between the build of a batch and one of its HTTP attempts (a token refresh, a split after a whole-batch refusal,
     * the retry after a 401): nothing is sent, the records stay queued and are prepared (and judged) again.
     */
    private class GateMoved : Exception("A repository address may no longer leave the device")

    @Suppress("CyclomaticComplexMethod") // The push loop of ADR-0015 (deferral, bisect) with the held packages of docs/architecture/0017.
    suspend fun pushAll(): Int {
        puller.recoverPrune()
        reviveRecordsOverTheServerLimit()
        var applied = 0
        // The account's encryption as this cycle knows it: every batch is sealed with it and says so to the server.
        val gate = context.e2ee.openGate()
        // Nothing here is skipped for a failed batch: the dirty marks are the progress, and the next cycle goes on from them.
        val excluded = context.disabledKinds()
        // Candidates of an earlier refused batch that were not located: tried on their own, once per cycle, after the others.
        val deferred = store.pushDeferred().toMutableMap()
        // Packages whose repository may not leave this device for now (docs/architecture/0017): they stay queued, and this round goes on after them.
        val held = HashSet<Pair<String, String>>()
        var deferredRound = false
        var gateMoves = 0
        while (true) {
            // A key whose server version cannot be verified keeps its pending edit but is not pushed this round (§11.20): a receipt that cannot be read must not
            // hold the cycle in a loop, and every other record goes on.
            val unverified = store.clockUnverifiedKeys()
            val dirty = store.pushableRecords(MAX_PUSH_RECORDS + deferred.size + unverified.size + held.size, nowMillis(), ::retryAfterMillis, excluded)
                .filter { (it.kind to it.key) !in unverified && (it.kind to it.key) !in held }
            val fresh = dirty.filter { (it.kind to it.key) !in deferred }.take(MAX_PUSH_RECORDS)
            val group = fresh.ifEmpty { if (deferredRound) emptyList() else dirty.filter { (it.kind to it.key) in deferred } }
            if (group.isEmpty()) break
            if (fresh.isEmpty()) deferredRound = true
            val parkedBefore = parkedCount
            val heldBefore = held.size
            val prepared = prepare(group, gate.cipher, held)
            if (prepared.isEmpty()) {
                // Records that could only be parked (too large, no work, an invalid descriptor) or held back by the gate are out of this round's set now:
                // go on with the rest.
                if (parkedCount > parkedBefore || held.size > heldBefore) continue
                break
            }
            val round = Round()
            pushLocating(prepared, PushRun(gate, SplitBudget(), round, deferred))
            applied += round.applied
            if (round.ingestible.isNotEmpty()) puller.ingest(round.ingestible, null)
            // A round that did nothing (every candidate still unlocated) ends the cycle's push: the next one goes on from what is persisted.
            // A batch the gate stopped (an address that may no longer leave) is prepared again by the next round, but not without end against
            // an answer that keeps changing: past [MAX_GATE_MOVES] the next cycle goes on from what is queued.
            if (round.gateMoved && ++gateMoves >= MAX_GATE_MOVES) break
            if (round.accepted + round.parked == 0 && fresh.isEmpty()) break
        }
        return applied
    }

    /**
     * Sends [group] as one push. A batch the server refuses as a whole (422, or 413 for its size) is bisected until the culprit is alone
     * (it is then parked: nobody else is held back by it) within [budget]; what is not located by then is deferred (persisted, §11.14.9).
     * An accepted half is settled at once, so a later failure never loses it. Every HTTP attempt asks the gate again first, once the session
     * it goes under is in hand (a refresh may have waited on the network), the first one of each half of a split and the retry after a 401
     * included: an address that may no longer leave stops the request (docs/architecture/0017 I1, I9).
     */
    private suspend fun pushLocating(group: List<Prepared>, run: PushRun) {
        val request = WirePushRequest(Uuid.random().toString(), context.pushSince, group.mapNotNull { it.work }.distinctBy { it.hash }, group.map { it.wire })
        val named = group.flatMapTo(HashSet()) { it.named }
        val response = try {
            tokens.withSessionRequest(
                build = {
                    if (named.isNotEmpty() && !repositoriesMayLeave(named).allowed.containsAll(named)) throw GateMoved()
                    request
                },
                send = { url, token, made -> api.push(url, token, made, run.gate.epochState) },
            )
        } catch (_: GateMoved) {
            run.round.gateMoved = true
            return // nothing went: the records are prepared again (and judged again) by the next round
        } catch (refused: SyncApiException) {
            // Anything but a refusal of the whole batch (including the account's state having moved, 409) is the cycle's to deal with.
            if (refused.status != HTTP_UNPROCESSABLE && refused.status != HTTP_TOO_LARGE) throw refused
            locate(group, refused.status, run)
            return
        }
        settleAnswer(group, response, run.round, run.deferred)
    }

    /** The whole of [group] was refused: alone it is the culprit; else halves, until the budget is spent and what is left is deferred. */
    private suspend fun locate(group: List<Prepared>, status: Int, run: PushRun) {
        when {
            group.size == 1 -> {
                val record = group.single().record
                reject(record, if (status == HTTP_TOO_LARGE) REJECT_TOO_LARGE else "invalid_record")
                run.deferred.remove(record.kind to record.key)
                store.deletePushDeferred(record.kind, record.key)
                run.round.parked++
            }
            run.budget.exhausted -> {
                group.forEach { defer(it.record, run.deferred) }
                run.round.unlocated += group.size
            }
            else -> {
                run.budget.requests += 2
                val half = group.size / 2
                pushLocating(group.subList(0, half), run)
                pushLocating(group.subList(half, group.size), run)
            }
        }
    }

    /**
     * The answer is read by position (request.records order), never by the key it echoes: a key with characters the server replaced (U+FFFD) would
     * not match the one that was sent.
     */
    private fun settleAnswer(group: List<Prepared>, response: WirePushResponse, round: Round, deferred: MutableMap<Pair<String, String>, Int>) {
        if (response.results.size != group.size) {
            throw SyncApiException(HTTP_OK, "bad_response", "The server answered ${response.results.size} results for ${group.size} pushed records")
        }
        for ((index, prepared) in group.withIndex()) {
            val record = prepared.record
            deferred.remove(record.kind to record.key)
            store.deletePushDeferred(record.kind, record.key)
            settleOne(prepared, response.results[index], round)
        }
    }

    private fun settleOne(prepared: Prepared, result: WirePushResult, round: Round) {
        val record = prepared.record
        when {
            // 本機以為的加密狀態和伺服器不同（另一台裝置切換過）：不要把記錄停放，重新讀狀態。
            result.result.startsWith("rejected:e2ee_") ->
                throw E2eeStateMismatchException("The server's E2EE state differs from this device's (${result.result})")
            result.result.startsWith("rejected:") -> {
                reject(record, result.result.removePrefix("rejected:"))
                round.parked++
            }
            else -> {
                if (result.result == "applied") round.applied++
                result.record?.let { round.ingestible += it } ?: reject(record, "no_record")
                rememberPushed(record, prepared.wire, prepared.sentWorkJson)
                round.accepted++
            }
        }
    }

    private fun defer(record: StoredRecord, deferred: MutableMap<Pair<String, String>, Int>) {
        val attempts = (deferred[record.kind to record.key] ?: 0) + 1
        deferred[record.kind to record.key] = attempts
        store.putPushDeferred(record.kind, record.key, record.seq, attempts, nowMillis())
    }

    /** How many records this pusher parked after a rejection (its own or the server's). */
    private var parkedCount = 0

    private fun reject(record: StoredRecord, reason: String) {
        // A library record the server refuses for its size loses the plan it carries (see [reducedSource]) and is sent again, not parked.
        if (reason == "invalid_record") {
            reducedSource(record)?.let { reduced ->
                store.saveRecord(reduced.copy(rejectReason = null, rejectedAt = null))
                clocks.persistClock()
                return
            }
        }
        parkedCount++
        // A server from before the `package` kind answers `invalid_record` for those records. Park
        // them under a reason of their own: they are retried slowly (an upgraded server accepts
        // them) and are neither a failure to show nor a reason to stop pushing the other records.
        val stored = if (record.kind == SyncKinds.PACKAGE && reason == "invalid_record") REJECT_UNSUPPORTED_KIND else reason
        store.saveRecord(record.copy(rejectReason = stored, rejectedAt = nowMillis()))
    }

    /**
     * A library record that a server refused as `invalid_record` because its fields were over what it accepts (an earlier version sent the whole plan
     * of a text whose chapter titles were long) is sent again without the plan ([reducedSource]): the digest and the hint are what the other device needs.
     */
    private fun reviveRecordsOverTheServerLimit() {
        store.rejectedRecords(SyncKinds.LIBRARY, "invalid_record").forEach { record ->
            reducedSource(record)?.let { reduced -> store.saveRecord(reduced.copy(rejectReason = null, rejectedAt = null)) }
        }
        clocks.persistClock()
    }

    /** [record] with its `source` field without the full plan, newer than the one it replaces and unpushed; null when there is no plan to leave out. */
    private fun reducedSource(record: StoredRecord): StoredRecord? {
        val field = record.state.fields[SyncLocalSource.FIELD]
        val reduced = field?.takeIf { record.kind == SyncKinds.LIBRARY && record.key.startsWith("local:") }?.let { SyncLocalSource.withoutPlan(it.value) }
        return reduced?.let {
            val fields = LinkedHashMap(record.state.fields)
            fields[SyncLocalSource.FIELD] = LwwMerge.LocalField(it, clocks.nextClock(), dirty = true)
            record.copy(state = record.state.copy(fields = fields))
        }
    }

    /** What a push of [record] would hold, as the server counts it: every field the record has (the server merges the pushed ones into the ones it has). */
    private fun overTheServerLimit(record: StoredRecord): Boolean =
        SyncFieldsBudget.encodedSize(record.state.fields.mapValues { it.value.value }) > SyncFieldsBudget.PUSH_MAX_BYTES

    /**
     * Builds the push of [batch]. First the repository addresses the records name are asked about, all at once (the answer may take a lock of its
     * own), from the plaintext; then the records are read again and built: a `package` whose repository may not leave is put in [held] and left out
     * before the size budget is spent; the repository of a work that may not leave is taken out of its descriptor, in the clear and in a blinded
     * `ident` alike. Only then, with a [cipher], is every field value encrypted (and in blinded mode the keys are blinded). A record the server
     * would refuse is parked here and not sent: no work descriptor, an invalid descriptor (the server refuses the whole batch for one), too large.
     */
    private suspend fun prepare(batch: List<StoredRecord>, cipher: SyncCipher?, held: MutableSet<Pair<String, String>>): List<Prepared> {
        val answer = repositoriesMayLeave(batch.map { freshOf(it) }.let { records ->
            records.mapNotNullTo(HashSet()) { packageRepositoryUrl(it) } + records.mapNotNull { workRepositoryUrl(it) }
        })
        val allowed = answer.allowed
        // One transaction for everything the build writes (a plan taken out of a record, a refusal, what is owed): a failure half way takes all of
        // it back and nothing is sent (docs/architecture/0017).
        return store.transaction { prepareLocked(batch, cipher, held, allowed) }
    }

    @Suppress("CyclomaticComplexMethod", "ComplexCondition") // One pass over the batch: the repository gate, the size budget and what is owed, each a rule of docs/architecture/0017 or ADR-0015.
    private fun prepareLocked(batch: List<StoredRecord>, cipher: SyncCipher?, held: MutableSet<Pair<String, String>>, allowed: Set<String>): List<Prepared> {
        val owedNow = HashSet<String>()
        val out = ArrayList<Prepared>()
        var budget = 0
        for (candidate in batch) {
            // Read again: what the gate was asked about is what is built now.
            val fresh = freshOf(candidate)
            if (packageRepositoryUrl(fresh)?.let { it !in allowed } == true) {
                held += fresh.kind to fresh.key
                continue
            }
            // A record that would be over what the server accepts (many categories, a long plan) is sent without its plan.
            val record = if (overTheServerLimit(fresh)) reducedSource(fresh)?.also { store.saveRecord(it); clocks.persistClock() } ?: fresh else fresh
            val one = prepareOne(record, cipher, allowed) ?: continue
            if (out.isNotEmpty() && budget + one.size > MAX_PUSH_CHARS) break
            budget += one.size
            out += one.prepared
            // A work sent without its repository that may be able to leave later (the name did not resolve, resolves to a network that is not
            // public, is not pinned) is owed it; a blinded account sends no descriptor in the clear, so nothing is owed there.
            val repository = workRepositoryUrl(record)
            if (cipher?.blinded != true && repository != null && repository !in allowed && !isPermanentlyRefused(repository)) {
                one.prepared.work?.hash?.let(owedNow::add)
            }
        }
        if (owedNow.isNotEmpty()) store.addOwedDescriptors(owedNow, nowMillis(), bareSent = true)
        if (cipher?.blinded == true) clocks.persistClock()
        return out
    }

    private fun freshOf(record: StoredRecord): StoredRecord = store.loadRecord(record.kind, record.key) ?: record

    private class Sized(val prepared: Prepared, val size: Int)

    /** What becomes of a record with respect to a push: nothing to send, parked (not sent, and why), or sent. */
    private sealed interface Verdict {
        data object Nothing : Verdict

        class Park(val reason: String) : Verdict

        data object Send : Verdict
    }

    private fun verdictOf(record: StoredRecord, work: WireWork?, blinded: Boolean, hasChanges: Boolean): Verdict = when {
        SyncKinds.needsWork(record.kind, record.key) && work == null -> Verdict.Park("missing_work")
        !hasChanges -> Verdict.Nothing
        // The descriptor is sent in the clear (never in blinded mode): one the server's rules refuse would refuse the whole batch.
        !blinded && work != null && !WorkDescriptorRules.valid(work) -> Verdict.Park("invalid_work")
        else -> Verdict.Send
    }

    /** One record ready to go, or null when it was parked (or has nothing to send). [allowed]: the repository addresses that may leave now. */
    private fun prepareOne(record: StoredRecord, cipher: SyncCipher?, allowed: Set<String>): Sized? {
        val blinded = cipher?.blinded == true
        // A work that does not decode is rejected as "missing_work".
        val decoded = record.workJson?.let { runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }
        // The gate is applied to the plaintext descriptor before anything is sealed: what goes in `works` and in a blinded `ident` alike.
        val work = decoded?.let { w -> if (w.repositoryUrl != null && w.repositoryUrl !in allowed) w.copy(repositoryUrl = null) else w }
        val outgoing = if (work == decoded) record else record.copy(workJson = work?.let { SyncWireJson.encodeToString(WireWork.serializer(), it) })
        val dirtyFields = record.state.fields.filterValues { it.dirty }
        val deleted = record.state.deleted?.takeIf { it.dirty }
        return when (val verdict = verdictOf(record, work, blinded, hasChanges = dirtyFields.isNotEmpty() || deleted != null)) {
            Verdict.Nothing -> null
            is Verdict.Park -> null.also { reject(record, verdict.reason) }
            Verdict.Send -> wired(record, outgoing, work, wirePayload(outgoing, dirtyFields, deleted != null, cipher), deleted, cipher)
        }
    }

    /** The record as sent; null (parked) when the server would refuse what is larger than it takes (e2ee.md), so it does not stop the others. */
    @Suppress("LongParameterList") // The record, what goes out of it after the gate, and its sealed payload.
    private fun wired(
        record: StoredRecord,
        outgoing: StoredRecord,
        work: WireWork?,
        wire: WirePayload,
        deleted: LwwMerge.LocalDeleted?,
        cipher: SyncCipher?,
    ): Sized? {
        val blinded = cipher?.blinded == true
        return if (cipher != null && tooLarge(wire)) {
            null.also { reject(record, REJECT_TOO_LARGE) }
        } else {
            val named = setOfNotNull(packageRepositoryUrl(record), work?.repositoryUrl)
            Sized(
                Prepared(record, wireRecord(outgoing, wire, deleted, blinded), if (blinded) null else work, outgoing.workJson, named),
                sizeOnTheWire(outgoing, wire, blinded),
            )
        }
    }

    private fun wireRecord(record: StoredRecord, wire: WirePayload, deleted: LwwMerge.LocalDeleted?, blinded: Boolean): WirePushRecord {
        // 盲化模式不送 works、work、unitRemoteId（e2ee.md §4.1）。
        val clear = record.kind == SyncKinds.UNIT && !blinded
        val noFields = wire.fields.isEmpty()
        return WirePushRecord(
            kind = record.kind,
            key = wire.key,
            work = if (clear) record.workHash else null,
            unitRemoteId = if (clear) record.unitRemoteId else null,
            fields = if (noFields) null else JsonObject(wire.fields),
            clocks = if (noFields) null else wire.clocks,
            deleted = deleted?.let { WireDeleted(it.value, it.clock) },
        )
    }

    /** 預算看線上實際送出的長度（密文）。 */
    private fun sizeOnTheWire(record: StoredRecord, wire: WirePayload, blinded: Boolean): Int =
        wire.fields.entries.sumOf { it.key.length + it.value.toString().length + (wire.clocks[it.key]?.length ?: 0) } +
            (if (blinded) 0 else record.workJson?.length ?: 0) + 128

    /** What goes on the wire for one record: its key and field values (encrypted for an encrypted account). */
    private class WirePayload(
        val key: String,
        val fields: Map<String, JsonElement>,
        val clocks: Map<String, String>,
        /** The `ident` plaintext size (blinded accounts), for the server's limit on it. */
        val identBytes: Int = 0,
    )

    private fun wirePayload(
        record: StoredRecord,
        dirtyFields: Map<String, LwwMerge.LocalField>,
        removalPushed: Boolean,
        cipher: SyncCipher?,
    ): WirePayload {
        val fields = dirtyFields.mapValues { it.value.value }
        val fieldClocks = dirtyFields.mapValues { it.value.clock }
        if (cipher == null) return WirePayload(record.key, fields, fieldClocks)
        val wireKey = cipher.wireKey(record.kind, record.key)
        val sealed = cipher.sealFields(record.kind, wireKey, fields, fieldClocks)
        // A removal clears every field the server holds up to its clock, `ident` included: a push that carries a removal
        // or revives the record (the register is written again) always brings a fresh `ident` (clock after the removal),
        // or a device that pulls from zero could not tell which record it is.
        // Every path that can leave a live record without it sends it too: the first push, a changed descriptor, a revival, a
        // new epoch (the remote keys are forgotten, so "first push" again), and a record with a removal in its past.
        val ident = if (cipher.blinded && identRequired(record, removalPushed)) {
            identField(cipher, record, wireKey)
        } else {
            null
        }
        return WirePayload(
            wireKey,
            if (ident == null) sealed else sealed + (SyncCipher.IDENT_FIELD to JsonPrimitive(ident.sealed)),
            if (ident == null) fieldClocks else fieldClocks + (SyncCipher.IDENT_FIELD to ident.clock),
            ident?.plainBytes ?: 0,
        )
    }

    private fun identRequired(record: StoredRecord, removalPushed: Boolean): Boolean =
        removalPushed || record.state.cleared != null || identNeeded(record)

    private fun tooLarge(wire: WirePayload): Boolean = E2eeLimits.exceeds(wire.fields, encrypted = true, identPlainBytes = wire.identBytes)

    /** The sealed `ident` value, the clock it was stamped with and the size of its plaintext. */
    private class SealedIdent(val sealed: String, val clock: String, val plainBytes: Int)

    /** [record]'s `ident`; its work is [record]'s `workJson` as it goes out (the gate has already taken out a repository that may not leave). */
    private fun identField(cipher: SyncCipher, record: StoredRecord, wireKey: String): SealedIdent {
        val work = record.workJson?.let { runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }
        return sealedIdent(cipher, record.kind, wireKey, Ident(key = record.key, work = work, unitRemoteId = record.unitRemoteId.takeIf { record.kind == SyncKinds.UNIT }))
    }

    private fun sealedIdent(cipher: SyncCipher, kind: String, wireKey: String, ident: Ident): SealedIdent {
        val clock = clocks.nextClock()
        val plainBytes = SyncWireJson.encodeToString(Ident.serializer(), ident).encodeToByteArray().size
        return SealedIdent(cipher.sealIdent(kind, wireKey, ident, clock), clock, plainBytes)
    }

    /** After an accepted push: remember the blinded key, and what `ident` carried ([sentWorkJson], the work as it went) if it was sent. */
    private fun rememberPushed(record: StoredRecord, wireRecord: WirePushRecord, sentWorkJson: String?) {
        if (wireRecord.key == record.key && wireRecord.clocks?.containsKey(SyncCipher.IDENT_FIELD) != true) return
        val identSent = wireRecord.clocks?.containsKey(SyncCipher.IDENT_FIELD) == true
        store.rememberRemoteKey(record.kind, record.key, wireRecord.key, if (identSent) sentWorkJson.orEmpty() else null)
    }

    /**
     * `ident` goes with the first push of a record, and again when its work descriptor changed (also when the gate let through a repository it
     * had taken out before: what went is what is remembered).
     */
    private fun identNeeded(record: StoredRecord): Boolean {
        val sentWork = store.remoteKey(record.kind, record.key)?.identWork ?: return true
        return sentWork != record.workJson.orEmpty()
    }

    /** The repository the work descriptor of [record] names, if it has one that decodes. */
    private fun workRepositoryUrl(record: StoredRecord): String? =
        record.workJson?.let { runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }?.repositoryUrl

    /** The repository a `package` record names, or null for any other record. */
    private fun packageRepositoryUrl(record: StoredRecord): String? =
        record.takeIf { it.kind == SyncKinds.PACKAGE }?.state?.fields?.get(PACKAGE_REPOSITORY_FIELD)?.value?.let { (it as? JsonPrimitive)?.contentOrNull }

    // ---- repositories (docs/architecture/0017 section 3) ------------------------------------------

    /** What one try of a repository push holds: the request, the plans its records were made from, and each record as it went (sealed when encrypted). */
    private class RepositoryPush(val request: WirePushRequest, val plans: List<RepoSend>, val wires: List<WirePushRecord>)

    /**
     * Sends the repository records, one request of their own after the other kinds. Every request, the
     * retry after a 401 and every page included, is made from what is true right before it goes out
     * ([SyncSessionTokens.withSessionRequest]): the gate from [readGate] (pinned to a publisher, asked on
     * this try, on the plaintext URL), and the wishes, the account's copy and the cursor read in one transaction.
     * Only then is a record sealed for an encrypted account (ADR-0015): a blinded key never passes the gate by itself.
     * What the account answered is merged before the next page is made, so a plan that was served is
     * gone from it. Returns the number of records the account applied.
     */
    suspend fun pushRepositories(readGate: suspend (Map<String, RepoWant>) -> Map<String, Boolean>): Int {
        if (SyncKinds.REPOSITORY !in context.enabledKinds()) return 0
        val gate = context.e2ee.openGate()
        var applied = 0
        val tried = HashSet<String>()
        while (true) {
            val (push, response) = tokens.withSessionRequest(
                build = { assembleRepositoryPush(readGate, gate.cipher) },
                send = { url, token, push -> push to push.plans.takeIf { it.isNotEmpty() }?.let { api.push(url, token, push.request, gate.epochState) } },
            )
            if (response == null) break
            val (served, progressed) = absorbRepositoryResults(push, response, gate)
            applied += served
            // The same plans again would be sent forever: a record the account answers but never settles stops here.
            if (progressed == 0 || !tried.addAll(push.plans.map { "${it.url}@${it.hashCode()}" })) break
        }
        return applied
    }

    @Suppress("CyclomaticComplexMethod") // The repository plan of docs/architecture/0017, sealed for an encrypted account (ADR-0015).
    private suspend fun assembleRepositoryPush(readGate: suspend (Map<String, RepoWant>) -> Map<String, Boolean>, cipher: SyncCipher?): RepositoryPush {
        // Outside any transaction: the answer may take a lock of its own (the publisher trust store).
        // Only what could go up is asked about: an intent that has nothing for the account to take is not looked up (a name that
        // does not answer would hold the others for nothing).
        val complete = store.repositoryMirrorComplete()
        val candidates = store.repositoryCandidates().filter { (url, _) ->
            val intent = store.repoIntent(url)
            intent != null && planRepository(intent, store.loadRecord(SyncKinds.REPOSITORY, url), mapOf(url to true), complete) { isRepositoryParked(it, nowMillis) } != null
        }
        val gate = readGate(candidates)
        val push = store.transaction {
            val mirrorComplete = store.repositoryMirrorComplete()
            val plans = ArrayList<RepoSend>()
            val wire = ArrayList<WirePushRecord>()
            var bytes = 0
            for (intent in store.repoIntents()) {
                if (intent.want == RepoWant.None) continue
                gate[intent.url]?.takeIf { it != intent.lastGate }?.let { store.setRepoLastGate(intent.url, it) }
                val plan = planRepository(intent, store.loadRecord(SyncKinds.REPOSITORY, intent.url), gate, mirrorComplete) { isRepositoryParked(it, nowMillis) }
                if (plan == null || plans.size >= MAX_PUSH_RECORDS) continue
                // Decided on the plaintext above; sealed for an encrypted account only now.
                val record = sealRepository(plan, cipher)
                if (record == null) {
                    rejectRepository(plan, REJECT_TOO_LARGE)
                    continue
                }
                // The server takes a body of at most 1 MiB: what does not fit goes in the request after this one.
                val size = SyncWireJson.encodeToString(WirePushRecord.serializer(), record).encodeToByteArray().size + 1
                if (plans.isNotEmpty() && bytes + size > MAX_PUSH_BYTES) continue
                bytes += size
                plans += plan
                wire += record
            }
            RepositoryPush(WirePushRequest(Uuid.random().toString(), context.pushSince, emptyList(), wire), plans, wire)
        }
        if (cipher?.blinded == true) clocks.persistClock()
        return push
    }

    /**
     * [plan] as it goes on the wire: in the clear for an account without encryption; otherwise every field sealed, and in blinded mode the key
     * blinded with a fresh `ident` (ADR-0015 §5). A removal carries nothing but its key: its `ident` would seal the URL, which the gate may no
     * longer let leave the device (docs/architecture/0017 I2, I9); the other devices name it by the local record it blinds (ADR-0015 §11, item 1
     * of the blinded tombstones). Null when the sealed record is over what the server takes.
     */
    @Suppress("ReturnCount") // A tombstone, a record without a cipher and a sealed one are each their own way out.
    private fun sealRepository(plan: RepoSend, cipher: SyncCipher?): WirePushRecord? {
        val plain = plan.toWire()
        if (cipher == null) return plain
        val kind = SyncKinds.REPOSITORY
        val wireKey = cipher.wireKey(kind, plan.url)
        val fieldClocks = plain.clocks.orEmpty()
        val sealed = cipher.sealFields(kind, wireKey, plain.fields.orEmpty(), fieldClocks)
        val removal = plain.deleted?.value == true && plain.fields.isNullOrEmpty()
        val ident = if (cipher.blinded && !removal) sealedIdent(cipher, kind, wireKey, Ident(key = plan.url, work = null, unitRemoteId = null)) else null
        val fields = if (ident == null) sealed else sealed + (SyncCipher.IDENT_FIELD to JsonPrimitive(ident.sealed))
        if (E2eeLimits.exceeds(fields, encrypted = true, identPlainBytes = ident?.plainBytes ?: 0)) return null
        val clocksOut = if (ident == null) fieldClocks else fieldClocks + (SyncCipher.IDENT_FIELD to ident.clock)
        return WirePushRecord(
            kind = kind,
            key = wireKey,
            fields = if (fields.isEmpty()) null else JsonObject(fields),
            clocks = if (fields.isEmpty()) null else clocksOut,
            deleted = plain.deleted,
        )
    }

    /**
     * Merges what the account answered; returns how many records it applied and how many it settled. In
     * one transaction, so a refusal is written to the intent only if it still is the one that was sent. The answer is read by position
     * (a blinded key is not the URL the plan names).
     */
    @Suppress("CyclomaticComplexMethod") // One answer per plan: applied, refused, a mismatch of the encryption state, read by position or by wire key.
    private fun absorbRepositoryResults(push: RepositoryPush, response: WirePushResponse, gate: E2eeGate): Pair<Int, Int> = store.transaction {
        val byKey = response.results.associateBy { it.kind to it.key }
        val byPosition = response.results.size == push.plans.size
        val ingestible = ArrayList<WireRecord>()
        val served = ArrayList<String>()
        var applied = 0
        var progressed = 0
        for ((index, plan) in push.plans.withIndex()) {
            val wire = push.wires[index]
            val result = if (byPosition) response.results[index] else byKey[SyncKinds.REPOSITORY to wire.key]
            when {
                result == null -> rejectRepository(plan, "no_result")
                result.result.startsWith("rejected:e2ee_") ->
                    throw E2eeStateMismatchException("The server's E2EE state differs from this device's (${result.result})")
                result.result.startsWith("rejected:") -> rejectRepository(plan, result.result.removePrefix("rejected:"))
                else -> {
                    if (result.result == "applied") applied++
                    result.record?.let { ingestible += it } ?: rejectRepository(plan, "no_record")
                    if (result.record != null) served += plan.url
                    if (wire.key != plan.url || wire.clocks?.containsKey(SyncCipher.IDENT_FIELD) == true) {
                        store.rememberRemoteKey(SyncKinds.REPOSITORY, plan.url, wire.key, if (wire.clocks?.containsKey(SyncCipher.IDENT_FIELD) == true) "" else null)
                    }
                    progressed++
                }
            }
        }
        if (ingestible.isNotEmpty()) puller.ingest(ingestible, null, gate = gate)
        // What the account took no longer holds a refusal of an earlier try.
        for (url in served) {
            store.repoIntent(url)?.takeIf { it.rejectReason != null }?.let { store.saveRepoIntent(it.copy(rejectReason = null, rejectedAt = null)) }
        }
        applied to progressed
    }

    /**
     * Parks the intent of [plan] after a refusal, but only while the intent still is what [plan] was made
     * from: the user may have changed it since the request went out (a removal, an edit), and the refusal
     * of the old request says nothing about the new wish.
     */
    private fun rejectRepository(plan: RepoSend, reason: String) {
        store.repoIntent(plan.url)?.takeIf(plan::sentFrom)?.let { store.saveRepoIntent(it.copy(rejectReason = reason, rejectedAt = nowMillis())) }
    }
}

/** How long a record or repository refused for [reason] waits before it is tried again; null: until it is edited. */
internal fun retryAfterMillis(reason: String): Long? = when (reason) {
    "clock_skew", "unknown_work", "no_result", "no_record", "missing_work" -> 10 * 60_000L
    "quota_exceeded" -> 60 * 60_000L
    REJECT_UNSUPPORTED_KIND -> 6 * 60 * 60_000L
    else -> null // invalid_*: wait for a new local edit instead of hammering the server
}

/**
 * Whether a refusal of [intent] still keeps it from being tried at [nowMillis] (read only when there is
 * a refusal): the same waiting times as for a record. The push and the pending count both ask this (I7).
 */
internal fun isRepositoryParked(intent: RepoIntent, nowMillis: () -> Long): Boolean {
    val reason = intent.rejectReason ?: return false
    val wait = retryAfterMillis(reason)
    val now = nowMillis()
    val rejectedAt = intent.rejectedAt ?: 0L
    // A rejection time in the future was written while the device's time was set ahead.
    return wait == null || !(rejectedAt > now || rejectedAt + wait <= now)
}

private const val PACKAGE_REPOSITORY_FIELD = "repositoryUrl"
