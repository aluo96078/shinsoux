package dev.shinsou.kmp.files

/** Adapter point for DataStore, NSUserDefaults, Keychain, or an encrypted desktop store. */
public interface KeyValueStore {
    public suspend fun getString(key: String): String?
    public suspend fun putString(key: String, value: String)
    public suspend fun remove(key: String)
}

/**
 * A [KeyValueStore] a caller can read-modify-write several keys of without another writer in
 * between. Both members are abstract on purpose: a wrapper must decide how it forwards them, so
 * none can silently fall back to a weaker behaviour.
 */
public interface TransactionalKeyValueStore : KeyValueStore {
    /**
     * Whether a value is stored under [key], including one [getString] cannot return because it
     * failed to decrypt. A caller that would overwrite such a value can tell it from a missing one.
     */
    public suspend fun contains(key: String): Boolean

    /**
     * Runs [block] with no other writer between its reads and writes, in this process or another
     * one sharing the same storage. A nested call on the same store, from the same coroutine or
     * one it started, runs inside the outer one.
     */
    public suspend fun <T> exclusive(block: suspend () -> T): T
}
