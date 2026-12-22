package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.logging.QuotesExternalText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Wire shapes of `shinsou_sync_service/api/openapi.yaml` (hand-written; unknown keys are ignored). */
internal val SyncWireJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    isLenient = false
}

/** The error codes this app defines or acts on; any other code a server sends is logged as `other`. */
private val LOGGABLE_CODES = setOf(
    "network", "unknown_work", "bad_response", "empty_response",
    "unauthorized", "resync_required", "unsupported_api_version", "rate_limited", "refresh_token_reused",
    "e2ee_client_required", "e2ee_setup_required", "keyring_conflict", "epoch_conflict", "e2ee_policy",
    "reauth_required", "e2ee_social_disabled", "e2ee_account", "e2ee_not_enabled", "invalid_keyring",
    "e2ee_not_blinded", "handoff_limit", "handoff_state", "handoff_commitment_mismatch", "precondition_required",
    "transition_in_progress", "transition_id_conflict", "transition_closed", "transition_incomplete", "omitted_mismatch",
    "payload_too_large", "staging_quota", "not_found",
)
private val HTTP_CODE = Regex("http_[0-9]{3}")

@Serializable
internal data class WireErrorEnvelope(val error: WireErrorBody, val epoch: Long? = null)

@Serializable
internal data class WireErrorBody(
    val code: String = "",
    val message: String = "",
    val retryAfterSeconds: Int? = null,
    /** 410 `resync_required`: why (for the log only). */
    val reason: String? = null,
    /** 410 `resync_required` and 409 `e2ee_state_mismatch`: the account's current E2EE epoch (e2ee.md §9, §10.5). */
    val epoch: Long? = null,
    /** 409 `e2ee_state_mismatch`: the account's current `encryption`. */
    val encryption: String? = null,
    /** 409 `transition_incomplete`: the account's `sync_seq` at the check (e2ee.md §10.3.6). */
    val seq: Long? = null,
    /** 409 `transition_closed`: `staging`, `committed`, `aborted` or `expired`. */
    val state: String? = null,
    /** 409 `transition_incomplete`: source records without a staged record, and staged records made from an older version. */
    val missing: Int? = null,
    val stale: Int? = null,
    /** 409 `omitted_mismatch`: what the staging area actually holds. */
    val omitted: Int? = null,
    val omittedFields: Int? = null,
    /** 413 `staging_quota`. */
    val stagedBytes: Long? = null,
    val maxStagedBytes: Long? = null,
    /** 409 `transition_in_progress`: the transition that is already running. */
    val transition: WireTransitionSummary? = null,
    /** 410 `resync_required`: the epoch of the account's last reset (e2ee.md §10.5). */
    val lastResetEpoch: Long? = null,
)

@Serializable
public data class WireApiVersions(val min: Int = 1, val max: Int = 1)

/** The instance's E2EE policy (`features.e2ee` and `GET /me/e2ee`; e2ee.md §10.1, §10.8). */
@Serializable
public data class WireE2eePolicy(
    /** `disabled`, `optional` or `required`. */
    val mode: String = "optional",
    /** `user`, `required` or `disabled`. */
    val blinding: String = "user",
    /** `disclose` or `disabled`; only meaningful for blinded accounts. */
    val social: String = "disclose",
)

@Serializable
public data class WireFeatures(
    val sharing: Boolean = false,
    val reviews: Boolean = false,
    /** Null for a server that predates E2EE. */
    val e2ee: WireE2eePolicy? = null,
    /** Passkey sign-in, registration and adding work on this server. */
    val passkeys: Boolean = false,
    /** Accounts may be created and kept with a passkey only. */
    val passwordless: Boolean = false,
)

/** Where the app's browser hand-off lives (`appAuth` of `/.well-known/shinsou`). */
@Serializable
public data class WireAppAuth(
    val authorizePath: String = "/app-auth",
    val tokenPath: String = "/api/v1/auth/app/token",
)

@Serializable
public data class WireInstance(
    val name: String = "",
    val description: String = "",
    val version: String = "",
    val apiVersions: WireApiVersions = WireApiVersions(),
    val registration: String = "closed",
    val emailVerification: String = "disabled",
    val termsUrl: String? = null,
    val privacyUrl: String? = null,
    val contact: String? = null,
    val features: WireFeatures = WireFeatures(),
    /** `password` and, while passkeys work, `passkey`. */
    val authMethods: List<String> = emptyList(),
    /** Null for a server without the browser hand-off. */
    val appAuth: WireAppAuth? = null,
) {
    /** Passkey sign-in works here and the server offers the browser hand-off. */
    public val offersPasskeys: Boolean get() = features.passkeys && appAuth != null
}

@Serializable
internal data class WireDeviceInfo(
    val name: String,
    val platform: String,
    val appVersion: String? = null,
    /** The app's stable installation id (ADR-0015 §11.14.6): a UUID; null when the platform cannot keep one (then it is not sent). */
    val installationId: String? = null,
    /** The installation's secret (32 random bytes, base64url): the server claims an existing device only when it matches (ADR-0015 §11.14.6). */
    val installationSecret: String? = null,
    /** The identifier of this refresh attempt (one per parent token, the same for every repeat); an old server ignores it (ADR-0015 §11.15.10). */
    val refreshAttemptId: String? = null,
)

@Serializable
internal data class WireRegisterRequest(
    val username: String,
    val password: String,
    val email: String? = null,
    val inviteCode: String? = null,
    val setupCode: String? = null,
    val device: WireDeviceInfo,
)

@Serializable
internal data class WireLoginRequest(val username: String, val password: String, val device: WireDeviceInfo)

@Serializable
internal data class WireRefreshRequest(
    val refreshToken: String,
    /** Sent with a retry of the same refresh token (the server answers it idempotently within its grace period only for the installation that made the first one). */
    val installationSecret: String? = null,
    /** The identifier of this refresh attempt (one per parent token, the same for every repeat); an old server ignores it (ADR-0015 §11.15.10). */
    val refreshAttemptId: String? = null,
)

@Serializable
internal data class WireTokens(
    val accessToken: String,
    val accessTokenExpiresAt: Long,
    val refreshToken: String,
    /** How long (seconds) the server answers a repeated refresh with the same child; absent or 0: never repeat (the field name is provisional until the server settles it). */
    val refreshGraceSeconds: Int? = null,
    /** True when the server supports the attempt identifier: an unknown outcome can be repeated safely, also after a restart. Absent: false. */
    val refreshAttemptIds: Boolean? = null,
)

@Serializable
public data class WireUser(
    val id: String,
    val username: String,
    val handle: String? = null,
    val email: String? = null,
    val emailVerified: Boolean = false,
    val role: String = "user",
    val createdAt: Long = 0,
    /** `none`, `e2ee` or `e2ee_blinded`. */
    val encryption: String = "none",
    val epoch: Long = 0,
    /** False for a passkey-only account. */
    val hasPassword: Boolean = true,
    val passkeyCount: Int = 0,
)

@Serializable
public data class WireDevice(
    val id: String,
    val syncDeviceId: String,
    val name: String,
    val platform: String = "",
    val appVersion: String? = null,
    val createdAt: Long = 0,
    val lastSeenAt: Long = 0,
    val current: Boolean = false,
)

@Serializable
internal data class WireSession(
    val accessToken: String,
    val accessTokenExpiresAt: Long,
    val refreshToken: String,
    val user: WireUser,
    val device: WireDevice,
    val refreshGraceSeconds: Int? = null,
    val refreshAttemptIds: Boolean? = null,
)

@Serializable
internal data class WireDevices(val devices: List<WireDevice>)

@Serializable
internal data class WireRename(val name: String)

@Serializable
public data class WireWork(
    val keyVersion: Int = 1,
    val packageId: String,
    val sourceId: String,
    val remoteId: String,
    val hash: String,
    val title: String,
    val author: String? = null,
    val coverUrl: String? = null,
    val contentKind: String = "manga",
    val language: String? = null,
    val sourceName: String? = null,
    val repositoryUrl: String? = null,
)

@Serializable
public data class WireDeleted(
    val value: Boolean,
    /** A clock that is missing or is not a string reads as "" (a clock that cannot be read): the record is then unverified, the page is not refused (ADR-0015 §11.21). */
    @Serializable(with = LenientClockSerializer::class) val clock: String = "",
)

@Serializable
internal data class WirePushRecord(
    val kind: String,
    val key: String,
    val work: String? = null,
    val unitRemoteId: String? = null,
    val fields: JsonObject? = null,
    val clocks: Map<String, String>? = null,
    val deleted: WireDeleted? = null,
)

@Serializable
internal data class WirePushRequest(
    val batchId: String,
    val since: Long,
    val works: List<WireWork>,
    val records: List<WirePushRecord>,
)

@Serializable
public data class WireRecord(
    val kind: String,
    val key: String,
    val seq: Long = 0,
    val work: WireWork? = null,
    val unitRemoteId: String? = null,
    val fields: JsonObject = JsonObject(emptyMap()),
    val clocks: Map<String, @Serializable(with = LenientClockSerializer::class) String> = emptyMap(),
    val deleted: WireDeleted? = null,
    @Serializable(with = LenientNullableClockSerializer::class) val cleared: String? = null,
) {
    /**
     * True when every clock this record states can be read: each field has one, and so do the removal register and the removal floor. A record for which this is
     * false is **unverified** as a whole (ADR-0015 §11.20): it is not applied, projected, pruned or pushed over (one policy for pulls, receipts and encrypted rows).
     */
    internal fun clocksReadable(): Boolean {
        fun readable(clock: String?) = clock != null && runCatching { SyncClock.parse(clock) }.isSuccess
        return fields.keys.all { readable(clocks[it]) } && clocks.values.all(::readable) && (deleted == null || readable(deleted.clock)) && (cleared == null || readable(cleared))
    }

    internal fun toRecordState(): RecordState = RecordState(
        fields = fields.mapValues { (name, value) ->
            FieldState(value, clocks[name] ?: error("Server record $kind/$key has no clock for $name"))
        },
        deleted = deleted?.let { DeletedRegister(it.value, it.clock) },
        cleared = cleared,
    )
}

@Serializable
internal data class WirePushResult(val kind: String, val key: String, val result: String, val record: WireRecord? = null)

@Serializable
internal data class WirePushResponse(val results: List<WirePushResult>, val seq: Long = 0)

@Serializable
public data class WireChanges(
    val records: List<WireRecord>,
    val nextSince: Long,
    val hasMore: Boolean,
    /** The account's `sync_seq` as of the same snapshot as this page (informational). */
    val seq: Long? = null,
    /** The server's cursor for a full pull (every `since=0` page has one): sent back as `pull` on the later pages, so they skip the GC floor; omitted when absent. */
    val pullCursor: String? = null,
    /** The last page of a snapshot: the position the catch-up goes on from (the snapshot's upper bound); absent on a server that has no snapshot. */
    val pullCheckpoint: Long? = null,
    /** The tombstone floor of the snapshot this page was read from (docs/architecture/0017); null from a server that does not say. */
    val floor: Long? = null,
)

@Serializable
internal data class WireStreamMessage(
    val seq: Long = 0,
    /** `e2ee_handoff`, `e2ee_transition`, `e2ee_transition_pending` or `e2ee_transition_closed` (e2ee.md §10.6, §10.3); a client that does not know an event ignores it. */
    val event: String? = null,
)

// ---- E2EE (e2ee.md §10) ---------------------------------------------------------------------

/** `GET /api/v1/me/e2ee`. */
@Serializable
internal data class WireE2eeStatus(
    // No defaults: a body that lacks them (`{}`) is a parse error, never an account without encryption.
    val encryption: String,
    val epoch: Long,
    val keyring: Keyring? = null,
    val keyringVersion: Long = 0,
    val policy: WireE2eePolicy = WireE2eePolicy(),
    /** The epoch of the account's last reset (0: never); null from a server that does not say (e2ee.md §10.1). */
    val lastResetEpoch: Long? = null,
    /** The account's running (`staging`) transition, or null (e2ee.md §10.1). */
    val transition: WireTransitionSummary? = null,
)

@Serializable
internal data class WireReauthRequest(val password: String)

/** `POST /api/v1/auth/app/token` (OAuth-style snake_case names). */
@Serializable
internal data class WireAppTokenRequest(
    val code: String,
    @SerialName("code_verifier") val codeVerifier: String,
    @SerialName("redirect_uri") val redirectUri: String,
    /** The installation's secret for a `login`/`register` exchange (never in the `/app-auth` URL): exactly 43 base64url characters, absent for a new installation. */
    val installationSecret: String? = null,
)

/**
 * The answer of the hand-off exchange: a full session for `login` and `register` (the session fields
 * are set), `sealedPrf` and `credentialId` when the page produced a PRF result, `ok` for `reauth`.
 */
@Serializable
internal data class WireAppTokenResponse(
    val intent: String,
    val sealedPrf: String? = null,
    val credentialId: String? = null,
    val ok: Boolean? = null,
    val accessToken: String? = null,
    val accessTokenExpiresAt: Long? = null,
    val refreshToken: String? = null,
    val user: WireUser? = null,
    val device: WireDevice? = null,
    val refreshGraceSeconds: Int? = null,
    val refreshAttemptIds: Boolean? = null,
) {
    /** The session of a `login` or `register` answer; null when a field is missing. */
    fun session(): WireSession? = accessToken?.let { access ->
        refreshToken?.let { refresh ->
            accessTokenExpiresAt?.let { expiresAt ->
                if (user != null && device != null) WireSession(access, expiresAt, refresh, user, device, refreshGraceSeconds, refreshAttemptIds) else null
            }
        }
    }
}

/** One of the account's passkeys (`GET /api/v1/me/passkeys`). */
@Serializable
public data class WirePasskey(
    val id: String,
    val credentialId: String,
    val name: String,
    val createdAt: Long = 0,
    val lastUsedAt: Long? = null,
    /** The authenticator reported PRF support at registration. */
    val prfCapable: Boolean = false,
    val backupEligible: Boolean = false,
    val backupState: Boolean = false,
    val transports: List<String> = emptyList(),
)

@Serializable
internal data class WirePasskeyList(val passkeys: List<WirePasskey> = emptyList())

@Serializable
internal data class WireSetPasswordRequest(val currentPassword: String? = null, val newPassword: String)

@Serializable
internal data class WireKeyringVersion(val keyringVersion: Long = 0)

/** Answer of a commit and of `reset`: the account's new state; [seq] is its `sync_seq` after the change (e2ee.md §10.3.6). */
@Serializable
internal data class WireTransitionResult(
    val encryption: String,
    val epoch: Long,
    val keyringVersion: Long = 0,
    val seq: Long = 0,
    val lastResetEpoch: Long? = null,
)

/** The `transition` member of `GET /me/e2ee` and of a `transition_in_progress` error (e2ee.md §10.1). */
@Serializable
internal data class WireTransitionSummary(
    val id: String,
    val to: String,
    val epoch: Long,
    val deviceName: String = "",
    val own: Boolean = false,
    val createdAt: Long = 0,
    val expiresAt: Long = 0,
)

/** What is left of a staging transition (e2ee.md §10.3.2). */
@Serializable
internal data class WireTransitionProgress(
    val sourceRecords: Int = 0,
    val staged: Int = 0,
    val omitted: Int = 0,
    val omittedFields: Int = 0,
    val pending: Int = 0,
    val stagedBytes: Long = 0,
    val maxStagedBytes: Long = 0,
)

/** What `POST /me/e2ee/transitions` asks for (e2ee.md §10.3.3); [keyring] is null exactly when [to] is `none`. */
internal class WireStartRequest(val id: String, val to: String, val fromEpoch: Long, val keyring: Keyring?)

/** The transition object (e2ee.md §10.3.2). [state] is `staging`, `committed`, `aborted` or `expired`. */
@Serializable
internal data class WireTransition(
    val id: String,
    val state: String,
    val from: String = "",
    val to: String = "",
    val fromEpoch: Long = 0,
    val epoch: Long = 0,
    val deviceId: String = "",
    val deviceName: String = "",
    val createdAt: Long = 0,
    val expiresAt: Long = 0,
    val closedAt: Long? = null,
    val progress: WireTransitionProgress? = null,
    val result: WireTransitionResult? = null,
)

/** `GET /me/e2ee/transitions/{id}/source`: records of the old epoch, in `seq` order (e2ee.md §10.3.4). */
@Serializable
internal data class WireTransitionSource(val records: List<WireRecord>, val nextAfter: Long, val hasMore: Boolean)

/** The source record a staged record was made from; [seq] is the version it was read at. */
@Serializable
internal data class WireStagedSource(val kind: String, val key: String, val seq: Long)

/**
 * One record of `POST /me/e2ee/transitions/{id}/records` (e2ee.md §10.3.5): the complete state of a source record in the new
 * epoch, or (with [omit]) an explicit omission, in which case only [source] and [omit] are sent.
 */
@Serializable
internal data class WireStagedRecord(
    val source: WireStagedSource,
    val omit: Boolean? = null,
    val key: String? = null,
    val work: String? = null,
    val unitRemoteId: String? = null,
    val fields: JsonObject? = null,
    val clocks: Map<String, String>? = null,
    val deleted: WireDeleted? = null,
    val cleared: String? = null,
    val omitFields: List<String>? = null,
)

@Serializable
internal data class WireStageRequest(val works: List<WireWork>, val records: List<WireStagedRecord>)

@Serializable
internal data class WireStageResult(val kind: String, val sourceKey: String, val result: String)

@Serializable
internal data class WireStageResponse(val results: List<WireStageResult>, val progress: WireTransitionProgress = WireTransitionProgress())

/** `POST …/commit`: the omission counts the user confirmed (both required). */
@Serializable
internal data class WireCommitRequest(val omitted: Int, val omittedFields: Int)

@Serializable
internal data class WireResetRequest(val confirm: String, val fromEpoch: Long)

@Serializable
internal data class WireHandoffCreateRequest(val commitment: String)

@Serializable
internal data class WireHandoffCreated(val id: String, val expiresAt: JsonPrimitive? = null)

@Serializable
internal data class WireHandoffOffer(
    val id: String,
    val commitment: String,
    val deviceName: String = "",
    val status: String = "pending",
    val createdAt: JsonPrimitive? = null,
    val expiresAt: JsonPrimitive? = null,
)

@Serializable
internal data class WireHandoffList(val handoffs: List<WireHandoffOffer> = emptyList())

@Serializable
internal data class WireHandoffRespond(val publicKey: String, val nonce: String, val epoch: Long)

@Serializable
internal data class WireHandoffReveal(val publicKey: String, val nonce: String)

@Serializable
internal data class WireHandoffDeliver(val sealed: String)

/** `GET /me/e2ee/handoffs/{id}`; `cancelled` and `expired` carry only the status and the commitment. */
@Serializable
internal data class WireHandoffState(
    val status: String,
    val commitment: String = "",
    val responder: WireHandoffRespond? = null,
    val reveal: WireHandoffReveal? = null,
    val sealed: String? = null,
)

@Serializable
internal data class WireDisclosureRequest(val work: WireWork)

@Serializable
internal data class WireDisclosedHash(val hash: String)

@Serializable
public data class WireDisclosure(val work: WireWork, val disclosedAt: JsonPrimitive? = null)

@Serializable
internal data class WireDisclosureList(val disclosures: List<WireDisclosure> = emptyList())

// ---- sharing (P4) -------------------------------------------------------------------------------

@Serializable
public data class WireUserSummary(
    val id: String,
    val username: String,
    val following: Boolean = false,
    val followsYou: Boolean = false,
    val blocked: Boolean = false,
    val canShare: Boolean = false,
    val since: Long? = null,
)

@Serializable
internal data class WireUserList(val users: List<WireUserSummary> = emptyList())

@Serializable
public data class WireUserPage(
    val users: List<WireUserSummary> = emptyList(),
    val total: Int = 0,
    val offset: Int = 0,
    val limit: Int = 0,
)

@Serializable
internal data class WireSharingPreferences(val receiveFrom: String = "everyone")

@Serializable
internal data class WireShareRequest(val recipientId: String, val work: String, val message: String? = null)

@Serializable
public data class WireShareParty(val id: String, val username: String)

@Serializable
public data class WireShare(
    val id: String,
    val sender: WireShareParty,
    val recipient: WireShareParty,
    val work: WireWork,
    val message: String = "",
    val status: String = "pending",
    val createdAt: Long = 0,
    val respondedAt: Long? = null,
    val inLibrary: Boolean = false,
    /**
     * `accept` only: false for an E2EE account, where the server cannot write the library record
     * and the app adds the work itself (e2ee.md §10.8). A server without E2EE omits it.
     */
    val addedToLibrary: Boolean = true,
)

@Serializable
public data class WireSharePage(
    val shares: List<WireShare> = emptyList(),
    val total: Int = 0,
    val offset: Int = 0,
    val limit: Int = 0,
    val pending: Int = 0,
)

@Serializable
internal data class WireShareSummary(val pending: Int = 0)

// ---- reviews (P5) -------------------------------------------------------------------------------

@Serializable
public data class WireReview(
    val id: String,
    val author: WireShareParty,
    val rating: Int? = null,
    val body: String = "",
    val spoiler: Boolean = false,
    /** `visible` or `hidden`; hidden reviews are only returned to their author. */
    val status: String = "visible",
    val hiddenReason: String? = null,
    val helpful: Int = 0,
    val votedHelpful: Boolean = false,
    val replyCount: Int = 0,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val edited: Boolean = false,
    val mine: Boolean = false,
)

@Serializable
public data class WireReviewPage(
    val reviews: List<WireReview> = emptyList(),
    val total: Int = 0,
    val offset: Int = 0,
    val limit: Int = 0,
)

@Serializable
public data class WireRating(val average: Double? = null, val count: Int = 0)

@Serializable
public data class WireWorkPage(
    val work: WireWork,
    val rating: WireRating = WireRating(),
    val reviewCount: Int = 0,
    val myReview: WireReview? = null,
    val inLibrary: Boolean = false,
)

@Serializable
public data class WireReply(
    val id: String,
    val reviewId: String,
    val author: WireShareParty,
    val body: String = "",
    val status: String = "visible",
    val hiddenReason: String? = null,
    val createdAt: Long = 0,
    val mine: Boolean = false,
)

@Serializable
public data class WireReplyPage(
    val replies: List<WireReply> = emptyList(),
    val total: Int = 0,
    val offset: Int = 0,
    val limit: Int = 0,
)

@Serializable
public data class WireVote(val helpful: Int = 0, val votedHelpful: Boolean = false)

@Serializable
public data class WireReport(
    val id: String,
    val reason: String = "",
    val note: String = "",
    val status: String = "open",
    val createdAt: Long = 0,
)

@Serializable
internal data class WireReviewInput(val rating: Int? = null, val body: String = "", val spoiler: Boolean = false)

@Serializable
internal data class WireReplyInput(val body: String)

@Serializable
internal data class WireReportInput(val reason: String, val note: String? = null)

/**
 * An API failure with the server's stable error [code] (empty for transport failures). Its message
 * may be the server's own text, so logs carry only the status and the code.
 */
public open class SyncApiException(
    public val status: Int,
    public val code: String,
    message: String,
    public val retryAfterSeconds: Int? = null,
    cause: Throwable? = null,
    /** 410 only: the account's E2EE epoch the server reported, when it did. */
    public val epoch: Long? = null,
) : Exception(message, cause), QuotesExternalText {
    // The code comes from the server too: only codes this app knows are logged.
    override val loggableSummary: String
        get() = "SyncApiException(status=$status, code=${code.takeIf { it in LOGGABLE_CODES || it.matches(HTTP_CODE) } ?: "other"})"

    /** 410 only: the epoch of the account's last reset (e2ee.md §10.5), when the server said. */
    public var lastResetEpoch: Long? = null
        internal set

    /** 410 only: why the server says so (`floor`, `epoch_changed`, `pull_expired`); for the log, never for deciding anything. */
    public var reason: String? = null
        internal set

    public val isUnauthorized: Boolean get() = status == 401
    public val isResyncRequired: Boolean get() = status == 410 || code == "resync_required"

    /** 426: the server does not speak this app's API version, whatever error code its body carries. */
    public val isVersionIncompatible: Boolean get() = status == 426 || code == "unsupported_api_version"

    /** Network failures, timeouts, rate limits and server errors: the same request may work later. */
    public val isTransient: Boolean get() = status == 0 || status == 408 || status == 429 || status >= 500
}

/**
 * A clock on the wire, read leniently: a string is taken as it is (it may still not parse), anything else (a number, an object, a missing value) is "" (not a clock).
 * One damaged clock then makes its record unverified instead of failing the decoding of the whole page (ADR-0015 §11.21 item 6).
 */
internal object LenientClockSerializer : kotlinx.serialization.KSerializer<String> {
    override val descriptor: kotlinx.serialization.descriptors.SerialDescriptor =
        kotlinx.serialization.descriptors.PrimitiveSerialDescriptor("LenientClock", kotlinx.serialization.descriptors.PrimitiveKind.STRING)

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): String {
        val element = (decoder as? kotlinx.serialization.json.JsonDecoder)?.decodeJsonElement() ?: return decoder.decodeString()
        return if (element is JsonPrimitive && element.isString) element.content else ""
    }

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: String) = encoder.encodeString(value)
}

/** [LenientClockSerializer] for a clock that may be absent (`null` stays `null`). */
internal object LenientNullableClockSerializer : kotlinx.serialization.KSerializer<String?> {
    override val descriptor: kotlinx.serialization.descriptors.SerialDescriptor = LenientClockSerializer.descriptor.nullable

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): String? {
        val element = (decoder as? kotlinx.serialization.json.JsonDecoder)?.decodeJsonElement() ?: return decoder.decodeString()
        return when {
            element is kotlinx.serialization.json.JsonNull -> null
            element is JsonPrimitive && element.isString -> element.content
            else -> ""
        }
    }

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: String?) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value)
    }
}
