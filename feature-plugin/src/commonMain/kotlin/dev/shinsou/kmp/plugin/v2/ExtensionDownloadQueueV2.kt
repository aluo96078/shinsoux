package dev.shinsou.kmp.plugin.v2

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.domain.model.DownloadState
import dev.shinsou.kmp.domain.model.ExtensionDownloadEntryV2
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.domain.model.sourceFailureMarker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import dev.shinsou.kmp.domain.model.SourceKey
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** What survives a restart for one queued unit; the selection is reissued by the host on restore. */
@Serializable
internal data class ExtensionDownloadRecordV2(
    val sourceKey: SourceKey,
    val remotePublicationId: String,
    val publicationTitle: String,
    val unit: RemoteUnitV2,
    val state: DownloadState,
    val errorMessage: String? = null,
    /** Stopped by the queue itself after repeated failures, not by the user; retried on restart. */
    val autoPaused: Boolean = false,
)

/** Durable storage of the queue, so closing or killing the app does not lose pending downloads. */
internal interface ExtensionDownloadQueueStoreV2 {
    public suspend fun load(): List<ExtensionDownloadRecordV2>
    public suspend fun save(records: List<ExtensionDownloadRecordV2>)

    /** Whether the user paused the whole queue in an earlier run. */
    public suspend fun loadPaused(): Boolean = false
    public suspend fun savePaused(paused: Boolean) {}
}

/**
 * App-scoped download queue for extension v2 units. Downloads previously ran in the detail
 * screen's coroutine scope, so leaving the title cancelled them and nothing reached the
 * Downloads screen. Units run one at a time to stay gentle on the source.
 */
internal class ExtensionDownloadQueueV2(
    private val materialize: suspend (ExtensionUnitSelectionV2) -> Unit,
    /**
     * Remote unit ids whose content is already stored, for the selection's whole publication.
     * Such units complete without a fetch. One lookup answers every queued unit of that title,
     * so re-checking hundreds of finished chapters (after a restart) costs one read, not hundreds.
     */
    private val storedUnitIds: (ExtensionUnitSelectionV2) -> Set<String> = { emptySet() },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val store: ExtensionDownloadQueueStoreV2? = null,
    /** False holds the worker until [open], e.g. while the app is still loading its sources. */
    startOpen: Boolean = true,
    /** Wait before retrying a unit after the database was locked; grows with each retry. */
    private val storageBusyRetryDelayMillis: Long = 2_000L,
) {
    /** This queue's work only: [close] cancels it without touching a scope the caller passed in. */
    private val queueJob = SupervisorJob(scope.coroutineContext[Job])
    private val scope = scope + queueJob

    private val gate = CompletableDeferred<Unit>().apply { if (startOpen) complete(Unit) }

    /** Lets the worker start; queued work restored or enqueued before this waits for it. */
    public fun open() {
        gate.complete(Unit)
    }

    private val _entries = MutableStateFlow<List<ExtensionDownloadEntryV2>>(emptyList())
    public val entries: StateFlow<List<ExtensionDownloadEntryV2>> = _entries.asStateFlow()

    private val lock = Mutex()
    private val saving = Mutex()
    private val selections = mutableMapOf<String, ExtensionUnitSelectionV2>()
    private var worker: Job? = null
    private var activeId: String? = null
    private var activeJob: Job? = null
    private val _paused = MutableStateFlow(false)
    /** Whether the whole queue is paused (by the user, or by itself after repeated failures). */
    public val paused: StateFlow<Boolean> = _paused.asStateFlow()
    /** Set once the user has chosen in this run, so a late [restore] does not undo it. */
    private var pauseChosen = false
    private var persisting = false
    private var consecutiveFailures = 0
    /** Retries per unit after the local database was briefly locked; not download failures. */
    private val storageBusyRetries = mutableMapOf<String, Int>()
    private val failureStreak = mutableListOf<String>()
    private var pausedAfterFailures = false
    private val unissued = mutableListOf<ExtensionDownloadRecordV2>()
    private val saveRequests = MutableStateFlow(0)

    /**
     * Brings back the queue saved by an earlier run and resumes it. [issue] turns a saved record
     * into a live selection (or null when its source is gone). Saving starts only after this, so
     * an empty queue at startup never overwrites the saved one.
     */
    public suspend fun restore(issue: (ExtensionDownloadRecordV2) -> ExtensionUnitSelectionV2?) {
        val loaded = runCatchingCancellable { store?.load().orEmpty() }
        val records = loaded.getOrDefault(emptyList())
        val wasPaused = runCatchingCancellable { store?.loadPaused() == true }.getOrDefault(false)
        lock.withLock {
            if (wasPaused && !pauseChosen) _paused.value = true
            records.forEach { record ->
                val selection = runCatchingCancellable { issue(record) }.getOrNull()
                if (selection == null) {
                    // Its source is not available right now; keep the record for a later run.
                    if (unissued.none { it.key() == record.key() }) unissued += record
                    return@forEach
                }
                unissued.removeAll { it.key() == record.key() }
                val id = entryId(selection)
                if (_entries.value.any { it.id == id }) return@forEach
                selections[id] = selection
                _entries.update {
                    it + ExtensionDownloadEntryV2(
                        id = id,
                        sourceKey = record.sourceKey,
                        remotePublicationId = record.remotePublicationId,
                        remoteUnitId = record.unit.remoteId,
                        publicationTitle = record.publicationTitle,
                        unitTitle = record.unit.title,
                        // Interrupted downloads fetch again; finished ones are re-checked against
                        // storage by the worker (no fetch when the content is still there).
                        // Opening the app again is the same signal as returning to it: units
                        // the queue stopped on its own (network failures) are retried.
                        state = when {
                            record.autoPaused -> DownloadState.QUEUED
                            record.state == DownloadState.DOWNLOADING || record.state == DownloadState.DOWNLOADED ->
                                DownloadState.QUEUED
                            else -> record.state
                        },
                        errorMessage = record.errorMessage.takeUnless { record.autoPaused },
                    )
                }
            }
            startWorkerLocked()
            // A failed read must not be followed by a save, or the saved queue would be replaced
            // by this run's (empty) one. Downloads still work; they just are not saved this run.
            if (store != null && !persisting && loaded.isSuccess) {
                persisting = true
                scope.launch { persist(store) }
            }
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun persist(store: ExtensionDownloadQueueStoreV2) {
        // Debounced: a chapter finishing every second must not rewrite the file every second.
        combine(_entries, saveRequests) { list, _ -> list }.debounce(PERSIST_DEBOUNCE_MS).collect {
            runCatchingCancellable { saveNow(store) }
        }
    }

    /**
     * Saves are serialized and each one captures the queue inside that order, so a slow older
     * save can never land after (and overwrite) a newer one.
     */
    private suspend fun saveNow(store: ExtensionDownloadQueueStoreV2) = saving.withLock {
        store.save(lock.withLock { recordsLocked(_entries.value) })
    }

    /**
     * Saves the queue now instead of after the debounce; throws if it could not be saved. Used
     * where a caller must know the current state is on disk (a pause the system made).
     */
    public suspend fun flush() {
        val target = store ?: return
        // Nothing was restored (or the read failed): saving now would replace the saved queue,
        // and reporting success would tell the caller a state is saved that is not.
        check(lock.withLock { persisting }) { "The download queue was not restored" }
        saveNow(target)
    }

    /**
     * Saves the queue once more and stops it when the app shuts down (R4-8,
     * docs/architecture/0006). The unit in flight is cancelled; it is queued again on restore.
     */
    public suspend fun close() {
        val target = store
        if (target != null && lock.withLock { persisting }) runCatchingCancellable { saveNow(target) }
        queueJob.cancel()
        // What closes after this (the stores) is not used by a download still winding down; a
        // fetch that does not answer the cancel is not waited for beyond a moment.
        withTimeoutOrNull(CLOSE_WAIT_MILLIS) { queueJob.join() }
    }

    private fun recordsLocked(list: List<ExtensionDownloadEntryV2>): List<ExtensionDownloadRecordV2> =
        list.mapNotNull { entry ->
            val selection = selections[entry.id] ?: return@mapNotNull null
            ExtensionDownloadRecordV2(
                sourceKey = selection.sourceKey,
                remotePublicationId = selection.remotePublicationId,
                publicationTitle = selection.publicationTitle,
                unit = selection.unit,
                state = entry.state,
                errorMessage = entry.errorMessage,
                autoPaused = pausedAfterFailures &&
                    (entry.id in failureStreak || entry.state == DownloadState.PAUSED),
            )
        }.let { live ->
            // Saved records whose unit is live again are represented by the live entry.
            val liveKeys = live.mapTo(mutableSetOf()) { it.key() }
            live + unissued.filterNot { it.key() in liveKeys }.distinctBy { it.key() }
        }

    public suspend fun enqueue(units: List<ExtensionUnitSelectionV2>) {
        lock.withLock {
            units.forEach { selection ->
                val id = entryId(selection)
                selections[id] = selection
                val existing = _entries.value.firstOrNull { it.id == id }
                when {
                    existing == null -> _entries.update {
                        it + ExtensionDownloadEntryV2(
                            id = id,
                            sourceKey = selection.sourceKey,
                            remotePublicationId = selection.remotePublicationId,
                            remoteUnitId = selection.unit.remoteId,
                            publicationTitle = selection.publicationTitle,
                            unitTitle = selection.unit.title,
                        )
                    }
                    // DOWNLOADED rows are re-checked against storage when the worker reaches them.
                    existing.state == DownloadState.ERROR || existing.state == DownloadState.DOWNLOADED ->
                        setState(id, DownloadState.QUEUED)
                }
            }
            startWorkerLocked()
        }
    }

    public suspend fun retry(id: String) {
        lock.withLock {
            if (id !in selections) return
            setState(id, DownloadState.QUEUED)
            startWorkerLocked()
        }
    }

    public suspend fun remove(id: String) {
        lock.withLock {
            if (activeId == id) activeJob?.cancel()
            selections.remove(id)
            _entries.update { list -> list.filterNot { it.id == id } }
        }
    }

    /** Drops every queued or finished row of one title, stopping its active download. */
    public suspend fun removePublication(sourceKey: SourceKey, remotePublicationId: String) {
        lock.withLock {
            val ids = _entries.value
                .filter { it.sourceKey.canonicalId == sourceKey.canonicalId && it.remotePublicationId == remotePublicationId }
                .mapTo(mutableSetOf()) { it.id }
            if (activeId in ids) activeJob?.cancel()
            ids.forEach(selections::remove)
            failureStreak.removeAll { it in ids }
            val droppedSaved = unissued.removeAll {
                it.sourceKey.canonicalId == sourceKey.canonicalId && it.remotePublicationId == remotePublicationId
            }
            // Saved-only records are not in [entries]; ask for a save explicitly.
            if (droppedSaved) saveRequests.update { it + 1 }
            _entries.update { list -> list.filterNot { it.id in ids } }
        }
    }

    public suspend fun clearCompleted() {
        lock.withLock {
            val done = _entries.value.filter { it.state == DownloadState.DOWNLOADED }.map { it.id }.toSet()
            done.forEach(selections::remove)
            _entries.update { list -> list.filterNot { it.id in done } }
        }
    }

    /**
     * Picks the queue up again after it paused itself on repeated failures (usually no network),
     * retrying the units that failed in that streak. Called when the app returns to the screen.
     */
    public suspend fun resumeAfterFailures() {
        lock.withLock {
            if (!pausedAfterFailures) return
            pausedAfterFailures = false
            failureStreak.forEach { id ->
                if (_entries.value.any { it.id == id && it.state == DownloadState.ERROR }) setState(id, DownloadState.QUEUED)
            }
            failureStreak.clear()
            consecutiveFailures = 0
            _paused.value = false
            _entries.update { list ->
                list.map { if (it.state == DownloadState.PAUSED) it.copy(state = DownloadState.QUEUED) else it }
            }
            startWorkerLocked()
        }
    }

    public suspend fun setPaused(value: Boolean) {
        lock.withLock {
            // The user's choice replaces an automatic pause.
            pausedAfterFailures = false
            failureStreak.clear()
            consecutiveFailures = 0
            _paused.value = value
            pauseChosen = true
            // Saved at once: the next launch must not start what the user just stopped.
            runCatchingCancellable { store?.savePaused(value) }
                .onFailure { Log.warn("Plugin", it) { "Saving whether downloads are paused failed" } }
            if (value) {
                activeJob?.cancel()
                _entries.update { list ->
                    list.map {
                        if (it.state == DownloadState.QUEUED || it.state == DownloadState.DOWNLOADING) {
                            it.copy(state = DownloadState.PAUSED)
                        } else it
                    }
                }
            } else {
                _entries.update { list ->
                    list.map { if (it.state == DownloadState.PAUSED) it.copy(state = DownloadState.QUEUED) else it }
                }
                startWorkerLocked()
            }
        }
    }

    /**
     * A pause the system asked for: exactly [ids] (saved by the caller beforehand) stop. The
     * queue-wide pause flag is left alone, so a pause the user chose is never lifted by recovery.
     */
    public suspend fun pauseForSystem(ids: Set<String>): Unit = lock.withLock {
        _entries.update { list ->
            list.map {
                if (it.id in ids && (it.state == DownloadState.QUEUED || it.state == DownloadState.DOWNLOADING)) {
                    it.copy(state = DownloadState.PAUSED)
                } else it
            }
        }
        if (activeId in ids) activeJob?.cancel()
    }

    /** Undoes [pauseForSystem] for [ids] (null: every paused entry); entries the user paused stay. */
    public suspend fun resumeAfterSystem(ids: Set<String>?): Unit = lock.withLock {
        _entries.update { list ->
            list.map {
                if (it.state == DownloadState.PAUSED && (ids == null || it.id in ids)) it.copy(state = DownloadState.QUEUED) else it
            }
        }
        startWorkerLocked()
    }

    private fun startWorkerLocked() {
        if (_paused.value || worker?.isActive == true) return
        worker = scope.launch { drain() }
    }

    private suspend fun drain() {
        gate.await()
        while (true) {
            // The queue closing cancels the task in flight as well, which below reads as a pause:
            // without this the unit would be queued again and the loop spin on a scope that
            // starts nothing.
            currentCoroutineContext().ensureActive()
            val next = lock.withLock {
                // Retire under the lock so a concurrent enqueue/resume starts a fresh worker
                // instead of seeing this one still active as it exits.
                if (_paused.value) {
                    worker = null
                    return
                }
                val entry = _entries.value.firstOrNull { it.state == DownloadState.QUEUED } ?: run {
                    worker = null
                    return
                }
                val selection = selections[entry.id]
                when {
                    selection == null -> {
                        setState(entry.id, DownloadState.ERROR, "Download request expired")
                        null
                    }
                    // Re-downloading a title must not fetch chapters that are already offline.
                    // Every queued unit of the same title found in storage settles at once.
                    markStoredLocked(entry, selection) -> null
                    else -> {
                        setState(entry.id, DownloadState.DOWNLOADING)
                        val task = scope.async { materialize(selection) }
                        activeId = entry.id
                        activeJob = task
                        entry.id to task
                    }
                }
            } ?: continue
            val (id, task) = next
            var retryAfterMillis = 0L
            @Suppress("SuspendFunSwallowedCancellation") // Deliberate: a cancelled task is a pause/remove; the loop's ensureActive stops a cancelled worker.
            val failure = try {
                task.await()
                null
            } catch (cancelled: CancellationException) {
                // Only a cancelled download task is a pause/remove; anything else stops the worker.
                if (!task.isCancelled) throw cancelled
                cancelled
            } catch (error: Throwable) {
                error
            }
            lock.withLock {
                activeId = null
                activeJob = null
                if (_entries.value.none { it.id == id }) return@withLock
                when (failure) {
                    null -> {
                        setState(id, DownloadState.DOWNLOADED)
                        storageBusyRetries.remove(id)
                        consecutiveFailures = 0
                        failureStreak.clear()
                    }
                    // The commit may have landed just before the cancel arrived; don't fetch it again.
                    is CancellationException -> setState(
                        id,
                        when {
                            selections[id]?.let { selection ->
                                selection.unit.remoteId in runCatchingCancellable { storedUnitIds(selection) }.getOrDefault(emptySet())
                            } == true ->
                                DownloadState.DOWNLOADED
                            // Paused for the whole queue, or this entry alone (a system pause).
                            _paused.value || _entries.value.firstOrNull { it.id == id }?.state == DownloadState.PAUSED ->
                                DownloadState.PAUSED
                            else -> DownloadState.QUEUED
                        },
                    )
                    // Another part of the app held the local database (sync, indexing): wait and
                    // try the unit again rather than count it towards pausing the whole queue.
                    else -> if (failure.isStorageBusy() && (storageBusyRetries[id] ?: 0) < MAX_STORAGE_BUSY_RETRIES) {
                        val attempt = (storageBusyRetries[id] ?: 0) + 1
                        storageBusyRetries[id] = attempt
                        setState(id, DownloadState.QUEUED)
                        retryAfterMillis = storageBusyRetryDelayMillis * attempt
                    } else {
                        storageBusyRetries.remove(id)
                        setState(id, DownloadState.ERROR, failure.downloadFailureMessage())
                        consecutiveFailures++
                        failureStreak += id
                        // Offline every unit fails in turn; marking hundreds of rows failed churns
                        // the UI and wastes the source. Stop and wait for the app to come back.
                        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                            pausedAfterFailures = true
                            _paused.value = true
                            _entries.update { list ->
                                list.map { if (it.state == DownloadState.QUEUED) it.copy(state = DownloadState.PAUSED) else it }
                            }
                        }
                    }
                }
            }
            if (retryAfterMillis > 0) delay(retryAfterMillis)
        }
    }

    /**
     * Marks every queued unit of [entry]'s title whose content is stored as downloaded; true when
     * [entry] itself was among them.
     */
    private fun markStoredLocked(entry: ExtensionDownloadEntryV2, selection: ExtensionUnitSelectionV2): Boolean {
        val stored = runCatching { storedUnitIds(selection) }.getOrDefault(emptySet())
        if (stored.isEmpty()) return false
        val publication = selection.sourceKey.canonicalId
        _entries.update { list ->
            list.map {
                if (it.state == DownloadState.QUEUED &&
                    it.remoteUnitId in stored &&
                    it.remotePublicationId == entry.remotePublicationId &&
                    it.sourceKey.canonicalId == publication
                ) {
                    it.copy(state = DownloadState.DOWNLOADED, errorMessage = null)
                } else it
            }
        }
        return entry.remoteUnitId in stored
    }

    private fun setState(id: String, state: DownloadState, error: String? = null) {
        _entries.update { list ->
            list.map { if (it.id == id) it.copy(state = state, errorMessage = error) else it }
        }
    }

    public companion object {
        private const val PERSIST_DEBOUNCE_MS = 500L
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val MAX_STORAGE_BUSY_RETRIES = 5
        private const val CLOSE_WAIT_MILLIS = 2_000L

        public fun entryId(selection: ExtensionUnitSelectionV2): String =
            "${selection.sourceKey.canonicalId}|${selection.remotePublicationId}|${selection.unit.remoteId}"
    }
}

private fun ExtensionDownloadRecordV2.key() = Triple(sourceKey.canonicalId, remotePublicationId, unit.remoteId)

/** SQLite reported the database locked by another connection (SQLITE_BUSY and its variants). */
internal fun Throwable.isStorageBusy(): Boolean = generateSequence(this) { it.cause }.take(8).any { error ->
    val text = error.message.orEmpty()
    text.contains("SQLITE_BUSY") || text.contains("database is locked", ignoreCase = true)
}

private fun Throwable.downloadFailureMessage(): String =
    sourceFailureMarker() ?: message ?: "Download failed"

/** Keeps the novel download queue in one JSON file; a damaged file is set aside, not merged. */
internal class ExtensionDownloadQueueFileStoreV2(
    private val fileSystem: dev.shinsou.kmp.files.AppFileSystem,
) : ExtensionDownloadQueueStoreV2 {
    override suspend fun load(): List<ExtensionDownloadRecordV2> {
        val bytes = fileSystem.read(PATH) ?: return emptyList()
        return try {
            json.decodeFromString<List<ExtensionDownloadRecordV2>>(bytes.decodeToString())
        } catch (error: kotlinx.serialization.SerializationException) {
            // Writes are atomic, so this is a real corruption, not a half-written file. Keep a copy
            // for inspection and start over instead of blocking the queue from saving for good.
            Log.warn("Plugin", error) {
                "Failed to decode the download queue file; moved it aside and started empty"
            }
            fileSystem.writeAtomically("$PATH.corrupt", bytes)
            emptyList()
        } catch (error: IllegalArgumentException) {
            Log.warn("Plugin", error) {
                "Invalid download queue contents; moved the file aside and started empty"
            }
            fileSystem.writeAtomically("$PATH.corrupt", bytes)
            emptyList()
        }
    }

    override suspend fun loadPaused(): Boolean = fileSystem.exists(PAUSED_PATH)

    override suspend fun savePaused(paused: Boolean) {
        if (paused) fileSystem.writeAtomically(PAUSED_PATH, byteArrayOf(1)) else fileSystem.delete(PAUSED_PATH)
    }

    override suspend fun save(records: List<ExtensionDownloadRecordV2>) {
        fileSystem.writeAtomically(
            PATH,
            json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ExtensionDownloadRecordV2.serializer()), records)
                .encodeToByteArray(),
        )
    }

    private companion object {
        const val PATH = "extension-v2/download-queue.json"
        const val PAUSED_PATH = "extension-v2/download-queue.paused"
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    }
}
