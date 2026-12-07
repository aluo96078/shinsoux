package dev.shinsou.kmp.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Two stores, or two app processes, on one directory never lose each other's writes (ADR-0014 §8). */
class DesktopPluginStateLockTest {
    @Test
    fun aStoreWaitsForAnotherOnTheSameDirectoryToFinishItsExclusiveChange() = runBlocking(Dispatchers.IO) {
        val directory = Files.createTempDirectory("shinsou-state-lock")
        try {
            val first = DesktopPluginKeyValueStore(directory, NoMasterKey)
            val second = DesktopPluginKeyValueStore(directory, NoMasterKey)
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val change = async {
                first.exclusive {
                    val read = first.getString(KEY)
                    holding.complete(Unit)
                    release.await()
                    // A nested call on the same store runs inside the change instead of waiting for it.
                    first.putString(KEY, (read ?: "") + "first")
                }
            }
            holding.await()
            val write = async { second.putString(OTHER_KEY, "second") }
            delay(300)
            assertFalse(write.isCompleted, "waits for the change in progress")
            release.complete(Unit)
            withTimeout(10_000) {
                change.await()
                write.await()
            }
            val reopened = DesktopPluginKeyValueStore(directory, NoMasterKey)
            assertEquals("first", reopened.getString(KEY))
            assertEquals("second", reopened.getString(OTHER_KEY))
            assertTrue(reopened.contains(KEY))
            assertFalse(reopened.contains("plugin.missing"))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun aContextKeptPastItsChangeWaitsForTheNextOne() = runBlocking(Dispatchers.IO) {
        val directory = Files.createTempDirectory("shinsou-state-lock-kept")
        try {
            val store = DesktopPluginKeyValueStore(directory, NoMasterKey)
            var kept: CoroutineContext? = null
            store.exclusive { kept = currentCoroutineContext().minusKey(Job) }
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val change = async {
                store.exclusive {
                    holding.complete(Unit)
                    release.await()
                    store.putString(KEY, "change")
                }
            }
            holding.await()
            val late = async(kept!!) { store.putString(KEY, "late") }
            delay(300)
            assertFalse(late.isCompleted, "the change that context came from has ended")
            release.complete(Unit)
            withTimeout(10_000) {
                change.await()
                late.await()
            }
            assertEquals("late", DesktopPluginKeyValueStore(directory, NoMasterKey).getString(KEY))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun aSectionThatReenteredEndsBeforeTheLockPassesOn() = runBlocking(Dispatchers.IO) {
        val directory = Files.createTempDirectory("shinsou-state-lock-drain")
        try {
            val store = DesktopPluginKeyValueStore(directory, NoMasterKey)
            val scope = this
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var detached: kotlinx.coroutines.Deferred<Unit>? = null
            val first = async {
                store.exclusive {
                    // Not a child of the change: it may outlive it.
                    detached = scope.async(currentCoroutineContext().minusKey(Job)) {
                        store.exclusive {
                            entered.complete(Unit)
                            resume.await()
                            store.putString(KEY, "detached")
                        }
                    }
                    entered.await()
                }
            }
            entered.await()
            val second = async { store.putString(KEY, "second") }
            delay(300)
            assertFalse(first.isCompleted, "the change waits for the section that reentered")
            assertFalse(second.isCompleted)
            resume.complete(Unit)
            withTimeout(10_000) {
                first.await()
                detached!!.await()
                second.await()
            }
            assertEquals("second", DesktopPluginKeyValueStore(directory, NoMasterKey).getString(KEY))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun anotherProcessWaitsForTheLockAndBothWritesSurvive() = runBlocking(Dispatchers.IO) {
        val directory = Files.createTempDirectory("shinsou-state-lock-process")
        try {
            val child = startHolder(directory)
            try {
                awaitLocked(child)
                val store = DesktopPluginKeyValueStore(directory, NoMasterKey)
                store.putString(OTHER_KEY, "parent")
                assertEquals("child", store.getString(KEY), "this write waited for the child's")
                assertTrue(child.waitFor(30, TimeUnit.SECONDS))
                assertEquals(0, child.exitValue())
                val reopened = DesktopPluginKeyValueStore(directory, NoMasterKey)
                assertEquals("child", reopened.getString(KEY))
                assertEquals("parent", reopened.getString(OTHER_KEY))
            } finally {
                child.destroyForcibly()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun aCallCancelledWhileAnotherProcessHoldsTheLockLeavesNoLockBehind() = runBlocking(Dispatchers.IO) {
        val directory = Files.createTempDirectory("shinsou-state-lock-cancel")
        try {
            val child = startHolder(directory)
            try {
                awaitLocked(child)
                val store = DesktopPluginKeyValueStore(directory, NoMasterKey)
                val waiting = launch { store.putString(CANCELLED_KEY, "cancelled") }
                delay(300)
                waiting.cancelAndJoin()
                assertTrue(child.waitFor(30, TimeUnit.SECONDS))
                // A lock the cancelled call left behind would make every later call fail.
                withTimeout(10_000) { store.putString(OTHER_KEY, "after") }
                assertEquals("after", store.getString(OTHER_KEY))
                assertEquals("child", store.getString(KEY))
                assertNull(store.getString(CANCELLED_KEY), "the cancelled call wrote nothing")
            } finally {
                child.destroyForcibly()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun coroutinesAnExclusiveChangeStartsNeverLoseEachOthersWrites() = runBlocking(Dispatchers.IO) {
        val directory = Files.createTempDirectory("shinsou-state-lock-children")
        try {
            val first = DesktopPluginKeyValueStore(directory, NoMasterKey)
            val second = DesktopPluginKeyValueStore(directory, NoMasterKey)
            withTimeout(30_000) {
                first.exclusive {
                    coroutineScope {
                        repeat(WRITERS) { index ->
                            launch { (if (index % 2 == 0) first else second).putString("plugin.lock.k$index", "v$index") }
                        }
                    }
                }
            }
            val reopened = DesktopPluginKeyValueStore(directory, NoMasterKey)
            repeat(WRITERS) { index -> assertEquals("v$index", reopened.getString("plugin.lock.k$index")) }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun twoSpellingsOfOneDirectoryShareOneLock() = runBlocking(Dispatchers.IO) {
        val directory = Files.createTempDirectory("shinsou-state-lock-link")
        val link = directory.resolveSibling(directory.fileName.toString() + "-link")
        try {
            Files.createSymbolicLink(link, directory)
            val real = DesktopPluginKeyValueStore(directory, NoMasterKey)
            val linked = DesktopPluginKeyValueStore(link, NoMasterKey)
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val change = async {
                real.exclusive {
                    holding.complete(Unit)
                    release.await()
                    real.putString(KEY, "real")
                }
            }
            holding.await()
            val write = async { linked.putString(OTHER_KEY, "linked") }
            delay(300)
            assertFalse(write.isCompleted, "waits for the change in progress")
            release.complete(Unit)
            withTimeout(10_000) {
                change.await()
                write.await()
            }
            val reopened = DesktopPluginKeyValueStore(directory, NoMasterKey)
            assertEquals("real", reopened.getString(KEY))
            assertEquals("linked", reopened.getString(OTHER_KEY))
        } finally {
            Files.deleteIfExists(link)
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun changesNestedAcrossTwoDirectoriesNeverWaitForThemselves() = runBlocking(Dispatchers.IO) {
        // In path order: the only order two directories' locks may be nested in.
        val (one, two) = listOf(
            Files.createTempDirectory("shinsou-state-lock-one"),
            Files.createTempDirectory("shinsou-state-lock-two"),
        ).sortedBy { it.toRealPath().resolve("plugin-state.lock") }
        try {
            val first = DesktopPluginKeyValueStore(one, NoMasterKey)
            val second = DesktopPluginKeyValueStore(two, NoMasterKey)
            withTimeout(10_000) {
                first.exclusive {
                    second.exclusive {
                        first.putString(KEY, "one")
                        second.putString(KEY, "two")
                    }
                }
            }
            // The opposite order fails at once instead of waiting for a caller nesting them in path order.
            withTimeout(10_000) {
                second.exclusive {
                    assertFailsWith<IllegalStateException> { first.exclusive { first.putString(KEY, "never") } }
                    assertFailsWith<IllegalStateException> { first.getString(KEY) }
                }
            }
            assertEquals("one", DesktopPluginKeyValueStore(one, NoMasterKey).getString(KEY))
            assertEquals("two", DesktopPluginKeyValueStore(two, NoMasterKey).getString(KEY))
        } finally {
            one.toFile().deleteRecursively()
            two.toFile().deleteRecursively()
        }
    }

    private fun startHolder(directory: Path): Process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").path,
        "-cp",
        System.getProperty("java.class.path"),
        StateLockHolder::class.java.name,
        directory.toString(),
    ).redirectErrorStream(true).start()

    /** The child holds the state file exclusively until it has written its key. */
    private fun awaitLocked(child: Process) {
        val output = child.inputStream.bufferedReader()
        while (true) {
            val line = output.readLine() ?: error("The lock holder exited before taking the lock")
            if (line == StateLockHolder.LOCKED) break
        }
    }

    private companion object {
        const val WRITERS = 64
        const val CANCELLED_KEY = "plugin.lock.cancelled"
        const val KEY = "plugin.lock.test"
        const val OTHER_KEY = "plugin.lock.other"
    }
}

/** No secret is touched in these tests, so no master key is ever read or written. */
internal object NoMasterKey : DesktopMasterKeyStore {
    override fun read(): ByteArray? = error("No master key in this test")
    override fun write(value: ByteArray) = error("No master key in this test")
}

/** Run in a separate JVM: holds the state lock, says so, waits, then writes and lets go. */
internal object StateLockHolder {
    const val LOCKED = "LOCKED"

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking(Dispatchers.IO) {
        val store = DesktopPluginKeyValueStore(Path.of(args.single()), NoMasterKey)
        store.exclusive {
            println(LOCKED)
            System.out.flush()
            delay(1_500)
            store.putString("plugin.lock.test", "child")
        }
    }
}
