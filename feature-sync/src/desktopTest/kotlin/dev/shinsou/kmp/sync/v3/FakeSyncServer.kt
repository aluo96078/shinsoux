package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.sync.v3.e2ee.E2eeLimits
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import kotlinx.coroutines.runBlocking
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.KSerializer
import kotlin.time.Instant

/**
 * In-process stand-in for shinsou-server used by the unit tests: the same LWW merge as the real
 * server ([LwwMerge]), per-account seq numbers, token rotation and a tombstone floor for 410.
 */
internal class FakeSyncServer(val baseUrl: String = "http://127.0.0.1:8787") {
    /** Every authenticated request as `METHOD path` with the `Authorization` header it came with (a test asserts which server saw which token). */
    val authorizations: MutableList<Pair<String, String?>> = java.util.concurrent.CopyOnWriteArrayList()

    /** The access tokens this server issued (to tell its own tokens from another server's). */
    val issuedAccessTokens: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    private class Account(val id: String, val username: String, password: String?) {
        var seq = 0L
        var floor = 0L
        val records = LinkedHashMap<Pair<String, String>, Stored>()
        val works = HashMap<String, WireWork>()
        val devices = ArrayList<WireDevice>()

        /** device id -> the `installationId` it was claimed with (ADR-0015 §11.14.6; the server's `devices.installation_id`). */
        val installations = HashMap<String, String>()

        /** device id -> the `installationSecret` it was created with: only a request with the same secret claims the row (the server's contract). */
        val secrets = HashMap<String, String>()

        /** installation id -> the id of the device row that was signed out or deleted: such a row is never claimed again, a new one replaces it. */
        val revokedInstallations = HashMap<String, String>()

        // E2EE (e2ee.md §10)
        var encryption = "none"
        var epoch = 0L
        var keyring: Keyring? = null
        var keyringVersion = 0L
        var lastResetEpoch = 0L
        var lastResetSeq = 0L
        val prfCredentialIds = HashSet<String>()
        val handoffs = LinkedHashMap<String, Handoff>()
        val disclosures = LinkedHashMap<String, WireWork>()
        val shares = LinkedHashMap<String, WireShare>()
        val transitions = LinkedHashMap<String, StagedTransition>()

        // Passkeys (docs/spec/passkey.md)
        var password: String? = password
        val passkeys = ArrayList<WirePasskey>()
    }

    /** A hand-off code the "browser page" issued (`app_auth_codes`). */
    private class AppCode(
        val username: String,
        val intent: String,
        val challenge: String,
        val redirectUri: String,
        val device: WireDeviceInfo?,
        val sealedPrf: String?,
        val credentialId: String?,
    )

    /** A hand-off mailbox (e2ee.md §10.6): valid for 10 minutes; every judgement of expiry uses the same test clock. */
    private class Handoff(val id: String, val commitment: String, val deviceName: String, val ownerDeviceId: String, val createdAt: Long) {
        var status = "pending"
        var responderDeviceId: String? = null
        var responder: WireHandoffRespond? = null
        var reveal: WireHandoffReveal? = null
        var sealed: String? = null

        /** Set by a test that makes the mailbox expire at once (see [expireHandoffs]). */
        var forcedExpired = false
        val expiresAt: Long get() = createdAt + HANDOFF_TTL_MILLIS
        val unfinished: Boolean get() = status == "pending" || status == "responded" || status == "revealed"

        fun expired(now: Long): Boolean = forcedExpired || now >= expiresAt
    }

    /** A dishonest relay: what it answers to `GET /handoffs/{id}` and `GET /handoffs`, and ids it renames for the other device. */
    @Volatile var tamperHandoff: ((creator: Boolean, id: String, state: WireHandoffState) -> WireHandoffState)? = null
    @Volatile var tamperHandoffList: ((List<WireHandoffOffer>) -> List<WireHandoffOffer>)? = null
    val handoffAliases = HashMap<String, String>()

    /** A relay that does not drop the mailboxes when the account moves to another epoch. */
    @Volatile var keepHandoffs = false

    fun handoffIds(username: String): List<String> = accounts.getValue(username).handoffs.keys.toList()
    fun handoffStatus(username: String, id: String): String? = accounts.getValue(username).handoffs[id]?.status
    fun handoffSealed(username: String, id: String): String? = accounts.getValue(username).handoffs[id]?.sealed

    private class Stored(var state: RecordState, var seq: Long, var workHash: String?, var unitRemoteId: String?) {
        /** When the record last changed (the test clock): what `gcTombstones` ages by. */
        var at: Long = System.currentTimeMillis()
    }

    private val accounts = HashMap<String, Account>()
    private val accessTokens = HashMap<String, Pair<Account, String>>() // token -> account, device id
    private val tokenOwners = HashMap<String, Account>() // every access token ever issued, for the guard of an attempt that is refused
    private val refreshTokens = HashMap<String, Pair<Account, String>>()
    /**
     * Every refresh token that was exchanged, by the token that was presented: its child, when it happened and what has come of it. The server's rule
     * (ADR-0015 §11.15.4): the latest rotated generation presented again within [refreshGraceMillis], while its child was never used, once, is a retry (a
     * new pair, the lost child invalid, the device kept); a second presentation is `refresh_token_reused` with the device kept; an older generation, or
     * one past the grace period, revokes the device.
     */
    private class Rotation(val owner: Pair<Account, String>, val child: String, var access: String, val at: Long, val attemptHash: String? = null) {
        var childUsed = false
    }

    private val rotations = HashMap<String, Rotation>()
    private val rotationParent = HashMap<String, String>()

    /** The server supports refresh attempt identifiers (ADR-0015 §11.15.10): it says so in every `Tokens`; off, it is an old server that ignores the identifier. */
    @Volatile var attemptIdsSupported = true

    /** The `refreshAttemptId` of each refresh request (null when the body had none), in the same order as [refreshAttempts]. */
    val refreshAttemptIdsSeen: MutableList<String?> = java.util.concurrent.CopyOnWriteArrayList()

    /** The body of every refresh request, in order: what [deliverLate] hands to the server again. */
    private val refreshBodies: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** The error code of every refresh request the server refused with `refresh_retry_expired` or `refresh_token_reused`, in order. */
    val refreshCodes: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** How many requests [deliverLate] handed over, and what each was answered (`status code`), in order. */
    val lateDeliveries: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /**
     * A refresh request ([index]: the n-th, counting from 0; the last by default) arrives at the server again, [afterMillis] later (the server's clock moves on by
     * that much for good): a proxy that held it, or a request the app gave up on whose bytes were still on their way. The answer goes nowhere; it is recorded in
     * [lateDeliveries].
     */
    fun deliverLate(afterMillis: Long = 0L, index: Int = -1) {
        val body = refreshBodies.let { if (index < 0) it.last() else it[index] }
        val before = nowMillis
        nowMillis = { before() + afterMillis }
        val answer = runBlocking {
            HttpClient(engine).post("$baseUrl/api/v1/auth/refresh") {
                header("Shinsou-Api-Version", "1")
                setBody(TextContent(body, ContentType.Application.Json))
            }
        }
        lateDeliveries += "${answer.status.value} ${runBlocking { answer.bodyAsText() }.substringAfter("\"code\":\"", "").substringBefore('"')}"
    }

    /** `SHINSOU_REFRESH_GRACE` of the real server (60 s; 0 turns the grace period off). */
    @Volatile var refreshGraceMillis = 60_000L

    /** The next this-many refresh requests are applied and then their answer is lost (the connection fails): what a lost response is. */
    @Volatile var dropRefreshResponses = 0

    /** The next this-many refresh requests are refused with 429 before anything is processed (nothing rotates). */
    @Volatile var rateLimitRefreshes = 0

    /** The refresh requests, in order, by the token each one presented. */
    val refreshAttempts: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** The `installationSecret` of each refresh request (null when the body had none), in the same order as [refreshAttempts]. */
    val refreshSecrets: MutableList<String?> = java.util.concurrent.CopyOnWriteArrayList()
    private var counter = 0
    val requests: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList<String>()
    var nowMillis: () -> Long = { System.currentTimeMillis() }
    var failNextPushWith: Int? = null

    /** A push that carries a record with one of these keys is refused as a whole (`422 validation_failed`): the culprit has to be located by bisecting. */
    @Volatile var refusePushOfKeys: Set<String> = emptySet()

    /** The answers of a push echo keys with a replaced character (U+FFFD), as when the server cleaned an illegal one: only the order says which is which. */
    @Volatile var mangleResultKeys = false

    /** The next push is stored but answered with a 503, as if the response was lost on the way. */
    var loseNextPushResponse = false

    /** Fails the next pull from the beginning (since = 0) with this status. */
    var failNextFullPullWith: Int? = null

    /**
     * Runs as every push arrives, after the guard looked at it and before it is answered (an 401 from
     * [failNextPushWith] included), as if the user acted while the request was on the way.
     */
    var onPush: (() -> Unit)? = null

    /**
     * Runs as every push HTTP attempt arrives, before its token is looked at (so one that expires the
     * tokens here is answered 401) and after the guard and [pushAttempts] saw its body.
     */
    var onPushAttempt: (() -> Unit)? = null

    /** One HTTP attempt at a push, answered or not: its body, and whether its token was refused (401). */
    class PushAttempt(val request: WirePushRequest, var unauthorized: Boolean = false)

    /** Every push HTTP attempt in order, the ones answered 401 included. */
    val pushAttempts: MutableList<PushAttempt> = java.util.Collections.synchronizedList(mutableListOf())

    /**
     * Behaves as a server from before the `full` parameter and the `floor` of a page: it does not know the
     * parameter (the floor check stands for every page) and names no floor.
     */
    var legacyFloorServer = false

    /** Runs as every pull ([since] given) starts, as if the user acted while it was on the way. */
    var onPull: ((since: Long) -> Unit)? = null

    /**
     * Whether a repository URL may be on the account as a live record, as the device means it
     * (https, pinned to a publisher): set, it checks every repository record of every push when it
     * arrives (docs/architecture/0017 I2, I4) and notes what it finds in [repositoryViolations].
     */
    var repositoryGuard: ((url: String) -> Boolean)? = null

    /**
     * What [repositoryGuard] objected to, one line each; a test of repositories ends by asserting it is empty.
     * The guard looks at the repository URLs of the records, and at the ones a `package` record and a work
     * descriptor name too: none that may not leave the device may be in what is pushed.
     */
    /** Hosts no push may name (a name that resolves to the user's own network): any body that has one is a violation. */
    var deniedHosts: Set<String> = emptySet()

    val repositoryViolations: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** Every repository record a push carried, in order, as `url live|tombstone` (a retry after a 401 shows twice). */
    val repositoryPushes: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** Pulls from the beginning (since = 0) answered so far. */
    var fullPulls = 0

    /** Later pages of a download from the beginning (`full=1`, since above 0) answered so far, with or without a 410 floor in the way. */
    var fullDownloadPages = 0

    /** The size of every push body in UTF-8 bytes, in order; the real server refuses one over 1 MiB. */
    val pushBodyBytes: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf())

    /** Runs as a pull from the beginning starts, as if the user acted while it was on the way. */
    var onFullPull: (() -> Unit)? = null


    /**
     * Answers the next later page of a pull from the beginning with 410, as a purge between its pages
     * would; the pull from the beginning that follows goes through.
     */
    var goneOnNextFullPullPage = false
    private var inFullPull = false

    /** Kinds this "older" server does not know: each record of one is refused individually. */
    var unknownKinds: Set<String> = emptySet()
    var pushCount = 0
    var goneCount = 0

    /** The instance's E2EE policy (`features.e2ee`). */
    var e2eePolicy = WireE2eePolicy()

    /** Makes the "needs a recent re-authentication" endpoints answer `403 reauth_required`. */
    var requireReauth = false

    /** `features.passkeys` and `features.passwordless` of the instance. */
    var passkeysEnabled = true
    var passwordlessEnabled = true

    private val appCodes = HashMap<String, AppCode>()

    /** Devices (by server device id) that passed a passkey `reauth` hand-off. */
    val reauthedDevices: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    /** Every `/auth/app/token` exchange, as `intent code`: a repeat shows a code was tried twice. */
    val tokenExchanges: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** Every push body the server received, verbatim: what a network observer could read. */
    val pushBodies: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** The `Shinsou-E2EE-Epoch` of every push and pull, in order (`null` for a request without it). */
    val epochHeaders: MutableList<String?> = java.util.concurrent.CopyOnWriteArrayList()

    /** Pushes refused because they came without `Shinsou-E2EE-Epoch` for an account past epoch 0. */
    val missingEpochHeaders: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** Pushes and pulls refused with 409 `e2ee_state_mismatch` (nothing was written). */
    val stateMismatches: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** Whether the server honours the `Shinsou-E2EE-Epoch` precondition; false plays a server that does not know it (410 tells the devices). */
    @Volatile var checkEpochHeader = true

    /** Runs at the start of every push (before the state precondition): lets a test change the account "from another device". */
    @Volatile var beforePush: (() -> Unit)? = null

    /** Runs at the start of every request of the staged transition (start, source, records, commit), before its checks. */
    @Volatile var beforeTransition: (() -> Unit)? = null

    /** Runs when a staging upload arrives (before it is validated), with the index of this upload (0 for the first). */
    @Volatile var beforeStage: ((Int) -> Unit)? = null

    /** Runs when a commit arrives, before its checks (a commit being attempted: lets a test write "from another device"). */
    @Volatile var beforeCommit: (() -> Unit)? = null

    /** The next start is applied but answered with a 503, as if the response was lost on the way. */
    @Volatile var loseNextStartResponse = false

    /** The literal body a start answers with once it created the transition (a 2xx the client cannot decode). */
    @Volatile var rawStartBody: String? = null

    /** A work descriptor with this title is refused (422) by a rule the client does not know: it sinks the whole upload. */
    @Volatile var refuseWorkTitle: String? = null

    /** Work descriptors whose title starts with this are refused (422) by a rule the client does not know: many culprits in one upload. */
    @Volatile var refuseWorkTitlePrefix: String? = null

    /** The `fromEpoch` of every reset request that reached the server, in order. */
    val resetRequests: MutableList<Long> = java.util.concurrent.CopyOnWriteArrayList()

    /** The next start is lost before the server created anything (a 503 with nothing changed). */
    @Volatile var dropNextStart = false

    /** The next commit is applied but answered with a 503, as if the response was lost on the way. */
    @Volatile var loseNextCommitResponse = false

    /** Runs right after a commit was applied, before it answers (the answer may be lost: [loseNextCommitResponse]). */
    @Volatile var afterCommit: (() -> Unit)? = null

    /** The next [n] staging uploads answer 503 before the server looks at them. */
    @Volatile var failStageUploads = 0

    /** The next [n] requests of the staged transition (any of them) answer 503. */
    @Volatile var failTransitionRequests = 0

    /** The staging area's byte limit (`SHINSOU_E2EE_STAGING_MAX_BYTES`). */
    @Volatile var stagingMaxBytes = 1L shl 30

    /** Source reads, uploads, commits and aborts seen, by name (`source`, `stage`, `commit`, `abort`, `start`, `get`). */
    val transitionCalls: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** Every staging upload body, verbatim: what a network observer of the transition could read. */
    val stageBodies: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    private var stageUploads = 0

    /** Plays a server that does not say `lastResetEpoch` (status, results). */
    @Volatile var omitLastResetEpoch = false

    /** Runs at the start of every reset request. */
    @Volatile var beforeReset: (() -> Unit)? = null

    /** The literal body of `GET /me/e2ee` (instead of the account's state), for answers a real server must never give. */
    @Volatile var rawE2eeStatusBody: String? = null

    /** Runs (on the server thread) when an accept request arrives, before the server acts: lets a test change who is signed in. */
    @Volatile var onAccept: (() -> Unit)? = null

    /** The next accept request is answered 503 without the server acting (a lost request). */
    @Volatile var failNextAccept = false

    /** Every request of the staged transition is answered 503 (the server is unreachable for it). */
    @Volatile var transitionDown = false

    /** Runs at the start of every token refresh. */
    @Volatile var beforeRefresh: (() -> Unit)? = null

    /** Runs when a disclosure request (list, disclose, withdraw) arrives, before it is answered. */
    @Volatile var beforeDisclosures: (() -> Unit)? = null

    /** Runs when a device rename arrives, before it is applied. */
    @Volatile var beforeRename: (() -> Unit)? = null

    /** The literal body a successful commit or reset answers with (after the server applied it), for answers that do not match. */
    @Volatile var rawTransitionBody: String? = null

    /** An old (v1) server: no `/me/e2ee` endpoints (404) and no `features.e2ee`. */
    @Volatile var legacyServer = false

    /** The next [n] reads of `GET /me/e2ee` answer 503. */
    @Volatile var failE2eeStatusReads = 0

    /** What `GET /me/e2ee` reports as `encryption`, whatever the account is (a mode this client does not know). */
    @Volatile var reportedEncryption: String? = null

    /**
     * Runs at the start of every request (before the server acts), with its label `METHOD path`: lets a test change who is signed in,
     * or hold the request, at exactly the request it wants (`.../transitions/<id>/commit`, `GET /api/v1/me/e2ee`, ...).
     */
    @Volatile var onRequest: ((String) -> Unit)? = null

    /** Runs after the server acted on a request, before the answer is returned (the answer may then be lost: [loseResponse]). */
    @Volatile var onResponse: ((String) -> Unit)? = null

    /** A request for which this says true is applied, but its answer is a 503: the response was lost on the way. */
    @Volatile var loseResponse: ((String) -> Boolean)? = null

    /** The next this-many commits answer 503 without applying anything. */
    @Volatile var failNextCommits = 0

    /** A server from before `installationId`: it ignores the field, every sign-in makes a new device row. */
    @Volatile var ignoresInstallationId = false

    /** The next this-many `DELETE /devices/{id}` answer `409 conflict`: the target signed in again while the request ran. */
    @Volatile var deviceDeleteConflicts = 0

    /** The next push finds its session gone while it waited for the user's lock: 401, and the access tokens are dropped (the refresh token still works). */
    @Volatile var sessionLostInPush = false

    /** A server that answers a sign-in under one name with another account (and its userId). */
    val loginAliases: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()

    /** requests under `/api/v1/sync/` that came without `Shinsou-E2EE: 1`. */
    val syncRequestsWithoutHeader: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** Every record a pull handed out, as `kind:key@seq`, in order: a repeat means a change was pulled twice. */
    val pulledRecords: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
    var maxBatch = 0

    val engine = MockEngine { request -> handle(request) }
    /** Runs when a refresh request is on its way to the engine (after the client's own checks; a device that sleeps or a queue that stalls plays here, ADR-0015 §11.17.3). */
    @Volatile var beforeEngineRefresh: (() -> Unit)? = null

    fun client() = HttpClient(engine).also { client ->
        client.sendPipeline.intercept(io.ktor.client.request.HttpSendPipeline.State) {
            if (context.url.buildString().substringBefore('?').endsWith("/auth/refresh")) beforeEngineRefresh?.invoke()
        }
    }

    fun accountWork(username: String, hash: String): WireWork? = accounts[username]?.works?.get(hash)

    fun accountRecords(username: String): Map<Pair<String, String>, RecordState> =
        accounts.getValue(username).records.mapValues { it.value.state }

    /** The floor one above the newest `seq`: what a server has after it collected the newest tombstone (every cursor at or below the newest live row is refused). */
    /** The floor back at zero: every `since` is served again. */
    fun lowerFloorForTest(username: String = "alice") {
        accounts.getValue(username).floor = 0L
    }

    fun raiseFloorBeyondNewest(username: String) {
        val a = accounts.getValue(username)
        a.floor = a.seq + 1
    }

    /** A record whose field clock is not stated in the clear (the wire carries the field without one): [omitClockOf] names it (kind to key). */
    @Volatile var omitClockOf: Pair<String, String>? = null

    /** A record whose first field, removal register and removal floor carry a clock that is not a clock at all (a damaged or hostile server): kind to key. */
    @Volatile var garbleClocksOf: Pair<String, String>? = null

    fun raiseFloor(username: String) {
        val a = accounts.getValue(username)
        a.floor = a.seq
    }

    /**
     * Removes [key] entirely and raises the floor past every device's cursor in one step, as a
     * tombstone cleanup does: the next incremental pull or push answers 410.
     */
    fun purgeBehindFloor(username: String, kind: String, key: String) {
        val a = accounts.getValue(username)
        a.records.remove(kind to key)
        a.seq++
        a.floor = a.seq
    }

    /** Pretends another device removed the record (a tombstone with a fresh seq). */
    fun deleteRecord(username: String, kind: String, key: String, clock: String) {
        val a = accounts.getValue(username)
        val s = a.records[kind to key] ?: return
        a.seq++
        s.state = LwwMerge.merge(s.state, PushInput(deleted = DeletedRegister(true, clock)), Long.MAX_VALUE / 2).state!!
        s.seq = a.seq
        s.at = nowMillis()
    }

    /** Pretends another device (an older version, say) stored a live record with these [fields]. */
    fun putRecord(username: String, kind: String, key: String, fields: Map<String, kotlinx.serialization.json.JsonElement>, clock: String = "1:0:other") {
        val a = accounts.getValue(username)
        a.seq++
        val input = PushInput(fields = fields, clocks = fields.keys.associateWith { clock }, deleted = DeletedRegister(false, clock))
        val state = LwwMerge.merge(null, input, Long.MAX_VALUE / 2).state!!
        a.records[kind to key] = Stored(state, a.seq, null, null)
    }

    /** Pretends the account holds this exact state, a clear included (a record an older version left half done, say). */
    fun putState(username: String, kind: String, key: String, state: RecordState) {
        val a = accounts.getValue(username)
        a.seq++
        a.records[kind to key] = Stored(state, a.seq, null, null)
    }

    /**
     * Removes the record entirely, as tombstone cleanup does. The real server purges only tombstones
     * (sync-semantics section 7): a live record is never purged, so asking for it is a test that
     * describes something the server cannot do. Remove it first (a tombstone), then purge it.
     */
    fun purgeRecord(username: String, kind: String, key: String) {
        val records = accounts.getValue(username).records
        val held = records[kind to key]
        if (held != null && held.state.isLive) {
            throw AssertionError("purgeRecord($kind, $key): the server purges tombstones only; this record is live")
        }
        records.remove(kind to key)
    }

    /**
     * Removes the record entirely whether or not it is live: the server lost it. The ADR-0015 tests use this for an
     * account whose records went away without a tombstone (a reset by another device, a commit that left a record behind,
     * a server that lost data); [purgeRecord] stays strict for tombstone cleanup.
     */
    fun loseRecord(username: String, kind: String, key: String) {
        accounts.getValue(username).records.remove(kind to key)
    }

    /** Invalidates every access token so the next call must refresh. */
    fun expireAccessTokens() = accessTokens.clear()

    private fun MockRequestHandleScope.json(status: HttpStatusCode, body: String) = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )

    private fun <T> MockRequestHandleScope.ok(serializer: KSerializer<T>, value: T, status: HttpStatusCode = HttpStatusCode.OK) =
        json(status, SyncWireJson.encodeToString(serializer, value))

    private fun MockRequestHandleScope.error(status: HttpStatusCode, code: String, extra: String = "") =
        json(status, """{"error":{"code":"$code","message":"$code"$extra}}""")

    private fun MockRequestHandleScope.gone(account: Account) = json(
        HttpStatusCode.Gone,
        """{"error":{"code":"resync_required","message":"resync_required","epoch":${account.epoch},"lastResetEpoch":${account.lastResetEpoch}}}""",
    )

    private fun body(request: HttpRequestData): String = (request.body as? TextContent)?.text.orEmpty()

    private fun auth(request: HttpRequestData): Pair<Account, String>? =
        request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.let { accessTokens[it] }

    private val uuidFormat = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** `installationId` of a request's `device`: absent or ignored is null; present and not a UUID is a `400 bad_request` (ADR-0015 §11.14.6). */
    private fun installationOf(device: WireDeviceInfo?): Result<Pair<String, String?>?> {
        val id = device?.installationId?.takeUnless { ignoresInstallationId } ?: return Result.success(null)
        return when {
            !uuidFormat.matches(id) -> Result.failure(IllegalArgumentException("bad_request"))
            // A secret that is given but is not 43 base64url characters: 422. An id without a secret is a new installation, not an error.
            device.installationSecret != null && !secretFormat.matches(device.installationSecret) -> Result.failure(IllegalArgumentException("validation_failed"))
            else -> Result.success(id.lowercase() to device.installationSecret)
        }
    }

    private val secretFormat = Regex("^[A-Za-z0-9_-]{43}$")

    private fun installationFailure(failure: Throwable) =
        if (failure.message == "validation_failed") "validation_failed" else "bad_request"


    private fun dropTokensOf(deviceId: String) {
        accessTokens.entries.removeAll { it.value.second == deviceId }
        refreshTokens.entries.removeAll { it.value.second == deviceId }
    }

    /** Signed out or deleted: the row is gone from the list, its tokens die, and its installation id will never claim it again. */
    private fun revoke(account: Account, deviceId: String): Boolean {
        if (!account.devices.removeIf { it.id == deviceId }) return false
        account.installations.remove(deviceId)?.let { id ->
            account.revokedInstallations[id + "|" + account.secrets[deviceId].orEmpty()] = deviceId
        }
        account.secrets.remove(deviceId)
        // In the same step the device's staging transition is aborted and its staged data removed (the real server does it in the revoking transaction).
        // The transition stays as `aborted` (it is kept, not deleted); only its staged data goes.
        account.transitions.values.filter { it.deviceId == deviceId && it.state == "staging" }.forEach { close(it, "aborted") }
        dropTokensOf(deviceId)
        return true
    }

    private val deviceSessions = HashMap<String, String>()

    private fun session(account: Account, deviceName: String, platform: String, installation: Pair<String, String?>? = null) =
        run {
            counter++
            val installationId = installation?.first
            val secret = installation?.second
            val claimKey = installationId?.let { it + "|" + secret.orEmpty() }
            // The same installation signing in again takes its live device row over (same device id, new session, the old session's tokens end);
            // a row that was signed out or deleted is replaced by a new one together with its staged transitions; no installation id: always new.
            // Claimed only with the installation's secret (a missing or different one is a new device).
            val claimed = if (installationId == null || secret == null) {
                null
            } else {
                account.installations.entries.firstOrNull { it.value == installationId && account.secrets[it.key] == secret }
                    ?.key?.let { deviceId -> account.devices.firstOrNull { it.id == deviceId } }
            }
            if (claimed != null) dropTokensOf(claimed.id)
            if (claimKey != null && claimed == null && secret != null) {
                account.revokedInstallations.remove(claimKey)?.let { old -> account.transitions.values.removeIf { it.deviceId == old } }
            }
            val device = claimed ?: WireDevice(
                id = "00000000-0000-4000-8000-%012d".format(counter),
                // Generated by the server: nothing in it says which installation the row belongs to.
                syncDeviceId = platform + "-" + java.util.UUID.randomUUID().toString().replace("-", "").take(12),
                name = deviceName,
                platform = platform,
                current = true,
            ).also {
                account.devices += it
                installationId?.let { id ->
                    account.installations[it.id] = id
                    secret?.let { value -> account.secrets[it.id] = value }
                }
            }
            // Every sign-in is a session of its own (also a re-login of the same device row): what a cursor is bound to besides the device.
            deviceSessions[device.id] = "session-$counter"
            val access = "access-${counter}-0"
            val refresh = "refresh-${counter}-0"
            accessTokens[access] = account to device.id
            tokenOwners[access] = account
            refreshTokens[refresh] = account to device.id
            issuedAccessTokens += access
            WireSession(
                accessToken = access,
                accessTokenExpiresAt = nowMillis() + 15 * 60_000L,
                refreshToken = refresh,
                user = userOf(account),
                device = device,
                refreshGraceSeconds = graceSecondsOf(account to device.id),
                refreshAttemptIds = attemptIdsSupported.takeIf { it },
            )
        }

    private fun userOf(account: Account) = WireUser(
        id = account.id,
        username = account.username,
        encryption = account.encryption,
        epoch = account.epoch,
        hasPassword = account.password != null,
        passkeyCount = account.passkeys.size,
    )

    // ---- passkeys and the browser hand-off ------------------------------------------------------

    /** A passkey the account already has (as if added in the browser earlier). */
    fun addPasskey(username: String, name: String, credentialId: ByteArray, prfCapable: Boolean = true): WirePasskey {
        val account = accounts.getValue(username)
        counter++
        val passkey = WirePasskey(
            id = "00000000-0000-4000-9000-%012d".format(counter),
            credentialId = Base64Url.encode(credentialId),
            name = name,
            createdAt = nowMillis(),
            prfCapable = prfCapable,
        )
        account.passkeys += passkey
        return passkey
    }

    fun passkeys(username: String): List<WirePasskey> = accounts.getValue(username).passkeys.toList()

    fun hasPassword(username: String): Boolean = accounts.getValue(username).password != null

    /** An account the page created with a passkey only (`intent=register`). */
    fun createPasswordlessAccount(username: String) {
        accounts[username] = Account("account-$username", username, null)
    }

    /** What the browser page does at the end of a hand-off: store a code for the app to exchange. */
    @Suppress("LongParameterList")
    fun issueAppCode(
        username: String,
        intent: String,
        challenge: String,
        redirectUri: String,
        device: WireDeviceInfo? = null,
        sealedPrf: String? = null,
        credentialId: ByteArray? = null,
    ): String {
        counter++
        val code = "code-$counter"
        appCodes[code] = AppCode(username, intent, challenge, redirectUri, device, sealedPrf, credentialId?.let(Base64Url::encode))
        if (credentialId != null && sealedPrf != null) accounts.getValue(username).prfCredentialIds += Base64Url.encode(credentialId)
        return code
    }

    private fun MockRequestHandleScope.appToken(request: HttpRequestData): HttpResponseData {
        val req = SyncWireJson.decodeFromString(WireAppTokenRequest.serializer(), body(request))
        // A secret that is present but is not exactly 43 base64url characters (the empty string too): 422 before the code is consumed, so it can be tried again.
        if (req.installationSecret != null && !secretFormat.matches(req.installationSecret)) return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        tokenExchanges += req.code
        val code = appCodes[req.code] ?: return error(HttpStatusCode.BadRequest, "invalid_grant")
        val needsBearer = code.intent in setOf("enroll", "prf", "reauth")
        val bearer = auth(request)
        // No token: the code stays usable (docs/spec/passkey.md 10.3).
        if (needsBearer && bearer == null) return error(HttpStatusCode.Unauthorized, "unauthorized")
        appCodes.remove(req.code)
        val challenge = Base64Url.encode(Sha256.digest(req.codeVerifier.encodeToByteArray()))
        if (challenge != code.challenge || req.redirectUri != code.redirectUri) return error(HttpStatusCode.BadRequest, "invalid_grant")
        val account = accounts.getValue(code.username)
        if (needsBearer && bearer?.first !== account) return error(HttpStatusCode.BadRequest, "invalid_grant")
        return when (code.intent) {
            "login", "register" -> {
                val device = code.device?.copy(installationSecret = req.installationSecret)
                val installation = installationOf(device).getOrElse { return error(if (installationFailure(it) == "bad_request") HttpStatusCode.BadRequest else HttpStatusCode.UnprocessableEntity, installationFailure(it)) }
                val session = session(account, code.device?.name ?: "App", code.device?.platform ?: "desktop", installation)
                ok(
                    WireAppTokenResponse.serializer(),
                    WireAppTokenResponse(
                        intent = code.intent,
                        sealedPrf = code.sealedPrf,
                        credentialId = code.credentialId,
                        accessToken = session.accessToken,
                        accessTokenExpiresAt = session.accessTokenExpiresAt,
                        refreshToken = session.refreshToken,
                        user = session.user,
                        device = session.device,
                        refreshGraceSeconds = session.refreshGraceSeconds,
                        refreshAttemptIds = session.refreshAttemptIds,
                    ),
                )
            }
            "reauth" -> {
                reauthedDevices += bearer!!.second
                ok(WireAppTokenResponse.serializer(), WireAppTokenResponse("reauth", credentialId = code.credentialId, ok = true))
            }
            else -> ok(WireAppTokenResponse.serializer(), WireAppTokenResponse(code.intent, code.sealedPrf, code.credentialId))
        }
    }

    private fun MockRequestHandleScope.passkeyRoutes(request: HttpRequestData, path: String, account: Account): HttpResponseData? = when {
        path == "/api/v1/me" && request.method == HttpMethod.Get -> ok(WireUser.serializer(), userOf(account))
        path == "/api/v1/me/passkeys" && request.method == HttpMethod.Get ->
            ok(WirePasskeyList.serializer(), WirePasskeyList(account.passkeys.toList()))
        path.startsWith("/api/v1/me/passkeys/") -> {
            val index = account.passkeys.indexOfFirst { it.id == path.substringAfterLast('/') }
            when {
                index < 0 -> error(HttpStatusCode.NotFound, "not_found")
                request.method == HttpMethod.Patch -> {
                    val name = SyncWireJson.decodeFromString(WireRename.serializer(), body(request)).name
                    account.passkeys[index] = account.passkeys[index].copy(name = name)
                    ok(WirePasskey.serializer(), account.passkeys[index])
                }
                requireReauth -> error(HttpStatusCode.Forbidden, "reauth_required")
                account.passkeys.size == 1 && account.password == null -> error(HttpStatusCode.Conflict, "last_login_method")
                else -> {
                    val gone = account.passkeys.removeAt(index)
                    // The server drops the matching PRF wrap in the same transaction.
                    account.keyring?.let { ring ->
                        account.keyring = ring.copy(wraps = ring.wraps.filterNot { it.type == "prf" && it.id == gone.credentialId })
                        account.keyringVersion++
                    }
                    respond("", HttpStatusCode.NoContent)
                }
            }
        }
        path == "/api/v1/me/password" && request.method == HttpMethod.Put -> {
            val req = SyncWireJson.decodeFromString(WireSetPasswordRequest.serializer(), body(request))
            when {
                account.password != null && req.currentPassword != account.password -> error(HttpStatusCode.Unauthorized, "invalid_credentials")
                account.password == null && requireReauth -> error(HttpStatusCode.Forbidden, "reauth_required")
                else -> {
                    account.password = req.newPassword
                    respond("", HttpStatusCode.NoContent)
                }
            }
        }
        path == "/api/v1/me/password" && request.method == HttpMethod.Delete -> when {
            requireReauth -> error(HttpStatusCode.Forbidden, "reauth_required")
            account.passkeys.isEmpty() -> error(HttpStatusCode.Conflict, "last_login_method")
            else -> {
                account.password = null
                respond("", HttpStatusCode.NoContent)
            }
        }
        else -> null
    }

    private fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
        val label = "${request.method.value} ${request.url.encodedPath}"
        request.headers[HttpHeaders.Authorization]?.let { authorizations += label to it }
        onRequest?.invoke(label)
        val response = route(request)
        onResponse?.invoke(label)
        return if (loseResponse?.invoke(label) == true) error(HttpStatusCode.ServiceUnavailable, "internal") else response
    }

    private fun MockRequestHandleScope.route(request: HttpRequestData): HttpResponseData {
        val path = request.url.encodedPath
        requests += "${request.method.value} $path"
        require(request.headers["Shinsou-Api-Version"] == "1") { "Missing Shinsou-Api-Version header on $path" }
        return when {
            path == "/.well-known/shinsou" -> ok(
                WireInstance.serializer(),
                WireInstance(
                    name = "Fake",
                    description = "test",
                    registration = "open",
                    features = WireFeatures(e2ee = e2eePolicy.takeUnless { legacyServer }, passkeys = passkeysEnabled, passwordless = passwordlessEnabled),
                    authMethods = if (passkeysEnabled) listOf("password", "passkey") else listOf("password"),
                    appAuth = if (passkeysEnabled) WireAppAuth() else null,
                ),
            )
            path == "/api/v1/auth/register" && request.method == HttpMethod.Post -> {
                val req = SyncWireJson.decodeFromString(WireRegisterRequest.serializer(), body(request))
                if (accounts.containsKey(req.username)) return error(HttpStatusCode.Conflict, "username_taken")
                val installation = installationOf(req.device).getOrElse { return error(if (installationFailure(it) == "bad_request") HttpStatusCode.BadRequest else HttpStatusCode.UnprocessableEntity, installationFailure(it)) }
                val account = Account("account-${req.username}", req.username, req.password).also { accounts[req.username] = it }
                ok(WireSession.serializer(), session(account, req.device.name, req.device.platform, installation), HttpStatusCode.Created)
            }
            path == "/api/v1/auth/login" && request.method == HttpMethod.Post -> {
                val req = SyncWireJson.decodeFromString(WireLoginRequest.serializer(), body(request))
                val account = accounts[loginAliases[req.username] ?: req.username]?.takeIf { it.password != null && it.password == req.password }
                    ?: return error(HttpStatusCode.Unauthorized, "invalid_credentials")
                val installation = installationOf(req.device).getOrElse { return error(if (installationFailure(it) == "bad_request") HttpStatusCode.BadRequest else HttpStatusCode.UnprocessableEntity, installationFailure(it)) }
                ok(WireSession.serializer(), session(account, req.device.name, req.device.platform, installation))
            }
            path == "/api/v1/auth/app/token" && request.method == HttpMethod.Post -> appToken(request)
            path == "/api/v1/auth/refresh" -> {
                beforeRefresh?.invoke()
                refreshBodies += body(request)
                val refreshRequest = SyncWireJson.decodeFromString(WireRefreshRequest.serializer(), body(request))
                val token = refreshRequest.refreshToken
                refreshSecrets += refreshRequest.installationSecret
                refreshAttemptIdsSeen += refreshRequest.refreshAttemptId
                refreshAttempts += token
                // A secret that is present but not exactly 43 base64url characters (the empty string too): 422 before anything is judged.
                if (refreshRequest.installationSecret != null && !secretFormat.matches(refreshRequest.installationSecret)) {
                    return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
                }
                if (invalidRefreshes > 0) {
                    invalidRefreshes--
                    return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
                }
                if (rateLimitRefreshes > 0) {
                    rateLimitRefreshes--
                    return error(HttpStatusCode.TooManyRequests, "rate_limited")
                }
                val answer = refresh(token, refreshRequest.installationSecret, refreshRequest.refreshAttemptId)
                if (answer.statusCode == HttpStatusCode.OK && dropRefreshResponses > 0) {
                    dropRefreshResponses--
                    throw java.io.IOException("The refresh response was lost")
                }
                answer
            }
            else -> {
                if (path == "/api/v1/sync/push" && request.method == HttpMethod.Post) lookAtPushAttempt(request)
                val (account, deviceId) = auth(request) ?: return error(HttpStatusCode.Unauthorized, "unauthorized").also {
                    if (path == "/api/v1/sync/push") pushAttempts.last().unauthorized = true
                }
                authed(request, path, account, deviceId)
            }
        }
    }

    /** `refreshGraceSeconds` as the server says it: the configured period when the device has an installation secret, else 0 (nothing to repeat for). */
    private fun graceSecondsOf(owner: Pair<Account, String>): Int =
        if (refreshGraceMillis > 0 && owner.first.secrets[owner.second] != null) (refreshGraceMillis / 1000).toInt() else 0

    private fun attemptHashOf(id: String): String = Base64Url.encode(Sha256.digest(id.encodeToByteArray()))

    /** The sender is the installation that made the first request: a device with a secret needs it again; one without has nothing to compare. */
    private fun senderBound(owner: Pair<Account, String>, secret: String?): Boolean {
        val expected = owner.first.secrets[owner.second] ?: return true
        return secret == expected
    }

    private fun MockRequestHandleScope.refresh(token: String, secret: String?, attemptId: String?): HttpResponseData {
        val now = nowMillis()
        val current = refreshTokens[token]
        val rotation = rotations[token]
        return when {
            current != null -> {
                rotationParent[token]?.let { parent -> rotations[parent]?.childUsed = true }
                refreshTokens.remove(token)
                counter++
                val access = "access-$counter"
                val refresh = "refresh-$counter"
                accessTokens[access] = current
                tokenOwners[access] = current.first
                refreshTokens[refresh] = current
                // A device that has an installation secret hash: the identifier is recorded only when the first rotation carried the right secret (passkey.md §16).
                rotations[token] = Rotation(current, refresh, access, now, attemptId?.takeIf { senderBound(current, secret) }?.let(::attemptHashOf))
                rotationParent[refresh] = token
                ok(WireTokens.serializer(), WireTokens(access, now + 15 * 60_000L, refresh, graceSecondsOf(current), attemptIdsSupported.takeIf { it }))
            }
            rotation == null -> error(HttpStatusCode.Unauthorized, "unauthorized")
            // The grace period (idempotent): the same child again with a new access token, as often as asked, while the child is unused and the time is not up.
            refreshGraceMillis > 0 && !rotation.childUsed && now - rotation.at <= refreshGraceMillis && graceSecondsOf(rotation.owner) > 0 &&
                secret != null && secret == rotation.owner.first.secrets[rotation.owner.second] -> {
                counter++
                val access = "access-$counter"
                accessTokens[access] = rotation.owner
                tokenOwners[access] = rotation.owner.first
                rotation.access = access
                ok(WireTokens.serializer(), WireTokens(access, now + 15 * 60_000L, rotation.child, graceSecondsOf(rotation.owner), attemptIdsSupported.takeIf { it }))
            }
            // The same attempt identifier from the same installation, too late (or after the child was used): refused, nothing issued, the device kept
            // (§11.15.10). Without the identifier, with another one, or without the installation's secret (when the device has one) it is a reuse.
            attemptIdsSupported && attemptId != null && attemptHashOf(attemptId) == rotation.attemptHash && senderBound(rotation.owner, secret) -> {
                refreshCodes += "refresh_retry_expired"
                error(HttpStatusCode.Unauthorized, "refresh_retry_expired")
            }
            else -> {
                // The child was used, the grace period is over, or the repeat does not carry the installation's secret (missing, null, not the device's, or the
                // device has none): an ordinary reuse, the device is revoked.
                revoke(rotation.owner.first, rotation.owner.second)
                refreshCodes += "refresh_token_reused"
                error(HttpStatusCode.Unauthorized, "refresh_token_reused")
            }
        }
    }

    private fun MockRequestHandleScope.authed(request: HttpRequestData, path: String, account: Account, deviceId: String): HttpResponseData {
        if (path == "/api/v1/sync/push") beforePush?.invoke()
        if (path.startsWith("/api/v1/sync/")) {
            val hasHeader = request.headers["Shinsou-E2EE"] == "1"
            if (!hasHeader) syncRequestsWithoutHeader += path
            if (account.encryption != "none" && !hasHeader) return error(HttpStatusCode.Conflict, "e2ee_client_required")
            // A plaintext account waiting for encryption neither reads nor writes: the transition's source endpoint serves its data.
            if (account.encryption == "none" && e2eePolicy.mode == "required" && (path == "/api/v1/sync/push" || path == "/api/v1/sync/changes")) {
                return error(HttpStatusCode.Conflict, "e2ee_setup_required")
            }
            if (path == "/api/v1/sync/push" && account.epoch > 0 && request.headers["Shinsou-E2EE-Epoch"] == null) {
                // Before the body is decoded: a push of an account past epoch 0 must say which state it encrypts under.
                missingEpochHeaders += path
                stateMismatches += "missing"
                return error(HttpStatusCode.Conflict, "e2ee_state_mismatch", ""","encryption":"${account.encryption}","epoch":${account.epoch}""")
            }
            if (path == "/api/v1/sync/push" || path == "/api/v1/sync/changes") {
                val state = request.headers["Shinsou-E2EE-Epoch"]
                epochHeaders += state
                if (checkEpochHeader && state != null && state != "${account.encryption}:${account.epoch}") {
                    stateMismatches += state
                    return error(HttpStatusCode.Conflict, "e2ee_state_mismatch", ""","encryption":"${account.encryption}","epoch":${account.epoch}""")
                }
            }
        }
        return authedRoutes(request, path, account, deviceId)
    }

    private fun MockRequestHandleScope.authedRoutes(request: HttpRequestData, path: String, account: Account, deviceId: String): HttpResponseData =
        when {
            // Only the caller's own session ends (every token still valid is the device's current session's: a re-login drops the old ones).
            path == "/api/v1/auth/logout" -> {
                revoke(account, deviceId)
                respond("", HttpStatusCode.NoContent)
            }
            path == "/api/v1/devices" && request.method == HttpMethod.Get -> ok(
                WireDevices.serializer(),
                WireDevices(account.devices.map { it.copy(current = it.id == deviceId) }),
            )
            path.startsWith("/api/v1/devices/") && request.method == HttpMethod.Patch -> {
                beforeRename?.invoke()
                val id = path.substringAfterLast('/')
                val name = SyncWireJson.decodeFromString(WireRename.serializer(), body(request)).name
                val index = account.devices.indexOfFirst { it.id == id }
                if (index < 0) return error(HttpStatusCode.NotFound, "not_found")
                account.devices[index] = account.devices[index].copy(name = name)
                ok(WireDevice.serializer(), account.devices[index].copy(current = id == deviceId))
            }
            path.startsWith("/api/v1/devices/") && request.method == HttpMethod.Delete -> {
                val id = path.substringAfterLast('/')
                if (deviceDeleteConflicts > 0) {
                    deviceDeleteConflicts--
                    return error(HttpStatusCode.Conflict, "conflict")
                }
                if (!revoke(account, id)) return error(HttpStatusCode.NotFound, "not_found")
                respond("", HttpStatusCode.NoContent)
            }
            path == "/api/v1/sync/push" -> push(request, account)
            path == "/api/v1/sync/changes" -> changes(request, account, deviceId)
            path.startsWith("/api/v1/me/e2ee") -> if (legacyServer) error(HttpStatusCode.NotFound, "not_found") else e2ee(request, path, account, deviceId)
            path == "/api/v1/me" || path.startsWith("/api/v1/me/passkeys") || path == "/api/v1/me/password" ->
                passkeyRoutes(request, path, account) ?: error(HttpStatusCode.NotFound, "not_found")
            path == "/api/v1/works/disclose" || path.startsWith("/api/v1/me/disclosures") -> disclosures(request, path, account)
            path == "/api/v1/shares" && request.method == HttpMethod.Post -> createShare(request, account)
            path.startsWith("/api/v1/shares/") && path.endsWith("/accept") -> acceptShare(request, path, account)
            else -> error(HttpStatusCode.NotFound, "not_found")
        }

    /** Every attempt at a push is looked at as it arrives, before its token is: the guard, the record of it, and the hook. */
    private fun lookAtPushAttempt(request: HttpRequestData) {
        val req = SyncWireJson.decodeFromString(WirePushRequest.serializer(), body(request))
        pushAttempts += PushAttempt(req)
        val text = body(request)
        deniedHosts.filter { it in text }.forEach { repositoryViolations += "$it: a push names a host that resolves to the user's own network" }
        request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.let { tokenOwners[it] }?.let { guardRepositoryRecords(it, req) }
        onPushAttempt?.invoke()
    }

    private fun MockRequestHandleScope.push(request: HttpRequestData, account: Account): HttpResponseData {
        pushCount++
        if (sessionLostInPush) {
            sessionLostInPush = false
            accessTokens.clear()
            return error(HttpStatusCode.Unauthorized, "unauthorized")
        }
        val text = body(request)
        pushBodyBytes += text.encodeToByteArray().size
        if (pushBodyBytes.last() > MAX_BODY_BYTES) return error(HttpStatusCode.PayloadTooLarge, "payload_too_large")
        onPush?.invoke()
        failNextPushWith?.let { status ->
            failNextPushWith = null
            return error(HttpStatusCode.fromValue(status), "internal")
        }
        pushBodies += body(request)
        val req = SyncWireJson.decodeFromString(WirePushRequest.serializer(), body(request))
        if (req.since != 0L && req.since < account.floor) return gone(account).also { goneCount++ }
        maxBatch = maxOf(maxBatch, req.records.size)
        if (req.records.any { it.key in refusePushOfKeys }) return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        for (work in req.works) {
            // Mirror the real server's descriptor validation (work-key.md §5).
            val key = runCatching { WorkKey(work.keyVersion, work.packageId, work.sourceId, work.remoteId) }.getOrNull()
            if (key == null || key.hash != work.hash || work.title.isBlank() || work.title.length > 512 ||
                (work.coverUrl != null && !work.coverUrl.startsWith("https://"))
            ) {
                return error(HttpStatusCode.UnprocessableEntity, "invalid_work_key")
            }
            // The real server keeps what it knows about the source when a descriptor omits it.
            val known = account.works[work.hash]
            account.works[work.hash] = work.copy(
                language = work.language ?: known?.language,
                sourceName = work.sourceName ?: known?.sourceName,
                repositoryUrl = work.repositoryUrl ?: known?.repositoryUrl,
            )
        }
        val encrypted = account.encryption != "none"
        val blinded = account.encryption == E2eeMode.Blinded.wire
        for (record in req.records) {
            if (record.kind == SyncKinds.UNIT && !blinded) {
                val work = account.works[record.work] ?: continue
                val expected = WorkKey(1, work.packageId, work.sourceId, work.remoteId).unitHash(record.unitRemoteId.orEmpty())
                if (expected != record.key) return error(HttpStatusCode.UnprocessableEntity, "invalid_key")
            }
        }
        val results = req.records.map { record ->
            val id = record.kind to record.key
            if (record.kind in unknownKinds) return@map WirePushResult(record.kind, record.key, "rejected:invalid_record")
            if (encrypted) e2eeViolation(account, record, req.works.isNotEmpty())?.let {
                return@map WirePushResult(record.kind, record.key, "rejected:$it")
            }
            // A number whose expansion is absurdly long (`1e20000`) is refused as an invalid record, like the service does (pushes and staging).
            if (record.fields.orEmpty().values.any(::hugeNumber)) return@map WirePushResult(record.kind, record.key, "rejected:invalid_record")
            val input = PushInput(
                fields = record.fields?.toMap().orEmpty(),
                clocks = record.clocks.orEmpty(),
                deleted = record.deleted?.let { DeletedRegister(it.value, it.clock) },
            )
            val workHash = if (blinded) null else record.work ?: record.key.takeIf { SyncKinds.needsWork(record.kind, it) }
            if (workHash != null && workHash !in account.works) {
                return@map WirePushResult(record.kind, record.key, "rejected:unknown_work")
            }
            val existing = account.records[id]
            val fieldsLimit = if (encrypted) E2eeLimits.MAX_ENCRYPTED_FIELDS_BYTES else SyncFieldsBudget.SERVER_MAX_BYTES
            when (val outcome = LwwMerge.merge(existing?.state, input, nowMillis(), fieldsLimit)) {
                is MergeOutcome.Rejected -> WirePushResult(record.kind, record.key, outcome.wire)
                is MergeOutcome.Unchanged -> WirePushResult(
                    record.kind, record.key, "unchanged",
                    existing?.let { wire(account, id, it) },
                )
                is MergeOutcome.Applied -> {
                    // e2ee.md K2: a live blinded record without its `ident` is refused.
                    if (blinded && outcome.state.isLive && "ident" !in outcome.state.fields) {
                        return@map WirePushResult(record.kind, record.key, "rejected:e2ee_key")
                    }
                    account.seq++
                    val stored = existing ?: Stored(outcome.state, account.seq, workHash, record.unitRemoteId).also { account.records[id] = it }
                    stored.state = outcome.state
                    stored.seq = account.seq
                    if (record.unitRemoteId != null) stored.unitRemoteId = record.unitRemoteId
                    WirePushResult(record.kind, record.key, "applied", wire(account, id, stored, damaged = damageReceipts))
                }
            }
        }
        if (loseNextPushResponse) {
            loseNextPushResponse = false
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        val answered = if (mangleResultKeys) results.map { it.copy(key = it.key + "\uFFFD") } else results
        return ok(WirePushResponse.serializer(), WirePushResponse(answered, account.seq))
    }

    private val GARBLED_CLOCK = "0123:x:not a clock"

    /** [garbleClocksOf] names this record (the key `*` matches every record of the kind). */
    private fun isGarbled(id: Pair<String, String>): Boolean = garbleClocksOf?.let { it.first == id.first && (it.second == "*" || it.second == id.second) } == true

    /** The receipts of a push carry the damaged clocks too ([garbleClocksOf]). */
    @Volatile var damageReceipts = false

    /** The next this-many refresh requests are refused with 422 before anything is processed. */
    @Volatile var invalidRefreshes = 0

    /**
     * What a repository record in a push may be (docs/architecture/0017): a live one is whole (I4) and of
     * a repository [repositoryGuard] allows; anything else is a bare removal (I2) of a record the account
     * holds live. Both are checked as the push arrives, whatever the server then does with it.
     */
    private fun guardRepositoryRecords(account: Account, req: WirePushRequest) {
        val allowed = repositoryGuard
        // A push the floor refuses (410) merges nothing: a removal in it is not one of a record the account lacks.
        val refused = req.since != 0L && req.since < account.floor
        for (record in req.records.filter { it.kind == SyncKinds.REPOSITORY }) {
            val live = record.deleted?.value == false
            repositoryPushes += "${record.key} ${if (live) "live" else "tombstone"}"
            if (allowed == null) continue
            val found = when {
                record.deleted == null -> "no deleted mark"
                live -> liveRepositoryProblem(record, allowed(record.key))
                // A blinded removal keeps its sealed ident (docs/architecture/0017 §9.36); nothing else.
                record.fields.orEmpty().keys.any { it != SyncCipher.IDENT_FIELD } || record.clocks.orEmpty().keys.any { it != SyncCipher.IDENT_FIELD } ->
                    "a removal that carries fields ${record.fields?.keys}"
                !refused && account.records[SyncKinds.REPOSITORY to record.key]?.state?.isLive != true ->
                    "a removal of a record the account does not hold live"
                else -> null
            }
            found?.let { repositoryViolations += "${record.key}: $it" }
        }
        if (allowed != null) guardRepositoryUrls(req, allowed)
    }

    /** No repository URL that may not leave the device is in a work descriptor or a `package` record. */
    private fun guardRepositoryUrls(req: WirePushRequest, allowed: (String) -> Boolean) {
        fun check(where: String, url: String?) {
            if (url != null && !(isSyncableRepositoryUrl(url) && allowed(url))) repositoryViolations += "$url: a repository that may not leave the device, named by $where"
        }
        req.works.forEach { check("a work descriptor", it.repositoryUrl) }
        req.records.filter { it.kind == SyncKinds.PACKAGE }.forEach { record ->
            check("the package ${record.key}", (record.fields?.get("repositoryUrl") as? kotlinx.serialization.json.JsonPrimitive)?.content)
        }
    }

    private fun liveRepositoryProblem(record: WirePushRecord, allowed: Boolean): String? {
        val names = record.fields?.keys.orEmpty()
        val url = (record.fields?.get("url") as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
        return when {
            !allowed || !isSyncableRepositoryUrl(record.key) -> "a live record of a repository that may not leave the device"
            names != setOf("url", "name", "trustedPublishers") || record.clocks?.keys != names -> "a live record that is not whole: $names"
            url != record.key -> "a live record whose url field is ${record.fields?.get("url")}, not its key"
            else -> null
        }
    }

    private fun wire(account: Account, id: Pair<String, String>, s: Stored, damaged: Boolean = false) = WireRecord(
        kind = id.first,
        key = id.second,
        seq = s.seq,
        work = s.workHash?.let { account.works[it] },
        unitRemoteId = s.unitRemoteId,
        fields = JsonObject(s.state.fields.mapValues { it.value.value }),
        clocks = s.state.fields.mapValues { it.value.clock }.let { all ->
            when {
                id == omitClockOf -> if (damaged) all - all.keys.first() else all
                isGarbled(id) -> if (!damaged) all else all.entries.withIndex().associate { (i, e) -> e.key to (if (i == 0) GARBLED_CLOCK else e.value) }
                else -> all
            }
        },
        deleted = s.state.deleted?.let { WireDeleted(it.value, if (damaged && isGarbled(id)) GARBLED_CLOCK else it.clock) },
        cleared = s.state.cleared?.let { if (damaged && isGarbled(id)) GARBLED_CLOCK else it },
    )

    /** Claims of a full-pull cursor (ADR-0015 §11.16.2): the user, device and session it was issued to, the account state, the snapshot bound and the next since. */
    @kotlinx.serialization.Serializable
    private class CursorClaims(
        val user: String, val device: String, val session: String, val epoch: Long, val lastReset: Long,
        val startSeq: Long, val since: Long, val startedAt: Long, val expiresAt: Long,
    )

    private val cursorKey = "test-signing-key".encodeToByteArray()

    private fun mac(payload: String): String = Base64Url.encode(
        javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(cursorKey, "HmacSHA256")) }.doFinal(payload.encodeToByteArray()),
    )

    private fun signCursor(claims: CursorClaims): String {
        val payload = Base64Url.encode(SyncWireJson.encodeToString(CursorClaims.serializer(), claims).encodeToByteArray())
        return "$payload.${mac(payload)}"
    }

    private fun verifyCursor(text: String): CursorClaims? {
        val parts = text.split('.')
        if (parts.size != 2 || mac(parts[0]) != parts[1]) return null
        return runCatching { SyncWireJson.decodeFromString(CursorClaims.serializer(), Base64Url.decode(parts[0])!!.decodeToString()) }.getOrNull()
    }

    /** Runs before every `/sync/changes` page (with its `since`): a test writes as another device or collects tombstones here. */
    @Volatile var beforePage: ((Long) -> Unit)? = null

    /** A smaller page than the client asks for (a test that needs several pages out of a few records). */
    @Volatile var pageLimit = Int.MAX_VALUE

    /** An old server: no snapshot bound, no `pullCheckpoint`, a cursor bound to the epoch alone (not to the next since). */
    @Volatile var legacyFullPull = false

    /** Every `/sync/changes` request as `since=<n> pull=<cursor or ->`. */
    val pullRequests: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** The 410 answers by their `reason`, in order. */
    val goneReasons: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** The newest cursor the server issued. */
    @Volatile var lastPullCursor: String? = null

    /** Whether the server has a signing key at all (without one it neither issues nor accepts cursors). */
    @Volatile var pullCursorsEnabled = true

    private fun sessionOf(deviceId: String): String = deviceSessions[deviceId] ?: deviceId

    private fun MockRequestHandleScope.goneBecause(account: Account, reason: String): HttpResponseData {
        goneCount++
        goneReasons += reason
        // An old server's 410 carries no epoch.
        if (legacyFullPull) return json(HttpStatusCode.Gone, """{"error":{"code":"resync_required","message":"resync_required"}}""")
        return json(
            HttpStatusCode.Gone,
            """{"error":{"code":"resync_required","message":"resync_required","reason":"$reason","epoch":${account.epoch},"lastResetEpoch":${account.lastResetEpoch}}}""",
        )
    }

    /** The account's `sync_seq` (what a snapshot started now would use as its checkpoint). */
    fun checkpointForTest(username: String = "alice"): Long = accounts.getValue(username).seq

    /** The account's floor (the lowest `since` a request may carry without a cursor). */
    fun floorForTest(username: String = "alice"): Long = accounts.getValue(username).floor

    /** The `seq` of one record. */
    fun recordSeqForTest(username: String, key: Pair<String, String>): Long = accounts.getValue(username).records.getValue(key).seq

    /** The highest `seq` of any record the account holds. */
    fun newestRecordSeqForTest(username: String = "alice"): Long = accounts.getValue(username).records.values.maxOfOrNull { it.seq } ?: 0L

    /** Removes the tombstones that are at least [olderThanMillis] old and raises the floor to the newest of them, as the server's `GCTombstones` does. */
    fun gcTombstones(username: String, olderThanMillis: Long) {
        val a = accounts.getValue(username)
        val cutoff = nowMillis() - olderThanMillis
        val gone = a.records.entries.filter { it.value.state.deleted?.value == true && it.value.at <= cutoff }
        gone.forEach { a.records.remove(it.key) }
        gone.maxOfOrNull { it.value.seq }?.let { a.floor = maxOf(a.floor, it) }
    }

    private fun MockRequestHandleScope.changes(request: HttpRequestData, account: Account, deviceId: String): HttpResponseData {
        val since = request.url.parameters["since"]!!.toLong()
        onPull?.invoke(since)
        val limit = minOf(request.url.parameters["limit"]?.toInt() ?: 500, pageLimit)
        val offered = request.url.parameters["pull"]
        pullRequests += "since=$since pull=${offered ?: "-"}"
        beforePage?.invoke(since)
        // full=1: a page of a download from the beginning, which a floor above its start does not cut short (docs/architecture/0017).
        val fullDownload = request.url.parameters["full"] == "1" && !legacyFloorServer
        if (fullDownload && since != 0L) fullDownloadPages++
        if (since != 0L && inFullPull && goneOnNextFullPullPage) {
            goneOnNextFullPullPage = false
            inFullPull = false
            return goneBecause(account, "floor")
        }
        if (since == 0L) {
            failNextFullPullWith?.let { status ->
                failNextFullPullWith = null
                return error(HttpStatusCode.fromValue(status), "internal")
            }
            fullPulls++
            onFullPull?.invoke()
        }
        val now = nowMillis()
        var claims: CursorClaims? = null
        when {
            offered != null && (since == 0L || !pullCursorsEnabled) -> return error(HttpStatusCode.BadRequest, "pull_cursor_invalid")
            offered != null -> {
                val c = verifyCursor(offered)
                if (c == null || c.user != account.id || c.device != deviceId || c.session != sessionOf(deviceId) || (!legacyFullPull && c.since != since)) {
                    return error(HttpStatusCode.BadRequest, "pull_cursor_invalid")
                }
                if (c.epoch != account.epoch || c.lastReset != account.lastResetEpoch) return goneBecause(account, "epoch_changed")
                if (now >= c.expiresAt) return goneBecause(account, "pull_expired")
                claims = c
            }
            since > 0 && since < account.floor && !fullDownload -> return goneBecause(account, "floor")
        }
        val full = since == 0L || claims != null
        // A snapshot page reads only `since < seq <= startSeq`; an ordinary page reads everything newer (an old server has no bound).
        val startSeq = when {
            legacyFullPull || !full -> account.seq
            claims != null -> claims.startSeq
            else -> account.seq
        }
        val page = account.records.entries.filter { it.value.seq > since && it.value.seq <= startSeq }.sortedBy { it.value.seq }
        val slice = page.take(limit)
        inFullPull = (since == 0L || inFullPull) && page.size > limit
        slice.forEach { pulledRecords += "${it.key.first}:${it.key.second}@${it.value.seq}" }
        val hasMore = page.size > limit
        val next = if (hasMore || legacyFullPull || !full) slice.lastOrNull()?.value?.seq ?: since else startSeq
        val started = claims?.startedAt ?: now
        val issued = when {
            !pullCursorsEnabled || !full -> null
            legacyFullPull -> signCursor(CursorClaims(account.id, deviceId, sessionOf(deviceId), account.epoch, account.lastResetEpoch, startSeq, 0L, started, now + PULL_CURSOR_MILLIS))
            hasMore -> signCursor(
                CursorClaims(
                    account.id, deviceId, sessionOf(deviceId), account.epoch, account.lastResetEpoch, startSeq, next, started,
                    minOf(started + PULL_TOTAL_MILLIS, now + PULL_CURSOR_MILLIS),
                ),
            )
            else -> null
        }
        issued?.let { lastPullCursor = it }
        return ok(
            WireChanges.serializer(),
            WireChanges(
                records = slice.map { wire(account, it.key, it.value, damaged = true) },
                nextSince = next,
                hasMore = hasMore,
                seq = account.seq,
                pullCursor = issued,
                pullCheckpoint = if (full && !hasMore && !legacyFullPull) startSeq else null,
                floor = account.floor.takeUnless { legacyFloorServer },
            ),
        )
    }

    // ---- E2EE (e2ee.md §9, §10) ---------------------------------------------------------------

    /** Validation of a push record for an encrypted account (§9); null when the record may be stored. */
    private fun e2eeViolation(account: Account, record: WirePushRecord, worksSent: Boolean): String? {
        val blinded = account.encryption == E2eeMode.Blinded.wire
        if (blinded && (worksSent || !BLIND_KEY.matches(record.key) || record.work != null || record.unitRemoteId != null)) {
            return "e2ee_key"
        }
        for (value in record.fields.orEmpty().values) {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return "e2ee_plaintext"
            val match = ENVELOPE.matchEntire(text) ?: return "e2ee_plaintext"
            if (match.groupValues[1].toLong() != account.epoch) return "e2ee_epoch"
        }
        return null
    }

    fun encryption(username: String): String = accounts.getValue(username).encryption

    fun epoch(username: String): Long = accounts.getValue(username).epoch

    fun keyring(username: String): Keyring? = accounts.getValue(username).keyring

    /** Replaces the stored keyring as is (a test builds one the app itself would never produce). */
    fun replaceKeyring(username: String, keyring: Keyring) {
        val account = accounts.getValue(username)
        account.keyring = keyring
        account.keyringVersion++
    }

    fun keyringVersion(username: String): Long = accounts.getValue(username).keyringVersion

    fun registerPrfCredential(username: String, credentialId: ByteArray) {
        accounts.getValue(username).prfCredentialIds += Base64Url.encode(credentialId)
    }

    /** The server accepted the share without the app hearing about it. */
    fun acceptDirectly(username: String, id: String) {
        val account = accounts.getValue(username)
        val share = account.shares.getValue(id)
        val encrypted = account.encryption != "none"
        account.shares[id] = share.copy(status = "accepted", addedToLibrary = !encrypted, inLibrary = !encrypted)
    }

    /** Expires every handoff request, as if their 10 minutes had passed. */
    fun expireHandoffs(username: String) = accounts.getValue(username).handoffs.values.forEach { it.forcedExpired = true }

    fun disclosedHashes(username: String): Set<String> = accounts.getValue(username).disclosures.keys

    /** An incoming share for [username]. */
    fun addShare(username: String, id: String, work: WireWork) {
        val account = accounts.getValue(username)
        account.shares[id] = WireShare(
            id = id,
            sender = WireShareParty("other", "other"),
            recipient = WireShareParty(account.id, username),
            work = work,
        )
    }

    /** Another device switches the account's encryption (the data is wiped, as the real transition does); the keyring is a stand-in nobody can open. */
    fun forceEncryption(username: String, to: String) {
        val account = accounts.getValue(username)
        val epoch = account.epoch + 1
        val keyring = if (to == "none") null else Keyring(epoch = epoch, mode = to, check = Base64Url.encode(ByteArray(16)), wraps = emptyList())
        wipe(account, to, keyring)
        // The data is gone, not copied: to the devices this is what a reset is.
        account.lastResetEpoch = account.epoch
        account.lastResetSeq = account.seq
    }

    /** The account's sync sequence number, as the server counts it. */
    fun seq(username: String): Long = accounts.getValue(username).seq

    /** Stores a plaintext record another device pushed (a new `seq`), for an account that is not encrypted. */
    fun injectPlainRecord(username: String, kind: String, key: String, work: WireWork?, fields: Map<String, JsonElement>, clock: String) {
        val account = accounts.getValue(username)
        check(account.encryption == "none") { "injectPlainRecord is for plaintext accounts" }
        work?.let { account.works[it.hash] = it }
        account.seq++
        val state = RecordState(
            fields = fields.mapValues { FieldState(it.value, clock) },
            deleted = DeletedRegister(false, clock),
        )
        account.records[kind to key] = Stored(state, account.seq, work?.hash ?: key.takeIf { SyncKinds.needsWork(kind, it) }, null)
    }

    /** Every stored field value of an encrypted account must be an envelope; blinded keys must be blinded. */
    fun assertEncryptedAtRest(username: String) {
        val account = accounts.getValue(username)
        check(account.encryption != "none") { "$username is not encrypted" }
        for ((id, stored) in account.records) {
            if (account.encryption == E2eeMode.Blinded.wire) {
                check(BLIND_KEY.matches(id.second)) { "Blinded account stores key ${id.second}" }
                check(stored.workHash == null && stored.unitRemoteId == null) { "Blinded record carries work data" }
            }
            for ((name, field) in stored.state.fields) {
                val text = (field.value as? JsonPrimitive)?.takeIf { it.isString }?.content
                check(text != null && ENVELOPE.matches(text)) { "Plaintext value stored for ${id.first}/$name" }
            }
        }
    }

    /** Flips a character inside a stored envelope: a server (or a transfer) that corrupted the value. */
    fun tamperField(username: String, kind: String, key: String, field: String) {
        val stored = accounts.getValue(username).records.getValue(kind to key)
        val old = stored.state.fields.getValue(field)
        val text = old.value.jsonPrimitive.content
        val index = text.length - 3
        val flipped = text.substring(0, index) + (if (text[index] == 'A') 'B' else 'A') + text.substring(index + 1)
        stored.state = stored.state.copy(fields = stored.state.fields + (field to old.copy(value = JsonPrimitive(flipped))))
    }

    private fun MockRequestHandleScope.e2ee(request: HttpRequestData, path: String, account: Account, deviceId: String): HttpResponseData {
        val rest = path.removePrefix("/api/v1/me/e2ee").trim('/')
        return when {
            rest.isEmpty() && request.method == HttpMethod.Get -> {
                if (failE2eeStatusReads > 0) {
                    failE2eeStatusReads--
                    return error(HttpStatusCode.ServiceUnavailable, "internal")
                }
                rawE2eeStatusBody?.let { return json(HttpStatusCode.OK, it) }
                val running = account.transitions.values.firstOrNull { it.state == "staging" }
                val status = WireE2eeStatus(
                    reportedEncryption ?: account.encryption, account.epoch, account.keyring, account.keyringVersion, e2eePolicy,
                    account.lastResetEpoch.takeUnless { omitLastResetEpoch },
                    running?.let { WireTransitionSummary(it.id, it.to, it.fromEpoch + 1, deviceName(account, it.deviceId), it.deviceId == deviceId, it.createdAt, it.expiresAt) },
                )
                val headers = if (account.keyring != null) {
                    headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.ETag to listOf("\"${account.keyringVersion}\""))
                } else {
                    headersOf(HttpHeaders.ContentType, "application/json")
                }
                respond(SyncWireJson.encodeToString(WireE2eeStatus.serializer(), status), HttpStatusCode.OK, headers)
            }
            rest == "keyring" && request.method == HttpMethod.Put -> putKeyring(request, account)
            rest == "transition" -> error(HttpStatusCode.NotFound, "not_found")
            rest == "transitions" || rest.startsWith("transitions/") -> transitions(request, rest.removePrefix("transitions").trim('/'), account, deviceId)
            rest == "reset" && request.method == HttpMethod.Post -> reset(request, account)
            rest == "handoffs" || rest.startsWith("handoffs/") -> handoffs(request, rest.removePrefix("handoffs").trim('/'), account, deviceId)
            else -> error(HttpStatusCode.NotFound, "not_found")
        }
    }

    private fun handoffKey(text: String): Boolean = Base64Url.decode(text)?.size == 32

    /** The order of the real server: the body (422), then missing or expired (404), then the role (404), then the state (409). */
    private fun MockRequestHandleScope.handoffs(request: HttpRequestData, rest: String, account: Account, deviceId: String): HttpResponseData {
        if (rest.isEmpty()) {
            return if (request.method == HttpMethod.Post) createHandoff(request, account, deviceId) else listHandoffs(account, deviceId)
        }
        val named = rest.substringBefore('/')
        val action = rest.substringAfter('/', "")
        if (runCatching { java.util.UUID.fromString(named) }.isFailure) return error(HttpStatusCode.NotFound, "not_found")
        val id = handoffAliases[named] ?: named
        val respond = if (action == "respond") SyncWireJson.decodeFromString(WireHandoffRespond.serializer(), body(request)) else null
        val reveal = if (action == "reveal") SyncWireJson.decodeFromString(WireHandoffReveal.serializer(), body(request)) else null
        val sealed = if (action == "deliver") SyncWireJson.decodeFromString(WireHandoffDeliver.serializer(), body(request)).sealed else null
        val valid = (respond == null || (handoffKey(respond.publicKey) && handoffKey(respond.nonce) && respond.epoch >= 1)) &&
            (reveal == null || (handoffKey(reveal.publicKey) && handoffKey(reveal.nonce))) &&
            (sealed == null || Base64Url.decode(sealed)?.size in 41..1024)
        if (!valid) return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        val handoff = account.handoffs[id] ?: return error(HttpStatusCode.NotFound, "not_found")
        val creator = handoff.ownerDeviceId == deviceId
        val responder = handoff.responderDeviceId == deviceId
        val ended = handoff.status == "cancelled" || handoff.expired(nowMillis())
        if (action.isEmpty() && request.method == HttpMethod.Get) {
            if (!creator && !responder) return error(HttpStatusCode.NotFound, "not_found")
            val state = if (ended) {
                WireHandoffState(if (handoff.status == "cancelled") "cancelled" else "expired", handoff.commitment)
            } else {
                WireHandoffState(handoff.status, handoff.commitment, handoff.responder, handoff.reveal, handoff.sealed.takeIf { creator })
            }
            return ok(WireHandoffState.serializer(), tamperHandoff?.invoke(creator, id, state) ?: state)
        }
        if (handoff.expired(nowMillis())) return error(HttpStatusCode.NotFound, "not_found")
        val allowed = when (action) {
            "respond" -> !creator
            "reveal" -> creator
            "deliver" -> responder
            else -> creator || responder || handoff.status == "pending"
        }
        if (!allowed) return error(HttpStatusCode.NotFound, "not_found")
        val expected = mapOf("respond" to "pending", "reveal" to "responded", "deliver" to "revealed")[action]
        if (handoff.status == "cancelled" || (expected != null && handoff.status != expected)) {
            return error(HttpStatusCode.Conflict, "handoff_state")
        }
        when {
            action.isEmpty() && request.method == HttpMethod.Delete -> {
                handoff.status = "cancelled"
                handoff.sealed = null
            }
            respond != null -> {
                if (respond.epoch != account.epoch) return error(HttpStatusCode.Conflict, "epoch_conflict")
                handoff.responder = respond
                handoff.responderDeviceId = deviceId
                handoff.status = "responded"
            }
            reveal != null -> {
                val commitment = E2ee.handoffCommitment(account.id, checkNotNull(Base64Url.decode(reveal.publicKey)), checkNotNull(Base64Url.decode(reveal.nonce)))
                if (commitment != handoff.commitment) return error(HttpStatusCode.UnprocessableEntity, "handoff_commitment_mismatch")
                handoff.reveal = reveal
                handoff.status = "revealed"
            }
            sealed != null -> {
                handoff.sealed = sealed
                handoff.status = "delivered"
            }
            else -> return error(HttpStatusCode.NotFound, "not_found")
        }
        return respond("", HttpStatusCode.NoContent)
    }

    private fun MockRequestHandleScope.createHandoff(request: HttpRequestData, account: Account, deviceId: String): HttpResponseData {
        val commitment = SyncWireJson.decodeFromString(WireHandoffCreateRequest.serializer(), body(request)).commitment
        if (!handoffKey(commitment)) return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        if (account.encryption == "none") return error(HttpStatusCode.Conflict, "e2ee_not_enabled")
        account.handoffs.values.removeAll { it.status == "cancelled" || it.expired(nowMillis()) }
        if (account.handoffs.values.count { it.unfinished } >= 3) return error(HttpStatusCode.Conflict, "handoff_limit")
        counter++
        val device = account.devices.lastOrNull()?.name ?: "device"
        val handoff = Handoff(java.util.UUID.randomUUID().toString(), commitment, device, deviceId, nowMillis())
        account.handoffs[handoff.id] = handoff
        return ok(WireHandoffCreated.serializer(), WireHandoffCreated(handoff.id, JsonPrimitive(handoff.expiresAt)), HttpStatusCode.Created)
    }

    private fun MockRequestHandleScope.listHandoffs(account: Account, deviceId: String): HttpResponseData {
        val offers = account.handoffs.values.filter { it.unfinished && !it.expired(nowMillis()) && it.ownerDeviceId != deviceId }.map {
            WireHandoffOffer(it.id, it.commitment, it.deviceName, it.status, JsonPrimitive(it.createdAt), JsonPrimitive(it.expiresAt))
        }
        return ok(WireHandoffList.serializer(), WireHandoffList(tamperHandoffList?.invoke(offers) ?: offers))
    }

    /** §5.3. */
    private fun validKeyring(account: Account, keyring: Keyring, epoch: Long, mode: String): Boolean {
        if (keyring.v != 1 || keyring.epoch != epoch || keyring.mode != mode) return false
        if (Base64Url.decode(keyring.check)?.size != 16) return false
        if (keyring.wraps.size !in 1..32 || keyring.wraps.none { it.type == "recovery" }) return false
        if (keyring.wraps.map { it.type to it.id }.toSet().size != keyring.wraps.size) return false
        if (keyring.toJson().length > 16 * 1024) return false
        return keyring.wraps.all { wrap ->
            val idSize = Base64Url.decode(wrap.id)?.size ?: return@all false
            val idOk = if (wrap.type == "prf") idSize in 1..1023 && wrap.id in account.prfCredentialIds else idSize == 8
            idOk && wrap.type in setOf("recovery", "passphrase", "prf") &&
                runCatching { Instant.parse(wrap.createdAt) }.isSuccess &&
                Base64Url.decode(wrap.nonce)?.size == 24 && Base64Url.decode(wrap.ct)?.size == 48 &&
                (wrap.label?.length ?: 0) <= 64 &&
                (wrap.type != "passphrase" || wrap.kdf.let { kdf ->
                    kdf != null && kdf.alg == "argon2id13" && kdf.p == 1 && kdf.m in 65_536..1_048_576 &&
                        kdf.t in 2..10 && Base64Url.decode(kdf.salt)?.size == 16
                })
        }
    }

    private fun MockRequestHandleScope.putKeyring(request: HttpRequestData, account: Account): HttpResponseData {
        if (account.encryption == "none") return error(HttpStatusCode.Conflict, "e2ee_not_enabled")
        if (request.headers[HttpHeaders.IfMatch] != "\"${account.keyringVersion}\"") {
            return error(HttpStatusCode.PreconditionFailed, "keyring_conflict")
        }
        val keyring = SyncWireJson.decodeFromString(Keyring.serializer(), body(request))
        if (!validKeyring(account, keyring, account.epoch, account.encryption)) {
            return error(HttpStatusCode.UnprocessableEntity, "invalid_keyring")
        }
        val before = account.keyring
        val removedNonRecovery = before != null && before.wraps.any { old ->
            old.type != "recovery" && keyring.wraps.none { it.type == old.type && it.id == old.id }
        }
        if (removedNonRecovery && requireReauth) return error(HttpStatusCode.Forbidden, "reauth_required")
        account.keyring = keyring
        account.keyringVersion++
        return ok(WireKeyringVersion.serializer(), WireKeyringVersion(account.keyringVersion))
    }

    /** What a reset (and a test standing in for another device's change) does: wipes the account's records and starts a new epoch. */
    private fun wipe(account: Account, to: String, keyring: Keyring?) {
        account.records.clear()
        account.epoch++
        account.encryption = to
        account.keyring = keyring
        account.keyringVersion = if (keyring != null) 1 else 0
        // The wipe is a sequence number of its own: every device's cursor is below the floor.
        account.seq++
        account.floor = account.seq
    }

    // ---- staged transition (e2ee.md §10.3) ------------------------------------------------------

    /** One staged row: the new epoch's complete state of a source record, or an omission. */
    private class StagedRow(
        val sourceSeq: Long,
        val omit: Boolean,
        val key: String?,
        val workHash: String?,
        val unitRemoteId: String?,
        val fields: Map<String, JsonElement>,
        val clocks: Map<String, String>,
        val deleted: WireDeleted?,
        val cleared: String?,
        val omitFields: List<String>,
        val bytes: Int,
    )

    private class StagedTransition(
        val id: String,
        val deviceId: String,
        val from: String,
        val to: String,
        val fromEpoch: Long,
        val keyring: Keyring?,
        val createdAt: Long,
    ) {
        var state = "staging"
        var expiresAt = 0L
        var closedAt: Long? = null
        var result: WireTransitionResult? = null
        val staged = LinkedHashMap<Pair<String, String>, StagedRow>()
        val works = HashMap<String, WireWork>()
        var stagedBytes = 0L
    }

    private fun deviceName(account: Account, deviceId: String) = account.devices.firstOrNull { it.id == deviceId }?.name ?: "device"

    private fun effectiveState(t: StagedTransition) = if (t.state == "staging" && t.expiresAt <= nowMillis()) "expired" else t.state

    private fun progressOf(account: Account, t: StagedTransition): WireTransitionProgress {
        val rows = t.staged.values
        val pending = account.records.count { (id, stored) -> t.staged[id]?.sourceSeq != stored.seq }
        return WireTransitionProgress(
            sourceRecords = account.records.size,
            staged = rows.count { !it.omit },
            omitted = rows.count { it.omit },
            omittedFields = rows.sumOf { it.omitFields.size },
            pending = pending,
            stagedBytes = t.stagedBytes,
            maxStagedBytes = stagingMaxBytes,
        )
    }

    private fun viewOf(account: Account, t: StagedTransition): WireTransition {
        val state = effectiveState(t)
        return WireTransition(
            id = t.id, state = state, from = t.from, to = t.to, fromEpoch = t.fromEpoch, epoch = t.fromEpoch + 1,
            deviceId = t.deviceId, deviceName = deviceName(account, t.deviceId), createdAt = t.createdAt, expiresAt = t.expiresAt,
            closedAt = t.closedAt, progress = if (state == "staging") progressOf(account, t) else null, result = t.result,
        )
    }

    private fun MockRequestHandleScope.closedError(state: String) = error(HttpStatusCode.Conflict, "transition_closed", ""","state":"$state"""")

    private fun MockRequestHandleScope.transitions(request: HttpRequestData, rest: String, account: Account, deviceId: String): HttpResponseData {
        beforeTransition?.invoke()
        if (transitionDown) return error(HttpStatusCode.ServiceUnavailable, "internal")
        if (failTransitionRequests > 0) {
            failTransitionRequests--
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        val parts = rest.split('/').filter { it.isNotEmpty() }
        val id = parts.getOrNull(0)
        val action = parts.getOrNull(1)
        return when {
            id == null && request.method == HttpMethod.Post -> startTransition(request, account, deviceId)
            id == null -> error(HttpStatusCode.NotFound, "not_found")
            action == null && request.method == HttpMethod.Get -> {
                transitionCalls += "get"
                val t = account.transitions[id] ?: return error(HttpStatusCode.NotFound, "not_found")
                ok(WireTransition.serializer(), viewOf(account, t))
            }
            action == null && request.method == HttpMethod.Delete -> abortTransitionRequest(account, id)
            else -> {
                val t = account.transitions[id]?.takeIf { it.deviceId == deviceId } ?: return error(HttpStatusCode.NotFound, "not_found")
                when {
                    action == "source" && request.method == HttpMethod.Get -> transitionSource(request, account, t)
                    action == "records" && request.method == HttpMethod.Post -> stageRecords(request, account, t)
                    action == "commit" && request.method == HttpMethod.Post -> commitTransition(request, account, t)
                    else -> error(HttpStatusCode.NotFound, "not_found")
                }
            }
        }
    }

    private fun MockRequestHandleScope.startTransition(request: HttpRequestData, account: Account, deviceId: String): HttpResponseData {
        transitionCalls += "start"
        if (dropNextStart) {
            dropNextStart = false
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        val body = SyncWireJson.parseToJsonElement(body(request)).jsonObject
        val id = body["id"]?.jsonPrimitive?.contentOrNull ?: return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        val to = body["to"]?.jsonPrimitive?.contentOrNull ?: return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        val fromEpoch = body["fromEpoch"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        val keyring = body["keyring"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.let { SyncWireJson.decodeFromJsonElement(Keyring.serializer(), it) }
        // 1. The same id again: the same content answers 200 whatever the state, without re-authentication.
        account.transitions[id]?.let { existing ->
            val same = existing.deviceId == deviceId && existing.to == to && existing.fromEpoch == fromEpoch && existing.keyring == keyring
            return if (same) ok(WireTransition.serializer(), viewOf(account, existing)) else error(HttpStatusCode.Conflict, "transition_id_conflict")
        }
        if (requireReauth) return error(HttpStatusCode.Forbidden, "reauth_required")
        if (to !in setOf("none", "e2ee", "e2ee_blinded")) return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        if ((to == "none") != (keyring == null)) return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        val policy = e2eePolicy
        val denied = when (to) {
            "none" -> policy.mode == "required"
            "e2ee" -> policy.mode == "disabled" || policy.blinding == "required"
            else -> policy.mode == "disabled" || policy.blinding == "disabled"
        }
        if (denied) return error(HttpStatusCode.Forbidden, "e2ee_policy")
        if (fromEpoch != account.epoch) return error(HttpStatusCode.Conflict, "epoch_conflict", ""","epoch":${account.epoch}""")
        if (to == "none" && account.encryption == "none") return error(HttpStatusCode.Conflict, "e2ee_not_enabled")
        account.transitions.values.firstOrNull { it.state == "staging" && effectiveState(it) == "staging" }?.let { running ->
            val summary = WireTransitionSummary(running.id, running.to, running.fromEpoch + 1, deviceName(account, running.deviceId), running.deviceId == deviceId, running.createdAt, running.expiresAt)
            return error(
                HttpStatusCode.Conflict, "transition_in_progress",
                ""","transition":${SyncWireJson.encodeToString(WireTransitionSummary.serializer(), summary)}""",
            )
        }
        if (keyring != null && !validKeyring(account, keyring, fromEpoch + 1, to)) return error(HttpStatusCode.UnprocessableEntity, "invalid_keyring")
        val now = nowMillis()
        val t = StagedTransition(id, deviceId, account.encryption, to, fromEpoch, keyring, now)
        t.expiresAt = minOf(now + TRANSITION_IDLE_MILLIS, now + TRANSITION_MAX_MILLIS)
        account.transitions[id] = t
        if (loseNextStartResponse) {
            loseNextStartResponse = false
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        rawStartBody?.let { return json(HttpStatusCode.Created, it) }
        return ok(WireTransition.serializer(), viewOf(account, t), HttpStatusCode.Created)
    }

    private fun MockRequestHandleScope.abortTransitionRequest(account: Account, id: String): HttpResponseData {
        transitionCalls += "abort"
        val t = account.transitions[id] ?: return error(HttpStatusCode.NotFound, "not_found")
        when (effectiveState(t)) {
            "committed" -> return closedError("committed")
            "staging" -> close(t, "aborted")
            "expired" -> if (t.state == "staging") close(t, "expired")
        }
        return respond("", HttpStatusCode.NoContent)
    }

    private fun close(t: StagedTransition, state: String) {
        t.state = state
        t.closedAt = nowMillis()
        t.staged.clear()
        t.works.clear()
        t.stagedBytes = 0
    }

    private fun MockRequestHandleScope.transitionSource(request: HttpRequestData, account: Account, t: StagedTransition): HttpResponseData {
        transitionCalls += "source"
        effectiveState(t).takeIf { it != "staging" }?.let { return closedError(it) }
        val after = request.url.parameters["after"]?.toLong() ?: 0L
        val limit = (request.url.parameters["limit"]?.toInt() ?: 500).coerceIn(1, 500)
        val pending = request.url.parameters["pending"] != "false"
        val all = account.records.entries.filter { (id, stored) ->
            stored.seq > after && (!pending || t.staged[id]?.sourceSeq != stored.seq)
        }.sortedBy { it.value.seq }
        val page = all.take(limit)
        return ok(
            WireTransitionSource.serializer(),
            WireTransitionSource(page.map { wire(account, it.key, it.value) }, page.lastOrNull()?.value?.seq ?: after, all.size > limit),
        )
    }

    private fun MockRequestHandleScope.stageRecords(request: HttpRequestData, account: Account, t: StagedTransition): HttpResponseData {
        transitionCalls += "stage"
        val index = stageUploads++
        beforeStage?.invoke(index)
        if (failStageUploads > 0) {
            failStageUploads--
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        val text = body(request)
        stageBodies += text
        if (text.encodeToByteArray().size > 4 shl 20) return error(HttpStatusCode.PayloadTooLarge, "payload_too_large")
        val req = SyncWireJson.decodeFromString(WireStageRequest.serializer(), text)
        if (req.records.size > 500 || req.works.size > 500) return error(HttpStatusCode.PayloadTooLarge, "payload_too_large")
        effectiveState(t).takeIf { it != "staging" }?.let { return closedError(it) }
        if (account.encryption != t.from || account.epoch != t.fromEpoch) return error(HttpStatusCode.Conflict, "epoch_conflict", ""","epoch":${account.epoch}""")
        if (req.works.isNotEmpty() && t.to == "e2ee_blinded") return error(HttpStatusCode.UnprocessableEntity, "e2ee_key")
        if (req.works.isNotEmpty() && t.from != "e2ee_blinded") return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        val works = HashMap(t.works)
        for (work in req.works) {
            // The service's work validation: one refused descriptor refuses the whole upload.
            if (!goWorkValid(work) || work.title == refuseWorkTitle || refuseWorkTitlePrefix?.let { work.title.startsWith(it) } == true) return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
            works[work.hash] = work
        }
        if (works.size > 100_000) return error(HttpStatusCode.PayloadTooLarge, "staging_quota", ""","stagedBytes":${t.stagedBytes},"maxStagedBytes":$stagingMaxBytes""")
        val now = nowMillis()
        val owner = HashMap<Pair<String, String>, String>() // (kind, new key) -> source key that holds it
        t.staged.forEach { (id, row) -> if (!row.omit) owner[id.first to row.key!!] = id.second }
        val rows = HashMap(t.staged)
        var bytes = t.stagedBytes
        var anySuccess = false
        val results = req.records.map { rec ->
            val id = rec.source.kind to rec.source.key
            val source = account.records[id]
            val (outcome, row) = validateStaged(t, rec, source, works, now)
            var result = outcome
            if (result == "staged" && row != null) {
                val holder = owner[rec.source.kind to row.key!!]
                if (holder != null && holder != rec.source.key) result = "rejected:key_conflict"
            }
            if (result == "staged" || result == "omitted") {
                anySuccess = true
                rows[id]?.let { old -> bytes -= old.bytes; if (!old.omit) owner.remove(id.first to old.key!!) }
                rows[id] = row!!
                bytes += row.bytes
                if (!row.omit) owner[id.first to row.key!!] = id.second
            }
            WireStageResult(rec.source.kind, rec.source.key, result)
        }
        if (bytes > stagingMaxBytes && bytes > t.stagedBytes) {
            return error(HttpStatusCode.PayloadTooLarge, "staging_quota", ""","stagedBytes":${t.stagedBytes},"maxStagedBytes":$stagingMaxBytes""")
        }
        t.staged.clear()
        t.staged.putAll(rows)
        t.works.putAll(works)
        t.stagedBytes = bytes
        if (anySuccess) t.expiresAt = minOf(now + TRANSITION_IDLE_MILLIS, t.createdAt + TRANSITION_MAX_MILLIS)
        return ok(WireStageResponse.serializer(), WireStageResponse(results, progressOf(account, t)))
    }

    /** The per-record checks of e2ee.md §10.3.5, in order; the row to store for a success. */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    private fun validateStaged(
        t: StagedTransition,
        rec: WireStagedRecord,
        source: Stored?,
        works: Map<String, WireWork>,
        now: Long,
    ): Pair<String, StagedRow?> {
        if (source == null) return "source_missing" to null
        if (rec.source.seq != source.seq) return "stale" to null
        if (rec.omit == true) return "omitted" to StagedRow(rec.source.seq, true, null, null, null, emptyMap(), emptyMap(), null, null, emptyList(), 0)
        fun reject(code: String) = "rejected:$code" to null
        val toBlinded = t.to == "e2ee_blinded"
        val fromBlinded = t.from == "e2ee_blinded"
        val key = rec.key.orEmpty()
        var workHash: String? = null
        var unit: String? = null
        // 4. key, work, unitRemoteId.
        when {
            toBlinded -> if (!BLIND_KEY.matches(key) || rec.work != null || rec.unitRemoteId != null) return reject("e2ee_key")
            !fromBlinded -> if (key != rec.source.key || rec.work != null || rec.unitRemoteId != null) return reject("invalid_key")
            rec.source.kind == SyncKinds.UNIT -> {
                val work = works[rec.work] ?: return reject(if (rec.work == null || rec.unitRemoteId == null) "invalid_key" else "unknown_work")
                val expected = WorkKey(1, work.packageId, work.sourceId, work.remoteId).unitHash(rec.unitRemoteId ?: return reject("invalid_key"))
                if (expected != key) return reject("invalid_key")
                workHash = work.hash
                unit = rec.unitRemoteId
            }
            SyncKinds.needsWork(rec.source.kind, key) -> {
                if (key !in works) return reject("unknown_work")
                workHash = key
            }
        }
        val fields = rec.fields ?: JsonObject(emptyMap())
        val clocks = rec.clocks.orEmpty()
        // 5. structure.
        for (name in fields.keys) {
            if (!FIELD_NAME.matches(name)) return reject("invalid_record")
            if (name !in clocks) return reject("missing_clock")
        }
        if (clocks.keys.any { it !in fields }) return reject("invalid_record")
        val allClocks = clocks.values + listOfNotNull(rec.deleted?.clock, rec.cleared)
        if (allClocks.any { runCatching { SyncClock.parse(it) }.isFailure }) return reject("invalid_clock")
        // 6. values. A number that expands to something absurd (`1e20000`) refuses the record whole, as a push of it does.
        if (fields.values.any(::hugeNumber)) return reject("invalid_record")
        if (t.to != "none") {
            for (value in fields.values) {
                val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return reject("e2ee_plaintext")
                val match = ENVELOPE.matchEntire(text) ?: return reject("e2ee_plaintext")
                if (match.groupValues[1].toLong() != t.fromEpoch + 1) return reject("e2ee_epoch")
            }
        }
        // 7. metadata must be the source's.
        val state = source.state
        if ((state.deleted == null) != (rec.deleted == null)) return reject("metadata_mismatch")
        state.deleted?.let { if (it.value != rec.deleted!!.value || it.clock != rec.deleted.clock) return reject("metadata_mismatch") }
        if (rec.cleared != state.cleared) return reject("metadata_mismatch")
        val omitFields = rec.omitFields.orEmpty()
        val want = state.fields.keys.filter { !(it == "ident" && (fromBlinded || toBlinded)) }.toSet()
        val staged = HashSet<String>()
        for ((name, clock) in clocks) {
            if (name == "ident") continue
            if (name !in want || state.fields[name]?.clock != clock) return reject("metadata_mismatch")
            staged += name
        }
        val omitted = HashSet<String>()
        for (name in omitFields) {
            if (name == "ident" && toBlinded && !fromBlinded) {
                if (name in state.fields && name !in omitted) { omitted += name; continue }
                return reject("metadata_mismatch")
            }
            if (name !in want || name in staged || name in omitted) return reject("metadata_mismatch")
            omitted += name
        }
        if (want.any { it !in staged && it !in omitted }) return reject("metadata_mismatch")
        // 8. ident.
        val hasIdent = "ident" in fields
        if (!toBlinded) {
            if (hasIdent) return reject("invalid_record")
        } else {
            if (!fromBlinded && "ident" in state.fields && "ident" !in omitFields) return reject("e2ee_key")
            if (!hasIdent) {
                if (rec.deleted?.value != true) return reject("e2ee_key")
            } else {
                val clock = clocks.getValue("ident")
                val carried = fromBlinded && state.fields["ident"]?.clock == clock
                if (!carried) {
                    if (SyncClock.parse(clock).millis > now + LwwMerge.MAX_CLOCK_SKEW_MILLIS) return reject("clock_skew")
                    state.cleared?.let { if (LwwMerge.compare(clock, it) <= 0) return reject("invalid_clock") }
                }
            }
        }
        // 9. size and field count by the target mode.
        val limit = if (t.to == "none") E2eeLimits.MAX_PLAINTEXT_FIELDS_BYTES else E2eeLimits.MAX_ENCRYPTED_FIELDS_BYTES
        val count = fields.keys.count { !(it == "ident" && toBlinded) }
        if (count > E2eeLimits.MAX_FIELDS || E2eeLimits.jsonBytes(fields) > limit) return reject("too_large")
        val size = E2eeLimits.jsonBytes(fields) + clocks.entries.sumOf { it.key.length + it.value.length + 6 }
        return "staged" to StagedRow(rec.source.seq, false, key, workHash, unit, fields, clocks, rec.deleted, rec.cleared, omitFields, size)
    }

    private fun MockRequestHandleScope.commitTransition(request: HttpRequestData, account: Account, t: StagedTransition): HttpResponseData {
        transitionCalls += "commit"
        beforeCommit?.invoke()
        if (failNextCommits > 0) {
            // Refused before anything was applied (a 503 that never reached the transition): the commit did not happen.
            failNextCommits--
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        val body = runCatching { SyncWireJson.decodeFromString(WireCommitRequest.serializer(), body(request)) }.getOrNull()
            ?: return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        if (t.state == "committed") return ok(WireTransitionResult.serializer(), t.result!!)
        effectiveState(t).takeIf { it != "staging" }?.let { return closedError(it) }
        if (account.encryption != t.from || account.epoch != t.fromEpoch) return error(HttpStatusCode.Conflict, "epoch_conflict", ""","epoch":${account.epoch}""")
        val policy = e2eePolicy
        val denied = when (t.to) {
            "none" -> policy.mode == "required"
            "e2ee" -> policy.mode == "disabled" || policy.blinding == "required"
            else -> policy.mode == "disabled" || policy.blinding == "disabled"
        }
        if (denied) return error(HttpStatusCode.Forbidden, "e2ee_policy")
        val missing = account.records.keys.count { it !in t.staged }
        val stale = account.records.count { (id, stored) -> t.staged[id]?.let { it.sourceSeq != stored.seq } == true }
        if (missing + stale > 0) {
            return error(HttpStatusCode.Conflict, "transition_incomplete", ""","missing":$missing,"stale":$stale,"seq":${account.seq},"sample":[]""")
        }
        val omitted = t.staged.values.count { it.omit }
        val omittedFields = t.staged.values.sumOf { it.omitFields.size }
        if (body.omitted != omitted || body.omittedFields != omittedFields) {
            return error(HttpStatusCode.Conflict, "omitted_mismatch", ""","omitted":$omitted,"omittedFields":$omittedFields""")
        }
        // Apply: the staged rows replace the account's records, in the order of their sources.
        val s = account.seq
        val toBlinded = t.to == "e2ee_blinded"
        val replaced = LinkedHashMap<Pair<String, String>, Stored>()
        var rank = 0L
        for ((id, old) in account.records.entries.sortedBy { it.value.seq }) {
            val row = t.staged[id] ?: continue
            if (row.omit) continue
            rank++
            val keyed = id.first to row.key!!
            val state = RecordState(
                fields = row.fields.mapValues { FieldState(it.value, row.clocks.getValue(it.key)) },
                deleted = row.deleted?.let { DeletedRegister(it.value, it.clock) },
                cleared = row.cleared,
            )
            val work = when {
                toBlinded -> null
                t.from == "e2ee_blinded" -> row.workHash
                else -> old.workHash
            }
            val unit = if (toBlinded) null else if (t.from == "e2ee_blinded") row.unitRemoteId else old.unitRemoteId
            replaced[keyed] = Stored(state, s + rank, work, unit)
        }
        for (w in t.works.values) account.works[w.hash] = w
        account.records.clear()
        account.records.putAll(replaced)
        if (!keepHandoffs) account.handoffs.clear()
        if (!toBlinded) account.disclosures.clear()
        account.seq = s + maxOf(rank, 1L)
        account.floor = s + 1
        account.encryption = t.to
        account.epoch = t.fromEpoch + 1
        account.keyring = t.keyring
        account.keyringVersion = if (t.keyring == null) 0 else account.keyringVersion + 1
        val result = WireTransitionResult(t.to, account.epoch, account.keyringVersion, account.seq, account.lastResetEpoch.takeUnless { omitLastResetEpoch })
        t.result = result
        close(t, "committed")
        afterCommit?.invoke()
        if (loseNextCommitResponse) {
            loseNextCommitResponse = false
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        rawTransitionBody?.let { return json(HttpStatusCode.OK, it) }
        return ok(WireTransitionResult.serializer(), result)
    }

    // Test controls for transitions.

    /** The account's running transition, if any (as the server holds it). */
    fun stagingTransition(username: String): WireTransition? = accounts.getValue(username).let { a ->
        a.transitions.values.firstOrNull { it.state == "staging" }?.let { viewOf(a, it) }
    }

    /** Every transition of the account, by id. */
    fun transitions(username: String): List<WireTransition> = accounts.getValue(username).let { a -> a.transitions.values.map { viewOf(a, it) } }

    /** The idle limit passed: the job turned the staging transition into `expired`. */
    fun expireTransition(username: String) {
        accounts.getValue(username).transitions.values.filter { it.state == "staging" }.forEach { close(it, "expired") }
    }

    /** The 30 days passed: the closed transitions (committed, aborted, expired) are gone; asking about them is a 404. */
    fun purgeClosedTransitions(username: String) {
        accounts.getValue(username).transitions.values.removeIf { it.state != "staging" }
    }

    /** Another device aborted the staging transition. */
    fun abortStagingTransition(username: String) {
        accounts.getValue(username).transitions.values.filter { it.state == "staging" }.forEach { close(it, "aborted") }
    }

    /** Another device started a transition (it holds the account's only staging slot). */
    fun startForeignTransition(username: String, to: String = "e2ee_blinded"): String {
        val account = accounts.getValue(username)
        counter++
        val other = WireDevice(id = "00000000-0000-4000-8000-%012d".format(counter), syncDeviceId = "dev-$counter", name = "Other phone")
        account.devices += other
        val now = nowMillis()
        val t = StagedTransition("foreign-$counter", other.id, account.encryption, to, account.epoch, null, now)
        t.expiresAt = now + TRANSITION_IDLE_MILLIS
        account.transitions[t.id] = t
        return t.id
    }

    /** Another device wrote the record (a new `seq`, the state unchanged): staged copies of it are stale. */
    fun bumpRecord(username: String, kind: String, key: String) {
        val account = accounts.getValue(username)
        val stored = account.records[kind to key] ?: return
        account.seq++
        stored.seq = account.seq
    }

    /** A tombstone without an `ident` in a blinded account (e2ee.md §4.1 allows them): another device's removal the client cannot identify. */
    fun injectBlindedTombstone(username: String, kind: String, key: String, clock: String) {
        val account = accounts.getValue(username)
        account.seq++
        account.records[kind to key] = Stored(RecordState(emptyMap(), DeletedRegister(true, clock), clock), account.seq, null, null)
    }

    /** A live blinded record another device wrote whose `ident` nobody here can open (an envelope of the right shape, garbage inside). */
    fun injectBlindedRecord(username: String, kind: String, key: String, clock: String) {
        val account = accounts.getValue(username)
        account.seq++
        val envelope = "e1.${account.epoch}." + "A".repeat(60)
        val fields = mapOf(
            "ident" to FieldState(JsonPrimitive(envelope), clock),
            "addedAt" to FieldState(JsonPrimitive("e1.${account.epoch}." + "B".repeat(60)), clock),
        )
        account.records[kind to key] = Stored(RecordState(fields, DeletedRegister(false, clock), null), account.seq, null, null)
    }

    /** A staged row that turns into an omission behind the client's back (the staging area no longer says what the client confirmed). */
    fun corruptStagedRow(username: String) {
        val t = accounts.getValue(username).transitions.values.first { it.state == "staging" }
        val (id, row) = t.staged.entries.first { !it.value.omit }
        t.staged[id] = StagedRow(row.sourceSeq, true, null, null, null, emptyMap(), emptyMap(), null, null, emptyList(), 0)
    }

    /** The number of staged rows the server holds for the running transition. */
    fun stagedCount(username: String): Int = accounts.getValue(username).transitions.values.firstOrNull { it.state == "staging" }?.staged?.size ?: 0

    private fun MockRequestHandleScope.reset(request: HttpRequestData, account: Account): HttpResponseData {
        beforeReset?.invoke()
        val parsed = runCatching { SyncWireJson.parseToJsonElement(body(request)).jsonObject }.getOrNull()
        val confirm = parsed?.get("confirm")?.jsonPrimitive?.contentOrNull
        val fromEpoch = parsed?.get("fromEpoch")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        if (confirm != RESET_CONFIRM || fromEpoch == null) return error(HttpStatusCode.UnprocessableEntity, "validation_failed")
        resetRequests += fromEpoch
        // A repeat of a reset that already went through (and nothing changed the epoch since) answers with what was kept.
        // The order is the service's: the saved result of a repeat (200), then an epoch conflict (409), and only a reset that really
        // deletes needs a recent re-authentication (403): a stale or repeated one never gets a 403.
        val repeated = account.encryption == "none" && account.epoch == fromEpoch + 1 && account.lastResetEpoch == account.epoch
        if (!repeated && account.epoch != fromEpoch) return error(HttpStatusCode.Conflict, "epoch_conflict", ""","epoch":${account.epoch}""")
        if (!repeated && requireReauth) return error(HttpStatusCode.Forbidden, "reauth_required")
        if (!repeated) resetAccount(account)
        rawTransitionBody?.let { return json(HttpStatusCode.OK, it) }
        return ok(
            WireTransitionResult.serializer(),
            WireTransitionResult(account.encryption, account.epoch, account.keyringVersion, account.lastResetSeq, account.lastResetEpoch.takeUnless { omitLastResetEpoch }),
        )
    }

    private fun resetAccount(account: Account) {
        wipe(account, "none", null)
        account.lastResetEpoch = account.epoch
        account.lastResetSeq = account.seq
        // The reset deletes the account's transitions with their staging data.
        account.transitions.clear()
    }

    /** Another device resets the account (the server's copy is deleted, the epoch moves on). */
    fun resetByOtherDevice(username: String) = resetAccount(accounts.getValue(username))

    /** A number whose exponent expands to something absurd (`1e20000`): the service refuses the record whole (`invalid_record`). */
    private fun hugeNumber(value: JsonElement): Boolean {
        val primitive = value as? JsonPrimitive ?: return false
        if (primitive.isString) return false
        val exponent = primitive.content.substringAfter('e', primitive.content.substringAfter('E', "")).trimStart('+').toLongOrNull() ?: return false
        return exponent > MAX_NUMBER_EXPONENT
    }

    /** The service's `validateWork` and `validURL` (internal/syncsvc/validate.go), written independently of the app's own check. */
    private fun goWorkValid(w: WireWork): Boolean {
        val key = runCatching { WorkKey(w.keyVersion, w.packageId, w.sourceId, w.remoteId) }.getOrNull() ?: return false
        fun runes(text: String) = text.codePointCount(0, text.length)
        fun url(text: String, httpsOnly: Boolean): Boolean {
            val uri = runCatching { java.net.URI(text) }.getOrNull() ?: return false
            return text.toByteArray().size <= 2048 && '\u0000' !in text && !uri.host.isNullOrEmpty() &&
                (uri.scheme == "https" || (!httpsOnly && uri.scheme == "http"))
        }
        return key.hash == w.hash && runes(w.title) in 1..512 && w.title.isNotBlank() && '\u0000' !in w.title &&
            w.contentKind in setOf("manga", "novel") &&
            listOf(w.author to 512, w.language to 35, w.sourceName to 128).all { (v, max) -> v == null || (runes(v) <= max && '\u0000' !in v) } &&
            (w.coverUrl == null || url(w.coverUrl, true)) && (w.repositoryUrl == null || url(w.repositoryUrl, false))
    }

    private fun MockRequestHandleScope.disclosures(request: HttpRequestData, path: String, account: Account): HttpResponseData {
        beforeDisclosures?.invoke()
        if (account.encryption != E2eeMode.Blinded.wire) return error(HttpStatusCode.Conflict, "e2ee_not_blinded")
        // Only disclosing is refused; reading and withdrawing disclosures always work (§10.7).
        if (e2eePolicy.social == "disabled" && path == "/api/v1/works/disclose") return error(HttpStatusCode.Forbidden, "e2ee_social_disabled")
        return when {
            path == "/api/v1/works/disclose" -> {
                val work = SyncWireJson.decodeFromString(WireDisclosureRequest.serializer(), body(request)).work
                account.works[work.hash] = work
                account.disclosures[work.hash] = work
                ok(WireDisclosedHash.serializer(), WireDisclosedHash(work.hash))
            }
            request.method == HttpMethod.Get -> ok(
                WireDisclosureList.serializer(),
                WireDisclosureList(account.disclosures.values.map { WireDisclosure(it, JsonPrimitive(nowMillis())) }),
            )
            else -> {
                account.disclosures.remove(path.substringAfterLast('/'))
                respond("", HttpStatusCode.NoContent)
            }
        }
    }

    private fun MockRequestHandleScope.createShare(request: HttpRequestData, account: Account): HttpResponseData {
        val req = SyncWireJson.decodeFromString(WireShareRequest.serializer(), body(request))
        val blinded = account.encryption == E2eeMode.Blinded.wire
        if (blinded && e2eePolicy.social == "disabled") return error(HttpStatusCode.Forbidden, "e2ee_social_disabled")
        val work = account.works[req.work]
        // The same permission rule as the real server: a plaintext library record, or a disclosure.
        val allowed = if (blinded) req.work in account.disclosures else account.records[SyncKinds.LIBRARY to req.work]?.state?.isLive == true
        if (work == null || !allowed) return error(HttpStatusCode.UnprocessableEntity, "unknown_work")
        counter++
        val share = WireShare(
            id = "share-$counter",
            sender = WireShareParty(account.id, account.username),
            recipient = WireShareParty(req.recipientId, req.recipientId),
            work = work,
            message = req.message.orEmpty(),
        )
        return ok(WireShare.serializer(), share, HttpStatusCode.Created)
    }

    private fun MockRequestHandleScope.acceptShare(request: HttpRequestData, path: String, account: Account): HttpResponseData {
        onAccept?.invoke()
        // The session is checked again after the hook: a request that was held while the device signed in again (its old tokens died) is refused.
        if (auth(request) == null) return error(HttpStatusCode.Unauthorized, "unauthorized")
        if (failNextAccept) {
            failNextAccept = false
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        val id = path.removePrefix("/api/v1/shares/").removeSuffix("/accept")
        val share = account.shares[id] ?: return error(HttpStatusCode.NotFound, "not_found")
        // An encrypted account's library is not the server's to write (§10.8).
        val encrypted = account.encryption != "none"
        val accepted = share.copy(status = "accepted", addedToLibrary = !encrypted, inLibrary = !encrypted)
        account.shares[id] = accepted
        return ok(WireShare.serializer(), accepted)
    }

    private companion object {
        const val PULL_CURSOR_MILLIS = 3_600_000L
        const val PULL_TOTAL_MILLIS = 24 * 3_600_000L
        const val HANDOFF_TTL_MILLIS = 600_000L
        val ENVELOPE = Regex("^e1\\.([1-9][0-9]{0,9})\\.[A-Za-z0-9_-]{55,}$")
        val BLIND_KEY = Regex("^b[0-9a-f]{64}$")
        val FIELD_NAME = Regex("^[a-z][A-Za-z0-9]{0,63}$")
        const val RESET_CONFIRM = "DELETE-SYNC-DATA"
        const val MAX_NUMBER_EXPONENT = 1_000L
        const val TRANSITION_IDLE_MILLIS = 24 * 3_600_000L
        const val TRANSITION_MAX_MILLIS = 72 * 3_600_000L

        /** What the real server takes of a push body (`MaxBodyBytes`). */
        const val MAX_BODY_BYTES = 1 shl 20
    }
}
