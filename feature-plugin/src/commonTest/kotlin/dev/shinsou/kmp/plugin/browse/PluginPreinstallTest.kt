package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.contract.AccountPackage
import dev.shinsou.kmp.contract.AccountPackageDirectory
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.plugin.events.KeyValuePluginEventGrantAdmission
import dev.shinsou.kmp.plugin.events.MutablePluginSystemEventAuthorizer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import dev.shinsou.kmp.plugin.manager.PluginManager
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.PluginIndexEntry
import dev.shinsou.kmp.plugin.model.PluginInstallKeys
import dev.shinsou.kmp.plugin.model.PluginManifest
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.network.PluginHostResolution
import dev.shinsou.kmp.plugin.network.PluginHostResolver
import dev.shinsou.kmp.plugin.network.PluginHttpRequest
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.KeyValueExtensionRepositoryStore
import dev.shinsou.kmp.plugin.repository.RepositoryIndex
import dev.shinsou.kmp.plugin.repository.RepositoryIndexAdmission
import dev.shinsou.kmp.plugin.repository.RepositoryIndexSnapshot
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntime
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.trust.ExecutionTierResolver
import dev.shinsou.kmp.plugin.trust.KeyValueRepositorySecurityStateStore
import dev.shinsou.kmp.plugin.trust.LocalPluginBlocklist
import dev.shinsou.kmp.plugin.trust.PluginDeveloperModeStore
import dev.shinsou.kmp.plugin.trust.PluginPackageSecurity
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.PublisherExecutionTierGate
import dev.shinsou.kmp.plugin.trust.PublisherRepositoryTrustPolicy
import dev.shinsou.kmp.plugin.trust.PublisherRevocationStore
import dev.shinsou.kmp.plugin.trust.PublisherTrustStore
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies
import dev.shinsou.kmp.plugin.trust.SandboxOnlyScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.trust.publisherRoot
import dev.shinsou.kmp.plugin.trust.RepositorySignedDocumentType
import dev.shinsou.kmp.plugin.trust.RepositoryTrustException
import dev.shinsou.kmp.plugin.trust.signedPublisherEnvelope
import dev.shinsou.kmp.plugin.trust.signedRevocations
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.assertFailsWith

/** Installing the sync account's packages without approving them: only from a trusted, added repository. */
class PluginPreinstallTest {
    @BeforeTest
    fun initializeCrypto() = runTest { SodiumPrimitives.initialize() }

    private val keys = mutableListOf<dev.shinsou.kmp.crypto.SodiumKeyPair>()

    @AfterTest
    fun destroyKeys() = keys.forEach { SodiumPrimitives.destroy(it.privateKey) }

    private class Engine : ScriptPluginRuntimeFactory {
        val created = mutableListOf<String>()
        override suspend fun create(script: String, manifest: PluginManifest, environment: ScriptPluginEnvironment): ScriptPluginRuntime {
            created += manifest.id
            return NoopScriptPluginRuntimeFactory.create(script, manifest, environment)
        }
    }

    private class Directory(initial: List<AccountPackage> = emptyList()) : AccountPackageDirectory {
        val flow = MutableStateFlow(initial)
        override val packages: StateFlow<List<AccountPackage>> = flow
    }

    /**
     * [onRequest] sees every URL the repository client asks for, before it is answered. With
     * [publisherDocuments] the client pins the trusted publisher's key and answers every request
     * of the repository through it (the publisher documents and the downloads alike).
     */
    private inner class Harness(
        directory: Directory,
        publisherDocuments: (suspend (String) -> PluginHttpResponse)? = null,
        portable: dev.shinsou.kmp.data.ShinsouRepository? = null,
        onRequest: suspend (String) -> Unit = {},
    ) {
        val keyValues = InMemoryPluginKeyValueStore()
        val packages = InMemoryPluginPackageStore()
        val sandbox = Engine()
        val state = KeyValueRepositorySecurityStateStore(keyValues)
        val publishers = PublisherTrustStore(keyValues, state)
        val revocations = PublisherRevocationStore(keyValues, publishers, state)
        val blocklist = LocalPluginBlocklist(keyValues)
        val storage = KeyValuePluginStorage(keyValues)
        val developer = PluginDeveloperModeStore(keyValues)
        val repositories = KeyValueExtensionRepositoryStore(keyValues)
        val client = if (publisherDocuments == null) {
            ExtensionRepositoryClient(
                HttpClient(MockEngine { request -> onRequest(request.url.toString()); respond(SCRIPT) }),
                cacheToken = { 1L },
                repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
                developerRepository = developer::admitsRepository,
            )
        } else {
            ExtensionRepositoryClient(
                HttpClient(MockEngine { respond(SCRIPT) }),
                cacheToken = { 1L },
                repositoryTrustPolicy = PublisherRepositoryTrustPolicy(
                    publishers, blocklist, RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
                ),
                repositorySecurityState = state,
                repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
                repositoryTransport = object : PluginHttpTransport {
                    override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                    override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse =
                        publisherDocuments(request.url)
                },
                developerRepository = developer::admitsRepository,
            )
        }
        val manager = PluginManager(
            repositoryClient = client,
            packageStore = packages,
            verifier = PluginVerifier(KeyValuePluginTrustStore(keyValues)),
            runtimeFactory = SandboxOnlyScriptPluginRuntimeFactory(sandbox),
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) }, storage = storage),
                storage = storage,
            ),
            eventGrantAdmission = KeyValuePluginEventGrantAdmission(keyValues, MutablePluginSystemEventAuthorizer()),
            executionTierGate = PublisherExecutionTierGate(
                publishers,
                ExecutionTierResolver(
                    publishers, revocations, blocklist,
                    developerMode = { developer.state.value.enabled },
                    nowEpochSeconds = { 1_000L },
                ),
            ),
            developerRepository = developer::admitsRepository,
        )
        val adapter = PluginBrowseAdapter(
            manager = manager,
            repositoryClient = client,
            repositoryStore = repositories,
            pluginStorage = storage,
            keyValueStore = keyValues,
            trustStore = KeyValuePluginTrustStore(keyValues),
            packageSecurity = PluginPackageSecurity(publishers, revocations, blocklist, client),
            accountPackages = directory,
            portableRepository = portable,
        )

        /** What the repository publishes; signed (carrying an admission) unless [signed] is false. */
        var signed = true

        init {
            adapter.indexSnapshotFetcher = { _ ->
                RepositoryIndexSnapshot(
                    RepositoryIndex.Plugins(listOf(entry())),
                    if (signed) RepositoryIndexAdmission() else null,
                )
            }
        }

        suspend fun trustPublisher(repository: ExtensionRepository = REPOSITORY): String {
            val key = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
            val publisher = publishers.trustRepository(repository.baseUrl, publisherRoot(key)).publisherId
            revocations.applyRevocations(repository.baseUrl, signedRevocations(key, repository.baseUrl, publisher, expiresAt = 10_000))
            return publisher
        }

        fun packageFor(publisher: String, pluginId: String = PLUGIN_ID) = AccountPackage(
            packageId = PluginInstallKeys.installKey(pluginId, publisher),
            repositoryUrl = REPOSITORY.baseUrl,
            name = "Tier fixture",
            version = "1.0.0",
            versionCode = 1,
        )
    }

    @Test
    fun aRestoredSpellingOfARepositoryStillSyncsItsPublisherAndIsReleasedOnRemoval() = runTest {
        val key = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        var withdrawal: kotlinx.serialization.json.JsonObject? = null
        val h = Harness(Directory(), publisherDocuments = { url ->
            val body = withdrawal?.takeIf { PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in url }
            if (body != null) PluginHttpResponse(200, body.toString().encodeToByteArray()) else PluginHttpResponse(404, ByteArray(0))
        })
        val publisher = h.publishers.trustRepository(REPOSITORY.baseUrl, publisherRoot(key)).publisherId
        h.revocations.applyRevocations(REPOSITORY.baseUrl, signedRevocations(key, REPOSITORY.baseUrl, publisher, expiresAt = 10_000))
        withdrawal = signedRevocations(key, REPOSITORY.baseUrl, publisher, listOf(WITHDRAWN), expiresAt = 10_000, sequence = 2)
        // As a backup restore or a sync can leave it: a trailing slash and an upper-case scheme.
        val restored = ExtensionRepository("HTTPS://repo.example/", "Repo")
        h.repositories.put(restored)

        runCatching { h.adapter.refresh() } // the index itself does not matter here
        assertEquals(listOf(WITHDRAWN), h.revocations.revocations(publisher)?.revokedArtifacts, "the new withdrawal is in effect")

        h.adapter.removeRepository(restored.baseUrl)
        assertTrue(h.repositories.list().isEmpty(), "the stored spelling itself was deleted, not only its trust mapping")
        assertNull(h.publishers.publisherForRepository(REPOSITORY.baseUrl), "the URL's publisher mapping was released")
        assertNotNull(h.publishers.publisher(publisher), "the publisher itself stays")
    }

    @Test
    fun aLocalHttpRepositoryLeftWithDeveloperModeOffIsNotAWarningOnEveryRefresh() = runTest {
        val h = Harness(Directory(), publisherDocuments = { PluginHttpResponse(404, ByteArray(0)) })
        h.repositories.put(REPOSITORY)
        // Left in the settings after developer mode was switched off: the client refuses the URL outright.
        h.repositories.put(ExtensionRepository("http://192.168.1.5/repo", "Local"))
        h.repositories.select(REPOSITORY.baseUrl)
        val records = mutableListOf<Pair<dev.shinsou.kmp.logging.LogLevel, String>>()
        val previousLogger = dev.shinsou.kmp.logging.Log.logger
        val previousLevel = dev.shinsou.kmp.logging.Log.minimumLevel
        dev.shinsou.kmp.logging.Log.logger = dev.shinsou.kmp.logging.Logger { level, _, message, _ -> records += level to message }
        dev.shinsou.kmp.logging.Log.minimumLevel = dev.shinsou.kmp.logging.LogLevel.DEBUG
        try {
            runCatching { h.adapter.refresh() } // the index itself does not matter here
        } finally {
            dev.shinsou.kmp.logging.Log.logger = previousLogger
            dev.shinsou.kmp.logging.Log.minimumLevel = previousLevel
        }
        assertTrue(
            records.none { (level, message) -> level >= dev.shinsou.kmp.logging.LogLevel.WARN && "not being refreshed" in message },
            "an unsyncable local repository is not a warning: $records",
        )
        assertTrue(records.any { (level, message) -> level == dev.shinsou.kmp.logging.LogLevel.DEBUG && "not an admitted repository URL" in message })
    }

    @Test
    fun aRepositoryStoredWithAnIndexFileNameIsRemovedAndReleasedWhateverItsSpelling() = runTest {
        for (spelling in listOf("https://repo.example/index.json", "HTTPS://repo.example/repo.json", "https://repo.example/index.min.json?x=1")) {
            val key = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
            val h = Harness(Directory(), publisherDocuments = { PluginHttpResponse(404, ByteArray(0)) })
            h.publishers.trustRepository(REPOSITORY.baseUrl, publisherRoot(key))
            h.repositories.put(ExtensionRepository(spelling, "Repo"))
            h.repositories.select(spelling)

            h.adapter.removeRepository(REPOSITORY.baseUrl)
            assertTrue(h.repositories.list().isEmpty(), "$spelling was deleted: ${h.repositories.list()}")
            assertNull(h.publishers.publisherForRepository(REPOSITORY.baseUrl), "$spelling: the binding was released")

            // The same, asking by the stored spelling itself.
            h.repositories.put(ExtensionRepository(spelling, "Repo"))
            h.adapter.removeRepository(spelling)
            assertTrue(h.repositories.list().isEmpty(), "$spelling was deleted by its own id")
        }
    }

    @Test
    fun aRepositoryStoredWithAnIndexFileNameCountsAsConfiguredAndRefusesAnotherKey() = runTest {
        for (spelling in listOf("https://repo.example/index.json", "HTTPS://repo.example/repo.json")) {
            val h = Harness(Directory(), publisherDocuments = { impostorRepoJson(it) })
            val publisher = h.trustPublisher()
            h.repositories.put(ExtensionRepository(spelling, "Repo"))

            val prompt = assertNotNull(h.adapter.inspectRepositoryTrust(REPOSITORY.baseUrl))
            assertFailsWith<RepositoryTrustException.KeySubstitution> { h.adapter.trustAndAddRepository(prompt, null) }
            assertEquals(publisher, h.publishers.publisherForRepository(REPOSITORY.baseUrl)?.publisherId, spelling)
        }
    }

    @Test
    fun aBoundRepositoryNotYetMirroredFromThePortableStoreRefusesAnotherKey() = runTest {
        val portable = dev.shinsou.kmp.data.ShinsouRepository()
        val h = Harness(Directory(), portable = portable, publisherDocuments = { impostorRepoJson(it) })
        val publisher = h.trustPublisher()
        // As a restore leaves it: in the portable snapshot, not yet mirrored into the repository store.
        portable.replaceSnapshot(
            portable.currentSnapshot.copy(
                extensionRepositories = listOf(dev.shinsou.kmp.domain.model.ExtensionRepo(baseUrl = REPOSITORY.baseUrl, name = "Repo")),
            ),
        )
        assertTrue(h.repositories.list().isEmpty())

        val prompt = assertNotNull(h.adapter.inspectRepositoryTrust(REPOSITORY.baseUrl))
        assertFailsWith<RepositoryTrustException.KeySubstitution> { h.adapter.trustAndAddRepository(prompt, null) }
        assertEquals(publisher, h.publishers.publisherForRepository(REPOSITORY.baseUrl)?.publisherId, "the binding is unchanged")
    }

    @Test
    fun aNonHttpInvalidRepositoryUrlStillWarnsOnRefresh() = runTest {
        val h = Harness(Directory(), publisherDocuments = { PluginHttpResponse(404, ByteArray(0)) })
        h.repositories.put(REPOSITORY)
        h.repositories.put(ExtensionRepository("ftp://192.168.1.5/repo", "Odd"))
        h.repositories.select(REPOSITORY.baseUrl)
        val records = mutableListOf<Pair<dev.shinsou.kmp.logging.LogLevel, String>>()
        val previousLogger = dev.shinsou.kmp.logging.Log.logger
        val previousLevel = dev.shinsou.kmp.logging.Log.minimumLevel
        dev.shinsou.kmp.logging.Log.logger = dev.shinsou.kmp.logging.Logger { level, _, message, _ -> records += level to message }
        dev.shinsou.kmp.logging.Log.minimumLevel = dev.shinsou.kmp.logging.LogLevel.DEBUG
        try {
            runCatching { h.adapter.refresh() }
        } finally {
            dev.shinsou.kmp.logging.Log.logger = previousLogger
            dev.shinsou.kmp.logging.Log.minimumLevel = previousLevel
        }
        assertTrue(
            records.any { (level, message) -> level >= dev.shinsou.kmp.logging.LogLevel.WARN && "not being refreshed" in message },
            "an invalid non-http URL is still a warning: $records",
        )
    }

    @Test
    fun aTrustedAddedRepositoryPreinstallsThePackageWithoutApprovingIt() = runTest {
        val h = Harness(Directory())
        val publisher = h.trustPublisher()
        val wanted = h.packageFor(publisher)
        h.repositories.put(REPOSITORY)
        val directory = Directory(listOf(wanted))
        val adapter = h.withDirectory(directory)
        adapter.preinstallAccountPackages()

        val stored = assertNotNull(h.packages.get(wanted.packageId))
        assertEquals(publisher, stored.metadata.publisherId, "installed from the trusted publisher, never unsigned")
        assertTrue(h.sandbox.created.isEmpty(), "nothing runs before the user approves")
        assertNotNull(h.manager.pendingEventGrantReview(wanted.packageId), "it waits for the permission review")
        assertTrue(h.keyValues.getString("plugin.packages.preinstalled.v1").orEmpty().contains(wanted.packageId))

        // Titles of a package without a runtime can still be created: its stored manifest names the sources.
        assertNull(h.manager.extensionSourceV2(dev.shinsou.kmp.domain.model.SourceKey(packageId = wanted.packageId, sourceId = SOURCE_ID.toString())))
        val key = assertNotNull(h.manager.installedSourceKey(packageId = wanted.packageId, sourceId = SOURCE_ID.toString()))
        assertEquals(wanted.packageId, key.packageId)
        assertNull(h.manager.installedSourceKey(wanted.packageId, "no-such-source"))
        assertNull(h.manager.installedSourceKey("zh.not-installed", SOURCE_ID.toString()))
    }

    @Test
    fun aRepositoryTheDeviceNeverAddedInstallsNothing() = runTest {
        val h = Harness(Directory())
        val publisher = h.trustPublisher()
        val adapter = h.withDirectory(Directory(listOf(h.packageFor(publisher))))
        adapter.preinstallAccountPackages()
        assertTrue(h.packages.list().isEmpty())

        // Adding and trusting it is what allows the install.
        h.repositories.put(REPOSITORY)
        adapter.preinstallAccountPackages()
        assertEquals(1, h.packages.list().size)
    }

    @Test
    fun anUnsignedOrUntrustedRepositoryInstallsNothing() = runTest {
        val h = Harness(Directory())
        h.repositories.put(REPOSITORY)
        val unknownPublisher = "a".repeat(64)
        val adapter = h.withDirectory(Directory(listOf(h.packageFor(unknownPublisher))))
        adapter.preinstallAccountPackages()
        assertTrue(h.packages.list().isEmpty(), "no publisher is trusted for this repository")

        val publisher = h.trustPublisher()
        h.signed = false
        h.withDirectory(Directory(listOf(h.packageFor(publisher)))).preinstallAccountPackages()
        assertTrue(h.packages.list().isEmpty(), "an unsigned index would make an unsigned install")
    }

    @Test
    fun aPackageTheUserRemovedIsNeverPreinstalledAgain() = runTest {
        val h = Harness(Directory())
        val publisher = h.trustPublisher()
        h.repositories.put(REPOSITORY)
        val wanted = h.packageFor(publisher)
        val adapter = h.withDirectory(Directory(listOf(wanted)))

        h.keyValues.putString("plugin.packages.declined-preinstall.v1", "[\"${wanted.packageId}\"]")
        adapter.preinstallAccountPackages()
        assertTrue(h.packages.list().isEmpty(), "declined")

        h.keyValues.remove("plugin.packages.declined-preinstall.v1")
        adapter.preinstallAccountPackages()
        assertEquals(1, h.packages.list().size)

        // Uninstalling it by hand declines it for good.
        adapter.uninstallExtension(wanted.packageId)
        assertTrue(h.packages.list().isEmpty())
        adapter.preinstallAccountPackages()
        assertTrue(h.packages.list().isEmpty(), "removed on purpose")
        assertTrue(h.keyValues.getString("plugin.packages.declined-preinstall.v1").orEmpty().contains(wanted.packageId))
    }

    @Test
    fun repositoryManagementWaitsForAtMostOnePreinstalledPackage() = runTest {
        val firstDownloading = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val switchRefreshed = CompletableDeferred<Unit>()
        val secondAfterSwitch = CompletableDeferred<Boolean>()
        val h = Harness(Directory()) { url ->
            when {
                "plugins/$PLUGIN_ID.js" in url -> {
                    firstDownloading.complete(Unit)
                    releaseFirst.await()
                }
                "plugins/$SECOND_PLUGIN_ID.js" in url -> secondAfterSwitch.complete(switchRefreshed.isCompleted)
                "repo.example/index" in url -> switchRefreshed.complete(Unit)
            }
        }
        val publisher = h.trustPublisher()
        h.repositories.put(REPOSITORY)
        val adapter = h.withDirectory(
            Directory(listOf(h.packageFor(publisher), h.packageFor(publisher, SECOND_PLUGIN_ID))),
        )
        adapter.indexSnapshotFetcher = { _ ->
            RepositoryIndexSnapshot(
                RepositoryIndex.Plugins(listOf(entry(), entry(SECOND_PLUGIN_ID, SECOND_SOURCE_ID))),
                RepositoryIndexAdmission(),
            )
        }
        withContext(Dispatchers.Default) {
            val preinstall = launch { adapter.preinstallAccountPackages() }
            firstDownloading.await()
            // Reading a new repository's key (the trust dialog) does not wait at all.
            withTimeout(10_000) { runCatching { adapter.inspectRepositoryTrust("https://other.example") } }
            // Switching repositories waits for this one install only, not for the whole list.
            // UNDISPATCHED: the switch reaches its wait before the first install is released;
            // a dispatched launch could start only after the preinstall had moved on.
            val switch = launch(start = CoroutineStart.UNDISPATCHED) { runCatching { adapter.selectRepository(null) } }
            releaseFirst.complete(Unit)
            withTimeout(10_000) {
                switch.join()
                preinstall.join()
            }
        }
        assertTrue(secondAfterSwitch.await(), "the switch ran before the next package was installed")
        assertEquals(2, h.packages.list().size, "and every package still installed afterwards")
    }

    @Test
    fun aPackageThatFailedToPreinstallWaitsBeforeTryingAgain() = runTest {
        val h = Harness(Directory())
        val publisher = h.trustPublisher()
        h.repositories.put(REPOSITORY)
        val adapter = h.withDirectory(Directory(listOf(h.packageFor(publisher))))
        val clock = TestTimeSource()
        adapter.preinstallClock = clock
        adapter.preinstallRetryDelay = 10.minutes
        var fetches = 0
        var offline = true
        adapter.indexSnapshotFetcher = { _ ->
            fetches++
            if (offline) error("repository offline")
            RepositoryIndexSnapshot(RepositoryIndex.Plugins(listOf(entry())), RepositoryIndexAdmission())
        }

        adapter.preinstallAccountPackages()
        assertEquals(1, fetches)
        assertTrue(h.packages.list().isEmpty())

        offline = false
        adapter.preinstallAccountPackages()
        assertEquals(1, fetches, "a package that just failed is not tried again on every refresh")

        clock += 11.minutes
        adapter.preinstallAccountPackages()
        assertEquals(2, fetches)
        assertEquals(1, h.packages.list().size, "tried again once the wait is over")
    }

    @Test
    fun aPublisherWhoseRotationDoesNotArriveInstallsNothingAndTheIndexIsNotFetched() = runTest {
        var rotationArrives = false
        val h = Harness(Directory(), publisherDocuments = { url ->
            if (PublisherTrustStore.ROTATION_DOCUMENT_ID in url && !rotationArrives) awaitCancellation()
            PluginHttpResponse(404, ByteArray(0))
        })
        val publisher = h.trustPublisher()
        h.repositories.put(REPOSITORY)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val adapter = h.withDirectory(Directory(listOf(h.packageFor(publisher))), dispatcher)
        val clock = TestTimeSource()
        adapter.preinstallClock = clock
        adapter.preinstallRetryDelay = 10.minutes
        var fetches = 0
        adapter.indexSnapshotFetcher = { _ ->
            fetches++
            RepositoryIndexSnapshot(RepositoryIndex.Plugins(listOf(entry())), RepositoryIndexAdmission())
        }

        // The repository was never refreshed, so the pre-install fetches its own index; before that it
        // must resolve the publisher's documents, and the rotation never answers (a 4s deadline).
        adapter.preinstallAccountPackages()
        assertEquals(0, fetches, "no index is fetched under a key that may already be rotated away")
        assertTrue(h.packages.list().isEmpty())

        // Once the documents answer (404: nothing published), the pre-install reaches the index again.
        rotationArrives = true
        clock += 11.minutes
        adapter.preinstallAccountPackages()
        assertEquals(1, fetches)
    }

    /** A repo.json signed by a key other than the one the repository is bound to. */
    private suspend fun impostorRepoJson(url: String): PluginHttpResponse {
        if (!url.endsWith("/repo.json")) return PluginHttpResponse(404, ByteArray(0))
        val other = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        val envelope = signedPublisherEnvelope(
            other, REPOSITORY.baseUrl, RepositorySignedDocumentType.REPOSITORY, "repo.json", 1,
            buildJsonObject {
                putJsonObject("meta") {
                    put("name", "Impostor")
                    put("signingKeyFingerprint", publisherRoot(other).fingerprint)
                }
            },
        )
        return PluginHttpResponse(200, envelope.toString().encodeToByteArray())
    }

    /** The harness adapter with its directory replaced (the directory is a constructor argument). */
    private fun Harness.withDirectory(
        directory: Directory,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): PluginBrowseAdapter = PluginBrowseAdapter(
        manager = manager,
        repositoryClient = client,
        repositoryStore = repositories,
        pluginStorage = storage,
        keyValueStore = keyValues,
        trustStore = KeyValuePluginTrustStore(keyValues),
        packageSecurity = PluginPackageSecurity(publishers, revocations, blocklist, client),
        accountPackages = directory,
        defaultDispatcher = dispatcher,
    ).also { adapter ->
        adapter.indexSnapshotFetcher = { _ ->
            RepositoryIndexSnapshot(RepositoryIndex.Plugins(listOf(entry())), if (signed) RepositoryIndexAdmission() else null)
        }
    }

    private companion object {
        const val PLUGIN_ID = "all.preinstall-fixture"
        const val SOURCE_ID = 8_201L
        const val SECOND_PLUGIN_ID = "all.preinstall-second"
        const val SECOND_SOURCE_ID = 8_202L
        const val SCRIPT = "var source = { version: 1 };"
        val WITHDRAWN = "c".repeat(64)
        val REPOSITORY = ExtensionRepository("https://repo.example", "Repo")

        fun entry(id: String = PLUGIN_ID, sourceId: Long = SOURCE_ID) = PluginIndexEntry(
            id = id,
            name = "Tier fixture",
            version = "1.0.0",
            versionCode = 1,
            lang = "all",
            scriptUrl = "plugins/$id.js",
            sources = listOf(SourceIndexEntry(name = "Tier fixture", lang = "all", id = sourceId, baseUrl = "https://source.example", originPolicyVersion = 1)),
            runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
        )
    }
}
