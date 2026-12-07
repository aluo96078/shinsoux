package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.domain.model.ExtensionRepo
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_CURSOR
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_REPO_INTENT_VERSION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.REPO_INTENT_VERSION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_REPO_MIRROR_COMPLETE
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_RESYNC
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Brings the repository state a device kept before docs/architecture/0017 (dirty marks, dirty
 * fields of `sync3_record`, and the local removal records and repair note of the interim fixes) into
 * the intent table, once. It needs the library snapshot, so it cannot be a schema step.
 *
 * Everything is done in one transaction; a clock it cannot know is [SyncClockKeeper.clockAt] zero,
 * which loses to whatever the account holds (nothing leaks, nothing on the account is overwritten).
 */
internal class RepositoryIntentMigration(context: SyncV3Context, private val clocks: SyncClockKeeper) {
    private val repository = context.repository
    private val store = context.store

    fun runOnce() {
        if (store.meta(META_REPO_INTENT_VERSION) == REPO_INTENT_VERSION) return
        clocks.marking { migrate() }
    }

    private fun migrate() {
        val local = LinkedHashMap<String, ExtensionRepo>()
        repository.currentSnapshot.extensionRepositories.forEach { if (it.baseUrl.isNotBlank() && it.baseUrl !in local) local[it.baseUrl] = it }
        val marks = store.allDirty().filter { it.kind == SyncKinds.REPOSITORY }
        val marksByUrl = marks.groupBy { it.ref.substring(REF_PREFIX_LENGTH) }
        val zero = clocks.clockAt(0)
        val urls = LinkedHashSet<String>().apply {
            addAll(local.keys)
            addAll(marksByUrl.keys)
            addAll(store.recordKeys(SyncKinds.REPOSITORY))
        }
        for (url in urls) {
            val record = store.loadRecord(SyncKinds.REPOSITORY, url)
            intentOf(OldState(url, local[url], marksByUrl[url].orEmpty(), record, zero))?.let(store::saveRepoIntent)
        }
        // The old state is not read again: the account's copy keeps only what the account sent.
        store.deleteDirty(marks)
        val interim = store.meta(META_REPAIR_PULL) != null || urls.any { url -> needsRebuild(store.loadRecord(SyncKinds.REPOSITORY, url)) }
        for (url in urls) store.loadRecord(SyncKinds.REPOSITORY, url)?.let(::keepAccountCopy)
        store.setMeta(META_REPAIR_PULL, null)
        if (interim || (store.meta(META_CURSOR)?.toLongOrNull() ?: 0L) == 0L) {
            // What the interim fixes left may not be the account's copy, and a store that never downloaded has none:
            // the mirror is rebuilt by the resync that every download of the whole account is (its marker is the
            // one a half-done download leaves), not by a path of its own.
            store.setMeta(META_REPO_MIRROR_COMPLETE, null)
            store.setMeta(META_RESYNC, "1")
        } else {
            // A version from before the intents downloaded every record of the account up to its cursor, so each
            // repository record with a sequence is the account's copy as of the cursor, once what this device had
            // not sent is taken off it (above). It is the mirror as it stands: nothing is downloaded again.
            store.setMeta(META_REPO_MIRROR_COMPLETE, "1")
        }
        store.setMeta(META_REPO_INTENT_VERSION, REPO_INTENT_VERSION)
    }

    /** What a device kept for one URL before the intents. */
    private class OldState(
        val url: String,
        val repo: ExtensionRepo?,
        val marks: List<DirtyEntry>,
        val record: StoredRecord?,
        val zero: String,
    ) {
        val state: LwwMerge.LocalState? get() = record?.state

        /**
         * The newest mark of this repository as added to the account. A removal mark (`deleted=true`) of the format before the intents
         * (4b9bc03c to 45219790, released in v1.0.1) is not read: it was made by deleting the repository here, which never meant "remove it
         * from the account" (section 9.28), so it is neither a wish to forget nor a mark to send.
         */
        val deletedMark: DirtyEntry? =
            marks.filter { it.field == DirtyEntry.DELETED_FIELD && it.aux != "true" }.maxWithOrNull { a, b -> LwwMerge.compare(a.clock, b.clock) }

        val localRemoval: Boolean = isLocalRemoval(record)
    }

    private fun intentOf(old: OldState): RepoIntent? {
        val want = wantOf(old)
        val floor = if (old.localRemoval) null else removalFloor(old.state)
        val base = RepoIntent(url = old.url, want = want, wantClock = wantClockOf(old, want), removedFloor = floor)
        return when {
            want == RepoWant.None && floor == null -> null
            want == RepoWant.Live && old.repo != null -> withFields(base, old, old.repo)
            else -> base
        }
    }

    private fun wantOf(old: OldState): RepoWant {
        val mark = old.deletedMark
        return when {
            mark != null -> if (old.repo != null) RepoWant.Live else RepoWant.None
            old.repo != null -> RepoWant.Live
            else -> RepoWant.None
        }
    }

    private fun wantClockOf(old: OldState, want: RepoWant): String = when (want) {
        RepoWant.Forget -> old.zero // never made here: no old format proves an explicit removal from the account (section 9.29)
        RepoWant.Live -> old.deletedMark?.clock ?: old.state?.deleted?.takeIf { it.dirty && !it.value }?.clock ?: old.zero
        RepoWant.None -> old.zero
    }

    /**
     * The values of the repository as it is on this device, each with the clock it was marked at or
     * edited at, or else the account copy's when that holds the same value, or else clock zero.
     */
    private fun withFields(base: RepoIntent, old: OldState, repo: ExtensionRepo): RepoIntent {
        fun clock(field: String, value: JsonElement?): String =
            old.marks.firstOrNull { it.field == field }?.clock
                ?: old.state?.fields?.get(field)?.takeIf { it.dirty || it.value == value }?.clock
                ?: old.zero
        val name = repositoryValue(repo, RepoIntent.NAME_FIELD)
        val fingerprints = repositoryValue(repo, RepoIntent.FINGERPRINTS_FIELD)
        return base.copy(
            name = name,
            nameClock = clock(RepoIntent.NAME_FIELD, name),
            fingerprints = fingerprints,
            fingerprintsClock = clock(RepoIntent.FINGERPRINTS_FIELD, fingerprints),
            urlClock = clock(RepoIntent.URL_FIELD, JsonPrimitive(base.url)),
        )
    }

    /** The newest removal the account sent: its tombstone or clear, not the removal this device made and had not sent. */
    private fun removalFloor(state: LwwMerge.LocalState?): String? {
        val deleted = state?.deleted
        val unsentRemoval = deleted?.takeIf { it.dirty && it.value }?.clock
        val cleared = state?.cleared?.takeUnless { it == unsentRemoval }
        val tombstone = deleted?.takeIf { it.value && !it.dirty }?.clock
        return listOfNotNull(cleared, tombstone).maxWithOrNull(LwwMerge::compare)
    }

    /** [record] without what this device had not sent; one that held nothing from the account goes. */
    private fun keepAccountCopy(record: StoredRecord) {
        val state = record.state
        val unsentRemoval = state.deleted?.takeIf { it.dirty && it.value }?.clock
        val kept = LwwMerge.LocalState(
            fields = state.fields.filterValues { !it.dirty },
            deleted = state.deleted?.takeUnless { it.dirty },
            cleared = state.cleared?.takeUnless { it == unsentRemoval },
        )
        val held = kept.fields.isNotEmpty() || kept.deleted != null || kept.cleared != null
        val neverHeld = record.seq == 0L && (!held || isLocalRemoval(record))
        if (neverHeld) {
            store.deleteRecord(record.kind, record.key)
        } else if (kept != state) {
            store.saveRecord(record.copy(state = kept, rejectReason = null, rejectedAt = null))
        }
    }

    private companion object {
        const val REF_PREFIX_LENGTH = 2

        /**
         * A record that is not the account's copy and cannot be made one: a removal an interim version kept for a
         * URL the account never held, or an unsent `deleted` register, which replaced the account's own (a queued
         * removal or re-add: whether the account held the record live or removed is not in what is left).
         */
        fun needsRebuild(record: StoredRecord?): Boolean = isLocalRemoval(record) || record?.state?.deleted?.dirty == true

        /** A removal an interim version kept for a URL the account never held: no sequence, no field, nothing to send. */
        fun isLocalRemoval(record: StoredRecord?): Boolean =
            record != null && record.seq == 0L && record.state.deleted?.let { it.value && !it.dirty } == true && record.state.fields.isEmpty()

        /** The note of the interim fixes that a pull from the start was due; gone with them. */
        const val META_REPAIR_PULL = "repair_pull"
    }
}
