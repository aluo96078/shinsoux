package dev.shinsou.kmp.plugin.trust

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.canonicalJson
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.logging.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import dev.shinsou.kmp.plugin.model.pluginUtf8ByteCountAtMost
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.storage.PluginJson

/** Wire-level signed repository documents. Each type has an independent replay counter. */
public enum class RepositorySignedDocumentType(public val wireValue: String) {
    REPOSITORY("repository-meta"),
    INDEX("repository-index"),
    LEGACY_INDEX("repository-legacy-index"),
    SIDECAR("plugin-sidecar"),

    /** ADR-0002 §8.3: the current key hands over to a new one (double-signed). */
    PUBLISHER_KEY_ROTATION("publisher-key-rotation"),

    /** ADR-0002 §8.4: artifacts the publisher has withdrawn, plus the document's expiry. */
    REVOCATIONS("publisher-revocations"),

    /** ADR-0002 §8.4: a key revokes itself; anyone holding it may do so. */
    KEY_REVOKED("publisher-key-revoked"),
}

/** A trust root configured by the application, never learned from the downloaded repository. */
public data class RepositoryTrustRoot(
    val publicKeyBase64Url: String,
    val fingerprint: String,
)

public sealed interface RepositoryTrustDecision {
    /**
     * Require an Ed25519 envelope whose key exactly matches this locally configured root.
     * [stateScope] keys the replay and downgrade watermarks: a publisher's mirrors share one scope
     * (ADR-0002 §8.5), so one mirror cannot replay what another has already superseded. Null keeps
     * the per-URL watermarks of URL-pinned repositories.
     */
    public data class RequirePinnedSignature(
        val root: RepositoryTrustRoot,
        val stateScope: String? = null,
    ) : RepositoryTrustDecision

    /**
     * Explicit escape hatch for local development and migration only. This provides transport and
     * digest integrity, not author authenticity, and must not be described as a signed repository.
     */
    public data object UnsignedDeveloperCompatibility : RepositoryTrustDecision
}

/** Selects trust without consulting attacker-controlled repository metadata. */
public fun interface RepositoryTrustPolicy {
    public suspend fun decisionFor(normalizedBaseUrl: String): RepositoryTrustDecision
}

/**
 * Implemented by a [RepositoryTrustPolicy] whose decisions can change at run time from signed
 * documents (a publisher key rotation or revocation). [ExtensionRepositoryClient] re-reads the
 * decision and commits an index (the shared watermark and the install capability) inside
 * [withTrustCommitLock], and every write that changes a decision takes the same lock: so an index
 * verified under a key is either committed while that key is still current, or refused — never
 * committed after the key was rotated away between the check and the commit.
 *
 * Lock order: the client's own index-commit lock, then this lock, then the trust stores' internal
 * locks. [block] may read decisions (which take the stores' locks) but must not call back into
 * anything that takes this lock. An install also commits under this lock
 * ([PluginExecutionTierGate.withInstallableCommit]) while holding the plugin manager's package lock,
 * so nothing may take that package lock (a re-evaluation of installed packages) while holding this one.
 */
internal interface RepositoryTrustCommitGuard {
    suspend fun <T> withTrustCommitLock(block: suspend () -> T): T

    /**
     * Called inside [withTrustCommitLock], after the decision was re-read, before a document of
     * [normalizedBaseUrl] is committed, and before an artifact of it is checked or recorded against
     * its downgrade watermark (with or without that lock held: it must not take it): throws [TrustStateUnavailableException] while a trust change
     * that may replace the decision's key is known but not yet applied (a journaled key rotation),
     * so nothing the old key signed is adopted meanwhile. A decision that cannot change has none.
     */
    suspend fun requireNoPendingTrustChange(normalizedBaseUrl: String) {}
}

/** Exact-URL trust roots. An unlisted URL fails closed. */
internal class PinnedRepositoryTrustPolicy(
    roots: Map<String, RepositoryTrustRoot>,
) : RepositoryTrustPolicy {
    private val roots: Map<String, RepositoryTrustRoot> = roots.toMap()

    override suspend fun decisionFor(normalizedBaseUrl: String): RepositoryTrustDecision =
        roots[normalizedBaseUrl]?.let(RepositoryTrustDecision::RequirePinnedSignature)
            ?: throw RepositoryTrustException.UntrustedRepository(normalizedBaseUrl)
}

public object RepositoryTrustPolicies {
    /** Secure default: no executable repository is trusted until a key has been pinned. */
    public val REQUIRE_CONFIGURED_PIN: RepositoryTrustPolicy = PinnedRepositoryTrustPolicy(emptyMap())

    /**
     * Compatibility policy for existing unsigned fixtures and explicitly selected developer
     * repositories. Production composition must instead supply [PinnedRepositoryTrustPolicy].
     */
    public val UNSIGNED_DEVELOPER_COMPATIBILITY: RepositoryTrustPolicy = RepositoryTrustPolicy {
        RepositoryTrustDecision.UnsignedDeveloperCompatibility
    }
}

/** Durable configuration boundary for an out-of-band or user-confirmed author key. */
internal interface RepositoryTrustRootStore {
    public suspend fun get(normalizedBaseUrl: String): RepositoryTrustRoot?
    /** First pin is immutable; a different key requires [replaceAfterExplicitApproval]. */
    public suspend fun put(normalizedBaseUrl: String, root: RepositoryTrustRoot)
    public suspend fun replaceAfterExplicitApproval(normalizedBaseUrl: String, root: RepositoryTrustRoot)
    public suspend fun remove(normalizedBaseUrl: String)
}

internal class KeyValueRepositoryTrustRootStore(
    private val keyValueStore: KeyValueStore,
    private val json: kotlinx.serialization.json.Json = PluginJson,
) : RepositoryTrustRootStore {
    private val mutex = Mutex()

    override suspend fun get(normalizedBaseUrl: String): RepositoryTrustRoot? = mutex.withLock {
        read(normalizedBaseUrl)?.also { RepositoryTrustRootValidation.requireValid(it) }
    }

    override suspend fun put(normalizedBaseUrl: String, root: RepositoryTrustRoot): Unit = mutex.withLock {
        RepositoryTrustRootValidation.requireValid(root)
        val current = read(normalizedBaseUrl)
        if (current != null && current != root) throw RepositoryTrustException.KeySubstitution()
        persist(normalizedBaseUrl, root)
    }

    override suspend fun replaceAfterExplicitApproval(
        normalizedBaseUrl: String,
        root: RepositoryTrustRoot,
    ): Unit = mutex.withLock {
        RepositoryTrustRootValidation.requireValid(root)
        persist(normalizedBaseUrl, root)
    }

    private suspend fun persist(normalizedBaseUrl: String, root: RepositoryTrustRoot) {
        val encoded = json.encodeToString(PersistedTrustRoot(root.publicKeyBase64Url, root.fingerprint))
        val storageKey = key(normalizedBaseUrl)
        keyValueStore.putString(storageKey, encoded)
        check(keyValueStore.getString(storageKey) == encoded) { "Could not verify repository trust-root write" }
    }

    private suspend fun read(normalizedBaseUrl: String): RepositoryTrustRoot? =
        keyValueStore.getString(key(normalizedBaseUrl))?.let { encoded ->
            if (pluginUtf8ByteCountAtMost(encoded, MAX_REPOSITORY_TRUST_ROOT_BYTES) == null) {
                throw RepositoryTrustException.Malformed("Persisted repository trust root exceeds its size limit")
            }
            val persisted = runCatchingCancellable { json.decodeFromString<PersistedTrustRoot>(encoded) }
                .getOrElse { throw RepositoryTrustException.Malformed("Invalid persisted repository trust root", it) }
            RepositoryTrustRoot(persisted.publicKeyBase64Url, persisted.fingerprint)
        }

    override suspend fun remove(normalizedBaseUrl: String): Unit = mutex.withLock {
        val storageKey = key(normalizedBaseUrl)
        keyValueStore.remove(storageKey)
        check(keyValueStore.getString(storageKey) == null) { "Could not verify repository trust-root removal" }
    }

    private fun key(normalizedBaseUrl: String): String =
        "plugin.repository.trust-root.v1.${Sha256.hex(normalizedBaseUrl.encodeToByteArray())}"

    @Serializable
    private data class PersistedTrustRoot(val publicKeyBase64Url: String, val fingerprint: String)

    private companion object {
        const val MAX_REPOSITORY_TRUST_ROOT_BYTES: Int = 16 * 1_024
    }
}

/**
 * Production policy backed by durable pins. Unsigned migration/developer compatibility requires
 * supplying a separate, clearly named predicate; the default constructor rejects every unpinned
 * URL. A configured pin always takes precedence so a compatibility URL returns to authenticated
 * verification as soon as the host provisions its trust root.
 */
internal class ConfiguredRepositoryTrustPolicy(
    private val roots: RepositoryTrustRootStore,
    private val allowUnsignedDeveloperCompatibility: (String) -> Boolean = { false },
) : RepositoryTrustPolicy {
    override suspend fun decisionFor(normalizedBaseUrl: String): RepositoryTrustDecision =
        roots.get(normalizedBaseUrl)?.let(RepositoryTrustDecision::RequirePinnedSignature)
            ?: if (allowUnsignedDeveloperCompatibility(normalizedBaseUrl)) {
                RepositoryTrustDecision.UnsignedDeveloperCompatibility
            } else {
                throw RepositoryTrustException.UntrustedRepository(normalizedBaseUrl)
            }
}

/** Conservative predicate intended only for an explicitly enabled local development workflow. */
internal fun isLocalUnsignedDeveloperRepository(normalizedBaseUrl: String): Boolean {
    val authority = normalizedBaseUrl.substringAfter("://", "").substringBefore('/').substringBeforeLast('@')
    val host = if (authority.startsWith('[')) authority.substringAfter('[').substringBefore(']')
    else authority.substringBefore(':')
    val normalized = host.lowercase()
    if (normalized == "localhost" || normalized == "::1" || normalized.endsWith(".local")) return true
    val parts = normalized.split('.').map(String::toIntOrNull)
    if (parts.size != 4 || parts.any { it == null || it !in 0..255 }) return false
    val first = parts[0]!!
    val second = parts[1]!!
    return first == 10 || first == 127 || first == 169 && second == 254 ||
        first == 172 && second in 16..31 || first == 192 && second == 168
}

public sealed class RepositoryTrustException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause) {
    public class UntrustedRepository(baseUrl: String) :
        RepositoryTrustException("Repository has no pinned author trust root: $baseUrl")

    public class SignatureRequired(type: RepositorySignedDocumentType) :
        RepositoryTrustException("Pinned Ed25519 signature required for ${type.wireValue}")

    public class Malformed(message: String, cause: Throwable? = null) :
        RepositoryTrustException(message, cause)

    public class KeySubstitution : RepositoryTrustException("Repository signing key does not match its pinned trust root")
    public class InvalidSignature : RepositoryTrustException("Invalid repository author signature")

    /** The pinned key changed (a publisher rotation) while a document verified with the old one was in flight. */
    public class KeyRotatedDuringFetch : RepositoryTrustException(
        "The repository's signing key changed while its index was being fetched; refresh again",
    )
    public class UnauthenticatedArtifact(packageId: String) :
        RepositoryTrustException("Plugin '$packageId' was not selected from the current authenticated repository index")
    public class Replay(type: RepositorySignedDocumentType, received: Long, highest: Long) :
        RepositoryTrustException("Repository ${type.wireValue} sequence $received is below admitted sequence $highest")

    public class Equivocation(label: String, sequence: Long) :
        RepositoryTrustException("Repository $label reused sequence/version $sequence for different authenticated content")

    public class Downgrade(packageId: String, received: Int, highest: Int) :
        RepositoryTrustException("Plugin '$packageId' versionCode $received is below admitted versionCode $highest")

    public class DurableSecurityStateRequired : RepositoryTrustException(
        "Pinned repository trust requires a durable replay and downgrade security-state store",
    )
}

/**
 * Local trust state could not be consulted (a storage read failed, or what is stored no longer
 * decodes). Deliberately not an [IllegalArgumentException] like [RepositoryTrustException]: it is no
 * verdict on the document being checked, so whoever applies publisher documents treats it as
 * unresolved (fail closed) rather than as a rejected document it may ignore.
 */
internal class TrustStateUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * A read of local trust state (watermarks, publisher records, withdrawals, the block list). Whatever
 * the store throws becomes [TrustStateUnavailableException]: a store reporting a failed read as an
 * [IllegalArgumentException] must not pass for a rejected document.
 */
internal suspend fun KeyValueStore.readTrustState(key: String, label: String): String? =
    runCatchingCancellable { getString(key) }
        .getOrElse { throw TrustStateUnavailableException("$label could not be read", it) }

/**
 * Writes local trust state and reads it back. A failed write, a failed read-back or a read-back that
 * differs is [TrustStateUnavailableException]: the write may or may not have reached storage, which
 * is no verdict on any document, so whoever applies one treats it as unresolved.
 */
internal suspend fun KeyValueStore.writeTrustStateVerified(key: String, value: String, label: String) {
    runCatchingCancellable { putString(key, value) }
        .getOrElse { throw TrustStateUnavailableException("$label could not be written", it) }
    if (readTrustState(key, label) != value) throw TrustStateUnavailableException("Could not verify the $label write")
}

/** Removes local trust state and checks it is gone; failures as in [writeTrustStateVerified]. */
internal suspend fun KeyValueStore.removeTrustStateVerified(key: String, label: String) {
    runCatchingCancellable { remove(key) }
        .getOrElse { throw TrustStateUnavailableException("$label could not be removed", it) }
    if (readTrustState(key, label) != null) throw TrustStateUnavailableException("Could not verify the $label removal")
}

/**
 * The one way out of a document watermark that no longer decodes. Such an entry fails every
 * document of its type closed, forever: nothing can be compared with it. It is never replaced by
 * whatever verified document arrives next (the lost sequence is unknown, so that could roll the
 * scope back to anything an attacker kept); it is only discarded when the user explicitly removes
 * the repository ([PublisherTrustStore.forgetRepository]). Re-adding it then starts that one
 * document type from what a fresh install would see, which is the trust the user chose to give
 * again; every watermark that still decodes is kept, so nothing goes back below a known value.
 */
internal interface RepositorySecurityStateRecovery {
    /** True when an undecodable watermark was present and is now gone. */
    suspend fun discardUndecodableDocumentWatermark(
        stateScope: String,
        type: RepositorySignedDocumentType,
        documentId: String,
    ): Boolean

    /**
     * Every document watermark recorded for [stateScope] (fixed names and sidecars alike, each by
     * its document path), as far as it is known: watermarks are listed from the moment this build
     * admits or reads them.
     */
    suspend fun documentWatermarks(stateScope: String): List<RepositoryDocumentRef>

    /**
     * [discardUndecodableDocumentWatermark] for every watermark [documentWatermarks] lists; a listing
     * that no longer decodes is itself discarded. Returns how many watermarks were discarded.
     */
    suspend fun discardUndecodableDocumentWatermarks(stateScope: String): Int
}

/** One signed document's watermark within a scope: its type and its document id (path). */
@Serializable
internal data class RepositoryDocumentRef(val type: String, val documentId: String) {
    val documentType: RepositorySignedDocumentType? get() = RepositorySignedDocumentType.entries.firstOrNull { it.wireValue == type }
}

/** Durable replay and package rollback boundary. */
public interface RepositorySecurityStateStore {
    /**
     * True only when writes survive a process restart. Custom implementations default to false,
     * so pinned trust requires the host to explicitly attest its persistence semantics.
     */
    public val isDurable: Boolean get() = false

    /** Checks without advancing the signed-document watermark. */
    public suspend fun requireDocumentNotReplayed(
        normalizedBaseUrl: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        authenticatedPayloadSha256: String,
    )

    /** Atomically admits a signed document sequence and rejects replay/equivocation. */
    public suspend fun admitDocument(
        normalizedBaseUrl: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        authenticatedPayloadSha256: String,
    )

    /** Checks without advancing the package watermark. */
    public suspend fun requireArtifactNotDowngraded(
        normalizedBaseUrl: String,
        packageId: String,
        versionCode: Int,
        artifactSha256: String,
    )

    /** Advances the package watermark only after the artifact has been fully downloaded and verified. */
    public suspend fun admitArtifact(
        normalizedBaseUrl: String,
        packageId: String,
        versionCode: Int,
        artifactSha256: String,
    )

    /**
     * Secure constructor default. It is deliberately not a no-op: a pinned repository must
     * replace this sentinel with a durable implementation before any trusted network request.
     * Explicit unsigned developer compatibility may operate without consulting it.
     */
    public data object RequireDurableState : RepositorySecurityStateStore {
        override suspend fun requireDocumentNotReplayed(
            normalizedBaseUrl: String,
            type: RepositorySignedDocumentType,
            documentId: String,
            sequence: Long,
            authenticatedPayloadSha256: String,
        ): Nothing = throw RepositoryTrustException.DurableSecurityStateRequired()

        override suspend fun admitDocument(
            normalizedBaseUrl: String,
            type: RepositorySignedDocumentType,
            documentId: String,
            sequence: Long,
            authenticatedPayloadSha256: String,
        ): Nothing = throw RepositoryTrustException.DurableSecurityStateRequired()

        override suspend fun requireArtifactNotDowngraded(
            normalizedBaseUrl: String,
            packageId: String,
            versionCode: Int,
            artifactSha256: String,
        ): Nothing = throw RepositoryTrustException.DurableSecurityStateRequired()

        override suspend fun admitArtifact(
            normalizedBaseUrl: String,
            packageId: String,
            versionCode: Int,
            artifactSha256: String,
        ): Nothing = throw RepositoryTrustException.DurableSecurityStateRequired()
    }

    /**
     * Explicit no-op for unsigned local/developer repositories only. [ExtensionRepositoryClient]
     * rejects this object whenever the selected trust decision requires a pinned signature.
     */
    public data object Disabled : RepositorySecurityStateStore {
        override suspend fun requireDocumentNotReplayed(
            normalizedBaseUrl: String,
            type: RepositorySignedDocumentType,
            documentId: String,
            sequence: Long,
            authenticatedPayloadSha256: String,
        ): Unit = Unit

        override suspend fun admitDocument(
            normalizedBaseUrl: String,
            type: RepositorySignedDocumentType,
            documentId: String,
            sequence: Long,
            authenticatedPayloadSha256: String,
        ): Unit = Unit

        override suspend fun requireArtifactNotDowngraded(
            normalizedBaseUrl: String,
            packageId: String,
            versionCode: Int,
            artifactSha256: String,
        ): Unit = Unit

        override suspend fun admitArtifact(
            normalizedBaseUrl: String,
            packageId: String,
            versionCode: Int,
            artifactSha256: String,
        ): Unit = Unit
    }
}

/**
 * Enforces the composition invariant that authenticated repository state survives process
 * restarts. Custom host implementations are trusted boundaries; the two built-in non-durable
 * sentinels are never accepted for a pinned decision.
 */
internal fun RepositorySecurityStateStore.requireDurableFor(decision: RepositoryTrustDecision) {
    if (decision is RepositoryTrustDecision.RequirePinnedSignature && !isDurable) {
        throw RepositoryTrustException.DurableSecurityStateRequired()
    }
}

/** The watermark scope of [decision] for documents and artifacts fetched from [normalizedBaseUrl]. */
internal fun repositoryStateScope(decision: RepositoryTrustDecision, normalizedBaseUrl: String): String =
    (decision as? RepositoryTrustDecision.RequirePinnedSignature)?.stateScope ?: normalizedBaseUrl

/** Whether this configured store should track optional unsigned developer traffic. */
internal fun RepositorySecurityStateStore.isConfigured(): Boolean =
    this !== RepositorySecurityStateStore.RequireDurableState &&
        this !== RepositorySecurityStateStore.Disabled

/** Key-value implementation shared by Android, iOS, Desktop, and future encrypted stores. */
internal class KeyValueRepositorySecurityStateStore(
    private val keyValueStore: KeyValueStore,
    private val json: kotlinx.serialization.json.Json = PluginJson,
) : RepositorySecurityStateStore, RepositorySecurityStateRecovery {
    private val mutex = Mutex()
    override val isDurable: Boolean = true

    override suspend fun requireDocumentNotReplayed(
        normalizedBaseUrl: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        authenticatedPayloadSha256: String,
    ): Unit = mutex.withLock {
        validateDocumentWatermark(
            readListingFailure(normalizedBaseUrl, type, documentId),
            type,
            sequence,
            authenticatedPayloadSha256,
        )
    }

    /**
     * The watermark, as [read]; one that no longer decodes is first added to the scope's listing
     * (best effort: the read fails either way), so a watermark an earlier build wrote unlisted can
     * still be found by [discardUndecodableDocumentWatermarks].
     */
    private suspend fun readListingFailure(
        stateScope: String,
        type: RepositorySignedDocumentType,
        documentId: String,
    ): DocumentWatermark? {
        val stored = keyValueStore.readTrustState(documentKey(stateScope, type, documentId), STATE_LABEL)
        return runCatching { decodeStored<DocumentWatermark>(stored) }.getOrElse { error ->
            runCatchingCancellable { listDocument(stateScope, type, documentId) }
            throw error
        }
    }

    override suspend fun admitDocument(
        normalizedBaseUrl: String,
        type: RepositorySignedDocumentType,
        documentId: String,
        sequence: Long,
        authenticatedPayloadSha256: String,
    ): Unit = mutex.withLock {
        require(sequence >= 0) { "Repository sequence must be non-negative" }
        require(documentId.isNotBlank() && documentId.length <= 512) { "Invalid repository document id" }
        val key = documentKey(normalizedBaseUrl, type, documentId)
        val current = readListingFailure(normalizedBaseUrl, type, documentId)
        validateDocumentWatermark(current, type, sequence, authenticatedPayloadSha256)
        if (current?.sequence == sequence) return@withLock
        // Listed before it is written: every watermark this build writes can be enumerated.
        listDocument(normalizedBaseUrl, type, documentId)
        writeVerified(key, DocumentWatermark(sequence, authenticatedPayloadSha256))
    }

    /**
     * Adds the document to its scope's listing (see [documentWatermarks]); a full listing — by count,
     * or by the size [decodeListing] accepts back — stays as it is: a listing written past that size
     * could never be read again, and every document of the scope would be refused from then on.
     */
    private suspend fun listDocument(stateScope: String, type: RepositorySignedDocumentType, documentId: String) {
        val ref = RepositoryDocumentRef(type.wireValue, documentId)
        val listing = readListing(stateScope)
        if (ref in listing) return
        val encoded = if (listing.size < MAX_LISTED_DOCUMENTS) json.encodeToString(listing + ref) else null
        if (encoded == null || pluginUtf8ByteCountAtMost(encoded, MAX_LISTING_BYTES) == null) {
            Log.warn("Plugin") { "The repository watermark listing is full; a further watermark stays unlisted" }
            return
        }
        keyValueStore.writeTrustStateVerified(listingKey(stateScope), encoded, STATE_LABEL)
    }

    /** The scope's listing; one that cannot be read or decoded is [TrustStateUnavailableException]. */
    private suspend fun readListing(stateScope: String): List<RepositoryDocumentRef> =
        decodeListing(keyValueStore.readTrustState(listingKey(stateScope), STATE_LABEL))

    private fun decodeListing(encoded: String?): List<RepositoryDocumentRef> = encoded?.let {
        if (pluginUtf8ByteCountAtMost(it, MAX_LISTING_BYTES) == null) {
            throw TrustStateUnavailableException("Persisted repository watermark listing exceeds its size limit")
        }
        runCatching { json.decodeFromString<List<RepositoryDocumentRef>>(it) }
            .getOrElse { error -> throw TrustStateUnavailableException("Invalid persisted repository watermark listing", error) }
    }.orEmpty()

    private fun validateDocumentWatermark(
        current: DocumentWatermark?,
        type: RepositorySignedDocumentType,
        sequence: Long,
        authenticatedPayloadSha256: String,
    ) {
        require(sequence >= 0) { "Repository sequence must be non-negative" }
        require(SHA256_HEX.matches(authenticatedPayloadSha256)) { "Invalid payload SHA-256" }
        if (current == null) return
        if (sequence < current.sequence) throw RepositoryTrustException.Replay(type, sequence, current.sequence)
        if (sequence == current.sequence && authenticatedPayloadSha256 != current.payloadSha256) {
            throw RepositoryTrustException.Equivocation(type.wireValue, sequence)
        }
    }

    override suspend fun requireArtifactNotDowngraded(
        normalizedBaseUrl: String,
        packageId: String,
        versionCode: Int,
        artifactSha256: String,
    ): Unit = mutex.withLock {
        requireArtifactAllowed(read(artifactKey(normalizedBaseUrl, packageId)), packageId, versionCode, artifactSha256)
    }

    override suspend fun admitArtifact(
        normalizedBaseUrl: String,
        packageId: String,
        versionCode: Int,
        artifactSha256: String,
    ): Unit = mutex.withLock {
        val key = artifactKey(normalizedBaseUrl, packageId)
        val current = read<ArtifactWatermark>(key)
        requireArtifactAllowed(current, packageId, versionCode, artifactSha256)
        if (current?.versionCode == versionCode) return@withLock
        writeVerified(key, ArtifactWatermark(versionCode, artifactSha256))
    }

    private fun requireArtifactAllowed(
        current: ArtifactWatermark?,
        packageId: String,
        versionCode: Int,
        artifactSha256: String,
    ) {
        require(versionCode >= 0) { "Plugin versionCode must be non-negative" }
        require(SHA256_HEX.matches(artifactSha256)) { "Invalid artifact SHA-256" }
        if (current == null) return
        if (versionCode < current.versionCode) {
            throw RepositoryTrustException.Downgrade(packageId, versionCode, current.versionCode)
        }
        if (versionCode == current.versionCode && artifactSha256 != current.artifactSha256) {
            throw RepositoryTrustException.Equivocation(packageId, versionCode.toLong())
        }
    }

    /**
     * A stored watermark. Every failure — the read, the size bound, the decode — is
     * [TrustStateUnavailableException]: a watermark that cannot be consulted is no verdict on the
     * document being checked, so it must neither pass for a rejection nor for "nothing stored".
     */
    private suspend inline fun <reified T> read(key: String): T? = decodeStored<T>(keyValueStore.readTrustState(key, STATE_LABEL))

    private inline fun <reified T> decodeStored(encoded: String?): T? = encoded?.let {
        if (pluginUtf8ByteCountAtMost(it, MAX_REPOSITORY_SECURITY_STATE_BYTES) == null) {
            throw TrustStateUnavailableException("Persisted repository security state exceeds its size limit")
        }
        // Pure decoding: nothing here suspends, so no cancellation can be swallowed.
        runCatching { json.decodeFromString<T>(it) }
            .getOrElse { error -> throw TrustStateUnavailableException("Invalid persisted repository security state", error) }
    }

    private suspend inline fun <reified T> writeVerified(key: String, value: T) {
        keyValueStore.writeTrustStateVerified(key, json.encodeToString(value), STATE_LABEL)
    }

    /**
     * Recovery from a watermark that no longer decodes (see [RepositorySecurityStateRecovery]). Only
     * an entry that is present and unreadable as a watermark is removed; a readable one is kept
     * whatever it says, and a store that cannot be read at all removes nothing.
     */
    override suspend fun discardUndecodableDocumentWatermark(
        stateScope: String,
        type: RepositorySignedDocumentType,
        documentId: String,
    ): Boolean = mutex.withLock {
        val key = documentKey(stateScope, type, documentId)
        val stored = keyValueStore.readTrustState(key, STATE_LABEL) ?: return@withLock false
        val decodable = runCatching { decodeStored<DocumentWatermark>(stored) }.isSuccess
        if (decodable) return@withLock false
        keyValueStore.removeTrustStateVerified(key, STATE_LABEL)
        true
    }

    override suspend fun documentWatermarks(stateScope: String): List<RepositoryDocumentRef> = mutex.withLock { readListing(stateScope) }

    override suspend fun discardUndecodableDocumentWatermarks(stateScope: String): Int {
        val listing = mutex.withLock {
            // A listing that cannot be read at all removes nothing (the read failure propagates).
            val encoded = keyValueStore.readTrustState(listingKey(stateScope), STATE_LABEL)
            runCatching { decodeListing(encoded) }.getOrElse {
                // Only an index of watermarks: one that no longer decodes would fail every later
                // admission in the scope, and discarding it rolls no watermark back.
                keyValueStore.removeTrustStateVerified(listingKey(stateScope), STATE_LABEL)
                emptyList()
            }
        }
        return listing.count { ref ->
            val type = ref.documentType ?: return@count false
            discardUndecodableDocumentWatermark(stateScope, type, ref.documentId)
        }
    }

    private fun documentKey(baseUrl: String, type: RepositorySignedDocumentType, documentId: String): String =
        "$STATE_PREFIX.document.${stableKey(baseUrl)}.${type.wireValue}.${stableKey(documentId)}"

    private fun listingKey(stateScope: String): String = "$STATE_PREFIX.documents.${stableKey(stateScope)}"

    private fun artifactKey(baseUrl: String, packageId: String): String =
        "$STATE_PREFIX.artifact.${stableKey(baseUrl)}.${stableKey(packageId)}"

    private fun stableKey(value: String): String = Sha256.hex(value.encodeToByteArray())

    @Serializable
    private data class DocumentWatermark(val sequence: Long, val payloadSha256: String)

    @Serializable
    private data class ArtifactWatermark(val versionCode: Int, val artifactSha256: String)

    private companion object {
        const val STATE_PREFIX = "plugin.repository.security.v1"
        const val STATE_LABEL = "Repository security state"
        const val MAX_REPOSITORY_SECURITY_STATE_BYTES: Int = 4 * 1_024
        const val MAX_LISTING_BYTES: Int = 1_024 * 1_024
        const val MAX_LISTED_DOCUMENTS: Int = 4_096
        val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    }
}

/** Verifies signed JSON envelopes before any payload is decoded as repository metadata. */
internal class RepositorySignedDocumentVerifier(
    private val policy: RepositoryTrustPolicy,
    private val stateStore: RepositorySecurityStateStore,
) {
    suspend fun verifiedPayload(
        normalizedBaseUrl: String,
        expectedType: RepositorySignedDocumentType,
        expectedDocumentId: String,
        downloadedRoot: JsonElement,
        decision: RepositoryTrustDecision? = null,
    ): VerifiedRepositoryPayload {
        val selectedDecision = decision ?: policy.decisionFor(normalizedBaseUrl)
        stateStore.requireDurableFor(selectedDecision)
        val envelope = downloadedRoot as? JsonObject
        val isEnvelope = envelope?.get("format")?.jsonPrimitive?.contentOrNull == ENVELOPE_FORMAT
        if (!isEnvelope) {
            if (selectedDecision is RepositoryTrustDecision.UnsignedDeveloperCompatibility) {
                return VerifiedRepositoryPayload(downloadedRoot, null)
            }
            throw RepositoryTrustException.SignatureRequired(expectedType)
        }
        if (selectedDecision !is RepositoryTrustDecision.RequirePinnedSignature) {
            // A signed envelope is still verified in compatibility mode only when a root was
            // selected. Silently trusting its self-asserted key would be weaker than unsigned mode.
            throw RepositoryTrustException.UntrustedRepository(normalizedBaseUrl)
        }
        return verifyEnvelope(
            normalizedBaseUrl,
            expectedType,
            expectedDocumentId,
            requireNotNull(envelope),
            selectedDecision.root,
            selectedDecision.stateScope ?: normalizedBaseUrl,
        )
    }

    /**
     * Verifies [envelope] against exactly [pinned] (which may be a publisher's retired key, for a
     * key revocation) and checks its replay watermark in [stateScope] without advancing it.
     */
    suspend fun verifyEnvelope(
        normalizedBaseUrl: String,
        expectedType: RepositorySignedDocumentType,
        expectedDocumentId: String,
        envelope: JsonObject,
        pinned: RepositoryTrustRoot,
        stateScope: String,
    ): VerifiedRepositoryPayload {
        try {
            SodiumPrimitives.initialize()
            require(envelope.keys == ENVELOPE_FIELDS) { "Unknown or missing signed-envelope field" }
            require(envelope.requiredString("format") == ENVELOPE_FORMAT)
            require(envelope.requiredString("algorithm") == "Ed25519")
            require(envelope.requiredString("payloadType") == expectedType.wireValue)
            val sequence = envelope["sequence"]?.jsonPrimitive?.longOrNull
                ?: error("Missing signed-envelope sequence")
            require(sequence >= 0) { "Repository sequence must be non-negative" }
            val wirePublicKey = canonicalBase64Url(envelope.requiredString("publicKey"), PUBLIC_KEY_BYTES)
            val wireSignature = canonicalBase64Url(envelope.requiredString("signature"), SIGNATURE_BYTES)
            val wireFingerprint = envelope.requiredString("keyFingerprint")
            val pinnedPublicKey = canonicalBase64Url(pinned.publicKeyBase64Url, PUBLIC_KEY_BYTES)

            val calculatedFingerprint = fingerprint(pinnedPublicKey)
            if (pinned.fingerprint != calculatedFingerprint || wireFingerprint != calculatedFingerprint ||
                !SodiumPrimitives.constantTimeEquals(wirePublicKey, pinnedPublicKey)
            ) {
                throw RepositoryTrustException.KeySubstitution()
            }
            val payload = envelope.getValue("payload")
            if (expectedType == RepositorySignedDocumentType.REPOSITORY) {
                val advertised = (payload as? JsonObject)
                    ?.get("meta")
                    ?.let { it as? JsonObject }
                    ?.get("signingKeyFingerprint")
                    ?.jsonPrimitive
                    ?.contentOrNull
                require(advertised == wireFingerprint) {
                    "Repository metadata signing fingerprint does not match the authenticated key"
                }
            }
            val message = signingMessage(
                normalizedBaseUrl,
                expectedType,
                expectedDocumentId,
                sequence,
                wireFingerprint,
                payload,
            )
            if (!SodiumPrimitives.verifyEd25519(message, wireSignature, pinnedPublicKey)) {
                throw RepositoryTrustException.InvalidSignature()
            }
            val payloadSha = Sha256.hex(canonicalJson(payload).encodeToByteArray())
            val admission = RepositoryDocumentAdmission(
                stateScope,
                expectedType,
                expectedDocumentId,
                sequence,
                payloadSha,
                wireFingerprint,
            )
            requireNotReplayed(admission)
            return VerifiedRepositoryPayload(payload, admission)
        } catch (error: TrustStateUnavailableException) {
            throw error
        } catch (error: RepositoryTrustException) {
            throw error
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Throwable) {
            throw RepositoryTrustException.Malformed("Malformed signed repository envelope", error)
        }
    }

    /**
     * The watermark check, kept apart from the document checks: only a replay or an equivocation is
     * a verdict on the document. Anything else the state store throws (a read that failed, state that
     * no longer decodes) says nothing about the document, so it must not reach callers as a rejection
     * ([RepositoryTrustException] is an [IllegalArgumentException]): a publisher document "rejected"
     * that way would be skipped as if it were invalid, and a valid rotation with it.
     */
    private suspend fun requireNotReplayed(admission: RepositoryDocumentAdmission) {
        runCatchingCancellable {
            stateStore.requireDocumentNotReplayed(
                admission.normalizedBaseUrl,
                admission.type,
                admission.documentId,
                admission.sequence,
                admission.payloadSha256,
            )
        }.onFailure { error -> throw classifyStateFailure(error, "The replay watermark could not be read") }
    }

    /**
     * Advances the watermark. As in [requireNotReplayed], only a replay or an equivocation is a verdict
     * on the document; a store failure (which may or may not have reached storage) is
     * [TrustStateUnavailableException], so it never reads as a rejected document, nor as a document
     * error that would let an index fetch fall back to the unsigned legacy index.
     */
    suspend fun commit(admission: RepositoryDocumentAdmission?) {
        if (admission == null) return
        runCatchingCancellable {
            stateStore.admitDocument(
                admission.normalizedBaseUrl,
                admission.type,
                admission.documentId,
                admission.sequence,
                admission.payloadSha256,
            )
        }.onFailure { error -> throw classifyStateFailure(error, "The replay watermark could not be advanced") }
    }

    /** A verdict (or an already classified state failure) passes unchanged; anything else is a state failure. */
    private fun classifyStateFailure(error: Throwable, message: String): Throwable {
        val classified = error is RepositoryTrustException.Replay || error is RepositoryTrustException.Equivocation ||
            error is RepositoryTrustException.DurableSecurityStateRequired || error is TrustStateUnavailableException
        return if (classified) error else TrustStateUnavailableException(message, error)
    }

    private fun canonicalBase64Url(value: String, expectedBytes: Int): ByteArray =
        RepositoryTrustRootValidation.canonicalBase64Url(value, expectedBytes)

    private fun fingerprint(publicKey: ByteArray): String = RepositoryTrustRootValidation.fingerprint(publicKey)

    private fun JsonObject.requiredString(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: error("Missing '$key'")

    companion object {
        const val ENVELOPE_FORMAT: String = "shinsou-signed-envelope-v1"
        val SIGNATURE_DOMAIN: ByteArray = "dev.shinsou.repository.signature.v1\u0000".encodeToByteArray()
        private const val PUBLIC_KEY_BYTES = 32
        private const val SIGNATURE_BYTES = 64
        private val ENVELOPE_FIELDS = setOf(
            "format",
            "algorithm",
            "keyFingerprint",
            "publicKey",
            "payloadType",
            "sequence",
            "payload",
            "signature",
        )

        /** Canonical bytes to sign in the repository publication pipeline. */
        public suspend fun signingMessage(
            normalizedBaseUrl: String,
            type: RepositorySignedDocumentType,
            documentId: String,
            sequence: Long,
            keyFingerprint: String,
            payload: JsonElement,
        ): ByteArray {
            require(sequence >= 0) { "Repository sequence must be non-negative" }
            require(documentId.isNotBlank() && documentId.length <= 512) { "Invalid repository document id" }
            val statement = JsonObject(
                linkedMapOf(
                    "algorithm" to JsonPrimitive("Ed25519"),
                    "documentId" to JsonPrimitive(documentId),
                    "format" to JsonPrimitive(ENVELOPE_FORMAT),
                    "keyFingerprint" to JsonPrimitive(keyFingerprint),
                    "payload" to payload,
                    "payloadType" to JsonPrimitive(type.wireValue),
                    "repository" to JsonPrimitive(normalizedBaseUrl),
                    "sequence" to JsonPrimitive(sequence),
                ),
            )
            return SIGNATURE_DOMAIN + canonicalJson(statement).encodeToByteArray()
        }
    }
}

internal data class VerifiedRepositoryPayload(
    val payload: JsonElement,
    val admission: RepositoryDocumentAdmission?,
)

internal data class RepositoryDocumentAdmission(
    /** The watermark scope: the base URL, or a publisher's scope for publisher-trusted repositories. */
    val normalizedBaseUrl: String,
    val type: RepositorySignedDocumentType,
    val documentId: String,
    val sequence: Long,
    val payloadSha256: String,
    /** Fingerprint of the exact pinned key which verified this document. */
    val keyFingerprint: String,
)

internal object RepositoryTrustRootValidation {
    suspend fun requireValid(root: RepositoryTrustRoot) {
        SodiumPrimitives.initialize()
        val publicKey = canonicalBase64Url(root.publicKeyBase64Url, 32)
        require(root.fingerprint == fingerprint(publicKey)) { "Repository trust-root fingerprint does not match its key" }
    }

    fun canonicalBase64Url(value: String, expectedBytes: Int): ByteArray {
        require(value.length <= 128) { "Encoded signing material is too large" }
        val decoded = TrustBase64.decode(value)
        require(decoded.size == expectedBytes) { "Invalid signing material size" }
        require(TrustBase64.encode(decoded) == value) { "Non-canonical base64url signing material" }
        return decoded
    }

    fun fingerprint(publicKey: ByteArray): String =
        "sha256:${SodiumPrimitives.base64UrlEncode(SodiumPrimitives.sha256(publicKey))}"
}

/**
 * Unpadded base64url for keys, signatures and fingerprints. Pure Kotlin, so parsing a key or an
 * add-repository link works before libsodium is loaded (a device that never used sync).
 */
internal object TrustBase64 {
    private val codec = kotlin.io.encoding.Base64.UrlSafe.withPadding(kotlin.io.encoding.Base64.PaddingOption.ABSENT)

    fun decode(value: String): ByteArray = codec.decode(value)

    fun encode(bytes: ByteArray): String = codec.encode(bytes)
}
