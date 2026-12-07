package dev.shinsou.kmp.plugin.sandbox

import dev.shinsou.kmp.plugin.storage.hostCookieSession
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.plugin.storage.PluginCookie
import dev.shinsou.kmp.plugin.storage.PluginCredential
import dev.shinsou.kmp.plugin.model.PluginExecutionLimits
import dev.shinsou.kmp.plugin.network.PluginHttpRequest
import dev.shinsou.kmp.plugin.network.PluginNetworkClient
import dev.shinsou.kmp.plugin.network.PluginHttpResponse
import dev.shinsou.kmp.plugin.storage.PluginJson
import dev.shinsou.kmp.plugin.model.PluginResourceLimitException
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.runtime.ScriptPluginEnvironment
import dev.shinsou.kmp.plugin.model.SourceIndexEntry
import dev.shinsou.kmp.plugin.storage.canonicalCookieDomain
import dev.shinsou.kmp.plugin.runtime.currentSystemEventContext
import dev.shinsou.kmp.plugin.network.encodeBoundedPluginBatchResponseBodies
import dev.shinsou.kmp.plugin.events.PluginEventDisposition
import dev.shinsou.kmp.plugin.events.PluginEventReceipt
import dev.shinsou.kmp.plugin.events.PluginSystemEventGateway
import dev.shinsou.kmp.plugin.browser.executeWithNetworkPolicy
import dev.shinsou.kmp.plugin.network.isPluginCookiePublicSuffix
import dev.shinsou.kmp.plugin.storage.isValidCookieDomainSyntax
import dev.shinsou.kmp.plugin.network.normalizePluginOrigins
import dev.shinsou.kmp.plugin.model.pluginJsonShapeWithin
import dev.shinsou.kmp.plugin.model.pluginUtf8ByteCountAtMost
import dev.shinsou.kmp.plugin.browser.preparePluginBrowserSessionRequest
import dev.shinsou.kmp.plugin.runtime.submitLegacyLoginCompatibility
import io.ktor.http.Url
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Sandbox-tier policy that is the sandbox's own (ADR-0002 §5.1, §6).
 * Values come from the host's permission records, never from the sandbox.
 */
internal data class SandboxBridgePolicy(
    /** `getCookie`/`getCookies` (the ADR's sensitive COOKIE_READ grant); off unless the user granted it. */
    val allowCookieRead: Boolean = false,
)

/**
 * Host-side state of one sandbox invocation. The dispatcher checks it on every bridge call, so a
 * call that arrives after revocation, an update or the end of the invocation is refused.
 */
internal class SandboxInvocation(
    val callId: Long,
    val generation: Long,
    /** True only for the host-started `login` hook: the one place passwords may be read or written (§6.4). */
    val loginInvocation: Boolean = false,
) {
    /** Guarded by [counterLock]: sync and async calls of one invocation run concurrently. */
    internal var bridgeCalls: Int = 0
    internal val counterLock = Mutex()

    @Volatile
    internal var closed: Boolean = false
}

/**
 * Executes the sandbox's `BridgeCall`/`AsyncBridgeCall` frames against host services
 * (ADR-0002 §5.1). Operation names and JSON argument arrays are the same as the existing
 * `bridge.*` API, so unmodified scripts keep working; the policy is the sandbox tier's:
 *
 * - every call counts towards [PluginExecutionLimits.maxBridgeCallsPerInvocation] and re-checks
 *   the runtime generation;
 * - failures are stable [SandboxErrorCode]s only, never host exception text;
 * - DOM operations and logging never reach the host (they run inside the sandbox), so they are
 *   [SandboxErrorCode.UNKNOWN_OPERATION] here;
 * - cookie values are readable only with [SandboxBridgePolicy.allowCookieRead] and only for
 *   `credentialOrigins`; cookies can only be written for those origins (or a registrable parent);
 * - passwords are reachable only during a [SandboxInvocation.loginInvocation];
 * - browser-session requests never use the developer unpinned transport;
 * - `net.fetch` responses never expose credential-bearing headers.
 */
internal class SandboxBridgeDispatcher(
    private val environment: ScriptPluginEnvironment,
    private val source: SourceIndexEntry,
    sourceHeaders: Map<String, String> = emptyMap(),
    private val limits: PluginExecutionLimits = environment.executionLimits,
    private val policy: SandboxBridgePolicy = SandboxBridgePolicy(),
    private val currentGeneration: () -> Long,
    private val nowEpochMillis: () -> Long,
    /**
     * For the one-shot login sandbox: the cookie session the host's sign-in owns. Every credential
     * the script stores or clears is written only while it is current; null writes as before.
     */
    signInSession: String? = null,
) {
    /** The script's metadata headers, known only after init; set once before any hook runs. */
    @Volatile
    internal var sourceHeaders: Map<String, String> = sourceHeaders

    private val sourceId: Long get() = source.id
    private val credentialHosts: Set<String> by lazy {
        normalizePluginOrigins(source.credentialOrigins).mapNotNullTo(linkedSetOf()) {
            runCatching { Url(it).host.lowercase() }.getOrNull()?.takeIf(String::isNotEmpty)
        }
    }

    /** Synchronous bridge call (`BridgeCall`): the sandbox thread waits for this outcome. */
    suspend fun dispatch(invocation: SandboxInvocation, op: String, argsJson: String): BridgeOutcome =
        guarded(invocation, op, argsJson) { args -> executeSync(invocation, op, args) }

    /** Asynchronous bridge call (`AsyncBridgeCall`); only `net.fetch` exists in protocol v1 (§5.3). */
    suspend fun dispatchAsync(invocation: SandboxInvocation, op: String, argsJson: String): BridgeOutcome =
        guarded(invocation, op, argsJson) { args ->
            if (op != OP_NET_FETCH) throw UnknownOperation()
            fetch(args)
        }

    private suspend fun guarded(
        invocation: SandboxInvocation,
        op: String,
        argsJson: String,
        block: suspend (JsonArray) -> JsonElement,
    ): BridgeOutcome {
        if (invocation.closed || invocation.generation != currentGeneration()) return failed(SandboxErrorCode.REVOKED)
        val withinQuota = invocation.counterLock.withLock {
            invocation.bridgeCalls += 1
            invocation.bridgeCalls <= limits.maxBridgeCallsPerInvocation
        }
        if (!withinQuota) return failed(SandboxErrorCode.LIMIT_BRIDGE)
        if (pluginUtf8ByteCountAtMost(op, limits.maxBridgeMethodBytes) == null) return failed(SandboxErrorCode.BAD_ARGUMENT)
        if (pluginUtf8ByteCountAtMost(argsJson, limits.maxBridgeArgumentBytes) == null) return failed(SandboxErrorCode.LIMIT_BRIDGE)
        val args = parseArguments(argsJson) ?: return failed(SandboxErrorCode.BAD_ARGUMENT)
        val value = try {
            block(args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnknownOperation) {
            return failed(SandboxErrorCode.UNKNOWN_OPERATION)
        } catch (e: Denied) {
            return failed(SandboxErrorCode.PERMISSION_DENIED)
        } catch (e: BadArgument) {
            return failed(SandboxErrorCode.BAD_ARGUMENT)
        } catch (e: PluginResourceLimitException) {
            return failed(SandboxErrorCode.LIMIT_BRIDGE)
        } catch (e: Throwable) {
            return failed(if (op in NETWORK_OPS) SandboxErrorCode.NETWORK_FAILED else SandboxErrorCode.HOST_FAILURE)
        }
        // A call can outlive its invocation (cancellation raced the host work): drop the result.
        if (invocation.closed || invocation.generation != currentGeneration()) return failed(SandboxErrorCode.REVOKED)
        val json = if (value is JsonNull) null else value.toString()
        if (json != null && pluginUtf8ByteCountAtMost(json, limits.maxBridgeResultBytes) == null) {
            return failed(SandboxErrorCode.LIMIT_RESULT)
        }
        return BridgeOutcome.Value(json)
    }

    private suspend fun executeSync(invocation: SandboxInvocation, op: String, args: JsonArray): JsonElement = when (op) {
        "httpGet", "httpGetWithHeaders", "httpGetResponse" -> httpGet(op, args)
        "httpPost", "httpPostResponse" -> httpPost(op, args)
        "httpPostBatch" -> httpPostBatch(args)
        "browserSessionRequest" -> browserSessionRequest(args)

        "getPreference" -> inSignInSession { environment.storage.getPreference(sourceId, args.string(0)) }?.let(::JsonPrimitive) ?: JsonNull
        "setPreference" -> { setPreference(args.string(0), args.string(1)); JsonNull }

        "getCredentialUsername" -> {
            require(PluginRuntimePermission.CREDENTIAL_ACCESS)
            inSignInSession { environment.storage.getCredential(sourceId) }?.username?.let(::JsonPrimitive) ?: JsonNull
        }
        "hasCredential" -> {
            require(PluginRuntimePermission.CREDENTIAL_ACCESS)
            JsonPrimitive(!inSignInSession { environment.storage.getCredential(sourceId) }?.username.isNullOrEmpty())
        }
        "getCredentialPassword" -> {
            requireLogin(invocation)
            inSignInSession { environment.storage.getCredential(sourceId) }?.password?.let(::JsonPrimitive) ?: JsonNull
        }
        "setCredential" -> {
            requireLogin(invocation)
            writeCredential(PluginCredential(args.string(0), args.string(1)))
            JsonNull
        }
        "clearCredential" -> { requireLogin(invocation); writeCredential(null); JsonNull }

        "getCookie" -> getCookie(args)
        "getCookies" -> getCookies(args)
        "setCookie" -> setCookie(args)
        "deleteCookie" -> {
            require(PluginRuntimePermission.COOKIE_STORAGE)
            deleteCookies(args.string(0), credentialCookieDomain(args.string(1)))
            JsonNull
        }
        "clearCookies" -> { require(PluginRuntimePermission.COOKIE_STORAGE); deleteCookies(null, null); JsonNull }

        "requestLogin" -> JsonPrimitive(
            // Boolean-valued compatibility API: false is the fail-closed answer.
            PluginRuntimePermission.LOGIN_PROMPT in environment.runtimePermissions &&
                submitLegacyLoginCompatibility(environment, supportsLogin = true, reason = args.string(0).takeIf(String::isNotBlank)),
        )
        "requestHostEvent" -> requestHostEvent(args)
        "getHostEventContext" -> environment.currentSystemEventContext()?.let(::JsonPrimitive) ?: JsonNull
        "getHostEventCapabilities" -> hostEventCapabilities()
        else -> throw UnknownOperation()
    }

    private suspend fun httpGet(op: String, args: JsonArray): JsonElement {
        require(PluginRuntimePermission.NETWORK)
        val response = network.get(
            sourceId, args.string(0), args.stringMap(1), sourceHeaders = sourceHeaders, referer = referer(),
        )
        return if (op == "httpGetResponse") statusAndBody(response) else JsonPrimitive(response.bodyText())
    }

    private suspend fun httpPost(op: String, args: JsonArray): JsonElement {
        require(PluginRuntimePermission.NETWORK)
        val response = network.post(
            sourceId, args.string(0), args.string(1), args.stringMap(2), sourceHeaders = sourceHeaders, referer = referer(),
        )
        return if (op == "httpPostResponse") statusAndBody(response) else JsonPrimitive(response.bodyText())
    }

    private suspend fun httpPostBatch(args: JsonArray): JsonElement {
        require(PluginRuntimePermission.NETWORK)
        val responses = network.postBatch(
            sourceId = sourceId,
            urls = args.stringList(0),
            bodies = args.stringList(1),
            headers = args.stringMap(2),
            sourceHeaders = sourceHeaders,
            referer = referer(),
        )
        // Same JSON-string shape as the in-process engines (the reviewed ShuYue script parses it).
        return JsonPrimitive(encodeBoundedPluginBatchResponseBodies(responses, limits.maxBridgeResultBytes, jsonStringWrapped = true))
    }

    private suspend fun browserSessionRequest(args: JsonArray): JsonElement {
        require(PluginRuntimePermission.BROWSER_CHALLENGE)
        // A sign-in's or sign-out's request is sent only while its session is current: the browser
        // session carries the account's cookies, whichever origin it goes to.
        requirePinnedSessionCurrent()
        val prepared = preparePluginBrowserSessionRequest(
            sourceOrigin = source.baseUrl.orEmpty(),
            allowedOrigins = source.browserSessionOrigins,
            request = PluginHttpRequest(
                method = args.string(1),
                url = args.string(0),
                body = args.string(2).encodeToByteArray(),
                headers = args.stringMap(3),
            ),
        )
        val response = environment.browserSessionTransport.executeWithNetworkPolicy(
            sourceId = sourceId,
            sourceOrigin = prepared.sourceOrigin,
            allowedOrigins = setOf(prepared.targetOrigin),
            request = prepared.request,
            resolver = environment.hostResolver,
            allowDeveloperUnpinnedTransport = false, // never for repository code (§5.1)
            // Again once its address was checked: a sign-in during that lookup stops it too.
            beforeDispatch = ::requirePinnedSessionCurrent,
        )
        return statusAndBody(response)
    }

    private suspend fun getCookie(args: JsonArray): JsonElement {
        requireCookieRead()
        val target = credentialUrl(args.string(1))
        val now = nowEpochMillis()
        return inSignInSession { environment.storage.getCookies(sourceId) }.firstOrNull { it.name == args.string(0) && it.matches(target, now) }
            ?.value?.let(::JsonPrimitive) ?: JsonNull
    }

    private suspend fun getCookies(args: JsonArray): JsonElement {
        requireCookieRead()
        val target = credentialUrl(args.string(0))
        val now = nowEpochMillis()
        return JsonObject(inSignInSession { environment.storage.getCookies(sourceId) }.filter { it.matches(target, now) }.associate { it.name to JsonPrimitive(it.value) })
    }

    private suspend fun setCookie(args: JsonArray): JsonElement {
        require(PluginRuntimePermission.COOKIE_STORAGE)
        val cookie = PluginCookie(
            name = args.string(0),
            value = args.string(1),
            domain = credentialCookieDomain(args.string(2)),
            path = args.string(3).ifBlank { "/" },
            expiresAtEpochMillis = cookieExpiry(args.long(4)),
        )
        val session = sessionPin
        if (session == null) {
            environment.storage.setCookie(sourceId, cookie)
        } else if (!environment.storage.setCookieInSession(sourceId, session, cookie)) {
            throw Denied()
        }
        return JsonPrimitive(true)
    }

    /**
     * `deleteCookie` ([name] on [domain], every path) or `clearCookies` (both null). In a sign-in
     * each cookie goes only while the sign-in's session is current, and the session is never moved
     * on: the sign-in opened it, and a newer one's (another instance's) jar is never touched.
     */
    private suspend fun deleteCookies(name: String?, domain: String?) {
        val session = sessionPin
        when {
            session == null && name != null && domain != null -> environment.storage.deleteCookie(sourceId, name, domain)
            session == null -> environment.storage.clearCookies(sourceId)
            else -> {
                // Each cookie in the same step as the session check: none is removed once the session moved on.
                // The snapshot is checked too, so a superseded attempt is refused even when nothing matches.
                val doomed = inSignInSession { environment.storage.getCookies(sourceId) }.filter { cookie ->
                    name == null || cookie.name == name && cookie.domain.equals(domain, ignoreCase = true)
                }
                for (cookie in doomed) {
                    if (!environment.storage.deleteCookieExactInSession(sourceId, session, cookie.name, cookie.domain, cookie.path)) {
                        throw Denied()
                    }
                }
                // A full clear drops the browser session's User-Agent too, as clearCookies does.
                if (name == null && !environment.storage.clearWebChallengeUserAgentInSession(sourceId, session)) throw Denied()
            }
        }
    }

    private fun requestHostEvent(args: JsonArray): JsonElement {
        val sink = environment.systemEventSink
        val scope = environment.boundPluginScope // host-injected; never read from the frame
        val receipt = if (sink == null || scope == null) {
            PluginEventReceipt(messageId = "", disposition = PluginEventDisposition.UNSUPPORTED)
        } else {
            try {
                sink.submit(scope, args.string(0).encodeToByteArray())
            } catch (e: CancellationException) {
                throw e
            } catch (logged: Throwable) {
                Log.warn("Plugin", logged) {
                    "Submitting a plugin system event failed; rejecting it as invalid"
                }
                PluginEventReceipt(messageId = "", disposition = PluginEventDisposition.INVALID)
            }
        }
        return JsonPrimitive(PluginJson.encodeToString(PluginEventReceipt.serializer(), receipt))
    }

    private fun hostEventCapabilities(): JsonElement = buildJsonObject {
        val negotiation = environment.systemEventDeclaration?.let { declaration ->
            val gateway = environment.systemEventSink as? PluginSystemEventGateway
            val scope = environment.boundPluginScope
            if (gateway != null && scope != null) gateway.negotiate(scope, declaration) else environment.systemEventNegotiation
        } ?: environment.systemEventNegotiation
        put("enabled", negotiation?.enabled == true)
        put("protocol", "dev.shinsou.system")
        val version = negotiation?.version
        if (version == null) put("version", JsonNull) else put("version", version)
        put("grantedCapabilities", PluginJson.encodeToJsonElement(negotiation?.grantedCapabilities.orEmpty()))
        put("hardLimits", PluginJson.encodeToJsonElement(negotiation?.hardLimits))
    }

    /** `bridge.net.fetch(url, {method, headers, body})` → `{status, headers, body}` (§5.3). */
    private suspend fun fetch(args: JsonArray): JsonElement {
        require(PluginRuntimePermission.NETWORK)
        val options = args.getOrNull(1) as? JsonObject ?: JsonObject(emptyMap())
        val method = (options["method"] as? JsonPrimitive)?.contentOrNull?.uppercase() ?: "GET"
        if (method != "GET" && method != "POST") throw BadArgument()
        val body = (options["body"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull.orEmpty()
        if (method == "GET" && body.isNotEmpty()) throw BadArgument()
        val headers = (options["headers"] as? JsonObject).stringMap()
        val response = network.execute(
            sourceId,
            PluginHttpRequest(method, args.string(0), body.encodeToByteArray(), headers),
            sourceHeaders,
            referer(),
        )
        return buildJsonObject {
            put("status", response.status)
            put("headers", JsonObject(publicResponseHeaders(response.headers)))
            put("body", response.bodyText())
        }
    }

    private fun statusAndBody(response: PluginHttpResponse): JsonObject = buildJsonObject {
        put("status", response.status)
        put("body", response.bodyText())
    }

    private fun referer(): String? = sourceHeaders.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value

    private fun require(permission: PluginRuntimePermission) {
        if (permission !in environment.runtimePermissions) throw Denied()
    }

    private fun requireLogin(invocation: SandboxInvocation) {
        require(PluginRuntimePermission.CREDENTIAL_ACCESS)
        if (!invocation.loginInvocation) throw Denied()
    }

    /**
     * Cookie values: the host must keep cookies for the source (COOKIE_STORAGE) and the script must
     * hold the COOKIE_READ grant ([SandboxBridgePolicy.allowCookieRead] is the host policy's override).
     */
    private fun requireCookieRead() {
        require(PluginRuntimePermission.COOKIE_STORAGE)
        if (!policy.allowCookieRead && PluginRuntimePermission.COOKIE_READ !in environment.runtimePermissions) throw Denied()
    }

    /** Cookie reads only target a declared credential origin. */
    private fun credentialUrl(raw: String): Url {
        val url = runCatching { Url(raw) }.getOrNull() ?: throw BadArgument()
        if (url.host.lowercase() !in credentialHosts) throw Denied()
        return url
    }

    /** A cookie domain must be a credential host or a registrable parent of one; never a public suffix. */
    private fun credentialCookieDomain(raw: String): String {
        val domain = canonicalCookieDomain(raw)
        if (!isValidCookieDomainSyntax(domain) || isPluginCookiePublicSuffix(domain)) throw BadArgument()
        if (credentialHosts.none { it == domain || it.endsWith(".$domain") }) throw Denied()
        return raw.trim().lowercase()
    }

    private fun cookieExpiry(seconds: Long): Long? {
        if (seconds <= 0) return null
        val now = nowEpochMillis()
        if (seconds > (Long.MAX_VALUE - now) / 1_000L) throw BadArgument()
        return now + seconds * 1_000L
    }

    /** Bounded parse of the argument array before any element is materialized. */
    private fun parseArguments(argsJson: String): JsonArray? {
        val shapeOk = pluginJsonShapeWithin(
            argsJson,
            maxTotalValues = limits.maxResultTotalElements,
            maxArrayElements = limits.maxResultArrayElements,
            maxObjectEntries = limits.maxResultObjectEntries,
            maxDepth = limits.maxResultDepth,
        )
        if (!shapeOk) return null
        return runCatching { PluginJson.parseToJsonElement(argsJson) as? JsonArray }.getOrNull()
    }

    private class UnknownOperation : Exception()
    /**
     * A preference written, in a pinned sign-in's or sign-out's session only while it is current, in
     * the same step: a superseded one never overwrites what a newer sign-in (a browser import's
     * token, say) stored.
     */
    private suspend fun setPreference(key: String, value: String) {
        val session = sessionPin
        if (session == null) environment.storage.setPreference(sourceId, key, value)
        else if (!environment.storage.setPreferenceInSession(sourceId, session, key, value)) throw Denied()
    }

    /** [credential] stored (null: cleared), in the sign-in's own session when there is one; refused once it moved on. */
    private suspend fun writeCredential(credential: PluginCredential?) {
        val session = sessionPin
        when {
            session != null -> if (!environment.storage.setCredentialInCookieSession(sourceId, session, credential)) throw Denied()
            credential == null -> environment.storage.clearCredential(sourceId)
            else -> environment.storage.setCredential(sourceId, credential)
        }
    }

    /**
     * The cookie session this dispatcher's steps are held to: a sign-in's own, or (for the length
     * of [pinnedTo]) a sign-out's. Null for an ordinary call, which uses whichever is current.
     */
    @kotlin.concurrent.Volatile
    private var sessionPin: String? = signInSession

    /** The network, held to [sessionPin] when there is one. */
    private val network: PluginNetworkClient
        get() = sessionPin?.let(environment.network::pinnedToCookieSession) ?: environment.network

    /**
     * Runs [block] (one invocation of the script's logout hook, inside the runtime's sandbox lock so
     * no other invocation runs meanwhile) with every step of this dispatcher held to [session]: its
     * requests, cookie changes and credential reads and writes are refused once a newer sign-in
     * (another instance's) moved the session on.
     */
    internal suspend fun <T> pinnedTo(session: String, block: suspend () -> T): T {
        val before = sessionPin
        sessionPin = session
        try {
            return block()
        } finally {
            sessionPin = before
        }
    }

    /**
     * [read], in a sign-in only while its session is still the current one, checked after the read:
     * every sign-in or sign-out (another instance's too) moves the session on before it stores or
     * clears, so a value read before an unchanged session is never a newer account's.
     */
    private suspend fun <T> inSignInSession(read: suspend () -> T): T {
        val session = sessionPin ?: return read()
        return read().also { if (environment.storage.hostCookieSession(sourceId) != session) throw Denied() }
    }

    /** Refuses ([Denied]) a pinned step once its session moved on. */
    private suspend fun requirePinnedSessionCurrent() {
        sessionPin?.let { if (environment.storage.hostCookieSession(sourceId) != it) throw Denied() }
    }

    private class Denied : Exception()
    private class BadArgument : Exception()

    companion object {
        const val OP_NET_FETCH = "net.fetch"
        private val NETWORK_OPS = setOf(
            "httpGet", "httpGetWithHeaders", "httpGetResponse", "httpPost", "httpPostResponse", "httpPostBatch",
            "browserSessionRequest", OP_NET_FETCH,
        )

        /** Headers that would let a script observe or replay credentials (§5.1). */
        private val CREDENTIAL_RESPONSE_HEADERS = setOf(
            "set-cookie", "set-cookie2", "cookie", "authorization", "proxy-authorization",
            "www-authenticate", "proxy-authenticate",
        )

        internal fun publicResponseHeaders(headers: Map<String, List<String>>): Map<String, JsonPrimitive> =
            headers.entries
                .filter { (name, _) -> name.lowercase() !in CREDENTIAL_RESPONSE_HEADERS }
                .associate { (name, values) -> name.lowercase() to JsonPrimitive(values.joinToString(", ")) }
    }
}

private fun JsonArray.string(index: Int): String = (getOrNull(index) as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull.orEmpty()
private fun JsonArray.long(index: Int): Long = (getOrNull(index) as? JsonPrimitive)?.longOrNull ?: 0L
private fun JsonArray.stringList(index: Int): List<String> =
    (getOrNull(index) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.contentOrNull }.orEmpty()
private fun JsonArray.stringMap(index: Int): Map<String, String> = (getOrNull(index) as? JsonObject).stringMap()
private fun JsonObject?.stringMap(): Map<String, String> = this?.mapNotNull { (k, v) ->
    (v as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull?.let { k to it }
}?.toMap().orEmpty()

private fun failed(code: SandboxErrorCode): BridgeOutcome = BridgeOutcome.Error(code)
