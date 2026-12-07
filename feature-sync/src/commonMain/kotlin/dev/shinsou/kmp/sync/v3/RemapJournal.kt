package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.domain.model.ExtensionRepo
import kotlinx.serialization.json.Json

/**
 * What a whole replacement of the library (and, while one waits, every edit of the categories after it) will do to the sync tables once
 * its snapshot is on disk (docs/architecture/0017 section 9.21). Nothing of it is applied when it is written: no binding moves and no mark
 * is stored until the snapshot is durable, so a snapshot that never reaches the file leaves nothing behind to take back.
 *
 * One entry per snapshot revision, in revision order, kept in one meta value ([SyncV3Service.META_PENDING_REMAP]). An entry holds no clock:
 * the marks it writes are stamped when it is applied, so a rebase of the clock cannot make it disagree with anything.
 */
internal data class RemapEntry(
    /** The revision of the snapshot this was worked out for: durable when the file holds this revision or a newer one. */
    val revision: Long,
    /** The process that wrote it: a record of an earlier process is judged by the revision the file had when this one started. */
    val session: String,
    /** The ids whose meaning changes: their marks are cleared and their bindings dropped first, all of them, so ids that swap do not step on each other. */
    val affected: List<Long>,
    /** The marks of a category that keeps its uuid under another id are moved with it, as they stand when it is applied. */
    val moves: List<RemapMove>,
    /** Marks to write, as templates (their clock is empty until applied). */
    val fresh: List<DirtyEntry>,
    /** The repository marks of the diff (clock empty), the repositories they are about, and the URLs the snapshot no longer has: the intents are changed when it is applied. */
    val repoMarks: List<DirtyEntry> = emptyList(),
    val repos: List<ExtensionRepo> = emptyList(),
    val deletedRepos: List<String> = emptyList(),
    /** A whole replacement of the library (as against an edit made while one waits). */
    val whole: Boolean = false,
) {
    /** Whether it can have changed what a local category id means: a whole replacement, or anything that names a category. */
    val touchesCategories: Boolean
        get() = whole || affected.isNotEmpty() || moves.isNotEmpty() || fresh.any { it.kind == SyncKinds.CATEGORY }

    /** The local category ids it names (the ids whose bindings it would change). */
    val categoryIds: Set<Long>
        get() = buildSet {
            addAll(affected)
            moves.forEach { add(it.from); add(it.to) }
            fresh.forEach { mark -> RemapMarkRules.categoryId(mark)?.let(::add) }
        }

    /** Whether the entry says nothing: such an entry is not kept. */
    val isEmpty: Boolean
        get() = affected.isEmpty() && moves.isEmpty() && fresh.isEmpty() && repoMarks.isEmpty() && deletedRepos.isEmpty()
}

internal data class RemapMove(val from: Long, val to: Long, val uuid: String?)

internal object RemapJournal {
    private const val MOVE_FIELDS = 3
    private const val ENTRY = "E|"
    private const val AFFECTED = "A|"
    private const val MOVE = "M|"
    private const val FRESH = "F|"
    private const val REPO_MARK = "R|"
    private const val REPO = "P|"
    private const val REPO_DELETED = "D|"
    private val json = Json { ignoreUnknownKeys = true }

    fun decode(text: String?): List<RemapEntry> = decodeChecked(text).first

    /** The entries that read whole, and whether anything did not; see [read]. */
    fun decodeChecked(text: String?): Pair<List<RemapEntry>, Boolean> = read(text).let { it.entries to it.damaged }

    /**
     * What the journal says: an entry with one line that does not read is damaged as a whole and is left out (never applied in part); lines
     * before the first header belong to no entry and are damage too. A damaged block that may have changed what a category id means, and
     * every entry written after it (they were worked out from it), are left out too, and [JournalRead.cascade] says which category ids
     * (or all of them, when that cannot be told) no longer have a binding to be trusted (section 9.26).
     */
    fun read(text: String?): JournalRead {
        if (text.isNullOrEmpty()) return JournalRead(emptyList(), false, null)
        val reading = Reading()
        for (block in blocks(text)) {
            val entry = parseBlock(block)
            if (entry != null) reading.kept += entry else reading.damage(damageScope(block))
        }
        return reading.finish()
    }

    private fun parseBlock(block: Block): RemapEntry? =
        block.header?.let { h -> header(h.removePrefix(ENTRY).split('|')) }?.also { b -> block.body.forEach(b::accept) }?.build()

    /** What [read] has found so far, in the order of the text. */
    private class Reading {
        val kept = ArrayList<RemapEntry>()
        private var damaged = false
        private var cutoff: Int? = null
        private val ids = HashSet<Long>()
        private var all = false

        fun damage(scope: Scope?) {
            damaged = true
            if (scope == null) return
            if (cutoff == null) cutoff = kept.size
            ids += scope.ids
            all = all || scope.unknown
        }

        fun finish(): JournalRead {
            val from = cutoff ?: return JournalRead(kept.sortedBy { it.revision }, damaged, null)
            val dropped = kept.drop(from)
            dropped.forEach { ids += it.categoryIds }
            return JournalRead(kept.take(from).sortedBy { it.revision }, damaged, CategoryCascade(ids, all, dropped))
        }
    }

    /** A header line and the lines up to the next one; the lines before the first header are a block with no header. */
    private class Block(val header: String?, val body: MutableList<String> = ArrayList())

    private fun blocks(text: String): List<Block> {
        val out = ArrayList<Block>()
        for (line in text.lines()) {
            if (line.startsWith(ENTRY)) out += Block(line) else (out.lastOrNull() ?: Block(null).also { out += it }).body += line
        }
        return out
    }

    private class Scope(val ids: Set<Long>, val unknown: Boolean)

    /** What a damaged block may have done to the categories, as far as its lines can still be read; null when it cannot have touched them. */
    private fun damageScope(block: Block): Scope? {
        val head = block.header?.removePrefix(ENTRY)?.split('|')
        val readable = head != null && header(head) != null
        var touches = !readable || head.getOrNull(2) == "W"
        var unknown = !readable
        val ids = HashSet<Long>()
        for (line in block.body) {
            val named = categoryIdsNamedBy(line) ?: continue
            touches = true
            val parsed = named.map { it.toLongOrNull() }
            ids += parsed.filterNotNull()
            unknown = unknown || parsed.any { it == null } || named.isEmpty()
        }
        return if (touches) Scope(ids, unknown) else null
    }

    /** The texts of the category ids a line names (an affected id, the two ids of a move, the id in the ref of a category mark); null for a line that names none. */
    private fun categoryIdsNamedBy(line: String): List<String>? = when {
        line.startsWith(AFFECTED) -> listOf(line.removePrefix(AFFECTED))
        line.startsWith(MOVE) -> line.removePrefix(MOVE).split('|').take(2)
        line.startsWith(FRESH) || line.startsWith(REPO_MARK) -> categoryRefOf(line)
        else -> null
    }

    /** For a mark line of the `category` kind, the text of the id in its ref (empty if it has none); null for a line of another kind. */
    private fun categoryRefOf(line: String): List<String>? {
        val p = line.drop(2).split('|').map { unesc(it) }
        if (p.firstOrNull() != SyncKinds.CATEGORY) return null
        return listOf(p.getOrNull(1)?.removePrefix("k:")?.substringBefore(REMOVED_REF_SEPARATOR).orEmpty())
    }

    /** `revision|session[|W]`: a revision that is a number, a session that is named, and nothing else after the flag (section 9.25). */
    private fun header(p: List<String>): EntryBuilder? {
        val revision = p.firstOrNull()?.toLongOrNull()?.takeIf { it >= 0 }
        val session = p.getOrNull(1)?.takeIf { it.isNotBlank() }
        val flag = p.getOrNull(2)
        val shaped = p.size <= 3 && (flag == null || flag == "W")
        return if (shaped && revision != null && session != null) EntryBuilder(revision, session, flag == "W") else null
    }

    /** The lines of one entry, collected as they are read. */
    private class EntryBuilder(val revision: Long, val session: String, val whole: Boolean) {
        val affected = ArrayList<Long>()
        val moves = ArrayList<RemapMove>()
        val fresh = ArrayList<DirtyEntry>()
        val repoMarks = ArrayList<DirtyEntry>()
        val repos = ArrayList<ExtensionRepo>()
        val deleted = ArrayList<String>()
        private var damaged = false

        fun accept(line: String) {
            val read = when {
                line.startsWith(AFFECTED) -> line.removePrefix(AFFECTED).toLongOrNull()?.let { affected += it }
                line.startsWith(MOVE) -> acceptMove(line.removePrefix(MOVE).split('|'))
                line.startsWith(FRESH) -> decodeMark(line.removePrefix(FRESH))?.takeIf { it.kind != SyncKinds.REPOSITORY }?.let { fresh += it }
                line.startsWith(REPO_MARK) -> decodeMark(line.removePrefix(REPO_MARK))?.takeIf { it.kind == SyncKinds.REPOSITORY }?.let { repoMarks += it }
                line.startsWith(REPO) -> decodeRepo(line.removePrefix(REPO))?.let { repos += it }
                line.startsWith(REPO_DELETED) -> unesc(line.removePrefix(REPO_DELETED)).takeIf { it.isNotBlank() }?.let { deleted.add(it) }
                else -> null
            }
            if (read == null) damaged = true
        }

        private fun decodeRepo(text: String): ExtensionRepo? =
            runCatching { json.decodeFromString(ExtensionRepo.serializer(), unesc(text)) }.getOrNull()?.takeIf { it.baseUrl.isNotBlank() }

        private fun acceptMove(p: List<String>): Boolean? {
            val from = p.getOrNull(0)?.toLongOrNull()
            val to = p.getOrNull(1)?.toLongOrNull()
            return if (p.size == MOVE_FIELDS && from != null && to != null) moves.add(RemapMove(from, to, p.getOrNull(2)?.ifEmpty { null })) else null
        }

        fun build(): RemapEntry? = if (damaged) null else RemapEntry(revision, session, affected, moves, fresh, repoMarks, repos, deleted, whole)
    }

    /**
     * [entry] after [entries]: always its own entry, one per snapshot revision (docs/architecture/0017 section 9.25). Entries are never
     * merged: a merge keyed an edit to the later revision and so could hold an earlier edit (a deletion that had already reached the disk)
     * back behind a later one that had not. The journal grows by one entry per edit while a replacement waits for the file; that is accepted.
     */
    fun append(entries: List<RemapEntry>, entry: RemapEntry): List<RemapEntry> = entries + entry

    /** Null when there is nothing to keep (the meta is then removed). */
    fun encode(entries: List<RemapEntry>): String? = if (entries.isEmpty()) null else buildList {
        for (e in entries) {
            add("$ENTRY${e.revision}|${e.session}${if (e.whole) "|W" else ""}")
            e.affected.forEach { add("$AFFECTED$it") }
            e.moves.forEach { add("$MOVE${it.from}|${it.to}|${it.uuid.orEmpty()}") }
            e.fresh.forEach { add("$FRESH${encodeMark(it)}") }
            e.repoMarks.forEach { add("$REPO_MARK${encodeMark(it)}") }
            e.repos.forEach { add("$REPO${esc(json.encodeToString(ExtensionRepo.serializer(), it))}") }
            e.deletedRepos.forEach { add("$REPO_DELETED${esc(it)}") }
        }
    }.joinToString("\n")

    /** The bindings as they will be once every entry of [entries] is applied, in order. */
    fun bindingsAfter(base: Map<Long, String>, entries: List<RemapEntry>): Map<Long, String> {
        val bindings = HashMap(base)
        entries.forEach { bindAfter(bindings, it) }
        return bindings
    }

    /** The binding half of applying [entry]; the same function is used to look ahead and to apply, so they cannot disagree. */
    fun bindAfter(bindings: MutableMap<Long, String>, entry: RemapEntry) {
        entry.affected.forEach { bindings.remove(it) }
        entry.moves.forEach { m -> m.uuid?.let { bindings[m.to] = it } }
    }

    private fun esc(text: String): String = text.replace("%", "%25").replace("|", "%7C").replace("\n", "%0A").replace("\r", "%0D")

    private fun unesc(text: String): String = text.replace("%0D", "\r").replace("%0A", "\n").replace("%7C", "|").replace("%25", "%")

    private fun encodeMark(e: DirtyEntry): String =
        listOf(e.kind, e.ref, e.field, e.clock, e.aux.orEmpty(), e.tombKey.orEmpty(), e.tombWork.orEmpty(), e.tombUnit.orEmpty()).joinToString("|") { esc(it) }

    /** A mark that is whole: eight fields, a kind that exists, a ref that belongs to it and says something, a field, a clock that is blank or reads. */
    private fun decodeMark(text: String): DirtyEntry? {
        val p = text.split('|').map { unesc(it) }
        if (p.size != 8) return null
        val mark = DirtyEntry(p[0], p[1], p[2], p[3], p[4].ifEmpty { null }, p[5].ifEmpty { null }, p[6].ifEmpty { null }, p[7].ifEmpty { null })
        return mark.takeIf(RemapMarkRules::valid)
    }
}

/** What a journal read as; see [RemapJournal.read]. */
internal class JournalRead(val entries: List<RemapEntry>, val damaged: Boolean, val cascade: CategoryCascade?)

/** The category ids whose bindings can no longer be trusted, or every one of them ([all]); [discarded] are the entries left out because of the damage. */
internal class CategoryCascade(val ids: Set<Long>, val all: Boolean, val discarded: List<RemapEntry>)

/**
 * Raised by a step of a sync cycle that was about to write the snapshot while a whole replacement waits for its snapshot to be on disk
 * (docs/architecture/0017 section 9.22): nothing is written, what the cycle left (unapplied records, the resync marker) stays, and the
 * cycle ends as deferred.
 */
internal class RemapPendingException : RuntimeException("A replacement of the library is not on disk yet")
