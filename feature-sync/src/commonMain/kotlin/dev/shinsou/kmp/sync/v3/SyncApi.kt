package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.sync.v3.e2ee.typedE2eeException
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import io.ktor.http.content.TextContent
import io.ktor.util.AttributeKey
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Hand-written client for the sync server's REST and WebSocket API. Every request carries
 * `Shinsou-Api-Version: 1`; failures surface as [SyncApiException] with the server's error code.
 */
/**
 * [refreshHttp] is a transport that neither repeats a request on its own nor follows redirects (one send is one POST on the wire). It carries the
 * refresh request and every upload whose content passed the repository gate (push, staged transition records): a transport retry would send the
 * same body again after the gate's answer may have changed (docs/architecture/0017), so retries stay with the callers, which ask the gate each time.
 * Everything else goes through [http].
 */
internal class SyncApi(http: HttpClient, private val refreshHttp: HttpClient = http) {
    private val client = http

    init {
        // The last look before a request is handed to the engine (ADR-0015 §11.17.3): a refresh that carries a send gate is only sent while the gate says so, whatever
        // happened to the call before it got here (a device that slept, a queue). Without the attribute nothing happens.
        refreshHttp.sendPipeline.intercept(HttpSendPipeline.Monitoring) {
            val gate = context.attributes.getOrNull(SEND_GATE)
            if (gate != null && !gate()) throw RefreshNotSent()
        }
    }
    private val webSocketClient by lazy {
        http.config {
            install(WebSockets) { pingIntervalMillis = PING_INTERVAL_MILLIS }
        }
    }

    suspend fun instance(baseUrl: String): WireInstance =
        call(baseUrl, HttpMethod.Get, "/.well-known/shinsou", null, null, null, WireInstance.serializer())

    suspend fun register(baseUrl: String, request: WireRegisterRequest): WireSession = call(
        baseUrl, HttpMethod.Post, "/api/v1/auth/register", null, request, WireRegisterRequest.serializer(), WireSession.serializer(),
    )

    suspend fun login(baseUrl: String, request: WireLoginRequest): WireSession = call(
        baseUrl, HttpMethod.Post, "/api/v1/auth/login", null, request, WireLoginRequest.serializer(), WireSession.serializer(),
    )

    /** [sendGate]: asked right before the request is handed to the engine; when it says no, nothing is sent and the failure's cause is [RefreshNotSent]. */
    suspend fun refresh(baseUrl: String, refreshToken: String, installationSecret: String? = null, attemptId: String? = null, sendGate: (() -> Boolean)? = null): WireTokens = call(
        baseUrl, HttpMethod.Post, "/api/v1/auth/refresh", null, WireRefreshRequest(refreshToken, installationSecret, attemptId),
        WireRefreshRequest.serializer(), WireTokens.serializer(), transport = refreshHttp, sendGate = sendGate,
    )

    suspend fun logout(baseUrl: String, token: String) {
        send(baseUrl, HttpMethod.Post, "/api/v1/auth/logout", token)
    }

    suspend fun listDevices(baseUrl: String, token: String): List<WireDevice> = call(
        baseUrl, HttpMethod.Get, "/api/v1/devices", token, null, null, WireDevices.serializer(),
    ).devices

    suspend fun renameDevice(baseUrl: String, token: String, id: String, name: String): WireDevice = call(
        baseUrl, HttpMethod.Patch, "/api/v1/devices/$id", token, WireRename(name), WireRename.serializer(), WireDevice.serializer(),
    )

    suspend fun signOutDevice(baseUrl: String, token: String, id: String) {
        send(baseUrl, HttpMethod.Delete, "/api/v1/devices/$id", token)
    }

    /**
     * [epochState] is the `Shinsou-E2EE-Epoch` precondition (`<encryption>:<epoch>`, e.g. `none:0`) this cycle encrypts
     * under: the server refuses (409 `e2ee_state_mismatch`, nothing written) when the account is in another state.
     */
    suspend fun push(baseUrl: String, token: String, request: WirePushRequest, epochState: String): WirePushResponse = call(
        baseUrl, HttpMethod.Post, "/api/v1/sync/push", token, request, WirePushRequest.serializer(), WirePushResponse.serializer(),
        epochState = epochState, transport = refreshHttp, uploadTimeouts = true,
    )

    /**
     * [pull]: the server's full-pull cursor (only with `since > 0`): the page is then read without the GC floor (ADR-0015 §11.16).
     * [fullDownload] marks a page of a download that began at `since=0` (docs/architecture/0017): the server then skips its 410 floor
     * check, and the page says its tombstone floor ([WireChanges.floor]) so a purge between two pages is seen. A server that does not
     * know either parameter ignores it.
     */
    @Suppress("LongParameterList") // The query of a page: cursor, encryption state, pull cursor (ADR-0015) and the full download flag (docs/architecture/0017).
    suspend fun changes(
        baseUrl: String,
        token: String,
        since: Long,
        epochState: String,
        pull: String? = null,
        fullDownload: Boolean = false,
    ): WireChanges =
        call<Unit, WireChanges>(
            baseUrl, HttpMethod.Get, "/api/v1/sync/changes?since=$since&limit=$PAGE_SIZE" +
                pull.orEmpty().let { if (it.isEmpty()) "" else "&pull=${it.encodeURLParameter()}" } + (if (fullDownload) "&full=1" else ""),
            token, null, null, WireChanges.serializer(), epochState = epochState,
        )

    // ---- sharing ----------------------------------------------------------------------------

    suspend fun searchUsers(baseUrl: String, token: String, query: String, limit: Int): List<WireUserSummary> = call<Unit, WireUserList>(
        baseUrl, HttpMethod.Get, "/api/v1/users?q=${query.encodeURLParameter()}&limit=$limit", token, null, null, WireUserList.serializer(),
    ).users

    /** [relation] is `following`, `followers` or `blocks`. */
    suspend fun listRelation(baseUrl: String, token: String, relation: String, offset: Int, limit: Int): WireUserPage =
        call<Unit, WireUserPage>(
            baseUrl, HttpMethod.Get, "/api/v1/me/$relation?offset=$offset&limit=$limit", token, null, null, WireUserPage.serializer(),
        )

    /** Adds ([on]) or removes a follow (`following`) or a block (`blocks`). */
    suspend fun setRelation(baseUrl: String, token: String, relation: String, userId: String, on: Boolean) {
        send(
            baseUrl, if (on) HttpMethod.Put else HttpMethod.Delete, "/api/v1/me/$relation/${userId.encodeURLPathPart()}", token,
        )
    }

    suspend fun sharingPreferences(baseUrl: String, token: String): WireSharingPreferences = call<Unit, WireSharingPreferences>(
        baseUrl, HttpMethod.Get, "/api/v1/me/sharing", token, null, null, WireSharingPreferences.serializer(),
    )

    suspend fun setSharingPreferences(baseUrl: String, token: String, receiveFrom: String): WireSharingPreferences = call(
        baseUrl, HttpMethod.Put, "/api/v1/me/sharing", token, WireSharingPreferences(receiveFrom),
        WireSharingPreferences.serializer(), WireSharingPreferences.serializer(),
    )

    suspend fun listShares(baseUrl: String, token: String, sent: Boolean, offset: Int, limit: Int): WireSharePage = call<Unit, WireSharePage>(
        baseUrl, HttpMethod.Get, "/api/v1/shares?box=${if (sent) "sent" else "inbox"}&offset=$offset&limit=$limit", token,
        null, null, WireSharePage.serializer(),
    )

    suspend fun pendingShares(baseUrl: String, token: String): Int = call<Unit, WireShareSummary>(
        baseUrl, HttpMethod.Get, "/api/v1/shares/summary", token, null, null, WireShareSummary.serializer(),
    ).pending

    suspend fun createShare(baseUrl: String, token: String, request: WireShareRequest): WireShare = call(
        baseUrl, HttpMethod.Post, "/api/v1/shares", token, request, WireShareRequest.serializer(), WireShare.serializer(),
    )

    /** [action] is `accept` or `dismiss`. */
    suspend fun answerShare(baseUrl: String, token: String, id: String, action: String): WireShare = call<Unit, WireShare>(
        baseUrl, HttpMethod.Post, "/api/v1/shares/${id.encodeURLPathPart()}/$action", token, null, null, WireShare.serializer(),
    )

    suspend fun deleteShare(baseUrl: String, token: String, id: String) {
        send(baseUrl, HttpMethod.Delete, "/api/v1/shares/${id.encodeURLPathPart()}", token)
    }

    // ---- E2EE (e2ee.md §10) -----------------------------------------------------------------

    /** The account's encryption state with the keyring (`keyringVersion` in the body is the ETag's value). */
    suspend fun e2eeStatus(baseUrl: String, token: String): WireE2eeStatus = call<Unit, WireE2eeStatus>(
        baseUrl, HttpMethod.Get, "/api/v1/me/e2ee", token, null, null, WireE2eeStatus.serializer(),
    )

    /** Replaces the keyring; [version] is the `keyringVersion` the caller read (If-Match). */
    suspend fun putKeyring(baseUrl: String, token: String, keyring: Keyring, version: Long): Long = call(
        baseUrl, HttpMethod.Put, "/api/v1/me/e2ee/keyring", token, keyring, Keyring.serializer(), WireKeyringVersion.serializer(),
        ifMatch = "\"$version\"",
    ).keyringVersion

    /**
     * `POST /me/e2ee/transitions` (e2ee.md §10.3.3): starts a staged transition ([WireStartRequest.keyring] is the draft for the new
     * epoch, sent as an explicit `null` for `none`). The same id with the same content answers again, which is how a lost answer is
     * confirmed.
     */
    suspend fun startTransition(baseUrl: String, token: String, request: WireStartRequest): WireTransition {
        val body = buildJsonObject {
            put("id", request.id)
            put("to", request.to)
            put("fromEpoch", request.fromEpoch)
            put("keyring", request.keyring?.let { SyncWireJson.encodeToJsonElement(Keyring.serializer(), it) } ?: JsonNull)
        }
        return call(baseUrl, HttpMethod.Post, "/api/v1/me/e2ee/transitions", token, body, JsonObject.serializer(), WireTransition.serializer())
    }

    /** `GET /me/e2ee/transitions/{id}`: any device of the account may ask. */
    suspend fun transition(baseUrl: String, token: String, id: String): WireTransition = call<Unit, WireTransition>(
        baseUrl, HttpMethod.Get, "/api/v1/me/e2ee/transitions/${id.encodeURLPathPart()}", token, null, null, WireTransition.serializer(),
    )

    /** `GET …/source` (creator device only): up to a page of source records after [after], only the ones without an up to date staged record when [pending]. */
    suspend fun transitionSource(baseUrl: String, token: String, id: String, after: Long, pending: Boolean): WireTransitionSource =
        call<Unit, WireTransitionSource>(
            baseUrl, HttpMethod.Get,
            "/api/v1/me/e2ee/transitions/${id.encodeURLPathPart()}/source?after=$after&limit=$PAGE_SIZE&pending=$pending",
            token, null, null, WireTransitionSource.serializer(),
        )

    /** `POST …/records` (creator device only): stages up to 500 records and their work descriptors. */
    suspend fun stageRecords(baseUrl: String, token: String, id: String, request: WireStageRequest): WireStageResponse = call(
        baseUrl, HttpMethod.Post, "/api/v1/me/e2ee/transitions/${id.encodeURLPathPart()}/records", token, request,
        WireStageRequest.serializer(), WireStageResponse.serializer(), transport = refreshHttp, uploadTimeouts = true,
    )

    /** `POST …/commit` (creator device only); answering again after a commit returns the same result. */
    suspend fun commitTransition(baseUrl: String, token: String, id: String, omitted: Int, omittedFields: Int): WireTransitionResult = call(
        baseUrl, HttpMethod.Post, "/api/v1/me/e2ee/transitions/${id.encodeURLPathPart()}/commit", token,
        WireCommitRequest(omitted, omittedFields), WireCommitRequest.serializer(), WireTransitionResult.serializer(),
    )

    /** `DELETE …/{id}`: any device of the account may abort; no re-authentication. */
    suspend fun abortTransition(baseUrl: String, token: String, id: String) {
        send(baseUrl, HttpMethod.Delete, "/api/v1/me/e2ee/transitions/${id.encodeURLPathPart()}", token)
    }

    /** `POST /me/e2ee/reset`: [fromEpoch] is the epoch this device believes the account is at (409 `epoch_conflict` otherwise, nothing deleted). */
    suspend fun e2eeReset(baseUrl: String, token: String, fromEpoch: Long): WireTransitionResult = call(
        baseUrl, HttpMethod.Post, "/api/v1/me/e2ee/reset", token, WireResetRequest("DELETE-SYNC-DATA", fromEpoch),
        WireResetRequest.serializer(), WireTransitionResult.serializer(),
    )

    /** 用密碼取得近期驗證（ADR-0015 §6.3 的 `POST /api/v1/auth/reauth`）；K1 定案後核對欄位。 */
    suspend fun reauth(baseUrl: String, token: String, password: String) {
        perform(
            ApiCall(baseUrl, HttpMethod.Post, "/api/v1/auth/reauth", token),
            WireReauthRequest(password),
            WireReauthRequest.serializer(),
        )
    }

    // ---- passkeys and password (docs/spec/passkey.md) ---------------------------------------

    /** 兌換瀏覽器交接的授權碼；`login`、`register` 不帶 [token]，其他 intent 要帶同一個帳號的權杖。 */
    suspend fun appAuthToken(baseUrl: String, token: String?, tokenPath: String, request: WireAppTokenRequest): WireAppTokenResponse = call(
        baseUrl, HttpMethod.Post, tokenPath, token, request, WireAppTokenRequest.serializer(), WireAppTokenResponse.serializer(),
    )

    suspend fun me(baseUrl: String, token: String): WireUser = call<Unit, WireUser>(
        baseUrl, HttpMethod.Get, "/api/v1/me", token, null, null, WireUser.serializer(),
    )

    suspend fun listPasskeys(baseUrl: String, token: String): List<WirePasskey> = call<Unit, WirePasskeyList>(
        baseUrl, HttpMethod.Get, "/api/v1/me/passkeys", token, null, null, WirePasskeyList.serializer(),
    ).passkeys

    suspend fun renamePasskey(baseUrl: String, token: String, id: String, name: String): WirePasskey = call(
        baseUrl, HttpMethod.Patch, "/api/v1/me/passkeys/${id.encodeURLPathPart()}", token, WireRename(name),
        WireRename.serializer(), WirePasskey.serializer(),
    )

    /** 需要近期驗證（403 `reauth_required`）；最後一種登入方式回 409 `last_login_method`。 */
    suspend fun deletePasskey(baseUrl: String, token: String, id: String) {
        send(baseUrl, HttpMethod.Delete, "/api/v1/me/passkeys/${id.encodeURLPathPart()}", token)
    }

    /** 有密碼的帳號帶 [currentPassword]；只用 Passkey 的帳號設第一個密碼則需要近期驗證。 */
    suspend fun setPassword(baseUrl: String, token: String, currentPassword: String?, newPassword: String) {
        perform(
            ApiCall(baseUrl, HttpMethod.Put, "/api/v1/me/password", token),
            WireSetPasswordRequest(currentPassword?.takeIf { it.isNotEmpty() }, newPassword),
            WireSetPasswordRequest.serializer(),
        )
    }

    /** 改為只用 Passkey：需要近期驗證與至少一把 Passkey。 */
    suspend fun removePassword(baseUrl: String, token: String) {
        send(baseUrl, HttpMethod.Delete, "/api/v1/me/password", token)
    }

    // ---- device hand-off v2 (e2ee.md §10.6) ----

    suspend fun createHandoff(baseUrl: String, token: String, commitment: String): WireHandoffCreated = call(
        baseUrl, HttpMethod.Post, HANDOFFS, token, WireHandoffCreateRequest(commitment),
        WireHandoffCreateRequest.serializer(), WireHandoffCreated.serializer(),
    )

    suspend fun listHandoffs(baseUrl: String, token: String): List<WireHandoffOffer> = call<Unit, WireHandoffList>(
        baseUrl, HttpMethod.Get, HANDOFFS, token, null, null, WireHandoffList.serializer(),
    ).handoffs

    suspend fun getHandoff(baseUrl: String, token: String, id: String): WireHandoffState = call<Unit, WireHandoffState>(
        baseUrl, HttpMethod.Get, handoffPath(id), token, null, null, WireHandoffState.serializer(),
    )

    suspend fun respondHandoff(baseUrl: String, token: String, id: String, response: WireHandoffRespond) {
        perform(
            ApiCall(baseUrl, HttpMethod.Post, "${handoffPath(id)}/respond", token),
            response,
            WireHandoffRespond.serializer(),
        )
    }

    suspend fun revealHandoff(baseUrl: String, token: String, id: String, reveal: WireHandoffReveal) {
        perform(ApiCall(baseUrl, HttpMethod.Post, "${handoffPath(id)}/reveal", token), reveal, WireHandoffReveal.serializer())
    }

    suspend fun deliverHandoff(baseUrl: String, token: String, id: String, sealed: String) {
        perform(
            ApiCall(baseUrl, HttpMethod.Post, "${handoffPath(id)}/deliver", token),
            WireHandoffDeliver(sealed),
            WireHandoffDeliver.serializer(),
        )
    }

    suspend fun cancelHandoff(baseUrl: String, token: String, id: String) {
        send(baseUrl, HttpMethod.Delete, handoffPath(id), token)
    }

    private fun handoffPath(id: String) = "$HANDOFFS/${id.encodeURLPathPart()}"

    /**
     * A disclosure never carries the work's repository address: it is optional on the wire, and the local descriptor may hold one the repository
     * gate no longer lets leave the device (docs/architecture/0017 I9). Leaving it out here covers every caller and every retry.
     */
    suspend fun discloseWork(baseUrl: String, token: String, work: WireWork): String = call(
        baseUrl, HttpMethod.Post, "/api/v1/works/disclose", token, WireDisclosureRequest(work.copy(repositoryUrl = null)),
        WireDisclosureRequest.serializer(), WireDisclosedHash.serializer(),
    ).hash

    suspend fun listDisclosures(baseUrl: String, token: String): List<WireDisclosure> = call<Unit, WireDisclosureList>(
        baseUrl, HttpMethod.Get, "/api/v1/me/disclosures", token, null, null, WireDisclosureList.serializer(),
    ).disclosures

    suspend fun deleteDisclosure(baseUrl: String, token: String, hash: String) {
        send(baseUrl, HttpMethod.Delete, "/api/v1/me/disclosures/${hash.encodeURLPathPart()}", token)
    }

    // ---- reviews ----------------------------------------------------------------------------

    suspend fun workPage(baseUrl: String, token: String, hash: String): WireWorkPage = call<Unit, WireWorkPage>(
        baseUrl, HttpMethod.Get, "/api/v1/works/${hash.encodeURLPathPart()}", token, null, null, WireWorkPage.serializer(),
    )

    /** [sort] is `newest` or `helpful`. */
    suspend fun listReviews(baseUrl: String, token: String, hash: String, sort: String, offset: Int, limit: Int): WireReviewPage =
        call<Unit, WireReviewPage>(
            baseUrl, HttpMethod.Get, "/api/v1/works/${hash.encodeURLPathPart()}/reviews?sort=${sort.encodeURLParameter()}&offset=$offset&limit=$limit",
            token, null, null, WireReviewPage.serializer(),
        )

    suspend fun putReview(baseUrl: String, token: String, hash: String, input: WireReviewInput): WireReview = call(
        baseUrl, HttpMethod.Put, "/api/v1/works/${hash.encodeURLPathPart()}/review", token, input,
        WireReviewInput.serializer(), WireReview.serializer(),
    )

    suspend fun deleteReview(baseUrl: String, token: String, hash: String) {
        send(baseUrl, HttpMethod.Delete, "/api/v1/works/${hash.encodeURLPathPart()}/review", token)
    }

    suspend fun setHelpful(baseUrl: String, token: String, reviewId: String, on: Boolean): WireVote = call<Unit, WireVote>(
        baseUrl, if (on) HttpMethod.Put else HttpMethod.Delete, "/api/v1/reviews/${reviewId.encodeURLPathPart()}/helpful", token,
        null, null, WireVote.serializer(),
    )

    suspend fun listReplies(baseUrl: String, token: String, reviewId: String, offset: Int, limit: Int): WireReplyPage =
        call<Unit, WireReplyPage>(
            baseUrl, HttpMethod.Get, "/api/v1/reviews/${reviewId.encodeURLPathPart()}/replies?offset=$offset&limit=$limit",
            token, null, null, WireReplyPage.serializer(),
        )

    suspend fun createReply(baseUrl: String, token: String, reviewId: String, body: String): WireReply = call(
        baseUrl, HttpMethod.Post, "/api/v1/reviews/${reviewId.encodeURLPathPart()}/replies", token, WireReplyInput(body),
        WireReplyInput.serializer(), WireReply.serializer(),
    )

    suspend fun deleteReply(baseUrl: String, token: String, replyId: String) {
        send(baseUrl, HttpMethod.Delete, "/api/v1/replies/${replyId.encodeURLPathPart()}", token)
    }

    /** [target] is `reviews` or `replies`. */
    suspend fun report(baseUrl: String, token: String, target: String, id: String, input: WireReportInput): WireReport = call(
        baseUrl, HttpMethod.Post, "/api/v1/$target/${id.encodeURLPathPart()}/report", token, input,
        WireReportInput.serializer(), WireReport.serializer(),
    )

    /**
     * Holds a WebSocket open and reports every `{"seq": N}` message. Returns when the server (or
     * network) closes the connection; cancellation closes it from our side.
     */
    suspend fun stream(baseUrl: String, token: String, onEvent: suspend (String) -> Unit = {}, onSeq: suspend (Long) -> Unit) {
        val wsUrl = when {
            baseUrl.startsWith("https://") -> "wss://" + baseUrl.removePrefix("https://")
            else -> "ws://" + baseUrl.removePrefix("http://")
        } + "/api/v1/sync/stream"
        try {
            webSocketClient.webSocket(
                urlString = wsUrl,
                request = {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(API_VERSION_HEADER, API_VERSION)
                    header(E2EE_HEADER, E2EE_HEADER_VALUE)
                    // The session lives for hours; the request timeout is for plain calls.
                    timeout {
                        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                        socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    }
                },
            ) {
                for (frame in incoming) {
                    if (frame is Frame.Text) {
                        // A frame this client does not understand is skipped; the stream carries on.
                        val message = runCatchingCancellable {
                            SyncWireJson.decodeFromString(WireStreamMessage.serializer(), frame.readText())
                        }.getOrNull() ?: continue
                        // An event message carries no sequence number.
                        if (message.event != null) onEvent(message.event) else onSeq(message.seq)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SyncApiException) {
            throw error
        } catch (error: Throwable) {
            throw streamFailure(error)
        }
    }

    /** The handshake's refusal keeps its HTTP status: a 401 is a token to refresh, not a network failure. */
    private fun streamFailure(error: Throwable): SyncApiException {
        val status = handshakeStatus(error)
        return when (status) {
            null -> SyncApiException(0, "network", error.message ?: "WebSocket failed", cause = error)
            HTTP_UNAUTHORIZED -> SyncApiException(HTTP_UNAUTHORIZED, "unauthorized", "The event stream refused the token", cause = error)
            else -> SyncApiException(status, "http_$status", error.message ?: "WebSocket failed", cause = error)
        }
    }

    /** A request whose 2xx answer must carry a JSON body; an empty one is a [SyncApiException]. */
    private suspend fun <B, R> call(
        baseUrl: String,
        method: HttpMethod,
        path: String,
        token: String?,
        body: B?,
        bodySerializer: KSerializer<B>?,
        responseSerializer: KSerializer<R>,
        ifMatch: String? = null,
        epochState: String? = null,
        transport: HttpClient = client,
        sendGate: (() -> Boolean)? = null,
        uploadTimeouts: Boolean = false,
    ): R = decode(
        responseSerializer,
        perform(ApiCall(baseUrl, method, path, token, ifMatch, epochState, uploadTimeouts), body, bodySerializer, transport, sendGate),
        path,
    )

    private fun <R> decode(serializer: KSerializer<R>, reply: Reply, path: String): R {
        if (reply.status == 204 || reply.text.isBlank()) {
            throw SyncApiException(reply.status, "empty_response", "The sync server sent no body for $path")
        }
        return try {
            SyncWireJson.decodeFromString(serializer, reply.text)
        } catch (error: Throwable) {
            throw SyncApiException(reply.status, "bad_response", "Unexpected server response", cause = error)
        }
    }

    /** A request whose answer carries nothing we read. */
    private suspend fun send(baseUrl: String, method: HttpMethod, path: String, token: String?) {
        perform<Unit>(ApiCall(baseUrl, method, path, token), null, null)
    }

    /** Where a request goes and who sends it; [ifMatch] is the quoted ETag of an optimistic update. */
    @Suppress("LongParameterList") // A plain description of one request: where, who, and its preconditions.
    private class ApiCall(
        val baseUrl: String,
        val method: HttpMethod,
        val path: String,
        val token: String?,
        val ifMatch: String? = null,
        /** `Shinsou-E2EE-Epoch` of a sync request. */
        val epochState: String? = null,
        /** An upload: it keeps the ordinary client's longer timeouts whichever transport carries it. */
        val upload: Boolean = false,
    )

    /** A 2xx answer: its status and body text. */
    private class Reply(val status: Int, val text: String)

    /** Sends the request and returns the 2xx answer; any other outcome throws. */
    private suspend fun <B> perform(
        call: ApiCall,
        body: B?,
        bodySerializer: KSerializer<B>?,
        transport: HttpClient = client,
        sendGate: (() -> Boolean)? = null,
    ): Reply {
        val reply = try {
            val response = transport.request {
                if (sendGate != null) attributes.put(SEND_GATE, sendGate)
                // An upload on the single-send transport keeps the time the ordinary client gives a large body.
                if (call.upload) {
                    timeout {
                        requestTimeoutMillis = UPLOAD_TIMEOUT_MILLIS
                        connectTimeoutMillis = UPLOAD_CONNECT_TIMEOUT_MILLIS
                        socketTimeoutMillis = UPLOAD_TIMEOUT_MILLIS
                    }
                }
                method = call.method
                url(call.baseUrl + call.path)
                header(API_VERSION_HEADER, API_VERSION)
                // 這個用戶端支援 E2EE：伺服器據此決定要不要接受加密帳號的請求（e2ee.md §9）。
                if (call.path.startsWith("/api/v1/sync/")) header(E2EE_HEADER, E2EE_HEADER_VALUE)
                if (call.epochState != null) header(E2EE_EPOCH_HEADER, call.epochState)
                if (call.ifMatch != null) header(HttpHeaders.IfMatch, call.ifMatch)
                header(HttpHeaders.Accept, "application/json")
                if (call.token != null) header(HttpHeaders.Authorization, "Bearer ${call.token}")
                if (body != null && bodySerializer != null) {
                    setBody(TextContent(SyncWireJson.encodeToString(bodySerializer, body), ContentType.Application.Json))
                }
            }
            Reply(response.status.value, response.bodyAsText())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw SyncApiException(0, "network", error.message ?: error::class.simpleName.orEmpty(), cause = error)
        }
        return reply.requireSuccess()
    }

    private fun Reply.requireSuccess(): Reply {
        if (status !in 200..299) throw failure(status, text)
        return this
    }

    private fun failure(status: Int, text: String): SyncApiException {
        // A parse probe: an error body that is not the server's envelope falls back to the status.
        val envelope = runCatching { SyncWireJson.decodeFromString(WireErrorEnvelope.serializer(), text) }.getOrNull()
        val code = envelope?.error?.code?.takeIf { it.isNotEmpty() } ?: when (status) {
            401 -> "unauthorized"
            410 -> "resync_required"
            426 -> "unsupported_api_version"
            429 -> "rate_limited"
            else -> "http_$status"
        }
        val message = envelope?.error?.message?.takeIf { it.isNotEmpty() } ?: "HTTP $status"
        typedE2eeException(code, message, envelope?.error)?.let { return it }
        return SyncApiException(
            status = status,
            code = code,
            message = message,
            retryAfterSeconds = envelope?.error?.retryAfterSeconds,
            epoch = envelope?.error?.epoch ?: envelope?.epoch,
        ).also {
            it.lastResetEpoch = envelope?.error?.lastResetEpoch
            it.reason = envelope?.error?.reason
        }
    }

    companion object {
        private val SEND_GATE = AttributeKey<() -> Boolean>("shinsou.refresh.sendGate")

        private const val HTTP_UNAUTHORIZED = 401
        private const val HANDOFFS = "/api/v1/me/e2ee/handoffs"
        private val HANDSHAKE_STATUS = Regex("""expected status code 101 but was:? (\d{3})""")

        /**
         * The HTTP status the WebSocket upgrade was refused with, read from the failure (Ktor reports it in the message of its
         * handshake exception, or as a [ResponseException]); null for any other failure.
         */
        fun handshakeStatus(error: Throwable): Int? = generateSequence(error) { it.cause }.take(MAX_CAUSES).firstNotNullOfOrNull { failure ->
            (failure as? ResponseException)?.response?.status?.value
                ?: HANDSHAKE_STATUS.find(failure.message.orEmpty())?.groupValues?.get(1)?.toInt()
        }

        private const val MAX_CAUSES = 8
        const val API_VERSION_HEADER: String = "Shinsou-Api-Version"
        const val API_VERSION: String = "1"
        const val E2EE_HEADER: String = "Shinsou-E2EE"
        const val E2EE_HEADER_VALUE: String = "1"
        const val E2EE_EPOCH_HEADER: String = "Shinsou-E2EE-Epoch"
        const val PAGE_SIZE: Int = 500
        private const val PING_INTERVAL_MILLIS: Long = 25_000L
        private const val UPLOAD_TIMEOUT_MILLIS: Long = 45_000L
        private const val UPLOAD_CONNECT_TIMEOUT_MILLIS: Long = 20_000L
    }
}

/** The send gate of a refresh said no: the request was never handed to the transport. */
internal class RefreshNotSent : Exception("The refresh was not sent: its window passed before the transport")
