package dev.shinsou.kmp.plugin.trust

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.SodiumKeyPair
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.files.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.shinsou.kmp.plugin.network.PluginHostResolution
import dev.shinsou.kmp.plugin.network.PluginHostResolver
import dev.shinsou.kmp.plugin.network.PluginHttpRequest
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.network.PluginHttpTransport
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryException
import dev.shinsou.kmp.plugin.repository.RepositoryIndex
import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.plugin.storage.PluginJson

/** ADR-0002 S5 acceptance (§12): publisher trust, both modes, rotation, revocation, expiry and the block list. */
class PublisherTrustTest {
    private val keys = mutableListOf<SodiumKeyPair>()
    private val clients = mutableListOf<HttpClient>()

    @BeforeTest
    fun initializeCrypto() = runTest { SodiumPrimitives.initialize() }

    @AfterTest
    fun cleanUp() {
        keys.forEach { SodiumPrimitives.destroy(it.privateKey) }
        clients.forEach(HttpClient::close)
    }

    private inner class Host(
        val kv: KeyValueStore = InMemoryPluginKeyValueStore(),
        val state: RepositorySecurityStateStore = KeyValueRepositorySecurityStateStore(kv),
    ) {
        var now = 1_000_000L
        var developerMode = false
        val publishers = PublisherTrustStore(kv, state)
        val revocations = PublisherRevocationStore(kv, publishers, state)
        val blocklist = LocalPluginBlocklist(kv)
        val resolver = ExecutionTierResolver(
            publishers, revocations, blocklist, developerMode = { developerMode }, nowEpochSeconds = { now },
        )
        val policy = PublisherRepositoryTrustPolicy(publishers, blocklist, RepositoryTrustPolicies.REQUIRE_CONFIGURED_PIN)
    }

    @Test
    fun firstUseTrustsTheKeyAndAMirrorIsTheSamePublisher() = runTest {
        val host = Host()
        val key = newKey()
        val first = host.publishers.trustRepository(REPO, root(key))
        assertEquals(PublisherVerification.TOFU, first.verification)
        assertEquals(root(key).fingerprint, first.publisherId)
        val mirror = host.publishers.trustRepository(MIRROR, root(key))
        assertEquals(first.publisherId, mirror.publisherId)
        assertEquals(1, host.publishers.publishers().size)
        // The same URL presenting another key is a substitution, not a new first use.
        assertFailsWith<RepositoryTrustException.KeySubstitution> { host.publishers.trustRepository(REPO, root(newKey())) }
        val decision = assertIs<RepositoryTrustDecision.RequirePinnedSignature>(host.policy.decisionFor(MIRROR))
        assertEquals(root(key), decision.root)
        assertEquals("publisher:${first.publisherId}", decision.stateScope)
    }

    @Test
    fun forgettingARemovedRepositoryLetsItsUrlBeTrustedUnderAnotherKey() = runTest {
        val host = Host()
        val oldKey = newKey()
        val first = host.publishers.trustRepository(REPO, root(oldKey))
        host.publishers.trustRepository(MIRROR, root(oldKey))
        assertFailsWith<RepositoryTrustException.KeySubstitution> { host.publishers.trustRepository(REPO, root(newKey())) }

        host.publishers.forgetRepository(REPO)
        assertNull(host.publishers.publisherForRepository(REPO))
        // The publisher, its key and its other URL are untouched.
        assertEquals(first, host.publishers.publisher(first.publisherId))
        assertEquals(first.publisherId, host.publishers.publisherForRepository(MIRROR)?.publisherId)
        assertFailsWith<RepositoryTrustException.KeySubstitution> { host.publishers.trustRepository(MIRROR, root(newKey())) }

        val dedicated = newKey()
        val second = host.publishers.trustRepository(REPO, root(dedicated))
        assertEquals(root(dedicated).fingerprint, second.publisherId)
        assertEquals(2, host.publishers.publishers().size)
        val decision = assertIs<RepositoryTrustDecision.RequirePinnedSignature>(host.policy.decisionFor(REPO))
        assertEquals(root(dedicated), decision.root)
        // Forgetting is idempotent and never touches a URL that was not mapped.
        host.publishers.forgetRepository(REPO + "/unknown")
        host.publishers.forgetRepository(REPO + "/unknown")
        assertEquals(second.publisherId, host.publishers.publisherForRepository(REPO)?.publisherId)
    }

    @Test
    fun modeBNeverTrustsWithoutTheFullFingerprint() = runTest {
        val host = Host()
        val key = newKey()
        host.publishers.setGlobalMode(PublisherTrustMode.REQUIRE_FINGERPRINT_MATCH)
        assertFailsWith<PublisherTrustException.FingerprintRequired> { host.publishers.trustRepository(REPO, root(key)) }
        assertFailsWith<PublisherTrustException.FingerprintMismatch> {
            host.publishers.trustRepository(REPO, root(key), expectedFingerprint = root(newKey()).fingerprint)
        }
        // The 128-bit display form is not enough to match.
        assertFailsWith<PublisherTrustException.FingerprintMismatch> {
            host.publishers.trustRepository(REPO, root(key), expectedFingerprint = PublisherFingerprint.display(root(key).fingerprint))
        }
        assertNull(host.publishers.publisherForRepository(REPO))
        val trusted = host.publishers.trustRepository(REPO, root(key), expectedFingerprint = hex(key))
        assertEquals(PublisherVerification.FINGERPRINT_MATCHED, trusted.verification)
        assertEquals(PublisherTrustStatus.TRUSTED, trusted.status(host.publishers.globalMode()))
    }

    @Test
    fun aRepositoryCanBeStricterThanTheGlobalMode() = runTest {
        val host = Host()
        val key = newKey()
        assertFailsWith<PublisherTrustException.FingerprintRequired> {
            host.publishers.trustRepository(REPO, root(key), requireFingerprintMatch = true)
        }
        val tofu = host.publishers.trustRepository(REPO, root(key))
        val strict = host.publishers.requireFingerprintMatch(tofu.publisherId)
        assertEquals(PublisherTrustStatus.PENDING_FINGERPRINT_MATCH, strict.status(PublisherTrustMode.TOFU_WITH_OPTIONAL_MATCH))
    }

    @Test
    fun switchingToModeBLeavesTofuPublishersPendingUntilMatched() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val installed = candidate(publisher)
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(installed))
        host.publishers.setGlobalMode(PublisherTrustMode.REQUIRE_FINGERPRINT_MATCH)
        assertEquals(PublisherTrustStatus.PENDING_FINGERPRINT_MATCH, host.publishers.publisher(publisher)!!.status(host.publishers.globalMode()))
        // Installed packages keep running, with a warning; nothing new installs.
        assertEquals(ExecutionTier.Sandboxed(warnings = setOf(ExecutionTierWarning.FINGERPRINT_NOT_MATCHED)), host.resolver.resolve(installed))
        assertFailsWith<PublisherTrustException.NotInstallable> { host.resolver.requireInstallable("pkg", publisher, ARTIFACT) }
        assertFailsWith<PublisherTrustException.FingerprintMismatch> { host.publishers.confirmFingerprint(publisher, root(newKey()).fingerprint) }
        host.publishers.confirmFingerprint(publisher, root(key).fingerprint)
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(installed))
        host.revocations.applyRevocations(REPO, revocations(key, publisher, emptyList(), expiresAt = host.now + DAY, sequence = 1))
        host.resolver.requireInstallable("pkg", publisher, ARTIFACT)
    }

    @Test
    fun nothingInstallsWithoutACurrentRevocationList() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        // A repository withholding the list must not keep installs open forever (freeze attack).
        assertFailsWith<PublisherTrustException.NotInstallable> { host.resolver.requireInstallable("pkg", publisher, ARTIFACT) }
        host.revocations.applyRevocations(REPO, revocations(key, publisher, emptyList(), expiresAt = host.now + DAY, sequence = 1))
        host.resolver.requireInstallable("pkg", publisher, ARTIFACT)
        // Installed packages never depended on it.
        assertEquals(ExecutionTier.Sandboxed(), Host().also { it.publishers.trustRepository(REPO, root(key)) }.resolver.resolve(candidate(publisher)))
    }

    @Test
    fun rotationNeedsBothSignaturesAndKeepsThePublisher() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId

        // Signed by the old key, but the new key never agreed: rejected, nothing changes.
        val unagreed = rotation(old, next, signedByNew = newKey(), publisher = publisher, effective = 1, sequence = 1)
        assertFailsWith<RepositoryTrustException.InvalidSignature> { host.publishers.applyRotation(REPO, unagreed) }
        // Proposed by someone else's key.
        val foreign = newKey()
        assertFailsWith<RepositoryTrustException.KeySubstitution> {
            host.publishers.applyRotation(REPO, rotation(foreign, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1))
        }
        assertEquals(root(old).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)

        val rotated = host.publishers.applyRotation(REPO, rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 2))
        assertEquals(publisher, rotated.publisherId)
        assertEquals(root(next).fingerprint, rotated.currentFingerprint)
        assertEquals(listOf(root(old).fingerprint), rotated.retiredFingerprints)
        assertEquals(root(next), assertIs<RepositoryTrustDecision.RequirePinnedSignature>(host.policy.decisionFor(REPO)).root)
        // Replaying the same rotation does not apply twice; the retired key cannot be trusted again.
        assertFailsWith<RepositoryTrustException> {
            host.publishers.applyRotation(REPO, rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 2))
        }
        assertFailsWith<RepositoryTrustException.KeySubstitution> { host.publishers.trustRepository(MIRROR, root(old)) }
    }

    @Test
    fun aMirrorCannotReplayWhatAnotherMirrorSuperseded() = runTest {
        val host = Host()
        val key = newKey()
        host.publishers.trustRepository(REPO, root(key))
        host.publishers.trustRepository(MIRROR, root(key))
        val bodies = mutableMapOf(
            REPO to envelope(key, REPO, RepositorySignedDocumentType.INDEX, "index.json", 5, index()),
            MIRROR to envelope(key, MIRROR, RepositorySignedDocumentType.INDEX, "index.json", 4, index()),
        )
        val client = client(host, bodies)
        assertIs<RepositoryIndex.Plugins>(client.fetchIndex(REPO))
        assertFailsWith<ExtensionRepositoryException.InvalidDocument> { client.fetchIndex(MIRROR) }
            .also { assertIs<RepositoryTrustException.Replay>(it.cause) }
        bodies[MIRROR] = envelope(key, MIRROR, RepositorySignedDocumentType.INDEX, "index.json", 6, index())
        assertIs<RepositoryIndex.Plugins>(client.fetchIndex(MIRROR))
    }

    @Test
    fun anIndexVerifiedWithAKeyRotatedAwayDuringTheFetchIsNotCommitted() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val staleIndex = envelope(old, REPO, RepositorySignedDocumentType.INDEX, "index.json", 5, index())
        val rotationDocument = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1)
        var body = staleIndex
        var rotateWhileInFlight = true
        val client = documentClient(host) { url ->
            if (rotateWhileInFlight && "index.json" in url) {
                // Another mirror of the publisher applies the rotation after this fetch started.
                rotateWhileInFlight = false
                host.publishers.applyRotation(REPO, rotationDocument)
            }
            PluginHttpResponse(200, body.encodeToByteArray())
        }
        // Verified with the key that was current when the fetch began, committed after the rotation.
        assertFailsWith<RepositoryTrustException.KeyRotatedDuringFetch> { client.fetchPluginIndex(REPO) }
        assertEquals(root(next).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)
        // Nothing was committed: the watermark did not advance to 5, so the new key's lower sequence
        // is still accepted (a replay error otherwise), and only then is an authenticated index listed.
        body = envelope(next, REPO, RepositorySignedDocumentType.INDEX, "index.json", 4, index())
        assertEquals(1, client.fetchPluginIndex(REPO).size)
    }

    @Test
    fun withdrawnArtifactsGoInertAndExpiryOnlyWarns() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + 30 * DAY, sequence = 1))
        assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), host.resolver.resolve(candidate(publisher)))
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher, artifact = OTHER_ARTIFACT)))
        assertFailsWith<PublisherTrustException.NotInstallable> { host.resolver.requireInstallable("pkg", publisher, ARTIFACT) }

        // An older revocation list cannot be replayed to un-withdraw the artifact.
        assertFailsWith<RepositoryTrustException.Replay> {
            host.revocations.applyRevocations(REPO, revocations(key, publisher, emptyList(), expiresAt = host.now + 60 * DAY, sequence = 0))
        }

        // Past expiresAt: installed packages keep running with a warning, however long ago (D8).
        host.now += 365 * DAY
        assertEquals(
            ExecutionTier.Sandboxed(warnings = setOf(ExecutionTierWarning.PUBLISHER_DOCUMENTS_EXPIRED)),
            host.resolver.resolve(candidate(publisher, artifact = OTHER_ARTIFACT)),
        )
        assertFailsWith<PublisherTrustException.NotInstallable> { host.resolver.requireInstallable("pkg", publisher, OTHER_ARTIFACT) }
    }

    @Test
    fun aRevokedKeyMakesItsPublisherInert() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val stranger = newKey()
        assertFailsWith<RepositoryTrustException.KeySubstitution> {
            host.publishers.applyKeyRevocation(REPO, keyRevoked(stranger, publisher))
        }
        host.publishers.applyKeyRevocation(REPO, keyRevoked(key, publisher))
        assertEquals(ExecutionTier.Inert(InertReason.PUBLISHER_KEY_REVOKED), host.resolver.resolve(candidate(publisher)))
        assertFailsWith<PublisherTrustException.KeyRevoked> { host.policy.decisionFor(REPO) }
        assertFailsWith<PublisherTrustException.KeyRevoked> { host.publishers.trustRepository(MIRROR, root(key)) }
    }

    @Test
    fun aRetiredKeyRevokingItselfDoesNotStopThePublisher() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        host.publishers.applyRotation(REPO, rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1))
        val record = host.publishers.applyKeyRevocation(REPO, keyRevoked(old, publisher))
        assertEquals(listOf(root(old).fingerprint), record.revokedFingerprints)
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher)))
    }

    @Test
    fun replacingALostKeyNeedsTheOldPublishersPackagesAuthorizedAgain() = runTest {
        val host = Host()
        val lost = newKey()
        val replacement = newKey()
        val old = host.publishers.trustRepository(REPO, root(lost)).publisherId
        val new = host.publishers.replaceAfterExplicitApproval(REPO, root(replacement))
        assertEquals(PublisherVerification.TOFU, new.verification)
        assertEquals(new.publisherId, host.publishers.publisherForRepository(REPO)!!.publisherId)
        assertEquals(ExecutionTier.Inert(InertReason.PUBLISHER_KEY_REPLACED), host.resolver.resolve(candidate(old)))
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(new.publisherId)))
    }

    @Test
    fun blockingIsImmediateFirstAndSurvivesARestart() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val host = Host(kv)
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        // No package is exempt: an unsigned one is inert (and blockable) like any other.
        val unsigned = ExecutionTierCandidate("unsigned", OTHER_ARTIFACT, null)
        assertEquals(ExecutionTier.Inert(InertReason.UNSIGNED), host.resolver.resolve(unsigned))

        val entries = listOf(
            PluginBlockEntry.Package("pkg", publisher),
            PluginBlockEntry.Artifact(ARTIFACT),
            PluginBlockEntry.Publisher(publisher),
        )
        for (entry in entries) {
            host.blocklist.block(entry)
            val restarted = Host(kv) // a fresh process over the same device storage
            assertEquals(ExecutionTier.Inert(InertReason.BLOCKED_BY_USER), restarted.resolver.resolve(candidate(publisher)))
            assertFailsWith<PublisherTrustException.Blocked> { restarted.resolver.requireInstallable("pkg", publisher, ARTIFACT) }
            restarted.blocklist.unblock(entry)
            assertEquals(ExecutionTier.Sandboxed(), Host(kv).resolver.resolve(candidate(publisher)))
        }
        host.blocklist.block(PluginBlockEntry.Publisher(publisher))
        assertFailsWith<PublisherTrustException.Blocked> { host.policy.decisionFor(REPO) }
        host.blocklist.block(PluginBlockEntry.Artifact(OTHER_ARTIFACT))
        assertEquals(ExecutionTier.Inert(InertReason.BLOCKED_BY_USER), host.resolver.resolve(unsigned))
    }

    @Test
    fun theTierComesFromLocalStateOnly() = runTest {
        val host = Host()
        val publisher = host.publishers.trustRepository(REPO, root(newKey())).publisherId
        assertEquals(ExecutionTier.Inert(InertReason.UNSIGNED), host.resolver.resolve(ExecutionTierCandidate("dev", ARTIFACT, null, developerLocalSource = true)))
        host.developerMode = true
        assertEquals(ExecutionTier.Sandboxed(development = true), host.resolver.resolve(ExecutionTierCandidate("dev", ARTIFACT, null, developerLocalSource = true)))
        assertEquals(ExecutionTier.Inert(InertReason.UNSIGNED), host.resolver.resolve(ExecutionTierCandidate("x", ARTIFACT, null)))
        assertEquals(ExecutionTier.Inert(InertReason.PUBLISHER_NOT_TRUSTED), host.resolver.resolve(candidate(root(newKey()).fingerprint)))
        assertEquals(ExecutionTier.Inert(InertReason.NOT_AUTHORIZED), host.resolver.resolve(candidate(publisher).copy(userAuthorized = false)))
        // A trusted, authorized publisher's package is sandboxed: there is no other tier.
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher)))
    }

    @Test
    fun fingerprintsAndAddRepositoryLinks() = runTest {
        val key = newKey()
        val fingerprint = root(key).fingerprint
        assertEquals(fingerprint, PublisherFingerprint.parse(hex(key)))
        assertEquals(fingerprint, PublisherFingerprint.parse(hex(key).uppercase().chunked(4).joinToString(":")))
        assertEquals(fingerprint, PublisherFingerprint.parse(fingerprint))
        assertNull(PublisherFingerprint.parse(PublisherFingerprint.display(fingerprint)))
        assertEquals(8, PublisherFingerprint.display(fingerprint).split(' ').size)

        val link = AddRepositoryLink.parse("shinsou://add-repository?url=https%3A%2F%2Frepo.example%2Fx&fp=${hex(key)}")
        assertEquals(AddRepositoryLink("https://repo.example/x", fingerprint), link)
        assertEquals(AddRepositoryLink("https://repo.example/x", null), AddRepositoryLink.parse("shinsou://add-repository?url=https://repo.example/x"))
        assertNull(AddRepositoryLink.parse("shinsou://add-repository?url=http://repo.example/x"))
        assertNull(AddRepositoryLink.parse("shinsou://add-repository?url=https://repo.example/x&fp=nonsense"))
        assertNull(AddRepositoryLink.parse("https://add-repository?url=https://repo.example/x"))
    }

    @Test
    fun replacingAKeyKeepsThePublishersStrictMode() = runTest {
        val host = Host()
        val lost = newKey()
        val replacement = newKey()
        val old = host.publishers.trustRepository(REPO, root(lost)).publisherId
        host.publishers.requireFingerprintMatch(old)
        assertFailsWith<PublisherTrustException.FingerprintRequired> { host.publishers.replaceAfterExplicitApproval(REPO, root(replacement)) }
        assertEquals(old, host.publishers.publisherForRepository(REPO)!!.publisherId)
        val new = host.publishers.replaceAfterExplicitApproval(REPO, root(replacement), expectedFingerprint = hex(replacement))
        assertEquals(true, new.requireFingerprintMatch)
        assertEquals(PublisherVerification.FINGERPRINT_MATCHED, new.verification)
    }

    @Test
    fun anInterruptedReplacementFailsClosedAndCanBeCompleted() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val lost = newKey()
        val replacement = newKey()
        val old = host.publishers.trustRepository(REPO, root(lost)).publisherId
        kv.failWritesStartingWith = "plugin.publisher.trust.v1.url."
        assertFailsWith<IllegalStateException> { host.publishers.replaceAfterExplicitApproval(REPO, root(replacement)) }
        // The old publisher is already retired, so nothing of it runs.
        assertEquals(ExecutionTier.Inert(InertReason.PUBLISHER_KEY_REPLACED), host.resolver.resolve(candidate(old)))
        kv.failWritesStartingWith = null
        val new = host.publishers.replaceAfterExplicitApproval(REPO, root(replacement))
        assertEquals(new.publisherId, host.publishers.publisherForRepository(REPO)!!.publisherId)
        // Resuming is limited to the replacement the old publisher names.
        assertFailsWith<RepositoryTrustException.KeySubstitution> { host.publishers.replaceAfterExplicitApproval(MIRROR, root(replacement)) }
    }

    @Test
    fun aRetiredKeyCannotBlockTheCurrentKeysRevocation() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        host.publishers.applyRotation(REPO, rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1))
        host.publishers.applyKeyRevocation(REPO, keyRevoked(old, publisher, sequence = (1L shl 53) - 1))
        host.publishers.applyKeyRevocation(REPO, keyRevoked(next, publisher, sequence = 1))
        assertEquals(ExecutionTier.Inert(InertReason.PUBLISHER_KEY_REVOKED), host.resolver.resolve(candidate(publisher)))
    }

    @Test
    fun aWithdrawalIsEnforcedEvenIfItsWatermarkWasNotRecorded() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val state = FailingAdmissionStateStore(KeyValueRepositorySecurityStateStore(kv))
        val host = Host(kv, state = state)
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        state.failAdmission = true
        assertFailsWith<IllegalStateException> {
            host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 3))
        }
        assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), host.resolver.resolve(candidate(publisher)))
        state.failAdmission = false
        // The stored list itself refuses to go back, whatever the watermark says.
        assertFailsWith<RepositoryTrustException.Replay> {
            host.revocations.applyRevocations(REPO, revocations(key, publisher, emptyList(), expiresAt = host.now + DAY, sequence = 2))
        }
        host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 3))
    }

    @Test
    fun aRepositoryIsInspectedBeforeAnythingIsTrusted() = runTest {
        val host = Host()
        val key = newKey()
        val repoJson = buildJsonObject {
            put("meta", buildJsonObject {
                put("name", "Example Plugins")
                put("signingKeyFingerprint", root(key).fingerprint)
            })
        }
        val client = client(host, mapOf(REPO to envelope(key, REPO, RepositorySignedDocumentType.REPOSITORY, "repo.json", 1, repoJson)))
        // Untrusted: the normal path refuses before any request; inspection shows the key instead.
        assertFailsWith<RepositoryTrustException.UntrustedRepository> { client.fetchRepository(REPO) }
        val presented = client.inspectRepositoryKey(REPO)
        assertEquals(REPO, presented.normalizedBaseUrl)
        assertEquals("Example Plugins", presented.name)
        assertEquals(root(key), presented.key)
        assertNull(host.publishers.publisherForRepository(REPO), "inspection trusts nothing")

        host.publishers.trustRepository(REPO, presented.key)
        assertEquals("Example Plugins", client.fetchRepository(REPO).name)

        // A repo.json whose signature does not verify under the key it presents is rejected.
        val forged = PluginJson.parseToJsonElement(envelope(key, REPO, RepositorySignedDocumentType.REPOSITORY, "repo.json", 1, repoJson)) as JsonObject
        val tampered = JsonObject(forged + ("publicKey" to JsonPrimitive(root(newKey()).publicKeyBase64Url)))
        assertFailsWith<ExtensionRepositoryException.InvalidDocument> {
            client(host, mapOf(MIRROR to tampered.toString())).inspectRepositoryKey(MIRROR)
        }
    }

    @Test
    fun publisherDocumentsAreSyncedFromTheRepository() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val withdrawn = revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1)
        val documents = mutableMapOf<String, String>(REPO + "/" + PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID to withdrawn.toString())
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
        clients += http
        val client = ExtensionRepositoryClient(
            http,
            cacheToken = { 1L },
            repositoryTrustPolicy = host.policy,
            repositorySecurityState = host.state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse {
                    val body = documents[request.url.substringBefore('?')] ?: return PluginHttpResponse(404, ByteArray(0))
                    return PluginHttpResponse(200, body.encodeToByteArray())
                }
            },
        )
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher)))
        assertTrue(security.syncPublisherDocuments(REPO))
        assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), host.resolver.resolve(candidate(publisher)))
        // Nothing new: no change reported.
        assertEquals(false, security.syncPublisherDocuments(REPO))
        // The key revokes itself: the publisher goes inert, and later syncs cannot undo it.
        documents[REPO + "/" + PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID] = keyRevoked(key, publisher).toString()
        assertTrue(security.syncPublisherDocuments(REPO))
        assertEquals(ExecutionTier.Inert(InertReason.PUBLISHER_KEY_REVOKED), host.resolver.resolve(candidate(publisher, OTHER_ARTIFACT)))
        assertEquals(false, security.syncPublisherDocuments(REPO))
    }

    @Test
    fun aStoredWithdrawalIsEnforcedEvenWhenTheSyncIsCancelled() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val withdrawn = revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1).toString()
        val stall = kotlinx.coroutines.CompletableDeferred<Unit>()
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
        clients += http
        val client = ExtensionRepositoryClient(
            http,
            cacheToken = { 1L },
            repositoryTrustPolicy = host.policy,
            repositorySecurityState = host.state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse = when {
                    PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in request.url -> PluginHttpResponse(200, withdrawn.encodeToByteArray())
                    PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in request.url -> { stall.await(); PluginHttpResponse(404, ByteArray(0)) }
                    else -> PluginHttpResponse(404, ByteArray(0))
                }
            },
        )
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        var reevaluations = 0
        val sync = launch { security.syncPublisherDocuments(REPO) { reevaluations++ } }
        testScheduler.advanceUntilIdle()
        sync.cancel() // the refresh timed out on the last document
        sync.join()
        assertEquals(1, reevaluations, "the stored withdrawal was enforced at once")
        assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), host.resolver.resolve(candidate(publisher)))
    }

    private fun documentClient(host: Host, answer: suspend (String) -> PluginHttpResponse): ExtensionRepositoryClient {
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
        clients += http
        return ExtensionRepositoryClient(
            http,
            cacheToken = { 1L },
            repositoryTrustPolicy = host.policy,
            repositorySecurityState = host.state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("resolved transport only")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse =
                    answer(request.url)
            },
        )
    }

    @Test
    fun aRotationThatDoesNotArriveSkipsTheKeyRevocationAndFailsTheSync() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val withdrawn = revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1).toString()
        // Signed by the old key about itself: only verifiable once the rotation is known.
        val selfRevocation = keyRevoked(key, publisher).toString()
        val requested = mutableListOf<String>()
        val client = documentClient(host) { url ->
            requested += url
            when {
                PublisherTrustStore.ROTATION_DOCUMENT_ID in url -> awaitCancellation()
                PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in url -> PluginHttpResponse(200, withdrawn.encodeToByteArray())
                PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in url -> PluginHttpResponse(200, selfRevocation.encodeToByteArray())
                else -> PluginHttpResponse(404, ByteArray(0))
            }
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        var reevaluations = 0
        assertFailsWith<PublisherDocumentsUnresolvedException> {
            security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L) { reevaluations++ }
        }
        // The withdrawal after the stalled rotation still applies (it only tightens) and is enforced.
        assertEquals(1, reevaluations)
        assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), host.resolver.resolve(candidate(publisher)))
        // The key revocation is not even asked for, so it cannot be misread as the current key's.
        assertTrue(requested.none { PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in it }, "$requested")
        // Other packages keep running; a list under an unresolved rotation proves no freshness, so
        // they carry the expiry warning and nothing new installs until the rotation is known.
        assertEquals(
            ExecutionTier.Sandboxed(warnings = setOf(ExecutionTierWarning.PUBLISHER_DOCUMENTS_EXPIRED)),
            host.resolver.resolve(candidate(publisher, OTHER_ARTIFACT)),
        )
        assertFailsWith<PublisherTrustException.NotInstallable> { host.resolver.requireInstallable("pkg", publisher, OTHER_ARTIFACT) }
    }

    @Test
    fun aRotationThatCannotBeStoredIsUnresolvedAndSkipsTheKeyRevocation() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val valid = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1).toString()
        val requested = mutableListOf<String>()
        val client = documentClient(host) { url ->
            requested += url
            if (PublisherTrustStore.ROTATION_DOCUMENT_ID in url) PluginHttpResponse(200, valid.encodeToByteArray())
            else PluginHttpResponse(404, ByteArray(0))
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        // The document is valid; only the durable write fails (not a rejection of the document).
        kv.failWritesStartingWith = "plugin.publisher.trust.v1."
        val failure = assertFailsWith<PublisherDocumentsUnresolvedException> {
            security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L)
        }
        assertTrue(PublisherTrustStore.ROTATION_DOCUMENT_ID in failure.message.orEmpty(), failure.message)
        assertTrue(requested.none { PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in it }, "$requested")
        assertEquals(root(old).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)

        // Once the store works again the same document applies.
        kv.failWritesStartingWith = null
        assertTrue(security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L))
        assertEquals(root(next).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)
    }

    @Test
    fun aRejectedRotationIsIgnoredNotUnresolved() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        // The new key never agreed: the document is rejected by the stored trust.
        val invalid = rotation(old, next, signedByNew = newKey(), publisher = publisher, effective = 1, sequence = 1).toString()
        val requested = mutableListOf<String>()
        val client = documentClient(host) { url ->
            requested += url
            if (PublisherTrustStore.ROTATION_DOCUMENT_ID in url) PluginHttpResponse(200, invalid.encodeToByteArray())
            else PluginHttpResponse(404, ByteArray(0))
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        assertEquals(false, security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L))
        assertTrue(requested.any { PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in it }, "the key revocation is still asked for: $requested")
        assertEquals(root(old).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)
    }

    @Test
    fun aDocumentThatFailsToDownloadIsUnresolvedButAMissingOneIsNot() = runTest {
        val host = Host()
        val key = newKey()
        host.publishers.trustRepository(REPO, root(key))
        var failWithdrawals = true
        val client = documentClient(host) { url ->
            if (failWithdrawals && PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in url) error("connection reset")
            PluginHttpResponse(404, ByteArray(0))
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        assertFailsWith<PublisherDocumentsUnresolvedException> { security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L) }
        failWithdrawals = false
        // Every document missing (404): nothing to apply, and nothing unresolved.
        assertEquals(false, security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L))
    }

    @Test
    fun mirrorsOfOnePublisherApplyTheirDocumentsOneAtATime() = runTest {
        val host = Host()
        val key = newKey()
        host.publishers.trustRepository(REPO, root(key))
        host.publishers.trustRepository(MIRROR, root(key))
        var inFlight = 0
        var maxInFlight = 0
        val client = documentClient(host) {
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            delay(100)
            inFlight--
            PluginHttpResponse(404, ByteArray(0))
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        val first = launch { security.syncPublisherDocuments(REPO) }
        val second = launch { security.syncPublisherDocuments(MIRROR) }
        first.join()
        second.join()
        assertEquals(1, maxInFlight)
    }

    @Test
    fun aRecordStoredWithTheRemovedOfficialVerificationIsMigratedAndKeepsItsOtherFields() = runTest {
        val host = Host()
        val key = newKey()
        val publisherId = host.publishers.trustRepository(REPO, root(key)).publisherId
        val recordKey = "plugin.publisher.trust.v1.record.${Sha256.hex(publisherId.encodeToByteArray())}"
        // The format written before the OFFICIAL_BUILT_IN verification was removed, with data worth keeping.
        val legacy = JsonObject(
            (PluginJson.parseToJsonElement(host.kv.getString(recordKey)!!) as JsonObject) + mapOf(
                "verification" to JsonPrimitive("OFFICIAL_BUILT_IN"),
                "revokedFingerprints" to JsonArray(listOf(JsonPrimitive("sha256:revoked"))),
                "retiredFingerprints" to JsonArray(listOf(JsonPrimitive("sha256:retired"))),
                "keyRevoked" to JsonPrimitive(true),
                "replacedBy" to JsonPrimitive("other-publisher"),
                "rotationSequence" to JsonPrimitive(4),
            ),
        ).toString()
        host.kv.putString(recordKey, legacy)

        val record = host.publishers.publishers().single()
        assertEquals(PublisherVerification.FINGERPRINT_MATCHED, record.verification)
        assertEquals(publisherId, record.publisherId)
        assertEquals(root(key), record.currentKey)
        assertEquals(listOf("sha256:revoked"), record.revokedFingerprints)
        assertEquals(listOf("sha256:retired"), record.retiredFingerprints)
        assertTrue(record.keyRevoked)
        assertEquals("other-publisher", record.replacedBy)
        assertEquals(4L, record.rotationSequence)
        // Read once, the stored record is in the current format.
        assertTrue("OFFICIAL_BUILT_IN" !in host.kv.getString(recordKey)!!)
        assertEquals(PublisherVerification.FINGERPRINT_MATCHED, host.publishers.publisher(publisherId)!!.verification)
    }

    @Test
    fun aRotationWaitsForAnIndexCommitThatAlreadyCheckedTheOldKey() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val state = HookedStateStore(KeyValueRepositorySecurityStateStore(kv))
        val host = Host(kv, state = state)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val rotationDocument = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1)
        var body = envelope(old, REPO, RepositorySignedDocumentType.INDEX, "index.json", 5, index())
        val client = documentClient(host) { PluginHttpResponse(200, body.encodeToByteArray()) }
        val scope = this
        var rotationJob: Job? = null
        var rotatedBeforeTheCommit: Boolean? = null
        // The commit has read the old key and is advancing the shared watermark: exactly then another
        // mirror applies the rotation. Without one lock around check and commit it would land here.
        state.beforeAdmit = { type ->
            if (type == RepositorySignedDocumentType.INDEX && rotationJob == null) {
                rotationJob = scope.launch { host.publishers.applyRotation(REPO, rotationDocument) }
                repeat(20) { yield() }
                rotatedBeforeTheCommit = host.publishers.publisher(publisher)!!.currentFingerprint != root(old).fingerprint
            }
        }
        assertEquals(1, client.fetchPluginIndex(REPO).size)
        assertEquals(false, rotatedBeforeTheCommit, "the rotation waited for the index commit")
        rotationJob!!.join()
        // The rotation then applied in full, and the new key's next index is admitted.
        assertEquals(root(next).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)
        body = envelope(next, REPO, RepositorySignedDocumentType.INDEX, "index.json", 6, index())
        assertEquals(1, client.fetchPluginIndex(REPO).size)
    }

    @Test
    fun aWatermarkThatCannotBeReadLeavesTheRotationUnresolvedNotRejected() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val state = HookedStateStore(KeyValueRepositorySecurityStateStore(kv))
        val host = Host(kv, state = state)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val valid = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1).toString()
        // The old key revokes itself: harmless once retired, fatal if misread as the current key's.
        val selfRevocation = keyRevoked(old, publisher).toString()
        val requested = mutableListOf<String>()
        val client = documentClient(host) { url ->
            requested += url
            when {
                PublisherTrustStore.ROTATION_DOCUMENT_ID in url -> PluginHttpResponse(200, valid.encodeToByteArray())
                PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in url -> PluginHttpResponse(200, selfRevocation.encodeToByteArray())
                else -> PluginHttpResponse(404, ByteArray(0))
            }
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        // The document is valid; only reading its watermark fails (an I/O error, not a verdict).
        state.failReplayCheckOf = RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION
        val failure = assertFailsWith<PublisherDocumentsUnresolvedException> {
            security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L)
        }
        assertTrue(PublisherTrustStore.ROTATION_DOCUMENT_ID in failure.message.orEmpty(), failure.message)
        assertTrue(requested.none { PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in it }, "$requested")
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher)))

        state.failReplayCheckOf = null
        assertTrue(security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L))
        assertEquals(root(next).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher)))
    }

    @Test
    fun aTrustStateReadFailureIsNeverARejection() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val old = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val document = rotation(old, newKey(), signedByNew = newKey(), publisher = publisher, effective = 1, sequence = 1)
        // A store that reports a failed read with an IllegalArgumentException must not make it a rejection.
        kv.failReadsStartingWith = "plugin.publisher.trust.v1."
        val failure = assertFailsWith<IllegalStateException> { host.publishers.applyRotation(REPO, document) }
        assertIs<TrustStateUnavailableException>(failure)
    }

    @Test
    fun withdrawalsFetchedWhileTheRotationIsUnresolvedCanOnlyBeAdded() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        host.revocations.applyRevocations(REPO, revocations(old, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1))
        // Signed by the old key, which the rotation that does not arrive may already have replaced:
        // it lifts ARTIFACT, withdraws OTHER_ARTIFACT and extends the freshness.
        var withdrawals = revocations(old, publisher, listOf(OTHER_ARTIFACT), expiresAt = host.now + 30 * DAY, sequence = 2).toString()
        var rotationArrives = false
        val rotationDocument = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1).toString()
        val client = documentClient(host) { url ->
            when {
                PublisherTrustStore.ROTATION_DOCUMENT_ID in url ->
                    if (rotationArrives) PluginHttpResponse(200, rotationDocument.encodeToByteArray()) else awaitCancellation()
                PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in url -> PluginHttpResponse(200, withdrawals.encodeToByteArray())
                else -> PluginHttpResponse(404, ByteArray(0))
            }
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        assertFailsWith<PublisherDocumentsUnresolvedException> { security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L) }
        // Added, never lifted; neither the expiry nor the sequence moved.
        assertEquals(PublisherRevocations(1, listOf(ARTIFACT, OTHER_ARTIFACT), host.now + DAY), host.revocations.revocations(publisher))
        assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), host.resolver.resolve(candidate(publisher)))
        assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), host.resolver.resolve(candidate(publisher, OTHER_ARTIFACT)))

        // Once the rotation is known the new key's full list applies, replacing the stored one: the
        // additive step left its sequence appliable.
        rotationArrives = true
        withdrawals = revocations(next, publisher, listOf(OTHER_ARTIFACT), expiresAt = host.now + 30 * DAY, sequence = 2).toString()
        assertTrue(security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L))
        assertEquals(PublisherRevocations(2, listOf(OTHER_ARTIFACT), host.now + 30 * DAY), host.revocations.revocations(publisher))
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher)))

        // Without a stored list an additive one enforces its withdrawals but proves no freshness.
        val fresh = Host()
        val key = newKey()
        val other = fresh.publishers.trustRepository(REPO, root(key)).publisherId
        fresh.revocations.applyRevocations(
            REPO, revocations(key, other, listOf(ARTIFACT), expiresAt = fresh.now + DAY, sequence = 1), additiveOnly = true,
        )
        assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), fresh.resolver.resolve(candidate(other)))
        assertFailsWith<PublisherTrustException.NotInstallable> { fresh.resolver.requireInstallable("pkg", other, OTHER_ARTIFACT) }
        // ...and the same list still applies in full afterwards.
        fresh.revocations.applyRevocations(REPO, revocations(key, other, listOf(ARTIFACT), expiresAt = fresh.now + DAY, sequence = 1))
        fresh.resolver.requireInstallable("pkg", other, OTHER_ARTIFACT)
    }

    @Test
    fun anInterruptedRotationCanBeCompletedAndNeverMakesASecondPublisher() = runTest {
        for (failing in listOf("plugin.publisher.trust.v1.key.", "plugin.publisher.trust.v1.record.")) {
            val kv = FailingKeyValueStore()
            val host = Host(kv)
            val old = newKey()
            val next = newKey()
            val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
            val document = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1)
            kv.failWritesStartingWith = failing
            assertFailsWith<IllegalStateException>(failing) { host.publishers.applyRotation(REPO, document) }
            // Not in effect: the old key is still current, and the new key is no new publisher.
            assertEquals(root(old).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint, failing)
            kv.failWritesStartingWith = null
            if (failing.endsWith(".record.")) {
                // The key's mapping got written: a mirror presenting the new key early is refused
                // (fail closed), never trusted as a second publisher that would then block the rotation.
                assertFailsWith<RepositoryTrustException.KeySubstitution>(failing) { host.publishers.trustRepository(MIRROR, root(next)) }
                assertEquals(1, host.publishers.publishers().size, failing)
            }
            // The same document completes it.
            host.publishers.applyRotation(REPO, document)
            assertEquals(root(next).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint, failing)
            assertEquals(publisher, host.publishers.trustRepository(MIRROR, root(next)).publisherId, failing)
            assertEquals(1, host.publishers.publishers().size, failing)
        }
    }

    @Test
    fun aCurrentKeyWhoseMappingWasLostIsRepairedNotTrustedAsANewPublisher() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        host.publishers.applyRotation(REPO, rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1))
        // What an older build's interrupted rotation left: the record names the new key, unmapped.
        val keyKey = "plugin.publisher.trust.v1.key.${Sha256.hex(root(next).fingerprint.encodeToByteArray())}"
        host.kv.remove(keyKey)
        assertEquals(publisher, host.publishers.trustRepository(MIRROR, root(next)).publisherId)
        assertEquals(1, host.publishers.publishers().size)
        assertEquals(publisher, host.kv.getString(keyKey))
    }

    // ------------------------------------------------- round 6: local state, watermarks, journals

    @Test
    fun aCorruptPublisherIndexLeavesAValidRotationUnresolvedNotRejected() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val valid = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1).toString()
        val selfRevocation = keyRevoked(old, publisher).toString()
        val requested = mutableListOf<String>()
        val client = documentClient(host) { url ->
            requested += url
            when {
                PublisherTrustStore.ROTATION_DOCUMENT_ID in url -> PluginHttpResponse(200, valid.encodeToByteArray())
                PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in url -> PluginHttpResponse(200, selfRevocation.encodeToByteArray())
                else -> PluginHttpResponse(404, ByteArray(0))
            }
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        // Only the publisher index is corrupt: the rotation's new-key lookup falls back to it.
        host.kv.putString("plugin.publisher.trust.v1.publishers", "{not json")
        assertIs<TrustStateUnavailableException>(runCatching { host.publishers.applyRotation(REPO, PluginJson.parseToJsonElement(valid) as JsonObject) }.exceptionOrNull())
        val failure = assertFailsWith<PublisherDocumentsUnresolvedException> {
            security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L)
        }
        assertTrue(PublisherTrustStore.ROTATION_DOCUMENT_ID in failure.message.orEmpty(), failure.message)
        // Not "handled": the old key's self-revocation is not applied to a key still treated as current.
        assertTrue(requested.none { PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in it }, "$requested")
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher)))
    }

    @Test
    fun aRepoJsonOfARetiredKeyDoesNotAdvanceTheSharedWatermark() = runTest {
        val host = Host()
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        fun meta(key: SodiumKeyPair) = buildJsonObject {
            put("meta", buildJsonObject { put("name", "Repo"); put("signingKeyFingerprint", root(key).fingerprint) })
        }
        var body = envelope(old, REPO, RepositorySignedDocumentType.REPOSITORY, "repo.json", 5, meta(old))
        var rotateWhileInFlight = true
        val rotationDocument = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1)
        val client = documentClient(host) { url ->
            if (rotateWhileInFlight && "repo.json" in url) {
                rotateWhileInFlight = false
                host.publishers.applyRotation(REPO, rotationDocument) // another mirror rotates meanwhile
            }
            PluginHttpResponse(200, body.encodeToByteArray())
        }
        assertFailsWith<RepositoryTrustException.KeyRotatedDuringFetch> { client.fetchRepository(REPO) }
        // The new key's lower sequence is no replay: the retired key's 5 was never committed.
        body = envelope(next, REPO, RepositorySignedDocumentType.REPOSITORY, "repo.json", 4, meta(next))
        assertEquals("Repo", client.fetchRepository(REPO).name)
    }

    @Test
    fun provisionalWithdrawalsKeepTheVerifiedBasisComparable() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val state = FailingAdmissionStateStore(KeyValueRepositorySecurityStateStore(kv))
        val host = Host(kv, state = state)
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val third = "c".repeat(64)
        val listN = revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1)
        // N is stored but its watermark is not.
        state.failAdmission = true
        assertFailsWith<IllegalStateException> { host.revocations.applyRevocations(REPO, listN) }
        state.failAdmission = false
        // While the rotation is unresolved, N+1 and N+2 withdraw more.
        host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf(OTHER_ARTIFACT), expiresAt = host.now + 9 * DAY, sequence = 2), additiveOnly = true)
        host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf(third), expiresAt = host.now + 9 * DAY, sequence = 3), additiveOnly = true)
        assertEquals(PublisherRevocations(1, listOf(ARTIFACT, OTHER_ARTIFACT, third), host.now + DAY), host.revocations.revocations(publisher))
        // The verified N again is the same document, not an equivocation, and keeps the provisional ones.
        assertEquals(PublisherRevocations(1, listOf(ARTIFACT, OTHER_ARTIFACT, third), host.now + DAY), host.revocations.applyRevocations(REPO, listN))
        // Another N is an equivocation.
        assertFailsWith<RepositoryTrustException> {
            host.revocations.applyRevocations(REPO, revocations(key, publisher, emptyList(), expiresAt = host.now + DAY, sequence = 1))
        }
        // A full N+1 supersedes what lists up to N+1 withdrew, but not N+2's withdrawal.
        assertEquals(
            PublisherRevocations(2, listOf(OTHER_ARTIFACT, third), host.now + 9 * DAY),
            host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf(OTHER_ARTIFACT), expiresAt = host.now + 9 * DAY, sequence = 2)),
        )
    }

    @Test
    fun provisionalWithdrawalsHaveTheirOwnCapAndOverflowIsUnresolved() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        fun digests(prefix: Char) = (0 until 4_096).map { prefix + it.toString(16).padStart(63, '0') }
        host.revocations.applyRevocations(REPO, revocations(key, publisher, digests('a'), expiresAt = host.now + DAY, sequence = 1))
        // Two legitimate lists of 4,096 each: the union is enforced, not refused.
        host.revocations.applyRevocations(REPO, revocations(key, publisher, digests('b'), expiresAt = host.now + DAY, sequence = 2), additiveOnly = true)
        assertEquals(8_192, host.revocations.revocations(publisher)!!.revokedArtifacts.size)
        // Beyond the provisional cap: neither dropped nor "rejected", but unresolved.
        val overflow = runCatching {
            host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf("c".repeat(64)), expiresAt = host.now + DAY, sequence = 3), additiveOnly = true)
        }.exceptionOrNull()
        assertIs<TrustStateUnavailableException>(overflow)
        assertEquals(8_192, host.revocations.revocations(publisher)!!.revokedArtifacts.size)
    }

    @Test
    fun aRevocationListOfTheEarlierFormatStillDecodesAndReverifies() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val storageKey = "plugin.publisher.revocations.v1.${Sha256.hex(publisher.encodeToByteArray())}"
        host.kv.putString(storageKey, """{"sequence":1,"revokedArtifacts":["$ARTIFACT"],"expiresAt":${host.now + DAY}}""")
        assertEquals(PublisherRevocations(1, listOf(ARTIFACT), host.now + DAY), host.revocations.revocations(publisher))
        assertEquals(
            PublisherRevocations(1, listOf(ARTIFACT), host.now + DAY),
            host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1)),
        )
        assertTrue("payloadSha256" in host.kv.getString(storageKey)!!)
    }

    @Test
    fun aRotationCannotBringBackARetiredOrRevokedKey() = runTest {
        val host = Host()
        val first = newKey()
        val second = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(first)).publisherId
        host.publishers.applyRotation(REPO, rotation(first, second, signedByNew = second, publisher = publisher, effective = 1, sequence = 1))
        host.publishers.applyKeyRevocation(REPO, keyRevoked(first, publisher))
        // Signed by the current key and agreed by the retired, self-revoked one.
        assertFailsWith<RepositoryTrustException.KeySubstitution> {
            host.publishers.applyRotation(REPO, rotation(second, first, signedByNew = first, publisher = publisher, effective = 2, sequence = 2))
        }
        assertEquals(root(second).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)

        // A record naming a self-revoked key as current is revoked, whatever keyRevoked says.
        val recordKey = "plugin.publisher.trust.v1.record.${Sha256.hex(publisher.encodeToByteArray())}"
        val stored = PluginJson.parseToJsonElement(host.kv.getString(recordKey)!!) as JsonObject
        host.kv.putString(recordKey, JsonObject(stored + ("revokedFingerprints" to JsonArray(listOf(JsonPrimitive(root(second).fingerprint))))).toString())
        assertFailsWith<PublisherTrustException.KeyRevoked> { host.policy.decisionFor(REPO) }
        assertEquals(ExecutionTier.Inert(InertReason.PUBLISHER_KEY_REVOKED), host.resolver.resolve(candidate(publisher)))
    }

    @Test
    fun aRotationWhoseWatermarkFailedIsCompletedByItsOwnDocument() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val state = FailingAdmissionStateStore(KeyValueRepositorySecurityStateStore(kv))
        val host = Host(kv, state = state)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val document = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 3)
        state.failAdmission = true
        assertFailsWith<IllegalStateException> { host.publishers.applyRotation(REPO, document) }
        state.failAdmission = false
        // The record may already name the new key; the original document (signed by the old key) completes it.
        val completed = host.publishers.applyRotation(REPO, document)
        assertEquals(root(next).fingerprint, completed.currentFingerprint)
        assertFailsWith<RepositoryTrustException.Replay> {
            state.requireDocumentNotReplayed(
                "publisher:$publisher", RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, PublisherTrustStore.ROTATION_DOCUMENT_ID, 2, "0".repeat(64),
            )
        }
        assertNull(kv.getString("plugin.publisher.trust.v1.pending-rotation.${Sha256.hex(publisher.encodeToByteArray())}"))
        // Another document of the retired key is no retry.
        assertFailsWith<RepositoryTrustException.KeySubstitution> {
            host.publishers.applyRotation(REPO, rotation(old, newKey(), signedByNew = next, publisher = publisher, effective = 2, sequence = 4))
        }
    }

    @Test
    fun anIndexWatermarkThatCannotBeReadEndsTheLegacyFallback() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val state = HookedStateStore(KeyValueRepositorySecurityStateStore(kv))
        val host = Host(kv, state = state)
        val key = newKey()
        host.publishers.trustRepository(REPO, root(key))
        val index = envelope(key, REPO, RepositorySignedDocumentType.INDEX, "index.json", 1, index())
        val legacy = envelope(key, REPO, RepositorySignedDocumentType.LEGACY_INDEX, "index.min.json", 1, JsonArray(emptyList()))
        val client = documentClient(host) { url ->
            PluginHttpResponse(200, (if ("index.min.json" in url) legacy else index).encodeToByteArray())
        }
        state.failReplayCheckOf = RepositorySignedDocumentType.INDEX
        assertFailsWith<TrustStateUnavailableException> { client.fetchIndex(REPO) }
        state.failReplayCheckOf = null
        assertIs<RepositoryIndex.Plugins>(client.fetchIndex(REPO))
    }

    @Test
    fun aCorruptWatermarkIsDiscardedOnlyWhenTheUserRemovesTheRepository() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        suspend fun repoJson(sequence: Long) =
            envelope(key, REPO, RepositorySignedDocumentType.REPOSITORY, "repo.json", sequence, buildJsonObject {
                put("meta", buildJsonObject { put("name", "Repo"); put("signingKeyFingerprint", root(key).fingerprint) })
            })
        var repoBody = repoJson(3)
        val client = documentClient(host) { url ->
            val body = if ("repo.json" in url) repoBody else envelope(key, REPO, RepositorySignedDocumentType.INDEX, "index.json", 1, index())
            PluginHttpResponse(200, body.encodeToByteArray())
        }
        client.fetchRepository(REPO)
        val scope = Sha256.hex("publisher:$publisher".encodeToByteArray())
        val indexWatermark = "plugin.repository.security.v1.document.$scope.repository-index.${Sha256.hex("index.json".encodeToByteArray())}"
        host.kv.putString(indexWatermark, "{corrupt")
        // Persistent: no verified document replaces it on its own.
        assertFailsWith<TrustStateUnavailableException> { client.fetchIndex(REPO) }
        assertFailsWith<TrustStateUnavailableException> { client.fetchIndex(REPO) }
        host.publishers.forgetRepository(REPO)
        host.publishers.trustRepository(REPO, root(key))
        assertIs<RepositoryIndex.Plugins>(client.fetchIndex(REPO))
        // Watermarks that still decode were kept: repo.json cannot go back.
        repoBody = repoJson(2)
        assertFailsWith<ExtensionRepositoryException.InvalidDocument> { client.fetchRepository(REPO) }
            .also { assertIs<RepositoryTrustException.Replay>(it.cause) }
    }

    @Test
    fun aWithdrawalOfUnknownOutcomeIsReevaluatedUntilAReevaluationSucceeds() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val withdrawn = revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1).toString()
        val client = documentClient(host) { url ->
            if (PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in url) PluginHttpResponse(200, withdrawn.encodeToByteArray())
            else PluginHttpResponse(404, ByteArray(0))
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        // The withdrawal reaches storage; every read of it afterwards fails (read-back and comparison).
        kv.failReadsAfterWriting = "plugin.publisher.revocations.v1."
        var reevaluations = 0
        assertFailsWith<IllegalStateException> {
            security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L) {
                reevaluations++
                error("the re-evaluation could not read the trust state either")
            }
        }
        assertEquals(1, reevaluations, "re-evaluated although the outcome could not be read")
        // Storage recovers; the next sync sees nothing new but still owes the failed re-evaluation.
        kv.failReadsAfterWriting = null
        kv.failReadsStartingWith = null
        assertTrue(security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L) { reevaluations++ })
        assertEquals(2, reevaluations)
        // Completed: nothing owed any more.
        assertEquals(false, security.syncPublisherDocuments(REPO, documentTimeoutMillis = 1_000L) { reevaluations++ })
        assertEquals(2, reevaluations)
    }

    // ------------------------------------------------- round 8: pending journals, records, listings

    /** A rotation journaled whose new key's mapping could not be written (storage then recovers). */
    private suspend fun interruptedRotation(host: Host, kv: FailingKeyValueStore, old: SodiumKeyPair, next: SodiumKeyPair, publisher: String): JsonObject {
        val document = rotation(old, next, signedByNew = next, publisher = publisher, effective = 1, sequence = 1)
        kv.failWritesStartingWith = "plugin.publisher.trust.v1.key."
        assertFailsWith<IllegalStateException> { host.publishers.applyRotation(REPO, document) }
        kv.failWritesStartingWith = null
        assertTrue(host.publishers.hasPendingRotation(publisher))
        return document
    }

    private fun keyKey(key: SodiumKeyPair) = "plugin.publisher.trust.v1.key.${Sha256.hex(root(key).fingerprint.encodeToByteArray())}"

    @Test
    fun aJournaledNewKeyIsReservedForItsPublisherBeforeItsMappingExists() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val document = interruptedRotation(host, kv, old, next, publisher)
        assertNull(kv.getString(keyKey(next)), "the mapping was not written")
        // Neither a mirror, a replacement nor a first pin makes the reserved key a second publisher.
        assertFailsWith<RepositoryTrustException.KeySubstitution> { host.publishers.trustRepository(MIRROR, root(next)) }
        assertFailsWith<RepositoryTrustException.KeySubstitution> { host.publishers.replaceAfterExplicitApproval(MIRROR, root(next)) }
        assertEquals(1, host.publishers.publishers().size)
        // Nor can another publisher's rotation claim it.
        val other = newKey()
        val otherPublisher = host.publishers.trustRepository(OTHER, root(other)).publisherId
        assertFailsWith<RepositoryTrustException.KeySubstitution> {
            host.publishers.applyRotation(OTHER, rotationFor(OTHER, other, next, otherPublisher))
        }
        // The rotation completes from its own document; the mirror is then the same publisher.
        host.publishers.applyRotation(REPO, document)
        assertEquals(publisher, host.publishers.trustRepository(MIRROR, root(next)).publisherId)
        assertEquals(2, host.publishers.publishers().size)
    }

    @Test
    fun aResumedRotationNeverMapsOverAnotherPublishersKey() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val document = interruptedRotation(host, kv, old, next, publisher)
        // What an earlier build could leave: the new key mapped to another publisher meanwhile.
        kv.putString(keyKey(next), "sha256:another-publisher")
        assertFailsWith<TrustStateUnavailableException> { host.publishers.applyRotation(REPO, document) }
        assertEquals("sha256:another-publisher", kv.getString(keyKey(next)))
        assertEquals(root(old).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)
    }

    @Test
    fun aMirrorAnswering404KeepsAPendingRotationUnresolvedAndTheOldKeysDocumentsOut() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        host.publishers.trustRepository(MIRROR, root(old))
        host.revocations.applyRevocations(REPO, revocations(old, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1))
        interruptedRotation(host, kv, old, next, publisher)
        // The mirror has no rotation document; the old key (perhaps in other hands) lifts ARTIFACT
        // and signs a fresh index and its own revocation.
        val lifted = envelopeObject(old, MIRROR, RepositorySignedDocumentType.REVOCATIONS, PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID, 2,
            buildJsonObject {
                put("publisherId", publisher)
                put("revokedArtifacts", JsonArray(emptyList()))
                put("expiresAt", host.now + 30 * DAY)
            })
        val oldIndex = envelope(old, MIRROR, RepositorySignedDocumentType.INDEX, "index.json", 1, index())
        val requested = mutableListOf<String>()
        val client = documentClient(host) { url ->
            requested += url
            when {
                PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in url -> PluginHttpResponse(200, lifted.toString().encodeToByteArray())
                "index.json" in url -> PluginHttpResponse(200, oldIndex.encodeToByteArray())
                else -> PluginHttpResponse(404, ByteArray(0))
            }
        }
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
        val failure = assertFailsWith<PublisherDocumentsUnresolvedException> {
            security.syncPublisherDocuments(MIRROR, documentTimeoutMillis = 1_000L)
        }
        assertTrue(PublisherTrustStore.ROTATION_DOCUMENT_ID in failure.message.orEmpty(), failure.message)
        assertTrue(requested.none { PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID in it }, "$requested")
        // Nothing was lifted, and the list did not become the basis.
        assertEquals(PublisherRevocations(1, listOf(ARTIFACT), host.now + DAY), host.revocations.revocations(publisher))
        assertFailsWith<TrustStateUnavailableException> { host.revocations.applyRevocations(MIRROR, lifted) }
        assertFailsWith<TrustStateUnavailableException> { host.publishers.applyKeyRevocation(MIRROR, keyRevokedFor(MIRROR, old, publisher)) }
        // The old key's index is not adopted either.
        assertFailsWith<TrustStateUnavailableException> { client.fetchPluginIndex(MIRROR) }
        assertTrue(host.publishers.hasPendingRotation(publisher))
    }

    @Test
    fun aPendingRotationInstallsNothingNewButLeavesInstalledPackagesAlone() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        host.revocations.applyRevocations(REPO, revocations(old, publisher, emptyList(), expiresAt = host.now + DAY, sequence = 1))
        val gate = PublisherExecutionTierGate(host.publishers, host.resolver)
        // Installable before the rotation is journaled.
        host.resolver.requireInstallable("pkg", publisher, ARTIFACT)
        assertEquals(1, gate.withInstallableCommit(REPO, "pkg", publisher, ARTIFACT) { 1 })

        interruptedRotation(host, kv, old, next, publisher)
        assertFailsWith<TrustStateUnavailableException> { host.resolver.requireInstallable("pkg", publisher, ARTIFACT) }
        var committed = false
        assertFailsWith<TrustStateUnavailableException> {
            gate.withInstallableCommit(REPO, "pkg", publisher, ARTIFACT) { committed = true }
        }
        assertEquals(false, committed, "nothing is committed")
        // What is installed keeps its tier (D8).
        assertEquals(ExecutionTier.Sandboxed(), host.resolver.resolve(candidate(publisher)))
    }

    @Test
    fun theOldKeysIndexAdmissionNeitherPassesNorAdvancesTheArtifactWatermarkWhileARotationIsPending() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val signedIndex = envelope(old, REPO, RepositorySignedDocumentType.INDEX, "index.json", 1, index())
        val client = documentClient(host) { url ->
            if ("index.json" in url) PluginHttpResponse(200, signedIndex.encodeToByteArray()) else PluginHttpResponse(404, ByteArray(0))
        }
        val snapshot = client.fetchIndexSnapshot(REPO)
        val entry = assertIs<RepositoryIndex.Plugins>(snapshot.index).entries.single()
        val admission = snapshot.admission
        // The capability is good under the old key.
        client.requireArtifactNotDowngraded(REPO, entry, admission)

        interruptedRotation(host, kv, old, next, publisher)
        assertFailsWith<TrustStateUnavailableException> { client.requireArtifactNotDowngraded(REPO, entry, admission) }
        assertFailsWith<TrustStateUnavailableException> { client.recordCommittedArtifact(REPO, entry, ARTIFACT, admission) }
        // No watermark was recorded: an equal version with another digest is no equivocation yet.
        host.state.requireArtifactNotDowngraded("publisher:$publisher", entry.id, entry.versionCode, OTHER_ARTIFACT)
    }

    @Test
    fun aRepositorySpelledWithATrailingSlashOrAnUpperCaseSchemeStillSyncsItsPublisher() = runTest {
        for (spelling in listOf("$REPO/", "HTTPS://repo.example/extensions", "HTTPS://repo.example/extensions//")) {
            val host = Host()
            val key = newKey()
            val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
            val withdrawn = revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1).toString()
            val requested = mutableListOf<String>()
            val client = documentClient(host) { url ->
                requested += url
                if (PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID in url) PluginHttpResponse(200, withdrawn.encodeToByteArray())
                else PluginHttpResponse(404, ByteArray(0))
            }
            val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, client)
            assertTrue(security.syncPublisherDocuments(spelling), spelling)
            assertEquals(ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED), host.resolver.resolve(candidate(publisher)), spelling)
            assertTrue(requested.isNotEmpty() && requested.all { it.startsWith("$REPO/") }, "$requested")
        }
        // Not a repository URL at all: a failure, never "no publisher, nothing to sync".
        val host = Host()
        host.publishers.trustRepository(REPO, root(newKey()))
        val security = PluginPackageSecurity(host.publishers, host.revocations, host.blocklist, documentClient(host) { PluginHttpResponse(404, ByteArray(0)) })
        assertFailsWith<ExtensionRepositoryException.InvalidUrl> { security.syncPublisherDocuments("ftp://repo.example/extensions") }
    }

    @Test
    fun anotherDocumentOfTheOldKeyIsRefusedBeforeAnyResumingWrite() = runTest {
        val kv = FailingKeyValueStore()
        val host = Host(kv)
        val old = newKey()
        val next = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(old)).publisherId
        val document = interruptedRotation(host, kv, old, next, publisher)
        val impostor = newKey()
        val other = rotation(old, impostor, signedByNew = impostor, publisher = publisher, effective = 1, sequence = 2)
        assertFailsWith<RepositoryTrustException.KeySubstitution> { host.publishers.applyRotation(REPO, other) }
        // Nothing of the journaled rotation was written on its account.
        assertNull(kv.getString(keyKey(next)))
        assertEquals(root(old).fingerprint, host.publishers.publisher(publisher)!!.currentFingerprint)
        assertTrue(host.publishers.hasPendingRotation(publisher))
        // A document signed by neither key of the journal is refused the same way.
        assertFailsWith<RepositoryTrustException.KeySubstitution> {
            host.publishers.applyRotation(REPO, rotation(impostor, newKey(), signedByNew = impostor, publisher = publisher, effective = 1, sequence = 1))
        }
        assertNull(kv.getString(keyKey(next)))
        // The journaled document completes it.
        assertEquals(root(next).fingerprint, host.publishers.applyRotation(REPO, document).currentFingerprint)
        assertEquals(false, host.publishers.hasPendingRotation(publisher))
    }

    @Test
    fun aListWhoseWatermarkFailedIsComparedBeforeAnyProvisionalWithdrawal() = runTest {
        val kv = InMemoryPluginKeyValueStore()
        val state = FailingAdmissionStateStore(KeyValueRepositorySecurityStateStore(kv))
        val host = Host(kv, state = state)
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val listN = revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1)
        val otherN = revocations(key, publisher, listOf(ARTIFACT, OTHER_ARTIFACT), expiresAt = host.now + DAY, sequence = 1)
        state.failAdmission = true
        assertFailsWith<IllegalStateException> { host.revocations.applyRevocations(REPO, listN) }
        state.failAdmission = false
        val stored = PublisherRevocations(1, listOf(ARTIFACT), host.now + DAY)
        // Another N, applied additively (the rotation unresolved) or in full: an equivocation either way.
        for (additive in listOf(true, false)) {
            assertFailsWith<RepositoryTrustException.Equivocation>("additive=$additive") {
                host.revocations.applyRevocations(REPO, otherN, additiveOnly = additive)
            }
            assertEquals(stored, host.revocations.revocations(publisher), "additive=$additive")
        }
        // N itself again adds nothing additively and is the same document in full.
        assertEquals(stored, host.revocations.applyRevocations(REPO, listN, additiveOnly = true))
        assertEquals(stored, host.revocations.applyRevocations(REPO, listN))
    }

    @Test
    fun aRevocationRecordOfNeitherFormatOrMissingAFieldIsUnavailable() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val storageKey = "plugin.publisher.revocations.v1.${Sha256.hex(publisher.encodeToByteArray())}"
        host.revocations.applyRevocations(REPO, revocations(key, publisher, listOf(ARTIFACT), expiresAt = host.now + DAY, sequence = 1))
        val current = PluginJson.parseToJsonElement(host.kv.getString(storageKey)!!) as JsonObject
        assertEquals(JsonPrimitive(2), current["format"], "every field is written explicitly")
        val damaged = listOf(
            "{}",
            JsonObject(current - "provisional").toString(),
            JsonObject(current - "payloadSha256").toString(),
            JsonObject(current - "format").toString(),
            JsonObject(current + ("format" to JsonPrimitive(3))).toString(),
            """{"sequence":1,"revokedArtifacts":["$ARTIFACT"]}""",
            """{"sequence":"1","revokedArtifacts":["$ARTIFACT"],"expiresAt":1}""",
        )
        for (record in damaged) {
            host.kv.putString(storageKey, record)
            assertFailsWith<TrustStateUnavailableException>(record) { host.revocations.revocations(publisher) }
            // Never "nothing withdrawn": the installed package's tier cannot be decided at all.
            assertFailsWith<TrustStateUnavailableException>(record) { host.resolver.resolve(candidate(publisher)) }
        }
        host.kv.putString(storageKey, current.toString())
        assertEquals(PublisherRevocations(1, listOf(ARTIFACT), host.now + DAY), host.revocations.revocations(publisher))
    }

    @Test
    fun removingTheRepositoryRecoversACorruptSidecarWatermark() = runTest {
        val host = Host()
        val key = newKey()
        val publisher = host.publishers.trustRepository(REPO, root(key)).publisherId
        val scope = "publisher:$publisher"
        val digest = "0".repeat(64)
        suspend fun check(path: String, sequence: Long) =
            host.state.requireDocumentNotReplayed(scope, RepositorySignedDocumentType.SIDECAR, path, sequence, digest)
        fun watermarkKey(path: String) =
            "plugin.repository.security.v1.document.${Sha256.hex(scope.encodeToByteArray())}.plugin-sidecar.${Sha256.hex(path.encodeToByteArray())}"
        host.state.admitDocument(scope, RepositorySignedDocumentType.SIDECAR, "plugins/a.sidecar.json", 4, digest)
        host.state.admitDocument(scope, RepositorySignedDocumentType.SIDECAR, "plugins/b.sidecar.json", 7, digest)
        val recovery = host.state as RepositorySecurityStateRecovery
        assertEquals(
            setOf("plugins/a.sidecar.json", "plugins/b.sidecar.json"),
            recovery.documentWatermarks(scope).map { it.documentId }.toSet(),
        )
        host.kv.putString(watermarkKey("plugins/a.sidecar.json"), "{corrupt")
        // One an earlier build wrote unlisted is listed the first time it fails to decode.
        host.kv.putString(watermarkKey("plugins/legacy.sidecar.json"), "{corrupt")
        assertFailsWith<TrustStateUnavailableException> { check("plugins/a.sidecar.json", 5) }
        assertFailsWith<TrustStateUnavailableException> { check("plugins/legacy.sidecar.json", 1) }
        assertFailsWith<TrustStateUnavailableException> { check("plugins/a.sidecar.json", 5) }

        host.publishers.forgetRepository(REPO)
        host.publishers.trustRepository(REPO, root(key))
        check("plugins/a.sidecar.json", 1)
        check("plugins/legacy.sidecar.json", 1)
        // A sidecar watermark that still decodes is kept: no replay below it.
        assertFailsWith<RepositoryTrustException.Replay> { check("plugins/b.sidecar.json", 6) }
        // A listing that no longer decodes is itself discarded on removal, and admissions resume.
        host.kv.putString("plugin.repository.security.v1.documents.${Sha256.hex(scope.encodeToByteArray())}", "[corrupt")
        assertFailsWith<TrustStateUnavailableException> {
            host.state.admitDocument(scope, RepositorySignedDocumentType.SIDECAR, "plugins/c.sidecar.json", 1, digest)
        }
        host.publishers.forgetRepository(REPO)
        host.state.admitDocument(scope, RepositorySignedDocumentType.SIDECAR, "plugins/c.sidecar.json", 1, digest)
        assertFailsWith<RepositoryTrustException.Replay> { check("plugins/b.sidecar.json", 6) }
    }

    private suspend fun rotationFor(repository: String, signedByOld: SodiumKeyPair, next: SodiumKeyPair, publisher: String): JsonObject {
        val statement = PublisherTrustStore.rotationStatement(publisher, root(signedByOld).fingerprint, root(next), 1)
        val payload = buildJsonObject {
            put("publisherId", publisher)
            put("newPublicKey", root(next).publicKeyBase64Url)
            put("newKeyFingerprint", root(next).fingerprint)
            put("effectiveSequence", 1)
            put("newKeySignature", SodiumPrimitives.base64UrlEncode(SodiumPrimitives.signEd25519(statement, next.privateKey)))
        }
        return envelopeObject(signedByOld, repository, RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, PublisherTrustStore.ROTATION_DOCUMENT_ID, 1, payload)
    }

    private suspend fun keyRevokedFor(repository: String, key: SodiumKeyPair, publisher: String): JsonObject =
        envelopeObject(key, repository, RepositorySignedDocumentType.KEY_REVOKED, PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID, 1, buildJsonObject {
            put("publisherId", publisher)
            put("revokedKeyFingerprint", root(key).fingerprint)
        })

    // ---------------------------------------------------------------- helpers

    private fun newKey(): SodiumKeyPair = SodiumPrimitives.generateEd25519KeyPair().also { keys += it }

    private fun root(key: SodiumKeyPair) = RepositoryTrustRoot(
        SodiumPrimitives.base64UrlEncode(key.publicKey),
        PublisherFingerprint.of(key.publicKey),
    )

    private fun hex(key: SodiumKeyPair): String =
        SodiumPrimitives.sha256(key.publicKey).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun candidate(publisher: String, artifact: String = ARTIFACT) =
        ExecutionTierCandidate("pkg", artifact, publisher, userAuthorized = true)

    private suspend fun envelopeObject(
        key: SodiumKeyPair,
        repository: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        payload: JsonElement,
    ): JsonObject {
        val root = root(key)
        val signature = SodiumPrimitives.signEd25519(
            RepositorySignedDocumentVerifier.signingMessage(repository, type, documentId, sequence, root.fingerprint, payload),
            key.privateKey,
        )
        return buildJsonObject {
            put("format", RepositorySignedDocumentVerifier.ENVELOPE_FORMAT)
            put("algorithm", "Ed25519")
            put("keyFingerprint", root.fingerprint)
            put("publicKey", root.publicKeyBase64Url)
            put("payloadType", type.wireValue)
            put("sequence", sequence)
            put("payload", payload)
            put("signature", SodiumPrimitives.base64UrlEncode(signature))
        }
    }

    private suspend fun envelope(
        key: SodiumKeyPair,
        repository: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        payload: JsonElement,
    ): String = envelopeObject(key, repository, type, documentId, sequence, payload).toString()

    private suspend fun rotation(
        signedByOld: SodiumKeyPair,
        next: SodiumKeyPair,
        signedByNew: SodiumKeyPair,
        publisher: String,
        effective: Long,
        sequence: Long,
    ): JsonObject {
        val statement = PublisherTrustStore.rotationStatement(publisher, root(signedByOld).fingerprint, root(next), effective)
        val agreement = SodiumPrimitives.base64UrlEncode(SodiumPrimitives.signEd25519(statement, signedByNew.privateKey))
        val payload = buildJsonObject {
            put("publisherId", publisher)
            put("newPublicKey", root(next).publicKeyBase64Url)
            put("newKeyFingerprint", root(next).fingerprint)
            put("effectiveSequence", effective)
            put("newKeySignature", agreement)
        }
        return envelopeObject(signedByOld, REPO, RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, PublisherTrustStore.ROTATION_DOCUMENT_ID, sequence, payload)
    }

    private suspend fun revocations(key: SodiumKeyPair, publisher: String, artifacts: List<String>, expiresAt: Long, sequence: Long): JsonObject {
        val payload = buildJsonObject {
            put("publisherId", publisher)
            put("revokedArtifacts", JsonArray(artifacts.map(::JsonPrimitive)))
            put("expiresAt", expiresAt)
        }
        return envelopeObject(key, REPO, RepositorySignedDocumentType.REVOCATIONS, PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID, sequence, payload)
    }

    private suspend fun keyRevoked(key: SodiumKeyPair, publisher: String, sequence: Long = 1): JsonObject {
        val payload = buildJsonObject {
            put("publisherId", publisher)
            put("revokedKeyFingerprint", root(key).fingerprint)
        }
        return envelopeObject(key, REPO, RepositorySignedDocumentType.KEY_REVOKED, PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID, sequence, payload)
    }

    private fun index(): JsonElement = PluginJson.parseToJsonElement(
        """[{"id":"pkg","name":"Package","version":"1.0.0","versionCode":3,"lang":"all","nsfw":0,"scriptUrl":"pkg.js","sha256":"$ARTIFACT","byteSize":1}]""",
    )

    private fun client(host: Host, bodies: Map<String, String>): ExtensionRepositoryClient {
        fun bodyFor(url: String) = bodies.entries.first { url.startsWith(it.key + "/") }.value
        val http = HttpClient(MockEngine { request -> respond(bodyFor(request.url.toString()), HttpStatusCode.OK) })
        clients += http
        return ExtensionRepositoryClient(
            http,
            cacheToken = { 1L },
            repositoryTrustPolicy = host.policy,
            repositorySecurityState = host.state,
            repositoryHostResolver = PluginHostResolver { listOf("93.184.216.34") },
            repositoryTransport = object : PluginHttpTransport {
                override suspend fun execute(request: PluginHttpRequest): PluginHttpResponse = error("pinned repository must use resolved transport")
                override suspend fun executeResolved(request: PluginHttpRequest, resolution: PluginHostResolution): PluginHttpResponse =
                    PluginHttpResponse(200, bodyFor(request.url).encodeToByteArray())
            },
        )
    }

    private companion object {
        const val REPO = "https://repo.example/extensions"
        const val MIRROR = "https://mirror.example/extensions"
        const val OTHER = "https://other.example/extensions"
        val ARTIFACT = "a".repeat(64)
        val OTHER_ARTIFACT = "b".repeat(64)
        const val DAY = 86_400L
    }
}

private class FailingKeyValueStore(private val delegate: KeyValueStore = InMemoryPluginKeyValueStore()) : KeyValueStore {
    var failWritesStartingWith: String? = null
    var failReadsStartingWith: String? = null

    /** Writes succeed, and from then on every read of that prefix fails (an outcome that cannot be read). */
    var failReadsAfterWriting: String? = null
    override suspend fun getString(key: String): String? {
        failReadsStartingWith?.let { require(!key.startsWith(it)) { "simulated read failure" } }
        return delegate.getString(key)
    }
    override suspend fun putString(key: String, value: String) {
        failWritesStartingWith?.let { check(!key.startsWith(it)) { "simulated write failure" } }
        delegate.putString(key, value)
        failReadsAfterWriting?.let { if (key.startsWith(it)) failReadsStartingWith = it }
    }
    override suspend fun remove(key: String) = delegate.remove(key)
}

private class FailingAdmissionStateStore(private val delegate: RepositorySecurityStateStore) : RepositorySecurityStateStore by delegate {
    var failAdmission = false
    override val isDurable: Boolean get() = delegate.isDurable
    override suspend fun admitDocument(
        normalizedBaseUrl: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        authenticatedPayloadSha256: String,
    ) {
        check(!failAdmission) { "simulated watermark failure" }
        delegate.admitDocument(normalizedBaseUrl, type, documentId, sequence, authenticatedPayloadSha256)
    }
}

/** Lets a test act exactly when a watermark is about to advance, or fail a watermark read. */
private class HookedStateStore(private val delegate: RepositorySecurityStateStore) : RepositorySecurityStateStore by delegate {
    var beforeAdmit: suspend (RepositorySignedDocumentType) -> Unit = {}
    var failReplayCheckOf: RepositorySignedDocumentType? = null
    override val isDurable: Boolean get() = delegate.isDurable
    override suspend fun requireDocumentNotReplayed(
        normalizedBaseUrl: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        authenticatedPayloadSha256: String,
    ) {
        if (type == failReplayCheckOf) throw RuntimeException("simulated watermark read failure")
        delegate.requireDocumentNotReplayed(normalizedBaseUrl, type, documentId, sequence, authenticatedPayloadSha256)
    }
    override suspend fun admitDocument(
        normalizedBaseUrl: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        authenticatedPayloadSha256: String,
    ) {
        beforeAdmit(type)
        delegate.admitDocument(normalizedBaseUrl, type, documentId, sequence, authenticatedPayloadSha256)
    }
}
