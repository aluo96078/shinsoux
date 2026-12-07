package dev.shinsou.kmp

import dev.shinsou.kmp.sync.v3.SecretProtection
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SyncSecretStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The sync credentials on Android (ADR-0015 §11.15.1): the same encrypted preferences as the plugins, read with three outcomes. */
internal class AndroidSyncSecretStore(
    private val store: AndroidPluginKeyValueStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SyncSecretStore {
    override val protection: SecretProtection = SecretProtection.Protected

    override suspend fun read(key: String): SecureRead = withContext(ioDispatcher) { store.readSecret(key) }

    override suspend fun write(key: String, value: String): Unit = withContext(ioDispatcher) { store.writeSecret(key, value) }

    override suspend fun remove(key: String): Unit = withContext(ioDispatcher) { store.removeSecret(key) }
}
