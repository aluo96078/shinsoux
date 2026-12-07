package dev.shinsou.kmp.plugin.trust

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.canonicalJson
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.logging.Log
import io.ktor.http.Url
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import dev.shinsou.kmp.plugin.manager.PluginManager
import dev.shinsou.kmp.plugin.model.PluginManifest
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.model.pluginUtf8ByteCountAtMost
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryClient
import dev.shinsou.kmp.plugin.repository.ExtensionRepositoryException
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntime
import dev.shinsou.kmp.plugin.runtime.ScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.runtime.ScriptRuntimeUnavailableException
import dev.shinsou.kmp.plugin.storage.PluginJson

/*
 * ADR-0002 S5: trust in third-party code is trust in a publisher's signing key (§8.2–§8.4), not in
 * a repository URL. Everything here is device-local state in the plugin key-value store, which is
 * never part of a portable backup or sync payload, and nothing is learned from what a repository
 * says about itself: the key, its fingerprint and every document are verified locally.
 */

/** D3: how a publisher's first key may be trusted. Set globally; a publisher may be made stricter. */
internal enum class PublisherTrustMode {
    /** (a) Trust on first use; a fingerprint, when one is supplied, must match. */
    TOFU_WITH_OPTIONAL_MATCH,

    /** (b) Never trust a publisher without matching its full fingerprint. */
    REQUIRE_FINGERPRINT_MATCH,
}

/** How the publisher's key came to be trusted (the `verification` field of §8.2). */
internal enum class PublisherVerification { TOFU, FINGERPRINT_MATCHED }

internal enum class PublisherTrustStatus {
    TRUSTED,

    /** TOFU-trusted while mode (b) applies: installed packages keep running, nothing new installs. */
    PENDING_FINGERPRINT_MATCH,

    /** The publisher's current key revoked itself: every package of it is inert. */
    KEY_REVOKED,

    /** The user replaced the key after it was lost: the old publisher's packages need re-authorization. */
    KEY_REPLACED,
}

/**
 * One publisher. [publisherId] is the fingerprint of its first key and survives rotation (§10.3);
 * a key replaced after loss starts a new publisher.
 */
@Serializable
internal data class PublisherTrustRecord(
    val publisherId: String,
    val currentPublicKey: String,
    val currentFingerprint: String,
    val retiredFingerprints: List<String> = emptyList(),
    val retiredPublicKeys: List<String> = emptyList(),
    val revokedFingerprints: List<String> = emptyList(),
    val verification: PublisherVerification,
    /** The publisher was put under mode (b) although the global mode may be (a). */
    val requireFingerprintMatch: Boolean = false,
    val keyRevoked: Boolean = false,
    val replacedBy: String? = null,
    /** Highest rotation `effectiveSequence` applied; -1 before any rotation. */
    val rotationSequence: Long = -1,
) {
    val currentKey: RepositoryTrustRoot get() = RepositoryTrustRoot(currentPublicKey, currentFingerprint)

    /** Watermark scope shared by every mirror of this publisher. */
    val stateScope: String get() = "publisher:$publisherId"

    /**
     * The current key revoked itself. [revokedFingerprints] counts as well as [keyRevoked]: a key that
     * revoked itself while retired must never verify anything again, even if a record ever names it
     * as current (an older build's rotation back to it, or a record restored by hand).
     */
    val currentKeyRevoked: Boolean get() = keyRevoked || currentFingerprint in revokedFingerprints

    public fun status(globalMode: PublisherTrustMode): PublisherTrustStatus = when {
        replacedBy != null -> PublisherTrustStatus.KEY_REPLACED
        currentKeyRevoked -> PublisherTrustStatus.KEY_REVOKED
        verification == PublisherVerification.TOFU &&
            (globalMode == PublisherTrustMode.REQUIRE_FINGERPRINT_MATCH || requireFingerprintMatch) ->
            PublisherTrustStatus.PENDING_FINGERPRINT_MATCH
        else -> PublisherTrustStatus.TRUSTED
    }
}

/** A verified rotation whose application has not completed yet (see [PublisherTrustStore.applyRotation]). */
@Serializable
internal data class PendingPublisherRotation(
    val publisherId: String,
    val oldFingerprint: String,
    val newPublicKey: String,
    val newFingerprint: String,
    val effectiveSequence: Long,
    /** The rotation envelope's sequence and payload digest: only that exact document is its retry. */
    val documentSequence: Long,
    val payloadSha256: String,
)

internal sealed class PublisherTrustException(message: String) : IllegalArgumentException(message) {
    class FingerprintRequired : PublisherTrustException("This publisher can only be trusted by matching its full fingerprint")
    class FingerprintMismatch : PublisherTrustException("The publisher's key does not match the given fingerprint")
    class KeyRevoked(publisherId: String) : PublisherTrustException("Publisher $publisherId revoked its key")
    class KeyReplaced(publisherId: String) : PublisherTrustException("Publisher $publisherId was replaced by a new key")
    class Blocked(entry: PluginBlockEntry) : PublisherTrustException("Blocked on this device: $entry")
    class NotTrusted(subject: String) : PublisherTrustException("No trusted publisher for $subject")
    class NotInstallable(reason: String) : PublisherTrustException("Not installable: $reason")
    class InvalidDocument(reason: String) : PublisherTrustException("Invalid publisher document: $reason")
}

/** §8.2 fingerprints: SHA-256 of the raw Ed25519 public key. */
public object PublisherFingerprint {
    /** The full value, as envelopes carry it: `sha256:` + unpadded base64url of the 32-byte digest. */
    public fun of(publicKey: ByteArray): String =
        "sha256:${SodiumPrimitives.base64UrlEncode(SodiumPrimitives.sha256(publicKey))}"

    /** What the UI shows: the first 128 bits in hex, four characters a group. Never used to compare. */
    public fun display(fingerprint: String): String {
        val digest = digestOf(fingerprint) ?: return fingerprint
        return digest.copyOf(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            .uppercase().chunked(4).joinToString(" ")
    }

    /**
     * A user- or link-supplied full fingerprint in canonical form, or null. Accepts the `sha256:`
     * base64url form or all 64 hex digits (spaces, colons and dashes ignored, any case); the 128-bit
     * display form is deliberately not enough.
     */
    public fun parse(input: String): String? {
        val text = input.trim()
        if (text.startsWith("sha256:")) return text.takeIf { digestOf(it) != null }
        val hex = text.filterNot { it == ' ' || it == ':' || it == '-' }.lowercase()
        if (hex.length != 64 || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        val bytes = ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return "sha256:${TrustBase64.encode(bytes)}"
    }

    private fun digestOf(fingerprint: String): ByteArray? {
        if (!fingerprint.startsWith("sha256:") || fingerprint.length > 64) return null
        val encoded = fingerprint.removePrefix("sha256:")
        val bytes = runCatching { TrustBase64.decode(encoded) }.getOrNull() ?: return null
        return bytes.takeIf { it.size == 32 && TrustBase64.encode(it) == encoded }
    }
}

/** `shinsou://add-repository?url=…&fp=…` (§8.1): the repository to add and, optionally, the fingerprint to match. */
public data class AddRepositoryLink(val repositoryUrl: String, val fingerprint: String?) {
    public companion object {
        /** Null for anything that is not a well-formed add-repository link with an HTTPS URL. */
        public fun parse(link: String): AddRepositoryLink? {
            val url = runCatching { Url(link) }.getOrNull() ?: return null
            if (url.protocol.name != "shinsou" || url.host != "add-repository") return null
            val repository = url.parameters.getAll("url")?.singleOrNull() ?: return null
            if (!repository.startsWith("https://")) return null
            val fingerprints = url.parameters.getAll("fp")
            if (fingerprints != null && fingerprints.size != 1) return null
            val fingerprint = fingerprints?.single()?.let { PublisherFingerprint.parse(it) ?: return null }
            return AddRepositoryLink(repository, fingerprint)
        }
    }
}

/**
 * Durable publisher trust (§8.2, §8.3, §8.4). A URL maps to one publisher; one publisher may serve
 * many URLs (mirrors) without trusting it again; a URL presenting another key is a key
 * substitution, which only [replaceAfterExplicitApproval] resolves.
 */
internal class PublisherTrustStore(
    private val keyValueStore: KeyValueStore,
    private val securityState: RepositorySecurityStateStore,
    private val json: kotlinx.serialization.json.Json = PluginJson,
) : RepositoryTrustCommitGuard {
    private val mutex = Mutex()

    /**
     * Held, outside [mutex], by every write that changes what [PublisherRepositoryTrustPolicy] decides
     * for a URL (its key or its watermark scope) or what [ExecutionTierResolver.requireInstallable]
     * decides (the mode, a publisher's strictness; and, taken by [PublisherRevocationStore] and
     * [LocalPluginBlocklist], withdrawals and blocks), and by [withTrustCommitLock]. Never taken while
     * [mutex] (or any other trust store's lock) is held, so the order is always this lock first.
     * Nothing that holds it calls back into the plugin manager: a re-evaluation (`loadInstalled`, which
     * takes the manager's package lock) always runs after it is released, since an install holds the
     * package lock while it waits for this one ([PluginExecutionTierGate.withInstallableCommit]).
     */
    private val trustCommitLock = Mutex()

    /** Runtime re-evaluations of this trust state that could not read it (see [TrustReevaluationLedger]). */
    val reevaluations: TrustReevaluationLedger = TrustReevaluationLedger()

    private val verifier = RepositorySignedDocumentVerifier(
        policy = { throw IllegalStateException("publisher documents name their key explicitly") },
        stateStore = securityState,
    )

    /**
     * Runs [block] while no rotation, key revocation, replacement or URL (re)mapping can be applied:
     * the decision [block] reads stays the decision until it returns (see [RepositoryTrustCommitGuard]).
     */
    override suspend fun <T> withTrustCommitLock(block: suspend () -> T): T = trustCommitLock.withLock { block() }

    /** A write that changes a URL's trust decision: excluded from any index commit in progress. */
    private suspend fun <T> decisionWrite(block: suspend () -> T): T =
        trustCommitLock.withLock { mutex.withLock { block() } }

    public suspend fun globalMode(): PublisherTrustMode = mutex.withLock { readMode() }

    /**
     * Switching to (b) leaves TOFU publishers [PublisherTrustStatus.PENDING_FINGERPRINT_MATCH] until
     * matched. A decision write: an install committing under the previous mode finishes first.
     */
    public suspend fun setGlobalMode(mode: PublisherTrustMode): Unit = decisionWrite {
        writeVerified(MODE_KEY, mode.name)
    }

    public suspend fun publisher(publisherId: String): PublisherTrustRecord? = mutex.withLock { readRecord(publisherId) }

    public suspend fun publisherForRepository(normalizedBaseUrl: String): PublisherTrustRecord? = mutex.withLock {
        readString(urlKey(normalizedBaseUrl))?.let { readRecord(it) }
    }

    /** Which of the normalized repository URLs [keys] are pinned to a publisher, all read under one lock: one snapshot of the pins. */
    public suspend fun pinnedRepositories(keys: Collection<String>): Set<String> = mutex.withLock {
        keys.filterTo(HashSet()) { key -> readString(urlKey(key))?.let { readRecord(it) } != null }
    }

    public suspend fun publishers(): List<PublisherTrustRecord> = mutex.withLock { readIndex().mapNotNull { readRecord(it) } }

    /**
     * The user removed this repository: drop only its URL -> publisher mapping, so adding the URL
     * again asks for trust afresh (for example after the publisher moved it to a dedicated key).
     * The publisher record, its key, its other URLs (mirrors) and every replay/downgrade watermark
     * that still decodes are kept, so installed packages stay authorized and nothing can be rolled
     * back below a known value.
     *
     * The one exception is a watermark of this URL's scopes that no longer decodes: it would fail
     * every later document of its type closed forever, and nothing else may ever replace it (see
     * [RepositorySecurityStateRecovery]). The explicit removal is the user's decision to start over,
     * so it is discarded here, before the mapping goes.
     */
    public suspend fun forgetRepository(normalizedBaseUrl: String): Unit = decisionWrite {
        discardUndecodableWatermarks(normalizedBaseUrl)
        keyValueStore.removeTrustStateVerified(urlKey(normalizedBaseUrl), STATE_LABEL)
    }

    private suspend fun discardUndecodableWatermarks(normalizedBaseUrl: String) {
        val recovery = securityState as? RepositorySecurityStateRecovery ?: return
        val publisherId = readString(urlKey(normalizedBaseUrl))
        // The record only adds its keys' own revocation scopes; an unreadable one must not stop the removal.
        val record = publisherId?.let { runCatchingCancellable { readRecord(it) }.getOrNull() }
        val scopes = listOfNotNull(normalizedBaseUrl, publisherId?.let { "publisher:$it" })
        for (scope in scopes) {
            // Every listed watermark (sidecars too, by their path), then the fixed names an earlier
            // build may have written unlisted.
            recovery.discardUndecodableDocumentWatermarks(scope)
            for ((type, documentId) in RECOVERABLE_DOCUMENTS) recovery.discardUndecodableDocumentWatermark(scope, type, documentId)
        }
        if (record != null) {
            for (fingerprint in (record.retiredFingerprints + record.currentFingerprint).distinct()) {
                val keyScope = "${record.stateScope}/key/$fingerprint"
                recovery.discardUndecodableDocumentWatermarks(keyScope)
                recovery.discardUndecodableDocumentWatermark(
                    keyScope, RepositorySignedDocumentType.KEY_REVOKED, KEY_REVOKED_DOCUMENT_ID,
                )
            }
        }
    }

    /**
     * Trusts the key a repository presented, after the user confirmed it. [expectedFingerprint] comes
     * from a deep link or the user; it must match when given and is required under mode (b), globally
     * or for this repository ([requireFingerprintMatch]).
     */
    public suspend fun trustRepository(
        normalizedBaseUrl: String,
        presentedKey: RepositoryTrustRoot,
        expectedFingerprint: String? = null,
        requireFingerprintMatch: Boolean = false,
    ): PublisherTrustRecord = decisionWrite {
        requireValidKey(presentedKey)
        val matched = checkFingerprint(presentedKey, expectedFingerprint, requireFingerprintMatch || readMode() == PublisherTrustMode.REQUIRE_FINGERPRINT_MATCH)
        readString(urlKey(normalizedBaseUrl))?.let { mapped ->
            val record = readRecord(mapped) ?: throw TrustStateUnavailableException("Dangling repository mapping")
            if (record.currentFingerprint != presentedKey.fingerprint) throw RepositoryTrustException.KeySubstitution()
            requireUsable(record)
            return@decisionWrite upgrade(record, matched, requireFingerprintMatch)
        }
        val owner = ownerOfKey(presentedKey.fingerprint)?.let { readRecord(it) }
        if (owner != null) {
            // A mirror: the same publisher, reached through another URL. A retired key is stale.
            if (owner.currentFingerprint != presentedKey.fingerprint) throw RepositoryTrustException.KeySubstitution()
            requireUsable(owner)
            writeVerified(urlKey(normalizedBaseUrl), owner.publisherId)
            return@decisionWrite upgrade(owner, matched, requireFingerprintMatch)
        }
        val record = PublisherTrustRecord(
            publisherId = presentedKey.fingerprint,
            currentPublicKey = presentedKey.publicKeyBase64Url,
            currentFingerprint = presentedKey.fingerprint,
            verification = if (matched) PublisherVerification.FINGERPRINT_MATCHED else PublisherVerification.TOFU,
            requireFingerprintMatch = requireFingerprintMatch,
        )
        writeRecord(record)
        writeVerified(keyKey(presentedKey.fingerprint), record.publisherId)
        writeVerified(urlKey(normalizedBaseUrl), record.publisherId)
        record
    }

    /** Matches a TOFU publisher's full fingerprint later (for example after switching to mode (b)). */
    public suspend fun confirmFingerprint(publisherId: String, fingerprint: String): PublisherTrustRecord = mutex.withLock {
        val record = readRecord(publisherId) ?: throw PublisherTrustException.NotTrusted(publisherId)
        requireUsable(record)
        val expected = PublisherFingerprint.parse(fingerprint) ?: throw PublisherTrustException.FingerprintMismatch()
        if (expected != record.currentFingerprint) throw PublisherTrustException.FingerprintMismatch()
        upgrade(record, matched = true, requireFingerprintMatch = record.requireFingerprintMatch)
    }

    /** Puts one publisher under mode (b); there is no way back to (a) for it while the global mode is (b). */
    public suspend fun requireFingerprintMatch(publisherId: String): PublisherTrustRecord = decisionWrite {
        val record = readRecord(publisherId) ?: throw PublisherTrustException.NotTrusted(publisherId)
        record.copy(requireFingerprintMatch = true).also { writeRecord(it) }
    }

    /**
     * The key was lost (§8.3): the user trusts [newKey] for this URL as a new publisher. The old
     * publisher is marked replaced, so its installed packages need authorization again. A publisher
     * the user put under mode (b) stays under it. The old publisher is retired first, so an
     * interrupted replacement never leaves it usable; repeating the call completes it.
     */
    public suspend fun replaceAfterExplicitApproval(
        normalizedBaseUrl: String,
        newKey: RepositoryTrustRoot,
        expectedFingerprint: String? = null,
    ): PublisherTrustRecord = decisionWrite {
        requireValidKey(newKey)
        val old = readString(urlKey(normalizedBaseUrl))?.let { readRecord(it) }
        val strictForThisPublisher = old?.requireFingerprintMatch == true
        val strict = strictForThisPublisher || readMode() == PublisherTrustMode.REQUIRE_FINGERPRINT_MATCH
        val matched = checkFingerprint(newKey, expectedFingerprint, strict)
        val owner = ownerOfKey(newKey.fingerprint)
        // Only the replacement this URL's publisher already names may be resumed.
        val resuming = owner != null && owner == newKey.fingerprint && old?.replacedBy == owner
        if (owner != null && !resuming) throw RepositoryTrustException.KeySubstitution()
        if (old != null && old.publisherId != newKey.fingerprint && old.replacedBy == null) {
            writeRecord(old.copy(replacedBy = newKey.fingerprint))
        }
        val record = readRecord(newKey.fingerprint)?.takeIf { resuming } ?: PublisherTrustRecord(
            publisherId = newKey.fingerprint,
            currentPublicKey = newKey.publicKeyBase64Url,
            currentFingerprint = newKey.fingerprint,
            verification = if (matched) PublisherVerification.FINGERPRINT_MATCHED else PublisherVerification.TOFU,
            requireFingerprintMatch = strictForThisPublisher,
        )
        writeRecord(record)
        writeVerified(keyKey(newKey.fingerprint), record.publisherId)
        writeVerified(urlKey(normalizedBaseUrl), record.publisherId)
        record
    }

    /**
     * §8.3 rotation, fetched from [normalizedBaseUrl]: the publisher's current key signs the envelope,
     * and the new key signs [rotationStatement] (in the payload as `newKeySignature`). The new key
     * then signs everything; the old one is kept as retired. [PublisherTrustRecord.publisherId] stays.
     *
     * A verified rotation is first journaled ([PendingPublisherRotation]: old and new key, sequences
     * and the document's digest), then applied: the new key's key -> publisher mapping, the record
     * naming it current, the watermark, and last the journal is cleared. An interruption anywhere
     * leaves the journal, and the next call completes exactly that rotation from it before judging
     * anything else — even after the record already names the new key, when the original document,
     * signed by the now retired key, would no longer verify against the current one and the watermark
     * could otherwise never catch up. The original document fetched again is then recognised as the
     * journaled one (same signer, sequence and digest) and reported as in effect.
     *
     * The new key must be new to this publisher: never its current, a retired or a revoked key, so a
     * rotation (signed by a current key together with an old, possibly compromised one) can never
     * bring a retired or self-revoked key back. A record left by an older build with its current key
     * unmapped is repaired here.
     */
    public suspend fun applyRotation(normalizedBaseUrl: String, envelope: JsonObject): PublisherTrustRecord = decisionWrite {
        val mapped = mappedRecord(normalizedBaseUrl)
        requireUsable(mapped)
        withContext(NonCancellable) { repairKeyMapping(mapped) }
        val pending = readPendingRotation(mapped.publisherId)
        val record = if (pending == null) {
            mapped
        } else {
            // Nothing is written for a document that does not continue the journaled rotation.
            val journaled = requireContinuation(normalizedBaseUrl, envelope, mapped, pending)
            val completed = withContext(NonCancellable) { completeRotation(mapped, pending) }
            if (journaled) return@decisionWrite completed
            completed
        }
        val verified = verifier.verifyEnvelope(
            normalizedBaseUrl, RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, ROTATION_DOCUMENT_ID,
            envelope, record.currentKey, record.stateScope,
        )
        val payload = verified.payload as? JsonObject ?: throw PublisherTrustException.InvalidDocument("rotation payload")
        requireFields(payload, setOf("publisherId", "newPublicKey", "newKeyFingerprint", "effectiveSequence", "newKeySignature"))
        if (payload.string("publisherId") != record.publisherId) throw PublisherTrustException.InvalidDocument("rotation names another publisher")
        val newKey = RepositoryTrustRoot(payload.string("newPublicKey"), payload.string("newKeyFingerprint"))
        requireValidKey(newKey)
        val effective = payload["effectiveSequence"]?.jsonPrimitive?.longOrNull
            ?: throw PublisherTrustException.InvalidDocument("rotation sequence")
        if (effective <= record.rotationSequence) throw PublisherTrustException.InvalidDocument("rotation is not newer than the last one")
        requireNewKeyOf(record, newKey)
        val statement = rotationStatement(record.publisherId, record.currentFingerprint, newKey, effective)
        val signature = RepositoryTrustRootValidation.canonicalBase64Url(payload.string("newKeySignature"), 64)
        val newPublicKey = RepositoryTrustRootValidation.canonicalBase64Url(newKey.publicKeyBase64Url, 32)
        if (!SodiumPrimitives.verifyEd25519(statement, signature, newPublicKey)) throw RepositoryTrustException.InvalidSignature()
        val admission = requireNotNull(verified.admission)
        val journal = PendingPublisherRotation(
            publisherId = record.publisherId,
            oldFingerprint = record.currentFingerprint,
            newPublicKey = newKey.publicKeyBase64Url,
            newFingerprint = newKey.fingerprint,
            effectiveSequence = effective,
            documentSequence = admission.sequence,
            payloadSha256 = admission.payloadSha256,
        )
        // Cancellation cannot split the sequence; an I/O failure leaves the journal to complete it.
        withContext(NonCancellable) {
            writeVerified(pendingRotationKey(record.publisherId), json.encodeToString(journal))
            completeRotation(record, journal)
        }
    }

    /**
     * Checked before anything of a journaled rotation is (re)applied. True for the journaled
     * document itself, fetched again (signed by the old key — current or, once the record names the
     * new key, retired — with the journal's sequence and digest): in effect once completed. False
     * for a document the journal's new key signed (its next rotation, say), which proves that key
     * took over and is then judged as usual. Anything else, notably another document of the old
     * key, is refused before any write.
     */
    private suspend fun requireContinuation(
        normalizedBaseUrl: String,
        envelope: JsonObject,
        record: PublisherTrustRecord,
        pending: PendingPublisherRotation,
    ): Boolean = when (envelope["keyFingerprint"]?.jsonPrimitive?.contentOrNull) {
        pending.oldFingerprint -> {
            requireJournaledDocument(normalizedBaseUrl, envelope, record, pending)
            true
        }
        pending.newFingerprint -> {
            verifier.verifyEnvelope(
                normalizedBaseUrl, RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, ROTATION_DOCUMENT_ID,
                envelope, RepositoryTrustRoot(pending.newPublicKey, pending.newFingerprint), record.stateScope,
            )
            false
        }
        else -> throw RepositoryTrustException.KeySubstitution()
    }

    /** The journaled document, by the old key's signature, sequence and digest; anything else is stale. */
    private suspend fun requireJournaledDocument(
        normalizedBaseUrl: String,
        envelope: JsonObject,
        record: PublisherTrustRecord,
        pending: PendingPublisherRotation,
    ) {
        val oldKey = when {
            record.currentFingerprint == pending.oldFingerprint -> record.currentKey
            else -> record.retiredFingerprints.indexOf(pending.oldFingerprint)
                .takeIf { it >= 0 }?.let { RepositoryTrustRoot(record.retiredPublicKeys[it], pending.oldFingerprint) }
                ?: throw TrustStateUnavailableException("A pending key rotation names a key the publisher record does not hold")
        }
        val again = verifier.verifyEnvelope(
            normalizedBaseUrl, RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, ROTATION_DOCUMENT_ID,
            envelope, oldKey, record.stateScope,
        ).admission
        if (again?.sequence != pending.documentSequence || again.payloadSha256 != pending.payloadSha256) {
            throw RepositoryTrustException.KeySubstitution()
        }
    }

    /**
     * Applies a journaled rotation to [record] and clears the journal; idempotent, so it may resume
     * after any step. The mapping, then the record, then the watermark: never the watermark ahead of
     * the state it guards. The new key's ownership is checked again first: a key another publisher
     * holds (or is rotating to) is never mapped over, which leaves this rotation unresolved.
     */
    private suspend fun completeRotation(record: PublisherTrustRecord, pending: PendingPublisherRotation): PublisherTrustRecord {
        requireResumable(record, pending)
        val rotated = when (record.currentFingerprint) {
            pending.newFingerprint -> record
            pending.oldFingerprint -> record.copy(
                currentPublicKey = pending.newPublicKey,
                currentFingerprint = pending.newFingerprint,
                retiredFingerprints = record.retiredFingerprints + record.currentFingerprint,
                retiredPublicKeys = record.retiredPublicKeys + record.currentPublicKey,
                rotationSequence = pending.effectiveSequence,
            )
            else -> throw TrustStateUnavailableException("A pending key rotation does not match the publisher record")
        }
        writeVerified(keyKey(pending.newFingerprint), record.publisherId)
        if (rotated != record) writeRecord(rotated)
        verifier.commit(
            RepositoryDocumentAdmission(
                rotated.stateScope, RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, ROTATION_DOCUMENT_ID,
                pending.documentSequence, pending.payloadSha256, pending.oldFingerprint,
            ),
        )
        keyValueStore.removeTrustStateVerified(pendingRotationKey(record.publisherId), STATE_LABEL)
        return rotated
    }

    /** The journal is this publisher's, and its new key is no other publisher's. */
    private suspend fun requireResumable(record: PublisherTrustRecord, pending: PendingPublisherRotation) {
        if (pending.publisherId != record.publisherId) throw TrustStateUnavailableException("A pending key rotation names another publisher")
        if (otherOwnerOf(pending.newFingerprint, record.publisherId) != null) {
            throw TrustStateUnavailableException("A pending key rotation's new key belongs to another publisher")
        }
    }

    /**
     * A key this publisher already used (current, retired or revoked) is never a new key. A mapping
     * to this publisher of a key it never used is what an older build's interrupted application of
     * the same rotation left behind (this build journals instead), so it is accepted.
     */
    private suspend fun requireNewKeyOf(record: PublisherTrustRecord, newKey: RepositoryTrustRoot) {
        val used = record.retiredFingerprints + record.revokedFingerprints + record.currentFingerprint
        if (newKey.fingerprint in used) throw RepositoryTrustException.KeySubstitution()
        val owner = ownerOfKey(newKey.fingerprint)
        if (owner != null && owner != record.publisherId) throw RepositoryTrustException.KeySubstitution()
    }

    private suspend fun readPendingRotation(publisherId: String): PendingPublisherRotation? =
        readString(pendingRotationKey(publisherId))?.let {
            runCatchingCancellable { json.decodeFromString<PendingPublisherRotation>(it) }
                .getOrElse { error -> throw TrustStateUnavailableException("Invalid persisted pending key rotation", error) }
        }

    /**
     * The publisher a key belongs to: by its mapping; else the publisher whose journaled rotation
     * takes it over (the key is reserved for it from the moment the journal is written, even when
     * its mapping is not); else, when the mapping is missing, by the record naming it current.
     * Every entry point that would trust a key as a new publisher (a first pin, a mirror, a
     * replacement, a rotation) asks this first, so a reserved key never starts a second publisher.
     */
    private suspend fun ownerOfKey(fingerprint: String): String? = readString(keyKey(fingerprint))
        ?: reservedOwnerOf(fingerprint)
        ?: readIndex().firstOrNull { readRecord(it)?.currentFingerprint == fingerprint }?.also { owner ->
            // A record whose current key lost its mapping (an interrupted write): repair it, so this
            // key is never trusted again as a new, second publisher.
            writeVerified(keyKey(fingerprint), owner)
        }

    /** The publisher whose pending rotation journal names [fingerprint] as its new key. */
    private suspend fun reservedOwnerOf(fingerprint: String, except: String? = null): String? =
        readIndex().firstOrNull { it != except && readPendingRotation(it)?.newFingerprint == fingerprint }

    /** A publisher other than [publisherId] that holds [fingerprint]: mapped, reserved or current. */
    private suspend fun otherOwnerOf(fingerprint: String, publisherId: String): String? =
        readString(keyKey(fingerprint))?.takeIf { it != publisherId }
            ?: reservedOwnerOf(fingerprint, except = publisherId)
            ?: readIndex().firstOrNull { it != publisherId && readRecord(it)?.currentFingerprint == fingerprint }

    /**
     * Whether a verified rotation of [publisherId] is journaled but not yet applied. Until it is, its
     * old key may already be in other hands: nothing that key signs is adopted (see
     * [PublisherRepositoryTrustPolicy.requireNoPendingTrustChange]).
     */
    public suspend fun hasPendingRotation(publisherId: String): Boolean = mutex.withLock { readPendingRotation(publisherId) != null }

    private suspend fun repairKeyMapping(record: PublisherTrustRecord) {
        if (readString(keyKey(record.currentFingerprint)) == null) writeVerified(keyKey(record.currentFingerprint), record.publisherId)
    }

    /**
     * §8.4 key self-revocation, signed by the revoked key itself (current or retired). Revoking the
     * current key makes the publisher inert until the user trusts a new key; a retired key only
     * stops verifying anything.
     */
    public suspend fun applyKeyRevocation(normalizedBaseUrl: String, envelope: JsonObject): PublisherTrustRecord = decisionWrite {
        val record = mappedRecord(normalizedBaseUrl)
        // Judged against the keys a pending rotation is still changing: not until it is applied.
        if (readPendingRotation(record.publisherId) != null) {
            throw TrustStateUnavailableException("A key rotation of this publisher is pending")
        }
        val presented = envelope["keyFingerprint"]?.jsonPrimitive?.contentOrNull
            ?: throw PublisherTrustException.InvalidDocument("key revocation names no key")
        val key = when (presented) {
            record.currentFingerprint -> record.currentKey
            in record.retiredFingerprints -> {
                val index = record.retiredFingerprints.indexOf(presented)
                RepositoryTrustRoot(record.retiredPublicKeys[index], presented)
            }
            else -> throw RepositoryTrustException.KeySubstitution()
        }
        // Each key has its own watermark: a retired key must not be able to block the current key's revocation.
        val verified = verifier.verifyEnvelope(
            normalizedBaseUrl, RepositorySignedDocumentType.KEY_REVOKED, KEY_REVOKED_DOCUMENT_ID,
            envelope, key, "${record.stateScope}/key/$presented",
        )
        val payload = verified.payload as? JsonObject ?: throw PublisherTrustException.InvalidDocument("key revocation payload")
        requireFields(payload, setOf("publisherId", "revokedKeyFingerprint"))
        if (payload.string("publisherId") != record.publisherId || payload.string("revokedKeyFingerprint") != presented) {
            throw PublisherTrustException.InvalidDocument("key revocation names another key")
        }
        val revoked = if (presented == record.currentFingerprint) {
            record.copy(keyRevoked = true, revokedFingerprints = (record.revokedFingerprints + presented).distinct())
        } else {
            record.copy(revokedFingerprints = (record.revokedFingerprints + presented).distinct())
        }
        withContext(NonCancellable) {
            writeRecord(revoked)
            verifier.commit(verified.admission)
        }
        revoked
    }

    private suspend fun mappedRecord(normalizedBaseUrl: String): PublisherTrustRecord =
        readString(urlKey(normalizedBaseUrl))?.let { readRecord(it) }
            ?: throw PublisherTrustException.NotTrusted(normalizedBaseUrl)

    private fun requireUsable(record: PublisherTrustRecord) {
        if (record.replacedBy != null) throw PublisherTrustException.KeyReplaced(record.publisherId)
        if (record.currentKeyRevoked) throw PublisherTrustException.KeyRevoked(record.publisherId)
    }

    /** True when the key's fingerprint was matched; throws when it must be and was not. */
    private fun checkFingerprint(key: RepositoryTrustRoot, expected: String?, strict: Boolean): Boolean {
        if (expected == null) {
            if (strict) throw PublisherTrustException.FingerprintRequired()
            return false
        }
        val canonical = PublisherFingerprint.parse(expected) ?: throw PublisherTrustException.FingerprintMismatch()
        if (canonical != key.fingerprint) throw PublisherTrustException.FingerprintMismatch()
        return true
    }

    private suspend fun upgrade(record: PublisherTrustRecord, matched: Boolean, requireFingerprintMatch: Boolean): PublisherTrustRecord {
        val upgraded = record.copy(
            verification = if (matched && record.verification == PublisherVerification.TOFU) PublisherVerification.FINGERPRINT_MATCHED else record.verification,
            requireFingerprintMatch = record.requireFingerprintMatch || requireFingerprintMatch,
        )
        if (upgraded != record) writeRecord(upgraded)
        return upgraded
    }

    private suspend fun requireValidKey(key: RepositoryTrustRoot) {
        SodiumPrimitives.initialize()
        RepositoryTrustRootValidation.requireValid(key)
    }

    private suspend fun readMode(): PublisherTrustMode =
        readString(MODE_KEY)?.let { stored -> PublisherTrustMode.entries.firstOrNull { it.name == stored } }
            ?: PublisherTrustMode.TOFU_WITH_OPTIONAL_MATCH

    /**
     * Every persisted-state failure below (read, size, decode, write, read-back) is
     * [TrustStateUnavailableException], never an [IllegalArgumentException]: corrupt local state is no
     * verdict on the remote document being applied, so it must leave that document unresolved rather
     * than "rejected" (a valid rotation skipped that way would let the old key's documents through).
     */
    private suspend fun readRecord(publisherId: String): PublisherTrustRecord? = readString(recordKey(publisherId))?.let {
        val record = runCatchingCancellable { decodeRecord(it) }
            .getOrElse { error -> throw TrustStateUnavailableException("Invalid persisted publisher record", error) }
        // A record written with the removed OFFICIAL_BUILT_IN value is rewritten in the current format.
        if (record.second) writeVerified(recordKey(publisherId), json.encodeToString(record.first))
        record.first
    }

    /** Decodes a record; the second value tells whether the removed `OFFICIAL_BUILT_IN` verification was migrated. */
    private fun decodeRecord(raw: String): Pair<PublisherTrustRecord, Boolean> {
        val element = json.parseToJsonElement(raw)
        val legacy = (element as? JsonObject)?.get("verification")?.let { it is JsonPrimitive && it.content == LEGACY_OFFICIAL_VERIFICATION } == true
        val migrated = if (legacy) {
            JsonObject((element as JsonObject) + ("verification" to JsonPrimitive(PublisherVerification.FINGERPRINT_MATCHED.name)))
        } else {
            element
        }
        return json.decodeFromJsonElement<PublisherTrustRecord>(migrated) to legacy
    }

    private suspend fun writeRecord(record: PublisherTrustRecord) {
        writeVerified(recordKey(record.publisherId), json.encodeToString(record))
        val index = readIndex()
        if (record.publisherId !in index) writeVerified(INDEX_KEY, json.encodeToString(index + record.publisherId))
    }

    private suspend fun readIndex(): List<String> = readString(INDEX_KEY)?.let {
        runCatchingCancellable { json.decodeFromString<List<String>>(it) }
            .getOrElse { error -> throw TrustStateUnavailableException("Invalid persisted publisher index", error) }
    }.orEmpty()

    private suspend fun readString(key: String): String? = keyValueStore.readTrustState(key, STATE_LABEL)?.also {
        if (pluginUtf8ByteCountAtMost(it, MAX_STATE_BYTES) == null) {
            throw TrustStateUnavailableException("Persisted publisher trust state exceeds its size limit")
        }
    }

    private suspend fun writeVerified(key: String, value: String) = keyValueStore.writeTrustStateVerified(key, value, STATE_LABEL)

    public companion object {
        private const val LEGACY_OFFICIAL_VERIFICATION = "OFFICIAL_BUILT_IN"
        public const val ROTATION_DOCUMENT_ID: String = "publisher-key-rotation.json"
        public const val KEY_REVOKED_DOCUMENT_ID: String = "publisher-key-revoked.json"
        private val ROTATION_DOMAIN = "dev.shinsou.publisher.rotation.v1\u0000".encodeToByteArray()
        private const val PREFIX = "plugin.publisher.trust.v1"
        private const val MODE_KEY = "$PREFIX.mode"
        private const val INDEX_KEY = "$PREFIX.publishers"
        private const val MAX_STATE_BYTES = 64 * 1_024
        private const val STATE_LABEL = "Publisher trust state"

        /** The fixed-name documents whose watermark [forgetRepository] may recover (see [RepositorySecurityStateRecovery]). */
        private val RECOVERABLE_DOCUMENTS = listOf(
            RepositorySignedDocumentType.REPOSITORY to "repo.json",
            RepositorySignedDocumentType.INDEX to "index.json",
            RepositorySignedDocumentType.LEGACY_INDEX to "index.min.json",
            RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION to ROTATION_DOCUMENT_ID,
            RepositorySignedDocumentType.REVOCATIONS to PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID,
        )

        /** What the new key signs in a rotation: it agrees to take over this publisher from the old key. */
        public fun rotationStatement(
            publisherId: String,
            oldKeyFingerprint: String,
            newKey: RepositoryTrustRoot,
            effectiveSequence: Long,
        ): ByteArray = ROTATION_DOMAIN + canonicalJson(
            JsonObject(
                mapOf(
                    "effectiveSequence" to JsonPrimitive(effectiveSequence),
                    "newKeyFingerprint" to JsonPrimitive(newKey.fingerprint),
                    "newPublicKey" to JsonPrimitive(newKey.publicKeyBase64Url),
                    "oldKeyFingerprint" to JsonPrimitive(oldKeyFingerprint),
                    "publisherId" to JsonPrimitive(publisherId),
                ),
            ),
        ).encodeToByteArray()

        private fun recordKey(publisherId: String) = "$PREFIX.record.${Sha256.hex(publisherId.encodeToByteArray())}"
        private fun urlKey(url: String) = "$PREFIX.url.${Sha256.hex(url.encodeToByteArray())}"
        private fun keyKey(fingerprint: String) = "$PREFIX.key.${Sha256.hex(fingerprint.encodeToByteArray())}"
        private fun pendingRotationKey(publisherId: String) = "$PREFIX.pending-rotation.${Sha256.hex(publisherId.encodeToByteArray())}"
    }
}

/**
 * §8.4 artifact withdrawals and the D8 freshness of a publisher's signed documents. Two parts are
 * stored per publisher, and what is enforced is their union:
 *
 * - the *basis*: the last full `publisher-revocations` list verified while the publisher's key was
 *   known to be current (sequence, payload digest, withdrawals, expiry). It is what the sequence
 *   rules judge against: an older list is a replay, the same sequence with another digest an
 *   equivocation, the same list again a harmless re-verification;
 * - *provisional* withdrawals: those of lists fetched while the publisher's key rotation was
 *   unresolved ([applyRevocations] with `additiveOnly`), each with the sequence of the list it came
 *   from. They never touch the basis, so a later re-arrival of the basis list is still recognised,
 *   and a list stored before its watermark was is still the comparison basis.
 *
 * A full list newer than the basis replaces it and clears the provisional withdrawals it supersedes:
 * those from lists of a sequence up to its own. Full lists are only applied once the rotation is in
 * effect, so this list is the publisher's own complete view at that sequence and anything it omits
 * was lifted by the publisher; a provisional withdrawal from a list *newer* than it is kept until a
 * full list at least that new arrives (an old list cannot lift a newer withdrawal).
 *
 * Stored records of the earlier single-list format read as a basis without a digest (see
 * [sameDocument]).
 */
internal class PublisherRevocationStore(
    private val keyValueStore: KeyValueStore,
    private val publishers: PublisherTrustStore,
    securityState: RepositorySecurityStateStore,
    private val json: kotlinx.serialization.json.Json = PluginJson,
) {
    private val mutex = Mutex()
    private val verifier = RepositorySignedDocumentVerifier(
        policy = { throw IllegalStateException("publisher documents name their key explicitly") },
        stateStore = securityState,
    )

    /**
     * Payload: `publisherId`, `revokedArtifacts` (SHA-256 hex), `expiresAt` (Unix seconds).
     *
     * [additiveOnly] is for a list fetched while the publisher's key rotation is unresolved: it is
     * verified with the locally current key, which may already have been rotated away (and be in
     * other hands), so it may tighten but not loosen. Its withdrawals become provisional ones and
     * nothing else changes: no withdrawal is lifted, the expiry (freshness, which a frozen repository
     * would like to extend) stays as it was, and neither the basis nor the watermark advances — so
     * the same list, or its successor signed by the new key, still applies in full once the rotation
     * is known. Provisional withdrawals are capped on their own ([MAX_PROVISIONAL_ARTIFACTS]); a list
     * that would overflow the cap fails as unresolved ([TrustStateUnavailableException]) rather than
     * dropping any withdrawal.
     *
     * Taken under [PublisherTrustStore.withTrustCommitLock] (then this store's lock): a withdrawal
     * never lands between an install's final check and its commit
     * ([PluginExecutionTierGate.withInstallableCommit]); it waits for that commit, or the install sees it.
     */
    public suspend fun applyRevocations(
        normalizedBaseUrl: String,
        envelope: JsonObject,
        additiveOnly: Boolean = false,
    ): PublisherRevocations = publishers.withTrustCommitLock {
        mutex.withLock { applyRevocationsLocked(normalizedBaseUrl, envelope, additiveOnly) }
    }

    // The body of applyRevocations (moved under the trust-commit lock).
    private suspend fun applyRevocationsLocked(
        normalizedBaseUrl: String,
        envelope: JsonObject,
        additiveOnly: Boolean,
    ): PublisherRevocations {
        val record = appliableRecord(normalizedBaseUrl, additiveOnly)
        val verified = verifier.verifyEnvelope(
            normalizedBaseUrl, RepositorySignedDocumentType.REVOCATIONS, REVOCATIONS_DOCUMENT_ID,
            envelope, record.currentKey, record.stateScope,
        )
        val admission = requireNotNull(verified.admission)
        val revocations = decodeRevocations(verified.payload, record.publisherId, admission.sequence)
        // The stored basis is authoritative on its own: it never goes back even if the watermark lags.
        val stored = read(record.publisherId)
        val basis = stored?.takeIf { it.sequence != NO_SEQUENCE }
        val sameSequence = requireNotBehind(basis, revocations, admission.payloadSha256)
        if (additiveOnly) {
            // The basis list itself again adds nothing.
            return if (basis != null && sameSequence) basis.effective()
            else addProvisional(record.publisherId, stored ?: StoredPublisherRevocations(), revocations)
        }
        val next = if (basis != null && sameSequence) {
            // Re-verified: the provisional withdrawals stay. A record of the earlier format gains its
            // digest; withdrawals it held beyond the list (an additive merge) become provisional.
            val extra = basis.revokedArtifacts - revocations.revokedArtifacts.toSet()
            basis.copy(
                revokedArtifacts = revocations.revokedArtifacts,
                payloadSha256 = admission.payloadSha256,
                provisional = mergeProvisional(basis.provisional, extra, revocations.sequence),
            )
        } else {
            StoredPublisherRevocations(
                sequence = revocations.sequence,
                revokedArtifacts = revocations.revokedArtifacts,
                expiresAt = revocations.expiresAt,
                payloadSha256 = admission.payloadSha256,
                provisional = stored?.provisional.orEmpty().filter { it.sourceSequence > revocations.sequence },
            )
        }
        // Enforce first, then advance the watermark: an interruption never leaves an admitted withdrawal unenforced.
        withContext(NonCancellable) {
            if (next != stored) write(record.publisherId, next)
            verifier.commit(verified.admission)
        }
        return next.effective()
    }

    /** The URL's publisher, if a list of it may be applied now: each refusal is its own outcome. */
    @Suppress("ThrowsCount")
    private suspend fun appliableRecord(normalizedBaseUrl: String, additiveOnly: Boolean): PublisherTrustRecord {
        val record = publishers.publisherForRepository(normalizedBaseUrl) ?: throw PublisherTrustException.NotTrusted(normalizedBaseUrl)
        if (record.currentKeyRevoked) throw PublisherTrustException.KeyRevoked(record.publisherId)
        if (record.replacedBy != null) throw PublisherTrustException.KeyReplaced(record.publisherId)
        // A full list is judged as the current key's: not while a journaled rotation may have replaced it.
        if (!additiveOnly && publishers.hasPendingRotation(record.publisherId)) {
            throw TrustStateUnavailableException("A key rotation of this publisher is pending")
        }
        return record
    }

    /**
     * A list older than the basis is a replay; one of the same sequence must be the same document,
     * whichever way it would apply (an additive list must not slip another list N past the
     * comparison). True when it is the basis list again.
     */
    private fun requireNotBehind(basis: StoredPublisherRevocations?, revocations: PublisherRevocations, payloadSha256: String): Boolean {
        if (basis != null && revocations.sequence < basis.sequence) {
            throw RepositoryTrustException.Replay(RepositorySignedDocumentType.REVOCATIONS, revocations.sequence, basis.sequence)
        }
        val sameSequence = basis != null && revocations.sequence == basis.sequence
        if (sameSequence && !sameDocument(requireNotNull(basis), revocations, payloadSha256)) {
            throw RepositoryTrustException.Equivocation(RepositorySignedDocumentType.REVOCATIONS.wireValue, revocations.sequence)
        }
        return sameSequence
    }

    /**
     * Whether [revocations] is the document the basis was built from. A basis of the earlier format
     * has no digest: it is the same document when the expiry matches and every withdrawal it names is
     * stored (an additive merge may have added more, never removed any).
     */
    private fun sameDocument(basis: StoredPublisherRevocations, revocations: PublisherRevocations, payloadSha256: String): Boolean =
        basis.payloadSha256?.let { it == payloadSha256 }
            ?: (basis.expiresAt == revocations.expiresAt && basis.revokedArtifacts.containsAll(revocations.revokedArtifacts))

    private fun decodeRevocations(payload: JsonElement, publisherId: String, sequence: Long): PublisherRevocations {
        val fields = payload as? JsonObject ?: invalidDocument("revocations payload")
        requireFields(fields, setOf("publisherId", "revokedArtifacts", "expiresAt"))
        if (fields.string("publisherId") != publisherId) invalidDocument("revocations name another publisher")
        val artifacts = (fields["revokedArtifacts"] as? JsonArray ?: invalidDocument("revokedArtifacts"))
            .map { it.jsonPrimitive.contentOrNull?.takeIf(SHA256_HEX::matches) ?: invalidDocument("artifact digest") }
        if (artifacts.size > MAX_REVOKED_ARTIFACTS) invalidDocument("too many revoked artifacts")
        val expiresAt = fields["expiresAt"]?.jsonPrimitive?.longOrNull ?: invalidDocument("expiresAt")
        return PublisherRevocations(sequence, artifacts.distinct(), expiresAt)
    }

    /**
     * [revocations]' withdrawals added as provisional ones. Without a basis there is no freshness to
     * keep: the effective expiry is already past, so the withdrawals are enforced while nothing new
     * installs until a list the current key is known to have signed arrives.
     */
    private suspend fun addProvisional(
        publisherId: String,
        stored: StoredPublisherRevocations,
        revocations: PublisherRevocations,
    ): PublisherRevocations {
        val provisional = mergeProvisional(stored.provisional, revocations.revokedArtifacts, revocations.sequence)
        if (provisional == stored.provisional) return stored.effective()
        if (provisional.size > MAX_PROVISIONAL_ARTIFACTS) {
            // Fail closed: nothing is dropped, and the list stays unresolved until a full one applies.
            throw TrustStateUnavailableException("Provisional publisher withdrawals exceed their capacity")
        }
        val next = stored.copy(provisional = provisional)
        withContext(NonCancellable) { write(publisherId, next) }
        return next.effective()
    }

    /** Each artifact once, under the newest list that withdrew it (what a full list must supersede). */
    private fun mergeProvisional(current: List<ProvisionalWithdrawal>, artifacts: List<String>, sequence: Long): List<ProvisionalWithdrawal> {
        if (artifacts.isEmpty()) return current
        val bySha = linkedMapOf<String, Long>()
        current.forEach { bySha[it.sha256] = maxOf(bySha[it.sha256] ?: Long.MIN_VALUE, it.sourceSequence) }
        artifacts.forEach { bySha[it] = maxOf(bySha[it] ?: Long.MIN_VALUE, sequence) }
        return bySha.map { (sha, source) -> ProvisionalWithdrawal(sha, source) }
    }

    private suspend fun write(publisherId: String, revocations: StoredPublisherRevocations) =
        keyValueStore.writeTrustStateVerified(key(publisherId), StoredPublisherRevocations.encode(revocations), STATE_LABEL)

    /** The enforced withdrawals: the basis and the provisional ones. */
    public suspend fun revocations(publisherId: String): PublisherRevocations? = mutex.withLock { read(publisherId)?.effective() }

    /** Every failure (read, size, decode) is [TrustStateUnavailableException]: corrupt state is no verdict on a document. */
    private suspend fun read(publisherId: String): StoredPublisherRevocations? =
        keyValueStore.readTrustState(key(publisherId), STATE_LABEL)?.let {
            if (pluginUtf8ByteCountAtMost(it, MAX_STATE_BYTES) == null) {
                throw TrustStateUnavailableException("Persisted publisher revocations exceed their size limit")
            }
            runCatching { StoredPublisherRevocations.decode(json.parseToJsonElement(it)) }
                .getOrElse { error -> throw TrustStateUnavailableException("Invalid persisted publisher revocations", error) }
                .normalized()
        }

    private fun key(publisherId: String) = "plugin.publisher.revocations.v1.${Sha256.hex(publisherId.encodeToByteArray())}"

    public companion object {
        public const val REVOCATIONS_DOCUMENT_ID: String = "publisher-revocations.json"
        private const val MAX_REVOKED_ARTIFACTS = 4_096
        private const val MAX_PROVISIONAL_ARTIFACTS = 4_096
        private const val MAX_STATE_BYTES = 1_024 * 1_024
        private const val STATE_LABEL = "Publisher revocations"
    }
}

/** The sequence of a stored record without a basis: every full list is newer. */
private const val NO_SEQUENCE = -1L

/**
 * What [PublisherRevocationStore] persists. Two formats are told apart explicitly, and each must
 * carry every one of its fields (nothing is filled in from a default, so a damaged record such as
 * `{}` never reads as "nothing withdrawn"):
 *
 * - the current one, marked `"format": 2`: the basis ([sequence], [revokedArtifacts], [expiresAt],
 *   [payloadSha256], null for a basis of the earlier format) and the [provisional] withdrawals;
 * - the earlier single-list format, exactly `sequence`, `revokedArtifacts` and `expiresAt`: a basis
 *   without a digest (see [normalized]).
 *
 * Anything else is unrecognised, which the store reports as [TrustStateUnavailableException].
 */
internal data class StoredPublisherRevocations(
    val sequence: Long = NO_SEQUENCE,
    val revokedArtifacts: List<String> = emptyList(),
    val expiresAt: Long = 0,
    val payloadSha256: String? = null,
    val provisional: List<ProvisionalWithdrawal> = emptyList(),
) {
    fun effective(): PublisherRevocations =
        PublisherRevocations(sequence, (revokedArtifacts + provisional.map { it.sha256 }).distinct(), expiresAt)

    /**
     * A record without a basis but with withdrawals is what an unreleased build's additive merge
     * wrote: they are provisional, from a list of unknown sequence, so the first full list (verified
     * once the key is known) supersedes them.
     */
    fun normalized(): StoredPublisherRevocations =
        if (sequence == NO_SEQUENCE && revokedArtifacts.isNotEmpty()) {
            copy(revokedArtifacts = emptyList(), expiresAt = 0, payloadSha256 = null,
                provisional = provisional + revokedArtifacts.filter { sha -> provisional.none { it.sha256 == sha } }
                    .map { ProvisionalWithdrawal(it, NO_SEQUENCE) })
        } else {
            this
        }

    companion object {
        private const val FORMAT = 2
        private val CURRENT_FIELDS = setOf("format", "sequence", "revokedArtifacts", "expiresAt", "payloadSha256", "provisional")
        private val EARLIER_FIELDS = setOf("sequence", "revokedArtifacts", "expiresAt")
        private val PROVISIONAL_FIELDS = setOf("sha256", "sourceSequence")

        fun encode(stored: StoredPublisherRevocations): String = JsonObject(
            mapOf(
                "format" to JsonPrimitive(FORMAT),
                "sequence" to JsonPrimitive(stored.sequence),
                "revokedArtifacts" to JsonArray(stored.revokedArtifacts.map(::JsonPrimitive)),
                "expiresAt" to JsonPrimitive(stored.expiresAt),
                "payloadSha256" to (stored.payloadSha256?.let(::JsonPrimitive) ?: JsonNull),
                "provisional" to JsonArray(
                    stored.provisional.map {
                        JsonObject(mapOf("sha256" to JsonPrimitive(it.sha256), "sourceSequence" to JsonPrimitive(it.sourceSequence)))
                    },
                ),
            ),
        ).toString()

        /** Throws [IllegalArgumentException] for a record of neither format, or one missing a field. */
        fun decode(element: JsonElement): StoredPublisherRevocations {
            val fields = requireNotNull(element as? JsonObject) { "not an object" }
            return when (fields.keys) {
                CURRENT_FIELDS -> decodeCurrent(fields)
                EARLIER_FIELDS -> StoredPublisherRevocations(
                    sequence = fields.long("sequence"),
                    revokedArtifacts = fields.digests("revokedArtifacts"),
                    expiresAt = fields.long("expiresAt"),
                )
                else -> throw IllegalArgumentException("unrecognised publisher revocations record")
            }.also { require(it.sequence >= NO_SEQUENCE) { "sequence" } }
        }

        private fun decodeCurrent(fields: JsonObject): StoredPublisherRevocations {
            require(fields.long("format") == FORMAT.toLong()) { "format" }
            val payload = fields.getValue("payloadSha256")
            val stored = StoredPublisherRevocations(
                sequence = fields.long("sequence"),
                revokedArtifacts = fields.digests("revokedArtifacts"),
                expiresAt = fields.long("expiresAt"),
                payloadSha256 = if (payload is JsonNull) null else digest(payload),
                provisional = requireNotNull(fields["provisional"] as? JsonArray) { "provisional" }.map { entry ->
                    val withdrawal = requireNotNull(entry as? JsonObject) { "provisional entry" }
                    require(withdrawal.keys == PROVISIONAL_FIELDS) { "provisional entry" }
                    ProvisionalWithdrawal(digest(withdrawal.getValue("sha256")), withdrawal.long("sourceSequence"))
                },
            )
            // Written without a basis, a record holds neither withdrawals nor a digest of one.
            require(stored.sequence != NO_SEQUENCE || stored.revokedArtifacts.isEmpty() && stored.payloadSha256 == null) { "basis" }
            return stored
        }

        private fun JsonObject.long(key: String): Long =
            requireNotNull((this[key] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull) { key }

        private fun JsonObject.digests(key: String): List<String> =
            requireNotNull(this[key] as? JsonArray) { key }.map(::digest)

        private fun digest(element: JsonElement): String =
            requireNotNull((element as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(SHA256_HEX::matches)) { "digest" }
    }
}

internal data class ProvisionalWithdrawal(val sha256: String, val sourceSequence: Long)

@Serializable
internal data class PublisherRevocations(
    val sequence: Long,
    val revokedArtifacts: List<String>,
    /** Unix seconds. Past it, nothing new installs from this publisher; installed packages keep running (D8). */
    val expiresAt: Long,
) {
    public fun isExpired(nowEpochSeconds: Long): Boolean = nowEpochSeconds >= expiresAt
}

/** D5: what the user blocked on this device. Never signed, downloaded, backed up or synced. */
@Serializable
internal sealed interface PluginBlockEntry {
    /** [publisherId] is [NO_PUBLISHER] for packages without one (unsigned, developer). */
    @Serializable
    @SerialName("dev.shinsou.kmp.plugin.PluginBlockEntry.Package")
    public data class Package(val packageId: String, val publisherId: String) : PluginBlockEntry {
        public companion object {
            public const val NO_PUBLISHER: String = ""
        }
    }

    @Serializable
    @SerialName("dev.shinsou.kmp.plugin.PluginBlockEntry.Artifact")
    public data class Artifact(val sha256: String) : PluginBlockEntry

    @Serializable
    @SerialName("dev.shinsou.kmp.plugin.PluginBlockEntry.Publisher")
    public data class Publisher(val publisherId: String) : PluginBlockEntry
}

/**
 * [commitGuard] is the publisher store's trust-commit lock (see [PublisherTrustStore]): a block is
 * taken under it, then this list's own lock, so it never lands between an install's final check and
 * its commit ([PluginExecutionTierGate.withInstallableCommit]). An unblock only loosens and needs none.
 */
internal class LocalPluginBlocklist(
    private val keyValueStore: KeyValueStore,
    private val commitGuard: RepositoryTrustCommitGuard? = null,
    private val json: kotlinx.serialization.json.Json = PluginJson,
) {
    private val mutex = Mutex()

    public suspend fun entries(): List<PluginBlockEntry> = mutex.withLock { read() }

    public suspend fun block(entry: PluginBlockEntry) {
        if (commitGuard == null) blockLocked(entry) else commitGuard.withTrustCommitLock { blockLocked(entry) }
    }

    private suspend fun blockLocked(entry: PluginBlockEntry): Unit = mutex.withLock {
        if (entry is PluginBlockEntry.Artifact) require(SHA256_HEX.matches(entry.sha256)) { "Invalid artifact SHA-256" }
        val current = read()
        if (entry in current) return@withLock
        require(current.size < MAX_ENTRIES) { "The block list is full" }
        write(current + entry)
    }

    public suspend fun unblock(entry: PluginBlockEntry): Unit = mutex.withLock { write(read() - entry) }

    /** The first entry that blocks this package, artifact or publisher, if any. */
    public suspend fun blocking(packageId: String?, publisherId: String?, artifactSha256: String?): PluginBlockEntry? =
        mutex.withLock {
            read().firstOrNull { entry ->
                when (entry) {
                    is PluginBlockEntry.Package ->
                        entry.packageId == packageId && entry.publisherId == (publisherId ?: PluginBlockEntry.Package.NO_PUBLISHER)
                    is PluginBlockEntry.Artifact -> entry.sha256 == artifactSha256?.lowercase()
                    is PluginBlockEntry.Publisher -> entry.publisherId == publisherId
                }
            }
        }

    /**
     * A block list that cannot be read is [TrustStateUnavailableException]: [PublisherRepositoryTrustPolicy]
     * consults it before every publisher document, and an [IllegalArgumentException] there would read as
     * the stored trust refusing the document (resolved) instead of as unknown (unresolved).
     */
    private suspend fun read(): List<PluginBlockEntry> = keyValueStore.readTrustState(KEY, LABEL)?.let {
        runCatching { json.decodeFromString<List<PluginBlockEntry>>(it) }
            .getOrElse { error -> throw TrustStateUnavailableException("Invalid persisted block list", error) }
    }.orEmpty()

    private suspend fun write(entries: List<PluginBlockEntry>) =
        keyValueStore.writeTrustStateVerified(KEY, json.encodeToString(entries), LABEL)

    private companion object {
        const val KEY = "plugin.blocklist.v1"
        const val LABEL = "Plugin block list"
        const val MAX_ENTRIES = 1_024
    }
}

/**
 * Repository trust by publisher (§8.5): a URL mapped to a trusted publisher requires that
 * publisher's current key and shares its watermarks with every mirror. Revoked, replaced or
 * user-blocked publishers are refused before any request. URLs without a publisher fall back to
 * [fallback] (URL pins and developer-mode compatibility).
 */
internal class PublisherRepositoryTrustPolicy(
    private val publishers: PublisherTrustStore,
    private val blocklist: LocalPluginBlocklist,
    private val fallback: RepositoryTrustPolicy,
) : RepositoryTrustPolicy, RepositoryTrustCommitGuard {
    /** The publisher store's lock: its rotations, key revocations and URL mappings wait for an index commit. */
    override suspend fun <T> withTrustCommitLock(block: suspend () -> T): T = publishers.withTrustCommitLock(block)

    /** A journaled rotation of the URL's publisher that is not yet applied: nothing its old key signed is committed. */
    override suspend fun requireNoPendingTrustChange(normalizedBaseUrl: String) {
        val record = publishers.publisherForRepository(normalizedBaseUrl) ?: return
        if (publishers.hasPendingRotation(record.publisherId)) {
            throw TrustStateUnavailableException("A key rotation of this repository's publisher is pending")
        }
    }

    override suspend fun decisionFor(normalizedBaseUrl: String): RepositoryTrustDecision {
        val record = publishers.publisherForRepository(normalizedBaseUrl) ?: return fallback.decisionFor(normalizedBaseUrl)
        if (record.replacedBy != null) throw PublisherTrustException.KeyReplaced(record.publisherId)
        if (record.currentKeyRevoked) throw PublisherTrustException.KeyRevoked(record.publisherId)
        blocklist.blocking(null, record.publisherId, null)?.let { throw PublisherTrustException.Blocked(it) }
        return RepositoryTrustDecision.RequirePinnedSignature(record.currentKey, record.stateScope)
    }
}

/** §10.1: where a package's code runs. Decided from local state only, never from what a repository says. */
public sealed interface ExecutionTier {
    public data class Sandboxed(val development: Boolean = false, val warnings: Set<ExecutionTierWarning> = emptySet()) : ExecutionTier
    public data class Inert(val reason: InertReason) : ExecutionTier
}

public enum class ExecutionTierWarning {
    /** Mode (b) applies and the publisher was only TOFU-trusted. */
    FINGERPRINT_NOT_MATCHED,

    /** The publisher's signed documents expired: it may have stopped publishing, or be frozen (D8). */
    PUBLISHER_DOCUMENTS_EXPIRED,
}

public enum class InertReason { BLOCKED_BY_USER, UNSIGNED, PUBLISHER_NOT_TRUSTED, PUBLISHER_KEY_REVOKED, PUBLISHER_KEY_REPLACED, ARTIFACT_REVOKED, NOT_AUTHORIZED }

/** What the host knows about one installed or installable package. */
public data class ExecutionTierCandidate(
    val packageId: String,
    val artifactSha256: String,
    /** The verified publisher of the artifact; null when it was not signed by a trusted publisher. */
    val publisherId: String?,
    /** The user authorized this package's execution (the admission record). */
    val userAuthorized: Boolean = false,
    /** Unsigned, from an allowed loopback/LAN developer source. */
    val developerLocalSource: Boolean = false,
)

internal class ExecutionTierResolver(
    private val publishers: PublisherTrustStore,
    private val revocations: PublisherRevocationStore,
    private val blocklist: LocalPluginBlocklist,
    private val developerMode: suspend () -> Boolean = { false },
    private val nowEpochSeconds: () -> Long,
) {
    /** The tier an installed package runs in now (checked at launch, rehydrate and after any trust change). */
    public suspend fun resolve(candidate: ExecutionTierCandidate): ExecutionTier {
        // The user's block list comes first, before any grant.
        blocklist.blocking(candidate.packageId, candidate.publisherId, candidate.artifactSha256)?.let {
            return ExecutionTier.Inert(InertReason.BLOCKED_BY_USER)
        }
        val publisherId = candidate.publisherId
            ?: return when {
                candidate.developerLocalSource && developerMode() -> ExecutionTier.Sandboxed(development = true)
                else -> ExecutionTier.Inert(InertReason.UNSIGNED)
            }
        val record = publishers.publisher(publisherId) ?: return ExecutionTier.Inert(InertReason.PUBLISHER_NOT_TRUSTED)
        val warnings = linkedSetOf<ExecutionTierWarning>()
        when (record.status(publishers.globalMode())) {
            PublisherTrustStatus.KEY_REPLACED -> return ExecutionTier.Inert(InertReason.PUBLISHER_KEY_REPLACED)
            PublisherTrustStatus.KEY_REVOKED -> return ExecutionTier.Inert(InertReason.PUBLISHER_KEY_REVOKED)
            PublisherTrustStatus.PENDING_FINGERPRINT_MATCH -> warnings += ExecutionTierWarning.FINGERPRINT_NOT_MATCHED
            PublisherTrustStatus.TRUSTED -> Unit
        }
        val withdrawn = revocations.revocations(publisherId)
        if (withdrawn != null && candidate.artifactSha256.lowercase() in withdrawn.revokedArtifacts) {
            return ExecutionTier.Inert(InertReason.ARTIFACT_REVOKED)
        }
        if (!candidate.userAuthorized) return ExecutionTier.Inert(InertReason.NOT_AUTHORIZED)
        if (withdrawn?.isExpired(nowEpochSeconds()) == true) warnings += ExecutionTierWarning.PUBLISHER_DOCUMENTS_EXPIRED
        return ExecutionTier.Sandboxed(warnings = warnings)
    }

    /**
     * Gate for a new install or update: everything [resolve] requires except the grant, and stricter
     * on trust — a publisher pending its fingerprint match installs nothing new, and neither does one
     * without a current signed revocation list. Freshness must be proven, not assumed: a repository
     * withholding the list (a freeze attack) would otherwise never let it expire (§8.4). Nor does a
     * publisher with a journaled, not yet applied key rotation: the index the artifact was chosen
     * from may be its old key's, already in other hands — unknown until the rotation is applied, so
     * [TrustStateUnavailableException]. Installed packages are not affected (D8).
     */
    public suspend fun requireInstallable(packageId: String, publisherId: String, artifactSha256: String) {
        blocklist.blocking(packageId, publisherId, artifactSha256)?.let { throw PublisherTrustException.Blocked(it) }
        val record = publishers.publisher(publisherId) ?: throw PublisherTrustException.NotTrusted(publisherId)
        if (publishers.hasPendingRotation(publisherId)) {
            throw TrustStateUnavailableException("A key rotation of this publisher is pending")
        }
        when (record.status(publishers.globalMode())) {
            PublisherTrustStatus.TRUSTED -> Unit
            PublisherTrustStatus.PENDING_FINGERPRINT_MATCH -> throw PublisherTrustException.NotInstallable("the publisher's fingerprint has not been matched")
            PublisherTrustStatus.KEY_REVOKED -> throw PublisherTrustException.KeyRevoked(publisherId)
            PublisherTrustStatus.KEY_REPLACED -> throw PublisherTrustException.KeyReplaced(publisherId)
        }
        val withdrawn = revocations.revocations(publisherId)
            ?: throw PublisherTrustException.NotInstallable("the publisher has published no revocation list")
        if (artifactSha256.lowercase() in withdrawn.revokedArtifacts) {
            throw PublisherTrustException.NotInstallable("the publisher withdrew this artifact")
        }
        if (withdrawn.isExpired(nowEpochSeconds())) {
            throw PublisherTrustException.NotInstallable("the publisher's signed documents expired")
        }
    }
}

private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

private fun invalidDocument(reason: String): Nothing = throw PublisherTrustException.InvalidDocument(reason)

private fun requireFields(payload: JsonObject, fields: Set<String>) {
    if (payload.keys != fields) throw PublisherTrustException.InvalidDocument("unknown or missing fields")
}

private fun JsonObject.string(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        ?: throw PublisherTrustException.InvalidDocument("'$key'")

/**
 * What [PluginManager] asks before installing a package and before building any runtime for it
 * (ADR-0002 §10.1). Absent, the manager keeps its pre-S5 behaviour.
 */
public interface PluginExecutionTierGate {
    /** The trusted publisher a repository is pinned to, recorded on packages installed from it. */
    public suspend fun publisherForRepository(normalizedBaseUrl: String): String?

    public suspend fun requireInstallable(packageId: String, publisherId: String, artifactSha256: String)

    /**
     * An install's final trust check and its commit as one step: [requireInstallable] again, and
     * [normalizedBaseUrl] still pinned to [publisherId], then [commit], all while no withdrawal, key
     * rotation, revocation or replacement, URL remapping, mode change or block can be applied — each
     * of those waits for [commit] to return, or the check sees it and the install fails before
     * anything is stored. [commit] must not call back into anything that applies such a write (nor
     * into the plugin manager's re-evaluation), and runs with the caller's package lock held: lock
     * order is the manager's package lock, then this one, then the trust stores' and the client's
     * artifact lock. The lock taken here must be the very one the install's
     * `ExtensionRepositoryClient` uses for its `RepositoryTrustCommitGuard`: an install with no
     * publisher bound commits under the client's guard alone, and the two paths must exclude each
     * other and every trust write.
     */
    public suspend fun <T> withInstallableCommit(
        normalizedBaseUrl: String,
        packageId: String,
        publisherId: String,
        artifactSha256: String,
        commit: suspend () -> T,
    ): T

    public suspend fun resolve(candidate: ExecutionTierCandidate): ExecutionTier

    /**
     * A reload of the installed packages could not decide [packageId]'s tier because the trust state
     * it is decided from could not be read ([TrustStateUnavailableException]): the package stays
     * down, the others load, and whoever asked for that re-evaluation must learn it is still owed.
     */
    public suspend fun reportUnresolvedTier(packageId: String, error: Throwable) {}
}

/**
 * Counts the package tiers a runtime reload could not decide because the publisher trust state
 * could not be read. [PluginPackageSecurity.syncPublisherDocuments] settles an owed re-evaluation
 * only if the count did not move while it ran.
 */
internal class TrustReevaluationLedger {
    private val mutex = Mutex()
    private var unresolved = 0L

    suspend fun recordUnresolvedTier(): Unit = mutex.withLock { unresolved++ }

    suspend fun unresolvedTiers(): Long = mutex.withLock { unresolved }
}

internal class PublisherExecutionTierGate(
    private val publishers: PublisherTrustStore,
    private val resolver: ExecutionTierResolver,
) : PluginExecutionTierGate {
    override suspend fun publisherForRepository(normalizedBaseUrl: String): String? =
        publishers.publisherForRepository(normalizedBaseUrl)?.publisherId

    override suspend fun requireInstallable(packageId: String, publisherId: String, artifactSha256: String): Unit =
        resolver.requireInstallable(packageId, publisherId, artifactSha256)

    override suspend fun <T> withInstallableCommit(
        normalizedBaseUrl: String,
        packageId: String,
        publisherId: String,
        artifactSha256: String,
        commit: suspend () -> T,
    ): T = publishers.withTrustCommitLock {
        if (publishers.publisherForRepository(normalizedBaseUrl)?.publisherId != publisherId) {
            throw PublisherTrustException.NotInstallable("the repository is no longer pinned to this publisher")
        }
        resolver.requireInstallable(packageId, publisherId, artifactSha256)
        commit()
    }

    override suspend fun resolve(candidate: ExecutionTierCandidate): ExecutionTier = resolver.resolve(candidate)

    override suspend fun reportUnresolvedTier(packageId: String, error: Throwable) {
        Log.warn("Plugin", error) { "A package's tier could not be decided from the publisher trust state; it stays down" }
        publishers.reevaluations.recordUnresolvedTier()
    }
}

/** The tier decision left this package inert: no runtime is built for it. */
internal class PluginExecutionInertException(public val pluginId: String, public val reason: InertReason) :
    ScriptRuntimeUnavailableException("Plugin '$pluginId' cannot run: $reason")

/**
 * Every package runs in [sandbox], whatever its tier: the tier only decides whether it may run and
 * with which host privileges, never the engine (ADR-0002 §22). A reviewed artifact's provenance
 * goes to the sandbox, which matches it against the exact bytes before adopting the reviewed
 * profile. Without a sandbox on this platform nothing runs and the package stays inert; no script
 * ever reaches an in-process engine.
 */
public class SandboxOnlyScriptPluginRuntimeFactory(
    private val sandbox: ScriptPluginRuntimeFactory?,
) : ScriptPluginRuntimeFactory {
    override suspend fun create(script: String, manifest: PluginManifest, environment: ScriptPluginEnvironment): ScriptPluginRuntime =
        requireSandbox().create(script, manifest, environment)

    override suspend fun createForSource(
        script: String,
        manifest: PluginManifest,
        source: SourceIndexEntry,
        environment: ScriptPluginEnvironment,
    ): ScriptPluginRuntime = requireSandbox().createForSource(script, manifest, source, environment)

    private fun requireSandbox(): ScriptPluginRuntimeFactory =
        sandbox ?: throw ScriptRuntimeUnavailableException("No plugin sandbox on this platform")
}

/** What [ExtensionRepositoryClient.inspectRepositoryKey] found: shown to the user before trusting. */
public data class RepositoryKeyPresentation(
    val normalizedBaseUrl: String,
    /** As the repository names itself: unverified, display only. */
    val name: String,
    val key: RepositoryTrustRoot,
) {
    val displayFingerprint: String get() = PublisherFingerprint.display(key.fingerprint)
}

/**
 * The publisher-trust state the app manages as one unit: trusted keys, withdrawals, the block list,
 * and keeping them current from each publisher's signed documents (§8.3, §8.4).
 */
internal class PluginPackageSecurity(
    public val publishers: PublisherTrustStore,
    public val revocations: PublisherRevocationStore,
    public val blocklist: LocalPluginBlocklist,
    private val client: ExtensionRepositoryClient,
) {
    /** One lock per publisher: mirrors sharing a publisher pin apply its documents one at a time. */
    private val publisherLocksGuard = Mutex()
    private val publisherLocks = hashMapOf<String, Mutex>()

    private suspend fun publisherLock(publisherId: String): Mutex =
        publisherLocksGuard.withLock { publisherLocks.getOrPut(publisherId) { Mutex() } }

    /**
     * Applies the rotation, withdrawals and key revocation a publisher-pinned repository publishes,
     * in that order (a revoked key stops every later fetch). A missing (404), stale or invalid
     * document is ignored: it can only fail to change trust, never loosen it.
     *
     * A document that could not be fetched (no answer within [documentTimeoutMillis], a transport
     * error, an unreadable body) is unresolved, not missing: the documents after it are still asked
     * for, except that an unresolved rotation skips the key revocation (it might be the old key's,
     * verifiable only once the rotation is known). Any unresolved document then fails the call with
     * [PublisherDocumentsUnresolvedException], so the caller does not admit an index under a key that
     * may already be replaced.
     *
     * Mirrors of one publisher are applied one at a time (a per-publisher lock).
     *
     * [onChanged] runs whenever the durable state ended up different, even if this call is cancelled
     * or fails part way: the caller re-evaluates which packages may run then, so a stored withdrawal
     * never waits for another refresh to take a runtime down. It also runs when that cannot be told:
     * a document whose application failed after it may have written (the write, or its read-back,
     * failed — the outcome on disk is unknown), or a comparison whose read failed. Such a publisher
     * stays marked as pending re-evaluation, in memory, until an [onChanged] completes without
     * throwing, so a later sync that sees nothing new still re-evaluates it. True when it ran.
     *
     * [baseUrl] is keyed as the client keys trust ([ExtensionRepositoryClient.canonicalBaseUrl]): a
     * stored spelling with a trailing slash or an upper-case scheme still finds its publisher. One
     * that is not a valid repository URL fails ([ExtensionRepositoryException.InvalidUrl], or an
     * [IllegalArgumentException] for a malformed path) rather than reading as "no publisher, nothing
     * to sync".
     */
    public suspend fun syncPublisherDocuments(
        baseUrl: String,
        documentTimeoutMillis: Long? = null,
        onChanged: suspend () -> Unit = {},
    ): Boolean {
        val normalizedBaseUrl = client.canonicalBaseUrl(baseUrl)
        val publisherId = publishers.publisherForRepository(normalizedBaseUrl)?.publisherId ?: return false
        return publisherLock(publisherId).withLock {
            syncPublisherDocumentsLocked(normalizedBaseUrl, publisherId, documentTimeoutMillis, onChanged)
        }
    }

    /** Publishers whose re-evaluation is owed (see [syncPublisherDocuments]); guarded by [publisherLocksGuard]. */
    private val pendingReevaluation = hashSetOf<String>()

    private suspend fun markPendingReevaluation(publisherId: String, pending: Boolean) = publisherLocksGuard.withLock {
        if (pending) pendingReevaluation += publisherId else pendingReevaluation -= publisherId
    }

    private suspend fun isPendingReevaluation(publisherId: String): Boolean = publisherLocksGuard.withLock { publisherId in pendingReevaluation }

    private suspend fun syncPublisherDocumentsLocked(
        normalizedBaseUrl: String,
        publisherId: String,
        documentTimeoutMillis: Long?,
        onChanged: suspend () -> Unit,
    ): Boolean {
        // Null while the opening read has not succeeded: a failed one ends the sync the same way.
        var before: TrustSnapshot? = null
        var ran = false
        val progress = SyncProgress()
        try {
            val opening = snapshot(publisherId)
            before = opening
            if (opening.record != null) syncDocuments(normalizedBaseUrl, publisherId, documentTimeoutMillis, progress)
        } finally {
            withContext(NonCancellable) {
                // A comparison (or an opening read) that cannot be read is no proof that nothing changed.
                val changed = before == null || runCatchingCancellable { snapshot(publisherId) != before }.getOrElse { error ->
                    Log.warn("Plugin", error) { "Publisher trust state could not be compared; re-evaluating conservatively" }
                    true
                }
                if (changed || progress.outcomeUnknown) markPendingReevaluation(publisherId, true)
                if (isPendingReevaluation(publisherId)) {
                    ran = true
                    reevaluate(publisherId, onChanged)
                }
            }
        }
        if (progress.unresolved.isNotEmpty()) throw PublisherDocumentsUnresolvedException(normalizedBaseUrl, progress.unresolved)
        return ran
    }

    /**
     * Runs [onChanged] and settles the owed re-evaluation only when it really happened: it returned,
     * and no package's tier went undecided meanwhile because the trust state could not be read
     * ([PluginExecutionTierGate.reportUnresolvedTier], which the runtime loader reports instead of
     * failing the whole reload). Otherwise it stays owed for the next sync.
     */
    private suspend fun reevaluate(publisherId: String, onChanged: suspend () -> Unit) {
        val unresolvedBefore = publishers.reevaluations.unresolvedTiers()
        onChanged()
        if (publishers.reevaluations.unresolvedTiers() == unresolvedBefore) {
            markPendingReevaluation(publisherId, false)
        } else {
            Log.warn("Plugin") { "A re-evaluation could not read the publisher trust state; it stays owed" }
        }
    }

    private data class TrustSnapshot(val record: PublisherTrustRecord?, val withdrawals: PublisherRevocations?)

    private suspend fun snapshot(publisherId: String) =
        TrustSnapshot(publishers.publisher(publisherId), revocations.revocations(publisherId))

    /** The rotation, withdrawals and key revocation, in that order (see [syncPublisherDocuments]). */
    private suspend fun syncDocuments(
        normalizedBaseUrl: String,
        publisherId: String,
        documentTimeoutMillis: Long?,
        progress: SyncProgress,
    ) {
        var rotationInEffect = syncDocument(normalizedBaseUrl, PublisherTrustStore.ROTATION_DOCUMENT_ID, documentTimeoutMillis, progress) {
            publishers.applyRotation(normalizedBaseUrl, it)
        }
        // A journaled rotation still pending after this (the mirror answered 404, or with another
        // document) is no rotation "in effect": only its own document completes it.
        if (rotationInEffect && rotationPending(publisherId)) {
            progress.unresolved += PublisherTrustStore.ROTATION_DOCUMENT_ID
            rotationInEffect = false
        }
        // Verified with a key the unresolved rotation may have replaced: it may only add withdrawals.
        syncDocument(normalizedBaseUrl, PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID, documentTimeoutMillis, progress) {
            revocations.applyRevocations(normalizedBaseUrl, it, additiveOnly = !rotationInEffect)
        }
        // A key revocation is judged against the current key: not while the rotation is unknown.
        if (rotationInEffect) {
            syncDocument(normalizedBaseUrl, PublisherTrustStore.KEY_REVOKED_DOCUMENT_ID, documentTimeoutMillis, progress) {
                publishers.applyKeyRevocation(normalizedBaseUrl, it)
            }
        }
    }

    /** A journal that cannot be read is treated as pending: unresolved, never "in effect". */
    private suspend fun rotationPending(publisherId: String): Boolean =
        runCatchingCancellable { publishers.hasPendingRotation(publisherId) }.getOrElse { error ->
            Log.warn("Plugin", error) { "A pending key rotation could not be read; treating the rotation as unresolved" }
            true
        }

    /** What one sync learned so far: the documents not in effect, and whether a failed one may have written. */
    private class SyncProgress {
        val unresolved = mutableListOf<String>()
        var outcomeUnknown = false
    }

    private class DocumentFetch(val document: JsonObject?, val unresolved: Boolean)

    /**
     * Fetches and applies one document. False, with [documentId] added to [unresolved], when what it
     * says may not be in effect: it did not arrive, or it could not be stored. Missing or rejected
     * documents are resolved (nothing to apply).
     */
    private suspend fun syncDocument(
        normalizedBaseUrl: String,
        documentId: String,
        timeoutMillis: Long?,
        progress: SyncProgress,
        apply: suspend (JsonObject) -> Unit,
    ): Boolean {
        val fetched = fetchDocument(normalizedBaseUrl, documentId, timeoutMillis)
        // A failed application (not a rejection) may have written before failing: re-evaluate anyway.
        val inEffect = !fetched.unresolved && fetched.document?.let { document ->
            applied { apply(document) }.also { if (!it) progress.outcomeUnknown = true }
        } != false
        if (!inEffect) progress.unresolved += documentId
        return inEffect
    }

    /** One document: present, missing (404 or not published), or unresolved (see [syncPublisherDocuments]). */
    private suspend fun fetchDocument(normalizedBaseUrl: String, documentId: String, timeoutMillis: Long?): DocumentFetch = try {
        // withTimeoutOrNull only swallows its own timeout, so an outer cancellation still propagates.
        val document = if (timeoutMillis == null) {
            DocumentFetch(client.fetchPublisherDocument(normalizedBaseUrl, documentId), unresolved = false)
        } else {
            withTimeoutOrNull(timeoutMillis) {
                DocumentFetch(client.fetchPublisherDocument(normalizedBaseUrl, documentId), unresolved = false)
            }
        }
        document ?: DocumentFetch(null, unresolved = true).also {
            Log.warn("Plugin") { "A publisher document did not arrive in time; treating it as unresolved" }
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (refused: PublisherTrustException) {
        // Refused by local trust (a revoked or replaced key stops every later fetch): definitive,
        // and the repository's index is refused the same way, so there is nothing left to resolve.
        Log.warn("Plugin", refused) { "A publisher document is refused by the stored trust; skipping it" }
        DocumentFetch(null, unresolved = false)
    } catch (refused: RepositoryTrustException) {
        Log.warn("Plugin", refused) { "A publisher document is refused by the stored trust; skipping it" }
        DocumentFetch(null, unresolved = false)
    } catch (logged: Exception) {
        Log.warn("Plugin", logged) { "A publisher document could not be fetched; treating it as unresolved" }
        DocumentFetch(null, unresolved = true)
    }

    /**
     * Applies one fetched document. A document the stored trust rejects (invalid, already applied,
     * replayed, for an offline mirror) is ignored: true, nothing to apply. False when applying it
     * failed otherwise (the store could not persist it, or the stored trust could not be read to judge
     * it — [TrustStateUnavailableException]): the document is as good as unresolved,
     * since what it says is not in effect.
     */
    private suspend fun applied(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (unavailable: TrustStateUnavailableException) {
        // The stored trust could not be consulted: no verdict on the document, so not "rejected".
        Log.warn("Plugin", unavailable) { "Publisher trust state could not be read; treating the document as unresolved" }
        false
    } catch (rejected: IllegalArgumentException) {
        // PublisherTrustException, RepositoryTrustException and malformed input are all rejections.
        Log.warn("Plugin", rejected) { "Ignoring a publisher document the stored trust rejects; keeping the stored mirror" }
        true
    } catch (rejected: ExtensionRepositoryException) {
        Log.warn("Plugin", rejected) { "Ignoring a publisher document the stored trust rejects; keeping the stored mirror" }
        true
    } catch (logged: Exception) {
        Log.warn("Plugin", logged) { "A publisher document could not be stored; treating it as unresolved" }
        false
    }
}

/**
 * A publisher-pinned repository's signed documents could not all be fetched this time; its index is
 * not admitted until they can (see [PluginPackageSecurity.syncPublisherDocuments]).
 */
internal class PublisherDocumentsUnresolvedException(baseUrl: String, documents: List<String>) :
    Exception("Publisher documents of $baseUrl did not respond: ${documents.joinToString()}")
