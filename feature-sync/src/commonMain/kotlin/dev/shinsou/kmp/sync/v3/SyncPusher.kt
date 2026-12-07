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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** The push side: sends promoted records and work descriptors, and records what the server refused. */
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
    suspend fun refreshDescriptors(fingerprint: String) {
        val works = describableWorks()
        val url = context.baseUrl
        // Every work when the sources changed (the fingerprint on the account is not this one, and no full description of it is half done);
        // otherwise only the works that are owed and due (stored with the account: a name that did not answer, a record that came down for
        // a title this device can describe). A work that is not due is not asked about and not sent: its name is asked again when its
        // backoff ends (section 9.28). A full description that had to give up owed entries (the set was full) goes on the next round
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
                tokens.authedRequest(
                    build = { describedRequest(chunk, plan, outcome, context.cursor) },
                    send = { token, request -> if (request.records.isEmpty() && request.works.isEmpty()) null else api.push(url, token, request) },
                )
            }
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
     * What this device can say about the works of the account, by hash. From the stored records rather than the library: a title that
     * is only in the reading history has records too, and no library entry.
     */
    private fun describableWorks(): Map<String, WireWork> {
        val works = LinkedHashMap<String, WireWork>()
        for (json in store.liveWorkJson()) {
            // A stored work that does not decode is not described; it is not this device's to send.
            val stored = runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), json) }.getOrNull() ?: continue
            // Only what this device can say something about: for any other source the stored copy
            // may be older than what the server has, and sending it would put the old values back.
            if (!identity.describes(stored)) continue
            val described = identity.withSource(stored)
            // A package known only from a repository index adds to the stored copy; with nothing
            // to add there is nothing to send.
            if (described == stored && !identity.hasInstalled(stored)) continue
            if (described.sourceName != null) works[described.hash] = described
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

    suspend fun pushAll(): Int {
        var applied = 0
        val url = context.baseUrl
        reviveRecordsOverTheServerLimit()
        // How far this round got in each queue: it looked at records it could not send (their repository may not
        // leave the device) and leaves them for the next round, so it goes on after them, in the queue they are in.
        var cursor = SyncV3Store.PushCursor()
        while (true) {
            val queues = store.pushableBatch(MAX_PUSH_RECORDS, nowMillis(), ::retryAfterMillis, context.disabledKinds(), cursor)
            val batch = queues.all
            if (batch.isEmpty()) break
            // Made again for every try, the retry after a 401 included: what may leave is read right before it goes.
            val (attempt, response) = tokens.authedRequest(
                build = { assemblePush(batch) },
                send = { token, made -> made to made.sent.takeIf { it.isNotEmpty() }?.let { api.push(url, token, made.request) } },
            )
            val reached = attempt.reached ?: break
            val consumed = batch.indexOfFirst { it.kind == reached.kind && it.key == reached.key } + 1
            // How much of each queue the round got through, each held to 0..its size: the batch is the fresh queue, then the due one.
            val fromFresh = consumed.coerceIn(0, queues.fresh.size)
            val fromDue = (consumed - queues.fresh.size).coerceIn(0, queues.due.size)
            queues.fresh.take(fromFresh).lastOrNull()?.let { cursor = cursor.copy(fresh = it.kind to it.key) }
            queues.due.take(fromDue).lastOrNull()?.let { cursor = cursor.copy(due = it.kind to it.key) }
            if (response == null) continue
            val byKey = response.results.associateBy { it.kind to it.key }
            val ingestible = ArrayList<WireRecord>()
            var progressed = 0
            for (record in attempt.sent) {
                val result = byKey[record.kind to record.key]
                when {
                    result == null -> reject(record, "no_result")
                    result.result.startsWith("rejected:") -> reject(record, result.result.removePrefix("rejected:"))
                    else -> {
                        if (result.result == "applied") applied++
                        result.record?.let { ingestible += it } ?: reject(record, "no_record")
                        progressed++
                    }
                }
            }
            if (ingestible.isNotEmpty()) puller.ingest(ingestible, null)
            if (progressed == 0) break
        }
        return applied
    }

    /** What one try of a push holds: the request, the records in it, and the last record of the batch it got through. */
    private class PushAttempt(val request: WirePushRequest, val sent: List<StoredRecord>, val reached: StoredRecord?)

    /**
     * The request for [batch] as it may go now. A `package` whose repository may not leave this device is
     * left out before the size budget is spent (it stays queued, and this round goes on after it); the
     * repository URL of a work that may not leave is left out of its descriptor. The server keeps a URL it
     * has: leaving one out clears nothing.
     *
     * Two steps. First, outside any transaction, the addresses the records name are collected and asked
     * about, all at once (the answer may take a lock of its own). Then, in one transaction, the records are
     * read again and the request is built, with everything it writes (a plan taken out of a record, a refusal):
     * a failure half way takes all of it back and nothing is sent. An address the records name by then that the
     * first step did not ask about is not in the answer, so it is refused: a package with it stays queued, a work
     * goes without it.
     */
    private suspend fun assemblePush(batch: List<StoredRecord>): PushAttempt {
        val answer = repositoriesMayLeave(batch.map { freshOf(it) }.let { records ->
            records.mapNotNullTo(HashSet()) { packageRepositoryUrl(it) } + records.mapNotNull { workRepositoryUrl(it) }
        })
        val judged = answer.allowed
        return store.transaction {
            // Read again: a try made again after a 401 must not repeat what the first one already did to these records.
            val records = batch.map { freshOf(it) }
            val (built, sent, reached) = buildPush(records) { record -> packageRepositoryUrl(record)?.let { it !in judged } == true }
            val works = built.works.map { work -> if (work.repositoryUrl != null && work.repositoryUrl !in judged) work.copy(repositoryUrl = null) else work }
            // A work sent without its repository that may be able to leave later (the name did not resolve, resolves to a network that is not public, is not pinned) is owed it.
            val owedNow = built.works.filter { it.repositoryUrl != null && it.repositoryUrl !in judged && !isPermanentlyRefused(it.repositoryUrl) }.mapTo(HashSet()) { it.hash }
            store.addOwedDescriptors(owedNow, nowMillis(), bareSent = true)
            PushAttempt(built.copy(works = works), sent, reached)
        }
    }

    private fun freshOf(record: StoredRecord): StoredRecord = store.loadRecord(record.kind, record.key) ?: record

    // ---- repositories (docs/architecture/0017 section 3) ------------------------------------------

    /** What one try of a repository push holds: the request, and the plans its records were made from. */
    private class RepositoryPush(val request: WirePushRequest, val plans: List<RepoSend>)

    /**
     * Sends the repository records, one request of their own after the other kinds. Every request, the
     * retry after a 401 and every page included, is made from what is true right before it goes out
     * ([SyncSessionTokens.authedRequest]): the gate from [readGate] (pinned to a publisher, asked on
     * this try), and the wishes, the account's copy and the cursor read in one transaction.
     * What the account answered is merged before the next page is made, so a plan that was served is
     * gone from it. Returns the number of records the account applied.
     */
    suspend fun pushRepositories(readGate: suspend (Map<String, RepoWant>) -> Map<String, Boolean>): Int {
        if (SyncKinds.REPOSITORY !in context.enabledKinds()) return 0
        val url = context.baseUrl
        var applied = 0
        val tried = HashSet<String>()
        while (true) {
            val (push, response) = tokens.authedRequest(
                build = { assembleRepositoryPush(readGate) },
                send = { token, push -> push to push.plans.takeIf { it.isNotEmpty() }?.let { api.push(url, token, push.request) } },
            )
            if (response == null) break
            val (served, progressed) = absorbRepositoryResults(push.plans, response)
            applied += served
            // The same plans again would be sent forever: a record the account answers but never settles stops here.
            if (progressed == 0 || !tried.addAll(push.plans.map { "${it.url}@${it.hashCode()}" })) break
        }
        return applied
    }

    private suspend fun assembleRepositoryPush(readGate: suspend (Map<String, RepoWant>) -> Map<String, Boolean>): RepositoryPush {
        // Outside any transaction: the answer may take a lock of its own (the publisher trust store).
        // Only what could go up is asked about: an intent that has nothing for the account to take is not looked up (a name that
        // does not answer would hold the others for nothing).
        val complete = store.repositoryMirrorComplete()
        val candidates = store.repositoryCandidates().filter { (url, _) ->
            val intent = store.repoIntent(url)
            intent != null && planRepository(intent, store.loadRecord(SyncKinds.REPOSITORY, url), mapOf(url to true), complete) { isRepositoryParked(it, nowMillis) } != null
        }
        val gate = readGate(candidates)
        return store.transaction {
            val complete = store.repositoryMirrorComplete()
            val plans = ArrayList<RepoSend>()
            val wire = ArrayList<WirePushRecord>()
            var bytes = 0
            for (intent in store.repoIntents()) {
                if (intent.want == RepoWant.None) continue
                gate[intent.url]?.takeIf { it != intent.lastGate }?.let { store.setRepoLastGate(intent.url, it) }
                val plan = planRepository(intent, store.loadRecord(SyncKinds.REPOSITORY, intent.url), gate, complete) { isRepositoryParked(it, nowMillis) }
                if (plan == null || plans.size >= MAX_PUSH_RECORDS) continue
                // The server takes a body of at most 1 MiB: what does not fit goes in the request after this one.
                val record = plan.toWire()
                val size = SyncWireJson.encodeToString(WirePushRecord.serializer(), record).encodeToByteArray().size + 1
                if (plans.isNotEmpty() && bytes + size > MAX_PUSH_BYTES) continue
                bytes += size
                plans += plan
                wire += record
            }
            RepositoryPush(WirePushRequest(Uuid.random().toString(), context.cursor, emptyList(), wire), plans)
        }
    }

    /**
     * Merges what the account answered; returns how many records it applied and how many it settled. In
     * one transaction, so a refusal is written to the intent only if it still is the one that was sent.
     */
    private fun absorbRepositoryResults(plans: List<RepoSend>, response: WirePushResponse): Pair<Int, Int> = store.transaction {
        val byKey = response.results.associateBy { it.kind to it.key }
        val ingestible = ArrayList<WireRecord>()
        var applied = 0
        var progressed = 0
        for (plan in plans) {
            val result = byKey[SyncKinds.REPOSITORY to plan.url]
            when {
                result == null -> rejectRepository(plan, "no_result")
                result.result.startsWith("rejected:") -> rejectRepository(plan, result.result.removePrefix("rejected:"))
                else -> {
                    if (result.result == "applied") applied++
                    result.record?.let { ingestible += it } ?: rejectRepository(plan, "no_record")
                    progressed++
                }
            }
        }
        if (ingestible.isNotEmpty()) puller.ingest(ingestible, null)
        // What the account took no longer holds a refusal of an earlier try.
        for (wire in ingestible) {
            store.repoIntent(wire.key)?.takeIf { it.rejectReason != null }?.let { store.saveRepoIntent(it.copy(rejectReason = null, rejectedAt = null)) }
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

    private fun reject(record: StoredRecord, reason: String) {
        // A library record the server refuses for its size loses the plan it carries (see [reducedSource]) and is sent again, not parked.
        if (reason == "invalid_record") {
            reducedSource(record)?.let { reduced ->
                store.saveRecord(reduced.copy(rejectReason = null, rejectedAt = null))
                clocks.persistClock()
                return
            }
        }
        // A server from before the `package` kind answers `invalid_record` for those records. Park
        // them under a reason of their own: they are retried slowly (an upgraded server accepts
        // them) and are neither a failure to show nor a reason to stop pushing the other records.
        val stored = if (record.kind == SyncKinds.PACKAGE && reason == "invalid_record") REJECT_UNSUPPORTED_KIND else reason
        store.saveRecord(record.copy(rejectReason = stored, rejectedAt = nowMillis()))
    }

    /** The repository the work descriptor of [record] names, if it has one that decodes. */
    private fun workRepositoryUrl(record: StoredRecord): String? =
        record.workJson?.let { runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }?.repositoryUrl

    /** The repository a `package` record names, or null for any other record. */
    private fun packageRepositoryUrl(record: StoredRecord): String? =
        record.takeIf { it.kind == SyncKinds.PACKAGE }?.state?.fields?.get(PACKAGE_REPOSITORY_FIELD)?.value?.let { (it as? JsonPrimitive)?.contentOrNull }

    /** A record ready to go in a request: what it is, the work it needs, how it goes on the wire, and what it adds to the size budget. */
    private class Ready(val record: StoredRecord, val work: WireWork?, val wire: WirePushRecord, val size: Int)

    /** [candidate] made ready, or null when there is nothing to send for it (it was refused for a missing work, or holds no edit). */
    private fun prepare(candidate: StoredRecord): Ready? {
        // A record that would be over what the server accepts (many categories, a long plan) is sent without its plan.
        val record = if (overTheServerLimit(candidate)) reducedSource(candidate)?.also { store.saveRecord(it); clocks.persistClock() } ?: candidate else candidate
        val workJson = record.workJson
        // A work that does not decode is rejected just below as "missing_work".
        val work = workJson?.let { runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }
        val dirtyFields = record.state.fields.filterValues { it.dirty }
        val deleted = record.state.deleted?.takeIf { it.dirty }
        val ready = when {
            SyncKinds.needsWork(record.kind, record.key) && work == null -> {
                reject(record, "missing_work")
                false
            }
            else -> dirtyFields.isNotEmpty() || deleted != null
        }
        if (!ready) return null
        val size = dirtyFields.entries.sumOf { it.key.length + it.value.value.toString().length + it.value.clock.length } +
            (workJson?.length ?: 0) + 128
        val wire = wireOf(record, dirtyFields, deleted)
        return Ready(record, work, wire, size)
    }

    private fun wireOf(record: StoredRecord, dirtyFields: Map<String, LwwMerge.LocalField>, deleted: LwwMerge.LocalDeleted?): WirePushRecord {
        val isUnit = record.kind == SyncKinds.UNIT
        return WirePushRecord(
            kind = record.kind,
            key = record.key,
            work = if (isUnit) record.workHash else null,
            unitRemoteId = if (isUnit) record.unitRemoteId else null,
            fields = if (dirtyFields.isEmpty()) null else JsonObject(dirtyFields.mapValues { it.value.value }),
            clocks = if (dirtyFields.isEmpty()) null else dirtyFields.mapValues { it.value.clock },
            deleted = deleted?.let { WireDeleted(it.value, it.clock) },
        )
    }

    /**
     * The request for [batch], in order, up to the size budget, without the records [held] says may not go now.
     * Returns it with the records in it and the last record of [batch] it got through (null if it got through none).
     */
    private fun buildPush(batch: List<StoredRecord>, held: (StoredRecord) -> Boolean): Triple<WirePushRequest, List<StoredRecord>, StoredRecord?> {
        val works = LinkedHashMap<String, WireWork>()
        val records = ArrayList<WirePushRecord>()
        val sent = ArrayList<StoredRecord>()
        var budget = 0
        var reached: StoredRecord? = null
        for (candidate in batch) {
            val ready = if (held(candidate)) null else prepare(candidate)
            if (ready != null) {
                if (sent.isNotEmpty() && budget + ready.size > MAX_PUSH_CHARS) break
                budget += ready.size
                ready.work?.let { if (it.hash !in works) works[it.hash] = it }
                records += ready.wire
                sent += ready.record
            }
            reached = candidate
        }
        return Triple(WirePushRequest(Uuid.random().toString(), context.cursor, works.values.toList(), records), sent, reached)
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
