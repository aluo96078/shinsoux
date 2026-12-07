package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.DESCRIPTORS_VERSION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.DESCRIPTOR_CHUNK
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MAX_PUSH_CHARS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.MAX_PUSH_RECORDS
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DESCRIPTORS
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
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val REJECT_TOO_LARGE = "too_large"
private const val HTTP_UNPROCESSABLE = 422
private const val HTTP_TOO_LARGE = 413
private const val HTTP_OK = 200

/** The push side: sends promoted records and work descriptors, and records what the server refused. */
@OptIn(ExperimentalUuidApi::class)
internal class SyncPusher(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val puller: SyncPuller,
    private val clocks: SyncClockKeeper,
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
        // 盲化帳號的作品描述只放在加密的 ident 裡，絕不送明文的 works。
        val gate = context.e2ee.openGate()
        if (gate.cipher?.blinded == true) return
        val works = describedWorks()
        try {
            works.chunked(DESCRIPTOR_CHUNK).forEach { chunk ->
                tokens.withSession { url, token -> api.push(url, token, WirePushRequest(Uuid.random().toString(), context.pushSince, chunk, emptyList()), gate.epochState) }
            }
        } catch (mismatch: E2eeStateMismatchException) {
            throw mismatch // the account's encryption changed under this cycle: the caller starts over
        } catch (error: SyncApiException) {
            Log.warn("Sync", error) { "Sending work descriptors failed; retrying on the next sync cycle" }
            return // retried on the next cycle
        }
        store.setMeta(META_DESCRIPTORS, fingerprint)
    }

    /**
     * The descriptors this device can improve: from the stored records rather than the library (a title that is only in the reading history has
     * records too, and no library entry), only for what this device can say something about (for any other source the stored copy may be older than
     * what the server has), and only those the server's rules take (one refused descriptor would refuse the whole request).
     */
    private fun describedWorks(): List<WireWork> {
        val works = LinkedHashMap<String, WireWork>()
        for (json in store.liveWorkJson()) {
            // A stored work that does not decode is not described; it is not this device's to send.
            val stored = runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), json) }.getOrNull() ?: continue
            val described = identity.withSource(stored)
            // A package known only from a repository index adds to the stored copy; with nothing to add there is nothing to send.
            val adds = identity.describes(stored) && (described != stored || identity.hasInstalled(stored))
            if (adds && described.sourceName != null && WorkDescriptorRules.valid(described)) works[described.hash] = described
        }
        return works.values.toList()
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

    /** One record ready to go: its wire form and the descriptor of its work (when the work is sent in the clear). */
    private class Prepared(val record: StoredRecord, val wire: WirePushRecord, val work: WireWork?)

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
        val ingestible = ArrayList<WireRecord>()
    }

    suspend fun pushAll(): Int {
        puller.recoverPrune()
        var applied = 0
        // The account's encryption as this cycle knows it: every batch is sealed with it and says so to the server.
        val gate = context.e2ee.openGate()
        // Nothing here is skipped for a failed batch: the dirty marks are the progress, and the next cycle goes on from them.
        val excluded = context.disabledKinds()
        // Candidates of an earlier refused batch that were not located: tried on their own, once per cycle, after the others.
        val deferred = store.pushDeferred().toMutableMap()
        var deferredRound = false
        while (true) {
            // A key whose server version cannot be verified keeps its pending edit but is not pushed this round (§11.20): a receipt that cannot be read must not
            // hold the cycle in a loop, and every other record goes on.
            val unverified = store.clockUnverifiedKeys()
            val dirty = store.pushableRecords(MAX_PUSH_RECORDS + deferred.size + unverified.size, nowMillis(), ::retryAfterMillis, excluded)
                .filter { (it.kind to it.key) !in unverified }
            val fresh = dirty.filter { (it.kind to it.key) !in deferred }.take(MAX_PUSH_RECORDS)
            val group = fresh.ifEmpty { if (deferredRound) emptyList() else dirty.filter { (it.kind to it.key) in deferred } }
            if (group.isEmpty()) break
            if (fresh.isEmpty()) deferredRound = true
            val parkedBefore = parkedCount
            val prepared = prepare(group, gate.cipher)
            if (prepared.isEmpty()) {
                // Records that could only be parked (too large, no work, an invalid descriptor) are out of the dirty set now: go on with the rest.
                if (parkedCount > parkedBefore) continue
                break
            }
            val round = Round()
            pushLocating(prepared, PushRun(gate, SplitBudget(), round, deferred))
            applied += round.applied
            if (round.ingestible.isNotEmpty()) puller.ingest(round.ingestible, null)
            // A round that did nothing (every candidate still unlocated) ends the cycle's push: the next one goes on from what is persisted.
            if (round.accepted + round.parked == 0 && fresh.isEmpty()) break
        }
        return applied
    }

    /**
     * Sends [group] as one push. A batch the server refuses as a whole (422, or 413 for its size) is bisected until the culprit is alone
     * (it is then parked: nobody else is held back by it) within [budget]; what is not located by then is deferred (persisted, §11.14.9).
     * An accepted half is settled at once, so a later failure never loses it.
     */
    private suspend fun pushLocating(group: List<Prepared>, run: PushRun) {
        val request = WirePushRequest(Uuid.random().toString(), context.pushSince, group.mapNotNull { it.work }.distinctBy { it.hash }, group.map { it.wire })
        val response = try {
            tokens.withSession { url, token -> api.push(url, token, request, run.gate.epochState) }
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
                rememberPushed(record, prepared.wire)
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
        parkedCount++
        // A server from before the `package` kind answers `invalid_record` for those records. Park
        // them under a reason of their own: they are retried slowly (an upgraded server accepts
        // them) and are neither a failure to show nor a reason to stop pushing the other records.
        val stored = if (record.kind == SyncKinds.PACKAGE && reason == "invalid_record") REJECT_UNSUPPORTED_KIND else reason
        store.saveRecord(record.copy(rejectReason = stored, rejectedAt = nowMillis()))
    }

    private fun retryAfterMillis(reason: String): Long? = when (reason) {
        "clock_skew", "unknown_work", "no_result", "no_record", "missing_work" -> 10 * 60_000L
        "quota_exceeded" -> 60 * 60_000L
        REJECT_UNSUPPORTED_KIND -> 6 * 60 * 60_000L
        else -> null // invalid_*: wait for a new local edit instead of hammering the server
    }

    /**
     * Builds the push of [batch]; with a [cipher] every field value is encrypted (and in blinded mode the keys are blinded). A record the server
     * would refuse is parked here and not sent: no work descriptor, an invalid descriptor (the server refuses the whole batch for one), too large.
     */
    private fun prepare(batch: List<StoredRecord>, cipher: SyncCipher?): List<Prepared> {
        val out = ArrayList<Prepared>()
        var budget = 0
        for (record in batch) {
            val one = prepareOne(record, cipher) ?: continue
            if (out.isNotEmpty() && budget + one.size > MAX_PUSH_CHARS) break
            budget += one.size
            out += one.prepared
        }
        if (cipher?.blinded == true) clocks.persistClock()
        return out
    }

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

    /** One record ready to go, or null when it was parked (or has nothing to send). */
    private fun prepareOne(record: StoredRecord, cipher: SyncCipher?): Sized? {
        val blinded = cipher?.blinded == true
        // A work that does not decode is rejected as "missing_work".
        val work = record.workJson?.let { runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }
        val dirtyFields = record.state.fields.filterValues { it.dirty }
        val deleted = record.state.deleted?.takeIf { it.dirty }
        return when (val verdict = verdictOf(record, work, blinded, hasChanges = dirtyFields.isNotEmpty() || deleted != null)) {
            Verdict.Nothing -> null
            is Verdict.Park -> null.also { reject(record, verdict.reason) }
            Verdict.Send -> wired(record, work, wirePayload(record, dirtyFields, deleted != null, cipher), deleted, cipher)
        }
    }

    /** The record as sent; null (parked) when the server would refuse what is larger than it takes (e2ee.md), so it does not stop the others. */
    private fun wired(record: StoredRecord, work: WireWork?, wire: WirePayload, deleted: LwwMerge.LocalDeleted?, cipher: SyncCipher?): Sized? {
        val blinded = cipher?.blinded == true
        return if (cipher != null && tooLarge(wire)) {
            null.also { reject(record, REJECT_TOO_LARGE) }
        } else {
            Sized(Prepared(record, wireRecord(record, wire, deleted, blinded), if (blinded) null else work), sizeOnTheWire(record, wire, blinded))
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

    private fun identField(cipher: SyncCipher, record: StoredRecord, wireKey: String): SealedIdent {
        val clock = clocks.nextClock()
        val work = record.workJson?.let { runCatching { SyncWireJson.decodeFromString(WireWork.serializer(), it) }.getOrNull() }
        val ident = Ident(key = record.key, work = work, unitRemoteId = record.unitRemoteId.takeIf { record.kind == SyncKinds.UNIT })
        val plainBytes = SyncWireJson.encodeToString(Ident.serializer(), ident).encodeToByteArray().size
        return SealedIdent(cipher.sealIdent(record.kind, wireKey, ident, clock), clock, plainBytes)
    }

    /** After an accepted push: remember the blinded key, and what `ident` carried if it was sent. */
    private fun rememberPushed(record: StoredRecord, wireRecord: WirePushRecord) {
        if (wireRecord.key == record.key && wireRecord.clocks?.containsKey(SyncCipher.IDENT_FIELD) != true) return
        val identSent = wireRecord.clocks?.containsKey(SyncCipher.IDENT_FIELD) == true
        store.rememberRemoteKey(record.kind, record.key, wireRecord.key, if (identSent) record.workJson.orEmpty() else null)
    }

    /** `ident` goes with the first push of a record, and again when its work descriptor changed. */
    private fun identNeeded(record: StoredRecord): Boolean {
        val sentWork = store.remoteKey(record.kind, record.key)?.identWork ?: return true
        return sentWork != record.workJson.orEmpty()
    }
}
