package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import kotlinx.serialization.Serializable

/**
 * What is written down (meta `refresh.attempt`, JSON v2) before the refresh of one parent token is first sent (ADR-0015 §11.15.10): the token (by SHA-256),
 * the attempt identifier that goes with it **for good** (every repeat, in this process or after a restart, carries the same one: the server remembered the
 * first), the sign-in, and when the first send was (wall clock, and monotonic clock for this process only).
 */
@Serializable
@Suppress("LongParameterList") // The persisted record, field for field (JSON).
internal class RefreshAttempt(
    val tokenHash: String,
    val attemptId: String,
    val sessionKey: String,
    val firstSentWall: Long,
    val firstSentMono: Long,
    val v: Int = VERSION,
    /**
     * Nothing this attempt sent was processed (a 429 or a refusal answered its only send): the next send is a first send, with this same identifier. Never set
     * once a send of the attempt ended with an unknown outcome: the server may have rotated the token (§11.20, item 1).
     */
    val unprocessed: Boolean = false,
    /** Not before this wall time (the `Retry-After` of a 429, or a fixed wait after a refusal), also after a restart; independent of [unprocessed] and of the first-send time above. */
    val notBefore: Long = 0L,
) {
    companion object {
        const val VERSION = 2
        private const val ID_BYTES = 32
        private const val HEX = "0123456789abcdef"

        /** A record for [token] under sign-in [sessionKey], with a new identifier (32 random bytes, base64url: 43 characters). */
        suspend fun first(token: String, sessionKey: String, wall: Long, mono: Long): RefreshAttempt {
            SodiumPrimitives.initialize()
            return RefreshAttempt(hashOf(token), Base64Url.encode(SodiumPrimitives.randomBytes(ID_BYTES)), sessionKey, wall, mono)
        }

        fun hashOf(token: String): String = Sha256.digest(token.encodeToByteArray()).joinToString("") { b ->
            "${HEX[(b.toInt() shr 4) and 0xF]}${HEX[b.toInt() and 0xF]}"
        }

        /** The record in [text]; null when there is none or it is not a v2 record (the earlier format). */
        fun parse(text: String?): RefreshAttempt? =
            text?.let { runCatching { SyncWireJson.decodeFromString(serializer(), it) }.getOrNull() }?.takeIf { it.v == VERSION }

        fun encode(attempt: RefreshAttempt): String = SyncWireJson.encodeToString(serializer(), attempt)
    }
}
