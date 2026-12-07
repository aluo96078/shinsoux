package dev.shinsou.kmp.plugin.manager

import dev.shinsou.kmp.crypto.SodiumKeyPair
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.events.KeyValuePluginEventGrantAdmission
import dev.shinsou.kmp.plugin.events.MutablePluginSystemEventAuthorizer
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.PluginIndexEntry
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.network.PluginHostResolution
import dev.shinsou.kmp.plugin.network.PluginHostResolver
import dev.shinsou.kmp.plugin.network.PluginHttpRequest
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.trust.ExecutionTierResolver
import dev.shinsou.kmp.plugin.trust.KeyValueRepositorySecurityStateStore
import dev.shinsou.kmp.plugin.trust.LocalPluginBlocklist
import dev.shinsou.kmp.plugin.trust.PluginPackageSecurity
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.PublisherDocumentsUnresolvedException
import dev.shinsou.kmp.plugin.trust.PublisherExecutionTierGate
import dev.shinsou.kmp.plugin.trust.PublisherRepositoryTrustPolicy
import dev.shinsou.kmp.plugin.trust.PublisherRevocationStore
import dev.shinsou.kmp.plugin.trust.PublisherTrustStore
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies
import dev.shinsou.kmp.plugin.trust.SandboxOnlyScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.trust.publisherRoot
import dev.shinsou.kmp.plugin.trust.signedRevocations
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A publisher-document sync re-evaluates the installed packages through the real [PluginManager]
 * reload. When that reload cannot read the trust state for a package, the package stays down and
 * the re-evaluation stays owed until a reload actually decides it.
 */
class PluginRuntimeLoaderTrustReevaluationTest {
    private val keys = mutableListOf<SodiumKeyPair>()
    private val clients = mutableListOf<HttpClient>()

    @BeforeTest
    fun initializeCrypto() = runTest { SodiumPrimitives.initialize() }

    @AfterTest
    fun cleanUp() {
        keys.forEach { SodiumPrimitives.destroy(it.privateKey) }
        clients.forEach(HttpClient::close)
    }

    private inner class Host(val keyValues: ReadFailingKeyValueStore = ReadFailingKeyValueStore()) {
        val state = KeyValueRepositorySecurityStateStore(keyValues)
        val publishers = PublisherTrustStore(keyValues, state)
        val revocations = PublisherRevocationStore(keyValues, publishers, state)
        val blocklist = LocalPluginBlocklist(keyValues, commitGuard = publishers)
        val packages = InMemoryPluginPackageStore()
        private val storage = KeyValuePluginStorage(keyValues)
        val manager = PluginManager(
            repositoryClient = ExtensionRepositoryClient(
                HttpClient(MockEngine { respond(SCRIPT) }).also { clients += it },
                cacheToken = { 1L },
                repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            packageStore = packages,
            verifier = PluginVerifier(KeyValuePluginTrustStore(keyValues)),
            runtimeFactory = SandboxOnlyScriptPluginRuntimeFactory(NoopScriptPluginRuntimeFactory),
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) }, storage = storage),
                storage = storage,
            ),
            eventGrantAdmission = KeyValuePluginEventGrantAdmission(keyValues, MutablePluginSystemEventAuthorizer()),
            executionTierGate = PublisherExecutionTierGate(
                publishers,
                ExecutionTierResolver(publishers, revocations, blocklist, nowEpochSeconds = { 1_000L }),
            ),
        )

        /** The repository's publisher documents, fetched through a client pinned to the publisher. */
        fun security(answer: (String) -> PluginHttpResponse): PluginPackageSecurity {
            val http = HttpClient(MockEngine { respond("") }).also { clients += it }
            val client = ExtensionRepositoryClient(
                http,
                cacheToken = { 1L },
                repositoryTrustPolicy = PublisherRepositoryTrustPolicy(publishers, blocklist, RepositoryTrustPolicies.REQUIRE_CONFIGURED_PIN),
                repositorySecurityState = state,
                repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
                repositoryTransport = object : PluginHttpTransport {
                    override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                    override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution) = answer(request.url)
                },
            )
            return PluginPackageSecurity(publishers, revocations, blocklist, client)
        }

        suspend fun sourceId(): Long = packages.list().single().manifest.sources!!.single().id
    }

    @Test
    fun aReloadThatCannotReadTheTrustStateKeepsTheReevaluationOwed() = runTest {
        val host = Host()
        val key = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        val publisher = host.publishers.trustRepository(REPOSITORY.baseUrl, publisherRoot(key)).publisherId
        host.revocations.applyRevocations(REPOSITORY.baseUrl, signedRevocations(key, REPOSITORY.baseUrl, publisher, expiresAt = 10_000))
        host.manager.install(REPOSITORY, entry())
        val installed = host.packages.list().single().manifest.id
        host.manager.approveCurrentEventGrantReview(installed, emptySet())
        assertNotNull(host.manager.source(host.sourceId()))

        // The next list withdraws another artifact, not this package's.
        val next = signedRevocations(key, REPOSITORY.baseUrl, publisher, listOf(OTHER_ARTIFACT), expiresAt = 10_000, sequence = 2).toString()
        val security = host.security { url ->
            if (PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in url) PluginHttpResponse(200, next.encodeToByteArray())
            else PluginHttpResponse(404, ByteArray(0))
        }
        // The list reaches storage; every read of it afterwards fails, the reload's tier check too.
        host.keyValues.failReadsAfterWriting = REVOCATIONS_PREFIX
        var reloads = 0
        val reevaluate: suspend () -> Unit = {
            reloads++
            host.manager.loadInstalled()
        }
        assertFailsWith<PublisherDocumentsUnresolvedException> {
            security.syncPublisherDocuments(REPOSITORY.baseUrl, documentTimeoutMillis = 1_000L, onChanged = reevaluate)
        }
        assertEquals(1, reloads)
        // The real reload took the package down (fail closed) without failing as a whole...
        assertNull(host.manager.source(host.sourceId()))

        // ...so the re-evaluation is still owed once storage recovers, although nothing changed.
        host.keyValues.failReadsAfterWriting = null
        host.keyValues.failReadsStartingWith = null
        assertTrue(security.syncPublisherDocuments(REPOSITORY.baseUrl, documentTimeoutMillis = 1_000L, onChanged = reevaluate))
        assertEquals(2, reloads)
        assertNotNull(host.manager.source(host.sourceId()), "the package runs again once its tier can be decided")
        // Settled: nothing is owed any more.
        assertEquals(false, security.syncPublisherDocuments(REPOSITORY.baseUrl, documentTimeoutMillis = 1_000L, onChanged = reevaluate))
        assertEquals(2, reloads)
    }

    @Test
    fun anOpeningReadThatFailsStillRunsTheOwedReevaluation() = runTest {
        val host = Host()
        val key = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        val publisher = host.publishers.trustRepository(REPOSITORY.baseUrl, publisherRoot(key)).publisherId
        host.revocations.applyRevocations(REPOSITORY.baseUrl, signedRevocations(key, REPOSITORY.baseUrl, publisher, expiresAt = 10_000))
        val security = host.security { PluginHttpResponse(404, ByteArray(0)) }
        var reloads = 0
        // The production callback: the real manager reload (counted, not replaced).
        val reevaluate: suspend () -> Unit = {
            reloads++
            host.manager.loadInstalled()
        }
        // The sync cannot even read where it starts from: no proof that nothing changed.
        host.keyValues.failReadsStartingWith = REVOCATIONS_PREFIX
        assertFailsWith<IllegalStateException> {
            security.syncPublisherDocuments(REPOSITORY.baseUrl, documentTimeoutMillis = 1_000L, onChanged = reevaluate)
        }
        assertEquals(1, reloads, "the failed opening read ends like any other unknown outcome")
        host.keyValues.failReadsStartingWith = null
        // Nothing is installed, so the real reload had no tier to leave undecided: it settled the debt.
        assertEquals(false, security.syncPublisherDocuments(REPOSITORY.baseUrl, documentTimeoutMillis = 1_000L, onChanged = reevaluate))
        assertEquals(1, reloads)
    }

    @Test
    fun anOpeningReadThatFailsKeepsAnInstalledPackageDownUntilARealReloadCanDecideItsTier() = runTest {
        val host = Host()
        val key = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }
        val publisher = host.publishers.trustRepository(REPOSITORY.baseUrl, publisherRoot(key)).publisherId
        host.revocations.applyRevocations(REPOSITORY.baseUrl, signedRevocations(key, REPOSITORY.baseUrl, publisher, expiresAt = 10_000))
        host.manager.install(REPOSITORY, entry())
        host.manager.approveCurrentEventGrantReview(host.packages.list().single().manifest.id, emptySet())
        assertNotNull(host.manager.source(host.sourceId()))
        val security = host.security { PluginHttpResponse(404, ByteArray(0)) }
        var reloads = 0
        val reevaluate: suspend () -> Unit = {
            reloads++
            host.manager.loadInstalled()
        }

        host.keyValues.failReadsStartingWith = REVOCATIONS_PREFIX
        assertFailsWith<IllegalStateException> {
            security.syncPublisherDocuments(REPOSITORY.baseUrl, documentTimeoutMillis = 1_000L, onChanged = reevaluate)
        }
        assertEquals(1, reloads, "the failed opening read still ran the re-evaluation")
        assertNull(host.manager.source(host.sourceId()), "the real reload could not decide the tier: fail closed")

        // The reload left the tier undecided, so the re-evaluation is still owed once storage recovers.
        host.keyValues.failReadsStartingWith = null
        assertTrue(security.syncPublisherDocuments(REPOSITORY.baseUrl, documentTimeoutMillis = 1_000L, onChanged = reevaluate))
        assertEquals(2, reloads)
        assertNotNull(host.manager.source(host.sourceId()), "the package runs again once its tier can be decided")
        assertEquals(false, security.syncPublisherDocuments(REPOSITORY.baseUrl, documentTimeoutMillis = 1_000L, onChanged = reevaluate))
        assertEquals(2, reloads)
    }

    private fun entry() = PluginIndexEntry(
        id = PLUGIN_ID,
        name = "Reload fixture",
        version = "1.0.0",
        versionCode = 1,
        lang = "all",
        scriptUrl = "plugins/$PLUGIN_ID.js",
        sources = listOf(SourceIndexEntry(name = "Reload fixture", lang = "all", id = SOURCE_ID, baseUrl = "https://source.example", originPolicyVersion = 1)),
        runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
    )

    private companion object {
        const val PLUGIN_ID = "all.reload-fixture"
        const val SOURCE_ID = 8_202L
        const val SCRIPT = "var source = { version: 1 };"
        const val REVOCATIONS_PREFIX = "plugin.publisher.revocations.v1."
        val OTHER_ARTIFACT = "b".repeat(64)
        val REPOSITORY = ExtensionRepository("https://repo.example", "Repo")
    }
}

/** Reads of a prefix fail, optionally only from the moment a write to it succeeded. */
private class ReadFailingKeyValueStore(private val delegate: KeyValueStore = InMemoryPluginKeyValueStore()) : KeyValueStore {
    var failReadsStartingWith: String? = null
    var failReadsAfterWriting: String? = null

    override suspend fun getString(key: String): String? {
        failReadsStartingWith?.let { check(!key.startsWith(it)) { "simulated read failure" } }
        return delegate.getString(key)
    }

    override suspend fun putString(key: String, value: String) {
        delegate.putString(key, value)
        failReadsAfterWriting?.let { if (key.startsWith(it)) failReadsStartingWith = it }
    }

    override suspend fun remove(key: String) = delegate.remove(key)
}
