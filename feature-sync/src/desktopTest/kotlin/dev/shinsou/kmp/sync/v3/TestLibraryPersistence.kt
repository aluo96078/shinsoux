package dev.shinsou.kmp.sync.v3

import app.cash.sqldelight.db.SqlDriver
import dev.shinsou.kmp.content.hotstate.SqlHotStateStore
import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.AppSnapshotJson
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.SnapshotFile
import dev.shinsou.kmp.data.openSnapshotPersistence
import dev.shinsou.kmp.persistence.HotStateStore
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * A real persisted library for a test device (ADR-0015 §11.14.12 D): the snapshot JSON in a file of a temporary directory and, when
 * [hot] is true, the hot rows in the device's own SQLite file (C3, `keepsHotApart`); with [hot] false the whole JSON is written every time
 * (the off-switch). [crash] "kills" the app: the old repository's background writer can no longer reach the disk (a dead process writes nothing),
 * and [reopen] reads what is on disk, as a start does.
 */
internal class TestLibraryPersistence(private val directory: File = Files.createTempDirectory("sync-library").toFile().also { it.deleteOnExit() }, val hot: Boolean = true) {
    private val path = File(directory, "shinsou-state.json")
    private var file = TestSnapshotFile(path)
    private var store: KillableHotStateStore? = null

    fun directoryForTest(): File = directory

    /** The file the current repository writes (a test makes `save` fail through it). */
    val snapshotFile: TestSnapshotFile get() = file

    /** First start: [initial] is the snapshot to start from; later starts read the file. */
    fun open(driver: SqlDriver, initial: AppSnapshot): ShinsouRepository {
        firstSnapshot = initial
        val loaded = if (path.isFile) decode(path.readText()) else initial
        return start(driver, loaded)
    }

    /** What the first start began with: a library that never reached the disk (whole JSON mode writes only on a change) is that again after a kill. */
    private var firstSnapshot: AppSnapshot = AppSnapshot()

    /** What a restart does after the old process is gone: read the JSON, pair it with the rows. */
    fun reopen(driver: SqlDriver): ShinsouRepository {
        crash()
        return start(driver, if (path.isFile) decode(path.readText()) else firstSnapshot)
    }

    /** The old repository's writer is dead from here on: its writes go nowhere. */
    fun crash() {
        file.dead = true
        store?.dead = true
        file.hold?.countDown()
    }

    private fun start(driver: SqlDriver, loaded: AppSnapshot): ShinsouRepository {
        file = TestSnapshotFile(path)
        val rows = if (hot) KillableHotStateStore(SqlHotStateStore(driver)).also { store = it } else null
        val opened = openSnapshotPersistence(loaded, file, rows, hotStateEnabled = hot)
        return ShinsouRepository(opened.snapshot, opened.storage)
    }

    private fun decode(text: String): AppSnapshot = AppSnapshotJson.format.decodeFromString(AppSnapshot.serializer(), text)
}

internal class TestSnapshotFile(private val path: File) : SnapshotFile {
    @Volatile var dead = false

    /** A save of the file fails while this is set (the disk is full). */
    @Volatile var failSaves = false

    /** Every save, as the revision of the JSON written: what reached the disk, in order. */
    val saved: MutableList<Long> = java.util.Collections.synchronizedList(mutableListOf())

    /** While set, a save waits for it (the background writer has not got to the disk yet); [TestLibraryPersistence.crash] releases it, and the save is then dropped. */
    @Volatile var hold: java.util.concurrent.CountDownLatch? = null

    override fun save(json: String) {
        hold?.await()
        if (dead) return
        if (failSaves) throw java.io.IOException("the disk is full")
        val temporary = File(path.parentFile, path.name + ".tmp")
        temporary.writeText(json)
        Files.move(temporary.toPath(), path.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        Regex("\"revision\"\\s*:\\s*(\\d+)").find(json)?.let { saved += it.groupValues[1].toLong() }
    }

    override fun keepCopy(suffix: String, replace: Boolean): Boolean {
        if (!path.isFile) return true
        val target = File(path.parentFile, path.name + suffix)
        if (target.exists() && !replace) return true
        val temporary = File(path.parentFile, target.name + ".tmp")
        path.copyTo(temporary, overwrite = true)
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return true
    }
}

/** The rows store of a repository that can be "killed": once dead, nothing it is asked to write reaches the database. */
internal class KillableHotStateStore(private val inner: HotStateStore) : HotStateStore by inner {
    @Volatile var dead = false

    override fun apply(delta: dev.shinsou.kmp.persistence.HotDelta) {
        if (!dead) inner.apply(delta)
    }

    override fun clear() {
        if (!dead) inner.clear()
    }

    override fun setPairing(pairing: dev.shinsou.kmp.persistence.HotStatePairing?) {
        if (!dead) inner.setPairing(pairing)
    }

    override fun setJournaledJson(json: String?) {
        if (!dead) inner.setJournaledJson(json)
    }

    override fun commit(rows: dev.shinsou.kmp.persistence.HotRows, pairing: dev.shinsou.kmp.persistence.HotStatePairing) {
        if (!dead) inner.commit(rows, pairing)
    }
}
