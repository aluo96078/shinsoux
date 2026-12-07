package dev.shinsou.kmp.sync.v3

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.KSerializer

/**
 * In-process stand-in for shinsou-server used by the unit tests: the same LWW merge as the real
 * server ([LwwMerge]), per-account seq numbers, token rotation and a tombstone floor for 410.
 */
internal class FakeSyncServer {
    val baseUrl = "http://127.0.0.1:8787"

    private class Account(val id: String, val username: String, val password: String) {
        var seq = 0L
        var floor = 0L
        val records = LinkedHashMap<Pair<String, String>, Stored>()
        val works = HashMap<String, WireWork>()
        val devices = ArrayList<WireDevice>()
    }

    private class Stored(var state: RecordState, var seq: Long, var workHash: String?, var unitRemoteId: String?)

    private val accounts = HashMap<String, Account>()
    private val accessTokens = HashMap<String, Pair<Account, String>>() // token -> account, device id
    private val tokenOwners = HashMap<String, Account>() // every access token ever issued, for the guard of an attempt that is refused
    private val refreshTokens = HashMap<String, Pair<Account, String>>()
    private val usedRefreshTokens = HashSet<String>()
    private var counter = 0
    var requests = ArrayList<String>()
    var nowMillis: () -> Long = { System.currentTimeMillis() }
    var failNextPushWith: Int? = null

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
    var legacyServer = false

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

    /** Answers at most this many records a page, whatever the client asks for. */
    var pageLimit: Int? = null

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

    /** Every record a pull handed out, as `kind:key@seq`, in order: a repeat means a change was pulled twice. */
    val pulledRecords: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    var maxBatch = 0

    val engine = MockEngine { request -> handle(request) }
    fun client() = HttpClient(engine)

    fun accountWork(username: String, hash: String): WireWork? = accounts[username]?.works?.get(hash)

    fun accountRecords(username: String): Map<Pair<String, String>, RecordState> =
        accounts.getValue(username).records.mapValues { it.value.state }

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

    /** Invalidates every access token so the next call must refresh. */
    fun expireAccessTokens() = accessTokens.clear()

    private fun MockRequestHandleScope.json(status: HttpStatusCode, body: String) = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )

    private fun <T> MockRequestHandleScope.ok(serializer: KSerializer<T>, value: T, status: HttpStatusCode = HttpStatusCode.OK) =
        json(status, SyncWireJson.encodeToString(serializer, value))

    private fun MockRequestHandleScope.error(status: HttpStatusCode, code: String) =
        json(status, """{"error":{"code":"$code","message":"$code"}}""")

    private fun body(request: HttpRequestData): String = (request.body as? TextContent)?.text.orEmpty()

    private fun auth(request: HttpRequestData): Pair<Account, String>? =
        request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.let { accessTokens[it] }

    private fun session(account: Account, deviceName: String, platform: String) =
        run {
            counter++
            val device = WireDevice(
                id = "00000000-0000-4000-8000-%012d".format(counter),
                syncDeviceId = "dev-$counter",
                name = deviceName,
                platform = platform,
                current = true,
            )
            account.devices += device
            val access = "access-${counter}-0"
            val refresh = "refresh-${counter}-0"
            accessTokens[access] = account to device.id
            tokenOwners[access] = account
            refreshTokens[refresh] = account to device.id
            WireSession(
                accessToken = access,
                accessTokenExpiresAt = nowMillis() + 15 * 60_000L,
                refreshToken = refresh,
                user = WireUser(account.id, account.username),
                device = device,
            )
        }

    private fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
        val path = request.url.encodedPath
        requests += "${request.method.value} $path"
        require(request.headers["Shinsou-Api-Version"] == "1") { "Missing Shinsou-Api-Version header on $path" }
        return when {
            path == "/.well-known/shinsou" -> ok(
                WireInstance.serializer(),
                WireInstance(name = "Fake", description = "test", registration = "open"),
            )
            path == "/api/v1/auth/register" && request.method == HttpMethod.Post -> {
                val req = SyncWireJson.decodeFromString(WireRegisterRequest.serializer(), body(request))
                if (accounts.containsKey(req.username)) return error(HttpStatusCode.Conflict, "username_taken")
                val account = Account("account-${req.username}", req.username, req.password).also { accounts[req.username] = it }
                ok(WireSession.serializer(), session(account, req.device.name, req.device.platform), HttpStatusCode.Created)
            }
            path == "/api/v1/auth/login" && request.method == HttpMethod.Post -> {
                val req = SyncWireJson.decodeFromString(WireLoginRequest.serializer(), body(request))
                val account = accounts[req.username]?.takeIf { it.password == req.password }
                    ?: return error(HttpStatusCode.Unauthorized, "invalid_credentials")
                ok(WireSession.serializer(), session(account, req.device.name, req.device.platform))
            }
            path == "/api/v1/auth/refresh" -> {
                val token = SyncWireJson.decodeFromString(WireRefreshRequest.serializer(), body(request)).refreshToken
                if (token in usedRefreshTokens) return error(HttpStatusCode.Unauthorized, "refresh_token_reused")
                val owner = refreshTokens.remove(token) ?: return error(HttpStatusCode.Unauthorized, "unauthorized")
                usedRefreshTokens += token
                counter++
                val access = "access-$counter"
                val refresh = "refresh-$counter"
                accessTokens[access] = owner
                tokenOwners[access] = owner.first
                refreshTokens[refresh] = owner
                ok(WireTokens.serializer(), WireTokens(access, nowMillis() + 15 * 60_000L, refresh))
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

    private fun MockRequestHandleScope.authed(request: HttpRequestData, path: String, account: Account, deviceId: String): HttpResponseData =
        when {
            path == "/api/v1/auth/logout" -> {
                accessTokens.entries.removeAll { it.value.second == deviceId }
                respond("", HttpStatusCode.NoContent)
            }
            path == "/api/v1/devices" && request.method == HttpMethod.Get -> ok(
                WireDevices.serializer(),
                WireDevices(account.devices.map { it.copy(current = it.id == deviceId) }),
            )
            path.startsWith("/api/v1/devices/") && request.method == HttpMethod.Patch -> {
                val id = path.substringAfterLast('/')
                val name = SyncWireJson.decodeFromString(WireRename.serializer(), body(request)).name
                val index = account.devices.indexOfFirst { it.id == id }
                if (index < 0) return error(HttpStatusCode.NotFound, "not_found")
                account.devices[index] = account.devices[index].copy(name = name)
                ok(WireDevice.serializer(), account.devices[index].copy(current = id == deviceId))
            }
            path.startsWith("/api/v1/devices/") && request.method == HttpMethod.Delete -> {
                val id = path.substringAfterLast('/')
                if (!account.devices.removeIf { it.id == id }) return error(HttpStatusCode.NotFound, "not_found")
                respond("", HttpStatusCode.NoContent)
            }
            path == "/api/v1/sync/push" -> push(request, account)
            path == "/api/v1/sync/changes" -> changes(request, account)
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
        val text = body(request)
        pushBodyBytes += text.encodeToByteArray().size
        val req = SyncWireJson.decodeFromString(WirePushRequest.serializer(), text)
        if (pushBodyBytes.last() > MAX_BODY_BYTES) return error(HttpStatusCode.PayloadTooLarge, "payload_too_large")
        onPush?.invoke()
        failNextPushWith?.let { status ->
            failNextPushWith = null
            return error(HttpStatusCode.fromValue(status), "internal")
        }
        if (req.since != 0L && req.since < account.floor) return error(HttpStatusCode.Gone, "resync_required").also { goneCount++ }
        maxBatch = maxOf(maxBatch, req.records.size)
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
        for (record in req.records) {
            if (record.kind == SyncKinds.UNIT) {
                val work = account.works[record.work] ?: continue
                val expected = WorkKey(1, work.packageId, work.sourceId, work.remoteId).unitHash(record.unitRemoteId.orEmpty())
                if (expected != record.key) return error(HttpStatusCode.UnprocessableEntity, "invalid_key")
            }
        }
        val results = req.records.map { record ->
            val id = record.kind to record.key
            if (record.kind in unknownKinds) return@map WirePushResult(record.kind, record.key, "rejected:invalid_record")
            val input = PushInput(
                fields = record.fields?.toMap().orEmpty(),
                clocks = record.clocks.orEmpty(),
                deleted = record.deleted?.let { DeletedRegister(it.value, it.clock) },
            )
            val workHash = record.work ?: record.key.takeIf { SyncKinds.needsWork(record.kind, it) }
            if (workHash != null && workHash !in account.works) {
                return@map WirePushResult(record.kind, record.key, "rejected:unknown_work")
            }
            val existing = account.records[id]
            when (val outcome = LwwMerge.merge(existing?.state, input, nowMillis())) {
                is MergeOutcome.Rejected -> WirePushResult(record.kind, record.key, outcome.wire)
                is MergeOutcome.Unchanged -> WirePushResult(
                    record.kind, record.key, "unchanged",
                    existing?.let { wire(account, id, it) },
                )
                is MergeOutcome.Applied -> {
                    account.seq++
                    val stored = existing ?: Stored(outcome.state, account.seq, workHash, record.unitRemoteId).also { account.records[id] = it }
                    stored.state = outcome.state
                    stored.seq = account.seq
                    if (record.unitRemoteId != null) stored.unitRemoteId = record.unitRemoteId
                    WirePushResult(record.kind, record.key, "applied", wire(account, id, stored))
                }
            }
        }
        if (loseNextPushResponse) {
            loseNextPushResponse = false
            return error(HttpStatusCode.ServiceUnavailable, "internal")
        }
        return ok(WirePushResponse.serializer(), WirePushResponse(results, account.seq))
    }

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
                !record.fields.isNullOrEmpty() || !record.clocks.isNullOrEmpty() -> "a removal that carries fields ${record.fields?.keys}"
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

    private fun wire(account: Account, id: Pair<String, String>, s: Stored) = WireRecord(
        kind = id.first,
        key = id.second,
        seq = s.seq,
        work = s.workHash?.let { account.works[it] },
        unitRemoteId = s.unitRemoteId,
        fields = JsonObject(s.state.fields.mapValues { it.value.value }),
        clocks = s.state.fields.mapValues { it.value.clock },
        deleted = s.state.deleted?.let { WireDeleted(it.value, it.clock) },
        cleared = s.state.cleared,
    )

    private fun MockRequestHandleScope.changes(request: HttpRequestData, account: Account): HttpResponseData {
        val since = request.url.parameters["since"]!!.toLong()
        onPull?.invoke(since)
        val limit = pageLimit ?: request.url.parameters["limit"]?.toInt() ?: 500
        // full=1: a page of a download from the beginning, which a floor above its start does not cut short (as the real server).
        val fullDownload = request.url.parameters["full"] == "1" && !legacyServer
        if (fullDownload && since != 0L) fullDownloadPages++
        if (since != 0L && since < account.floor && !fullDownload) return error(HttpStatusCode.Gone, "resync_required").also { goneCount++ }
        if (since != 0L && inFullPull && goneOnNextFullPullPage) {
            goneOnNextFullPullPage = false
            inFullPull = false
            return error(HttpStatusCode.Gone, "resync_required").also { goneCount++ }
        }
        if (since == 0L) {
            failNextFullPullWith?.let { status ->
                failNextFullPullWith = null
                return error(HttpStatusCode.fromValue(status), "internal")
            }
            fullPulls++
            onFullPull?.invoke()
        }
        val page = account.records.entries.filter { it.value.seq > since }.sortedBy { it.value.seq }
        val slice = page.take(limit)
        inFullPull = (since == 0L || inFullPull) && page.size > limit
        slice.forEach { pulledRecords += "${it.key.first}:${it.key.second}@${it.value.seq}" }
        return ok(
            WireChanges.serializer(),
            WireChanges(
                records = slice.map { wire(account, it.key, it.value) },
                nextSince = when {
                    page.size > limit -> slice.last().value.seq
                    // As the real server: the last record's seq, and at the end of a download from the start no less than the floor.
                    !legacyServer && (fullDownload || since == 0L) -> maxOf(slice.lastOrNull()?.value?.seq ?: since, account.floor)
                    else -> slice.lastOrNull()?.value?.seq ?: since
                },
                hasMore = page.size > limit,
                floor = account.floor.takeUnless { legacyServer },
            ),
        )
    }

    private companion object {
        /** What the real server takes of a push body (`MaxBodyBytes`). */
        const val MAX_BODY_BYTES = 1 shl 20
    }
}
