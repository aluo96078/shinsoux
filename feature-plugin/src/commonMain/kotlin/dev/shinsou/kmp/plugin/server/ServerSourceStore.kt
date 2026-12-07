package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.network.SelfHostedAddressPolicy
import dev.shinsou.kmp.plugin.storage.isSensitivePluginKey
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Persists the server list with its secrets (ADR-0014 §8), as one record under [RECORD_KEY].
 *
 * The record holds every server, each one's revision, password or API key and session token, and
 * the quarantine. Its key name routes it to the platform's encrypted storage ([init] checks
 * that, so a future rename cannot silently write a secret in plain text). Every change reads the
 * record, changes it and writes it back in one write, so a failure or the process ending at any
 * point leaves either the old record or the new one: a server is never stored with another
 * revision's secret, and nothing needs tidying up after.
 *
 * Entries are read one by one. One that a later, stricter rule refuses is first migrated where
 * that cannot change how the server is reached (an address that names its scheme, a start feed
 * path in resolved form). One that still fails, or one past [MAX_SERVERS], moves to the
 * quarantine on the next change; a record that cannot be parsed is kept whole in it, its secrets
 * included. The quarantine is listed in [unreadable]; saving a server with the same instance id
 * repairs it, and [remove] or [clearUnreadable] forget it. It has its own bounds
 * ([MAX_UNREADABLE], [MAX_UNREADABLE_RECORDS], oldest dropped first) and never takes a place from
 * [MAX_SERVERS]. A secret or token is kept only while a server or a quarantined entry names its
 * instance id: one the record holds for any other id is never given to a server added with it.
 *
 * A secret is only ever sent where it was given for: a change to a server's address or sign-in
 * mode that brings no new secret drops the stored one, and a server keeps its kind. When a stored
 * server shares its instance id with a quarantined entry that names another address, kind or
 * sign-in mode, the secret stored for the id may be that entry's: it is withheld (the server
 * needs a sign-in) until a change gives the server a new one, and dropped by a change that does
 * not, or by the write that removes the last such entry (cleared, or pushed out of its bound). A
 * session token belongs to the
 * secret and account it signed in with: a new secret, any of those changes or a new username
 * drops it, and [setToken] stores one only for the revision the sign-in read.
 *
 * Reading never writes. Every change runs in [TransactionalKeyValueStore.exclusive], so another
 * process on the same storage cannot write between its read and its write; once it holds the lock
 * it runs to the end, so what reaches the disk is always published and reported. Each change to a
 * server gives it a new revision, and [restore] undoes a change only while the server is still at
 * the revision that change gave it, so it never undoes a later one.
 *
 * A record that is stored but cannot be opened (it failed to decrypt, or a newer version wrote
 * it) is never overwritten: every change is refused, and only [clearUnreadable] deletes it. Only
 * a record exactly as this version writes it is decoded (see [parse]), so a newer one is never
 * decoded as this one; any other JSON is taken for a newer one, and only text that is no JSON at
 * all for a broken one. A server entry is served only when writing it back loses nothing of it;
 * otherwise it is refused, and kept as it is.
 */
public class ServerSourceStore(private val store: TransactionalKeyValueStore) {
    private val mutex = Mutex()
    private val mutableServers = MutableStateFlow<List<ServerSourceConfig>>(emptyList())
    private val mutableUnreadable = MutableStateFlow<List<UnreadableServer>>(emptyList())
    /** The servers and their secrets as last read, published together. */
    private var entries: List<Entry> = emptyList()
    private var loaded = false
    /** Whether the record as last read holds every stored server: see [opened]. */
    private var opened = false

    public val servers: StateFlow<List<ServerSourceConfig>> = mutableServers.asStateFlow()

    /** Stored entries no current rule accepts, kept encrypted until repaired, removed or cleared. */
    public val unreadable: StateFlow<List<UnreadableServer>> = mutableUnreadable.asStateFlow()

    init {
        check(isSensitivePluginKey(RECORD_KEY)) { "Server secret keys must route to encrypted storage" }
    }

    /**
     * A server with the secret stored with it, from the same read, at [revision] ([setToken]
     * checks it). The secret is never printed.
     */
    public class Entry internal constructor(
        public val config: ServerSourceConfig,
        public val secret: ServerSecret?,
        internal val revision: String? = null,
    ) {
        override fun equals(other: Any?): Boolean = other is Entry && other.config == config && other.secret == secret

        override fun hashCode(): Int = config.hashCode() * 31 + secret.hashCode()

        override fun toString(): String = "Entry(config=$config, hasSecret=${secret != null})"
    }

    /**
     * What a change did to one server: as it was before (null when it is new) and as stored now
     * with its [secret], with what [restore] needs to undo it. No secret is ever printed.
     */
    @Suppress("LongParameterList") // the server before and after, its secret, and what [restore] needs to undo it
    public class Change internal constructor(
        public val previous: ServerSourceConfig?,
        public val next: ServerSourceConfig,
        /** The secret stored with [next] by this change; null when there is none or it cannot be read. */
        public val secret: ServerSecret?,
        internal val revision: String,
        /** The revision the server was stored at before this change; null when it is new. */
        internal val previousRevision: String? = null,
        /** The stored secret the change replaced, as stored; only meaningful when [secretChanged]. */
        internal val previousSecret: JsonElement?,
        internal val secretChanged: Boolean,
        /** The quarantined entries with the server's id this change took out, which [restore] puts back. */
        internal val removedUnreadable: List<JsonElement> = emptyList(),
        /** The last [clearUnreadable] this change saw: after another, [removedUnreadable] stays cleared. */
        internal val unreadableClear: String? = null,
    ) {
        override fun toString(): String = "Change(previous=$previous, next=$next, secretChanged=$secretChanged)"
    }

    /**
     * Reads the record once and writes nothing; what cannot be served moves on the next change.
     * A record that cannot be read is shown as one unreadable entry, and read again next time.
     */
    public suspend fun load(): List<ServerSourceConfig> = mutex.withLock {
        if (!loaded) {
            runCatchingCancellable { store.exclusive { readLocked() } }
                .onSuccess(::publish)
                .onFailure { error ->
                    Log.warnKindOnly(TAG, error) { "Server list could not be read" }
                    publish(Disk(sealed = true))
                }
        }
        mutableServers.value
    }

    /** The servers as last read, each with its secret from the same read. */
    public suspend fun entries(): List<Entry> {
        load()
        return mutex.withLock { entries }
    }

    /**
     * Whether the record as last read could be opened whole, so [entries] is the stored list: a
     * record that could not be (written by a newer version, not read at all, or kept whole because
     * it did not parse) says nothing about which servers are stored.
     */
    internal suspend fun opened(): Boolean = mutex.withLock { opened }

    /** Reads the stored record again (another process may have changed it), then returns [entries]. */
    internal suspend fun reload(): List<Entry> {
        mutex.withLock { loaded = false }
        return entries()
    }

    /** The server as last read; [put], [update] and [remove] read the stored record again. */
    public suspend fun get(instanceId: String): ServerSourceConfig? = load().firstOrNull { it.instanceId == instanceId }

    /**
     * The server as stored now, read again from storage (another process may have changed it),
     * with its secret and the revision it is stored at; null when it is not stored.
     */
    internal suspend fun stored(instanceId: String): Entry? = transaction { disk ->
        disk.servers.firstOrNull { it.instanceId == instanceId }?.let { config ->
            val secret = disk.secrets[instanceId]?.takeUnless { instanceId in disk.withheld }
            Entry(config, secret?.let(::decodeSecret), disk.revisions[instanceId])
        }
    }

    /** The secret stored with the server as last read; see [entries] for both at once. */
    public suspend fun secret(instanceId: String): ServerSecret? = entries().firstOrNull { it.config.instanceId == instanceId }?.secret

    /**
     * Adds or replaces the server with the same instance id, with [secret] when given (null keeps
     * the stored one); it also repairs an unreadable one, keeping its secret only when every
     * unreadable entry with the id names the same address, kind and sign-in mode. A stored server
     * keeps its kind: another kind is a new server, with a new instance id.
     */
    public suspend fun put(config: ServerSourceConfig, secret: ServerSecret? = null): Change = transaction { disk ->
        val instanceId = config.instanceId
        val previous = disk.servers.firstOrNull { it.instanceId == instanceId }
        requireSameKind(previous, config)
        val servers = disk.servers.filterNot { it.instanceId == instanceId } + config
        require(servers.size <= MAX_SERVERS) { "At most $MAX_SERVERS servers can be added" }
        val (repaired, unreadable) = disk.unreadable.partition { instanceIdOf(it) == instanceId }
        // A new server finds no secret: [read] leaves out those no entry names.
        val keepsSecret = previous != null || repaired.all { storedSignInScope(it) == signInScope(config) }
        val next = disk.copy(
            servers = servers,
            secrets = if (keepsSecret) disk.secrets else disk.secrets - instanceId,
            unreadable = unreadable,
        )
        changeLocked(next, previous, config, secret?.let(::encodeSecret), secretChanged = secret != null, removedUnreadable = repaired)
    }

    /**
     * Applies [change] to the server as stored now, with [secret] when given; null, writing
     * nothing, when it is not stored.
     */
    public suspend fun update(
        instanceId: String,
        secret: ServerSecret? = null,
        change: (ServerSourceConfig) -> ServerSourceConfig,
    ): Change? = updateAtRevision(instanceId, secret) { current, _ -> change(current) }

    /** [update], with the revision the server is stored at now passed to [change] as well. */
    internal suspend fun updateAtRevision(
        instanceId: String,
        secret: ServerSecret? = null,
        change: (current: ServerSourceConfig, revision: String?) -> ServerSourceConfig,
    ): Change? = transaction { disk ->
        val current = disk.servers.firstOrNull { it.instanceId == instanceId } ?: return@transaction null
        val config = change(current, disk.revisions[instanceId])
        require(config.instanceId == instanceId) { "A server keeps its instance id" }
        requireSameKind(current, config)
        val (repaired, unreadable) = disk.unreadable.partition { instanceIdOf(it) == instanceId }
        val next = disk.copy(
            servers = disk.servers.map { if (it.instanceId == instanceId) config else it },
            unreadable = unreadable,
        )
        changeLocked(next, current, config, secret?.let(::encodeSecret), secretChanged = secret != null, removedUnreadable = repaired)
    }

    /**
     * Undoes [change]: puts its previous server back, with the secret it replaced and the
     * quarantined entries with its id it took out (newest, so the bound never pushes them out
     * again). Only while the stored server is still at the revision [change] gave it, so a later
     * change (here or in another process, a new secret included) is never undone. A secret that
     * was withheld is not put back ([changeLocked]), so one that may be an entry's is never
     * served. Returns the revision the server is stored at after the undo, or null when it undid
     * nothing.
     */
    public suspend fun restore(change: Change): String? = transaction { disk ->
        val previous = change.previous ?: return@transaction null
        val instanceId = change.next.instanceId
        // Only serving servers have a revision, so one removed since is never brought back.
        if (disk.revisions[instanceId] != change.revision) return@transaction null
        val next = disk.copy(
            servers = disk.servers.map { if (it.instanceId == instanceId) previous else it },
            // Entries the user has cleared since are not brought back.
            unreadable = if (disk.unreadableClear == change.unreadableClear) {
                disk.unreadable + change.removedUnreadable.filterNot { it in disk.unreadable }
            } else {
                disk.unreadable
            },
        )
        changeLocked(next, change.next, previous, change.previousSecret, change.secretChanged).revision
    }

    /**
     * Removes the server and any unreadable entry with its instance id; nothing names the id after
     * that, so its secret and token go in the same write. Returns the server it removed.
     */
    public suspend fun remove(instanceId: String): ServerSourceConfig? = transaction { disk ->
        val removed = disk.servers.firstOrNull { it.instanceId == instanceId }
        writeLocked(
            disk.copy(
                servers = disk.servers.filterNot { it.instanceId == instanceId },
                unreadable = disk.unreadable.filterNot { instanceIdOf(it) == instanceId },
            ),
            touched = setOf(instanceId),
        )
        removed
    }

    /**
     * Forgets every unreadable entry, with the secrets of each instance id no server still uses.
     * A record that cannot be opened is deleted, with every server inside it: none can be read.
     * With [expected] (what the user was shown and confirmed) only while the stored record still
     * holds exactly those: a record that changed meanwhile (another process quarantined more, or
     * wrote one this version cannot open) is left as it is, and false is returned.
     */
    public suspend fun clearUnreadable(expected: List<UnreadableServer>? = null): Boolean = transaction(allowSealed = true) { disk ->
        if (expected != null && !sameUnreadable(unreadableOf(disk), expected)) return@transaction false
        if (disk.sealed) {
            store.remove(RECORD_KEY)
            publish(Disk())
        } else {
            writeLocked(disk.copy(unreadable = emptyList(), unreadableRecords = emptyList(), unreadableClear = newId()))
        }
        true
    }

    /**
     * The session token of the stored server, read from storage on every call, as a sign-in in
     * another process may replace it. Unlike [servers] and [entries], which show the record as last
     * read, it may already belong to a newer revision of the server than the one last published.
     */
    public suspend fun token(instanceId: String): String? =
        store.getString(RECORD_KEY)?.let { raw -> (parse(raw) as? Parsed.Current)?.record?.let(::read) }
            ?.takeIf { disk -> disk.servers.any { it.instanceId == instanceId } && instanceId !in disk.withheld }?.tokens?.get(instanceId)

    /**
     * Stores the session token a sign-in with [issuedFor] got; returns whether it did. Only while
     * that server is still stored at the revision [issuedFor] was read at: a sign-in that ends
     * after the server changed (a new secret or address, or removed and added again with the same
     * id) never stores its token, nor one read without a revision. Null forgets the token of a
     * stored server at any revision.
     */
    public suspend fun setToken(issuedFor: Entry, token: String?): Boolean {
        val instanceId = issuedFor.config.instanceId
        return transaction { disk ->
            val revision = disk.revisions[instanceId]
            val stored = disk.servers.any { it.instanceId == instanceId } &&
                (token == null || revision != null && revision == issuedFor.revision)
            if (stored && disk.tokens[instanceId] != token) {
                writeLocked(disk.copy(tokens = if (token == null) disk.tokens - instanceId else disk.tokens + (instanceId to token)))
            }
            stored
        }
    }

    /** [allowSealed]: only clearing may run on a record that cannot be opened. */
    private suspend fun <T> transaction(allowSealed: Boolean = false, block: suspend (Disk) -> T): T = mutex.withLock {
        // Once it holds the lock a change runs to the end: a record already on disk is never
        // reported as failed, and is always published.
        withContext(NonCancellable) {
            store.exclusive {
                val disk = readLocked()
                // What was read is shown even when the change writes nothing or is refused.
                publish(disk)
                check(!disk.sealed || allowSealed) { "The stored server list cannot be opened" }
                block(disk)
            }
        }
    }

    /**
     * Writes [next] (the record as read, with this change applied to its servers) with [secret]
     * (when [secretChanged]; null removes it) stored for [config]. A change of origin, kind or
     * sign-in mode without a new secret removes the stored one; the [Change] records that as a
     * secret change, so [restore] puts it back.
     */
    @Suppress("LongParameterList") // the record, the server before and after, its secret, and what [restore] needs to undo it
    private suspend fun changeLocked(
        next: Disk,
        previous: ServerSourceConfig?,
        config: ServerSourceConfig,
        secret: JsonElement?,
        secretChanged: Boolean,
        removedUnreadable: List<JsonElement> = emptyList(),
    ): Change {
        val instanceId = config.instanceId
        val rebound = instanceId in next.withheld || previous != null && signInScope(previous) != signInScope(config)
        val replaced = secretChanged || rebound
        val stored = secret.takeIf { secretChanged }
        val secrets = when {
            !replaced -> next.secrets
            stored == null -> next.secrets - instanceId
            else -> next.secrets + (instanceId to stored)
        }
        // A token belongs to the secret and the account that signed in; a new or repaired server has none.
        val keepsToken = previous != null && !replaced && previous.username == config.username
        val tokens = if (keepsToken) next.tokens else next.tokens - instanceId
        // This change settled what the id's secret is: [writeLocked] withholds it again only while
        // a quarantined entry reached elsewhere still shares the id.
        val written = next.copy(secrets = secrets, tokens = tokens, withheld = next.withheld - instanceId)
        val revisions = writeLocked(written, touched = setOf(instanceId))
        return Change(
            previous = previous,
            next = config,
            secret = secrets[instanceId]?.let(::decodeSecret),
            revision = revisions.getValue(instanceId),
            previousRevision = previous?.let { next.revisions[instanceId] },
            // [next] still holds the secret as read: only [secrets] has this change's. A withheld
            // one is never put back: the entry that may own it is gone.
            previousSecret = next.secrets[instanceId]?.takeUnless { instanceId in next.withheld },
            secretChanged = replaced,
            removedUnreadable = removedUnreadable,
            unreadableClear = next.unreadableClear,
        )
    }

    /** The record as stored now. Throws when the storage itself fails. */
    private suspend fun readLocked(): Disk {
        val raw = store.getString(RECORD_KEY) ?: return Disk(sealed = store.contains(RECORD_KEY))
        return when (val parsed = parse(raw)) {
            // Kept whole when it does not parse: it may be the only copy of a server and its secret.
            Parsed.Unparseable -> Disk(unreadableRecords = listOf(raw))
            // Written by a newer version: never rewritten in a form that would lose what it added.
            Parsed.OtherVersion -> Disk(sealed = true, sealedRecord = raw)
            is Parsed.Current -> read(parsed.record)
        }
    }

    /**
     * [record] entry by entry: what no current rule accepts, or what is past [MAX_SERVERS], is
     * refused. A secret no entry names is left out, so it is never given to a server added later
     * with that id (a new server never takes a stored token, and [token] answers only for one).
     * A server that shares its id with a refused entry reached elsewhere is [Disk.withheld].
     */
    private fun read(record: Record): Disk {
        val readable = mutableListOf<ServerSourceConfig>()
        val refused = mutableListOf<JsonElement>()
        record.servers.forEach { entry ->
            val config = decode(entry)
            if (config != null && readable.size < MAX_SERVERS && readable.none { it.instanceId == config.instanceId }) {
                readable += config
            } else {
                refused += entry
            }
        }
        val unreadable = record.unreadable + refused
        val named = readable.mapTo(hashSetOf()) { it.instanceId } + unreadable.mapNotNull(::instanceIdOf)
        return Disk(
            withheld = withheldOf(readable, unreadable),
            servers = readable,
            revisions = record.revisions,
            secrets = record.secrets.filterKeys { it in named },
            tokens = record.tokens,
            unreadable = unreadable,
            unreadableRecords = record.unreadableRecords,
            unreadableClear = record.unreadableClear,
        )
    }

    /**
     * Writes [next] as the record, in one write, and publishes it; returns the revisions it
     * stored. [touched] are the instance ids this change replaced or removed, and get a new
     * revision. The quarantine is bounded only now, after the change, so an entry it removes
     * never pushes another one out; a secret or token nothing names any more goes with it.
     *
     * A server [Disk.withheld] as read stays withheld while a quarantined entry reached elsewhere
     * still shares its id. When this write removes the last such entry (cleared, or pushed out of
     * the bound) without a change to that server settling its secret, the secret and token stored
     * for the id go in the same write: they may still be that entry's, and would otherwise be
     * served from the next read on. The server gets a new revision too, so a sign-in that read it
     * before cannot store a token after.
     */
    private suspend fun writeLocked(next: Disk, touched: Set<String> = emptySet()): Map<String, String> {
        val sorted = sortedServers(next.servers)
        val unreadable = next.unreadable.distinct().takeLast(MAX_UNREADABLE)
        val records = next.unreadableRecords.distinct().takeLast(MAX_UNREADABLE_RECORDS)
        val withheld = withheldOf(sorted, unreadable)
        // Its secret and token go, so a sign-in that read it before must not store a token after.
        val released = next.withheld - withheld
        val revisions = sorted.map { config ->
            // One stored without a revision gets one, so a sign-in can be tied to it.
            val renewed = config.instanceId in touched || config.instanceId in released
            config.instanceId to if (renewed) newId() else next.revisions[config.instanceId] ?: newId()
        }.toMap()
        val named = sorted.mapTo(hashSetOf()) { it.instanceId } + unreadable.mapNotNull(::instanceIdOf)
        val kept = named - released
        val written = Disk(
            withheld = withheld,
            servers = sorted,
            revisions = revisions,
            secrets = next.secrets.filterKeys { it in kept },
            tokens = next.tokens.filterKeys { it in kept },
            unreadable = unreadable,
            unreadableRecords = records,
            unreadableClear = next.unreadableClear,
        )
        val record = Record(
            servers = encode(sorted),
            revisions = revisions,
            secrets = written.secrets,
            tokens = written.tokens,
            unreadable = unreadable,
            unreadableRecords = records,
            unreadableClear = next.unreadableClear,
        )
        val text = json.encodeToString(Record.serializer(), record)
        // Storage encodes the text, which would replace half of a character written as two (an
        // emoji) and read back another secret, token or name: such a write is refused whole.
        require(text.isWellFormedText()) { "Server sources cannot store text holding half of a character" }
        store.putString(RECORD_KEY, text)
        publish(written)
        return revisions
    }

    /**
     * What the record holds that cannot be read, each with a digest of exactly what it is, so a
     * confirmation given for one is never taken for another that looks the same ([clearUnreadable]).
     */
    private fun unreadableOf(disk: Disk): List<UnreadableServer> =
        disk.unreadable.map { UnreadableServer(instanceIdOf(it), stringField(it, "displayName")).withContent("entry", it.toString()) } +
            disk.unreadableRecords.map { UnreadableServer(null, null).withContent("record", it) } +
            listOfNotNull(UnreadableServer(null, null).withContent("sealed", disk.sealedRecord.orEmpty()).takeIf { disk.sealed })

    /** The same entries, each the very content shown: one built elsewhere (no content) never is. */
    private fun sameUnreadable(current: List<UnreadableServer>, shown: List<UnreadableServer>): Boolean =
        current == shown && shown.all { it.content != null }

    private fun publish(disk: Disk) {
        entries = disk.servers.map { config ->
            val secret = disk.secrets[config.instanceId]?.takeUnless { config.instanceId in disk.withheld }
            Entry(config, secret?.let(::decodeSecret), disk.revisions[config.instanceId])
        }
        mutableServers.value = disk.servers
        mutableUnreadable.value = unreadableOf(disk)
        // A record that could not be opened is read again next time: it may open then.
        loaded = !disk.sealed
        // A record kept whole because it did not parse may hold any server: the list is not all there is.
        opened = !disk.sealed && disk.unreadableRecords.isEmpty()
    }

    /**
     * The record as read: [unreadable] includes what the stored servers hold but cannot serve,
     * not yet bounded. [sealed] when a record is stored that cannot be opened.
     */
    private data class Disk(
        val servers: List<ServerSourceConfig> = emptyList(),
        val revisions: Map<String, String> = emptyMap(),
        val secrets: Map<String, JsonElement> = emptyMap(),
        val tokens: Map<String, String> = emptyMap(),
        val unreadable: List<JsonElement> = emptyList(),
        val unreadableRecords: List<String> = emptyList(),
        val sealed: Boolean = false,
        /** Servers whose stored secret and token may be a quarantined entry's: never served. */
        val withheld: Set<String> = emptySet(),
        /** Names the last [clearUnreadable]; null before the first. */
        val unreadableClear: String? = null,
        /** The [sealed] record as read, when it could be read at all (one a newer version wrote). */
        val sealedRecord: String? = null,
    ) {
        override fun toString(): String = "Disk(servers=$servers, unreadable=${unreadable.size}, sealed=$sealed)"
    }

    /**
     * [revisions] each server's revision; [secrets] and [tokens] by instance id; [unreadable]
     * refused entries and [unreadableRecords] whole records that could not be parsed, newest last.
     * A secret is kept as stored, so one this version cannot read is put back unchanged.
     */
    @Serializable
    private data class Record(
        val version: Int = VERSION,
        val servers: List<JsonElement> = emptyList(),
        val revisions: Map<String, String> = emptyMap(),
        val secrets: Map<String, JsonElement> = emptyMap(),
        val tokens: Map<String, String> = emptyMap(),
        val unreadable: List<JsonElement> = emptyList(),
        val unreadableRecords: List<String> = emptyList(),
        /**
         * Names the last [clearUnreadable] ([Change.unreadableClear]); null before the first, and
         * then not written, so a record from before it is still read back exactly as written.
         */
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val unreadableClear: String? = null,
    ) {
        override fun toString(): String = "Record(servers=${servers.size}, unreadable=${unreadable.size})"
    }

    /** A stored record, read version first. */
    private sealed interface Parsed {
        data object Unparseable : Parsed

        /** A version this one cannot read; its other fields are never decoded. */
        data object OtherVersion : Parsed

        class Current(val record: Record) : Parsed
    }

    @Serializable
    private data class StoredSecret(
        val type: String,
        val username: String? = null,
        @SerialName("value") val value: String,
    ) {
        fun toSecret(): ServerSecret = when (type) {
            "basic" -> ServerSecret.Basic(requireNotNull(username), value)
            "api_key" -> ServerSecret.ApiKey(value)
            else -> error("Unknown secret type")
        }

        override fun toString(): String = "StoredSecret(type=$type)"

        companion object {
            fun of(secret: ServerSecret): StoredSecret = when (secret) {
                is ServerSecret.Basic -> StoredSecret("basic", secret.username, secret.password)
                is ServerSecret.ApiKey -> StoredSecret("api_key", null, secret.key)
            }
        }
    }

    /**
     * A stored server no current rule accepts. [instanceId] is null when even that is unreadable.
     * [content] (a digest, never the stored text) tells apart two that look the same: a list shown
     * is published again when only that changed, and [clearUnreadable] removes only what was shown.
     */
    public data class UnreadableServer(val instanceId: String?, val displayName: String?, internal val content: String? = null) {
        internal fun withContent(kind: String, stored: String): UnreadableServer =
            copy(content = "$kind:" + Sha256.hex(stored.encodeToByteArray()))
    }

    public companion object {
        /** The whole list with its secrets; the name routes it to encrypted storage. */
        public const val RECORD_KEY: String = "server.sources.v1.credential"
        public const val MAX_SERVERS: Int = 64
        public const val MAX_UNREADABLE: Int = 64
        public const val MAX_UNREADABLE_RECORDS: Int = 4
        private const val VERSION = 1
        private const val TAG = "ServerSources"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /**
         * [raw] taken for a record of this version only when it is exactly what this version
         * writes: decoded as one and written again, it gives the same text, so no field another
         * version added, no other order, spacing or number, and no repeated key goes unnoticed.
         * Any other JSON may be a newer version's and is never rewritten, one nested deeper than
         * this version ever writes included (it is not even decoded); only text that is no JSON
         * at all ([StrictJson]) is broken.
         */
        private fun parse(raw: String): Parsed = when (StrictJson.check(raw)) {
            StrictJson.Verdict.NOT_JSON -> Parsed.Unparseable
            StrictJson.Verdict.TOO_DEEP -> Parsed.OtherVersion
            StrictJson.Verdict.JSON -> exact(raw)?.let(Parsed::Current) ?: Parsed.OtherVersion
        }

        /**
         * [raw] decoded as a record of this version, when writing it again gives the same text.
         * Writing prints a number as this version reads it (`1e400` cannot be printed at all), so
         * a record holding one written otherwise is not this version's either.
         */
        private fun exact(raw: String): Record? = runCatching { json.decodeFromString(Record.serializer(), raw) }.getOrNull()
            ?.takeIf { it.version == VERSION && runCatching { json.encodeToString(Record.serializer(), it) }.getOrNull() == raw }

        /**
         * Where and how a secret is sent: one given for another of these is never sent. The base
         * URL is normalised, and an OPDS server's is its origin (ADR-0014 §5.2).
         */
        private fun signInScope(config: ServerSourceConfig): List<String?> {
            val fields = json.encodeToJsonElement(ServerSourceConfig.serializer(), config)
            return listOf(config.baseUrl, stringField(fields, "kind"), stringField(fields, "authMode"))
        }

        /** [signInScope] of a stored entry no current rule accepts; null fields where it has none. */
        private fun storedSignInScope(entry: JsonElement): List<String?> = listOf(
            stringField(entry, "baseUrl")?.takeIf { "://" in it }?.let { runCatching { SelfHostedAddressPolicy.parse(it).baseUrl }.getOrNull() },
            stringField(entry, "kind"),
            stringField(entry, "authMode"),
        )

        /** The servers sharing their id with a quarantined entry that names another [signInScope]. */
        private fun withheldOf(servers: List<ServerSourceConfig>, unreadable: List<JsonElement>): Set<String> =
            servers.filter { config ->
                unreadable.any { instanceIdOf(it) == config.instanceId && storedSignInScope(it) != signInScope(config) }
            }.mapTo(hashSetOf()) { it.instanceId }

        private fun requireSameKind(current: ServerSourceConfig?, config: ServerSourceConfig) {
            require(current == null || current.kind == config.kind) { "A server keeps its kind" }
        }

        /**
         * The entry as stored, else in the normal form the add-server flow stores, else null. Only
         * an address that names its scheme is normalised: a bare `nas.lan` would become HTTP and
         * use the stored password without the cleartext consent the add-server flow asks for.
         * Only when writing the server back keeps every field the entry has, as it has it (a
         * field a newer version added, a number this one would print otherwise): the next write
         * stores the server, not the entry.
         */
        private fun decode(entry: JsonElement): ServerSourceConfig? =
            kept(entry) ?: runCatching { kept(migrated(entry.jsonObject)) }.getOrNull()

        private fun kept(entry: JsonElement): ServerSourceConfig? {
            val config = runCatching { json.decodeFromJsonElement(ServerSourceConfig.serializer(), entry) }.getOrNull() ?: return null
            val written = json.encodeToJsonElement(ServerSourceConfig.serializer(), config).jsonObject
            return config.takeIf { entry.jsonObject.all { (name, value) -> written[name] == value } }
        }

        private fun migrated(entry: JsonObject): JsonObject {
            val fields = entry.toMutableMap()
            stringField(entry, "baseUrl")?.takeIf { "://" in it }?.let { fields["baseUrl"] = JsonPrimitive(SelfHostedAddressPolicy.parse(it).baseUrl) }
            stringField(entry, "catalogPath")?.let { fields["catalogPath"] = JsonPrimitive(ServerUrlCredentials.normalizedPathAndQuery(it)) }
            return JsonObject(fields)
        }

        private fun instanceIdOf(entry: JsonElement): String? =
            stringField(entry, "instanceId")?.takeIf(ServerSourceConfig.UUID::matches)

        private fun sortedServers(servers: List<ServerSourceConfig>): List<ServerSourceConfig> =
            servers.sortedWith(compareBy<ServerSourceConfig> { it.createdAtEpochMillis }.thenBy { it.instanceId })

        private fun encode(servers: List<ServerSourceConfig>): List<JsonElement> =
            servers.map { json.encodeToJsonElement(ServerSourceConfig.serializer(), it) }

        private fun encodeSecret(secret: ServerSecret): JsonElement =
            json.encodeToJsonElement(StoredSecret.serializer(), StoredSecret.of(secret))

        private fun decodeSecret(stored: JsonElement): ServerSecret? =
            runCatching { json.decodeFromJsonElement(StoredSecret.serializer(), stored).toSecret() }.getOrNull()

        /** A revision: unique across processes, never reused. */
        @OptIn(ExperimentalUuidApi::class)
        private fun newId(): String = Uuid.random().toString()

        private fun stringField(entry: JsonElement, name: String): String? =
            runCatching { (entry.jsonObject[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull }.getOrNull()
    }
}
