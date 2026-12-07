package dev.shinsou.kmp.plugin.storage

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.files.isWholeText
import dev.shinsou.kmp.domain.model.ExactPluginSourceTarget
import dev.shinsou.kmp.plugin.events.DiagnosticMessageV1
import dev.shinsou.kmp.plugin.events.MutablePluginSystemEventAuthorizer
import dev.shinsou.kmp.domain.model.PluginArtifactIdentity
import dev.shinsou.kmp.plugin.events.PluginDiagnosticSeverity
import dev.shinsou.kmp.plugin.events.PluginEventDisposition
import dev.shinsou.kmp.plugin.events.PluginEventGrantKey
import dev.shinsou.kmp.plugin.events.PluginEventOutcome
import dev.shinsou.kmp.plugin.events.PluginHostPermission
import dev.shinsou.kmp.plugin.events.PluginSystemEventCodec
import dev.shinsou.kmp.plugin.events.PluginSystemEventDeclaration
import dev.shinsou.kmp.plugin.events.PluginSystemEventGateway
import dev.shinsou.kmp.plugin.events.PluginSystemEventHandlerRegistry
import dev.shinsou.kmp.plugin.events.PluginSystemEventKind
import dev.shinsou.kmp.plugin.events.PluginSystemEventLane
import dev.shinsou.kmp.plugin.events.PluginSystemEventLimits
import dev.shinsou.kmp.plugin.events.PluginSystemEventNames
import dev.shinsou.kmp.plugin.events.TypedPluginSystemEventHandler
import dev.shinsou.kmp.plugin.events.stablePluginRuntimeInstanceId
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.shinsou.kmp.plugin.manager.ExactPluginSessionOwnership
import dev.shinsou.kmp.plugin.manager.PluginExecutionAdmissionMode
import dev.shinsou.kmp.plugin.manager.PluginManager
import dev.shinsou.kmp.plugin.model.ExtensionRepository
import dev.shinsou.kmp.plugin.model.InstalledPluginMetadata
import dev.shinsou.kmp.plugin.model.PluginIndexEntry
import dev.shinsou.kmp.plugin.model.PluginManifest
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.model.StoredPlugin
import dev.shinsou.kmp.plugin.network.PerHostRequestGate
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.network.PluginRateLimit
import dev.shinsou.kmp.plugin.network.PluginRateLimitProvider
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.runtime.NoopScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntime
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.requireRuntimePermission
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.trust.RepositoryTrustPolicies

class PluginRuntimeIdentitySecurityTest {
    @Test
    fun directRuntimeEnvironmentHasNoImplicitHostCapabilities() {
        val storage = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val environment = ScriptPluginEnvironment(
            network = PluginNetworkClient(
                PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) },
                storage,
            ),
            storage = storage,
        )

        assertTrue(environment.runtimePermissions.isEmpty())
        assertFailsWith<IllegalArgumentException> {
            environment.requireRuntimePermission(PluginRuntimePermission.NETWORK)
        }
    }

    @Test
    fun sessionOwnerKeyIsBoundToArtifactAndSourceIdentity() {
        val first = ExactPluginSourceTarget(
            artifactIdentity = PluginArtifactIdentity("pkg", "1.0.0", 1, "a".repeat(64)),
            sourceKey = SourceKey(2, "pkg", "source", 77L),
        )
        val replacement = first.copy(
            artifactIdentity = first.artifactIdentity.copy(version = "2.0.0", versionCode = 2),
        )
        val otherSource = first.copy(sourceKey = SourceKey(2, "pkg", "other", 77L))
        assertEquals("plugin.events.sessionOwner.v2.${ExactPluginSessionOwnership.targetKey(first)}", ExactPluginSessionOwnership.ownerKey(first))
        assertTrue(ExactPluginSessionOwnership.ownerKey(first) != ExactPluginSessionOwnership.ownerKey(replacement))
        assertTrue(ExactPluginSessionOwnership.ownerKey(first) != ExactPluginSessionOwnership.ownerKey(otherSource))
        assertTrue(ExactPluginSessionOwnership.authorizesCleanup(ExactPluginSessionOwnership.targetKey(first), first))
        assertFalse(ExactPluginSessionOwnership.authorizesCleanup(ExactPluginSessionOwnership.targetKey(first), replacement))
    }

    @Test
    fun logicalRuntimeIdentityIsStableButIsolatesArtifactsAndOpaqueSources() {
        val artifact = PluginArtifactIdentity("pkg", "1.0.0", 1, "a".repeat(64))
        val source = SourceKey(2, "pkg", "source", 77L)
        val sameLogicalSource = source.copy(legacyLongId = 88L)
        val replacement = artifact.copy(version = "2.0.0", versionCode = 2)
        val otherSource = source.copy(sourceId = "other")

        val identity = stablePluginRuntimeInstanceId(artifact, source)
        assertEquals(identity, stablePluginRuntimeInstanceId(artifact, sameLogicalSource))
        assertTrue(identity != stablePluginRuntimeInstanceId(replacement, source))
        assertTrue(identity != stablePluginRuntimeInstanceId(artifact, otherSource))
        assertTrue(identity.matches(Regex("^runtime-[0-9a-f]{64}$")))
    }

    @Test
    fun collidingManifestIsRejectedBeforeRuntimeFactoryExecutes() = runTest {
        val factory = CountingRuntimeFactory()
        val manager = manager(factory)
        manager.install(REPOSITORY, entry("package.first", 41L))
        assertEquals(1, factory.createCount)

        assertFailsWith<IllegalArgumentException> {
            manager.install(REPOSITORY, entry("package.attacker", 41L))
        }

        assertEquals(1, factory.createCount, "a colliding package must never evaluate its script")
        assertEquals(listOf("package.first"), manager.installedPlugins().map { it.manifest.id })
    }

    @Test
    fun samePackageUpdateKeepsItsReservationAndCanReplaceTheRuntime() = runTest {
        val factory = CountingRuntimeFactory()
        val manager = manager(factory)
        val first = entry("package.same", 42L)
        manager.install(REPOSITORY, first)

        manager.update(REPOSITORY, first.copy(version = "2.0.0", versionCode = 2))

        assertEquals(2, factory.createCount)
        assertEquals("2.0.0", manager.installedPlugins().single().manifest.version)
        assertEquals(42L, manager.catalogueSources().single().id)
    }

    @Test
    fun storedCollisionIsRejectedBeforeEitherRuntimeExecutes() = runTest {
        val bytes = SCRIPT.encodeToByteArray()
        val hash = Sha256.hex(bytes)
        val store = InMemoryPluginPackageStore()
        listOf("package.stored-one", "package.stored-two").forEach { packageId ->
            val manifest = PluginManifest(
                id = packageId,
                name = packageId,
                version = "1.0.0",
                versionCode = 1,
                lang = "all",
                script = "$packageId.js",
                signature = hash,
                sources = listOf(SourceIndexEntry(packageId, "all", 81L, "https://source.example")),
            )
            store.put(StoredPlugin(InstalledPluginMetadata(manifest, installedSha256 = hash, legacyTrustOnInstall = true), bytes))
        }
        val factory = CountingRuntimeFactory()
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val manager = PluginManager(
            ExtensionRepositoryClient(HttpClient(MockEngine { respond(SCRIPT) })),
            store,
            PluginVerifier(KeyValuePluginTrustStore(keyValues)),
            factory,
            ScriptPluginEnvironment(
                PluginNetworkClient(PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) }, storage),
                storage,
            ),
            executionTierGate = null,
        )

        // Neither package of a stored collision runs (which one owns the id is ambiguous), and the
        // collision no longer keeps unrelated packages from loading.
        manager.loadInstalled()
        assertEquals(0, factory.createCount)
        assertNull(manager.source(81L))
    }

    @Test
    fun failedFactoryRollsBackReservationForANewOwner() = runTest {
        val factory = CountingRuntimeFactory(failPackage = "package.failed")
        val manager = manager(factory)

        assertFailsWith<IllegalStateException> {
            manager.install(REPOSITORY, entry("package.failed", 43L))
        }
        manager.install(REPOSITORY, entry("package.recovery", 43L))

        assertEquals(2, factory.createCount)
        assertEquals("package.recovery", manager.installedPlugins().single().manifest.id)
    }

    @Test
    fun cancellationDuringFactoryCreationRollsBackReservation() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val factory = CountingRuntimeFactory(pausePackage = "package.cancelled", entered = entered, release = release)
        val manager = manager(factory)
        val installing = launch { manager.install(REPOSITORY, entry("package.cancelled", 44L)) }
        entered.await()

        installing.cancelAndJoin()
        factory.pausePackage = null
        manager.install(REPOSITORY, entry("package.after-cancel", 44L))

        assertTrue(installing.isCancelled)
        assertEquals("package.after-cancel", manager.installedPlugins().single().manifest.id)
    }

    @Test
    fun explicitRuntimePermissionsArePassedToFactoryAndStorageFailsClosed() = runTest {
        val factory = CountingRuntimeFactory()
        val manager = manager(factory)

        manager.install(
            REPOSITORY,
            entry("package.permissions", 45L).copy(
                runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
            ),
        )

        val environment = requireNotNull(factory.lastEnvironment)
        assertEquals(setOf(PluginRuntimePermission.EXECUTE_SCRIPT), environment.runtimePermissions)
        assertNull(environment.storage.getCredential(45L))
        assertTrue(environment.storage.getCookies(45L).isEmpty())
    }

    @Test
    fun managerReloadsReuseLogicalIdentityAndCurrentGenerationSurvivesTheGatewayBound() = runTest {
        val sourceKey = SourceKey.fromLegacy("package.reload", 46L)
        val scriptBytes = SCRIPT.encodeToByteArray()
        val digest = Sha256.hex(scriptBytes)
        val artifact = PluginArtifactIdentity("package.reload", "1.0.0", 1, digest)
        val manifest = PluginManifest(
            id = artifact.packageId,
            name = "Reload fixture",
            version = artifact.version,
            versionCode = artifact.versionCode,
            lang = "all",
            script = "package.reload.js",
            signature = digest,
            sources = listOf(SourceIndexEntry("Reload fixture", "all", 46L, "https://source.example")),
            systemEvents = PluginSystemEventDeclaration(
                minVersion = 1,
                maxVersion = 1,
                optional = setOf(PluginSystemEventNames.DIAGNOSTIC_CAPABILITY),
            ),
            runtimePermissions = setOf(PluginRuntimePermission.EXECUTE_SCRIPT),
        )
        val authorizer = MutablePluginSystemEventAuthorizer().also {
            it.grant(
                PluginEventGrantKey(artifact, sourceKey),
                setOf(PluginHostPermission.REPORT_DIAGNOSTIC),
            )
        }
        val codec = PluginSystemEventCodec(PluginSystemEventLimits(maxTrackedRuntimes = 1))
        val handlers = PluginSystemEventHandlerRegistry().also { registry ->
            registry.register(
                TypedPluginSystemEventHandler<DiagnosticMessageV1>(
                    name = PluginSystemEventNames.DIAGNOSTIC_MESSAGE_REPORT,
                    kind = PluginSystemEventKind.EVENT,
                    payloadVersion = 1,
                    lane = PluginSystemEventLane.TRANSIENT,
                    requiredPermission = PluginHostPermission.REPORT_DIAGNOSTIC,
                    decode = { codec.decodePayload(it, DiagnosticMessageV1.serializer()) },
                    execute = { _, _ -> PluginEventOutcome.Succeeded },
                ),
            )
        }
        val gateway = PluginSystemEventGateway(
            registry = handlers,
            authorizer = authorizer,
            codec = codec,
            dispatcherScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        )
        val packageStore = InMemoryPluginPackageStore().also { store ->
            store.put(
                StoredPlugin(
                    InstalledPluginMetadata(
                        manifest = manifest,
                        installedSha256 = digest,
                        legacyTrustOnInstall = true,
                    ),
                    scriptBytes,
                ),
            )
        }
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        val factory = CountingRuntimeFactory()
        val manager = PluginManager(
            repositoryClient = ExtensionRepositoryClient(HttpClient(MockEngine { error("unused") })),
            packageStore = packageStore,
            verifier = PluginVerifier(KeyValuePluginTrustStore(keyValues)),
            runtimeFactory = factory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) },
                    storage,
                ),
                storage = storage,
                systemEventSink = gateway,
            ),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )

        try {
            repeat(3) { manager.loadInstalled() }
            val scopes = factory.environments.map { requireNotNull(it.boundPluginScope) }
            assertEquals(3, scopes.size)
            assertEquals(setOf(stablePluginRuntimeInstanceId(artifact, sourceKey)), scopes.map { it.runtimeInstanceId }.toSet())
            assertEquals(scopes.map { it.runtimeGeneration }.sorted(), scopes.map { it.runtimeGeneration })
            assertEquals(3, scopes.map { it.runtimeGeneration }.distinct().size)

            fun diagnostic(id: String): ByteArray = codec.encodePayload(
                kind = PluginSystemEventKind.EVENT,
                name = PluginSystemEventNames.DIAGNOSTIC_MESSAGE_REPORT,
                id = id,
                payload = DiagnosticMessageV1(
                    code = "reload.identity",
                    severity = PluginDiagnosticSeverity.WARNING,
                    fallbackMessage = "Reload identity fixture",
                ),
                serializer = DiagnosticMessageV1.serializer(),
            )
            assertEquals(
                PluginEventDisposition.ACCEPTED,
                gateway.submit(scopes.last(), diagnostic("reload-current")).disposition,
            )
            assertEquals(
                PluginEventDisposition.RUNTIME_CLOSED,
                gateway.submit(scopes.first(), diagnostic("reload-stale")).disposition,
            )
            advanceUntilIdle()
        } finally {
            manager.close()
            gateway.close()
        }
    }

    private fun manager(factory: ScriptPluginRuntimeFactory): PluginManager {
        val keyValues = InMemoryPluginKeyValueStore()
        val storage = KeyValuePluginStorage(keyValues)
        return PluginManager(
            repositoryClient = ExtensionRepositoryClient(
                HttpClient(MockEngine { respond(SCRIPT) }),
                repositoryTrustPolicy = RepositoryTrustPolicies.UNSIGNED_DEVELOPER_COMPATIBILITY,
            ),
            packageStore = InMemoryPluginPackageStore(),
            verifier = PluginVerifier(KeyValuePluginTrustStore(keyValues)),
            runtimeFactory = factory,
            environment = ScriptPluginEnvironment(
                network = PluginNetworkClient(
                    PluginHttpTransport { PluginHttpResponse(200, ByteArray(0)) },
                    storage,
                    requestGate = PerHostRequestGate(PluginRateLimitProvider { PluginRateLimit(1, 0) }),
                ),
                storage = storage,
            ),
            executionAdmissionMode = PluginExecutionAdmissionMode.UNSAFE_DEVELOPER_COMPATIBILITY,
            executionTierGate = null,
        )
    }

    private fun entry(packageId: String, sourceId: Long): PluginIndexEntry = PluginIndexEntry(
        id = packageId,
        name = packageId,
        version = "1.0.0",
        versionCode = 1,
        lang = "all",
        scriptUrl = "$packageId.js",
        sources = listOf(SourceIndexEntry(packageId, "all", sourceId, "https://source.example")),
        runtimePermissions = PluginRuntimePermission.LEGACY_COMPATIBILITY,
    )

    private companion object {
        const val SCRIPT = "var source = {};"
        val REPOSITORY = ExtensionRepository("https://repo.example", "Repo")
    }
}

private class CountingRuntimeFactory(
    private val failPackage: String? = null,
    var pausePackage: String? = null,
    private val entered: CompletableDeferred<Unit>? = null,
    private val release: CompletableDeferred<Unit>? = null,
) : ScriptPluginRuntimeFactory {
    var createCount: Int = 0
    var lastEnvironment: ScriptPluginEnvironment? = null
    val environments: MutableList<ScriptPluginEnvironment> = mutableListOf()

    override suspend fun create(
        script: String,
        manifest: PluginManifest,
        environment: ScriptPluginEnvironment,
    ): ScriptPluginRuntime {
        createCount += 1
        lastEnvironment = environment
        environments += environment
        if (manifest.id == pausePackage) {
            entered?.complete(Unit)
            release?.await()
        }
        if (manifest.id == failPackage) error("injected runtime failure")
        return NoopScriptPluginRuntimeFactory.create(script, manifest, environment)
    }
}

class BoundPluginStorageSecurityTest {
    @Test
    fun legacyPreferenceNamesCannotAddressCredentialsCookiesOrOwnerState() = runTest {
        val raw = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        raw.setCredential(70L, PluginCredential("owner", "secret"))
        raw.setCookie(70L, PluginCookie("session", "cookie-secret", "source.example"))

        listOf(
            "credential.username",
            "credential.password",
            "cookies",
            "webChallenge.userAgent",
            "v2.owner",
            "credential.record.v2",
            "Credential.Record.V2",
            "preferences.v2",
            "preferences.v2.metadata",
            "preferences.v2.value.616263",
            "preferences.v2.secret.value.616263",
        ).forEach { reserved ->
            assertFailsWith<IllegalArgumentException> { raw.getPreference(70L, reserved) }
            assertFailsWith<IllegalArgumentException> { raw.setPreference(70L, reserved, "forged") }
        }

        assertEquals(PluginCredential("owner", "secret"), raw.getCredential(70L))
        assertEquals("cookie-secret", raw.getCookies(70L).single().value)
    }

    @Test
    fun aPreferenceNamedLikeHostStateNeverReadsMovesOrDeletesIt() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val raw = KeyValuePluginStorage(keyValues)
        raw.setCredential(72L, PluginCredential("legacy", "secret"))
        raw.setCookie(72L, PluginCookie("session", "cookie-secret", "source.example"))
        val host = mapOf(
            "source.72.enabled" to "false",
            "source.72.signed-in" to "1",
            "source.72.migration.marker" to "1",
        )
        host.forEach { (key, value) -> keyValues.putString(key, value) }

        // The numeric scope: Browse state and markers are the plugin's own names, kept apart.
        listOf("enabled", "signed-in", "migration.marker").forEach { name ->
            assertNull(raw.getPreference(72L, name))
            raw.setPreference(72L, name, "plugin")
            assertEquals("plugin", raw.getPreference(72L, name))
            raw.removePreference(72L, name)
        }
        // An exact scope that may read its legacy state: every host-owned name stays its own.
        val exact = BoundPluginStorage(raw, SourceKey.fromLegacy("package.existing", 72L), allowLegacyMigration = true)
        listOf("credential.record.v2", "cookies", "v2.owner", "enabled", "signed-in", "migration.marker").forEach { name ->
            assertNull(exact.getPreference(72L, name), name)
            exact.removePreference(72L, name)
        }
        host.forEach { (key, value) -> assertEquals(value, keyValues.getString(key), key) }
        assertEquals(PluginCredential("legacy", "secret"), raw.getCredential(72L))
        assertEquals("cookie-secret", raw.getCookies(72L).single().value)
    }

    @Test
    fun aCommitWhoseNewSessionCannotBeStartedWritesNoCookie() = runTest {
        val memory = InMemoryPluginKeyValueStore()
        var failSessionWrites = false
        val failing = object : TransactionalKeyValueStore by memory {
            override suspend fun putString(key: String, value: String) {
                if (failSessionWrites && "session" in key.lowercase()) error("storage full")
                memory.putString(key, value)
            }
        }
        val raw = KeyValuePluginStorage(failing)
        val exact = BoundPluginStorage(raw, SourceKey.fromLegacy("package.marker", 76L), allowLegacyMigration = true)
        listOf<Pair<PluginStorage, Long>>(raw to 73L, exact to 76L).forEach { (storage, id) ->
            storage.setCookie(id, PluginCookie("sid", "before", "source.example"))
            val owned = storage.renewCookieSession(id)
            failSessionWrites = true
            assertFailsWith<IllegalStateException> {
                storage.commitInCookieSession(id, owned, emptyMap(), null, listOf(PluginCookie("sid", "imported", "source.example")))
            }
            failSessionWrites = false
            assertEquals(listOf("before"), storage.getCookies(id).map { it.value }, "the imported cookies were never written")
        }
    }

    @Test
    fun aCommitWhoseJarCannotBeWrittenLeavesNoImportedCookie() = runTest {
        val memory = InMemoryPluginKeyValueStore()
        var failJarWrites = false
        val failing = object : TransactionalKeyValueStore by memory {
            override suspend fun putString(key: String, value: String) {
                if (failJarWrites && key.endsWith(".cookies")) error("storage full")
                memory.putString(key, value)
            }
        }
        val raw = KeyValuePluginStorage(failing)
        val exact = BoundPluginStorage(raw, SourceKey.fromLegacy("package.jar", 77L), allowLegacyMigration = true)
        listOf<Pair<PluginStorage, Long>>(raw to 74L, exact to 77L).forEach { (storage, id) ->
            storage.setCookie(id, PluginCookie("sid", "before", "source.example"))
            val owned = storage.renewCookieSession(id)
            failJarWrites = true
            assertFailsWith<IllegalStateException> {
                storage.commitInCookieSession(id, owned, emptyMap(), null, listOf(PluginCookie("sid", "imported", "source.example")))
            }
            failJarWrites = false
            // The jar is written last: the session it failed in already moved on, and no session holds the import.
            assertEquals(listOf("before"), storage.getCookies(id).map { it.value })
            assertEquals(null, storage.commitInCookieSession(id, owned, emptyMap(), null), "the import's session moved on first")
        }
    }

    @Test
    fun aCommitThatFailsOnItsPreferencesLeavesNoImportedCookie() = runTest {
        val raw = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val exact = BoundPluginStorage(raw, SourceKey.fromLegacy("package.quota", 75L), allowLegacyMigration = true)
        listOf<Pair<PluginStorage, Long>>(raw to 72L, exact to 75L).forEach { (storage, id) ->
            storage.setCookie(id, PluginCookie("sid", "before", "source.example"))
            val owned = storage.renewCookieSession(id)
            // More preferences than a source may keep: the step fails part way through them.
            val tooMany = (0..MAX_PLUGIN_PREFERENCES_PER_SOURCE).associate { "k$it" to "v" }
            assertFailsWith<IllegalArgumentException> {
                storage.commitInCookieSession(id, owned, tooMany, "Browser", listOf(PluginCookie("sid", "imported", "source.example")))
            }
            // A session another sign-in begins next finds the jar as it was.
            assertEquals(listOf("before"), storage.getCookies(id).map { it.value })
        }
    }

    @Test
    fun sessionGuardedCommitAndClearWriteNothingOverANewerSession() = runTest {
        val raw = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val exact = BoundPluginStorage(raw, SourceKey.fromLegacy("package.session", 74L), allowLegacyMigration = true)
        listOf<Pair<PluginStorage, Long>>(raw to 71L, exact to 74L).forEach { (storage, id) ->
            storage.setPreference(id, "token", "newer")
            storage.setWebChallengeUserAgent(id, "Newer Browser")
            storage.setCookie(id, PluginCookie("sid", "newer", "source.example"))
            val stale = storage.renewCookieSession(id)
            // Another sign-in (another instance's) came meanwhile: the old step writes nothing.
            val newer = storage.renewCookieSession(id)
            assertNull(
                storage.commitInCookieSession(
                    id, stale, mapOf("token" to "old", "other" to "old"), "Old Browser",
                    listOf(PluginCookie("sid", "old", "source.example"), PluginCookie("extra", "old", "source.example")),
                ),
            )
            assertNull(storage.clearCookiesInSession(id, stale))
            assertEquals(newer, storage.cookieSession(id))
            assertEquals("newer", storage.getPreference(id, "token"))
            assertNull(storage.getPreference(id, "other"))
            assertEquals("Newer Browser", storage.getWebChallengeUserAgent(id))
            assertEquals("newer", storage.getCookies(id).single().value)
            // Still its own: everything in one step, the session after it returned.
            val committed = assertNotNull(
                storage.commitInCookieSession(id, newer, mapOf("token" to null, "other" to "set"), null, listOf(PluginCookie("sid", "imported", "source.example"))),
            )
            assertTrue(committed != newer)
            assertEquals(listOf("imported"), storage.getCookies(id).map { it.value }, "the cookies go in the same step")
            assertEquals(committed, storage.cookieSession(id))
            assertNull(storage.getPreference(id, "token"))
            assertEquals("set", storage.getPreference(id, "other"))
            assertNull(storage.getWebChallengeUserAgent(id))
            storage.setWebChallengeUserAgent(id, "Browser")
            val cleared = assertNotNull(storage.clearCookiesInSession(id, committed))
            assertEquals(cleared, storage.cookieSession(id))
            // A renewal that lost its session never moves the newer one on.
            assertNull(storage.renewCookieSessionIf(id, committed))
            assertEquals(cleared, storage.cookieSession(id))
            val renewed = assertNotNull(storage.renewCookieSessionIf(id, cleared))
            assertTrue(renewed != cleared)
            assertEquals(renewed, storage.cookieSession(id))
            assertTrue(storage.getCookies(id).isEmpty())
            assertNull(storage.getWebChallengeUserAgent(id))
        }
    }

    @Test
    fun clearedCookiesAndUserAgentNeverComeBackFromTheLegacyScope() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val raw = KeyValuePluginStorage(keyValues)
        raw.setCookie(72L, PluginCookie("session", "cookie-secret", "source.example"))
        raw.setWebChallengeUserAgent(72L, "Legacy Browser")
        val key = SourceKey.fromLegacy("package.existing", 72L)
        val first = BoundPluginStorage(raw, key, allowLegacyMigration = true)
        assertEquals("cookie-secret", first.getCookies(72L).single().value)
        assertEquals("Legacy Browser", first.getWebChallengeUserAgent(72L))
        first.clearCookies(72L)
        // A later launch (nothing cached) reads what was stored: nothing.
        val relaunched = BoundPluginStorage(KeyValuePluginStorage(keyValues), key, allowLegacyMigration = true)
        assertTrue(relaunched.getCookies(72L).isEmpty())
        assertNull(relaunched.getWebChallengeUserAgent(72L))

        // Deleting the last cookie, and clearing the User-Agent alone, hold the same way.
        val other = SourceKey.fromLegacy("package.other", 73L)
        raw.setCookie(73L, PluginCookie("session", "cookie-secret", "source.example"))
        raw.setWebChallengeUserAgent(73L, "Legacy Browser")
        val second = BoundPluginStorage(raw, other, allowLegacyMigration = true)
        assertEquals(1, second.getCookies(73L).size)
        assertEquals("Legacy Browser", second.getWebChallengeUserAgent(73L))
        second.deleteCookie(73L, "session", "source.example")
        second.clearWebChallengeUserAgent(73L)
        val again = BoundPluginStorage(KeyValuePluginStorage(keyValues), other, allowLegacyMigration = true)
        assertTrue(again.getCookies(73L).isEmpty())
        assertNull(again.getWebChallengeUserAgent(73L))
        // A cookie set after the clear is stored as usual.
        again.setCookie(73L, PluginCookie("fresh", "new", "source.example"))
        assertEquals(listOf("fresh"), BoundPluginStorage(KeyValuePluginStorage(keyValues), other).getCookies(73L).map { it.name })
    }

    @Test
    fun aClearStartsANewCookieSessionThatEarlierResponsesCannotWriteTo() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val key = SourceKey.fromLegacy("package.session", 75L)
        // The exact scope, a second instance on the same store, and the numeric scope.
        val scopes = listOf(
            BoundPluginStorage(KeyValuePluginStorage(keyValues), key) to
                BoundPluginStorage(KeyValuePluginStorage(keyValues), key),
            KeyValuePluginStorage(keyValues) to KeyValuePluginStorage(keyValues),
        )
        scopes.forEachIndexed { index, (requester, ui) ->
            val id = if (index == 0) 75L else 76L
            requester.setCookie(id, PluginCookie("sid", "signed-in", "source.example"))
            requester.setCookie(id, PluginCookie("pref", "1", "source.example"))
            val sent = requester.cookieSession(id)
            assertEquals(sent, ui.cookieSession(id), "both instances see one session")
            assertTrue(requester.setCookieInSession(id, sent, PluginCookie("sid", "refreshed", "source.example")))
            assertEquals("refreshed", ui.getCookies(id).single { it.name == "sid" }.value)

            ui.clearCookies(id)
            assertNotEquals(sent, requester.cookieSession(id))
            assertFalse(requester.setCookieInSession(id, sent, PluginCookie("sid", "late", "source.example")))
            assertFalse(requester.deleteCookieExactInSession(id, sent, "pref", "source.example", "/"))
            assertTrue(ui.getCookies(id).isEmpty(), "a late response refills nothing")
            assertTrue(requester.getCookies(id).isEmpty())

            val next = requester.cookieSession(id)
            assertTrue(requester.setCookieInSession(id, next, PluginCookie("sid", "new", "source.example")))
            assertTrue(requester.deleteCookieExactInSession(id, next, "sid", "source.example", "/"))
            assertTrue(ui.getCookies(id).isEmpty())
            ui.clearCookies(id)
            assertNotEquals(next, ui.cookieSession(id), "every clear starts another session")

            // Dropping expired cookies is held to the session as well.
            val current = ui.cookieSession(id)
            ui.setCookie(id, PluginCookie("short", "1", "source.example", expiresAtEpochMillis = 100L))
            assertFalse(requester.deleteExpiredCookiesInSession(id, next, nowEpochMillis = 200L))
            assertEquals(listOf("short"), ui.getCookies(id).map { it.name }, "a late cleanup leaves the new session alone")
            assertTrue(requester.deleteExpiredCookiesInSession(id, current, nowEpochMillis = 200L))
            assertTrue(ui.getCookies(id).isEmpty())
        }
        // The numeric marker lives apart from preferences: one named like it is an ordinary preference.
        val numeric = KeyValuePluginStorage(keyValues)
        val session = numeric.cookieSession(76L)
        numeric.setPreference(76L, "cookies.session", "x")
        assertEquals("x", numeric.getPreference(76L, "cookies.session"))
        numeric.removePreference(76L, "cookies.session")
        assertEquals(session, numeric.cookieSession(76L))
    }

    @Test
    fun theLegacySessionComesInWithTheFirstClaimWhateverClaimsIt() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val raw = KeyValuePluginStorage(keyValues)
        raw.setCookie(74L, PluginCookie("session", "cookie-secret", "source.example"))
        raw.setWebChallengeUserAgent(74L, "Legacy Browser")
        val key = SourceKey.fromLegacy("package.first", 74L)
        // The first thing the source does is write a preference, not read its cookies.
        BoundPluginStorage(raw, key, allowLegacyMigration = true).setPreference(74L, "mode", "1")
        val later = BoundPluginStorage(KeyValuePluginStorage(keyValues), key, allowLegacyMigration = true)
        assertEquals("cookie-secret", later.getCookies(74L).single().value)
        assertEquals("Legacy Browser", later.getWebChallengeUserAgent(74L))
    }

    @Test
    fun aClaimedScopeWithoutItsOwnJarNeverReadsTheLegacyOne() = runTest {
        // What an earlier version left after a sign-out: the scope claimed, its cleared jar and
        // User-Agent removed, the legacy ones still there. Signed out it stays.
        val keyValues = InMemoryPluginKeyValueStore()
        val raw = KeyValuePluginStorage(keyValues)
        val key = SourceKey.fromLegacy("package.cleared", 75L)
        BoundPluginStorage(raw, key).setPreference(75L, "mode", "1")
        raw.setCookie(75L, PluginCookie("session", "cookie-secret", "source.example"))
        raw.setWebChallengeUserAgent(75L, "Legacy Browser")
        val upgraded = BoundPluginStorage(KeyValuePluginStorage(keyValues), key, allowLegacyMigration = true)
        assertTrue(upgraded.getCookies(75L).isEmpty())
        assertNull(upgraded.getWebChallengeUserAgent(75L))
        // A legacy jar that cannot be read is left behind; the source's other records still work.
        keyValues.putString("source.76.cookies", "not a jar")
        val broken = BoundPluginStorage(KeyValuePluginStorage(keyValues), SourceKey.fromLegacy("package.broken", 76L), allowLegacyMigration = true)
        broken.setPreference(76L, "mode", "1")
        assertEquals("1", broken.getPreference(76L, "mode"))
        assertTrue(broken.getCookies(76L).isEmpty())
    }

    @Test
    fun aSignOutInAnotherProcessIsNeitherUndoneNorMissed() = runTest {
        val shared = InMemoryPluginKeyValueStore()
        val reachedLegacy = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        // The first claim pauses as it reads the legacy jar.
        val pausing = object : dev.shinsou.kmp.files.TransactionalKeyValueStore by shared {
            override suspend fun getString(key: String): String? {
                if (key == "source.77.cookies" && !reachedLegacy.isCompleted) {
                    reachedLegacy.complete(Unit)
                    resume.await()
                }
                return shared.getString(key)
            }
        }
        KeyValuePluginStorage(shared).setCookie(77L, PluginCookie("session", "cookie-secret", "source.example"))
        val key = SourceKey.fromLegacy("package.shared", 77L)
        val first = BoundPluginStorage(KeyValuePluginStorage(pausing), key, allowLegacyMigration = true)
        val second = BoundPluginStorage(KeyValuePluginStorage(shared), key, allowLegacyMigration = true)
        val reading = launch { first.getCookies(77L) }
        reachedLegacy.await()
        // Another process signs out while the first claim is under way: it waits for it.
        val signingOut = launch { second.clearCookies(77L) }
        resume.complete(Unit)
        reading.join()
        signingOut.join()
        assertTrue(second.getCookies(77L).isEmpty())
        assertTrue(first.getCookies(77L).isEmpty(), "the other process's sign-out is seen, not a cached jar")
        first.setCookie(77L, PluginCookie("fresh", "new", "source.example"))
        assertEquals(listOf("fresh"), second.getCookies(77L).map { it.name }, "never the signed-out cookie written back")
    }

    @Test
    fun exactPreferenceNamespaceSafelyEncodesReservedLookingNamesAndBoundsValues() = runTest {
        val exact = BoundPluginStorage(
            KeyValuePluginStorage(InMemoryPluginKeyValueStore()),
            SourceKey.fromLegacy("package.exact", 70L),
        )

        exact.setPreference(70L, "credential.password", "ordinary-preference")
        assertEquals("ordinary-preference", exact.getPreference(70L, "credential.password"))
        assertFailsWith<IllegalArgumentException> {
            exact.setPreference(70L, "large", "x".repeat(MAX_PLUGIN_PREFERENCE_VALUE_BYTES + 1))
        }
    }

    @Test
    fun preferencesEnforceDurablePerSourceKeyAndByteQuotas() = runTest {
        val keyValues = InMemoryPluginKeyValueStore()
        val first = KeyValuePluginStorage(keyValues)

        repeat(MAX_PLUGIN_PREFERENCES_PER_SOURCE) { index ->
            first.setPreference(700L, "key-$index", "v")
        }
        assertFailsWith<IllegalArgumentException> {
            first.setPreference(700L, "one-too-many", "v")
        }

        val reopened = KeyValuePluginStorage(keyValues)
        assertFailsWith<IllegalArgumentException> {
            reopened.setPreference(700L, "still-too-many", "v")
        }
        reopened.removePreference(700L, "key-0")
        reopened.setPreference(700L, "replacement", "v")
        assertEquals("v", reopened.getPreference(700L, "replacement"))

        val exact = BoundPluginStorage(
            KeyValuePluginStorage(InMemoryPluginKeyValueStore()),
            SourceKey.fromLegacy("package.quota", 701L),
        )
        exact.setPreference(
            701L,
            "large",
            "x".repeat((MAX_PLUGIN_PREFERENCE_TOTAL_BYTES_PER_SOURCE - "large".length).toInt()),
        )
        assertFailsWith<IllegalArgumentException> {
            exact.setPreference(701L, "overflow", "x")
        }
    }

    @Test
    fun aValueHoldingHalfOfACharacterIsRefusedBeforeItCountsAgainstTheQuota() = runTest {
        val half = "\uD83D"
        val keyValues = WholeTextOnlyKeyValueStore()
        val legacy = KeyValuePluginStorage(keyValues)
        val exact = BoundPluginStorage(KeyValuePluginStorage(keyValues), SourceKey.fromLegacy("package.half", 704L))
        val full = "x".repeat((MAX_PLUGIN_PREFERENCE_TOTAL_BYTES_PER_SOURCE - "large".length).toInt())
        listOf(703L to legacy, 704L to exact).forEach { (sourceId, storage) ->
            assertFailsWith<IllegalArgumentException> { storage.setPreference(sourceId, "large", full.dropLast(1) + half) }
            assertFailsWith<IllegalArgumentException> { storage.setPreference(sourceId, "theme$half", "dark") }
            assertFailsWith<IllegalArgumentException> { storage.setCredential(sourceId, PluginCredential("reader", "pass$half")) }
            assertFailsWith<IllegalArgumentException> { storage.setWebChallengeUserAgent(sourceId, "Agent/1 $half") }
            assertFailsWith<IllegalArgumentException> {
                storage.setCookie(sourceId, PluginCookie(name = "sid", value = "1", domain = "example.com", path = "/a$half"))
            }
        }
        assertTrue(keyValues.values.isEmpty(), "nothing refused left a reservation or an owner behind: ${keyValues.values.keys}")
        assertEquals(0, keyValues.refused)
        // The whole quota is still there for a value the stores can keep.
        listOf(703L to legacy, 704L to exact).forEach { (sourceId, storage) ->
            storage.setPreference(sourceId, "large", full)
            assertEquals(full, storage.getPreference(sourceId, "large"))
        }
    }

    @Test
    fun sensitivePreferenceValuesRetainProtectedPhysicalStorageRouting() = runTest {
        val keyValues = RoutingRecordingPluginKeyValueStore()
        val raw = KeyValuePluginStorage(keyValues)

        raw.setPreference(702L, "authToken", "top-secret")
        raw.setPreference(702L, "theme", "dark")

        val secretRecord = keyValues.values.entries.single { it.value == "top-secret" }
        val ordinaryRecord = keyValues.values.entries.single { it.value == "dark" }
        assertTrue(isSensitivePluginKey(secretRecord.key))
        assertFalse(isSensitivePluginKey(ordinaryRecord.key))
        assertTrue(keyValues.values.entries.none { (key, value) ->
            !isSensitivePluginKey(key) && value.contains("top-secret")
        })
    }

    @Test
    fun credentialsAreBoundedForLegacyAndExactStorage() = runTest {
        val raw = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        assertFailsWith<IllegalArgumentException> {
            raw.setCredential(
                703L,
                PluginCredential("u".repeat(MAX_PLUGIN_CREDENTIAL_USERNAME_BYTES + 1), "password"),
            )
        }
        val exact = BoundPluginStorage(raw, SourceKey.fromLegacy("package.credential", 703L))
        assertFailsWith<IllegalArgumentException> {
            exact.setCredential(
                703L,
                PluginCredential("username", "p".repeat(MAX_PLUGIN_CREDENTIAL_PASSWORD_BYTES + 1)),
            )
        }
    }

    @Test
    fun exactStorageRejectsOversizedIdentityBeforeCreatingPhysicalKeys() {
        val raw = KeyValuePluginStorage(InMemoryPluginKeyValueStore())

        assertFailsWith<IllegalArgumentException> {
            BoundPluginStorage(
                raw,
                SourceKey.fromLegacy("p".repeat(MAX_PLUGIN_SOURCE_PACKAGE_ID_BYTES + 1), 704L),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            BoundPluginStorage(
                raw,
                SourceKey(
                    packageId = "package.valid",
                    sourceId = "來".repeat(MAX_PLUGIN_SOURCE_ID_BYTES / 3 + 1),
                    legacyLongId = 704L,
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            BoundPluginStorage(
                raw,
                SourceKey(
                    packageId = "p".repeat(MAX_PLUGIN_SOURCE_PACKAGE_ID_BYTES),
                    sourceId = "s".repeat(MAX_PLUGIN_SOURCE_ID_BYTES),
                    legacyLongId = 704L,
                ),
            )
        }

        // Exact limits are UTF-8 byte limits, and ordinary reviewed/built-in-shaped ids remain valid.
        BoundPluginStorage(
            raw,
            SourceKey.fromLegacy("zh.bilimanga", BILIMANGA_MANGA_SOURCE_ID),
        )
    }

    @Test
    fun cookieJarRejectsAggregateOverflowBeforePersistenceAndAfterReopen() = runTest {
        val keyValues = RoutingRecordingPluginKeyValueStore()
        val raw = KeyValuePluginStorage(keyValues)
        val sourceId = 705L
        var index = 0

        while (true) {
            val before = keyValues.values["source.$sourceId.cookies"]
            val failure = runCatching {
                raw.setCookie(
                    sourceId,
                    PluginCookie(
                        name = "cookie-$index",
                        value = "x".repeat(MAX_COOKIE_BYTES - 64),
                        domain = "source.example",
                    ),
                )
            }.exceptionOrNull()
            if (failure != null) {
                assertTrue(failure is IllegalArgumentException)
                assertEquals(before, keyValues.values["source.$sourceId.cookies"])
                break
            }
            index += 1
        }
        assertTrue(index in 1 until MAX_COOKIES_PER_SOURCE)

        keyValues.values["source.706.cookies"] = "x".repeat(MAX_PLUGIN_COOKIE_JAR_ENCODED_BYTES + 1)
        assertFailsWith<IllegalArgumentException> {
            KeyValuePluginStorage(keyValues).getCookies(706L)
        }
    }

    @Test
    fun expiredCookiesAreDroppedTogetherFromTheJarARuntimeUses() = runTest {
        val keyValues = RoutingRecordingPluginKeyValueStore()
        val raw = KeyValuePluginStorage(keyValues)
        val exact = BoundPluginStorage(raw, SourceKey.fromLegacy("package.expiry", 708L))
        for ((storage, sourceId) in listOf(exact to 708L, raw to 709L)) {
            storage.setCookie(sourceId, PluginCookie("old", "1", "source.example", expiresAtEpochMillis = 1_000))
            storage.setCookie(sourceId, PluginCookie("refreshed", "2", "source.example", expiresAtEpochMillis = 9_000))
            storage.setCookie(sourceId, PluginCookie("session", "3", "source.example"))

            storage.deleteExpiredCookies(sourceId, nowEpochMillis = 5_000)

            assertEquals(setOf("refreshed", "session"), storage.getCookies(sourceId).map { it.name }.toSet())
        }
    }

    @Test
    fun exactCookieJarUsesTheSameDurableAggregateByteBound() = runTest {
        val keyValues = RoutingRecordingPluginKeyValueStore()
        val exact = BoundPluginStorage(
            KeyValuePluginStorage(keyValues),
            SourceKey.fromLegacy("package.cookies", 707L),
        )
        var index = 0

        while (true) {
            val cookieRecord = keyValues.values.entries.singleOrNull { it.key.endsWith(".cookies") }
            val before = cookieRecord?.value
            val failure = runCatching {
                exact.setCookie(
                    707L,
                    PluginCookie(
                        name = "cookie-$index",
                        value = "x".repeat(MAX_COOKIE_BYTES - 64),
                        domain = "source.example",
                    ),
                )
            }.exceptionOrNull()
            if (failure != null) {
                assertTrue(failure is IllegalArgumentException)
                assertEquals(before, keyValues.values.entries.single { it.key.endsWith(".cookies") }.value)
                break
            }
            index += 1
        }
        assertTrue(index in 1 until MAX_COOKIES_PER_SOURCE)
    }

    @Test
    fun credentialUpdateHasOneSensitiveCommitPointAndSurvivesCleanupFailure() = runTest {
        val keyValues = FailingCredentialCleanupKeyValueStore()
        val raw = KeyValuePluginStorage(keyValues)
        raw.setCredential(708L, PluginCredential("old-user", "old-password"))
        keyValues.failLegacyCleanup = true

        // Committed is stored: a cleanup that fails afterwards is never reported as a failed write.
        raw.setCredential(708L, PluginCredential("new-user", "new-password"))

        assertEquals(
            PluginCredential("new-user", "new-password"),
            KeyValuePluginStorage(keyValues).getCredential(708L),
        )
        val authoritative = keyValues.values.entries.single { it.key.endsWith(".credential.record.v2") }
        assertTrue(isSensitivePluginKey(authoritative.key))
        assertFalse(authoritative.value.contains("old-password"))
    }

    @Test
    fun incompleteLegacyCredentialFailsClosedAndClearTombstonePreventsResurrection() = runTest {
        val keyValues = RoutingRecordingPluginKeyValueStore()
        keyValues.values["source.709.credential.username"] = "orphan-user"
        assertFailsWith<IllegalArgumentException> {
            KeyValuePluginStorage(keyValues).getCredential(709L)
        }

        keyValues.values["source.710.credential.username"] = "legacy-user"
        keyValues.values["source.710.credential.password"] = "legacy-password"
        val raw = KeyValuePluginStorage(keyValues)
        assertEquals(PluginCredential("legacy-user", "legacy-password"), raw.getCredential(710L))
        raw.clearCredential(710L)

        // Even if an interrupted/old writer leaves both legacy keys behind, the authoritative
        // cleared record wins and they can never be combined or resurrected.
        keyValues.values["source.710.credential.username"] = "stale-user"
        keyValues.values["source.710.credential.password"] = "stale-password"
        assertNull(KeyValuePluginStorage(keyValues).getCredential(710L))
    }

    @Test
    fun differentPackageReusingLongCannotReadExactState() = runTest {
        val raw = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val first = BoundPluginStorage(raw, SourceKey.fromLegacy("package.first", 71L))
        first.setCredential(71L, PluginCredential("owner", "secret"))
        first.setPreference(71L, "mode", "private")

        val attacker = BoundPluginStorage(raw, SourceKey.fromLegacy("package.attacker", 71L))

        assertNull(attacker.getCredential(71L))
        assertNull(attacker.getPreference(71L, "mode"))
    }

    @Test
    fun verifiedExistingOwnerMigratesLegacyStateOnce() = runTest {
        val raw = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        raw.setCredential(72L, PluginCredential("legacy", "secret"))
        raw.setCookie(72L, PluginCookie("session", "cookie-secret", "source.example"))
        val existing = BoundPluginStorage(
            raw,
            SourceKey.fromLegacy("package.existing", 72L),
            allowLegacyMigration = true,
        )

        assertEquals(PluginCredential("legacy", "secret"), existing.getCredential(72L))
        assertEquals("cookie-secret", existing.getCookies(72L).single().value)

        raw.clearCredential(72L)
        raw.clearCookies(72L)
        val update = BoundPluginStorage(raw, SourceKey.fromLegacy("package.existing", 72L))
        assertEquals(PluginCredential("legacy", "secret"), update.getCredential(72L))
        assertEquals("cookie-secret", update.getCookies(72L).single().value)

        val recycled = BoundPluginStorage(raw, SourceKey.fromLegacy("package.recycled", 72L))
        assertNull(recycled.getCredential(72L))
        assertTrue(recycled.getCookies(72L).isEmpty())
    }

    @Test
    fun runtimeCannotSelectAnotherNumericScope() = runTest {
        val storage = BoundPluginStorage(
            KeyValuePluginStorage(InMemoryPluginKeyValueStore()),
            SourceKey.fromLegacy("package.bound", 73L),
        )

        assertFailsWith<IllegalArgumentException> { storage.getCredential(74L) }
        assertFailsWith<IllegalArgumentException> { storage.setPreference(74L, "key", "value") }
    }
}

private class RoutingRecordingPluginKeyValueStore : KeyValueStore {
    val values = mutableMapOf<String, String>()

    override suspend fun getString(key: String): String? = values[key]
    override suspend fun putString(key: String, value: String) {
        values[key] = value
    }
    override suspend fun remove(key: String) {
        values.remove(key)
    }
}

private class FailingCredentialCleanupKeyValueStore : KeyValueStore {
    val values = mutableMapOf<String, String>()
    var failLegacyCleanup: Boolean = false

    override suspend fun getString(key: String): String? = values[key]

    override suspend fun putString(key: String, value: String) {
        values[key] = value
    }

    override suspend fun remove(key: String) {
        if (failLegacyCleanup && key.endsWith(".credential.username")) {
            error("injected obsolete credential cleanup failure")
        }
        values.remove(key)
    }
}

/** Refuses half of a character, as every platform store does. */
private class WholeTextOnlyKeyValueStore : KeyValueStore {
    val values = mutableMapOf<String, String>()
    var refused = 0

    override suspend fun getString(key: String): String? = values[key]
    override suspend fun putString(key: String, value: String) {
        if (!value.isWholeText()) {
            refused++
            throw IllegalArgumentException("half of a character")
        }
        values[key] = value
    }
    override suspend fun remove(key: String) {
        values.remove(key)
    }
}
