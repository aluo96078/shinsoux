package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.RemoteEntityKey
import dev.shinsou.kmp.domain.model.RemoteEntityKind
import dev.shinsou.kmp.domain.model.SourceBinding
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.domain.model.encodeTypedLocalChapterUrl
import dev.shinsou.kmp.domain.model.encodeExtensionLibraryPublicationUrl
import dev.shinsou.kmp.domain.model.extensionAcquisitionId
import dev.shinsou.kmp.domain.model.extensionPublicationKey
import dev.shinsou.kmp.domain.model.extensionUnitKey
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.sync.v3.e2ee.PassphraseKdfParams
import dev.shinsou.kmp.sync.v3.e2ee.SecureStorageCapability
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files

/** The v2 extension source shared by every test device. */
internal val TestSourceKey = SourceKey(packageId = "zh.test", sourceId = "zh.test.src")

/** Builds extension-backed titles the way the browse UI does (library URL + typed chapter URLs). */
internal class ExtensionFixtures(
    val publications: MutableMap<PublicationKey, Publication> = HashMap(),
    private val contentRevision: Long = 0,
) {
    fun manga(remoteId: String, title: String, favorite: Boolean = true) = Manga(
        source = 0,
        favorite = favorite,
        dateAdded = 1_700_000_000_000,
        url = encodeExtensionLibraryPublicationUrl(TestSourceKey, remoteId),
        title = title,
        thumbnailUrl = "https://example.com/$remoteId.jpg",
        initialized = true,
    )

    /** Registers the publication graph for [remoteId] and returns the chapter rows for [mangaId]. */
    fun chapters(mangaId: Long, remoteId: String, unitIds: List<String>): List<Chapter> {
        val publicationKey = extensionPublicationKey(TestSourceKey, remoteId)
        val acquisitionId = extensionAcquisitionId(TestSourceKey, remoteId)
        val publicationRemote = RemoteEntityKey(1, TestSourceKey, RemoteEntityKind.PUBLICATION, remoteId, remoteId)
        val units = unitIds.map { unitId ->
            PublicationUnit(
                key = extensionUnitKey(TestSourceKey, remoteId, unitId),
                title = "Chapter $unitId",
                sourceBinding = SourceBinding(
                    sourceKey = TestSourceKey,
                    remoteId = unitId,
                    entityKind = RemoteEntityKind.UNIT,
                    parentPublication = publicationRemote,
                ),
            )
        }
        publications[publicationKey] = Publication(
            key = publicationKey,
            title = remoteId,
            acquisitions = listOf(
                Acquisition(
                    id = acquisitionId,
                    origin = AcquisitionOrigin.ExtensionSource(SourceBinding(TestSourceKey, remoteId)),
                    units = units,
                    contentRevision = contentRevision,
                ),
            ),
        )
        return units.map { unit ->
            Chapter(
                mangaId = mangaId,
                url = encodeTypedLocalChapterUrl(publicationKey, acquisitionId, unit.key),
                name = unit.title,
            )
        }
    }
}

/** One simulated device: its own repository, SQLite file, key store and sync service. */
internal class TestDevice(
    val baseUrl: String,
    val name: String,
    private val http: HttpClient,
    val fixtures: ExtensionFixtures = ExtensionFixtures(),
    val legacy: Map<Long, SourceKey> = emptyMap(),
    initial: AppSnapshot = AppSnapshot(),
    private val pushDebounceMillis: Long = 3_600_000L,
    private val automaticIntervalMillis: Long = 0L,
    private val secureStorage: SecureStorageCapability = SecureStorageCapability.Supported,
    private val passkeyAuthenticator: PasskeyAuthenticator? = null,
    private val recheckWait: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    /** The waits between retries of an encryption change's requests: none by default, so a test does not sit through the backoff. */
    private val transitionWait: suspend (Long) -> Unit = {},
    /** The installation id the app keeps; none by default, so every sign-in is a new device (an app without one). */
    internal var installationIds: SyncInstallationIdStore = SyncInstallationIdStore.None,
    private val transitionTimings: dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings = dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings(),
    /** A real library on disk (the snapshot JSON and the hot rows): `null` keeps it in memory. */
    val libraryPersistence: TestLibraryPersistence? = null,
    private val repositorySyncable: suspend (String) -> Boolean = { true },
    private val repositoriesSyncable: (suspend (Set<String>) -> Set<String>)? = null,
    private val withStorage: Boolean = false,
) {
    constructor(
        server: FakeSyncServer,
        name: String,
        fixtures: ExtensionFixtures = ExtensionFixtures(),
        legacy: Map<Long, SourceKey> = emptyMap(),
        initial: AppSnapshot = AppSnapshot(),
        pushDebounceMillis: Long = 3_600_000L,
        secureStorage: SecureStorageCapability = SecureStorageCapability.Supported,
        passkeyAuthenticator: PasskeyAuthenticator? = null,
        recheckWait: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        installationIds: SyncInstallationIdStore = SyncInstallationIdStore.None,
        transitionTimings: dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings = dev.shinsou.kmp.sync.v3.e2ee.TransitionTimings(),
        libraryPersistence: TestLibraryPersistence? = null,
        repositorySyncable: suspend (String) -> Boolean = { true },
        repositoriesSyncable: (suspend (Set<String>) -> Set<String>)? = null,
        withStorage: Boolean = false,
    ) : this(
        server.baseUrl, name, server.client(), fixtures, legacy, initial, pushDebounceMillis,
        secureStorage = secureStorage, passkeyAuthenticator = passkeyAuthenticator, recheckWait = recheckWait,
        installationIds = installationIds, transitionTimings = transitionTimings, libraryPersistence = libraryPersistence,
        repositorySyncable = repositorySyncable, repositoriesSyncable = repositoriesSyncable, withStorage = withStorage,
    )

    /** A clock the test controls (null: the default); it is read when the service is built. */
    @Volatile var monotonic: (() -> Long)? = null

    /** The wait of the hand-off expiry timer (null: real time); read when the service is built. */
    @Volatile var handoffWait: (suspend (Long) -> Unit)? = null

    /**
     * Whether the service runs the syncs it asks for itself (after an encryption change, for one). Off: such a cycle comes at any moment
     * after the call that asked for it, and on a slow machine that is in the middle of what a test does next. Read when the service is built.
     */
    @Volatile var requestedSyncs: Boolean = false

    /** Runs every time the service reads the clock; lets a test interleave work mid-cycle. */
    @Volatile var onClockRead: (() -> Unit)? = null

    /** How far this device's time is from real time; the test server keeps real time. */
    @Volatile var clockOffsetMillis: Long = 0L

    /** What the installed packages say about their sources; empty means nothing is installed. */
    @Volatile var sources: Map<Pair<String, String>, SyncSourceInfo> = emptyMap()

    /** Runs while the creatable source of a title the account holds is being resolved, as a source that takes a while to answer would. */
    @Volatile var onResolveSource: (suspend () -> Unit)? = null

    /**
     * What a host name resolves to on this device: by default any name resolves to one public address. A test sets it to answer
     * with the user's own network, to fail, or to wait.
     */
    @Volatile var resolveHost: suspend (String) -> List<String> = { listOf("93.184.216.34") }

    /** Whether the test source's package is installed, so titles from it can be created here. */
    @Volatile var sourceInstalled: Boolean = true

    private val file = Files.createTempFile("sync-v3-$name", ".db").toFile().also { it.deleteOnExit() }
    val driver = TestFileSqliteDriver("jdbc:sqlite:${file.absolutePath}")

    /**
     * Where the library snapshot is written, when the device has storage ([withStorage]): a test makes it fail or wait,
     * as a disk does. Nothing is written before it is set to something.
     */
    @Volatile var onPersist: ((String) -> Unit)? = null
    var repository: ShinsouRepository = libraryPersistence?.open(driver, initial)
        ?: if (withStorage) ShinsouRepository(initial, persist = { json: String -> onPersist?.invoke(json) }) else ShinsouRepository(initial)
        private set
    val keyValues = InMemoryKeyValues()

    /** The store the service sees: [keyValues] by default; a test puts a scripted one in front of it ([ScriptedSyncSecretStore]). */
    var secrets: SyncSecretStore = KeyValueSyncSecretStore(keyValues)
    var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private set
    val store = SyncV3Store(driver)
    val legacyKeys = LegacySourceKeyCache().also { cache -> legacy.forEach { (id, key) -> cache.put(id, key) } }
    val identity = SyncIdentityResolver({ fixtures.publications[it] }, legacyKeys::lookup)
    var service = buildService()
        private set

    /** A new service over the same database, key store and library: what a restarted app has. */
    fun restart(): SyncV3Service {
        service.close()
        service = buildService()
        return service
    }

    /**
     * The app is killed (nothing is flushed, `closePersistence` is not called): the old service and repository stop reaching the disk, and the
     * app starts again from what is on disk (the snapshot JSON, the hot rows, the sync tables, the keys), as a new process does. Needs [libraryPersistence].
     */
    fun crashAndReopen(): SyncV3Service {
        val persistence = checkNotNull(libraryPersistence) { "crashAndReopen needs a library on disk" }
        persistence.crash()
        service.close()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        repository = persistence.reopen(driver)
        service = buildService()
        return service
    }

    private fun buildService() = SyncV3Service(
        repository = repository,
        store = store,
        identity = identity,
        legacyKeys = legacyKeys,
        api = SyncApi(http),
        secrets = secrets,
        scope = scope,
        device = SyncDeviceInfo(name, "desktop", "test"),
        resolveLegacySource = { legacy[it] },
        resolveCreatableSource = { pkg, source ->
            onResolveSource?.invoke()
            TestSourceKey.takeIf { sourceInstalled && it.packageId == pkg && it.sourceId == source }
        },
        nowMillis = {
            onClockRead?.invoke()
            System.currentTimeMillis() + clockOffsetMillis
        },
        pushDebounceMillis = pushDebounceMillis,
        autoSyncAfterSignIn = false,
        automaticIntervalMillis = automaticIntervalMillis,
        sourceInfo = { sources },
        secureStorage = secureStorage,
        // The server's smallest accepted cost: unit tests unlock a passphrase in well under a second.
        passphraseKdf = PassphraseKdfParams.Light,
        passkeyAuthenticator = passkeyAuthenticator,
        recheckWait = recheckWait,
        transitionWait = transitionWait,
        handoffWait = handoffWait ?: { kotlinx.coroutines.delay(it) },
        installationIds = installationIds,
        transitionTimings = transitionTimings,
        monotonicMillis = monotonic,
        repositoriesSyncable = repositoriesSyncable ?: { urls -> urls.filterTo(HashSet()) { repositorySyncable(it) } },
        resolveRepositoryHost = { host -> resolveHost(host) },
    ).also { it.requestedSyncsPausedForTest = !requestedSyncs }

    suspend fun signIn(register: Boolean = false, user: String = "alice", password: String = "password-123") {
        val address = SyncNetworkPolicy.parse(baseUrl)
        val result = if (register) {
            service.register(address, user, password, null, null, null)
        } else {
            service.login(address, user, password)
        }
        result.getOrThrow()
    }

    suspend fun sync(): Boolean = service.syncQueued()

    fun close() {
        service.close()
        scope.cancel()
        driver.close()
    }
}

/**
 * The key-value store a device's sync service keeps its tokens in (R5-1: the sync tests are in
 * :feature-sync, which does not see the plugin feature's InMemoryPluginKeyValueStore).
 */
internal class InMemoryKeyValues : KeyValueStore {
    private val values = mutableMapOf<String, String>()
    private val mutex = Mutex()

    /** Runs before a value is read: lets a test make the secure store unavailable for a moment (an exception). */
    @Volatile var beforeGet: (suspend (String) -> Unit)? = null

    override suspend fun getString(key: String): String? {
        beforeGet?.invoke(key)
        return mutex.withLock { values[key] }
    }
    /** Runs before a value is written (outside the lock): lets a test hold a write while it does something else. */
    @Volatile var beforePut: (suspend (String) -> Unit)? = null

    /** Runs after a value was written (outside the lock): lets a test stop "the app" right after a write. */
    @Volatile var afterPut: (suspend (String) -> Unit)? = null

    /** Runs before a key is removed: lets a test make a removal fail. */
    @Volatile var beforeRemove: (suspend (String) -> Unit)? = null

    override suspend fun putString(key: String, value: String) {
        beforePut?.invoke(key)
        mutex.withLock { values[key] = value }
        afterPut?.invoke(key)
    }
    override suspend fun remove(key: String) {
        beforeRemove?.invoke(key)
        mutex.withLock { values.remove(key) }
    }
}

/** The tokens of the slot in use (ADR-0015 §11.14.1); null when there is none. */
internal suspend fun TestDevice.storedSession(): StoredSession? =
    store.meta(SyncV3Service.META_SESSION_SLOT)?.let { slot -> SessionSlots.decode(keyValues.getString(SessionSlots.slotKey(slot))) }

internal suspend fun TestDevice.storedAccessToken(): String? = storedSession()?.accessToken

internal suspend fun TestDevice.storedRefreshToken(): String? = storedSession()?.refreshToken

/** Makes the session hold [refreshToken] (a stolen or old one coming back), in memory and in the slot in use. */
internal suspend fun TestDevice.forgeRefreshToken(refreshToken: String) {
    service.sessionTokensForTest.forgeRefreshTokenForTest(refreshToken)
}

/** What a screen does for the reset: confirm what the account is at now, then send exactly that. */
internal suspend fun dev.shinsou.kmp.sync.v3.e2ee.E2eeManager.resetNow() = reset(prepareReset())

/** The stage of this device's unfinished transition in the journal (null: none; ADR-0015 §11.13.2). */
internal fun TestDevice.openTransitionStage(): String? =
    store.meta(SyncV3Service.META_USER_ID)?.let { user ->
        store.journalQueries.openTransition(store.meta(SyncV3Service.META_SERVER_URL).orEmpty(), user).executeAsList().firstOrNull()?.stage
    }

/** Every journal row of this device (id to stage), finished ones included. */
internal fun TestDevice.journalRows(): Map<String, String> = store.journalQueries.anyTransitions { id, stage -> id to stage }.executeAsList().toMap()
