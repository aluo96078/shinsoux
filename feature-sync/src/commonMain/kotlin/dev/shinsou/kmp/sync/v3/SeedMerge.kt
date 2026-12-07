package dev.shinsou.kmp.sync.v3

/**
 * What a rescan does with the marks that are already there (docs/architecture/0017 sections 9.27, 9.28 and 9.31). The rescan is the seed: a
 * mark for every syncable thing in the snapshot, with the time the snapshot gives it (the time a favorite was set, a chapter was
 * modified, a history row was read) or 0 where it gives none (categories, repositories, settings). Each seed entry is merged with the
 * mark at its place, and only these three happen:
 *
 * - no mark there: the seed goes in, with its own time, as the first sign-in always did;
 * - a removal (`~deleted` true) of a thing the snapshot still has: the snapshot disproves it, so it becomes live again with a clock the
 *   hybrid clock gives after the removal's ([SyncClockKeeper.beating]);
 * - any other mark, a tombstone with a record key of its own included: it stays as it is. Its clock is the one of the edit that made it; a
 *   seed that is later than that is not newer in the sense that matters (it says when the thing was last changed, not that this mark is
 *   wrong), and putting it over the mark would lift the clock of an old edit above what another device did since.
 *
 * The removals of a category or a library entry that carry their record key in the ref (`k:3#uuid`) are marks of a ref of their own,
 * which no seed entry shares: they are never touched.
 */
internal class SeedMerge(private val store: SyncV3Store, private val clocks: SyncClockKeeper) {
    fun write(seed: List<DirtyEntry>) {
        if (seed.isEmpty()) return
        // Only the marks of the things the seed names: a batch of a rescan reads what it needs, not the whole table (section 9.30).
        val held = HashMap<Triple<String, String, String>, DirtyEntry>()
        seed.mapTo(LinkedHashSet()) { it.kind to it.ref }.forEach { (kind, ref) ->
            store.dirtyFor(kind, ref).forEach { held[Triple(it.kind, it.ref, it.field)] = it }
        }
        val out = ArrayList<DirtyEntry>(seed.size)
        for (entry in seed) {
            val mark = held[Triple(entry.kind, entry.ref, entry.field)]
            if (mark == null) out += entry else decide(mark, entry)?.let { out += it }
        }
        out += revivals(held, seed)
        out.chunked(CHUNK).forEach(store::mark)
    }

    /** The entry that goes in over [mark], or null when [mark] stays. */
    private fun decide(mark: DirtyEntry, entry: DirtyEntry): DirtyEntry? = when {
        mark.tombKey != null -> null
        isRemoval(mark) -> entry.copy(clock = clocks.beating(mark.clock, entry.clock))
        else -> null
    }

    /**
     * A removal of a thing that the seed has other entries for but none for its register (a chapter, say): the register goes back to
     * live with a clock after the removal's. Nothing is added for a thing the snapshot does not have.
     */
    private fun revivals(held: Map<Triple<String, String, String>, DirtyEntry>, seed: List<DirtyEntry>): List<DirtyEntry> {
        val clockOf = HashMap<Pair<String, String>, String>()
        seed.forEach { e ->
            val key = e.kind to e.ref
            val known = clockOf[key]
            if (known == null || isNewer(e.clock, known)) clockOf[key] = e.clock
        }
        val seeded = seed.mapTo(HashSet()) { Triple(it.kind, it.ref, it.field) }
        return held.values.filter { isRemoval(it) && it.tombKey == null && Triple(it.kind, it.ref, it.field) !in seeded && (it.kind to it.ref) in clockOf }
            .map { it.copy(clock = clocks.beating(it.clock, clockOf.getValue(it.kind to it.ref)), aux = "false") }
    }

    private fun isRemoval(mark: DirtyEntry): Boolean = mark.field == DirtyEntry.DELETED_FIELD && mark.aux == "true"

    /** [a] is later than [b]; a clock that does not read is older than any that does. */
    private fun isNewer(a: String, b: String): Boolean = runCatching { LwwMerge.compare(a, b) > 0 }.getOrDefault(true)

    private companion object {
        const val CHUNK = 500
    }
}
