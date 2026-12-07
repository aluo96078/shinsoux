package dev.shinsou.kmp.plugin.manager

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.SodiumKeyPair
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.plugin.events.KeyValuePluginEventGrantAdmission
import dev.shinsou.kmp.plugin.events.MutablePluginSystemEventAuthorizer
import dev.shinsou.kmp.plugin.events.PluginSystemEventDeclaration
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
import dev.shinsou.kmp.plugin.repository.RepositoryIndex
import dev.shinsou.kmp.plugin.repository.RepositoryIndexAdmission
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.InMemoryPluginPackageStore
import dev.shinsou.kmp.plugin.storage.KeyValuePluginStorage
import dev.shinsou.kmp.plugin.storage.KeyValuePluginTrustStore
import dev.shinsou.kmp.plugin.storage.PluginJson
import dev.shinsou.kmp.plugin.trust.ExecutionTierResolver
import dev.shinsou.kmp.plugin.trust.KeyValueRepositorySecurityStateStore
import dev.shinsou.kmp.plugin.trust.LocalPluginBlocklist
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.PublisherExecutionTierGate
import dev.shinsou.kmp.plugin.trust.PublisherRepositoryTrustPolicy
import dev.shinsou.kmp.plugin.trust.PublisherRevocationStore
import dev.shinsou.kmp.plugin.trust.PublisherTrustStore
import dev.shinsou.kmp.plugin.trust.RepositorySignedDocumentType
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies
import dev.shinsou.kmp.plugin.trust.SandboxOnlyScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.trust.TrustStateUnavailableException
import dev.shinsou.kmp.plugin.trust.publisherRoot
import dev.shinsou.kmp.plugin.trust.signedPublisherEnvelope
import dev.shinsou.kmp.plugin.trust.signedRevocations
import dev.shinsou.kmp.plugin.trust.signedRotation
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A journaled key rotation not yet applied: the old key may already be in other hands, so an index
 * it signed earlier (and the install capability handed out with it) installs nothing — neither a
 * package without a sidecar, nor one whose rotation journal is written while its artifact downloads.
 */
class PluginInstallPendingRotationTest {
    private val keys = mutableListOf<SodiumKeyPair>()

    @BeforeTest
    fun initializeCrypto() = runTest { SodiumPrimitives.initialize() }

    @AfterTest
    fun destroyKeys() = keys.forEach { SodiumPrimitives.destroy(it.privateKey) }

    private fun newKey() = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }

    private inner class Host(withGate: Boolean = true) {
        val keyValues = WriteFailingKeyValueStore()
        val packages = InMemoryPluginPackageStore()
        val state = KeyValueRepositorySecurityStateStore(keyValues)
        val publishers = PublisherTrustStore(keyValues, state)
        val revocations = PublisherRevocationStore(keyValues, publishers, state)
        val blocklist = LocalPluginBlocklist(keyValues, commitGuard = publishers)
        val storage = KeyValuePluginStorage(keyValues)
        val oldKey = newKey()
        val nextKey = newKey()
        lateinit var publisherId: String
        var published: PluginIndexEntry? = null
        var sidecar: kotlinx.serialization.json.JsonObject? = null
        private var sequence = 0L

        /** Runs once, as the artifact is served (after the index and the sidecar were verified). */
        var duringDownload: (suspend () -> Unit)? = null
        var scriptRequests = 0

        private val transport = object : PluginHttpTransport {
            override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("pinned repository must use resolved transport")
            override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse {
                val path = request.url.substringBefore('?')
                return when {
                    path.endsWith("/index.json") -> {
                        val envelope = signedPublisherEnvelope(
                            oldKey, REPOSITORY.baseUrl, RepositorySignedDocumentType.INDEX, "index.json",
                            ++sequence, PluginJson.encodeToJsonElement(listOfNotNull(published)),
                        )
                        PluginHttpResponse(200, envelope.toString().encodeToByteArray())
                    }
                    path.endsWith("/$SIDECAR_PATH") -> {
                        val envelope = signedPublisherEnvelope(
                            oldKey, REPOSITORY.baseUrl, RepositorySignedDocumentType.SIDECAR, SIDECAR_PATH,
                            1, requireNotNull(sidecar),
                        )
                        PluginHttpResponse(200, envelope.toString().encodeToByteArray())
                    }
                    path.endsWith("/$SCRIPT_PATH") -> {
                        scriptRequests++
                        duringDownload?.also { duringDownload = null }?.invoke()
                        PluginHttpResponse(200, SCRIPT.encodeToByteArray())
                    }
                    else -> PluginHttpResponse(404, ByteArray(0))
                }
            }
        }

        val client = ExtensionRepositoryClient(
            HttpClient(MockEngine { error("the pinned transport serves every request") }),
            cacheToken = { 1L },
            repositoryTrustPolicy = PublisherRepositoryTrustPolicy(publishers, blocklist, RepositoryTrustPolicies.REQUIRE_CONFIGURED_PIN),
            repositorySecurityState = state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = transport,
        )

        val manager = PluginManager(
            repositoryClient = client,
            packageStore = packages,
            verifier = PluginVerifier(KeyValuePluginTrustStore(keyValues)),
            runtimeFactory = SandboxOnlyScriptPluginRuntimeFactory(NoopScriptPluginRuntimeFactory),
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(transport = PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) }, storage = storage),
                storage = storage,
            ),
            eventGrantAdmission = KeyValuePluginEventGrantAdmission(keyValues, MutablePluginSystemEventAuthorizer()),
            executionTierGate = if (withGate) {
                PublisherExecutionTierGate(
                    publishers,
                    ExecutionTierResolver(publishers, revocations, blocklist, nowEpochSeconds = { 1_000L }),
                )
            } else {
                null
            },
        )

        suspend fun trust() {
            publisherId = publishers.trustRepository(REPOSITORY.baseUrl, publisherRoot(oldKey)).publisherId
            revocations.applyRevocations(REPOSITORY.baseUrl, signedRevocations(oldKey, REPOSITORY.baseUrl, publisherId, expiresAt = 10_000))
        }

        /** The index as the UI fetched it, under the old key: the entry and its install capability. */
        suspend fun fetch(entry: PluginIndexEntry): Pair<PluginIndexEntry, RepositoryIndexAdmission> {
            published = entry
            val snapshot = client.fetchIndexSnapshot(REPOSITORY.baseUrl)
            val fetched = assertIs<RepositoryIndex.Plugins>(snapshot.index).entries.single()
            return fetched to assertNotNull(snapshot.admission)
        }

        /** The rotation is verified and journaled, but writing the new key's mapping fails: it stays pending. */
        suspend fun journalRotation() {
            keyValues.failWritesStartingWith = "plugin.publisher.trust.v1.key."
            assertFailsWith<IllegalStateException> {
                publishers.applyRotation(REPOSITORY.baseUrl, signedRotation(oldKey, nextKey, REPOSITORY.baseUrl, publisherId))
            }
            keyValues.failWritesStartingWith = null
            assertTrue(publishers.hasPendingRotation(publisherId))
            assertEquals(publisherRoot(oldKey).fingerprint, publishers.publisher(publisherId)!!.currentFingerprint, "the record still holds the old key")
        }

        suspend fun assertNothingInstalled() {
            assertTrue(manager.installedPlugins().isEmpty(), "no package was stored")
            // No artifact watermark either: any digest of version 1 (or lower) still passes.
            val scope = assertNotNull(publishers.publisherForRepository(REPOSITORY.baseUrl)).stateScope
            state.requireArtifactNotDowngraded(scope, PLUGIN_ID, 1, "e".repeat(64))
            state.requireArtifactNotDowngraded(scope, PLUGIN_ID, 0, "f".repeat(64))
        }
    }

    @Test
    fun aPackageWithoutASidecarIsNotInstalledFromTheOldKeysIndexWhileARotationIsPending() = runTest {
        val host = Host()
        host.trust()
        val (entry, admission) = host.fetch(v1Entry())
        assertNull(entry.sidecarUrl)
        host.journalRotation()

        assertFailsWith<TrustStateUnavailableException> { host.manager.install(REPOSITORY, entry, admission) }
        assertEquals(0, host.scriptRequests, "refused before the artifact is fetched")
        host.assertNothingInstalled()
    }

    @Test
    fun aRotationJournaledWhileTheArtifactDownloadsStopsTheInstall() = runTest {
        val host = Host()
        host.trust()
        val (entry, admission) = host.fetch(v2Entry())
        assertNotNull(entry.sidecarUrl)
        host.sidecar = sidecarFor(entry)
        // The sidecar is verified (under the old key, still current), then the journal lands mid-download.
        host.duringDownload = { host.journalRotation() }

        assertFailsWith<TrustStateUnavailableException> { host.manager.install(REPOSITORY, entry, admission) }
        assertEquals(1, host.scriptRequests, "the sidecar passed and the artifact was fetched")
        host.assertNothingInstalled()
    }

    @Test
    fun aRotationJournaledAfterTheEarlyCheckButBeforeTheCommitIsRefusedAndRolledBack() = runTest {
        val host = Host()
        host.trust()
        val (entry, admission) = host.fetch(v1Entry())
        // The early requireInstallable passed; verification then reads the legacy trust tokens, and
        // the journal lands there: after the early check, before the trust-locked commit begins.
        host.keyValues.onFirstRead = TRUST_TOKENS_KEY to { host.journalRotation() }

        assertFailsWith<TrustStateUnavailableException> { host.manager.install(REPOSITORY, entry, admission) }
        assertNull(host.keyValues.onFirstRead, "the hook ran, between the early check and the commit")
        assertEquals(1, host.scriptRequests, "the early check passed: the artifact was fetched")
        host.assertNothingInstalled()
    }

    @Test
    fun anInstallWithoutAnExecutionTierGateIsRefusedAndRolledBackWhenARotationIsJournaledMidDownload() = runTest {
        // No gate, so no publisher id: the commit runs under the client's trust-commit lock only.
        val host = Host(withGate = false)
        host.trust()
        val (entry, admission) = host.fetch(v1Entry())
        host.duringDownload = { host.journalRotation() }

        assertFailsWith<TrustStateUnavailableException> { host.manager.install(REPOSITORY, entry, admission) }
        assertEquals(1, host.scriptRequests, "the artifact was fetched; the commit is what refused")
        host.assertNothingInstalled()
    }

    @Test
    fun theSameInstallSucceedsWithoutARotation() = runTest {
        // Control: the fixtures install, so the refusals above are the pending rotation's.
        for (v2 in listOf(false, true)) {
            val host = Host()
            host.trust()
            val (entry, admission) = host.fetch(if (v2) v2Entry() else v1Entry())
            if (v2) host.sidecar = sidecarFor(entry)
            host.manager.install(REPOSITORY, entry, admission)
            assertEquals(1, host.manager.installedPlugins().size)
        }
    }

    private fun v1Entry(): PluginIndexEntry {
        val bytes = SCRIPT.encodeToByteArray()
        return PluginIndexEntry(
            id = PLUGIN_ID,
            name = "Rotation fixture",
            version = "1.0.0",
            versionCode = 1,
            lang = "all",
            scriptUrl = SCRIPT_PATH,
            sources = listOf(SourceIndexEntry(name = "Rotation fixture", lang = "all", id = SOURCE_ID, baseUrl = "https://source.example", originPolicyVersion = 1)),
            runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
            sha256 = Sha256.hex(bytes),
            byteSize = bytes.size,
        )
    }

    private fun v2Entry(): PluginIndexEntry = v1Entry().copy(
        contract = "shinsou",
        runtime = "legacy-shinsou-adapter-v2",
        contentType = "manga",
        contentKinds = setOf("IMAGE_SEQUENCE"),
        capabilities = setOf("CATALOGUE"),
        sidecarUrl = SIDECAR_PATH,
        systemEvents = PluginSystemEventDeclaration(minVersion = 1, maxVersion = 1),
    )

    /** The sidecar that repeats [entry] exactly, as a publisher's tooling writes it. */
    private fun sidecarFor(entry: PluginIndexEntry) = buildJsonObject {
        fun strings(values: Collection<String>) = JsonArray(values.map(::JsonPrimitive))
        val events = buildJsonObject {
            put("protocol", "dev.shinsou.system")
            put("minVersion", 1)
            put("maxVersion", 1)
            put("required", JsonArray(emptyList()))
            put("optional", JsonArray(emptyList()))
        }
        val runtimePermissions = strings(entry.runtimePermissions.orEmpty().map { it.name })
        put("format", "shinsou-extension-sidecar-v2")
        put("contractVersion", 2)
        put("packageId", entry.id)
        put("name", entry.name)
        put("version", entry.version)
        put("versionCode", entry.versionCode)
        put("contract", entry.contract)
        put("runtime", entry.runtime)
        put("lang", entry.lang)
        put("nsfw", false)
        put("installable", true)
        putJsonObject("artifact") {
            put("scriptUrl", entry.scriptUrl)
            put("sha256", entry.sha256)
            put("byteSize", entry.byteSize)
        }
        putJsonObject("content") {
            put("contract", "extension-content-v2")
            put("contractVersion", 2)
            put("type", entry.contentType)
            put("kinds", strings(entry.contentKinds))
        }
        put("capabilities", strings(entry.capabilities))
        put(
            "sources",
            JsonArray(
                entry.sources.orEmpty().map { source ->
                    val sourceId = source.canonicalSourceId ?: source.id.toString()
                    buildJsonObject {
                        put("sourceId", sourceId)
                        put("name", source.name)
                        put("lang", source.lang)
                        put("baseUrl", source.baseUrl)
                        put("contentKinds", strings(if (source.contentKindsDeclared == false) entry.contentKinds else source.contentKinds))
                        put("capabilities", strings(entry.capabilities))
                        put("systemEvents", events)
                        put("requestedHostPermissions", JsonArray(emptyList()))
                        put("runtimePermissions", runtimePermissions)
                        putJsonObject("sourceKey") {
                            put("contractVersion", 2)
                            put("packageId", entry.id)
                            put("sourceId", sourceId)
                            put("legacyLongId", source.legacyLongId)
                        }
                    }
                },
            ),
        )
        put("systemEvents", events)
        put("requestedHostPermissions", JsonArray(emptyList()))
        put("runtimePermissions", runtimePermissions)
    }

    private companion object {
        const val PLUGIN_ID = "all.pending-rotation"
        const val SOURCE_ID = 8_202L
        const val SCRIPT = "var source = { version: 1 };"
        const val SCRIPT_PATH = "plugins/all.pending-rotation.js"
        const val SIDECAR_PATH = "sidecars/all.pending-rotation.json"
        const val TRUST_TOKENS_KEY = "plugin.trustStore.trustedTokens"
        val REPOSITORY = ExtensionRepository("https://repo.example", "Repo")
    }
}

/** Writes under a prefix fail once armed, as a failing disk would (the rotation then stays journaled). */
private class WriteFailingKeyValueStore(private val delegate: KeyValueStore = InMemoryPluginKeyValueStore()) : KeyValueStore {
    var failWritesStartingWith: String? = null

    /** Runs once, on the first read of the given key. */
    var onFirstRead: Pair<String, suspend () -> Unit>? = null
    override suspend fun getString(key: String): String? {
        onFirstRead?.takeIf { it.first == key }?.let { hook ->
            onFirstRead = null
            hook.second()
        }
        return delegate.getString(key)
    }
    override suspend fun putString(key: String, value: String) {
        failWritesStartingWith?.let { check(!key.startsWith(it)) { "simulated write failure" } }
        delegate.putString(key, value)
    }
    override suspend fun remove(key: String) = delegate.remove(key)
}
