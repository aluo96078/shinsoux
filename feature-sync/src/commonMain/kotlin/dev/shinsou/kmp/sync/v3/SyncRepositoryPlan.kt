package dev.shinsou.kmp.sync.v3

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What this device wants for one repository URL (docs/architecture/0017 section 2.3). */
internal enum class RepoWant(val wire: String) {
    /** Nothing: the repository is not on this device, and the account is left as it is. */
    None("none"),

    /** The repository is on this device and belongs on the account, once it may go up. */
    Live("live"),

    /** The user removed it from the account: a tombstone goes out when the account holds it. */
    Forget("forget"),
    ;

    companion object {
        fun parse(wire: String): RepoWant = entries.firstOrNull { it.wire == wire } ?: None
    }
}

/**
 * One row of `sync3_repo_intent`: the user's wish for a repository, with the field values and
 * clocks this device knows (local edits and what the account sent, whichever is newer). It never
 * says whether anything is sent: [planRepository] works that out each time. The pin of the
 * publisher is not in it either, so releasing a pin never changes an intent (I3).
 */
internal data class RepoIntent(
    val url: String,
    val want: RepoWant,
    /** The clock of the last change of [want]. */
    val wantClock: String,
    val name: JsonElement? = null,
    val nameClock: String? = null,
    /** The `trustedPublishers` value. */
    val fingerprints: JsonElement? = null,
    val fingerprintsClock: String? = null,
    val urlClock: String? = null,
    /** The newest removal (a tombstone or a clear) seen on the account; kept after the mirror is pruned. */
    val removedFloor: String? = null,
    val rejectReason: String? = null,
    val rejectedAt: Long? = null,
    /** The last gate answer, for the pending count only; it plays no part in what is sent. */
    val lastGate: Boolean? = null,
) {
    /** The three record fields with the value and clock this device holds; a field it knows nothing of is left out. */
    fun fields(): Map<String, Pair<JsonElement, String>> = buildMap {
        urlClock?.let { put(URL_FIELD, JsonPrimitive(url) to it) }
        if (name != null && nameClock != null) put(NAME_FIELD, name to nameClock)
        if (fingerprints != null && fingerprintsClock != null) put(FINGERPRINTS_FIELD, fingerprints to fingerprintsClock)
    }

    companion object {
        const val URL_FIELD = "url"
        const val NAME_FIELD = "name"
        const val FINGERPRINTS_FIELD = "trustedPublishers"
    }
}

/** What goes up for a repository: the whole live record, or a bare removal. */
internal sealed interface RepoSend {
    val url: String

    /** `deleted=false` at [deletedClock] with all of `url`, `name` and `trustedPublishers`, each at its own clock (I4). */
    data class Live(
        override val url: String,
        val deletedClock: String,
        val fields: Map<String, JsonElement>,
        val clocks: Map<String, String>,
    ) : RepoSend

    /** `deleted=true` at [clock], with no field at all (I2). */
    data class Tombstone(override val url: String, val clock: String) : RepoSend

    /** Whether [intent] still is the wish this was made from: the same kind of change at the same clocks and values. */
    fun sentFrom(intent: RepoIntent): Boolean = when (this) {
        is Live -> intent.want == RepoWant.Live && intent.wantClock == deletedClock &&
            intent.fields().let { held -> held.mapValues { it.value.first } == fields && held.mapValues { it.value.second } == clocks }
        is Tombstone -> intent.want == RepoWant.Forget && intent.wantClock == clock
    }

    fun toWire(): WirePushRecord = when (this) {
        is Live -> WirePushRecord(
            kind = SyncKinds.REPOSITORY,
            key = url,
            fields = JsonObject(fields),
            clocks = clocks,
            deleted = WireDeleted(false, deletedClock),
        )
        is Tombstone -> WirePushRecord(kind = SyncKinds.REPOSITORY, key = url, deleted = WireDeleted(true, clock))
    }
}

/**
 * The only place that decides whether a repository record goes up, and what it holds (docs/
 * architecture/0017 section 2.4). Pure: the same function fills the push body and the pending count.
 *
 * [mirror] is the account's copy as this device last downloaded it, null when the account held none
 * then. [gate] says per URL whether it may leave this device (https and pinned); a URL missing from
 * it, or one that failed to be read, counts as refused. [mirrorComplete] says that one full download
 * has built the mirror (I8). [parked] says a server refusal still keeps this intent from being tried.
 */
internal fun planRepository(
    intent: RepoIntent,
    mirror: StoredRecord?,
    gate: Map<String, Boolean>,
    mirrorComplete: Boolean,
    parked: (RepoIntent) -> Boolean = { false },
): RepoSend? {
    if (!mirrorComplete) return null
    val send = when (intent.want) {
        RepoWant.None -> null
        RepoWant.Live -> planLive(intent, mirror, gate)
        RepoWant.Forget -> planRemoval(intent, mirror)
    }
    return send?.takeUnless { parked(intent) }
}

private fun planLive(intent: RepoIntent, mirror: StoredRecord?, gate: Map<String, Boolean>): RepoSend? {
    val state = mirror?.state
    // A record goes up whole or not at all: a field this device cannot name leaves it here.
    val fields = intent.fields()
    val blocked = !mayLeaveDevice(intent.url, gate) ||
        supersededByRemoval(intent, state) ||
        fields.size != WHOLE_RECORD_FIELDS ||
        accountHoldsAll(fields, state)
    if (blocked) return null
    val send = RepoSend.Live(
        url = intent.url,
        deletedClock = intent.wantClock,
        fields = fields.mapValues { it.value.first },
        clocks = fields.mapValues { it.value.second },
    )
    return send.takeIf { changesAccount(it, state) }
}

/**
 * Whether the account's merge of [send] would change what it shows of the record: the same merge the
 * server runs ([LwwMerge.merge], with the clear that drops fields as old as a removal), and a change
 * is a field that lands or a removed record that is live again. A record the account keeps incomplete
 * because everything this device could add is older than its clear is not sent every round: it would
 * change nothing, and a register clock that only moves forward is not worth a request.
 */
private fun changesAccount(send: RepoSend.Live, state: LwwMerge.LocalState?): Boolean {
    val push = PushInput(send.fields, send.clocks, DeletedRegister(false, send.deletedClock))
    val held = state?.toRecordState()
    return when (val outcome = LwwMerge.merge(held, push, Long.MAX_VALUE / 2)) {
        is MergeOutcome.Applied -> held == null || outcome.state.fields != held.fields || outcome.state.isLive != held.isLive
        is MergeOutcome.Unchanged -> false
        is MergeOutcome.Rejected -> true // the server says why; the refusal parks it
    }
}

/** https, and the gate (pinned to a publisher) said so on this attempt; anything else stays on this device. */
private fun mayLeaveDevice(url: String, gate: Map<String, Boolean>): Boolean =
    isSyncableRepositoryUrl(url) && gate[url] == true

/**
 * A removal on the account that this device's wish does not postdate: the repository comes back only
 * when the user adds it again. Not so when the account record is live again (another device added it
 * back): this device's newer edits may still go to that.
 */
private fun supersededByRemoval(intent: RepoIntent, state: LwwMerge.LocalState?): Boolean {
    val accountLive = state != null && state.isLive
    val floor = intent.removedFloor
    val tombstone = if (state != null && !state.isLive) state.deleted?.clock else null
    return (floor != null && !accountLive && LwwMerge.compare(floor, intent.wantClock) >= 0) ||
        (tombstone != null && LwwMerge.compare(tombstone, intent.wantClock) >= 0)
}

/** The account holds this record with every one of these fields already at a clock as new. */
private fun accountHoldsAll(fields: Map<String, Pair<JsonElement, String>>, state: LwwMerge.LocalState?): Boolean =
    state != null && state.isLive &&
        fields.all { (name, held) -> state.fields[name]?.let { LwwMerge.compare(held.second, it.clock) <= 0 } == true }

private fun planRemoval(intent: RepoIntent, mirror: StoredRecord?): RepoSend? {
    // Only what the account is known to hold is removed (I5): a tombstone of a record it never held,
    // or already lost, would put this URL on it. No gate: the URL is on the account already (I2).
    val state = mirror?.state
    val revived = state?.deleted?.clock
    val held = state != null && state.isLive && (revived == null || LwwMerge.compare(revived, intent.wantClock) < 0)
    return if (held) RepoSend.Tombstone(intent.url, intent.wantClock) else null
}

private const val WHOLE_RECORD_FIELDS = 3
