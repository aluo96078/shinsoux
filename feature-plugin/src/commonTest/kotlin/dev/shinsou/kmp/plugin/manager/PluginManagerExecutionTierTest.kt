package dev.shinsou.kmp.plugin.manager

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.events.KeyValuePluginEventGrantAdmission
import dev.shinsou.kmp.plugin.events.MutablePluginSystemEventAuthorizer
import dev.shinsou.kmp.crypto.SodiumPrimitives
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.shinsou.kmp.plugin.browse.PluginBrowseAdapter
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.PluginIndexEntry
import dev.shinsou.kmp.plugin.model.PluginInstallKeys
import dev.shinsou.kmp.plugin.model.PluginManifest
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.network.PluginContentHostNotGrantedException
import dev.shinsou.kmp.plugin.network.PluginHostResolution
import dev.shinsou.kmp.plugin.network.PluginHostResolver
import dev.shinsou.kmp.plugin.network.PluginHttpRequest
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryException
import dev.shinsou.kmp.plugin.repository.KeyValueExtensionRepositoryStore
import dev.shinsou.kmp.plugin.repository.RepositoryIndex
import dev.shinsou.kmp.plugin.repository.RepositoryIndexAdmission
import dev.shinsou.kmp.plugin.storage.PluginJson
import kotlinx.serialization.json.encodeToJsonElement
import dev.shinsou.kmp.plugin.runtime.ExtensionArtifactNotReviewedException
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntime
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.storage.PluginPackageStore
import dev.shinsou.kmp.plugin.trust.ExecutionTierResolver
import dev.shinsou.kmp.plugin.trust.KeyValueRepositorySecurityStateStore
import dev.shinsou.kmp.plugin.trust.LocalPluginBlocklist
import dev.shinsou.kmp.plugin.trust.PluginBlockEntry
import dev.shinsou.kmp.plugin.trust.PluginDeveloperModeStore
import dev.shinsou.kmp.plugin.trust.PluginPackageSecurity
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.PublisherExecutionTierGate
import dev.shinsou.kmp.plugin.trust.PublisherRepositoryTrustPolicy
import dev.shinsou.kmp.plugin.trust.PublisherRevocationStore
import dev.shinsou.kmp.plugin.trust.PublisherTrustException
import dev.shinsou.kmp.plugin.trust.PublisherTrustMode
import dev.shinsou.kmp.plugin.trust.PublisherTrustStore
import dev.shinsou.kmp.plugin.trust.RepositorySignedDocumentType
import dev.shinsou.kmp.plugin.trust.RepositoryTrustException
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicy
import dev.shinsou.kmp.plugin.trust.SandboxOnlyScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.trust.publisherRoot
import dev.shinsou.kmp.plugin.trust.signedPublisherEnvelope
import dev.shinsou.kmp.plugin.trust.signedRevocations

/** ADR-0002 §10.1 inside [PluginManager]: the publisher-trust tier decides whether a package runs; it only ever runs in the sandbox. */
class PluginManagerExecutionTierTest {
    @BeforeTest
    fun initializeCrypto() = runTest { SodiumPrimitives.initialize() }

    private class Engine : ScriptPluginRuntimeFactory {
        val created = mutableListOf<String>()
        val permissions = mutableListOf<Set<PluginRuntimePermission>>()
        override suspend fun create(script: String, manifest: PluginManifest, environment: ScriptPluginEnvironment): ScriptPluginRuntime {
            created += manifest.id
            permissions += environment.runtimePermissions
            return NoopScriptPluginRuntimeFactory.create(script, manifest, environment)
        }
    }

    private class Host(
        val keyValues: KeyValueStore = InMemoryPluginKeyValueStore(),
        val packages: PluginPackageStore = InMemoryPluginPackageStore(),
        withSandbox: Boolean = true,
        trustPolicy: RepositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
        /** Serve a signed `index.json` over the pinned-repository transport, as production does. */
        signed: Boolean = false,
    ) {
        val sandbox = Engine()
        val state = KeyValueRepositorySecurityStateStore(keyValues)
        val publishers = PublisherTrustStore(keyValues, state)
        val revocations = PublisherRevocationStore(keyValues, publishers, state)
        val blocklist = LocalPluginBlocklist(keyValues, commitGuard = publishers)
        val trustTokens = HookedTrustTokens(KeyValuePluginTrustStore(keyValues))
        val storage = KeyValuePluginStorage(keyValues)
        val developer = PluginDeveloperModeStore(keyValues)
        val admission = KeyValuePluginEventGrantAdmission(keyValues, MutablePluginSystemEventAuthorizer())
        var script = SCRIPT

        /** The publisher key [trustPublisher] pinned; it signs every index this host serves (signed mode). */
        var signingKey: dev.shinsou.kmp.crypto.SodiumKeyPair? = null
        var publishedEntries: List<PluginIndexEntry> = emptyList()
        private var indexSequence = 0L
        private val signedTransport = object : PluginHttpTransport {
            override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("pinned repository must use resolved transport")
            override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse {
                val path = request.url.substringBefore('?')
                return if (path.endsWith("/index.json")) {
                    val envelope = signedPublisherEnvelope(
                        requireNotNull(signingKey), REPOSITORY.baseUrl, RepositorySignedDocumentType.INDEX, "index.json",
                        ++indexSequence, PluginJson.encodeToJsonElement(publishedEntries),
                    )
                    PluginHttpResponse(200, envelope.toString().encodeToByteArray())
                } else {
                    PluginHttpResponse(200, script.encodeToByteArray())
                }
            }
        }
        val client = if (signed) {
            ExtensionRepositoryClient(
                HttpClient(MockEngine { error("the pinned transport serves every request") }),
                cacheToken = { 1L },
                repositoryTrustPolicy = PublisherRepositoryTrustPolicy(publishers, blocklist, RepositoryTrustPolicies.REQUIRE_CONFIGURED_PIN),
                repositorySecurityState = state,
                repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
                repositoryTransport = signedTransport,
                developerRepository = developer::admitsRepository,
            )
        } else {
            ExtensionRepositoryClient(
                HttpClient(MockEngine { respond(script) }),
                cacheToken = { 1L },
                repositoryTrustPolicy = trustPolicy,
                developerRepository = developer::admitsRepository,
            )
        }
        val manager = PluginManager(
            repositoryClient = client,
            packageStore = packages,
            verifier = PluginVerifier(trustTokens),
            runtimeFactory = SandboxOnlyScriptPluginRuntimeFactory(sandbox.takeIf { withSandbox }),
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) }, storage = storage),
                storage = storage,
            ),
            eventGrantAdmission = admission,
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
    }

    private val keys = mutableListOf<dev.shinsou.kmp.crypto.SodiumKeyPair>()

    /** The local install key of the single installed fixture (publisher-scoped when signed, D6). */
    private suspend fun Host.key(): String = manager.installedPlugins().singleOrNull()?.manifest?.id ?: PLUGIN_ID

    /** The numeric id the fixture's source runs under on this device. */
    private suspend fun Host.sourceId(): Long =
        manager.installedPlugins().singleOrNull()?.manifest?.sources?.singleOrNull()?.id ?: SOURCE_ID

    @kotlin.test.AfterTest
    fun destroyKeys() = keys.forEach { SodiumPrimitives.destroy(it.privateKey) }

    /** Trusts a fresh publisher for [REPOSITORY], with the current (empty) revocation list installs require. */
    private suspend fun Host.trustPublisher(repository: ExtensionRepository = REPOSITORY): String {
        val key = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        signingKey = key
        val publisher = publishers.trustRepository(repository.baseUrl, publisherRoot(key)).publisherId
        revocations.applyRevocations(repository.baseUrl, signedRevocations(key, repository.baseUrl, publisher, expiresAt = 10_000))
        return publisher
    }

    @Test
    fun aTrustedPublishersApprovedPackageRunsInTheSandbox() = runTest {
        val host = Host()
        val publisher = host.trustPublisher()
        host.manager.install(REPOSITORY, entry())
        assertEquals(publisher, host.packages.get(host.key())!!.metadata.publisherId)
        assertTrue(host.sandbox.created.isEmpty(), "nothing runs before the user approves")
        host.manager.approveCurrentEventGrantReview(host.key(), emptySet())
        assertEquals(listOf(host.key()), host.sandbox.created)
        assertNotNull(host.manager.source(host.sourceId()))
    }

    @Test
    fun onlyGrantedItemsReachTheRuntimeAndAnUpdateAskingNothingNewKeepsThem() = runTest {
        val host = Host()
        host.trustPublisher()
        val first = entry().copy(
            runtimePermissions = setOf(
                PluginRuntimePermission.EXECUTE_SCRIPT, PluginRuntimePermission.NETWORK,
                PluginRuntimePermission.COOKIE_STORAGE, PluginRuntimePermission.COOKIE_READ,
            ),
        )
        host.manager.install(REPOSITORY, first)
        val review = assertNotNull(host.manager.pendingEventGrantReview(host.key()))
        // The user turns COOKIE_READ off.
        val selection = dev.shinsou.kmp.plugin.events.PluginGrantSelection(
            hostPermissions = emptySet(),
            runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT, PluginRuntimePermission.NETWORK, PluginRuntimePermission.COOKIE_STORAGE),
            contentHostSuffixes = emptySet(),
        )
        host.manager.approveEventGrantReview(host.key(), review, emptySet(), selection)
        assertEquals(selection.runtimePermissions, host.sandbox.permissions.last())

        // D4: same publisher, nothing new requested — it runs at once and the choice is kept.
        assertNull(host.manager.updateReviewPreview(REPOSITORY, first.copy(version = "1.1.0", versionCode = 2)))
        host.manager.install(REPOSITORY, first.copy(version = "1.1.0", versionCode = 2))
        assertNull(host.manager.pendingEventGrantReview(host.key()))
        assertEquals(selection, host.manager.grantedSelection(host.key()))
        assertEquals(selection.runtimePermissions, host.sandbox.permissions.last())
        assertNotNull(host.manager.source(host.sourceId()))

        // Settings withdraw an item: the runtime is rebuilt without it.
        val narrower = selection.copy(runtimePermissions = selection.runtimePermissions - PluginRuntimePermission.COOKIE_STORAGE)
        host.manager.narrowGrant(host.key(), narrower)
        assertEquals(narrower.runtimePermissions, host.sandbox.permissions.last())

        // An update asking for something new is previewed first: until accepted, nothing changes.
        val asking = first.copy(version = "1.2.0", versionCode = 3, runtimePermissions = first.runtimePermissions!! + PluginRuntimePermission.CREDENTIAL_ACCESS)
        // Without a digest the preview could not name the artifact: no preview (regular review).
        assertNull(host.manager.updateReviewPreview(REPOSITORY, asking))
        val digest = Sha256.hex(SCRIPT.encodeToByteArray())
        val preview = assertNotNull(host.manager.updateReviewPreview(REPOSITORY, asking.copy(sha256 = digest)))
        assertEquals(digest, preview.review.artifact.sha256)
        assertTrue(PluginRuntimePermission.CREDENTIAL_ACCESS in preview.review.requestedRuntimePermissions)
        assertEquals("1.2.0", preview.review.artifact.version)
        assertNotNull(host.manager.source(host.sourceId()))
        // Installed without approving it, it waits for a fresh review and does not run.
        host.manager.install(
            REPOSITORY,
            first.copy(version = "1.2.0", versionCode = 3, runtimePermissions = first.runtimePermissions!! + PluginRuntimePermission.CREDENTIAL_ACCESS),
        )
        assertNotNull(host.manager.pendingEventGrantReview(host.key()))
        assertNull(host.manager.source(host.sourceId()))
    }

    @Test
    fun aDeclinedCdnFamilyIsUnreachableFromTheReaderAndDownloadClientsToo() = runTest {
        val host = Host()
        host.trustPublisher()
        val withCdn = entry().copy(
            runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT, PluginRuntimePermission.NETWORK),
            sources = listOf(
                SourceIndexEntry(
                    name = "Tier fixture", lang = "all", id = SOURCE_ID, baseUrl = "https://source.example",
                    contentHostSuffixes = setOf("cdn.example.net"), originPolicyVersion = 2,
                ),
            ),
        )
        host.manager.install(REPOSITORY, withCdn)
        val review = assertNotNull(host.manager.pendingEventGrantReview(host.key()))
        assertEquals(setOf("cdn.example.net"), review.requestedContentHostSuffixes)
        // Approved without the CDN family.
        host.manager.approveEventGrantReview(
            host.key(), review, emptySet(),
            dev.shinsou.kmp.plugin.events.PluginGrantSelection(emptySet(), review.requestedRuntimePermissions, emptySet()),
        )
        val content = assertNotNull(host.manager.contentNetworkForSource(host.sourceId()))
        // A library entry may store the key without its numeric projection (string source ids);
        // inline reader assets must still get the same scoped client.
        val stored = host.manager.installedPlugins().single()
        val declared = stored.manifest.sources.orEmpty().single()
        val exactKey = dev.shinsou.kmp.domain.model.SourceKey(
            packageId = stored.manifest.id,
            sourceId = declared.canonicalSourceId ?: declared.id.toString(),
            legacyLongId = declared.id,
        )
        assertNotNull(host.manager.contentNetworkForSource(exactKey))
        assertNotNull(host.manager.contentNetworkForSource(exactKey.copy(legacyLongId = null)))
        // Still refused, and the refusal names the family to switch on in the plugin's permissions.
        val refused = assertFailsWith<PluginContentHostNotGrantedException> {
            content.execute(host.sourceId(), PluginHttpRequest("GET", "https://img1.cdn.example.net/a.jpg", ByteArray(0), emptyMap()))
        }
        assertEquals("cdn.example.net", refused.hostSuffix)
    }

    @Test
    fun theSamePackageIdFromTwoPublishersInstallsSideBySide() = runTest {
        val host = Host()
        val first = host.trustPublisher(REPOSITORY)
        val second = host.trustPublisher(OTHER_REPOSITORY)
        host.manager.install(REPOSITORY, entry())
        host.manager.install(OTHER_REPOSITORY, entry())
        val installed = host.manager.installedPlugins()
        assertEquals(2, installed.size)
        val byPublisher = installed.associateBy { it.metadata.publisherId }
        val a = assertNotNull(byPublisher[first])
        val b = assertNotNull(byPublisher[second])
        // Each has its own local identity and its own projected source id, the same on every device.
        assertTrue(a.manifest.id.startsWith("$PLUGIN_ID~") && b.manifest.id.startsWith("$PLUGIN_ID~"))
        assertTrue(a.manifest.id != b.manifest.id)
        val aSource = a.manifest.sources!!.single()
        val bSource = b.manifest.sources!!.single()
        assertTrue(aSource.id != bSource.id)
        assertEquals(PluginInstallKeys.projectedSourceId(a.manifest.id, SOURCE_ID.toString()), aSource.id)
        assertEquals(SOURCE_ID.toString(), aSource.canonicalSourceId)

        host.manager.approveCurrentEventGrantReview(a.manifest.id, emptySet())
        host.manager.approveCurrentEventGrantReview(b.manifest.id, emptySet())
        assertNotNull(host.manager.source(aSource.id))
        assertNotNull(host.manager.source(bSource.id))

        // Removing one leaves the other running, with its grant.
        host.manager.uninstall(a.manifest.id)
        assertNull(host.manager.source(aSource.id))
        assertNotNull(host.manager.source(bSource.id))
        assertNotNull(host.manager.grantedSelection(b.manifest.id))
    }

    @Test
    fun anUnsignedPackageStaysInertEvenWhenApproved() = runTest {
        val host = Host()
        host.manager.install(REPOSITORY, entry())
        assertFailsWith<ExtensionArtifactNotReviewedException> { host.manager.approveCurrentEventGrantReview(host.key(), emptySet()) }
        assertTrue(host.sandbox.created.isEmpty())
        assertNull(host.manager.source(host.sourceId()))
    }

    @Test
    fun blockingTakesEffectAtTheNextLoadAndUnblockingRestores() = runTest {
        val host = Host()
        val publisher = host.trustPublisher()
        host.manager.install(REPOSITORY, entry())
        host.manager.approveCurrentEventGrantReview(host.key(), emptySet())
        host.blocklist.block(PluginBlockEntry.Publisher(publisher))
        host.manager.loadInstalled()
        assertNull(host.manager.source(host.sourceId()))

        // A later process (same device storage) still keeps it inert; unblocking brings it back.
        val restarted = Host(host.keyValues, host.packages)
        restarted.manager.loadInstalled()
        assertNull(restarted.manager.source(restarted.sourceId()))
        restarted.blocklist.unblock(PluginBlockEntry.Publisher(publisher))
        val again = Host(host.keyValues, host.packages)
        again.manager.loadInstalled()
        assertNotNull(again.manager.source(again.sourceId()))
    }

    /** The publisher's key-revocation document, signed by its current key. */
    private suspend fun keyRevocation(key: dev.shinsou.kmp.crypto.SodiumKeyPair, publisher: String) = signedPublisherEnvelope(
        key, REPOSITORY.baseUrl, RepositorySignedDocumentType.KEY_REVOKED, PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID, 1,
        kotlinx.serialization.json.buildJsonObject {
            put("publisherId", kotlinx.serialization.json.JsonPrimitive(publisher))
            put("revokedKeyFingerprint", kotlinx.serialization.json.JsonPrimitive(publisherRoot(key).fingerprint))
        },
    )

    /**
     * Runs [change] once, inside the install, after its first trust check and before its commit (the
     * verifier's trust-token lookup sits between the two), then asserts that nothing was installed.
     */
    private suspend fun Host.assertChangeDuringInstallStopsIt(expected: kotlin.reflect.KClass<out Throwable>, change: suspend () -> Unit) {
        var applied = false
        trustTokens.beforeLookup = {
            trustTokens.beforeLookup = null
            change()
            applied = true
        }
        val error = assertFails { manager.install(REPOSITORY, entry()) }
        assertTrue(applied, "the change ran between the checks")
        assertTrue(expected.isInstance(error), "expected ${expected.simpleName}, got $error")
        assertTrue(packages.list().isEmpty(), "no package is left behind")
        assertTrue(manager.installedPlugins().isEmpty())
        assertTrue(sandbox.created.isEmpty())
    }

    @Test
    fun aWithdrawalStoredAfterTheFirstCheckStopsTheInstallBeforeItsCommit() = runTest {
        val host = Host()
        val publisher = host.trustPublisher()
        val key = keys.last()
        val digest = Sha256.hex(SCRIPT.encodeToByteArray())
        host.assertChangeDuringInstallStopsIt(PublisherTrustException.NotInstallable::class) {
            host.revocations.applyRevocations(
                REPOSITORY.baseUrl,
                signedRevocations(key, REPOSITORY.baseUrl, publisher, artifacts = listOf(digest), expiresAt = 10_000, sequence = 2),
            )
        }
    }

    @Test
    fun aKeyRevocationStoredAfterTheFirstCheckStopsTheInstallBeforeItsCommit() = runTest {
        val host = Host()
        val publisher = host.trustPublisher()
        val key = keys.last()
        host.assertChangeDuringInstallStopsIt(PublisherTrustException.KeyRevoked::class) {
            host.publishers.applyKeyRevocation(REPOSITORY.baseUrl, keyRevocation(key, publisher))
        }
    }

    @Test
    fun aBlockAddedAfterTheFirstCheckStopsTheInstallBeforeItsCommit() = runTest {
        val host = Host()
        host.trustPublisher()
        val digest = Sha256.hex(SCRIPT.encodeToByteArray())
        host.assertChangeDuringInstallStopsIt(PublisherTrustException.Blocked::class) {
            host.blocklist.block(PluginBlockEntry.Artifact(digest))
        }
    }

    @Test
    fun anUpdateWithdrawnDuringItsInstallLeavesTheInstalledVersion() = runTest {
        val host = Host()
        val publisher = host.trustPublisher()
        val key = keys.last()
        host.manager.install(REPOSITORY, entry())
        val installed = assertNotNull(host.packages.get(host.key()))
        host.script = "var source = { version: 2 };"
        val updateDigest = Sha256.hex(host.script.encodeToByteArray())
        host.trustTokens.beforeLookup = {
            host.trustTokens.beforeLookup = null
            host.revocations.applyRevocations(
                REPOSITORY.baseUrl,
                signedRevocations(key, REPOSITORY.baseUrl, publisher, artifacts = listOf(updateDigest), expiresAt = 10_000, sequence = 2),
            )
        }
        assertFailsWith<PublisherTrustException.NotInstallable> { host.manager.install(REPOSITORY, entry("1.1.0", 2)) }
        val kept = assertNotNull(host.packages.get(host.key()))
        assertEquals(installed.metadata, kept.metadata)
        assertTrue(installed.scriptBytes.contentEquals(kept.scriptBytes))
    }

    @Test
    fun aWithdrawalOrBlockArrivingDuringTheCommitWaitsForIt() = runTest {
        val packages = StallingPackageStore()
        val host = Host(packages = packages)
        val publisher = host.trustPublisher()
        val key = keys.last()
        val digest = Sha256.hex(SCRIPT.encodeToByteArray())
        packages.stallNextPut = true
        val install = launch { host.manager.install(REPOSITORY, entry()) }
        packages.stalled.await()
        // The install is inside its commit: a withdrawal must wait for it, not land in the middle.
        val withdrawal = launch {
            host.revocations.applyRevocations(
                REPOSITORY.baseUrl,
                signedRevocations(key, REPOSITORY.baseUrl, publisher, artifacts = listOf(digest), expiresAt = 10_000, sequence = 2),
            )
        }
        val block = launch { host.blocklist.block(PluginBlockEntry.Artifact(digest)) }
        try {
            testScheduler.advanceUntilIdle()
            assertTrue(digest !in host.revocations.revocations(publisher)!!.revokedArtifacts, "the withdrawal waits for the commit")
            assertTrue(host.blocklist.entries().isEmpty(), "the block waits for the commit")
        } finally {
            // The stalled write runs NonCancellable: release it even when an assertion failed.
            packages.release.complete(Unit)
        }
        install.join()
        withdrawal.join()
        block.join()
        // Committed before both: installed, and they then make it inert at the next load.
        assertNotNull(host.packages.get(host.key()))
        assertTrue(digest in host.revocations.revocations(publisher)!!.revokedArtifacts)
        assertEquals(listOf<PluginBlockEntry>(PluginBlockEntry.Artifact(digest)), host.blocklist.entries())
    }

    @Test
    fun anInstallWithNoTrustChangeDuringItStillCommits() = runTest {
        val host = Host()
        val publisher = host.trustPublisher()
        var looked = false
        host.trustTokens.beforeLookup = { looked = true }
        host.manager.install(REPOSITORY, entry())
        assertTrue(looked)
        assertEquals(publisher, assertNotNull(host.packages.get(host.key())).metadata.publisherId)
        assertNotNull(host.manager.pendingEventGrantReview(host.key()))
    }

    @Test
    fun aBlockedPublisherInstallsNothingNew() = runTest {
        val host = Host()
        val publisher = host.trustPublisher()
        host.blocklist.block(PluginBlockEntry.Publisher(publisher))
        assertFailsWith<PublisherTrustException.Blocked> { host.manager.install(REPOSITORY, entry()) }
        assertTrue(host.manager.installedPlugins().isEmpty())
    }

    @Test
    fun aPendingPublisherKeepsItsInstalledPackageButInstallsNoUpdate() = runTest {
        val host = Host()
        host.trustPublisher()
        host.manager.install(REPOSITORY, entry())
        host.manager.approveCurrentEventGrantReview(host.key(), emptySet())
        host.publishers.setGlobalMode(PublisherTrustMode.REQUIRE_FINGERPRINT_MATCH)
        host.manager.loadInstalled()
        assertNotNull(host.manager.source(host.sourceId()))
        assertFailsWith<PublisherTrustException.NotInstallable> { host.manager.install(REPOSITORY, entry(version = "1.1.0", versionCode = 2)) }
    }

    @Test
    fun aBlockCancelledAfterItWasStoredStillTakesTheRuntimeDown() = runTest {
        val keyValues = StallingKeyValueStore()
        val host = Host(keyValues)
        val publisher = host.trustPublisher()
        host.manager.install(REPOSITORY, entry())
        host.manager.approveCurrentEventGrantReview(host.key(), emptySet())
        assertNotNull(host.manager.source(host.sourceId()))
        val adapter = PluginBrowseAdapter(
            manager = host.manager,
            repositoryClient = host.client,
            repositoryStore = KeyValueExtensionRepositoryStore(keyValues),
            pluginStorage = host.storage,
            keyValueStore = keyValues,
            trustStore = KeyValuePluginTrustStore(keyValues),
            packageSecurity = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, host.client),
        )
        keyValues.stallAfterWriting = "plugin.blocklist.v1"
        val blocking = launch { adapter.setPublisherBlocked(publisher, blocked = true) }
        keyValues.stalled.await() // the block is on disk; the screen goes away before the call returns
        blocking.cancel()
        blocking.join()
        assertNull(host.manager.source(host.sourceId()))
    }

    @Test
    fun anUpdateCancelledAfterItsCommitStillHydratesAndKeepsTheNewRuntime() = runTest {
        val keyValues = CancellationPointKeyValueStore()
        val packages = CancelAfterPutPackageStore()
        val host = Host(keyValues, packages)
        host.trustPublisher()
        host.manager.install(REPOSITORY, entry())
        host.manager.approveCurrentEventGrantReview(host.key(), emptySet())
        assertNotNull(host.manager.source(host.sourceId()))
        val createdBefore = host.sandbox.created.size
        keyValues.yieldOnRead = true
        lateinit var update: kotlinx.coroutines.Job
        packages.afterNextPut = { update.cancel() }
        update = launch { host.manager.install(REPOSITORY, entry("1.1.0", 2)) }
        update.join()
        assertTrue(update.isCancelled)
        assertEquals("1.1.0", host.manager.installedPlugins().single().manifest.version)
        assertTrue(host.sandbox.created.size > createdBefore, "the new runtime was built")
        assertNotNull(host.manager.source(host.sourceId()), "a cancel after the commit must not unload the new runtime")
    }

    /** Publishes [scriptText] as a signed index (digest and size named) and returns the row and capability a screen would install with. */
    private suspend fun Host.publishSigned(
        version: String,
        versionCode: Int,
        scriptText: String,
    ): Pair<PluginIndexEntry, RepositoryIndexAdmission> {
        script = scriptText
        val bytes = scriptText.encodeToByteArray()
        publishedEntries = listOf(entry(version, versionCode).copy(sha256 = Sha256.hex(bytes), byteSize = bytes.size))
        val snapshot = client.fetchIndexSnapshot(REPOSITORY.baseUrl)
        val fetched = assertIs<RepositoryIndex.Plugins>(snapshot.index).entries.single()
        return fetched to assertNotNull(snapshot.admission, "a signed index hands out an install capability")
    }

    /** The publisher-scoped artifact watermark of [PLUGIN_ID]: refuses anything older than what was committed. */
    private suspend fun Host.assertWatermark(committedVersionCode: Int, committedSha256: String, olderSha256: String) {
        val scope = assertNotNull(publishers.publisherForRepository(REPOSITORY.baseUrl)).stateScope
        assertFailsWith<RepositoryTrustException.Downgrade> {
            state.requireArtifactNotDowngraded(scope, PLUGIN_ID, committedVersionCode - 1, olderSha256)
        }
        assertFailsWith<RepositoryTrustException.Equivocation> {
            state.requireArtifactNotDowngraded(scope, PLUGIN_ID, committedVersionCode, "e".repeat(64))
        }
        state.requireArtifactNotDowngraded(scope, PLUGIN_ID, committedVersionCode, committedSha256)
    }

    @Test
    fun aSignedUpdateCancelledAfterItsCommitRecordsItsWatermarkAndKeepsTheNewRuntime() = runTest {
        val keyValues = CancellationPointKeyValueStore()
        val packages = CancelAfterPutPackageStore()
        val host = Host(keyValues, packages, signed = true)
        host.trustPublisher()
        val (first, firstAdmission) = host.publishSigned("1.0.0", 1, SCRIPT)
        host.manager.install(REPOSITORY, first, firstAdmission)
        host.manager.approveCurrentEventGrantReview(host.key(), emptySet())
        assertNotNull(host.manager.source(host.sourceId()))
        val createdBefore = host.sandbox.created.size

        val updateScript = "var source = { version: 2 };"
        val (second, secondAdmission) = host.publishSigned("1.1.0", 2, updateScript)
        keyValues.yieldOnRead = true
        lateinit var update: kotlinx.coroutines.Job
        packages.afterNextPut = { update.cancel() }
        update = launch { host.manager.install(REPOSITORY, second, secondAdmission) }
        update.join()

        assertTrue(update.isCancelled)
        assertEquals("1.1.0", host.manager.installedPlugins().single().manifest.version)
        assertTrue(host.sandbox.created.size > createdBefore, "the new runtime was built")
        assertNotNull(host.manager.source(host.sourceId()), "a cancel after the commit must not unload the new runtime")
        // The signed index's anti-rollback ledger advanced in the same non-cancellable commit.
        host.assertWatermark(2, Sha256.hex(updateScript.encodeToByteArray()), Sha256.hex(SCRIPT.encodeToByteArray()))
    }

    @Test
    fun aStorageErrorWhileHydratingACommittedSignedUpdateTakesTheRuntimeDown() = runTest {
        val keyValues = AdmissionOutageKeyValueStore()
        val packages = CancelAfterPutPackageStore()
        val host = Host(keyValues, packages, signed = true)
        host.trustPublisher()
        val (first, firstAdmission) = host.publishSigned("1.0.0", 1, SCRIPT)
        host.manager.install(REPOSITORY, first, firstAdmission)
        host.manager.approveCurrentEventGrantReview(host.key(), emptySet())
        assertNotNull(host.manager.source(host.sourceId()))

        val updateScript = "var source = { version: 2 };"
        val (second, secondAdmission) = host.publishSigned("1.1.0", 2, updateScript)
        // The disk fails for the admission records right after the package is committed: hydration cannot
        // tell whether the new artifact is still granted (not a cancellation).
        packages.afterNextPut = { keyValues.failAdmissionReads = true }
        assertFailsWith<AdmissionOutage> { host.manager.install(REPOSITORY, second, secondAdmission) }

        // Fail closed: the committed package stays manageable but nothing of it runs.
        assertEquals("1.1.0", host.manager.installedPlugins().single().manifest.version)
        assertNull(host.manager.source(host.sourceId()), "an unreadable admission record must not leave a live runtime")
        // The commit itself was complete, including the anti-rollback ledger.
        host.assertWatermark(2, Sha256.hex(updateScript.encodeToByteArray()), Sha256.hex(SCRIPT.encodeToByteArray()))
        // Once the disk recovers the same grant is honoured again at the next load.
        keyValues.failAdmissionReads = false
        host.manager.loadInstalled()
        assertNotNull(host.manager.source(host.sourceId()))
    }

    @Test
    fun noRepositorySpellingTurnsAnUncheckedInstallIntoARunningPackage() = runTest {
        val key = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        // Trusted, but without the revocation list installs require.
        for (spelling in listOf("https://repo.example/", "https://repo.example//", "https://REPO.example", "https://repo.example:443", "HTTPS://Repo.Example/")) {
            val host = Host()
            host.publishers.trustRepository(REPOSITORY.baseUrl, publisherRoot(key))
            val installed = runCatching { host.manager.install(ExtensionRepository(spelling, "Repo"), entry()) }
            if (installed.isFailure) continue // the same publisher: refused by the install gate
            // A spelling the publisher is not pinned under installs as unsigned: it can never run.
            assertNull(host.packages.get(host.key())!!.metadata.publisherId, spelling)
            runCatching { host.manager.approveCurrentEventGrantReview(host.key(), emptySet()) }
            assertNull(host.manager.source(host.sourceId()), "$spelling runs without a revocation list")
            assertTrue(host.sandbox.created.isEmpty(), spelling)
        }
    }

    @Test
    fun withoutASandboxATrustedPackageDoesNotRun() = runTest {
        val host = Host(withSandbox = false)
        host.trustPublisher()
        host.manager.install(REPOSITORY, entry())
        assertFailsWith<ExtensionArtifactNotReviewedException> { host.manager.approveCurrentEventGrantReview(host.key(), emptySet()) }
        assertNull(host.manager.source(host.sourceId()))
    }

    @Test
    fun aTrustPromptOnlyEverTrustsTheKeyItShowed() = runTest {
        val first = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        val second = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        val repository = "https://signed.example/repo"
        var presenting = first
        suspend fun repoJson(key: dev.shinsou.kmp.crypto.SodiumKeyPair, at: String) = signedPublisherEnvelope(
            key, at, RepositorySignedDocumentType.REPOSITORY, "repo.json", 1,
            kotlinx.serialization.json.buildJsonObject {
                put("meta", kotlinx.serialization.json.buildJsonObject {
                    put("name", kotlinx.serialization.json.JsonPrimitive("Signed"))
                    put("signingKeyFingerprint", kotlinx.serialization.json.JsonPrimitive(publisherRoot(key).fingerprint))
                })
            },
        ).toString()
        val host = Host()
        val client = ExtensionRepositoryClient(
            HttpClient(MockEngine { respond("", io.ktor.http.HttpStatusCode.NotFound) }),
            cacheToken = { 1L },
            repositoryTrustPolicy = PublisherRepositoryTrustPolicy(host.publishers, host.blocklist, RepositoryTrustPolicies.REQUIRE_CONFIGURED_PIN),
            repositorySecurityState = host.state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse =
                    if (request.url.substringBefore('?').endsWith("/repo.json")) {
                        PluginHttpResponse(200, repoJson(presenting, request.url.substringBefore('?').removeSuffix("/repo.json")).encodeToByteArray())
                    }
                    else PluginHttpResponse(404, ByteArray(0))
            },
        )
        val adapter = PluginBrowseAdapter(
            manager = host.manager,
            repositoryClient = client,
            repositoryStore = KeyValueExtensionRepositoryStore(host.keyValues),
            pluginStorage = host.storage,
            keyValueStore = host.keyValues,
            trustStore = KeyValuePluginTrustStore(host.keyValues),
            packageSecurity = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client),
        )
        val shownA = assertNotNull(adapter.inspectRepositoryTrust(repository))
        assertEquals(publisherRoot(first).fingerprint, shownA.keyFingerprint)
        // The repository now presents another key (another inspection, e.g. from a link).
        presenting = second
        val shownB = assertNotNull(adapter.inspectRepositoryTrust(repository))
        assertFailsWith<IllegalStateException> { adapter.trustAndAddRepository(shownA, null) }
        assertNull(host.publishers.publisherForRepository(repository), "the key shown first was not the one inspected last")
        runCatching { adapter.trustAndAddRepository(shownB, null) } // adding may fail later (no index); trust is what counts
        assertEquals(publisherRoot(second).fingerprint, host.publishers.publisherForRepository(repository)!!.currentFingerprint)
        assertTrue(assertNotNull(adapter.inspectRepositoryTrust(repository)).alreadyTrusted)

        // The repository is configured: another key there is still a key substitution.
        val third = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        presenting = third
        val substituted = assertNotNull(adapter.inspectRepositoryTrust(repository))
        assertFalse(substituted.alreadyTrusted)
        assertFailsWith<RepositoryTrustException.KeySubstitution> { adapter.trustAndAddRepository(substituted, null) }
        assertEquals(publisherRoot(second).fingerprint, host.publishers.publisherForRepository(repository)!!.currentFingerprint)
        // Removing it releases the URL (the publisher stays), so the user can confirm the new key.
        adapter.removeRepository(repository)
        assertNull(host.publishers.publisherForRepository(repository))
        assertNotNull(host.publishers.publisher(publisherRoot(second).fingerprint))
        runCatching { adapter.trustAndAddRepository(assertNotNull(adapter.inspectRepositoryTrust(repository)), null) }
        assertEquals(publisherRoot(third).fingerprint, host.publishers.publisherForRepository(repository)!!.currentFingerprint)

        // A mapping left behind by a repository removed before removal released it (not configured):
        // the new key is confirmed afresh instead of failing as a substitution.
        val stale = "https://signed.example/stale"
        host.publishers.trustRepository(stale, publisherRoot(first))
        presenting = second
        val restored = assertNotNull(adapter.inspectRepositoryTrust(stale))
        assertFalse(restored.alreadyTrusted)
        runCatching { adapter.trustAndAddRepository(restored, null) }
        assertEquals(publisherRoot(second).fingerprint, host.publishers.publisherForRepository(stale)!!.currentFingerprint)
        assertNotNull(host.publishers.publisher(publisherRoot(first).fingerprint))

        // A repository stored under a restored spelling is still the configured one: another key
        // there is a key substitution, never a stale mapping that is released and rebound.
        val respelled = "https://signed.example/respelled"
        host.publishers.trustRepository(respelled, publisherRoot(first))
        KeyValueExtensionRepositoryStore(host.keyValues).put(
            dev.shinsou.kmp.plugin.model.ExtensionRepository("HTTPS://signed.example/respelled/", "Respelled"),
        )
        presenting = second
        val respelledOther = assertNotNull(adapter.inspectRepositoryTrust(respelled))
        assertFailsWith<RepositoryTrustException.KeySubstitution> { adapter.trustAndAddRepository(respelledOther, null) }
        assertEquals(publisherRoot(first).fingerprint, host.publishers.publisherForRepository(respelled)!!.currentFingerprint)

        // A link's fingerprint is enforced even when the dialog sends none or another one.
        val other = "https://signed.example/other"
        presenting = first
        val linked = assertNotNull(adapter.inspectRepositoryTrust(other)).copy(linkedFingerprint = publisherRoot(second).fingerprint)
        assertFailsWith<PublisherTrustException.FingerprintMismatch> { adapter.trustAndAddRepository(linked, null) }
        assertFailsWith<PublisherTrustException.FingerprintMismatch> { adapter.trustAndAddRepository(linked, publisherRoot(first).fingerprint) }
        assertNull(host.publishers.publisherForRepository(other))

        // Unreachable is not "unsigned": a link must stay pending rather than be dropped.
        val unreachable = PluginBrowseAdapter(
            manager = host.manager,
            repositoryClient = ExtensionRepositoryClient(
                HttpClient(MockEngine { respond("", io.ktor.http.HttpStatusCode.NotFound) }),
                cacheToken = { 1L },
                repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
                repositoryTransport = object : PluginHttpTransport {
                    override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                    override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse =
                        PluginHttpResponse(503, ByteArray(0))
                },
            ),
            repositoryStore = KeyValueExtensionRepositoryStore(host.keyValues),
            pluginStorage = host.storage,
            keyValueStore = host.keyValues,
            trustStore = KeyValuePluginTrustStore(host.keyValues),
            packageSecurity = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client),
        )
        assertFailsWith<ExtensionRepositoryException.Http> { unreachable.inspectRepositoryTrust(other) }

        // A development server has no key to show: with developer mode on it goes straight to
        // addRepository. The inspection transport is HTTPS-only and would refuse it otherwise.
        val devClient = ExtensionRepositoryClient(
            HttpClient(MockEngine { respond("", io.ktor.http.HttpStatusCode.NotFound) }),
            cacheToken = { 1L },
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse =
                    error("a development server must not reach the pinned transport")
            },
            developerRepository = host.developer::admitsRepository,
        )
        val developing = PluginBrowseAdapter(
            manager = host.manager,
            repositoryClient = devClient,
            repositoryStore = KeyValueExtensionRepositoryStore(host.keyValues),
            pluginStorage = host.storage,
            keyValueStore = host.keyValues,
            trustStore = KeyValuePluginTrustStore(host.keyValues),
            packageSecurity = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, devClient),
            developerMode = host.developer,
        )
        host.developer.setEnabled(true)
        assertNull(developing.inspectRepositoryTrust(DEV_REPOSITORY.baseUrl))
    }

    @Test
    fun developerModeLoadsAnUnsignedDevBuildUnderItsOwnKeyAndOnlyWhileOn() = runTest {
        val host = Host()
        // Off: the development server is not a repository at all.
        assertFails { host.manager.install(DEV_REPOSITORY, entry()) }
        host.developer.setEnabled(true)
        host.manager.install(DEV_REPOSITORY, entry())
        val devKey = "$PLUGIN_ID~dev"
        val dev = assertNotNull(host.packages.get(devKey))
        assertNull(dev.metadata.publisherId)
        host.manager.approveCurrentEventGrantReview(devKey, emptySet())
        assertEquals(listOf(devKey), host.sandbox.created)
        val devSource = dev.manifest.sources!!.single().id
        assertNotNull(host.manager.source(devSource))

        // A signed install of the same id lives beside it.
        host.trustPublisher()
        host.manager.install(REPOSITORY, entry())
        assertEquals(2, host.manager.installedPlugins().size)

        // A rebuild asking for nothing new keeps its grant (D4), even without a version bump.
        host.script = "var source = { version: 2 };"
        host.manager.install(DEV_REPOSITORY, entry())
        assertNull(host.manager.pendingEventGrantReview(devKey))
        assertNotNull(host.manager.source(devSource))

        // Off again: the dev build stops; it is not deleted.
        host.manager.unloadDeveloperRuntimes()
        assertNull(host.manager.source(devSource))
        host.developer.setEnabled(false)
        host.manager.loadInstalled()
        assertNull(host.manager.source(devSource))
        assertNotNull(host.packages.get(devKey))
    }

    @Test
    fun aThirdPartySourceOpensItsWebChallengeOnlyWhenGranted() = runTest {
        suspend fun hostGranting(
            challenge: Boolean,
            loginOrigins: Set<String> = emptySet(),
            loginResourceOrigins: Set<String> = emptySet(),
        ): Pair<Host, dev.shinsou.kmp.domain.model.SourceKey> {
            val host = Host()
            host.trustPublisher()
            host.manager.install(
                REPOSITORY,
                entry().copy(
                    runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT, PluginRuntimePermission.NETWORK, PluginRuntimePermission.BROWSER_CHALLENGE),
                    sources = listOf(
                        SourceIndexEntry(
                            name = "Tier fixture", lang = "all", id = SOURCE_ID, baseUrl = "https://source.example",
                            browserSessionOrigins = setOf("https://source.example"), originPolicyVersion = 2,
                            browserLoginOrigins = loginOrigins, browserLoginResourceOrigins = loginResourceOrigins,
                        ),
                    ),
                ),
            )
            val review = assertNotNull(host.manager.pendingEventGrantReview(host.key()))
            val runtime = if (challenge) review.requestedRuntimePermissions else review.requestedRuntimePermissions - PluginRuntimePermission.BROWSER_CHALLENGE
            host.manager.approveEventGrantReview(host.key(), review, emptySet(), dev.shinsou.kmp.plugin.events.PluginGrantSelection(emptySet(), runtime, emptySet()))
            val stored = host.manager.installedPlugins().single()
            val source = stored.manifest.sources!!.single()
            return host to dev.shinsou.kmp.domain.model.SourceKey(packageId = stored.manifest.id, sourceId = source.canonicalSourceId ?: source.id.toString(), legacyLongId = source.id)
        }
        val (declined, declinedKey) = hostGranting(challenge = false)
        assertTrue(!declined.manager.authorizeWebChallenge(declinedKey))
        assertFails { declined.manager.issueWebChallenge(declinedKey) }

        val (granted, grantedKey) = hostGranting(challenge = true)
        assertTrue(granted.manager.authorizeWebChallenge(grantedKey))
        val authorization = assertNotNull(granted.manager.issueWebChallenge(grantedKey))
        // A stored key without its numeric projection still resolves (no crash on the storage id).
        assertNotNull(granted.manager.issueWebChallenge(grantedKey.copy(legacyLongId = null)))
        assertEquals(setOf("https://source.example"), authorization.allowedSubresourceOrigins)
        assertEquals(setOf("https://source.example"), authorization.allowedNavigationOrigins)

        // A source that offers "log in with ..." names where its browser may go to sign in and
        // what those pages load: both reach the browser, and only the first can be visited.
        val idp = setOf("https://id.provider.example")
        val idpResources = setOf("https://static.provider.example")
        val (signIn, signInKey) = hostGranting(challenge = true, loginOrigins = idp, loginResourceOrigins = idpResources)
        val withLogin = assertNotNull(signIn.manager.issueWebChallenge(signInKey))
        assertEquals(setOf("https://source.example") + idp, withLogin.allowedNavigationOrigins)
        assertEquals(setOf("https://source.example") + idp + idpResources, withLogin.allowedSubresourceOrigins)
        // The session is still the source's alone.
        assertEquals("https://source.example", withLogin.canonicalOrigin)
        // Declined: the declaration opens nothing by itself.
        val (signInDeclined, signInDeclinedKey) = hostGranting(challenge = false, loginOrigins = idp)
        assertFails { signInDeclined.manager.issueWebChallenge(signInDeclinedKey) }
    }

    @Test
    fun signInSitesAreBoundedAndNeedABrowserSession() {
        fun source(
            session: Set<String> = setOf("https://source.example"),
            login: Set<String> = emptySet(),
            resources: Set<String> = emptySet(),
        ) = SourceIndexEntry(
            name = "s", lang = "all", id = 1, baseUrl = "https://source.example", originPolicyVersion = 2,
            requestOrigins = setOf("https://source.example"),
            browserSessionOrigins = session, browserLoginOrigins = login, browserLoginResourceOrigins = resources,
        )
        source(login = setOf("https://id.example"), resources = setOf("https://cdn.example"))
        assertFails { source(session = emptySet(), login = setOf("https://id.example")) }
        assertFails { source(resources = setOf("https://cdn.example")) } // resources without a place to sign in
        assertFails { source(login = setOf("http://id.example")) }
        assertFails { source(login = setOf("https://id.example/path")) }
        assertFails { source(login = (1..8).mapTo(linkedSetOf()) { "https://id$it.example" }) }
        assertFails { source(login = setOf("https://id.example"), resources = (1..21).mapTo(linkedSetOf()) { "https://cdn$it.example" }) }
    }

    @Test
    fun anUnsignedPackageDoesNotContinueIntoAPublisher() = runTest {
        val host = Host()
        host.manager.install(REPOSITORY, entry())
        host.admission.approve(assertNotNull(host.manager.pendingEventGrantReview(PLUGIN_ID)).artifact, emptySet())
        host.trustPublisher(REPOSITORY)
        host.manager.install(REPOSITORY, entry(version = "1.1.0", versionCode = 2))
        // A different (publisher-scoped) identity, waiting for its own review.
        assertNotNull(host.manager.pendingEventGrantReview(host.manager.installedPlugins().first { it.metadata.publisherId != null }.manifest.id))
    }

    @Test
    fun aRepositoryThatNeedsPublisherTrustDoesNotFailTheRefresh() = runTest {
        val host = Host(trustPolicy = RepositoryTrustPolicies.REQUIRE_CONFIGURED_PIN)
        val result = host.manager.refreshWithAdmissions(listOf(REPOSITORY))
        assertEquals(setOf(REPOSITORY.baseUrl), result.repositoriesNeedingTrust)
    }

    @Test
    fun loadingTheInstalledSourcesReadsTheStoredDeveloperModeFirst() = runTest {
        val host = Host()
        host.developer.setEnabled(true)
        // A launch whose restored chapter asks for its source before startup read developer mode.
        val notYetRead = PluginDeveloperModeStore(host.keyValues)
        val adapter = PluginBrowseAdapter(
            manager = host.manager,
            repositoryClient = ExtensionRepositoryClient(HttpClient(MockEngine { respond("", io.ktor.http.HttpStatusCode.NotFound) })),
            repositoryStore = KeyValueExtensionRepositoryStore(host.keyValues),
            pluginStorage = host.storage,
            keyValueStore = host.keyValues,
            trustStore = KeyValuePluginTrustStore(host.keyValues),
            packageSecurity = null,
            developerMode = notYetRead,
        )
        assertTrue(!notYetRead.state.value.enabled)
        adapter.awaitInstalledSources()
        assertTrue(notYetRead.state.value.enabled)
        // Read once: a later change is not overwritten by another load.
        notYetRead.setEnabled(false)
        assertTrue(!notYetRead.ensureLoaded().enabled)
    }

    @Test
    fun developerModeAdmitsOnlyThisDeviceAndEnteredPrivateAddresses() = runTest {
        val developer = PluginDeveloperModeStore(InMemoryPluginKeyValueStore())
        assertTrue(!developer.admitsRepository("http://127.0.0.1:8787"))
        developer.setEnabled(true)
        assertTrue(developer.admitsRepository("http://127.0.0.1:8787"))
        assertTrue(developer.admitsRepository("http://localhost:8787/repo"))
        assertTrue(developer.admitsRepository("http://[::1]:8787"))
        assertTrue(!developer.admitsRepository("http://192.168.1.20:8787"))
        developer.setLanHosts(listOf(" 192.168.1.20 "))
        assertTrue(developer.admitsRepository("http://192.168.1.20:8787"))
        assertTrue(!developer.admitsRepository("http://192.168.1.21:8787"))
        assertTrue(!developer.admitsRepository("http://user@192.168.1.20:8787"))
        assertTrue(!developer.admitsRepository("https://example.com"))
        for (public in listOf("8.8.8.8", "example.com", "mac-mini.local", "172.32.0.1", "127.0.0.1x")) {
            assertFails { developer.setLanHosts(listOf(public)) }
        }
        val reloaded = PluginDeveloperModeStore(InMemoryPluginKeyValueStore())
        assertTrue(!reloaded.load().enabled)
    }

    private fun entry(version: String = "1.0.0", versionCode: Int = 1) = PluginIndexEntry(
        id = PLUGIN_ID,
        name = "Tier fixture",
        version = version,
        versionCode = versionCode,
        lang = "all",
        scriptUrl = "plugins/$PLUGIN_ID.js",
        sources = listOf(SourceIndexEntry(name = "Tier fixture", lang = "all", id = SOURCE_ID, baseUrl = "https://source.example", originPolicyVersion = 1)),
        runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
    )

    private companion object {
        const val PLUGIN_ID = "all.execution-tier"
        const val SOURCE_ID = 8_101L
        const val SCRIPT = "var source = { version: 1 };"
        val REPOSITORY = ExtensionRepository("https://repo.example", "Repo")
        val OTHER_REPOSITORY = ExtensionRepository("https://other-repo.example", "Other repo")
        val DEV_REPOSITORY = ExtensionRepository("http://127.0.0.1:8787", "Dev server")
    }
}

private class StallingKeyValueStore(private val delegate: KeyValueStore = InMemoryPluginKeyValueStore()) : KeyValueStore {
    var stallAfterWriting: String? = null
    val stalled = kotlinx.coroutines.CompletableDeferred<Unit>()
    override suspend fun getString(key: String): String? = delegate.getString(key)
    override suspend fun putString(key: String, value: String) {
        delegate.putString(key, value)
        if (key == stallAfterWriting) {
            stalled.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
    }
    override suspend fun remove(key: String) = delegate.remove(key)
}

private class HookedTrustTokens(private val delegate: dev.shinsou.kmp.plugin.storage.PluginTrustStore) :
    dev.shinsou.kmp.plugin.storage.PluginTrustStore by delegate {
    var beforeLookup: (suspend () -> Unit)? = null
    override suspend fun isTrusted(pluginId: String, versionCode: Int, sha256: String): Boolean {
        beforeLookup?.invoke()
        return delegate.isTrusted(pluginId, versionCode, sha256)
    }
}

private class StallingPackageStore(private val delegate: PluginPackageStore = InMemoryPluginPackageStore()) : PluginPackageStore by delegate {
    var stallNextPut = false
    val stalled = kotlinx.coroutines.CompletableDeferred<Unit>()
    val release = kotlinx.coroutines.CompletableDeferred<Unit>()
    override suspend fun put(plugin: dev.shinsou.kmp.plugin.model.StoredPlugin) {
        if (stallNextPut) {
            stallNextPut = false
            stalled.complete(Unit)
            release.await()
        }
        delegate.put(plugin)
    }
}

/** Every read is a cancellation point, as a real disk-backed store is. */
private class CancellationPointKeyValueStore(private val delegate: KeyValueStore = InMemoryPluginKeyValueStore()) : KeyValueStore {
    var yieldOnRead = false
    override suspend fun getString(key: String): String? {
        if (yieldOnRead) kotlinx.coroutines.yield()
        return delegate.getString(key)
    }
    override suspend fun putString(key: String, value: String) = delegate.putString(key, value)
    override suspend fun remove(key: String) = delegate.remove(key)
}

private class CancelAfterPutPackageStore(private val delegate: PluginPackageStore = InMemoryPluginPackageStore()) : PluginPackageStore by delegate {
    var afterNextPut: (() -> Unit)? = null
    override suspend fun put(plugin: dev.shinsou.kmp.plugin.model.StoredPlugin) {
        delegate.put(plugin)
        afterNextPut?.let { hook ->
            afterNextPut = null
            hook()
        }
    }
}

private class AdmissionOutage : Exception("admission records unreadable")

/** Reads of the event-grant admission records fail once armed, as a failing disk would. */
private class AdmissionOutageKeyValueStore(private val delegate: KeyValueStore = InMemoryPluginKeyValueStore()) : KeyValueStore {
    var failAdmissionReads = false
    override suspend fun getString(key: String): String? {
        if (failAdmissionReads && key.startsWith("plugin.events.")) throw AdmissionOutage()
        return delegate.getString(key)
    }
    override suspend fun putString(key: String, value: String) = delegate.putString(key, value)
    override suspend fun remove(key: String) = delegate.remove(key)
}
