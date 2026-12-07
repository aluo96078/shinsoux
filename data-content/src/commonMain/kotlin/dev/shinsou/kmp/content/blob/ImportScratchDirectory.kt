package dev.shinsou.kmp.content.blob

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.withLock
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/** The name of the import scratch directory inside the content blob directory. */
public const val IMPORT_SCRATCH_DIRECTORY_NAME: String = "import-scratch"

/**
 * Where an import keeps what it must hold on disk instead of in memory (docs/architecture/0011):
 * the decoded text of a large file, or the layout of a large book. Nothing in here outlives the
 * import that wrote it; the files are the import's own and are not content blobs.
 *
 * An import opens a [session], asks it for files with [ImportScratchSession.newFile] and closes
 * it, which deletes the session's files. A crash or a kill leaves files behind; [sweepStale] removes them. A session holds an OS lock on a lock file of its own
 * from its first file until it closes, which is how a second process over the same directory knows the session is live.
 *
 * What is stale is decided by who owns a file, never by how old it is: a file belongs to the session whose name it carries, and a session is
 * live from [openSession] until it is closed, in a process-wide registry (a second instance over the same directory sees it too). [sweepStale]
 * deletes what no live session owns (the files of a previous process, of a session that was closed) and never a live session's file, however long
 * the import has run or is waiting for the user. Sweeping, opening, handing out a path and closing take one lock, so a sweep cannot run
 * between a session's `newFile` and its `close`, nor delete what a closing session is deleting. A session that is never closed (nothing
 * does that now: the places that could drop one hand it over, `unpackedOffCaller`) keeps its files until the process ends; the next start sweeps them.
 *
 * [directoryPath] is created when the first file is, not when this is constructed.
 */
public class ImportScratchDirectory internal constructor(
    private val directory: Path,
    private val fileSystem: FileSystem,
) {
    public constructor(directoryPath: String) : this(directoryPath.toPath(normalize = true), FileSystem.SYSTEM)

    // The registry is keyed by the real path (symlinks resolved, ancestors that exist), so an alias of the directory is the same directory.
    private val key: String = canonicalDirectoryKey(directory, fileSystem)

    /** Where the files are, for asking the volume how much room it has. The directory need not exist yet. */
    public val path: String get() = directory.toString()

    /** Starts an import's use of the directory. Close the session, or its files stay until the process ends. */
    public fun openSession(): ImportScratchSession = ImportScratchSession(this, randomContentUuid()).also { session ->
        ScratchRegistry.lock.withLock { ScratchRegistry.live.getOrPut(key) { HashSet() }.add(session.name) }
    }

    /** Whether an import holds the directory now. */
    public val inUse: Boolean get() = ScratchRegistry.lock.withLock { ScratchRegistry.live[key].orEmpty().isNotEmpty() }

    /**
     * Deletes everything in the directory that no live session owns, and returns how many entries it removed. Safe to call at any time: a
     * session that is open keeps its files, and the call is serialised with every session's file hand-out and close in this process. Another process
     * over the same directory is told apart by the OS lock on each session's `<session>.lock` file ([ScratchFileLock]): a session whose lock cannot
     * be taken is held by a live process and its files are left alone; one whose lock can be taken is over (its process ended, however it ended)
     * and goes with its files. Files no lock file names (left by a version without locks) are deleted.
     */
    public fun sweepStale(): Int = ScratchRegistry.lock.withLock {
        val live = ScratchRegistry.live[key].orEmpty()
        val listed = fileSystem.listOrNull(directory).orEmpty()
        fun ownedBy(entry: Path, session: String) = entry.name.startsWith("$session-") || entry.name == "$session$LOCK_SUFFIX"
        val unlocked = HashMap<String, ScratchFileLock>()
        val heldElsewhere = HashSet<String>()
        listed.filter { it.name.endsWith(LOCK_SUFFIX) }.map { it to it.name.removeSuffix(LOCK_SUFFIX) }.filter { (_, session) -> session !in live }.forEach { (entry, session) ->
            val taken = tryLockScratchFile(entry.toString(), create = false)
            if (taken != null) unlocked[session] = taken else heldElsewhere += session
        }
        val entries = listed.filterNot { entry -> live.any { ownedBy(entry, it) } || heldElsewhere.any { ownedBy(entry, it) } }
        var removed = 0
        // The lock files go last, and after their locks are given up (a file that is open cannot be deleted on Windows).
        for (entry in entries.sortedBy { it.name.endsWith(LOCK_SUFFIX) }) {
            if (entry.name.endsWith(LOCK_SUFFIX)) unlocked.remove(entry.name.removeSuffix(LOCK_SUFFIX))?.release()
            // One undeletable file must not keep the rest; the next sweep tries it again.
            val deleted = try {
                fileSystem.deleteRecursively(entry, mustExist = false)
                true
            } catch (_: okio.IOException) {
                false
            }
            if (deleted) removed += 1
        }
        unlocked.values.forEach(ScratchFileLock::release)
        removed
    }

    /** Hands out the path of the next file of [session] (an error once it is closed); under the registry lock, so a sweep and a close are not between the check and the path. */
    internal fun createFile(session: ImportScratchSession): Path = ScratchRegistry.lock.withLock {
        check(!session.closed) { "The import scratch session is closed" }
        fileSystem.createDirectories(directory)
        if (session.lock == null) lockSession(session)
        directory.resolve("${session.name}-${session.created.size}.tmp").also { session.created += it }
    }

    /**
     * Takes the OS lock of the session's lock file before its first file exists. Whoever else holds or deletes that name (a sweep of another process that
     * saw the file before the lock was taken) costs the session a new name, so a lock that is held is always on a file that is there.
     */
    private fun lockSession(session: ImportScratchSession) {
        repeat(LOCK_ATTEMPTS) {
            val path = directory.resolve("${session.name}$LOCK_SUFFIX")
            val taken = tryLockScratchFile(path.toString(), create = true)
            if (taken != null && fileSystem.exists(path)) {
                session.lock = taken
                session.lockPath = path
                return
            }
            taken?.release()
            val live = ScratchRegistry.live.getOrPut(key) { HashSet() }
            live.remove(session.name)
            session.name = randomContentUuid()
            live.add(session.name)
        }
        throw okio.IOException("The import scratch directory cannot be locked")
    }

    /** Deletes the files of [session] and releases it, once; under the registry lock, so a sweep never runs half way through it. */
    internal fun closeSession(session: ImportScratchSession) {
        ScratchRegistry.lock.withLock {
            if (session.closed) return
            session.closed = true
            for (file in session.created) {
                try {
                    fileSystem.delete(file, mustExist = false)
                } catch (_: okio.IOException) {
                    // Left for the next sweep, which owns it now that the session is not live.
                }
            }
            session.created.clear()
            session.lock?.release()
            session.lock = null
            session.lockPath?.let { path ->
                try {
                    fileSystem.delete(path, mustExist = false)
                } catch (_: okio.IOException) {
                    // An unlocked lock file is a session that is over: the next sweep removes it.
                }
            }
            ScratchRegistry.live[key]?.let { sessions ->
                sessions.remove(session.name)
                if (sessions.isEmpty()) ScratchRegistry.live.remove(key)
            }
        }
    }

    internal val files: FileSystem get() = fileSystem
}

/** The directory's real path: the longest existing prefix canonicalized (symlinks resolved), the rest appended as it is. */
private fun canonicalDirectoryKey(directory: Path, fileSystem: FileSystem): String {
    val absolute = try {
        if (directory.isAbsolute) directory else fileSystem.canonicalize(".".toPath()).resolve(directory)
    } catch (_: okio.IOException) {
        directory
    }
    var existing: Path? = absolute
    val rest = ArrayList<String>()
    while (existing != null) {
        val real = try {
            // java.io.File canonicalization does not follow symlinks on Windows, so the system file system asks for the real path first.
            (if (fileSystem === FileSystem.SYSTEM) realPathOrNull(existing.toString())?.toPath() else null) ?: fileSystem.canonicalize(existing)
        } catch (_: okio.IOException) {
            null
        }
        if (real != null) return rest.asReversed().fold(real) { acc, name -> acc.resolve(name) }.toString()
        rest += existing.name
        existing = existing.parent
    }
    return absolute.toString()
}

private const val LOCK_SUFFIX: String = ".lock"
private const val LOCK_ATTEMPTS: Int = 8

/** The sessions that are open in this process, by directory: what [ImportScratchDirectory.sweepStale] must not touch, and the lock that serialises it with them. */
private object ScratchRegistry {
    val lock = SynchronousLock()
    val live = HashMap<String, MutableSet<String>>()
}

/** One import's files in an [ImportScratchDirectory]. One import owns it; opening, handing out files and closing are safe against a sweep, and against each other. */
public class ImportScratchSession internal constructor(private val owner: ImportScratchDirectory, internal var name: String) {
    // All guarded by the registry lock (ImportScratchDirectory.createFile and closeSession); the name changes only before the first file, when the lock is taken.
    internal var lock: ScratchFileLock? = null
    internal var lockPath: Path? = null
    internal val created = ArrayList<Path>()
    internal var closed = false

    /** The path of a new, empty-to-be file in the directory; it is deleted when the session closes. */
    public fun newFile(): Path = owner.createFile(this)

    /** The file system the paths belong to, for reading and writing them. */
    public val fileSystem: FileSystem get() = owner.files

    /** Deletes the session's files and releases the directory; closing again does nothing. */
    public fun close() {
        owner.closeSession(this)
    }
}

/** Runs [block] in a session of this directory and closes the session whatever happens. */
public inline fun <T> ImportScratchDirectory.withSession(block: (ImportScratchSession) -> T): T {
    val session = openSession()
    try {
        return block(session)
    } finally {
        session.close()
    }
}
