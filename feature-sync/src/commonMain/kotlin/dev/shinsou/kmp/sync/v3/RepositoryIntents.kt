package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.domain.model.ExtensionRepo

/**
 * The transitions of a repository intent (docs/architecture/0017 section 2.3), as functions of the
 * row they start from. The writers (`SyncDirtyTracker`, `SyncPuller.ingest`) stamp them with clocks
 * and store the result in their own transaction; none of them reads a pin (I3).
 */
internal object RepositoryIntents {
    /** The clock of [field] (a record field name) in [intent]. */
    fun clockOf(intent: RepoIntent, field: String): String? = when (field) {
        RepoIntent.URL_FIELD -> intent.urlClock
        RepoIntent.NAME_FIELD -> intent.nameClock
        RepoIntent.FINGERPRINTS_FIELD -> intent.fingerprintsClock
        else -> null
    }

    /** The clocks of [intent] that this device stamped (never the account's removal floor). */
    fun clocksOf(intent: RepoIntent): List<String> =
        listOfNotNull(intent.wantClock, intent.nameClock, intent.fingerprintsClock, intent.urlClock)

    /** [intent] with its own clocks moved by [rebase]; a refusal for a clock too far ahead is forgotten, as for a record. */
    fun rebased(intent: RepoIntent, rebase: (String) -> String): RepoIntent {
        val skewed = intent.rejectReason == "clock_skew"
        return intent.copy(
            wantClock = rebase(intent.wantClock),
            nameClock = intent.nameClock?.let(rebase),
            fingerprintsClock = intent.fingerprintsClock?.let(rebase),
            urlClock = intent.urlClock?.let(rebase),
            rejectReason = if (skewed) null else intent.rejectReason,
            rejectedAt = if (skewed) null else intent.rejectedAt,
        )
    }

    /**
     * `none`/`forget` to `live`: the repository was added here (again). All three fields are stamped
     * from [repo] with their own clocks from [clockFor] (none below [wantClock]); a refusal is forgotten.
     */
    fun added(existing: RepoIntent?, repo: ExtensionRepo, wantClock: String, clockFor: (String) -> String): RepoIntent =
        (existing ?: RepoIntent(repo.baseUrl, RepoWant.Live, wantClock)).copy(
            want = RepoWant.Live,
            wantClock = wantClock,
            name = repositoryValue(repo, RepoIntent.NAME_FIELD),
            nameClock = clockFor(RepoIntent.NAME_FIELD),
            fingerprints = repositoryValue(repo, RepoIntent.FINGERPRINTS_FIELD),
            fingerprintsClock = clockFor(RepoIntent.FINGERPRINTS_FIELD),
            urlClock = clockFor(RepoIntent.URL_FIELD),
            rejectReason = null,
            rejectedAt = null,
        )

    /**
     * `live` to `live`: [fields] of the repository changed here. Only those fields and their clocks
     * move; an intent that is not `live` (removed from the account, or not on this device) is left as it is.
     */
    fun edited(intent: RepoIntent, repo: ExtensionRepo, fields: Map<String, String>): RepoIntent {
        if (intent.want != RepoWant.Live || fields.isEmpty()) return intent
        var edited = intent.copy(rejectReason = null, rejectedAt = null)
        fields[RepoIntent.NAME_FIELD]?.let { edited = edited.copy(name = repositoryValue(repo, RepoIntent.NAME_FIELD), nameClock = it) }
        fields[RepoIntent.FINGERPRINTS_FIELD]?.let {
            edited = edited.copy(fingerprints = repositoryValue(repo, RepoIntent.FINGERPRINTS_FIELD), fingerprintsClock = it)
        }
        return edited
    }

    /**
     * A scan: [intent] is live and the account holds no record of it, so nothing there can disagree: each field takes the value the library has,
     * with its seed clock, or the clock it has when that is later (never a raised one). Nothing else moves (section 9.34).
     */
    fun unuploaded(intent: RepoIntent, repo: ExtensionRepo, seedClocks: Map<String, String>): RepoIntent {
        fun later(held: String?, seed: String?): String? = when {
            held == null -> seed
            seed == null -> held
            else -> if (LwwMerge.compare(seed, held) > 0) seed else held
        }
        val out = intent.copy(
            name = repositoryValue(repo, RepoIntent.NAME_FIELD),
            nameClock = later(intent.nameClock, seedClocks[RepoIntent.NAME_FIELD]),
            fingerprints = repositoryValue(repo, RepoIntent.FINGERPRINTS_FIELD),
            fingerprintsClock = later(intent.fingerprintsClock, seedClocks[RepoIntent.FINGERPRINTS_FIELD]),
        )
        return if (out == intent) intent else out
    }

    /** Any state to `forget`: the user removed [url] from the account. A refusal is forgotten. */
    fun forgotten(existing: RepoIntent?, url: String, clock: String): RepoIntent =
        (existing ?: RepoIntent(url, RepoWant.Forget, clock)).copy(want = RepoWant.Forget, wantClock = clock, rejectReason = null, rejectedAt = null)

    /** `live` to `none`: the repository was deleted on this device. The account is not touched; a removal from it (`forget`) stays. */
    fun deletedHere(existing: RepoIntent, clock: String): RepoIntent =
        if (existing.want == RepoWant.Live) existing.copy(want = RepoWant.None, wantClock = clock, rejectReason = null, rejectedAt = null) else existing

    /**
     * [intent] once the account's copy [lost] is known to be gone: its newest clock (a field, the
     * `deleted` register or the clear) becomes the removal floor, as if the account had told of a removal at that time.
     */
    fun lostFromAccount(intent: RepoIntent, lost: LwwMerge.LocalState): RepoIntent {
        val seen = lost.fields.values.map { it.clock } + listOfNotNull(lost.deleted?.clock, lost.cleared)
        val newest = (seen + listOfNotNull(intent.removedFloor)).maxWithOrNull(LwwMerge::compare) ?: return intent
        return intent.copy(removedFloor = newest)
    }

    /**
     * What the account's [remote] record tells the intent for [url], written beside the mirror in
     * the same transaction: the newest removal it carries becomes the floor (kept when the mirror is
     * later pruned), and a field at least as new as the one held replaces it (a clock tied goes to the
     * account, as in [LwwMerge.applyRemote]). `want` is never touched.
     */
    fun noteAccountRecord(store: SyncV3Store, url: String, remote: RecordState) {
        val intent = store.repoIntent(url) ?: return
        val removal = listOfNotNull(remote.cleared, remote.deleted?.takeIf { it.value }?.clock).maxWithOrNull(LwwMerge::compare)
        var noted = intent
        if (removal != null && (intent.removedFloor == null || LwwMerge.compare(removal, intent.removedFloor) > 0)) {
            noted = noted.copy(removedFloor = removal)
        }
        fun usable(field: String): FieldState? =
            remote.fields[field]?.takeIf { held -> clockOf(intent, field)?.let { LwwMerge.compare(held.clock, it) >= 0 } != false }
        usable(RepoIntent.NAME_FIELD)?.let { noted = noted.copy(name = it.value, nameClock = it.clock) }
        usable(RepoIntent.FINGERPRINTS_FIELD)?.let { noted = noted.copy(fingerprints = it.value, fingerprintsClock = it.clock) }
        usable(RepoIntent.URL_FIELD)?.let { noted = noted.copy(urlClock = it.clock) }
        if (noted != intent) store.saveRepoIntent(noted)
    }
}
