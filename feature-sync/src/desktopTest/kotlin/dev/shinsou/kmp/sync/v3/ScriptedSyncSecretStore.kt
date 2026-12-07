package dev.shinsou.kmp.sync.v3

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap

/**
 * A [SyncSecretStore] a test scripts by key (ADR-0015 §11.15.8): [script] gives the next reads of a key a fixed result (then the real value again),
 * [failWrites] and [failRemoves] make the next changes of a key fail as an unavailable store does, [suspendWrite] holds a write until released, and
 * [ops] records every read, write and removal in order.
 */
internal class ScriptedSyncSecretStore(
    private val inner: SyncSecretStore,
    override var protection: SecretProtection = SecretProtection.Protected,
) : SyncSecretStore {
    private val scripted = ConcurrentHashMap<String, ArrayDeque<SecureRead>>()
    private val writeFailures = ConcurrentHashMap<String, Int>()
    private val removeFailures = ConcurrentHashMap<String, Int>()
    private val held = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Unit>>()
    val ops: MutableList<String> = CopyOnWriteArrayList()

    fun script(key: String, vararg results: SecureRead) {
        scripted.getOrPut(key) { ArrayDeque() }.addAll(results)
    }

    fun failWrites(key: String, times: Int) {
        writeFailures[key] = times
    }

    fun failRemoves(key: String, times: Int) {
        removeFailures[key] = times
    }

    /** The next write of [key] waits until the returned deferred is completed. */
    fun suspendWrite(key: String): kotlinx.coroutines.CompletableDeferred<Unit> = kotlinx.coroutines.CompletableDeferred<Unit>().also { held[key] = it }

    override suspend fun read(key: String): SecureRead {
        ops += "read:$key"
        scripted[key]?.let { queue -> synchronized(queue) { queue.removeFirstOrNull() }?.let { return it } }
        return inner.read(key)
    }

    override suspend fun write(key: String, value: String) {
        ops += "write:$key"
        held.remove(key)?.await()
        if (take(writeFailures, key)) throw SecureStorageUnavailableException("scripted write failure of $key")
        inner.write(key, value)
    }

    override suspend fun remove(key: String) {
        ops += "remove:$key"
        if (take(removeFailures, key)) throw SecureStorageUnavailableException("scripted removal failure of $key")
        inner.remove(key)
    }

    private fun take(failures: ConcurrentHashMap<String, Int>, key: String): Boolean {
        val left = failures[key] ?: return false
        if (left <= 0) return false
        failures[key] = left - 1
        return true
    }
}
