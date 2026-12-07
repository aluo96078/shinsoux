package dev.shinsou.kmp.plugin.trust

import dev.shinsou.kmp.crypto.SodiumKeyPair
import dev.shinsou.kmp.crypto.SodiumPrimitives
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Test publisher: signs `shinsou-signed-envelope-v1` documents the way a publisher's tooling does. */
internal fun publisherRoot(key: SodiumKeyPair) = RepositoryTrustRoot(
    SodiumPrimitives.base64UrlEncode(key.publicKey),
    PublisherFingerprint.of(key.publicKey),
)

internal suspend fun signedPublisherEnvelope(
    key: SodiumKeyPair,
    repository: String,
    type: RepositorySignedDocumentType,
    documentId: String,
    sequence: Long,
    payload: JsonElement,
): JsonObject {
    val root = publisherRoot(key)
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

/** A `publisher-revocations` document: what a publisher must publish before anything of it installs. */
internal suspend fun signedRevocations(
    key: SodiumKeyPair,
    repository: String,
    publisherId: String,
    artifacts: List<String> = emptyList(),
    expiresAt: Long,
    sequence: Long = 1,
): JsonObject = signedPublisherEnvelope(
    key, repository, RepositorySignedDocumentType.REVOCATIONS, PublisherRevocationStore.REVOCATIONS_DOCUMENT_ID, sequence,
    buildJsonObject {
        put("publisherId", publisherId)
        put("revokedArtifacts", JsonArray(artifacts.map(::JsonPrimitive)))
        put("expiresAt", expiresAt)
    },
)

/** A `publisher-key-rotation` document: [old] hands over to [next], which agrees (double-signed). */
internal suspend fun signedRotation(
    old: SodiumKeyPair,
    next: SodiumKeyPair,
    repository: String,
    publisherId: String,
    effectiveSequence: Long = 1,
    sequence: Long = 1,
): JsonObject {
    val newRoot = publisherRoot(next)
    val statement = PublisherTrustStore.rotationStatement(publisherId, publisherRoot(old).fingerprint, newRoot, effectiveSequence)
    return signedPublisherEnvelope(
        old, repository, RepositorySignedDocumentType.PUBLISHER_KEY_ROTATION, PublisherTrustStore.ROTATION_DOCUMENT_ID, sequence,
        buildJsonObject {
            put("publisherId", publisherId)
            put("newPublicKey", newRoot.publicKeyBase64Url)
            put("newKeyFingerprint", newRoot.fingerprint)
            put("effectiveSequence", effectiveSequence)
            put("newKeySignature", SodiumPrimitives.base64UrlEncode(SodiumPrimitives.signEd25519(statement, next.privateKey)))
        },
    )
}
