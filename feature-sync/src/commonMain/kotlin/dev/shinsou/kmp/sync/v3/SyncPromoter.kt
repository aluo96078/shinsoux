package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.domain.model.Category
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.PROMOTE_CHUNK
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Turns the marks of local edits into key-addressed records ready to push. Repositories have no
 * marks: their wish is kept in `sync3_repo_intent` and sent by [planRepository]. [installedPackages]
 * is what this device last reported as installed, null until it reported.
 */
internal class SyncPromoter(
    private val context: SyncV3Context,
    private val installedPackages: () -> List<AccountPackage>?,
    /** Runs after the snapshot is read and before any mark is; a seam for tests, nothing in production. */
    private val beforeChunks: () -> Unit = {},
) {
    private val repository = context.repository
    private val store = context.store
    private val identity = context.identity

    /**
     * Turns observed edits (by local ref) into key-addressed records with their current values. [accountListed] is false while the
     * download of the account did not reach its end: a category that has no record key yet keeps its marks then (see [CategoryKeys]).
     */
    fun promoteAll(accountListed: Boolean = true) {
        // A kind switched off here keeps its edits marked: they are promoted, with the clocks they
        // were made at, once the switch is turned back on.
        val enabled = context.enabledKinds()
        val refs = store.dirtyRefs(Int.MAX_VALUE).filter { (kind, _) -> kind in enabled }
        if (refs.isEmpty()) return
        val snapshot = repository.currentSnapshot
        identity.resetCache()
        val outgoing = SyncOutgoing(snapshot, identity, CategoryKeys(store, snapshot, accountListed)::keyOf)
        beforeChunks()
        // Tombstones first: a title removed and re-added under a new local id must end up live.
        val (gone, present) = refs.partition { (kind, ref) -> entityMissing(kind, ref, outgoing) }
        for (chunk in (gone + present).chunked(PROMOTE_CHUNK)) {
            // The marks, the bindings and the snapshot they are read against must be one state: a whole replacement of the library
            // that was recorded after this snapshot was published is not in it, and what is promoted from it would be filed under
            // the new bindings. Then nothing is used up; the next cycle promotes from the snapshot that has it.
            val consistent = store.transaction {
                // An edit whose marks are stored and whose library is not published: the snapshot has not got it, and what is promoted from the
                // marks and the snapshot together would say the opposite of the edit (a removal promoted as live). Nothing is used up; the
                // cycle ends deferred, and the next one has the edit (section 9.31).
                if (store.editInFlight(repository.currentSnapshot.revision)) throw RemapPendingException()
                // A replacement whose snapshot is not on disk yet is one a restart may take back: what it marked, of every kind (a read
                // chapter as much as a category), is promoted once it is on disk, from the snapshot that is on disk. Nothing is used up.
                val waiting = store.meta(SyncV3Service.META_PENDING_REMAP) != null
                val current = !waiting && snapshot.revision >= (store.meta(SyncV3Service.META_REMAP_REV)?.substringBefore(':')?.toLongOrNull() ?: Long.MIN_VALUE)
                if (current) chunk.forEach { (kind, ref) -> promoteRef(kind, ref, outgoing) }
                current
            }
            if (!consistent) return
        }
    }

    /**
     * The records the marks of local edits are for, as [promoteAll] will find them, without promoting anything
     * (nothing is written, no mark is taken, no value is read): [snapshot] is only asked which entity a ref is.
     * What a resync must not remove is what is in here, and what it must not touch is every other mark.
     */
    fun pendingKeys(snapshot: AppSnapshot): Set<Pair<String, String>> {
        val enabled = context.enabledKinds()
        val refs = store.dirtyRefs(Int.MAX_VALUE).filter { (kind, _) -> kind in enabled }
        if (refs.isEmpty()) return emptySet()
        identity.resetCache()
        val out = SyncOutgoing(snapshot, identity) { id -> if (id == Category.Default.id) "default" else store.categoryUuid(id) }
        val keys = HashSet<Pair<String, String>>()
        for ((kind, ref) in refs) keyOf(kind, ref, out)?.let { keys += kind to it }
        // A removal marked with the key of its record names that record, whatever the ref now is.
        refs.forEach { (kind, ref) -> store.dirtyFor(kind, ref).forEach { row -> row.tombKey?.let { keys += kind to it } } }
        return keys
    }

    /** The record key of the entity [ref] stands for in [out], as [promoteRef] works it out; null when it has none (yet). */
    private fun keyOf(kind: String, ref: String, out: SyncOutgoing): String? {
        val id = ref.substring(2).toLongOrNull()
        return when {
            kind == SyncKinds.PACKAGE || kind == SyncKinds.SETTING -> ref.substring(2)
            REMOVED_REF_SEPARATOR in ref || id == null -> null
            kind == SyncKinds.CATEGORY -> out.categoryById[id]?.let { if (id == Category.Default.id) "default" else store.categoryUuid(id) }
            kind == SyncKinds.UNIT -> unitKeyOf(out, id)
            else -> out.mangaById[id]?.let { identity.workOf(it)?.recordKey }
        }
    }

    private fun unitKeyOf(out: SyncOutgoing, chapterId: Long): String? {
        val chapter = out.chapterById[chapterId]
        val manga = chapter?.let { out.mangaById[it.mangaId] }
        val work = manga?.let { identity.workOf(it) } as? SyncedWork.Sourced
        return if (chapter == null || manga == null || work == null) null else identity.unitRemoteId(manga, work, chapter)?.let { work.key.unitHash(it) }
    }

    private fun entityMissing(kind: String, ref: String, out: SyncOutgoing): Boolean {
        if (kind == SyncKinds.SETTING || kind == SyncKinds.PACKAGE) return false
        val id = ref.substring(2).toLongOrNull() ?: return true
        return when (kind) {
            SyncKinds.CATEGORY -> id !in out.categoryById
            SyncKinds.UNIT -> id !in out.chapterById
            else -> id !in out.mangaById
        }
    }

    private fun promoteRef(kind: String, ref: String, out: SyncOutgoing) {
        val rows = store.dirtyFor(kind, ref)
        if (rows.isEmpty()) return
        if (kind == SyncKinds.PACKAGE) {
            val packageId = ref.substring(2)
            // Not reported yet: keep the marks until it is. Uninstalled since: nothing goes out,
            // the account keeps the package (see packagesChanged).
            val installed = installedPackages() ?: return
            val pkg = installed.firstOrNull { it.packageId == packageId } ?: return store.deleteDirty(rows)
            return promoteInto(kind, packageId, rows, null, null, null, live = true) { field -> packageValue(pkg, field) }
        }
        if (kind == SyncKinds.SETTING) {
            val path = ref.substring(2)
            if (!PortableSettings.isPortable(path)) { store.deleteDirty(rows); return }
            return promoteInto(kind, path, rows, null, null, null, live = true) { field -> out.settingValue(path, field) }
        }
        // A removal marked with its own record key (see removedRef): the id may belong to
        // another entity by now.
        if (REMOVED_REF_SEPARATOR in ref) return tombstone(kind, rows)
        val id = ref.substring(2).toLongOrNull() ?: run { store.deleteDirty(rows); return }
        when (kind) {
            SyncKinds.CATEGORY -> {
                val category = out.categoryById[id]
                if (category == null) return tombstone(kind, rows)
                val key = out.categoryKey(id) ?: return // no key yet: it waits, with its marks
                promoteInto(kind, key, rows, null, null, null, live = true) { field -> out.categoryValue(category, field) }
            }
            SyncKinds.UNIT -> {
                val chapter = out.chapterById[id]
                if (chapter == null) { store.deleteDirty(rows); return }
                val manga = out.mangaById[chapter.mangaId]
                val work = manga?.let(identity::workOf)
                if (manga == null || work == null) {
                    // Chapters of an unresolved title stay dirty and are counted as unsyncable.
                    if (manga == null) store.deleteDirty(rows)
                    return
                }
                if (work !is SyncedWork.Sourced) { store.deleteDirty(rows); return }
                val unitId = identity.unitRemoteId(manga, work, chapter) ?: return
                store.rememberWork(manga.id, work.recordKey, work.key.hash)
                val workJson = SyncWireJson.encodeToString(WireWork.serializer(), identity.describe(manga, work))
                promoteInto(kind, work.key.unitHash(unitId), rows, work.key.hash, unitId, workJson, live = true) { field ->
                    out.unitValue(chapter, field)
                }
            }
            else -> { // library, history, progress
                val manga = out.mangaById[id]
                if (manga == null) return tombstone(kind, rows)
                val work = identity.workOf(manga) ?: return
                val hash = (work as? SyncedWork.Sourced)?.key?.hash
                store.rememberWork(manga.id, work.recordKey, hash)
                val workJson = (work as? SyncedWork.Sourced)?.let {
                    SyncWireJson.encodeToString(WireWork.serializer(), identity.describe(manga, it))
                }
                val live = when (kind) {
                    SyncKinds.LIBRARY -> manga.favorite
                    else -> out.historyValue(manga, work, "lastReadAt") != null
                }
                // Categories that wait for their key: which ones the title is in waits with them, the rest goes.
                val ready = rows.filterNot { kind == SyncKinds.LIBRARY && it.field == "categoryIds" && !out.categoriesHaveKeys(manga) }
                if (ready.isEmpty()) return
                promoteInto(kind, work.recordKey, ready, null, null, workJson, live) { field ->
                    when (kind) {
                        SyncKinds.LIBRARY -> out.libraryValue(manga, field)
                        SyncKinds.HISTORY -> out.historyValue(manga, work, field)
                        else -> out.progressValue(manga, work, field)
                    }
                }
                if (kind == SyncKinds.LIBRARY && work is SyncedWork.Local && manga.favorite) {
                    promoteLocalLibraryExtras(work.recordKey, manga, ready)
                }
            }
        }
    }

    private fun promoteInto(
        kind: String,
        key: String,
        rows: List<DirtyEntry>,
        workHash: String?,
        unitRemoteId: String?,
        workJson: String?,
        live: Boolean,
        valueOf: (String) -> JsonElement?,
    ) {
        val existing = store.loadRecord(kind, key)
        if (existing == null && !live) {
            // Never synced and already gone: there is nothing to delete on the server.
            store.deleteDirty(rows)
            return
        }
        var state = existing?.state ?: LwwMerge.LocalState()
        val fields = LinkedHashMap(state.fields)
        var deleted = state.deleted
        var cleared = state.cleared
        var revived = false
        // The delete register first, so the fields know whether a live mark goes out with them.
        for (row in rows.sortedBy { if (it.field == DirtyEntry.DELETED_FIELD) 0 else 1 }) {
            if (row.field == DirtyEntry.DELETED_FIELD) {
                val known = deleted
                val newer = known == null || LwwMerge.compare(row.clock, known.clock) > 0
                if (!newer) continue
                if (!live) {
                    deleted = LwwMerge.LocalDeleted(true, row.clock, dirty = true)
                    if (cleared == null || LwwMerge.compare(row.clock, cleared) > 0) cleared = row.clock
                } else {
                    // A tombstone can sit on the account without this device having pulled it yet
                    // (another device removed the title, or the repository was removed from the
                    // account), so the "live" mark is sent whatever is known here: otherwise only
                    // the fields would go out, the newer re-add would lose to the older removal
                    // on the next pull, and the title would vanish from this device.
                    deleted = LwwMerge.LocalDeleted(false, row.clock, dirty = true)
                    revived = true
                }
                continue
            }
            if (!live) continue
            val value = valueOf(row.field) ?: continue
            val current = fields[row.field]
            if (current != null) {
                if (LwwMerge.compare(current.clock, row.clock) >= 0) continue
                // With a live mark going out, an unchanged value is sent again too: if the
                // account holds a removal this device has not pulled, its floor would otherwise
                // drop the old clocks and leave a live record without its fields.
                if (!revived && !current.dirty && current.value == value) continue
            }
            fields[row.field] = LwwMerge.LocalField(value, row.clock, dirty = true)
        }
        if (cleared != null) {
            val floor = cleared
            fields.entries.removeAll { LwwMerge.compare(it.value.clock, floor) <= 0 }
        }
        state = LwwMerge.LocalState(fields, deleted, cleared)
        val record = (existing ?: StoredRecord(kind, key)).copy(
            workHash = workHash ?: existing?.workHash,
            unitRemoteId = unitRemoteId ?: existing?.unitRemoteId,
            workJson = workJson ?: existing?.workJson,
            state = state,
            rejectReason = null,
            rejectedAt = null,
        )
        store.transaction {
            saveReleasingLocalOnly(record)
            store.deleteDirty(rows)
        }
    }

    /**
     * A record kept only on this device (the user agreed to leave it out of an encryption change) that is edited is sent as a whole:
     * every field and its removal register go out dirty, and it stops being kept back (ADR-0015 §11.13.4). Others are saved as they are.
     */
    private fun saveReleasingLocalOnly(record: StoredRecord) {
        if (!store.isLocalOnly(record.kind, record.key)) {
            store.saveRecord(record)
            return
        }
        val state = record.state
        store.saveRecord(
            record.copy(
                state = state.copy(
                    fields = state.fields.mapValues { it.value.copy(dirty = true) },
                    deleted = state.deleted?.copy(dirty = true),
                ),
            ),
        )
        store.releaseLocalOnly(record.kind, record.key)
    }

    /** `local:` library records carry title/author/kind themselves (records.md §2). */
    private fun promoteLocalLibraryExtras(key: String, manga: Manga, rows: List<DirtyEntry>) {
        val record = store.loadRecord(SyncKinds.LIBRARY, key) ?: return
        val clock = rows.map { it.clock }.maxWithOrNull { a, b -> LwwMerge.compare(a, b) } ?: return
        val author = manga.author?.trim()?.takeIf { it.isNotEmpty() }
        val extras: Map<String, JsonElement> = mapOf(
            "title" to JsonPrimitive(manga.title.trim().ifEmpty { "Untitled" }.truncated(SyncIdentityResolver.MAX_TITLE_CHARS)),
            "author" to (author?.let { JsonPrimitive(it.truncated(SyncIdentityResolver.MAX_TITLE_CHARS)) } ?: JsonNull),
            "contentKind" to JsonPrimitive(identity.contentKindOf(manga, SyncedWork.Local(key.removePrefix("local:")))),
        ) + listOfNotNull(identity.localSourceOf(key.removePrefix("local:"))?.let { SyncLocalSource.FIELD to it })
        val fields = LinkedHashMap(record.state.fields)
        var changed = false
        for ((name, value) in extras) {
            val current = fields[name]
            if (current != null && (current.value == value || LwwMerge.compare(current.clock, clock) >= 0)) continue
            fields[name] = LwwMerge.LocalField(value, clock, dirty = true)
            changed = true
        }
        if (changed) store.saveRecord(record.copy(state = record.state.copy(fields = fields)))
    }

    private fun tombstone(kind: String, rows: List<DirtyEntry>) {
        for (row in rows) {
            val key = row.tombKey
            if (row.field == DirtyEntry.DELETED_FIELD && row.aux == "true" && key != null) {
                val existing = store.loadRecord(kind, key)
                if (existing != null) {
                    val known = existing.state.deleted
                    if (known == null || LwwMerge.compare(row.clock, known.clock) > 0) {
                        val cleared = existing.state.cleared.let { c -> if (c == null || LwwMerge.compare(row.clock, c) > 0) row.clock else c }
                        val remaining = existing.state.fields.filterValues { LwwMerge.compare(it.clock, cleared) > 0 }
                        store.transaction {
                            saveReleasingLocalOnly(
                                existing.copy(
                                    state = LwwMerge.LocalState(remaining, LwwMerge.LocalDeleted(true, row.clock, dirty = true), cleared),
                                    rejectReason = null,
                                    rejectedAt = null,
                                ),
                            )
                        }
                    }
                }
            }
        }
        store.deleteDirty(rows)
    }
}
